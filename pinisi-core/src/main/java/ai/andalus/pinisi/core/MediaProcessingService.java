package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.BinaryContent;
import ai.andalus.pinisi.api.EmbeddingContent;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.SourceObject;
import ai.andalus.pinisi.api.TextContent;
import ai.andalus.pinisi.spi.MediaProcessor;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/** Thin facade that selects and validates the processor for one source object. */
public final class MediaProcessingService {
    private final MediaProcessorRegistry processors;
    public MediaProcessingService(MediaProcessorRegistry processors) {
        this.processors = Objects.requireNonNull(processors, "processors");
    }
    public static MediaProcessingService defaults() {
        return new MediaProcessingService(new MediaProcessorRegistry(
                Arrays.stream(MediaType.values()).map(DefaultProcessor::new).toList()));
    }
    public EmbeddingContent process(SourceObject source, byte[] content) throws java.io.IOException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(content, "content");
        EmbeddingContent result = processors.require(source.mediaType()).process(source, content.clone());
        if (result == null) throw new IllegalStateException("Media processor returned null for " + source.sourceKey());
        if (result.mediaType() != source.mediaType())
            throw new IllegalStateException("Media processor for " + source.mediaType() + " returned content for " + result.mediaType());
        return result;
    }
    private record DefaultProcessor(MediaType mediaType) implements MediaProcessor {
        private DefaultProcessor { Objects.requireNonNull(mediaType, "mediaType"); }
        @Override public EmbeddingContent process(SourceObject source, byte[] content) {
            if (mediaType == MediaType.TEXT) return new TextContent(new String(content, StandardCharsets.UTF_8));
            String contentType = source.metadata().getOrDefault("contentType", "application/octet-stream");
            return new BinaryContent(mediaType, contentType, content);
        }
    }
}
