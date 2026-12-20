package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.IngestionCheckpoint;
import java.util.List;
import java.util.Objects;

/** One bounded page of ingestion checkpoints; a null cursor indicates the final page. */
public record IngestionCheckpointPage(List<IngestionCheckpoint> checkpoints, String nextCursor) {
    public IngestionCheckpointPage {
        checkpoints = List.copyOf(Objects.requireNonNull(checkpoints, "checkpoints"));
        if (checkpoints.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("checkpoints must not contain null");
        }
        if (nextCursor != null && nextCursor.isBlank()) {
            throw new IllegalArgumentException("nextCursor must be null or non-blank");
        }
    }

    public boolean hasNext() {
        return nextCursor != null;
    }
}
