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

    /**
     * Lists every checkpoint of a collection regardless of status, ordered by id. Ingestion
     * reconciliation needs this to learn which objects were previously indexed.
     *
     * <p>Defaulted so existing providers keep compiling; providers used for reconciliation
     * must override it and the matching {@link #delete(IngestionCheckpoint)}.</p>
     */
    default List<IngestionCheckpoint> listByCollection(String collectionId) {
        throw new UnsupportedOperationException("This checkpoint store does not support listing by collection");
    }

    /**
     * Atomically removes exactly the expected checkpoint. Returns false, without effect, when it
     * is absent or has since changed, so a stale worker can never remove newer progress.
     */
    default boolean delete(IngestionCheckpoint expected) {
        throw new UnsupportedOperationException("This checkpoint store does not support deletion");
    }
}
