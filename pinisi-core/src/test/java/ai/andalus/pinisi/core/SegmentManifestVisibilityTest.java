package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.EmbeddingExecutor;
import ai.andalus.pinisi.spi.RetrievalContext;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class SegmentManifestVisibilityTest {
    private static final EmbeddingSpace SPACE = new EmbeddingSpace("shared", "test", "model", "1", 3, "cosine");
    private static final CollectionDescriptor COLLECTION = new CollectionDescriptor(
            new CollectionDefinition("videos", "Videos", "", SPACE, Set.of(MediaType.VIDEO), Map.of()),
            Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));
    private static final SourceVersion V1 = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v1");
    private static final SourceVersion V2 = new SourceVersion(SourceVersionKind.PROVIDER_VERSION, "v2");

    @Test void denseSearchSkipsPendingGenerationAndContinuesPagingForActiveHits() {
        var vectors = new InMemoryVectorStore(); var manifests = new InMemorySegmentManifestStore();
        Asset asset = asset("asset-1", "video-1.mp4");
        MediaSegment active = segment(asset, "active", 0), pending = segment(asset, "pending", 1_000);
        vectors.upsert(COLLECTION, new VectorRecord("vector-active", asset, active, vector(new float[]{0.9f, 0.1f, 0}), Map.of()));
        vectors.upsert(COLLECTION, new VectorRecord("vector-pending", asset, pending, vector(new float[]{1, 0, 0}), Map.of()));
        manifests.create(manifest(asset, Set.of("vector-active"), Set.of(), Set.of("vector-pending"), Set.of()));
        var context = new RetrievalContext("test", COLLECTION, query(ResultGranularity.SEGMENT),
                executor(), vectors, null, manifests);
        var results = new DenseVectorRetrievalStrategy().retrieve(context);
        assertEquals(1, results.size());
        assertEquals("active", results.getFirst().segment().orElseThrow().id());
    }

    @Test void lexicalSearchSkipsPendingGenerationAndContinuesPagingForActiveHits() {
        var lexical = new InMemoryBm25LexicalIndex(); var manifests = new InMemorySegmentManifestStore();
        Asset asset = asset("asset-2", "video-2.mp4");
        MediaSegment active = segment(asset, "active", 0), pending = segment(asset, "pending", 1_000);
        lexical.upsert(COLLECTION, new LexicalDocument("doc-active", asset, active, "red fox", Map.of()));
        lexical.upsert(COLLECTION, new LexicalDocument("doc-pending", asset, pending, "red red red red fox fox fox", Map.of()));
        manifests.create(manifest(asset, Set.of(), Set.of("doc-active"), Set.of(), Set.of("doc-pending")));
        var context = new RetrievalContext(null, COLLECTION, query(ResultGranularity.SEGMENT),
                null, null, lexical, manifests);
        var results = new Bm25LexicalRetrievalStrategy().retrieve(context);
        assertEquals(1, results.size());
        assertEquals("active", results.getFirst().segment().orElseThrow().id());
    }

    @Test void assetLevelAndLegacyRecordsRemainVisible() {
        var vectors = new InMemoryVectorStore();
        Asset legacy = asset("legacy", "legacy.mp4");
        vectors.upsert(COLLECTION, new VectorRecord("legacy-vector", legacy, segment(legacy, "old-segment", 0),
                vector(new float[]{1, 0, 0}), Map.of()));
        Asset assetLevel = asset("asset-level", "asset.mp4");
        vectors.upsert(COLLECTION, new VectorRecord("asset-vector", assetLevel, new EmbeddingVector(SPACE, MediaType.VIDEO, new float[]{0.9f, 0.1f, 0}), Map.of()));
        var context = new RetrievalContext("test", COLLECTION, query(ResultGranularity.SEGMENT, 2),
                executor(), vectors, null, new InMemorySegmentManifestStore());
        var results = new DenseVectorRetrievalStrategy().retrieve(context);
        assertEquals(Set.of("legacy", "asset-level"),
                results.stream().map(r -> r.asset().id()).collect(java.util.stream.Collectors.toSet()));
    }

    @Test void leaseFenceHidesLegacyAndStaleAssetRecordsAfterFirstClaim() {
        var vectors = new InMemoryVectorStore();
        var leases = new InMemoryAssetIngestionLeaseStore();
        Asset asset = asset("lease-asset", "leased.mp4");
        var acquired = leases.acquire(COLLECTION.id(), asset.id(), "worker-1",
                Instant.parse("2026-01-01T00:00:00Z"), java.time.Duration.ofMinutes(1)).orElseThrow();
        leases.release(acquired, Instant.parse("2026-01-01T00:00:01Z"));
        vectors.upsert(COLLECTION, new VectorRecord("legacy", asset,
                new EmbeddingVector(SPACE, MediaType.VIDEO, new float[]{1, 0, 0}), Map.of()));
        vectors.upsert(COLLECTION, new VectorRecord("stale", asset,
                new EmbeddingVector(SPACE, MediaType.VIDEO, new float[]{0.99f, 0.01f, 0}),
                Map.of(AssetIngestionLeaseMetadata.FENCING_TOKEN, Long.toString(acquired.fencingToken() - 1))));
        vectors.upsert(COLLECTION, new VectorRecord("current", asset,
                new EmbeddingVector(SPACE, MediaType.VIDEO, new float[]{0.9f, 0.1f, 0}),
                Map.of(AssetIngestionLeaseMetadata.FENCING_TOKEN, Long.toString(acquired.fencingToken()))));
        var context = new RetrievalContext("test", COLLECTION, query(ResultGranularity.ASSET),
                executor(), vectors, null, null, null, leases);
        var results = new DenseVectorRetrievalStrategy().retrieve(context);
        assertEquals(1, results.size());
        assertEquals("lease-asset", results.getFirst().asset().id());
        assertEquals(0.9, results.getFirst().score(), 0.0001);
    }

    private static SearchQuery query(ResultGranularity granularity) { return query(granularity, 1); }
    private static SearchQuery query(ResultGranularity granularity, int limit) {
        return new SearchQuery("videos", List.of(new EmbeddingInput("q", new TextContent("red fox"))),
                Set.of(MediaType.VIDEO), Map.of(), 0, limit, granularity);
    }
    private static EmbeddingExecutor executor() {
        return new EmbeddingExecutor() {
            @Override public boolean supportsPair(String provider, MediaType query, MediaType target) {
                return provider.equals("test") && query == MediaType.TEXT && target == MediaType.VIDEO;
            }
            @Override public EmbeddingResponse embed(String provider, EmbeddingRequest request) {
                return new EmbeddingResponse(List.of(new EmbeddingResult("q", vector(new float[]{1, 0, 0}))));
            }
        };
    }
    private static EmbeddingVector vector(float[] values) { return new EmbeddingVector(SPACE, MediaType.TEXT, values); }
    private static Asset asset(String id, String key) {
        return new Asset(id, "videos", "source", key, MediaType.VIDEO, URI.create("file:///" + key), Map.of());
    }
    private static MediaSegment segment(Asset asset, String id, long start) {
        return new MediaSegment(id, asset.id(), MediaType.TEXT, new TimeRangePosition(start, start + 1_000), Map.of());
    }
    private static SegmentManifest manifest(Asset asset, Set<String> activeVectors, Set<String> activeLexical,
            Set<String> pendingVectors, Set<String> pendingLexical) {
        return new SegmentManifest(asset.collectionId(), asset.id(), asset.sourceId(), asset.sourceKey(), 0,
                V1, activeVectors, activeLexical, V2, pendingVectors, pendingLexical, Set.of(), Set.of(),
                Instant.parse("2026-01-01T00:00:00Z"));
    }
}
