# Scalable ingestion reconciliation

## Status

Design note; implementation is intentionally staged. Do not replace the current reconciliation algorithm with a paginated scan until the absence-evidence rules below are implemented and tested.

## Current memory and I/O costs

`IngestionService.run` currently retains two collection-sized structures for one source traversal:

- `existing`: every checkpoint for the collection/source, grouped by source key and source version.
- `seenKeys`: every source key returned by the current traversal, used to decide which prior keys disappeared.

The file-backed checkpoint provider also calls `DirectoryRecordStore.readAll()` for collection listing. That materializes every record before filtering. The source filesystem connector, by contrast, now bounds each page's retained metadata, but it re-walks the live directory for every page and does not provide snapshot consistency.

The current service therefore has memory proportional to checkpoint count plus discovered source-key count. It does not buffer all media payloads, but it is not suitable for arbitrarily large collections.

## Safety constraints

Any replacement must preserve all of the following:

1. A failed, cancelled, malformed, duplicate-key, or cursor-cycling source traversal must never authorize tombstones.
2. Source cursors remain opaque. A successful end-of-pagination is not proof of a point-in-time snapshot.
3. The filesystem connector can miss a key inserted lexicographically behind an already-consumed cursor. A single live traversal must not be treated as definitive absence evidence for that key.
4. A source key that was observed but could not be indexed (unsupported modality, processing failure, or lease contention) must not be mistaken for a missing source key.
5. Tombstones remain serialized by the asset lease and lifecycle generation fence. Cleanup remains ordered: vector, lexical, manifest, then checkpoints.
6. Checkpoint deletion remains compare-and-set; segment-workflow checkpoints remain included in asset tombstone cleanup.
7. Recovery after process restart and partial cleanup must remain idempotent.

## Recommended staged design

### Stage 1 — provider-side bounded checkpoint iteration

Add an opaque, provider-owned checkpoint page/visitor contract scoped by collection and source. The file provider must iterate record files without first decoding every record into a list. Keep the existing list methods as compatibility adapters.

The page contract must document its consistency model. A cursor is a continuation position, not a snapshot token, unless the provider explicitly guarantees snapshot semantics. Do not expose file names or storage paths as public cursor syntax.

### Stage 2 — remove retained checkpoint grouping

Change ingestion to load the small checkpoint history for the current source key on demand, rather than retaining every checkpoint/version for the entire source. Keep only one key's history while processing that key. Tombstone cleanup must enumerate that key's checkpoints through the same bounded provider contract.

This stage reduces retained checkpoint objects, but does not by itself remove the discovered-key set.

### Stage 3 — durable reconciliation evidence

Do not replace `seenKeys` with an in-memory or persisted scan-generation marker until the source absence semantics are explicit.

For snapshot-capable sources, a durable scan identity can mark observed keys and permit a bounded post-scan checkpoint sweep only after the provider confirms that the traversal represents one stable snapshot.

For live, non-snapshot sources, require stronger absence evidence before deletion (for example, a key-level existence recheck plus a documented policy for transient listing races). A scan marker alone is unsafe: a key inserted behind the live cursor could be absent from the scan and incorrectly tombstoned.

The durable evidence must be restartable, collection/source scoped, safe across service instances, and fenced by the same per-asset lease. It must not mark an observed-but-contended or failed object as absent.

## Acceptance criteria

- Peak retained checkpoint objects during ingestion are bounded by configured page size plus the current source key's checkpoint history, not total collection checkpoint count.
- Source traversal memory is bounded independently from total source object count, or its remaining bound is explicitly documented.
- A faulted/incomplete traversal never deletes data.
- A live-source insertion behind a consumed cursor cannot be tombstoned solely because it was not returned in that traversal.
- Cross-instance workers, expired lease takeover, stale release, lifecycle reactivation, and partial tombstone restart recovery remain covered by tests.
- Existing constructors and checkpoint providers remain source-compatible where practical; any new required provider capability fails clearly rather than silently falling back to unsafe reconciliation.
