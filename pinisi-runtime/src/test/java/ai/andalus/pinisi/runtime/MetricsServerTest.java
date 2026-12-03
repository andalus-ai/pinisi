package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.runtime.Harness.Resp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class MetricsServerTest {
    private static final long SECOND = 1_000_000_000L;
    @TempDir Path root;
    private Harness h;

    @AfterEach void stop() { if (h != null) h.close(); }

    private String scrape() {
        Resp r = h.call("GET", "/metrics", null);
        assertEquals(200, r.status());
        return r.body();
    }

    private static double series(String text, String series) {
        for (String line : text.split("\n")) if (line.startsWith(series + " ")) return Double.parseDouble(line.substring(series.length() + 1));
        throw new AssertionError("series not found: " + series + "\n" + text);
    }

    private static String search(String text) { return Json.write(Map.of("text", text)); }

    @Test void metricsAreAuthenticatedAndServedInThePrometheusTextFormat() {
        h = Harness.open(root);
        Resp anonymous = h.raw("GET", "/metrics", new byte[0], Map.of());
        assertEquals(401, anonymous.status(), "metrics describe the deployment, so they need the token too");
        assertEquals("unauthorized", anonymous.errorCode());

        Resp ok = h.call("GET", "/metrics", null);
        assertEquals(200, ok.status());
        assertEquals("text/plain; version=0.0.4; charset=utf-8", ok.header("Content-Type"));
        assertEquals("no-store", ok.header("Cache-Control"));
        assertTrue(ok.body().contains("# TYPE pinisi_http_requests_total counter"));
        assertEquals(405, h.call("POST", "/metrics", "{}").status());
        assertEquals(1, series(scrape(), "pinisi_requests_rejected_total{reason=\"unauthorized\"}"), "the failed attempt was counted");
    }

    @Test void routeLabelsComeFromTheMatchedPatternNeverFromTheRequestedPath() {
        h = Harness.open(root);
        h.call("GET", "/v1/collections", null);
        h.call("GET", "/v1/collections", null);
        h.call("GET", "/v1/collections/some-collection", null);
        h.call("GET", "/v1/collections/another-one", null);
        for (int i = 0; i < 25; i++) h.call("GET", "/v1/random/path-" + i, null);
        h.call("POST", "/v1/collections/abc/unknown-sub", "{}");
        h.call("GET", "/v1/jobs/definitely-not-a-job", null);

        String text = scrape();

        assertEquals(2, series(text, "pinisi_http_requests_total{method=\"GET\",route=\"/v1/collections\",status=\"200\"}"));
        assertEquals(2, series(text, "pinisi_http_requests_total{method=\"GET\",route=\"/v1/collections/{id}\",status=\"404\"}"));
        assertEquals(26, series(text, "pinisi_http_requests_total{method=\"GET\",route=\"unmatched\",status=\"404\"}") + series(text, "pinisi_http_requests_total{method=\"POST\",route=\"unmatched\",status=\"404\"}"));
        assertEquals(1, series(text, "pinisi_http_requests_total{method=\"GET\",route=\"/v1/jobs/{id}\",status=\"404\"}"));
        for (String leaked : List.of("some-collection", "another-one", "path-", "random", "unknown-sub", "definitely-not")) {
            assertFalse(text.contains(leaked), "request path fragment leaked into a label: " + leaked);
        }
        assertTrue(series(text, "pinisi_http_request_duration_seconds_count{route=\"/v1/collections\"}") >= 2);
    }

    @Test void ingestionMetricsAreAlreadyUpToDateTheMomentAClientSeesAJobFinish() throws Exception {
        h = Harness.open(root);
        h.writeStandardImages();
        Files.writeString(h.images.resolve("broken.png"), "not an image");
        h.createCollection("photos");

        for (int run = 1; run <= 15; run++) {
            Map<String, Object> job = h.awaitJob(h.startIngestion("photos", h.images), java.util.Set.of("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED"), 1);
            assertEquals("PARTIAL", job.get("state"));
            // Poll at 1 ms and read the metrics the instant the job is seen finished: counters that lag behind job completion
            // (for example if they were updated asynchronously) would show run - 1 here.
            assertEquals(run, series(scrape(), "pinisi_ingestion_jobs_total{state=\"PARTIAL\"}"), "run " + run);
        }
        String text = scrape();
        assertEquals(4, series(text, "pinisi_ingestion_objects_total{result=\"indexed\"}"));
        assertEquals(14 * 4, series(text, "pinisi_ingestion_objects_total{result=\"unchanged\"}"));
        assertEquals(15, series(text, "pinisi_ingestion_objects_total{result=\"failed\"}"), "the broken file fails again on every run");
        assertEquals(1, series(text, "pinisi_collections"));
        assertEquals(4, series(text, "pinisi_collection_vectors{collection=\"photos\"}"));
        assertEquals(0, series(text, "pinisi_ingestion_jobs{state=\"RUNNING\"}"));
        assertEquals(0, series(text, "pinisi_ingestion_jobs{state=\"QUEUED\"}"));
    }

    @Test void runningJobsAreVisibleAsAGauge() throws Exception {
        h = Harness.open(root);
        h.writeStandardImages();
        h.createCollection("photos");
        h.provider.gate = new CountDownLatch(1);
        String id = h.startIngestion("photos", h.images);
        assertTrue(h.provider.entered.await(10, TimeUnit.SECONDS));

        assertEquals(1, series(scrape(), "pinisi_ingestion_jobs{state=\"RUNNING\"}"));

        h.call("DELETE", "/v1/jobs/" + id, null);
        h.provider.gate.countDown();
        h.awaitJob(id, java.util.Set.of("CANCELLED", "SUCCEEDED", "PARTIAL", "FAILED"));
        String after = scrape();
        assertEquals(0, series(after, "pinisi_ingestion_jobs{state=\"RUNNING\"}"));
        assertEquals(1, series(after, "pinisi_ingestion_jobs_total{state=\"CANCELLED\"}"));
    }

    @Test void theRateLimitIsDeterministicSparesUnauthenticatedCallersAndExemptsHealthAndMetrics() {
        var clock = new AtomicLong(100 * SECOND);
        h = new Harness(root, c -> c.withApiToken(Harness.TOKEN).withRateLimitPerSecond(3), clock::get);

        for (int i = 0; i < 5; i++) assertEquals(401, h.raw("GET", "/v1/collections", new byte[0], Map.of()).status());
        for (int i = 0; i < 3; i++) assertEquals(200, h.call("GET", "/v1/collections", null).status(), "request " + (i + 1) + " of the budget of 3");

        Resp limited = h.call("GET", "/v1/collections", null);
        assertEquals(429, limited.status());
        assertEquals("rate_limited", limited.errorCode());
        assertEquals("1", limited.header("Retry-After"));
        assertEquals(429, h.call("POST", "/v1/collections/x/search", search("red")).status(), "every API route is covered");

        assertEquals(200, h.raw("GET", "/health", new byte[0], Map.of()).status(), "liveness must keep working under load");
        String text = scrape();
        assertEquals(2, series(text, "pinisi_requests_rejected_total{reason=\"rate_limit\"}"));
        assertEquals(5, series(text, "pinisi_requests_rejected_total{reason=\"unauthorized\"}"));

        clock.addAndGet(SECOND);
        for (int i = 0; i < 3; i++) assertEquals(200, h.call("GET", "/v1/collections", null).status(), "a second later the budget is back");
        assertEquals(429, h.call("GET", "/v1/collections", null).status());
    }

    @Test void withoutARateLimitConfiguredNothingIsThrottled() {
        h = Harness.open(root);
        for (int i = 0; i < 60; i++) assertEquals(200, h.call("GET", "/v1/collections", null).status());
        assertEquals(0, series(scrape(), "pinisi_requests_rejected_total{reason=\"rate_limit\"}"));
    }

    @Test void searchesBeyondTheConcurrencyLimitAreRefusedAtOnceAndTheOthersFinishNormally() throws Exception {
        h = new Harness(root, c -> c.withApiToken(Harness.TOKEN).withMaxConcurrentSearches(2));
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        h.provider.entered = new CountDownLatch(2);
        h.provider.gate = new CountDownLatch(1);

        var first = CompletableFuture.supplyAsync(() -> h.call("POST", "/v1/collections/photos/search", search("red")));
        var second = CompletableFuture.supplyAsync(() -> h.call("POST", "/v1/collections/photos/search", search("green")));
        assertTrue(h.provider.entered.await(10, TimeUnit.SECONDS), "both searches are now inside the provider holding a permit");

        long before = System.nanoTime();
        Resp refused = h.call("POST", "/v1/collections/photos/search", search("blue"));
        assertEquals(429, refused.status());
        assertEquals("too_many_searches", refused.errorCode());
        assertEquals("1", refused.header("Retry-After"));
        assertTrue(System.nanoTime() - before < 5 * SECOND, "refused immediately, not queued behind the blocked searches");
        assertEquals(1, series(scrape(), "pinisi_requests_rejected_total{reason=\"search_concurrency\"}"));

        h.provider.gate.countDown();
        assertEquals(200, first.get(30, TimeUnit.SECONDS).status());
        assertEquals(200, second.get(30, TimeUnit.SECONDS).status());
        assertEquals(200, h.call("POST", "/v1/collections/photos/search", search("blue")).status(), "permits were released");
    }

    @Test void aSearchThatFailsValidationStillReleasesItsPermit() {
        h = new Harness(root, c -> c.withApiToken(Harness.TOKEN).withMaxConcurrentSearches(1));
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        for (int i = 0; i < 5; i++) {
            assertEquals(400, h.call("POST", "/v1/collections/photos/search", "{}").status());
            assertEquals(400, h.call("POST", "/v1/collections/photos/search", "{not json").status());
            assertEquals(415, h.raw("POST", "/v1/collections/photos/search", "{}".getBytes(), Map.of("Authorization", "Bearer " + Harness.TOKEN)).status());
        }
        assertEquals(200, h.call("POST", "/v1/collections/photos/search", search("red")).status(), "a leaked permit would have wedged search at limit 1");
        assertEquals(0, series(scrape(), "pinisi_requests_rejected_total{reason=\"search_concurrency\"}"));
    }

    @Test void aSearchThatFailsInternallyStillReleasesItsPermit() {
        h = new Harness(root, c -> c.withApiToken(Harness.TOKEN).withMaxConcurrentSearches(1));
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        h.provider.failQueries = new IllegalStateException("provider down");
        for (int i = 0; i < 3; i++) assertEquals(500, h.call("POST", "/v1/collections/photos/search", search("red")).status());
        h.provider.failQueries = null;
        assertEquals(200, h.call("POST", "/v1/collections/photos/search", search("red")).status());
    }

    @Test void metricsNeverExposeSecretsPathsOrDataContents() throws Exception {
        h = Harness.open(root);
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        h.call("POST", "/v1/collections/photos/search", search("red"));
        String text = scrape();
        assertFalse(text.contains(Harness.TOKEN), "the token must never be echoed");
        assertFalse(text.contains(h.images.toString()));
        assertFalse(text.contains(h.data.toString()));
        assertFalse(text.contains("red.png"), "no object names");
        assertFalse(text.contains("Bearer"));
    }

    @Test void saturationSignalsArePresent() {
        h = Harness.open(root);
        String text = scrape();
        assertEquals(0, series(text, "pinisi_http_queue_depth"));
        assertTrue(series(text, "pinisi_http_requests_in_flight") >= 0);
        assertTrue(series(text, "pinisi_process_uptime_seconds") >= 0);
    }
}
