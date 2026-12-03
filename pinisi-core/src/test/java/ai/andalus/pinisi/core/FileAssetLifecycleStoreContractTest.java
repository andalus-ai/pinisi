package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.AssetLifecycleStore;
import ai.andalus.pinisi.testkit.AssetLifecycleStoreContract;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class FileAssetLifecycleStoreContractTest extends AssetLifecycleStoreContract {
    @TempDir Path directory;
    @Override protected AssetLifecycleStore createAssetLifecycleStore() {
        return new FileAssetLifecycleStore(directory);
    }
}
