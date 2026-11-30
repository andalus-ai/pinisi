package ai.andalus.pinisi.example;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.connector.filesystem.LocalFileSystemImageSource;
import ai.andalus.pinisi.core.*;
import ai.andalus.pinisi.processor.image.ImageProcessor;
import ai.andalus.pinisi.processor.image.ImageProcessorConfig;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * End-to-end local image search: filesystem source, image processor, ingestion with checkpoints,
 * in-memory vector store, dense retrieval.
 *
 * <pre>
 *   java ... ai.andalus.pinisi.example.ImageSearchExample                 # generates sample images
 *   java ... ai.andalus.pinisi.example.ImageSearchExample DIR "green"     # your own folder, colour query
 * </pre>
 *
 * Everything is in memory, so the index is rebuilt on every start. See the module README for what a
 * persistent deployment still needs.
 */
public final class ImageSearchExample {
    private ImageSearchExample() { }

    public static void main(String[] args) throws IOException {
        Path directory = args.length > 0 ? Path.of(args[0]) : sampleImages();
        String query = args.length > 1 ? args[1] : "red";
        run(directory, query, System.out);
    }

    /** Ingests {@code directory} (twice, to show idempotence) and searches it; returns the ranked hits. */
    public static List<SearchResult> run(Path directory, String query, PrintStream out) throws IOException {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        catalog.create(new CollectionDefinition("photos", "Photos", "Local image demo",
                DemoColorEmbeddingProvider.SPACE, Set.of(MediaType.IMAGE), Map.of()));

        var provider = new DemoColorEmbeddingProvider();
        var embeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var vectors = new InMemoryVectorStore();
        // Untrusted files go through the image processor first: bounded decode, EXIF orientation, sRGB, <= 256 px.
        var processor = new ImageProcessor(ImageProcessorConfig.defaults().withMaxLongSide(256));
        var ingestion = new IngestionService(DemoColorEmbeddingProvider.PROVIDER_ID, catalog, embeddings, vectors, null,
                processor, new InMemoryIngestionCheckpointStore(), java.time.Clock.systemUTC());
        var source = new LocalFileSystemImageSource("local-photos", directory);

        var first = ingestion.ingest("photos", source);
        out.printf("first run : indexed=%d unchanged=%d failed=%d%n", first.indexed(), first.unchanged(), first.failed());
        first.failures().forEach(f -> out.println("  failed: " + f.sourceKey() + " -> " + f.message()));
        var second = ingestion.ingest("photos", source);
        out.printf("second run: indexed=%d unchanged=%d (nothing is embedded twice)%n", second.indexed(), second.unchanged());

        var search = new VectorSearchService(DemoColorEmbeddingProvider.PROVIDER_ID, catalog, embeddings, vectors);
        List<SearchResult> hits = search.search(new SearchQuery("photos",
                List.of(new EmbeddingInput("query", new TextContent(query))),
                Set.of(MediaType.IMAGE), Map.of(), 0, 5));
        out.println("results for \"" + query + "\":");
        for (SearchResult hit : hits) out.printf("  %.3f  %s%n", hit.score(), hit.asset().sourceKey());
        return hits;
    }

    private static Path sampleImages() throws IOException {
        Path directory = Files.createTempDirectory("pinisi-example-");
        writeSolid(directory.resolve("red.png"), 0xFF0000);
        writeSolid(directory.resolve("green.png"), 0x00FF00);
        writeSolid(directory.resolve("blue.png"), 0x0000FF);
        writeSolid(directory.resolve("orange.png"), 0xFF8000);
        System.out.println("generated sample images in " + directory);
        return directory;
    }

    static void writeSolid(Path file, int rgb) throws IOException {
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) image.setRGB(x, y, rgb);
        ImageIO.write(image, "png", file.toFile());
    }
}
