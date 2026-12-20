# Ingestion Architecture

## Pipeline
1. Source registration and capability discovery.
2. Discovery with pagination and stable object identity.
3. Change detection using provider version/ETag and/or content fingerprint.
4. Asset upsert and ingestion job scheduling.
5. Bounded-memory media processing and representation extraction.
6. Segment and metadata normalization.
7. Embedding generation for configured embedding spaces.
8. Vector, metadata and optional lexical index persistence.
9. Completion/checkpoint update and metrics emission.

## Source identity and versioning
A source object is identified by its stable source ID and object key within a collection. A source version is an opaque provider revision token with an explicit kind: PROVIDER_VERSION, ETAG, CONTENT_FINGERPRINT, LAST_MODIFIED, or UNKNOWN. Do not assume an ETag is a content hash. Use a content fingerprint only when the connector can compute one reliably and within configured resource limits.

A changed source version is distinct ingestion work. The checkpoint identity should be deterministic for the source, collection, object key, and source version so retries converge on the same work item while a changed version receives a new checkpoint.

## Source connector contract
The MediaSource SPI separates object discovery, metadata inspection, and content access:

- `list(SourcePageRequest)` returns a bounded `SourcePage` with an opaque next cursor. Consumers pass the cursor back unchanged, detect repeated cursors and duplicate source keys, and treat either condition as an incomplete listing. The filesystem connector re-walks the tree for each page and retains only the requested page plus one look-ahead entry (O(page size) listing memory; O(N log page size) traversal work), rather than materializing and sorting the entire directory. The legacy `discover()` compatibility method remains eager.
- `stat(sourceKey)` inspects one object without opening its content and returns typed metadata, size, modification time, and source version when available.
- `open(sourceKey)` returns a caller-owned stream. The caller must close it.
- `openRange(sourceKey, ByteRange)` reads a zero-based byte range with a positive length. Providers should use native range requests or seekable channels rather than downloading the full object.

`SourceVersion` is optional when the provider cannot supply a trustworthy revision. Do not manufacture a content hash from an ETag or assume modification timestamps are globally unique. Legacy `discover()` and `open(Asset)` adapters remain for compatibility; their default implementations may eagerly enumerate the source and should not be used by large-source connectors.

## Checkpoints and recovery
IngestionCheckpoint is immutable progress for one source object version. It records the processing stage, an opaque stage/source cursor, status, revision, update time, and an optional failure summary. IngestionCheckpointStore is the provider-neutral persistence SPI:
- `pageByCollection(collectionId, pageSize, cursor)` returns a bounded page with an opaque continuation cursor. Providers define a stable traversal order; cursors do not imply snapshot consistency. The compatibility default pages over `listByCollection` and is not bounded-memory. `FileIngestionCheckpointStore` overrides it by scanning storage keys while retaining at most pageSize+1 decoded records (O(N log P) traversal work and O(P) retained checkpoint memory). This avoids collection-sized result materialization but does not yet avoid scanning the full directory on each page.

- create is idempotent by checkpoint ID and rejects duplicates.
- find retrieves one exact checkpoint.
- listIncomplete returns IN_PROGRESS and FAILED checkpoints for recovery/retry; COMPLETED work is excluded.
- replace is an atomic compare-and-set against the complete expected value and advances the revision by exactly one.

Checkpoint only after the corresponding durable writes have completed. A restart resumes from the last committed checkpoint; a stale worker must not overwrite a newer revision. Cursors are opaque and must not be interpreted by generic orchestration code. Asset-level and segment-level workflows may share a provider, but must never share checkpoint IDs. Asset-level recovery ignores legacy segment-stage checkpoints; newly written segment checkpoints are namespaced separately.

The in-memory provider is process-local and intended for embedded use/tests; it is not durable across restarts. Production deployments must supply a durable checkpoint provider before claiming crash recovery.

## Asset lifecycle fencing

`AssetLifecycleStore` persists the current lifecycle generation for each collection/asset pair. A lifecycle record carries source identity, a monotonically increasing generation and CAS revision, an `ACTIVE` or `TOMBSTONED` state, and its update time. The initial record starts at generation/revision zero; each accepted transition (worker acquisition, confirmed tombstone, or later source reappearance) advances both by exactly one. A worker must retain the generation it acquired and must not assume a stale generation remains authoritative after a newer transition.

The in-memory implementation is process-local. `FileAssetLifecycleStore` provides local durable CAS and is intended for a single node; multi-node deployments need a shared transactional provider. Both implementations share the `AssetLifecycleStoreContract` suite in `pinisi-testkit`.

This is the coordination foundation, not yet an end-to-end conditional-index-write protocol. A lifecycle CAS cannot atomically fence a separate vector or lexical provider. Before claiming full concurrent stale-writer isolation, ingestion must attach the acquired generation to every asset/segment index write, providers or a visibility layer must reject generations older than the current lifecycle record, and retrieval must filter stale generations before pagination. Until that integration exists, deployments must continue to serialize ingestion and tombstone reconciliation for a given asset.

## Idempotency
A repeated event or retry for the same source object version must not create duplicate assets, segments or vectors. Use deterministic identity keys or persisted source-version mappings. Writes should be upsert-oriented. Checkpoint only after durable writes have completed.

## Updates and deletion
When a source object changes, reprocess affected representations and reconcile stale segments/embeddings. When a source object is deleted, propagate tombstones to all indexes. Define behavior for temporarily unavailable sources separately from confirmed deletion. A stale worker for an older source version must not make that version visible again after a newer version or deletion has been committed.

## Job lifecycle
Jobs need identifiers, states (queued, running, succeeded, partially succeeded, failed, cancelled), progress counters, timestamps, error summaries, cancellation and retry policy. Production runtimes persist job state and checkpoints. A process crash must not silently mark an incomplete job as complete.

## Media processing

`IngestionService` delegates normalization to `MediaProcessingService`, which selects an optional `MediaProcessor` from the immutable `MediaProcessorRegistry`. The SPI receives the source modality, an untrusted content-type hint, and bounded encoded bytes; it returns `ProcessedMedia` containing normalized `BinaryContent` plus extracted metadata. Processors do not own embedding generation or index writes. When no processor is registered, the service passes the encoded bytes through unchanged. The image processor is an optional provider that can be injected without coupling the core to image-decoding code. The current `MediaProcessor` contract remains the compatibility path for one bounded asset-level representation.

For multi-part media, the separate `SegmentMediaProcessor` SPI receives a caller-owned source stream and emits `ProcessedSegment` values synchronously through `SegmentSink`. `SegmentProcessingService` enforces input-byte, output-count and cancellation limits, validates asset ownership, and closes the source stream. `SegmentIngestionService` consumes each emitted representation immediately, executes embedding, writes a deterministic segment vector ID and optional lexical document ID, then advances the source-version checkpoint using compare-and-set. A failed attempt can replay from the beginning: previously accepted segment writes are overwritten by the same IDs. Text segments are written to the optional lexical index; other modalities remain vector-only unless a modality-specific lexical representation is added.

This bridge deliberately does not buffer all segment payloads or make codecs depend on storage. It also does not yet remove segment IDs that disappear between source versions. Segment IDs should therefore remain stable across retries, and full changed-version replacement requires the forthcoming durable segment-manifest/replacement contract. The current in-memory checkpoint implementation is useful for tests/embedded use but is not crash durable.

- Images: decode safely, normalize according to provider requirements, preserve dimensions/orientation and optional regions.
- Audio: inspect codec/sample rate/channels/duration; resample/segment only according to provider requirements; preserve source timestamps.
- Video: inspect container/streams, sample frames by configurable policy (time interval, scene change or adaptive sampling), extract audio independently, preserve timestamp alignment and segment-to-asset links.
- Documents: extract text/layout/tables/images where supported; preserve page and section coordinates.
- Text: normalize and segment with source offsets; avoid assuming fixed character chunks fit every language/content type.



### Segment manifest persistence
`SegmentManifestStore` is a collection-owned persistence resource and must be included in the collection deletion coordinator's data-store list. It also exposes idempotent asset-scoped deletion so a confirmed source tombstone can remove the manifest for exactly one asset without disturbing neighboring assets or collections. A false result means the manifest was already absent. `FileSegmentManifestStore` is the initial durable local-filesystem implementation, using atomic file replacement and a process-wide file lock for CAS. `InMemorySegmentManifestStore` is test/embedded only. The file provider is suitable for a single node/local disk; multi-node deployments should use a shared transactional database provider. The provider conformance suite lives in `pinisi-testkit`.

## Resource limits and security
Set maximum file sizes, durations, dimensions, decompressed sizes, processing time, concurrency and temporary-disk usage. Treat media as untrusted input. Avoid unsafe parser defaults and archive/path traversal. Keep credentials out of logs and metadata. Support cancellation and cleanup of temporary artifacts.

## First vertical slice
Local filesystem discovery -> image processor -> embedding provider -> vector store + metadata store -> text-to-image query. Keep the pipeline generic enough that audio/video processors can reuse it.


## Asset lifecycle generation enforcement

Inject the same durable `AssetLifecycleStore` into asset-level ingestion, segment ingestion, and `VectorSearchService`. Index records carry their generation in reserved `pinisi.lifecycle.generation` metadata and use generation-qualified IDs. A source tombstone advances lifecycle state to `TOMBSTONED` before index cleanup; reappearance advances to a new active generation. Retrieval rejects records from stale generations and tombstoned assets before caller pagination. Legacy records without a generation remain visible while no lifecycle record exists, or during the initial active generation zero for migration; they are hidden after any tombstone/reappearance transition. This fences deletion/reappearance races, but does not replace provider-side conditional writes or coordination between concurrent workers in one active generation.


## Per-asset ingestion lease contract

`AssetIngestionLeaseStore` provides a durable, collection-scoped claim for one asset. Acquisition is atomic and succeeds only when no unexpired owner exists; every successful acquisition advances a monotonic fencing token. Renew and release compare the complete expected lease revision, so an expired or superseded owner cannot renew or release a successor's claim. Release retains the latest fencing token for stale-write detection. The in-memory implementation is for tests/embedded use; the file-backed implementation coordinates threads and processes on a shared local filesystem. Register a durable lease provider in collection deletion. The SPI/provider layer is the coordination foundation; ingestion and retrieval must be wired to it before deployments can rely on it for concurrent-writer exclusion.


## Segment ingestion lease enforcement

`SegmentIngestionService` accepts an optional `AssetIngestionLeaseStore` and acquires one claim for the collection/asset pair before lifecycle or manifest changes. It renews the exact lease revision before manifest/index mutations and before each segment write. Segment vector and lexical IDs include the fencing token, and records carry it in reserved `pinisi.ingestion.fencing-token` metadata. A failed renewal aborts the attempt before further mutations; release is compare-and-set and retains the latest token.

Asset-level ingestion, source tombstone reconciliation, and retrieval now use the same lease fence when configured. All writer paths must share one durable provider before concurrent-writer exclusion can be relied upon. Fencing-token-qualified IDs and retrieval visibility avoid exposing stale records, but do not create an atomic transaction with arbitrary external index providers.


## Per-asset lease enforcement across writers and retrieval

Inject the same `AssetIngestionLeaseStore` into `IngestionService`, `SegmentIngestionService`, and retrieval context. Both ingestion paths claim the collection/asset pair before checkpoint, lifecycle, manifest, or index mutations, renew before each externally visible mutation, and release with compare-and-set. Asset-level vector IDs include the fencing token and records carry it in reserved `pinisi.ingestion.fencing-token` metadata. Source tombstone reconciliation claims the same lease before advancing lifecycle and deleting vector, lexical, manifest, and checkpoint state.

When configured in retrieval, the lease provider is read once per asset per request. A record is visible only when its fencing token equals the latest persisted token. Legacy records without a token remain visible only before that asset has ever acquired a lease; once a claim has advanced the token, unversioned and stale records are hidden before pagination. Use the same durable provider for writers and readers. This visibility fence protects results even where an external index cannot perform conditional writes, but it does not make cross-provider writes transactional.


## Collection deletion and lease fencing

Wrap the same durable `AssetIngestionLeaseStore` used by asset ingestion, segment ingestion, and retrieval in `DeletionAwareAssetIngestionLeaseStore`, passing the same `CollectionDeletionJournal` used by `DefaultCollectionLifecycleCoordinator`. Register the wrapper in the coordinator's `CollectionDataStore` list. The coordinator journals PENDING before store cleanup; from that point the wrapper rejects new acquisitions and renewals for the deleting collection, including while cleanup is FAILED and awaiting retry. Releases and `deleteCollection` remain delegated so existing workers can release and the coordinator can clear the lease namespace. This is a collection-scoped admission fence, not a distributed transaction; all writer paths must use the wrapper and the shared journal/provider.


## Pagination consistency and reconciliation

A successful paginated traversal is not automatically a point-in-time snapshot. The `MediaSource` contract guarantees opaque cursors and bounded pages where the provider supports them; it does not impose one cross-request snapshot model on every connector.

The local filesystem connector orders by normalized source key and re-walks the directory for each page. Its cursor resumes strictly after the last key returned. This prevents offset-based skipping when an earlier entry is deleted, but additions whose keys sort before or at the consumed cursor are not returned by that traversal. Additions after the cursor may appear in later pages, and deletions may disappear before they are reached. The connector retains no cross-request snapshot.

Ingestion must therefore treat pagination as incremental discovery, not as proof of a globally consistent source state. Continue to reject repeated cursors and duplicate keys; do not reconcile source tombstones from an invalid or interrupted listing. Run a fresh full traversal during subsequent reconciliation cycles so changes behind a prior cursor are eventually observed. Connectors that can provide durable snapshot tokens may document and implement stronger guarantees, but generic orchestration must not assume them.
