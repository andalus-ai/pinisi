package ai.andalus.pinisi.connector.filesystem;

import ai.andalus.pinisi.spi.MediaSource;
import ai.andalus.pinisi.testkit.MediaSourceContract;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class LocalFileSystemImageSourceContractTest extends MediaSourceContract {
    @TempDir Path temp;
    private final byte[] first = new byte[]{10, 20, 30, 40};
    @Override protected MediaSource createMediaSource() throws IOException {
        Files.write(temp.resolve("first.png"), first);
        Files.write(temp.resolve("second.jpg"), new byte[]{50, 60, 70});
        return new LocalFileSystemImageSource("contract-source", temp);
    }
    @Override protected String existingObjectKey() { return "first.png"; }
    @Override protected String secondObjectKey() { return "second.jpg"; }
    @Override protected byte[] expectedContent() { return first.clone(); }
}
