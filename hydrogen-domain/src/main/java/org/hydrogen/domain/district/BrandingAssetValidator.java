package org.hydrogen.domain.district;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import javax.imageio.ImageIO;

/**
 * Magic-byte image validator and crisp flat-emblem PNG generator for District &amp; School logos.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Only PNG, JPEG, and WebP bitmaps are accepted; SVG, HTML, GIF, ICO, and polyglots are rejected.</li>
 *   <li>Content type is derived exclusively from magic bytes, never from the upload's MIME header or filename.</li>
 *   <li>Payload size is capped at 512 KB ({@value #MAX_LOGO_BYTES} bytes).</li>
 * </ul>
 */
public final class BrandingAssetValidator {

    public static final int MAX_LOGO_BYTES = 512 * 1024;

    private static final byte[] PNG_MAGIC = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private BrandingAssetValidator() {}

    /** Validated logo payload ready for database storage. */
    public record ValidatedLogo(byte[] bytes, String contentType, String etag) {}

    /**
     * Validates an uploaded logo image by inspecting its magic bytes and size.
     *
     * @throws IllegalArgumentException with a plain-English explanation if the upload is invalid.
     */
    public static ValidatedLogo validateLogo(byte[] raw) {
        if (raw == null || raw.length == 0) {
            throw new IllegalArgumentException("Choose a PNG, JPEG, or WebP logo file to upload.");
        }
        if (raw.length > MAX_LOGO_BYTES) {
            throw new IllegalArgumentException("Logo file must be 512 KB or smaller.");
        }
        String contentType = detectSafeImageType(raw);
        if (contentType == null) {
            throw new IllegalArgumentException(
                    "Unsupported image format. Upload a PNG, JPEG, or WebP image (SVG files are not allowed).");
        }
        String etag = computeEtag(raw);
        return new ValidatedLogo(raw.clone(), contentType, etag);
    }

    /** Detects PNG, JPEG, or WebP exclusively from binary magic bytes. */
    public static String detectSafeImageType(byte[] data) {
        if (data == null || data.length < 12) {
            return null;
        }
        if (matchesPrefix(data, PNG_MAGIC)) {
            return "image/png";
        }
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        // WebP: "RIFF" <4 bytes size> "WEBP"
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    /** Computes a deterministic 16-char lowercase hex ETag prefix from the logo bytes. */
    public static String computeEtag(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(data);
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Generates a clean, crisp 160x160 flat geometric crest PNG for showcase seeding so demo
     * districts and schools display authentic visual logos out of the box.
     */
    public static byte[] generateFlatEmblemPng(String primaryHex, String stripeHex, String rawMonogram, boolean crestShape) {
        int size = 160;
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            Color primary = Color.decode(primaryHex);
            Color stripe = Color.decode(stripeHex);

            if (crestShape) {
                Polygon shield = new Polygon(
                        new int[] {16, 144, 144, 80, 16},
                        new int[] {14, 14, 102, 148, 102},
                        5);
                g.setColor(primary);
                g.fillPolygon(shield);

                Polygon inner = new Polygon(
                        new int[] {24, 136, 136, 80, 24},
                        new int[] {22, 22, 98, 138, 98},
                        5);
                g.setColor(stripe);
                g.setStroke(new BasicStroke(5f));
                g.drawPolygon(inner);
            } else {
                // Flat Orbit square tile with bold geometric top accent bar
                g.setColor(primary);
                g.fillRect(8, 8, size - 16, size - 16);
                g.setColor(stripe);
                g.fillRect(8, 8, size - 16, 22);
                g.setColor(new Color(255, 255, 255, 70));
                g.setStroke(new BasicStroke(3f));
                g.drawRect(14, 14, size - 28, size - 28);
            }

            String text = (rawMonogram == null || rawMonogram.isBlank())
                    ? "SC"
                    : rawMonogram.trim().toUpperCase(Locale.ROOT);
            if (text.length() > 3) {
                text = text.substring(0, 3);
            }
            int fontSize = text.length() <= 2 ? 62 : 48;
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, fontSize));
            g.setColor(Color.WHITE);
            FontMetrics fm = g.getFontMetrics();
            int tx = (size - fm.stringWidth(text)) / 2;
            int ty = ((size - fm.getHeight()) / 2) + fm.getAscent() + (crestShape ? -4 : 6);
            g.drawString(text, tx, ty);
        } finally {
            g.dispose();
        }

        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            ImageIO.write(img, "png", baos);
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to encode emblem PNG", ex);
        }
    }

    private static boolean matchesPrefix(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }
}
