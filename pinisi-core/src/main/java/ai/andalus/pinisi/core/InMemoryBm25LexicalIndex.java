package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.LexicalDocument;
import ai.andalus.pinisi.api.LexicalMatch;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.ResultGranularity;
import ai.andalus.pinisi.spi.LexicalIndex;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe in-memory inverted index using BM25 (Okapi) scoring.
 *
 * <p>This is a deterministic baseline and test implementation, not a durable
 * or distributed index. Tokenization is Unicode letter/digit based, lowercase,
 * and deliberately performs no stemming or stop-word removal.</p>
 */
public final class InMemoryBm25LexicalIndex implements LexicalIndex {
    private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final double DEFAULT_K1 = 1.2d;
    private static final double DEFAULT_B = 0.75d;

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, CollectionState> collections = new HashMap<>();
    private final double k1;
    private final double b;

    public InMemoryBm25LexicalIndex() {
        this(DEFAULT_K1, DEFAULT_B);
    }

    public InMemoryBm25LexicalIndex(double k1, double b) {
        if (!Double.isFinite(k1) || k1 <= 0) throw new IllegalArgumentException("k1 must be positive and finite");
        if (!Double.isFinite(b) || b < 0 || b > 1) throw new IllegalArgumentException("b must be between 0 and 1");
        this.k1 = k1;
        this.b = b;
    }

    @Override
    public String storeId() {
        return "in-memory-bm25-lexical-index";
    }

    @Override
    public void upsert(CollectionDescriptor collection, LexicalDocument document) {
        upsertAll(collection, List.of(document));
    }

    @Override
    public void upsertAll(CollectionDescriptor collection, Collection<LexicalDocument> documents) {
        if (collection == null) throw new NullPointerException("collection");
        if (documents == null) throw new NullPointerException("documents");
        List<IndexedDocument> prepared = new ArrayList<>(documents.size());
        Set<String> ids = new HashSet<>();
        for (LexicalDocument document : documents) {
            if (document == null) throw new NullPointerException("document");
            validateCollection(collection, document);
            if (!ids.add(document.id())) {
                throw new IllegalArgumentException("duplicate lexical document id in batch: " + document.id());
            }
            prepared.add(index(document));
        }

        lock.writeLock().lock();
        try {
            CollectionState state = collections.computeIfAbsent(collection.id(), ignored -> new CollectionState());
            for (IndexedDocument document : prepared) {
                remove(state, document.document().id());
                add(state, document);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public boolean delete(String collectionId, String documentId) {
        requireText(collectionId, "collectionId");
        requireText(documentId, "documentId");
        lock.writeLock().lock();
        try {
            CollectionState state = collections.get(collectionId);
            return state != null && remove(state, documentId);
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public long deleteAsset(String collectionId, String assetId) {
        requireText(collectionId, "collectionId");
        requireText(assetId, "assetId");
        lock.writeLock().lock();
        try {
            CollectionState state = collections.get(collectionId);
            if (state == null) return 0;
            List<String> ids = state.documents.entrySet().stream()
                    .filter(entry -> entry.getValue().document().asset().id().equals(assetId))
                    .map(Map.Entry::getKey).toList();
            ids.forEach(id -> remove(state, id));
            return ids.size();
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public List<LexicalMatch> search(CollectionDescriptor collection, String query,
                                     Set<MediaType> targetModalities,
                                     Map<String, String> metadataFilters,
                                     int offset, int limit) {
        if (collection == null) throw new NullPointerException("collection");
        if (query == null) throw new NullPointerException("query");
        if (targetModalities == null) throw new NullPointerException("targetModalities");
        if (metadataFilters == null) throw new NullPointerException("metadataFilters");
        if (offset < 0 || limit < 1) throw new IllegalArgumentException("offset must be non-negative and limit positive");
        List<String> terms = List.copyOf(tokenize(query));
        if (terms.isEmpty() || targetModalities.isEmpty()) return List.of();

        lock.readLock().lock();
        try {
            CollectionState state = collections.get(collection.id());
            if (state == null || state.documents.isEmpty()) return List.of();
            int documentCount = state.documents.size();
            double averageLength = (double) state.totalTokens / documentCount;
            if (averageLength == 0) return List.of();

            Set<String> candidateIds = new LinkedHashSet<>();
            for (String term : terms) {
                Set<String> posting = state.postings.get(term);
                if (posting != null) candidateIds.addAll(posting);
            }

            List<LexicalMatch> matches = new ArrayList<>();
            for (String id : candidateIds) {
                IndexedDocument indexed = state.documents.get(id);
                LexicalDocument document = indexed.document();
                if (!targetModalities.contains(document.asset().mediaType())) continue;
                if (!matchesFilters(document, metadataFilters)) continue;
                double score = score(indexed, terms, state, documentCount, averageLength);
                if (score > 0) matches.add(new LexicalMatch(document, score));
            }
            matches.sort(Comparator.comparingDouble(LexicalMatch::score).reversed()
                    .thenComparing(match -> match.document().asset().id())
                    .thenComparing(match -> match.document().id()));
            return matches.stream().skip(offset).limit(limit).toList();
        } finally {
            lock.readLock().unlock();
        }
    }


    @Override
    public List<LexicalMatch> search(CollectionDescriptor collection, String query,
                                     Set<MediaType> targetModalities,
                                     Map<String, String> metadataFilters,
                                     ResultGranularity granularity, int offset, int limit) {
        if (granularity == null) throw new NullPointerException("granularity");
        if (offset < 0 || limit < 1) {
            throw new IllegalArgumentException("offset must be non-negative and limit positive");
        }
        if (granularity == ResultGranularity.SEGMENT) {
            return search(collection, query, targetModalities, metadataFilters, offset, limit);
        }

        // Aggregate all matching documents by parent asset before applying pagination.
        Map<String, LexicalMatch> bestByAsset = new HashMap<>();
        for (LexicalMatch match : search(collection, query, targetModalities,
                metadataFilters, 0, Integer.MAX_VALUE)) {
            bestByAsset.merge(match.document().asset().id(), match,
                    (left, right) -> left.score() >= right.score() ? left : right);
        }
        return bestByAsset.values().stream()
                .sorted(Comparator.comparingDouble(LexicalMatch::score).reversed()
                        .thenComparing(match -> match.document().asset().id())
                        .thenComparing(match -> match.document().id()))
                .skip(offset).limit(limit).toList();
    }

    @Override
    public long count(String collectionId) {
        requireText(collectionId, "collectionId");
        lock.readLock().lock();
        try {
            CollectionState state = collections.get(collectionId);
            return state == null ? 0 : state.documents.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public long deleteCollection(String collectionId) {
        requireText(collectionId, "collectionId");
        lock.writeLock().lock();
        try {
            CollectionState removed = collections.remove(collectionId);
            return removed == null ? 0 : removed.documents.size();
        } finally {
            lock.writeLock().unlock();
        }
    }

    private double score(IndexedDocument document, List<String> terms, CollectionState state,
                         int documentCount, double averageLength) {
        double score = 0;
        double lengthNormalization = 1.0d - b + b * document.length() / averageLength;
        for (String term : terms) {
            int termFrequency = document.termFrequencies().getOrDefault(term, 0);
            if (termFrequency == 0) continue;
            int documentFrequency = state.postings.get(term).size();
            double inverseDocumentFrequency = Math.log(1.0d
                    + (documentCount - documentFrequency + 0.5d) / (documentFrequency + 0.5d));
            double numerator = termFrequency * (k1 + 1.0d);
            double denominator = termFrequency + k1 * lengthNormalization;
            score += inverseDocumentFrequency * numerator / denominator;
        }
        return score;
    }

    private static boolean matchesFilters(LexicalDocument document, Map<String, String> filters) {
        return filters.entrySet().stream().allMatch(filter ->
                filter.getValue().equals(document.metadata().get(filter.getKey()))
                || filter.getValue().equals(document.asset().metadata().get(filter.getKey()))
                || document.segment().map(segment -> filter.getValue().equals(
                        segment.metadata().get(filter.getKey()))).orElse(false));
    }

    private static void validateCollection(CollectionDescriptor collection, LexicalDocument document) {
        if (!collection.id().equals(document.collectionId())) {
            throw new IllegalArgumentException("Lexical document belongs to collection "
                    + document.collectionId() + ", not " + collection.id());
        }
        if (!collection.definition().indexedModalities().contains(document.asset().mediaType())) {
            throw new IllegalArgumentException("Collection " + collection.id()
                    + " does not index asset modality " + document.asset().mediaType());
        }
    }

    private static IndexedDocument index(LexicalDocument document) {
        Map<String, Integer> frequencies = new HashMap<>();
        for (String token : tokenizeWithRepeats(document.text())) frequencies.merge(token, 1, Integer::sum);
        if (frequencies.isEmpty()) throw new IllegalArgumentException("document text must contain searchable tokens");
        int length = frequencies.values().stream().mapToInt(Integer::intValue).sum();
        return new IndexedDocument(document, Map.copyOf(frequencies), length);
    }

    /** Distinct query terms in first-occurrence order (a repeated query term does not double-count). */
    private static Set<String> tokenize(String text) {
        return new LinkedHashSet<>(tokenizeWithRepeats(text));
    }

    /** Every token occurrence in order; document term frequency and length depend on repeats. */
    private static List<String> tokenizeWithRepeats(String text) {
        List<String> tokens = new ArrayList<>();
        Matcher matcher = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) tokens.add(matcher.group());
        return tokens;
    }

    private static void add(CollectionState state, IndexedDocument document) {
        state.documents.put(document.document().id(), document);
        state.totalTokens += document.length();
        for (String term : document.termFrequencies().keySet()) {
            state.postings.computeIfAbsent(term, ignored -> new HashSet<>()).add(document.document().id());
        }
    }

    private static boolean remove(CollectionState state, String documentId) {
        IndexedDocument previous = state.documents.remove(documentId);
        if (previous == null) return false;
        state.totalTokens -= previous.length();
        for (String term : previous.termFrequencies().keySet()) {
            Set<String> posting = state.postings.get(term);
            posting.remove(documentId);
            if (posting.isEmpty()) state.postings.remove(term);
        }
        return true;
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value;
    }

    private record IndexedDocument(LexicalDocument document, Map<String, Integer> termFrequencies, int length) { }

    private static final class CollectionState {
        private final Map<String, IndexedDocument> documents = new HashMap<>();
        private final Map<String, Set<String>> postings = new HashMap<>();
        private long totalTokens;
    }
}
