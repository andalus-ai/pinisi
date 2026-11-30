package ai.andalus.pinisi.api;

/**
 * Controls whether retrieval returns one result per parent asset or per indexed segment.
 */
public enum ResultGranularity {
    /** Collapse all matching representations to one best-scoring result per asset. */
    ASSET,
    /** Preserve each matched segment as an independent result; asset-level records remain asset hits. */
    SEGMENT
}
