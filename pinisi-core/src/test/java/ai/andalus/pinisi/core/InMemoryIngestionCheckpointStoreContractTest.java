package ai.andalus.pinisi.core;

import ai.andalus.pinisi.spi.IngestionCheckpointStore;
import ai.andalus.pinisi.testkit.IngestionCheckpointStoreContract;

class InMemoryIngestionCheckpointStoreContractTest extends IngestionCheckpointStoreContract {
    @Override protected IngestionCheckpointStore createCheckpointStore() {
        return new InMemoryIngestionCheckpointStore();
    }
}
