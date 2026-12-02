package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.MultimodalEmbeddingProvider;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class VectorSearchServiceTest {
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("shared-v1", "test-provider", "multimodal", "1", 3, "cosine");

    @Test void delegatesToInjectedStrategyWithResolvedCollectionAndDependencies() {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition("photos", "Photos", "",
                SPACE, Set.of(MediaType.IMAGE), Map.of()));
        var provider = new TestEmbeddingProvider(Set.of());
        var embeddings = new MultimodalEmbeddingService(
                new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var captured = new AtomicReference<RetrievalContext>();
        RetrievalStrategy strategy = new RetrievalStrategy() {
            @Override public String id() { return "test-strategy"; }
            @Override public List<SearchResult> retrieve(RetrievalContext context) {
                captured.set(context);
                return List.of();
            }
        };
        var service = new VectorSearchService(provider.id(), catalog, embeddings,
                new InMemoryVectorStore(), strategy);
        var query = new SearchQuery("photos",
                List.of(new EmbeddingInput("text", new TextContent("red car"))),
                Set.of(MediaType.IMAGE), 5);

        assertTrue(service.search(query).isEmpty());
        assertEquals("test-strategy", service.strategyId());
        assertSame(collection, captured.get().collection());
        assertSame(query, captured.get().query());
        assertSame(embeddings, captured.get().embeddings());
    }

    @Test void executesTextToImageSearchWithinCanonicalCollectionSpace() {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition("photos", "Photos", "",
                SPACE, Set.of(MediaType.IMAGE, MediaType.VIDEO), Map.of()));
        var store = new InMemoryVectorStore();
        store.upsert(collection, record("image-1", MediaType.IMAGE, new float[]{1, 0, 0}));
        store.upsert(collection, record("video-1", MediaType.VIDEO, new float[]{1, 0, 0}));
        var service = service(catalog, store, Set.of(
                new EmbeddingPair(MediaType.TEXT, MediaType.IMAGE)));

        var results = service.search(new SearchRequest("photos", "a red car", 10, MediaType.IMAGE));

        assertEquals(1, results.size());
        assertEquals("image-1", results.getFirst().asset().id());
    }

    @Test void rejectsUnsupportedCrossModalPairBeforeEmbeddingOrVectorSearch() {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        catalog.create(new CollectionDefinition("photos", "Photos", "",
                SPACE, Set.of(MediaType.IMAGE), Map.of()));
        var service = service(catalog, new InMemoryVectorStore(), Set.of());

        assertThrows(IllegalArgumentException.class,
                () -> service.search(new SearchRequest("photos", "a red car", 10, MediaType.IMAGE)));
    }

    @Test void rejectsTargetModalityNotIndexedByCollection() {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        catalog.create(new CollectionDefinition("photos", "Photos", "",
                SPACE, Set.of(MediaType.IMAGE), Map.of()));
        var service = service(catalog, new InMemoryVectorStore(), Set.of(
                new EmbeddingPair(MediaType.TEXT, MediaType.VIDEO)));

        assertThrows(IllegalArgumentException.class,
                () -> service.search(new SearchRequest("photos", "a clip", 10, MediaType.VIDEO)));
    }

    @Test void rejectsUnknownCollection() {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var service = service(catalog, new InMemoryVectorStore(), Set.of());

        assertThrows(CollectionNotFoundException.class,
                () -> service.search(new SearchRequest("missing", "query", 5, MediaType.IMAGE)));
    }

    @Test void executesMultipleQueryModalitiesAndTargetModalitiesWithMetadataAndOffset() {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition("photos", "Photos", "",
                SPACE, Set.of(MediaType.IMAGE, MediaType.VIDEO), Map.of()));
        var store = new InMemoryVectorStore();
        store.upsert(collection, recordWithMetadata("image-a", MediaType.IMAGE, new float[]{1, 0, 0}, Map.of("year", "2024")));
        store.upsert(collection, recordWithMetadata("image-b", MediaType.IMAGE, new float[]{0.9f, 0.1f, 0}, Map.of("year", "2024")));
        store.upsert(collection, recordWithMetadata("video-c", MediaType.VIDEO, new float[]{0.8f, 0.2f, 0}, Map.of("year", "2023")));
        var service = service(catalog, store, Set.of(
                new EmbeddingPair(MediaType.TEXT, MediaType.IMAGE),
                new EmbeddingPair(MediaType.IMAGE, MediaType.IMAGE),
                new EmbeddingPair(MediaType.TEXT, MediaType.VIDEO),
                new EmbeddingPair(MediaType.IMAGE, MediaType.VIDEO)));

        var query = new SearchQuery("photos", List.of(
                new EmbeddingInput("text", new TextContent("red car")),
                new EmbeddingInput("image", new UriContent(MediaType.IMAGE, java.net.URI.create("file:///query.png"), "image/png"))),
                Set.of(MediaType.IMAGE, MediaType.VIDEO), Map.of("year", "2024"), 1, 1);
        var results = service.search(query);

        assertEquals(1, results.size());
        assertEquals("image-b", results.getFirst().asset().id());
    }


    @Test void passesManifestStoreIntoRetrievalContextWhenConfigured() {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        catalog.create(new CollectionDefinition("photos", "Photos", "", SPACE, Set.of(MediaType.IMAGE), Map.of()));
        var provider = new TestEmbeddingProvider(Set.of(new EmbeddingPair(MediaType.TEXT, MediaType.IMAGE)));
        var embeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var manifests = new InMemorySegmentManifestStore();
        var captured = new AtomicReference<RetrievalContext>();
        RetrievalStrategy strategy = new RetrievalStrategy() {
            @Override public String id() { return "manifest-context-test"; }
            @Override public List<SearchResult> retrieve(RetrievalContext context) {
                captured.set(context);
                return List.of();
            }
        };
        var service = new VectorSearchService(provider.id(), catalog, embeddings, new InMemoryVectorStore(),
                null, strategy, manifests);
        service.search(new SearchQuery("photos",
                List.of(new EmbeddingInput("q", new TextContent("a photo"))),
                Set.of(MediaType.IMAGE), 1));
        assertSame(manifests, captured.get().segmentManifests());
    }

    private static VectorRecord recordWithMetadata(String id, MediaType modality, float[] values,
                                                   Map<String, String> metadata) {
        var asset = new Asset(id, "photos", "test", id, modality,
                URI.create("file:///tmp/" + id), Map.of());
        return new VectorRecord(id, asset, new EmbeddingVector(SPACE, modality, values), metadata);
    }

    private static VectorSearchService service(CollectionCatalog catalog, InMemoryVectorStore store,
                                               Set<EmbeddingPair> pairs) {
        var provider = new TestEmbeddingProvider(pairs);
        var registry = new MultimodalEmbeddingProviderRegistry(List.of(provider));
        return new VectorSearchService(provider.id(), catalog,
                new MultimodalEmbeddingService(registry), store);
    }

    private static VectorRecord record(String id, MediaType modality, float[] values) {
        var asset = new Asset(id, "photos", "test", id, modality,
                URI.create("file:///tmp/" + id), Map.of());
        return new VectorRecord(id, asset,
                new EmbeddingVector(SPACE, modality, values), Map.of());
    }

    private static final class TestEmbeddingProvider implements MultimodalEmbeddingProvider {
        private final Set<EmbeddingPair> pairs;
        private TestEmbeddingProvider(Set<EmbeddingPair> pairs) { this.pairs = pairs; }
        @Override public String id() { return "test-provider"; }
        @Override public EmbeddingCapabilities capabilities() {
            return new EmbeddingCapabilities(id(), "multimodal", "1",
                    Set.of(MediaType.TEXT, MediaType.IMAGE), pairs, 16, false, true);
        }
        @Override public EmbeddingResponse embed(EmbeddingRequest request) {
            return new EmbeddingResponse(request.inputs().stream()
                    .map(input -> new EmbeddingResult(input.id(), new EmbeddingVector(
                            SPACE, input.content().mediaType(), new float[]{1, 0, 0})))
                    .toList());
        }
    }
}
