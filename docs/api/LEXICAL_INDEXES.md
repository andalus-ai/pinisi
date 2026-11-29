# Lexical indexes

Pinisi separates extracted searchable text from the original media asset. A
`LexicalDocument` associates a stable document ID, parent `Asset`, extracted
text and optional metadata. The text may come from document extraction, OCR,
captions, tags or speech transcripts; it is derived index content, not a copy
of the original media object.

## SPI contract

`LexicalIndex` is collection-scoped and participates in collection lifecycle
cleanup through `CollectionDataStore`. Implementations provide single/batch
upsert, document deletion, count, collection deletion and search with target
modality constraints, exact metadata filters and offset pagination.

Document IDs are scoped to a collection. Replacing a document must remove its
old terms before publishing the new representation. Batch writes validate the
complete batch before making it visible. Collection deletion must be
idempotent.

## BM25 baseline

`InMemoryBm25LexicalIndex` provides a thread-safe inverted-index baseline
using Okapi BM25 with configurable (k_1) and (b) (defaults 1.2 and 0.75).
It uses Unicode letter/digit tokenization and lowercase normalization. It
does not perform stemming, stop-word removal, language-specific segmentation
or synonym expansion. These are explicit future analyzer capabilities, not
implicit behavior.

BM25 scores are relevance scores, not probabilities and not directly
comparable to dense cosine scores. The in-memory implementation computes
collection-level document frequency and average document length, filters
candidate documents by asset modality and metadata, then ranks deterministically.
It is intended for tests and embedded development, not durable production
storage.

## Lifecycle visibility

Register the underlying lexical index with the collection lifecycle
coordinator so collection deletion removes lexical data as well as vector
data. Expose `DeletionAwareLexicalIndex` at application/search boundaries,
using the same deletion journal and deletion-aware catalog as the coordinator.
It blocks reads and writes for tombstoned collections while allowing the
coordinator's `deleteCollection` cleanup operation.

## Text extraction ownership

The lexical index accepts already extracted text. It does not parse PDF,
perform OCR, decode audio/video, or run speech recognition. Those belong to
Pinisi ingestion and media-processing capabilities. This keeps analyzers and
extractors reusable and prevents duplicate codec/ASR implementations.
