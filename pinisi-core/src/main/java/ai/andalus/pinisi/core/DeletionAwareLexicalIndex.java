package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.CollectionCatalog;
import ai.andalus.pinisi.api.CollectionDeletionInProgressException;
import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.CollectionNotFoundException;
import ai.andalus.pinisi.api.LexicalDocument;
import ai.andalus.pinisi.api.LexicalMatch;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.spi.CollectionDeletionJournal;
import ai.andalus.pinisi.spi.CollectionDeletionStatus;
import ai.andalus.pinisi.spi.LexicalIndex;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Enforces collection tombstone visibility at the lexical-index access boundary. */
public final class DeletionAwareLexicalIndex implements LexicalIndex {
    private final LexicalIndex delegate;
    private final CollectionCatalog catalog;
    private final CollectionDeletionJournal journal;

    public DeletionAwareLexicalIndex(LexicalIndex delegate, CollectionCatalog catalog,
                                     CollectionDeletionJournal journal) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.journal = Objects.requireNonNull(journal, "journal");
    }

    @Override public String storeId() { return delegate.storeId(); }

    @Override public void upsert(CollectionDescriptor collection, LexicalDocument document) {
        delegate.upsert(requireVisible(collection), document);
    }

    @Override public void upsertAll(CollectionDescriptor collection, Collection<LexicalDocument> documents) {
        delegate.upsertAll(requireVisible(collection), documents);
    }

    @Override public boolean delete(String collectionId, String documentId) {
        requireVisible(collectionId);
        return delegate.delete(collectionId, documentId);
    }

    @Override public long deleteAsset(String collectionId, String assetId) {
        requireVisible(collectionId);
        return delegate.deleteAsset(collectionId, assetId);
    }

    @Override public List<LexicalMatch> search(CollectionDescriptor collection, String query,
            Set<MediaType> targetModalities, Map<String, String> metadataFilters, int offset, int limit) {
        return delegate.search(requireVisible(collection), query, targetModalities, metadataFilters, offset, limit);
    }

    @Override public long count(String collectionId) {
        requireVisible(collectionId);
        return delegate.count(collectionId);
    }

    /** Collection lifecycle cleanup must remain possible after a tombstone is written. */
    @Override public long deleteCollection(String collectionId) {
        return delegate.deleteCollection(collectionId);
    }

    private CollectionDescriptor requireVisible(CollectionDescriptor requested) {
        Objects.requireNonNull(requested, "collection");
        return requireVisible(requested.id());
    }

    private CollectionDescriptor requireVisible(String collectionId) {
        if (collectionId == null || collectionId.isBlank()) {
            throw new IllegalArgumentException("collectionId must not be blank");
        }
        journal.find(collectionId)
                .filter(operation -> operation.status() != CollectionDeletionStatus.COMPLETED)
                .ifPresent(operation -> { throw new CollectionDeletionInProgressException(collectionId); });
        return catalog.find(collectionId).orElseThrow(() -> new CollectionNotFoundException(collectionId));
    }
}
