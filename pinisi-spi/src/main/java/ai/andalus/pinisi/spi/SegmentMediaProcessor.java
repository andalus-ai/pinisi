package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.Asset;
import ai.andalus.pinisi.api.MediaType;
import java.io.IOException;
import java.io.InputStream;

/**
 * Streaming processor that emits zero or more searchable representations for one asset.
 *
 * <p>The input stream is caller-owned and remains valid only for the duration of
 * {@link #process}. Implementations must consume it incrementally, must not close it,
 * and must emit each segment synchronously to the supplied sink instead of retaining
 * the complete source or all segment payloads in memory.</p>
 *
 * <p>Segment positions must use the original asset coordinate system. A processor
 * must not emit a segment for a different asset. Implementations must be thread-safe.</p>
 */
public interface SegmentMediaProcessor {
    String id();

    boolean supports(MediaType sourceType);

    void process(Asset asset, InputStream input, SegmentSink sink) throws IOException;
}
