package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.RetrievalContext;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class AssetLifecycleGenerationTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC);
    private static final EmbeddingSpace SPACE = new EmbeddingSpace("space", "test", "model", "1", 3, "cosine");

    @Test
    void tombstoneAndReappearanceFencePreviouslyWrittenRecords() {
        var store = new InMemoryAssetLifecycleStore();
        Asset asset = new Asset("asset-1", "collection", "source", "key",
                MediaType.VIDEO, URI.create("file:///asset.mp4"), Map.of());

        long firstGeneration = AssetLifecycleCoordinator.activate(store, asset, CLOCK);
        assertEquals(0, firstGeneration);
        VectorRecord first = record(asset, firstGeneration);
        assertTrue(visibility(store).vectorVisible(first));
        VectorRecord legacy = new VectorRecord("legacy", asset,
                new EmbeddingVector(SPACE, MediaType.VIDEO, new float[]{0.8f, 0.2f, 0}),
                Map.of());
        assertTrue(visibility(store).vectorVisible(legacy), "generation-zero migration must retain legacy records");

        AssetLifecycleCoordinator.tombstone(store, asset.collectionId(), asset.id(),
                asset.sourceId(), asset.sourceKey(), CLOCK);
        assertFalse(visibility(store).vectorVisible(first));

        long reappearedGeneration = AssetLifecycleCoordinator.activate(store, asset, CLOCK);
        assertEquals(2, reappearedGeneration);
        assertFalse(visibility(store).vectorVisible(first));
        assertTrue(visibility(store).vectorVisible(record(asset, reappearedGeneration)));
    }

    @Test
    void lifecycleMetadataRoundTripsAndRejectsInvalidValues() {
        Map<String, String> metadata = AssetLifecycleMetadata.withGeneration(Map.of("source", "s"), 12);
        assertEquals(12, AssetLifecycleMetadata.generation(metadata).orElseThrow());
        assertEquals(-1, AssetLifecycleMetadata.generation(Map.of()).orElse(-1));
        assertThrows(IllegalArgumentException.class,
                () -> AssetLifecycleMetadata.generation(Map.of(AssetLifecycleMetadata.GENERATION_KEY, "bad")));
    }

    private static VectorRecord record(Asset asset, long generation) {
        EmbeddingVector vector = new EmbeddingVector(SPACE, MediaType.VIDEO, new float[]{1, 0, 0});
        return new VectorRecord("record-g" + generation, asset, vector,
                AssetLifecycleMetadata.withGeneration(Map.of(), generation));
    }

    private static SegmentManifestVisibility visibility(InMemoryAssetLifecycleStore store) {
        SearchQuery query = new SearchQuery("collection",
                List.of(new EmbeddingInput("q", new TextContent("video"))),
                Set.of(MediaType.VIDEO), Map.of(), 0, 10);
        var context = new RetrievalContext(null,
                new CollectionDescriptor(new CollectionDefinition("collection", "Collection", "", SPACE,
                        Set.of(MediaType.VIDEO), Map.of()), CLOCK.instant(), CLOCK.instant()),
                query, null, null, new InMemoryBm25LexicalIndex(), null, store);
        return new SegmentManifestVisibility(context);
    }
}
