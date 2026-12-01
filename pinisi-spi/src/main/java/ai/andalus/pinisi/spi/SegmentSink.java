package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.ProcessedSegment;
import java.io.IOException;

/** Receives one processed segment at a time; implementations should persist or consume it immediately. */
@FunctionalInterface
public interface SegmentSink {
    void accept(ProcessedSegment segment) throws IOException;
}
