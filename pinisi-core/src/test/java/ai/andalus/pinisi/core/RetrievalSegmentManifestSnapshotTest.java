package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class RetrievalSegmentManifestSnapshotTest {
    @Test void holdsOneManifestRevisionForTheSameAssetAcrossHybridLegs() {
        var delegate = new InMemorySegmentManifestStore();
        var v1 = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v1");
        var v2 = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v2");
        var initial = new SegmentManifest("collection", "asset", "source", "key", 0,
                v1, Set.of("old-vector"), Set.of("old-lexical"), null, Set.of(), Set.of(),
                Set.of(), Set.of(), Instant.parse("2026-01-01T00:00:00Z"));
        var replacement = new SegmentManifest("collection", "asset", "source", "key", 1,
                v2, Set.of("new-vector"), Set.of("new-lexical"), null, Set.of(), Set.of(),
                Set.of("old-vector"), Set.of("old-lexical"), initial.updatedAt().plusSeconds(1));
        assertTrue(delegate.create(initial));
        var snapshot = new RetrievalSegmentManifestSnapshot(delegate);

        assertEquals(initial, snapshot.find("collection", "asset").orElseThrow());
        assertTrue(delegate.replace(initial, replacement));

        assertEquals(initial, snapshot.find("collection", "asset").orElseThrow(),
                "dense and lexical legs reuse the same per-asset manifest revision");
        assertEquals(replacement, delegate.find("collection", "asset").orElseThrow(),
                "the underlying store has promoted the next generation");
    }
}
