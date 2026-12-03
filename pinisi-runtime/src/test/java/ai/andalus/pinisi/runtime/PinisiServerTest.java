package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.runtime.Harness.Resp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PinisiServerTest {
    @TempDir Path root;
    private Harness h;

    private Harness open() { return h = Harness.open(root); }
    @AfterEach void stop() { if (h != null) h.close(); }

    @SuppressWarnings("unchecked") private static List<Map<String, Object>> results(Resp r) { return (List<Map<String, Object>>) r.json().get("results"); }
    private static String body(Object... pairs) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put((String) pairs[i], pairs[i + 1]);
        return Json.write(m);
    }

    // ---- performance floor ---------------------------------------------------------------------

    @Test void simpleRequestsAreNotStalledByNagleAndDelayedAcknowledgements() {
        open();
        for (int warmUp = 0; warmUp < 20; warmUp++) h.call("GET", "/v1/collections", null);
        long[] micros = new long[40];
        for (int i = 0; i < micros.length; i++) {
            long start = System.nanoTime();
            assertEquals(200, h.call("GET", "/v1/collections", null).status());
            micros[i] = (System.nanoTime() - start) / 1000;
        }
        java.util.Arrays.sort(micros);
        long median = micros[micros.length / 2];
        // Without TCP_NODELAY every response waits ~40 ms for a delayed ACK. A healthy loopback request takes 1-3 ms.
        assertTrue(median < 25_000, "median request latency was " + median / 1000.0 + " ms: the ~40 ms delayed-ACK stall is back");
    }

    // ---- authentication ------------------------------------------------------------------------

    @Test void healthIsOpenAndRevealsNothing() {
        open();
        var raw = h.raw("GET", "/health", new byte[0], Map.of());
        assertEquals(200, raw.status());
        assertEquals(Map.of("status", "ok"), raw.json());
        assertEquals(405, h.raw("POST", "/health", new byte[0], Map.of()).status());
    }

    @Test void everythingElseRequiresTheTokenAndFailsClosed() {
        open();
        for (Map<String, String> headers : List.<Map<String, String>>of(
                Map.of(), Map.of("Authorization", "Bearer wrong-token-of-same-len!"), Map.of("Authorization", "Bearer x"),
                Map.of("Authorization", "Basic " + Harness.TOKEN), Map.of("Authorization", Harness.TOKEN), Map.of("Authorization", "Bearer "))) {
            Resp r = h.raw("GET", "/v1/collections", new byte[0], headers);
            assertEquals(401, r.status(), headers.toString());
            assertEquals("unauthorized", r.errorCode());
            assertEquals("Bearer", r.header("WWW-Authenticate"));
        }
        assertEquals(401, h.raw("GET", "/v1/collections?token=" + Harness.TOKEN, new byte[0], Map.of()).status(), "a token in the URL is not accepted");
        assertEquals(401, h.raw("GET", "/v1/nothing-here", new byte[0], Map.of()).status(), "unauthenticated callers cannot even probe which routes exist");
        assertEquals(200, h.raw("GET", "/v1/collections", new byte[0], Map.of("Authorization", "Bearer " + Harness.TOKEN)).status());
        assertEquals(200, h.raw("GET", "/v1/collections", new byte[0], Map.of("Authorization", "bearer " + Harness.TOKEN)).status(), "the scheme is case-insensitive");
    }

    @Test void withoutATokenOnLoopbackTheApiIsOpen() {
        h = new Harness(root, c -> c);
        assertEquals(200, h.call("GET", "/v1/collections", null).status());
    }

    // ---- collections ---------------------------------------------------------------------------

    @Test void collectionLifecycle() {
        open();
        Resp created = h.call("POST", "/v1/collections", Harness.collectionBody("photos"));
        assertEquals(201, created.status());
        assertEquals("photos", created.json().get("id"));
        assertEquals(List.of("IMAGE"), created.json().get("indexedModalities"));

        assertEquals(1, ((List<?>) h.call("GET", "/v1/collections", null).json().get("collections")).size());
        Map<String, Object> one = h.call("GET", "/v1/collections/photos", null).json();
        assertEquals(0L, one.get("vectorCount"));
        assertEquals("demo-color-rgb", ((Map<?, ?>) one.get("embeddingSpace")).get("id"));

        Resp duplicate = h.call("POST", "/v1/collections", Harness.collectionBody("photos"));
        assertEquals(409, duplicate.status());
        assertEquals("collection_exists", duplicate.errorCode());

        assertEquals(200, h.call("DELETE", "/v1/collections/photos", null).status());
        assertEquals(404, h.call("GET", "/v1/collections/photos", null).status());
        assertEquals(200, h.call("DELETE", "/v1/collections/photos", null).status(),
                "DELETE is idempotent: repeating it (for example a retry after a timeout) succeeds instead of failing with 404");
        Resp never = h.call("DELETE", "/v1/collections/never-existed", null);
        assertEquals(404, never.status(), "but a collection that never existed is still reported");
        assertEquals("collection_not_found", never.errorCode());
        assertEquals(201, h.call("POST", "/v1/collections", Harness.collectionBody("photos")).status(), "the id can be reused after deletion");
    }

    @Test void collectionCreationIsValidated() {
        open();
        var space = Map.of("id", "s", "provider", "demo-color", "model", "m", "revision", "1", "dimensions", 3, "metric", "cosine");
        Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("no name", body("id", "c1", "embeddingSpace", space, "indexedModalities", List.of("IMAGE")));
        cases.put("no modalities", body("id", "c1", "name", "n", "embeddingSpace", space));
        cases.put("empty modalities", body("id", "c1", "name", "n", "embeddingSpace", space, "indexedModalities", List.of()));
        cases.put("unknown modality", body("id", "c1", "name", "n", "embeddingSpace", space, "indexedModalities", List.of("HOLOGRAM")));
        cases.put("no embedding space", body("id", "c1", "name", "n", "indexedModalities", List.of("IMAGE")));
        cases.put("dimensions missing", body("id", "c1", "name", "n", "indexedModalities", List.of("IMAGE"),
                "embeddingSpace", Map.of("id", "s", "provider", "demo-color", "model", "m", "revision", "1", "metric", "cosine")));
        cases.put("dimensions zero", body("id", "c1", "name", "n", "indexedModalities", List.of("IMAGE"),
                "embeddingSpace", Map.of("id", "s", "provider", "demo-color", "model", "m", "revision", "1", "dimensions", 0, "metric", "cosine")));
        cases.put("dimensions as text", body("id", "c1", "name", "n", "indexedModalities", List.of("IMAGE"),
                "embeddingSpace", Map.of("id", "s", "provider", "demo-color", "model", "m", "revision", "1", "dimensions", "3", "metric", "cosine")));
        cases.put("metadata not strings", body("id", "c1", "name", "n", "embeddingSpace", space, "indexedModalities", List.of("IMAGE"), "metadata", Map.of("k", 1)));
        cases.put("name too long", body("id", "c1", "name", "x".repeat(201), "embeddingSpace", space, "indexedModalities", List.of("IMAGE")));
        for (var c : cases.entrySet()) {
            Resp r = h.call("POST", "/v1/collections", c.getValue());
            assertEquals(400, r.status(), c.getKey() + ": " + r.body());
            assertTrue(r.errorCode().startsWith("invalid"), c.getKey() + ": " + r.body());
        }
        assertTrue(h.call("POST", "/v1/collections", cases.get("unknown modality")).body().contains("IMAGE"), "the error lists the valid media types");
        assertEquals(0, ((List<?>) h.call("GET", "/v1/collections", null).json().get("collections")).size(), "nothing was created by the rejected requests");
    }

    @Test void aCollectionForAnotherProviderIsRefused() {
        open();
        var space = Map.of("id", "s", "provider", "someone-else", "model", "m", "revision", "1", "dimensions", 3, "metric", "cosine");
        Resp r = h.call("POST", "/v1/collections", body("id", "c1", "name", "n", "embeddingSpace", space, "indexedModalities", List.of("IMAGE")));
        assertEquals(422, r.status());
        assertEquals("embedding_space_mismatch", r.errorCode());
    }

    @Test void collectionIdsAreRestrictedAndCannotEscapeThePath() {
        open();
        for (String bad : List.of("Photos", "has space", "-leading", "x".repeat(64), "a/b", "..", "a..b/../c", "UPPER")) {
            Resp r = h.call("POST", "/v1/collections", body("id", bad, "name", "n", "indexedModalities", List.of("IMAGE"),
                    "embeddingSpace", Map.of("id", "s", "provider", "demo-color", "model", "m", "revision", "1", "dimensions", 3, "metric", "cosine")));
            assertEquals(400, r.status(), "id: " + bad);
        }
        assertEquals(404, h.call("GET", "/v1/collections/%2e%2e", null).status());
        assertEquals(404, h.call("GET", "/v1/collections/a%2Fb", null).status());
        assertEquals(404, h.call("GET", "/v1/collections/%5C", null).status());
        assertEquals(400, h.rawStatus("/v1/collections/%zz"), "malformed percent-encoding is a client error, never a 5xx");
        assertEquals(400, h.rawStatus("/v1/collections/%"));
        assertEquals(400, h.call("GET", "/v1/collections/Upper", null).status());
    }

    // ---- request hardening ---------------------------------------------------------------------

    @Test void requestBodiesAreStrictlyChecked() {
        open();
        String path = "/v1/collections";
        String auth = "Bearer " + Harness.TOKEN;
        byte[] ok = Harness.collectionBody("x1").getBytes(StandardCharsets.UTF_8);

        assertEquals(415, h.raw("POST", path, ok, Map.of("Authorization", auth)).status(), "no content type");
        assertEquals(415, h.raw("POST", path, ok, Map.of("Authorization", auth, "Content-Type", "text/plain")).status());
        assertEquals(415, h.raw("POST", path, ok, Map.of("Authorization", auth, "Content-Type", "application/x-www-form-urlencoded")).status());
        assertEquals(201, h.raw("POST", path, ok, Map.of("Authorization", auth, "Content-Type", "Application/JSON; charset=utf-8")).status());

        Map<String, String> json = Map.of("Authorization", auth, "Content-Type", "application/json");
        Resp malformed = h.raw("POST", path, "{\"id\":".getBytes(StandardCharsets.UTF_8), json);
        assertEquals(400, malformed.status());
        assertEquals("invalid_json", malformed.errorCode());
        assertEquals("invalid_json", h.raw("POST", path, "{\"id\":\"a\",\"id\":\"b\"}".getBytes(StandardCharsets.UTF_8), json).errorCode(), "duplicate keys");
        assertEquals("invalid_json", h.raw("POST", path, "[1,2]".getBytes(StandardCharsets.UTF_8), json).errorCode(), "an array is not an object");
        assertEquals("invalid_json", h.raw("POST", path, new byte[]{'{', '"', 'a', '"', ':', '"', (byte) 0xC3, (byte) 0x28, '"', '}'}, json).errorCode(), "invalid UTF-8");
        Resp empty = h.raw("POST", path, new byte[0], json);
        assertEquals(400, empty.status());
        assertEquals("invalid_request", empty.errorCode(), "an empty body is a missing body");
        assertEquals("invalid_json", h.raw("POST", path, " ".getBytes(StandardCharsets.UTF_8), json).errorCode(), "whitespace only is not JSON");
    }

    @Test void oversizedBodiesAreRejectedWhetherDeclaredOrChunked() {
        h = new Harness(root, c -> c.withApiToken(Harness.TOKEN).withMaxBodyBytes(1024));
        byte[] big = ("{\"id\":\"c\",\"name\":\"" + "x".repeat(4000) + "\"}").getBytes(StandardCharsets.UTF_8);
        Resp declared = h.raw("POST", "/v1/collections", big, Map.of("Authorization", "Bearer " + Harness.TOKEN, "Content-Type", "application/json"));
        assertEquals(413, declared.status());
        assertEquals("payload_too_large", declared.errorCode());
        Resp chunked = h.rawChunked("/v1/collections", big);
        assertEquals(413, chunked.status(), "no Content-Length to check up front: the streamed read must enforce the limit");
        assertEquals("payload_too_large", chunked.errorCode());
    }

    @Test void unknownRoutesAndWrongMethodsGiveTypedErrors() {
        open();
        Resp unknown = h.call("GET", "/v1/unknown", null);
        assertEquals(404, unknown.status());
        assertEquals("not_found", unknown.errorCode());
        assertEquals(404, h.call("GET", "/", null).status());
        assertEquals(404, h.call("GET", "/v2/collections", null).status());
        Resp wrong = h.call("PUT", "/v1/collections", "{}");
        assertEquals(405, wrong.status());
        assertEquals("GET, POST", wrong.header("Allow"));
        assertEquals(405, h.call("PATCH", "/v1/collections/photos", "{}").status());
        assertEquals(405, h.call("GET", "/v1/collections/photos/search", null).status());
        assertEquals(405, h.call("POST", "/v1/jobs", "{}").status());
        for (String path : List.of("/v1/collections", "/v1/jobs", "/health")) {
            Resp r = h.raw("GET", path, new byte[0], Map.of("Authorization", "Bearer " + Harness.TOKEN));
            assertEquals("application/json; charset=utf-8", r.header("Content-Type"));
            assertEquals("nosniff", r.header("X-Content-Type-Options"));
            assertEquals("no-store", r.header("Cache-Control"));
            assertNull(r.header("Access-Control-Allow-Origin"), "no CORS: other origins must not be able to call the API");
        }
    }

    // ---- ingestion and search, end to end ------------------------------------------------------

    @Test void ingestSearchAndNeverLeakServerDetails() {
        open();
        h.writeStandardImages();
        h.createCollection("photos");

        Map<String, Object> job = h.finishIngestion("photos", h.images);
        assertEquals("SUCCEEDED", job.get("state"), job.toString());
        Map<?, ?> report = (Map<?, ?>) job.get("report");
        assertEquals(4L, report.get("indexed"));
        assertEquals(true, report.get("complete"));
        assertEquals(4L, h.call("GET", "/v1/collections/photos", null).json().get("vectorCount"));

        Resp search = h.call("POST", "/v1/collections/photos/search", body("text", "red"));
        assertEquals(200, search.status());
        var results = results(search);
        assertEquals("red.png", results.getFirst().get("sourceKey"));
        assertEquals(1.0, (Double) results.getFirst().get("score"), 1e-3);
        assertEquals("orange.png", results.get(1).get("sourceKey"));
        assertEquals("IMAGE", results.getFirst().get("mediaType"));
        assertEquals("png", ((Map<?, ?>) results.getFirst().get("metadata")).get("image.format"), "processor facts are exposed as metadata");

        Resp jobs = h.call("GET", "/v1/jobs", null);
        assertTrue(jobs.body().contains(h.images.toString()), "a job echoes the path its own caller supplied");
        String all = search.body() + h.call("GET", "/v1/collections/photos", null).body()
                + Json.write(((Map<?, ?>) job.get("report")).get("failures")) + job.get("error");
        assertFalse(all.contains(h.images.toString()), "no absolute server path may appear in any response");
        assertFalse(all.contains(h.data.toString()));
        assertFalse(all.contains("file:"), "no source URIs");
        assertFalse(all.toLowerCase().contains("embedding\":["), "no raw vectors");
        assertFalse(search.body().contains("sourceId"));

        Resp paged = h.call("POST", "/v1/collections/photos/search", body("text", "red", "limit", 1, "offset", 1));
        assertEquals(1, results(paged).size());
        assertEquals("orange.png", results(paged).getFirst().get("sourceKey"));
        assertEquals(4, results(h.call("POST", "/v1/collections/photos/search", body("text", "blue", "filters", Map.of("image.format", "png")))).size());
        assertEquals(0, results(h.call("POST", "/v1/collections/photos/search", body("text", "blue", "filters", Map.of("image.format", "jpeg")))).size());
    }

    @Test void searchRequestsAreValidated() {
        open();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("no text", body("limit", 5));
        cases.put("blank text", body("text", "   "));
        cases.put("text too long", body("text", "r".repeat(2001)));
        cases.put("limit zero", body("text", "red", "limit", 0));
        cases.put("limit too big", body("text", "red", "limit", 101));
        cases.put("limit as text", body("text", "red", "limit", "5"));
        cases.put("negative offset", body("text", "red", "offset", -1));
        cases.put("unknown modality", body("text", "red", "targetModalities", List.of("HOLOGRAM")));
        cases.put("modality not indexed", body("text", "red", "targetModalities", List.of("AUDIO")));
        cases.put("text the provider cannot represent", body("text", "a dog on a beach"));
        cases.put("filters not strings", body("text", "red", "filters", Map.of("k", 1)));
        for (var c : cases.entrySet()) {
            Resp r = h.call("POST", "/v1/collections/photos/search", c.getValue());
            assertEquals(400, r.status(), c.getKey() + ": " + r.body());
        }
        assertEquals(404, h.call("POST", "/v1/collections/missing/search", body("text", "red")).status());
    }

    @Test void secondIngestionDoesNoWork() {
        open();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        int calls = h.provider.embedCalls.get();
        Map<?, ?> report = (Map<?, ?>) h.finishIngestion("photos", h.images).get("report");
        assertEquals(0L, report.get("indexed"));
        assertEquals(4L, report.get("unchanged"));
        assertEquals(calls, h.provider.embedCalls.get(), "nothing is embedded twice");
    }

    @Test void aBrokenFileGivesAPartialJobWithTheReasonAndTheRestIsIndexed() throws Exception {
        open();
        h.writeStandardImages();
        Files.writeString(h.images.resolve("broken.png"), "definitely not a png");
        h.createCollection("photos");

        Map<String, Object> job = h.finishIngestion("photos", h.images);

        assertEquals("PARTIAL", job.get("state"));
        Map<?, ?> report = (Map<?, ?>) job.get("report");
        assertEquals(4L, report.get("indexed"));
        assertEquals(1L, report.get("failed"));
        Map<?, ?> failure = (Map<?, ?>) ((List<?>) report.get("failures")).getFirst();
        assertEquals("broken.png", failure.get("sourceKey"));
        assertTrue(((String) failure.get("message")).startsWith("UNSUPPORTED_FORMAT"), failure.toString());
    }

    // ---- ingestion security --------------------------------------------------------------------

    @Test void ingestionIsDisabledWithoutAnAllowedRoot() {
        h = new Harness(root, c -> c.withAllowRoots(List.of()));
        h.createCollection("photos");
        Resp r = h.call("POST", "/v1/collections/photos/ingestions", body("source", Map.of("type", "filesystem", "path", root.toString())));
        assertEquals(403, r.status());
        assertEquals("ingestion_disabled", r.errorCode());
    }

    @Test void onlyDirectoriesUnderAnAllowedRootCanBeIngestedAndNothingElseIsRevealed() throws Exception {
        open();
        h.createCollection("photos");
        Path outside = Files.createDirectories(root.resolve("outside"));
        Harness.writeImage(outside, "secret.png", 0xFF0000);
        Path inside = Files.createDirectories(h.images.resolve("album"));
        Files.createSymbolicLink(h.images.resolve("escape"), outside);

        String existingOutside = ingest(outside.toString());
        String missingOutside = ingest(root.resolve("does-not-exist").toString());
        String traversal = ingest(h.images + "/../outside");
        String systemPath = ingest("/etc");
        String viaSymlink = ingest(h.images.resolve("escape").toString());
        for (String code : List.of(existingOutside, missingOutside, traversal, systemPath, viaSymlink)) assertEquals("path_not_allowed", code);
        assertEquals("source_not_found", ingest(h.images.resolve("missing").toString()), "inside the root a missing directory is reported");
        assertEquals("invalid_request", ingest("relative/path"));
        Harness.writeImage(h.images, "a-file.png", 0x00FF00);
        assertEquals("invalid_request", ingest(h.images.resolve("a-file.png").toString()), "a file is not a directory");
        assertEquals("job", ingest(inside.toString()), "a real directory under the root is accepted");

        Resp unknownCollection = h.call("POST", "/v1/collections/nope/ingestions", body("source", Map.of("type", "filesystem", "path", inside.toString())));
        assertEquals("collection_not_found", unknownCollection.errorCode());
        Resp badType = h.call("POST", "/v1/collections/photos/ingestions", body("source", Map.of("type", "s3", "path", inside.toString())));
        assertEquals("invalid_request", badType.errorCode());
        assertEquals(0L, h.call("GET", "/v1/collections/photos", null).json().get("vectorCount"), "nothing from outside the root was indexed");
    }

    private String ingest(String path) {
        Resp r = h.call("POST", "/v1/collections/photos/ingestions", body("source", Map.of("type", "filesystem", "path", path)));
        return r.status() == 202 ? "job" : r.errorCode();
    }

    // ---- jobs: conflict, cancellation, deletion ------------------------------------------------

    @Test void aRunningJobBlocksDuplicatesCanBeCancelledAndResumesWithoutRepeatingWork() throws Exception {
        open();
        h.writeStandardImages();
        h.createCollection("photos");
        h.provider.gate = new CountDownLatch(1);

        String jobId = h.startIngestion("photos", h.images);
        assertTrue(h.provider.entered.await(10, TimeUnit.SECONDS), "the job is now blocked inside the provider");
        assertEquals("RUNNING", h.call("GET", "/v1/jobs/" + jobId, null).json().get("state"));

        Resp duplicate = h.call("POST", "/v1/collections/photos/ingestions", body("source", Map.of("type", "filesystem", "path", h.images.toString())));
        assertEquals(409, duplicate.status());
        assertEquals("ingestion_in_progress", duplicate.errorCode());

        Resp cancel = h.call("DELETE", "/v1/jobs/" + jobId, null);
        assertEquals(202, cancel.status());
        assertEquals(true, cancel.json().get("cancelRequested"));
        h.provider.gate.countDown();

        Map<String, Object> cancelled = h.awaitJob(jobId, Set.of("CANCELLED", "SUCCEEDED", "PARTIAL", "FAILED"));
        assertEquals("CANCELLED", cancelled.get("state"));
        Map<?, ?> first = (Map<?, ?>) cancelled.get("report");
        long indexedBefore = (Long) first.get("indexed");
        assertTrue(indexedBefore >= 1 && indexedBefore < 4, "the in-flight object finished, the rest did not start: " + indexedBefore);
        assertEquals(false, first.get("complete"));

        Map<?, ?> resumed = (Map<?, ?>) h.finishIngestion("photos", h.images).get("report");
        assertEquals(indexedBefore, resumed.get("unchanged"), "what was already indexed is not redone");
        assertEquals(4L, (Long) resumed.get("indexed") + (Long) resumed.get("unchanged"));
        assertEquals(4L, h.call("GET", "/v1/collections/photos", null).json().get("vectorCount"));

        assertEquals(202, h.call("DELETE", "/v1/jobs/" + jobId, null).status(), "cancelling a finished job is a harmless no-op");
        assertEquals(404, h.call("GET", "/v1/jobs/no-such-job", null).status());
        assertEquals("job_not_found", h.call("DELETE", "/v1/jobs/no-such-job", null).errorCode());
        assertTrue(((List<?>) h.call("GET", "/v1/jobs", null).json().get("jobs")).size() >= 2);
    }

    @Test void deletingACollectionCancelsItsIngestionAndLeavesNoOrphans() throws Exception {
        open();
        h.writeStandardImages();
        h.createCollection("photos");
        h.provider.gate = new CountDownLatch(1);
        String jobId = h.startIngestion("photos", h.images);
        assertTrue(h.provider.entered.await(10, TimeUnit.SECONDS));
        new Thread(() -> {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            h.provider.gate.countDown();
        }).start();

        Resp deleted = h.call("DELETE", "/v1/collections/photos", null);

        assertEquals(200, deleted.status(), deleted.body());
        assertEquals("CANCELLED", h.awaitJob(jobId, Set.of("CANCELLED", "SUCCEEDED", "PARTIAL", "FAILED")).get("state"));
        h.createCollection("photos");
        assertEquals(0L, h.call("GET", "/v1/collections/photos", null).json().get("vectorCount"),
                "a recreated collection must not inherit vectors from the deleted one");
        Map<?, ?> fresh = (Map<?, ?>) h.finishIngestion("photos", h.images).get("report");
        assertEquals(4L, fresh.get("indexed"), "and its stale checkpoints are gone too, so everything is indexed again");
    }

    // ---- restart durability --------------------------------------------------------------------

    @Test void everythingSurvivesAServerRestart() {
        open();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        h.close();

        h = Harness.open(root);
        assertEquals(1, ((List<?>) h.call("GET", "/v1/collections", null).json().get("collections")).size());
        assertEquals(4L, h.call("GET", "/v1/collections/photos", null).json().get("vectorCount"));
        assertEquals("green.png", results(h.call("POST", "/v1/collections/photos/search", body("text", "green"))).getFirst().get("sourceKey"));
        Map<?, ?> report = (Map<?, ?>) h.finishIngestion("photos", h.images).get("report");
        assertEquals(0L, report.get("indexed"), "the restarted server did not re-embed anything");
        assertEquals(4L, report.get("unchanged"));
        assertEquals(1, ((List<?>) h.call("GET", "/v1/jobs", null).json().get("jobs")).size(), "job records are not durable: only the job just run exists, though the work was not repeated");
    }

    // ---- error safety --------------------------------------------------------------------------

    @Test void internalErrorsReturnOnlyAReferenceNeverTheirDetails() {
        open();
        h.writeStandardImages();
        h.createCollection("photos");
        h.finishIngestion("photos", h.images);
        h.provider.failQueries = new IllegalStateException("db password is hunter2 at /var/secret/path");

        Resp r = h.call("POST", "/v1/collections/photos/search", body("text", "red"));

        assertEquals(500, r.status());
        assertEquals("internal_error", r.errorCode());
        assertTrue(r.body().contains("reference"));
        assertFalse(r.body().contains("hunter2"));
        assertFalse(r.body().contains("/var/secret"));
        assertFalse(r.body().contains("IllegalStateException"));
        assertFalse(r.body().contains("at ai.andalus"), "no stack traces");
        h.provider.failQueries = null;
        assertEquals(200, h.call("POST", "/v1/collections/photos/search", body("text", "red")).status(), "the server keeps working after an internal error");
    }
}
