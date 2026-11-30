package ai.andalus.pinisi.api;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class SearchQueryGranularityTest {
    private static final List<EmbeddingInput> INPUTS =
            List.of(new EmbeddingInput("query", new TextContent("harbor")));
    private static final Set<MediaType> TARGETS = Set.of(MediaType.VIDEO);

    @Test void defaultsToAssetGranularityForLegacyConstructors() {
        assertEquals(ResultGranularity.ASSET,
                new SearchQuery("videos", INPUTS, TARGETS, 10).resultGranularity());
        assertEquals(ResultGranularity.ASSET,
                new SearchQuery("videos", INPUTS, TARGETS, java.util.Map.of(), 0, 10).resultGranularity());
    }

    @Test void supportsExplicitSegmentGranularity() {
        var query = new SearchQuery("videos", INPUTS, TARGETS, 10, ResultGranularity.SEGMENT);
        assertEquals(ResultGranularity.SEGMENT, query.resultGranularity());
    }

    @Test void rejectsNullGranularity() {
        assertThrows(NullPointerException.class,
                () -> new SearchQuery("videos", INPUTS, TARGETS, java.util.Map.of(), 0, 10, null));
    }
}
