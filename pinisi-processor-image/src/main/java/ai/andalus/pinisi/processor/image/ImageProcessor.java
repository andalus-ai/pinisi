package ai.andalus.pinisi.processor.image;

import ai.andalus.pinisi.api.BinaryContent;
import ai.andalus.pinisi.api.MediaProcessingException;
import ai.andalus.pinisi.api.MediaProcessingException.Reason;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.ProcessedMedia;
import ai.andalus.pinisi.processor.image.ImageProcessorConfig.OutputFormat;
import ai.andalus.pinisi.spi.MediaProcessor;

import javax.imageio.IIOException;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Decodes untrusted images safely and normalizes them for embedding, using only the JDK.
 *
 * <h2>What it does</h2>
 * <ol>
 *   <li>Identifies the format from the bytes themselves (the declared content type is ignored) and accepts
 *       PNG, JPEG, GIF, BMP and TIFF.</li>
 *   <li>Reads width and height from the header and rejects images over {@link ImageProcessorConfig#maxPixels()}
 *       <em>before</em> decoding, so a tiny file declaring a gigantic canvas cannot exhaust memory.</li>
 *   <li>Decodes, using source subsampling when the image is far larger than the target so memory stays near
 *       the output size.</li>
 *   <li>Converts any color model (grayscale, palette, 16-bit, alpha, ICC-tagged) to sRGB RGB; transparency is
 *       flattened onto white.</li>
 *   <li>Scales the longest side down to {@link ImageProcessorConfig#maxLongSide()}, preserving aspect ratio,
 *       never enlarging.</li>
 *   <li>Applies JPEG EXIF orientation, so the embedding sees the image the way a person would.</li>
 *   <li>Re-encodes as PNG (lossless, default) or JPEG. Metadata never survives re-encoding, so GPS and other
 *       EXIF data do not reach the provider.</li>
 * </ol>
 *
 * <h2>Limits worth knowing</h2>
 * <ul>
 *   <li>Truncated or damaged JPEGs are rejected as {@code CORRUPT} (the JDK would otherwise return a partly
 *       fabricated picture without any exception).</li>
 *   <li>Animated GIFs and multi-page TIFFs use their first frame only.</li>
 *   <li>CMYK/YCCK JPEGs are rejected as {@code UNSUPPORTED_FORMAT}: the JDK cannot decode them.</li>
 *   <li>WebP, HEIC and AVIF are not decodable with the JDK alone and are rejected the same way.</li>
 *   <li>EXIF orientation is read from JPEG only.</li>
 *   <li>Decoding cannot be interrupted once started; bound work with {@code maxPixels} and caller concurrency.</li>
 * </ul>
 *
 * Stateless and thread-safe.
 */
public final class ImageProcessor implements MediaProcessor {
    public static final String ID = "pinisi-image";

    private static final Map<String, String> CANONICAL_FORMATS = Map.of(
            "jpeg", "jpeg", "jpg", "jpeg", "png", "png", "gif", "gif", "bmp", "bmp", "tif", "tiff", "tiff", "tiff");

    private final ImageProcessorConfig config;

    public ImageProcessor() { this(ImageProcessorConfig.defaults()); }

    public ImageProcessor(ImageProcessorConfig config) { this.config = Objects.requireNonNull(config, "config"); }

    @Override public String id() { return ID; }

    @Override public boolean supports(MediaType type) { return type == MediaType.IMAGE; }

    @Override public ProcessedMedia process(MediaType type, String contentType, byte[] data) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(data, "data");
        if (!supports(type)) throw new MediaProcessingException(Reason.UNSUPPORTED_TYPE, "The image processor does not handle " + type);
        if (data.length == 0) throw new MediaProcessingException(Reason.CORRUPT, "Image is empty");
        if (data.length > config.maxEncodedBytes()) {
            throw new MediaProcessingException(Reason.LIMIT_EXCEEDED,
                    "Image is " + data.length + " bytes, over the " + config.maxEncodedBytes() + " byte limit");
        }
        try (ImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new MediaProcessingException(Reason.UNSUPPORTED_FORMAT, "Not a recognizable or supported image format");
            }
            ImageReader reader = readers.next();
            try {
                return decodeAndNormalize(reader, input, data);
            } finally {
                reader.dispose();
            }
        } catch (MediaProcessingException e) {
            throw e;
        } catch (IIOException e) {
            String message = String.valueOf(e.getMessage());
            Reason reason = message.contains("Unsupported Image Type") || message.contains("Unsupported") ? Reason.UNSUPPORTED_FORMAT : Reason.CORRUPT;
            throw new MediaProcessingException(reason, reason == Reason.UNSUPPORTED_FORMAT
                    ? "Unsupported image encoding or color model" : "Image is corrupt or truncated", e);
        } catch (IOException | RuntimeException e) {
            throw new MediaProcessingException(Reason.CORRUPT, "Image is corrupt or truncated", e);
        }
    }

    private ProcessedMedia decodeAndNormalize(ImageReader reader, ImageInputStream input, byte[] data) throws IOException {
        String format = CANONICAL_FORMATS.get(reader.getFormatName().toLowerCase(Locale.ROOT));
        if (format == null) {
            throw new MediaProcessingException(Reason.UNSUPPORTED_FORMAT, "Image format " + reader.getFormatName() + " is not supported");
        }
        reader.setInput(input, true, true);
        int width = reader.getWidth(0);   // header only: nothing is allocated for pixels yet
        int height = reader.getHeight(0);
        if (width < 1 || height < 1) throw new MediaProcessingException(Reason.CORRUPT, "Image has no pixels");
        if ((long) width * height > config.maxPixels()) {
            throw new MediaProcessingException(Reason.LIMIT_EXCEEDED,
                    "Image is " + width + "x" + height + " pixels, over the " + config.maxPixels() + " pixel limit");
        }

        int orientation = "jpeg".equals(format) ? ExifOrientation.read(data) : ExifOrientation.UPRIGHT;
        ImageReadParam param = reader.getDefaultReadParam();
        int subsample = Math.max(1, Math.max(width, height) / (2 * config.maxLongSide()));
        if (subsample > 1) param.setSourceSubsampling(subsample, subsample, 0, 0);
        // The JDK JPEG decoder does not throw on a truncated or damaged file: it returns a full-size image with
        // the missing part filled in and reports the damage only as a warning. Indexing that silently would
        // pollute the index, so damage warnings are failures. Trailing "extraneous bytes" (common from cameras)
        // leave the picture intact and are tolerated.
        List<String> damage = new ArrayList<>();
        reader.addIIOReadWarningListener((source, warning) -> {
            String lower = warning == null ? "" : warning.toLowerCase(Locale.ROOT);
            if (lower.contains("truncated") || lower.contains("premature") || lower.contains("bad huffman")
                    || lower.contains("found marker")) damage.add(warning);
        });
        BufferedImage decoded = reader.read(0, param);
        if (decoded == null) throw new MediaProcessingException(Reason.CORRUPT, "Image could not be decoded");
        if (!damage.isEmpty()) throw new MediaProcessingException(Reason.CORRUPT, "Image is truncated or damaged: " + damage.get(0));

        BufferedImage rgb = toRgb(decoded);
        decoded = null;
        int longSide = Math.max(rgb.getWidth(), rgb.getHeight());
        if (longSide > config.maxLongSide()) {
            double scale = (double) config.maxLongSide() / longSide;
            rgb = resize(rgb, Math.max(1, (int) Math.round(rgb.getWidth() * scale)),
                    Math.max(1, (int) Math.round(rgb.getHeight() * scale)));
        }
        BufferedImage oriented = orient(asIntRgb(rgb), orientation);

        Map<String, String> metadata = new LinkedHashMap<>();
        boolean swapped = orientation >= 5;
        metadata.put("image.format", format);
        metadata.put("image.width", Integer.toString(swapped ? height : width));
        metadata.put("image.height", Integer.toString(swapped ? width : height));
        metadata.put("image.orientation", Integer.toString(orientation));
        metadata.put("image.normalizedWidth", Integer.toString(oriented.getWidth()));
        metadata.put("image.normalizedHeight", Integer.toString(oriented.getHeight()));
        boolean jpeg = config.outputFormat() == OutputFormat.JPEG;
        return new ProcessedMedia(new BinaryContent(MediaType.IMAGE, jpeg ? "image/jpeg" : "image/png", encode(oriented)), metadata);
    }

    /** Any color model to opaque sRGB; transparent areas become white. */
    private static BufferedImage toRgb(BufferedImage source) {
        int type = source.getType();
        if (type == BufferedImage.TYPE_INT_RGB || type == BufferedImage.TYPE_3BYTE_BGR) return source;
        BufferedImage target = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, target.getWidth(), target.getHeight());
            g.drawImage(source, 0, 0, null);
        } finally {
            g.dispose();
        }
        return target;
    }

    private static BufferedImage asIntRgb(BufferedImage source) {
        if (source.getType() == BufferedImage.TYPE_INT_RGB) return source;
        BufferedImage target = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        try {
            g.drawImage(source, 0, 0, null);
        } finally {
            g.dispose();
        }
        return target;
    }

    /** Repeated halving then a final bilinear step: much better quality than one big jump. */
    private static BufferedImage resize(BufferedImage source, int targetWidth, int targetHeight) {
        BufferedImage current = source;
        while (current.getWidth() / 2 >= targetWidth && current.getHeight() / 2 >= targetHeight) {
            current = draw(current, current.getWidth() / 2, current.getHeight() / 2);
        }
        if (current.getWidth() != targetWidth || current.getHeight() != targetHeight) {
            current = draw(current, targetWidth, targetHeight);
        }
        return current;
    }

    private static BufferedImage draw(BufferedImage source, int width, int height) {
        BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(source, 0, 0, width, height, null);
        } finally {
            g.dispose();
        }
        return target;
    }

    /** Applies EXIF orientation 1..8 to a TYPE_INT_RGB image by remapping pixels. */
    static BufferedImage orient(BufferedImage source, int orientation) {
        if (orientation == 1) return source;
        int w = source.getWidth(), h = source.getHeight();
        boolean swap = orientation >= 5;
        BufferedImage target = new BufferedImage(swap ? h : w, swap ? w : h, BufferedImage.TYPE_INT_RGB);
        int[] in = ((DataBufferInt) source.getRaster().getDataBuffer()).getData();
        int[] out = ((DataBufferInt) target.getRaster().getDataBuffer()).getData();
        int tw = target.getWidth();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int nx, ny;
                switch (orientation) {
                    case 2 -> { nx = w - 1 - x; ny = y; }          // mirror horizontally
                    case 3 -> { nx = w - 1 - x; ny = h - 1 - y; }  // rotate 180
                    case 4 -> { nx = x; ny = h - 1 - y; }          // mirror vertically
                    case 5 -> { nx = y; ny = x; }                  // transpose
                    case 6 -> { nx = h - 1 - y; ny = x; }          // rotate 90 clockwise
                    case 7 -> { nx = h - 1 - y; ny = w - 1 - x; }  // transverse
                    case 8 -> { nx = y; ny = w - 1 - x; }          // rotate 90 counter-clockwise
                    default -> throw new IllegalArgumentException("orientation " + orientation);
                }
                out[ny * tw + nx] = in[y * w + x];
            }
        }
        return target;
    }

    private byte[] encode(BufferedImage image) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (config.outputFormat() == OutputFormat.PNG) {
            if (!ImageIO.write(image, "png", bytes)) throw new IOException("No PNG writer available");
            return bytes.toByteArray();
        }
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) throw new IOException("No JPEG writer available");
        ImageWriter writer = writers.next();
        try (ImageOutputStream out = ImageIO.createImageOutputStream(bytes)) {
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(config.jpegQuality());
            writer.setOutput(out);
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }
}
