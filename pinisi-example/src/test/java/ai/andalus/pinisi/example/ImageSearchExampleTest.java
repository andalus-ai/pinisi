package ai.andalus.pinisi.example;

import ai.andalus.pinisi.api.SearchResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ImageSearchExampleTest {
    @TempDir Path images;

    private List<SearchResult> search(String query, ByteArrayOutputStream log) throws Exception {
        return ImageSearchExample.run(images, query, new PrintStream(log));
    }

    @Test void textQueryFindsTheImageOfThatColourFirst() throws Exception {
        ImageSearchExample.writeSolid(images.resolve("red.png"), 0xFF0000);
        ImageSearchExample.writeSolid(images.resolve("green.png"), 0x00FF00);
        ImageSearchExample.writeSolid(images.resolve("blue.png"), 0x0000FF);
        ImageSearchExample.writeSolid(images.resolve("orange.png"), 0xFF8000);

        for (String colour : List.of("red", "green", "blue")) {
            var hits = search(colour, new ByteArrayOutputStream());
            assertEquals(colour + ".png", hits.getFirst().asset().sourceKey(), "query: " + colour);
            assertEquals(1.0, hits.getFirst().score(), 1e-3);
        }
        // Orange (1, .5, 0) sits between red and green but nearer red.
        var orange = search("orange", new ByteArrayOutputStream());
        assertEquals("orange.png", orange.getFirst().asset().sourceKey());
        assertEquals(4, orange.size());
    }

    @Test void secondIngestionRunEmbedsNothingAndSaysSo() throws Exception {
        ImageSearchExample.writeSolid(images.resolve("red.png"), 0xFF0000);
        var log = new ByteArrayOutputStream();
        search("red", log);
        String output = log.toString();
        assertTrue(output.contains("first run : indexed=1 unchanged=0 failed=0"), output);
        assertTrue(output.contains("second run: indexed=0 unchanged=1"), output);
    }

    @Test void aCorruptImageIsReportedAndDoesNotStopTheRun() throws Exception {
        ImageSearchExample.writeSolid(images.resolve("red.png"), 0xFF0000);
        Files.writeString(images.resolve("broken.png"), "this is not a png");
        var log = new ByteArrayOutputStream();

        var hits = search("red", log);

        assertEquals(1, hits.size());
        assertTrue(log.toString().contains("failed: broken.png -> UNSUPPORTED_FORMAT"), log.toString());
    }

    @Test void textTheDemoProviderCannotRepresentIsRejectedNotEmbeddedAsNoise() throws Exception {
        ImageSearchExample.writeSolid(images.resolve("red.png"), 0xFF0000);
        var failure = assertThrows(IllegalArgumentException.class, () -> search("a dog on a beach", new ByteArrayOutputStream()));
        assertTrue(failure.getMessage().contains("only understands colour words"));
    }
}
