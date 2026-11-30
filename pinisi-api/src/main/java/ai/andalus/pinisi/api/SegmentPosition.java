package ai.andalus.pinisi.api;

/**
 * Position of a searchable segment within its original asset.
 *
 * <p>Positions are expressed in the source asset's coordinate system, never
 * in a transient decoder or processing buffer.</p>
 */
public sealed interface SegmentPosition permits TimeRangePosition, OrdinalRangePosition {
}
