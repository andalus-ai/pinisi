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
`--allow-root DIR` (repeatable), `--max-long-side`, `--max-body-bytes`, `--ingestion-threads`, `--drain-seconds`.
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
| `GET /v1/collections` | List collections. |
| `POST /v1/collections` | Create (201). Body: `id`, `name`, optional `description`, `embeddingSpace` (`id`, `provider`, `model`, `revision`, `dimensions`, `metric`), `indexedModalities`, optional `metadata`. `embeddingSpace.provider` must be this server's provider. Ids: lowercase letters, digits, `.`, `_`, `-`, at most 63 characters. |
| `GET /v1/collections/{id}` | Describe, including `vectorCount`. |
| `DELETE /v1/collections/{id}` | Delete the collection and everything it owns. Running ingestion into it is cancelled first. **Idempotent:** repeating it succeeds, so a retry after a timeout is safe; a collection that never existed is `404`. |
| `POST /v1/collections/{id}/ingestions` | Start a job (202). Body: `{"source":{"type":"filesystem","path":"/absolute/dir"}}`. |
| `POST /v1/collections/{id}/search` | Body: `text` (required, at most 2000 characters), `limit` (1-100, default 10), `offset`, `targetModalities`, `filters` (string map). Returns `results[]` with `assetId`, `sourceKey`, `mediaType`, `score`, `metadata`. |
| `GET /v1/jobs`, `GET /v1/jobs/{id}` | Job state, live progress and, once finished, a report with per-object failures. |
| `DELETE /v1/jobs/{id}` | Request cancellation (202). Harmless on a finished job. |

### Jobs

States: `QUEUED`, `RUNNING`, `SUCCEEDED`, `PARTIAL` (the whole source was processed but some objects failed; the report
lists them), `FAILED` (the job itself failed, for example the directory could not be listed) and `CANCELLED`.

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

## Limits worth knowing

- Everything the server serves is bounded by one process and `FileVectorStore` (in-memory index, brute-force search).
- There are no per-client quotas or rate limits; put a gateway in front if clients are not trusted.
- No metrics endpoint yet (roadmap M2).
- Only local-directory ingestion is exposed; other sources need their connectors first (roadmap M4).
