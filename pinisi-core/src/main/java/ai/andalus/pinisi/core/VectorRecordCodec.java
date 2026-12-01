package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Binary encoding of {@link VectorRecord} for the {@link FileVectorStore} log. Every length is
 * validated on decode, so a damaged entry that slipped past its checksum cannot trigger a huge allocation.
 */
final class VectorRecordCodec {
    private static final int MAX_STRING_BYTES = 16 * 1024 * 1024;
    private static final int MAX_MAP_ENTRIES = 100_000;
    private static final int MAX_DIMENSIONS = 1 << 20;

    private VectorRecordCodec() { }

    static void write(DataOutputStream out, VectorRecord record) throws IOException {
        writeString(out, record.id());
        writeAsset(out, record.asset());
        out.writeBoolean(record.segment().isPresent());
        if (record.segment().isPresent()) writeSegment(out, record.segment().get());
        writeEmbedding(out, record.embedding());
        writeMap(out, record.metadata());
    }

    static VectorRecord read(DataInputStream in) throws IOException {
        String id = readString(in);
        Asset asset = readAsset(in);
        Optional<MediaSegment> segment = in.readBoolean() ? Optional.of(readSegment(in)) : Optional.empty();
        EmbeddingVector embedding = readEmbedding(in);
        return new VectorRecord(id, asset, segment, embedding, readMap(in));
    }

    static byte[] encodeString(String value) throws IOException {
        var bytes = new ByteArrayOutputStream();
        writeString(new DataOutputStream(bytes), value);
        return bytes.toByteArray();
    }

    static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static String readString(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > MAX_STRING_BYTES) throw new IOException("Invalid string length " + length);
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeMap(DataOutputStream out, Map<String, String> map) throws IOException {
        out.writeInt(map.size());
        for (Map.Entry<String, String> entry : map.entrySet()) {
            writeString(out, entry.getKey());
            writeString(out, entry.getValue());
        }
    }

    private static Map<String, String> readMap(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > MAX_MAP_ENTRIES) throw new IOException("Invalid map size " + size);
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) map.put(readString(in), readString(in));
        return map;
    }

    private static void writeAsset(DataOutputStream out, Asset asset) throws IOException {
        writeString(out, asset.id());
        writeString(out, asset.collectionId());
        writeString(out, asset.sourceId());
        writeString(out, asset.sourceKey());
        writeString(out, asset.mediaType().name());
        writeString(out, asset.uri().toString());
        writeMap(out, asset.metadata());
    }

    private static Asset readAsset(DataInputStream in) throws IOException {
        return new Asset(readString(in), readString(in), readString(in), readString(in),
                MediaType.valueOf(readString(in)), URI.create(readString(in)), readMap(in));
    }

    private static void writeSegment(DataOutputStream out, MediaSegment segment) throws IOException {
        writeString(out, segment.id());
        writeString(out, segment.assetId());
        writeString(out, segment.mediaType().name());
        switch (segment.position()) {
            case TimeRangePosition time -> {
                out.writeByte(1);
                out.writeLong(time.startMillis());
                out.writeLong(time.endMillis());
            }
            case OrdinalRangePosition ordinal -> {
                out.writeByte(2);
                writeString(out, ordinal.unit().name());
                out.writeLong(ordinal.start());
                out.writeLong(ordinal.end());
            }
        }
        writeMap(out, segment.metadata());
    }

    private static MediaSegment readSegment(DataInputStream in) throws IOException {
        String id = readString(in), assetId = readString(in);
        MediaType type = MediaType.valueOf(readString(in));
        SegmentPosition position = switch (in.readByte()) {
            case 1 -> new TimeRangePosition(in.readLong(), in.readLong());
            case 2 -> new OrdinalRangePosition(OrdinalRangePosition.Unit.valueOf(readString(in)), in.readLong(), in.readLong());
            default -> throw new IOException("Unknown segment position type");
        };
        return new MediaSegment(id, assetId, type, position, readMap(in));
    }

    private static void writeEmbedding(DataOutputStream out, EmbeddingVector vector) throws IOException {
        EmbeddingSpace space = vector.space();
        writeString(out, space.id());
        writeString(out, space.provider());
        writeString(out, space.model());
        writeString(out, space.revision());
        out.writeInt(space.dimensions());
        writeString(out, space.metric());
        writeString(out, vector.modality().name());
        float[] values = vector.values();
        out.writeInt(values.length);
        for (float value : values) out.writeFloat(value);
    }

    private static EmbeddingVector readEmbedding(DataInputStream in) throws IOException {
        EmbeddingSpace space = new EmbeddingSpace(readString(in), readString(in), readString(in), readString(in),
                in.readInt(), readString(in));
        MediaType modality = MediaType.valueOf(readString(in));
        int length = in.readInt();
        if (length < 0 || length > MAX_DIMENSIONS) throw new IOException("Invalid vector length " + length);
        float[] values = new float[length];
        for (int i = 0; i < length; i++) values[i] = in.readFloat();
        return new EmbeddingVector(space, modality, values);
    }

    static DataInputStream input(byte[] bytes, int offset) {
        return new DataInputStream(new ByteArrayInputStream(bytes, offset, bytes.length - offset));
    }
}
