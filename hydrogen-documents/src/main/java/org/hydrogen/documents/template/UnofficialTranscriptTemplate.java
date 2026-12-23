package org.hydrogen.documents.template;

import java.util.Objects;
import org.hydrogen.documents.MultilingualFontRegistry;
import org.hydrogen.documents.TranscriptDocument;

/**
 * Precompiled XHTML template for {@code UNOFFICIAL_TRANSCRIPT}.
 */
public final class UnofficialTranscriptTemplate {

    public String render(TranscriptDocument document) {
        return render(document, "en");
    }

    public String render(TranscriptDocument document, String languageCode) {
        Objects.requireNonNull(document, "document");
        String lang = MultilingualFontRegistry.requireSupportedPdfLocale(languageCode, "Unofficial Transcript");
        return TranscriptXhtmlSupport.render(document, false, lang);
    }
}
