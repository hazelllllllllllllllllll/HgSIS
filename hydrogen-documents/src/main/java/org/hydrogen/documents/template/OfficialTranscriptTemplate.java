package org.hydrogen.documents.template;

import java.util.Objects;
import org.hydrogen.documents.TranscriptDocument;
import org.hydrogen.documents.XmlEscaper;

/**
 * Precompiled XHTML template for {@code OFFICIAL_TRANSCRIPT}, stamping the mandatory
 * {@code 34 CFR § 99.33} FERPA non-redisclosure legend.
 */
public final class OfficialTranscriptTemplate {

    public static final String FERPA_REDISCLOSURE_NOTICE =
            "FERPA Notice (34 CFR 99.33): These education records are disclosed on the condition that the "
                    + "receiving party will not disclose them to any other party without prior written consent "
                    + "of the parent or eligible student, except as authorized by law.";

    public String render(TranscriptDocument document) {
        Objects.requireNonNull(document, "document");
        String xhtml = TranscriptXhtmlSupport.render(document, true);
        String noticeBlock = "<div class=\"ferpa-redisclosure-notice\"><strong>"
                + XmlEscaper.escape(FERPA_REDISCLOSURE_NOTICE)
                + "</strong></div>\n";
        int closeBodyIdx = xhtml.lastIndexOf("</body>");
        if (closeBodyIdx >= 0) {
            return xhtml.substring(0, closeBodyIdx) + noticeBlock + xhtml.substring(closeBodyIdx);
        }
        return xhtml + noticeBlock;
    }
}
