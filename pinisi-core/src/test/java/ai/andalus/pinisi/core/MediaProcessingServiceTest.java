package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.MediaProcessor;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class MediaProcessingServiceTest {
    private static SourceObject source(MediaType type, Map<String, String> metadata) {
        return new SourceObject("key", URI.create("file:///key"), type, 3L, null, null, metadata);
    }

    @Test void defaultProcessorPassesThroughBinaryContentAndMetadata() {
        var result = MediaProcessingService.defaults().process(
                source(MediaType.IMAGE, Map.of("contentType", "image/png")), new byte[]{1, 2, 3});
        assertEquals(MediaType.IMAGE, result.content().mediaType());
        assertEquals("image/png", result.content().contentType());
        assertArrayEquals(new byte[]{1, 2, 3}, result.content().data());
        assertTrue(result.metadata().isEmpty());
    }

    @Test void customProcessorNormalizesContentAndExposesProvenance() {
        MediaProcessor custom = processor(MediaType.IMAGE, "normalized-image", "image/normalized");
        var service = MediaProcessingService.withProcessor(custom);
        var result = service.process(source(MediaType.IMAGE, Map.of()), new byte[]{1, 2, 3});
        assertEquals("image/normalized", result.content().contentType());
        assertArrayEquals(new byte[]{9, 8, 7}, result.content().data());
        assertEquals("normalized-image", service.processorId(MediaType.IMAGE).orElseThrow());
    }

    @Test void registryRejectsTwoProcessorsForTheSameModality() {
        assertThrows(IllegalArgumentException.class, () -> new MediaProcessorRegistry(List.of(
                processor(MediaType.IMAGE, "one", "image/png"),
                processor(MediaType.IMAGE, "two", "image/png"))));
    }

    @Test void processorOutputMustPreserveSourceModality() {
        MediaProcessor wrong = new MediaProcessor() {
            @Override public String id() { return "wrong"; }
            @Override public boolean supports(MediaType type) { return type == MediaType.IMAGE; }
            @Override public ProcessedMedia process(MediaType type, String contentType, byte[] data) {
                return new ProcessedMedia(new BinaryContent(MediaType.AUDIO, "audio/wav", new byte[]{1}), Map.of());
            }
        };
        assertThrows(MediaProcessingException.class, () -> MediaProcessingService.withProcessor(wrong)
                .process(source(MediaType.IMAGE, Map.of()), new byte[]{1}));
    }

    private static MediaProcessor processor(MediaType supported, String id, String contentType) {
        return new MediaProcessor() {
            @Override public String id() { return id; }
            @Override public boolean supports(MediaType type) { return type == supported; }
            @Override public ProcessedMedia process(MediaType type, String hint, byte[] data) {
                return new ProcessedMedia(new BinaryContent(type, contentType, new byte[]{9, 8, 7}),
                        Map.of("processor.normalized", "true"));
            }
        };
    }
}