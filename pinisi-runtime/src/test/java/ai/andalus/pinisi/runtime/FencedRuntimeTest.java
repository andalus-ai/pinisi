package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.core.FileAssetIngestionLeaseStore;
import ai.andalus.pinisi.runtime.Harness.Resp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** The fenced ingestion mode, exercised end to end through the real server. */
class FencedRuntimeTest {
    private static final Set<String> DONE = Set.of("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED");
    @TempDir Path root;
    private Harness h;

    @AfterEach void stop() { if (h != null) h.close(); }

    private Harness openFenced() { return h = new Harness(root, c -> c.withApiToken(Harness.TOKEN).withFencedIngestion(true)); }
    private Harness openPlain() { return h = new Harness(root, c -> c.withApiToken(Harness.TOKEN)); }

    private static double series(String text, String series) {
        for (String line : text.split("\n")) if (line.startsWith(series + " ")) return Double.parseDouble(line.substring(series.length() + 1));
        throw new AssertionError("series not found: " + series);
    }
    private double metric(String series) { return series(h.call("GET", "/metrics", null).body(), series); }

    /** Same derivation as the ingestion service: SHA-256 over collection, source and key. */
    private String assetId(String collection, String key) throws Exception {
        String source = "filesystem:" + h.images;
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest((collection + '\u0000' + source + '\u0000' + key).getBytes(StandardCharsets.UTF_8)));
    }

    private long records(String directory) throws Exception {
        Path dir = root.resolve("data").resolve(directory);
        if (!Files.isDirectory(dir)) return 0;
        try (Stream<Path> files = Files.list(dir)) { return files.filter(f -> f.toString().endsWith(".properties")).count(); }
    }

    private static String search(String text) { return Json.write(Map.of("text", text)); }

    @SuppressWarnings("unchecked") private static List<Map<String, Object>> results(Resp r) { return (List<Map<String, Object>>) r.json().get("results"); }

    private static double scoreOf(List<Map<String, Object>> results, String sourceKey) {
        return results.stream().filter(r -> r.get("sourceKey").equals(sourceKey)).findFirst().map(r -> (Double) r.get("score")).orElse(Double.NaN);
    }

    // ---- behaves like the default mode, and leaves its bookkeeping on disk ----------------------

    @Test void fencedIngestionIndexesAndSearchesLikeTheDefaultMode() throws Exception {
        openFenced();
        assertTrue(h.workspace.fencedIngestion());
        h.writeStandardImages();
        h.createCollection("photos");

        Map<String, Object> job = h.finishIngestion("photos", h.images);

        assertEquals("SUCCEEDED", job.get("state"));
        assertEquals(4L, ((Map<?, ?>) job.get("report")).get("indexed"));
        var found = results(h.call("POST", "/v1/collections/photos/search", search("red")));
        assertEquals("red.png", found.getFirst().get("sourceKey"));
        assertEquals(1.0, (Double) found.getFirst().get("score"), 1e-3);
        assertEquals("orange.png", found.get(1).get("sourceKey"));
        assertEquals(4, records("leases"), "every asset was claimed");
        assertEquals(4, records("lifecycle"), "and has a lifecycle record");
        var leases = new FileAssetIngestionLeaseStore(root.resolve("data/leases"));
        for (String key : List.of("red.png", "green.png", "blue.png", "orange.png")) {
            var lease = leases.find("photos", assetId("photos", key)).orElseThrow();
            assertEquals(1, lease.fencingToken(), key);
            assertNull(lease.ownerId(), "every lease was released when its object finished: " + key);
        }
    }

    @Test void theDefaultModeDoesNotCreateAnyFencingState() throws Exception {
        openPlain();
        assertFalse(h.workspace.fencedIngestion());
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        assertEquals(0, records("leases"));
        assertEquals(0, records("lifecycle"));
        assertFalse(Files.exists(root.resolve("data/leases")), "not even the directories");
    }

    @Test void aRestartKeepsTheIndexAndRepeatsNoWork() throws Exception {
        openFenced();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        h.close();

        openFenced();
        Map<?, ?> report = (Map<?, ?>) h.finishIngestion("photos", h.images).get("report");
        assertEquals(0L, report.get("indexed"));
        assertEquals(4L, report.get("unchanged"));
        assertEquals("green.png", results(h.call("POST", "/v1/collections/photos/search", search("green"))).getFirst().get("sourceKey"));
        assertEquals(0, metric("pinisi_startup_leases_released"), "a clean shutdown left nothing to release");
    }

    // ---- crash recovery -------------------------------------------------------------------------

    @Test void aLeaseLeftByAKilledProcessIsReleasedAtStartupSoItsAssetCanBeIndexedAgain() throws Exception {
        openFenced();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        h.close();

        // The process "died" in the middle of re-indexing red.png: it holds the lease and never released it.
        Harness.writeImage(h.images, "red.png", 0x0000FF);
        var dead = new FileAssetIngestionLeaseStore(root.resolve("data/leases"))
                .acquire("photos", assetId("photos", "red.png"), "process-that-was-killed", Instant.now(), Duration.ofMinutes(5)).orElseThrow();
        assertEquals(2, dead.fencingToken());

        openFenced();
        assertEquals(1, metric("pinisi_startup_leases_released"), "the startup sweep found and released it");
        Map<String, Object> job = h.finishIngestion("photos", h.images);

        assertEquals("SUCCEEDED", job.get("state"), job.toString());
        Map<?, ?> report = (Map<?, ?>) job.get("report");
        assertEquals(1L, report.get("indexed"), "the changed file was picked up straight away, not after the 5 minute lease");
        assertEquals(0L, report.get("contended"));
        assertEquals(3L, report.get("unchanged"));
        var lease = new FileAssetIngestionLeaseStore(root.resolve("data/leases")).find("photos", assetId("photos", "red.png")).orElseThrow();
        assertEquals(3, lease.fencingToken(), "tokens only ever increase, even across the recovery");
        assertNull(lease.ownerId());
    }

    @Test void withoutFencingThereIsNothingToSweepAndNothingChanges() throws Exception {
        openPlain();
        assertEquals(0, metric("pinisi_startup_leases_released"));
    }

    // ---- a live competing writer -----------------------------------------------------------------

    @Test void objectsHeldByAnotherLiveWriterMakeTheJobPartialNeverSucceeded() throws Exception {
        openFenced();
        h.writeStandardImages();
        h.createCollection("photos");
        var other = new FileAssetIngestionLeaseStore(root.resolve("data/leases"));
        var held = other.acquire("photos", assetId("photos", "blue.png"), "another-live-writer", Instant.now(), Duration.ofHours(1)).orElseThrow();

        Map<String, Object> job = h.finishIngestion("photos", h.images);

        assertEquals("PARTIAL", job.get("state"), "an object was skipped, so the job must not claim success");
        Map<?, ?> report = (Map<?, ?>) job.get("report");
        assertEquals(3L, report.get("indexed"));
        assertEquals(1L, report.get("contended"));
        assertEquals(0L, report.get("failed"));
        assertEquals(1, metric("pinisi_ingestion_objects_total{result=\"contended\"}"));
        assertEquals(1, metric("pinisi_ingestion_jobs_total{state=\"PARTIAL\"}"));
        assertTrue(Double.isNaN(scoreOf(results(h.call("POST", "/v1/collections/photos/search", search("blue"))), "blue.png")) || scoreOf(results(h.call("POST", "/v1/collections/photos/search", search("blue"))), "blue.png") < 0.5,
                "the skipped object is not searchable yet");

        var out = new ByteArrayOutputStream();
        int exit = PinisiCli.run(new String[]{"jobs", "get", (String) job.get("id")}, Map.of("PINISI_URL", h.base(), RuntimeConfig.TOKEN_ENV, Harness.TOKEN),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(0, exit);
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("skipped: 1 object(s) held by another writer"), out.toString(StandardCharsets.UTF_8));

        assertTrue(other.release(held, Instant.now()));
        Map<?, ?> retry = (Map<?, ?>) h.finishIngestion("photos", h.images).get("report");
        assertEquals(1L, retry.get("indexed"), "once the other writer is done the skipped object is indexed");
        assertEquals(3L, retry.get("unchanged"));
        assertEquals("blue.png", results(h.call("POST", "/v1/collections/photos/search", search("blue"))).getFirst().get("sourceKey"));
    }

    // ---- stale records through the real API ------------------------------------------------------

    @Test void aChangedImageNeverAnswersWithItsOldContent() throws Exception {
        openFenced();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        assertEquals(1.0, scoreOf(results(h.call("POST", "/v1/collections/photos/search", search("red"))), "red.png"), 1e-3);

        Harness.writeImage(h.images, "red.png", 0x0000FF); // red.png is now a blue picture
        Map<?, ?> report = (Map<?, ?>) h.finishIngestion("photos", h.images).get("report");
        assertEquals(1L, report.get("indexed"));

        var asRed = results(h.call("POST", "/v1/collections/photos/search", search("red")));
        assertEquals(0.0, scoreOf(asRed, "red.png"), 1e-3, "a record from before the change must not be visible: the file is blue now");
        assertEquals("orange.png", asRed.getFirst().get("sourceKey"));
        var asBlue = results(h.call("POST", "/v1/collections/photos/search", search("blue")));
        assertEquals(1.0, scoreOf(asBlue, "red.png"), 1e-3, "the new content is what is found");
        assertEquals(1.0, scoreOf(asBlue, "blue.png"), 1e-3);
    }

    @Test void anOftenChangingFileDoesNotGrowTheIndex() throws Exception {
        openFenced();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        assertEquals(4L, h.call("GET", "/v1/collections/photos", null).json().get("vectorCount"));

        for (int version = 1; version <= 5; version++) {
            Harness.writeImage(h.images, "red.png", 0x100000 * version);
            Files.write(h.images.resolve("red.png"), Files.readAllBytes(h.images.resolve("red.png")), java.nio.file.StandardOpenOption.APPEND); // new size => new version
            Map<?, ?> report = (Map<?, ?>) h.finishIngestion("photos", h.images).get("report");
            assertEquals(1L, report.get("indexed"), "version " + version);
            assertEquals(4L, h.call("GET", "/v1/collections/photos", null).json().get("vectorCount"),
                    "after " + version + " changes the superseded records must be gone, not merely hidden (this used to reach 9)");
        }
        h.close();

        openFenced();
        assertEquals(4L, h.call("GET", "/v1/collections/photos", null).json().get("vectorCount"), "and the removals survived a restart");
    }

    // ---- collection deletion ---------------------------------------------------------------------

    @Test void deletingACollectionRemovesItsLifecycleAndLeaseRecords() throws Exception {
        openFenced();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        assertEquals(4, records("leases"));
        assertEquals(4, records("lifecycle"));

        assertEquals(200, h.call("DELETE", "/v1/collections/photos", null).status());

        assertEquals(0, records("leases"));
        assertEquals(0, records("lifecycle"));
        h.createCollection("photos");
        Map<?, ?> fresh = (Map<?, ?>) h.finishIngestion("photos", h.images).get("report");
        assertEquals(4L, fresh.get("indexed"), "a recreated collection starts from scratch");
        assertEquals(1L, new FileAssetIngestionLeaseStore(root.resolve("data/leases")).find("photos", assetId("photos", "red.png")).orElseThrow().fencingToken(),
                "its fencing tokens start over with it");
    }

    @Test void deletionStillCleansFencingStateAfterTheFlagIsSwitchedOff() throws Exception {
        openFenced();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        h.close();

        openPlain();
        assertFalse(h.workspace.fencedIngestion());
        assertEquals(200, h.call("DELETE", "/v1/collections/photos", null).status());

        assertEquals(0, records("leases"), "fencing data on disk is collection-owned whatever the current setting");
        assertEquals(0, records("lifecycle"));
    }

    @Test void theFlagIsParsedAndDefaultsToOff() {
        assertFalse(RuntimeConfig.defaults(Path.of("d")).fencedIngestion());
        assertFalse(RuntimeConfig.fromArgs(new String[]{"--data", "d"}, Map.of()).fencedIngestion());
        var on = RuntimeConfig.fromArgs(new String[]{"--data", "d", "--fenced-ingestion", "--port", "9"}, Map.of());
        assertTrue(on.fencedIngestion(), "a flag without a value, followed by another option");
        assertEquals(9, on.port());
        assertTrue(RuntimeConfig.fromArgs(new String[]{"--fenced-ingestion", "--data", "d"}, Map.of()).fencedIngestion(), "in any position");
        assertTrue(RuntimeConfig.USAGE.contains("--fenced-ingestion"));
    }
}
