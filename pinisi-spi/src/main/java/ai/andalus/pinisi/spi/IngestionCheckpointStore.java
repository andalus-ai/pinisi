package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.IngestionCheckpoint;
import java.util.List;
import java.util.Optional;

/** Persistence SPI for restartable ingestion progress. */
public interface IngestionCheckpointStore {
    boolean create(IngestionCheckpoint checkpoint);
    Optional<IngestionCheckpoint> find(String checkpointId);
    List<IngestionCheckpoint> listIncomplete();
    /** Atomically replaces the complete expected value; successful updates advance revision by one. */
    boolean replace(IngestionCheckpoint expected, IngestionCheckpoint replacement);
}
