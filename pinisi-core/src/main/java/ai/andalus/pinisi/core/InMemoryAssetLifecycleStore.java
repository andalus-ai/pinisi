package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.AssetLifecycle;
import ai.andalus.pinisi.spi.AssetLifecycleStore;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Process-local lifecycle provider for tests and embedded use; not crash durable. */
public final class InMemoryAssetLifecycleStore implements AssetLifecycleStore {
    private final ConcurrentMap<Key, AssetLifecycle> values = new ConcurrentHashMap<>();

    @Override public String storeId() { return "in-memory-asset-lifecycle-store"; }

    @Override public Optional<AssetLifecycle> find(String collectionId, String assetId) {
        return Optional.ofNullable(values.get(new Key(required(collectionId), required(assetId))));
    }

    @Override public boolean create(AssetLifecycle lifecycle) {
        java.util.Objects.requireNonNull(lifecycle, "lifecycle");
        if (lifecycle.generation() != 0 || lifecycle.revision() != 0)
            throw new IllegalArgumentException("initial lifecycle generation and revision must be zero");
        return values.putIfAbsent(key(lifecycle), lifecycle) == null;
    }

    @Override public boolean replace(AssetLifecycle expected, AssetLifecycle replacement) {
        if (!sameIdentity(expected, replacement)
                || replacement.generation() != expected.generation() + 1
                || replacement.revision() != expected.revision() + 1
                || replacement.updatedAt().isBefore(expected.updatedAt())) return false;
        return values.replace(key(expected), expected, replacement);
    }

    @Override public long deleteCollection(String collectionId) {
        String id = required(collectionId);
        long count = values.keySet().stream().filter(key -> key.collectionId.equals(id)).count();
        values.keySet().removeIf(key -> key.collectionId.equals(id));
        return count;
    }

    private static boolean sameIdentity(AssetLifecycle a, AssetLifecycle b) {
        return a.collectionId().equals(b.collectionId()) && a.assetId().equals(b.assetId())
                && a.sourceId().equals(b.sourceId()) && a.sourceKey().equals(b.sourceKey());
    }
    private static Key key(AssetLifecycle value) { return new Key(value.collectionId(), value.assetId()); }
    private static String required(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("identifier must not be blank");
        return value;
    }
    private record Key(String collectionId, String assetId) { }
}
