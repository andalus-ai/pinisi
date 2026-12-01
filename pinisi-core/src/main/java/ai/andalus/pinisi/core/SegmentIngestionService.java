package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.EmbeddingExecutor;
import ai.andalus.pinisi.spi.IngestionCheckpointStore;
import ai.andalus.pinisi.spi.LexicalIndex;
import ai.andalus.pinisi.spi.MediaSource;
import ai.andalus.pinisi.spi.VectorStore;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;

/**
 * Connects streaming segment extraction to embedding and index persistence.
 *
 * <p>Each segment is embedded and upserted synchronously before its checkpoint cursor advances.
 * Replaying an incomplete source version is safe because vector and lexical IDs are deterministic.
 * The processor remains unaware of embedding providers and index implementations.</p>
 *
 * <p>This first version does not yet reconcile segment IDs removed by a changed source version.
 * Callers should use stable segment IDs; a durable segment-manifest/replacement contract is a
 * separate follow-up before changed-version replacement can be considered fully reconciled.</p>
 */
public final class SegmentIngestionService {
    private static final String STAGE_PROCESSING = "segment-processing";
    private static final String STAGE_INDEXED = "segment-indexed";
    private static final String STAGE_COMPLETED = "segments-completed";
    private static final String STAGE_FAILED = "segments-failed";

    private final String providerId;
    private final EmbeddingExecutor embeddings;
    private final SegmentProcessingService processing;
    private final VectorStore vectors;
    private final LexicalIndex lexical;
    private final IngestionCheckpointStore checkpoints;
    private final Clock clock;

    public SegmentIngestionService(String providerId, EmbeddingExecutor embeddings,
                                   SegmentProcessingService processing, VectorStore vectors,
                                   LexicalIndex lexical, IngestionCheckpointStore checkpoints,
                                   Clock clock) {
        if (providerId == null || providerId.isBlank()) throw new IllegalArgumentException("providerId must not be blank");
        this.providerId = providerId;
        this.embeddings = Objects.requireNonNull(embeddings, "embeddings");
        this.processing = Objects.requireNonNull(processing, "processing");
        this.vectors = Objects.requireNonNull(vectors, "vectors");
        this.lexical = lexical;
        this.checkpoints = Objects.requireNonNull(checkpoints, "checkpoints");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public Result ingest(CollectionDescriptor collection, MediaSource source, SourceObject object,
                         Asset asset, SourceVersion version, Options options) throws IOException {
        Objects.requireNonNull(collection, "collection");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(object, "object");
        Objects.requireNonNull(asset, "asset");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(options, "options");
        if (!asset.collectionId().equals(collection.id())
                || !asset.sourceId().equals(source.id())
                || !asset.sourceKey().equals(object.sourceKey())
                || asset.mediaType() != object.mediaType()) {
            throw new IllegalArgumentException("Asset, collection, source and source object identities must agree");
        }
        if (object.version() != null && !object.version().equals(version)) {
            throw new IllegalArgumentException("Supplied source version does not match source object metadata");
        }
        if (!collection.definition().indexedModalities().contains(asset.mediaType())) {
            throw new IllegalArgumentException("Collection does not index asset modality " + asset.mediaType());
        }

        String checkpointId = IngestionService.checkpointId(collection.id(), source.id(), object.sourceKey(), version);
        IngestionCheckpoint checkpoint = acquire(checkpointId, collection, source, object, version);
        if (checkpoint == null) {
            IngestionCheckpoint existing = checkpoints.find(checkpointId).orElse(null);
            return existing != null && existing.status() == IngestionCheckpointStatus.COMPLETED
                    ? new Result(checkpointId, 0, true, false)
                    : new Result(checkpointId, 0, false, true);
        }

        IngestionCheckpoint[] current = {checkpoint};
        try {
            if (options.cancelled().getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw new CancellationException("Segment ingestion was cancelled");
            }
            long emitted = processing.process(source, object, asset, options.maxInputBytes(),
                    options.maxSegments(), options.cancelled(), processed -> {
                        indexSegment(collection, asset, object, version, processed);
                        current[0] = advance(current[0], IngestionCheckpointStatus.IN_PROGRESS,
                                STAGE_INDEXED, processed.segment().qualifiedId(), null);
                    });
            current[0] = advance(current[0], IngestionCheckpointStatus.COMPLETED,
                    STAGE_COMPLETED, current[0].cursor(), null);
            return new Result(checkpointId, emitted, false);
        } catch (IOException | RuntimeException failure) {
            try {
                advance(current[0], IngestionCheckpointStatus.FAILED, STAGE_FAILED,
                        current[0].cursor(), describe(failure));
            } catch (RuntimeException checkpointFailure) {
                failure.addSuppressed(checkpointFailure);
            }
            throw failure;
        }
    }

    private IngestionCheckpoint acquire(String id, CollectionDescriptor collection, MediaSource source,
                                        SourceObject object, SourceVersion version) {
        Instant now = clock.instant();
        IngestionCheckpoint known = checkpoints.find(id).orElse(null);
        if (known == null) {
            IngestionCheckpoint created = new IngestionCheckpoint(id, source.id(), collection.id(),
                    object.sourceKey(), version, STAGE_PROCESSING, null,
                    IngestionCheckpointStatus.IN_PROGRESS, 0, now, null);
            return checkpoints.create(created) ? created : null;
        }
        if (known.status() == IngestionCheckpointStatus.COMPLETED) return null;
        IngestionCheckpoint resumed = new IngestionCheckpoint(known.id(), known.sourceId(), known.collectionId(),
                known.sourceKey(), known.sourceVersion(), STAGE_PROCESSING, known.cursor(),
                IngestionCheckpointStatus.IN_PROGRESS, known.revision() + 1,
                later(now, known.updatedAt()), null);
        return checkpoints.replace(known, resumed) ? resumed : null;
    }

    private void indexSegment(CollectionDescriptor collection, Asset asset, SourceObject object,
                              SourceVersion version, ProcessedSegment processed) throws IOException {
        MediaSegment segment = processed.segment();
        EmbeddingContent content = processed.content();
        if (!embeddings.supportsPair(providerId, content.mediaType(), segment.mediaType())) {
            throw new IOException("Embedding provider " + providerId + " does not support "
                    + content.mediaType() + "-to-" + segment.mediaType());
        }
        EmbeddingRequest request = new EmbeddingRequest(
                List.of(new EmbeddingInput("segment", content, segment.metadata())),
                collection.definition().embeddingSpace().id(), Map.of());
        EmbeddingResponse response = embeddings.embed(providerId, request);
        if (response.results().size() != 1 || !response.results().getFirst().inputId().equals("segment")) {
            throw new IOException("Embedding response must contain exactly the requested segment input");
        }
        EmbeddingVector vector = response.results().stream()
                .filter(result -> result.inputId().equals("segment"))
                .map(EmbeddingResult::embedding).findFirst()
                .orElseThrow(() -> new IOException("Embedding response omitted input id 'segment'"));
        Map<String, String> provenance = provenance(asset, object, version, segment);
        vectors.upsert(collection, new VectorRecord(vectorId(asset, segment), asset, segment, vector, provenance));
        if (lexical != null && content instanceof TextContent text) {
            lexical.upsert(collection, new LexicalDocument(lexicalId(asset, segment), asset, segment,
                    text.text(), merge(segment.metadata(), provenance)));
        }
    }

    private IngestionCheckpoint advance(IngestionCheckpoint current, IngestionCheckpointStatus status,
                                        String stage, String cursor, String failure) {
        IngestionCheckpoint next = new IngestionCheckpoint(current.id(), current.sourceId(), current.collectionId(),
                current.sourceKey(), current.sourceVersion(), stage, cursor, status,
                current.revision() + 1, later(clock.instant(), current.updatedAt()), failure);
        if (!checkpoints.replace(current, next)) {
            throw new IllegalStateException("Checkpoint " + current.id() + " was modified by another worker");
        }
        return next;
    }

    static String vectorId(Asset asset, MediaSegment segment) {
        return asset.id() + "#segment#" + digest(segment.qualifiedId());
    }

    static String lexicalId(Asset asset, MediaSegment segment) {
        return asset.id() + "#lexical#" + digest(segment.qualifiedId());
    }

    private static Map<String, String> provenance(Asset asset, SourceObject object, SourceVersion version, MediaSegment segment) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("sourceId", asset.sourceId());
        values.put("sourceKey", object.sourceKey());
        values.put("sourceVersion", version.kind() + ":" + version.value());
        values.put("segmentId", segment.qualifiedId());
        return Map.copyOf(values);
    }

    private static Map<String, String> merge(Map<String, String> left, Map<String, String> right) {
        Map<String, String> merged = new LinkedHashMap<>(left);
        merged.putAll(right);
        return Map.copyOf(merged);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Instant later(Instant candidate, Instant floor) {
        return candidate.isBefore(floor) ? floor : candidate;
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        String value = failure.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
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
}
