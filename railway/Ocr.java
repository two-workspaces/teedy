package railway;

import com.sismics.util.ImageDeskew;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Added by the Railway template (two-workspaces/teedy); not part of Teedy. Keeps text recognition
 * inside a small service's memory, and quick. Called from the Teedy classes the Dockerfile changes.
 */
public class Ocr {
    /** The longest side of the picture Tesseract gets, as in Teedy. */
    private static final int SIDE = 3500;
    private static final Semaphore TURN = new Semaphore(Integer.getInteger("railway.ocr", 1), true);

    /** Files are read in turn; Teedy would start two or more, each with its own Tesseract. */
    public static <T> T inTurn(Supplier<T> work) {
        TURN.acquireUninterruptibly();
        try {
            return work.get();
        } finally {
            TURN.release();
        }
    }

    /**
     * ImageIO.read, except that a picture of 7000 pixels or more is read at a half, a third and so on.
     * Nothing uses more than SIDE pixels, and a photo of 48 megapixels takes 144 MB at full size.
     */
    public static BufferedImage read(InputStream input) throws IOException {
        try (ImageInputStream stream = ImageIO.createImageInputStream(input)) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                return null;
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int step = Math.max(1, Math.max(reader.getWidth(0), reader.getHeight(0)) / SIDE);
                ImageReadParam param = reader.getDefaultReadParam();
                param.setSourceSubsampling(step, step, 0, 0);
                return reader.read(0, param);
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * Teedy's own steps before Tesseract (scale, turn grey, straighten) on one byte per pixel.
     * Teedy does them on several copies of four bytes per pixel, about 35 MB each for an A4 page;
     * when the heap runs out it only logs an error, and the file can never be found by its text.
     */
    public static BufferedImage prepare(BufferedImage image) {
        double scale = (double) SIDE / Math.max(image.getWidth(), image.getHeight());
        int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
        BufferedImage grey = draw(image, width, height, AffineTransform.getScaleInstance(
                (double) width / image.getWidth(), (double) height / image.getHeight()), BufferedImage.TYPE_BYTE_GRAY);
        image.flush();
        // The angle of the text lines is the same on a small copy, and found in a fraction of the time.
        double skew = new ImageDeskew(draw(grey, width / 3 + 1, height / 3 + 1,
                AffineTransform.getScaleInstance(1 / 3.0, 1 / 3.0), BufferedImage.TYPE_INT_RGB)).getSkewAngle();
        return Math.abs(skew) < 0.1 ? grey
                : draw(grey, width, height, AffineTransform.getRotateInstance(Math.toRadians(-skew), width / 2.0, height / 2.0),
                        BufferedImage.TYPE_BYTE_GRAY);
    }

    /**
     * The picture for Tesseract as PGM: a short header and the bytes as they are. Teedy writes a TIFF
     * here, and Java's TIFF writer takes over 10 seconds for one grey page, longer than the reading.
     */
    public static void write(BufferedImage grey, Path file) throws IOException {
        try (OutputStream out = Files.newOutputStream(file)) {
            out.write(("P5\n" + grey.getWidth() + " " + grey.getHeight() + "\n255\n").getBytes(StandardCharsets.US_ASCII));
            out.write(((DataBufferByte) grey.getRaster().getDataBuffer()).getData());
        }
    }

    private static BufferedImage draw(BufferedImage image, int width, int height, AffineTransform transform, int type) {
        BufferedImage result = new BufferedImage(width, height, type);
        Graphics2D graphics = result.createGraphics();
        // White behind transparent pictures and in the corners that turning leaves empty.
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, width, height);
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        graphics.drawImage(image, transform, null);
        graphics.dispose();
        return result;
    }
}
