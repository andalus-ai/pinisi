package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.core.IngestionServiceTest.DelegatingCheckpointStore;
import ai.andalus.pinisi.core.IngestionServiceTest.FakeProvider;
import ai.andalus.pinisi.core.IngestionServiceTest.FakeSource;
import ai.andalus.pinisi.core.IngestionServiceTest.TickingClock;
import ai.andalus.pinisi.spi.IngestionCheckpointStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static ai.andalus.pinisi.core.IngestionServiceTest.COLLECTION;
import static ai.andalus.pinisi.core.IngestionServiceTest.SPACE;
import static org.junit.jupiter.api.Assertions.*;

/** Every "restart" here discards all objects and reopens the stores from disk only. */
class DurableIngestionRestartTest {
    @TempDir Path root;
    private final FakeSource source = new FakeSource("fake");
    private final List<FileVectorStore> opened = new ArrayList<>();

    @AfterEach void closeAll() { opened.forEach(FileVectorStore::close); }

    /** One "process": fresh objects over the same directories. */
    private final class Process {
        final FakeProvider provider = new FakeProvider();
        final FileVectorStore vectors = new FileVectorStore(root.resolve("vectors"));
        final DefaultCollectionCatalog catalog = new DefaultCollectionCatalog(new FileCollectionStore(root.resolve("collections")));
        final FileIngestionCheckpointStore checkpoints = new FileIngestionCheckpointStore(root.resolve("checkpoints"));
        Process() { opened.add(vectors); }

        IngestionService service(IngestionCheckpointStore store) {
            var embeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
            return new IngestionService("test", catalog, embeddings, vectors, null, store, new TickingClock());
        }
        IngestionService service() { return service(checkpoints); }
        CollectionDescriptor collection() { return catalog.find(COLLECTION).orElseThrow(); }
        void shutdown() { vectors.close(); }
    }

    private void seed(int count) {
        for (int i = 1; i <= count; i++) source.put("img-" + i + ".png", new byte[]{(byte) i, 2, 3}, "v1");
    }

    private static CollectionDefinition definition() {
        return new CollectionDefinition(COLLECTION, "Photos", "", SPACE, Set.of(MediaType.IMAGE), Map.of());
    }

    @Test void aRestartedProcessKeepsTheIndexAndDoesNoRepeatedWork() throws Exception {
        seed(3);
        var first = new Process();
        first.catalog.create(definition());
        assertEquals(3, first.service().ingest(COLLECTION, source).indexed());
        first.shutdown();

        var second = new Process();
        var report = second.service().ingest(COLLECTION, source);

        assertEquals(3, report.unchanged());
        assertEquals(0, report.indexed());
        assertEquals(0, second.provider.embedCalls.get(), "a restart must not re-embed anything");
        assertEquals(3, second.vectors.count(COLLECTION), "the index itself survived");
        var hits = second.vectors.search(second.collection(), new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 2, 3}), 10);
        assertEquals(3, hits.size());
    }

    @Test void changesAndDeletionsMadeWhileTheProcessWasDownAreReconciledAfterRestart() throws Exception {
        seed(3);
        var first = new Process();
        first.catalog.create(definition());
        first.service().ingest(COLLECTION, source);
        first.shutdown();

        source.put("img-2.png", new byte[]{9, 9, 9}, "v2");
        source.remove("img-3.png");
        var second = new Process();
        var report = second.service().ingest(COLLECTION, source);
        second.shutdown();

        assertEquals(1, report.indexed());
        assertEquals(1, report.unchanged());
        assertEquals(1, report.removed());
        var third = new Process();
        assertEquals(2, third.vectors.count(COLLECTION));
        assertEquals(2, third.checkpoints.listByCollection(COLLECTION).size());
        assertEquals(0, third.service().ingest(COLLECTION, source).indexed());
    }

    @Test void aCrashBetweenTheVectorWriteAndTheCheckpointIsRepairedWithoutDuplicates() throws Exception {
        seed(1);
        var first = new Process();
        first.catalog.create(definition());
        // The process dies right after the vector is durable but before the checkpoint says COMPLETED.
        var dyingStore = new DelegatingCheckpointStore(first.checkpoints) {
            @Override public boolean replace(IngestionCheckpoint expected, IngestionCheckpoint replacement) {
                if (replacement.status() == IngestionCheckpointStatus.COMPLETED) throw new IllegalStateException("power cut");
                return super.replace(expected, replacement);
            }
        };
        var crashed = first.service(dyingStore).ingest(COLLECTION, source);
        assertEquals(1, crashed.failed());
        assertEquals(1, first.vectors.count(COLLECTION), "the vector reached the disk");
        first.shutdown();

        var second = new Process();
        assertEquals(1, second.checkpoints.listIncomplete().size(), "the checkpoint never reached COMPLETED");
        var report = second.service().ingest(COLLECTION, source);

        assertEquals(1, report.indexed(), "the object is processed again...");
        assertEquals(1, second.vectors.count(COLLECTION), "...but overwrites its vector instead of duplicating it");
        assertTrue(second.checkpoints.listIncomplete().isEmpty());
    }

    @Test void tombstoneCleanupResumesAfterRestartWhenCheckpointRetirementWasInterrupted() throws Exception {
        var definition = new CollectionDefinition(COLLECTION, "Videos", "", SPACE,
                Set.of(MediaType.VIDEO), Map.of());
        var firstCatalog = new DefaultCollectionCatalog(new FileCollectionStore(root.resolve("collections")));
        var collection = firstCatalog.create(definition);
        var firstVectors = new FileVectorStore(root.resolve("vectors"));
        var firstCheckpoints = new FileIngestionCheckpointStore(root.resolve("checkpoints"));
        var firstManifests = new FileSegmentManifestStore(root.resolve("manifests"));
        String sourceKey = "video.mp4";
        String assetId = IngestionService.assetId(COLLECTION, "fake", sourceKey);
        var version = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v1");
        var checkpoint = new IngestionCheckpoint(
                SegmentIngestionService.segmentCheckpointId(COLLECTION, "fake", sourceKey, version),
                "fake", COLLECTION, sourceKey, version, "segment-indexed", null,
                IngestionCheckpointStatus.COMPLETED, 0, Instant.parse("2026-06-01T00:00:00Z"), null);
        assertTrue(firstCheckpoints.create(checkpoint));

        Asset video = new Asset(assetId, COLLECTION, "fake", sourceKey, MediaType.VIDEO,
                java.net.URI.create("memory:///video.mp4"), Map.of());
        MediaSegment transcript = new MediaSegment("transcript-0", assetId, MediaType.TEXT,
                new TimeRangePosition(0, 1_000), Map.of());
        firstVectors.upsert(collection, new VectorRecord("video-transcript-1", video, transcript,
                new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 2, 3}), Map.of()));
        assertTrue(firstManifests.create(new SegmentManifest(COLLECTION, assetId, "fake", sourceKey, 0,
                version, Set.of("video-transcript-1"), Set.of(), null, Set.of(), Set.of(),
                Set.of(), Set.of(), Instant.parse("2026-06-01T00:00:00Z"))));

        var failingCheckpoints = new DelegatingCheckpointStore(firstCheckpoints) {
            @Override public boolean delete(IngestionCheckpoint expected) {
                throw new IllegalStateException("simulated process loss before checkpoint retirement");
            }
        };
        var firstEmbeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(new FakeProvider())));
        var firstService = new IngestionService("test", firstCatalog, firstEmbeddings, firstVectors, null,
                failingCheckpoints, new TickingClock(), MediaProcessingService.defaults(), firstManifests);

        var interrupted = firstService.ingest(COLLECTION, source);
        assertEquals(1, interrupted.failed());
        assertEquals(0, firstVectors.count(COLLECTION), "vector deletion was durable before interruption");
        assertTrue(firstManifests.find(COLLECTION, assetId).isEmpty(), "manifest deletion was durable before interruption");
        assertEquals(1, firstCheckpoints.listByCollection(COLLECTION).size(),
                "the segment checkpoint remains the durable retry handle");
        firstVectors.close();

        var secondCatalog = new DefaultCollectionCatalog(new FileCollectionStore(root.resolve("collections")));
        var secondVectors = new FileVectorStore(root.resolve("vectors"));
        var secondCheckpoints = new FileIngestionCheckpointStore(root.resolve("checkpoints"));
        var secondManifests = new FileSegmentManifestStore(root.resolve("manifests"));
        try {
            var secondEmbeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(new FakeProvider())));
            var recovered = new IngestionService("test", secondCatalog, secondEmbeddings, secondVectors, null,
                    secondCheckpoints, new TickingClock(), MediaProcessingService.defaults(), secondManifests)
                    .ingest(COLLECTION, source);

            assertEquals(1, recovered.removed(), "restart resumes tombstone reconciliation from durable checkpoint state");
            assertEquals(0, secondVectors.count(COLLECTION));
            assertTrue(secondManifests.find(COLLECTION, assetId).isEmpty());
            assertTrue(secondCheckpoints.listByCollection(COLLECTION).isEmpty());
        } finally {
            secondVectors.close();
        }
    }

    @Test void tombstoneCleanupResumesAfterRestartWhenOnlySomeCheckpointsWereRetired() throws Exception {
        var definition = new CollectionDefinition(COLLECTION, "Videos", "", SPACE,
                Set.of(MediaType.VIDEO), Map.of());
        var firstCatalog = new DefaultCollectionCatalog(new FileCollectionStore(root.resolve("collections")));
        var collection = firstCatalog.create(definition);
        var firstVectors = new FileVectorStore(root.resolve("vectors"));
        var firstCheckpoints = new FileIngestionCheckpointStore(root.resolve("checkpoints"));
        var firstManifests = new FileSegmentManifestStore(root.resolve("manifests"));
        String sourceKey = "video.mp4";
        String assetId = IngestionService.assetId(COLLECTION, "fake", sourceKey);
        var version = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v1");
        Instant indexedAt = Instant.parse("2026-06-01T00:00:00Z");

        var assetCheckpoint = new IngestionCheckpoint(
                IngestionService.checkpointId(COLLECTION, "fake", sourceKey, version),
                "fake", COLLECTION, sourceKey, version, "indexed", null,
                IngestionCheckpointStatus.COMPLETED, 0, indexedAt, null);
        var segmentCheckpoint = new IngestionCheckpoint(
                SegmentIngestionService.segmentCheckpointId(COLLECTION, "fake", sourceKey, version),
                "fake", COLLECTION, sourceKey, version, "segment-indexed", null,
                IngestionCheckpointStatus.COMPLETED, 0, indexedAt, null);
        assertTrue(firstCheckpoints.create(assetCheckpoint));
        assertTrue(firstCheckpoints.create(segmentCheckpoint));

        Asset video = new Asset(assetId, COLLECTION, "fake", sourceKey, MediaType.VIDEO,
                java.net.URI.create("memory:///video.mp4"), Map.of());
        MediaSegment transcript = new MediaSegment("transcript-0", assetId, MediaType.TEXT,
                new TimeRangePosition(0, 1_000), Map.of());
        firstVectors.upsert(collection, new VectorRecord("video-transcript-1", video, transcript,
                new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 2, 3}), Map.of()));
        assertTrue(firstManifests.create(new SegmentManifest(COLLECTION, assetId, "fake", sourceKey, 0,
                version, Set.of("video-transcript-1"), Set.of(), null, Set.of(), Set.of(),
                Set.of(), Set.of(), indexedAt)));

        var successfulDeletes = new AtomicInteger();
        var interruptedCheckpoints = new DelegatingCheckpointStore(firstCheckpoints) {
            @Override public boolean delete(IngestionCheckpoint expected) {
                if (successfulDeletes.incrementAndGet() == 2) {
                    throw new IllegalStateException("simulated process loss after partial checkpoint retirement");
                }
                return super.delete(expected);
            }
        };
        var firstEmbeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(new FakeProvider())));
        var firstService = new IngestionService("test", firstCatalog, firstEmbeddings, firstVectors, null,
                interruptedCheckpoints, new TickingClock(), MediaProcessingService.defaults(), firstManifests);

        var interrupted = firstService.ingest(COLLECTION, source);
        assertEquals(1, interrupted.failed());
        assertEquals(0, firstVectors.count(COLLECTION), "index cleanup completed before checkpoint retirement");
        assertTrue(firstManifests.find(COLLECTION, assetId).isEmpty());
        assertEquals(1, firstCheckpoints.listByCollection(COLLECTION).size(),
                "one checkpoint was retired and the other remains as the recovery handle");
        firstVectors.close();

        var secondCatalog = new DefaultCollectionCatalog(new FileCollectionStore(root.resolve("collections")));
        var secondVectors = new FileVectorStore(root.resolve("vectors"));
        var secondCheckpoints = new FileIngestionCheckpointStore(root.resolve("checkpoints"));
        var secondManifests = new FileSegmentManifestStore(root.resolve("manifests"));
        try {
            var secondEmbeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(new FakeProvider())));
            var recovered = new IngestionService("test", secondCatalog, secondEmbeddings, secondVectors, null,
                    secondCheckpoints, new TickingClock(), MediaProcessingService.defaults(), secondManifests)
                    .ingest(COLLECTION, source);

            assertEquals(1, recovered.removed(), "restart resumes from whichever workflow checkpoint survived");
            assertEquals(0, secondVectors.count(COLLECTION));
            assertTrue(secondManifests.find(COLLECTION, assetId).isEmpty());
            assertTrue(secondCheckpoints.listByCollection(COLLECTION).isEmpty());
        } finally {
            secondVectors.close();
        }
    }

    @Test void deletingACollectionLeavesNothingBehindOnDisk() throws Exception {
        seed(2);
        var first = new Process();
        first.catalog.create(definition());
        first.service().ingest(COLLECTION, source);
        var coordinator = new DefaultCollectionLifecycleCoordinator(first.catalog,
                List.of(first.vectors, new CheckpointCollectionData(first.checkpoints)),
                new FileCollectionDeletionJournal(root.resolve("journal")));
        assertTrue(coordinator.deleteCollection(COLLECTION));
        first.shutdown();

        var second = new Process();
        assertTrue(second.catalog.find(COLLECTION).isEmpty());
        assertEquals(0, second.vectors.count(COLLECTION));
        assertTrue(second.checkpoints.listByCollection(COLLECTION).isEmpty());
        second.catalog.create(definition());
        assertEquals(2, second.service().ingest(COLLECTION, source).indexed(), "a recreated collection starts empty");
    }
}
