package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.spi.SegmentMediaProcessor;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable registry of streaming processors, keyed by source modality. */
public final class SegmentMediaProcessorRegistry {
    private final Map<MediaType, SegmentMediaProcessor> processors;

    public SegmentMediaProcessorRegistry(Collection<? extends SegmentMediaProcessor> processors) {
        Objects.requireNonNull(processors, "processors");
        EnumMap<MediaType, SegmentMediaProcessor> registered = new EnumMap<>(MediaType.class);
        for (SegmentMediaProcessor processor : processors) {
            Objects.requireNonNull(processor, "processor");
            if (processor.id() == null || processor.id().isBlank()) {
                throw new IllegalArgumentException("segment processor id must not be blank");
            }
            for (MediaType type : MediaType.values()) {
                if (processor.supports(type) && registered.putIfAbsent(type, processor) != null) {
                    throw new IllegalArgumentException("A segment processor is already registered for " + type);
                }
            }
        }
        this.processors = Map.copyOf(registered);
    }

    public Optional<SegmentMediaProcessor> find(MediaType type) {
        return Optional.ofNullable(processors.get(Objects.requireNonNull(type, "sourceType")));
    }
}
