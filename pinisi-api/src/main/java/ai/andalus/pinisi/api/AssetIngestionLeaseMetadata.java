package ai.andalus.pinisi.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Reserved metadata contract for per-asset ingestion fencing. */
public final class AssetIngestionLeaseMetadata {
    public static final String FENCING_TOKEN = "pinisi.ingestion.fencing-token";
    private AssetIngestionLeaseMetadata() { }

    public static Map<String, String> withFencingToken(Map<String, String> metadata, long token) {
        if (token < 0) return Map.copyOf(metadata);
        Map<String, String> result = new LinkedHashMap<>(metadata);
        result.put(FENCING_TOKEN, Long.toString(token));
        return Map.copyOf(result);
    }

    public static Optional<Long> fencingToken(Map<String, String> metadata) {
        String value = metadata.get(FENCING_TOKEN);
        if (value == null) return Optional.empty();
        try {
            long token = Long.parseLong(value);
            return token < 0 ? Optional.empty() : Optional.of(token);
        } catch (NumberFormatException invalid) {
            return Optional.empty();
        }
    }
}
