package org.hydrogen.lms.canvas;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.net.URISyntaxException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Bytecode boundary verification for {@code hydrogen-lms-canvas}: proves zero Spring, zero JDBC,
 * zero JPA/Hibernate, zero Jackson 2, and zero coupling to {@code hydrogen-core},
 * {@code hydrogen-domain}, {@code hydrogen-db}, or any sibling module beyond {@code hydrogen-spi}.
 */
class LmsBoundaryArchitectureTest {

    private static final ArchRule NO_FORBIDDEN_DEPENDENCIES = noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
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
                    "org.hydrogen.domain..",
                    "org.hydrogen.db..",
                    "org.hydrogen.web..",
                    "org.hydrogen.worker..",
                    "org.hydrogen.hub..",
                    "org.hydrogen.reporting..",
                    "org.hydrogen.voice..",
                    "org.hydrogen.ai..",
                    "org.hydrogen.documents..",
                    "org.hydrogen.state..")
            .because("hydrogen-lms-canvas is a pure-JVM separable SPI module depending only on hydrogen-spi, JDK HttpClient, and Jackson 3");

    @Test
    void mainClassesDependOnZeroForbiddenPackages() throws URISyntaxException {
        JavaClasses mainClasses = new ClassFileImporter()
                .importPath(codeSourcePath(CanvasGradePassbackProvider.class));

        assertThat(mainClasses.contain(CanvasGradePassbackProvider.class))
                .as("CanvasGradePassbackProvider bytecode imported")
                .isTrue();
        assertThat(mainClasses.contain(CanvasEndpointValidator.class))
                .as("CanvasEndpointValidator bytecode imported")
                .isTrue();
        assertThat(mainClasses.contain(CanvasConfig.class))
                .as("CanvasConfig bytecode imported")
                .isTrue();
        assertThat(mainClasses.contain(HttpCanvasTransport.class))
                .as("HttpCanvasTransport bytecode imported")
                .isTrue();
        assertThat(mainClasses.contain(SimulatorCanvasTransport.class))
                .as("SimulatorCanvasTransport bytecode imported")
                .isTrue();

        NO_FORBIDDEN_DEPENDENCIES.check(mainClasses);
    }

    @Test
    void negativeControlRuleCatchesJavaSqlConnection() throws URISyntaxException {
        JavaClasses testClasses = new ClassFileImporter()
                .importPath(codeSourcePath(JdbcUsingControlFixture.class));
        assertThat(testClasses.contain(JdbcUsingControlFixture.class)).isTrue();

        EvaluationResult result = NO_FORBIDDEN_DEPENDENCIES.evaluate(testClasses);

        assertThat(result.hasViolation())
                .as("negative control referencing java.sql.Connection must violate NO_FORBIDDEN_DEPENDENCIES")
                .isTrue();
    }

    @Test
    void mainClassesAreStrictlyContainedWithinAllowedPackages() throws URISyntaxException {
        JavaClasses mainClasses = new ClassFileImporter()
                .importPath(codeSourcePath(CanvasGradePassbackProvider.class));

        noClasses()
                .should()
                .dependOnClassesThat()
                .resideOutsideOfPackages(
                        "org.hydrogen.lms.canvas..",
                        "org.hydrogen.spi..",
                        "tools.jackson..",
                        "java..")
                .allowEmptyShould(false)
                .check(mainClasses);
    }

    private static Path codeSourcePath(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Deliberately references {@link java.sql.Connection} in test sources only as an ArchUnit negative control. */
    static final class JdbcUsingControlFixture {
        java.sql.Connection connection;
    }
}
