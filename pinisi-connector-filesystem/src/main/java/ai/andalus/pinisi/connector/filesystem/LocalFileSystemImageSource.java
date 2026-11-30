package ai.andalus.pinisi.connector.filesystem;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.MediaSource;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Read-only image source rooted at one local directory. Symbolic links are not followed. */
public final class LocalFileSystemImageSource implements MediaSource {
    private static final Set<String> EXTENSIONS = Set.of("jpg", "jpeg", "png", "gif", "webp", "bmp", "tif", "tiff");
    private final String sourceId;
    private final Path root;

    public LocalFileSystemImageSource(String sourceId, Path root) throws IOException {
        if (sourceId == null || sourceId.isBlank()) throw new IllegalArgumentException("sourceId is required");
        this.sourceId = sourceId;
        this.root = Objects.requireNonNull(root, "root").toRealPath();
        if (!Files.isDirectory(this.root)) throw new IllegalArgumentException("root must be a directory");
    }

    @Override public String id() { return sourceId; }

    @Override public List<Asset> discover() throws IOException {
        List<Asset> assets = new ArrayList<>();
        for (SourceObject object : discoverObjects()) assets.add(toAsset(object));
        return List.copyOf(assets);
    }

    /**
     * Lists objects ordered by source key. The cursor encodes the last key returned, so the next page is
     * "every key after it": files added or removed between pages can never cause a still-present file to be
     * skipped (an offset cursor would, and ingestion reconciliation would then delete it from the index).
     * Each call re-walks the directory tree; it holds no state between pages.
     */
    @Override public SourcePage list(SourcePageRequest request) throws IOException {
        List<SourceObject> objects = discoverObjects();
        int start = request.cursor() == null ? 0 : firstIndexAfter(objects, decodeCursor(request.cursor()));
        int end = (int) Math.min(objects.size(), (long) start + request.pageSize());
        return new SourcePage(objects.subList(start, end),
                end < objects.size() ? encodeCursor(objects.get(end - 1).sourceKey()) : null);
    }

    @Override public Optional<SourceObject> stat(String sourceKey) throws IOException {
        final Path safe;
        try {
            safe = resolveSafe(sourceKey);
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        }
        if (!Files.isRegularFile(safe, NOFOLLOW_LINKS) || !isImage(safe)) return Optional.empty();
        return Optional.of(toSourceObject(safe));
    }

    @Override public InputStream open(Asset asset) throws IOException {
        Objects.requireNonNull(asset, "asset");
        if (!sourceId.equals(asset.sourceId())) throw new IllegalArgumentException("Asset belongs to a different source");
        return open(asset.sourceKey());
    }

    @Override public InputStream open(String sourceKey) throws IOException {
        Path safe = resolveSafe(sourceKey);
        if (!Files.isRegularFile(safe, NOFOLLOW_LINKS) || !isImage(safe))
            throw new java.io.FileNotFoundException(sourceKey);
        return Files.newInputStream(safe);
    }

    @Override public InputStream openRange(String sourceKey, ByteRange range) throws IOException {
        Path safe = resolveSafe(sourceKey);
        if (!Files.isRegularFile(safe, NOFOLLOW_LINKS) || !isImage(safe))
            throw new java.io.FileNotFoundException(sourceKey);
        SeekableByteChannel channel = Files.newByteChannel(safe, StandardOpenOption.READ, NOFOLLOW_LINKS);
        try {
            channel.position(range.offset());
            return new BoundedInputStream(Channels.newInputStream(channel), range.length());
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    private List<SourceObject> discoverObjects() throws IOException {
        List<SourceObject> objects = new ArrayList<>();
        try (var paths = Files.walk(root)) {
            for (Path path : paths.filter(p -> !p.equals(root))
                    .filter(p -> Files.isRegularFile(p, NOFOLLOW_LINKS))
                    .filter(LocalFileSystemImageSource::isImage).toList()) {
                try {
                    Path safe = path.toRealPath(NOFOLLOW_LINKS);
                    if (safe.startsWith(root)) objects.add(toSourceObject(safe));
                } catch (NoSuchFileException vanished) {
                    // Deleted while walking: it is simply not part of this listing.
                }
            }
        }
        objects.sort(Comparator.comparing(SourceObject::sourceKey)); // the cursor's total order
        return List.copyOf(objects);
    }

    private SourceObject toSourceObject(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        String key = root.relativize(path).toString().replace(FileSystems.getDefault().getSeparator(), "/");
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("sizeBytes", Long.toString(attributes.size()));
        metadata.put("lastModified", attributes.lastModifiedTime().toString());
        String contentType = Files.probeContentType(path);
        if (contentType != null) metadata.put("contentType", contentType);
        String version = attributes.lastModifiedTime().toMillis() + ":" + attributes.size();
        return new SourceObject(key, path.toUri(), MediaType.IMAGE, attributes.size(),
                attributes.lastModifiedTime().toInstant(),
                new SourceVersion(SourceVersionKind.LAST_MODIFIED, version), metadata);
    }

    private Asset toAsset(SourceObject object) {
        return new Asset(stableId(sourceId + ":" + object.sourceKey()), "default", sourceId,
                object.sourceKey(), object.mediaType(), object.uri(), object.metadata());
    }

    private Path resolveSafe(String sourceKey) throws IOException {
        if (sourceKey == null || sourceKey.isBlank()) throw new IllegalArgumentException("sourceKey is required");
        Path candidate = root.resolve(sourceKey).normalize();
        if (!candidate.startsWith(root)) throw new SecurityException("Source key escapes configured root");
        Path current = root;
        for (Path component : root.relativize(candidate)) {
            current = current.resolve(component);
            if (Files.isSymbolicLink(current)) {
                throw new SecurityException("Symbolic links are not permitted in source keys");
            }
        }
        Path safe = candidate.toRealPath(NOFOLLOW_LINKS);
        if (!safe.startsWith(root)) throw new SecurityException("Source key resolves outside configured root");
        return safe;
    }

    private static final String CURSOR_PREFIX = "k1.";

    private static String encodeCursor(String lastKey) {
        return CURSOR_PREFIX + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(lastKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String decodeCursor(String cursor) {
        if (!cursor.startsWith(CURSOR_PREFIX)) throw new IllegalArgumentException("Invalid filesystem pagination cursor");
        try {
            return new String(Base64.getUrlDecoder().decode(cursor.substring(CURSOR_PREFIX.length())),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid filesystem pagination cursor", invalid);
        }
    }

    /** Binary search for the first object whose key sorts strictly after {@code key}. */
    private static int firstIndexAfter(List<SourceObject> sorted, String key) {
        int low = 0, high = sorted.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (sorted.get(mid).sourceKey().compareTo(key) <= 0) low = mid + 1; else high = mid;
        }
        return low;
    }

    private static boolean isImage(Path path) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot >= 0 && EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    private static String stableId(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class BoundedInputStream extends FilterInputStream {
        private long remaining;
        private BoundedInputStream(InputStream input, long length) { super(input); remaining = length; }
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
    }
}
