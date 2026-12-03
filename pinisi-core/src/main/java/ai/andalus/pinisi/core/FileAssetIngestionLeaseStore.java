package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.AssetIngestionLease;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Properties;

/** Cross-process, file-backed lease provider with atomic compare-and-set under a directory lock. */
public final class FileAssetIngestionLeaseStore implements AssetIngestionLeaseStore {
    private final DirectoryRecordStore records;

    public FileAssetIngestionLeaseStore(Path directory) {
        records = new DirectoryRecordStore(directory, "asset ingestion lease store");
    }

    @Override public String storeId() { return "file-asset-ingestion-lease-store"; }

    @Override public Optional<AssetIngestionLease> find(String collectionId, String assetId) {
        require(collectionId); require(assetId);
        return records.locked(() -> records.read(records.pathFor(key(collectionId, assetId)))
                .map(FileAssetIngestionLeaseStore::decode));
    }

    @Override public Optional<AssetIngestionLease> acquire(String collectionId, String assetId, String ownerId,
                                                            Instant now, Duration duration) {
        require(collectionId); require(assetId); validate(ownerId, now, duration);
        return records.locked(() -> {
            var path = records.pathFor(key(collectionId, assetId));
            AssetIngestionLease current = records.read(path).map(FileAssetIngestionLeaseStore::decode).orElse(null);
            if (current != null && current.heldAt(now)) return Optional.empty();
            long token = current == null ? 1 : current.fencingToken() + 1;
            long revision = current == null ? 0 : current.revision() + 1;
            AssetIngestionLease acquired = new AssetIngestionLease(collectionId, assetId, ownerId,
                    token, revision, now.plus(duration));
            records.write(path, encode(acquired));
            return Optional.of(acquired);
        });
    }

    @Override public Optional<AssetIngestionLease> renew(AssetIngestionLease expected, Instant now, Duration duration) {
        java.util.Objects.requireNonNull(expected, "expected"); validate(expected.ownerId(), now, duration);
        return records.locked(() -> {
            var path = records.pathFor(key(expected.collectionId(), expected.assetId()));
            Optional<AssetIngestionLease> current = records.read(path).map(FileAssetIngestionLeaseStore::decode);
            if (current.isEmpty() || !current.get().equals(expected) || !current.get().heldAt(now))
                return Optional.empty();
            AssetIngestionLease renewed = new AssetIngestionLease(expected.collectionId(), expected.assetId(),
                    expected.ownerId(), expected.fencingToken(), expected.revision() + 1, now.plus(duration));
            records.write(path, encode(renewed));
            return Optional.of(renewed);
        });
    }

    @Override public boolean release(AssetIngestionLease expected, Instant now) {
        java.util.Objects.requireNonNull(expected, "expected"); java.util.Objects.requireNonNull(now, "now");
        return records.locked(() -> {
            var path = records.pathFor(key(expected.collectionId(), expected.assetId()));
            Optional<AssetIngestionLease> current = records.read(path).map(FileAssetIngestionLeaseStore::decode);
            if (current.isEmpty() || !current.get().equals(expected)) return false;
            AssetIngestionLease released = new AssetIngestionLease(expected.collectionId(), expected.assetId(),
                    null, expected.fencingToken(), expected.revision() + 1, now);
            records.write(path, encode(released));
            return true;
        });
    }

    /**
     * Crash recovery for a single-node deployment: releases every lease that still has an owner, whether or not it has
     * expired, keeping each fencing token and advancing its revision exactly as a normal {@link #release} would.
     *
     * <p>A worker that dies cannot release its lease, and a restarted process has new owner ids, so without this the asset
     * stays unavailable until the old lease runs out (5 minutes for {@link IngestionService}). <b>Only call it when the caller
     * knows no other live writer uses this store</b>, for example while holding exclusive ownership of the workspace during
     * startup. Calling it while another writer is running would revoke that writer's claim and break mutual exclusion.</p>
     *
     * @return how many leases were released; calling it again returns 0
     */
    public long releaseAllHeld(Instant now) {
        java.util.Objects.requireNonNull(now, "now");
        return records.locked(() -> {
            long released = 0;
            for (var properties : records.readAll()) {
                AssetIngestionLease lease = decode(properties);
                if (lease.ownerId() == null) continue;
                records.write(records.pathFor(key(lease.collectionId(), lease.assetId())), encode(new AssetIngestionLease(
                        lease.collectionId(), lease.assetId(), null, lease.fencingToken(), lease.revision() + 1, now)));
                released++;
            }
            return released;
        });
    }

    @Override public long deleteCollection(String collectionId) {
        require(collectionId);
        return records.locked(() -> {
            var owned = records.readAll().stream().map(FileAssetIngestionLeaseStore::decode)
                    .filter(value -> value.collectionId().equals(collectionId)).toList();
            for (AssetIngestionLease lease : owned)
                records.delete(records.pathFor(key(lease.collectionId(), lease.assetId())));
            return (long) owned.size();
        });
    }

    private static Properties encode(AssetIngestionLease value) {
        Properties p = new Properties();
        p.setProperty("collectionId", value.collectionId());
        p.setProperty("assetId", value.assetId());
        if (value.ownerId() != null) p.setProperty("ownerId", value.ownerId());
        p.setProperty("fencingToken", Long.toString(value.fencingToken()));
        p.setProperty("revision", Long.toString(value.revision()));
        p.setProperty("expiresAt", value.expiresAt().toString());
        return p;
    }

    private static AssetIngestionLease decode(Properties p) {
        try {
            return new AssetIngestionLease(DirectoryRecordStore.required(p, "collectionId"),
                    DirectoryRecordStore.required(p, "assetId"), p.getProperty("ownerId"),
                    Long.parseLong(DirectoryRecordStore.required(p, "fencingToken")),
                    Long.parseLong(DirectoryRecordStore.required(p, "revision")),
                    Instant.parse(DirectoryRecordStore.required(p, "expiresAt")));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Corrupt asset ingestion lease for asset " + p.getProperty("assetId"), e);
        }
    }

    private static String key(String collectionId, String assetId) { return collectionId.length() + ":" + collectionId + assetId; }
    private static void validate(String owner, Instant now, Duration duration) {
        require(owner); java.util.Objects.requireNonNull(now, "now");
        if (duration == null || duration.isZero() || duration.isNegative())
            throw new IllegalArgumentException("duration must be positive");
    }
    private static void require(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("identifier must not be blank");
    }
}
