package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.AssetIngestionLease;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Process-local lease provider for tests and embedded use; not crash durable. */
public final class InMemoryAssetIngestionLeaseStore implements AssetIngestionLeaseStore {
    private final ConcurrentMap<Key, AssetIngestionLease> leases = new ConcurrentHashMap<>();

    @Override public String storeId() { return "in-memory-asset-ingestion-lease-store"; }

    @Override public Optional<AssetIngestionLease> find(String collectionId, String assetId) {
        return Optional.ofNullable(leases.get(new Key(required(collectionId), required(assetId))));
    }

    @Override public Optional<AssetIngestionLease> acquire(String collectionId, String assetId, String ownerId,
                                                            Instant now, Duration duration) {
        Key key = new Key(required(collectionId), required(assetId));
        validate(ownerId, now, duration);
        final AssetIngestionLease[] acquired = new AssetIngestionLease[1];
        leases.compute(key, (ignored, current) -> {
            if (current != null && current.heldAt(now)) return current;
            long token = current == null ? 1 : current.fencingToken() + 1;
            long revision = current == null ? 0 : current.revision() + 1;
            acquired[0] = new AssetIngestionLease(collectionId, assetId, ownerId, token, revision, now.plus(duration));
            return acquired[0];
        });
        return Optional.ofNullable(acquired[0]);
    }

    @Override public Optional<AssetIngestionLease> renew(AssetIngestionLease expected, Instant now, Duration duration) {
        java.util.Objects.requireNonNull(expected, "expected");
        validate(expected.ownerId(), now, duration);
        final AssetIngestionLease[] renewed = new AssetIngestionLease[1];
        leases.compute(key(expected), (ignored, current) -> {
            if (!expected.equals(current) || current == null || !current.heldAt(now)) return current;
            renewed[0] = new AssetIngestionLease(current.collectionId(), current.assetId(), current.ownerId(),
                    current.fencingToken(), current.revision() + 1, now.plus(duration));
            return renewed[0];
        });
        return Optional.ofNullable(renewed[0]);
    }

    @Override public boolean release(AssetIngestionLease expected, Instant now) {
        java.util.Objects.requireNonNull(expected, "expected");
        final boolean[] released = {false};
        leases.compute(key(expected), (ignored, current) -> {
            if (!expected.equals(current) || current == null) return current;
            released[0] = true;
            return new AssetIngestionLease(current.collectionId(), current.assetId(), null,
                    current.fencingToken(), current.revision() + 1, now);
        });
        return released[0];
    }

    /** Releases every lease that still has an owner, keeping fencing tokens. See {@link FileAssetIngestionLeaseStore#releaseAllHeld}. */
    public long releaseAllHeld(Instant now) {
        java.util.Objects.requireNonNull(now, "now");
        final long[] released = {0};
        for (Key key : leases.keySet()) {
            leases.computeIfPresent(key, (ignored, current) -> {
                if (current.ownerId() == null) return current;
                released[0]++;
                return new AssetIngestionLease(current.collectionId(), current.assetId(), null,
                        current.fencingToken(), current.revision() + 1, now);
            });
        }
        return released[0];
    }

    @Override public long deleteCollection(String collectionId) {
        String id = required(collectionId);
        long count = leases.keySet().stream().filter(key -> key.collectionId.equals(id)).count();
        leases.keySet().removeIf(key -> key.collectionId.equals(id));
        return count;
    }

    private static Key key(AssetIngestionLease lease) { return new Key(lease.collectionId(), lease.assetId()); }
    private static void validate(String owner, Instant now, Duration duration) {
        required(owner);
        java.util.Objects.requireNonNull(now, "now");
        if (duration == null || duration.isZero() || duration.isNegative())
            throw new IllegalArgumentException("duration must be positive");
    }
    private static String required(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("identifier must not be blank");
        return value;
    }
    private record Key(String collectionId, String assetId) { }
}
