# Optional Reranking

Pinisi treats reranking as a separate, optional stage after candidate retrieval. It can decorate dense, BM25, or hybrid RRF retrieval without coupling those algorithms to a particular cross-encoder or model runtime.

## Composition

```java
var strategy = new RerankingRetrievalStrategy(
    new HybridRetrievalStrategy(),
    reranker,
    100);
```

The `Reranker` SPI is intentionally provider-neutral. A model-backed implementation can hydrate candidate text or other features through its own adapters and invoke Aljabr/AQLI-backed inference. Pinisi core does not mandate a particular reranking model, runtime, tokenizer, or document representation.

## Candidate and pagination contract

- The decorator requests candidates with offset zero and a bounded limit.
- The candidate limit defaults to 100 and is configurable from 1 through 1,000.
- The effective candidate window is the larger of the configured limit and the caller's `offset + limit`, so a small configured window never truncates the requested page.
- The effective window may not exceed 1,000 candidates; oversized requests fail explicitly.
- Reranking runs before the caller's original pagination is applied.
- The reranker must return every candidate exactly once. It may reorder and replace scores, but it may not add, drop, or duplicate assets.
- If retrieval returns no candidates, the reranker is not invoked.

The `SearchResult.score` values returned by a reranker belong to that reranker's scoring space. They are not assumed to be comparable to dense similarity, BM25, or RRF scores. Implementations must document their score semantics; do not describe uncalibrated scores as probabilities.

## Responsibilities

Retrieval is responsible for candidate recall and hard constraints such as collection, modality, metadata and access filtering. Reranking only reorders the already-authorized candidate set. It must not be used to bypass filtering or authorization.

The SPI leaves candidate hydration to the reranker/provider adapter. A future document-context contract may standardize text/segment hydration once Pinisi's segment retrieval model is ready; this increment intentionally avoids coupling reranking to a premature content representation.
