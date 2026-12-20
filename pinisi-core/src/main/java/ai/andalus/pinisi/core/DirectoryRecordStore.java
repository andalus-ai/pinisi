package ai.andalus.pinisi.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Predicate;

/**
 * One small {@link Properties} record per file, replaced atomically, with every access serialized
 * across threads (a JVM monitor) and processes (an OS file lock on the directory).
 *
 * <p>Durability: a write goes to a temporary file that is fsync'd, atomically renamed over the
 * target, and then the directory is fsync'd where the platform allows it, so an acknowledged write
 * survives a crash or power loss and a reader never sees a half-written record. Leftover temporary
 * files from a crashed writer are removed on open (safe: writers only write while holding the lock).</p>
 *
 * <p>Listing reads every record, so cost grows linearly with the number of records; bounded page
 * reads retain only the requested number of matching records but still scan the directory.</p>
 */
final class DirectoryRecordStore {
    private static final ConcurrentMap<Path, Object> JVM_LOCKS = new ConcurrentHashMap<>();
    private static final String SUFFIX = ".properties";

    private final Path directory;
    private final Path lockFile;
    private final Object jvmLock;
    private final String kind;

    DirectoryRecordStore(Path directory, String kind) {
        this.directory = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        this.kind = Objects.requireNonNull(kind, "kind");
        this.lockFile = this.directory.resolve(".lock");
        this.jvmLock = JVM_LOCKS.computeIfAbsent(this.lockFile, ignored -> new Object());
        try {
            Files.createDirectories(this.directory);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create " + kind + " directory " + this.directory, e);
        }
        locked(() -> {
            try (var stale = Files.list(this.directory)) {
                for (Path path : stale.filter(p -> p.getFileName().toString().endsWith(".tmp")).toList()) {
                    Files.deleteIfExists(path);
                }
            }
            return null;
        });
    }

    <T> T locked(Callable<T> action) {
        synchronized (jvmLock) {
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                return action.call();
            } catch (IOException e) {
                throw new UncheckedIOException(kind + " I/O failure", e);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(kind + " operation failed", e);
            }
        }
    }

    Path pathFor(String id) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return directory.resolve(HexFormat.of().formatHex(digest) + SUFFIX);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /** Must be called while holding {@link #locked}. */
    Optional<Properties> read(Path path) {
        if (!Files.exists(path)) return Optional.empty();
        Properties properties = new Properties();
        try (var input = Files.newInputStream(path)) {
            properties.load(input);
            return Optional.of(properties);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Cannot read " + kind + " record " + path, e);
        }
    }

    /** Every record in stable file-name order. Must be called while holding {@link #locked}. */
    List<Properties> readAll() {
        try (var paths = Files.list(directory)) {
            List<Properties> all = new ArrayList<>();
            for (Path path : paths.filter(p -> p.getFileName().toString().endsWith(SUFFIX)).sorted().toList()) {
                read(path).ifPresent(all::add);
            }
            return all;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list " + kind + " records", e);
        }
    }

    /**
     * Reads at most {@code limit} matching records after the opaque storage-key cursor.
     * The directory is scanned, but retained Properties objects are bounded by {@code limit}.
     * Must be called while holding {@link #locked}.
     */
    List<Properties> readMatchingPageAfter(String afterKey, int limit, Predicate<Properties> matches) {
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        Objects.requireNonNull(matches, "matches");
        TreeMap<String, Properties> selected = new TreeMap<>();
        try (var paths = Files.list(directory)) {
            var iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                String key = path.getFileName().toString();
                if (!key.endsWith(SUFFIX) || (afterKey != null && key.compareTo(afterKey) <= 0)) continue;
                Optional<Properties> candidate = read(path);
                if (candidate.isEmpty() || !matches.test(candidate.get())) continue;
                selected.put(key, candidate.get());
                if (selected.size() > limit) selected.pollLastEntry();
            }
            return List.copyOf(selected.values());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot page " + kind + " records", e);
        }
    }

    /** Must be called while holding {@link #locked}. */
    void write(Path target, Properties properties) {
        Path temporary = null;
        try {
            var encoded = new ByteArrayOutputStream();
            properties.store(encoded, "Pinisi " + kind);
            temporary = Files.createTempFile(directory, ".record-", ".tmp");
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(encoded.toByteArray());
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            syncDirectory();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot persist " + kind + " record", e);
        } finally {
            if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
        }
    }

    /** Must be called while holding {@link #locked}. */
    boolean delete(Path path) {
        try {
            boolean existed = Files.deleteIfExists(path);
            if (existed) syncDirectory();
            return existed;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot delete " + kind + " record", e);
        }
    }

    /** Makes renames and deletions durable. Not every platform can open a directory; those skip it. */
    private void syncDirectory() {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException unsupported) {
            // Best effort: the data file itself was already fsync'd.
        }
    }

    static String required(Properties properties, String key) {
        String value = properties.getProperty(key);
        if (value == null) throw new IllegalStateException("Missing record property: " + key);
        return value;
    }

    static void putIfPresent(Properties properties, String key, String value) {
        if (value != null) properties.setProperty(key, value);
    }
}
