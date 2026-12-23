package org.hydrogen.documents.template;

import static org.hydrogen.documents.template.TemplateFormatters.appendMasthead;
import static org.hydrogen.documents.template.TemplateFormatters.closeDocument;
import static org.hydrogen.documents.template.TemplateFormatters.esc;
import static org.hydrogen.documents.template.TemplateFormatters.formatUtcTimestamp;
import static org.hydrogen.documents.template.TemplateFormatters.openDocument;

import java.util.List;
import java.util.Objects;
import org.hydrogen.documents.TabularReportDocument;

/**
 * Precompiled XHTML template for custom M4 tabular report PDF exports.
 */
public final class TabularReportTemplate {

    public String render(TabularReportDocument doc) {
        Objects.requireNonNull(doc, "document");
        StringBuilder sb = new StringBuilder(4096);
        openDocument(sb, doc.title());

        appendMasthead(sb, doc.district());
        sb.append("<h2 class=\"report-title\">").append(esc(doc.title())).append("</h2>\n");

        sb.append("<div class=\"report-meta\">");
        if (!doc.subtitle().isBlank()) {
            sb.append(esc(doc.subtitle())).append(" &#160;|&#160; ");
        }
        sb.append("Generated: ").append(esc(formatUtcTimestamp(doc.generatedAt())))
                .append(" &#160;|&#160; Rows: ").append(doc.rows().size())
                .append("</div>\n");

        if (doc.columns().isEmpty() && doc.rows().isEmpty()) {
            sb.append("<p class=\"muted\">Query returned 0 rows.</p>\n");
        } else {
            sb.append("<table class=\"grid\">\n");
            if (!doc.columns().isEmpty()) {
                sb.append("  <thead><tr>");
                for (String col : doc.columns()) {
                    sb.append("<th scope=\"col\">").append(esc(col)).append("</th>");
                }
                sb.append("</tr></thead>\n");
            }
            sb.append("  <tbody>\n");
            if (doc.rows().isEmpty()) {
                int colSpan = Math.max(1, doc.columns().size());
                sb.append("    <tr><td colspan=\"").append(colSpan)
                        .append("\" class=\"muted\">Query returned 0 rows.</td></tr>\n");
            } else {
                int colCount = doc.columns().size();
                for (List<String> row : doc.rows()) {
                    sb.append("    <tr>");
                    int cells = colCount > 0 ? Math.max(colCount, row.size()) : row.size();
                    for (int i = 0; i < cells; i++) {
                        String cell = i < row.size() ? row.get(i) : "";
                        sb.append("<td>").append(esc(cell)).append("</td>");
                    }
                    sb.append("</tr>\n");
                }
            }
            sb.append("  </tbody>\n</table>\n");
        }

        closeDocument(sb);
        return sb.toString();
    }
}
