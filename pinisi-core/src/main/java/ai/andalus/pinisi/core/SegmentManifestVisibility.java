package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.LexicalDocument;
import ai.andalus.pinisi.api.SegmentManifest;
import ai.andalus.pinisi.api.VectorRecord;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.SegmentManifestStore;
import ai.andalus.pinisi.spi.AssetLifecycleStore;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Per-request cache and predicate for active segment-generation visibility. */
final class SegmentManifestVisibility {
    private final SegmentManifestStore manifests;
    private final AssetLifecycleStore lifecycles;
    private final String collectionId;
    private final Map<String, Optional<SegmentManifest>> cache = new HashMap<>();
    private final Map<String, Optional<ai.andalus.pinisi.api.AssetLifecycle>> lifecycleCache = new HashMap<>();
    SegmentManifestVisibility(RetrievalContext context) {
        manifests = context.segmentManifests();
        lifecycles = context.assetLifecycles();
        collectionId = context.collection().id();
    }
    boolean enabled() { return manifests != null || lifecycles != null; }
    boolean vectorVisible(VectorRecord record) {
        boolean manifestVisible = manifests == null || record.segment().isEmpty()
                || manifest(record.asset().id()).map(value -> value.activeVectorIds().contains(record.id())).orElse(true);
        return manifestVisible && lifecycleVisible(record.asset().id(), record.lifecycleGeneration());
    }
    boolean lexicalVisible(LexicalDocument document) {
        boolean manifestVisible = manifests == null || document.segment().isEmpty()
                || manifest(document.asset().id()).map(value -> value.activeLexicalIds().contains(document.id())).orElse(true);
        return manifestVisible && lifecycleVisible(document.asset().id(), document.lifecycleGeneration());
    }
    private boolean lifecycleVisible(String assetId, long generation) {
        if (lifecycles == null) return true;
        Optional<ai.andalus.pinisi.api.AssetLifecycle> current = lifecycleCache.computeIfAbsent(
                assetId, id -> lifecycles.find(collectionId, id));
        if (current.isEmpty()) return generation < 0;
        var state = current.get();
        return state.isActive() && (generation == state.generation()
                || (generation < 0 && state.generation() == 0));
    }
    private Optional<SegmentManifest> manifest(String assetId) {
        return cache.computeIfAbsent(assetId, id -> manifests.find(collectionId, id));
    }
}
