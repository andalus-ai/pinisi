package ai.andalus.pinisi.core;
import ai.andalus.pinisi.spi.CollectionStore;
import ai.andalus.pinisi.testkit.CollectionStoreContract;
class InMemoryCollectionStoreContractTest extends CollectionStoreContract {
 @Override protected CollectionStore createCollectionStore(){return new InMemoryCollectionStore();}
}