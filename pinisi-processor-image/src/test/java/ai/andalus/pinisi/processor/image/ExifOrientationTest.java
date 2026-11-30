package ai.andalus.pinisi.processor.image;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class ExifOrientationTest {
    private static final byte[] BASE = Images.encode(Images.quadrants(16, 8), "jpeg");

    @Test void readsEveryOrientationInBothByteOrders() {
        for (int orientation = 1; orientation <= 8; orientation++) {
            for (boolean little : new boolean[]{true, false}) {
                byte[] jpeg = Images.jpegWithOrientation(Images.quadrants(16, 8), orientation, little);
                assertEquals(orientation, ExifOrientation.read(jpeg), "orientation " + orientation + (little ? " LE" : " BE"));
            }
        }
    }

    @Test void aJpegWithoutExifIsUpright() { assertEquals(1, ExifOrientation.read(BASE)); }

    @Test void valuesOutsideTheSpecAreTreatedAsUpright() {
        assertEquals(1, ExifOrientation.read(Images.jpegWithOrientation(Images.quadrants(16, 8), 9, true)));
        assertEquals(1, ExifOrientation.read(Images.jpegWithOrientation(Images.quadrants(16, 8), 0, false)));
    }

    @Test void nonJpegAndTinyInputsAreUpright() {
        assertEquals(1, ExifOrientation.read(new byte[0]));
        assertEquals(1, ExifOrientation.read(new byte[]{(byte) 0xFF}));
        assertEquals(1, ExifOrientation.read(Images.encode(Images.quadrants(8, 8), "png")));
    }

    @Test void anXmpSegmentBeforeTheExifSegmentIsSkippedNotMistakenForIt() {
        byte[] xmp = new byte[2 + 2 + 29 + 6];
        xmp[0] = (byte) 0xFF; xmp[1] = (byte) 0xE1; xmp[2] = 0; xmp[3] = (byte) (xmp.length - 2);
        byte[] ns = "http://ns.adobe.com/xap/1.0/\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(ns, 0, xmp, 4, ns.length);
        byte[] exif = Images.exifSegment(6, true);
        byte[] jpeg = new byte[2 + xmp.length + exif.length + 4];
        jpeg[0] = (byte) 0xFF; jpeg[1] = (byte) 0xD8;
        System.arraycopy(xmp, 0, jpeg, 2, xmp.length);
        System.arraycopy(exif, 0, jpeg, 2 + xmp.length, exif.length);
        assertEquals(6, ExifOrientation.read(jpeg));
    }

    @Test void aSegmentThatClaimsToBeLongerThanTheFileIsUprightNotAnException() {
        byte[] jpeg = Images.jpegWithOrientation(Images.quadrants(16, 8), 6, true);
        jpeg[4] = (byte) 0xFF; jpeg[5] = (byte) 0xFF; // APP1 length 65535
        assertEquals(1, ExifOrientation.read(jpeg));
    }

    @Test void anIfdThatClaimsThousandsOfEntriesIsUprightNotAnException() {
        byte[] jpeg = Images.jpegWithOrientation(Images.quadrants(16, 8), 6, false);
        // APP1 marker(2) + len(2) + "Exif\0\0"(6) + TIFF header(8) -> the entry count sits right after
        jpeg[2 + 2 + 2 + 6 + 8] = (byte) 0xFF; jpeg[2 + 2 + 2 + 6 + 8 + 1] = (byte) 0xFF;
        // The orientation tag is the first entry, so it is found before the bogus count matters...
        assertEquals(6, ExifOrientation.read(jpeg));
        // ...but when the tag is not there the walk must stop at the segment end, not run on for 65535 entries.
        jpeg[2 + 2 + 2 + 6 + 8 + 2 + 1] = 0x13; // first entry's tag becomes 0x0113
        assertEquals(1, ExifOrientation.read(jpeg));
    }

    @Test void noMutationOrTruncationOfARealFileEverThrowsOrReturnsAnInvalidValue() {
        byte[] original = Images.jpegWithOrientation(Images.quadrants(16, 8), 8, true);
        Random random = new Random(1234);
        for (int trial = 0; trial < 5000; trial++) {
            byte[] mutated = original.clone();
            int flips = 1 + random.nextInt(6);
            for (int i = 0; i < flips; i++) mutated[random.nextInt(Math.min(mutated.length, 80))] = (byte) random.nextInt(256);
            if (random.nextBoolean()) mutated = java.util.Arrays.copyOf(mutated, random.nextInt(mutated.length + 1));
            final byte[] input = mutated;
            int value = assertDoesNotThrow(() -> ExifOrientation.read(input));
            assertTrue(value >= 1 && value <= 8, "got " + value);
        }
    }
}
