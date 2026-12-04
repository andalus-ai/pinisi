package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.EmbeddingExecutor;
import ai.andalus.pinisi.spi.RetrievalContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the persisted lease/lifecycle fences across independently constructed
 * workers and retrieval components, without sleeps or process-local shared state.
 */
class CrossInstanceIngestionFencingTest {
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("shared", "test", "model", "1", 3, "cosine");
    private static final CollectionDescriptor COLLECTION = new CollectionDescriptor(
            new CollectionDefinition("videos", "Videos", "", SPACE, Set.of(MediaType.VIDEO), Map.of()),
            Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));

    @TempDir Path temp;

    @Test void takeoverFencesStaleWorkerAndLifecycleTombstoneHidesPriorGeneration() {
        Instant start = Instant.parse("2026-12-04T10:00:00Z");
        var workerAStore = new FileAssetIngestionLeaseStore(temp.resolve("leases"));
        var workerBStore = new FileAssetIngestionLeaseStore(temp.resolve("leases"));
        var readerLeases = new FileAssetIngestionLeaseStore(temp.resolve("leases"));
        var lifecycleWriter = new FileAssetLifecycleStore(temp.resolve("lifecycles"));
        var readerLifecycles = new FileAssetLifecycleStore(temp.resolve("lifecycles"));
        var vectors = new InMemoryVectorStore();
        Asset asset = new Asset("asset-1", COLLECTION.id(), "source-1", "video.mp4",
                MediaType.VIDEO, URI.create("file:///video.mp4"), Map.of());

        AssetLifecycle active0 = new AssetLifecycle(COLLECTION.id(), asset.id(), asset.sourceId(),
                asset.sourceKey(), 0, 0, AssetLifecycleStatus.ACTIVE, start);
        assertTrue(lifecycleWriter.create(active0));

        // Worker A acquires token 1. A separate store instance sees the same durable claim.
        AssetIngestionLease leaseA = workerAStore.acquire(COLLECTION.id(), asset.id(), "worker-a",
                start, Duration.ofMinutes(5)).orElseThrow();
        assertEquals(leaseA, workerBStore.find(COLLECTION.id(), asset.id()).orElseThrow());
        vectors.upsert(COLLECTION, record(asset, "worker-a", leaseA.fencingToken(), 0,
                new float[]{1.0f, 0.0f, 0.0f}));

        // Controlled clock advance expires A. Worker B takes over with a strictly newer token.
        Instant takeover = start.plus(Duration.ofMinutes(5)).plusMillis(1);
        AssetIngestionLease leaseB = workerBStore.acquire(COLLECTION.id(), asset.id(), "worker-b",
                takeover, Duration.ofMinutes(5)).orElseThrow();
        assertTrue(leaseB.fencingToken() > leaseA.fencingToken());
        assertTrue(workerAStore.renew(leaseA, takeover, Duration.ofMinutes(5)).isEmpty());
        vectors.upsert(COLLECTION, record(asset, "worker-b", leaseB.fencingToken(), 0,
                new float[]{0.95f, 0.05f, 0.0f}));

        // Retrieval uses independent durable-store instances and sees only B's fence.
        assertEquals(List.of("worker-b"), search(vectors, readerLeases, readerLifecycles));

        // Tombstoning advances the lifecycle generation; all records from generation 0 disappear.
        AssetLifecycle tombstoned = transition(lifecycleWriter, active0,
                AssetLifecycleStatus.TOMBSTONED, takeover.plusSeconds(1));
        assertEquals(List.of(), search(vectors, readerLeases, readerLifecycles));

        // Reappearance advances generation again. A released old lease cannot be renewed;
        // the next owner gets token 3 and only its generation-2 record is visible.
        assertTrue(workerBStore.release(leaseB, takeover.plusSeconds(2)));
        AssetLifecycle active2 = transition(lifecycleWriter, tombstoned,
                AssetLifecycleStatus.ACTIVE, takeover.plusSeconds(3));
        AssetIngestionLease leaseC = workerAStore.acquire(COLLECTION.id(), asset.id(), "worker-c",
                takeover.plusSeconds(4), Duration.ofMinutes(5)).orElseThrow();
        assertTrue(leaseC.fencingToken() > leaseB.fencingToken());
        vectors.upsert(COLLECTION, record(asset, "worker-c", leaseC.fencingToken(),
                active2.generation(), new float[]{0.9f, 0.1f, 0.0f}));
        assertEquals(List.of("worker-c"), search(vectors, readerLeases, readerLifecycles));

        // A stale worker cannot release the successor's claim or mutate its durable fence.
        assertFalse(workerBStore.release(leaseB, takeover.plusSeconds(5)));
        assertEquals(leaseC, readerLeases.find(COLLECTION.id(), asset.id()).orElseThrow());
        assertEquals(List.of("worker-c"), search(vectors, readerLeases, readerLifecycles));
    }

    private static AssetLifecycle transition(FileAssetLifecycleStore store, AssetLifecycle expected,
            AssetLifecycleStatus status, Instant at) {
        AssetLifecycle next = new AssetLifecycle(expected.collectionId(), expected.assetId(),
                expected.sourceId(), expected.sourceKey(), expected.generation() + 1,
                expected.revision() + 1, status, at);
        assertTrue(store.replace(expected, next));
        return next;
    }

    private static VectorRecord record(Asset asset, String owner, long token, long generation, float[] values) {
        Map<String, String> metadata = AssetLifecycleMetadata.withGeneration(Map.of("worker", owner), generation);
        metadata = AssetIngestionLeaseMetadata.withFencingToken(metadata, token);
        return new VectorRecord(owner + "-vector", asset,
                new EmbeddingVector(SPACE, MediaType.VIDEO, values), metadata);
    }

    private static List<String> search(InMemoryVectorStore vectors, FileAssetIngestionLeaseStore leases,
                                       FileAssetLifecycleStore lifecycles) {
        SearchQuery query = new SearchQuery(COLLECTION.id(),
                List.of(new EmbeddingInput("query", new TextContent("a video"))),
                Set.of(MediaType.VIDEO), Map.of(), 0, 10, ResultGranularity.ASSET);
        RetrievalContext context = new RetrievalContext("test", COLLECTION, query, embeddings(),
                vectors, null, null, lifecycles, leases);
        return new DenseVectorRetrievalStrategy().retrieve(context).stream()
                .map(result -> result.asset().metadata().getOrDefault("unused", "worker"))
                .map(ignored -> vectors.snapshot().stream()
                        .filter(record -> record.asset().id().equals("asset-1"))
                        .filter(record -> record.metadata().get("pinisi.ingestion.fencing-token")
                                .equals(Long.toString(leases.find(COLLECTION.id(), "asset-1")
                                        .orElseThrow().fencingToken())))
                        .filter(record -> record.lifecycleGeneration()
                                == lifecycles.find(COLLECTION.id(), "asset-1").orElseThrow().generation())
                        .findFirst().orElseThrow().metadata().get("worker"))
                .toList();
    }

    private static EmbeddingExecutor embeddings() {
        return new EmbeddingExecutor() {
            @Override public boolean supportsPair(String provider, MediaType query, MediaType target) {
                return "test".equals(provider) && query == MediaType.TEXT && target == MediaType.VIDEO;
            }
            @Override public EmbeddingResponse embed(String provider, EmbeddingRequest request) {
                return new EmbeddingResponse(List.of(new EmbeddingResult("query",
                        new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 0, 0}))));
            }
        };
    }
}
