package ai.andalus.pinisi.runtime;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runtime settings. Security-relevant defaults fail closed:
 * <ul>
 *   <li>the server listens on loopback only;</li>
 *   <li>listening on any other address requires an API token of at least {@value #MIN_TOKEN_LENGTH} characters;</li>
 *   <li>no directory can be ingested unless it lies under an explicit allow-listed root.</li>
 * </ul>
 *
 * @param dataDir          durable workspace directory (collections, vectors, checkpoints, deletion journal)
 * @param bindHost         address to listen on
 * @param port             TCP port; 0 picks a free port
 * @param providerId       embedding provider to use; null means "the only one available"
 * @param allowRoots       directories under which ingestion is permitted; empty disables ingestion
 * @param apiToken         bearer token required on every request except {@code GET /health}; null disables auth
 *                         (loopback only)
 * @param rateLimitPerSecond  global request budget per second for authenticated API calls (burst = the same number);
 *                         0 disables it. {@code /health} and {@code /metrics} are exempt so the server stays observable
 * @param fencedIngestion  use the durable asset lifecycle and per-asset lease stores: ingestion claims each asset, stamps its
 *                         records with a generation and fencing token, and search hides records that are no longer current.
 *                         On startup any lease left by a process that did not shut down cleanly is released (this process owns
 *                         the data directory exclusively). Off by default; existing data keeps working when it is switched on
 * @param maxConcurrentSearches  searches are brute-force scans; beyond this many at once new ones are refused with 429
 *                         instead of queueing
 */
public record RuntimeConfig(Path dataDir, String bindHost, int port, String providerId, List<Path> allowRoots,
                            String apiToken, int maxLongSide, int maxBodyBytes, int ingestionThreads,
                            int httpThreads, Duration drain, int rateLimitPerSecond, int maxConcurrentSearches,
                            boolean fencedIngestion) {
    public static final int MIN_TOKEN_LENGTH = 16;
    public static final String TOKEN_ENV = "PINISI_API_TOKEN";

    public RuntimeConfig {
        Objects.requireNonNull(dataDir, "dataDir");
        Objects.requireNonNull(bindHost, "bindHost");
        if (port < 0 || port > 65_535) throw new IllegalArgumentException("port must be between 0 and 65535");
        if (providerId != null && providerId.isBlank()) providerId = null;
        allowRoots = List.copyOf(Objects.requireNonNull(allowRoots, "allowRoots"));
        if (apiToken != null && apiToken.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalArgumentException("The API token must be at least " + MIN_TOKEN_LENGTH + " characters");
        }
        if (maxLongSide < 16 || maxLongSide > 16_384) throw new IllegalArgumentException("maxLongSide must be between 16 and 16384");
        if (maxBodyBytes < 1024 || maxBodyBytes > 16 * 1024 * 1024) throw new IllegalArgumentException("maxBodyBytes must be between 1 KiB and 16 MiB");
        if (ingestionThreads < 1 || ingestionThreads > 32) throw new IllegalArgumentException("ingestionThreads must be between 1 and 32");
        if (httpThreads < 1 || httpThreads > 256) throw new IllegalArgumentException("httpThreads must be between 1 and 256");
        if (rateLimitPerSecond < 0 || rateLimitPerSecond > 1_000_000) throw new IllegalArgumentException("rateLimitPerSecond must be between 0 and 1000000");
        if (maxConcurrentSearches < 1 || maxConcurrentSearches > 1000) throw new IllegalArgumentException("maxConcurrentSearches must be between 1 and 1000");
        Objects.requireNonNull(drain, "drain");
        if (drain.isNegative()) throw new IllegalArgumentException("drain must not be negative");
        if (apiToken == null && !isLoopback(bindHost)) {
            throw new IllegalArgumentException("Refusing to listen on " + bindHost + " without an API token: set "
                    + TOKEN_ENV + " (at least " + MIN_TOKEN_LENGTH + " characters) or bind to 127.0.0.1");
        }
    }

    public static RuntimeConfig defaults(Path dataDir) {
        return new RuntimeConfig(dataDir, "127.0.0.1", 8080, null, List.of(), null, 1024, 1024 * 1024, 2, 16, Duration.ofSeconds(30), 0, 8, false);
    }

    public RuntimeConfig withBindHost(String value) { return new RuntimeConfig(dataDir, value, port, providerId, allowRoots, apiToken, maxLongSide, maxBodyBytes, ingestionThreads, httpThreads, drain, rateLimitPerSecond, maxConcurrentSearches, fencedIngestion); }
    public RuntimeConfig withPort(int value) { return new RuntimeConfig(dataDir, bindHost, value, providerId, allowRoots, apiToken, maxLongSide, maxBodyBytes, ingestionThreads, httpThreads, drain, rateLimitPerSecond, maxConcurrentSearches, fencedIngestion); }
    public RuntimeConfig withProviderId(String value) { return new RuntimeConfig(dataDir, bindHost, port, value, allowRoots, apiToken, maxLongSide, maxBodyBytes, ingestionThreads, httpThreads, drain, rateLimitPerSecond, maxConcurrentSearches, fencedIngestion); }
    public RuntimeConfig withAllowRoots(List<Path> value) { return new RuntimeConfig(dataDir, bindHost, port, providerId, value, apiToken, maxLongSide, maxBodyBytes, ingestionThreads, httpThreads, drain, rateLimitPerSecond, maxConcurrentSearches, fencedIngestion); }
    public RuntimeConfig withApiToken(String value) { return new RuntimeConfig(dataDir, bindHost, port, providerId, allowRoots, value, maxLongSide, maxBodyBytes, ingestionThreads, httpThreads, drain, rateLimitPerSecond, maxConcurrentSearches, fencedIngestion); }
    public RuntimeConfig withMaxBodyBytes(int value) { return new RuntimeConfig(dataDir, bindHost, port, providerId, allowRoots, apiToken, maxLongSide, value, ingestionThreads, httpThreads, drain, rateLimitPerSecond, maxConcurrentSearches, fencedIngestion); }
    public RuntimeConfig withIngestionThreads(int value) { return new RuntimeConfig(dataDir, bindHost, port, providerId, allowRoots, apiToken, maxLongSide, maxBodyBytes, value, httpThreads, drain, rateLimitPerSecond, maxConcurrentSearches, fencedIngestion); }
    public RuntimeConfig withRateLimitPerSecond(int value) { return new RuntimeConfig(dataDir, bindHost, port, providerId, allowRoots, apiToken, maxLongSide, maxBodyBytes, ingestionThreads, httpThreads, drain, value, maxConcurrentSearches, fencedIngestion); }
    public RuntimeConfig withMaxConcurrentSearches(int value) { return new RuntimeConfig(dataDir, bindHost, port, providerId, allowRoots, apiToken, maxLongSide, maxBodyBytes, ingestionThreads, httpThreads, drain, rateLimitPerSecond, value, fencedIngestion); }
    public RuntimeConfig withFencedIngestion(boolean value) { return new RuntimeConfig(dataDir, bindHost, port, providerId, allowRoots, apiToken, maxLongSide, maxBodyBytes, ingestionThreads, httpThreads, drain, rateLimitPerSecond, maxConcurrentSearches, value); }
    public RuntimeConfig withDrain(Duration value) { return new RuntimeConfig(dataDir, bindHost, port, providerId, allowRoots, apiToken, maxLongSide, maxBodyBytes, ingestionThreads, httpThreads, value, rateLimitPerSecond, maxConcurrentSearches, fencedIngestion); }

    static boolean isLoopback(String host) {
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Cannot resolve bind address " + host);
        }
    }

    public static final String USAGE = """
            Usage: PinisiServer --data DIR [options]
              --data DIR              durable workspace directory (required)
              --bind HOST             listen address (default 127.0.0.1; anything else requires %s)
              --port N                listen port (default 8080)
              --provider ID           embedding provider id (default: the only one on the classpath)
              --allow-root DIR        permit ingestion under DIR (repeatable; none = ingestion disabled)
              --max-long-side N       longest side images are scaled to before embedding (default 1024)
              --max-body-bytes N      largest accepted request body (default 1048576)
              --ingestion-threads N   concurrent ingestion jobs (default 2)
              --drain-seconds N       how long shutdown waits for running jobs (default 30)
              --fenced-ingestion      claim each asset with a durable lease and fence stale writers (default off)
              --rate-limit N          global API requests per second, 0 = unlimited (default 0; /health and /metrics exempt)
              --max-concurrent-searches N  searches allowed at once before new ones get 429 (default 8)
            The API token is read from the %s environment variable, never from the command line.""".formatted(TOKEN_ENV, TOKEN_ENV);

    /** Parses command-line flags; the token comes from {@code env}. Throws IllegalArgumentException with usage on mistakes. */
    public static RuntimeConfig fromArgs(String[] args, Map<String, String> env) {
        Path data = null;
        String bind = "127.0.0.1", provider = null;
        int port = 8080, maxLongSide = 1024, maxBody = 1024 * 1024, ingestion = 2, drain = 30, rateLimit = 0, maxSearches = 8;
        boolean fenced = false;
        List<Path> roots = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            if (!flag.startsWith("--")) throw new IllegalArgumentException("Unexpected argument: " + flag + "\n" + USAGE);
            if (flag.equals("--fenced-ingestion")) { fenced = true; continue; } // the only flag without a value
            if (i + 1 >= args.length) throw new IllegalArgumentException("Missing value for " + flag + "\n" + USAGE);
            String value = args[++i];
            try {
                switch (flag) {
                    case "--data" -> data = Path.of(value);
                    case "--bind" -> bind = value;
                    case "--port" -> port = Integer.parseInt(value);
                    case "--provider" -> provider = value;
                    case "--allow-root" -> roots.add(Path.of(value));
                    case "--max-long-side" -> maxLongSide = Integer.parseInt(value);
                    case "--max-body-bytes" -> maxBody = Integer.parseInt(value);
                    case "--ingestion-threads" -> ingestion = Integer.parseInt(value);
                    case "--drain-seconds" -> drain = Integer.parseInt(value);
                    case "--rate-limit" -> rateLimit = Integer.parseInt(value);
                    case "--max-concurrent-searches" -> maxSearches = Integer.parseInt(value);
                    default -> throw new IllegalArgumentException("Unknown option " + flag + "\n" + USAGE);
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Option " + flag + " needs a number, got \"" + value + "\"");
            }
        }
        if (data == null) throw new IllegalArgumentException("--data is required\n" + USAGE);
        String token = env.get(TOKEN_ENV);
        return new RuntimeConfig(data, bind, port, provider, roots, token == null || token.isEmpty() ? null : token,
                maxLongSide, maxBody, ingestion, 16, Duration.ofSeconds(drain), rateLimit, maxSearches, fenced);
    }
}
