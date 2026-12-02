package ai.andalus.pinisi.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PinisiCliTest {
    @TempDir Path root;
    private Harness h;
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    private Harness open() { return h = Harness.open(root); }
    @AfterEach void stop() { if (h != null) h.close(); }

    private String out() { return outBytes.toString(StandardCharsets.UTF_8); }
    private String err() { return errBytes.toString(StandardCharsets.UTF_8); }

    private int cli(String... args) { return cliWithEnv(Map.of(RuntimeConfig.TOKEN_ENV, Harness.TOKEN), args); }

    private int cliWithEnv(Map<String, String> extraEnv, String... args) {
        outBytes.reset();
        errBytes.reset();
        Map<String, String> env = new HashMap<>(extraEnv);
        env.put("PINISI_URL", h.base());
        return PinisiCli.run(args, env, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private Path definitionFile(String id) throws Exception {
        Path file = root.resolve(id + ".json");
        Files.writeString(file, Harness.collectionBody(id));
        return file;
    }

    @Test void theWholeWorkflowFromTheCommandLine() throws Exception {
        open();
        h.writeStandardImages();

        assertEquals(0, cli("health"));
        assertEquals("ok", out().trim());

        assertEquals(0, cli("collections", "create", "--file", definitionFile("photos").toString()));
        assertTrue(out().contains("created collection photos"), out());
        assertEquals(0, cli("collections", "list"));
        assertTrue(out().contains("photos  Photos  [[IMAGE]]"), out());
        assertEquals(0, cli("collections", "get", "photos"));
        assertTrue(out().contains("vectors: 0") && out().contains("demo-color-rgb"), out());

        assertEquals(0, cli("ingest", "photos", h.images.toString(), "--wait"), err() + out());
        assertTrue(out().contains("SUCCEEDED"), out());
        assertTrue(err().contains("indexed=4"), "progress goes to stderr so stdout stays clean: " + err());
        assertFalse(out().contains("indexed=4\nindexed=4"));

        assertEquals(0, cli("search", "photos", "red"));
        String[] lines = out().strip().split("\n");
        assertEquals(4, lines.length);
        assertTrue(lines[0].matches("1\\.000  red\\.png"), lines[0]);
        assertTrue(lines[1].endsWith("orange.png"), lines[1]);

        assertEquals(0, cli("search", "photos", "blue", "--limit", "1", "--offset", "0", "--filter", "image.format=png"));
        assertEquals("1.000  blue.png", out().strip());

        assertEquals(0, cli("jobs", "list"));
        assertTrue(out().contains("SUCCEEDED") && out().contains("photos"), out());
        String jobId = out().strip().split("\\s+")[0];
        assertEquals(0, cli("jobs", "get", jobId));
        assertTrue(out().contains("discovered=4"), out());
        assertEquals(0, cli("jobs", "cancel", jobId));
        assertTrue(out().contains("cancellation requested"), out());

        assertEquals(0, cli("collections", "delete", "photos"));
        assertEquals(1, cli("collections", "get", "photos"));
        assertTrue(err().contains("collection_not_found"), err());
    }

    @Test void jsonModePrintsTheRawResponseForScripts() throws Exception {
        open();
        h.writeStandardImages();
        cli("collections", "create", "--file", definitionFile("photos").toString());
        cli("ingest", "photos", h.images.toString(), "--wait");

        assertEquals(0, cli("--json", "search", "photos", "green"));
        Map<String, Object> parsed = Json.parseObject(out());
        assertEquals("green.png", ((Map<?, ?>) ((List<?>) parsed.get("results")).getFirst()).get("sourceKey"));
        assertEquals(0, cli("--json", "collections", "list"));
        assertEquals(1, ((List<?>) Json.parseObject(out()).get("collections")).size());
    }

    @Test void aJobThatDidNotFullySucceedExitsWithThree() throws Exception {
        open();
        h.writeStandardImages();
        Files.writeString(h.images.resolve("broken.png"), "not an image");
        cli("collections", "create", "--file", definitionFile("photos").toString());

        assertEquals(3, cli("ingest", "photos", h.images.toString(), "--wait"));
        assertTrue(out().contains("PARTIAL"), out());
        assertTrue(out().contains("failed: broken.png -> UNSUPPORTED_FORMAT"), out());
    }

    @Test void serverSideErrorsAreReportedWithTheirCodeAndExitOne() throws Exception {
        open();
        cli("collections", "create", "--file", definitionFile("photos").toString());
        assertEquals(1, cli("ingest", "photos", "/etc"));
        assertEquals("error: path_not_allowed: The path is not under an allowed ingestion root", err().strip());
        assertEquals(1, cli("ingest", "nope", h.images.toString()));
        assertTrue(err().contains("collection_not_found"));
        assertEquals(1, cli("collections", "create", "--file", definitionFile("photos").toString()));
        assertTrue(err().contains("collection_exists"));
        assertEquals(1, cli("jobs", "get", "no-such-job"));
        assertTrue(err().contains("job_not_found"));
        assertEquals("", out(), "errors never pollute stdout");
    }

    @Test void aMissingOrWrongTokenIsReportedAsUnauthorized() {
        open();
        assertEquals(0, cliWithEnv(Map.of(), "health"), "health needs no token");
        assertEquals(1, cliWithEnv(Map.of(), "collections", "list"));
        assertTrue(err().contains("unauthorized"), err());
        assertEquals(1, cliWithEnv(Map.of(RuntimeConfig.TOKEN_ENV, "a-completely-wrong-token"), "collections", "list"));
        assertTrue(err().contains("unauthorized"), err());
    }

    @Test void usageMistakesExitTwoWithUsageAndTouchNothing() {
        open();
        List<String[]> mistakes = List.of(new String[]{}, new String[]{"bogus"}, new String[]{"collections"}, new String[]{"collections", "frobnicate"},
                new String[]{"collections", "get"}, new String[]{"collections", "create"}, new String[]{"collections", "create", "--file"},
                new String[]{"ingest", "only-one-arg"}, new String[]{"ingest", "c", "/p", "--bogus"}, new String[]{"search", "c"},
                new String[]{"search", "c", "text", "--limit", "many"}, new String[]{"search", "c", "text", "--limit"}, new String[]{"search", "c", "text", "--filter", "novalue"},
                new String[]{"search", "c", "text", "--bogus"}, new String[]{"jobs"}, new String[]{"jobs", "get"}, new String[]{"health", "extra"},
                new String[]{"--url"}, new String[]{"--url", "ftp://host", "health"}, new String[]{"--url", "not a url", "health"});
        for (String[] args : mistakes) {
            assertEquals(2, cli(args), String.join(" ", args));
            assertTrue(err().contains("Usage: pinisi"), String.join(" ", args));
            assertEquals("", out());
        }
        assertEquals(0, ((List<?>) h.call("GET", "/v1/collections", null).json().get("collections")).size());
    }

    @Test void helpPrintsUsageToStdoutAndSucceeds() {
        open();
        assertEquals(0, cli("--help"));
        assertTrue(out().contains("Usage: pinisi"));
    }

    @Test void anUnreachableServerIsAPlainErrorNotAStackTrace() {
        open();
        outBytes.reset();
        errBytes.reset();
        int code = PinisiCli.run(new String[]{"--url", "http://127.0.0.1:1", "health"}, Map.of(), new PrintStream(outBytes), new PrintStream(errBytes));
        assertEquals(1, code);
        assertTrue(err().startsWith("error: cannot reach http://127.0.0.1:1"), err());
        assertFalse(err().contains("\tat "), "no stack trace");
    }

    @Test void somethingThatIsNotAPinisiServerIsRecognisedAsSuch() throws Exception {
        open();
        var plain = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        plain.createContext("/", exchange -> {
            byte[] page = "<html>hello</html>".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, page.length);
            exchange.getResponseBody().write(page);
            exchange.close();
        });
        plain.start();
        try {
            int code = PinisiCli.run(new String[]{"--url", "http://127.0.0.1:" + plain.getAddress().getPort(), "health"}, Map.of(),
                    new PrintStream(outBytes), new PrintStream(errBytes));
            assertEquals(1, code);
            assertTrue(err().contains("not JSON"), err());
        } finally {
            plain.stop(0);
        }
    }

    @Test void theTokenIsNeverSentInTheClearToANonLoopbackHost() {
        open();
        int code = PinisiCli.run(new String[]{"--url", "http://203.0.113.7:8080", "collections", "list"},
                Map.of(RuntimeConfig.TOKEN_ENV, Harness.TOKEN), new PrintStream(outBytes), new PrintStream(errBytes));
        assertEquals(1, code);
        assertTrue(err().contains("Refusing to send the API token over plain http"), err());
        assertTrue(err().contains("https"), err());
        assertFalse(err().contains(Harness.TOKEN) || out().contains(Harness.TOKEN), "and the token itself is never printed");
    }

    @Test void createFromAMissingOrUnreadableFileFailsCleanly() {
        open();
        assertEquals(1, cli("collections", "create", "--file", root.resolve("nope.json").toString()));
        assertTrue(err().contains("cannot read"), err());
        assertEquals(1, cli("collections", "create", "--file", root.toString()), "a directory is not a file");
    }
}
