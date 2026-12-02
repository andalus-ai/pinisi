package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.BinaryContent;
import ai.andalus.pinisi.api.MediaProcessingException;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.ProcessedMedia;
import ai.andalus.pinisi.api.SourceObject;
import ai.andalus.pinisi.spi.MediaProcessor;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Selects an optional modality processor and validates its normalized output. */
public final class MediaProcessingService {
    private final MediaProcessorRegistry processors;

    public MediaProcessingService(MediaProcessorRegistry processors) {
        this.processors = Objects.requireNonNull(processors, "processors");
    }

    public static MediaProcessingService defaults() {
        return new MediaProcessingService(MediaProcessorRegistry.empty());
    }

    /** Preserves the original single-processor injection API while using the registry internally. */
    public static MediaProcessingService withProcessor(MediaProcessor processor) {
        return new MediaProcessingService(new MediaProcessorRegistry(processor == null ? List.of() : List.of(processor)));
    }

    public ProcessedMedia process(SourceObject source, byte[] content) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(content, "content");
        String contentType = source.metadata().getOrDefault("contentType", "application/octet-stream");
        ProcessedMedia result = processors.find(source.mediaType())
                .map(processor -> processor.process(source.mediaType(), contentType, content.clone()))
                .orElseGet(() -> new ProcessedMedia(
                        new BinaryContent(source.mediaType(), contentType, content), java.util.Map.of()));
        if (result == null || result.content() == null) {
            throw new IllegalStateException("Media processor returned no content for " + source.sourceKey());
        }
        if (result.content().mediaType() != source.mediaType()) {
            throw new MediaProcessingException(MediaProcessingException.Reason.UNSUPPORTED_TYPE,
                    "Processor output modality " + result.content().mediaType()
                            + " does not match source modality " + source.mediaType());
        }
        return result;
    }

    public Optional<String> processorId(MediaType type) {
        return processors.find(type).map(MediaProcessor::id);
    }
}