package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.example.DemoColorEmbeddingProvider;
import ai.andalus.pinisi.api.EmbeddingCapabilities;
import ai.andalus.pinisi.api.EmbeddingRequest;
import ai.andalus.pinisi.api.EmbeddingResponse;
import ai.andalus.pinisi.api.TextContent;
import ai.andalus.pinisi.spi.MultimodalEmbeddingProvider;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

/** A real server on an ephemeral port over a real on-disk workspace, plus a small HTTP client. */
final class Harness implements AutoCloseable {
    static final String TOKEN = "correct-horse-battery-staple";

    /** Wraps the demo provider so tests can block embedding, make queries fail, and count calls. */
    static final class ControlledProvider implements MultimodalEmbeddingProvider {
        private final DemoColorEmbeddingProvider delegate = new DemoColorEmbeddingProvider();
        final AtomicInteger embedCalls = new AtomicInteger();
        volatile CountDownLatch gate;
        volatile CountDownLatch entered = new CountDownLatch(1);
        volatile RuntimeException failQueries;

        @Override public String id() { return delegate.id(); }
        @Override public EmbeddingCapabilities capabilities() { return delegate.capabilities(); }
        @Override public EmbeddingResponse embed(EmbeddingRequest request) {
            embedCalls.incrementAndGet();
            if (failQueries != null && request.inputs().stream().anyMatch(i -> i.content() instanceof TextContent)) throw failQueries;
            entered.countDown();
            CountDownLatch g = gate;
            if (g != null) {
                try { g.await(30, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return delegate.embed(request);
        }
    }

    record Resp(int status, String body, HttpHeaders headers) {
        Map<String, Object> json() { return Json.parseObject(body); }
        @SuppressWarnings("unchecked") String errorCode() { return (String) ((Map<String, Object>) json().get("error")).get("code"); }
        String header(String name) { return headers.firstValue(name).orElse(null); }
    }

    final Path data, images;
    final Workspace workspace;
    final PinisiServer server;
    final ControlledProvider provider;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String token;

    Harness(Path root, UnaryOperator<RuntimeConfig> customize) { this(root, customize, new ControlledProvider()); }

    Harness(Path root, UnaryOperator<RuntimeConfig> customize, ControlledProvider provider) {
        this(root, customize, provider, System::nanoTime);
    }

    Harness(Path root, UnaryOperator<RuntimeConfig> customize, java.util.function.LongSupplier nanoClock) {
        this(root, customize, new ControlledProvider(), nanoClock);
    }

    Harness(Path root, UnaryOperator<RuntimeConfig> customize, ControlledProvider provider, java.util.function.LongSupplier nanoClock) {
        try {
            this.data = root.resolve("data");
            this.images = Files.createDirectories(root.resolve("images")).toRealPath();
            this.provider = provider;
            RuntimeConfig config = customize.apply(RuntimeConfig.defaults(data).withPort(0).withAllowRoots(List.of(images)));
            this.token = config.apiToken();
            this.workspace = new Workspace(config, List.of(provider));
            this.server = PinisiServer.start(workspace, nanoClock);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Harness open(Path root) { return new Harness(root, c -> c.withApiToken(TOKEN)); }

    String base() { return "http://127.0.0.1:" + server.port(); }

    Resp call(String method, String path, String jsonBody) {
        Map<String, String> headers = new HashMap<>();
        if (jsonBody != null) headers.put("Content-Type", "application/json");
        if (token != null) headers.put("Authorization", "Bearer " + token);
        return raw(method, path, jsonBody == null ? new byte[0] : jsonBody.getBytes(StandardCharsets.UTF_8), headers);
    }

    /** POSTs with chunked transfer encoding (no Content-Length), so only a streamed size check can stop it. */
    Resp rawChunked(String path, byte[] body) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(body))).build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return new Resp(response.statusCode(), response.body(), response.headers());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Sends a hand-written request line (which the JDK client would refuse to build) and returns the status code. */
    int rawStatus(String requestTarget) {
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(10_000);
            String request = "GET " + requestTarget + " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + (token == null ? "" : "Authorization: Bearer " + token + "\r\n") + "Connection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String statusLine = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            return Integer.parseInt(statusLine.split(" ")[1]);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Resp raw(String method, String path, byte[] body, Map<String, String> headers) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(60));
            headers.forEach(request::header);
            request.method(method, body.length == 0 && !method.equals("POST") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Resp(response.statusCode(), response.body(), response.headers());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static String collectionBody(String id) {
        var space = DemoColorEmbeddingProvider.SPACE;
        return Json.write(Map.of("id", id, "name", "Photos", "description", "demo",
                "embeddingSpace", Map.of("id", space.id(), "provider", space.provider(), "model", space.model(),
                        "revision", space.revision(), "dimensions", space.dimensions(), "metric", space.metric()),
                "indexedModalities", List.of("IMAGE")));
    }

    void createCollection(String id) {
        Resp response = call("POST", "/v1/collections", collectionBody(id));
        if (response.status() != 201) throw new AssertionError("create failed: " + response.status() + " " + response.body());
    }

    void writeImage(String name, int rgb) { writeImage(images, name, rgb); }

    static void writeImage(Path directory, String name, int rgb) {
        try {
            BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) image.setRGB(x, y, rgb);
            ImageIO.write(image, "png", directory.resolve(name).toFile());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void writeStandardImages() {
        writeImage("red.png", 0xFF0000);
        writeImage("green.png", 0x00FF00);
        writeImage("blue.png", 0x0000FF);
        writeImage("orange.png", 0xFF8000);
    }

    String startIngestion(String collection, Path directory) {
        Resp response = call("POST", "/v1/collections/" + collection + "/ingestions",
                Json.write(Map.of("source", Map.of("type", "filesystem", "path", directory.toString()))));
        if (response.status() != 202) throw new AssertionError("ingestion not accepted: " + response.status() + " " + response.body());
        return (String) response.json().get("id");
    }

    /** Polls until the job reaches one of the states. */
    Map<String, Object> awaitJob(String id, Set<String> states) { return awaitJob(id, states, 20); }

    Map<String, Object> awaitJob(String id, Set<String> states, long pollMillis) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            Map<String, Object> job = call("GET", "/v1/jobs/" + id, null).json();
            if (states.contains(job.get("state"))) return job;
            try { Thread.sleep(pollMillis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        throw new AssertionError("job " + id + " did not reach " + states + ": " + call("GET", "/v1/jobs/" + id, null).body());
    }

    Map<String, Object> finishIngestion(String collection, Path directory) {
        return awaitJob(startIngestion(collection, directory), Set.of("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED"));
    }

    @Override public void close() { server.close(); }
}
