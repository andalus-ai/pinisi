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

- `list(SourcePageRequest)` returns a bounded `SourcePage` with an opaque next cursor. Consumers pass the cursor back unchanged, detect repeated cursors and duplicate source keys, and treat either condition as an incomplete listing.
- `stat(sourceKey)` inspects one object without opening its content and returns typed metadata, size, modification time, and source version when available.
- `open(sourceKey)` returns a caller-owned stream. The caller must close it.
- `openRange(sourceKey, ByteRange)` reads a zero-based byte range with a positive length. Providers should use native range requests or seekable channels rather than downloading the full object.

`SourceVersion` is optional when the provider cannot supply a trustworthy revision. Do not manufacture a content hash from an ETag or assume modification timestamps are globally unique. Legacy `discover()` and `open(Asset)` adapters remain for compatibility; their default implementations may eagerly enumerate the source and should not be used by large-source connectors.

## Checkpoints and recovery
IngestionCheckpoint is immutable progress for one source object version. It records the processing stage, an opaque stage/source cursor, status, revision, update time, and an optional failure summary. IngestionCheckpointStore is the provider-neutral persistence SPI:

- create is idempotent by checkpoint ID and rejects duplicates.
- find retrieves one exact checkpoint.
- listIncomplete returns IN_PROGRESS and FAILED checkpoints for recovery/retry; COMPLETED work is excluded.
- replace is an atomic compare-and-set against the complete expected value and advances the revision by exactly one.

Checkpoint only after the corresponding durable writes have completed. A restart resumes from the last committed checkpoint; a stale worker must not overwrite a newer revision. Cursors are opaque and must not be interpreted by generic orchestration code.

The in-memory provider is process-local and intended for embedded use/tests; it is not durable across restarts. Production deployments must supply a durable checkpoint provider before claiming crash recovery.

## Idempotency
A repeated event or retry for the same source object version must not create duplicate assets, segments or vectors. Use deterministic identity keys or persisted source-version mappings. Writes should be upsert-oriented. Checkpoint only after durable writes have completed.

## Updates and deletion
When a source object changes, reprocess affected representations and reconcile stale segments/embeddings. When a source object is deleted, propagate tombstones to all indexes. Define behavior for temporarily unavailable sources separately from confirmed deletion. A stale worker for an older source version must not make that version visible again after a newer version or deletion has been committed.

## Job lifecycle
Jobs need identifiers, states (queued, running, succeeded, partially succeeded, failed, cancelled), progress counters, timestamps, error summaries, cancellation and retry policy. Production runtimes persist job state and checkpoints. A process crash must not silently mark an incomplete job as complete.

## Media processing

`IngestionService` delegates normalization to `MediaProcessingService`, which selects an optional `MediaProcessor` from the immutable `MediaProcessorRegistry`. The SPI receives the source modality, an untrusted content-type hint, and bounded encoded bytes; it returns `ProcessedMedia` containing normalized `BinaryContent` plus extracted metadata. Processors do not own embedding generation or index writes. When no processor is registered, the service passes the encoded bytes through unchanged. The image processor is an optional provider that can be injected without coupling the core to image-decoding code. The current `MediaProcessor` contract remains the compatibility path for one bounded asset-level representation.

For multi-part media, the separate `SegmentMediaProcessor` SPI receives a caller-owned source stream and emits `ProcessedSegment` values synchronously through `SegmentSink`. `SegmentProcessingService` enforces input-byte, output-count and cancellation limits, validates asset ownership, and closes the source stream. `SegmentIngestionService` consumes each emitted representation immediately, executes embedding, writes a deterministic segment vector ID and optional lexical document ID, then advances the source-version checkpoint using compare-and-set. A failed attempt can replay from the beginning: previously accepted segment writes are overwritten by the same IDs. Text segments are written to the optional lexical index; other modalities remain vector-only unless a modality-specific lexical representation is added.

This bridge deliberately does not buffer all segment payloads or make codecs depend on storage. `SegmentManifestStore` is the durable CAS boundary for per-asset generations: it retains the active generation while recording pending vector/lexical IDs before each upsert. After the complete processor pass, it promotes the pending source version and moves the previous generation's IDs to a retirement set. Retiring IDs are deleted idempotently; the set is cleared only after deletion succeeds, so a restart can repeat cleanup safely. The in-memory manifest provider is process-local and suitable only for tests/embedded use; production must inject a durable provider and register it as a collection-owned data store. Segment record IDs include a digest of the opaque source-version kind/value, so changed versions do not overwrite the last good generation while being built. A failed attempt retains the active generation and resumes the pending one on retry. The manifest is updated before the corresponding index write so a retry knows every intended ID even if the process stops between manifest persistence and upsert.

This protocol provides recoverable replacement and eventual retirement, not a cross-index atomic read snapshot: ordinary vector/lexical queries may temporarily see both active and pending records during a build, and a stale-record window can exist after promotion until retirement completes. Retrieval-side manifest filtering is a follow-up for strict single-generation visibility. Existing pre-manifest segment IDs are not automatically discoverable; deployments upgrading from the earlier ID scheme should rebuild affected assets or delete their old segment records before relying on manifest reconciliation. The in-memory checkpoint provider is also process-local and is not crash durable.

- Images: decode safely, normalize according to provider requirements, preserve dimensions/orientation and optional regions.
- Audio: inspect codec/sample rate/channels/duration; resample/segment only according to provider requirements; preserve source timestamps.
- Video: inspect container/streams, sample frames by configurable policy (time interval, scene change or adaptive sampling), extract audio independently, preserve timestamp alignment and segment-to-asset links.
- Documents: extract text/layout/tables/images where supported; preserve page and section coordinates.
- Text: normalize and segment with source offsets; avoid assuming fixed character chunks fit every language/content type.

## Resource limits and security
Set maximum file sizes, durations, dimensions, decompressed sizes, processing time, concurrency and temporary-disk usage. Treat media as untrusted input. Avoid unsafe parser defaults and archive/path traversal. Keep credentials out of logs and metadata. Support cancellation and cleanup of temporary artifacts.

## First vertical slice
Local filesystem discovery -> image processor -> embedding provider -> vector store + metadata store -> text-to-image query. Keep the pipeline generic enough that audio/video processors can reuse it.
