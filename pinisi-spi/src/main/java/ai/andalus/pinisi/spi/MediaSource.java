package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.Asset;
import ai.andalus.pinisi.api.ByteRange;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.SourceObject;
import ai.andalus.pinisi.api.SourcePage;
import ai.andalus.pinisi.api.SourcePageRequest;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Read-only source connector. Implementations should override paginated and key-based
 * methods to avoid materializing a complete source listing for each operation.
 *
 * <p>Pagination cursors are provider-owned and opaque. Unless an implementation
 * explicitly guarantees snapshot semantics, a multi-page traversal is a best-effort
 * view of a changing source, not a consistent snapshot. Providers should document
 * their ordering and mutation behavior. Consumers should periodically restart full
 * reconciliation rather than interpreting the end of one traversal as proof that
 * objects added behind the cursor never existed.</p>
 *
 * <p>Legacy discovery and asset-open methods remain as compatibility adapters. A
 * provider must implement either the legacy pair or the new list/key-open methods;
 * the defaults deliberately adapt in both directions.</p>
 */
public interface MediaSource {
    String id();

    /** Compatibility adapter; new providers should implement {@link #list(SourcePageRequest)}. */
    @Deprecated
    default List<Asset> discover() throws IOException {
        List<Asset> assets = new ArrayList<>();
        String cursor = null;
        do {
            SourcePage page = list(new SourcePageRequest(cursor, 500));
            for (SourceObject object : page.items()) {
                assets.add(new Asset(id() + ":" + object.sourceKey(), "default", id(),
                        object.sourceKey(), object.mediaType(), object.uri(), object.metadata()));
            }
            cursor = page.nextCursor();
        } while (cursor != null);
        return List.copyOf(assets);
    }

    /** Compatibility adapter; new providers should implement {@link #open(String)}. */
    @Deprecated
    default InputStream open(Asset asset) throws IOException {
        return open(asset.sourceKey());
    }

    /** Returns one bounded page; snapshot consistency is provider-specific and not implied. */
    default SourcePage list(SourcePageRequest request) throws IOException {
        List<Asset> assets = discover();
        int offset = decodeCursor(request.cursor());
        if (offset > assets.size()) {
            throw new IllegalArgumentException("cursor is beyond the end of the source listing");
        }
        int end = Math.min(assets.size(), offset + request.pageSize());
        List<SourceObject> page = assets.subList(offset, end).stream()
                .map(asset -> new SourceObject(asset.sourceKey(), asset.uri(), asset.mediaType(),
                        parseSize(asset.metadata()), null, null, asset.metadata()))
                .toList();
        return new SourcePage(page, end < assets.size() ? Integer.toString(end) : null);
    }

    default Optional<SourceObject> stat(String sourceKey) throws IOException {
        return discover().stream()
                .filter(asset -> asset.sourceKey().equals(sourceKey))
                .findFirst()
                .map(asset -> new SourceObject(asset.sourceKey(), asset.uri(), asset.mediaType(),
                        parseSize(asset.metadata()), null, null, asset.metadata()));
    }

    /** Opens a caller-owned stream for the exact source key. */
    default InputStream open(String sourceKey) throws IOException {
        Asset asset = discover().stream()
                .filter(candidate -> candidate.sourceKey().equals(sourceKey))
                .findFirst()
                .orElseThrow(() -> new java.io.FileNotFoundException(sourceKey));
        return open(asset);
    }

    /**
     * Opens a bounded range. The compatibility implementation skips within a stream;
     * providers should override it with native range or seek support when available.
     */
    default InputStream openRange(String sourceKey, ByteRange range) throws IOException {
        InputStream input = open(sourceKey);
        try {
            input.skipNBytes(range.offset());
            return new BoundedInputStream(input, range.length());
        } catch (IOException | RuntimeException failure) {
            input.close();
            throw failure;
        }
    }

    private static int decodeCursor(String cursor) {
        if (cursor == null) return 0;
        try {
            int offset = Integer.parseInt(cursor);
            if (offset < 0) throw new NumberFormatException();
            return offset;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("invalid compatibility pagination cursor", invalid);
        }
    }

    private static Long parseSize(java.util.Map<String, String> metadata) {
        try {
            String value = metadata.get("sizeBytes");
            return value == null ? null : Long.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    final class BoundedInputStream extends FilterInputStream {
        private long remaining;
        private BoundedInputStream(InputStream input, long length) {
            super(input);
            remaining = length;
        }
        @Override public int read() throws IOException {
            if (remaining == 0) return -1;
            int value = super.read();
            if (value >= 0) remaining--;
            return value;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0) return -1;
            int count = super.read(bytes, offset, (int) Math.min(length, remaining));
            if (count > 0) remaining -= count;
            return count;
        }
        @Override public long skip(long count) throws IOException {
            long skipped = super.skip(Math.min(count, remaining));
            remaining -= skipped;
            return skipped;
        }
    }
}
