package org.hydrogen.cli;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.io.File;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;

/**
 * Proves {@code hydrogen-cli} is 100% pure-JVM offline: zero Spring, zero JDBC / {@code java.sql.*},
 * zero Jackson 2 ({@code com.fasterxml.jackson.*}), zero {@code hydrogen-domain} / {@code hydrogen-db} /
 * {@code hydrogen-core} dependencies in bytecode, runtime classpath, and standalone JAR.
 */
class CliBoundaryArchitectureTest {

    private static final ArchRule NO_FORBIDDEN_DEPENDENCIES = noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                    "org.springframework..",
                    "java.sql..",
                    "javax.sql..",
                    "com.fasterxml.jackson..",
                    "org.hydrogen.domain..",
                    "org.hydrogen.db..",
                    "org.hydrogen.core..",
                    "jakarta.servlet..",
                    "javax.servlet..",
                    "com.zaxxer.hikari..")
            .because("hydrogen-cli is a standalone offline utility with zero Spring, JDBC, Jackson 2, or domain dependencies");

    @Test
    void cliMainClassesHaveZeroSpringJdbcJackson2OrDomainDependencies() throws URISyntaxException {
        JavaClasses cliClasses = new ClassFileImporter().importPath(codeSourcePath(HydrogenOfflineCli.class));

        assertThat(cliClasses.contain(HydrogenOfflineCli.class))
                .as("ArchUnit actually scanned HydrogenOfflineCli")
                .isTrue();
        assertThat(cliClasses.contain(CliArgs.class))
                .as("ArchUnit actually scanned CliArgs")
                .isTrue();
        assertThat(cliClasses.contain(TranscriptSimulator.class))
                .as("ArchUnit actually scanned TranscriptSimulator")
                .isTrue();

        NO_FORBIDDEN_DEPENDENCIES.check(cliClasses);
    }

    @Test
    void negativeControlCatchesForbiddenDependencies() throws URISyntaxException {
        JavaClasses testClasses = new ClassFileImporter().importPath(codeSourcePath(JdbcControlFixture.class));
        assertThat(testClasses.contain(JdbcControlFixture.class)).isTrue();

        EvaluationResult evaluation = NO_FORBIDDEN_DEPENDENCIES.evaluate(testClasses);

        assertThat(evaluation.hasViolation())
                .as("negative control fixture referencing java.sql.Connection must violate boundary rule")
                .isTrue();
    }

    @Test
    void runtimeClasspathCarriesOnlyOfflineModulesAntlrAndJackson3() {
        String rawClasspath = System.getProperty("hydrogen.cli.runtime.classpath");
        assertThat(rawClasspath).as("hydrogen.cli.runtime.classpath system property").isNotBlank();

        List<String> jarNames = Arrays.stream(rawClasspath.split(java.util.regex.Pattern.quote(File.pathSeparator)))
                .filter(s -> !s.isBlank())
                .map(s -> Path.of(s).getFileName().toString())
                .toList();

        assertThat(jarNames)
                .anyMatch(name -> name.startsWith("hydrogen-spi-"))
                .anyMatch(name -> name.startsWith("hydrogen-state-mi-"))
                .anyMatch(name -> name.startsWith("hydrogen-reporting-"))
                .anyMatch(name -> name.startsWith("antlr4-runtime-"))
                .anyMatch(name -> name.startsWith("jackson-databind-3."));

        assertThat(jarNames)
                .noneMatch(name -> name.startsWith("spring-"))
                .noneMatch(name -> name.startsWith("hydrogen-domain"))
                .noneMatch(name -> name.startsWith("hydrogen-db"))
                .noneMatch(name -> name.startsWith("hydrogen-core"))
                .noneMatch(name -> name.startsWith("hydrogen-web"))
                .noneMatch(name -> name.startsWith("hydrogen-worker"))
                .noneMatch(name -> name.startsWith("mssql-jdbc"))
                .noneMatch(name -> name.startsWith("HikariCP"));
    }

    @Test
    void standaloneJarBundlesStatePackServicesAndExcludesSpringDomainAndJackson2Engine() throws Exception {
        String standaloneProp = System.getProperty("hydrogen.cli.standalone.jar");
        assertThat(standaloneProp).as("hydrogen.cli.standalone.jar system property").isNotBlank();
        Path standaloneJar = Path.of(standaloneProp);
        assertThat(standaloneJar).isRegularFile();

        try (JarFile jar = new JarFile(standaloneJar.toFile())) {
            assertThat(jar.getManifest().getMainAttributes().getValue("Main-Class"))
                    .isEqualTo("org.hydrogen.cli.HydrogenOfflineCli");

            List<String> entries = jar.stream().map(JarEntry::getName).toList();

            assertThat(entries)
                    .contains(
                            "org/hydrogen/cli/HydrogenOfflineCli.class",
                            "META-INF/services/org.hydrogen.spi.StateCompliancePack");

            String serviceContent = new String(
                    jar.getInputStream(jar.getJarEntry("META-INF/services/org.hydrogen.spi.StateCompliancePack"))
                            .readAllBytes(),
                    StandardCharsets.UTF_8);
            assertThat(serviceContent)
                    .contains("org.hydrogen.state.mi.Michigan2025StatePack")
                    .contains("org.hydrogen.state.mi.Michigan2026StatePack");

            assertThat(entries)
                    .noneMatch(e -> e.startsWith("org/springframework/"))
                    .noneMatch(e -> e.startsWith("org/hydrogen/domain/"))
                    .noneMatch(e -> e.startsWith("org/hydrogen/db/"))
                    .noneMatch(e -> e.startsWith("org/hydrogen/core/"))
                    .noneMatch(e -> e.startsWith("com/fasterxml/jackson/databind/"))
                    .noneMatch(e -> e.startsWith("com/fasterxml/jackson/core/"))
                    .noneMatch(e -> e.startsWith("com/microsoft/sqlserver/"))
                    .noneMatch(e -> e.startsWith("com/zaxxer/hikari/"));
            // Bytecode-scan all bundled org.hydrogen.* classes inside the shipped standalone JAR itself.
            JavaClasses bundledHydrogen = new ClassFileImporter()
                    .importJar(jar)
                    .that(com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage("org.hydrogen.."));
            assertThat(bundledHydrogen.size()).as("bundled org.hydrogen.* classes in fat JAR").isGreaterThan(20);
            NO_FORBIDDEN_DEPENDENCIES.check(bundledHydrogen);
        }
    }

    private static Path codeSourcePath(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Deliberately references {@code java.sql.Connection} in test sources only as a negative control. */
    static final class JdbcControlFixture {
        java.sql.Connection forbiddenJdbcReference;
    }
}
