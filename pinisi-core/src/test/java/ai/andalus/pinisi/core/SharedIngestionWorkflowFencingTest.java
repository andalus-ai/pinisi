package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.EmbeddingExecutor;
import ai.andalus.pinisi.spi.MultimodalEmbeddingProvider;
import ai.andalus.pinisi.spi.SegmentMediaProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SharedIngestionWorkflowFencingTest {
    private static final String COLLECTION_ID = "shared-media";
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("shared-space", "test", "model", "1", 3, "cosine");

    @TempDir Path temp;

    @Test
    void segmentWorkflowTakesOverExpiredAssetLeaseAndStaleAssetWorkerCannotWrite() throws Exception {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition(COLLECTION_ID, "Shared media", "",
                SPACE, Set.of(MediaType.IMAGE), Map.of()));
        var source = new IngestionServiceTest.FakeSource("shared-source");
        source.put("photo.png", new byte[]{3, 4, 5}, "v1");
        SourceObject object = source.list(new SourcePageRequest(null, 10)).items().getFirst();
        String assetId = IngestionService.assetId(COLLECTION_ID, source.id(), object.sourceKey());
        Asset asset = new Asset(assetId, COLLECTION_ID, source.id(), object.sourceKey(),
                object.mediaType(), object.uri(), object.metadata());
        SourceVersion version = object.version();

        var clock = new MutableClock(Instant.parse("2026-12-01T00:00:00Z"));
        Path leaseDirectory = temp.resolve("leases");
        Path lifecycleDirectory = temp.resolve("lifecycles");
        Path manifestDirectory = temp.resolve("manifests");
        var assetLeases = new FileAssetIngestionLeaseStore(leaseDirectory);
        var segmentLeases = new FileAssetIngestionLeaseStore(leaseDirectory);
        var assetLifecycles = new FileAssetLifecycleStore(lifecycleDirectory);
        var segmentLifecycles = new FileAssetLifecycleStore(lifecycleDirectory);
        var manifests = new FileSegmentManifestStore(manifestDirectory);
        var vectors = new InMemoryVectorStore();
        var lexical = new InMemoryBm25LexicalIndex();
        var assetCheckpoints = new InMemoryIngestionCheckpointStore();
        var segmentCheckpoints = new InMemoryIngestionCheckpointStore();

        CountDownLatch embeddingEntered = new CountDownLatch(1);
        CountDownLatch releaseEmbedding = new CountDownLatch(1);
        var provider = new BlockingImageProvider(embeddingEntered, releaseEmbedding);
        var assetEmbeddings = new MultimodalEmbeddingService(
                new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var assetService = new IngestionService("test", catalog, assetEmbeddings, vectors, lexical,
                assetCheckpoints, clock, MediaProcessingService.defaults(), manifests,
                assetLifecycles, assetLeases);

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<IngestionService.Report> staleWorker = worker.submit(
                    () -> assetService.ingest(COLLECTION_ID, source));
            assertTrue(embeddingEntered.await(5, TimeUnit.SECONDS),
                    "asset worker must reach embedding while holding its lease");

            // Simulate a worker pause longer than the five-minute lease duration.
            clock.set(clock.instant().plusSeconds(6 * 60));
            var segmentService = segmentService(vectors, segmentCheckpoints, manifests,
                    segmentLifecycles, segmentLeases, clock);
            var segmentResult = segmentService.ingest(collection, source, object, asset, version,
                    SegmentIngestionService.Options.defaults());

            assertEquals(1, segmentResult.indexedSegments());
            var successorLease = segmentLeases.find(COLLECTION_ID, assetId).orElseThrow();
            assertEquals(2, successorLease.fencingToken());
            assertNull(successorLease.ownerId(), "the successor releases its claim after committing");

            releaseEmbedding.countDown();
            IngestionService.Report staleReport = staleWorker.get(5, TimeUnit.SECONDS);
            assertEquals(1, staleReport.failed(),
                    "the old asset worker must fail when it tries to renew its expired lease");
            assertEquals(0, staleReport.indexed());
            assertEquals(1, vectors.count(COLLECTION_ID),
                    "only the segment written by the successor may remain indexed");

            VectorRecord record = vectors.search(collection,
                    new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 1, 1}), 10)
                    .getFirst().record();
            assertTrue(record.segment().isPresent());
            assertEquals("2", record.metadata().get(AssetIngestionLeaseMetadata.FENCING_TOKEN));
            assertEquals(AssetLifecycleStatus.ACTIVE,
                    segmentLifecycles.find(COLLECTION_ID, assetId).orElseThrow().status());
            assertEquals(1, manifests.find(COLLECTION_ID, assetId).orElseThrow().activeVectorIds().size());
        } finally {
            releaseEmbedding.countDown();
            worker.shutdownNow();
        }
    }

    private static SegmentIngestionService segmentService(InMemoryVectorStore vectors,
            InMemoryIngestionCheckpointStore checkpoints, FileSegmentManifestStore manifests,
            FileAssetLifecycleStore lifecycles, FileAssetIngestionLeaseStore leases, Clock clock) {
        AtomicInteger calls = new AtomicInteger();
        EmbeddingExecutor executor = new EmbeddingExecutor() {
            @Override public boolean supportsPair(String provider, MediaType query, MediaType document) {
                return "test".equals(provider) && query == MediaType.TEXT && document == MediaType.TEXT;
            }
            @Override public EmbeddingResponse embed(String provider, EmbeddingRequest request) {
                calls.incrementAndGet();
                return new EmbeddingResponse(List.of(new EmbeddingResult("segment",
                        new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{7, 8, 9}))));
            }
        };
        SegmentMediaProcessor processor = new SegmentMediaProcessor() {
            @Override public String id() { return "shared-image-segmenter"; }
            @Override public boolean supports(MediaType type) { return type == MediaType.IMAGE; }
            @Override public void process(Asset sourceAsset, java.io.InputStream input,
                    ai.andalus.pinisi.spi.SegmentSink sink) throws IOException {
                sink.accept(new ProcessedSegment(new MediaSegment("caption", sourceAsset.id(), MediaType.TEXT,
                        new OrdinalRangePosition(OrdinalRangePosition.Unit.CHARACTER, 0, 7), Map.of()), new TextContent("a red bicycle")));
            }
        };
        var processing = new SegmentProcessingService(new SegmentMediaProcessorRegistry(List.of(processor)));
        return new SegmentIngestionService("test", executor, processing, vectors, null, checkpoints,
                manifests, lifecycles, leases, clock);
    }

    private static final class BlockingImageProvider implements MultimodalEmbeddingProvider {
        private final CountDownLatch entered;
        private final CountDownLatch release;

        private BlockingImageProvider(CountDownLatch entered, CountDownLatch release) {
            this.entered = entered;
            this.release = release;
        }

        @Override public String id() { return "test"; }
        @Override public EmbeddingCapabilities capabilities() {
            return new EmbeddingCapabilities("test", "model", "1",
                    Set.of(MediaType.IMAGE, MediaType.TEXT),
                    Set.of(new EmbeddingPair(MediaType.TEXT, MediaType.IMAGE)), 4, true, false);
        }
        @Override public EmbeddingResponse embed(EmbeddingRequest request) {
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS))
                    throw new IllegalStateException("test did not release blocked embedding");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("embedding interrupted", e);
            }
            return new EmbeddingResponse(request.inputs().stream().map(input -> {
                byte[] data = ((BinaryContent) input.content()).data();
                float[] values = new float[]{data[0], data[1], data[2]};
                return new EmbeddingResult(input.id(),
                        new EmbeddingVector(SPACE, MediaType.IMAGE, values));
            }).toList());
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now;
        private MutableClock(Instant now) { this.now = now; }
        void set(Instant value) { now = value; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
