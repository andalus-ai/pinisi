package ai.andalus.pinisi.core;

import ai.andalus.pinisi.testkit.VectorStoreContract;
import ai.andalus.pinisi.spi.VectorStore;

/** Runs the shared SPI conformance suite against the in-memory reference provider. */
class InMemoryVectorStoreContractTest extends VectorStoreContract {
    @Override
    protected VectorStore createVectorStore() {
        return new InMemoryVectorStore();
    }
}
