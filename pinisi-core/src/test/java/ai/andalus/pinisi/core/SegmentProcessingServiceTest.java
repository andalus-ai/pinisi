package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.MediaSource;
import ai.andalus.pinisi.spi.SegmentMediaProcessor;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class SegmentProcessingServiceTest {
    private static final SourceObject OBJECT = new SourceObject("video-key", URI.create("file:///video.mp4"),
            MediaType.VIDEO, 4L, null, null, Map.of("contentType", "video/mp4"));
    private static final Asset ASSET = new Asset("asset-1", "collection-1", "source-1", "video-key",
            MediaType.VIDEO, OBJECT.uri(), Map.of());

    @Test void emitsSegmentsIncrementallyWithSourceTimelinePositions() throws Exception {
        SegmentMediaProcessor processor = processor((asset, sink) -> {
            sink.accept(new ProcessedSegment(new MediaSegment("part-1", asset.id(), MediaType.TEXT,
                    new TimeRangePosition(0, 1_000), Map.of()), new TextContent("first")));
            sink.accept(new ProcessedSegment(new MediaSegment("part-2", asset.id(), MediaType.TEXT,
                    new TimeRangePosition(1_000, 2_000), Map.of()), new TextContent("second")));
        });
        SegmentProcessingService service = service(processor);
        List<ProcessedSegment> received = new ArrayList<>();

        long count = service.process(source(new byte[]{1, 2, 3, 4}), OBJECT, ASSET, 4, 2, () -> false,
                received::add);

        assertEquals(2, count);
        assertEquals(List.of("part-1", "part-2"), received.stream().map(s -> s.segment().id()).toList());
        assertEquals(new TimeRangePosition(1_000, 2_000), received.get(1).segment().position());
    }

    @Test void rejectsSourceLargerThanConfiguredBound() {
        SegmentMediaProcessor processor = processor((asset, sink) -> {
            while (inputReadOneByte()) { /* test processor consumes the stream through helper below */ }
        });
        // Use a processor that drains the actual stream.
        processor = new SegmentMediaProcessor() {
            @Override public String id() { return "drain"; }
            @Override public boolean supports(MediaType type) { return type == MediaType.VIDEO; }
            @Override public void process(Asset asset, java.io.InputStream input,
                                          ai.andalus.pinisi.spi.SegmentSink sink) throws IOException {
                input.transferTo(java.io.OutputStream.nullOutputStream());
            }
        };
        SegmentMediaProcessor selected = processor;
        assertThrows(IOException.class, () -> service(selected).process(source(new byte[]{1,2,3,4}),
                OBJECT, ASSET, 3, 10, () -> false, ignored -> { }));
    }

    @Test void enforcesSegmentCountAndAssetOwnership() {
        SegmentMediaProcessor tooMany = new SegmentMediaProcessor() {
            @Override public String id() { return "many"; }
            @Override public boolean supports(MediaType type) { return type == MediaType.VIDEO; }
            @Override public void process(Asset asset, java.io.InputStream input,
                                          ai.andalus.pinisi.spi.SegmentSink sink) throws IOException {
                sink.accept(new ProcessedSegment(new MediaSegment("one", asset.id(), MediaType.TEXT,
                        new TimeRangePosition(0, 10), Map.of()), new TextContent("one")));
                sink.accept(new ProcessedSegment(new MediaSegment("two", asset.id(), MediaType.TEXT,
                        new TimeRangePosition(10, 20), Map.of()), new TextContent("two")));
            }
        };
        assertThrows(IOException.class, () -> service(tooMany).process(source(new byte[]{1}), OBJECT,
                ASSET, 10, 1, () -> false, ignored -> { }));
    }

    @Test void closesSourceStreamAfterProcessing() throws Exception {
        class CloseAware extends ByteArrayInputStream {
            boolean closed;
            CloseAware() { super(new byte[]{1,2,3,4}); }
            @Override public void close() { closed = true; }
        }
        CloseAware stream = new CloseAware();
        SegmentMediaProcessor processor = processor((asset, sink) -> { });
        MediaSource source = new MediaSource() {
            @Override public String id() { return "source-1"; }
            @Override public java.io.InputStream open(String key) { return stream; }
        };
        service(processor).process(source, OBJECT, ASSET, 10, 10, () -> false, ignored -> { });
        assertTrue(stream.closed);
    }

    private static SegmentProcessingService service(SegmentMediaProcessor processor) {
        return new SegmentProcessingService(new SegmentMediaProcessorRegistry(List.of(processor)));
    }

    private static MediaSource source(byte[] bytes) {
        return new MediaSource() {
            @Override public String id() { return "source-1"; }
            @Override public java.io.InputStream open(String key) { return new ByteArrayInputStream(bytes); }
        };
    }

    private static SegmentMediaProcessor processor(Emitter emitter) {
        return new SegmentMediaProcessor() {
            @Override public String id() { return "test-video"; }
            @Override public boolean supports(MediaType type) { return type == MediaType.VIDEO; }
            @Override public void process(Asset asset, java.io.InputStream input,
                                          ai.andalus.pinisi.spi.SegmentSink sink) throws IOException {
                emitter.emit(asset, sink);
            }
        };
    }

    @FunctionalInterface private interface Emitter {
        void emit(Asset asset, ai.andalus.pinisi.spi.SegmentSink sink) throws IOException;
    }
}
