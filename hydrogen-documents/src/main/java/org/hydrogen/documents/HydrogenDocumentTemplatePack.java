package org.hydrogen.documents;

import java.util.List;
import org.hydrogen.documents.template.IepPlanTemplate;
import org.hydrogen.documents.template.OfficialTranscriptTemplate;
import org.hydrogen.documents.template.ReportCardTemplate;
import org.hydrogen.documents.template.UnofficialTranscriptTemplate;
import org.hydrogen.spi.DocumentTemplatePack;

/**
 * Built-in default {@link DocumentTemplatePack} SPI implementation for Hydrogen SIS.
 *
 * <p>Discovered via {@link java.util.ServiceLoader} from
 * {@code META-INF/services/org.hydrogen.spi.DocumentTemplatePack}.
 */
public final class HydrogenDocumentTemplatePack implements DocumentTemplatePack {

    public static final String PACK_ID = "hydrogen-default";

    private static final List<DocumentTemplate> TEMPLATES = List.of(
            new DocumentTemplate(
                    DocumentKind.OFFICIAL_TRANSCRIPT,
                    OfficialTranscriptTemplate.class.getName(),
                    "/org/hydrogen/documents/css/official-transcript.css"
            ),
            new DocumentTemplate(
                    DocumentKind.UNOFFICIAL_TRANSCRIPT,
                    UnofficialTranscriptTemplate.class.getName(),
                    "/org/hydrogen/documents/css/unofficial-transcript.css"
            ),
            new DocumentTemplate(
                    DocumentKind.REPORT_CARD,
                    ReportCardTemplate.class.getName(),
                    "/org/hydrogen/documents/css/report-card.css"
            ),
            new DocumentTemplate(
                    DocumentKind.IEP,
                    IepPlanTemplate.class.getName(),
                    "/org/hydrogen/documents/css/iep-plan.css"
            )
    );

    @Override
    public String packId() {
        return PACK_ID;
    }

    @Override
    public List<DocumentTemplate> templates() {
        return TEMPLATES;
    }
}
