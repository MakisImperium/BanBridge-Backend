package org.helmvard;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Iterator;

/**
 * Profilbilder: jedes hochgeladene Bild wird neu als PNG mit 256×256 Pixeln gespeichert.
 * So landen keine Metadaten (z. B. GPS) und keine fremden Dateiformate in der Datenbank.
 */
public final class Avatars {

    public static final int MAX_UPLOAD_BYTES = 5 * 1024 * 1024;
    static final int MAX_SOURCE_PIXELS = 4096;
    static final int SIZE = 256;

    private Avatars() {}

    /** Liefert das fertige PNG oder wirft IllegalArgumentException mit einem kurzen Grund. */
    public static byte[] normalize(byte[] upload) throws Exception {
        if (upload == null || upload.length == 0) throw new IllegalArgumentException("empty");
        if (upload.length > MAX_UPLOAD_BYTES) throw new IllegalArgumentException("too large");

        BufferedImage src;
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(upload))) {
            Iterator<ImageReader> readers = in == null ? null : ImageIO.getImageReaders(in);
            if (readers == null || !readers.hasNext()) throw new IllegalArgumentException("unsupported format");
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                // Maße vor dem Dekodieren prüfen: ein winziges File kann ein riesiges Bild beschreiben
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || w > MAX_SOURCE_PIXELS || h > MAX_SOURCE_PIXELS) throw new IllegalArgumentException("dimensions");
                src = reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (java.io.IOException e) {
            // kaputte oder präparierte Datei: wie jedes andere ungültige Bild behandeln
            throw new IllegalArgumentException("unreadable");
        }

        int side = Math.min(src.getWidth(), src.getHeight());
        int x = (src.getWidth() - side) / 2, y = (src.getHeight() - side) / 2;
        BufferedImage out = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, SIZE, SIZE, x, y, x + side, y + side, null);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(out, "png", bos);
        return bos.toByteArray();
    }
}
