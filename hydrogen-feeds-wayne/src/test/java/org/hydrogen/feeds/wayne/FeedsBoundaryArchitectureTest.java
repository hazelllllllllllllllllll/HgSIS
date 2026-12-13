package org.hydrogen.feeds.wayne;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.net.URISyntaxException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Bytecode boundary proof: hydrogen-feeds-wayne is a pure-JVM plugin over hydrogen-spi + Jackson 3 only. */
class FeedsBoundaryArchitectureTest {

    private static final JavaClasses MAIN_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("org.hydrogen.feeds.wayne");

    private static final ArchRule NO_SPRING = noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("org.springframework..")
            .because("feed connectors are pure-JVM plugins");

    private static final ArchRule NO_JDBC = noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("java.sql..", "javax.sql..")
            .because("feeds are projected from a host-supplied snapshot, never queried over JDBC");

    private static final ArchRule NO_JPA = noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("jakarta.persistence..", "javax.persistence..", "org.hibernate..")
            .because("Hydrogen prohibits JPA/Hibernate across all modules");

    private static final ArchRule NO_JACKSON_2 = noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("com.fasterxml.jackson..")
            .because("Hydrogen uses Jackson 3 (tools.jackson.*) exclusively");

    private static final ArchRule NO_SIBLING_MODULES = noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                    "org.hydrogen.domain..",
                    "org.hydrogen.db..",
                    "org.hydrogen.core..",
                    "org.hydrogen.web..",
                    "org.hydrogen.worker..",
                    "org.hydrogen.hub..",
                    "org.hydrogen.app..",
                    "org.hydrogen.cli..")
            .because("hydrogen-feeds-wayne depends only on hydrogen-spi and Jackson 3");

    @Test
    void mainClassesWereImported() {
        assertThat(MAIN_CLASSES.contain(FeedPayload.class)).isTrue();
        assertThat(MAIN_CLASSES.contain(SafeCsvWriter.class)).isTrue();
        assertThat(MAIN_CLASSES.contain(VisitorAuthFeedProvider.class)).isTrue();
    }

    @Test
    void zeroSpring() {
        NO_SPRING.check(MAIN_CLASSES);
    }

    @Test
    void zeroJdbc() {
        NO_JDBC.check(MAIN_CLASSES);
    }

    @Test
    void zeroJpaOrHibernate() {
        NO_JPA.check(MAIN_CLASSES);
    }

    @Test
    void zeroJackson2() {
        NO_JACKSON_2.check(MAIN_CLASSES);
    }

    @Test
    void zeroDomainDbCoreOrOtherSiblingModules() {
        NO_SIBLING_MODULES.check(MAIN_CLASSES);
    }

    @Test
    void negativeControlProvesTheJdbcRuleActuallyBites() throws URISyntaxException {
        Path testClasses = Path.of(JdbcControlFixture.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        JavaClasses fixture = new ClassFileImporter().importPath(testClasses);
        assertThat(fixture.contain(JdbcControlFixture.class)).isTrue();

        EvaluationResult evaluation = NO_JDBC.evaluate(fixture);

        assertThat(evaluation.hasViolation())
                .as("fixture referencing java.sql.Connection must violate the JDBC rule")
                .isTrue();
    }

    /** Deliberately references {@code java.sql.Connection} in test sources only, as a negative control. */
    static final class JdbcControlFixture {
        java.sql.Connection forbiddenJdbcReference;
    }
}
