package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.MediaProcessor;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class MediaProcessingServiceTest {
    private static SourceObject source(MediaType type, Map<String, String> metadata) {
        return new SourceObject("key", URI.create("file:///key"), type, 3L, null, null, metadata);
    }
    @Test void defaultProcessorMapsUtf8TextToTextContent() throws Exception {
        var result = MediaProcessingService.defaults().process(source(MediaType.TEXT, Map.of()), "hello".getBytes(StandardCharsets.UTF_8));
        assertEquals(new TextContent("hello"), result);
    }
    @Test void defaultProcessorKeepsBinaryModalityAndContentType() throws Exception {
        var result = MediaProcessingService.defaults().process(source(MediaType.IMAGE, Map.of("contentType", "image/png")), new byte[]{1,2,3});
        assertInstanceOf(BinaryContent.class, result);
        assertEquals(MediaType.IMAGE, result.mediaType());
        assertEquals("image/png", ((BinaryContent) result).contentType());
    }
    @Test void customProcessorCanReplaceDefaultForItsModality() throws Exception {
        MediaProcessor custom = new MediaProcessor() {
            @Override public MediaType mediaType() { return MediaType.IMAGE; }
            @Override public EmbeddingContent process(SourceObject source, byte[] bytes) {
                return new BinaryContent(MediaType.IMAGE, "image/normalized", new byte[]{9,8,7});
            }
        };
        var service = new MediaProcessingService(new MediaProcessorRegistry(List.of(custom)));
        var result = (BinaryContent) service.process(source(MediaType.IMAGE, Map.of()), new byte[]{1,2,3});
        assertEquals("image/normalized", result.contentType());
        assertArrayEquals(new byte[]{9,8,7}, result.data());
    }
    @Test void registryRejectsDuplicateModalityProcessors() {
        assertThrows(IllegalArgumentException.class, () -> new MediaProcessorRegistry(List.of(processor(), processor())));
    }
    @Test void processingRejectsMismatchedOutputModality() {
        MediaProcessor wrong = new MediaProcessor() {
            @Override public MediaType mediaType() { return MediaType.IMAGE; }
            @Override public EmbeddingContent process(SourceObject source, byte[] bytes) {
                return new BinaryContent(MediaType.AUDIO, "audio/wav", new byte[]{1});
            }
        };
        assertThrows(IllegalStateException.class, () -> new MediaProcessingService(new MediaProcessorRegistry(List.of(wrong)))
                .process(source(MediaType.IMAGE, Map.of()), new byte[]{1}));
    }
    private static MediaProcessor processor() {
        return new MediaProcessor() {
            @Override public MediaType mediaType() { return MediaType.AUDIO; }
            @Override public EmbeddingContent process(SourceObject source, byte[] bytes) {
                return new BinaryContent(MediaType.AUDIO, "audio/wav", bytes);
            }
        };
    }
}
