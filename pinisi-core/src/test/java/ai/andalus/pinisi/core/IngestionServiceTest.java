package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.IngestionCheckpointStore;
import ai.andalus.pinisi.spi.MediaSource;
import ai.andalus.pinisi.spi.MultimodalEmbeddingProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class IngestionServiceTest {
    static final String COLLECTION = "photos";
    static final EmbeddingSpace SPACE = new EmbeddingSpace("space-1", "test", "model", "1", 3, "cosine");

    private FakeSource source;
    private FakeProvider provider;
    private InMemoryVectorStore vectors;
    private InMemoryBm25LexicalIndex lexical;
    private InMemoryIngestionCheckpointStore checkpointStore;
    private DefaultCollectionCatalog catalog;
    private CollectionDescriptor collection;

    @BeforeEach
    void setUp() {
        source = new FakeSource("fake");
        provider = new FakeProvider();
        vectors = new InMemoryVectorStore();
        lexical = new InMemoryBm25LexicalIndex();
        checkpointStore = new InMemoryIngestionCheckpointStore();
        catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        collection = catalog.create(new CollectionDefinition(COLLECTION, "Photos", "", SPACE,
                Set.of(MediaType.IMAGE), Map.of()));
    }

    private IngestionService service() { return service(checkpointStore); }

    private IngestionService service(IngestionCheckpointStore store) {
        var executor = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        return new IngestionService("test", catalog, executor, vectors, lexical, store, new TickingClock());
    }

    private void seed(int count) {
        for (int i = 1; i <= count; i++) source.put("img-" + i + ".png", new byte[]{(byte) i, 2, 3}, "v1");
    }

    // ---- happy path, pagination, idempotency ---------------------------------------------------

    @Test void indexesEveryObjectAcrossSourcePagesAndReportsProgress() throws Exception {
        seed(5);
        List<IngestionService.Progress> progress = new ArrayList<>();
        var report = service().ingest(COLLECTION, source,
                IngestionService.Options.defaults().withPageSize(2).withProgress(progress::add));

        assertEquals(5, report.discovered());
        assertEquals(5, report.indexed());
        assertTrue(report.succeeded());
        assertEquals(5, vectors.count(COLLECTION));
        assertEquals(3, source.pagesServed.get(), "5 objects at page size 2 need 3 pages");
        assertTrue(checkpointStore.listByCollection(COLLECTION).stream()
                .allMatch(c -> c.status() == IngestionCheckpointStatus.COMPLETED));
        assertEquals(5, progress.getLast().indexed());
        assertTrue(progress.size() >= 5);
    }

    @Test void recordsProvenanceOnEveryVector() throws Exception {
        seed(1);
        service().ingest(COLLECTION, source);
        var record = vectors.search(collection, query(), 10).getFirst().record();
        assertEquals("fake", record.metadata().get("sourceId"));
        assertEquals("img-1.png", record.metadata().get("sourceKey"));
        assertEquals("PROVIDER_VERSION:v1", record.metadata().get("sourceVersion"));
        assertEquals(COLLECTION, record.asset().collectionId());
        assertEquals(MediaType.IMAGE, record.embedding().modality());
    }

    @Test void assetIngestionAndTombstonesShareThePerAssetLease() throws Exception {
        seed(1);
        var leases = new InMemoryAssetIngestionLeaseStore();
        var executor = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var configured = new IngestionService("test", catalog, executor, vectors, lexical, checkpointStore,
                new TickingClock(), MediaProcessingService.defaults(), null, null, leases);

        var indexed = configured.ingest(COLLECTION, source);
        assertEquals(1, indexed.indexed());
        var record = vectors.search(collection, query(), 10).getFirst().record();
        assertEquals("1", record.metadata().get(AssetIngestionLeaseMetadata.FENCING_TOKEN));
        String assetId = record.asset().id();
        assertEquals(1, leases.find(COLLECTION, assetId).orElseThrow().fencingToken());

        source.remove("img-1.png");
        var reconciled = configured.ingest(COLLECTION, source);
        assertEquals(1, reconciled.removed());
        assertEquals(0, vectors.count(COLLECTION));
        assertEquals(2, leases.find(COLLECTION, assetId).orElseThrow().fencingToken(),
                "the tombstone path advances the same asset lease fencing token");
    }

    @Test void injectedMediaProcessorContributesMetadataAndProvenance() throws Exception {
        seed(1);
        var executor = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var processor = new ai.andalus.pinisi.spi.MediaProcessor() {
            @Override public String id() { return "test-image-normalizer"; }
            @Override public boolean supports(MediaType type) { return type == MediaType.IMAGE; }
            @Override public ProcessedMedia process(MediaType type, String contentType, byte[] data) {
                return new ProcessedMedia(new BinaryContent(type, "image/normalized", new byte[]{7, 8, 9}),
                        Map.of("image.normalized", "true"));
            }
        };
        var configured = new IngestionService("test", catalog, executor, vectors, lexical,
                processor, checkpointStore, new TickingClock());

        configured.ingest(COLLECTION, source);

        var record = vectors.search(collection, query(), 10).getFirst().record();
        assertEquals("true", record.asset().metadata().get("image.normalized"));
        assertEquals("test-image-normalizer", record.metadata().get("processor"));
    }

    @Test void secondRunOverUnchangedSourceDoesNoWork() throws Exception {
        seed(4);
        service().ingest(COLLECTION, source);
        int embedCalls = provider.embedCalls.get(), opens = source.totalOpens();

        var report = service().ingest(COLLECTION, source);

        assertEquals(4, report.unchanged());
        assertEquals(0, report.indexed());
        assertEquals(embedCalls, provider.embedCalls.get(), "no object may be embedded again");
        assertEquals(opens, source.totalOpens(), "no object may be read again");
        assertEquals(4, vectors.count(COLLECTION));
        assertEquals(4, checkpointStore.listByCollection(COLLECTION).size());
    }

    // ---- changed objects -----------------------------------------------------------------------

    @Test void changedVersionIsReembeddedAndSupersededCheckpointRetired() throws Exception {
        seed(3);
        service().ingest(COLLECTION, source);
        source.put("img-2.png", new byte[]{9, 9, 9}, "v2");

        var report = service().ingest(COLLECTION, source);

        assertEquals(1, report.indexed());
        assertEquals(2, report.unchanged());
        assertEquals(3, vectors.count(COLLECTION), "the vector is replaced, not duplicated");
        assertArrayEquals(new float[]{9, 9, 9}, storedVector("img-2.png"));
        var forKey = checkpointStore.listByCollection(COLLECTION).stream()
                .filter(c -> c.sourceKey().equals("img-2.png")).toList();
        assertEquals(1, forKey.size());
        assertEquals("v2", forKey.getFirst().sourceVersion().value());
    }

    @Test void revertingToAnOlderVersionIsNotMistakenForUnchangedWhenCleanupFailed() throws Exception {
        // Superseded checkpoints cannot be removed here, so an old COMPLETED checkpoint lingers.
        var stubborn = new DelegatingCheckpointStore(checkpointStore) {
            @Override public boolean delete(IngestionCheckpoint expected) { throw new IllegalStateException("store down"); }
        };
        source.put("a.png", new byte[]{1, 1, 1}, "A");
        service(stubborn).ingest(COLLECTION, source);
        source.put("a.png", new byte[]{2, 2, 2}, "B");
        service(stubborn).ingest(COLLECTION, source);
        assertArrayEquals(new float[]{2, 2, 2}, storedVector("a.png"));

        source.put("a.png", new byte[]{1, 1, 1}, "A"); // content reverts; checkpoint for A still says COMPLETED
        var report = service(stubborn).ingest(COLLECTION, source);

        assertEquals(1, report.indexed(), "the index holds B, so A must be re-embedded");
        assertEquals(0, report.unchanged());
        assertArrayEquals(new float[]{1, 1, 1}, storedVector("a.png"));
    }

    // ---- deletions -----------------------------------------------------------------------------

    @Test void objectsMissingFromACompleteListingAreRemovedFromEveryIndex() throws Exception {
        seed(3);
        service().ingest(COLLECTION, source);
        String gone = IngestionService.assetId(COLLECTION, "fake", "img-3.png");
        lexical.upsert(collection, new LexicalDocument("lex-3", assetOf("img-3.png"), "sunset over harbor", Map.of()));
        assertEquals(1, lexical.count(COLLECTION));
        source.remove("img-3.png");

        var report = service().ingest(COLLECTION, source);

        assertEquals(1, report.removed());
        assertEquals(2, vectors.count(COLLECTION));
        assertEquals(0, lexical.count(COLLECTION), "lexical documents of the asset must go too");
        assertTrue(vectors.search(collection, query(), 10).stream()
                .noneMatch(m -> m.record().asset().id().equals(gone)));
        assertTrue(checkpointStore.listByCollection(COLLECTION).stream()
                .noneMatch(c -> c.sourceKey().equals("img-3.png")), "its checkpoints are retired");
    }

    @Test void tombstoneReconciliationDeletesManifestOnlyAfterIndexesAndRetriesSafely() throws Exception {
        seed(2);
        var manifestStore = new InMemorySegmentManifestStore();
        var executor = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var flaky = new FlakyVectorStore(vectors);
        var configured = new IngestionService("test", catalog, executor, flaky, lexical,
                checkpointStore, new TickingClock(), MediaProcessingService.defaults(), manifestStore);
        configured.ingest(COLLECTION, source);

        String assetId = IngestionService.assetId(COLLECTION, "fake", "img-2.png");
        var manifest = new SegmentManifest(COLLECTION, assetId, "fake", "img-2.png", 0,
                null, Set.of(), Set.of(), null, Set.of(), Set.of(), Set.of(), Set.of(), Instant.now());
        assertTrue(manifestStore.create(manifest));
        source.remove("img-2.png");

        var failed = configured.ingest(COLLECTION, source);
        assertEquals(1, failed.failed());
        assertTrue(manifestStore.find(COLLECTION, assetId).isPresent(),
                "manifest visibility must remain while vector deletion has failed");
        assertTrue(checkpointStore.listByCollection(COLLECTION).stream()
                .anyMatch(c -> c.sourceKey().equals("img-2.png")));

        flaky.failDeletes = false;
        var retried = configured.ingest(COLLECTION, source);
        assertEquals(1, retried.removed());
        assertTrue(manifestStore.find(COLLECTION, assetId).isEmpty());
        assertTrue(checkpointStore.listByCollection(COLLECTION).stream()
                .noneMatch(c -> c.sourceKey().equals("img-2.png")));
    }

    @Test void tombstoneRetriesAfterLexicalDeletionFailure() throws Exception {
        seed(1);
        var manifests = new InMemorySegmentManifestStore();
        var flakyLexical = new FlakyLexicalIndex(lexical);
        var configured = tombstoneService(flakyLexical, checkpointStore, manifests);
        configured.ingest(COLLECTION, source);
        String assetId = IngestionService.assetId(COLLECTION, "fake", "img-1.png");
        lexical.upsert(collection, new LexicalDocument("lex-1", assetOf("img-1.png"), "sunset over harbor", Map.of()));
        assertTrue(manifests.create(manifest(assetId)));
        source.remove("img-1.png");

        var failed = configured.ingest(COLLECTION, source);
        assertEquals(1, failed.failed());
        assertEquals(0, vectors.count(COLLECTION), "vector cleanup precedes lexical cleanup");
        assertEquals(1, lexical.count(COLLECTION));
        assertTrue(manifests.find(COLLECTION, assetId).isPresent());
        assertTrue(hasCheckpoint("img-1.png"));

        flakyLexical.failDeletes = false;
        var retried = configured.ingest(COLLECTION, source);
        assertEquals(1, retried.removed());
        assertEquals(0, lexical.count(COLLECTION));
        assertTrue(manifests.find(COLLECTION, assetId).isEmpty());
        assertFalse(hasCheckpoint("img-1.png"));
    }

    @Test void tombstoneRetriesAfterManifestDeletionFailure() throws Exception {
        seed(1);
        var delegate = new InMemorySegmentManifestStore();
        var manifests = new FlakySegmentManifestStore(delegate);
        var configured = tombstoneService(lexical, checkpointStore, manifests);
        configured.ingest(COLLECTION, source);
        String assetId = IngestionService.assetId(COLLECTION, "fake", "img-1.png");
        lexical.upsert(collection, new LexicalDocument("lex-1", assetOf("img-1.png"), "sunset over harbor", Map.of()));
        assertTrue(delegate.create(manifest(assetId)));
        source.remove("img-1.png");

        var failed = configured.ingest(COLLECTION, source);
        assertEquals(1, failed.failed());
        assertEquals(0, vectors.count(COLLECTION));
        assertEquals(0, lexical.count(COLLECTION));
        assertTrue(delegate.find(COLLECTION, assetId).isPresent());
        assertTrue(hasCheckpoint("img-1.png"));

        manifests.failDeletes = false;
        var retried = configured.ingest(COLLECTION, source);
        assertEquals(1, retried.removed());
        assertTrue(delegate.find(COLLECTION, assetId).isEmpty());
        assertFalse(hasCheckpoint("img-1.png"));
    }

    @Test void tombstoneRetriesAfterCheckpointDeletionFailure() throws Exception {
        seed(1);
        var manifests = new InMemorySegmentManifestStore();
        var flakyCheckpoints = new FlakyCheckpointStore(checkpointStore);
        var configured = tombstoneService(lexical, flakyCheckpoints, manifests);
        configured.ingest(COLLECTION, source);
        String assetId = IngestionService.assetId(COLLECTION, "fake", "img-1.png");
        lexical.upsert(collection, new LexicalDocument("lex-1", assetOf("img-1.png"), "sunset over harbor", Map.of()));
        assertTrue(manifests.create(manifest(assetId)));
        source.remove("img-1.png");

        var failed = configured.ingest(COLLECTION, source);
        assertEquals(1, failed.failed());
        assertEquals(0, vectors.count(COLLECTION));
        assertEquals(0, lexical.count(COLLECTION));
        assertTrue(manifests.find(COLLECTION, assetId).isEmpty());
        assertTrue(hasCheckpoint("img-1.png"), "checkpoint remains the retry handle after index cleanup");

        flakyCheckpoints.failDeletes = false;
        var retried = configured.ingest(COLLECTION, source);
        assertEquals(1, retried.removed());
        assertFalse(hasCheckpoint("img-1.png"));
    }

    private IngestionService tombstoneService(ai.andalus.pinisi.spi.LexicalIndex lexicalStore,
                                               IngestionCheckpointStore store,
                                               ai.andalus.pinisi.spi.SegmentManifestStore manifests) {
        var executor = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        return new IngestionService("test", catalog, executor, vectors, lexicalStore, store,
                new TickingClock(), MediaProcessingService.defaults(), manifests);
    }

    private boolean hasCheckpoint(String sourceKey) {
        return checkpointStore.listByCollection(COLLECTION).stream().anyMatch(c -> c.sourceKey().equals(sourceKey));
    }

    private SegmentManifest manifest(String assetId) {
        return new SegmentManifest(COLLECTION, assetId, "fake", "img-1.png", 0,
                null, Set.of(), Set.of(), null, Set.of(), Set.of(), Set.of(), Set.of(), Instant.now());
    }

    @Test void tombstoneRemovesAssetWhoseOnlyCheckpointIsSegmentProcessing() throws Exception {
        String videoCollectionId = "videos";
        var videoCatalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var videoCollection = videoCatalog.create(new CollectionDefinition(videoCollectionId, "Videos", "", SPACE,
                Set.of(MediaType.VIDEO), Map.of()));
        var manifestStore = new InMemorySegmentManifestStore();
        var executor = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var configured = new IngestionService("test", videoCatalog, executor, vectors, lexical,
                checkpointStore, new TickingClock(), MediaProcessingService.defaults(), manifestStore);

        String sourceKey = "video.mp4";
        String assetId = IngestionService.assetId(videoCollectionId, "fake", sourceKey);
        SourceVersion version = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v1");
        Instant indexedAt = Instant.parse("2026-06-01T00:00:00Z");
        String segmentCheckpointId = SegmentIngestionService.segmentCheckpointId(
                videoCollectionId, "fake", sourceKey, version);
        var segmentCheckpoint = new IngestionCheckpoint(segmentCheckpointId, "fake", videoCollectionId,
                sourceKey, version, "segment-indexed", null, IngestionCheckpointStatus.COMPLETED,
                0, indexedAt, null);
        assertTrue(checkpointStore.create(segmentCheckpoint));

        Asset asset = new Asset(assetId, videoCollectionId, "fake", sourceKey, MediaType.VIDEO,
                URI.create("memory:///video.mp4"), Map.of());
        MediaSegment transcript = new MediaSegment("transcript-0", assetId, MediaType.TEXT,
                new TimeRangePosition(0, 1_000), Map.of());
        vectors.upsert(videoCollection, new VectorRecord("video-segment-1", asset, transcript,
                new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 2, 3}), Map.of()));
        lexical.upsert(videoCollection, new LexicalDocument("video-lexical-1", asset,
                "spoken words from video", Map.of()));
        var manifest = new SegmentManifest(videoCollectionId, assetId, "fake", sourceKey, 0,
                version, Set.of("video-segment-1"), Set.of("video-lexical-1"),
                null, Set.of(), Set.of(), Set.of(), Set.of(), indexedAt);
        assertTrue(manifestStore.create(manifest));
        assertEquals(1, vectors.count(videoCollectionId));
        assertEquals(1, lexical.count(videoCollectionId));

        var report = configured.ingest(videoCollectionId, source);

        assertEquals(1, report.removed());
        assertEquals(0, vectors.count(videoCollectionId), "segment vectors must be deleted by parent asset");
        assertEquals(0, lexical.count(videoCollectionId), "segment lexical documents must be deleted too");
        assertTrue(manifestStore.find(videoCollectionId, assetId).isEmpty(),
                "the segment manifest must be retired after index deletion");
        assertTrue(checkpointStore.listByCollection(videoCollectionId).stream()
                .noneMatch(checkpoint -> checkpoint.sourceKey().equals(sourceKey)),
                "the segment-only checkpoint must be retired last");
    }

    @Test void anObjectThatReturnsWithTheSameVersionAfterDeletionIsIndexedAgain() throws Exception {
        seed(2);
        service().ingest(COLLECTION, source);
        source.remove("img-2.png");
        service().ingest(COLLECTION, source);
        assertEquals(1, vectors.count(COLLECTION));

        source.put("img-2.png", new byte[]{2, 2, 3}, "v1"); // same version token as before the deletion
        var report = service().ingest(COLLECTION, source);

        assertEquals(1, report.indexed(), "a retired checkpoint must not make the object look done");
        assertEquals(2, vectors.count(COLLECTION));
    }

    @Test void aCancelledRunNeverDeletes() throws Exception {
        seed(4);
        service().ingest(COLLECTION, source);
        source.remove("img-4.png");
        AtomicInteger seen = new AtomicInteger();

        var report = service().ingest(COLLECTION, source, IngestionService.Options.defaults()
                .withProgress(p -> seen.incrementAndGet())
                .withCancellation(() -> seen.get() >= 1));

        assertTrue(report.cancelled());
        assertFalse(report.complete());
        assertEquals(0, report.removed());
        assertEquals(4, vectors.count(COLLECTION), "a partial view of the source must not delete anything");
        assertEquals(1, report.discovered(), "the in-flight object completes, the rest is not started");
    }

    @Test void aFailedListingNeverDeletes() throws Exception {
        seed(4);
        service().ingest(COLLECTION, source);
        source.remove("img-4.png");
        source.failListingAtPage = 2;

        assertThrows(IOException.class, () -> service().ingest(COLLECTION, source,
                IngestionService.Options.defaults().withPageSize(2)));

        assertEquals(4, vectors.count(COLLECTION));
        assertEquals(4, checkpointStore.listByCollection(COLLECTION).size());
    }

    @Test void aRepeatedPaginationCursorFailsClosedAndNeverReconciles() throws Exception {
        seed(3);
        service().ingest(COLLECTION, source);
        source.remove("img-3.png");

        MediaSource looping = new MediaSource() {
            @Override public String id() { return source.id(); }
            @Override public SourcePage list(SourcePageRequest request) throws IOException {
                SourcePage page = source.list(request);
                return request.cursor() != null ? new SourcePage(page.items(), request.cursor()) : page;
            }
            @Override public InputStream open(String sourceKey) throws IOException {
                return source.open(sourceKey);
            }
        };

        assertThrows(IOException.class, () -> service().ingest(COLLECTION, looping,
                IngestionService.Options.defaults().withPageSize(1)));

        assertEquals(3, vectors.count(COLLECTION), "an incomplete listing must not remove unseen assets");
        assertEquals(3, checkpointStore.listByCollection(COLLECTION).size());
    }

    @Test void duplicateSourceKeysAcrossPagesFailClosedAndNeverReconcile() throws Exception {
        seed(3);
        service().ingest(COLLECTION, source);
        source.remove("img-3.png");
        SourceObject repeated = source.list(SourcePageRequest.first(1)).items().getFirst();

        MediaSource duplicate = new MediaSource() {
            @Override public String id() { return source.id(); }
            @Override public SourcePage list(SourcePageRequest request) {
                return request.cursor() == null
                        ? new SourcePage(List.of(repeated), "next")
                        : new SourcePage(List.of(repeated), null);
            }
            @Override public InputStream open(String sourceKey) throws IOException {
                return source.open(sourceKey);
            }
        };

        assertThrows(IOException.class, () -> service().ingest(COLLECTION, duplicate));

        assertEquals(3, vectors.count(COLLECTION), "duplicate keys invalidate the listing before reconciliation");
        assertEquals(3, checkpointStore.listByCollection(COLLECTION).size());
    }

    @Test void aFailedDeletionKeepsCheckpointsSoTheNextRunRetries() throws Exception {
        seed(2);
        service().ingest(COLLECTION, source);
        source.remove("img-2.png");
        var flaky = new FlakyVectorStore(vectors);
        var executor = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var flakyService = new IngestionService("test", catalog, executor, flaky, null, checkpointStore, new TickingClock());

        var failed = flakyService.ingest(COLLECTION, source);
        assertEquals(1, failed.failed());
        assertFalse(failed.succeeded());
        assertEquals(2, vectors.count(COLLECTION));

        flaky.failDeletes = false;
        var retried = flakyService.ingest(COLLECTION, source);
        assertEquals(1, retried.removed());
        assertEquals(1, vectors.count(COLLECTION));
    }

    // ---- failure isolation, recovery, limits ---------------------------------------------------

    @Test void oneBadObjectFailsAloneAndIsRetriedOnTheNextRun() throws Exception {
        seed(3);
        source.put("bad.png", new byte[]{99, 1, 1}, "v1");
        provider.failOnMarker = true;

        var first = service().ingest(COLLECTION, source);

        assertEquals(3, first.indexed());
        assertEquals(1, first.failed());
        assertEquals("bad.png", first.failures().getFirst().sourceKey());
        assertTrue(first.failures().getFirst().message().contains("provider unavailable"));
        assertFalse(first.succeeded());
        var failedCheckpoint = checkpointStore.listIncomplete().getFirst();
        assertEquals(IngestionCheckpointStatus.FAILED, failedCheckpoint.status());
        assertEquals(3, vectors.count(COLLECTION));

        provider.failOnMarker = false;
        var second = service().ingest(COLLECTION, source);

        assertEquals(1, second.indexed());
        assertEquals(3, second.unchanged());
        assertTrue(second.succeeded());
        assertEquals(4, vectors.count(COLLECTION));
        assertTrue(checkpointStore.listIncomplete().isEmpty());
    }

    @Test void anInterruptedRunIsResumedFromItsInProgressCheckpoint() throws Exception {
        source.put("a.png", new byte[]{1, 2, 3}, "v1");
        var version = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v1");
        // What a worker that died after claiming the object, but before indexing it, leaves behind.
        var crashed = new IngestionCheckpoint(IngestionService.checkpointId(COLLECTION, "fake", "a.png", version),
                "fake", COLLECTION, "a.png", version, "embed", null, IngestionCheckpointStatus.IN_PROGRESS,
                0, Instant.parse("2026-01-01T00:00:00Z"), null);
        assertTrue(checkpointStore.create(crashed));

        var report = service().ingest(COLLECTION, source);

        assertEquals(1, report.indexed());
        assertEquals(0, report.contended());
        var finished = checkpointStore.find(crashed.id()).orElseThrow();
        assertEquals(IngestionCheckpointStatus.COMPLETED, finished.status());
        assertEquals(2, finished.revision());
        assertEquals(1, vectors.count(COLLECTION));
    }

    @Test void aWorkerThatLosesTheClaimRaceDoesNotTouchTheObject() throws Exception {
        seed(2);
        var racing = new DelegatingCheckpointStore(checkpointStore) {
            @Override public boolean create(IngestionCheckpoint checkpoint) { return false; }
        };

        var report = service(racing).ingest(COLLECTION, source);

        assertEquals(2, report.contended());
        assertEquals(0, report.indexed());
        assertEquals(0, vectors.count(COLLECTION));
        assertEquals(0, source.totalOpens(), "an object another worker owns is never read");
    }

    @Test void objectsOverTheSizeLimitFailInsteadOfBeingTruncated() throws Exception {
        source.put("big.png", new byte[100], "v1");
        source.put("small.png", new byte[]{1, 2, 3}, "v1");

        var report = service().ingest(COLLECTION, source, IngestionService.Options.defaults().withMaxObjectBytes(10));

        assertEquals(1, report.indexed());
        assertEquals(1, report.failed());
        assertTrue(report.failures().getFirst().message().contains("limit"));
        assertEquals(0, source.opens("big.png"), "a known size over the limit is rejected before opening");
        assertEquals(1, vectors.count(COLLECTION));
    }

    @Test void aStreamLongerThanItsAdvertisedSizeIsStillBounded() throws Exception {
        source.put("liar.png", new byte[100], "v1");
        source.advertisedSize = 5L; // metadata claims 5 bytes, the stream has 100

        var report = service().ingest(COLLECTION, source, IngestionService.Options.defaults().withMaxObjectBytes(10));

        assertEquals(1, report.failed());
        assertEquals(0, vectors.count(COLLECTION));
    }

    @Test void objectsOfModalitiesTheCollectionDoesNotIndexAreSkippedWithoutCheckpoints() throws Exception {
        seed(1);
        source.put("song.mp3", new byte[]{1, 2, 3}, "v1", MediaType.AUDIO);

        var report = service().ingest(COLLECTION, source);

        assertEquals(1, report.indexed());
        assertEquals(1, report.skippedUnsupported());
        assertEquals(1, checkpointStore.listByCollection(COLLECTION).size());
    }

    @Test void withoutAProviderVersionTheContentFingerprintDecidesWhetherAnObjectChanged() throws Exception {
        source.put("a.png", new byte[]{1, 2, 3}, null);
        service().ingest(COLLECTION, source);

        var unchanged = service().ingest(COLLECTION, source);
        assertEquals(1, unchanged.unchanged());

        source.put("a.png", new byte[]{4, 5, 6}, null);
        var changed = service().ingest(COLLECTION, source);
        assertEquals(1, changed.indexed());
        assertArrayEquals(new float[]{4, 5, 6}, storedVector("a.png"));
        assertEquals(1, checkpointStore.listByCollection(COLLECTION).size());
    }

    // ---- media processing ----------------------------------------------------------------------

    /** Replaces every payload with {7,7,7} and reports what it "saw"; rejects payloads starting with 99. */
    static final class FakeProcessor implements ai.andalus.pinisi.spi.MediaProcessor {
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean supportsImages = true;
        @Override public String id() { return "fake-processor"; }
        @Override public boolean supports(MediaType type) { return supportsImages && type == MediaType.IMAGE; }
        @Override public ProcessedMedia process(MediaType type, String contentType, byte[] data) {
            calls.incrementAndGet();
            if (data[0] == 99) throw new MediaProcessingException(MediaProcessingException.Reason.CORRUPT, "not a real image");
            return new ProcessedMedia(new BinaryContent(MediaType.IMAGE, "image/png", new byte[]{7, 7, 7}),
                    Map.of("image.width", "123", "image.sawContentType", String.valueOf(contentType)));
        }
    }

    private IngestionService serviceWith(ai.andalus.pinisi.spi.MediaProcessor processor) {
        var executor = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        return new IngestionService("test", catalog, executor, vectors, lexical, processor, checkpointStore, new TickingClock());
    }

    @Test void theProviderSeesTheProcessedContentAndTheAssetCarriesTheExtractedFacts() throws Exception {
        seed(1);
        var processor = new FakeProcessor();

        var report = serviceWith(processor).ingest(COLLECTION, source);

        assertEquals(1, report.indexed());
        assertArrayEquals(new float[]{7, 7, 7}, storedVector("img-1.png"), "the vector comes from the normalized bytes, not the raw ones");
        var record = vectors.search(collection, query(), 10).getFirst().record();
        assertEquals("123", record.asset().metadata().get("image.width"));
        assertEquals("image/png", record.asset().metadata().get("image.sawContentType"), "processor got the source's content type as a hint");
        assertEquals("fake-processor", record.metadata().get("processor"), "provenance names the processor");
        assertEquals("image/png", record.asset().metadata().get("contentType"), "source metadata is kept");
    }

    @Test void aProcessorRejectionFailsThatObjectAloneWithItsReasonInTheReport() throws Exception {
        seed(2);
        source.put("broken.png", new byte[]{99, 1, 1}, "v1");

        var report = serviceWith(new FakeProcessor()).ingest(COLLECTION, source);

        assertEquals(2, report.indexed());
        assertEquals(1, report.failed());
        assertEquals("broken.png", report.failures().getFirst().sourceKey());
        assertEquals("CORRUPT: not a real image", report.failures().getFirst().message());
        assertEquals(IngestionCheckpointStatus.FAILED, checkpointStore.listIncomplete().getFirst().status());
    }

    @Test void aProcessorThatDoesNotSupportTheTypeIsNotUsed() throws Exception {
        seed(1);
        var processor = new FakeProcessor();
        processor.supportsImages = false;

        serviceWith(processor).ingest(COLLECTION, source);

        assertEquals(0, processor.calls.get());
        assertArrayEquals(new float[]{1, 2, 3}, storedVector("img-1.png"), "raw bytes reach the provider");
        assertNull(vectors.search(collection, query(), 10).getFirst().record().metadata().get("processor"));
    }

    // ---- collection lifecycle ------------------------------------------------------------------

    @Test void deletingAndRecreatingACollectionReindexesEverything(@org.junit.jupiter.api.io.TempDir java.nio.file.Path journalDir) throws Exception {
        seed(3);
        service().ingest(COLLECTION, source);
        var coordinator = new DefaultCollectionLifecycleCoordinator(catalog,
                List.of(vectors, lexical, new CheckpointCollectionData(checkpointStore)),
                new FileCollectionDeletionJournal(journalDir));

        assertTrue(coordinator.deleteCollection(COLLECTION));
        assertEquals(0, vectors.count(COLLECTION));
        assertTrue(checkpointStore.listByCollection(COLLECTION).isEmpty(), "checkpoints are collection-owned data");

        collection = catalog.create(new CollectionDefinition(COLLECTION, "Photos", "", SPACE, Set.of(MediaType.IMAGE), Map.of()));
        var report = service().ingest(COLLECTION, source);

        assertEquals(3, report.indexed(), "stale COMPLETED checkpoints must not make a new, empty collection look done");
        assertEquals(3, vectors.count(COLLECTION));
    }

    // ---- guards --------------------------------------------------------------------------------

    @Test void separateServiceInstancesCoordinateTheSameAssetThroughSharedLeaseStore() throws Exception {
        seed(1);
        provider.gate = new CountDownLatch(1);
        provider.entered = new CountDownLatch(1);
        var leases = new InMemoryAssetIngestionLeaseStore();
        var executor = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var firstWorker = new IngestionService("test", catalog, executor, vectors, lexical, checkpointStore,
                new TickingClock(), MediaProcessingService.defaults(), null, null, leases);
        var secondWorker = new IngestionService("test", catalog, executor, vectors, lexical, checkpointStore,
                new TickingClock(), MediaProcessingService.defaults(), null, null, leases);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<IngestionService.Report> first = pool.submit(() -> firstWorker.ingest(COLLECTION, source));
            assertTrue(provider.entered.await(5, TimeUnit.SECONDS), "first worker must hold the asset lease while embedding");

            IngestionService.Report contended = secondWorker.ingest(COLLECTION, source);

            assertEquals(1, contended.contended(), "the second instance must observe the active per-asset lease");
            assertEquals(0, contended.indexed());
            assertEquals(1, provider.embedCalls.get(), "a contending worker must not embed the same asset");
            provider.gate.countDown();
            assertEquals(1, first.get(5, TimeUnit.SECONDS).indexed());

            assertEquals(1, vectors.count(COLLECTION));
            assertEquals(1, provider.embedCalls.get());
            var record = vectors.search(collection, query(), 10).getFirst().record();
            assertEquals("1", record.metadata().get(AssetIngestionLeaseMetadata.FENCING_TOKEN));
            assertEquals(IngestionCheckpointStatus.COMPLETED,
                    checkpointStore.listByCollection(COLLECTION).getFirst().status());
        } finally {
            provider.gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test void ingestingTheSameSourceConcurrentlyIsRejected() throws Exception {
        seed(1);
        provider.gate = new CountDownLatch(1);
        provider.entered = new CountDownLatch(1);
        IngestionService shared = service();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<IngestionService.Report> running = pool.submit(() -> shared.ingest(COLLECTION, source));
            assertTrue(provider.entered.await(5, TimeUnit.SECONDS));

            assertThrows(IllegalStateException.class, () -> shared.ingest(COLLECTION, source));

            provider.gate.countDown();
            assertEquals(1, running.get(5, TimeUnit.SECONDS).indexed());
            assertEquals(0, shared.ingest(COLLECTION, source).indexed(), "the guard is released afterwards");
        } finally {
            provider.gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test void unknownCollectionIsRejectedBeforeAnySourceAccess() {
        seed(1);
        assertThrows(CollectionNotFoundException.class, () -> service().ingest("nope", source));
        assertEquals(0, source.pagesServed.get());
    }

    @Test void optionsRejectInvalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> IngestionService.Options.defaults().withPageSize(0));
        assertThrows(IllegalArgumentException.class, () -> IngestionService.Options.defaults().withMaxObjectBytes(0));
        assertThrows(IllegalArgumentException.class,
                () -> IngestionService.Options.defaults().withMaxObjectBytes(Integer.MAX_VALUE));
    }

    // ---- helpers -------------------------------------------------------------------------------

    private EmbeddingVector query() { return new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 1, 1}); }

    private float[] storedVector(String key) {
        return vectors.search(collection, query(), 100).stream()
                .filter(m -> m.record().asset().sourceKey().equals(key))
                .findFirst().orElseThrow().record().embedding().values();
    }

    private Asset assetOf(String key) {
        return new Asset(IngestionService.assetId(COLLECTION, "fake", key), COLLECTION, "fake", key,
                MediaType.IMAGE, URI.create("file:///" + key), Map.of());
    }

    /** Strictly increasing clock so checkpoint recency is deterministic. */
    static final class TickingClock extends Clock {
        private Instant now = Instant.parse("2026-06-01T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public synchronized Instant instant() { now = now.plusSeconds(1); return now; }
    }

    /** Paginated in-memory source with opaque cursors, version control and fault injection. */
    static final class FakeSource implements MediaSource {
        private final String id;
        private final TreeMap<String, Entry> objects = new TreeMap<>();
        private final Map<String, AtomicInteger> opens = new HashMap<>();
        final AtomicInteger pagesServed = new AtomicInteger();
        int failListingAtPage = -1;
        Long advertisedSize;

        private record Entry(byte[] data, SourceVersion version, MediaType type) { }

        FakeSource(String id) { this.id = id; }
        void put(String key, byte[] data, String version) { put(key, data, version, MediaType.IMAGE); }
        void put(String key, byte[] data, String version, MediaType type) {
            objects.put(key, new Entry(data, version == null ? null
                    : new SourceVersion(SourceVersionKind.PROVIDER_VERSION, version), type));
        }
        void remove(String key) { objects.remove(key); }
        int opens(String key) { return opens.getOrDefault(key, new AtomicInteger()).get(); }
        int totalOpens() { return opens.values().stream().mapToInt(AtomicInteger::get).sum(); }

        @Override public String id() { return id; }

        @Override public SourcePage list(SourcePageRequest request) throws IOException {
            int page = pagesServed.incrementAndGet();
            if (failListingAtPage == page) throw new IOException("listing unavailable");
            List<String> keys = new ArrayList<>(objects.keySet());
            int offset = request.cursor() == null ? 0 : Integer.parseInt(request.cursor());
            int end = Math.min(keys.size(), offset + request.pageSize());
            List<SourceObject> items = new ArrayList<>();
            for (String key : keys.subList(offset, end)) {
                Entry e = objects.get(key);
                items.add(new SourceObject(key, URI.create("memory:///" + key), e.type(),
                        advertisedSize != null ? advertisedSize : (long) e.data().length,
                        null, e.version(), Map.of("contentType", "image/png")));
            }
            return new SourcePage(items, end < keys.size() ? Integer.toString(end) : null);
        }

        @Override public InputStream open(String sourceKey) throws IOException {
            Entry e = objects.get(sourceKey);
            if (e == null) throw new java.io.FileNotFoundException(sourceKey);
            opens.computeIfAbsent(sourceKey, k -> new AtomicInteger()).incrementAndGet();
            return new ByteArrayInputStream(e.data());
        }
    }

    /** Deterministic embedding: the first three payload bytes become the vector. */
    static final class FakeProvider implements MultimodalEmbeddingProvider {
        final AtomicInteger embedCalls = new AtomicInteger();
        volatile boolean failOnMarker;
        volatile CountDownLatch gate;
        volatile CountDownLatch entered;

        @Override public String id() { return "test"; }

        @Override public EmbeddingCapabilities capabilities() {
            return new EmbeddingCapabilities("test", "model", "1", Set.of(MediaType.IMAGE, MediaType.TEXT),
                    Set.of(new EmbeddingPair(MediaType.TEXT, MediaType.IMAGE)), 4, true, false);
        }

        @Override public EmbeddingResponse embed(EmbeddingRequest request) {
            embedCalls.incrementAndGet();
            if (entered != null) entered.countDown();
            if (gate != null) {
                try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            List<EmbeddingResult> results = new ArrayList<>();
            for (EmbeddingInput input : request.inputs()) {
                byte[] data = ((BinaryContent) input.content()).data();
                if (failOnMarker && data[0] == 99) throw new IllegalStateException("provider unavailable");
                float[] values = new float[3];
                for (int i = 0; i < 3; i++) values[i] = i < data.length ? Math.max(1, data[i]) : 1;
                results.add(new EmbeddingResult(input.id(),
                        new EmbeddingVector(SPACE, input.content().mediaType(), values)));
            }
            return new EmbeddingResponse(results);
        }
    }

    static class DelegatingCheckpointStore implements IngestionCheckpointStore {
        private final IngestionCheckpointStore delegate;
        DelegatingCheckpointStore(IngestionCheckpointStore delegate) { this.delegate = delegate; }
        @Override public boolean create(IngestionCheckpoint c) { return delegate.create(c); }
        @Override public Optional<IngestionCheckpoint> find(String id) { return delegate.find(id); }
        @Override public List<IngestionCheckpoint> listIncomplete() { return delegate.listIncomplete(); }
        @Override public boolean replace(IngestionCheckpoint e, IngestionCheckpoint r) { return delegate.replace(e, r); }
        @Override public List<IngestionCheckpoint> listByCollection(String id) { return delegate.listByCollection(id); }
        @Override public boolean delete(IngestionCheckpoint expected) { return delegate.delete(expected); }
    }

    private static final class FlakyLexicalIndex implements ai.andalus.pinisi.spi.LexicalIndex {
        private final InMemoryBm25LexicalIndex delegate;
        volatile boolean failDeletes = true;
        FlakyLexicalIndex(InMemoryBm25LexicalIndex delegate) { this.delegate = delegate; }
        @Override public String storeId() { return delegate.storeId(); }
        @Override public long deleteCollection(String id) { return delegate.deleteCollection(id); }
        @Override public void upsert(CollectionDescriptor c, LexicalDocument d) { delegate.upsert(c, d); }
        @Override public void upsertAll(CollectionDescriptor c, Collection<LexicalDocument> d) { delegate.upsertAll(c, d); }
        @Override public boolean delete(String collectionId, String documentId) { return delegate.delete(collectionId, documentId); }
        @Override public long deleteAsset(String collectionId, String assetId) {
            if (failDeletes) throw new IllegalStateException("lexical index unavailable");
            return delegate.deleteAsset(collectionId, assetId);
        }
        @Override public List<LexicalMatch> search(CollectionDescriptor c, String q, Set<MediaType> modalities,
                                                    Map<String, String> filters, int offset, int limit) {
            return delegate.search(c, q, modalities, filters, offset, limit);
        }
        @Override public long count(String collectionId) { return delegate.count(collectionId); }
    }

    private static final class FlakySegmentManifestStore implements ai.andalus.pinisi.spi.SegmentManifestStore {
        private final InMemorySegmentManifestStore delegate;
        volatile boolean failDeletes = true;
        FlakySegmentManifestStore(InMemorySegmentManifestStore delegate) { this.delegate = delegate; }
        @Override public String storeId() { return delegate.storeId(); }
        @Override public long deleteCollection(String id) { return delegate.deleteCollection(id); }
        @Override public Optional<SegmentManifest> find(String collectionId, String assetId) {
            return delegate.find(collectionId, assetId);
        }
        @Override public boolean create(SegmentManifest value) { return delegate.create(value); }
        @Override public boolean replace(SegmentManifest expected, SegmentManifest next) { return delegate.replace(expected, next); }
        @Override public boolean deleteAsset(String collectionId, String assetId) {
            if (failDeletes) throw new IllegalStateException("manifest store unavailable");
            return delegate.deleteAsset(collectionId, assetId);
        }
    }

    private static final class FlakyCheckpointStore extends DelegatingCheckpointStore {
        volatile boolean failDeletes = true;
        FlakyCheckpointStore(IngestionCheckpointStore delegate) { super(delegate); }
        @Override public boolean delete(IngestionCheckpoint expected) {
            if (failDeletes) throw new IllegalStateException("checkpoint store unavailable");
            return super.delete(expected);
        }
    }

    /** Fails asset deletion until told otherwise; everything else is the real in-memory store. */
    private static final class FlakyVectorStore implements ai.andalus.pinisi.spi.VectorStore {
        private final InMemoryVectorStore delegate;
        volatile boolean failDeletes = true;
        FlakyVectorStore(InMemoryVectorStore delegate) { this.delegate = delegate; }
        @Override public String storeId() { return delegate.storeId(); }
        @Override public long deleteCollection(String id) { return delegate.deleteCollection(id); }
        @Override public void upsert(CollectionDescriptor c, VectorRecord r) { delegate.upsert(c, r); }
        @Override public void upsertAll(CollectionDescriptor c, Collection<VectorRecord> r) { delegate.upsertAll(c, r); }
        @Override public List<VectorMatch> search(CollectionDescriptor c, EmbeddingVector q, int limit) { return delegate.search(c, q, limit); }
        @Override public boolean delete(String collectionId, String vectorId) { return delegate.delete(collectionId, vectorId); }
        @Override public long count(String collectionId) { return delegate.count(collectionId); }
        @Override public long deleteAsset(String collectionId, String assetId) {
            if (failDeletes) throw new IllegalStateException("vector store unavailable");
            return delegate.deleteAsset(collectionId, assetId);
        }
    }
}
