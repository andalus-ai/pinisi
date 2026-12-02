package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.LexicalDocument;
import ai.andalus.pinisi.api.SegmentManifest;
import ai.andalus.pinisi.api.VectorRecord;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.SegmentManifestStore;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Per-request cache and predicate for active segment-generation visibility. */
final class SegmentManifestVisibility {
    private final SegmentManifestStore manifests;
    private final String collectionId;
    private final Map<String, Optional<SegmentManifest>> cache = new HashMap<>();
    SegmentManifestVisibility(RetrievalContext context) {
        manifests = context.segmentManifests();
        collectionId = context.collection().id();
    }
    boolean enabled() { return manifests != null; }
    boolean vectorVisible(VectorRecord record) {
        if (manifests == null || record.segment().isEmpty()) return true;
        return manifest(record.asset().id()).map(value -> value.activeVectorIds().contains(record.id())).orElse(true);
    }
    boolean lexicalVisible(LexicalDocument document) {
        if (manifests == null || document.segment().isEmpty()) return true;
        return manifest(document.asset().id()).map(value -> value.activeLexicalIds().contains(document.id())).orElse(true);
    }
    private Optional<SegmentManifest> manifest(String assetId) {
        return cache.computeIfAbsent(assetId, id -> manifests.find(collectionId, id));
    }
}
