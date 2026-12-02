package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.example.DemoColorEmbeddingProvider;
import ai.andalus.pinisi.spi.MultimodalEmbeddingProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceTest {
    @TempDir Path root;

    private Workspace open(RuntimeConfig config) { return new Workspace(config, List.of(new DemoColorEmbeddingProvider())); }
    private RuntimeConfig config() throws Exception {
        return RuntimeConfig.defaults(root.resolve("data")).withAllowRoots(List.of(Files.createDirectories(root.resolve("images"))));
    }

    @Test void redactionRemovesTheDataDirectoryAndEveryAllowedRootFromText() throws Exception {
        try (Workspace workspace = open(config())) {
            String images = root.resolve("images").toRealPath().toString();
            String data = root.resolve("data").toAbsolutePath().normalize().toString();
            String message = "NoSuchFileException: " + images + "/album/cat.png while reading; journal " + data + "/journal/x";
            String redacted = workspace.redact(message);
            assertFalse(redacted.contains(images), redacted);
            assertFalse(redacted.contains(data), redacted);
            assertTrue(redacted.contains("cat.png"), "the part that helps the caller is kept: " + redacted);
            assertNull(workspace.redact(null));
            assertEquals("nothing to hide", workspace.redact("nothing to hide"));
        }
    }

    @Test void aSecondWorkspaceOnTheSameDirectoryIsRefusedWhileTheFirstIsOpen() throws Exception {
        try (Workspace first = open(config())) {
            var failure = assertThrows(IllegalStateException.class, () -> open(config()));
            assertTrue(failure.getMessage().contains("already open"), failure.getMessage());
        }
        assertDoesNotThrow(() -> open(config()).close(), "and it can be opened again once the first is closed");
    }

    @Test void providerSelectionIsExplicitAndFailsWithAHelpfulMessage() throws Exception {
        var none = assertThrows(IllegalStateException.class, () -> new Workspace(config(), List.of()));
        assertTrue(none.getMessage().contains("No embedding provider"), none.getMessage());

        MultimodalEmbeddingProvider demo = new DemoColorEmbeddingProvider();
        MultimodalEmbeddingProvider other = new MultimodalEmbeddingProvider() {
            @Override public String id() { return "other"; }
            @Override public ai.andalus.pinisi.api.EmbeddingCapabilities capabilities() { return demo.capabilities(); }
            @Override public ai.andalus.pinisi.api.EmbeddingResponse embed(ai.andalus.pinisi.api.EmbeddingRequest request) { return demo.embed(request); }
        };
        var ambiguous = assertThrows(IllegalStateException.class, () -> new Workspace(config(), List.of(demo, other)));
        assertTrue(ambiguous.getMessage().contains("--provider"), ambiguous.getMessage());

        var unknown = assertThrows(IllegalStateException.class,
                () -> new Workspace(config().withProviderId("nope"), List.of(new DemoColorEmbeddingProvider())));
        assertTrue(unknown.getMessage().contains("demo-color"), "lists what is available: " + unknown.getMessage());
    }

    @Test void anAllowedRootThatDoesNotExistFailsAtStartupNotAtFirstIngestion() {
        var config = RuntimeConfig.defaults(root.resolve("data")).withAllowRoots(List.of(root.resolve("no-such-dir")));
        assertThrows(IllegalArgumentException.class, () -> open(config));
    }

    @Test void aFailedStartupDoesNotLeaveTheDataDirectoryLocked() throws Exception {
        assertThrows(IllegalStateException.class, () -> new Workspace(config(), List.of()));
        // The provider check runs before the stores are opened, so nothing may be held after the failure.
        assertDoesNotThrow(() -> open(config()).close());
    }

    @Test void closingWhileAJobIsRunningCancelsItAndReleasesTheDirectory() throws Exception {
        Path images = Files.createDirectories(root.resolve("images"));
        Harness.writeImage(images, "a.png", 0xFF0000);
        Harness.writeImage(images, "b.png", 0x00FF00);
        var slow = new Harness.ControlledProvider();
        slow.gate = new CountDownLatch(1);
        var entered = slow.entered;
        var gate = slow.gate;
        var calls = slow.embedCalls;
        Workspace workspace = new Workspace(config().withDrain(Duration.ofSeconds(10)), List.of(slow));
        var space = DemoColorEmbeddingProvider.SPACE;
        workspace.createCollection(new ai.andalus.pinisi.api.CollectionDefinition("photos", "Photos", "", space,
                java.util.Set.of(ai.andalus.pinisi.api.MediaType.IMAGE), java.util.Map.of()));
        workspace.startIngestion("photos", images.toRealPath().toString());
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        new Thread(() -> { try { Thread.sleep(200); } catch (InterruptedException ignored) { } gate.countDown(); }).start();

        workspace.close();

        assertEquals(1, calls.get(), "cancellation stopped the job before it started the second object");
        try (Workspace reopened = open(config())) {
            assertEquals(1L, reopened.vectorCount("photos"), "the finished object is durable");
            var job = reopened.startIngestion("photos", images.toRealPath().toString());
            assertNotNull(job);
        }
    }
}
