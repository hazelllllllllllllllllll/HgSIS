package org.hydrogen.documents;

import com.openhtmltopdf.bidi.support.ICUBidiReorderer;
import com.openhtmltopdf.bidi.support.ICUBidiSplitter;
import com.openhtmltopdf.outputdevice.helper.BaseRendererBuilder.FSFontUseCase;
import com.openhtmltopdf.outputdevice.helper.BaseRendererBuilder.FontStyle;
import com.openhtmltopdf.outputdevice.helper.BaseRendererBuilder.TextDirection;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.apache.fontbox.ttf.CmapLookup;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Classpath-only font registry, ICU BiDi/Arabic shaping configurator, and composite CMAP verifier
 * for zero-egress multilingual PDF rendering ({@code en}, {@code es}, {@code ar}, {@code bn}).
 *
 * <p>All font assets are bundled strictly on the classpath under SIL OFL 1.1 (Noto Sans Arabic and
 * Noto Sans Bengali) alongside PDFBox's bundled Liberation Sans. Zero runtime network egress or
 * host-filesystem font loading is ever performed.
 */
public final class MultilingualFontRegistry {

    public static final String LIBERATION_SANS_RESOURCE =
            "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    public static final String NOTO_ARABIC_REGULAR_RESOURCE =
            "/org/hydrogen/documents/fonts/NotoSansArabic-Regular.ttf";
    public static final String NOTO_ARABIC_BOLD_RESOURCE =
            "/org/hydrogen/documents/fonts/NotoSansArabic-Bold.ttf";
    public static final String NOTO_BENGALI_REGULAR_RESOURCE =
            "/org/hydrogen/documents/fonts/NotoSansBengali-Regular.ttf";
    public static final String NOTO_BENGALI_BOLD_RESOURCE =
            "/org/hydrogen/documents/fonts/NotoSansBengali-Bold.ttf";
    public static final String OFL_LICENSE_RESOURCE =
            "/org/hydrogen/documents/fonts/OFL-LICENSE.txt";

    public static final String FAMILY_HYDROGEN_SANS = "Hydrogen Sans";
    public static final String FAMILY_LIBERATION_SANS = "Liberation Sans";
    public static final String FAMILY_NOTO_ARABIC = "Noto Sans Arabic";
    public static final String FAMILY_NOTO_BENGALI = "Noto Sans Bengali";

    public static final Set<String> SUPPORTED_PDF_LOCALES = Set.of("en", "es", "ar", "bn");

    private static final Set<FSFontUseCase> DOCUMENT_ONLY = EnumSet.of(FSFontUseCase.DOCUMENT);
    private static final Set<FSFontUseCase> DOCUMENT_AND_PRE_FALLBACK =
            EnumSet.of(FSFontUseCase.DOCUMENT, FSFontUseCase.FALLBACK_PRE);

    private static final FontAsset LIBERATION_SANS = loadFontAsset(LIBERATION_SANS_RESOURCE);
    private static final FontAsset NOTO_ARABIC_REGULAR = loadFontAsset(NOTO_ARABIC_REGULAR_RESOURCE);
    private static final FontAsset NOTO_ARABIC_BOLD = loadFontAsset(NOTO_ARABIC_BOLD_RESOURCE);
    private static final FontAsset NOTO_BENGALI_REGULAR = loadFontAsset(NOTO_BENGALI_REGULAR_RESOURCE);
    private static final FontAsset NOTO_BENGALI_BOLD = loadFontAsset(NOTO_BENGALI_BOLD_RESOURCE);

    private static final List<CmapLookup> COMPOSITE_CMAPS = List.of(
            LIBERATION_SANS.cmap(),
            NOTO_ARABIC_REGULAR.cmap(),
            NOTO_ARABIC_BOLD.cmap(),
            NOTO_BENGALI_REGULAR.cmap(),
            NOTO_BENGALI_BOLD.cmap()
    );

    private MultilingualFontRegistry() {}

    /**
     * Registers all bundled classpath TrueType fonts on {@code builder} with subset embedding and
     * pre-builtin fallback chaining so Latin, Arabic, and Bengali runs resolve automatically without
     * falling back to unembedded built-in Type-1 fonts.
     */
    public static void registerFonts(PdfRendererBuilder builder) {
        Objects.requireNonNull(builder, "builder");

        // Primary Latin/Extended-Latin/Cyrillic/Vietnamese font.
        registerWeightsAndStyles(builder, FAMILY_HYDROGEN_SANS, LIBERATION_SANS.bytes(), LIBERATION_SANS.bytes(), DOCUMENT_ONLY);
        registerWeightsAndStyles(builder, FAMILY_LIBERATION_SANS, LIBERATION_SANS.bytes(), LIBERATION_SANS.bytes(), DOCUMENT_AND_PRE_FALLBACK);

        // Bundled OFL Arabic static TTFs (regular + bold) with full U+0600..U+06FF, Presentation Forms-B, GSUB/GPOS.
        registerWeightsAndStyles(
                builder,
                FAMILY_NOTO_ARABIC,
                NOTO_ARABIC_REGULAR.bytes(),
                NOTO_ARABIC_BOLD.bytes(),
                DOCUMENT_AND_PRE_FALLBACK);

        // Bundled OFL Bengali static TTFs (regular + bold) with full U+0980..U+09FF and bng2 GSUB/GPOS tables.
        registerWeightsAndStyles(
                builder,
                FAMILY_NOTO_BENGALI,
                NOTO_BENGALI_REGULAR.bytes(),
                NOTO_BENGALI_BOLD.bytes(),
                DOCUMENT_AND_PRE_FALLBACK);
    }

    /**
     * Configures ICU BiDi splitting, Arabic contextual cursive joining/reordering, and base text
     * direction on {@code builder}.
     */
    public static void configureBidiAndShaping(PdfRendererBuilder builder, boolean rtl) {
        Objects.requireNonNull(builder, "builder");
        builder.useUnicodeBidiSplitter(new ICUBidiSplitter.ICUBidiSplitterFactory());
        builder.useUnicodeBidiReorderer(new ICUBidiReorderer());
        builder.defaultTextDirection(rtl ? TextDirection.RTL : TextDirection.LTR);
    }

    /**
     * Validates that {@code languageCode} belongs to the supported bundled PDF locales
     * ({@code en}, {@code es}, {@code ar}, {@code bn}) and returns the normalized base language code.
     */
    public static String requireSupportedPdfLocale(String languageCode, String documentLabel) {
        String baseLang = normalizeBaseLocale(languageCode);
        if (SUPPORTED_PDF_LOCALES.contains(baseLang)) {
            return baseLang;
        }
        throw new IllegalArgumentException(
                "Unsupported PDF locale '" + languageCode + "' for " + documentLabel
                        + ": zero-egress PDF rendering supports bundled locales ('en', 'es', 'ar', 'bn') only. "
                        + "Use the UTF-8 print view instead.");
    }

    /**
     * Normalizes a locale or BCP-47 tag (such as {@code "ar-SA"}, {@code "bn_BD"}, {@code "es-MX"})
     * to its lowercase base language subtag, defaulting blank/null inputs to {@code "en"}.
     */
    public static String normalizeBaseLocale(String languageCode) {
        if (languageCode == null || languageCode.isBlank()) {
            return "en";
        }
        String normalized = languageCode.strip().toLowerCase(Locale.ROOT).replace('_', '-');
        int dash = normalized.indexOf('-');
        return dash > 0 ? normalized.substring(0, dash) : normalized;
    }

    /**
     * Produces a canonical BCP-47 language tag suitable for PDF/UA {@code /Lang} catalog entries
     * ({@code en-US}, {@code es}, {@code ar}, {@code bn}, or validated region-qualified tags).
     */
    public static String toBcp47Tag(String languageCode) {
        if (languageCode == null || languageCode.isBlank()) {
            return "en-US";
        }
        String cleaned = languageCode.strip().replace('_', '-');
        String[] parts = cleaned.split("-");
        String base = parts[0].toLowerCase(Locale.ROOT);
        if (parts.length == 1) {
            return "en".equals(base) ? "en-US" : base;
        }
        String region = parts[1].toUpperCase(Locale.ROOT);
        if (region.matches("[A-Z]{2}|[0-9]{3}")) {
            return base + "-" + region;
        }
        return "en".equals(base) ? "en-US" : base;
    }

    /** Returns {@code true} if the language uses right-to-left layout ({@code ar}). */
    public static boolean isRtlLanguage(String languageCode) {
        return "ar".equals(normalizeBaseLocale(languageCode));
    }

    /** Returns {@code "rtl"} for RTL languages and {@code "ltr"} otherwise. */
    public static String textDirectionFor(String languageCode) {
        return isRtlLanguage(languageCode) ? "rtl" : "ltr";
    }

    /**
     * Returns {@code true} if at least one bundled classpath font (Liberation Sans, Noto Sans Arabic,
     * or Noto Sans Bengali) defines a non-zero glyph ID for {@code codePoint}.
     */
    public static boolean hasGlyph(int codePoint) {
        for (CmapLookup cmap : COMPOSITE_CMAPS) {
            if (cmap.getGlyphId(codePoint) != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Fails closed if any visible text character in {@code <body>} lacks a glyph across the
     * composite Liberation Sans + Noto Sans Arabic + Noto Sans Bengali CMAP chain, preventing silent
     * {@code '#'} substitution on official education records.
     */
    public static void verifyAllVisibleCharactersRepresentable(Document dom) {
        Objects.requireNonNull(dom, "dom");
        Node body = dom.getElementsByTagName("body").item(0);
        if (body == null) {
            return;
        }
        verifyNodeText(body);
    }

    /** Lists the bundled OFL font resource paths carried on the classpath. */
    public static List<String> bundledOflFontResources() {
        return List.of(
                NOTO_ARABIC_REGULAR_RESOURCE,
                NOTO_ARABIC_BOLD_RESOURCE,
                NOTO_BENGALI_REGULAR_RESOURCE,
                NOTO_BENGALI_BOLD_RESOURCE
        );
    }

    /** Returns whether the bundled font asset at {@code resourcePath} contains an OpenType {@code GSUB} table. */
    public static boolean hasOpenTypeGsubTable(String resourcePath) {
        FontAsset asset = switch (resourcePath) {
            case LIBERATION_SANS_RESOURCE -> LIBERATION_SANS;
            case NOTO_ARABIC_REGULAR_RESOURCE -> NOTO_ARABIC_REGULAR;
            case NOTO_ARABIC_BOLD_RESOURCE -> NOTO_ARABIC_BOLD;
            case NOTO_BENGALI_REGULAR_RESOURCE -> NOTO_BENGALI_REGULAR;
            case NOTO_BENGALI_BOLD_RESOURCE -> NOTO_BENGALI_BOLD;
            default -> throw new IllegalArgumentException("Unknown bundled font resource: " + resourcePath);
        };
        return asset.hasGsub();
    }

    /** Returns the raw byte size of a bundled font asset (for integrity/size verification). */
    public static int bundledFontByteSize(String resourcePath) {
        FontAsset asset = switch (resourcePath) {
            case LIBERATION_SANS_RESOURCE -> LIBERATION_SANS;
            case NOTO_ARABIC_REGULAR_RESOURCE -> NOTO_ARABIC_REGULAR;
            case NOTO_ARABIC_BOLD_RESOURCE -> NOTO_ARABIC_BOLD;
            case NOTO_BENGALI_REGULAR_RESOURCE -> NOTO_BENGALI_REGULAR;
            case NOTO_BENGALI_BOLD_RESOURCE -> NOTO_BENGALI_BOLD;
            default -> throw new IllegalArgumentException("Unknown bundled font resource: " + resourcePath);
        };
        return asset.bytes().length;
    }

    private static void registerWeightsAndStyles(
            PdfRendererBuilder builder,
            String family,
            byte[] regularBytes,
            byte[] boldBytes,
            Set<FSFontUseCase> useCases) {
        for (FontStyle style : new FontStyle[] {FontStyle.NORMAL, FontStyle.ITALIC}) {
            builder.useFont(() -> new ByteArrayInputStream(regularBytes), family, 400, style, true, useCases);
            builder.useFont(() -> new ByteArrayInputStream(boldBytes), family, 700, style, true, useCases);
        }
    }

    private static void verifyNodeText(Node node) {
        short type = node.getNodeType();
        if (type == Node.TEXT_NODE || type == Node.CDATA_SECTION_NODE) {
            String text = node.getNodeValue();
            if (text != null) {
                for (int i = 0; i < text.length(); ) {
                    int cp = text.codePointAt(i);
                    i += Character.charCount(cp);
                    if (isIgnorableForGlyphCheck(cp)) {
                        continue;
                    }
                    if (!hasGlyph(cp)) {
                        throw new DocumentRenderException(String.format(
                                Locale.ROOT,
                                "Unrepresentable Unicode character U+%04X in PDF document; cannot silently substitute '#'.",
                                cp));
                    }
                }
            }
            return;
        }
        if ("style".equalsIgnoreCase(node.getLocalName()) || "script".equalsIgnoreCase(node.getLocalName())) {
            return;
        }
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            verifyNodeText(children.item(i));
        }
    }

    private static boolean isIgnorableForGlyphCheck(int cp) {
        if (Character.isWhitespace(cp) || cp == 0x00A0 || cp == 0x00AD) {
            return true;
        }
        int charType = Character.getType(cp);
        return charType == Character.CONTROL || charType == Character.FORMAT;
    }

    private static FontAsset loadFontAsset(String resourcePath) {
        byte[] bytes;
        try (InputStream in = MultilingualFontRegistry.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Bundled classpath font not found: " + resourcePath);
            }
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read bundled classpath font: " + resourcePath, e);
        }
        if (bytes.length < 4) {
            throw new IllegalStateException("Bundled classpath font is truncated: " + resourcePath);
        }
        try (TrueTypeFont ttf = new TTFParser().parse(new RandomAccessReadBuffer(bytes))) {
            CmapLookup cmap = ttf.getUnicodeCmapLookup(false);
            if (cmap == null) {
                throw new IllegalStateException("Bundled font has no Unicode CMAP table: " + resourcePath);
            }
            boolean hasGsub = ttf.getTableMap() != null && ttf.getTableMap().containsKey("GSUB");
            return new FontAsset(bytes, cmap, hasGsub);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to parse bundled TrueType font: " + resourcePath, e);
        }
    }

    private record FontAsset(byte[] bytes, CmapLookup cmap, boolean hasGsub) {}
}
