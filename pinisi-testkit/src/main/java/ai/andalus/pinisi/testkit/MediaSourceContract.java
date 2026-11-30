package ai.andalus.pinisi.testkit;

import ai.andalus.pinisi.api.ByteRange;
import ai.andalus.pinisi.api.SourcePageRequest;
import ai.andalus.pinisi.spi.MediaSource;
import java.io.IOException;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Reusable contract for read-only media source providers. */
public abstract class MediaSourceContract {
    protected abstract MediaSource createMediaSource() throws IOException;
    protected abstract String existingObjectKey();
    protected abstract String secondObjectKey();
    protected abstract byte[] expectedContent();

    @Test protected void discoversObjectsAcrossPagesWithoutDuplicates() throws Exception {
        var source = createMediaSource();
        var first = source.list(SourcePageRequest.first(1));
        assertEquals(1, first.items().size());
        assertTrue(first.hasMore(), "fixture must contain at least two objects");
        var second = source.list(new SourcePageRequest(first.nextCursor(), 1));
        assertEquals(1, second.items().size());
        var keys = new HashSet<String>();
        first.items().forEach(item -> keys.add(item.sourceKey()));
        second.items().forEach(item -> keys.add(item.sourceKey()));
        assertEquals(2, keys.size());
        assertTrue(keys.contains(existingObjectKey()));
        assertTrue(keys.contains(secondObjectKey()));
    }

    @Test protected void statsAndStreamsAnObjectByStableKey() throws Exception {
        var source = createMediaSource();
        var object = source.stat(existingObjectKey()).orElseThrow();
        assertEquals(existingObjectKey(), object.sourceKey());
        assertNotNull(object.mediaType());
        assertTrue(source.stat("missing-object").isEmpty());
        try (var input = source.open(existingObjectKey())) {
            assertArrayEquals(expectedContent(), input.readAllBytes());
        }
    }

    @Test protected void rangeReadsReturnOnlyTheRequestedBytes() throws Exception {
        byte[] expected = expectedContent();
        if (expected.length < 2) return;
        try (var input = createMediaSource().openRange(existingObjectKey(), new ByteRange(1, 2))) {
            assertArrayEquals(new byte[]{expected[1], expected[2]}, input.readAllBytes());
        }
    }
}
