package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.EmbeddingVector;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.VectorMatch;
import ai.andalus.pinisi.api.VectorRecord;
import java.util.Collection;
import java.util.List;

/**
 * Collection-scoped vector persistence and similarity search.
 *
 * <p>The collection descriptor is supplied on each operation so implementations
 * can validate the collection's canonical embedding space without depending on
 * a catalog implementation.</p>
 */
public interface VectorStore extends CollectionDataStore {
    void upsert(CollectionDescriptor collection, VectorRecord record);

    /** Implementations must validate the complete batch before making it visible. */
    void upsertAll(CollectionDescriptor collection, Collection<VectorRecord> records);

    List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query, int limit);

    /**
     * Searches only records of the requested document modality.
     *
     * <p>The compatibility implementation filters an unbounded result from the
     * original search method. Stores should override this method to apply the
     * modality predicate before ranking and limiting.</p>
     */
    default List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query,
                                     MediaType documentModality, int limit) {
        if (documentModality == null) throw new NullPointerException("documentModality");
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        return search(collection, query, Integer.MAX_VALUE).stream()
                .filter(match -> match.record().embedding().modality() == documentModality)
                .limit(limit)
                .toList();
    }

    boolean delete(String collectionId, String vectorId);

    long count(String collectionId);
}
