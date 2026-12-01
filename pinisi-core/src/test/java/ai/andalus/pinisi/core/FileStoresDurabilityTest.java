package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FileStoresDurabilityTest {
    @TempDir Path dir;
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final EmbeddingSpace SPACE = new EmbeddingSpace("s", "p", "m", "1", 3, "cosine");

    private static CollectionDescriptor collection(String id, String name, Map<String, String> metadata) {
        return new CollectionDescriptor(new CollectionDefinition(id, name, "multi\nline = desc: \u00e9\u4e2d\\",
                SPACE, Set.of(MediaType.IMAGE, MediaType.VIDEO), metadata), T0, T0);
    }

    private static IngestionCheckpoint checkpoint(String id, long revision, IngestionCheckpointStatus status) {
        return new IngestionCheckpoint(id, "src", "col", "dir/\u00e9 key = 1.png",
                new SourceVersion(SourceVersionKind.ETAG, " leading and trailing "), "embed", null, status, revision,
                T0.plusSeconds(revision), status == IngestionCheckpointStatus.FAILED ? "boom: a=b\nsecond line" : null);
    }

    @Test void collectionsSurviveARestartWithEveryFieldIntact() {
        var original = collection("photos", "  Holiday: \"2026\"  ", Map.of("k = 1", " v with spaces ", "empty", "", "\u00fc", "\u4e2d"));
        assertTrue(new FileCollectionStore(dir).create(original));

        var reopened = new FileCollectionStore(dir);
        assertEquals(original, reopened.find("photos").orElseThrow());
        assertEquals(List.of(original), reopened.list());
    }

    @Test void checkpointsSurviveARestartWithEveryFieldIntact() {
        var failed = checkpoint("cp-failed", 3, IngestionCheckpointStatus.FAILED);
        var withCursor = new IngestionCheckpoint("cp-cursor", "src", "col", "k", new SourceVersion(SourceVersionKind.UNKNOWN, "v"),
                "embed", "cursor=7", IngestionCheckpointStatus.IN_PROGRESS, 0, T0, null);
        var first = new FileIngestionCheckpointStore(dir);
        assertTrue(first.create(failed));
        assertTrue(first.create(withCursor));

        var reopened = new FileIngestionCheckpointStore(dir);
        assertEquals(failed, reopened.find("cp-failed").orElseThrow());
        assertEquals(withCursor, reopened.find("cp-cursor").orElseThrow());
        assertEquals(2, reopened.listIncomplete().size());
    }

    @Test void aCorruptRecordFailsLoudlyNamingTheFileInsteadOfBeingIgnored() throws Exception {
        var store = new FileCollectionStore(dir);
        store.create(collection("photos", "Photos", Map.of()));
        try (var files = Files.list(dir)) {
            Path record = files.filter(p -> p.toString().endsWith(".properties")).findFirst().orElseThrow();
            Files.writeString(record, "id=photos\nname=Photos\n"); // truncated: required fields missing
        }
        var failure = assertThrows(IllegalStateException.class, store::list);
        assertTrue(failure.getMessage().contains("photos"), failure.getMessage());
    }

    @Test void leftoverTemporaryFilesFromACrashedWriterAreIgnoredAndCleanedUp() throws Exception {
        var store = new FileIngestionCheckpointStore(dir);
        store.create(checkpoint("cp", 0, IngestionCheckpointStatus.IN_PROGRESS));
        Files.writeString(dir.resolve(".record-123.tmp"), "half written garbage");

        assertEquals(1, store.listIncomplete().size(), "a temp file is never mistaken for a record");

        new FileIngestionCheckpointStore(dir); // reopening is a safe moment to clean up
        assertFalse(Files.exists(dir.resolve(".record-123.tmp")));
        assertEquals(1, new FileIngestionCheckpointStore(dir).listIncomplete().size());
    }

    @Test void onlyOneOfManyConcurrentCompareAndSetWritersWinsEvenAcrossStoreInstances() throws Exception {
        var seed = checkpoint("cp", 0, IngestionCheckpointStatus.IN_PROGRESS);
        assertTrue(new FileIngestionCheckpointStore(dir).create(seed));
        int writers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        try {
            List<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < writers; i++) {
                final int n = i;
                futures.add(pool.submit(() -> {
                    var store = new FileIngestionCheckpointStore(dir); // separate instance per writer
                    start.await();
                    var next = new IngestionCheckpoint(seed.id(), seed.sourceId(), seed.collectionId(), seed.sourceKey(),
                            seed.sourceVersion(), "writer-" + n, null, IngestionCheckpointStatus.IN_PROGRESS, 1, T0.plusSeconds(1), null);
                    if (store.replace(seed, next)) wins.incrementAndGet();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, wins.get(), "compare-and-set must have exactly one winner");
        assertEquals(1, new FileIngestionCheckpointStore(dir).find("cp").orElseThrow().revision());
    }

    @Test void onlyOneOfManyConcurrentCreatorsOfTheSameCollectionWins() throws Exception {
        int creators = 8;
        ExecutorService pool = Executors.newFixedThreadPool(creators);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        try {
            List<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < creators; i++) {
                final int n = i;
                futures.add(pool.submit(() -> {
                    var store = new FileCollectionStore(dir);
                    start.await();
                    if (store.create(collection("same", "creator-" + n, Map.of()))) wins.incrementAndGet();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, wins.get());
        assertEquals(1, new FileCollectionStore(dir).list().size());
    }

    @Test void replacingACollectionWithAnotherIdIsRejected() {
        var store = new FileCollectionStore(dir);
        var a = collection("a", "A", Map.of());
        store.create(a);
        assertThrows(IllegalArgumentException.class, () -> store.replace(a, collection("b", "B", Map.of())));
    }
}
