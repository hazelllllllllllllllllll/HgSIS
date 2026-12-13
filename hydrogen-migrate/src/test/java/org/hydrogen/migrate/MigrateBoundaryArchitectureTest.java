package org.hydrogen.migrate;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.CompositeArchRule;
import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Proves {@code hydrogen-migrate} stays a pure-JVM disposable ETL: zero Spring, JDBC, JPA / Hibernate, Jackson 2
 * or host-internal ({@code hydrogen-core} / {@code -db} / {@code -domain}) dependencies, no binary floating
 * point anywhere money-like or FTE-like values could leak, and no competitor trademarks in shipped code. Main
 * classes must also pass an allow-list: core JDK packages, {@code org.hydrogen.spi} and the module itself.
 */
class MigrateBoundaryArchitectureTest {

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
                    "com.fasterxml.jackson.databind..",
                    "com.fasterxml.jackson.core..",
                    "org.hydrogen.domain..",
                    "org.hydrogen.db..",
                    "org.hydrogen.core..",
                    "jakarta.servlet..",
                    "javax.servlet..",
                    "com.zaxxer.hikari..")
            .because("hydrogen-migrate is a pure-JVM cutover tool that depends only on hydrogen-spi");

    /**
     * Allow-list: main code may use only these JDK packages, the SPI and itself. A new dependency of any kind,
     * including a JDK one such as {@code java.sql} or {@code java.net}, fails until it is added here on purpose.
     * The deny rule above stays as a second, explicit statement of the forbidden frameworks.
     */
    private static final ArchRule ONLY_JDK_CORE_AND_SPI = classes()
            .should()
            .onlyDependOnClassesThat()
            .resideInAnyPackage(
                    "java.lang..",
                    "java.util..",
                    "java.io..",
                    "java.nio..",
                    "java.math..",
                    "java.text..",
                    "java.time..",
                    "java.security..",
                    "org.hydrogen.spi..",
                    "org.hydrogen.migrate..")
            .because("hydrogen-migrate is a pure-JVM cutover tool that depends only on core JDK packages and"
                    + " hydrogen-spi");

    private static final ArchRule NO_BINARY_FLOATING_POINT = CompositeArchRule
            .of(noFields().should().haveRawType(double.class))
            .and(noFields().should().haveRawType(float.class))
            .and(noFields().should().haveRawType(Double.class))
            .and(noFields().should().haveRawType(Float.class))
            .and(noMethods().should().haveRawReturnType(double.class))
            .and(noMethods().should().haveRawReturnType(float.class))
            .because("FTE and credit arithmetic must use BigDecimal only")
            .allowEmptyShould(true);

    /** Competitor SIS names, lower-case. Generic words such as "office" are left out to avoid false positives. */
    private static final List<String> BANNED_TRADEMARKS = List.of(
            "powerschool", "mistar", "skyward", "infinite campus", "infinitecampus", "synergy", "edupoint",
            "aeries", "eschoolplus", "focus sis", "tyler sis");

    @Test
    void mainClassesHaveNoSpringJdbcJpaJackson2OrHostInternalDependencies() throws URISyntaxException {
        JavaClasses main = mainClasses();
        assertThat(main.contain(CsvReader.class)).isTrue();
        assertThat(main.contain(OneRosterCsvProvider.class)).isTrue();
        assertThat(main.contain(CutoverMigrationPlanner.class)).isTrue();
        assertThat(main.contain(ReconciliationReport.class)).isTrue();
        NO_FORBIDDEN_DEPENDENCIES.check(main);
        ONLY_JDK_CORE_AND_SPI.check(main);
    }

    @Test
    void negativeControlsViolateTheAllowList() {
        JavaClasses jdbc = new ClassFileImporter().importClasses(JdbcControlFixture.class);
        assertThat(ONLY_JDK_CORE_AND_SPI.evaluate(jdbc).hasViolation())
                .as("java.sql is a JDK package but not on the allow-list")
                .isTrue();
        JavaClasses net = new ClassFileImporter().importClasses(NetworkControlFixture.class);
        assertThat(ONLY_JDK_CORE_AND_SPI.evaluate(net).hasViolation())
                .as("a class holding java.net.URL must violate the allow-list")
                .isTrue();
        JavaClasses clean = new ClassFileImporter().importClasses(AllowedControlFixture.class);
        assertThat(ONLY_JDK_CORE_AND_SPI.evaluate(clean).hasViolation())
                .as("a class using only java.util and the SPI passes")
                .isFalse();
    }

    @Test
    void negativeControlJdbcReferenceViolatesTheBoundary() throws URISyntaxException {
        JavaClasses fixtures = new ClassFileImporter().importClasses(JdbcControlFixture.class);
        assertThat(NO_FORBIDDEN_DEPENDENCIES.evaluate(fixtures).hasViolation())
                .as("a class holding java.sql.Connection must violate the boundary rule")
                .isTrue();
    }

    @Test
    void mainClassesUseNoDoubleOrFloat() throws URISyntaxException {
        NO_BINARY_FLOATING_POINT.check(mainClasses());
        JavaClasses fixtures = new ClassFileImporter().importClasses(FloatingPointControlFixture.class);
        assertThat(NO_BINARY_FLOATING_POINT.evaluate(fixtures).hasViolation())
                .as("a class holding a double field must violate the floating point rule")
                .isTrue();
    }

    @Test
    void testRuntimeClasspathCarriesNoSpringJdbcOrHostModules() {
        List<String> entries = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(s -> !s.isBlank())
                .map(s -> s.replace('\\', '/'))
                .toList();
        assertThat(entries).anyMatch(e -> e.contains("/hydrogen-spi/") || e.contains("hydrogen-spi-"));
        assertThat(entries)
                .noneMatch(e -> fileName(e).startsWith("spring-"))
                .noneMatch(e -> fileName(e).startsWith("hibernate-"))
                .noneMatch(e -> fileName(e).startsWith("HikariCP"))
                .noneMatch(e -> fileName(e).startsWith("mssql-jdbc"))
                .noneMatch(e -> fileName(e).startsWith("jackson-databind-2"))
                .noneMatch(e -> e.contains("/hydrogen-core/") || fileName(e).startsWith("hydrogen-core-"))
                .noneMatch(e -> e.contains("/hydrogen-db/") || fileName(e).startsWith("hydrogen-db-"))
                .noneMatch(e -> e.contains("/hydrogen-domain/") || fileName(e).startsWith("hydrogen-domain-"));
    }

    @Test
    void shippedSourcesAndResourcesNameNoCompetitorTrademarks() throws IOException {
        Path main = Path.of("src", "main");
        assertThat(main).as("tests run from the hydrogen-migrate module directory").isDirectory();
        List<Path> files;
        try (Stream<Path> walk = Files.walk(main)) {
            files = walk.filter(Files::isRegularFile).toList();
        }
        assertThat(files).as("trademark scan must actually read files").hasSizeGreaterThan(10);

        List<String> hits = new ArrayList<>();
        for (Path f : files) {
            String text = f.toString() + "\n" + Files.readString(f, StandardCharsets.UTF_8);
            bannedIn(text).forEach(b -> hits.add(main.relativize(f) + ": " + b));
        }
        assertThat(hits).isEmpty();
        assertThat(bannedIn("Imported from POWERSCHOOL and Infinite  Campus")).as("negative control").hasSize(2);
    }

    private static List<String> bannedIn(String text) {
        String folded = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return BANNED_TRADEMARKS.stream().filter(folded::contains).toList();
    }

    private static JavaClasses mainClasses() throws URISyntaxException {
        Path location = Path.of(CsvReader.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new ClassFileImporter().importPath(location);
    }

    private static String fileName(String entry) {
        int slash = entry.lastIndexOf('/');
        return slash < 0 ? entry : entry.substring(slash + 1);
    }

    /** Test-only negative control: references {@code java.sql.Connection}. */
    static final class JdbcControlFixture {
        java.sql.Connection forbiddenJdbcReference;
    }

    /** Test-only negative control: references {@code java.net.URL}. */
    static final class NetworkControlFixture {
        java.net.URL forbiddenNetworkReference;
    }

    /** Test-only positive control: only allowed packages. */
    static final class AllowedControlFixture {
        java.util.List<org.hydrogen.spi.RosterImportProvider.RosterRecord> records;
        byte[] bytes;
    }

    /** Test-only negative control: holds a {@code double}. */
    static final class FloatingPointControlFixture {
        double forbiddenFloatingPoint;
    }
}
