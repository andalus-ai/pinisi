package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.AssetLifecycleStore;
import ai.andalus.pinisi.testkit.AssetLifecycleStoreContract;

class InMemoryAssetLifecycleStoreContractTest extends AssetLifecycleStoreContract {
    @Override protected AssetLifecycleStore createAssetLifecycleStore() {
        return new InMemoryAssetLifecycleStore();
    }
}
