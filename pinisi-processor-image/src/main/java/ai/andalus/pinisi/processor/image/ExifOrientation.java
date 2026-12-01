package ai.andalus.pinisi.processor.image;

/**
 * Reads the EXIF orientation tag (0x0112) from a JPEG without any dependency.
 *
 * <p>The parser is defensive by construction: every offset and length is bounds-checked against the
 * buffer, it only walks JPEG segment headers (never entropy-coded data), and it returns {@code 1}
 * (upright) for anything it cannot confidently read instead of throwing.</p>
 */
final class ExifOrientation {
    static final int UPRIGHT = 1;
    private static final int TAG_ORIENTATION = 0x0112;
    private static final int TYPE_SHORT = 3;

    private ExifOrientation() { }

    /** @return 1 to 8 per the EXIF specification; 1 when absent, malformed or not a JPEG */
    static int read(byte[] jpeg) {
        if (jpeg.length < 4 || u8(jpeg, 0) != 0xFF || u8(jpeg, 1) != 0xD8) return UPRIGHT;
        int position = 2;
        while (position + 4 <= jpeg.length) {
            if (u8(jpeg, position) != 0xFF) return UPRIGHT; // lost segment sync
            int marker = u8(jpeg, position + 1);
            if (marker == 0xFF) { position++; continue; } // fill byte
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) { position += 2; continue; }
            if (marker == 0xDA || marker == 0xD9) return UPRIGHT; // image data or end of image: no EXIF follows
            int length = (u8(jpeg, position + 2) << 8) | u8(jpeg, position + 3);
            int end = position + 2 + length;
            if (length < 2 || end > jpeg.length) return UPRIGHT;
            if (marker == 0xE1 && length >= 8 && hasExifHeader(jpeg, position + 4)) {
                return readTiff(jpeg, position + 10, end);
            }
            position = end; // an APP1 that is not EXIF (for example XMP) is skipped
        }
        return UPRIGHT;
    }

    private static boolean hasExifHeader(byte[] d, int at) {
        return d[at] == 'E' && d[at + 1] == 'x' && d[at + 2] == 'i' && d[at + 3] == 'f' && d[at + 4] == 0 && d[at + 5] == 0;
    }

    private static int readTiff(byte[] d, int tiff, int end) {
        if (tiff + 8 > end) return UPRIGHT;
        boolean little;
        if (d[tiff] == 'I' && d[tiff + 1] == 'I') little = true;
        else if (d[tiff] == 'M' && d[tiff + 1] == 'M') little = false;
        else return UPRIGHT;
        if (u16(d, tiff + 2, little) != 42) return UPRIGHT;
        long ifdOffset = u32(d, tiff + 4, little);
        if (ifdOffset < 8 || tiff + ifdOffset + 2 > end) return UPRIGHT;
        int ifd = (int) (tiff + ifdOffset);
        int count = u16(d, ifd, little);
        for (int i = 0; i < count; i++) {
            int entry = ifd + 2 + 12 * i;
            if (entry + 12 > end) return UPRIGHT; // table runs past the segment
            if (u16(d, entry, little) == TAG_ORIENTATION) {
                if (u16(d, entry + 2, little) != TYPE_SHORT || u32(d, entry + 4, little) != 1) return UPRIGHT;
                int value = u16(d, entry + 8, little);
                return value >= 1 && value <= 8 ? value : UPRIGHT;
            }
        }
        return UPRIGHT;
    }

    private static int u8(byte[] d, int at) { return d[at] & 0xFF; }

    private static int u16(byte[] d, int at, boolean little) {
        return little ? u8(d, at) | (u8(d, at + 1) << 8) : (u8(d, at) << 8) | u8(d, at + 1);
    }

    private static long u32(byte[] d, int at, boolean little) {
        long a = u16(d, at, little), b = u16(d, at + 2, little);
        return little ? a | (b << 16) : (a << 16) | b;
    }
}
