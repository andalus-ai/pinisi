package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.EmbeddingExecutor;
import ai.andalus.pinisi.spi.MediaSource;
import ai.andalus.pinisi.spi.SegmentMediaProcessor;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SegmentIngestionServiceTest {
    private static final EmbeddingSpace SPACE = new EmbeddingSpace("space", "test", "model", "1", 3, "cosine");
    private static final CollectionDescriptor COLLECTION = new CollectionDescriptor(
            new CollectionDefinition("videos", "Videos", "", SPACE, Set.of(MediaType.VIDEO), Map.of()),
            Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));
    private static final SourceObject OBJECT = new SourceObject("movie.mp4", URI.create("file:///movie.mp4"),
            MediaType.VIDEO, 4L, null, new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v1"), Map.of());
    private static final Asset ASSET = new Asset("asset-1", "videos", "source-1", "movie.mp4",
            MediaType.VIDEO, OBJECT.uri(), Map.of());

    @Test void embedsAndIndexesSegmentsWithDeterministicIdentityAndCheckpoint() throws Exception {
        InMemoryVectorStore vectors = new InMemoryVectorStore();
        InMemoryIngestionCheckpointStore checkpoints = new InMemoryIngestionCheckpointStore();
        AtomicInteger embeddings = new AtomicInteger();
        SegmentIngestionService service = service(vectors, checkpoints, embeddings, processor(false));
        SourceVersion version = OBJECT.version();

        var result = service.ingest(COLLECTION, source(), OBJECT, ASSET, version,
                SegmentIngestionService.Options.defaults());

        assertEquals(2, result.indexedSegments());
        assertFalse(result.unchanged());
        assertEquals(2, vectors.count("videos"));
        assertTrue(checkpoints.find(result.checkpointId()).orElseThrow().status()
                == IngestionCheckpointStatus.COMPLETED);
        assertEquals(2, embeddings.get());

        var again = service.ingest(COLLECTION, source(), OBJECT, ASSET, version,
                SegmentIngestionService.Options.defaults());
        assertTrue(again.unchanged());
        assertEquals(0, again.indexedSegments());
        assertEquals(2, embeddings.get());
        assertEquals(2, vectors.count("videos"));
    }

    @Test void retriesIncompleteWorkByReplayingDeterministicSegmentUpserts() throws Exception {
        InMemoryVectorStore vectors = new InMemoryVectorStore();
        InMemoryIngestionCheckpointStore checkpoints = new InMemoryIngestionCheckpointStore();
        AtomicInteger embeddings = new AtomicInteger();
        SegmentIngestionService first = service(vectors, checkpoints, embeddings, processor(true));

        assertThrows(IOException.class, () -> first.ingest(COLLECTION, source(), OBJECT, ASSET,
                OBJECT.version(), SegmentIngestionService.Options.defaults()));
        assertEquals(1, vectors.count("videos"));
        assertEquals(IngestionCheckpointStatus.FAILED,
                checkpoints.listIncomplete().getFirst().status());

        SegmentIngestionService retry = service(vectors, checkpoints, embeddings, processor(false));
        var result = retry.ingest(COLLECTION, source(), OBJECT, ASSET, OBJECT.version(),
                SegmentIngestionService.Options.defaults());

        assertEquals(2, result.indexedSegments());
        assertEquals(2, vectors.count("videos"), "the already-written segment is overwritten, not duplicated");
        assertEquals(IngestionCheckpointStatus.COMPLETED,
                checkpoints.find(result.checkpointId()).orElseThrow().status());
    }

    private static SegmentIngestionService service(InMemoryVectorStore vectors,
            InMemoryIngestionCheckpointStore checkpoints, AtomicInteger calls, SegmentMediaProcessor processor) {
        EmbeddingExecutor executor = new EmbeddingExecutor() {
            @Override public boolean supportsPair(String provider, MediaType query, MediaType document) {
                return "test".equals(provider) && query == MediaType.TEXT && document == MediaType.TEXT;
            }
            @Override public EmbeddingResponse embed(String provider, EmbeddingRequest request) {
                calls.incrementAndGet();
                return new EmbeddingResponse(List.of(new EmbeddingResult("segment",
                        new EmbeddingVector(SPACE, request.inputs().getFirst().content().mediaType(),
                                new float[]{1, 2, 3}))));
            }
        };
        var processing = new SegmentProcessingService(new SegmentMediaProcessorRegistry(List.of(processor)));
        return new SegmentIngestionService("test", executor, processing, vectors, null, checkpoints,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    private static SegmentMediaProcessor processor(boolean failAfterFirst) {
        return new SegmentMediaProcessor() {
            @Override public String id() { return "test-video"; }
            @Override public boolean supports(MediaType type) { return type == MediaType.VIDEO; }
            @Override public void process(Asset asset, java.io.InputStream input, ai.andalus.pinisi.spi.SegmentSink sink)
                    throws IOException {
                sink.accept(segment(asset, "part-1", 0, "first"));
                if (failAfterFirst) throw new IOException("decoder interrupted");
                sink.accept(segment(asset, "part-2", 1_000, "second"));
            }
        };
    }

    private static ProcessedSegment segment(Asset asset, String id, long start, String text) {
        return new ProcessedSegment(new MediaSegment(id, asset.id(), MediaType.TEXT,
                new TimeRangePosition(start, start + 1_000), Map.of()),
                new TextContent(text));
    }

    private static MediaSource source() {
        return new MediaSource() {
            @Override public String id() { return "source-1"; }
            @Override public java.io.InputStream open(String key) { return new ByteArrayInputStream(new byte[]{1, 2, 3, 4}); }
        };
    }
}
