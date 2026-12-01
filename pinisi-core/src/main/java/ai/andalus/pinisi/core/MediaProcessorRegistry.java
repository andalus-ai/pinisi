package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.spi.MediaProcessor;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable registry of optional processors, indexed by the modalities they support. */
public final class MediaProcessorRegistry {
    private final Map<MediaType, MediaProcessor> processors;

    public MediaProcessorRegistry(Collection<? extends MediaProcessor> processors) {
        Objects.requireNonNull(processors, "processors");
        EnumMap<MediaType, MediaProcessor> registered = new EnumMap<>(MediaType.class);
        for (MediaProcessor processor : processors) {
            Objects.requireNonNull(processor, "processor");
            for (MediaType type : MediaType.values()) {
                if (!processor.supports(type)) continue;
                if (registered.putIfAbsent(type, processor) != null) {
                    throw new IllegalArgumentException("A media processor is already registered for " + type);
                }
            }
        }
        this.processors = Map.copyOf(registered);
    }

    public Optional<MediaProcessor> find(MediaType type) {
        return Optional.ofNullable(processors.get(Objects.requireNonNull(type, "mediaType")));
    }

    public static MediaProcessorRegistry empty() {
        return new MediaProcessorRegistry(List.of());
    }
}