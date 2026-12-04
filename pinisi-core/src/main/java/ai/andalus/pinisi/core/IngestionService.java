package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.Asset;
import ai.andalus.pinisi.api.AssetIngestionLeaseMetadata;
import ai.andalus.pinisi.api.BinaryContent;
import ai.andalus.pinisi.api.CollectionCatalog;
import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.CollectionNotFoundException;
import ai.andalus.pinisi.api.EmbeddingInput;
import ai.andalus.pinisi.api.EmbeddingRequest;
import ai.andalus.pinisi.api.EmbeddingVector;
import ai.andalus.pinisi.api.IngestionCheckpoint;
import ai.andalus.pinisi.api.IngestionCheckpointStatus;
import ai.andalus.pinisi.api.MediaProcessingException;
import ai.andalus.pinisi.api.ProcessedMedia;
import ai.andalus.pinisi.api.SourceObject;
import ai.andalus.pinisi.api.SourcePage;
import ai.andalus.pinisi.api.SourcePageRequest;
import ai.andalus.pinisi.api.SourceVersion;
import ai.andalus.pinisi.api.SourceVersionKind;
import ai.andalus.pinisi.api.VectorRecord;
import ai.andalus.pinisi.spi.AssetLifecycleStore;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import ai.andalus.pinisi.spi.EmbeddingExecutor;
import ai.andalus.pinisi.spi.IngestionCheckpointStore;
import ai.andalus.pinisi.spi.LexicalIndex;
import ai.andalus.pinisi.spi.MediaProcessor;
import ai.andalus.pinisi.spi.MediaSource;
import ai.andalus.pinisi.spi.SegmentManifestStore;
import ai.andalus.pinisi.spi.VectorStore;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Synchronous, idempotent and restartable ingestion of one {@link MediaSource} into one collection.
 *
 * <h2>Guarantees</h2>
 * <ul>
 *   <li><b>Idempotent:</b> an object whose checkpoint (collection, source, key, version) is
 *       {@code COMPLETED} is not read or embedded again. Vector ids are deterministic, so a
 *       re-run after a crash overwrites rather than duplicates.</li>
 *   <li><b>Restartable:</b> a checkpoint is marked {@code COMPLETED} only after the vector write
 *       returned. A run that died earlier leaves {@code IN_PROGRESS}/{@code FAILED} checkpoints
 *       that the next run resumes.</li>
 *   <li><b>Incremental:</b> a changed source version gets a new checkpoint identity and is
 *       re-embedded; superseded checkpoints are removed once the new version is indexed.</li>
 *   <li><b>Reconciling:</b> after a <em>complete</em> listing, objects that disappeared from the
 *       source are removed from the vector store (and the lexical index when one is supplied)
 *       and their checkpoints retired. A cancelled or failed listing never deletes anything.</li>
 *   <li><b>Failure-isolating:</b> one unreadable or un-embeddable object is recorded as
 *       {@code FAILED} and the run continues.</li>
 * </ul>
 *
 * <h2>Limits</h2>
 * <ul>
 *   <li>Each object is read fully into memory (the embedding API takes {@link BinaryContent}),
 *       bounded by {@link Options#maxObjectBytes()}. Objects over the bound fail, they are never
 *       truncated. The set of discovered source keys is held for reconciliation, so memory grows
 *       with the number of objects, not with their size.</li>
 *   <li>An {@code IN_PROGRESS} checkpoint found at the start of a run is treated as the remains of
 *       an interrupted run and is taken over. There is no lease or heartbeat, so only one
 *       writer per collection and source is supported. A second concurrent call on the same
 *       service <em>instance</em> is rejected; separate instances or processes are not
 *       coordinated beyond checkpoint compare-and-set. Since vector ids are deterministic, an
 *       accidental overlap wastes work but cannot duplicate or corrupt index entries.</li>
 * </ul>
 */
public final class IngestionService {
    private static final String STAGE_EMBED = "embed";
    private static final String STAGE_INDEXED = "indexed";
    private static final String STAGE_FAILED = "failed";
    private static final int MAX_RECORDED_FAILURES = 100;

    private final CollectionCatalog collections;
    private final String providerId;
    private final EmbeddingExecutor embeddings;
    private final MediaProcessingService mediaProcessing;
    private final VectorStore vectors;
    private final LexicalIndex lexicalIndex;
    private final IngestionCheckpointStore checkpoints;
    private final SegmentManifestStore manifests;
    private final AssetLifecycleStore lifecycle;
    private final AssetIngestionLeaseStore leases;
    private final Clock clock;
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    public IngestionService(String providerId, CollectionCatalog collections, EmbeddingExecutor embeddings,
                            VectorStore vectors, IngestionCheckpointStore checkpoints) {
        this(providerId, collections, embeddings, vectors, null, checkpoints, Clock.systemUTC(), MediaProcessingService.defaults());
    }

    /**
     * @param lexicalIndex optional; when supplied, reconciliation deletes asset documents from it too
     */
    public IngestionService(String providerId, CollectionCatalog collections, EmbeddingExecutor embeddings,
                            VectorStore vectors, LexicalIndex lexicalIndex,
                            IngestionCheckpointStore checkpoints, Clock clock) {
        this(providerId, collections, embeddings, vectors, lexicalIndex, null, checkpoints, clock);
    }

    /**
     * @param processor optional; when it supports an object's media type, the provider receives the
     *                  processor's normalized content instead of the raw bytes, the processor's extracted
     *                  metadata is merged into the asset metadata, and the processor id is recorded as
     *                  provenance on the vector. A processor rejection fails that object only. Changing a
     *                  processor's configuration changes what the vectors mean, so it belongs in a new
     *                  embedding space or collection.
     */
    public IngestionService(String providerId, CollectionCatalog collections, EmbeddingExecutor embeddings,
                            VectorStore vectors, LexicalIndex lexicalIndex, MediaProcessor processor,
                            IngestionCheckpointStore checkpoints, Clock clock) {
        this(providerId, collections, embeddings, vectors, lexicalIndex, checkpoints, clock,
                MediaProcessingService.withProcessor(processor));
    }

    public IngestionService(String providerId, CollectionCatalog collections, EmbeddingExecutor embeddings,
                            VectorStore vectors, LexicalIndex lexicalIndex, IngestionCheckpointStore checkpoints,
                            Clock clock, MediaProcessingService mediaProcessing) {
        this(providerId, collections, embeddings, vectors, lexicalIndex, checkpoints, clock,
                mediaProcessing, null, null);
    }

    /**
     * Full ingestion configuration. When supplied, {@code manifests} must be the same provider
     * used by {@link SegmentIngestionService}; source tombstones then retire manifest visibility
     * after vector and lexical deletion have succeeded.
     */
    public IngestionService(String providerId, CollectionCatalog collections, EmbeddingExecutor embeddings,
                            VectorStore vectors, LexicalIndex lexicalIndex, IngestionCheckpointStore checkpoints,
                            Clock clock, MediaProcessingService mediaProcessing, SegmentManifestStore manifests) {
        this(providerId, collections, embeddings, vectors, lexicalIndex, checkpoints, clock, mediaProcessing, manifests, null);
    }
    /** Full configuration with optional durable asset lifecycle fencing. */
    public IngestionService(String providerId, CollectionCatalog collections, EmbeddingExecutor embeddings,
                            VectorStore vectors, LexicalIndex lexicalIndex, IngestionCheckpointStore checkpoints,
                            Clock clock, MediaProcessingService mediaProcessing, SegmentManifestStore manifests,
                            AssetLifecycleStore lifecycle) {
        this(providerId, collections, embeddings, vectors, lexicalIndex, checkpoints, clock,
                mediaProcessing, manifests, lifecycle, null);
    }

    /** Full configuration with per-asset writer coordination. */
    public IngestionService(String providerId, CollectionCatalog collections, EmbeddingExecutor embeddings,
                            VectorStore vectors, LexicalIndex lexicalIndex, IngestionCheckpointStore checkpoints,
                            Clock clock, MediaProcessingService mediaProcessing, SegmentManifestStore manifests,
                            AssetLifecycleStore lifecycle, AssetIngestionLeaseStore leases) {
        if (providerId == null || providerId.isBlank()) throw new IllegalArgumentException("providerId must not be blank");
        this.providerId = providerId;
        this.collections = Objects.requireNonNull(collections, "collections");
        this.embeddings = Objects.requireNonNull(embeddings, "embeddings");
        this.mediaProcessing = Objects.requireNonNull(mediaProcessing, "mediaProcessing");
        this.vectors = Objects.requireNonNull(vectors, "vectors");
        this.lexicalIndex = lexicalIndex;
        this.checkpoints = Objects.requireNonNull(checkpoints, "checkpoints");
        this.manifests = manifests;
        this.lifecycle = lifecycle;
        this.leases = leases;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Ingests with {@link Options#defaults()}. */
    public Report ingest(String collectionId, MediaSource source) throws IOException {
        return ingest(collectionId, source, Options.defaults());
    }

    /**
     * Runs one ingestion pass.
     *
     * @throws CollectionNotFoundException if the collection does not exist
     * @throws IllegalStateException       if the same collection and source is already being ingested here
     * @throws IOException                 if source discovery itself fails; no reconciliation happens then
     */
    public Report ingest(String collectionId, MediaSource source, Options options) throws IOException {
        Objects.requireNonNull(collectionId, "collectionId");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        CollectionDescriptor collection = collections.find(collectionId)
                .orElseThrow(() -> new CollectionNotFoundException(collectionId));
        String lockKey = collectionId + '\u0000' + source.id();
        if (!running.add(lockKey)) {
            throw new IllegalStateException("Source " + source.id() + " is already being ingested into " + collectionId);
        }
        try {
            return run(collection, source, options);
        } finally {
            running.remove(lockKey);
        }
    }

    private Report run(CollectionDescriptor collection, MediaSource source, Options options) throws IOException {
        Counters counters = new Counters();
        Map<String, List<IngestionCheckpoint>> existing = new HashMap<>();
        for (IngestionCheckpoint checkpoint : checkpoints.listByCollection(collection.id())) {
            if (checkpoint.sourceId().equals(source.id())) {
                existing.computeIfAbsent(checkpoint.sourceKey(), ignored -> new ArrayList<>()).add(checkpoint);
            }
        }

        Set<String> seenKeys = new HashSet<>();
        Set<String> observedCursors = new HashSet<>();
        String cursor = null;
        boolean cancelled = false;
        do {
            if (isCancelled(options)) { cancelled = true; break; }
            SourcePage page = source.list(new SourcePageRequest(cursor, options.pageSize()));
            if (page.nextCursor() != null && !observedCursors.add(page.nextCursor())) {
                throw new IOException("MediaSource " + source.id()
                        + " repeated a pagination cursor; refusing an incomplete listing");
            }
            for (SourceObject object : page.items()) {
                if (isCancelled(options)) { cancelled = true; break; }
                if (!seenKeys.add(object.sourceKey())) {
                    throw new IOException("MediaSource " + source.id()
                            + " returned duplicate source key: " + object.sourceKey());
                }
                counters.discovered++;
                processObject(collection, source, object, existing.getOrDefault(object.sourceKey(), List.of()),
                        options, counters);
                options.progress().accept(counters.progress());
            }
            cursor = page.nextCursor();
        } while (cursor != null && !cancelled);

        boolean complete = !cancelled;
        if (complete) {
            reconcileDeletions(collection, source, existing, seenKeys, counters);
            options.progress().accept(counters.progress());
        }
        return counters.report(complete, cancelled);
    }

    private void processObject(CollectionDescriptor collection, MediaSource source, SourceObject object,
                               List<IngestionCheckpoint> previous, Options options, Counters counters) {
        if (!collection.definition().indexedModalities().contains(object.mediaType())) {
            counters.skippedUnsupported++;
            return;
        }
        IngestionCheckpoint checkpoint = null;
        try {
            byte[] data = null;
            SourceVersion version = object.version();
            if (version == null) {
                version = deriveVersion(object);
                if (version == null) {
                    data = readBounded(source, object, options.maxObjectBytes());
                    version = new SourceVersion(SourceVersionKind.CONTENT_FINGERPRINT, sha256(data));
                }
            }
            IngestionCheckpoint known = find(previous, version);
            if (known != null && known.status() == IngestionCheckpointStatus.COMPLETED
                    && isMostRecent(known, previous)) {
                counters.unchanged++;
                return;
            }
            String assetId = assetId(collection.id(), source.id(), object.sourceKey());
            AssetIngestionLeaseGuard lease = AssetIngestionLeaseGuard.acquire(leases, collection.id(), assetId, clock);
            if (lease == null) {
                counters.contended++;
                return;
            }
            try (lease) {
                checkpoint = acquire(collection, source, object, version, known);
                if (checkpoint == null) {
                    counters.contended++;
                    return;
                }
                if (data == null) data = readBounded(source, object, options.maxObjectBytes());
                ProcessedMedia processed = mediaProcessing.process(object, data);
                BinaryContent content = processed.content();
                Map<String, String> assetMetadata = new LinkedHashMap<>(object.metadata());
                assetMetadata.putAll(processed.metadata());
                Map<String, String> provenance = new LinkedHashMap<>(Map.of("sourceId", source.id(),
                        "sourceKey", object.sourceKey(), "sourceVersion", version.kind() + ":" + version.value()));
                mediaProcessing.processorId(object.mediaType()).ifPresent(id -> provenance.put("processor", id));
                Asset asset = assetFor(collection, source, object, assetMetadata);
                lease.renew();
                long generation = AssetLifecycleCoordinator.activate(lifecycle, asset, clock);
                EmbeddingVector vector = embed(collection, content);
                Map<String, String> indexedMetadata = generation < 0 ? provenance
                        : ai.andalus.pinisi.api.AssetLifecycleMetadata.withGeneration(provenance, generation);
                indexedMetadata = AssetIngestionLeaseMetadata.withFencingToken(indexedMetadata, lease.fencingToken());
                String vectorId = asset.id() + "#asset" + (generation < 0 ? "" : "#g" + generation)
                        + (lease.fencingToken() < 0 ? "" : "#f" + lease.fencingToken());
                lease.renew();
                vectors.upsert(collection, new VectorRecord(vectorId, asset, vector, indexedMetadata));
                removeSupersededRecords(collection, asset, lease.fencingToken());
                lease.renew();
                checkpoint = advance(checkpoint, IngestionCheckpointStatus.COMPLETED, STAGE_INDEXED, null);
                counters.indexed++;
                retireSuperseded(previous, checkpoint.id(), lease);
            }
        } catch (IOException | RuntimeException failure) {
            counters.failed++;
            counters.recordFailure(object.sourceKey(), failure);
            if (checkpoint != null) {
                try {
                    advance(checkpoint, IngestionCheckpointStatus.FAILED, STAGE_FAILED, describe(failure));
                } catch (RuntimeException ignored) {
                    // Losing the FAILED marker leaves IN_PROGRESS, which the next run resumes anyway.
                }
            }
        }
    }
    /**
     * Fenced writes use a new record id per fencing token, so the previous version's record is not overwritten. Retrieval already
     * hides it; this removes it so the index does not grow with every change. The new record is already written and visible, so a
     * failure here only leaves garbage and must not fail the object.
     */
    private void removeSupersededRecords(CollectionDescriptor collection, Asset asset, long fencingToken) {
        if (fencingToken < 0) return; // unfenced: the same id was just overwritten
        try {
            vectors.deleteSupersededByFencingToken(collection.id(), asset.id(), fencingToken);
        } catch (RuntimeException leftoversOnly) {
            // The hidden records stay until the next change of this asset or its removal.
        }
    }

    /** Creates or takes over the checkpoint for this version; null means another worker won the race. */
    private IngestionCheckpoint acquire(CollectionDescriptor collection, MediaSource source, SourceObject object,
                                        SourceVersion version, IngestionCheckpoint known) {
        Instant now = clock.instant();
        if (known == null) {
            IngestionCheckpoint created = new IngestionCheckpoint(checkpointId(collection.id(), source.id(),
                    object.sourceKey(), version), source.id(), collection.id(), object.sourceKey(), version,
                    STAGE_EMBED, null, IngestionCheckpointStatus.IN_PROGRESS, 0, now, null);
            return checkpoints.create(created) ? created : null;
        }
        IngestionCheckpoint resumed = new IngestionCheckpoint(known.id(), known.sourceId(), known.collectionId(),
                known.sourceKey(), known.sourceVersion(), STAGE_EMBED, known.cursor(),
                IngestionCheckpointStatus.IN_PROGRESS, known.revision() + 1,
                later(now, known.updatedAt()), null);
        return checkpoints.replace(known, resumed) ? resumed : null;
    }

    private IngestionCheckpoint advance(IngestionCheckpoint current, IngestionCheckpointStatus status,
                                        String stage, String failureMessage) {
        IngestionCheckpoint next = new IngestionCheckpoint(current.id(), current.sourceId(), current.collectionId(),
                current.sourceKey(), current.sourceVersion(), stage, current.cursor(), status,
                current.revision() + 1, later(clock.instant(), current.updatedAt()), failureMessage);
        if (!checkpoints.replace(current, next)) {
            throw new IllegalStateException("Checkpoint " + current.id() + " was modified by another worker");
        }
        return next;
    }

    /** Best effort: leftovers are harmless because {@link #isMostRecent} never trusts them. */
    private void retireSuperseded(List<IngestionCheckpoint> previous, String finishedId, AssetIngestionLeaseGuard lease) {
        for (IngestionCheckpoint old : previous) {
            if (old.id().equals(finishedId)) continue;
            try {
                lease.renew();
                checkpoints.delete(old);
            } catch (RuntimeException ignored) {
                // retried implicitly by the next run that reprocesses this key
            }
        }
    }

    /**
     * A COMPLETED checkpoint proves the index holds <em>that</em> version only if no other checkpoint
     * of the same key is as recent or newer. Otherwise the object may have changed and reverted while
     * a superseded checkpoint lingered, and the index would hold the other version's vector.
     */
    private static boolean isMostRecent(IngestionCheckpoint known, List<IngestionCheckpoint> previous) {
        for (IngestionCheckpoint other : previous) {
            if (!other.id().equals(known.id()) && !known.updatedAt().isAfter(other.updatedAt())) return false;
        }
        return true;
    }

    private void reconcileDeletions(CollectionDescriptor collection, MediaSource source,
                                    Map<String, List<IngestionCheckpoint>> existing, Set<String> seenKeys,
                                    Counters counters) {
        for (Map.Entry<String, List<IngestionCheckpoint>> entry : existing.entrySet()) {
            if (seenKeys.contains(entry.getKey())) continue;
            String assetId = assetId(collection.id(), source.id(), entry.getKey());
            AssetIngestionLeaseGuard lease = AssetIngestionLeaseGuard.acquire(leases, collection.id(), assetId, clock);
            if (lease == null) { counters.contended++; continue; }
            try (lease) {
                lease.renew();
                AssetLifecycleCoordinator.tombstone(lifecycle, collection.id(), assetId, source.id(), entry.getKey(), clock);
                lease.renew();
                vectors.deleteAsset(collection.id(), assetId);
                if (lexicalIndex != null) { lease.renew(); lexicalIndex.deleteAsset(collection.id(), assetId); }
                if (manifests != null) { lease.renew(); manifests.deleteAsset(collection.id(), assetId); }
                List<IngestionCheckpoint> currentCheckpoints = checkpoints.listByCollection(collection.id()).stream()
                        .filter(checkpoint -> checkpoint.sourceId().equals(source.id())
                                && checkpoint.sourceKey().equals(entry.getKey()))
                        .toList();
                lease.renew();
                for (IngestionCheckpoint checkpoint : currentCheckpoints) {
                    lease.renew();
                    checkpoints.delete(checkpoint);
                }
                counters.removed++;
            } catch (RuntimeException failure) {
                counters.failed++;
                counters.recordFailure(entry.getKey(), failure);
            }
        }
    }
    private EmbeddingVector embed(CollectionDescriptor collection, BinaryContent content) {
        EmbeddingRequest request = new EmbeddingRequest(List.of(new EmbeddingInput("object", content)),
                collection.definition().embeddingSpace().id(), Map.of());
        return embeddings.embed(providerId, request).results().getFirst().embedding();
    }

    private static byte[] readBounded(MediaSource source, SourceObject object, long maxBytes) throws IOException {
        if (object.sizeBytes() != null && object.sizeBytes() > maxBytes) {
            throw new IOException("Object is " + object.sizeBytes() + " bytes, over the " + maxBytes + " byte limit");
        }
        try (InputStream input = source.open(object.sourceKey())) {
            byte[] data = input.readNBytes((int) maxBytes + 1);
            if (data.length > maxBytes) throw new IOException("Object exceeds the " + maxBytes + " byte limit");
            return data;
        }
    }

    /** Version from metadata alone, or null when only a content fingerprint can identify the revision. */
    private static SourceVersion deriveVersion(SourceObject object) {
        if (object.lastModified() != null && object.sizeBytes() != null) {
            return new SourceVersion(SourceVersionKind.LAST_MODIFIED,
                    object.lastModified().toEpochMilli() + ":" + object.sizeBytes());
        }
        return null;
    }

    private static IngestionCheckpoint find(List<IngestionCheckpoint> previous, SourceVersion version) {
        for (IngestionCheckpoint checkpoint : previous) {
            if (checkpoint.sourceVersion().equals(version)) return checkpoint;
        }
        return null;
    }

    private Asset assetFor(CollectionDescriptor collection, MediaSource source, SourceObject object,
                           Map<String, String> metadata) {
        URI uri = object.uri();
        if (uri == null) {
            try {
                uri = new URI("pinisi-source", source.id() + ":" + object.sourceKey(), null);
            } catch (java.net.URISyntaxException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        return new Asset(assetId(collection.id(), source.id(), object.sourceKey()), collection.id(), source.id(),
                object.sourceKey(), object.mediaType(), uri, metadata);
    }

    /** Stable across runs and processes; the same id a connector would derive for the same key. */
    static String assetId(String collectionId, String sourceId, String sourceKey) {
        return sha256((collectionId + '\u0000' + sourceId + '\u0000' + sourceKey).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Deterministic for collection, source, key and version so retries converge. */
    static String checkpointId(String collectionId, String sourceId, String sourceKey, SourceVersion version) {
        return sha256((collectionId + '\u0000' + sourceId + '\u0000' + sourceKey + '\u0000'
                + version.kind() + '\u0000' + version.value()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Instant later(Instant candidate, Instant floor) {
        return candidate.isBefore(floor) ? floor : candidate;
    }

    private static boolean isCancelled(Options options) {
        return options.cancelled().getAsBoolean() || Thread.currentThread().isInterrupted();
    }

    private static String describe(Throwable failure) {
        if (failure instanceof MediaProcessingException rejected) {
            String text = rejected.reason() + ": " + rejected.getMessage();
            return text.length() > 500 ? text.substring(0, 500) : text;
        }
        String message = failure.getMessage();
        String text = failure.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
        return text.length() > 500 ? text.substring(0, 500) : text;
    }

    /**
     * @param pageSize       source discovery page size
     * @param maxObjectBytes per-object read bound; larger objects fail instead of being truncated
     * @param cancelled      polled between objects and pages; an in-flight object always completes
     * @param progress       called after each object with cumulative counts, on the calling thread
     */
    public record Options(int pageSize, long maxObjectBytes, BooleanSupplier cancelled, Consumer<Progress> progress) {
        public Options {
            if (pageSize < 1 || pageSize > 10_000) throw new IllegalArgumentException("pageSize must be between 1 and 10000");
            if (maxObjectBytes < 1 || maxObjectBytes >= Integer.MAX_VALUE - 8) {
                throw new IllegalArgumentException("maxObjectBytes must be positive and below 2 GiB");
            }
            Objects.requireNonNull(cancelled, "cancelled");
            Objects.requireNonNull(progress, "progress");
        }

        public static Options defaults() {
            return new Options(500, 64L * 1024 * 1024, () -> false, ignored -> { });
        }

        public Options withPageSize(int value) { return new Options(value, maxObjectBytes, cancelled, progress); }
        public Options withMaxObjectBytes(long value) { return new Options(pageSize, value, cancelled, progress); }
        public Options withCancellation(BooleanSupplier value) { return new Options(pageSize, maxObjectBytes, value, progress); }
        public Options withProgress(Consumer<Progress> value) { return new Options(pageSize, maxObjectBytes, cancelled, value); }
    }

    /** Cumulative counts for the current run. */
    public record Progress(long discovered, long indexed, long unchanged, long failed, long removed) { }

    /** One object that could not be processed or removed. */
    public record Failure(String sourceKey, String message) { }

    /**
     * Outcome of one run.
     *
     * @param complete true only when the whole source listing was consumed; reconciliation ran only then
     * @param failures first {@value #RECORDED} failures; {@code failed} is the true total
     */
    public record Report(long discovered, long indexed, long unchanged, long skippedUnsupported, long contended,
                         long removed, long failed, List<Failure> failures, boolean complete, boolean cancelled) {
        static final int RECORDED = MAX_RECORDED_FAILURES;
        public Report {
            failures = List.copyOf(failures);
        }
        /** True only when the whole source was listed, nothing failed and nothing was skipped because another writer held it. */
        public boolean succeeded() { return complete && failed == 0 && contended == 0; }
    }

    private static final class Counters {
        long discovered, indexed, unchanged, skippedUnsupported, contended, removed, failed;
        final List<Failure> failures = new ArrayList<>();

        void recordFailure(String key, Throwable failure) {
            if (failures.size() < MAX_RECORDED_FAILURES) failures.add(new Failure(key, describe(failure)));
        }
        Progress progress() { return new Progress(discovered, indexed, unchanged, failed, removed); }
        Report report(boolean complete, boolean cancelled) {
            return new Report(discovered, indexed, unchanged, skippedUnsupported, contended, removed, failed,
                    failures, complete, cancelled);
        }
    }
}
