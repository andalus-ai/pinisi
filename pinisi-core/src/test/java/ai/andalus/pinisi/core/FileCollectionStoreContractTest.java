package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.CollectionStore;
import ai.andalus.pinisi.testkit.CollectionStoreContract;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

class FileCollectionStoreContractTest extends CollectionStoreContract {
    @TempDir Path temp;
    @Override protected CollectionStore createCollectionStore() { return new FileCollectionStore(temp); }
}
