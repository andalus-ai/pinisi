# Lexical indexes

Pinisi separates extracted searchable text from the original media asset. A
`LexicalDocument` associates a stable document ID, parent `Asset`, optional
`MediaSegment`, extracted text and optional metadata. The text may come from
document extraction, OCR, captions, tags or speech transcripts; it is derived
index content, not a copy of the original media object. A parent asset can
therefore own multiple lexical documents, each tied to a different temporal or
structural segment.

## SPI contract

`LexicalIndex` is collection-scoped and participates in collection lifecycle
cleanup through `CollectionDataStore`. Implementations provide single/batch
upsert, document deletion, asset-scoped deletion of all child documents,
count, collection deletion and search with target modality constraints,
exact metadata filters and offset pagination.

Document IDs are scoped to a collection. Replacing a document must remove its
old terms before publishing the new representation. Batch writes validate the
complete batch before making it visible. Collection and asset deletion must
be idempotent. The default asset-deletion SPI method fails explicitly when a
provider has not implemented it, rather than leaving segment records behind.

## Modality and position

The parent asset modality is the search target modality and must be enabled
for the collection. The segment modality describes the indexed representation
and may differ. For example, transcript text is a TEXT segment positioned on
an AUDIO or VIDEO asset timeline; a document chunk may be a TEXT segment with
a structural page/chunk position. Search by target asset modality returns the
parent asset and the exact matched segment.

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
candidate documents by parent asset modality and metadata from the lexical
document, segment or parent asset, then ranks deterministically. Granularity-aware
search aggregates the complete matching set by parent asset before pagination
in `ASSET` mode and preserves each lexical segment in `SEGMENT` mode. Durable
providers must preserve this behavior and deterministic tie-breaking. The
in-memory implementation is intended for tests and embedded development, not
durable production storage.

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
