package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.EmbeddingContent;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.SourceObject;
import java.io.IOException;

/** Normalizes one bounded source payload into content accepted by an embedding provider. */
public interface MediaProcessor {
    MediaType mediaType();
    /** Implementations must not mutate or retain the supplied byte array. */
    EmbeddingContent process(SourceObject source, byte[] content) throws IOException;
}
