package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.EmbeddingRequest;
import ai.andalus.pinisi.api.EmbeddingResponse;
import ai.andalus.pinisi.api.MediaType;

/** Validated embedding execution boundary consumed by retrieval strategies. */
public interface EmbeddingExecutor {
    boolean supportsPair(String providerId, MediaType queryModality, MediaType documentModality);

    EmbeddingResponse embed(String providerId, EmbeddingRequest request);
}
