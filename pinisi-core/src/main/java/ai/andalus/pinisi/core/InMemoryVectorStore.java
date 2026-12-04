package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.EmbeddingVector;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.ResultGranularity;
import ai.andalus.pinisi.api.VectorMatch;
import ai.andalus.pinisi.api.VectorRecord;
import ai.andalus.pinisi.spi.VectorStore;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Thread-safe, process-local vector store intended for embedded use and tests. */
public final class InMemoryVectorStore implements VectorStore {
    private final ConcurrentMap<Key, VectorRecord> records = new ConcurrentHashMap<>();

    @Override public String storeId() { return "in-memory-vector-store"; }

    @Override
    public void upsert(CollectionDescriptor collection, VectorRecord record) {
        upsertAll(collection, List.of(record));
    }

    @Override
    public synchronized void upsertAll(CollectionDescriptor collection, Collection<VectorRecord> batch) {
        var validated = validateBatch(collection, batch);
        for (VectorRecord record : validated) records.put(new Key(collection.id(), record.id()), record);
    }

    /** Validates a whole batch without applying it; durable wrappers log only batches that pass this. */
    List<VectorRecord> validateBatch(CollectionDescriptor collection, Collection<VectorRecord> batch) {
        Objects.requireNonNull(collection, "collection");
        Objects.requireNonNull(batch, "records");
        var validated = new ArrayList<VectorRecord>(batch.size());
        var ids = new java.util.HashSet<String>();
        for (VectorRecord record : batch) {
            validate(collection, record);
            if (!ids.add(record.id())) throw new IllegalArgumentException("Duplicate vector id in batch: " + record.id());
            validated.add(record);
        }
        return validated;
    }

    /** Re-inserts a record that was validated when it was first written (log replay has no descriptor). */
    synchronized void restore(VectorRecord record) {
        records.put(new Key(record.collectionId(), record.id()), record);
    }

    synchronized boolean contains(String collectionId, String vectorId) {
        return records.containsKey(new Key(collectionId, vectorId));
    }

    synchronized long assetRecordCount(String collectionId, String assetId) {
        return records.entrySet().stream().filter(e -> e.getKey().collectionId.equals(collectionId))
                .filter(e -> e.getValue().asset().id().equals(assetId)).count();
    }

    synchronized long size() { return records.size(); }

    /** All live records in a deterministic order (collection, then vector id). */
    synchronized List<VectorRecord> snapshot() {
        return records.entrySet().stream()
                .sorted(java.util.Map.Entry.<Key, VectorRecord>comparingByKey(
                        java.util.Comparator.comparing((Key k) -> k.collectionId).thenComparing(k -> k.vectorId)))
                .map(java.util.Map.Entry::getValue).toList();
    }

    @Override
    public synchronized List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query, int limit) {
        return searchInternal(collection, query, null, Map.of(), 0, limit);
    }

    @Override
    public synchronized List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query,
                                                  MediaType documentModality, int limit) {
        Objects.requireNonNull(documentModality, "documentModality");
        return searchInternal(collection, query, documentModality, Map.of(), 0, limit);
    }

    @Override
    public synchronized List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query,
            MediaType documentModality, java.util.Map<String, String> metadataFilters, int offset, int limit) {
        Objects.requireNonNull(documentModality, "documentModality");
        Objects.requireNonNull(metadataFilters, "metadataFilters");
        return searchInternal(collection, query, documentModality, metadataFilters, offset, limit);
    }

    private List<VectorMatch> searchInternal(CollectionDescriptor collection, EmbeddingVector query,
            MediaType documentModality, java.util.Map<String, String> metadataFilters, int offset, int limit) {
        Objects.requireNonNull(collection, "collection");
        Objects.requireNonNull(query, "query");
        if (offset < 0 || limit < 0) throw new IllegalArgumentException("offset and limit must not be negative");
        validateSpace(collection, query);
        if (limit == 0) return List.of();
        return records.entrySet().stream()
                .filter(entry -> entry.getKey().collectionId.equals(collection.id()))
                .map(entry -> entry.getValue())
                .filter(record -> record.embedding().space().equals(collection.definition().embeddingSpace()))
                .filter(record -> documentModality == null || record.asset().mediaType() == documentModality)
                .filter(record -> metadataFilters.entrySet().stream().allMatch(filter ->
                        filter.getValue().equals(record.metadata().get(filter.getKey()))
                        || filter.getValue().equals(record.asset().metadata().get(filter.getKey()))
                        || record.segment().map(segment -> filter.getValue().equals(
                                segment.metadata().get(filter.getKey()))).orElse(false)))
                .map(record -> new VectorMatch(record, similarity(query, record.embedding(),
                        collection.definition().embeddingSpace().metric())))
                .sorted(Comparator.comparingDouble(VectorMatch::score).reversed()
                        .thenComparing(match -> match.record().id()))
                .skip(offset).limit(limit).toList();
    }


    @Override
    public synchronized List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query,
            MediaType documentModality, Map<String, String> metadataFilters,
            ResultGranularity granularity, int offset, int limit) {
        Objects.requireNonNull(granularity, "granularity");
        Objects.requireNonNull(metadataFilters, "metadataFilters");
        if (offset < 0 || limit < 1) {
            throw new IllegalArgumentException("offset must be non-negative and limit positive");
        }
        if (granularity == ResultGranularity.SEGMENT) {
            return searchInternal(collection, query, documentModality, metadataFilters, offset, limit);
        }

        // Aggregate the complete filtered candidate set before applying pagination.
        Map<String, VectorMatch> bestByAsset = new HashMap<>();
        for (VectorMatch match : searchInternal(collection, query, documentModality,
                metadataFilters, 0, Integer.MAX_VALUE)) {
            bestByAsset.merge(match.record().asset().id(), match,
                    (left, right) -> left.score() >= right.score() ? left : right);
        }
        return bestByAsset.values().stream()
                .sorted(Comparator.comparingDouble(VectorMatch::score).reversed()
                        .thenComparing(match -> match.record().asset().id())
                        .thenComparing(match -> match.record().id()))
                .skip(offset).limit(limit).toList();
    }

    @Override public synchronized boolean delete(String collectionId, String vectorId) {
        return records.remove(new Key(requireText(collectionId, "collectionId"),
                requireText(vectorId, "vectorId"))) != null;
    }

    /** Vector ids of the asset's records that a write under {@code currentFencingToken} supersedes. */
    synchronized List<String> supersededVectorIds(String collectionId, String assetId, long currentFencingToken) {
        String collection = requireText(collectionId, "collectionId");
        String asset = requireText(assetId, "assetId");
        if (currentFencingToken < 0) throw new IllegalArgumentException("currentFencingToken must not be negative");
        return records.entrySet().stream()
                .filter(entry -> entry.getKey().collectionId.equals(collection))
                .filter(entry -> entry.getValue().asset().id().equals(asset))
                .filter(entry -> ai.andalus.pinisi.api.AssetIngestionLeaseMetadata.fencingToken(entry.getValue().metadata())
                        .map(token -> token < currentFencingToken).orElse(true))
                .map(entry -> entry.getKey().vectorId).toList();
    }

    @Override public synchronized long deleteSupersededByFencingToken(String collectionId, String assetId, long currentFencingToken) {
        List<String> superseded = supersededVectorIds(collectionId, assetId, currentFencingToken);
        for (String vectorId : superseded) records.remove(new Key(collectionId, vectorId));
        return superseded.size();
    }

    @Override public synchronized long deleteAsset(String collectionId, String assetId) {
        String collection = requireText(collectionId, "collectionId");
        String asset = requireText(assetId, "assetId");
        long before = records.entrySet().stream()
                .filter(entry -> entry.getKey().collectionId.equals(collection))
                .filter(entry -> entry.getValue().asset().id().equals(asset)).count();
        records.entrySet().removeIf(entry -> entry.getKey().collectionId.equals(collection)
                && entry.getValue().asset().id().equals(asset));
        return before;
    }

    @Override public synchronized long count(String collectionId) {
        String id = requireText(collectionId, "collectionId");
        return records.keySet().stream().filter(key -> key.collectionId.equals(id)).count();
    }

    @Override public synchronized long deleteCollection(String collectionId) {
        String id = requireText(collectionId, "collectionId");
        long before = count(id);
        records.keySet().removeIf(key -> key.collectionId.equals(id));
        return before;
    }

    private static void validate(CollectionDescriptor collection, VectorRecord record) {
        Objects.requireNonNull(record, "record");
        if (!collection.id().equals(record.collectionId()))
            throw new IllegalArgumentException("Vector record belongs to a different collection");
        if (!collection.definition().indexedModalities().contains(record.asset().mediaType()))
            throw new IllegalArgumentException("Collection does not index asset modality: " + record.asset().mediaType());
        validateSpace(collection, record.embedding());
    }

    private static void validateSpace(CollectionDescriptor collection, EmbeddingVector vector) {
        if (!collection.definition().embeddingSpace().equals(vector.space()))
            throw new EmbeddingSpaceMismatchException("Vector embedding space does not match collection " + collection.id());
    }

    private static double similarity(EmbeddingVector query, EmbeddingVector candidate, String metric) {
        if (!"cosine".equalsIgnoreCase(metric))
            throw new IllegalArgumentException("Unsupported in-memory similarity metric: " + metric);
        float[] left = query.values(), right = candidate.values();
        double dot = 0, leftNorm = 0, rightNorm = 0;
        for (int i = 0; i < left.length; i++) {
            dot += (double) left[i] * right[i];
            leftNorm += (double) left[i] * left[i];
            rightNorm += (double) right[i] * right[i];
        }
        return leftNorm == 0 || rightNorm == 0 ? 0 : dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value;
    }

    private record Key(String collectionId, String vectorId) {}
}
