package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.core.IngestionServiceTest.FakeProvider;
import ai.andalus.pinisi.core.IngestionServiceTest.FakeSource;
import ai.andalus.pinisi.core.IngestionServiceTest.TickingClock;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.andalus.pinisi.core.IngestionServiceTest.COLLECTION;
import static ai.andalus.pinisi.core.IngestionServiceTest.SPACE;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A worker that dies holds its lease until it expires (5 minutes). A restarted process uses new owner ids, so it cannot
 * take the lease over and would skip the asset as "contended". Whoever exclusively owns a single-node workspace can prove
 * every recorded holder is dead, and recovers by releasing them at startup.
 */
class AssetIngestionLeaseCrashRecoveryTest {
    private static final Instant CRASH_TIME = Instant.parse("2026-06-01T00:00:00Z");
    @TempDir Path dir;

    private final FakeSource source = new FakeSource("fake");
    private final FakeProvider provider = new FakeProvider();
    private final InMemoryVectorStore vectors = new InMemoryVectorStore();
    private final DefaultCollectionCatalog catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
    private final InMemoryIngestionCheckpointStore checkpoints = new InMemoryIngestionCheckpointStore();

    private IngestionService service(AssetIngestionLeaseStore leases) {
        catalog.find(COLLECTION).orElseGet(() -> catalog.create(new CollectionDefinition(COLLECTION, "Photos", "", SPACE, Set.of(MediaType.IMAGE), Map.of())));
        var embeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        return new IngestionService("test", catalog, embeddings, vectors, null, checkpoints, new TickingClock(),
                MediaProcessingService.defaults(), null, null, leases);
    }

    private static String assetId(String key) { return IngestionService.assetId(COLLECTION, "fake", key); }

    @Test void aLeaseLeftByACrashedWorkerBlocksItsAssetAndTheRunSaysSo() throws Exception {
        source.put("img-1.png", new byte[]{1, 2, 3}, "v1");
        var leases = new FileAssetIngestionLeaseStore(dir);
        var dead = leases.acquire(COLLECTION, assetId("img-1.png"), "process-that-died", CRASH_TIME, Duration.ofMinutes(5)).orElseThrow();

        var report = service(leases).ingest(COLLECTION, source);

        assertEquals(1, report.contended(), "the asset is held by someone who will never release it");
        assertEquals(0, report.indexed());
        assertEquals(0, vectors.count(COLLECTION));
        assertFalse(report.succeeded(), "a run that skipped an object must not call itself successful");
        assertEquals(dead, leases.find(COLLECTION, assetId("img-1.png")).orElseThrow(), "and the stale claim is untouched");
    }

    @Test void releasingEveryHeldLeaseAtStartupLetsTheAssetBeIngestedWithAMonotonicToken() throws Exception {
        source.put("img-1.png", new byte[]{1, 2, 3}, "v1");
        source.put("img-2.png", new byte[]{4, 5, 6}, "v1");
        var leases = new FileAssetIngestionLeaseStore(dir);
        var dead = leases.acquire(COLLECTION, assetId("img-1.png"), "process-that-died", CRASH_TIME, Duration.ofMinutes(5)).orElseThrow();

        assertEquals(1, leases.releaseAllHeld(CRASH_TIME.plusSeconds(30)));
        var report = service(leases).ingest(COLLECTION, source);

        assertEquals(2, report.indexed());
        assertEquals(0, report.contended());
        assertTrue(report.succeeded());
        var after = leases.find(COLLECTION, assetId("img-1.png")).orElseThrow();
        assertEquals(dead.fencingToken() + 1, after.fencingToken(), "fencing tokens never go backwards or repeat, even across a recovery");
        assertFalse(after.heldAt(CRASH_TIME.plusSeconds(60)), "and the new worker released it when it finished");
    }

    @Test void theSweepOnlyTouchesHeldLeasesKeepsTheirTokensAndIsIdempotent() throws Exception {
        var leases = new FileAssetIngestionLeaseStore(dir);
        var heldA = leases.acquire("col-a", "asset-1", "w1", CRASH_TIME, Duration.ofMinutes(5)).orElseThrow();
        var heldB = leases.acquire("col-b", "asset-2", "w2", CRASH_TIME, Duration.ofMinutes(5)).orElseThrow();
        var expired = leases.acquire("col-a", "asset-3", "w3", CRASH_TIME, Duration.ofSeconds(1)).orElseThrow();
        var finished = leases.acquire("col-a", "asset-4", "w4", CRASH_TIME, Duration.ofMinutes(5)).orElseThrow();
        assertTrue(leases.release(finished, CRASH_TIME));
        var untouched = leases.find("col-a", "asset-4").orElseThrow();
        Instant later = CRASH_TIME.plusSeconds(10);

        assertEquals(3, leases.releaseAllHeld(later), "two live holders and one whose lease already ran out, across two collections");
        assertEquals(0, leases.releaseAllHeld(later), "running it again changes nothing");

        for (var lease : List.of(heldA, heldB, expired)) {
            var now = leases.find(lease.collectionId(), lease.assetId()).orElseThrow();
            assertNull(now.ownerId(), "released");
            assertEquals(lease.fencingToken(), now.fencingToken(), "the token is retained so retrieval can still reject stale writes");
            assertEquals(lease.revision() + 1, now.revision());
        }
        assertEquals(untouched, leases.find("col-a", "asset-4").orElseThrow(), "an already-released lease is not rewritten");
        assertTrue(leases.acquire("col-a", "asset-1", "next", later, Duration.ofMinutes(5)).isPresent());
    }

    @Test void theInMemoryStoreOffersTheSameRecoveryForSymmetry() {
        var leases = new InMemoryAssetIngestionLeaseStore();
        var held = leases.acquire("c", "a", "w", CRASH_TIME, Duration.ofMinutes(5)).orElseThrow();
        assertEquals(1, leases.releaseAllHeld(CRASH_TIME));
        assertEquals(0, leases.releaseAllHeld(CRASH_TIME));
        assertEquals(held.fencingToken(), leases.find("c", "a").orElseThrow().fencingToken());
        assertTrue(leases.acquire("c", "a", "next", CRASH_TIME, Duration.ofMinutes(5)).isPresent());
    }

    @Test void aSweepSurvivesARestartOfTheStore() throws Exception {
        var first = new FileAssetIngestionLeaseStore(dir);
        first.acquire(COLLECTION, "asset-1", "w", CRASH_TIME, Duration.ofMinutes(5)).orElseThrow();
        assertEquals(1, first.releaseAllHeld(CRASH_TIME));
        var reopened = new FileAssetIngestionLeaseStore(dir);
        assertNull(reopened.find(COLLECTION, "asset-1").orElseThrow().ownerId());
    }
}
