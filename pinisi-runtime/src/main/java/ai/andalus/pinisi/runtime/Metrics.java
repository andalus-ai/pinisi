package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.core.IngestionService;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

/**
 * A small metrics registry that renders the Prometheus text exposition format (version 0.0.4), with no dependency.
 *
 * <p><b>Label cardinality is bounded by construction.</b> Routes are the fixed patterns the server matched
 * ({@code /v1/collections/{id}}), never the raw request path, and anything unrecognised is the single label
 * {@code unmatched}. A client therefore cannot grow memory or the scrape size by requesting random URLs. The only
 * data-driven label is the collection id on the vector gauge, which is capped at {@value #MAX_COLLECTION_SERIES}.</p>
 */
final class Metrics {
    static final int MAX_COLLECTION_SERIES = 200;
    static final String UNMATCHED = "unmatched";
    static final Set<String> ROUTES = Set.of("/health", "/metrics", "/v1/collections", "/v1/collections/{id}",
            "/v1/collections/{id}/ingestions", "/v1/collections/{id}/search", "/v1/jobs", "/v1/jobs/{id}", UNMATCHED);
    private static final Set<String> METHODS = Set.of("GET", "POST", "DELETE");
    private static final double[] BUCKETS = {0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10};
    private static final List<String> REJECTION_REASONS = List.of("unauthorized", "rate_limit", "search_concurrency", "too_many_jobs");
    private static final List<String> JOB_STATES = List.of("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED");
    private static final List<String> OBJECT_RESULTS = List.of("indexed", "unchanged", "failed", "removed", "skipped_unsupported", "contended");

    private static final class Histogram {
        final LongAdder[] buckets = new LongAdder[BUCKETS.length];
        final LongAdder count = new LongAdder();
        final DoubleAdder sum = new DoubleAdder();
        Histogram() { for (int i = 0; i < buckets.length; i++) buckets[i] = new LongAdder(); }
        void observe(double seconds) {
            count.increment();
            sum.add(seconds);
            for (int i = 0; i < BUCKETS.length; i++) {
                if (seconds <= BUCKETS[i]) { buckets[i].increment(); return; }
            }
        }
    }

    /** Values that are read at scrape time rather than counted. */
    record Gauges(long collections, Map<String, Long> vectorsByCollection, Map<String, Long> activeJobsByState, int httpQueueDepth) { }

    private final ConcurrentMap<String, LongAdder> requests = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Histogram> latency = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LongAdder> rejected = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LongAdder> jobsFinished = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LongAdder> objects = new ConcurrentHashMap<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile long startupLeasesReleased;
    private final long startedNanos = System.nanoTime();

    Metrics() {
        REJECTION_REASONS.forEach(r -> rejected.put(r, new LongAdder()));
        JOB_STATES.forEach(s -> jobsFinished.put(s, new LongAdder()));
        OBJECT_RESULTS.forEach(r -> objects.put(r, new LongAdder()));
    }

    /** Recorded once at startup: leases left held by a process that did not shut down cleanly. */
    void startupLeasesReleased(long count) { startupLeasesReleased = count; }

    void requestStarted() { inFlight.incrementAndGet(); }

    void requestFinished(String method, String route, int status, long nanos) {
        inFlight.decrementAndGet();
        String m = METHODS.contains(method) ? method : "OTHER";
        String r = ROUTES.contains(route) ? route : UNMATCHED;
        requests.computeIfAbsent(m + '\u0000' + r + '\u0000' + status, k -> new LongAdder()).increment();
        latency.computeIfAbsent(r, k -> new Histogram()).observe(nanos / 1e9);
    }

    void rejected(String reason) {
        LongAdder counter = rejected.get(reason);
        if (counter != null) counter.increment();
    }

    /** Called when an ingestion job reaches a terminal state. */
    void jobFinished(IngestionJobs.View job) {
        LongAdder state = jobsFinished.get(job.state().name());
        if (state != null) state.increment();
        IngestionService.Report report = job.report();
        if (report != null) {
            objects.get("indexed").add(report.indexed());
            objects.get("unchanged").add(report.unchanged());
            objects.get("failed").add(report.failed());
            objects.get("removed").add(report.removed());
            objects.get("skipped_unsupported").add(report.skippedUnsupported());
            objects.get("contended").add(report.contended());
        }
    }

    String render(Gauges gauges) {
        StringBuilder out = new StringBuilder(4096);

        header(out, "pinisi_http_requests_total", "counter", "HTTP requests by method, matched route and status code.");
        new TreeMap<>(requests).forEach((key, count) -> {
            String[] parts = key.split("\u0000");
            sample(out, "pinisi_http_requests_total", labels("method", parts[0], "route", parts[1], "status", parts[2]), count.sum());
        });

        header(out, "pinisi_http_request_duration_seconds", "histogram", "HTTP request duration by matched route.");
        new TreeMap<>(latency).forEach((route, h) -> {
            long cumulative = 0;
            for (int i = 0; i < BUCKETS.length; i++) {
                cumulative += h.buckets[i].sum();
                sample(out, "pinisi_http_request_duration_seconds_bucket", labels("route", route, "le", bound(BUCKETS[i])), cumulative);
            }
            long total = h.count.sum();
            sample(out, "pinisi_http_request_duration_seconds_bucket", labels("route", route, "le", "+Inf"), Math.max(total, cumulative));
            sample(out, "pinisi_http_request_duration_seconds_sum", labels("route", route), h.sum.sum());
            sample(out, "pinisi_http_request_duration_seconds_count", labels("route", route), Math.max(total, cumulative));
        });

        header(out, "pinisi_http_requests_in_flight", "gauge", "Requests being handled right now.");
        sample(out, "pinisi_http_requests_in_flight", "", Math.max(0, inFlight.get()));
        header(out, "pinisi_http_queue_depth", "gauge", "Accepted connections waiting for a worker thread; sustained non-zero means saturation.");
        sample(out, "pinisi_http_queue_depth", "", gauges.httpQueueDepth());

        header(out, "pinisi_requests_rejected_total", "counter", "Requests refused by a protective limit or failed authentication.");
        new TreeMap<>(rejected).forEach((reason, count) -> sample(out, "pinisi_requests_rejected_total", labels("reason", reason), count.sum()));

        header(out, "pinisi_ingestion_jobs_total", "counter", "Ingestion jobs that reached a terminal state.");
        new TreeMap<>(jobsFinished).forEach((state, count) -> sample(out, "pinisi_ingestion_jobs_total", labels("state", state), count.sum()));
        header(out, "pinisi_ingestion_jobs", "gauge", "Ingestion jobs currently queued or running.");
        for (String state : List.of("QUEUED", "RUNNING")) {
            sample(out, "pinisi_ingestion_jobs", labels("state", state), gauges.activeJobsByState().getOrDefault(state, 0L));
        }
        header(out, "pinisi_ingestion_objects_total", "counter", "Objects handled by finished ingestion jobs, by outcome ('contended' = skipped because another writer held the asset).");
        new TreeMap<>(objects).forEach((result, count) -> sample(out, "pinisi_ingestion_objects_total", labels("result", result), count.sum()));

        header(out, "pinisi_startup_leases_released", "gauge", "Ingestion leases released at startup because a previous process did not shut down cleanly (fenced ingestion only).");
        sample(out, "pinisi_startup_leases_released", "", startupLeasesReleased);

        header(out, "pinisi_collections", "gauge", "Number of collections.");
        sample(out, "pinisi_collections", "", gauges.collections());
        header(out, "pinisi_collection_vectors", "gauge", "Vectors stored per collection (first " + MAX_COLLECTION_SERIES + " collections by id).");
        Iterator<Map.Entry<String, Long>> vectors = new TreeMap<>(gauges.vectorsByCollection()).entrySet().iterator();
        for (int i = 0; vectors.hasNext() && i < MAX_COLLECTION_SERIES; i++) {
            Map.Entry<String, Long> entry = vectors.next();
            sample(out, "pinisi_collection_vectors", labels("collection", entry.getKey()), entry.getValue());
        }

        Runtime runtime = Runtime.getRuntime();
        header(out, "pinisi_jvm_memory_used_bytes", "gauge", "JVM heap in use.");
        sample(out, "pinisi_jvm_memory_used_bytes", "", runtime.totalMemory() - runtime.freeMemory());
        header(out, "pinisi_jvm_memory_max_bytes", "gauge", "JVM heap limit.");
        sample(out, "pinisi_jvm_memory_max_bytes", "", runtime.maxMemory());
        header(out, "pinisi_process_uptime_seconds", "gauge", "Seconds since the server started.");
        sample(out, "pinisi_process_uptime_seconds", "", (System.nanoTime() - startedNanos) / 1e9);
        return out.toString();
    }

    // ---- exposition format helpers -------------------------------------------------------------

    private static void header(StringBuilder out, String name, String type, String help) {
        out.append("# HELP ").append(name).append(' ').append(help.replace("\\", "\\\\").replace("\n", "\\n")).append('\n');
        out.append("# TYPE ").append(name).append(' ').append(type).append('\n');
    }

    private static void sample(StringBuilder out, String name, String labels, double value) {
        out.append(name).append(labels).append(' ').append(format(value)).append('\n');
    }

    /** {@code {k="v",...}} with the three characters the format requires escaped. */
    static String labels(String... keyValues) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < keyValues.length; i += 2) {
            if (i > 0) sb.append(',');
            sb.append(keyValues[i]).append("=\"").append(escape(keyValues[i + 1])).append('"');
        }
        return sb.append('}').toString();
    }

    static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static String bound(double bucket) { return format(bucket); }

    private static String format(double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e15) return Long.toString((long) value);
        return Double.toString(value);
    }
}
