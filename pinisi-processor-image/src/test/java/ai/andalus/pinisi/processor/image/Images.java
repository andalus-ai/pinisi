package ai.andalus.pinisi.processor.image;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;

/** Test fixtures: real encoded images built with ImageIO, plus hand-crafted hostile ones. */
final class Images {
    static final int RED = 0xFF0000, GREEN = 0x00FF00, BLUE = 0x0000FF, YELLOW = 0xFFFF00;

    private Images() { }

    static byte[] encode(BufferedImage image, String format) {
        try {
            var out = new ByteArrayOutputStream();
            if (!ImageIO.write(image, format, out)) throw new IllegalStateException("no writer for " + format);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static BufferedImage decode(byte[] bytes) {
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
            if (image == null) throw new IllegalStateException("not decodable");
            return image;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static BufferedImage solid(int width, int height, int rgb) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(rgb));
        g.fillRect(0, 0, width, height);
        g.dispose();
        return image;
    }

    /** Quadrants: top-left RED, top-right GREEN, bottom-left BLUE, bottom-right YELLOW. */
    static BufferedImage quadrants(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                boolean right = x >= width / 2, bottom = y >= height / 2;
                image.setRGB(x, y, bottom ? (right ? YELLOW : BLUE) : (right ? GREEN : RED));
            }
        }
        return image;
    }

    /** Which of the four quadrant colors is closest to the pixel at the center of the given cell. */
    static String quadrantName(BufferedImage image, int cellX, int cellY) {
        int px = image.getWidth() / 4 + cellX * (image.getWidth() / 2), py = image.getHeight() / 4 + cellY * (image.getHeight() / 2);
        int rgb = image.getRGB(px, py);
        int[] palette = {RED, GREEN, BLUE, YELLOW};
        String[] names = {"R", "G", "B", "Y"};
        int best = 0;
        long bestDistance = Long.MAX_VALUE;
        for (int i = 0; i < palette.length; i++) {
            long dr = ((rgb >> 16) & 255) - ((palette[i] >> 16) & 255), dg = ((rgb >> 8) & 255) - ((palette[i] >> 8) & 255),
                    db = (rgb & 255) - (palette[i] & 255);
            long distance = dr * dr + dg * dg + db * db;
            if (distance < bestDistance) { bestDistance = distance; best = i; }
        }
        return names[best];
    }

    /** Rows of the quadrant layout as "RG/BY"-style text. */
    static String layout(BufferedImage image) {
        return quadrantName(image, 0, 0) + quadrantName(image, 1, 0) + "/" + quadrantName(image, 0, 1) + quadrantName(image, 1, 1);
    }

    /** A real JPEG with an EXIF APP1 segment carrying the given orientation. */
    static byte[] jpegWithOrientation(BufferedImage image, int orientation, boolean littleEndian) {
        byte[] jpeg = encode(image, "jpeg");
        byte[] exif = exifSegment(orientation, littleEndian);
        byte[] out = new byte[jpeg.length + exif.length];
        System.arraycopy(jpeg, 0, out, 0, 2);                       // SOI
        System.arraycopy(exif, 0, out, 2, exif.length);             // APP1 right after SOI
        System.arraycopy(jpeg, 2, out, 2 + exif.length, jpeg.length - 2);
        return out;
    }

    static byte[] exifSegment(int orientation, boolean little) {
        ByteBuffer tiff = ByteBuffer.allocate(8 + 2 + 12 + 4);
        tiff.order(little ? java.nio.ByteOrder.LITTLE_ENDIAN : java.nio.ByteOrder.BIG_ENDIAN);
        tiff.put((byte) (little ? 'I' : 'M')).put((byte) (little ? 'I' : 'M')).putShort((short) 42).putInt(8);
        tiff.putShort((short) 1);                                   // one IFD entry
        tiff.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).putShort((short) 0);
        tiff.putInt(0);                                             // no next IFD
        byte[] body = tiff.array();
        ByteBuffer segment = ByteBuffer.allocate(2 + 2 + 6 + body.length);
        segment.put((byte) 0xFF).put((byte) 0xE1).putShort((short) (2 + 6 + body.length));
        segment.put(new byte[]{'E', 'x', 'i', 'f', 0, 0}).put(body);
        return segment.array();
    }

    /**
     * A syntactically valid PNG that DECLARES the given canvas but carries almost no data: the classic
     * decompression-bomb shape. Anything that allocates from the header alone would die.
     */
    static byte[] pngClaiming(int width, int height) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        ByteBuffer ihdr = ByteBuffer.allocate(13).putInt(width).putInt(height).put((byte) 8).put((byte) 2).put((byte) 0).put((byte) 0).put((byte) 0);
        chunk(out, "IHDR", ihdr.array());
        chunk(out, "IDAT", new byte[]{0x78, (byte) 0x9C, 0x03, 0x00, 0x00, 0x00, 0x00, 0x01});
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        byte[] typeBytes = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        out.writeBytes(ByteBuffer.allocate(4).putInt(data.length).array());
        out.writeBytes(typeBytes);
        out.writeBytes(data);
        out.writeBytes(ByteBuffer.allocate(4).putInt((int) crc.getValue()).array());
    }
}
