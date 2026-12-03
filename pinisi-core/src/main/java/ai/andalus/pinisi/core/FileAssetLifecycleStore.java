package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.AssetLifecycle;
import ai.andalus.pinisi.api.AssetLifecycleStatus;
import ai.andalus.pinisi.spi.AssetLifecycleStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.Properties;

/** Durable local-filesystem asset lifecycle store with cross-process CAS. */
public final class FileAssetLifecycleStore implements AssetLifecycleStore {
    private final DirectoryRecordStore records;

    public FileAssetLifecycleStore(Path directory) {
        this.records = new DirectoryRecordStore(directory, "asset lifecycle store");
    }

    @Override public String storeId() { return "file-asset-lifecycle-store"; }

    @Override public Optional<AssetLifecycle> find(String collectionId, String assetId) {
        require(collectionId, "collectionId"); require(assetId, "assetId");
        return records.locked(() -> records.read(records.pathFor(key(collectionId, assetId)))
                .map(FileAssetLifecycleStore::decode));
    }

    @Override public boolean create(AssetLifecycle lifecycle) {
        java.util.Objects.requireNonNull(lifecycle, "lifecycle");
        if (lifecycle.generation() != 0 || lifecycle.revision() != 0)
            throw new IllegalArgumentException("initial lifecycle generation and revision must be zero");
        return records.locked(() -> {
            var path = records.pathFor(key(lifecycle.collectionId(), lifecycle.assetId()));
            if (records.read(path).isPresent()) return false;
            records.write(path, encode(lifecycle));
            return true;
        });
    }

    @Override public boolean replace(AssetLifecycle expected, AssetLifecycle replacement) {
        java.util.Objects.requireNonNull(expected, "expected");
        java.util.Objects.requireNonNull(replacement, "replacement");
        if (!sameIdentity(expected, replacement)
                || replacement.generation() != expected.generation() + 1
                || replacement.revision() != expected.revision() + 1
                || replacement.updatedAt().isBefore(expected.updatedAt())) return false;
        return records.locked(() -> {
            var path = records.pathFor(key(expected.collectionId(), expected.assetId()));
            Optional<AssetLifecycle> current = records.read(path).map(FileAssetLifecycleStore::decode);
            if (current.isEmpty() || !current.get().equals(expected)) return false;
            records.write(path, encode(replacement));
            return true;
        });
    }

    @Override public long deleteCollection(String collectionId) {
        require(collectionId, "collectionId");
        return records.locked(() -> {
            var owned = records.readAll().stream().map(FileAssetLifecycleStore::decode)
                    .filter(value -> value.collectionId().equals(collectionId)).toList();
            for (AssetLifecycle lifecycle : owned)
                records.delete(records.pathFor(key(lifecycle.collectionId(), lifecycle.assetId())));
            return (long) owned.size();
        });
    }

    private static Properties encode(AssetLifecycle value) {
        Properties p = new Properties();
        p.setProperty("collectionId", value.collectionId());
        p.setProperty("assetId", value.assetId());
        p.setProperty("sourceId", value.sourceId());
        p.setProperty("sourceKey", value.sourceKey());
        p.setProperty("generation", Long.toString(value.generation()));
        p.setProperty("revision", Long.toString(value.revision()));
        p.setProperty("status", value.status().name());
        p.setProperty("updatedAt", value.updatedAt().toString());
        return p;
    }

    private static AssetLifecycle decode(Properties p) {
        try {
            return new AssetLifecycle(DirectoryRecordStore.required(p, "collectionId"),
                    DirectoryRecordStore.required(p, "assetId"), DirectoryRecordStore.required(p, "sourceId"),
                    DirectoryRecordStore.required(p, "sourceKey"),
                    Long.parseLong(DirectoryRecordStore.required(p, "generation")),
                    Long.parseLong(DirectoryRecordStore.required(p, "revision")),
                    AssetLifecycleStatus.valueOf(DirectoryRecordStore.required(p, "status")),
                    Instant.parse(DirectoryRecordStore.required(p, "updatedAt")));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Corrupt asset lifecycle record for asset " + p.getProperty("assetId"), e);
        }
    }

    private static boolean sameIdentity(AssetLifecycle a, AssetLifecycle b) {
        return a.collectionId().equals(b.collectionId()) && a.assetId().equals(b.assetId())
                && a.sourceId().equals(b.sourceId()) && a.sourceKey().equals(b.sourceKey());
    }
    private static String key(String collectionId, String assetId) {
        return collectionId.length() + ":" + collectionId + assetId;
    }
    private static void require(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
    }
}
