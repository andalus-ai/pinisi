# Hybrid Retrieval with Reciprocal Rank Fusion

Pinisi's hybrid strategy combines independently ranked dense and lexical candidate lists. The initial implementation uses Reciprocal Rank Fusion (RRF), avoiding direct comparison of raw dense similarity and BM25 scores.

## Execution

```java
var strategy = new HybridRetrievalStrategy();
var search = new VectorSearchService(
    providerId,
    collectionCatalog,
    embeddingExecutor,
    vectorStore,
    lexicalIndex,
    strategy);
```

The strategy requires both dense resources (embedding executor and vector store) and a lexical index. Missing resources fail explicitly; hybrid mode does not silently degrade to one retrieval path.

For a request with offset `o` and limit `l`, each component strategy receives an unpaged candidate query with offset zero and candidate limit `o + l`. Pinisi then fuses the ranked lists and applies the original global offset and limit. The candidate window is currently bounded to 1,000 results.

## Scoring

For each unique asset in each ranked list, RRF adds:

```text
RRF(asset) = Σ 1 / (k + rank)
```

Ranks are one-based. The default rank constant is `k = 60`; applications may configure another positive value. Duplicate assets within one component list contribute only their first (best) rank. Assets present in both lists accumulate contributions from both.

The returned `SearchResult.score` is the fused RRF score. It is not a cosine similarity, BM25 score, probability, or calibrated confidence. Component raw scores are not compared or carried into the result contract in this baseline.

Ties are resolved by ascending asset ID for deterministic ordering. Pagination is applied only after fusion.

## Boundaries and follow-up

- Dense retrieval remains responsible for embedding-space and provider-capability validation.
- Lexical retrieval remains text-query-only and consumes extracted/indexed text; it does not decode media or run OCR/ASR.
- Authorization and collection/metadata filtering must be enforced by the component indexes before candidates enter fusion.
- Reranking, segment-level aggregation, per-component score diagnostics and configurable candidate oversampling remain separate increments.
- The default in-memory vector and lexical indexes are development/test implementations, not durable production stores.
