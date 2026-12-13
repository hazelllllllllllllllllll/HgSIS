package org.hydrogen.webhooks;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.hydrogen.webhooks.delivery.HttpWebhookDispatcher;
import org.hydrogen.webhooks.delivery.WebhookUrlGuard;
import org.hydrogen.webhooks.oauth.PkceVerifier;
import org.junit.jupiter.api.Test;

/**
 * Enforces the pure-JVM boundary of {@code hydrogen-webhooks}: zero Spring, zero JDBC/JPA, zero Jackson 2 and zero
 * coupling to any sibling host module, so a host (hydrogen-domain / -web / -worker) wires it in and never the reverse.
 */
class WebhooksBoundaryArchitectureTest {

    private static final int JAVA_25_CLASS_FILE_MAJOR = 69;

    private static final ArchRule NO_FORBIDDEN_DEPENDENCIES = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.springframework..",
                    "java.sql..",
                    "javax.sql..",
                    "jakarta..",
                    "javax.persistence..",
                    "org.hibernate..",
                    "com.fasterxml.jackson..",
                    "javax.servlet..",
                    "org.hydrogen.core..",
                    "org.hydrogen.spi..",
                    "org.hydrogen.db..",
                    "org.hydrogen.domain..",
                    "org.hydrogen.web..",
                    "org.hydrogen.worker..",
                    "org.hydrogen.hub..",
                    "org.hydrogen.reporting..",
                    "org.hydrogen.documents..",
                    "org.hydrogen.app..");

    @Test
    void mainClassesAreJava25BytecodeWithZeroSpringJdbcJpaJackson2OrHostModuleDependencies()
            throws URISyntaxException, IOException {
        JavaClasses classes = importMain();

        // Sanity: the scanner really read this module's Java 25 class files, so "no violations" is not vacuous.
        assertThat(classes.contain(PkceVerifier.class)).isTrue();
        assertThat(classes.contain(HttpWebhookDispatcher.class)).isTrue();
        assertThat(classes.contain(WebhookUrlGuard.class)).isTrue();
        assertThat(classes.size()).as("imported main class count").isGreaterThanOrEqualTo(25);
        assertThat(classFileMajorVersion(PkceVerifier.class)).as("class file major version (Java 25)")
                .isEqualTo(JAVA_25_CLASS_FILE_MAJOR);

        NO_FORBIDDEN_DEPENDENCIES.check(classes);
    }

    @Test
    void negativeControlCatchesAJdbcDependency() throws URISyntaxException {
        JavaClasses control = new ClassFileImporter().importPath(classesDir(JdbcControlFixture.class));
        assertThat(control.contain(JdbcControlFixture.class)).isTrue();

        EvaluationResult evaluation = NO_FORBIDDEN_DEPENDENCIES.evaluate(control);

        assertThat(evaluation.hasViolation())
                .as("control fixture with a java.sql dependency must violate the boundary rule")
                .isTrue();
    }

    @Test
    void mainClassesDependOnlyOnTheJdkAndTheirOwnPackages() throws URISyntaxException, IOException {
        JavaClasses classes = importMain();

        noClasses()
                .should().dependOnClassesThat().resideOutsideOfPackages(
                        "org.hydrogen.webhooks..",
                        "java..",
                        "javax.crypto..",
                        "javax.net.ssl..")
                .allowEmptyShould(false)
                .check(classes);
    }

    @Test
    void oauthPackageDoesNotDependOnTheDeliveryPackage() throws URISyntaxException, IOException {
        JavaClasses classes = importMain();
        noClasses().that().resideInAPackage("org.hydrogen.webhooks.oauth..")
                .should().dependOnClassesThat().resideInAPackage("org.hydrogen.webhooks.delivery..")
                .allowEmptyShould(false)
                .check(classes);
    }

    @Test
    void buildFileDeclaresNoMainDependencies() throws IOException {
        Path buildFile = Path.of(System.getProperty("user.dir")).resolve("build.gradle.kts");
        assertThat(buildFile).exists();
        try (Stream<String> lines = Files.lines(buildFile)) {
            assertThat(lines.map(String::strip)
                    .filter(l -> l.startsWith("api(") || l.startsWith("implementation(") || l.startsWith("compileOnly(")
                            || l.startsWith("runtimeOnly(")))
                    .as("main/runtime dependency declarations in build.gradle.kts")
                    .isEmpty();
        }
    }

    /**
     * The main output only (never test or testFixtures classes). With {@code java-test-fixtures} applied, the test
     * classpath carries the main jar rather than the classes directory, so accept either.
     */
    static JavaClasses importMain() throws URISyntaxException, IOException {
        Path main = classesDir(PkceVerifier.class);
        if (Files.isDirectory(main)) {
            return new ClassFileImporter().importPath(main);
        }
        try (JarFile jar = new JarFile(main.toFile())) {
            return new ClassFileImporter().importJar(jar);
        }
    }

    private static int classFileMajorVersion(Class<?> type) throws IOException {
        String resource = type.getSimpleName() + ".class";
        try (InputStream in = type.getResourceAsStream(resource); DataInputStream data = new DataInputStream(in)) {
            assertThat(data.readInt()).as("class file magic").isEqualTo(0xCAFEBABE);
            data.readUnsignedShort(); // minor
            return data.readUnsignedShort();
        }
    }

    private static Path classesDir(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Lives strictly in test sources as a negative control for ArchUnit rule non-vacuity. */
    static final class JdbcControlFixture {
        java.sql.Connection forbiddenJdbcConnection;
    }
}
