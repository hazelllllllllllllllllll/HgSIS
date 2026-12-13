package org.hydrogen.documents.template;

import java.util.Objects;
import org.hydrogen.documents.TranscriptDocument;

/**
 * Precompiled XHTML template for {@code OFFICIAL_TRANSCRIPT}.
 */
public final class OfficialTranscriptTemplate {

    public String render(TranscriptDocument document) {
        Objects.requireNonNull(document, "document");
        return TranscriptXhtmlSupport.render(document, true);
    }
}
