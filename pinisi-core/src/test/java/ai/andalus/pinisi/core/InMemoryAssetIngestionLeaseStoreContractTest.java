package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import ai.andalus.pinisi.testkit.AssetIngestionLeaseStoreContract;

class InMemoryAssetIngestionLeaseStoreContractTest extends AssetIngestionLeaseStoreContract {
    @Override protected AssetIngestionLeaseStore createAssetIngestionLeaseStore() {
        return new InMemoryAssetIngestionLeaseStore();
    }
}
