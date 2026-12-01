package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class FileVectorStoreDurabilityTest {
    private static final EmbeddingSpace SPACE = new EmbeddingSpace("space-1", "test", "model", "1", 3, "cosine");
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final CollectionDescriptor COLLECTION = new CollectionDescriptor(new CollectionDefinition(
            "media", "Media", "", SPACE, Set.of(MediaType.IMAGE, MediaType.VIDEO), Map.of()), T0, T0);

    @TempDir Path dir;
    private final List<FileVectorStore> opened = new ArrayList<>();

    private FileVectorStore open() { var s = new FileVectorStore(dir); opened.add(s); return s; }
    @AfterEach void closeAll() { opened.forEach(FileVectorStore::close); }

    private static Asset asset(String id, MediaType type) {
        return new Asset(id, "media", "src", "dir/" + id + ".bin", type, URI.create("file:///data/" + id), Map.of("k", "v"));
    }
    private static VectorRecord image(String id, float x, float y, float z) {
        return new VectorRecord(id, asset("asset-" + id, MediaType.IMAGE),
                new EmbeddingVector(SPACE, MediaType.IMAGE, new float[]{x, y, z}), Map.of("note", "caf\u00e9 \u4e2d\u6587"));
    }
    private static EmbeddingVector query(float x, float y, float z) { return new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{x, y, z}); }
    private Path log() { return dir.resolve("vectors.log"); }

    private static void assertSame(VectorRecord expected, VectorRecord actual) {
        assertEquals(expected.id(), actual.id());
        assertEquals(expected.asset(), actual.asset());
        assertEquals(expected.segment(), actual.segment());
        assertEquals(expected.metadata(), actual.metadata());
        assertEquals(expected.embedding().space(), actual.embedding().space());
        assertEquals(expected.embedding().modality(), actual.embedding().modality());
        assertArrayEquals(expected.embedding().values(), actual.embedding().values());
    }

    @Test void everythingSurvivesARestartIncludingSegmentsAndUnicode() {
        var video = asset("video-1", MediaType.VIDEO);
        var timed = new VectorRecord("timed", video, new MediaSegment("shot-1", "video-1", MediaType.TEXT,
                new TimeRangePosition(1_000, 4_500), Map.of("caption", "opening \u00e9")),
                new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{0, 1, 0}), Map.of());
        var paged = new VectorRecord("paged", video, new MediaSegment("p-2", "video-1", MediaType.TEXT,
                new OrdinalRangePosition(OrdinalRangePosition.Unit.PAGE, 2, 3), Map.of()),
                new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{0, 0, 1}), Map.of());
        var plain = image("img", 1, 0, 0);
        try (var store = new FileVectorStore(dir)) {
            store.upsertAll(COLLECTION, List.of(plain, timed, paged));
        }

        try (var reopened = new FileVectorStore(dir)) {
            assertEquals(3, reopened.count("media"));
            var all = reopened.search(COLLECTION, query(1, 1, 1), 10);
            assertEquals(3, all.size());
            for (VectorRecord expected : List.of(plain, timed, paged)) {
                assertSame(expected, all.stream().map(VectorMatch::record)
                        .filter(r -> r.id().equals(expected.id())).findFirst().orElseThrow());
            }
            assertEquals("img", reopened.search(COLLECTION, query(1, 0, 0), MediaType.IMAGE, 1).getFirst().record().id());
            assertEquals(Map.of("caption", "opening \u00e9"), reopened.search(COLLECTION, query(0, 1, 0), MediaType.VIDEO,
                    Map.of("caption", "opening \u00e9"), 0, 5).getFirst().record().segment().orElseThrow().metadata());
        }
    }

    @Test void deletionsAreReplayedToo() {
        try (var store = new FileVectorStore(dir)) {
            store.upsertAll(COLLECTION, List.of(image("a", 1, 0, 0), image("b", 0, 1, 0), image("c", 0, 0, 1)));
            assertTrue(store.delete("media", "a"));
            assertEquals(1, store.deleteAsset("media", "asset-b"));
            assertFalse(store.delete("media", "a"), "deleting twice is a no-op");
            assertEquals(0, store.deleteAsset("media", "asset-b"));
        }
        try (var reopened = new FileVectorStore(dir)) {
            assertEquals(1, reopened.count("media"));
            assertEquals("c", reopened.search(COLLECTION, query(0, 0, 1), 5).getFirst().record().id());
            assertEquals(1, reopened.deleteCollection("media"));
            assertEquals(0, reopened.deleteCollection("media"));
        }
        try (var again = new FileVectorStore(dir)) {
            assertEquals(0, again.count("media"));
        }
    }

    @Test void noOpDeletesAreNotLogged() throws Exception {
        try (var store = new FileVectorStore(dir)) {
            store.upsert(COLLECTION, image("a", 1, 0, 0));
            long before = Files.size(log());
            store.delete("media", "missing");
            store.deleteAsset("media", "missing");
            store.deleteCollection("another");
            assertEquals(before, Files.size(log()));
        }
    }

    @Test void aRejectedBatchIsNeverWrittenToTheLog() throws Exception {
        long headerOnly;
        try (var store = new FileVectorStore(dir)) {
            headerOnly = Files.size(log());
            var wrongSpace = new VectorRecord("bad", asset("asset-bad", MediaType.IMAGE), new EmbeddingVector(
                    new EmbeddingSpace("other", "test", "model", "1", 3, "cosine"), MediaType.IMAGE, new float[]{1, 0, 0}), Map.of());
            assertThrows(EmbeddingSpaceMismatchException.class,
                    () -> store.upsertAll(COLLECTION, List.of(image("ok", 1, 0, 0), wrongSpace)));
            assertEquals(headerOnly, Files.size(log()), "nothing of a failed batch may reach the log");
        }
        try (var reopened = new FileVectorStore(dir)) {
            assertEquals(0, reopened.count("media"), "and replay must not resurrect any of it");
        }
    }

    // ---- crash recovery ------------------------------------------------------------------------

    private void writeTwoEntries() {
        try (var store = new FileVectorStore(dir)) {
            store.upsert(COLLECTION, image("first", 1, 0, 0));
            store.upsert(COLLECTION, image("second", 0, 1, 0));
        }
    }

    private void append(byte[] bytes) throws IOException {
        try (var out = new java.io.FileOutputStream(log().toFile(), true)) { out.write(bytes); }
    }

    private void assertRecoversBothEntriesAndStaysWritable(long expectedTailBytes) {
        try (var recovered = new FileVectorStore(dir)) {
            assertEquals(expectedTailBytes, recovered.recoveredTailBytes());
            assertEquals(2, recovered.count("media"));
            recovered.upsert(COLLECTION, image("third", 0, 0, 1));
        }
        try (var again = new FileVectorStore(dir)) {
            assertEquals(0, again.recoveredTailBytes(), "the torn tail was truncated, not carried forward");
            assertEquals(3, again.count("media"), "a write after recovery must survive the next restart");
        }
    }

    @Test void aFrameCutOffInsideItsHeaderIsDiscarded() throws Exception {
        writeTwoEntries();
        append(new byte[]{0, 0, 0});
        assertRecoversBothEntriesAndStaysWritable(3);
    }

    @Test void anEntryWhosePayloadNeverFinishedWritingIsDiscarded() throws Exception {
        writeTwoEntries();
        append(new byte[]{0, 0, 1, 0, 1, 2, 3, 4, 9, 9, 9}); // claims 256 payload bytes, has 3
        assertRecoversBothEntriesAndStaysWritable(11);
    }

    @Test void aZeroFilledTailLeftByAFilesystemThatExtendedTheFileIsDiscarded() throws Exception {
        writeTwoEntries();
        append(new byte[100]);
        assertRecoversBothEntriesAndStaysWritable(100);
    }

    @Test void aFinalEntryWithAWrongChecksumIsTreatedAsTornAndDropped() throws Exception {
        writeTwoEntries();
        long secondEntry;
        try (var raf = new RandomAccessFile(log().toFile(), "rw")) {
            raf.seek(8);
            secondEntry = 8 + 8 + raf.readInt();
            raf.seek(secondEntry + 4);
            int crc = raf.readInt();
            raf.seek(secondEntry + 4);
            raf.writeInt(crc ^ 0xFF);
        }
        try (var recovered = new FileVectorStore(dir)) {
            assertTrue(recovered.recoveredTailBytes() > 0);
            assertEquals(1, recovered.count("media"), "only the entry that never fully reached the disk is lost");
            assertEquals("first", recovered.search(COLLECTION, query(1, 0, 0), 5).getFirst().record().id());
        }
    }

    @Test void aDamagedEntryFollowedByValidDataIsCorruptionAndRefusesToOpen() throws Exception {
        writeTwoEntries();
        try (var raf = new RandomAccessFile(log().toFile(), "rw")) {
            raf.seek(8 + 8 + 20); // inside the FIRST entry's payload
            int b = raf.read();
            raf.seek(8 + 8 + 20);
            raf.write(b ^ 0xFF);
        }
        var failure = assertThrows(IllegalStateException.class, () -> new FileVectorStore(dir));
        assertTrue(failure.getMessage().contains("checksum"), failure.getMessage());
        assertTrue(failure.getMessage().contains("offset 8"), failure.getMessage());
        // A refused open must not leave the directory locked.
        Files.delete(log());
        try (var fresh = new FileVectorStore(dir)) { assertEquals(0, fresh.count("media")); }
    }

    @Test void aFileThatIsNotAPinisiLogIsRejectedRatherThanOverwritten() throws Exception {
        Files.writeString(log(), "this is somebody's notes file, not a vector log");
        var failure = assertThrows(IllegalStateException.class, () -> new FileVectorStore(dir));
        assertTrue(failure.getMessage().contains("Not a Pinisi vector log"), failure.getMessage());
        assertEquals("this is somebody's notes file, not a vector log", Files.readString(log()));
    }

    @Test void aLogFromANewerFormatVersionIsRejected() throws Exception {
        writeTwoEntries();
        try (var raf = new RandomAccessFile(log().toFile(), "rw")) { raf.seek(4); raf.writeInt(99); }
        var failure = assertThrows(IllegalStateException.class, () -> new FileVectorStore(dir));
        assertTrue(failure.getMessage().contains("Unsupported vector log version 99"), failure.getMessage());
    }

    // ---- ownership and maintenance -------------------------------------------------------------

    @Test void onlyOneStoreMayOwnADirectoryAtATime() {
        var first = open();
        assertThrows(IllegalStateException.class, () -> new FileVectorStore(dir));
        first.close();
        assertDoesNotThrow(() -> open());
    }

    @Test void aClosedStoreRefusesEveryOperation() {
        var store = open();
        store.close();
        store.close(); // idempotent
        assertThrows(IllegalStateException.class, () -> store.upsert(COLLECTION, image("a", 1, 0, 0)));
        assertThrows(IllegalStateException.class, () -> store.search(COLLECTION, query(1, 0, 0), 5));
        assertThrows(IllegalStateException.class, () -> store.count("media"));
    }

    @Test void compactionShrinksTheLogKeepsEveryLiveRecordAndSurvivesARestart() throws Exception {
        long grown, compacted;
        try (var store = new FileVectorStore(dir, false)) {
            for (int round = 0; round < 50; round++) {
                store.upsertAll(COLLECTION, List.of(image("a", round + 1, 0, 0), image("b", 0, round + 1, 0)));
            }
            store.delete("media", "b");
            grown = Files.size(log());
            store.compact();
            compacted = Files.size(log());
            assertEquals(1, store.count("media"));
            store.upsert(COLLECTION, image("after", 0, 0, 1)); // the reopened channel must be writable
        }
        assertTrue(compacted < grown / 10, "log should shrink hugely: " + grown + " -> " + compacted);
        try (var reopened = new FileVectorStore(dir)) {
            assertEquals(2, reopened.count("media"));
            var a = reopened.search(COLLECTION, query(1, 0, 0), 5).stream()
                    .filter(m -> m.record().id().equals("a")).findFirst().orElseThrow().record();
            assertArrayEquals(new float[]{50, 0, 0}, a.embedding().values(), "the LATEST version of a record survives");
        }
    }

    @Test void aMostlyDeadLogIsCompactedAutomaticallyOnOpen() throws Exception {
        long grown;
        try (var store = new FileVectorStore(dir, false)) {
            for (int i = 0; i < 1200; i++) store.upsert(COLLECTION, image("same", i % 7 + 1, 1, 1));
            grown = Files.size(log());
        }
        try (var reopened = new FileVectorStore(dir)) {
            assertEquals(1, reopened.count("media"));
        }
        assertTrue(Files.size(log()) < grown / 20, "open should have compacted: " + grown + " -> " + Files.size(log()));
    }
}
