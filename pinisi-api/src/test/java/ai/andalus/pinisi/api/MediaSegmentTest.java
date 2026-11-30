package ai.andalus.pinisi.api;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.Test;

class MediaSegmentTest {
    @Test
    void acceptsAudioAndVideoTimeRanges() {
        var audio = new MediaSegment("chunk-1", "asset-1", MediaType.AUDIO,
                new TimeRangePosition(1_250, 3_500), Map.of("speaker", "A"));
        var video = new MediaSegment("shot-1", "asset-2", MediaType.VIDEO,
                new TimeRangePosition(0, 2_000), Map.of());

        assertEquals("asset-1/chunk-1", audio.qualifiedId());
        assertEquals(1_250, ((TimeRangePosition) audio.position()).startMillis());
        assertEquals(MediaType.VIDEO, video.mediaType());
    }

    @Test
    void acceptsDocumentChunkPositions() {
        var segment = new MediaSegment("chunk-4", "document-1", MediaType.DOCUMENT,
                new OrdinalRangePosition(OrdinalRangePosition.Unit.CHUNK, 3, 4), Map.of());

        assertEquals(OrdinalRangePosition.Unit.CHUNK,
                ((OrdinalRangePosition) segment.position()).unit());
    }

    @Test
    void rejectsInvalidRangesAndIncompatibleTimePositions() {
        assertThrows(IllegalArgumentException.class, () -> new TimeRangePosition(-1, 10));
        assertThrows(IllegalArgumentException.class, () -> new TimeRangePosition(10, 10));
        assertThrows(IllegalArgumentException.class, () -> new OrdinalRangePosition(
                OrdinalRangePosition.Unit.PAGE, 2, 1));
        assertThrows(IllegalArgumentException.class, () -> new MediaSegment("s", "a", MediaType.DOCUMENT,
                new TimeRangePosition(0, 1), Map.of()));
    }

    @Test
    void defensivelyCopiesMetadataAndValidatesIdentity() {
        var metadata = new java.util.HashMap<String, String>();
        metadata.put("language", "en");
        var segment = new MediaSegment("s", "a", MediaType.DOCUMENT,
                new OrdinalRangePosition(OrdinalRangePosition.Unit.PAGE, 0, 1), metadata);
        metadata.put("language", "fr");

        assertEquals("en", segment.metadata().get("language"));
        assertThrows(IllegalArgumentException.class, () -> new MediaSegment(" ", "a", MediaType.DOCUMENT,
                new OrdinalRangePosition(OrdinalRangePosition.Unit.PAGE, 0, 1), Map.of()));
    }
}
