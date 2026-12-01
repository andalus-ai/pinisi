package ai.andalus.pinisi.processor.image;

import java.util.Objects;

/**
 * Safety limits and normalization targets for {@link ImageProcessor}.
 *
 * @param maxEncodedBytes largest accepted encoded image
 * @param maxPixels       largest accepted {@code width * height}, checked from the image header
 *                        <em>before</em> decoding. Decoding needs about 4 bytes per pixel
 *                        (100 MB at the 25 MP default), so size this to your heap and concurrency
 * @param maxLongSide     the longest side of the output; larger images are scaled down (never up)
 *                        keeping their aspect ratio. Set this to what the embedding provider expects
 * @param outputFormat    encoding of the normalized image handed to the provider
 * @param jpegQuality     (0, 1], used only for {@link OutputFormat#JPEG}
 */
public record ImageProcessorConfig(long maxEncodedBytes, long maxPixels, int maxLongSide,
                                   OutputFormat outputFormat, float jpegQuality) {
    public enum OutputFormat { PNG, JPEG }

    public ImageProcessorConfig {
        if (maxEncodedBytes < 1) throw new IllegalArgumentException("maxEncodedBytes must be positive");
        if (maxPixels < 1) throw new IllegalArgumentException("maxPixels must be positive");
        if (maxLongSide < 16 || maxLongSide > 16_384) throw new IllegalArgumentException("maxLongSide must be between 16 and 16384");
        Objects.requireNonNull(outputFormat, "outputFormat");
        if (!(jpegQuality > 0f && jpegQuality <= 1f)) throw new IllegalArgumentException("jpegQuality must be in (0, 1]");
    }

    public static ImageProcessorConfig defaults() {
        return new ImageProcessorConfig(64L * 1024 * 1024, 25_000_000L, 1024, OutputFormat.PNG, 0.9f);
    }

    public ImageProcessorConfig withMaxEncodedBytes(long value) { return new ImageProcessorConfig(value, maxPixels, maxLongSide, outputFormat, jpegQuality); }
    public ImageProcessorConfig withMaxPixels(long value) { return new ImageProcessorConfig(maxEncodedBytes, value, maxLongSide, outputFormat, jpegQuality); }
    public ImageProcessorConfig withMaxLongSide(int value) { return new ImageProcessorConfig(maxEncodedBytes, maxPixels, value, outputFormat, jpegQuality); }
    public ImageProcessorConfig withOutputFormat(OutputFormat value) { return new ImageProcessorConfig(maxEncodedBytes, maxPixels, maxLongSide, value, jpegQuality); }
    public ImageProcessorConfig withJpegQuality(float value) { return new ImageProcessorConfig(maxEncodedBytes, maxPixels, maxLongSide, outputFormat, value); }
}
