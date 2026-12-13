package org.hydrogen.documents.template;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.XmlEscaper;

/**
 * Shared XML-safe formatting utilities for precompiled XHTML print templates.
 */
final class TemplateFormatters {

    static final String INTERNAL_PACK_CSS_HREF = "hydrogen://pack/active.css";

    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);
    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);
    private static final DateTimeFormatter UTC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.US).withZone(ZoneOffset.UTC);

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
        return formatMinScale(gpa, 3);
    }

    static String formatCredits(BigDecimal credits) {
        if (credits == null) {
            return "-";
        }
        return formatMinScale(credits, 2);
    }

    static String formatMinScale(BigDecimal value, int minScale) {
        if (value == null) {
            return "-";
        }
        BigDecimal scaled = value.scale() >= minScale ? value : value.setScale(minScale, RoundingMode.HALF_UP);
        return scaled.toPlainString();
    }

    static void appendMasthead(StringBuilder sb, DistrictHeader district) {
        sb.append("<div class=\"masthead-district\">").append(esc(district.districtName()));
        if (!district.stateDistrictCode().isBlank()) {
            sb.append(" &#160;|&#160; District Code: ").append(esc(district.stateDistrictCode()));
        }
        sb.append("</div>\n");

        if (!district.schoolName().isBlank() || !district.buildingCode().isBlank()) {
            sb.append("<div class=\"masthead-school\">");
            if (!district.schoolName().isBlank()) {
                sb.append(esc(district.schoolName()));
            }
            if (!district.buildingCode().isBlank()) {
                if (!district.schoolName().isBlank()) {
                    sb.append(" &#160;|&#160; ");
                }
                sb.append("Building Code: ").append(esc(district.buildingCode()));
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
        sb.append("<html xmlns=\"http://www.w3.org/1999/xhtml\">\n")
                .append("<head>\n")
                .append("  <meta http-equiv=\"Content-Type\" content=\"application/xhtml+xml; charset=UTF-8\" />\n")
                .append("  <title>").append(esc(title)).append("</title>\n")
                .append("  <link rel=\"stylesheet\" type=\"text/css\" href=\"").append(INTERNAL_PACK_CSS_HREF).append("\" />\n")
                .append("</head>\n")
                .append("<body>\n");
    }

    static void closeDocument(StringBuilder sb) {
        sb.append("</body>\n</html>\n");
    }
}
