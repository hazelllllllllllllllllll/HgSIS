package org.hydrogen.spi;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.net.URISyntaxException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Proves the SPI boundary: {@code hydrogen-spi} must never depend on Spring, JDBC or {@code hydrogen-db},
 * so a plugin JAR compiled against it can never reach a raw {@code DataSource} and bypass
 * {@code StudentScope} / {@code sis_query} / {@code @AuditsStudentAccess}.
 */
class SpiBoundaryArchitectureTest {

    private static final ArchRule NO_FORBIDDEN_DEPENDENCIES = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage(
                    "java.sql..", "javax.sql..", "org.springframework..", "org.hydrogen.db..",
                    "jakarta.servlet..", "javax.servlet..");

    @Test
    void spiMainClassesDependOnNeitherJdbcNorSpringNorHydrogenDb() throws URISyntaxException {
        JavaClasses spi = new ClassFileImporter().importPath(mainClassesDir(StateCompliancePack.class));

        // Sanity: the scanner really read the Java 25 class files (otherwise "no violations" proves nothing).
        assertThat(spi.contain(SignedPluginLoader.class)).as("SignedPluginLoader imported").isTrue();
        assertThat(spi.contain(StateCompliancePack.class)).as("StateCompliancePack imported").isTrue();
        assertThat(spi.size()).as("imported class count").isGreaterThan(30);

        NO_FORBIDDEN_DEPENDENCIES.check(spi);
    }

    @Test
    void negativeControlTheRuleDoesCatchAJdbcDependency() throws URISyntaxException {
        // A class that really uses java.sql must be flagged by the very same rule, otherwise the test above is vacuous.
        JavaClasses control = new ClassFileImporter()
                .importPath(testClassesDir(JdbcUsingControlFixture.class));
        assertThat(control.contain(JdbcUsingControlFixture.class)).isTrue();

        EvaluationResult result = NO_FORBIDDEN_DEPENDENCIES.evaluate(control);

        assertThat(result.hasViolation()).as("control fixture must violate the rule").isTrue();
    }

    @Test
    void spiPackagesAreSelfContained() throws URISyntaxException {
        JavaClasses spi = new ClassFileImporter().importPath(mainClassesDir(StateCompliancePack.class));
        noClasses()
                .should().dependOnClassesThat().resideOutsideOfPackages("org.hydrogen.spi..", "java..", "javax.security..")
                .allowEmptyShould(false)
                .check(spi);
    }

    private static Path mainClassesDir(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static Path testClassesDir(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Deliberately depends on java.sql; lives in test sources only. */
    static final class JdbcUsingControlFixture {
        java.sql.Connection connection;
    }
}
