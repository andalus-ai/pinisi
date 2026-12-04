# Pinisi Roadmap

This roadmap describes intended milestones, not implemented features. Release readiness requires tests, documentation, operational limits and measured retrieval quality.

## M0 — Architecture foundation
- [x] Define product boundaries and runtime modes.
- [x] Define domain concepts and API/SPI direction.
- [x] Define ingestion and retrieval architecture.
- [x] Establish repository guidance and documentation.
- [ ] Review and ratify contracts with maintainers.

## M1 — Core and local image-search vertical slice
- [ ] Establish Maven reactor and Java/toolchain policy.
- [x] Implement initial public domain/API and embedding SPI contracts.
- [x] Add typed multimodal embedding request/capability contracts (text, binary media, URI references and batches).
- [x] Add provider registry and synchronous embedding orchestration (capability validation, bounded batch splitting, response identity/order validation).
- [x] Implement engine orchestration and collection lifecycle (collection catalog, lifecycle coordinator, retrieval service and strategies, restartable `IngestionService`).
- [x] Implement filesystem source connector (images only; key-based pagination).
- [x] Implement in-memory vector provider for tests.
- [x] Implement durable collection metadata (`FileCollectionStore`). Asset metadata lives with the vector records in `FileVectorStore`.
- [ ] Complete a checkpoint-backed end-to-end provider path (the optional Aljabr text adapter is implemented; runner registration and model-loading integration remain host responsibilities).
- [x] Implement image processing (`pinisi-processor-image`: safe bounded decode, EXIF orientation, normalization; see `docs/integrations/IMAGE_PROCESSOR.md`).
- [ ] Verify text-to-image retrieval with a real multimodal model (the example uses a colour-only demo provider).
- [x] Add provider contract tests and a reproducible example (`pinisi-example`, demo colour provider).
- [ ] Add checkpoint-backed (real model) integration tests.

## M2 — Persistent indexing and production ingestion
- [x] Add an embedded durable vector store (`FileVectorStore`: write-ahead log replayed into memory; crash-safe, single-owner, brute-force search, RAM-bound).
- [ ] Add a scalable persistent vector backend (ANN index, larger than memory, shared by several processes).
- [x] Add durable checkpoints, retries and cancellation (`FileIngestionCheckpointStore`; cross-process coordination of concurrent writers is still missing: no leases).
- [x] Add incremental update/delete reconciliation (`IngestionService`; collection deletion also drops checkpoints via `CheckpointCollectionData`).
- [x] Add REST server and CLI (`pinisi-runtime`, see `docs/api/REST_API.md`: bearer-token auth, loopback by default, allow-listed ingestion roots, cancellable jobs).
- [x] Add operational metrics, health check and limits (`/metrics` in Prometheus format with bounded cardinality; global rate limit and search-concurrency cap; see `docs/api/REST_API.md`).
- [x] Wire fenced ingestion into the runtime (`--fenced-ingestion`: leases, lifecycle generations, fenced retrieval, crash recovery at startup, superseded-record cleanup).
- [ ] Add TLS and per-client quotas to the runtime (needs client identity; today: put a reverse proxy or gateway in front).

## M3 — Audio, video and document retrieval
- [ ] Add audio processing, segmentation and temporal positions.
- [ ] Add video frame/audio extraction and timestamp-preserving segments.
- [ ] Add document parsing and structural positions.
- [ ] Add transcript/lexical retrieval and hybrid fusion.
- [ ] Add cross-modal evaluation benchmarks.

## M4 — Connectors and ecosystem integrations
- [ ] Add S3-compatible, GCS and Azure connectors.
- [ ] Add additional vector and metadata backends.
- [ ] Add MCP server.
- [ ] Add optional Andalus extension/tools adapter.
- [ ] Add distributed worker deployment profile.

## Release gates
- SPI contract tests pass for each provider.
- Repeated ingestion is idempotent; updates/deletes reconcile every index.
- Long-running jobs recover after restart.
- Media processing has documented resource limits and safe failure behavior.
- Permissions are enforced for search results.
- Each advertised modality/pairing has evaluation evidence.
- Public API and compatibility policy are documented.
