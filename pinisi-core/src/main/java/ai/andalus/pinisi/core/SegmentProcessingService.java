package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.Asset;
import ai.andalus.pinisi.api.ProcessedSegment;
import ai.andalus.pinisi.api.SourceObject;
import ai.andalus.pinisi.spi.MediaSource;
import ai.andalus.pinisi.spi.SegmentMediaProcessor;
import ai.andalus.pinisi.spi.SegmentSink;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Opens one source stream, dispatches its streaming processor, and validates each emitted segment.
 * Segment persistence is delegated to the supplied sink so processing stays independent from indexes.
 */
public final class SegmentProcessingService {
    private final SegmentMediaProcessorRegistry processors;

    public SegmentProcessingService(SegmentMediaProcessorRegistry processors) {
        this.processors = Objects.requireNonNull(processors, "processors");
    }

    /**
     * Processes one asset with bounded input and output counts.
     *
     * @return number of segments synchronously accepted by the sink
     */
    public long process(MediaSource source, SourceObject object, Asset asset,
                        long maxInputBytes, long maxSegments,
                        BooleanSupplier cancelled, SegmentSink sink) throws IOException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(object, "object");
        Objects.requireNonNull(asset, "asset");
        Objects.requireNonNull(cancelled, "cancelled");
        Objects.requireNonNull(sink, "sink");
        if (maxInputBytes < 1) throw new IllegalArgumentException("maxInputBytes must be positive");
        if (maxSegments < 1) throw new IllegalArgumentException("maxSegments must be positive");
        if (!asset.sourceId().equals(source.id()) || !asset.sourceKey().equals(object.sourceKey())
                || asset.mediaType() != object.mediaType()) {
            throw new IllegalArgumentException("Asset must identify the supplied source object and modality");
        }
        SegmentMediaProcessor processor = processors.find(object.mediaType())
                .orElseThrow(() -> new IllegalArgumentException("No segment processor for " + object.mediaType()));
        CountingBoundedInputStream input = new CountingBoundedInputStream(source.open(object.sourceKey()),
                maxInputBytes, cancelled);
        long[] emitted = {0};
        try (input) {
            processor.process(asset, input, processed -> {
                checkCancelled(cancelled);
                Objects.requireNonNull(processed, "processed segment");
                if (!asset.id().equals(processed.segment().assetId())) {
                    throw new IOException("Processor emitted a segment for a different asset");
                }
                if (++emitted[0] > maxSegments) {
                    throw new IOException("Processor exceeded the segment limit of " + maxSegments);
                }
                sink.accept(processed);
            });
            // Drain unread bytes to detect an oversized source even if a processor returned early.
            input.drain();
        }
        return emitted[0];
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Segment processing was cancelled");
        }
    }

    private static final class CountingBoundedInputStream extends FilterInputStream {
        private final long maximum;
        private final BooleanSupplier cancelled;
        private long count;
        private boolean eof;

        private CountingBoundedInputStream(InputStream input, long maximum, BooleanSupplier cancelled) {
            super(Objects.requireNonNull(input, "input"));
            this.maximum = maximum;
            this.cancelled = cancelled;
        }

        @Override public int read() throws IOException {
            checkCancelled(cancelled);
            if (eof) return -1;
            if (count == maximum) {
                int extra = super.read();
                if (extra < 0) { eof = true; return -1; }
                throw new IOException("Source exceeds the " + maximum + " byte processing limit");
            }
            int value = super.read();
            if (value < 0) eof = true;
            else count++;
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) return 0;
            checkCancelled(cancelled);
            if (eof) return -1;
            if (count == maximum) {
                int extra = super.read();
                if (extra < 0) { eof = true; return -1; }
                throw new IOException("Source exceeds the " + maximum + " byte processing limit");
            }
            int allowed = (int) Math.min(length, maximum - count);
            int read = super.read(bytes, offset, allowed);
            if (read < 0) eof = true;
            else count += read;
            return read;
        }

        private void drain() throws IOException {
            byte[] buffer = new byte[8192];
            while (read(buffer) != -1) { /* enforce source bound and cancellation */ }
        }

        @Override public long skip(long amount) throws IOException {
            if (amount <= 0) return 0;
            byte[] buffer = new byte[(int) Math.min(amount, 8192)];
            long skipped = 0;
            while (skipped < amount) {
                int read = read(buffer, 0, (int) Math.min(buffer.length, amount - skipped));
                if (read < 0) break;
                skipped += read;
            }
            return skipped;
        }

        @Override public void close() throws IOException {
            super.close();
        }
    }
}
