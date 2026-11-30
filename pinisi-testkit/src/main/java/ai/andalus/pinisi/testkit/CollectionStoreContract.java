package ai.andalus.pinisi.testkit;
import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.CollectionStore;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
/** Reusable CRUD and compare-and-set contract for CollectionStore providers. */
public abstract class CollectionStoreContract {
 private static final EmbeddingSpace SPACE=new EmbeddingSpace("pinisi-collection-contract","test","contract-model","1",3,"cosine");
 protected abstract CollectionStore createCollectionStore();
 @Test
    protected void createsFindsListsAndDeletesCollectionsIdempotently(){
  var store=createCollectionStore(); var first=descriptor("contract-collection-a"); var second=descriptor("contract-collection-b");
  assertTrue(store.create(first)); assertTrue(store.create(second)); assertFalse(store.create(first));
  assertEquals(first,store.find(first.id()).orElseThrow());
  assertEquals(Set.of(first.id(),second.id()),store.list().stream().map(CollectionDescriptor::id).collect(java.util.stream.Collectors.toSet()));
  assertTrue(store.delete(first.id())); assertFalse(store.delete(first.id())); assertTrue(store.find(first.id()).isEmpty()); assertTrue(store.find(second.id()).isPresent());
 }
 @Test
    protected void replacesOnlyTheExpectedDescriptor(){
  var store=createCollectionStore(); var original=descriptor("contract-collection-cas"); var replacement=updated(original,"updated");
  assertTrue(store.create(original)); assertTrue(store.replace(original,replacement));
  assertEquals(replacement,store.find(original.id()).orElseThrow());
  assertFalse(store.replace(original,updated(original,"stale"))); assertEquals(replacement,store.find(original.id()).orElseThrow());
 }
 private static CollectionDescriptor descriptor(String id){var now=Instant.parse("2026-01-01T00:00:00Z");return new CollectionDescriptor(definition(id,id),now,now);}
 private static CollectionDescriptor updated(CollectionDescriptor original,String name){return new CollectionDescriptor(definition(original.id(),name),original.createdAt(),original.updatedAt().plusSeconds(1));}
 private static CollectionDefinition definition(String id,String name){return new CollectionDefinition(id,name,"",SPACE,Set.of(MediaType.IMAGE),Map.of());}
}