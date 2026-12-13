package org.hydrogen.spi;

import java.util.List;
import java.util.Objects;

/**
 * A district-branded print pack (official transcript, report card, IEP) shipped as a signed JAR of precompiled
 * template bytecode, so a district changes its paperwork without forking the core and without runtime template errors.
 */
public interface DocumentTemplatePack extends SpiComponent {

    /** Stable id of the pack, e.g. {@code templates-thurston}. */
    String packId();

    List<DocumentTemplate> templates();

    enum DocumentKind { OFFICIAL_TRANSCRIPT, UNOFFICIAL_TRANSCRIPT, REPORT_CARD, IEP }

    /**
     * @param kind         which document this template renders
     * @param renderClass  fully qualified class of the precompiled template inside the pack JAR
     * @param styleSheet   classpath resource of the PDF CSS inside the pack JAR
     */
    record DocumentTemplate(DocumentKind kind, String renderClass, String styleSheet) {
        public DocumentTemplate {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(renderClass, "renderClass");
            Objects.requireNonNull(styleSheet, "styleSheet");
        }
    }
}
