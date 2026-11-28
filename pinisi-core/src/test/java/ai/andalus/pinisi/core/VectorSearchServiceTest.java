package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.MultimodalEmbeddingProvider;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class VectorSearchServiceTest {
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("shared-v1", "test-provider", "multimodal", "1", 3, "cosine");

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
                    Set.of(MediaType.TEXT), pairs, 16, false, false);
        }
        @Override public EmbeddingResponse embed(EmbeddingRequest request) {
            return new EmbeddingResponse(request.inputs().stream()
                    .map(input -> new EmbeddingResult(input.id(), new EmbeddingVector(
                            SPACE, input.content().mediaType(), new float[]{1, 0, 0})))
                    .toList());
        }
    }
}
