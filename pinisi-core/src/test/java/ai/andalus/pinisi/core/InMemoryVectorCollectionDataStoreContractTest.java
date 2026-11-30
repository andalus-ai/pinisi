package ai.andalus.pinisi.core;
import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.CollectionDataStore;
import ai.andalus.pinisi.testkit.CollectionDataStoreContract;
import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.time.Instant;
class InMemoryVectorCollectionDataStoreContractTest extends CollectionDataStoreContract {
 private final InMemoryVectorStore store=new InMemoryVectorStore();
 private final EmbeddingSpace space=new EmbeddingSpace("contract-vector-data","test","model","1",3,"cosine");
 @Override protected CollectionDataStore createDataStore(){return store;}
 @Override protected long seed(String id){
  var now=Instant.parse("2026-01-01T00:00:00Z"); var definition=new CollectionDefinition(id,id,"",space,Set.of(MediaType.IMAGE),Map.of());
  var collection=new CollectionDescriptor(definition,now,now); var asset=new Asset("asset-"+id,id,"test",id,MediaType.IMAGE,URI.create("file:///contract/"+id),Map.of());
  store.upsert(collection,new VectorRecord("vector-"+id,asset,new EmbeddingVector(space,MediaType.IMAGE,new float[]{1,0,0}),Map.of())); return 1;
 }
 @Override protected long count(String id){return store.count(id);}
}