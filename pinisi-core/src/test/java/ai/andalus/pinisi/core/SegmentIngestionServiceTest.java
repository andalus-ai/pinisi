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

    @Test void indexesSegmentsAndPersistsActiveManifest() throws Exception {
        var vectors = new InMemoryVectorStore(); var checkpoints = new InMemoryIngestionCheckpointStore();
        var manifests = new InMemorySegmentManifestStore(); var calls = new AtomicInteger();
        var service = service(vectors, checkpoints, manifests, calls, processor(false));
        var result = service.ingest(COLLECTION, source(), OBJECT, ASSET, OBJECT.version(),
                SegmentIngestionService.Options.defaults());
        assertEquals(2, result.indexedSegments());
        assertEquals(2, vectors.count("videos"));
        assertEquals(IngestionCheckpointStatus.COMPLETED, checkpoints.find(result.checkpointId()).orElseThrow().status());
        var manifest = manifests.find("videos", "asset-1").orElseThrow();
        assertEquals(OBJECT.version(), manifest.activeVersion());
        assertEquals(2, manifest.activeVectorIds().size());
        assertFalse(manifest.hasPendingGeneration());
        assertTrue(service.ingest(COLLECTION, source(), OBJECT, ASSET, OBJECT.version(),
                SegmentIngestionService.Options.defaults()).unchanged());
        assertEquals(2, calls.get());
    }

    @Test void segmentCheckpointDoesNotCollideWithAssetCheckpointInSharedStore() throws Exception {
        var vectors = new InMemoryVectorStore();
        var checkpoints = new InMemoryIngestionCheckpointStore();
        var manifests = new InMemorySegmentManifestStore();
        var calls = new AtomicInteger();
        String assetCheckpointId = IngestionService.checkpointId(
                COLLECTION.id(), "source-1", OBJECT.sourceKey(), OBJECT.version());
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        var assetCheckpoint = new IngestionCheckpoint(assetCheckpointId, "source-1", COLLECTION.id(),
                OBJECT.sourceKey(), OBJECT.version(), "indexed", null,
                IngestionCheckpointStatus.COMPLETED, 0, now, null);
        assertTrue(checkpoints.create(assetCheckpoint));

        var service = service(vectors, checkpoints, manifests, calls, processor(false));
        var result = service.ingest(COLLECTION, source(), OBJECT, ASSET, OBJECT.version(),
                SegmentIngestionService.Options.defaults());

        assertNotEquals(assetCheckpointId, result.checkpointId());
        assertEquals(2, result.indexedSegments());
        assertEquals(IngestionCheckpointStatus.COMPLETED,
                checkpoints.find(assetCheckpointId).orElseThrow().status());
        assertEquals(IngestionCheckpointStatus.COMPLETED,
                checkpoints.find(result.checkpointId()).orElseThrow().status());
        assertEquals(2, vectors.count(COLLECTION.id()));
    }

    @Test void retryReplaysPendingGenerationWithoutDuplicateRecords() throws Exception {
        var vectors = new InMemoryVectorStore(); var checkpoints = new InMemoryIngestionCheckpointStore();
        var manifests = new InMemorySegmentManifestStore(); var calls = new AtomicInteger();
        var first = service(vectors, checkpoints, manifests, calls, processor(true));
        assertThrows(IOException.class, () -> first.ingest(COLLECTION, source(), OBJECT, ASSET,
                OBJECT.version(), SegmentIngestionService.Options.defaults()));
        assertEquals(1, vectors.count("videos"));
        assertTrue(manifests.find("videos", "asset-1").orElseThrow().hasPendingGeneration());
        var retry = service(vectors, checkpoints, manifests, calls, processor(false));
        retry.ingest(COLLECTION, source(), OBJECT, ASSET, OBJECT.version(), SegmentIngestionService.Options.defaults());
        assertEquals(2, vectors.count("videos"));
        assertEquals(2, manifests.find("videos", "asset-1").orElseThrow().activeVectorIds().size());
    }

    @Test void interruptedSegmentIngestionReleasesLeaseAndRetryUsesNewFence() throws Exception {
        var vectors = new InMemoryVectorStore();
        var checkpoints = new InMemoryIngestionCheckpointStore();
        var manifests = new InMemorySegmentManifestStore();
        var calls = new AtomicInteger();
        var leases = new InMemoryAssetIngestionLeaseStore();

        var interrupted = service(vectors, checkpoints, manifests, calls, processor(true), leases);
        assertThrows(IOException.class, () -> interrupted.ingest(COLLECTION, source(), OBJECT, ASSET,
                OBJECT.version(), SegmentIngestionService.Options.defaults()));
        var afterFailure = leases.find(COLLECTION.id(), ASSET.id()).orElseThrow();
        assertNull(afterFailure.ownerId(), "failed processing must release its claim");
        assertEquals(1, afterFailure.fencingToken());

        var retry = service(vectors, checkpoints, manifests, calls, processor(false), leases);
        var result = retry.ingest(COLLECTION, source(), OBJECT, ASSET, OBJECT.version(),
                SegmentIngestionService.Options.defaults());

        assertEquals(2, result.indexedSegments());
        var currentLease = leases.find(COLLECTION.id(), ASSET.id()).orElseThrow();
        assertNull(currentLease.ownerId());
        assertEquals(2, currentLease.fencingToken(), "a recovery attempt must advance the fence");

        var records = vectors.search(COLLECTION, new EmbeddingVector(SPACE, MediaType.TEXT,
                new float[]{1, 2, 3}), 10);
        assertEquals(2, records.stream().filter(match ->
                "2".equals(match.record().metadata().get(AssetIngestionLeaseMetadata.FENCING_TOKEN))).count(),
                "the successful retry must write records with its new fencing token");
        assertTrue(manifests.find(COLLECTION.id(), ASSET.id()).orElseThrow().activeVectorIds().stream()
                .allMatch(id -> records.stream().anyMatch(match -> match.record().id().equals(id))));
    }

    @Test void changedVersionRetainsLastGoodGenerationUntilReplacementCompletes() throws Exception {
        var vectors = new InMemoryVectorStore(); var checkpoints = new InMemoryIngestionCheckpointStore();
        var manifests = new InMemorySegmentManifestStore(); var calls = new AtomicInteger();
        service(vectors, checkpoints, manifests, calls, processor(false)).ingest(COLLECTION, source(), OBJECT,
                ASSET, OBJECT.version(), SegmentIngestionService.Options.defaults());
        SourceVersion v2 = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v2");
        SourceObject changed = new SourceObject("movie.mp4", OBJECT.uri(), MediaType.VIDEO, 4L, null, v2, Map.of());
        var interrupted = service(vectors, checkpoints, manifests, calls, oneSegment(true));
        assertThrows(IOException.class, () -> interrupted.ingest(COLLECTION, source(), changed, ASSET, v2,
                SegmentIngestionService.Options.defaults()));
        var pending = manifests.find("videos", "asset-1").orElseThrow();
        assertEquals(OBJECT.version(), pending.activeVersion());
        assertEquals(v2, pending.pendingVersion());
        assertEquals(2, pending.activeVectorIds().size());
        assertEquals(1, pending.pendingVectorIds().size());
        assertEquals(3, vectors.count("videos"));
        service(vectors, checkpoints, manifests, calls, oneSegment(false)).ingest(COLLECTION, source(), changed,
                ASSET, v2, SegmentIngestionService.Options.defaults());
        var committed = manifests.find("videos", "asset-1").orElseThrow();
        assertEquals(v2, committed.activeVersion());
        assertEquals(1, committed.activeVectorIds().size());
        assertFalse(committed.hasPendingGeneration());
        assertFalse(committed.hasRetiringRecords());
        assertEquals(1, vectors.count("videos"));
    }

    private static SegmentIngestionService service(InMemoryVectorStore vectors,
            InMemoryIngestionCheckpointStore checkpoints, InMemorySegmentManifestStore manifests,
            AtomicInteger calls, SegmentMediaProcessor processor) {
        return service(vectors, checkpoints, manifests, calls, processor, null);
    }

    private static SegmentIngestionService service(InMemoryVectorStore vectors,
            InMemoryIngestionCheckpointStore checkpoints, InMemorySegmentManifestStore manifests,
            AtomicInteger calls, SegmentMediaProcessor processor, InMemoryAssetIngestionLeaseStore leases) {
        EmbeddingExecutor executor = new EmbeddingExecutor() {
            @Override public boolean supportsPair(String provider, MediaType query, MediaType document) {
                return "test".equals(provider) && query == MediaType.TEXT && document == MediaType.TEXT;
            }
            @Override public EmbeddingResponse embed(String provider, EmbeddingRequest request) {
                calls.incrementAndGet();
                return new EmbeddingResponse(List.of(new EmbeddingResult("segment",
                        new EmbeddingVector(SPACE, request.inputs().getFirst().content().mediaType(), new float[]{1, 2, 3}))));
            }
        };
        var processing = new SegmentProcessingService(new SegmentMediaProcessorRegistry(List.of(processor)));
        return new SegmentIngestionService("test", executor, processing, vectors, null, checkpoints, manifests,
                null, leases, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    }
    private static SegmentMediaProcessor processor(boolean fail) {
        return new SegmentMediaProcessor() {
            @Override public String id() { return "test-video"; }
            @Override public boolean supports(MediaType type) { return type == MediaType.VIDEO; }
            @Override public void process(Asset asset, java.io.InputStream input, ai.andalus.pinisi.spi.SegmentSink sink)
                    throws IOException {
                sink.accept(segment(asset, "part-1", 0, "first"));
                if (fail) throw new IOException("decoder interrupted");
                sink.accept(segment(asset, "part-2", 1_000, "second"));
            }
        };
    }
    private static SegmentMediaProcessor oneSegment(boolean fail) {
        return new SegmentMediaProcessor() {
            @Override public String id() { return "test-video-one"; }
            @Override public boolean supports(MediaType type) { return type == MediaType.VIDEO; }
            @Override public void process(Asset asset, java.io.InputStream input, ai.andalus.pinisi.spi.SegmentSink sink)
                    throws IOException {
                sink.accept(segment(asset, "part-1", 0, "updated"));
                if (fail) throw new IOException("decoder interrupted");
            }
        };
    }
    private static ProcessedSegment segment(Asset asset, String id, long start, String text) {
        return new ProcessedSegment(new MediaSegment(id, asset.id(), MediaType.TEXT,
                new TimeRangePosition(start, start + 1_000), Map.of()), new TextContent(text));
    }
    private static MediaSource source() {
        return new MediaSource() {
            @Override public String id() { return "source-1"; }
            @Override public java.io.InputStream open(String key) { return new ByteArrayInputStream(new byte[]{1, 2, 3, 4}); }
        };
    }
}