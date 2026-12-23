package org.hydrogen.documents.template;

import java.util.Objects;
import org.hydrogen.documents.MultilingualFontRegistry;
import org.hydrogen.documents.TranscriptDocument;
import org.hydrogen.documents.XmlEscaper;

/**
 * Precompiled XHTML template for {@code OFFICIAL_TRANSCRIPT}, stamping the mandatory
 * {@code 34 CFR § 99.33} FERPA non-redisclosure legend and supporting {@code en}, {@code es},
 * {@code ar} (RTL), and {@code bn}.
 */
public final class OfficialTranscriptTemplate {

    public static final String FERPA_REDISCLOSURE_NOTICE =
            "FERPA Notice (34 CFR 99.33): These education records are disclosed on the condition that the "
                    + "receiving party will not disclose them to any other party without prior written consent "
                    + "of the parent or eligible student, except as authorized by law.";

    private static final String FERPA_REDISCLOSURE_NOTICE_ES =
            "Aviso FERPA (34 CFR 99.33): Estos registros educativos se divulgan bajo la condición de que la "
                    + "parte receptora no los divulgará a terceros sin el consentimiento previo por escrito del "
                    + "padre o estudiante elegible, salvo lo autorizado por la ley.";

    private static final String FERPA_REDISCLOSURE_NOTICE_AR =
            "إشعار FERPA (34 CFR 99.33): يتم الإفصاح عن هذه السجلات التعليمية بشرط عدم قيام الجهة المستلمة "
                    + "بالإفصاح عنها لأي طرف آخر دون موافقة خطية مسبقة من ولي الأمر أو الطالب المؤهل، إلا وفقًا لما يجيزه القانون.";

    private static final String FERPA_REDISCLOSURE_NOTICE_BN =
            "FERPA বিজ্ঞপ্তি (34 CFR 99.33): এই শিক্ষাগত নথিগুলো এই শর্তে প্রদান করা হলো যে, আইন দ্বারা অনুমোদিত ক্ষেত্র ব্যতীত "
                    + "অভিভাবক বা যোগ্য শিক্ষার্থীর পূর্ব লিখিত সম্মতি ছাড়া গ্রহণকারী পক্ষ এগুলো অন্য কোনো পক্ষের কাছে প্রকাশ করবে না।";

    public String render(TranscriptDocument document) {
        return render(document, "en");
    }

    public String render(TranscriptDocument document, String languageCode) {
        Objects.requireNonNull(document, "document");
        String lang = MultilingualFontRegistry.requireSupportedPdfLocale(languageCode, "Official Academic Transcript");
        String xhtml = TranscriptXhtmlSupport.render(document, true, lang);
        String noticeText = switch (lang) {
            case "es" -> FERPA_REDISCLOSURE_NOTICE_ES;
            case "ar" -> FERPA_REDISCLOSURE_NOTICE_AR;
            case "bn" -> FERPA_REDISCLOSURE_NOTICE_BN;
            default -> FERPA_REDISCLOSURE_NOTICE;
        };
        String noticeBlock = "<div class=\"ferpa-redisclosure-notice\"><strong>"
                + XmlEscaper.escape(noticeText)
                + "</strong></div>\n";
        int closeBodyIdx = xhtml.lastIndexOf("</body>");
        if (closeBodyIdx >= 0) {
            return xhtml.substring(0, closeBodyIdx) + noticeBlock + xhtml.substring(closeBodyIdx);
        }
        return xhtml + noticeBlock;
    }
}
