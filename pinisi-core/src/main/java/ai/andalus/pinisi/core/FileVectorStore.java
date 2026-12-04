package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.EmbeddingVector;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.ResultGranularity;
import ai.andalus.pinisi.api.VectorMatch;
import ai.andalus.pinisi.api.VectorRecord;
import ai.andalus.pinisi.spi.VectorStore;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Durable, embedded {@link VectorStore}: an in-memory index backed by a write-ahead log.
 *
 * <h2>How it works</h2>
 * A write is validated, appended to {@code vectors.log} as one CRC-framed entry and (by default)
 * fsync'd, and only then applied in memory. Opening the store replays the log. Search runs on the
 * in-memory index, so it behaves exactly like {@link InMemoryVectorStore}.
 *
 * <h2>Crash behaviour</h2>
 * <ul>
 *   <li>A write that returned is on disk (with {@code syncEveryWrite}, the default).</li>
 *   <li>A crash mid-append leaves a torn final entry. It is detected by length or checksum on the
 *       next open and truncated; {@link #recoveredTailBytes()} reports how much was discarded.</li>
 *   <li>A damaged entry <em>followed by valid data</em> is corruption, not a crash artifact. Opening
 *       fails with an exception rather than silently dropping records.</li>
 *   <li>If an append fails part-way (for example the disk fills) the partial entry is truncated away
 *       and the store keeps working; if even that fails the store refuses further writes.</li>
 * </ul>
 *
 * <h2>Limits</h2>
 * <ul>
 *   <li>The whole index lives in memory (about the size of the vectors), and search is a brute-force
 *       scan, like the in-memory store. This is a durable embedded store, not a scalable ANN index.</li>
 *   <li>One owner at a time: opening takes an exclusive lock on the directory for the store's lifetime
 *       and a second open (this JVM or another process) fails. Call {@link #close()}.</li>
 *   <li>The log grows with every re-upsert and delete. It is compacted on open when mostly dead and on
 *       demand with {@link #compact()}; it is never compacted behind a running write.</li>
 *   <li>With {@code syncEveryWrite=false}, writes survive a process crash but not an OS crash or power
 *       loss. That is meant for bulk loads.</li>
 * </ul>
 */
public final class FileVectorStore implements VectorStore, AutoCloseable {
    private static final byte[] MAGIC = {'P', 'N', 'S', 'V'};
    private static final int FORMAT_VERSION = 1;
    private static final int HEADER_BYTES = 8;
    private static final int FRAME_BYTES = 8;
    private static final int MAX_ENTRY_BYTES = 256 * 1024 * 1024;
    private static final int COMPACTION_MIN_OPERATIONS = 1000;
    private static final int COMPACTION_BATCH = 256;
    private static final byte OP_UPSERT = 1, OP_DELETE = 2, OP_DELETE_ASSET = 3, OP_DROP_COLLECTION = 4;

    private final Path directory;
    private final Path logPath;
    private final boolean syncEveryWrite;
    private final InMemoryVectorStore index = new InMemoryVectorStore();
    private FileChannel lockChannel;
    private FileLock directoryLock;
    private FileChannel log;
    private long logOperations;
    private long recoveredTailBytes;
    private boolean broken;
    private boolean closed;

    public FileVectorStore(Path directory) { this(directory, true); }

    public FileVectorStore(Path directory, boolean syncEveryWrite) {
        this.directory = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        this.logPath = this.directory.resolve("vectors.log");
        this.syncEveryWrite = syncEveryWrite;
        try {
            Files.createDirectories(this.directory);
            acquireDirectoryLock();
            openAndReplay();
            if (logOperations > COMPACTION_MIN_OPERATIONS && index.size() * 2 < logOperations) compactLocked();
        } catch (IOException e) {
            closeQuietly();
            throw new UncheckedIOException("Cannot open vector store " + this.directory, e);
        } catch (RuntimeException e) {
            closeQuietly();
            throw e;
        }
    }

    @Override public String storeId() { return "file-vector-store"; }

    // ---- writes: validate, append (durable), then apply ----------------------------------------

    @Override public void upsert(CollectionDescriptor collection, VectorRecord record) {
        upsertAll(collection, List.of(record));
    }

    @Override public synchronized void upsertAll(CollectionDescriptor collection, Collection<VectorRecord> records) {
        ensureWritable();
        List<VectorRecord> batch = index.validateBatch(collection, records);
        if (batch.isEmpty()) return;
        try {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            out.writeByte(OP_UPSERT);
            VectorRecordCodec.writeString(out, collection.id());
            out.writeInt(batch.size());
            for (VectorRecord record : batch) VectorRecordCodec.write(out, record);
            append(bytes.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot append to vector log", e);
        }
        logOperations += batch.size();
        index.upsertAll(collection, batch);
    }

    @Override public synchronized boolean delete(String collectionId, String vectorId) {
        ensureWritable();
        requireText(collectionId, "collectionId");
        requireText(vectorId, "vectorId");
        if (!index.contains(collectionId, vectorId)) return false;
        logStrings(OP_DELETE, collectionId, vectorId);
        return index.delete(collectionId, vectorId);
    }

    @Override public synchronized long deleteSupersededByFencingToken(String collectionId, String assetId, long currentFencingToken) {
        ensureWritable();
        long removed = 0;
        for (String vectorId : index.supersededVectorIds(collectionId, assetId, currentFencingToken)) {
            if (delete(collectionId, vectorId)) removed++; // logged, so a restart does not bring the record back
        }
        return removed;
    }

    @Override public synchronized long deleteAsset(String collectionId, String assetId) {
        ensureWritable();
        requireText(collectionId, "collectionId");
        requireText(assetId, "assetId");
        if (index.assetRecordCount(collectionId, assetId) == 0) return 0;
        logStrings(OP_DELETE_ASSET, collectionId, assetId);
        return index.deleteAsset(collectionId, assetId);
    }

    @Override public synchronized long deleteCollection(String collectionId) {
        ensureWritable();
        requireText(collectionId, "collectionId");
        if (index.count(collectionId) == 0) return 0;
        logStrings(OP_DROP_COLLECTION, collectionId);
        return index.deleteCollection(collectionId);
    }

    // ---- reads: straight from the in-memory index ----------------------------------------------

    @Override public List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query, int limit) {
        ensureOpen();
        return index.search(collection, query, limit);
    }

    @Override public List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query,
                                              MediaType documentModality, int limit) {
        ensureOpen();
        return index.search(collection, query, documentModality, limit);
    }

    @Override public List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query,
                                              MediaType documentModality, Map<String, String> metadataFilters,
                                              int offset, int limit) {
        ensureOpen();
        return index.search(collection, query, documentModality, metadataFilters, offset, limit);
    }

    @Override public List<VectorMatch> search(CollectionDescriptor collection, EmbeddingVector query,
                                              MediaType documentModality, Map<String, String> metadataFilters,
                                              ResultGranularity granularity, int offset, int limit) {
        ensureOpen();
        return index.search(collection, query, documentModality, metadataFilters, granularity, offset, limit);
    }

    @Override public long count(String collectionId) {
        ensureOpen();
        return index.count(collectionId);
    }

    // ---- maintenance ---------------------------------------------------------------------------

    /** Bytes of a torn final entry discarded when the store was opened (0 after a clean shutdown). */
    public synchronized long recoveredTailBytes() { return recoveredTailBytes; }

    /** Rewrites the log with only live records, atomically. Safe to call at any time; blocks writers meanwhile. */
    public synchronized void compact() {
        ensureWritable();
        try {
            compactLocked();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot compact vector log", e);
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        closeQuietly();
    }

    // ---- log internals -------------------------------------------------------------------------

    private void acquireDirectoryLock() throws IOException {
        lockChannel = FileChannel.open(directory.resolve("vectors.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            directoryLock = lockChannel.tryLock();
        } catch (OverlappingFileLockException sameJvm) {
            directoryLock = null;
        }
        if (directoryLock == null) {
            throw new IllegalStateException("Vector store " + directory + " is already open (in this or another process)");
        }
    }

    private void openAndReplay() throws IOException {
        log = FileChannel.open(logPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        long size = log.size();
        if (size == 0) {
            writeHeader(log);
            return;
        }
        if (size < HEADER_BYTES) throw new IllegalStateException("Vector log " + logPath + " has a truncated header");
        ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
        readFully(log, 0, header);
        header.flip();
        byte[] magic = new byte[4];
        header.get(magic);
        if (!java.util.Arrays.equals(magic, MAGIC)) throw new IllegalStateException("Not a Pinisi vector log: " + logPath);
        int version = header.getInt();
        if (version != FORMAT_VERSION) throw new IllegalStateException("Unsupported vector log version " + version);

        long position = HEADER_BYTES;
        while (position < size) {
            long end = replayEntry(position, size);
            if (end < 0) { // torn tail: nothing valid may follow it
                recoveredTailBytes = size - position;
                log.truncate(position);
                log.force(true);
                return;
            }
            position = end;
        }
    }

    /** Applies the entry at {@code position}; returns where the next starts, or -1 for a torn final entry. */
    private long replayEntry(long position, long size) throws IOException {
        if (size - position < FRAME_BYTES) return -1;
        ByteBuffer frame = ByteBuffer.allocate(FRAME_BYTES);
        readFully(log, position, frame);
        frame.flip();
        int length = frame.getInt();
        int expectedCrc = frame.getInt();
        long end = position + FRAME_BYTES + (long) length;
        if (length == 0 && expectedCrc == 0 && isZeroFilled(position, size)) {
            return -1; // after a power loss some filesystems extend the file but never write the data
        }
        if (length <= 0 || length > MAX_ENTRY_BYTES || end > size) {
            // A plausible length running past EOF is a torn write; anything else is corruption.
            if (length > 0 && length <= MAX_ENTRY_BYTES && end > size) return -1;
            throw new IllegalStateException("Corrupt vector log entry at offset " + position + " in " + logPath);
        }
        ByteBuffer payload = ByteBuffer.allocate(length);
        readFully(log, position + FRAME_BYTES, payload);
        CRC32 crc = new CRC32();
        crc.update(payload.array(), 0, length);
        if ((int) crc.getValue() != expectedCrc) {
            if (end == size) return -1; // the last entry never finished reaching the disk
            throw new IllegalStateException("Corrupt vector log entry at offset " + position + " in " + logPath
                    + " (checksum mismatch with valid data after it)");
        }
        try {
            apply(payload.array());
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Undecodable vector log entry at offset " + position + " in " + logPath, e);
        }
        return end;
    }

    private boolean isZeroFilled(long from, long to) throws IOException {
        ByteBuffer chunk = ByteBuffer.allocate(8192);
        for (long position = from; position < to; ) {
            chunk.clear();
            chunk.limit((int) Math.min(chunk.capacity(), to - position));
            readFully(log, position, chunk);
            for (int i = 0; i < chunk.limit(); i++) if (chunk.get(i) != 0) return false;
            position += chunk.limit();
        }
        return true;
    }

    private void apply(byte[] payload) throws IOException {
        DataInputStream in = VectorRecordCodec.input(payload, 1);
        switch (payload[0]) {
            case OP_UPSERT -> {
                VectorRecordCodec.readString(in);
                int count = in.readInt();
                if (count < 0) throw new IOException("Invalid record count");
                for (int i = 0; i < count; i++) index.restore(VectorRecordCodec.read(in));
                logOperations += count;
            }
            case OP_DELETE -> { index.delete(VectorRecordCodec.readString(in), VectorRecordCodec.readString(in)); logOperations++; }
            case OP_DELETE_ASSET -> { index.deleteAsset(VectorRecordCodec.readString(in), VectorRecordCodec.readString(in)); logOperations++; }
            case OP_DROP_COLLECTION -> { index.deleteCollection(VectorRecordCodec.readString(in)); logOperations++; }
            default -> throw new IOException("Unknown log operation " + payload[0]);
        }
    }

    private void logStrings(byte op, String... values) {
        try {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            out.writeByte(op);
            for (String value : values) VectorRecordCodec.writeString(out, value);
            append(bytes.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot append to vector log", e);
        }
        logOperations++;
    }

    private void append(byte[] payload) throws IOException {
        if (payload.length > MAX_ENTRY_BYTES) {
            throw new IllegalArgumentException("Batch of " + payload.length + " bytes is too large; split it");
        }
        CRC32 crc = new CRC32();
        crc.update(payload, 0, payload.length);
        ByteBuffer entry = ByteBuffer.allocate(FRAME_BYTES + payload.length);
        entry.putInt(payload.length).putInt((int) crc.getValue()).put(payload).flip();
        long start = log.size();
        try {
            long position = start;
            while (entry.hasRemaining()) position += log.write(entry, position);
            if (syncEveryWrite) log.force(false);
        } catch (IOException failure) {
            try {
                log.truncate(start); // never leave a partial entry in front of later writes
            } catch (IOException cannotRollBack) {
                broken = true;
                failure.addSuppressed(cannotRollBack);
            }
            throw failure;
        }
    }

    private void compactLocked() throws IOException {
        Path temporary = directory.resolve("vectors.log.compact");
        long written = 0;
        try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            writeHeader(out);
            List<VectorRecord> live = index.snapshot();
            long position = HEADER_BYTES;
            for (int from = 0; from < live.size(); ) {
                String collectionId = live.get(from).collectionId();
                int to = from;
                while (to < live.size() && to - from < COMPACTION_BATCH && live.get(to).collectionId().equals(collectionId)) to++;
                var bytes = new ByteArrayOutputStream();
                var data = new DataOutputStream(bytes);
                data.writeByte(OP_UPSERT);
                VectorRecordCodec.writeString(data, collectionId);
                data.writeInt(to - from);
                for (int i = from; i < to; i++) VectorRecordCodec.write(data, live.get(i));
                byte[] payload = bytes.toByteArray();
                CRC32 crc = new CRC32();
                crc.update(payload, 0, payload.length);
                ByteBuffer entry = ByteBuffer.allocate(FRAME_BYTES + payload.length);
                entry.putInt(payload.length).putInt((int) crc.getValue()).put(payload).flip();
                while (entry.hasRemaining()) position += out.write(entry, position);
                written += to - from;
                from = to;
            }
            out.force(true);
        }
        log.close();
        try {
            try {
                Files.move(temporary, logPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, logPath, StandardCopyOption.REPLACE_EXISTING);
            }
            logOperations = written;
        } finally {
            Files.deleteIfExists(temporary);
            // Reopen whichever log is now in place: the compacted one, or the untouched old one if the move failed.
            log = FileChannel.open(logPath, StandardOpenOption.READ, StandardOpenOption.WRITE);
        }
        try (FileChannel dir = FileChannel.open(directory, StandardOpenOption.READ)) {
            dir.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // The compacted file itself was fsync'd; only the rename's durability is best effort here.
        }
    }

    private static void writeHeader(FileChannel channel) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
        header.put(MAGIC).putInt(FORMAT_VERSION).flip();
        long position = 0;
        while (header.hasRemaining()) position += channel.write(header, position);
        channel.force(true);
    }

    private static void readFully(FileChannel channel, long position, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, position + buffer.position());
            if (read < 0) throw new java.io.EOFException("Unexpected end of vector log");
        }
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("Vector store is closed");
    }

    private void ensureWritable() {
        ensureOpen();
        if (broken) throw new IllegalStateException("Vector log is in an unknown state after a failed write; reopen the store");
    }

    private void closeQuietly() {
        try { if (log != null) log.close(); } catch (IOException ignored) { }
        try { if (directoryLock != null) directoryLock.release(); } catch (IOException ignored) { }
        try { if (lockChannel != null) lockChannel.close(); } catch (IOException ignored) { }
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value;
    }
}
