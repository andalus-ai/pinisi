# Retrieval Architecture

## Query execution
1. Validate query and collection.
2. Resolve target modalities and compatible embedding spaces.
3. Produce query representations through declared providers.
4. Execute dense and/or lexical candidate retrieval.
5. Apply collection, metadata and authorization filters.
6. Fuse candidate lists.
7. Optionally rerank candidates.
8. Preserve segment identity and position in segment-level hits; aggregate to asset-level results only when requested.
9. Return stable result metadata, positions, scores and pagination information.

## Strategy boundary
`VectorSearchService` resolves the collection and delegates execution through the `RetrievalStrategy` SPI. Strategies receive an immutable `RetrievalContext` containing the resolved collection, typed query, validated embedding executor and vector-store SPI. The core module currently supplies `DenseVectorRetrievalStrategy`; applications can inject another strategy without replacing collection resolution or changing the public search request contract. Keep candidate retrieval, ranking and pagination inside the selected strategy rather than growing the service into a god class.

## Strategies
- Dense semantic retrieval for supported embedding spaces (implemented by `DenseVectorRetrievalStrategy`).
- Lexical retrieval for exact terms, identifiers, transcripts and extracted text (implemented by `Bm25LexicalRetrievalStrategy` over the `LexicalIndex` SPI).
- Hybrid retrieval combining dense and lexical candidates (implemented by `HybridRetrievalStrategy` with Reciprocal Rank Fusion).
- Temporal retrieval for matching audio/video intervals.
- Metadata filtering for structured constraints.
- Optional reranking for improved precision.

The initial BM25 implementation uses collection-scoped inverted postings and Okapi BM25. Query-side lexical retrieval currently accepts text inputs only; extracted text for documents, OCR, captions and audio/video transcripts is indexed against the parent asset modality. The in-memory implementation is a development/test baseline; durable providers implement the same `LexicalIndex` contract. BM25 scores are not probabilities and must not be directly compared with dense similarity scores.

## Active segment-generation visibility
`RetrievalContext` can carry an optional `SegmentManifestStore`, configured through the `VectorSearchService` constructor. When supplied, dense and BM25 strategies retrieve segment-granularity candidate pages, consult the manifest for each parent asset, and retain only IDs in the active vector or lexical set before applying the requested result granularity and pagination. Pending records remain hidden while a new source version is processed; after promotion, old records remain hidden even if their physical deletion is still being retried. Candidate scanning continues across pages until the requested number of distinct visible asset/segment identities is collected or the provider is exhausted. Asset-level records remain visible, and legacy segment records without a manifest remain visible for compatibility. The same manifest provider must be shared with ingestion; omitting it intentionally opts out of generation filtering. Hybrid retrieval creates one request-scoped per-asset manifest snapshot shared by its dense and lexical legs, so a promotion between those legs cannot make them fuse candidates from different generations for the same asset.

## Segment result contract
The public API now models a segment independently from its parent `Asset`. A `MediaSegment` carries a parent asset ID, its own asset-scoped ID, the modality of the indexed representation, a typed position and metadata; it does not own or copy original media. The segment modality may differ from the parent asset modality, such as transcript text positioned on an audio/video timeline or extracted image regions within a document. `SearchResult` always retains the parent asset and may carry an optional matched segment. The legacy asset-only constructor remains available and produces an empty segment.

Time positions use half-open millisecond intervals. Structural positions use half-open ordinal ranges with an explicit unit (page, chunk, frame, token or character). Retrieval/index providers must preserve segment identity through candidate generation, fusion and reranking. Do not collapse multiple matching segments into one asset result unless the caller explicitly requests asset-level aggregation.

Segment-aware indexing is supported by the vector and lexical contracts. Index records and low-level matches retain the parent asset and optional segment; vector embeddings are checked against the representation modality, while collection target filtering remains scoped to the parent asset modality. Existing public retrieval aggregates matches at the parent-asset level by default, preserving current behavior. `SearchQuery.resultGranularity` makes this explicit: `ASSET` keeps one best-scoring hit per parent asset, while `SEGMENT` preserves each matching segment as an independent hit. Asset-level records remain asset hits in segment mode. Dense and BM25 strategies pass granularity to the vector/lexical SPIs so asset aggregation occurs before candidate pagination; compatibility defaults scan the complete filtered candidate set and production providers should override them with native aggregation. Hybrid RRF deduplicates by stable hit identity and paginates after fusion; reranking validates and preserves both asset and segment identity. Asset-scoped deletion removes every vector or lexical record for that parent asset, including its segments.

## Fusion and scoring
Hybrid retrieval uses rank-based Reciprocal Rank Fusion (RRF), never direct comparison of dense similarity and BM25 scores. The fused `SearchResult.score` is an RRF score, not a probability or component similarity. See [Hybrid Retrieval](HYBRID_RETRIEVAL.md) for candidate-window, pagination and tie-breaking semantics. Preserve per-strategy scores for diagnostics where useful. Rerankers must be optional and bounded by configured latency/cost. `RerankingRetrievalStrategy` decorates any retrieval strategy with a bounded `Reranker` SPI; see [Optional Reranking](RERANKING.md) for candidate and pagination contracts.

## Cross-modal rules
Cross-modal retrieval is provider-capability-driven. A shared embedding space may enable text-to-image or text-to-audio retrieval, but Pinisi must not assume all modalities share a compatible space. If no compatible path exists, return a clear unsupported-pairing error rather than silently falling back to unrelated vectors.

## Video and audio
Return matching segments with start/end timestamps and parent asset identity. Support segment-level results and optional aggregation to a video/audio asset. A video-wide embedding may be used as a coarse candidate signal, but should not replace temporal segment indexing for precise moment retrieval.

## Evaluation
Maintain representative datasets and measure recall@k, precision@k, MRR/nDCG, latency, indexing throughput, memory/disk use and update/delete correctness. Evaluate each modality and cross-modal pairing independently.
