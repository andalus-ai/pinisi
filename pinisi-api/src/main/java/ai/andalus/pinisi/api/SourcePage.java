package ai.andalus.pinisi.api;

import java.util.List;
import java.util.Objects;

/** One page of source objects. A null nextCursor indicates the end of discovery. */
public record SourcePage(List<SourceObject> items, String nextCursor) {
    public SourcePage {
        items = List.copyOf(Objects.requireNonNull(items, "items"));
        if (nextCursor != null && nextCursor.isBlank()) throw new IllegalArgumentException("nextCursor must not be blank");
    }
    public boolean hasMore() { return nextCursor != null; }
}
