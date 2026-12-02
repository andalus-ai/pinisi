package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.SegmentManifestStore;
import ai.andalus.pinisi.testkit.SegmentManifestStoreContract;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;

class FileSegmentManifestStoreContractTest extends SegmentManifestStoreContract {
    @TempDir Path temp;
    @Override protected SegmentManifestStore createSegmentManifestStore() {
        return new FileSegmentManifestStore(temp);
    }
}
