package ai.andalus.pinisi.api;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SearchResultTest {
    private static Asset asset() {
        return new Asset("asset-1", "collection-1", "source-1", "object-1",
                MediaType.VIDEO, URI.create("file:///media/video.mp4"), Map.of());
    }

    @Test
    void preservesAssetOnlyConstructor() {
        var result = new SearchResult(asset(), 0.75);
        assertTrue(result.segment().isEmpty());
        assertEquals("asset-1", result.asset().id());
        assertEquals(0.75, result.score());
    }

    @Test
    void carriesMatchedSegmentAndParentAsset() {
        var segment = new MediaSegment("shot-2", "asset-1", MediaType.VIDEO,
                new TimeRangePosition(10_000, 12_500), Map.of("scene", "arrival"));
        var result = new SearchResult(asset(), segment, 0.91);
        assertEquals(segment, result.segment().orElseThrow());
        assertEquals(result.asset().id(), result.segment().orElseThrow().assetId());
    }

    @Test
    void permitsExtractedModalityToDifferFromOriginalAssetModality() {
        var transcript = new MediaSegment("transcript-1", "asset-1", MediaType.TEXT,
                new TimeRangePosition(1_000, 2_000), Map.of());
        var result = new SearchResult(asset(), transcript, 0.8);
        assertEquals(MediaType.TEXT, result.segment().orElseThrow().mediaType());
    }

    @Test
    void hitIdentityDistinguishesSegmentsOfTheSameAsset() {
        var first = new MediaSegment("first", "asset-1", MediaType.VIDEO,
                new TimeRangePosition(0, 1_000), Map.of());
        var second = new MediaSegment("second", "asset-1", MediaType.VIDEO,
                new TimeRangePosition(1_000, 2_000), Map.of());

        var firstResult = new SearchResult(asset(), first, 0.8);
        var secondResult = new SearchResult(asset(), second, 0.7);
        var assetResult = new SearchResult(asset(), 0.6);

        assertNotEquals(firstResult.hitId(), secondResult.hitId());
        assertNotEquals(firstResult.hitId(), assetResult.hitId());
        assertEquals(firstResult.hitId(), new SearchResult(asset(), first, 0.1).hitId());
    }

    @Test
    void rejectsSegmentFromAnotherAsset() {
        var otherAsset = new MediaSegment("shot-2", "another-asset", MediaType.VIDEO,
                new TimeRangePosition(0, 1_000), Map.of());
        assertThrows(IllegalArgumentException.class, () -> new SearchResult(asset(), otherAsset, 0.5));
    }
}
