package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.CollectionDefinition;
import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.EmbeddingSpace;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.spi.CollectionStore;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * Durable {@link CollectionStore}: one atomically replaced file per collection. Collection definitions
 * survive restarts; create and compare-and-replace are atomic across threads and processes.
 * Listing reads every collection file, which is fine for the tens to thousands of collections this is for.
 */
public final class FileCollectionStore implements CollectionStore {
    private final DirectoryRecordStore records;

    public FileCollectionStore(Path directory) {
        this.records = new DirectoryRecordStore(directory, "collection store");
    }

    @Override public boolean create(CollectionDescriptor descriptor) {
        Objects.requireNonNull(descriptor, "descriptor");
        return records.locked(() -> {
            Path target = records.pathFor(descriptor.id());
            if (records.read(target).isPresent()) return false;
            records.write(target, encode(descriptor));
            return true;
        });
    }

    @Override public Optional<CollectionDescriptor> find(String collectionId) {
        requireId(collectionId);
        return records.locked(() -> records.read(records.pathFor(collectionId)).map(FileCollectionStore::decode));
    }

    @Override public List<CollectionDescriptor> list() {
        return records.locked(() -> records.readAll().stream().map(FileCollectionStore::decode)
                .sorted(Comparator.comparing(CollectionDescriptor::id)).toList());
    }

    @Override public boolean replace(CollectionDescriptor expected, CollectionDescriptor replacement) {
        Objects.requireNonNull(expected, "expected");
        Objects.requireNonNull(replacement, "replacement");
        if (!expected.id().equals(replacement.id()))
            throw new IllegalArgumentException("Cannot replace a collection with one of another id");
        return records.locked(() -> {
            Path target = records.pathFor(expected.id());
            Optional<CollectionDescriptor> current = records.read(target).map(FileCollectionStore::decode);
            if (current.isEmpty() || !current.get().equals(expected)) return false;
            records.write(target, encode(replacement));
            return true;
        });
    }

    @Override public boolean delete(String collectionId) {
        requireId(collectionId);
        return records.locked(() -> records.delete(records.pathFor(collectionId)));
    }

    private static Properties encode(CollectionDescriptor descriptor) {
        CollectionDefinition definition = descriptor.definition();
        EmbeddingSpace space = definition.embeddingSpace();
        Properties p = new Properties();
        p.setProperty("id", definition.id());
        p.setProperty("name", definition.name());
        p.setProperty("description", definition.description());
        p.setProperty("space.id", space.id());
        p.setProperty("space.provider", space.provider());
        p.setProperty("space.model", space.model());
        p.setProperty("space.revision", space.revision());
        p.setProperty("space.dimensions", Integer.toString(space.dimensions()));
        p.setProperty("space.metric", space.metric());
        Set<String> modalities = new TreeSet<>();
        definition.indexedModalities().forEach(m -> modalities.add(m.name()));
        p.setProperty("modalities", String.join(",", modalities));
        List<Map.Entry<String, String>> metadata = new ArrayList<>(new java.util.TreeMap<>(definition.metadata()).entrySet());
        p.setProperty("metadata.count", Integer.toString(metadata.size()));
        for (int i = 0; i < metadata.size(); i++) {
            p.setProperty("metadata.key." + i, metadata.get(i).getKey());
            p.setProperty("metadata.value." + i, metadata.get(i).getValue());
        }
        p.setProperty("createdAt", descriptor.createdAt().toString());
        p.setProperty("updatedAt", descriptor.updatedAt().toString());
        return p;
    }

    private static CollectionDescriptor decode(Properties p) {
        try {
            var space = new EmbeddingSpace(DirectoryRecordStore.required(p, "space.id"),
                    DirectoryRecordStore.required(p, "space.provider"), DirectoryRecordStore.required(p, "space.model"),
                    DirectoryRecordStore.required(p, "space.revision"),
                    Integer.parseInt(DirectoryRecordStore.required(p, "space.dimensions")),
                    DirectoryRecordStore.required(p, "space.metric"));
            Set<MediaType> modalities = EnumSet.noneOf(MediaType.class);
            for (String name : DirectoryRecordStore.required(p, "modalities").split(",")) modalities.add(MediaType.valueOf(name));
            int count = Integer.parseInt(DirectoryRecordStore.required(p, "metadata.count"));
            if (count < 0 || count > 100_000) throw new IllegalStateException("Invalid metadata count");
            Map<String, String> metadata = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                metadata.put(DirectoryRecordStore.required(p, "metadata.key." + i),
                        DirectoryRecordStore.required(p, "metadata.value." + i));
            }
            var definition = new CollectionDefinition(DirectoryRecordStore.required(p, "id"),
                    DirectoryRecordStore.required(p, "name"), DirectoryRecordStore.required(p, "description"),
                    space, modalities, metadata);
            return new CollectionDescriptor(definition, Instant.parse(DirectoryRecordStore.required(p, "createdAt")),
                    Instant.parse(DirectoryRecordStore.required(p, "updatedAt")));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Corrupt collection record for id " + p.getProperty("id"), e);
        }
    }

    private static void requireId(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("collectionId must not be blank");
    }
}
