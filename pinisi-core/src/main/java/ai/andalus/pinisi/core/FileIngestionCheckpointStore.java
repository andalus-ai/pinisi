package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.IngestionCheckpoint;
import ai.andalus.pinisi.api.IngestionCheckpointStatus;
import ai.andalus.pinisi.api.SourceVersion;
import ai.andalus.pinisi.api.SourceVersionKind;
import ai.andalus.pinisi.spi.IngestionCheckpointStore;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;

/**
 * Durable {@link IngestionCheckpointStore}: one atomically replaced file per checkpoint, so ingestion
 * progress survives a crash or restart. Revisioned compare-and-set, compare-and-delete and listing
 * have the same semantics as {@link InMemoryIngestionCheckpointStore}, across threads and processes.
 *
 * <p><b>Pair it with durable indexes.</b> A durable checkpoint says "this object is indexed". If the
 * vector store it refers to is in-memory, a restart leaves every object marked done and nothing in the
 * index, so a re-run would ingest nothing. Use {@link FileVectorStore} (or another durable store), and
 * register {@link CheckpointCollectionData} so deleting a collection also drops its checkpoints.</p>
 */
public final class FileIngestionCheckpointStore implements IngestionCheckpointStore {
    private final DirectoryRecordStore records;

    public FileIngestionCheckpointStore(Path directory) {
        this.records = new DirectoryRecordStore(directory, "ingestion checkpoint store");
    }

    @Override public boolean create(IngestionCheckpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        return records.locked(() -> {
            Path target = records.pathFor(checkpoint.id());
            if (records.read(target).isPresent()) return false;
            records.write(target, encode(checkpoint));
            return true;
        });
    }

    @Override public Optional<IngestionCheckpoint> find(String checkpointId) {
        requireText(checkpointId, "checkpointId");
        return records.locked(() -> records.read(records.pathFor(checkpointId)).map(FileIngestionCheckpointStore::decode));
    }

    @Override public List<IngestionCheckpoint> listIncomplete() {
        return records.locked(() -> records.readAll().stream().map(FileIngestionCheckpointStore::decode)
                .filter(IngestionCheckpoint::isIncomplete).sorted(Comparator.comparing(IngestionCheckpoint::id)).toList());
    }

    @Override public List<IngestionCheckpoint> listByCollection(String collectionId) {
        requireText(collectionId, "collectionId");
        return records.locked(() -> records.readAll().stream().map(FileIngestionCheckpointStore::decode)
                .filter(c -> c.collectionId().equals(collectionId)).sorted(Comparator.comparing(IngestionCheckpoint::id)).toList());
    }

    @Override public boolean replace(IngestionCheckpoint expected, IngestionCheckpoint replacement) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(replacement, "replacement");
        if (!sameIdentity(expected, replacement) || replacement.revision() != expected.revision() + 1
                || replacement.updatedAt().isBefore(expected.updatedAt())) return false;
        return records.locked(() -> {
            Path target = records.pathFor(expected.id());
            Optional<IngestionCheckpoint> current = records.read(target).map(FileIngestionCheckpointStore::decode);
            if (current.isEmpty() || !current.get().equals(expected)) return false;
            records.write(target, encode(replacement));
            return true;
        });
    }

    @Override public boolean delete(IngestionCheckpoint expected) {
        Objects.requireNonNull(expected, "expected");
        return records.locked(() -> {
            Path target = records.pathFor(expected.id());
            Optional<IngestionCheckpoint> current = records.read(target).map(FileIngestionCheckpointStore::decode);
            return current.isPresent() && current.get().equals(expected) && records.delete(target);
        });
    }

    private static boolean sameIdentity(IngestionCheckpoint a, IngestionCheckpoint b) {
        return a.id().equals(b.id()) && a.sourceId().equals(b.sourceId())
                && a.collectionId().equals(b.collectionId()) && a.sourceKey().equals(b.sourceKey())
                && a.sourceVersion().equals(b.sourceVersion());
    }

    private static Properties encode(IngestionCheckpoint c) {
        Properties p = new Properties();
        p.setProperty("id", c.id());
        p.setProperty("sourceId", c.sourceId());
        p.setProperty("collectionId", c.collectionId());
        p.setProperty("sourceKey", c.sourceKey());
        p.setProperty("version.kind", c.sourceVersion().kind().name());
        p.setProperty("version.value", c.sourceVersion().value());
        p.setProperty("stage", c.stage());
        DirectoryRecordStore.putIfPresent(p, "cursor", c.cursor());
        p.setProperty("status", c.status().name());
        p.setProperty("revision", Long.toString(c.revision()));
        p.setProperty("updatedAt", c.updatedAt().toString());
        DirectoryRecordStore.putIfPresent(p, "failureMessage", c.failureMessage());
        return p;
    }

    private static IngestionCheckpoint decode(Properties p) {
        try {
            return new IngestionCheckpoint(DirectoryRecordStore.required(p, "id"),
                    DirectoryRecordStore.required(p, "sourceId"), DirectoryRecordStore.required(p, "collectionId"),
                    DirectoryRecordStore.required(p, "sourceKey"),
                    new SourceVersion(SourceVersionKind.valueOf(DirectoryRecordStore.required(p, "version.kind")),
                            DirectoryRecordStore.required(p, "version.value")),
                    DirectoryRecordStore.required(p, "stage"), p.getProperty("cursor"),
                    IngestionCheckpointStatus.valueOf(DirectoryRecordStore.required(p, "status")),
                    Long.parseLong(DirectoryRecordStore.required(p, "revision")),
                    Instant.parse(DirectoryRecordStore.required(p, "updatedAt")), p.getProperty("failureMessage"));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Corrupt checkpoint record for id " + p.getProperty("id"), e);
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
    }
}
