# Pinisi

**Pinisi is an independent, Java-native multimodal search and retrieval platform.**

It indexes and searches content where it lives—local filesystems and supported cloud/object stores—without requiring users to migrate their original media into a proprietary store.

Pinisi is designed as both:
- An embeddable Java library for applications that need search capabilities in-process.
- An independently deployable search runtime with APIs and background ingestion workers.

## What Pinisi is responsible for

- Source discovery and incremental ingestion.
- Image, audio, video, document and text processing.
- Asset, segment, metadata and embedding lifecycle.
- Dense, lexical, hybrid and temporal retrieval.
- Ranking, filtering and result aggregation.
- Search APIs, SDK, CLI and runtime.
- Source connectors and index-provider extension points.

## What Pinisi is not

Pinisi is not a general-purpose agent framework, a vector database, or a RAG-only library. It does not own agent planning or workflows, and it does not require ownership or migration of original media.

## Ecosystem

| Project | Responsibility |
|---|---|
| **Pinisi** | Multimodal search, ingestion, indexing and retrieval |
| **Andalus** | Neutral, general-purpose agentic platform and extension framework |
| **Aljabr** | ML/compute abstractions, tensor operations and embedding/model APIs |
| **AQLI** | Model inference execution, scheduling and serving |

Pinisi can integrate with Andalus through optional tools/extensions and MCP interfaces. Pinisi core must remain usable without Andalus. Aljabr/AQLI integrations are provider adapters, not mandatory dependencies of the public API.

## Architecture documentation

- [Architecture overview](docs/architecture/OVERVIEW.md)
- [System boundaries](docs/architecture/SYSTEM_BOUNDARIES.md)
- [Module structure](docs/architecture/MODULE_STRUCTURE.md)
- [Runtime model](docs/architecture/RUNTIME_MODEL.md)
- [Domain model](docs/api/DOMAIN_MODEL.md)
- [Search API direction](docs/api/SEARCH_API.md)
- [Extension SPI](docs/api/EXTENSION_SPI.md)
- [Aljabr provider integration](docs/integrations/ALJABR_PROVIDER.md)
- [Ingestion architecture](docs/ingestion/INGESTION_ARCHITECTURE.md)
- [Retrieval architecture](docs/retrieval/RETRIEVAL_ARCHITECTURE.md)
- [Roadmap](docs/roadmap/ROADMAP.md)
- [Repository contribution guidance](AGENTS.md)

## Implementation status

The architecture foundation is documented in [PR #1](https://github.com/andalus-ai/pinisi/pull/1), and the Java/Maven foundation is in [PR #2](https://github.com/andalus-ai/pinisi/pull/2). The typed multimodal embedding API is in [PR #6](https://github.com/andalus-ai/pinisi/pull/6). The multimodal provider registry and request orchestration add capability validation, bounded batch splitting, result identity/order checks and embedding-space validation. An optional Java 25 Aljabr adapter now bridges the text-only Aljabr `EmbeddingModelRunner` SPI while keeping the default Pinisi API/core Java 21 and dependency-free. It does not claim image support: Aljabr's image entry point still requires pre-expanded tokens and decoded RGB images and is not yet connected to the generic embedding runner SPI.

A checkpoint-backed Aljabr integration and persistent vector store are not yet bundled. AQLI remains a separate optional serving/runtime integration.

### What works today

- Collections with lifecycle and deletion journaling, in-memory dense (cosine) and BM25 lexical indexes, dense/lexical/hybrid (RRF) retrieval with reranking, and asset- or segment-granularity results.
- `IngestionService`: pages a `MediaSource` into a collection with idempotent, restartable, checkpointed ingestion; changed objects are re-embedded, objects that disappear from a complete listing are removed from the indexes, one bad object fails alone, and runs support cancellation and progress. Pair it with the durable stores below and ingestion survives restarts and crashes; with the in-memory stores nothing does.
- Durable embedded stores: `FileCollectionStore`, `FileIngestionCheckpointStore` (one atomically replaced file per record) and `FileVectorStore` (write-ahead log replayed into an in-memory index). All pass the shared testkit contracts and recover from torn writes. Limits: `FileVectorStore` keeps the whole index in RAM, searches by brute-force scan, and allows one owner per directory; the other two list by reading every record. Register `CheckpointCollectionData` with the lifecycle coordinator so deleting a collection also drops its checkpoints.
- **Do not mix durable checkpoints with an in-memory vector store**: after a restart every object would look indexed while the index is empty.
- `LocalFileSystemImageSource`: local image folders with key-based pagination, symlink and path-escape protection.
- `pinisi-processor-image` (optional, JDK-only): treats images as untrusted input. It rejects decompression bombs from the header before allocating pixels, applies EXIF orientation, flattens transparency, scales to the size your provider wants, and strips source metadata. Supports PNG, JPEG, GIF, BMP and TIFF; WebP/HEIC/AVIF are not supported. Pass an `ImageProcessor` to `IngestionService`; details and limits in `docs/integrations/IMAGE_PROCESSOR.md`.

- `pinisi-runtime`: a standalone REST server and a thin CLI over a durable workspace, on the JDK's own HTTP server/client (no framework). Loopback by default, bearer-token auth, ingestion only from allow-listed directories, cancellable background jobs, and responses that never expose server paths or embeddings. See `docs/api/REST_API.md`. It also serves Prometheus metrics (`/metrics`), offers a global rate limit and a cap on concurrent searches, and can run the durable per-asset lease and fencing protocol (`--fenced-ingestion`).

### Try it

`pinisi-example` runs the whole path (filesystem source → ingestion → vector store → text query) with a **demo** provider that embeds images as their mean colour and text as colour words, so it needs no model files:

```
mvn -q -DskipTests package
java -cp "pinisi-api/target/classes:pinisi-spi/target/classes:pinisi-core/target/classes:pinisi-connector-filesystem/target/classes:pinisi-processor-image/target/classes:pinisi-example/target/classes" \
  ai.andalus.pinisi.example.ImageSearchExample [IMAGE_DIR [COLOUR]]
```

The demo provider only understands colour words. Real semantic search needs a real embedding provider registered in its place.

## Design principles

1. **Model-independent:** no single embedding model is hardcoded into Pinisi.
2. **Storage-independent:** original media remains under user control.
3. **Runtime-independent:** embedded and standalone usage share the same engine.
4. **Provider-neutral:** vector stores, metadata stores, processors and connectors are replaceable.
5. **Provenance-preserving:** search results retain source identity and segment positions.
6. **Capability-driven:** cross-modal search is enabled only when embedding providers declare compatible modality pairings.
7. **Permission-aware:** search must not expose objects the caller is not authorized to access.
