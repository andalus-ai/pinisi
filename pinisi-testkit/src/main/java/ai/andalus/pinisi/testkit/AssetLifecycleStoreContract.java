package ai.andalus.pinisi.testkit;

import ai.andalus.pinisi.api.AssetLifecycle;
import ai.andalus.pinisi.api.AssetLifecycleStatus;
import ai.andalus.pinisi.spi.AssetLifecycleStore;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Reusable lifecycle generation, CAS, isolation and collection cleanup contract. */
public abstract class AssetLifecycleStoreContract {
    protected abstract AssetLifecycleStore createAssetLifecycleStore();

    @Test protected void createsAndFindsLifecycleByCollectionAndAsset() {
        var store = createAssetLifecycleStore();
        var first = lifecycle("lifecycle-a", "asset-a", 0, 0, AssetLifecycleStatus.ACTIVE);
        var other = lifecycle("lifecycle-b", "asset-a", 0, 0, AssetLifecycleStatus.ACTIVE);
        assertTrue(store.create(first));
        assertFalse(store.create(first));
        assertTrue(store.create(other));
        assertEquals(first, store.find(first.collectionId(), first.assetId()).orElseThrow());
        assertEquals(other, store.find(other.collectionId(), other.assetId()).orElseThrow());
    }

    @Test protected void transitionsAdvanceGenerationAndFenceStaleRevisions() {
        var store = createAssetLifecycleStore();
        var active = lifecycle("lifecycle-transition", "asset", 0, 0, AssetLifecycleStatus.ACTIVE);
        var tombstone = lifecycle("lifecycle-transition", "asset", 1, 1, AssetLifecycleStatus.TOMBSTONED);
        var reappeared = lifecycle("lifecycle-transition", "asset", 2, 2, AssetLifecycleStatus.ACTIVE);
        assertTrue(store.create(active));
        assertTrue(store.replace(active, tombstone));
        assertFalse(store.replace(active, reappeared));
        assertTrue(store.replace(tombstone, reappeared));
        assertEquals(reappeared, store.find(active.collectionId(), active.assetId()).orElseThrow());
    }

    @Test protected void isolatesAssetsAndDeletesOnlyTheRequestedCollection() {
        var store = createAssetLifecycleStore();
        var removed = lifecycle("lifecycle-delete", "asset-a", 0, 0, AssetLifecycleStatus.ACTIVE);
        var sameCollection = lifecycle("lifecycle-delete", "asset-b", 0, 0, AssetLifecycleStatus.ACTIVE);
        var otherCollection = lifecycle("lifecycle-keep", "asset-a", 0, 0, AssetLifecycleStatus.ACTIVE);
        assertTrue(store.create(removed));
        assertTrue(store.create(sameCollection));
        assertTrue(store.create(otherCollection));
        assertEquals(2, store.deleteCollection("lifecycle-delete"));
        assertEquals(0, store.deleteCollection("lifecycle-delete"));
        assertTrue(store.find(removed.collectionId(), removed.assetId()).isEmpty());
        assertTrue(store.find(sameCollection.collectionId(), sameCollection.assetId()).isEmpty());
        assertTrue(store.find(otherCollection.collectionId(), otherCollection.assetId()).isPresent());
    }

    private static AssetLifecycle lifecycle(String collection, String asset, long generation, long revision,
                                            AssetLifecycleStatus status) {
        return new AssetLifecycle(collection, asset, "source", asset,
                generation, revision, status, Instant.parse("2026-01-01T00:00:00Z").plusSeconds(revision));
    }
}
