package ai.andalus.pinisi.testkit;

import ai.andalus.pinisi.api.SegmentManifest;
import ai.andalus.pinisi.api.SourceVersion;
import ai.andalus.pinisi.api.SourceVersionKind;
import ai.andalus.pinisi.spi.SegmentManifestStore;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Reusable CAS, identity isolation and collection cleanup contract for manifest providers. */
public abstract class SegmentManifestStoreContract {
    protected abstract SegmentManifestStore createSegmentManifestStore();

    @Test protected void createsFindsAndScopesManifestsByCollectionAndAsset() {
        var store = createSegmentManifestStore();
        var first = manifest("contract-manifest-a", "asset-a");
        var other = manifest("contract-manifest-b", "asset-a");
        assertTrue(store.create(first));
        assertFalse(store.create(first));
        assertTrue(store.create(other));
        assertEquals(first, store.find(first.collectionId(), first.assetId()).orElseThrow());
        assertEquals(other, store.find(other.collectionId(), other.assetId()).orElseThrow());
    }

    @Test protected void replacesOnlyTheExpectedRevision() {
        var store = createSegmentManifestStore();
        var original = manifest("contract-manifest-cas", "asset-cas");
        var replacement = new SegmentManifest(original.collectionId(), original.assetId(),
                original.sourceId(), original.sourceKey(), 1, null, Set.of(), Set.of(),
                version("pending"), Set.of("vector-1"), Set.of(), Set.of(), Set.of(),
                original.updatedAt().plusSeconds(1));
        assertTrue(store.create(original));
        assertTrue(store.replace(original, replacement));
        assertFalse(store.replace(original, replacement));
        assertEquals(replacement, store.find(original.collectionId(), original.assetId()).orElseThrow());
    }

    @Test protected void deletesOneAssetIdempotentlyWithoutAffectingOtherAssetsOrCollections() {
        var store = createSegmentManifestStore();
        var removed = manifest("contract-asset-delete", "asset-delete");
        var sameCollection = manifest("contract-asset-delete", "asset-keep");
        var otherCollection = manifest("contract-asset-keep", "asset-delete");
        assertTrue(store.create(removed));
        assertTrue(store.create(sameCollection));
        assertTrue(store.create(otherCollection));

        assertTrue(store.deleteAsset(removed.collectionId(), removed.assetId()));
        assertFalse(store.deleteAsset(removed.collectionId(), removed.assetId()));
        assertTrue(store.find(removed.collectionId(), removed.assetId()).isEmpty());
        assertTrue(store.find(sameCollection.collectionId(), sameCollection.assetId()).isPresent());
        assertTrue(store.find(otherCollection.collectionId(), otherCollection.assetId()).isPresent());
    }

    @Test protected void deletesOnlyTheRequestedCollection() {
        var store = createSegmentManifestStore();
        var removed = manifest("contract-manifest-delete", "asset-delete");
        var kept = manifest("contract-manifest-keep", "asset-keep");
        assertTrue(store.create(removed));
        assertTrue(store.create(kept));
        assertEquals(1, store.deleteCollection(removed.collectionId()));
        assertEquals(0, store.deleteCollection(removed.collectionId()));
        assertTrue(store.find(removed.collectionId(), removed.assetId()).isEmpty());
        assertTrue(store.find(kept.collectionId(), kept.assetId()).isPresent());
    }

    private static SegmentManifest manifest(String collection, String asset) {
        return new SegmentManifest(collection, asset, "source", "source-key", 0,
                null, Set.of(), Set.of(), null, Set.of(), Set.of(), Set.of(), Set.of(),
                Instant.parse("2026-01-01T00:00:00Z"));
    }
    private static SourceVersion version(String value) {
        return new SourceVersion(SourceVersionKind.PROVIDER_VERSION, value);
    }
}
