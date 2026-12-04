package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.AssetLifecycleStore;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import ai.andalus.pinisi.spi.EmbeddingExecutor;
import ai.andalus.pinisi.spi.IngestionCheckpointStore;
import ai.andalus.pinisi.spi.LexicalIndex;
import ai.andalus.pinisi.spi.MediaSource;
import ai.andalus.pinisi.spi.SegmentManifestStore;
import ai.andalus.pinisi.spi.VectorStore;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;

/**
 * Connects streaming segment extraction to embeddings and versioned index generations.
 * Pending IDs are persisted before index writes. A complete pass promotes the pending
 * generation, then idempotently deletes the previous generation's records.
 *
 * <p>During a build, ordinary queries may see both active and pending records. Promotion
 * and retirement are recoverable, but this is not a cross-index atomic read snapshot;
 * strict visibility requires retrieval-side manifest filtering.</p>
 */
public final class SegmentIngestionService {
    private static final String PROCESSING = "segment-processing";
    private static final String INDEXED = "segment-indexed";
    private static final String COMPLETED = "segments-completed";
    private static final String FAILED = "segments-failed";
    private static final int MAX_CAS_ATTEMPTS = 64;
    private final String providerId;
    private final EmbeddingExecutor embeddings;
    private final SegmentProcessingService processing;
    private final VectorStore vectors;
    private final LexicalIndex lexical;
    private final IngestionCheckpointStore checkpoints;
    private final SegmentManifestStore manifests;
    private final AssetLifecycleStore lifecycle;
    private final AssetIngestionLeaseStore leases;
    private final Clock clock;

    /** Compatibility constructor for tests/embedded use; production must inject a durable manifest store. */
    @Deprecated(forRemoval = false)
    public SegmentIngestionService(String providerId, EmbeddingExecutor embeddings, SegmentProcessingService processing,
            VectorStore vectors, LexicalIndex lexical, IngestionCheckpointStore checkpoints, Clock clock) {
        this(providerId, embeddings, processing, vectors, lexical, checkpoints, new InMemorySegmentManifestStore(), null, clock);
    }

    public SegmentIngestionService(String providerId, EmbeddingExecutor embeddings, SegmentProcessingService processing,
            VectorStore vectors, LexicalIndex lexical, IngestionCheckpointStore checkpoints,
            SegmentManifestStore manifests, Clock clock) {
        this(providerId, embeddings, processing, vectors, lexical, checkpoints, manifests, null, null, clock);
    }
    /** Full configuration with optional durable asset lifecycle fencing. */
    public SegmentIngestionService(String providerId, EmbeddingExecutor embeddings, SegmentProcessingService processing,
            VectorStore vectors, LexicalIndex lexical, IngestionCheckpointStore checkpoints,
            SegmentManifestStore manifests, AssetLifecycleStore lifecycle, Clock clock) {
        this(providerId, embeddings, processing, vectors, lexical, checkpoints, manifests, lifecycle, null, clock);
    }

    /** Full configuration with optional per-asset writer coordination. */
    public SegmentIngestionService(String providerId, EmbeddingExecutor embeddings, SegmentProcessingService processing,
            VectorStore vectors, LexicalIndex lexical, IngestionCheckpointStore checkpoints,
            SegmentManifestStore manifests, AssetLifecycleStore lifecycle, AssetIngestionLeaseStore leases, Clock clock) {
        if (providerId == null || providerId.isBlank()) throw new IllegalArgumentException("providerId must not be blank");
        this.providerId = providerId;
        this.embeddings = Objects.requireNonNull(embeddings, "embeddings");
        this.processing = Objects.requireNonNull(processing, "processing");
        this.vectors = Objects.requireNonNull(vectors, "vectors");
        this.lexical = lexical;
        this.checkpoints = Objects.requireNonNull(checkpoints, "checkpoints");
        this.manifests = Objects.requireNonNull(manifests, "manifests");
        this.lifecycle = lifecycle;
        this.leases = leases;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public Result ingest(CollectionDescriptor collection, MediaSource source, SourceObject object,
            Asset asset, SourceVersion version, Options options) throws IOException {
        Objects.requireNonNull(collection); Objects.requireNonNull(source); Objects.requireNonNull(object);
        Objects.requireNonNull(asset); Objects.requireNonNull(version); Objects.requireNonNull(options);
        validateIdentity(collection, source, object, asset, version);
        try (AssetIngestionLeaseGuard lease = AssetIngestionLeaseGuard.acquire(
                leases, collection.id(), asset.id(), clock)) {
            if (lease == null) return new Result(
                    segmentCheckpointId(collection.id(), source.id(), object.sourceKey(), version),
                    0, false, true);
            return ingestClaimed(collection, source, object, asset, version, options, lease);
        }
    }

    private Result ingestClaimed(CollectionDescriptor collection, MediaSource source, SourceObject object,
            Asset asset, SourceVersion version, Options options, AssetIngestionLeaseGuard lease) throws IOException {
        String checkpointId = segmentCheckpointId(collection.id(), source.id(), object.sourceKey(), version);
        lease.renew();
        boolean reactivated = lifecycle != null && lifecycle.find(collection.id(), asset.id())
                .map(state -> state.status() == AssetLifecycleStatus.TOMBSTONED).orElse(false);
        long lifecycleGeneration = AssetLifecycleCoordinator.activate(lifecycle, asset, clock);
        ManifestStart start = beginGeneration(collection, asset, version, reactivated);
        if (start.contended) return new Result(checkpointId, 0, false, true);
        if (start.alreadyActive) {
            cleanupRetiring(collection.id(), asset.id());
            completeCheckpointIfPresent(checkpointId);
            return new Result(checkpointId, 0, true, false);
        }

        IngestionCheckpoint checkpoint = acquire(checkpointId, source, collection, object, version);
        if (checkpoint == null) {
            IngestionCheckpoint known = checkpoints.find(checkpointId).orElse(null);
            if (known != null && known.status() == IngestionCheckpointStatus.COMPLETED) {
                lease.renew();
                promoteAndRetire(collection, asset, version);
                return new Result(checkpointId, 0, true, false);
            }
            return new Result(checkpointId, 0, false, true);
        }

        IngestionCheckpoint[] current = {checkpoint};
        try {
            if (options.cancelled().getAsBoolean() || Thread.currentThread().isInterrupted())
                throw new CancellationException("Segment ingestion was cancelled");
            long emitted = processing.process(source, object, asset, options.maxInputBytes(),
                    options.maxSegments(), options.cancelled(), processed -> {
                        indexSegment(collection, asset, object, version, lifecycleGeneration, lease, processed);
                        current[0] = advance(current[0], IngestionCheckpointStatus.IN_PROGRESS,
                                INDEXED, processed.segment().qualifiedId(), null);
                    });
            lease.renew();
            promoteAndRetire(collection, asset, version);
            current[0] = advance(current[0], IngestionCheckpointStatus.COMPLETED,
                    COMPLETED, current[0].cursor(), null);
            return new Result(checkpointId, emitted, false, false);
        } catch (IOException | RuntimeException failure) {
            try {
                advance(current[0], IngestionCheckpointStatus.FAILED, FAILED, current[0].cursor(), describe(failure));
            } catch (RuntimeException checkpointFailure) { failure.addSuppressed(checkpointFailure); }
            throw failure;
        }
    }

    private void validateIdentity(CollectionDescriptor collection, MediaSource source, SourceObject object,
                                  Asset asset, SourceVersion version) {
        if (!asset.collectionId().equals(collection.id()) || !asset.sourceId().equals(source.id())
                || !asset.sourceKey().equals(object.sourceKey()) || asset.mediaType() != object.mediaType())
            throw new IllegalArgumentException("Asset, collection, source and source object identities must agree");
        if (object.version() != null && !object.version().equals(version))
            throw new IllegalArgumentException("Supplied source version does not match source object metadata");
        if (!collection.definition().indexedModalities().contains(asset.mediaType()))
            throw new IllegalArgumentException("Collection does not index asset modality " + asset.mediaType());
    }

    private ManifestStart beginGeneration(CollectionDescriptor collection, Asset asset, SourceVersion version,
                                           boolean reactivated) {
        cleanupRetiring(collection.id(), asset.id());
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            SegmentManifest current = manifests.find(collection.id(), asset.id()).orElse(null);
            if (current == null) {
                SegmentManifest created = new SegmentManifest(collection.id(), asset.id(), asset.sourceId(),
                        asset.sourceKey(), 0, null, Set.of(), Set.of(), version, Set.of(), Set.of(),
                        Set.of(), Set.of(), clock.instant());
                if (manifests.create(created)) return new ManifestStart(false, false);
                continue;
            }
            if (!current.sourceId().equals(asset.sourceId()) || !current.sourceKey().equals(asset.sourceKey()))
                throw new IllegalStateException("Segment manifest identity does not match source asset");
            if (current.pendingVersion() != null)
                return current.pendingVersion().equals(version)
                        ? new ManifestStart(false, false) : new ManifestStart(false, true);
            if (!reactivated && version.equals(current.activeVersion())) return new ManifestStart(true, false);
            SegmentManifest next = copy(current, current.revision() + 1, current.activeVersion(),
                    current.activeVectorIds(), current.activeLexicalIds(), version, Set.of(), Set.of(),
                    current.retiringVectorIds(), current.retiringLexicalIds());
            if (manifests.replace(current, next)) return new ManifestStart(false, false);
        }
        throw new IllegalStateException("Could not acquire segment manifest for asset " + asset.id());
    }

    private void indexSegment(CollectionDescriptor collection, Asset asset, SourceObject object,
                              SourceVersion version, long lifecycleGeneration, AssetIngestionLeaseGuard lease,
                              ProcessedSegment processed) throws IOException {
        MediaSegment segment = processed.segment();
        EmbeddingContent content = processed.content();
        if (!embeddings.supportsPair(providerId, content.mediaType(), segment.mediaType()))
            throw new IOException("Embedding provider " + providerId + " does not support "
                    + content.mediaType() + "-to-" + segment.mediaType());
        lease.renew();
        String vectorId = vectorId(asset, segment, version, lifecycleGeneration, lease.fencingToken());
        String lexicalId = content instanceof TextContent && lexical != null
                ? lexicalId(asset, segment, version, lifecycleGeneration, lease.fencingToken()) : null;
        registerPendingIds(collection.id(), asset.id(), version, vectorId, lexicalId);
        EmbeddingRequest request = new EmbeddingRequest(
                List.of(new EmbeddingInput("segment", content, segment.metadata())),
                collection.definition().embeddingSpace().id(), Map.of());
        EmbeddingResponse response = embeddings.embed(providerId, request);
        if (response.results().size() != 1 || !response.results().getFirst().inputId().equals("segment"))
            throw new IOException("Embedding response must contain exactly the requested segment input");
        EmbeddingVector vector = response.results().getFirst().embedding();
        Map<String, String> provenance = provenance(asset, object, version, segment);
        Map<String, String> indexedMetadata = lifecycleGeneration < 0 ? provenance
                : AssetLifecycleMetadata.withGeneration(provenance, lifecycleGeneration);
        indexedMetadata = AssetIngestionLeaseMetadata.withFencingToken(indexedMetadata, lease.fencingToken());
        lease.renew();
        vectors.upsert(collection, new VectorRecord(vectorId, asset, segment, vector, indexedMetadata));
        if (lexicalId != null) {
            lease.renew();
            lexical.upsert(collection, new LexicalDocument(lexicalId, asset, segment,
                    ((TextContent) content).text(), merge(segment.metadata(), indexedMetadata)));
        }
    }

    private void registerPendingIds(String collectionId, String assetId, SourceVersion version,
                                    String vectorId, String lexicalId) {
        mutate(collectionId, assetId, current -> {
            if (!version.equals(current.pendingVersion()))
                throw new IllegalStateException("Segment generation is no longer pending for " + version);
            Set<String> vectorIds = new LinkedHashSet<>(current.pendingVectorIds());
            vectorIds.add(vectorId);
            Set<String> lexicalIds = new LinkedHashSet<>(current.pendingLexicalIds());
            if (lexicalId != null) lexicalIds.add(lexicalId);
            return copy(current, current.revision() + 1, current.activeVersion(), current.activeVectorIds(),
                    current.activeLexicalIds(), current.pendingVersion(), vectorIds, lexicalIds,
                    current.retiringVectorIds(), current.retiringLexicalIds());
        });
    }

    private void promoteAndRetire(CollectionDescriptor collection, Asset asset, SourceVersion version) {
        mutate(collection.id(), asset.id(), current -> {
            if (current.pendingVersion() == null && version.equals(current.activeVersion())) return current;
            if (!version.equals(current.pendingVersion()))
                throw new IllegalStateException("Cannot promote a generation that is not pending");
            Set<String> oldVectors = new LinkedHashSet<>(current.retiringVectorIds());
            oldVectors.addAll(current.activeVectorIds());
            Set<String> oldLexical = new LinkedHashSet<>(current.retiringLexicalIds());
            oldLexical.addAll(current.activeLexicalIds());
            return copy(current, current.revision() + 1, version, current.pendingVectorIds(),
                    current.pendingLexicalIds(), null, Set.of(), Set.of(), oldVectors, oldLexical);
        });
        cleanupRetiring(collection.id(), asset.id());
    }

    private void cleanupRetiring(String collectionId, String assetId) {
        SegmentManifest snapshot = manifests.find(collectionId, assetId).orElse(null);
        if (snapshot == null || !snapshot.hasRetiringRecords()) return;
        for (String id : snapshot.retiringVectorIds()) vectors.delete(collectionId, id);
        if (!snapshot.retiringLexicalIds().isEmpty()) {
            if (lexical == null) throw new IllegalStateException("A lexical index is required to retire old segment documents");
            for (String id : snapshot.retiringLexicalIds()) lexical.delete(collectionId, id);
        }
        mutate(collectionId, assetId, current -> {
            Set<String> remainingVectors = new LinkedHashSet<>(current.retiringVectorIds());
            remainingVectors.removeAll(snapshot.retiringVectorIds());
            Set<String> remainingLexical = new LinkedHashSet<>(current.retiringLexicalIds());
            remainingLexical.removeAll(snapshot.retiringLexicalIds());
            if (remainingVectors.equals(current.retiringVectorIds())
                    && remainingLexical.equals(current.retiringLexicalIds())) return current;
            return copy(current, current.revision() + 1, current.activeVersion(), current.activeVectorIds(),
                    current.activeLexicalIds(), current.pendingVersion(), current.pendingVectorIds(),
                    current.pendingLexicalIds(), remainingVectors, remainingLexical);
        });
    }

    private void completeCheckpointIfPresent(String id) {
        IngestionCheckpoint current = checkpoints.find(id).orElse(null);
        if (current != null && current.status() != IngestionCheckpointStatus.COMPLETED)
            advance(current, IngestionCheckpointStatus.COMPLETED, COMPLETED, current.cursor(), null);
    }

    private SegmentManifest mutate(String collectionId, String assetId,
                                   java.util.function.UnaryOperator<SegmentManifest> operation) {
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            SegmentManifest current = manifests.find(collectionId, assetId)
                    .orElseThrow(() -> new IllegalStateException("Missing segment manifest for asset " + assetId));
            SegmentManifest next = operation.apply(current);
            if (next == current || manifests.replace(current, next)) return next;
        }
        throw new IllegalStateException("Segment manifest changed too frequently for asset " + assetId);
    }

    private SegmentManifest copy(SegmentManifest c, long revision, SourceVersion activeVersion,
            Set<String> activeVectors, Set<String> activeLexical, SourceVersion pendingVersion,
            Set<String> pendingVectors, Set<String> pendingLexical,
            Set<String> retiringVectors, Set<String> retiringLexical) {
        Instant now = clock.instant();
        Instant updated = now.isBefore(c.updatedAt()) ? c.updatedAt().plusNanos(1) : now;
        return new SegmentManifest(c.collectionId(), c.assetId(), c.sourceId(), c.sourceKey(), revision,
                activeVersion, activeVectors, activeLexical, pendingVersion, pendingVectors, pendingLexical,
                retiringVectors, retiringLexical, updated);
    }

    private IngestionCheckpoint acquire(String id, MediaSource source, CollectionDescriptor collection,
                                        SourceObject object, SourceVersion version) {
        Instant now = clock.instant();
        IngestionCheckpoint known = checkpoints.find(id).orElse(null);
        if (known == null) {
            IngestionCheckpoint created = new IngestionCheckpoint(id, source.id(), collection.id(),
                    object.sourceKey(), version, PROCESSING, null, IngestionCheckpointStatus.IN_PROGRESS, 0, now, null);
            return checkpoints.create(created) ? created : null;
        }
        if (known.status() == IngestionCheckpointStatus.COMPLETED) return null;
        IngestionCheckpoint resumed = new IngestionCheckpoint(known.id(), known.sourceId(), known.collectionId(),
                known.sourceKey(), known.sourceVersion(), PROCESSING, known.cursor(),
                IngestionCheckpointStatus.IN_PROGRESS, known.revision() + 1, later(now, known.updatedAt()), null);
        return checkpoints.replace(known, resumed) ? resumed : null;
    }

    private IngestionCheckpoint advance(IngestionCheckpoint current, IngestionCheckpointStatus status,
                                        String stage, String cursor, String failure) {
        IngestionCheckpoint next = new IngestionCheckpoint(current.id(), current.sourceId(), current.collectionId(),
                current.sourceKey(), current.sourceVersion(), stage, cursor, status, current.revision() + 1,
                later(clock.instant(), current.updatedAt()), failure);
        if (!checkpoints.replace(current, next))
            throw new IllegalStateException("Checkpoint " + current.id() + " was modified by another worker");
        return next;
    }

    /** Keeps segment progress independent from the asset-level embedding checkpoint. */
    static String segmentCheckpointId(String collectionId, String sourceId, String sourceKey, SourceVersion version) {
        return digest("segment-ingestion\\u0000" +
                IngestionService.checkpointId(collectionId, sourceId, sourceKey, version));
    }

    static String vectorId(Asset asset, MediaSegment segment) {
        return asset.id() + "#segment#" + digest(segment.qualifiedId());
    }
    static String lexicalId(Asset asset, MediaSegment segment) {
        return asset.id() + "#lexical#" + digest(segment.qualifiedId());
    }
    static String vectorId(Asset asset, MediaSegment segment, SourceVersion version) {
        return vectorId(asset, segment, version, -1);
    }
    static String lexicalId(Asset asset, MediaSegment segment, SourceVersion version) {
        return lexicalId(asset, segment, version, -1);
    }
    static String vectorId(Asset asset, MediaSegment segment, SourceVersion version, long generation) {
        return vectorId(asset, segment, version, generation, -1);
    }
    static String vectorId(Asset asset, MediaSegment segment, SourceVersion version, long generation, long fencingToken) {
        return vectorId(asset, segment) + "#" + versionKey(version) + (generation < 0 ? "" : "#g" + generation)
                + (fencingToken < 0 ? "" : "#f" + fencingToken);
    }
    static String lexicalId(Asset asset, MediaSegment segment, SourceVersion version, long generation) {
        return lexicalId(asset, segment, version, generation, -1);
    }
    static String lexicalId(Asset asset, MediaSegment segment, SourceVersion version, long generation, long fencingToken) {
        return lexicalId(asset, segment) + "#" + versionKey(version) + (generation < 0 ? "" : "#g" + generation)
                + (fencingToken < 0 ? "" : "#f" + fencingToken);
    }
    private static String versionKey(SourceVersion version) { return digest(version.kind() + ":" + version.value()); }
    private static Map<String, String> provenance(Asset asset, SourceObject object, SourceVersion version, MediaSegment segment) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("sourceId", asset.sourceId()); values.put("sourceKey", object.sourceKey());
        values.put("sourceVersion", version.kind() + ":" + version.value());
        values.put("segmentId", segment.qualifiedId());
        return Map.copyOf(values);
    }
    private static Map<String, String> merge(Map<String, String> left, Map<String, String> right) {
        Map<String, String> merged = new LinkedHashMap<>(left); merged.putAll(right); return Map.copyOf(merged);
    }
    private static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static Instant later(Instant candidate, Instant floor) {
        return candidate.isBefore(floor) ? floor : candidate;
    }
    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        String value = failure.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
        return value.length() > 500 ? value.substring(0, 500) : value;
    }

    public record Options(long maxInputBytes, long maxSegments, java.util.function.BooleanSupplier cancelled) {
        public Options {
            if (maxInputBytes < 1) throw new IllegalArgumentException("maxInputBytes must be positive");
            if (maxSegments < 1) throw new IllegalArgumentException("maxSegments must be positive");
            Objects.requireNonNull(cancelled, "cancelled");
        }
        public static Options defaults() { return new Options(512L * 1024 * 1024, 100_000, () -> false); }
    }
    public record Result(String checkpointId, long indexedSegments, boolean unchanged, boolean contended) { }
    private record ManifestStart(boolean alreadyActive, boolean contended) { }
}