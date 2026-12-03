package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.core.IngestionService.Failure;
import ai.andalus.pinisi.core.IngestionService.Progress;
import ai.andalus.pinisi.core.IngestionService.Report;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class MetricsTest {
    private static final Metrics.Gauges NO_GAUGES = new Metrics.Gauges(0, Map.of(), Map.of(), 0);
    private static final long MS = 1_000_000L;
    private static final Pattern SAMPLE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)(\\{(?:[a-zA-Z_][a-zA-Z0-9_]*=\"(?:[^\"\\\\\\n]|\\\\.)*\"(?:,|(?=\\})))*\\})? (-?[0-9][0-9.eE+-]*)$");

    /** The value of one series, found by its exact name-and-labels text. */
    private static double value(String text, String series) {
        for (String line : text.split("\n")) if (line.startsWith(series + " ")) return Double.parseDouble(line.substring(series.length() + 1));
        throw new AssertionError("series not found: " + series + "\n" + text);
    }

    private static void request(Metrics m, String method, String route, int status, long nanos) {
        m.requestStarted();
        m.requestFinished(method, route, status, nanos);
    }

    @Test void everyCounterExistsAtZeroBeforeAnyTraffic() {
        String text = new Metrics().render(NO_GAUGES);
        for (String reason : List.of("unauthorized", "rate_limit", "search_concurrency", "too_many_jobs")) {
            assertEquals(0, value(text, "pinisi_requests_rejected_total{reason=\"" + reason + "\"}"));
        }
        for (String state : List.of("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED")) {
            assertEquals(0, value(text, "pinisi_ingestion_jobs_total{state=\"" + state + "\"}"));
        }
        for (String result : List.of("indexed", "unchanged", "failed", "removed", "skipped_unsupported")) {
            assertEquals(0, value(text, "pinisi_ingestion_objects_total{result=\"" + result + "\"}"));
        }
        assertEquals(0, value(text, "pinisi_http_requests_in_flight"));
        assertEquals(0, value(text, "pinisi_collections"));
        assertTrue(value(text, "pinisi_jvm_memory_max_bytes") > 0);
    }

    @Test void requestsAreCountedByMethodMatchedRouteAndStatus() {
        var m = new Metrics();
        request(m, "GET", "/v1/collections", 200, MS);
        request(m, "GET", "/v1/collections", 200, MS);
        request(m, "POST", "/v1/collections", 201, MS);
        request(m, "GET", "/v1/collections/{id}", 404, MS);
        String text = m.render(NO_GAUGES);
        assertEquals(2, value(text, "pinisi_http_requests_total{method=\"GET\",route=\"/v1/collections\",status=\"200\"}"));
        assertEquals(1, value(text, "pinisi_http_requests_total{method=\"POST\",route=\"/v1/collections\",status=\"201\"}"));
        assertEquals(1, value(text, "pinisi_http_requests_total{method=\"GET\",route=\"/v1/collections/{id}\",status=\"404\"}"));
    }

    @Test void latencyIsAProperCumulativeHistogram() {
        var m = new Metrics();
        request(m, "GET", "/health", 200, 1 * MS);        // 0.001 s
        request(m, "GET", "/health", 200, 20 * MS);       // 0.020 s
        request(m, "GET", "/health", 200, 2_000 * MS);    // 2 s
        request(m, "GET", "/health", 200, 60_000 * MS);   // 60 s: beyond the last finite bucket
        String text = m.render(NO_GAUGES);
        String base = "pinisi_http_request_duration_seconds_bucket{route=\"/health\",le=\"";
        assertEquals(1, value(text, base + "0.005\"}"));
        assertEquals(1, value(text, base + "0.01\"}"));
        assertEquals(2, value(text, base + "0.025\"}"));
        assertEquals(2, value(text, base + "1\"}"));
        assertEquals(3, value(text, base + "2.5\"}"));
        assertEquals(3, value(text, base + "10\"}"));
        assertEquals(4, value(text, base + "+Inf\"}"), "the slow request is only in +Inf");
        assertEquals(4, value(text, "pinisi_http_request_duration_seconds_count{route=\"/health\"}"));
        assertEquals(62.021, value(text, "pinisi_http_request_duration_seconds_sum{route=\"/health\"}"), 1e-6);
    }

    @Test void theOutputIsWellFormedExpositionText() {
        var m = new Metrics();
        request(m, "GET", "/v1/jobs", 200, 3 * MS);
        request(m, "DELETE", "/v1/jobs/{id}", 202, 3 * MS);
        m.rejected("rate_limit");
        String text = m.render(new Metrics.Gauges(2, Map.of("a", 5L, "b", 0L), Map.of("RUNNING", 1L), 3));
        assertTrue(text.endsWith("\n"));
        List<String> declared = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line.startsWith("# HELP ")) continue;
            if (line.startsWith("# TYPE ")) { declared.add(line.split(" ")[2]); continue; }
            Matcher match = SAMPLE.matcher(line);
            assertTrue(match.matches(), "not a valid sample line: " + line);
            String family = match.group(1).replaceAll("_(bucket|sum|count)$", "");
            assertTrue(declared.contains(match.group(1)) || declared.contains(family), "sample before its TYPE line: " + line);
        }
        assertEquals(3, value(text, "pinisi_http_queue_depth"));
        assertEquals(1, value(text, "pinisi_ingestion_jobs{state=\"RUNNING\"}"));
        assertEquals(0, value(text, "pinisi_ingestion_jobs{state=\"QUEUED\"}"), "absent states still report zero");
    }

    @Test void everyHistogramHasMonotonicBucketsEndingAtCount() {
        var m = new Metrics();
        java.util.Random random = new java.util.Random(5);
        for (int i = 0; i < 2000; i++) request(m, "GET", i % 2 == 0 ? "/v1/jobs" : "/health", 200, (long) (random.nextDouble() * 12 * 1e9));
        String text = m.render(NO_GAUGES);
        for (String route : List.of("/v1/jobs", "/health")) {
            double previous = -1;
            for (String line : text.split("\n")) {
                if (line.startsWith("pinisi_http_request_duration_seconds_bucket{route=\"" + route + "\"")) {
                    double count = Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1));
                    assertTrue(count >= previous, "buckets must never decrease: " + line);
                    previous = count;
                }
            }
            assertEquals(value(text, "pinisi_http_request_duration_seconds_count{route=\"" + route + "\"}"), previous, "+Inf equals the count");
        }
    }

    @Test void labelValuesAreEscapedPerTheFormat() {
        assertEquals("{collection=\"a\\\"b\\\\c\\nd\"}", Metrics.labels("collection", "a\"b\\c\nd"));
        String text = new Metrics().render(new Metrics.Gauges(1, Map.of("we\"ird\\id\nx", 7L), Map.of(), 0));
        for (String line : text.split("\n")) if (!line.startsWith("#")) assertTrue(SAMPLE.matcher(line).matches(), "escaping broke the line: " + line);
        assertTrue(text.contains("pinisi_collection_vectors{collection=\"we\\\"ird\\\\id\\nx\"} 7\n"),
                "quote, backslash and newline each escaped, on a single line");
        assertEquals(1, text.lines().filter(l -> l.startsWith("pinisi_collection_vectors{")).count(), "the newline did not split the sample");
    }

    @Test void requestPathsCanNeverInflateTheNumberOfSeries() {
        var m = new Metrics();
        for (int i = 0; i < 10_000; i++) request(m, "GET", "/attacker/" + i + "/" + java.util.UUID.randomUUID(), 404, MS);
        for (int i = 0; i < 500; i++) request(m, "FROB" + i, "/v1/collections", 405, MS);
        String text = m.render(NO_GAUGES);
        assertEquals(10_000, value(text, "pinisi_http_requests_total{method=\"GET\",route=\"unmatched\",status=\"404\"}"));
        assertEquals(500, value(text, "pinisi_http_requests_total{method=\"OTHER\",route=\"/v1/collections\",status=\"405\"}"), "unknown methods collapse to OTHER");
        assertFalse(text.contains("attacker"));
        assertTrue(text.split("\n").length < 100, "the scrape stays small no matter what was requested: " + text.split("\n").length + " lines");
    }

    @Test void thePerCollectionSeriesAreCapped() {
        Map<String, Long> many = new LinkedHashMap<>();
        for (int i = 0; i < 500; i++) many.put(String.format("c%03d", i), (long) i);
        String text = new Metrics().render(new Metrics.Gauges(500, many, Map.of(), 0));
        long series = text.lines().filter(l -> l.startsWith("pinisi_collection_vectors{")).count();
        assertEquals(Metrics.MAX_COLLECTION_SERIES, series);
        assertEquals(500, value(text, "pinisi_collections"), "the total is still exact");
        assertTrue(text.contains("pinisi_collection_vectors{collection=\"c000\"} 0"));
        assertFalse(text.contains("c499"), "the cap keeps the first collections by id");
    }

    @Test void finishedJobsAddTheirObjectCountsAndState() {
        var m = new Metrics();
        var report = new Report(10, 6, 2, 1, 0, 3, 2, List.of(new Failure("k", "m")), true, false);
        m.jobFinished(new IngestionJobs.View("id", "c", "s", IngestionJobs.State.PARTIAL, false, Instant.now(), Instant.now(), Instant.now(),
                new Progress(10, 6, 2, 2, 3), report, null));
        m.jobFinished(new IngestionJobs.View("id2", "c", "s", IngestionJobs.State.FAILED, false, Instant.now(), null, Instant.now(),
                new Progress(0, 0, 0, 0, 0), null, "boom"));
        String text = m.render(NO_GAUGES);
        assertEquals(1, value(text, "pinisi_ingestion_jobs_total{state=\"PARTIAL\"}"));
        assertEquals(1, value(text, "pinisi_ingestion_jobs_total{state=\"FAILED\"}"));
        assertEquals(6, value(text, "pinisi_ingestion_objects_total{result=\"indexed\"}"));
        assertEquals(2, value(text, "pinisi_ingestion_objects_total{result=\"unchanged\"}"));
        assertEquals(3, value(text, "pinisi_ingestion_objects_total{result=\"removed\"}"));
        assertEquals(2, value(text, "pinisi_ingestion_objects_total{result=\"failed\"}"));
        assertEquals(1, value(text, "pinisi_ingestion_objects_total{result=\"skipped_unsupported\"}"));
    }

    @Test void anUnknownRejectionReasonIsIgnoredRatherThanCreatingASeries() {
        var m = new Metrics();
        m.rejected("made-up-by-a-bug");
        assertFalse(m.render(NO_GAUGES).contains("made-up"));
    }

    @Test void countersAreExactUnderConcurrentUpdates() throws Exception {
        var m = new Metrics();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int t = 0; t < 8; t++) pool.submit(() -> { for (int i = 0; i < 10_000; i++) request(m, "GET", "/health", 200, MS); });
            pool.shutdown();
            assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        String text = m.render(NO_GAUGES);
        assertEquals(80_000, value(text, "pinisi_http_requests_total{method=\"GET\",route=\"/health\",status=\"200\"}"));
        assertEquals(80_000, value(text, "pinisi_http_request_duration_seconds_count{route=\"/health\"}"));
        assertEquals(0, value(text, "pinisi_http_requests_in_flight"), "every start was matched by a finish");
    }
}
