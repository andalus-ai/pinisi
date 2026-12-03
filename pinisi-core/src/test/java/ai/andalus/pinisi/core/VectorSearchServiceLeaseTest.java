package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.MultimodalEmbeddingProvider;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The documented retrieval-side fencing rule must actually be reachable through the public search service. */
class VectorSearchServiceLeaseTest {
    private static final String COLLECTION = "photos";
    private static final EmbeddingSpace SPACE = new EmbeddingSpace("space-1", "test", "model", "1", 3, "cosine");
    private static final Instant T0 = Instant.parse("2026-12-03T00:00:00Z");

    /** Embeds everything as (1,0,0), so a record's score depends only on its own vector. */
    private static final class UnitProvider implements MultimodalEmbeddingProvider {
        @Override public String id() { return "test"; }
        @Override public EmbeddingCapabilities capabilities() {
            return new EmbeddingCapabilities("test", "model", "1", Set.of(MediaType.IMAGE, MediaType.TEXT),
                    Set.of(new EmbeddingPair(MediaType.TEXT, MediaType.IMAGE)), 4, true, false);
        }
        @Override public EmbeddingResponse embed(EmbeddingRequest request) {
            List<EmbeddingResult> results = new ArrayList<>();
            for (EmbeddingInput input : request.inputs()) {
                results.add(new EmbeddingResult(input.id(), new EmbeddingVector(SPACE, input.content().mediaType(), new float[]{1, 0, 0})));
            }
            return new EmbeddingResponse(results);
        }
    }

    private final DefaultCollectionCatalog catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
    private final InMemoryVectorStore vectors = new InMemoryVectorStore();
    private final InMemoryAssetIngestionLeaseStore leases = new InMemoryAssetIngestionLeaseStore();
    private final CollectionDescriptor collection = catalog.create(new CollectionDefinition(COLLECTION, "Photos", "", SPACE, Set.of(MediaType.IMAGE), Map.of()));
    private final MultimodalEmbeddingService embeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(new UnitProvider())));

    private void store(String vectorId, String assetId, String revision, float[] values, Long fencingToken) {
        Map<String, String> metadata = new LinkedHashMap<>();
        if (fencingToken != null) metadata = AssetIngestionLeaseMetadata.withFencingToken(metadata, fencingToken);
        Asset asset = new Asset(assetId, COLLECTION, "src", assetId + ".png", MediaType.IMAGE, URI.create("file:///" + assetId), Map.of("revision", revision));
        vectors.upsert(collection, new VectorRecord(vectorId, asset, new EmbeddingVector(SPACE, MediaType.IMAGE, values), metadata));
    }

    private List<SearchResult> search(VectorSearchService service) {
        return service.search(new SearchQuery(COLLECTION, List.of(new EmbeddingInput("q", new TextContent("anything"))), Set.of(MediaType.IMAGE), 10));
    }

    private static String revisionOf(List<SearchResult> results, String assetId) {
        return results.stream().filter(r -> r.asset().id().equals(assetId)).findFirst().orElseThrow().asset().metadata().get("revision");
    }

    @Test void aSearchServiceGivenTheLeaseStoreHidesRecordsWrittenUnderASupersededFencingToken() {
        // Worker w1 indexed asset-1 under fencing token 1, then w2 took over (token 2) and indexed the current version.
        var first = leases.acquire(COLLECTION, "asset-1", "w1", T0, Duration.ofMinutes(5)).orElseThrow();
        assertEquals(1, first.fencingToken());
        assertTrue(leases.release(first, T0));
        var second = leases.acquire(COLLECTION, "asset-1", "w2", T0, Duration.ofMinutes(5)).orElseThrow();
        assertEquals(2, second.fencingToken());

        store("asset-1#t1", "asset-1", "stale", new float[]{1, 0, 0}, 1L);        // would score 1.0: it wins unless filtered
        store("asset-1#t2", "asset-1", "current", new float[]{0.6f, 0.8f, 0}, 2L); // scores 0.6
        store("legacy#asset", "legacy", "legacy", new float[]{0.5f, 0.5f, 0.5f}, null); // never leased, no token

        var withoutLeases = new VectorSearchService("test", catalog, embeddings, vectors);
        assertEquals("stale", revisionOf(search(withoutLeases), "asset-1"), "control: without the lease store the stale record wins");

        var withLeases = new VectorSearchService("test", catalog, embeddings, vectors, null, new DenseVectorRetrievalStrategy(), null, null, leases);
        var results = search(withLeases);
        assertEquals("current", revisionOf(results, "asset-1"), "the stale record must be invisible, so the current one is returned");
        assertEquals("legacy", revisionOf(results, "legacy"), "an asset that was never leased keeps its legacy records visible");
        assertEquals(2, results.size());
    }

    @Test void aRecordWithoutATokenIsHiddenOnceItsAssetHasEverBeenLeased() {
        var lease = leases.acquire(COLLECTION, "asset-1", "w1", T0, Duration.ofMinutes(5)).orElseThrow();
        leases.release(lease, T0);
        store("asset-1#old", "asset-1", "unversioned", new float[]{1, 0, 0}, null);

        var service = new VectorSearchService("test", catalog, embeddings, vectors, null, new DenseVectorRetrievalStrategy(), null, null, leases);

        assertTrue(search(service).isEmpty(), "unversioned records are only trusted before the asset first acquires a lease");
    }

    @Test void theLeaseStoreIsOptionalAndTheOlderConstructorsKeepWorking() {
        store("a#1", "a", "plain", new float[]{1, 0, 0}, null);
        assertEquals(1, search(new VectorSearchService("test", catalog, embeddings, vectors)).size());
        assertEquals(1, search(new VectorSearchService("test", catalog, embeddings, vectors, null, new DenseVectorRetrievalStrategy(), null, null, null)).size());
    }
}
