package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import ai.andalus.pinisi.testkit.AssetIngestionLeaseStoreContract;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class FileAssetIngestionLeaseStoreContractTest extends AssetIngestionLeaseStoreContract {
    @TempDir Path directory;
    @Override protected AssetIngestionLeaseStore createAssetIngestionLeaseStore() {
        return new FileAssetIngestionLeaseStore(directory);
    }
}
