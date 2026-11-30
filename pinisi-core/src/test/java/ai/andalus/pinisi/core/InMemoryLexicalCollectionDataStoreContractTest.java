package ai.andalus.pinisi.core;
import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.CollectionDataStore;
import ai.andalus.pinisi.testkit.CollectionDataStoreContract;
import java.net.URI;
import java.util.Map;
class InMemoryLexicalCollectionDataStoreContractTest extends CollectionDataStoreContract {
 private final InMemoryBm25LexicalIndex index=new InMemoryBm25LexicalIndex();
 @Override protected CollectionDataStore createDataStore(){return index;}
 @Override protected long seed(String id){
  var now=java.time.Instant.parse("2026-01-01T00:00:00Z"); var space=new EmbeddingSpace("contract-lexical-data","test","model","1",3,"cosine");
  var definition=new CollectionDefinition(id,id,"",space,java.util.Set.of(MediaType.DOCUMENT),Map.of()); var collection=new CollectionDescriptor(definition,now,now);
  var asset=new Asset("asset-"+id,id,"test",id,MediaType.DOCUMENT,URI.create("file:///contract/"+id),Map.of());
  index.upsert(collection,new LexicalDocument("document-"+id,asset,"contract lifecycle content",Map.of())); return 1;
 }
 @Override protected long count(String id){return index.count(id);}
}