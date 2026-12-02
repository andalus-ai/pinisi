package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.SegmentManifest;
import java.util.Optional;

/** Collection-owned CAS persistence for per-asset segment generations. */
public interface SegmentManifestStore extends CollectionDataStore {
    Optional<SegmentManifest> find(String collectionId, String assetId);
    boolean create(SegmentManifest manifest);
    /** Replaces exactly the expected manifest and advances revision by one. */
    boolean replace(SegmentManifest expected, SegmentManifest replacement);

    /** Removes one asset's manifest; returns false when it is already absent. */
    boolean deleteAsset(String collectionId, String assetId);
}