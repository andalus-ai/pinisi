package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.VectorStore;
import ai.andalus.pinisi.testkit.VectorStoreContract;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

class FileVectorStoreContractTest extends VectorStoreContract {
    @TempDir Path temp;
    private final List<FileVectorStore> opened = new ArrayList<>();

    @Override protected VectorStore createVectorStore() {
        var store = new FileVectorStore(temp);
        opened.add(store);
        return store;
    }

    @AfterEach void closeStores() { opened.forEach(FileVectorStore::close); }
}
