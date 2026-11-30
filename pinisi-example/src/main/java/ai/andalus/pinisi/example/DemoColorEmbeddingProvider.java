package ai.andalus.pinisi.example;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.MultimodalEmbeddingProvider;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * <b>Demonstration provider, not a real model.</b> It exists so the example runs with no model files.
 *
 * <p>An image embeds as its mean colour (R, G, B); a text query embeds as the colour it names
 * ("red", "teal", ...). Both live in one declared 3-dimensional cosine space, so text-to-image
 * retrieval genuinely works for colour words and for nothing else. Any other text is rejected
 * rather than silently embedded as noise. Real deployments register a provider backed by an
 * actual multimodal model, for example the optional {@code pinisi-provider-aljabr} adapter.</p>
 */
public final class DemoColorEmbeddingProvider implements MultimodalEmbeddingProvider {
    public static final String PROVIDER_ID = "demo-color";
    public static final EmbeddingSpace SPACE =
            new EmbeddingSpace("demo-color-rgb", PROVIDER_ID, "mean-rgb", "1", 3, "cosine");

    private static final Map<String, float[]> COLOURS = Map.of(
            "red", new float[]{1, 0, 0}, "green", new float[]{0, 1, 0}, "blue", new float[]{0, 0, 1},
            "yellow", new float[]{1, 1, 0}, "cyan", new float[]{0, 1, 1}, "magenta", new float[]{1, 0, 1},
            "white", new float[]{1, 1, 1}, "orange", new float[]{1, 0.5f, 0});

    @Override public String id() { return PROVIDER_ID; }

    @Override public EmbeddingCapabilities capabilities() {
        return new EmbeddingCapabilities(PROVIDER_ID, "mean-rgb", "1",
                Set.of(MediaType.TEXT, MediaType.IMAGE),
                Set.of(new EmbeddingPair(MediaType.TEXT, MediaType.IMAGE),
                        new EmbeddingPair(MediaType.IMAGE, MediaType.IMAGE)),
                16, true, false);
    }

    @Override public EmbeddingResponse embed(EmbeddingRequest request) {
        List<EmbeddingResult> results = new ArrayList<>();
        for (EmbeddingInput input : request.inputs()) {
            float[] values = switch (input.content()) {
                case TextContent text -> colourNamed(text.text());
                case BinaryContent image -> meanColour(image.data());
                case UriContent ignored -> throw new IllegalArgumentException("URI references are not supported");
            };
            results.add(new EmbeddingResult(input.id(), new EmbeddingVector(SPACE, input.content().mediaType(), values)));
        }
        return new EmbeddingResponse(results);
    }

    private static float[] colourNamed(String text) {
        float[] colour = COLOURS.get(text.strip().toLowerCase(Locale.ROOT));
        if (colour == null) {
            throw new IllegalArgumentException("The demo provider only understands colour words "
                    + new java.util.TreeSet<>(COLOURS.keySet()) + ", not \"" + text + "\"");
        }
        return colour.clone();
    }

    private static float[] meanColour(byte[] encoded) {
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(encoded));
            if (image == null) throw new IllegalArgumentException("Not a decodable image");
            double r = 0, g = 0, b = 0;
            long pixels = (long) image.getWidth() * image.getHeight();
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int rgb = image.getRGB(x, y);
                    r += (rgb >> 16) & 0xFF; g += (rgb >> 8) & 0xFF; b += rgb & 0xFF;
                }
            }
            // A tiny floor keeps an all-black image from being a zero vector, which has no direction.
            return new float[]{(float) (r / pixels / 255) + 1e-4f, (float) (g / pixels / 255) + 1e-4f,
                    (float) (b / pixels / 255) + 1e-4f};
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
