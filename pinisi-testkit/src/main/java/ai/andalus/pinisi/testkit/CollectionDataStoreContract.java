package ai.andalus.pinisi.testkit;
import ai.andalus.pinisi.spi.CollectionDataStore;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
/** Idempotent cleanup and namespace isolation contract for collection-owned stores. */
public abstract class CollectionDataStoreContract {
 protected abstract CollectionDataStore createDataStore();
 protected abstract long seed(String collectionId);
 protected abstract long count(String collectionId);
 @Test
    protected void deletesOnlyTheRequestedCollectionAndCanSafelyRetry(){
  var store=createDataStore(); assertNotNull(store.storeId()); assertFalse(store.storeId().isBlank());
  long removed=seed("contract-data-delete"); seed("contract-data-keep"); assertTrue(removed>0);
  assertEquals(removed,store.deleteCollection("contract-data-delete")); assertEquals(0,store.deleteCollection("contract-data-delete"));
  assertEquals(0,count("contract-data-delete")); assertTrue(count("contract-data-keep")>0);
 }
}