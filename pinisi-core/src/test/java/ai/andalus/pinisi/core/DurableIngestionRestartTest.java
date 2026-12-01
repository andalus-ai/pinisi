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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
