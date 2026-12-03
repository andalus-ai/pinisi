package ai.andalus.pinisi.runtime;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeConfigTest {
    private static final Path DATA = Path.of("data");
    private static final String TOKEN = "0123456789abcdef";

    @Test void defaultsAreLoopbackOnlyWithNoIngestionAndNoAuth() {
        var c = RuntimeConfig.defaults(DATA);
        assertEquals("127.0.0.1", c.bindHost());
        assertTrue(c.allowRoots().isEmpty(), "ingestion is off until a root is allowed");
        assertNull(c.apiToken());
    }

    @Test void listeningBeyondLoopbackWithoutATokenIsRefused() {
        for (String host : List.of("0.0.0.0", "::", "192.168.1.10", "10.0.0.1")) {
            var failure = assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.defaults(DATA).withBindHost(host), host);
            assertTrue(failure.getMessage().contains(RuntimeConfig.TOKEN_ENV), failure.getMessage());
            assertDoesNotThrow(() -> RuntimeConfig.defaults(DATA).withApiToken(TOKEN).withBindHost(host), host + " with a token");
        }
        for (String loopback : List.of("127.0.0.1", "localhost", "127.0.0.2", "::1")) {
            assertDoesNotThrow(() -> RuntimeConfig.defaults(DATA).withBindHost(loopback), loopback);
        }
        assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.defaults(DATA).withBindHost("no-such-host.invalid"));
    }

    @Test void weakTokensAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.defaults(DATA).withApiToken("short"));
        assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.defaults(DATA).withApiToken("x".repeat(RuntimeConfig.MIN_TOKEN_LENGTH - 1)));
        assertDoesNotThrow(() -> RuntimeConfig.defaults(DATA).withApiToken("x".repeat(RuntimeConfig.MIN_TOKEN_LENGTH)));
    }

    @Test void numericSettingsAreRangeChecked() {
        var base = RuntimeConfig.defaults(DATA);
        assertThrows(IllegalArgumentException.class, () -> base.withPort(-1));
        assertThrows(IllegalArgumentException.class, () -> base.withPort(65_536));
        assertDoesNotThrow(() -> base.withPort(0));
        assertThrows(IllegalArgumentException.class, () -> base.withMaxBodyBytes(100));
        assertThrows(IllegalArgumentException.class, () -> base.withMaxBodyBytes(100 * 1024 * 1024));
        assertThrows(IllegalArgumentException.class, () -> base.withIngestionThreads(0));
        assertThrows(IllegalArgumentException.class, () -> base.withIngestionThreads(1000));
        assertThrows(IllegalArgumentException.class, () -> base.withDrain(java.time.Duration.ofSeconds(-1)));
    }

    @Test void commandLineParsing() {
        var c = RuntimeConfig.fromArgs(new String[]{"--data", "/var/pinisi", "--port", "9000", "--provider", "p", "--allow-root", "/a",
                "--allow-root", "/b", "--max-long-side", "512", "--max-body-bytes", "2048", "--ingestion-threads", "4", "--drain-seconds", "5"}, Map.of());
        assertEquals(Path.of("/var/pinisi"), c.dataDir());
        assertEquals(9000, c.port());
        assertEquals("p", c.providerId());
        assertEquals(List.of(Path.of("/a"), Path.of("/b")), c.allowRoots(), "--allow-root is repeatable");
        assertEquals(512, c.maxLongSide());
        assertEquals(4, c.ingestionThreads());
        assertEquals(5, c.drain().toSeconds());
    }

    @Test void loadLimitsHaveSafeDefaultsAndAreParsedAndRangeChecked() {
        var defaults = RuntimeConfig.defaults(DATA);
        assertEquals(0, defaults.rateLimitPerSecond(), "no rate limit unless asked for");
        assertEquals(8, defaults.maxConcurrentSearches(), "searches are bounded out of the box");

        var parsed = RuntimeConfig.fromArgs(new String[]{"--data", "d", "--rate-limit", "50", "--max-concurrent-searches", "3"}, Map.of());
        assertEquals(50, parsed.rateLimitPerSecond());
        assertEquals(3, parsed.maxConcurrentSearches());
        assertEquals(8, RuntimeConfig.fromArgs(new String[]{"--data", "d"}, Map.of()).maxConcurrentSearches());

        assertThrows(IllegalArgumentException.class, () -> defaults.withRateLimitPerSecond(-1));
        assertThrows(IllegalArgumentException.class, () -> defaults.withRateLimitPerSecond(2_000_000));
        assertDoesNotThrow(() -> defaults.withRateLimitPerSecond(0));
        assertThrows(IllegalArgumentException.class, () -> defaults.withMaxConcurrentSearches(0));
        assertThrows(IllegalArgumentException.class, () -> defaults.withMaxConcurrentSearches(5000));
        assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.fromArgs(new String[]{"--data", "d", "--rate-limit", "fast"}, Map.of()));
        assertTrue(RuntimeConfig.USAGE.contains("--rate-limit") && RuntimeConfig.USAGE.contains("--max-concurrent-searches"));
    }

    @Test void theTokenComesFromTheEnvironmentNeverFromTheCommandLine() {
        assertEquals(TOKEN, RuntimeConfig.fromArgs(new String[]{"--data", "d"}, Map.of(RuntimeConfig.TOKEN_ENV, TOKEN)).apiToken());
        assertNull(RuntimeConfig.fromArgs(new String[]{"--data", "d"}, Map.of(RuntimeConfig.TOKEN_ENV, "")).apiToken(), "an empty variable means no token");
        var failure = assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.fromArgs(new String[]{"--data", "d", "--token", TOKEN}, Map.of()));
        assertTrue(failure.getMessage().contains("Unknown option --token"), "a token on the command line would show up in ps and shell history");
        assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.fromArgs(new String[]{"--data", "d", "--bind", "0.0.0.0"}, Map.of()));
        assertDoesNotThrow(() -> RuntimeConfig.fromArgs(new String[]{"--data", "d", "--bind", "0.0.0.0"}, Map.of(RuntimeConfig.TOKEN_ENV, TOKEN)));
    }

    @Test void badCommandLinesExplainThemselvesAndShowUsage() {
        for (String[] args : new String[][]{{}, {"--port", "80"}, {"--data"}, {"--data", "d", "--port", "eighty"}, {"--data", "d", "--bogus", "1"},
                {"stray"}, {"--data", "d", "--port", "99999"}}) {
            var failure = assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.fromArgs(args, Map.of()), String.join(" ", args));
            assertNotNull(failure.getMessage());
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.fromArgs(new String[0], Map.of())).getMessage().contains("Usage:"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> RuntimeConfig.fromArgs(new String[]{"--data", "d", "--port", "eighty"}, Map.of()))
                .getMessage().contains("needs a number"));
    }
}
