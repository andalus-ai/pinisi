package ai.andalus.pinisi.api;

import java.util.Objects;

/** One BM25-style lexical match and its uncalibrated relevance score. */
public record LexicalMatch(LexicalDocument document, double score) {
    public LexicalMatch {
        Objects.requireNonNull(document, "document");
        if (!Double.isFinite(score) || score < 0) {
            throw new IllegalArgumentException("score must be finite and non-negative");
        }
    }
}
