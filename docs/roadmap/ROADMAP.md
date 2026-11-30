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
- [ ] Implement metadata persistence (collections, assets) beyond the in-memory stores.
- [ ] Complete a checkpoint-backed end-to-end provider path (the optional Aljabr text adapter is implemented; runner registration and model-loading integration remain host responsibilities).
- [ ] Implement image processing and text-to-image retrieval.
- [x] Add provider contract tests and a reproducible example (`pinisi-example`, demo colour provider).
- [ ] Add checkpoint-backed (real model) integration tests.

## M2 — Persistent indexing and production ingestion
- [ ] Add a persistent vector backend.
- [ ] Add durable job state, checkpoints, retries and cancellation.
- [x] Add incremental update/delete reconciliation (in `IngestionService`; durability depends on a durable checkpoint store, which does not exist yet).
- [ ] Add REST server and CLI.
- [ ] Add operational metrics, health checks and limits.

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
