package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.IngestionCheckpoint;
import ai.andalus.pinisi.spi.IngestionCheckpointStore;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Thread-safe, process-local checkpoint store for embedded use and tests. */
public final class InMemoryIngestionCheckpointStore implements IngestionCheckpointStore {
    private final ConcurrentMap<String, IngestionCheckpoint> checkpoints = new ConcurrentHashMap<>();
    @Override public boolean create(IngestionCheckpoint checkpoint) {
        return checkpoints.putIfAbsent(checkpoint.id(), checkpoint) == null;
    }
    @Override public Optional<IngestionCheckpoint> find(String checkpointId) {
        return Optional.ofNullable(checkpoints.get(checkpointId));
    }
    @Override public List<IngestionCheckpoint> listIncomplete() {
        return checkpoints.values().stream().filter(IngestionCheckpoint::isIncomplete)
                .sorted(Comparator.comparing(IngestionCheckpoint::id)).toList();
    }
    @Override public boolean replace(IngestionCheckpoint expected, IngestionCheckpoint replacement) {
        if (!sameIdentity(expected, replacement) || replacement.revision() != expected.revision() + 1
                || replacement.updatedAt().isBefore(expected.updatedAt())) return false;
        return checkpoints.replace(expected.id(), expected, replacement);
    }
    @Override public List<IngestionCheckpoint> listByCollection(String collectionId) {
        if (collectionId == null || collectionId.isBlank()) throw new IllegalArgumentException("collectionId must not be blank");
        return checkpoints.values().stream().filter(c -> c.collectionId().equals(collectionId))
                .sorted(Comparator.comparing(IngestionCheckpoint::id)).toList();
    }
    @Override public boolean delete(IngestionCheckpoint expected) {
        return checkpoints.remove(expected.id(), expected);
    }
    private static boolean sameIdentity(IngestionCheckpoint a, IngestionCheckpoint b) {
        return a.id().equals(b.id()) && a.sourceId().equals(b.sourceId())
                && a.collectionId().equals(b.collectionId()) && a.sourceKey().equals(b.sourceKey())
                && a.sourceVersion().equals(b.sourceVersion());
    }
}
