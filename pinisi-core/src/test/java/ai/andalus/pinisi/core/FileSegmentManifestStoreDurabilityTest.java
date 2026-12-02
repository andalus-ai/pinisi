package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class FileSegmentManifestStoreDurabilityTest {
    @TempDir Path directory;

    @Test void persistsAllGenerationSetsAcrossStoreRestart() {
        var store = new FileSegmentManifestStore(directory);
        var active = new SourceVersion(SourceVersionKind.ETAG, "old=version");
        var pending = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "new\nversion");
        var manifest = new SegmentManifest("collection", "asset", "source", "key", 0,
                active, Set.of("v-1", "v-2"), Set.of("l-1"), pending,
                Set.of("v-3"), Set.of("l-2"), Set.of("v-0"), Set.of("l-0"),
                Instant.parse("2026-01-01T00:00:00Z"));
        assertTrue(store.create(manifest));
        var reopened = new FileSegmentManifestStore(directory);
        assertEquals(manifest, reopened.find("collection", "asset").orElseThrow());
    }

    @Test void compareAndSetAndCollectionDeletionAreDurableAndIdempotent() {
        var store = new FileSegmentManifestStore(directory);
        var initial = new SegmentManifest("collection", "asset", "source", "key", 0,
                null, Set.of(), Set.of(), new SourceVersion(SourceVersionKind.UNKNOWN, "v1"),
                Set.of(), Set.of(), Set.of(), Set.of(), Instant.parse("2026-01-01T00:00:00Z"));
        assertTrue(store.create(initial));
        var next = new SegmentManifest("collection", "asset", "source", "key", 1,
                null, Set.of(), Set.of(), initial.pendingVersion(), Set.of("vector"), Set.of(),
                Set.of(), Set.of(), initial.updatedAt().plusSeconds(1));
        assertTrue(new FileSegmentManifestStore(directory).replace(initial, next));
        assertFalse(store.replace(initial, next));
        assertEquals(next, store.find("collection", "asset").orElseThrow());
        assertEquals(1, store.deleteCollection("collection"));
        assertEquals(0, store.deleteCollection("collection"));
        assertTrue(store.find("collection", "asset").isEmpty());
    }
}
