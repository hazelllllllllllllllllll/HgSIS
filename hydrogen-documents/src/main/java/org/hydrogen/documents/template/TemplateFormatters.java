package org.hydrogen.documents.template;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.MultilingualFontRegistry;
import org.hydrogen.documents.XmlEscaper;

/**
 * Shared XML-safe formatting utilities for precompiled XHTML print templates,
 * including PDF/UA-1 semantic document headers and multilingual ({@code en}, {@code es},
 * {@code ar}, {@code bn}) directionality and font-stack styling.
 */
final class TemplateFormatters {

    static final String INTERNAL_PACK_CSS_HREF = "hydrogen://pack/active.css";

    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);
    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);
    private static final DateTimeFormatter UTC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.US).withZone(ZoneOffset.UTC);

    private static final String ARABIC_RTL_INLINE_CSS = """
              body {
                direction: rtl;
                text-align: right;
                font-family: "Noto Sans Arabic", "Hydrogen Sans", "Liberation Sans", sans-serif;
              }
              table.grid th, table.grid td { text-align: right; }
              .banner-date { text-align: left; }
            """;

    private static final String BENGALI_INLINE_CSS = """
              body {
                font-family: "Noto Sans Bengali", "Hydrogen Sans", "Liberation Sans", sans-serif;
              }
            """;

    private TemplateFormatters() {}

    static String esc(String raw) {
        return XmlEscaper.escape(raw);
    }

    static String escOrDash(String raw) {
        if (raw == null || raw.isBlank()) {
            return "-";
        }
        String escaped = XmlEscaper.escape(raw.strip());
        return escaped.isEmpty() ? "-" : escaped;
    }

    static String formatDate(LocalDate date) {
        return date == null ? "-" : SHORT_DATE.format(date);
    }

    static String formatLongDate(LocalDate date) {
        return date == null ? "-" : LONG_DATE.format(date);
    }

    static String formatUtcTimestamp(Instant instant) {
        return instant == null ? "-" : UTC_TIMESTAMP.format(instant);
    }

    static String formatGpa(BigDecimal gpa) {
        if (gpa == null) {
            return "N/A";
        }
        return gpa.setScale(3, RoundingMode.HALF_UP).toPlainString();
    }

    static String formatCredits(BigDecimal credits) {
        if (credits == null) {
            return "-";
        }
        return credits.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static String formatMinScale(BigDecimal value, int minScale) {
        if (value == null) {
            return "-";
        }
        return value.setScale(minScale, RoundingMode.HALF_UP).toPlainString();
    }

    static void appendMasthead(StringBuilder sb, DistrictHeader district) {
        appendMasthead(sb, district, "en");
    }

    static void appendMasthead(StringBuilder sb, DistrictHeader district, String languageCode) {
        String lang = MultilingualFontRegistry.normalizeBaseLocale(languageCode);
        String districtCodeLabel = switch (lang) {
            case "es" -> "Código de Distrito: ";
            case "ar" -> "رمز المنطقة: ";
            case "bn" -> "জেলা কোড: ";
            default -> "District Code: ";
        };
        String buildingCodeLabel = switch (lang) {
            case "es" -> "Código de Escuela: ";
            case "ar" -> "رمز المدرسة: ";
            case "bn" -> "বিদ্যালয় কোড: ";
            default -> "Building Code: ";
        };

        sb.append("<h1 class=\"masthead-district\">").append(esc(district.districtName()));
        if (!district.stateDistrictCode().isBlank()) {
            sb.append(" &#160;|&#160; ").append(esc(districtCodeLabel)).append(esc(district.stateDistrictCode()));
        }
        sb.append("</h1>\n");

        if (!district.schoolName().isBlank() || !district.buildingCode().isBlank()) {
            sb.append("<div class=\"masthead-school\">");
            if (!district.schoolName().isBlank()) {
                sb.append(esc(district.schoolName()));
            }
            if (!district.buildingCode().isBlank()) {
                if (!district.schoolName().isBlank()) {
                    sb.append(" &#160;|&#160; ");
                }
                sb.append(esc(buildingCodeLabel)).append(esc(district.buildingCode()));
            }
            if (!district.schoolAddress().isBlank()) {
                sb.append(" &#160;|&#160; ").append(esc(district.schoolAddress()));
            }
            if (!district.schoolPhone().isBlank()) {
                sb.append(" &#160;|&#160; ").append(esc(district.schoolPhone()));
            }
            sb.append("</div>\n");
        }
    }

    static void openDocument(StringBuilder sb, String title) {
        openDocument(sb, title, "en");
    }

    static void openDocument(StringBuilder sb, String title, String languageCode) {
        String lang = MultilingualFontRegistry.normalizeBaseLocale(languageCode);
        String dir = MultilingualFontRegistry.textDirectionFor(lang);
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\" lang=\"").append(esc(lang))
                .append("\" dir=\"").append(dir).append("\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(esc(title)).append("</title>\n")
                .append("  <style type=\"text/css\">h1.masthead-district, h2.section-heading { font-size: inherit; margin: 0; font-weight: bold; }</style>\n")
                .append("  <link rel=\"stylesheet\" type=\"text/css\" href=\"").append(INTERNAL_PACK_CSS_HREF).append("\" />\n");
        if ("ar".equals(lang)) {
            sb.append("  <style type=\"text/css\">\n")
                    .append(ARABIC_RTL_INLINE_CSS)
                    .append("  </style>\n");
        } else if ("bn".equals(lang)) {
            sb.append("  <style type=\"text/css\">\n")
                    .append(BENGALI_INLINE_CSS)
                    .append("  </style>\n");
        }
        sb.append("</head>\n")
                .append("<body>\n");
    }

    static void closeDocument(StringBuilder sb) {
        sb.append("</body>\n</html>\n");
    }
}
