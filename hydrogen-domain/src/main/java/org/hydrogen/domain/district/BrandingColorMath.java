package org.hydrogen.domain.district;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Pure-Java brand color validation, Tier-3 teal hue lock, WCAG 2.1 AA contrast clamping, and
 * dynamic {@code /branding/theme.css} palette generation for district and school custom hex colors.
 *
 * <p>Invariants:
 * <ul>
 *   <li>Teal hues ({@code 155°..195°} with saturation {@code >= 20%}) are strictly rejected to
 *       preserve the Tier-3 confidential compartment color lock across the entire application.</li>
 *   <li>Every derived {@code --accent} color meets {@code >= 4.5:1} contrast against white
 *       ({@code #FFFFFF}) so header bars, buttons, and auth hero panels stay WCAG 2.1 AA legible.</li>
 *   <li>Every derived {@code --accent-light} color meets {@code >= 4.5:1} contrast against dark
 *       surface {@code #2B2B2B} so dark-mode links and focus rings stay WCAG 2.1 AA legible.</li>
 * </ul>
 */
public final class BrandingColorMath {

    private static final Pattern HEX_PATTERN = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    private static final double MIN_CONTRAST_AA = 4.5;
    private static final double TEAL_HUE_MIN = 155.0;
    private static final double TEAL_HUE_MAX = 195.0;
    private static final double TEAL_SAT_MIN = 0.20;

    /** Luminance of #2B2B2B (dark-mode card background in tokens.css). */
    private static final double DARK_SURFACE_LUMINANCE = relativeLuminance(0x2B, 0x2B, 0x2B);

    private BrandingColorMath() {}

    /** Four derived CSS custom property shades matching {@code tokens.css}. */
    public record DerivedPalette(
            String accent,
            String accentDark,
            String accentLight,
            String accentTint) {}

    /** Validation result for a user-supplied custom hex string. */
    public record HexValidationResult(boolean valid, String normalizedHex, String errorMessage) {
        public static HexValidationResult ok(String hex) {
            return new HexValidationResult(true, hex, null);
        }

        public static HexValidationResult error(String msg) {
            return new HexValidationResult(false, null, msg);
        }
    }

    /**
     * Validates a custom {@code #RRGGBB} color string (or returns {@code ok(null)} when blank).
     * Rejects malformed hex values and teal hues reserved for Tier-3 confidential records.
     */
    public static HexValidationResult validateCustomHex(String raw) {
        if (raw == null || raw.isBlank()) {
            return HexValidationResult.ok(null);
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("#")) {
            trimmed = "#" + trimmed;
        }
        if (!HEX_PATTERN.matcher(trimmed).matches()) {
            return HexValidationResult.error("Custom color must be a 6-digit hex code such as #7A1C24.");
        }
        String normalized = trimmed.toUpperCase(Locale.ROOT);
        int[] rgb = parseRgb(normalized);
        if (isTealHue(rgb[0], rgb[1], rgb[2])) {
            return HexValidationResult.error(
                    "Teal shades are reserved exclusively for Tier-3 confidential records. Choose a non-teal brand color.");
        }
        return HexValidationResult.ok(normalized);
    }

    /** Returns {@code true} if an RGB color falls inside the reserved Tier-3 teal hue band. */
    public static boolean isTealHue(int r, int g, int b) {
        double[] hsl = rgbToHsl(r, g, b);
        double hue = hsl[0];
        double sat = hsl[1];
        return sat >= TEAL_SAT_MIN && hue >= TEAL_HUE_MIN && hue <= TEAL_HUE_MAX;
    }

    /**
     * Derives contrast-verified {@code --accent}, {@code --accent-dark}, {@code --accent-light},
     * and {@code --accent-tint} hex values from a validated {@code #RRGGBB} base color.
     */
    public static DerivedPalette derivePalette(String validHex) {
        HexValidationResult check = validateCustomHex(validHex);
        if (!check.valid() || check.normalizedHex() == null) {
            throw new IllegalArgumentException(
                    check.errorMessage() != null ? check.errorMessage() : "Hex color is required.");
        }
        int[] baseRgb = parseRgb(check.normalizedHex());
        double[] baseHsl = rgbToHsl(baseRgb[0], baseRgb[1], baseRgb[2]);

        // 1. Clamp lightness downward until contrast against #FFFFFF is >= 4.5:1
        int[] accentRgb = baseRgb;
        double l = baseHsl[2];
        while (contrastWithWhite(accentRgb[0], accentRgb[1], accentRgb[2]) < MIN_CONTRAST_AA && l > 0.04) {
            l = Math.max(0.04, l - 0.015);
            accentRgb = hslToRgb(baseHsl[0], baseHsl[1], l);
        }

        // 2. --accent-dark: blend 22% toward #000000 (hover states & chevron bands)
        int[] darkRgb = blend(accentRgb, new int[] {0, 0, 0}, 0.22);

        // 3. --accent-light: step lightness up until contrast against #2B2B2B is >= 4.5:1
        double lightL = Math.max(l, 0.50);
        int[] lightRgb = hslToRgb(baseHsl[0], Math.min(baseHsl[1], 0.72), lightL);
        while (contrastWithDarkSurface(lightRgb[0], lightRgb[1], lightRgb[2]) < MIN_CONTRAST_AA && lightL < 0.94) {
            lightL = Math.min(0.94, lightL + 0.015);
            lightRgb = hslToRgb(baseHsl[0], Math.min(baseHsl[1], 0.72), lightL);
        }

        // 4. --accent-tint: pale light-mode surface (blend 88% toward #FFFFFF)
        int[] tintRgb = blend(accentRgb, new int[] {255, 255, 255}, 0.88);

        return new DerivedPalette(
                formatHex(accentRgb),
                formatHex(darkRgb),
                formatHex(lightRgb),
                formatHex(tintRgb));
    }

    /** Maps the 11 contrast-verified non-teal preset keys to their base {@code tokens.css} hex color. */
    public static String presetHex(String presetKey) {
        if (presetKey == null) {
            return "#0072C6";
        }
        return switch (presetKey.trim().toLowerCase(Locale.ROOT)) {
            case "indigo" -> "#2B579A";
            case "green" -> "#217346";
            case "purple" -> "#80397B";
            case "deep_purple" -> "#5C2D91";
            case "pink" -> "#D80073";
            case "red" -> "#E51400";
            case "deep_orange" -> "#C43E1C";
            case "orange" -> "#B35900";
            case "blue_grey" -> "#647687";
            case "brown" -> "#825A2C";
            default -> "#0072C6";
        };
    }

    /**
     * Generates deterministic CSS custom property rules for the district custom color and all
     * schools with custom hex overrides, matching {@code [class*="school-color--"]} in {@code tokens.css}.
     */
    public static String renderThemeCss(String districtCustomHex, Map<Long, String> schoolCustomHexes) {
        StringBuilder css = new StringBuilder();
        css.append("/* Dynamic district & school brand colors (WCAG 2.1 AA contrast-verified, teal-locked) */\n");

        if (districtCustomHex != null && validateCustomHex(districtCustomHex).valid()) {
            DerivedPalette p = derivePalette(districtCustomHex);
            appendPaletteBlock(css, ".school-color--custom-district", p);
        }

        if (schoolCustomHexes != null && !schoolCustomHexes.isEmpty()) {
            TreeMap<Long, String> sorted = new TreeMap<>(schoolCustomHexes);
            for (var entry : sorted.entrySet()) {
                Long schoolId = entry.getKey();
                String hex = entry.getValue();
                if (schoolId == null || schoolId <= 0 || hex == null || hex.isBlank()) {
                    continue;
                }
                if (validateCustomHex(hex).valid()) {
                    DerivedPalette p = derivePalette(hex);
                    appendPaletteBlock(css, ".school-color--school-" + schoolId, p);
                }
            }
        }
        return css.toString();
    }

    /** Computes a short deterministic version token for cache-busting {@code /branding/theme.css?v=...}. */
    public static String computeThemeVersion(String districtCustomHex, Map<Long, String> schoolCustomHexes) {
        boolean hasDistrict = districtCustomHex != null && !districtCustomHex.isBlank();
        boolean hasSchool = false;
        TreeMap<Long, String> sorted = new TreeMap<>();
        if (schoolCustomHexes != null) {
            for (var e : schoolCustomHexes.entrySet()) {
                if (e.getKey() != null && e.getKey() > 0 && e.getValue() != null && !e.getValue().isBlank()) {
                    sorted.put(e.getKey(), e.getValue().trim().toUpperCase(Locale.ROOT));
                    hasSchool = true;
                }
            }
        }
        if (!hasDistrict && !hasSchool) {
            return null;
        }
        StringBuilder seed = new StringBuilder("v1|");
        seed.append(hasDistrict ? districtCustomHex.trim().toUpperCase(Locale.ROOT) : "");
        for (var e : sorted.entrySet()) {
            seed.append('|').append(e.getKey()).append('=').append(e.getValue());
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(seed.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /** WCAG 2.1 contrast ratio against white (#FFFFFF). */
    public static double contrastWithWhite(int r, int g, int b) {
        double lum = relativeLuminance(r, g, b);
        return (1.0 + 0.05) / (lum + 0.05);
    }

    /** WCAG 2.1 contrast ratio against dark card surface (#2B2B2B). */
    public static double contrastWithDarkSurface(int r, int g, int b) {
        double lum = relativeLuminance(r, g, b);
        double hi = Math.max(lum, DARK_SURFACE_LUMINANCE);
        double lo = Math.min(lum, DARK_SURFACE_LUMINANCE);
        return (hi + 0.05) / (lo + 0.05);
    }

    private static void appendPaletteBlock(StringBuilder css, String selector, DerivedPalette p) {
        css.append(selector).append(" {\n")
                .append("  --accent: ").append(p.accent()).append(";\n")
                .append("  --accent-dark: ").append(p.accentDark()).append(";\n")
                .append("  --accent-light: ").append(p.accentLight()).append(";\n")
                .append("  --accent-tint: ").append(p.accentTint()).append(";\n")
                .append("}\n");
    }

    static int[] parseRgb(String hex) {
        int r = Integer.parseInt(hex.substring(1, 3), 16);
        int g = Integer.parseInt(hex.substring(3, 5), 16);
        int b = Integer.parseInt(hex.substring(5, 7), 16);
        return new int[] {r, g, b};
    }

    private static String formatHex(int[] rgb) {
        return String.format(Locale.ROOT, "#%02X%02X%02X",
                clampByte(rgb[0]), clampByte(rgb[1]), clampByte(rgb[2]));
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }

    private static int[] blend(int[] from, int[] to, double ratio) {
        return new int[] {
                (int) Math.round(from[0] * (1.0 - ratio) + to[0] * ratio),
                (int) Math.round(from[1] * (1.0 - ratio) + to[1] * ratio),
                (int) Math.round(from[2] * (1.0 - ratio) + to[2] * ratio)
        };
    }

    private static double relativeLuminance(int r, int g, int b) {
        double rl = linearizeChannel(r / 255.0);
        double gl = linearizeChannel(g / 255.0);
        double bl = linearizeChannel(b / 255.0);
        return 0.2126 * rl + 0.7152 * gl + 0.0722 * bl;
    }

    private static double linearizeChannel(double c) {
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /** Returns {@code [hueDegrees 0..360, saturation 0..1, lightness 0..1]}. */
    static double[] rgbToHsl(int r, int g, int b) {
        double rf = r / 255.0;
        double gf = g / 255.0;
        double bf = b / 255.0;
        double max = Math.max(rf, Math.max(gf, bf));
        double min = Math.min(rf, Math.min(gf, bf));
        double l = (max + min) / 2.0;
        double d = max - min;
        if (d < 1e-9) {
            return new double[] {0.0, 0.0, l};
        }
        double s = l > 0.5 ? d / (2.0 - max - min) : d / (max + min);
        double h;
        if (max == rf) {
            h = ((gf - bf) / d) + (gf < bf ? 6.0 : 0.0);
        } else if (max == gf) {
            h = ((bf - rf) / d) + 2.0;
        } else {
            h = ((rf - gf) / d) + 4.0;
        }
        h *= 60.0;
        return new double[] {h, s, l};
    }

    private static int[] hslToRgb(double hDeg, double s, double l) {
        double h = ((hDeg % 360.0) + 360.0) % 360.0 / 360.0;
        if (s <= 1e-9) {
            int v = (int) Math.round(l * 255.0);
            return new int[] {v, v, v};
        }
        double q = l < 0.5 ? l * (1.0 + s) : l + s - l * s;
        double p = 2.0 * l - q;
        return new int[] {
                (int) Math.round(hue2rgb(p, q, h + 1.0 / 3.0) * 255.0),
                (int) Math.round(hue2rgb(p, q, h) * 255.0),
                (int) Math.round(hue2rgb(p, q, h - 1.0 / 3.0) * 255.0)
        };
    }

    private static double hue2rgb(double p, double q, double t) {
        double x = t;
        if (x < 0.0) x += 1.0;
        if (x > 1.0) x -= 1.0;
        if (x < 1.0 / 6.0) return p + (q - p) * 6.0 * x;
        if (x < 1.0 / 2.0) return q;
        if (x < 2.0 / 3.0) return p + (q - p) * (2.0 / 3.0 - x) * 6.0;
        return p;
    }
}
