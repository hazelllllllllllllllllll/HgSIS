package org.hydrogen.documents.template;

import java.util.Objects;
import org.hydrogen.documents.TranscriptDocument;

/**
 * Precompiled XHTML template for {@code UNOFFICIAL_TRANSCRIPT}.
 */
public final class UnofficialTranscriptTemplate {

    public String render(TranscriptDocument document) {
        Objects.requireNonNull(document, "document");
        return TranscriptXhtmlSupport.render(document, false);
    }
}
