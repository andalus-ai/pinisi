package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.spi.MediaProcessor;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/** Immutable, modality-keyed registry of media processors. */
public final class MediaProcessorRegistry {
    private final Map<MediaType, MediaProcessor> processors;
    public MediaProcessorRegistry(Collection<? extends MediaProcessor> processors) {
        Objects.requireNonNull(processors, "processors");
        EnumMap<MediaType, MediaProcessor> registered = new EnumMap<>(MediaType.class);
        for (MediaProcessor processor : processors) {
            Objects.requireNonNull(processor, "processor");
            MediaType type = Objects.requireNonNull(processor.mediaType(), "processor.mediaType");
            if (registered.putIfAbsent(type, processor) != null)
                throw new IllegalArgumentException("A media processor is already registered for " + type);
        }
        this.processors = Map.copyOf(registered);
    }
    public MediaProcessor require(MediaType type) {
        MediaProcessor processor = processors.get(Objects.requireNonNull(type, "mediaType"));
        if (processor == null) throw new IllegalArgumentException("No media processor registered for " + type);
        return processor;
    }
}
