package org.hydrogen.loadtest;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.io.File;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Proves {@code hydrogen-loadtest} stays pure JVM: no Spring, no JDBC/JPA/Hibernate, no
 * servlet API and no Jackson 2 ({@code com.fasterxml.jackson.*}); JSON goes through Jackson 3
 * ({@code tools.jackson.*}) only.
 */
class LoadTestBoundaryTest {

    private static final ArchRule NO_FORBIDDEN_DEPENDENCIES = noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                    "org.springframework..",
                    "jakarta.persistence..",
                    "javax.persistence..",
                    "org.hibernate..",
                    "com.fasterxml.jackson..",
                    "java.sql..",
                    "javax.sql..",
                    "jakarta.servlet..",
                    "javax.servlet..",
                    "com.zaxxer.hikari..")
            .because("hydrogen-loadtest must stay pure JVM: no Spring, JDBC/JPA, servlet API or Jackson 2");

    @Test
    void mainClassesHaveNoSpringJdbcJpaOrJackson2Dependencies() throws URISyntaxException {
        JavaClasses main = new ClassFileImporter().importPath(codeSourcePath(LoadTestCli.class));

        assertThat(main.contain(LoadTestCli.class)).isTrue();
        assertThat(main.contain(LoadTestConfig.class)).isTrue();
        assertThat(main.contain(LatencyHistogram.class)).isTrue();
        assertThat(main.contain(EightAmRushWorkload.class)).isTrue();
        assertThat(main.contain(CrossTenantLeakVerifier.class)).isTrue();
        assertThat(main.contain(BenchmarkReportWriter.class)).isTrue();

        NO_FORBIDDEN_DEPENDENCIES.check(main);
    }

    @Test
    void negativeControlFlagsAJdbcConnectionReference() throws URISyntaxException {
        JavaClasses fixture = new ClassFileImporter().importClasses(JdbcConnectionFixture.class);
        assertThat(fixture.contain(JdbcConnectionFixture.class)).isTrue();

        EvaluationResult evaluation = NO_FORBIDDEN_DEPENDENCIES.evaluate(fixture);

        assertThat(evaluation.hasViolation()).isTrue();
        assertThat(evaluation.getFailureReport().getDetails())
                .as("the rule must name the java.sql.Connection dependency")
                .anyMatch(line -> line.contains("java.sql.Connection"));
    }

    @Test
    void runtimeClasspathCarriesJackson3AndNoSpringJdbcOrJackson2() {
        String raw = System.getProperty("hydrogen.loadtest.runtime.classpath");
        assertThat(raw).as("hydrogen.loadtest.runtime.classpath").isNotBlank();

        List<String> jars = Arrays.stream(raw.split(Pattern.quote(File.pathSeparator)))
                .filter(s -> !s.isBlank())
                .map(s -> Path.of(s).getFileName().toString())
                .toList();

        assertThat(jars)
                .anyMatch(name -> name.startsWith("jackson-databind-3."))
                .anyMatch(name -> name.startsWith("jackson-core-3."))
                .noneMatch(name -> name.startsWith("spring-"))
                .noneMatch(name -> name.startsWith("hibernate-"))
                .noneMatch(name -> name.startsWith("jakarta.persistence-"))
                .noneMatch(name -> name.startsWith("jackson-databind-2."))
                .noneMatch(name -> name.startsWith("jackson-core-2."))
                .noneMatch(name -> name.startsWith("mssql-jdbc"))
                .noneMatch(name -> name.startsWith("HikariCP"));
    }

    private static Path codeSourcePath(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Test-only negative control: references nothing forbidden except {@code java.sql.Connection}. */
    static final class JdbcConnectionFixture {
        java.sql.Connection connection;
    }
}
