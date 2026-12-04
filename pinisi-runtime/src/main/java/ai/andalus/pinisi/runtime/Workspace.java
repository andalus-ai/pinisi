package ai.andalus.pinisi.runtime;

import ai.andalus.pinisi.api.CollectionDefinition;
import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.CollectionNotFoundException;
import ai.andalus.pinisi.api.EmbeddingInput;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.api.TextContent;
import ai.andalus.pinisi.connector.filesystem.LocalFileSystemImageSource;
import ai.andalus.pinisi.core.CheckpointCollectionData;
import ai.andalus.pinisi.core.DefaultCollectionCatalog;
import ai.andalus.pinisi.core.DefaultCollectionLifecycleCoordinator;
import ai.andalus.pinisi.core.DenseVectorRetrievalStrategy;
import ai.andalus.pinisi.core.FileAssetIngestionLeaseStore;
import ai.andalus.pinisi.core.FileAssetLifecycleStore;
import ai.andalus.pinisi.core.MediaProcessingService;
import ai.andalus.pinisi.core.DeletionAwareCollectionCatalog;
import ai.andalus.pinisi.core.FileCollectionDeletionJournal;
import ai.andalus.pinisi.core.FileCollectionStore;
import ai.andalus.pinisi.core.FileIngestionCheckpointStore;
import ai.andalus.pinisi.core.FileVectorStore;
import ai.andalus.pinisi.core.IngestionService;
import ai.andalus.pinisi.core.MultimodalEmbeddingProviderRegistry;
import ai.andalus.pinisi.core.MultimodalEmbeddingService;
import ai.andalus.pinisi.core.VectorSearchService;
import ai.andalus.pinisi.processor.image.ImageProcessor;
import ai.andalus.pinisi.processor.image.ImageProcessorConfig;
import ai.andalus.pinisi.spi.CollectionDataStore;
import ai.andalus.pinisi.spi.MultimodalEmbeddingProvider;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.ServiceLoader;

/**
 * The runtime's application service layer: one durable on-disk workspace wired to an embedding provider.
 * The REST server and any embedding application call this, not the stores directly.
 *
 * <p>Layout under {@code dataDir}: {@code collections/}, {@code vectors/}, {@code checkpoints/}, {@code journal/}.
 * Opening a workspace takes an exclusive lock on the vector store, so one process owns a data directory at a time,
 * and finishes any collection deletion that a previous crash interrupted.</p>
 */
public final class Workspace implements AutoCloseable {
    /** Thrown when no ingestion root is configured. */
    public static final class IngestionDisabledException extends RuntimeException {
        IngestionDisabledException() { super("Ingestion is disabled: the server was started without any --allow-root"); }
    }

    /** Thrown when a requested source lies outside every allowed root. Deliberately uninformative about the filesystem. */
    public static final class PathNotAllowedException extends RuntimeException {
        PathNotAllowedException() { super("The path is not under an allowed ingestion root"); }
    }

    public static final class SourceNotFoundException extends RuntimeException {
        SourceNotFoundException() { super("The source directory does not exist"); }
    }

    public static final class IngestionRunningException extends RuntimeException {
        IngestionRunningException(String collectionId) {
            super("Ingestion into collection " + collectionId + " is still running; cancel it and retry");
        }
    }

    private final RuntimeConfig config;
    private final String providerId;
    private final DeletionAwareCollectionCatalog catalog;
    private final DefaultCollectionLifecycleCoordinator lifecycle;
    private final FileVectorStore vectors;
    private final IngestionService ingestion;
    private final VectorSearchService search;
    private final IngestionJobs jobs;
    private final Metrics metrics = new Metrics();
    private final boolean fenced;
    private static final System.Logger LOG = System.getLogger("pinisi.runtime.workspace");
    private final List<Path> lexicalRoots = new ArrayList<>();
    private final List<Path> realRoots = new ArrayList<>();

    /** Uses the providers registered through {@link ServiceLoader}. */
    public static Workspace open(RuntimeConfig config) {
        List<MultimodalEmbeddingProvider> providers = new ArrayList<>();
        ServiceLoader.load(MultimodalEmbeddingProvider.class).forEach(providers::add);
        return new Workspace(config, providers);
    }

    public Workspace(RuntimeConfig config, List<MultimodalEmbeddingProvider> providers) {
        this.config = Objects.requireNonNull(config, "config");
        Objects.requireNonNull(providers, "providers");
        this.providerId = selectProvider(config, providers);
        try {
            Files.createDirectories(config.dataDir());
            for (Path root : config.allowRoots()) {
                Path absolute = root.toAbsolutePath().normalize();
                if (!Files.isDirectory(absolute)) throw new IllegalArgumentException("--allow-root is not a directory: " + root);
                lexicalRoots.add(absolute);
                realRoots.add(absolute.toRealPath());
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot prepare workspace " + config.dataDir(), e);
        }

        Path data = config.dataDir();
        var journal = new FileCollectionDeletionJournal(data.resolve("journal"));
        var rawCatalog = new DefaultCollectionCatalog(new FileCollectionStore(data.resolve("collections")));
        this.catalog = new DeletionAwareCollectionCatalog(rawCatalog, journal);
        // Taking the vector store's exclusive directory lock proves this process is the only owner of the workspace.
        this.vectors = new FileVectorStore(data.resolve("vectors"));
        try {
            var checkpoints = new FileIngestionCheckpointStore(data.resolve("checkpoints"));

            // Lifecycle and lease records belong to their collection. Clean them on deletion whenever they exist on disk,
            // even if --fenced-ingestion was switched off since, so a recreated collection never inherits stale state.
            boolean fenced = config.fencedIngestion();
            boolean fencedDataPresent = Files.isDirectory(data.resolve("lifecycle")) || Files.isDirectory(data.resolve("leases"));
            FileAssetLifecycleStore assetLifecycles = fenced || fencedDataPresent ? new FileAssetLifecycleStore(data.resolve("lifecycle")) : null;
            FileAssetIngestionLeaseStore assetLeases = fenced || fencedDataPresent ? new FileAssetIngestionLeaseStore(data.resolve("leases")) : null;
            List<CollectionDataStore> owned = new ArrayList<>(List.of(vectors, new CheckpointCollectionData(checkpoints)));
            if (assetLifecycles != null) owned.add(assetLifecycles);
            if (assetLeases != null) owned.add(assetLeases);
            this.fenced = fenced;

            // The coordinator needs the raw catalog: it must still see a collection whose deletion is half done.
            this.lifecycle = new DefaultCollectionLifecycleCoordinator(rawCatalog, owned, journal);
            this.lifecycle.resumePendingDeletions();

            if (fenced) {
                // A lease left by a process that was killed would otherwise block its asset for up to 5 minutes, because the
                // new process has different owner ids. We own the workspace exclusively, so every recorded holder is dead.
                long released = assetLeases.releaseAllHeld(Instant.now());
                metrics.startupLeasesReleased(released);
                if (released > 0) {
                    LOG.log(System.Logger.Level.WARNING, "Released " + released
                            + " ingestion lease(s) left by a previous process that did not shut down cleanly");
                }
            }

            var embeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(providers));
            var processor = new ImageProcessor(ImageProcessorConfig.defaults().withMaxLongSide(config.maxLongSide()));
            this.ingestion = new IngestionService(providerId, catalog, embeddings, vectors, null, checkpoints, Clock.systemUTC(),
                    MediaProcessingService.withProcessor(processor), null, fenced ? assetLifecycles : null, fenced ? assetLeases : null);
            this.search = fenced
                    ? new VectorSearchService(providerId, catalog, embeddings, vectors, null, new DenseVectorRetrievalStrategy(),
                            null, assetLifecycles, assetLeases)
                    : new VectorSearchService(providerId, catalog, embeddings, vectors);
            this.jobs = new IngestionJobs(config.ingestionThreads(), config.drain(), metrics::jobFinished);
        } catch (RuntimeException failure) {
            vectors.close();
            throw failure;
        }
    }

    private static String selectProvider(RuntimeConfig config, List<MultimodalEmbeddingProvider> providers) {
        if (providers.isEmpty()) {
            throw new IllegalStateException("No embedding provider is available. Put a provider module on the classpath "
                    + "(registered with META-INF/services/" + MultimodalEmbeddingProvider.class.getName() + ").");
        }
        if (config.providerId() != null) {
            return providers.stream().map(MultimodalEmbeddingProvider::id).filter(config.providerId()::equals).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Embedding provider \"" + config.providerId() + "\" not found; available: "
                            + providers.stream().map(MultimodalEmbeddingProvider::id).toList()));
        }
        if (providers.size() > 1) {
            throw new IllegalStateException("Several embedding providers are available " + providers.stream().map(MultimodalEmbeddingProvider::id).toList()
                    + "; choose one with --provider");
        }
        return providers.getFirst().id();
    }

    public String providerId() { return providerId; }

    /** Whether ingestion claims assets with durable leases and retrieval hides stale writes. */
    public boolean fencedIngestion() { return fenced; }

    // ---- collections ---------------------------------------------------------------------------

    /** @throws IllegalArgumentException if the collection's embedding space belongs to a different provider */
    public CollectionDescriptor createCollection(CollectionDefinition definition) {
        if (!definition.embeddingSpace().provider().equals(providerId)) {
            throw new IllegalArgumentException("embeddingSpace.provider must be \"" + providerId + "\" for this server, not \""
                    + definition.embeddingSpace().provider() + "\"");
        }
        return catalog.create(definition);
    }

    public List<CollectionDescriptor> listCollections() { return catalog.list(); }

    public Optional<CollectionDescriptor> findCollection(String id) { return catalog.find(id); }

    public long vectorCount(String collectionId) { return vectors.count(collectionId); }

    /**
     * Deletes a collection and everything it owns. Running ingestion into it is cancelled first, because a job that
     * kept writing would leave orphan vectors behind a deleted collection.
     *
     * @return false if the collection does not exist
     * @throws IngestionRunningException if a job did not stop in time
     */
    public boolean deleteCollection(String collectionId) {
        if (!jobs.cancelAndAwait(collectionId, Duration.ofSeconds(30))) throw new IngestionRunningException(collectionId);
        return lifecycle.deleteCollection(collectionId);
    }

    // ---- ingestion -----------------------------------------------------------------------------

    /**
     * Starts an ingestion job for a directory.
     *
     * @throws CollectionNotFoundException   unknown collection
     * @throws IngestionDisabledException    no allow-listed root is configured
     * @throws PathNotAllowedException       the path is outside every allowed root (also after symlink resolution)
     * @throws SourceNotFoundException       the path is allowed but does not exist
     * @throws IngestionJobs.ConflictException the same source is already being ingested
     */
    public IngestionJobs.View startIngestion(String collectionId, String requestedPath) {
        catalog.find(collectionId).orElseThrow(() -> new CollectionNotFoundException(collectionId));
        Path real = resolveAllowed(requestedPath);
        LocalFileSystemImageSource source;
        try {
            source = new LocalFileSystemImageSource("filesystem:" + real, real);
        } catch (NoSuchFileException vanished) {
            throw new SourceNotFoundException(); // removed between the check above and now
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return jobs.submit(collectionId, requestedPath, (cancelled, progress) -> ingestion.ingest(collectionId, source,
                IngestionService.Options.defaults().withCancellation(cancelled).withProgress(progress)));
    }

    /** Resolves a client-supplied path to a real directory under an allowed root, revealing nothing outside the roots. */
    Path resolveAllowed(String requestedPath) {
        if (realRoots.isEmpty()) throw new IngestionDisabledException();
        Path requested;
        try {
            requested = Path.of(requestedPath);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("path is not a valid path");
        }
        if (!requested.isAbsolute()) throw new IllegalArgumentException("path must be absolute");
        Path normalized = requested.normalize();
        // Lexical check first, with no filesystem access, so probing outside the roots reveals nothing.
        if (!startsWithAny(normalized, lexicalRoots) && !startsWithAny(normalized, realRoots)) throw new PathNotAllowedException();
        try {
            Path real = normalized.toRealPath();
            if (!startsWithAny(real, realRoots)) throw new PathNotAllowedException(); // a symlink led out of the roots
            if (!Files.isDirectory(real)) throw new IllegalArgumentException("path is not a directory");
            return real;
        } catch (NoSuchFileException missing) {
            throw new SourceNotFoundException();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean startsWithAny(Path path, List<Path> roots) {
        for (Path root : roots) if (path.startsWith(root)) return true;
        return false;
    }

    public List<IngestionJobs.View> listJobs() { return jobs.list(); }

    public Optional<IngestionJobs.View> findJob(String id) { return jobs.find(id); }

    public Optional<IngestionJobs.View> cancelJob(String id) { return jobs.cancel(id); }

    // ---- search --------------------------------------------------------------------------------

    public List<SearchResult> search(String collectionId, String text, Set<MediaType> targets,
                                     Map<String, String> filters, int offset, int limit) {
        var query = new SearchQuery(collectionId, List.of(new EmbeddingInput("query", new TextContent(text))),
                targets, filters, offset, limit);
        return search.search(query);
    }

    /**
     * Removes server-side locations (the data directory and every allowed root) from free text before it leaves the
     * process. Failure messages are built from exception text, and many I/O exceptions put an absolute path in theirs.
     */
    public String redact(String text) {
        if (text == null) return null;
        List<Path> secrets = new ArrayList<>(lexicalRoots);
        secrets.addAll(realRoots);
        secrets.add(config.dataDir().toAbsolutePath().normalize());
        secrets.sort((a, b) -> Integer.compare(b.toString().length(), a.toString().length())); // longest first
        String result = text;
        for (Path secret : secrets) {
            String path = secret.toString();
            if (!path.isEmpty() && !path.equals("/")) result = result.replace(path, "<server-path>");
        }
        return result;
    }

    Metrics metrics() { return metrics; }

    /** Values read at scrape time. */
    Metrics.Gauges gauges(int httpQueueDepth) {
        java.util.Map<String, Long> vectorCounts = new java.util.LinkedHashMap<>();
        List<CollectionDescriptor> all = catalog.list();
        for (CollectionDescriptor collection : all) {
            if (vectorCounts.size() >= Metrics.MAX_COLLECTION_SERIES) break;
            vectorCounts.put(collection.id(), vectors.count(collection.id()));
        }
        return new Metrics.Gauges(all.size(), vectorCounts, jobs.activeByState(), httpQueueDepth);
    }

    public RuntimeConfig config() { return config; }

    /** Stops accepting jobs, cancels running ones (they resume from their checkpoints next time) and releases the data directory. */
    @Override public void close() {
        try {
            jobs.close();
        } finally {
            vectors.close();
        }
    }
}
