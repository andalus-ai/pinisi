package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.AssetLifecycle;
import java.util.Optional;

/**
 * Durable, collection-scoped source-of-truth for per-asset ingestion generations.
 *
 * <p>Each accepted transition must advance both revision and generation by exactly one.
 * Ingestion workers carry the generation they acquired; a tombstone or a newer ingestion
 * generation fences every older worker. This store alone does not make external index writes
 * conditional: providers and retrieval must enforce the generation before claiming full
 * stale-writer isolation.</p>
 */
public interface AssetLifecycleStore extends CollectionDataStore {
    Optional<AssetLifecycle> find(String collectionId, String assetId);

    /** Creates the initial lifecycle record (normally generation/revision zero). */
    boolean create(AssetLifecycle lifecycle);

    /** Atomically replaces exactly the expected value and advances revision and generation by one. */
    boolean replace(AssetLifecycle expected, AssetLifecycle replacement);
}
