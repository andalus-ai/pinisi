package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.LexicalDocument;
import ai.andalus.pinisi.api.LexicalMatch;
import ai.andalus.pinisi.api.MediaType;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Collection-scoped persistence and BM25-style search over extracted text. */
public interface LexicalIndex extends CollectionDataStore {
    void upsert(CollectionDescriptor collection, LexicalDocument document);

    /** Implementations validate the complete batch before making it visible. */
    void upsertAll(CollectionDescriptor collection, Collection<LexicalDocument> documents);

    boolean delete(String collectionId, String documentId);

    /** Deletes every indexed lexical document owned by an asset, including all its segments. */
    long deleteAsset(String collectionId, String assetId);

    List<LexicalMatch> search(CollectionDescriptor collection, String query,
                              Set<MediaType> targetModalities,
                              Map<String, String> metadataFilters,
                              int offset, int limit);

    long count(String collectionId);
}
