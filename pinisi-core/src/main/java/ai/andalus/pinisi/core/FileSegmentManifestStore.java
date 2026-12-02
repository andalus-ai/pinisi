package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.SegmentManifest;
import ai.andalus.pinisi.api.SourceVersion;
import ai.andalus.pinisi.api.SourceVersionKind;
import ai.andalus.pinisi.spi.SegmentManifestStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * Durable per-asset segment manifests backed by atomically replaced records.
 * Compare-and-set operations are serialized across threads and processes.
 */
public final class FileSegmentManifestStore implements SegmentManifestStore {
    private final DirectoryRecordStore records;

    public FileSegmentManifestStore(Path directory) {
        this.records = new DirectoryRecordStore(directory, "segment manifest store");
    }

    @Override public String storeId() { return "file-segment-manifest-store"; }

    @Override public Optional<SegmentManifest> find(String collectionId, String assetId) {
        require(collectionId, "collectionId"); require(assetId, "assetId");
        return records.locked(() -> records.read(records.pathFor(key(collectionId, assetId)))
                .map(FileSegmentManifestStore::decode));
    }

    @Override public boolean create(SegmentManifest manifest) {
        java.util.Objects.requireNonNull(manifest, "manifest");
        return records.locked(() -> {
            var path = records.pathFor(key(manifest.collectionId(), manifest.assetId()));
            if (records.read(path).isPresent()) return false;
            records.write(path, encode(manifest));
            return true;
        });
    }

    @Override public boolean replace(SegmentManifest expected, SegmentManifest replacement) {
        java.util.Objects.requireNonNull(expected, "expected");
        java.util.Objects.requireNonNull(replacement, "replacement");
        if (!key(expected.collectionId(), expected.assetId()).equals(
                key(replacement.collectionId(), replacement.assetId()))
                || !expected.sourceId().equals(replacement.sourceId())
                || !expected.sourceKey().equals(replacement.sourceKey())
                || replacement.revision() != expected.revision() + 1
                || replacement.updatedAt().isBefore(expected.updatedAt())) return false;
        return records.locked(() -> {
            var path = records.pathFor(key(expected.collectionId(), expected.assetId()));
            Optional<SegmentManifest> current = records.read(path).map(FileSegmentManifestStore::decode);
            if (current.isEmpty() || !current.get().equals(expected)) return false;
            records.write(path, encode(replacement));
            return true;
        });
    }

    @Override public boolean deleteAsset(String collectionId, String assetId) {
        require(collectionId, "collectionId"); require(assetId, "assetId");
        return records.locked(() -> records.delete(records.pathFor(key(collectionId, assetId))));
    }

    @Override public long deleteCollection(String collectionId) {
        require(collectionId, "collectionId");
        return records.locked(() -> {
            List<SegmentManifest> owned = records.readAll().stream()
                    .map(FileSegmentManifestStore::decode)
                    .filter(value -> value.collectionId().equals(collectionId)).toList();
            for (SegmentManifest manifest : owned)
                records.delete(records.pathFor(key(manifest.collectionId(), manifest.assetId())));
            return (long) owned.size();
        });
    }

    private static Properties encode(SegmentManifest m) {
        Properties p = new Properties();
        p.setProperty("collectionId", m.collectionId());
        p.setProperty("assetId", m.assetId());
        p.setProperty("sourceId", m.sourceId());
        p.setProperty("sourceKey", m.sourceKey());
        p.setProperty("revision", Long.toString(m.revision()));
        putVersion(p, "active", m.activeVersion());
        putIds(p, "active.vector", m.activeVectorIds());
        putIds(p, "active.lexical", m.activeLexicalIds());
        putVersion(p, "pending", m.pendingVersion());
        putIds(p, "pending.vector", m.pendingVectorIds());
        putIds(p, "pending.lexical", m.pendingLexicalIds());
        putIds(p, "retiring.vector", m.retiringVectorIds());
        putIds(p, "retiring.lexical", m.retiringLexicalIds());
        p.setProperty("updatedAt", m.updatedAt().toString());
        return p;
    }

    private static SegmentManifest decode(Properties p) {
        try {
            return new SegmentManifest(DirectoryRecordStore.required(p, "collectionId"),
                    DirectoryRecordStore.required(p, "assetId"), DirectoryRecordStore.required(p, "sourceId"),
                    DirectoryRecordStore.required(p, "sourceKey"),
                    Long.parseLong(DirectoryRecordStore.required(p, "revision")),
                    getVersion(p, "active"), getIds(p, "active.vector"), getIds(p, "active.lexical"),
                    getVersion(p, "pending"), getIds(p, "pending.vector"), getIds(p, "pending.lexical"),
                    getIds(p, "retiring.vector"), getIds(p, "retiring.lexical"),
                    Instant.parse(DirectoryRecordStore.required(p, "updatedAt")));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Corrupt segment manifest for asset " + p.getProperty("assetId"), e);
        }
    }

    private static void putVersion(Properties p, String prefix, SourceVersion version) {
        if (version == null) return;
        p.setProperty(prefix + ".kind", version.kind().name());
        p.setProperty(prefix + ".value", version.value());
    }
    private static SourceVersion getVersion(Properties p, String prefix) {
        String kind = p.getProperty(prefix + ".kind");
        String value = p.getProperty(prefix + ".value");
        if (kind == null && value == null) return null;
        if (kind == null || value == null) throw new IllegalStateException("Incomplete " + prefix + " version");
        return new SourceVersion(SourceVersionKind.valueOf(kind), value);
    }
    private static void putIds(Properties p, String prefix, Set<String> ids) {
        List<String> sorted = new ArrayList<>(new TreeSet<>(ids));
        p.setProperty(prefix + ".count", Integer.toString(sorted.size()));
        for (int i = 0; i < sorted.size(); i++) p.setProperty(prefix + "." + i, sorted.get(i));
    }
    private static Set<String> getIds(Properties p, String prefix) {
        int count = Integer.parseInt(DirectoryRecordStore.required(p, prefix + ".count"));
        if (count < 0 || count > 1_000_000) throw new IllegalStateException("Invalid ID count for " + prefix);
        Set<String> ids = new TreeSet<>();
        for (int i = 0; i < count; i++) {
            if (!ids.add(DirectoryRecordStore.required(p, prefix + "." + i)))
                throw new IllegalStateException("Duplicate ID in " + prefix);
        }
        return Set.copyOf(ids);
    }
    private static String key(String collectionId, String assetId) {
        return collectionId.length() + ":" + collectionId + assetId;
    }
    private static void require(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
    }
}
