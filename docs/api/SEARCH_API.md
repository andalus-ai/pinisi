# Search API

This document describes the intended public API shape. It is a design contract, not a statement that these Java types are already implemented. Names and signatures may be refined during implementation while preserving the principles below.

## Design principles
- Framework-neutral Java API.
- Immutable request/response value objects where practical.
- Typed modality, identifier, filter and position values.
- Synchronous APIs for simple embedded use; asynchronous APIs for network and long-running work.
- Explicit pagination, timeout, cancellation and error semantics.
- No provider-specific types in public signatures.

## Engine and collection
Conceptual entry points:

```java
public interface SearchEngine extends AutoCloseable {
    SearchCollection createCollection(CollectionDefinition definition);
    Optional<SearchCollection> getCollection(CollectionId id);
    SearchResponse search(SearchQuery query);
    CompletionStage<SearchResponse> searchAsync(SearchQuery query);
    SearchEngineCapabilities capabilities();
    void close();
}

public interface SearchCollection {
    CollectionId id();
    CollectionDefinition definition();
    IngestionJob ingest(IngestionRequest request);
    SearchResponse search(SearchQuery query);
    Optional<MediaAsset> getAsset(AssetId id);
    List<MediaSegment> getSegments(AssetId id);
}
```

The final API must define collection deletion/update, pagination cursors, timeouts, error types, resource ownership and async cancellation before declaring a stable release.

## Query model
A query contains:
1. Collection scope.
2. Typed input: text, image, audio, video or a combination.
3. Target modalities to search.
4. Structured filters and permission context.
5. Retrieval options: limit, cursor, strategy, reranking and timeout.

Query input modality is distinct from target modality. Cross-modal execution is permitted only when the selected provider declares support.

## Result model
A result identifies the asset and optional segment, matched modality, score, typed position, highlights and safe metadata. Scores are ranking signals, not probabilities unless explicitly calibrated. Do not return raw embeddings by default.

## Error model
Use stable typed errors for invalid query, unsupported modality pairing, missing collection/asset, provider unavailable, incompatible embedding space, source authorization failure, timeout, cancellation and partial indexing. Preserve causes for diagnostics without leaking credentials or sensitive source data.

## Example (illustrative)
```java
SearchQuery query = SearchQuery.builder()
    .collection(collectionId)
    .input(new QueryInput.Text("a red car parked beside a lake"))
    .targetModalities(Set.of(MediaType.IMAGE, MediaType.VIDEO))
    .limit(20)
    .build();

SearchResponse response = engine.search(query);
```


## Implemented text-to-vector execution

`VectorSearchService` is the first concrete retrieval execution boundary. It resolves the collection through the configured catalog, validates that the requested target modality is indexed, checks the provider's declared query/document modality pair, embeds the text query into the collection's canonical embedding space, and invokes the vector store with an explicit target-modality filter.

The vector-store SPI exposes a modality-filtered search overload. Implementations should filter before ranking and limiting; the compatibility default filters the legacy search result and may be more expensive. The in-memory implementation applies the filter before ranking. Deletion-aware stores preserve the same collection visibility check for both search forms.

The next query-model increment adds typed multi-input queries, multiple target modalities, exact metadata filters and offset pagination. Results from each query-input/target-modality path are fused by retaining the highest score per asset, then sorted by descending score and stable asset ID. This is a deterministic baseline, not a calibrated probabilistic fusion method.

The in-memory vector store applies modality and metadata predicates before ranking and pagination. The SPI compatibility fallback may need to scan a large candidate set and is not suitable as a high-performance backend implementation. Production stores should override the filtered search overload.

The implemented `SearchQuery` supports typed multi-input queries, target modalities, exact metadata filters, offset pagination and explicit result granularity. `ResultGranularity.ASSET` is the backwards-compatible default and returns one best-scoring result per parent asset. `ResultGranularity.SEGMENT` returns distinct matched segments, retaining the parent asset and typed position. Dense, BM25, hybrid RRF and optional reranking preserve the requested identity semantics. Cursor pagination, authorization predicates and calibrated score fusion remain future increments.
