# Source Connector API

## Responsibilities
A source connector exposes original user-controlled objects to Pinisi without requiring Pinisi to copy or own the source media. Discovery, metadata inspection, and content reads are distinct operations.

## MediaSource SPI
- `id()`: stable configured source identity, unique within the owning deployment/tenant boundary.
- `list(SourcePageRequest)`: bounded discovery returning `SourcePage`. Pass `nextCursor` back unchanged; treat it as opaque and provider-owned.
- `stat(sourceKey)`: inspect one object without reading its content. Return `SourceObject` metadata, including a typed `SourceVersion` when available.
- `open(sourceKey)`: open a caller-owned `InputStream`. The caller must close it.
- `openRange(sourceKey, ByteRange)`: open a zero-based byte range. The stream is bounded to the requested length and must be closed by the caller.

`SourcePageRequest` constrains page size to 1..10000. `ByteRange` requires a non-negative offset and positive length with overflow validation. `SourceObject` keeps provider metadata in a string map while exposing common fields as typed values.

## Compatibility
The original `discover()` and `open(Asset)` methods remain as compatibility hooks. Default adapters support older providers but may eagerly enumerate the complete source. New connectors should override paginated discovery, key-based stat/open, and native range access. The filesystem image connector is the reference implementation.

## Correctness and security
- A source key is scoped to one source and must not be accepted from another source.
- Reject path traversal and symbolic-link escapes for filesystem connectors.
- Do not treat an absent source version as evidence that an object is unchanged.
- Do not assume ETags are content hashes.
- Streams are caller-owned; never retain or close them after returning.
- Range reads must never return bytes beyond the requested range.
- Listing cursors are opaque; providers should document consistency behavior when the source changes during pagination. Consumers must fail closed if a cursor repeats or a source key appears more than once in one listing; an invalid listing is incomplete and must never trigger deletion reconciliation.