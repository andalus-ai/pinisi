package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.EmbeddingVector;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.VectorMatch;
import ai.andalus.pinisi.api.VectorRecord;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Collection-scoped vector persistence and similarity search.
 * Implementations should apply modality and metadata predicates before ranking
 * and pagination, rather than filtering a truncated result set.
 */
public interface VectorStore extends CollectionDataStore {
    void upsert(CollectionDescriptor collection, VectorRecord record);

    /** Implementations must validate the complete batch before making it visible. */
    void upsertAll(CollectionDescriptor collection, Collection<VectorRecord> records);

    List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query, int limit);

    default List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query,
                                     MediaType documentModality, int limit) {
        return search(collection, query, documentModality, Map.of(), 0, limit);
    }

    /**
     * Search one target modality with exact metadata predicates and offset pagination.
     * Metadata matches against vector-record, segment, or parent-asset metadata.
     */
    default List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query,
                                     MediaType documentModality, Map<String, String> metadataFilters,
                                     int offset, int limit) {
        if (documentModality == null) throw new NullPointerException("documentModality");
        if (metadataFilters == null) throw new NullPointerException("metadataFilters");
        if (offset < 0 || limit < 1) throw new IllegalArgumentException("offset must be non-negative and limit positive");
        return search(collection, query, Integer.MAX_VALUE).stream()
                .filter(match -> match.record().asset().mediaType() == documentModality)
                .filter(match -> metadataFilters.entrySet().stream().allMatch(filter ->
                        filter.getValue().equals(match.record().metadata().get(filter.getKey()))
                        || filter.getValue().equals(match.record().asset().metadata().get(filter.getKey()))
                        || match.record().segment().map(segment -> filter.getValue().equals(
                                segment.metadata().get(filter.getKey()))).orElse(false)))
                .skip(offset).limit(limit).toList();
    }

    boolean delete(String collectionId, String vectorId);

    /**
     * Deletes every indexed vector owned by an asset, including all its segments.
     * Providers should override this operation; the default fails explicitly
     * rather than silently leaving segment records behind.
     */
    default long deleteAsset(String collectionId, String assetId) {
        throw new UnsupportedOperationException("This vector store does not support asset-scoped deletion");
    }

    long count(String collectionId);
}
