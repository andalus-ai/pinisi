package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.SegmentManifest;
import ai.andalus.pinisi.spi.SegmentManifestStore;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Request-scoped, per-asset read snapshot shared by hybrid retrieval's dense and lexical legs.
 * It prevents one leg from observing a generation switch halfway through the same hybrid request.
 */
final class RetrievalSegmentManifestSnapshot implements SegmentManifestStore {
    private final SegmentManifestStore delegate;
    private final Map<Key, Optional<SegmentManifest>> cache = new HashMap<>();

    RetrievalSegmentManifestSnapshot(SegmentManifestStore delegate) {
        this.delegate = java.util.Objects.requireNonNull(delegate, "delegate");
    }

    @Override public String storeId() { return "retrieval-snapshot:" + delegate.storeId(); }

    @Override public synchronized Optional<SegmentManifest> find(String collectionId, String assetId) {
        Key key = new Key(collectionId, assetId);
        return cache.computeIfAbsent(key, ignored -> delegate.find(collectionId, assetId));
    }

    @Override public synchronized boolean create(SegmentManifest manifest) {
        boolean created = delegate.create(manifest);
        if (created) cache.remove(new Key(manifest.collectionId(), manifest.assetId()));
        return created;
    }

    @Override public synchronized boolean replace(SegmentManifest expected, SegmentManifest replacement) {
        boolean replaced = delegate.replace(expected, replacement);
        if (replaced) cache.remove(new Key(expected.collectionId(), expected.assetId()));
        return replaced;
    }

    @Override public synchronized boolean deleteAsset(String collectionId, String assetId) {
        boolean deleted = delegate.deleteAsset(collectionId, assetId);
        cache.remove(new Key(collectionId, assetId));
        return deleted;
    }

    @Override public synchronized long deleteCollection(String collectionId) {
        long deleted = delegate.deleteCollection(collectionId);
        cache.keySet().removeIf(key -> key.collectionId.equals(collectionId));
        return deleted;
    }

    private record Key(String collectionId, String assetId) { }
}
