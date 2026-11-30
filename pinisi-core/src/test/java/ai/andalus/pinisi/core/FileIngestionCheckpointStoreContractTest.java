package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.IngestionCheckpointStore;
import ai.andalus.pinisi.testkit.IngestionCheckpointStoreContract;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

class FileIngestionCheckpointStoreContractTest extends IngestionCheckpointStoreContract {
    @TempDir Path temp;
    @Override protected IngestionCheckpointStore createCheckpointStore() { return new FileIngestionCheckpointStore(temp); }
}
