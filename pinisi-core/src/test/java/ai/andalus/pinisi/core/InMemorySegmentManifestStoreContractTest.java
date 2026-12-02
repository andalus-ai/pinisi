package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.SegmentManifestStore;
import ai.andalus.pinisi.testkit.SegmentManifestStoreContract;

class InMemorySegmentManifestStoreContractTest extends SegmentManifestStoreContract {
    @Override protected SegmentManifestStore createSegmentManifestStore() {
        return new InMemorySegmentManifestStore();
    }
}
