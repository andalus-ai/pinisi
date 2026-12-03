package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.api.CollectionAlreadyExistsException;
import ai.andalus.pinisi.api.CollectionDefinition;
import ai.andalus.pinisi.api.CollectionDeletionInProgressException;
import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.CollectionNotFoundException;
import ai.andalus.pinisi.api.EmbeddingSpace;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.core.CollectionCleanupException;
import ai.andalus.pinisi.core.EmbeddingSpaceMismatchException;
import ai.andalus.pinisi.core.IngestionService;
import ai.andalus.pinisi.runtime.IngestionJobs.State;
import ai.andalus.pinisi.runtime.IngestionJobs.View;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Versioned REST API over a {@link Workspace}, built on the JDK's {@code com.sun.net.httpserver} (no framework).
 *
 * <pre>
 * GET    /health                              liveness, unauthenticated, reveals nothing
 * GET    /metrics                             Prometheus text metrics (authenticated, exempt from the rate limit)
 * GET    /v1/collections                      list
 * POST   /v1/collections                      create
 * GET    /v1/collections/{id}                 describe (with vector count)
 * DELETE /v1/collections/{id}                 delete, cancelling its running ingestion
 * POST   /v1/collections/{id}/ingestions      start an ingestion job for a directory under an allowed root (202)
 * POST   /v1/collections/{id}/search          text query
 * GET    /v1/jobs, /v1/jobs/{id}              job status and progress
 * DELETE /v1/jobs/{id}                        request cancellation (202)
 * </pre>
 *
 * <h2>Security posture</h2>
 * Loopback by default; any other bind requires a bearer token (see {@link RuntimeConfig}). The token is compared in
 * constant time. Request bodies are size-capped, must be {@code application/json} and strict UTF-8. Ingestion is limited
 * to allow-listed roots. Responses never contain server file paths (the data directory and allowed roots are redacted
 * from failure text; a job only echoes the path its own caller sent), source URIs or embeddings, and internal errors
 * return only a reference id (details go to the server log). No CORS headers are sent: browsers on other origins cannot
 * call the API.
 */
public final class PinisiServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("pinisi.runtime.http");
    private static final Pattern COLLECTION_ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,62}");

    static {
        // The JDK server writes response headers and body as two separate writes. Without TCP_NODELAY the second write waits
        // for the client's delayed ACK, which put a ~40 ms floor under EVERY request (even /health). This is a documented
        // switch of com.sun.net.httpserver, read when the first server is created, so it must be set before that happens.
        if (System.getProperty("sun.net.httpserver.nodelay") == null) System.setProperty("sun.net.httpserver.nodelay", "true");
    }

    private final Workspace workspace;
    private final HttpServer http;
    private final ThreadPoolExecutor executor;
    private final Metrics metrics;
    private final RateLimiter limiter;
    private final Semaphore searchPermits;
    private final byte[] tokenDigest;
    private final int maxBodyBytes;
    private final int drainSeconds;

    /** An error with a stable machine-readable code. */
    static final class ApiException extends RuntimeException {
        final int status;
        final String code;
        final Map<String, String> headers;
        ApiException(int status, String code, String message) { this(status, code, message, Map.of()); }
        ApiException(int status, String code, String message, Map<String, String> headers) {
            super(message);
            this.status = status;
            this.code = code;
            this.headers = headers;
        }
    }

    private record Response(int status, Object body) { }

    /** A non-JSON body, used by {@code /metrics}. */
    private record Text(String contentType, String text) { }

    public static PinisiServer start(Workspace workspace) throws IOException {
        return new PinisiServer(workspace, System::nanoTime);
    }

    /** For tests: an injectable clock makes rate limiting deterministic. */
    static PinisiServer start(Workspace workspace, LongSupplier nanoClock) throws IOException {
        return new PinisiServer(workspace, nanoClock);
    }

    private PinisiServer(Workspace workspace, LongSupplier nanoClock) throws IOException {
        this.workspace = workspace;
        this.metrics = workspace.metrics();
        RuntimeConfig config = workspace.config();
        this.limiter = config.rateLimitPerSecond() > 0 ? new RateLimiter(config.rateLimitPerSecond(), nanoClock) : null;
        this.searchPermits = new Semaphore(config.maxConcurrentSearches());
        this.maxBodyBytes = config.maxBodyBytes();
        this.drainSeconds = (int) Math.min(Integer.MAX_VALUE, config.drain().toSeconds());
        this.tokenDigest = config.apiToken() == null ? null : sha256(config.apiToken());
        this.http = HttpServer.create(new InetSocketAddress(config.bindHost(), config.port()), 0);
        this.executor = new ThreadPoolExecutor(config.httpThreads(), config.httpThreads(), 0, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "pinisi-http");
                    thread.setDaemon(true);
                    return thread;
                });
        http.setExecutor(executor);
        http.createContext("/", this::handle);
        http.start();
    }

    public int port() { return http.getAddress().getPort(); }

    @Override public void close() {
        http.stop(drainSeconds);
        executor.shutdown();
        workspace.close();
    }

    // ---- request pipeline ----------------------------------------------------------------------

    private void handle(HttpExchange exchange) throws IOException {
        long started = System.nanoTime();
        metrics.requestStarted();
        try {
            Response response = route(exchange);
            send(exchange, response.status, response.body, Map.of());
        } catch (ApiException e) {
            if (e.status == 401) {
                metrics.rejected("unauthorized");
                LOG.log(System.Logger.Level.WARNING, "Rejected unauthenticated request: " + exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
            }
            send(exchange, e.status, error(e.code, e.getMessage()), e.headers);
        } catch (Json.JsonException e) {
            send(exchange, 400, error("invalid_json", e.getMessage()), Map.of());
        } catch (CollectionNotFoundException e) {
            send(exchange, 404, error("collection_not_found", e.getMessage()), Map.of());
        } catch (CollectionAlreadyExistsException e) {
            send(exchange, 409, error("collection_exists", e.getMessage()), Map.of());
        } catch (CollectionDeletionInProgressException e) {
            send(exchange, 409, error("collection_deleting", e.getMessage()), Map.of());
        } catch (Workspace.IngestionDisabledException e) {
            send(exchange, 403, error("ingestion_disabled", e.getMessage()), Map.of());
        } catch (Workspace.PathNotAllowedException e) {
            send(exchange, 403, error("path_not_allowed", e.getMessage()), Map.of());
        } catch (Workspace.SourceNotFoundException e) {
            send(exchange, 404, error("source_not_found", e.getMessage()), Map.of());
        } catch (IngestionJobs.ConflictException | Workspace.IngestionRunningException e) {
            send(exchange, 409, error(e instanceof Workspace.IngestionRunningException ? "ingestion_running" : "ingestion_in_progress", e.getMessage()), Map.of());
        } catch (IngestionJobs.BusyException e) {
            metrics.rejected("too_many_jobs");
            send(exchange, 429, error("too_many_jobs", e.getMessage()), Map.of("Retry-After", "5"));
        } catch (CollectionCleanupException e) {
            LOG.log(System.Logger.Level.ERROR, "Collection cleanup incomplete", e);
            send(exchange, 503, error("cleanup_incomplete", "Collection cleanup did not finish; repeat the request to resume it"), Map.of());
        } catch (EmbeddingSpaceMismatchException e) {
            send(exchange, 422, error("embedding_space_mismatch", e.getMessage()), Map.of());
        } catch (IllegalArgumentException e) {
            send(exchange, 400, error("invalid_request", e.getMessage()), Map.of());
        } catch (Throwable unexpected) {
            String reference = UUID.randomUUID().toString();
            LOG.log(System.Logger.Level.ERROR, "Internal error, reference " + reference, unexpected);
            send(exchange, 500, error("internal_error", "Internal error (reference " + reference + ")"), Map.of());
        } finally {
            Object route = exchange.getAttribute("route");
            Object status = exchange.getAttribute("status");
            metrics.requestFinished(exchange.getRequestMethod(), route == null ? Metrics.UNMATCHED : (String) route,
                    status == null ? 500 : (Integer) status, System.nanoTime() - started);
            exchange.close();
        }
    }

    private Response route(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String[] parts = segments(exchange.getRequestURI().getRawPath());
        exchange.setAttribute("route", routeLabel(parts));

        if (parts.length == 1 && parts[0].equals("health")) {
            requireMethod(method, "GET");
            return new Response(200, Map.of("status", "ok"));
        }
        authenticate(exchange);

        if (parts.length == 1 && parts[0].equals("metrics")) {
            // Exempt from the rate limit so the server stays observable while it is being protected.
            requireMethod(method, "GET");
            return new Response(200, new Text("text/plain; version=0.0.4; charset=utf-8", metrics.render(workspace.gauges(executor.getQueue().size()))));
        }
        if (limiter != null && !limiter.tryAcquire()) {
            metrics.rejected("rate_limit");
            throw new ApiException(429, "rate_limited", "The request rate limit was exceeded; slow down",
                    Map.of("Retry-After", Long.toString(limiter.retryAfterSeconds())));
        }

        if (parts.length >= 2 && parts[0].equals("v1")) {
            switch (parts[1]) {
                case "collections" -> { return collections(exchange, method, parts); }
                case "jobs" -> { return jobs(method, parts); }
                default -> { }
            }
        }
        throw new ApiException(404, "not_found", "No such resource");
    }

    private Response collections(HttpExchange exchange, String method, String[] parts) throws IOException {
        if (parts.length == 2) {
            switch (method) {
                case "GET" -> {
                    List<Object> items = new ArrayList<>();
                    for (CollectionDescriptor c : workspace.listCollections()) items.add(collectionJson(c, false));
                    return new Response(200, Map.of("collections", items));
                }
                case "POST" -> { return new Response(201, createCollection(readJson(exchange))); }
                default -> throw methodNotAllowed("GET, POST");
            }
        }
        String id = collectionId(parts[2]);
        if (parts.length == 3) {
            switch (method) {
                case "GET" -> {
                    CollectionDescriptor c = workspace.findCollection(id).orElseThrow(() -> new CollectionNotFoundException(id));
                    return new Response(200, collectionJson(c, true));
                }
                case "DELETE" -> {
                    if (!workspace.deleteCollection(id)) throw new CollectionNotFoundException(id);
                    return new Response(200, Map.of("deleted", id));
                }
                default -> throw methodNotAllowed("GET, DELETE");
            }
        }
        if (parts.length == 4 && parts[3].equals("ingestions")) {
            requireMethod(method, "POST");
            Map<String, Object> body = readJson(exchange);
            Map<String, Object> source = Json.requireObject(body, "source");
            String type = Json.requireString(source, "type");
            if (!type.equals("filesystem")) throw new ApiException(400, "invalid_request", "source.type must be \"filesystem\"");
            View job = workspace.startIngestion(id, Json.requireString(source, "path"));
            return new Response(202, jobJson(job));
        }
        if (parts.length == 4 && parts[3].equals("search")) {
            requireMethod(method, "POST");
            // Searches are full scans: past the limit refuse at once instead of queueing behind them.
            if (!searchPermits.tryAcquire()) {
                metrics.rejected("search_concurrency");
                throw new ApiException(429, "too_many_searches", "Too many searches are running; retry shortly", Map.of("Retry-After", "1"));
            }
            try {
                return new Response(200, search(id, readJson(exchange)));
            } finally {
                searchPermits.release();
            }
        }
        throw new ApiException(404, "not_found", "No such resource");
    }

    private Response jobs(String method, String[] parts) {
        if (parts.length == 2) {
            requireMethod(method, "GET");
            List<Object> items = new ArrayList<>();
            workspace.listJobs().forEach(job -> items.add(jobJson(job)));
            return new Response(200, Map.of("jobs", items));
        }
        if (parts.length == 3) {
            String id = parts[2];
            switch (method) {
                case "GET" -> { return new Response(200, jobJson(workspace.findJob(id).orElseThrow(() -> jobNotFound(id)))); }
                case "DELETE" -> { return new Response(202, jobJson(workspace.cancelJob(id).orElseThrow(() -> jobNotFound(id)))); }
                default -> throw methodNotAllowed("GET, DELETE");
            }
        }
        throw new ApiException(404, "not_found", "No such resource");
    }

    // ---- operations ----------------------------------------------------------------------------

    private Object createCollection(Map<String, Object> body) {
        String id = collectionId(Json.requireString(body, "id"));
        String name = Json.requireString(body, "name");
        if (name.length() > 200) throw new ApiException(400, "invalid_request", "name must be at most 200 characters");
        String description = Json.optionalString(body, "description", "");
        if (description.length() > 2000) throw new ApiException(400, "invalid_request", "description must be at most 2000 characters");
        Map<String, Object> space = Json.requireObject(body, "embeddingSpace");
        long dimensions = Json.requireLong(space, "dimensions");
        if (dimensions < 1 || dimensions > 65_536) throw new ApiException(400, "invalid_request", "embeddingSpace.dimensions must be between 1 and 65536");
        EmbeddingSpace embeddingSpace = new EmbeddingSpace(Json.requireString(space, "id"), Json.requireString(space, "provider"),
                Json.requireString(space, "model"), Json.requireString(space, "revision"), (int) dimensions,
                Json.requireString(space, "metric"));
        if (!embeddingSpace.provider().equals(workspace.providerId())) {
            throw new ApiException(422, "embedding_space_mismatch", "embeddingSpace.provider must be \"" + workspace.providerId()
                    + "\" for this server, not \"" + embeddingSpace.provider() + "\"");
        }
        Set<MediaType> modalities = parseModalities(Json.optionalStringList(body, "indexedModalities"), null);
        if (modalities == null || modalities.isEmpty()) throw new ApiException(400, "invalid_request", "indexedModalities must list at least one media type");
        Map<String, String> metadata = Json.optionalStringMap(body, "metadata");
        limitMap(metadata, "metadata", 50);
        CollectionDescriptor created = workspace.createCollection(
                new CollectionDefinition(id, name, description, embeddingSpace, modalities, metadata));
        return collectionJson(created, false);
    }

    private Object search(String collectionId, Map<String, Object> body) {
        String text = Json.requireString(body, "text");
        if (text.length() > 2000) throw new ApiException(400, "invalid_request", "text must be at most 2000 characters");
        int limit = Json.optionalInt(body, "limit", 10, 1, 100);
        int offset = Json.optionalInt(body, "offset", 0, 0, 10_000);
        Map<String, String> filters = Json.optionalStringMap(body, "filters");
        limitMap(filters, "filters", 20);
        CollectionDescriptor collection = workspace.findCollection(collectionId).orElseThrow(() -> new CollectionNotFoundException(collectionId));
        Set<MediaType> targets = parseModalities(Json.optionalStringList(body, "targetModalities"), collection.definition().indexedModalities());

        List<Object> results = new ArrayList<>();
        for (SearchResult result : workspace.search(collectionId, text, targets, filters, offset, limit)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("assetId", result.asset().id());
            item.put("sourceKey", result.asset().sourceKey());
            item.put("mediaType", result.asset().mediaType());
            item.put("score", Double.isFinite(result.score()) ? result.score() : 0.0);
            item.put("metadata", result.asset().metadata());
            result.segment().ifPresent(segment -> item.put("segment", Map.of("id", segment.id(), "mediaType", segment.mediaType())));
            results.add(item);
        }
        return Map.of("results", results, "limit", limit, "offset", offset);
    }

    // ---- JSON shapes (the public contract; never include paths, URIs or vectors) ---------------

    private Map<String, Object> collectionJson(CollectionDescriptor c, boolean withCount) {
        CollectionDefinition d = c.definition();
        EmbeddingSpace s = d.embeddingSpace();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", d.id());
        json.put("name", d.name());
        json.put("description", d.description());
        json.put("embeddingSpace", Map.of("id", s.id(), "provider", s.provider(), "model", s.model(), "revision", s.revision(),
                "dimensions", s.dimensions(), "metric", s.metric()));
        json.put("indexedModalities", d.indexedModalities().stream().map(Enum::name).sorted().toList());
        json.put("metadata", d.metadata());
        json.put("createdAt", c.createdAt().toString());
        json.put("updatedAt", c.updatedAt().toString());
        if (withCount) json.put("vectorCount", workspace.vectorCount(d.id()));
        return json;
    }

    private Map<String, Object> jobJson(View job) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", job.id());
        json.put("collectionId", job.collectionId());
        json.put("source", job.source());
        json.put("state", job.state());
        json.put("cancelRequested", job.cancelRequested());
        json.put("createdAt", iso(job.createdAt()));
        json.put("startedAt", iso(job.startedAt()));
        json.put("finishedAt", iso(job.finishedAt()));
        IngestionService.Progress p = job.progress();
        json.put("progress", Map.of("discovered", p.discovered(), "indexed", p.indexed(), "unchanged", p.unchanged(),
                "failed", p.failed(), "removed", p.removed()));
        IngestionService.Report r = job.report();
        if (r == null) {
            json.put("report", null);
        } else {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("discovered", r.discovered());
            report.put("indexed", r.indexed());
            report.put("unchanged", r.unchanged());
            report.put("skippedUnsupported", r.skippedUnsupported());
            report.put("contended", r.contended());
            report.put("removed", r.removed());
            report.put("failed", r.failed());
            report.put("complete", r.complete());
            report.put("cancelled", r.cancelled());
            report.put("failures", r.failures().stream().map(f -> Map.of("sourceKey", f.sourceKey(), "message", workspace.redact(f.message()))).toList());
            json.put("report", report);
        }
        json.put("error", workspace.redact(job.error()));
        return json;
    }

    private static String iso(Instant instant) { return instant == null ? null : instant.toString(); }

    private static Map<String, Object> error(String code, String message) {
        return Map.of("error", Map.of("code", code, "message", message == null ? code : message));
    }

    // ---- helpers -------------------------------------------------------------------------------

    private void authenticate(HttpExchange exchange) {
        if (tokenDigest == null) return;
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        boolean ok = header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)
                && MessageDigest.isEqual(tokenDigest, sha256(header.substring(7).trim()));
        if (!ok) throw new ApiException(401, "unauthorized", "A valid bearer token is required", Map.of("WWW-Authenticate", "Bearer"));
    }

    private Map<String, Object> readJson(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        String base = contentType == null ? "" : contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (!base.equals("application/json")) throw new ApiException(415, "unsupported_media_type", "Content-Type must be application/json");
        String declared = exchange.getRequestHeaders().getFirst("Content-Length");
        if (declared != null) {
            try {
                if (Long.parseLong(declared.trim()) > maxBodyBytes) throw tooLarge();
            } catch (NumberFormatException ignored) {
                // the server already rejects malformed Content-Length headers
            }
        }
        byte[] body = readBounded(exchange.getRequestBody());
        if (body.length == 0) throw new ApiException(400, "invalid_request", "A JSON request body is required");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();
        } catch (CharacterCodingException e) {
            throw new ApiException(400, "invalid_json", "The request body is not valid UTF-8");
        }
        return Json.parseObject(text);
    }

    private byte[] readBounded(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) != -1) {
            out.write(chunk, 0, read);
            if (out.size() > maxBodyBytes) throw tooLarge();
        }
        return out.toByteArray();
    }

    private ApiException tooLarge() {
        return new ApiException(413, "payload_too_large", "The request body exceeds " + maxBodyBytes + " bytes");
    }

    private void send(HttpExchange exchange, int status, Object body, Map<String, String> extraHeaders) throws IOException {
        exchange.setAttribute("status", status);
        byte[] bytes = (body instanceof Text text ? text.text() : Json.write(body)).getBytes(StandardCharsets.UTF_8);
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", body instanceof Text text ? text.contentType() : "application/json; charset=utf-8");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        extraHeaders.forEach(headers::set);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String[] segments(String rawPath) {
        String trimmed = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        if (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        if (trimmed.isEmpty()) return new String[0];
        String[] raw = trimmed.split("/", -1);
        String[] decoded = new String[raw.length];
        for (int i = 0; i < raw.length; i++) {
            try {
                decoded[i] = URLDecoder.decode(raw[i].replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException badEscape) {
                throw new ApiException(400, "invalid_request", "Malformed percent-encoding in the path");
            }
            if (decoded[i].isEmpty() || decoded[i].contains("/") || decoded[i].contains("\\") || decoded[i].equals("..") || decoded[i].equals(".")) {
                throw new ApiException(404, "not_found", "No such resource");
            }
        }
        return decoded;
    }

    /** The matched route pattern, from a closed set, so metric labels can never be inflated by request paths. */
    private static String routeLabel(String[] parts) {
        if (parts.length == 1) {
            return switch (parts[0]) { case "health" -> "/health"; case "metrics" -> "/metrics"; default -> Metrics.UNMATCHED; };
        }
        if (parts.length >= 2 && parts[0].equals("v1")) {
            if (parts[1].equals("collections")) {
                return switch (parts.length) {
                    case 2 -> "/v1/collections";
                    case 3 -> "/v1/collections/{id}";
                    case 4 -> parts[3].equals("ingestions") ? "/v1/collections/{id}/ingestions"
                            : parts[3].equals("search") ? "/v1/collections/{id}/search" : Metrics.UNMATCHED;
                    default -> Metrics.UNMATCHED;
                };
            }
            if (parts[1].equals("jobs")) return parts.length == 2 ? "/v1/jobs" : parts.length == 3 ? "/v1/jobs/{id}" : Metrics.UNMATCHED;
        }
        return Metrics.UNMATCHED;
    }

    private static String collectionId(String id) {
        if (!COLLECTION_ID.matcher(id).matches()) {
            throw new ApiException(400, "invalid_request", "Collection ids use lowercase letters, digits, '.', '_' and '-', start with a letter or digit, and have at most 63 characters");
        }
        return id;
    }

    private static Set<MediaType> parseModalities(List<String> names, Set<MediaType> fallback) {
        if (names == null) return fallback;
        Set<MediaType> result = EnumSet.noneOf(MediaType.class);
        for (String name : names) {
            try {
                result.add(MediaType.valueOf(name.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException unknown) {
                throw new ApiException(400, "invalid_request", "Unknown media type \"" + name + "\"; expected one of " + List.of(MediaType.values()));
            }
        }
        return result;
    }

    private static void limitMap(Map<String, String> map, String field, int maxEntries) {
        if (map.size() > maxEntries) throw new ApiException(400, "invalid_request", field + " may have at most " + maxEntries + " entries");
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey().isBlank() || e.getKey().length() > 200 || e.getValue().length() > 1000) {
                throw new ApiException(400, "invalid_request", field + " keys must be 1-200 characters and values at most 1000");
            }
        }
    }

    private static ApiException jobNotFound(String id) { return new ApiException(404, "job_not_found", "No job with id " + id); }

    private static void requireMethod(String actual, String allowed) {
        if (!actual.equals(allowed)) throw methodNotAllowed(allowed);
    }

    private static ApiException methodNotAllowed(String allowed) {
        return new ApiException(405, "method_not_allowed", "Allowed methods: " + allowed, Map.of("Allow", allowed));
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // ---- entry point ---------------------------------------------------------------------------

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && (args[0].equals("--help") || args[0].equals("-h"))) {
            System.out.println(RuntimeConfig.USAGE);
            return;
        }
        RuntimeConfig config;
        try {
            config = RuntimeConfig.fromArgs(args, System.getenv());
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(2);
            return;
        }
        Workspace workspace = Workspace.open(config);
        PinisiServer server = PinisiServer.start(workspace);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "pinisi-shutdown"));
        System.out.println("Pinisi listening on http://" + config.bindHost() + ":" + server.port()
                + " (provider " + workspace.providerId() + ", data " + config.dataDir() + ", auth "
                + (config.apiToken() == null ? "off, loopback only" : "bearer token") + ")");
        Thread.currentThread().join();
    }
}
