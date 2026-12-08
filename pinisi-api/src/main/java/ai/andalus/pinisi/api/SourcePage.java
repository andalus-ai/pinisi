package ai.andalus.pinisi.api;

import java.util.List;
import java.util.Objects;

/**
 * One page of source objects. A null nextCursor indicates the end of the current
 * traversal. Pages do not, by themselves, imply a snapshot-consistent listing:
 * source contents may change between page requests.
 */
public record SourcePage(List<SourceObject> items, String nextCursor) {
    public SourcePage {
        items = List.copyOf(Objects.requireNonNull(items, "items"));
        if (nextCursor != null && nextCursor.isBlank()) throw new IllegalArgumentException("nextCursor must not be blank");
    }
    public boolean hasMore() { return nextCursor != null; }
}
