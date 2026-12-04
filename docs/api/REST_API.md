# REST API and CLI (`pinisi-runtime`)

`pinisi-runtime` is a standalone process: a REST server over a durable on-disk workspace, plus a thin CLI that only
calls that API. It uses the JDK's built-in HTTP server and HTTP client, so there is no web framework dependency.
Pinisi core never depends on it.

## Running

```
java -cp <classpath> ai.andalus.pinisi.runtime.PinisiServer --data /var/lib/pinisi --allow-root /srv/photos
export PINISI_API_TOKEN=...      # at least 16 characters; required for any non-loopback bind
pinisi collections create --file photos.json
pinisi ingest photos /srv/photos --wait
pinisi search photos "a red car"
```

The classpath must include an embedding provider module. Providers are discovered with `java.util.ServiceLoader`
(`META-INF/services/ai.andalus.pinisi.spi.MultimodalEmbeddingProvider`); use `--provider ID` if several are present.
The `pinisi-example` module registers a colour-only demo provider, which is enough to try everything below.

Server options: `--data DIR` (required), `--bind` (default `127.0.0.1`), `--port` (8080), `--provider`,
`--allow-root DIR` (repeatable), `--max-long-side`, `--max-body-bytes`, `--ingestion-threads`, `--drain-seconds`, `--rate-limit`, `--max-concurrent-searches`, `--fenced-ingestion`.
Run `PinisiServer --help` for the full text. SIGTERM shuts down cleanly: running ingestion is cancelled and resumes
from its durable checkpoints next time.

One process owns a data directory at a time. A second server on the same directory fails to start.

## Security model

| Concern | Behaviour |
| --- | --- |
| Network exposure | Listens on `127.0.0.1` only. Any other `--bind` requires `PINISI_API_TOKEN`; the server refuses to start otherwise. |
| Authentication | `Authorization: Bearer <token>` on everything except `GET /health`. Compared in constant time. Unauthenticated callers cannot probe which routes exist. Tokens in URLs are not accepted. |
| Token handling | Read from the environment, never from command-line flags (which show up in `ps` and shell history). The CLI refuses to send it over plain `http` to a non-loopback host. |
| Transport | Plain HTTP only. For anything beyond loopback put a TLS-terminating reverse proxy in front. |
| Ingestion | Disabled unless at least one `--allow-root` is given. A requested directory must resolve (after symlinks) to a path under a root; probing outside the roots reveals nothing about what exists. |
| Information leaks | Responses never contain absolute server paths (data directory and roots are redacted from failure text), source URIs or embeddings. Search results expose the source-relative `sourceKey`. A job echoes only the path its own caller sent. |
| Requests | Bodies are capped (`--max-body-bytes`, default 1 MiB), must be `application/json` and strict UTF-8. JSON is parsed strictly (no comments, no duplicate keys, nesting capped). |
| Errors | Typed JSON; unexpected failures return only a reference id, with details in the server log. |
| Browsers | No CORS headers are sent, so pages on other origins cannot call the API. |

## Endpoints

All bodies are JSON. Errors have the shape `{"error":{"code":"...","message":"..."}}`.

| Method and path | Purpose |
| --- | --- |
| `GET /health` | Liveness. No authentication. |
| `GET /metrics` | Prometheus text metrics (see below). Authenticated; exempt from the rate limit. |
| `GET /v1/collections` | List collections. |
| `POST /v1/collections` | Create (201). Body: `id`, `name`, optional `description`, `embeddingSpace` (`id`, `provider`, `model`, `revision`, `dimensions`, `metric`), `indexedModalities`, optional `metadata`. `embeddingSpace.provider` must be this server's provider. Ids: lowercase letters, digits, `.`, `_`, `-`, at most 63 characters. |
| `GET /v1/collections/{id}` | Describe, including `vectorCount`. |
| `DELETE /v1/collections/{id}` | Delete the collection and everything it owns. Running ingestion into it is cancelled first. **Idempotent:** repeating it succeeds, so a retry after a timeout is safe; a collection that never existed is `404`. |
| `POST /v1/collections/{id}/ingestions` | Start a job (202). Body: `{"source":{"type":"filesystem","path":"/absolute/dir"}}`. |
| `POST /v1/collections/{id}/search` | Body: `text` (required, at most 2000 characters), `limit` (1-100, default 10), `offset`, `targetModalities`, `filters` (string map). Returns `results[]` with `assetId`, `sourceKey`, `mediaType`, `score`, `metadata`. |
| `GET /v1/jobs`, `GET /v1/jobs/{id}` | Job state, live progress and, once finished, a report with per-object failures. |
| `DELETE /v1/jobs/{id}` | Request cancellation (202). Harmless on a finished job. |

### Jobs

States: `QUEUED`, `RUNNING`, `SUCCEEDED`, `PARTIAL` (the whole source was listed but some objects failed, or were skipped
because another writer held them (`report.contended`); the report lists the failures, and re-running picks up the skipped ones), `FAILED` (the job itself failed, for example the directory could not be listed) and `CANCELLED`.

The same source cannot be ingested into a collection twice at once (`409 ingestion_in_progress`). At most 16 jobs queue;
beyond that the answer is `429 too_many_jobs` with `Retry-After`. Cancellation is cooperative: the object being embedded
finishes, nothing further starts, and a later run picks up from the checkpoints without repeating finished work.

**Job records live in memory and are lost on restart; the work itself is durable.** After a restart, submit the same
ingestion again: indexed objects are skipped, so it resumes rather than starts over. Only the 200 most recent finished
jobs are kept.

### Error codes

| HTTP | Code | Meaning |
| --- | --- | --- |
| 400 | `invalid_json`, `invalid_request` | Malformed or invalid request. The message names the field. |
| 401 | `unauthorized` | Missing or wrong token (`WWW-Authenticate: Bearer`). |
| 403 | `ingestion_disabled`, `path_not_allowed` | No allow-listed roots, or the path is outside them. |
| 404 | `not_found`, `collection_not_found`, `job_not_found`, `source_not_found` | |
| 405 | `method_not_allowed` | `Allow` header lists the valid methods. |
| 409 | `collection_exists`, `collection_deleting`, `ingestion_in_progress`, `ingestion_running` | |
| 413 | `payload_too_large` | |
| 415 | `unsupported_media_type` | `Content-Type` must be `application/json`. |
| 422 | `embedding_space_mismatch` | The collection's space does not match this server's provider. |
| 429 | `too_many_jobs` | |
| 500 | `internal_error` | Only a reference id is returned. |
| 503 | `cleanup_incomplete` | A collection deletion did not finish; repeat the request to resume it. |

## CLI

`pinisi [--url URL] [--json] <command>`. The URL defaults to `$PINISI_URL` or `http://127.0.0.1:8080`.

Exit codes: `0` success, `1` error, `2` usage mistake, `3` an ingestion job finished without fully succeeding
(`ingest --wait`). Progress goes to stderr and results to stdout, so output can be piped; `--json` prints the raw response.

## Operations

### Metrics

`GET /metrics` returns the Prometheus text exposition format (0.0.4). Scrape it with the bearer token
(`authorization: { credentials: ... }` in a Prometheus scrape config). All names start with `pinisi_`.

| Metric | Type | Meaning |
| --- | --- | --- |
| `http_requests_total{method,route,status}` | counter | Requests by matched route pattern. |
| `http_request_duration_seconds{route}` | histogram | Latency by route. |
| `http_requests_in_flight`, `http_queue_depth` | gauge | Saturation: sustained non-zero queue depth means all worker threads are busy. |
| `requests_rejected_total{reason}` | counter | `unauthorized`, `rate_limit`, `search_concurrency`, `too_many_jobs`. |
| `ingestion_jobs_total{state}`, `ingestion_jobs{state}` | counter, gauge | Finished jobs by outcome; jobs currently queued or running. |
| `ingestion_objects_total{result}` | counter | `indexed`, `unchanged`, `failed`, `removed`, `skipped_unsupported`, `contended`. |
| `startup_leases_released` | gauge | Leases released at startup after an unclean shutdown (fenced ingestion only). |
| `collections`, `collection_vectors{collection}` | gauge | Collection count; vectors per collection (first 200 by id). |
| `jvm_memory_used_bytes`, `jvm_memory_max_bytes`, `process_uptime_seconds` | gauge | Process basics. |

**Cardinality is bounded.** Route labels are the fixed patterns the server matched (`/v1/collections/{id}`), never the
requested path, and everything unrecognised is the single label `unmatched`; unknown HTTP methods collapse to `OTHER`.
A client cannot grow the metric set by requesting random URLs. The only data-driven label is the collection id on
`collection_vectors`, capped at 200 series. Counters that can occur exist at zero from startup. Metrics contain no
tokens, paths or object names.

### Fenced ingestion

`--fenced-ingestion` (off by default) switches ingestion to the durable per-asset protocol described in
`docs/ingestion/INGESTION_ARCHITECTURE.md`: each asset is claimed with a lease before it is touched, its records carry a
generation and a fencing token, and search hides records that are no longer current. Existing data keeps working when the flag
is turned on, and fencing state on disk is cleaned up with its collection even if the flag is later turned off.

- **Crash recovery.** A process that is killed mid-object leaves its lease held for up to 5 minutes, and a restarted process
  cannot take it over. Because the server holds the data directory exclusively, every lease recorded at startup belongs to a
  dead process, so the server releases them all when it starts. `pinisi_startup_leases_released` reports how many (non-zero
  means the previous shutdown was not clean). Fencing tokens keep increasing across the recovery.
- **Skipped objects are not success.** An object held by another writer is skipped; the job is then `PARTIAL`, `jobs get`
  prints `skipped: N`, `ingest --wait` exits 3, and `pinisi_ingestion_objects_total{result="contended"}` counts it.
- **No growth.** Re-indexing a changed file removes its superseded records instead of leaving them hidden.
- **Cost.** Two extra durable stores (`lifecycle/`, `leases/`) under the data directory and a few extra file writes per object.
  Within one process the default mode is already safe, so this mainly prepares the ground for several writers sharing one
  provider; it does not make `FileVectorStore` multi-process (one owner per directory still applies).

### Overload protection

Both limits refuse at once with `429` and `Retry-After` instead of queueing, so overload shows up as fast errors
rather than growing latency.

| Option | Default | Behaviour |
| --- | --- | --- |
| `--rate-limit N` | off | Global budget of N authenticated API requests per second (burst of one second's worth). `429 rate_limited`. Requests that fail authentication do not consume it, and `/health` and `/metrics` are exempt so the server stays observable under load. |
| `--max-concurrent-searches N` | 8 | Searches are full scans. Beyond N at once, new ones get `429 too_many_searches`. The permit is always released, including when the request fails. |

The limit is global, not per client: the API has one shared token and therefore no client identity. If clients must be
isolated from each other, put a gateway in front.

### Performance note

The JDK HTTP server writes headers and body separately, which with Nagle's algorithm and delayed ACKs puts a ~40 ms
floor under every request. The runtime enables the documented `sun.net.httpserver.nodelay` switch before creating the
server; a regression test fails if that stall returns. If you embed `PinisiServer` in a JVM that has already created
another `HttpServer`, set `-Dsun.net.httpserver.nodelay=true` yourself.

## Limits worth knowing

- Everything the server serves is bounded by one process and `FileVectorStore` (in-memory index, brute-force search).
- There are no per-client quotas: the rate limit is global (see above). Put a gateway in front if clients are not trusted.
- No TLS: terminate it in a reverse proxy.
- Only local-directory ingestion is exposed; other sources need their connectors first (roadmap M4).
