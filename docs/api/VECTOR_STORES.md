# Vector stores

Pinisi separates vector persistence from retrieval orchestration through the
`VectorStore` SPI. A store receives a `CollectionDescriptor` for every
operation; the descriptor is the authoritative collection namespace and
embedding-space contract.

## Records and identity

A `VectorRecord` has a stable vector ID, its parent `Asset`, an optional
`MediaSegment`, an `EmbeddingVector`, and optional record metadata. The vector
ID is scoped to the collection. Multiple records may belong to one asset:
one coarse asset vector and any number of segment vectors. Segment identity
is retained independently; do not overwrite one segment with another merely
because they share a parent asset.

The embedding modality describes the indexed representation. It must match
the segment modality when a segment is present, otherwise it must match the
asset modality. The collection's indexed modalities and search target
modality refer to the parent asset type. This distinction allows, for example,
a TEXT embedding of a transcript segment to retrieve its parent VIDEO asset.

## Compatibility rules

- Writes must target the collection named by the parent asset.
- The vector's embedding space must equal the collection's configured space.
- The parent asset modality must be enabled in the collection's indexed modalities.
- The embedding modality must match the indexed representation modality.
- Queries must use the collection's configured embedding space.
- Batch writes validate every record before publishing any record.

An incompatible query or write is rejected explicitly; it is never treated as
an empty result set. The in-memory implementation currently supports cosine
similarity and orders equal scores by vector ID for deterministic results. Its
granularity-aware search aggregates the complete filtered candidate set by
parent asset before applying offset/limit in `ASSET` mode, and returns each
matching vector record in `SEGMENT` mode. Durable providers should implement
the same ordering and pagination contract using native grouping rather than
the SPI compatibility fallback.

## Lifecycle operations

The SPI supports single and batch upsert, collection-scoped search, deletion
of one vector, asset-scoped deletion of all asset and segment vectors, counting,
and removal of all vectors in one collection. Asset deletion must be idempotent
and must not affect another asset or collection. Provider implementations
that do not yet support asset-scoped deletion fail explicitly through the
default SPI method rather than silently leaving orphaned segments.

Collection cleanup is coordinated with the collection catalog and every
registered data store by the lifecycle coordinator.

## Enforcing deletion visibility

Wrap each application-facing vector store with `DeletionAwareVectorStore`,
using the same `CollectionDeletionJournal` as the lifecycle coordinator and a
`DeletionAwareCollectionCatalog` for collection resolution. The decorator
checks the journal and resolves the current canonical descriptor before every
read or mutation, so stale descriptors cannot be used to bypass a pending
tombstone or an updated collection definition.

The decorator guards search, upsert, batch upsert, single-vector deletion,
asset-scoped deletion, and count. Its `deleteCollection` method intentionally
delegates without a visibility check: the lifecycle coordinator must be able
to finish cleanup after the tombstone is written. Register the underlying
store with the coordinator, not the decorator, to keep cleanup ownership
unambiguous.

The check is performed at operation entry. An operation that passed its
visibility check before a concurrent deletion tombstone is committed may
finish; the decorator does not claim a distributed lock across catalog,
journal, and vector storage. Applications must route all user-facing vector
access through the decorator and must not expose the raw store.

`InMemoryVectorStore` is a thread-safe process-local implementation for
embedded applications and tests, not a durable production database.
