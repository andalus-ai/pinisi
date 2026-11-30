package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.CollectionDeletionOperation;
import ai.andalus.pinisi.spi.CollectionDeletionStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class DeletionAwareLexicalIndexTest {
    @TempDir Path temp;
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("shared-v1", "provider", "model", "1", 3, "cosine");

    @Test void blocksLexicalReadsAndWritesDuringDeletionButAllowsCleanup() {
        var backingCatalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = backingCatalog.create(new CollectionDefinition("docs", "Docs", "",
                SPACE, Set.of(MediaType.DOCUMENT), Map.of()));
        var journal = new FileCollectionDeletionJournal(temp.resolve("journal"));
        var raw = new InMemoryBm25LexicalIndex();
        raw.upsert(collection, document("one"));
        var visibleCatalog = new DeletionAwareCollectionCatalog(backingCatalog, journal);
        var guarded = new DeletionAwareLexicalIndex(raw, visibleCatalog, journal);

        assertEquals(1, guarded.count("docs"));
        journal.create(operation("docs", CollectionDeletionStatus.PENDING));

        assertThrows(CollectionDeletionInProgressException.class,
                () -> guarded.search(collection, "pinisi", Set.of(MediaType.DOCUMENT), Map.of(), 0, 10));
        assertThrows(CollectionDeletionInProgressException.class,
                () -> guarded.upsert(collection, document("two")));
        assertThrows(CollectionDeletionInProgressException.class,
                () -> guarded.upsertAll(collection, List.of(document("two"))));
        assertThrows(CollectionDeletionInProgressException.class,
                () -> guarded.delete("docs", "one"));
        assertThrows(CollectionDeletionInProgressException.class,
                () -> guarded.deleteAsset("docs", "one"));
        assertThrows(CollectionDeletionInProgressException.class, () -> guarded.count("docs"));

        assertEquals(1, guarded.deleteCollection("docs"));
        assertEquals(0, raw.count("docs"));
    }

    private static LexicalDocument document(String id) {
        var asset = new Asset(id, "docs", "source", id, MediaType.DOCUMENT,
                URI.create("file:///tmp/" + id), Map.of());
        return new LexicalDocument(id, asset, "Pinisi multimodal search", Map.of());
    }

    private static CollectionDeletionOperation operation(String id, CollectionDeletionStatus status) {
        var now = Instant.parse("2026-11-29T00:00:00Z");
        return new CollectionDeletionOperation(id, status, List.of(), null, null, null, 0, now, now);
    }
}
