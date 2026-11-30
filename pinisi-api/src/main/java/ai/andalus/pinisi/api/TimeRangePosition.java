package ai.andalus.pinisi.api;

/**
 * Half-open media interval [start, end), measured in milliseconds from the
 * beginning of the original audio/video asset.
 */
public record TimeRangePosition(long startMillis, long endMillis) implements SegmentPosition {
    public TimeRangePosition {
        if (startMillis < 0) throw new IllegalArgumentException("startMillis must not be negative");
        if (endMillis <= startMillis) throw new IllegalArgumentException("endMillis must be greater than startMillis");
    }
}
