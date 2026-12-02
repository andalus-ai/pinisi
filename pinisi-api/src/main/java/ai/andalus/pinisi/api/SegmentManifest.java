package ai.andalus.pinisi.api;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/** CAS-managed active, pending and retiring segment record IDs for one asset. */
public record SegmentManifest(String collectionId, String assetId, String sourceId, String sourceKey,
        long revision, SourceVersion activeVersion, Set<String> activeVectorIds, Set<String> activeLexicalIds,
        SourceVersion pendingVersion, Set<String> pendingVectorIds, Set<String> pendingLexicalIds,
        Set<String> retiringVectorIds, Set<String> retiringLexicalIds, Instant updatedAt) {
    public SegmentManifest {
        collectionId = required(collectionId, "collectionId");
        assetId = required(assetId, "assetId");
        sourceId = required(sourceId, "sourceId");
        sourceKey = required(sourceKey, "sourceKey");
        if (revision < 0) throw new IllegalArgumentException("revision must not be negative");
        activeVectorIds = ids(activeVectorIds); activeLexicalIds = ids(activeLexicalIds);
        pendingVectorIds = ids(pendingVectorIds); pendingLexicalIds = ids(pendingLexicalIds);
        retiringVectorIds = ids(retiringVectorIds); retiringLexicalIds = ids(retiringLexicalIds);
        Objects.requireNonNull(updatedAt, "updatedAt");
        if (pendingVersion == null && (!pendingVectorIds.isEmpty() || !pendingLexicalIds.isEmpty()))
            throw new IllegalArgumentException("pending IDs require a pending version");
        if (activeVersion == null && (!activeVectorIds.isEmpty() || !activeLexicalIds.isEmpty()))
            throw new IllegalArgumentException("active IDs require an active version");
    }
    public boolean hasPendingGeneration() { return pendingVersion != null; }
    public boolean hasRetiringRecords() { return !retiringVectorIds.isEmpty() || !retiringLexicalIds.isEmpty(); }
    private static Set<String> ids(Set<String> values) {
        Set<String> result = values == null ? Set.of() : Set.copyOf(values);
        if (result.stream().anyMatch(value -> value == null || value.isBlank()))
            throw new IllegalArgumentException("record IDs must not be blank");
        return result;
    }
    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
        return value;
    }
}