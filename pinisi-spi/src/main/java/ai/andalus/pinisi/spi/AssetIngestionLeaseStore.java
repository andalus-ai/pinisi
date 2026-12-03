package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.AssetIngestionLease;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Atomic per-asset claim store. Successful acquisition increments a durable fencing token;
 * renew/release must compare the complete expected lease so expired or superseded owners cannot
 * change current state.
 */
public interface AssetIngestionLeaseStore extends CollectionDataStore {
    Optional<AssetIngestionLease> find(String collectionId, String assetId);

    /** Acquires an absent, released, or expired lease; empty means another owner still holds it. */
    Optional<AssetIngestionLease> acquire(String collectionId, String assetId, String ownerId,
                                         Instant now, Duration duration);

    /** Extends only the currently held lease and preserves its fencing token. */
    Optional<AssetIngestionLease> renew(AssetIngestionLease expected, Instant now, Duration duration);

    /** Releases only the exact current lease while retaining its fencing token. */
    boolean release(AssetIngestionLease expected, Instant now);
}
