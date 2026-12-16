package org.hydrogen.cepi.mi;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.math.BigDecimal;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import org.hydrogen.cepi.mi.cteis.CteisRecord;
import org.hydrogen.cepi.mi.cteis.CteisSubmission;
import org.hydrogen.cepi.mi.eem.EemEntity;
import org.hydrogen.cepi.mi.eem.EemEntityStatus;
import org.hydrogen.cepi.mi.eem.EemEntityType;
import org.hydrogen.cepi.mi.msds.MsdsCollectionType;
import org.hydrogen.cepi.mi.msds.MsdsStudentRecord;
import org.hydrogen.cepi.mi.msds.MsdsSubmission;
import org.hydrogen.cepi.mi.msds.MsdsXmlGenerator;
import org.hydrogen.cepi.mi.rep.RepStaffRecord;
import org.hydrogen.cepi.mi.rep.RepSubmission;
import org.hydrogen.cepi.mi.rep.RepXmlGenerator;
import org.hydrogen.cepi.mi.tsdl.TsdlCourseRecord;
import org.hydrogen.cepi.mi.tsdl.TsdlSubmission;
import org.hydrogen.cepi.mi.tsdl.TsdlXmlGenerator;
import org.hydrogen.cepi.mi.validation.CepiSubmissionValidator;
import org.hydrogen.cepi.mi.validation.CepiValidationException;
import org.hydrogen.cepi.mi.xml.CepiXmlVerifier;
import org.hydrogen.spi.FeedExportProvider;
import org.hydrogen.spi.FeedExportProvider.ExportedFeed;
import org.hydrogen.spi.SpiVersion;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies {@link ServiceLoader} SPI registration of {@link MichiganCepiFeedProvider} ({@code mi-cepi-xml})
 * and enforces the pure-JVM ArchUnit bytecode boundary for {@code hydrogen-cepi-mi}.
 */
class CepiFeedSpiAndBoundaryTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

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

    // ---- ServiceLoader SPI Discovery & Functional Export Tests -----------------------------------------

    @Test
    void serviceLoaderDiscoversMichiganCepiFeedProvider() {
        List<FeedExportProvider> providers = ServiceLoader.load(FeedExportProvider.class)
                .stream()
                .map(ServiceLoader.Provider::get)
                .toList();

        assertThat(providers)
                .extracting(FeedExportProvider::feedId)
                .contains(MichiganCepiFeedProvider.FEED_ID);

        FeedExportProvider provider = providers.stream()
                .filter(p -> MichiganCepiFeedProvider.FEED_ID.equals(p.feedId()))
                .findFirst()
                .orElseThrow();

        assertThat(provider).isInstanceOf(MichiganCepiFeedProvider.class);
        assertThat(provider.spiVersion()).isEqualTo(SpiVersion.CURRENT);
    }

    @Test
    void feedProviderExportsValidMsdsTsdlAndRepXmlWithEemCrossCheck() throws Exception {
        FeedExportProvider provider = loadProvider();
        String eemJson = JSON.writeValueAsString(List.of(
                new EemEntity("82110", null, "South Redford", EemEntityType.DISTRICT, EemEntityStatus.ACTIVE, "PK", "12"),
                new EemEntity("82110", "01234", "Thurston HS", EemEntityType.BUILDING, EemEntityStatus.ACTIVE, "09", "12")));

        MsdsSubmission msds = new MsdsSubmission(
                MsdsCollectionType.FALL_GENERAL, "Fall", "2025-2026", "82110", "D",
                LocalDate.of(2025, 10, 1),
                List.of(new MsdsStudentRecord(
                        "1234567890", "S-1", "Avery", null, "Patel", null,
                        LocalDate.of(2011, 3, 12), "F", "82110", "01234", "10",
                        LocalDate.of(2025, 9, 1), "01", null, null, "14",
                        new BigDecimal("1.00"), false, null, null, null,
                        false, null, null, false, "N", false, null)));

        ExportedFeed msdsFeed = provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "msds",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, JSON.writeValueAsString(msds),
                MichiganCepiFeedProvider.PARAM_EEM_ENTITIES, eemJson));

        assertThat(msdsFeed.mediaType()).isEqualTo("application/xml");
        assertThat(msdsFeed.fileName()).isEqualTo("mi-cepi-msds-82110-2025-2026.xml");
        assertThat(CepiXmlVerifier.parseSecurely(msdsFeed.content()).getDocumentElement().getTagName())
                .isEqualTo("FallGeneralCollectionGroup");

        TsdlSubmission tsdl = new TsdlSubmission(
                "2025-2026", "EOY", "82110", LocalDate.of(2026, 6, 15),
                List.of(new TsdlCourseRecord(
                        "1234567890", "765432", "82110", "01234", "02052", "02",
                        "MATH-101", "Algebra I", "CP", BigDecimal.ONE, BigDecimal.ONE, "A",
                        false, false, false, "FY")));
        ExportedFeed tsdlFeed = provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "tsdl",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, JSON.writeValueAsString(tsdl),
                MichiganCepiFeedProvider.PARAM_EEM_ENTITIES, eemJson));
        assertThat(tsdlFeed.mediaType()).isEqualTo("application/xml");
        assertThat(new String(tsdlFeed.content(), StandardCharsets.UTF_8)).contains("<TSDLGroup");

        RepSubmission rep = new RepSubmission(
                "2025-2026", "Fall", "82110", LocalDate.of(2025, 12, 1),
                List.of(new RepStaffRecord(
                        "765432", "Morgan", null, "Chen", null, LocalDate.of(1988, 7, 19),
                        "82110", "01234", "00010", new BigDecimal("1.00"), "CERTIFIED", "MI-8812")));
        ExportedFeed repFeed = provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "rep",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, JSON.writeValueAsString(rep),
                MichiganCepiFeedProvider.PARAM_EEM_ENTITIES, eemJson,
                MichiganCepiFeedProvider.PARAM_FILE_NAME, "custom-rep.xml"));
        assertThat(repFeed.mediaType()).isEqualTo("application/xml");
        assertThat(repFeed.fileName()).isEqualTo("custom-rep.xml");
        assertThat(new String(repFeed.content(), StandardCharsets.UTF_8)).contains("<REPCollection");

        CteisSubmission cteis = new CteisSubmission(
                "2025-2026", "82110", LocalDate.of(2026, 6, 15),
                List.of(new CteisRecord(
                        "1234567890", "765432", "82110", "01234", "11.0201", "54321",
                        "participant", "CTE-101", "Intro CS", "10152", "CP", BigDecimal.ONE, "A", "FY")));
        ExportedFeed cteisFeed = provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "cteis",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, JSON.writeValueAsString(cteis),
                MichiganCepiFeedProvider.PARAM_EEM_ENTITIES, eemJson));
        assertThat(cteisFeed.mediaType()).isEqualTo("application/xml");
        assertThat(new String(cteisFeed.content(), StandardCharsets.UTF_8)).contains("<CTEISCollection");
    }

    @Test
    void feedProviderFailsClosedOnInvalidSubmissionEemFailureAndUnsafeParameters() {
        FeedExportProvider provider = loadProvider();

        // Invalid FTE (> 1.00) must fail closed
        MsdsSubmission invalidMsds = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", "82110", "D",
                LocalDate.of(2026, 10, 7),
                List.of(new MsdsStudentRecord(
                        "1234567890", "S-1", "Avery", null, "Patel", null,
                        LocalDate.of(2011, 3, 12), "F", "82110", "01234", "10",
                        LocalDate.of(2026, 9, 1), "01", null, null, "06",
                        new BigDecimal("1.25"), false, null, null, null,
                        false, null, null, false, "N", false, null)));

        assertThatThrownBy(() -> provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "msds",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, JSON.writeValueAsString(invalidMsds))))
                .isInstanceOf(CepiValidationException.class)
                .hasMessageContaining("MSDS_FTE_OUT_OF_BOUNDS");

        // Unknown collection must fail closed
        assertThatThrownBy(() -> provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "unknown",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, "{}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported CEPI collection");

        // Path traversal filename must fail closed
        assertThatThrownBy(() -> provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "msds",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, JSON.writeValueAsString(invalidMsds),
                MichiganCepiFeedProvider.PARAM_FILE_NAME, "../escape.xml")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsafe fileName");

        // Closed EEM building must fail closed when eemEntities is supplied
        MsdsSubmission closedBuildingMsds = new MsdsSubmission(
                MsdsCollectionType.GENERAL_COLLECTION, "Fall", "2026-2027", "82110", "D",
                LocalDate.of(2026, 10, 7),
                List.of(new MsdsStudentRecord(
                        "1234567890", "S-1", "Avery", null, "Patel", null,
                        LocalDate.of(2011, 3, 12), "F", "82110", "09999", "10",
                        LocalDate.of(2026, 9, 1), "01", null, null, "06",
                        new BigDecimal("1.00"), false, null, null, null,
                        false, null, null, false, "N", false, null)));
        String closedEemJson = JSON.writeValueAsString(List.of(
                new EemEntity("82110", null, "South Redford", EemEntityType.DISTRICT, EemEntityStatus.ACTIVE, "PK", "12"),
                new EemEntity("82110", "09999", "Closed School", EemEntityType.BUILDING, EemEntityStatus.CLOSED, "09", "12")));
        assertThatThrownBy(() -> provider.export(Map.of(
                MichiganCepiFeedProvider.PARAM_COLLECTION, "msds",
                MichiganCepiFeedProvider.PARAM_PAYLOAD, JSON.writeValueAsString(closedBuildingMsds),
                MichiganCepiFeedProvider.PARAM_EEM_ENTITIES, closedEemJson)))
                .isInstanceOf(CepiValidationException.class)
                .hasMessageContaining("EEM_ENTITY_INACTIVE");
    }

    // ---- ArchUnit Bytecode Boundary Tests --------------------------------------------------------------

    @Test
    void mainClassesHaveZeroSpringJdbcJpaJackson2OrHostModuleDependencies() throws URISyntaxException {
        JavaClasses classes = new ClassFileImporter().importPath(classesDir(MichiganCepiFeedProvider.class));

        assertThat(classes.contain(MichiganCepiFeedProvider.class)).isTrue();
        assertThat(classes.contain(MsdsXmlGenerator.class)).isTrue();
        assertThat(classes.contain(TsdlXmlGenerator.class)).isTrue();
        assertThat(classes.contain(RepXmlGenerator.class)).isTrue();
        assertThat(classes.contain(CepiSubmissionValidator.class)).isTrue();
        assertThat(classes.contain(CepiXmlVerifier.class)).isTrue();
        assertThat(classes.size()).as("imported main class count").isGreaterThanOrEqualTo(18);

        NO_FORBIDDEN_DEPENDENCIES.check(classes);
    }

    @Test
    void negativeControlCatchesForbiddenJdbcDependency() throws URISyntaxException {
        JavaClasses control = new ClassFileImporter().importPath(classesDir(JdbcControlFixture.class));
        assertThat(control.contain(JdbcControlFixture.class)).isTrue();

        EvaluationResult evaluation = NO_FORBIDDEN_DEPENDENCIES.evaluate(control);

        assertThat(evaluation.hasViolation())
                .as("negative control fixture with java.sql.Connection must violate boundary rule")
                .isTrue();
    }

    @Test
    void mainClassesDependOnlyOnAllowedPureJvmPackages() throws URISyntaxException {
        JavaClasses classes = new ClassFileImporter().importPath(classesDir(MichiganCepiFeedProvider.class));

        noClasses()
                .should().dependOnClassesThat().resideOutsideOfPackages(
                        "org.hydrogen.cepi.mi..",
                        "org.hydrogen.spi..",
                        "org.hydrogen.state.mi..",
                        "tools.jackson..",
                        "java..",
                        "javax.xml..",
                        "org.w3c.dom..",
                        "org.xml.sax..")
                .allowEmptyShould(false)
                .check(classes);
    }

    private static FeedExportProvider loadProvider() {
        return ServiceLoader.load(FeedExportProvider.class)
                .stream()
                .map(ServiceLoader.Provider::get)
                .filter(p -> MichiganCepiFeedProvider.FEED_ID.equals(p.feedId()))
                .findFirst()
                .orElseThrow();
    }

    private static Path classesDir(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Lives strictly in test sources as a negative control for ArchUnit rule non-vacuity. */
    static final class JdbcControlFixture {
        java.sql.Connection forbiddenJdbcConnection;
    }
}
