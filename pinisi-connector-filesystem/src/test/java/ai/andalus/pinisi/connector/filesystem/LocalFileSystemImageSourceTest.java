package ai.andalus.pinisi.connector.filesystem;
import ai.andalus.pinisi.api.MediaType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;
class LocalFileSystemImageSourceTest {
    @TempDir Path temp;
    @Test void discoversSupportedImagesAndOpensThem() throws Exception {
        Path nested = Files.createDirectories(temp.resolve("nested"));
        Files.write(nested.resolve("photo.JPG"), new byte[]{1,2,3});
        Files.writeString(temp.resolve("notes.txt"), "not an image");
        var source = new LocalFileSystemImageSource("photos", temp);
        var assets = source.discover();
        assertEquals(1, assets.size());
        assertEquals(MediaType.IMAGE, assets.getFirst().mediaType());
        assertEquals("nested/photo.JPG", assets.getFirst().sourceKey());
        try (var in = source.open(assets.getFirst())) { assertArrayEquals(new byte[]{1,2,3}, in.readAllBytes()); }
        assertEquals(assets.getFirst().id(), source.discover().getFirst().id());
    }
    @Test void paginationSurvivesFilesDisappearingBetweenPages() throws Exception {
        for (String name : new String[]{"a.png", "b.png", "c.png", "d.png"}) Files.write(temp.resolve(name), new byte[]{1});
        var source = new LocalFileSystemImageSource("photos", temp);
        var first = source.list(new ai.andalus.pinisi.api.SourcePageRequest(null, 2));
        assertEquals(java.util.List.of("a.png", "b.png"), first.items().stream().map(o -> o.sourceKey()).toList());

        Files.delete(temp.resolve("a.png")); // an already-listed file goes away between pages

        var second = source.list(new ai.andalus.pinisi.api.SourcePageRequest(first.nextCursor(), 2));
        assertEquals(java.util.List.of("c.png", "d.png"), second.items().stream().map(o -> o.sourceKey()).toList(),
                "no still-present file may be skipped, or reconciliation would delete it from the index");
        assertNull(second.nextCursor());
    }
    @Test void pagesAreOrderedByKeyAndCoverEveryObjectExactlyOnce() throws Exception {
        Files.createDirectories(temp.resolve("z"));
        for (String name : new String[]{"m.png", "a.png", "z/1.png", "z/0.png", "b-c.png"}) Files.write(temp.resolve(name), new byte[]{1});
        var source = new LocalFileSystemImageSource("photos", temp);
        var keys = new java.util.ArrayList<String>();
        String cursor = null;
        do {
            var page = source.list(new ai.andalus.pinisi.api.SourcePageRequest(cursor, 2));
            page.items().forEach(o -> keys.add(o.sourceKey()));
            cursor = page.nextCursor();
        } while (cursor != null);
        assertEquals(java.util.List.of("a.png", "b-c.png", "m.png", "z/0.png", "z/1.png"), keys);
    }
    @Test void largeDirectoryPagesRetainStableKeyOrderWithoutChangingPageContract() throws Exception {
        for (int i = 0; i < 257; i++) {
            Files.write(temp.resolve("image-" + String.format("%03d", i) + ".png"), new byte[]{1});
        }
        var source = new LocalFileSystemImageSource("photos", temp);
        var keys = new java.util.ArrayList<String>();
        String cursor = null;
        int pages = 0;
        do {
            var page = source.list(new ai.andalus.pinisi.api.SourcePageRequest(cursor, 17));
            assertTrue(page.items().size() <= 17, "a page never exceeds the requested bound");
            page.items().forEach(object -> keys.add(object.sourceKey()));
            cursor = page.nextCursor();
            pages++;
        } while (cursor != null);

        assertEquals(257, keys.size());
        assertEquals(257, keys.stream().distinct().count());
        assertEquals(keys.stream().sorted().toList(), keys);
        assertEquals(16, pages);
    }

    @Test void livePaginationDoesNotClaimToBeASnapshot() throws Exception {
        for (String name : new String[]{"a.png", "b.png", "c.png", "d.png"}) {
            Files.write(temp.resolve(name), new byte[]{1});
        }
        var source = new LocalFileSystemImageSource("photos", temp);
        var first = source.list(new ai.andalus.pinisi.api.SourcePageRequest(null, 2));
        assertEquals(java.util.List.of("a.png", "b.png"),
                first.items().stream().map(o -> o.sourceKey()).toList());

        // Insert on both sides of the consumed key. The connector uses a key cursor,
        // so an insertion behind it is intentionally discovered by the next full scan.
        Files.write(temp.resolve("aa.png"), new byte[]{1});
        Files.write(temp.resolve("bb.png"), new byte[]{1});
        var second = source.list(new ai.andalus.pinisi.api.SourcePageRequest(first.nextCursor(), 10));
        assertEquals(java.util.List.of("bb.png", "c.png", "d.png"),
                second.items().stream().map(o -> o.sourceKey()).toList());
        assertNull(second.nextCursor());

        var restarted = source.list(ai.andalus.pinisi.api.SourcePageRequest.first(10));
        assertEquals(java.util.List.of("a.png", "aa.png", "b.png", "bb.png", "c.png", "d.png"),
                restarted.items().stream().map(o -> o.sourceKey()).toList(),
                "a new traversal discovers additions made behind the prior cursor");
    }

    @Test void rejectsCursorsItDidNotIssue() throws Exception {
        Files.write(temp.resolve("a.png"), new byte[]{1});
        var source = new LocalFileSystemImageSource("photos", temp);
        assertThrows(IllegalArgumentException.class,
                () -> source.list(new ai.andalus.pinisi.api.SourcePageRequest("not-a-cursor", 10)));
    }
    @Test void rejectsAssetsFromAnotherSource() throws Exception {
        var source = new LocalFileSystemImageSource("photos", temp);
        var other = new ai.andalus.pinisi.api.Asset("x","default","other","a.png",MediaType.IMAGE,
                temp.resolve("a.png").toUri(),java.util.Map.of());
        assertThrows(IllegalArgumentException.class, () -> source.open(other));
    }
}