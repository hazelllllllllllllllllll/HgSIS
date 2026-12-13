package org.hydrogen.dr;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;

/**
 * Proves hydrogen-dr stays free of JPA/Hibernate and of Jackson 2 (databind/core), both in its compiled
 * bytecode and in what its main runtime classpath would ship. Jackson 3 ({@code tools.jackson.*}) is the
 * only allowed JSON library. {@code com.fasterxml.jackson.annotation} is shared with Jackson 3 and allowed.
 */
class DrBoundaryArchitectureTest {

    private static final String[] BANNED_PACKAGES = {
        "jakarta.persistence..", "javax.persistence..", "org.hibernate..", "org.springframework.data..",
        "com.fasterxml.jackson.databind..", "com.fasterxml.jackson.core.."
    };

    /** Marker classes whose presence in any jar on the main runtime classpath would break the rule. */
    private static final List<String> BANNED_JAR_ENTRIES = List.of(
            "jakarta/persistence/Entity.class",
            "javax/persistence/Entity.class",
            "org/hibernate/Session.class",
            "org/springframework/data/jpa/repository/JpaRepository.class",
            "com/fasterxml/jackson/databind/ObjectMapper.class",
            "com/fasterxml/jackson/core/JsonFactory.class");

    private static JavaClasses mainClasses() {
        List<Path> dirs = Arrays.stream(System.getProperty("hydrogen.dr.mainClassesDirs").split(File.pathSeparator))
                .map(Path::of).toList();
        return new ClassFileImporter().importPaths(dirs);
    }

    @Test
    void compiledClassesDependOnNeitherJpaNorJackson2() {
        JavaClasses classes = mainClasses();
        assertThat(classes.stream().filter(c -> c.getPackageName().startsWith("org.hydrogen.dr")).count())
                .as("the scan actually saw the module's classes").isGreaterThan(10);

        noClasses().should().dependOnClassesThat().resideInAnyPackage(BANNED_PACKAGES)
                .because("hydrogen-dr is plain JDBC + JDK crypto + Jackson 3 only")
                .check(classes);
    }

    @Test
    void theReportUsesJackson3() {
        JavaClasses classes = mainClasses();
        assertThat(classes.get(org.hydrogen.dr.sqlserver.DrRehearsalReport.class).getDirectDependenciesFromSelf())
                .anyMatch(d -> d.getTargetClass().getPackageName().startsWith("tools.jackson.databind"));
    }

    @Test
    void mainRuntimeClasspathShipsNoJpaAndNoJackson2() throws IOException {
        List<String> jars = Arrays.stream(System.getProperty("hydrogen.dr.runtimeClasspath").split(File.pathSeparator))
                .filter(p -> p.endsWith(".jar")).toList();
        assertThat(jars).as("runtime classpath was passed in").isNotEmpty();
        assertThat(jars).anyMatch(j -> new File(j).getName().startsWith("jackson-databind-3"));

        List<String> offenders = new ArrayList<>();
        for (String jar : jars) {
            try (JarFile jarFile = new JarFile(jar)) {
                for (String entry : BANNED_JAR_ENTRIES) {
                    if (jarFile.getEntry(entry) != null) {
                        offenders.add(new File(jar).getName() + " contains " + entry);
                    }
                }
            }
        }
        assertThat(offenders).isEmpty();
    }
}
