package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.SegmentManifest;
import ai.andalus.pinisi.spi.SegmentManifestStore;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Process-local manifest provider for tests and embedded use; not crash durable. */
public final class InMemorySegmentManifestStore implements SegmentManifestStore {
    private final ConcurrentMap<Key, SegmentManifest> values = new ConcurrentHashMap<>();
    @Override public String storeId() { return "in-memory-segment-manifest-store"; }
    @Override public Optional<SegmentManifest> find(String collectionId, String assetId) {
        return Optional.ofNullable(values.get(new Key(required(collectionId), required(assetId))));
    }
    @Override public boolean create(SegmentManifest value) { return values.putIfAbsent(key(value), value) == null; }
    @Override public boolean replace(SegmentManifest expected, SegmentManifest next) {
        if (!key(expected).equals(key(next)) || !expected.sourceId().equals(next.sourceId())
                || !expected.sourceKey().equals(next.sourceKey()) || next.revision() != expected.revision() + 1
                || next.updatedAt().isBefore(expected.updatedAt())) return false;
        return values.replace(key(expected), expected, next);
    }
    @Override public boolean deleteAsset(String collectionId, String assetId) {
        return values.remove(new Key(required(collectionId), required(assetId))) != null;
    }
    @Override public long deleteCollection(String collectionId) {
        String id = required(collectionId);
        long count = values.keySet().stream().filter(key -> key.collectionId.equals(id)).count();
        values.keySet().removeIf(key -> key.collectionId.equals(id));
        return count;
    }
    private static Key key(SegmentManifest value) { return new Key(value.collectionId(), value.assetId()); }
    private static String required(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("identifier must not be blank");
        return value;
    }
    private record Key(String collectionId, String assetId) { }
}