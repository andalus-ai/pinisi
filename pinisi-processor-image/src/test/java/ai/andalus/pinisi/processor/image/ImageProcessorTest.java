package ai.andalus.pinisi.processor.image;

import ai.andalus.pinisi.api.MediaProcessingException;
import ai.andalus.pinisi.api.MediaProcessingException.Reason;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.processor.image.ImageProcessorConfig.OutputFormat;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ImageProcessorTest {
    private final ImageProcessor processor = new ImageProcessor();

    private BufferedImage normalized(byte[] input) {
        return Images.decode(processor.process(MediaType.IMAGE, null, input).content().data());
    }

    private Reason rejectionOf(ImageProcessor p, byte[] input) {
        return assertThrows(MediaProcessingException.class, () -> p.process(MediaType.IMAGE, null, input)).reason();
    }

    // ---- orientation: all eight, checked against an independent table --------------------------

    @Test void everyExifOrientationYieldsTheImageAPersonWouldSee() {
        // Original layout is RG/BY. Expected result of each EXIF orientation, written out by hand.
        Map<Integer, String> expected = Map.of(
                1, "RG/BY", 2, "GR/YB", 3, "YB/GR", 4, "BY/RG",
                5, "RB/GY", 6, "BR/YG", 7, "YG/BR", 8, "GY/RB");
        for (var entry : expected.entrySet()) {
            int orientation = entry.getKey();
            byte[] jpeg = Images.jpegWithOrientation(Images.quadrants(80, 40), orientation, orientation % 2 == 0);
            BufferedImage result = normalized(jpeg);
            assertEquals(entry.getValue(), Images.layout(result), "EXIF orientation " + orientation);
            boolean swapped = orientation >= 5;
            assertEquals(swapped ? 40 : 80, result.getWidth(), "width for orientation " + orientation);
            assertEquals(swapped ? 80 : 40, result.getHeight(), "height for orientation " + orientation);
        }
    }

    @Test void orientationIsReportedAndDisplayedDimensionsAreSwappedForSidewaysImages() {
        var result = processor.process(MediaType.IMAGE, null, Images.jpegWithOrientation(Images.quadrants(80, 40), 6, true));
        assertEquals("6", result.metadata().get("image.orientation"));
        assertEquals("40", result.metadata().get("image.width"), "what a viewer sees, not what the file stores");
        assertEquals("80", result.metadata().get("image.height"));
        assertEquals("jpeg", result.metadata().get("image.format"));
    }

    // ---- normalization -------------------------------------------------------------------------

    @Test void aLosslessImageThatNeedsNoChangesKeepsEveryPixel() {
        BufferedImage source = Images.quadrants(16, 8);
        source.setRGB(3, 2, 0x123456);
        BufferedImage result = normalized(Images.encode(source, "png"));
        assertEquals(16, result.getWidth());
        assertEquals(8, result.getHeight());
        for (int y = 0; y < 8; y++) for (int x = 0; x < 16; x++) assertEquals(source.getRGB(x, y) & 0xFFFFFF, result.getRGB(x, y) & 0xFFFFFF);
    }

    @Test void largeImagesAreScaledToTheLongSideKeepingAspectRatio() {
        var p = new ImageProcessor(ImageProcessorConfig.defaults().withMaxLongSide(500));
        var result = p.process(MediaType.IMAGE, null, Images.encode(Images.solid(3000, 1500, Images.BLUE), "png"));
        BufferedImage image = Images.decode(result.content().data());
        assertEquals(500, image.getWidth());
        assertEquals(250, image.getHeight());
        assertEquals("3000", result.metadata().get("image.width"), "original size is preserved in metadata");
        assertEquals("500", result.metadata().get("image.normalizedWidth"));
        assertEquals(Images.BLUE, image.getRGB(250, 125) & 0xFFFFFF);
    }

    @Test void smallImagesAreNeverEnlarged() {
        var result = normalized(Images.encode(Images.solid(100, 50, Images.RED), "png"));
        assertEquals(100, result.getWidth());
        assertEquals(50, result.getHeight());
    }

    @Test void aVeryLargeImageIsDecodedThroughSubsamplingAndStillComesOutRight() {
        var p = new ImageProcessor(ImageProcessorConfig.defaults().withMaxLongSide(512));
        byte[] huge = Images.encode(Images.quadrants(6000, 4000), "png");
        long start = System.nanoTime();
        BufferedImage image = Images.decode(p.process(MediaType.IMAGE, null, huge).content().data());
        assertEquals(512, image.getWidth());
        assertEquals(341, image.getHeight());
        assertEquals("RG/BY", Images.layout(image));
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 30, "should not take long");
    }

    @Test void transparencyIsFlattenedOntoWhite() {
        BufferedImage source = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        source.setRGB(0, 0, 0xFFFF0000);   // opaque red
        // every other pixel stays fully transparent (alpha 0)
        BufferedImage result = normalized(Images.encode(source, "png"));
        assertEquals(0xFF0000, result.getRGB(0, 0) & 0xFFFFFF);
        assertEquals(0xFFFFFF, result.getRGB(5, 5) & 0xFFFFFF, "transparent becomes white, not black");
    }

    @Test void grayscaleAndPaletteImagesBecomeRgb() {
        BufferedImage gray = new BufferedImage(8, 8, BufferedImage.TYPE_BYTE_GRAY);
        gray.getRaster().setSample(2, 2, 0, 200);
        BufferedImage grayResult = normalized(Images.encode(gray, "png"));
        int g = grayResult.getRGB(2, 2);
        assertEquals((g >> 16) & 255, (g >> 8) & 255);
        assertEquals((g >> 8) & 255, g & 255);
        assertTrue(Math.abs(((g >> 8) & 255) - 200) < 40, "gray level preserved approximately");

        BufferedImage indexed = new BufferedImage(8, 8, BufferedImage.TYPE_BYTE_INDEXED);
        indexed.setRGB(1, 1, Images.RED);
        BufferedImage indexedResult = normalized(Images.encode(indexed, "gif"));
        assertEquals(8, indexedResult.getWidth());
    }

    @Test void gifBmpAndTiffAreAccepted() {
        for (String format : List.of("gif", "bmp", "tiff")) {
            var result = processor.process(MediaType.IMAGE, null, Images.encode(Images.quadrants(20, 10), format));
            assertEquals("RG/BY", Images.layout(Images.decode(result.content().data())), format);
            assertEquals(format, result.metadata().get("image.format"));
        }
    }

    @Test void jpegOutputIsHonoredAndSmallerThanPngForPhotoLikeContent() {
        BufferedImage noisy = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
        var random = new java.util.Random(7);
        for (int y = 0; y < 200; y++) for (int x = 0; x < 200; x++) noisy.setRGB(x, y, random.nextInt(0x1000000));
        byte[] source = Images.encode(noisy, "png");
        var jpeg = new ImageProcessor(ImageProcessorConfig.defaults().withOutputFormat(OutputFormat.JPEG).withJpegQuality(0.7f))
                .process(MediaType.IMAGE, null, source);
        var png = processor.process(MediaType.IMAGE, null, source);
        assertEquals("image/jpeg", jpeg.content().contentType());
        assertEquals("image/png", png.content().contentType());
        assertTrue(jpeg.content().data().length < png.content().data().length);
        assertEquals(200, Images.decode(jpeg.content().data()).getWidth());
    }

    @Test void theContentTypeHintIsIgnoredBecauseTheBytesDecideTheFormat() {
        byte[] png = Images.encode(Images.quadrants(20, 10), "png");
        var result = processor.process(MediaType.IMAGE, "image/jpeg", png);
        assertEquals("png", result.metadata().get("image.format"));
    }

    @Test void exifAndOtherMetadataDoNotSurviveReEncoding() {
        byte[] withExif = Images.jpegWithOrientation(Images.quadrants(40, 20), 6, true);
        byte[] output = processor.process(MediaType.IMAGE, null, withExif).content().data();
        String text = new String(output, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertFalse(text.contains("Exif"), "provider must not receive source EXIF (GPS, device ids, ...)");
    }

    @Test void processingIsDeterministic() {
        byte[] input = Images.jpegWithOrientation(Images.quadrants(300, 200), 3, false);
        var p = new ImageProcessor(ImageProcessorConfig.defaults().withMaxLongSide(128));
        assertArrayEquals(p.process(MediaType.IMAGE, null, input).content().data(), p.process(MediaType.IMAGE, null, input).content().data());
    }

    @Test void itIsSafeToUseFromManyThreadsAtOnce() throws Exception {
        byte[] input = Images.jpegWithOrientation(Images.quadrants(400, 300), 6, true);
        byte[] reference = processor.process(MediaType.IMAGE, null, input).content().data();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<byte[]>> futures = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                Callable<byte[]> task = () -> processor.process(MediaType.IMAGE, null, input).content().data();
                futures.add(pool.submit(task));
            }
            for (Future<byte[]> f : futures) assertArrayEquals(reference, f.get(60, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- hostile and broken input --------------------------------------------------------------

    @Test void aTinyFileDeclaringAGiganticCanvasIsRejectedBeforeAnyPixelMemoryIsAllocated() {
        // 100,000 x 100,000 pixels would need ~40 GB; the header alone must be enough to refuse it.
        byte[] bomb = Images.pngClaiming(100_000, 100_000);
        assertTrue(bomb.length < 200);
        assertEquals(Reason.LIMIT_EXCEEDED, rejectionOf(processor, bomb));
    }

    @Test void thePixelLimitIsConfigurableAndExact() {
        byte[] image = Images.encode(Images.solid(100, 50, Images.RED), "png"); // 5000 pixels
        assertDoesNotThrow(() -> new ImageProcessor(ImageProcessorConfig.defaults().withMaxPixels(5000)).process(MediaType.IMAGE, null, image));
        assertEquals(Reason.LIMIT_EXCEEDED, rejectionOf(new ImageProcessor(ImageProcessorConfig.defaults().withMaxPixels(4999)), image));
    }

    @Test void theEncodedSizeLimitIsEnforced() {
        byte[] image = Images.encode(Images.solid(100, 50, Images.RED), "png");
        var strict = new ImageProcessor(ImageProcessorConfig.defaults().withMaxEncodedBytes(image.length - 1));
        assertEquals(Reason.LIMIT_EXCEEDED, rejectionOf(strict, image));
    }

    @Test void aTruncatedImageIsCorruptNotACrash() {
        byte[] png = Images.encode(Images.quadrants(200, 100), "png");
        assertEquals(Reason.CORRUPT, rejectionOf(processor, java.util.Arrays.copyOf(png, png.length / 2)));
    }

    @Test void aTruncatedJpegIsRejectedEvenThoughTheJdkDecoderWouldHappilyReturnAHalfFabricatedPicture() {
        BufferedImage photo = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 100; y++) for (int x = 0; x < 200; x++) photo.setRGB(x, y, (x * 7 + y * 13) * 4096 + x * y);
        byte[] jpeg = Images.encode(photo, "jpeg");
        for (double keep : new double[]{0.9, 0.5, 0.2}) {
            var failure = assertThrows(MediaProcessingException.class,
                    () -> processor.process(MediaType.IMAGE, null, java.util.Arrays.copyOf(jpeg, (int) (jpeg.length * keep))));
            assertEquals(Reason.CORRUPT, failure.reason(), "kept " + keep);
        }
    }

    @Test void aCompleteJpegWithTrailingBytesAfterItsEndMarkerIsStillAccepted() {
        byte[] jpeg = Images.encode(Images.quadrants(64, 32), "jpeg");
        byte[] padded = java.util.Arrays.copyOf(jpeg, jpeg.length + 16); // cameras and editors sometimes append data
        assertEquals("RG/BY", Images.layout(normalized(padded)));
    }

    @Test void randomBytesAndTextAreNotImages() {
        byte[] noise = new byte[4096];
        new java.util.Random(99).nextBytes(noise);
        assertEquals(Reason.UNSUPPORTED_FORMAT, rejectionOf(processor, noise));
        assertEquals(Reason.UNSUPPORTED_FORMAT, rejectionOf(processor, "<html>definitely not a picture</html>".getBytes()));
    }

    @Test void aWebpFileIsReportedAsUnsupportedNotCorrupt() {
        byte[] webpHeader = new byte[]{'R', 'I', 'F', 'F', 0x24, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' ', 0, 0, 0, 0};
        assertEquals(Reason.UNSUPPORTED_FORMAT, rejectionOf(processor, webpHeader));
    }

    @Test void nothingMutatedFromARealImageEverEscapesAsAnUntypedException() {
        byte[] original = Images.jpegWithOrientation(Images.quadrants(64, 32), 6, true);
        var random = new java.util.Random(4321);
        int accepted = 0, rejected = 0;
        for (int trial = 0; trial < 400; trial++) {
            byte[] mutated = original.clone();
            for (int i = 0, flips = 1 + random.nextInt(8); i < flips; i++) mutated[random.nextInt(mutated.length)] = (byte) random.nextInt(256);
            if (random.nextInt(3) == 0) mutated = java.util.Arrays.copyOf(mutated, 1 + random.nextInt(mutated.length));
            try {
                processor.process(MediaType.IMAGE, null, mutated);
                accepted++;
            } catch (MediaProcessingException typed) {
                rejected++; // the only acceptable failure
            }
        }
        assertEquals(400, accepted + rejected);
        assertTrue(rejected > 0, "mutation should break at least some files");
    }

    @Test void configurationIsValidated() {
        assertThrows(IllegalArgumentException.class, () -> ImageProcessorConfig.defaults().withMaxEncodedBytes(0));
        assertThrows(IllegalArgumentException.class, () -> ImageProcessorConfig.defaults().withMaxPixels(0));
        assertThrows(IllegalArgumentException.class, () -> ImageProcessorConfig.defaults().withMaxLongSide(8));
        assertThrows(IllegalArgumentException.class, () -> ImageProcessorConfig.defaults().withMaxLongSide(20_000));
        assertThrows(IllegalArgumentException.class, () -> ImageProcessorConfig.defaults().withJpegQuality(0f));
        assertThrows(IllegalArgumentException.class, () -> ImageProcessorConfig.defaults().withJpegQuality(1.5f));
    }
}
