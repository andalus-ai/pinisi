package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.Asset;
import ai.andalus.pinisi.api.AssetLifecycle;
import ai.andalus.pinisi.api.AssetLifecycleStatus;
import ai.andalus.pinisi.spi.AssetLifecycleStore;
import java.time.Clock;
import java.time.Instant;

/** CAS-based ACTIVE/TOMBSTONED transitions shared by ingestion paths. */
final class AssetLifecycleCoordinator {
    private static final int MAX_ATTEMPTS = 64;

    private AssetLifecycleCoordinator() {
    }

    static long activate(AssetLifecycleStore store, Asset asset, Clock clock) {
        if (store == null) {
            return -1;
        }
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            AssetLifecycle current = store.find(asset.collectionId(), asset.id()).orElse(null);
            if (current == null) {
                AssetLifecycle created = new AssetLifecycle(asset.collectionId(), asset.id(), asset.sourceId(),
                        asset.sourceKey(), 0, 0, AssetLifecycleStatus.ACTIVE, clock.instant());
                if (store.create(created)) {
                    return 0;
                }
                continue;
            }
            requireIdentity(current, asset.collectionId(), asset.id(), asset.sourceId(), asset.sourceKey());
            if (current.isActive()) {
                return current.generation();
            }
            AssetLifecycle next = new AssetLifecycle(current.collectionId(), current.assetId(), current.sourceId(),
                    current.sourceKey(), current.generation() + 1, current.revision() + 1,
                    AssetLifecycleStatus.ACTIVE, later(clock.instant(), current.updatedAt()));
            if (store.replace(current, next)) {
                return next.generation();
            }
        }
        throw new IllegalStateException("Could not activate lifecycle for " + asset.id());
    }

    static void tombstone(AssetLifecycleStore store, String collectionId, String assetId,
                          String sourceId, String sourceKey, Clock clock) {
        if (store == null) {
            return;
        }
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            AssetLifecycle current = store.find(collectionId, assetId).orElse(null);
            if (current == null) {
                AssetLifecycle created = new AssetLifecycle(collectionId, assetId, sourceId, sourceKey,
                        0, 0, AssetLifecycleStatus.TOMBSTONED, clock.instant());
                if (store.create(created)) {
                    return;
                }
                continue;
            }
            requireIdentity(current, collectionId, assetId, sourceId, sourceKey);
            if (current.status() == AssetLifecycleStatus.TOMBSTONED) {
                return;
            }
            AssetLifecycle next = new AssetLifecycle(collectionId, assetId, sourceId, sourceKey,
                    current.generation() + 1, current.revision() + 1, AssetLifecycleStatus.TOMBSTONED,
                    later(clock.instant(), current.updatedAt()));
            if (store.replace(current, next)) {
                return;
            }
        }
        throw new IllegalStateException("Could not tombstone lifecycle for " + assetId);
    }

    private static void requireIdentity(AssetLifecycle value, String collectionId, String assetId,
                                        String sourceId, String sourceKey) {
        if (!value.collectionId().equals(collectionId) || !value.assetId().equals(assetId)
                || !value.sourceId().equals(sourceId) || !value.sourceKey().equals(sourceKey)) {
            throw new IllegalStateException("Asset lifecycle identity mismatch for " + assetId);
        }
    }

    private static Instant later(Instant candidate, Instant floor) {
        return candidate.isBefore(floor) ? floor : candidate;
    }
}
