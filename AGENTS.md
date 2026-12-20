# Repository guidance for Pinisi

## Mission and product boundary
Pinisi is an independent, Java-native multimodal search and retrieval platform. It owns source discovery, ingestion, media processing, representation generation, indexing, retrieval, ranking, search APIs, and search lifecycle.

Pinisi is not an agent framework, vector database, or RAG-only library. It must be useful as an embedded Java library and as an independently deployed service.

## System boundaries
- **Pinisi** owns search domain models, collections, assets, segments, ingestion jobs, connectors used for indexing, indexes, retrieval, ranking, search APIs, and search lifecycle.
- **Andalus** is a neutral, general-purpose agentic platform. Pinisi may expose optional Andalus tools/extensions, but Pinisi core must not depend on Andalus runtime, agent, workflow, or MCP implementation modules.
- **Aljabr** provides reusable ML/compute and embedding abstractions/implementations.
- **AQLI** provides model inference execution and serving. Pinisi must use embedding-oriented inference contracts rather than pretending embedding generation is text completion.
- Original media remains under user control. Pinisi stores references and derived index data; copying originals into Pinisi-managed storage is not the default.

## Dependency rules
1. Public APIs and core domain must not expose third-party database, vector engine, media codec, cloud SDK, framework, or runtime types.
2. Keep API, SPI, core, provider implementations, and runtime adapters in separate modules.
3. Core may depend on API/SPI, but API/SPI must not depend on implementations.
4. Cloud connectors, vector stores, media processors, embedding providers, server frameworks, MCP, and Andalus integrations are optional modules.
5. No mandatory dependency on Andalus.
6. No mandatory dependency on a particular embedding model, vector database, metadata database, cloud provider, or deployment framework.
7. Avoid circular module dependencies. Runtime and integrations adapt to core; core never calls runtime/integration modules.
8. Keep provider-specific configuration out of generic domain types.

## Domain invariants
- A **collection** is a logical search boundary.
- An **asset** represents one original logical object in a source.
- A **segment** represents a searchable part of an asset (for example a video interval, audio interval, document page/chunk, or image region).
- Segment IDs are unique within their parent asset; use the asset ID and segment ID together as the qualified identity.
- Segment positions are typed and expressed in the original asset coordinate system. Use half-open ranges and explicit units; never store an ambiguous bare offset. A segment's indexed modality may differ from its parent asset modality (for example, transcript text positioned on a video timeline).
- Search results always retain parent asset identity and may additionally identify the matched segment and position.
- Vector and lexical index records may represent either an asset or one of its segments. Keep representation modality distinct from parent asset modality; target filtering is by parent asset, while embedding compatibility is checked against the representation.
- Asset-scoped deletion must remove every indexed representation owned by the asset, including all segments, without affecting other assets or collections.
- An **embedding** is a model-produced representation of an asset or segment and belongs to a named embedding space.
- A vector's dimension alone does not establish compatibility. Embedding-space/model identity, version, preprocessing and metric compatibility must be explicit.
- Preserve source identity, object key, version/fingerprint, provenance, and access metadata.
- Preserve temporal positions for audio/video and structural positions for documents.
- Never silently compare vectors from incompatible embedding spaces.

## API design
- Prefer immutable records/value objects for public requests and responses.
- Validate identifiers and request invariants at API boundaries.
- Use typed domain values rather than unstructured maps where practical; reserve extension metadata maps for provider-specific or user-defined metadata.
- Support synchronous embedded usage and asynchronous/long-running operations without forcing a reactive framework on API consumers.
- Define cancellation, progress, pagination, timeouts, and error semantics explicitly.
- Do not expose raw vector arrays in ordinary search results.
- Keep query input modality distinct from target modalities and retrieval options.
- Search requests expose explicit `ResultGranularity`: `ASSET` is the backwards-compatible default and collapses matching representations to one parent-asset hit; `SEGMENT` preserves each matched segment as a distinct candidate through dense, lexical, hybrid fusion and reranking. Asset-level indexed records remain asset hits in segment mode.

## Ingestion and processing
- Ingestion must be idempotent and restartable.
- Long-running jobs need status, progress, cancellation, retry/recovery semantics, and durable state in production runtimes.
- Detect source changes using provider version identifiers/ETags where available and content fingerprints as appropriate.
- Process large audio/video using streaming or bounded-memory techniques; do not require whole-media buffering.
- Processing extracts normalized representations, metadata, and segments. Persistence/indexing is a separate concern. Keep media decoding/normalization out of `IngestionService`; select optional asset-level processors through `MediaProcessingService` and `MediaProcessorRegistry`; this compatibility SPI returns `ProcessedMedia`. Multi-segment streaming processors use the separate `SegmentMediaProcessor` SPI and emit one `ProcessedSegment` at a time through `SegmentSink`. `SegmentProcessingService` owns and closes source streams, enforces byte/segment bounds and cancellation, and validates segment-to-asset ownership. `SegmentIngestionService` composes that stream with embedding execution and vector/optional lexical upserts; deterministic source-version-scoped record IDs make retries converge. `SegmentManifestStore` is a collection-owned CAS persistence SPI that records active, pending, and retiring segment IDs per asset. Register pending IDs before index writes, promote only after the complete processor pass, and retire the previous generation idempotently after promotion. Production deployments must inject a durable manifest provider and include it in collection deletion. Providers also implement idempotent `deleteAsset(collectionId, assetId)` so asset tombstones can retire manifest state without crossing collection or asset boundaries. A failed build retains the previous active generation and leaves pending work resumable. When the same manifest provider is injected into `VectorSearchService`, dense and lexical retrieval expose only segment IDs in the active manifest; pending and retiring generations are filtered before result pagination. Queries that omit the manifest provider preserve legacy behavior. Manifest visibility is per-asset for each retrieval operation, not a distributed transaction across independent index providers.
- Deletion and source tombstones must propagate to all relevant indexes.
- Respect source permissions and avoid returning inaccessible objects.

## Retrieval
- Keep dense, lexical, hybrid, temporal, filtering, fusion, and reranking strategies composable.
- Preserve segment identity through retrieval, fusion and reranking. Multiple segment hits from one asset are distinct candidates until explicit asset-level aggregation is requested.
- Start with simple, measurable baselines (for example cosine/dot-product dense retrieval and RRF fusion) before adding complex ranking.
- Return stable scores with documented semantics; do not imply scores are probabilities unless calibrated.
- Search should support modality constraints, metadata filters, result limits, and pagination.
- When configured, pass the same `SegmentManifestStore` used by ingestion into `VectorSearchService`; dense and lexical strategies must filter segment records to active manifest IDs before applying caller pagination. Preserve asset-level records and legacy segment records with no manifest for backwards compatibility.

## Source connector contracts
- Source discovery is paginated with opaque provider cursors; callers must not parse or synthesize provider cursors. Ingestion must detect cursor cycles and duplicate source keys, fail the listing closed, and never reconcile deletions from an invalid listing. Unless a connector explicitly guarantees snapshot semantics, a multi-page traversal is a best-effort view of a changing source. A key-ordered live cursor can miss objects inserted behind the consumed cursor until the next full reconciliation; do not infer snapshot consistency from bounded page memory or a successful end-of-list.
- Source metadata inspection is separate from opening content. Use stable source keys, typed source versions, and optional metadata rather than forcing downloads for change detection.
- Media reads are streams. Byte-range reads use zero-based offsets and positive lengths, and providers should use native seek/range operations where available.
- Keep connector-specific credentials, URI schemes, pagination tokens, and metadata out of public domain types.
- Preserve the legacy MediaSource adapter methods only for compatibility; new connectors should implement bounded paginated discovery, key-based stat/open, and native range access.

## Ingestion reliability
- Source version tokens are opaque and typed; never assume an ETags or provider revision identifiers are content hashes.
- Checkpoint identity is deterministic for a collection, source, object key, source version, and workflow namespace. Asset-level embedding and segment processing use distinct IDs and may share one durable checkpoint provider. Preserve the asset-level ID for compatibility; segment checkpoints use a dedicated namespace. Asset-level recovery must ignore legacy segment-stage checkpoints.
- Checkpoint updates use atomic compare-and-set with monotonically increasing revisions; stale workers must not overwrite newer progress.
- Large-collection checkpoint scans should use `IngestionCheckpointStore.pageByCollection` with bounded page sizes. Treat its cursor as provider-owned and non-snapshot unless explicitly guaranteed; compatibility defaults may materialize the legacy list and are not suitable for bounded-memory production scans.
- Per-asset ingestion coordination is exposed through `AssetIngestionLeaseStore`: acquisition is atomic, expiry permits recovery, renew/release compare the exact lease revision, and every successful acquisition advances a durable fencing token. `SegmentIngestionService` and `IngestionService` accept the same lease provider, acquire per-asset claims, renew before lifecycle/manifest/index mutations, and attach fencing tokens to record IDs and metadata. Source tombstone reconciliation is serialized through that claim. Configure the same lease provider in retrieval to reject stale or unversioned records after the first claim. Every writer path must share one durable provider; arbitrary external index providers still need conditional writes for atomic provider-side fencing. Wrap the shared provider with `DeletionAwareAssetIngestionLeaseStore` using the same durable deletion journal as `DefaultCollectionLifecycleCoordinator`, and register that wrapper as a collection data store. It rejects acquire/renew from the moment deletion is journaled (including failed/retrying deletion); release and cleanup remain available.
- Asset lifecycle transitions use a durable `AssetLifecycleStore` generation fence. Index records carry the acquired generation in reserved `pinisi.lifecycle.generation` metadata, and generation-qualified record IDs prevent stale writes from overwriting newer generations. Tombstones advance the generation before index cleanup; reappearance advances it again. Retrieval configured with the same lifecycle store rejects stale-generation and tombstoned records before pagination. This fences deletion/reappearance races; concurrent writers within one active generation still require ingestion coordination.
- Persist checkpoints only after the corresponding durable writes complete. In-memory checkpoint providers are not durable and must never be presented as crash-recovery storage.
- Keep source cursors opaque and provider-owned. Separate source discovery/streaming contracts from ingestion orchestration and persistence.

## Implementation and quality
- Java 21 is the initial language baseline; Maven is the initial build reactor.
- Keep modules small and purposeful: public API, SPI, core and provider/runtime adapters remain separate.
- Add unit tests for domain invariants and contract tests for every SPI/provider. Keep reusable provider contract suites for vector, lexical, collection, journal, and collection-owned data-store SPIs in the optional `pinisi-testkit` module; providers consume it only from test scope, and the testkit must never become a production dependency.
- Add integration tests for each supported backend and source connector.
- Add cross-modal evaluation fixtures and retrieval-quality benchmarks before claiming modality support production-ready.
- Test failure, cancellation, retry, duplicate ingestion, changed source objects, deleted objects, and partial indexing.
- Document required native binaries, codecs, model files, licenses, and platform limitations.
- Keep examples runnable and minimal.
- Do not claim a feature is implemented merely because an interface or roadmap entry exists.

## Documentation expectations
Architecture decisions belong in `docs/architecture/`; API contracts in `docs/api/`; ingestion and retrieval details in their respective directories. Update docs and examples when public contracts change.
