package ai.andalus.pinisi.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;

/**
 * Reserved metadata contract for the asset lifecycle generation carried by index records.
 */
public final class AssetLifecycleMetadata {
    public static final String GENERATION_KEY = "pinisi.lifecycle.generation";

    private AssetLifecycleMetadata() {
    }

    public static Map<String, String> withGeneration(Map<String, String> metadata, long generation) {
        if (generation < 0) {
            throw new IllegalArgumentException("generation must not be negative");
        }
        Map<String, String> copy = new LinkedHashMap<>(metadata == null ? Map.of() : metadata);
        copy.put(GENERATION_KEY, Long.toString(generation));
        return Map.copyOf(copy);
    }

    /** Empty means this is a legacy record written before lifecycle fencing was enabled. */
    public static OptionalLong generation(Map<String, String> metadata) {
        if (metadata == null || !metadata.containsKey(GENERATION_KEY)) {
            return OptionalLong.empty();
        }
        try {
            long value = Long.parseLong(metadata.get(GENERATION_KEY));
            if (value < 0) {
                throw new NumberFormatException("negative generation");
            }
            return OptionalLong.of(value);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid asset lifecycle generation metadata", invalid);
        }
    }
}
