package org.hydrogen.documents;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.lang.reflect.RecordComponent;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Enforces the pure-JVM boundary of {@code hydrogen-documents}: zero Spring, zero JDBC/JPA,
 * zero Jackson 2, and zero coupling to {@code hydrogen-core}, {@code hydrogen-db}, or {@code hydrogen-domain}.
 */
class DocumentsBoundaryArchitectureTest {

    private static final ArchRule NO_FORBIDDEN_DEPENDENCIES = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.springframework..",
                    "java.sql..",
                    "javax.sql..",
                    "jakarta.persistence..",
                    "javax.persistence..",
                    "org.hibernate..",
                    "com.fasterxml.jackson..",
                    "jakarta.servlet..",
                    "javax.servlet..",
                    "org.hydrogen.core..",
                    "org.hydrogen.db..",
                    "org.hydrogen.domain..",
                    "org.hydrogen.web..",
                    "org.hydrogen.reporting..",
                    "org.hydrogen.worker..",
                    "org.hydrogen.hub..",
                    "org.hydrogen.app..");

    @Test
    void mainClassesHaveZeroSpringJdbcJpaJackson2OrHostModuleDependencies() throws URISyntaxException {
        JavaClasses classes = new ClassFileImporter().importPath(classesDir(PdfDocumentRenderer.class));

        assertThat(classes.contain(PdfDocumentRenderer.class)).isTrue();
        assertThat(classes.contain(HydrogenDocumentTemplatePack.class)).isTrue();
        assertThat(classes.contain(TranscriptDocument.class)).isTrue();
        assertThat(classes.contain(ReportCardDocument.class)).isTrue();
        assertThat(classes.contain(IepPlanDocument.class)).isTrue();
        assertThat(classes.contain(TabularReportDocument.class)).isTrue();
        assertThat(classes.size()).as("imported main class count").isGreaterThanOrEqualTo(10);

        NO_FORBIDDEN_DEPENDENCIES.check(classes);
    }

    @Test
    void negativeControlCatchesForbiddenSpringJdbcAndJacksonDependencies() throws URISyntaxException {
        JavaClasses control = new ClassFileImporter().importPath(classesDir(JdbcControlFixture.class));
        assertThat(control.contain(JdbcControlFixture.class)).isTrue();

        EvaluationResult evaluation = NO_FORBIDDEN_DEPENDENCIES.evaluate(control);

        assertThat(evaluation.hasViolation())
                .as("negative control fixture with java.sql dependency must violate boundary rule")
                .isTrue();
    }

    @Test
    void mainClassesDependOnlyOnHydrogenSpiOpenHtmlToPdfPdfBoxAndJdkXml() throws URISyntaxException {
        JavaClasses classes = new ClassFileImporter().importPath(classesDir(PdfDocumentRenderer.class));

        noClasses()
                .should().dependOnClassesThat().resideOutsideOfPackages(
                        "org.hydrogen.documents..",
                        "org.hydrogen.spi..",
                        "com.openhtmltopdf..",
                        "com.ibm.icu..",
                        "org.apache.pdfbox..",
                        "org.apache.fontbox..",
                        "java..",
                        "javax.xml..",
                        "org.w3c.dom..",
                        "org.xml.sax..")
                .allowEmptyShould(false)
                .check(classes);
    }

    @Test
    void iepPlanDocumentExcludesClinicalAndPsychotherapyNoteFields() {
        var componentNames = Arrays.stream(IepPlanDocument.class.getRecordComponents())
                .map(RecordComponent::getName)
                .map(String::toLowerCase)
                .toList();

        assertThat(componentNames)
                .noneMatch(name -> name.contains("clinical")
                        || name.contains("psychotherapy")
                        || name.contains("therapy")
                        || name.contains("privatenote")
                        || name.contains("counselingnote"));
    }

    private static Path classesDir(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Lives strictly in test sources as a negative control for ArchUnit rule non-vacuity. */
    static final class JdbcControlFixture {
        java.sql.Connection forbiddenJdbcConnection;
    }
}
