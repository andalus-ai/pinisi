package ai.andalus.pinisi.api;

import java.util.Objects;

/**
 * Half-open structural range [start, end) for page, chunk, frame, token or
 * character-oriented segments.
 */
public record OrdinalRangePosition(Unit unit, long start, long end) implements SegmentPosition {
    public enum Unit { PAGE, CHUNK, FRAME, TOKEN, CHARACTER }

    public OrdinalRangePosition {
        Objects.requireNonNull(unit, "unit");
        if (start < 0) throw new IllegalArgumentException("start must not be negative");
        if (end <= start) throw new IllegalArgumentException("end must be greater than start");
    }
}
