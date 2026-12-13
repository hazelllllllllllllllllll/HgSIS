package org.hydrogen.hub.firewall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Compile-time, bytecode, classpath, and SQL DDL firewall tests proving {@code hydrogen-hub} is a
 * strictly PII-free DMZ module with zero access to district domain models, district database pools,
 * JPA/Hibernate, Jackson 2, or student PII schema columns.
 */
class HubPiiFirewallTest {

    private static final List<String> FORBIDDEN_BYTECODE_PREFIXES = List.of(
            "org/hydrogen/domain/",
            "org/hydrogen/db/",
            "org/hydrogen/web/",
            "org/hydrogen/worker/",
            "jakarta/persistence/",
            "javax/persistence/",
            "org/hibernate/",
            "com/fasterxml/jackson/");

    private static final List<String> FORBIDDEN_SOURCE_REFERENCES = List.of(
            "org.hydrogen.domain",
            "org.hydrogen.db",
            "TenantPoolManager",
            "SisQueryRunner",
            "jakarta.persistence",
            "javax.persistence",
            "org.hibernate",
            "com.fasterxml.jackson");

    private static final List<String> FORBIDDEN_CLASSPATH_ARTIFACTS = List.of(
            "hydrogen-domain",
            "hydrogen-db",
            "hydrogen-web",
            "hydrogen-worker",
            "hibernate-core",
            "jakarta.persistence");

    private static final List<String> FORBIDDEN_PII_COLUMNS = List.of(
            "first_name",
            "last_name",
            "middle_name",
            "preferred_first_name",
            "dob",
            "date_of_birth",
            "birth_date",
            "ssn",
            "social_security",
            "uic",
            "state_student_id",
            "sis_id",
            "student_id",
            "guardian",
            "parent_name",
            "phone",
            "email",
            "street_address",
            "home_address");

    @Test
    void compiledHubBytecodeNeverReferencesDomainDbJpaHibernateOrJackson2() throws IOException {
        String dirsProperty = System.getProperty("hydrogen.hub.mainClassesDirs");
        assertThat(dirsProperty)
                .as("Gradle must pass hydrogen.hub.mainClassesDirs")
                .isNotBlank();

        List<Path> classFiles = new ArrayList<>();
        for (String dir : dirsProperty.split(Pattern.quote(File.pathSeparator))) {
            Path root = Path.of(dir);
            if (Files.isDirectory(root)) {
                try (Stream<Path> walk = Files.walk(root)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".class"))
                            .forEach(classFiles::add);
                }
            }
        }

        // Guard against vacuous pass if directory layout changes
        assertThat(classFiles.size()).as("compiled hub class count").isGreaterThanOrEqualTo(10);

        List<String> violations = new ArrayList<>();
        ClassFile classFileParser = ClassFile.of();
        for (Path classFile : classFiles) {
            ClassModel model = classFileParser.parse(classFile);
            String owner = model.thisClass().asInternalName();
            for (PoolEntry entry : model.constantPool()) {
                String text = switch (entry) {
                    case ClassEntry ce -> ce.asInternalName();
                    case Utf8Entry ue -> ue.stringValue();
                    default -> null;
                };
                if (text == null) {
                    continue;
                }
                for (String forbidden : FORBIDDEN_BYTECODE_PREFIXES) {
                    if (text.contains(forbidden)) {
                        violations.add(owner + " references forbidden bytecode symbol: " + text);
                    }
                }
            }
        }

        assertThat(violations).as("bytecode PII firewall violations").isEmpty();
    }

    @Test
    void hubJavaSourcesNeverImportOrReferenceForbiddenPackages() throws IOException {
        Path sourceRoot = Path.of("src/main/java");
        List<Path> sources;
        try (Stream<Path> walk = Files.walk(sourceRoot)) {
            sources = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .sorted()
                    .toList();
        }
        assertThat(sources.size()).as("main Java source file count").isGreaterThanOrEqualTo(10);

        List<String> violations = new ArrayList<>();
        for (Path file : sources) {
            String content = Files.readString(file);
            for (String forbidden : FORBIDDEN_SOURCE_REFERENCES) {
                if (content.contains(forbidden)) {
                    violations.add(file + " contains forbidden reference: " + forbidden);
                }
            }
        }

        assertThat(violations).as("source PII firewall violations").isEmpty();
    }

    @Test
    void resolvedRuntimeClasspathExcludesHydrogenDomainAndHydrogenDb() {
        String runtimeClasspath = System.getProperty("hydrogen.hub.runtimeClasspath");
        assertThat(runtimeClasspath)
                .as("Gradle must pass hydrogen.hub.runtimeClasspath")
                .isNotBlank();

        List<String> entries = Arrays.stream(runtimeClasspath.split(Pattern.quote(File.pathSeparator)))
                .filter(s -> !s.isBlank())
                .toList();

        assertThat(entries)
                .as("runtimeClasspath contains hydrogen-core")
                .anyMatch(entry -> entry.contains("hydrogen-core"));

        for (String forbidden : FORBIDDEN_CLASSPATH_ARTIFACTS) {
            assertThat(entries)
                    .as("runtimeClasspath must exclude %s", forbidden)
                    .noneMatch(entry -> entry.toLowerCase(Locale.ROOT).contains(forbidden.toLowerCase(Locale.ROOT)));
        }

        // Runtime classloader confirmation: district PII classes cannot even be loaded here
        for (String forbiddenClass : List.of(
                "org.hydrogen.domain.student.SmokeStudent",
                "org.hydrogen.db.tenancy.TenantPoolManager",
                "org.hydrogen.db.query.SisQueryRunner")) {
            assertThatThrownBy(() -> Class.forName(forbiddenClass))
                    .as("class %s must not be loadable from hydrogen-hub", forbiddenClass)
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }

    @Test
    void countyAggregateMigrationsContainZeroPiiColumns() throws IOException {
        Path migrationDir = Path.of("src/main/resources/db/migration/county");
        List<Path> sqlFiles;
        try (Stream<Path> walk = Files.walk(migrationDir)) {
            sqlFiles = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".sql"))
                    .sorted()
                    .toList();
        }
        assertThat(sqlFiles)
                .extracting(p -> p.getFileName().toString())
                .contains("V001__create_county_aggregates.sql");

        List<String> violations = new ArrayList<>();
        for (Path sqlFile : sqlFiles) {
            violations.addAll(scanSqlForPiiColumns(sqlFile.toString(), Files.readString(sqlFile)));
        }

        assertThat(violations).as("SQL DDL PII column violations").isEmpty();
    }

    @Test
    void sqlPiiScannerDetectsForbiddenColumnNames() {
        String leakyDdl = """
                CREATE TABLE dbo.bad_table (
                    id BIGINT NOT NULL,
                    first_name NVARCHAR(100),
                    date_of_birth DATE,
                    uic NVARCHAR(20),
                    guardian_email NVARCHAR(200)
                );
                """;
        List<String> hits = scanSqlForPiiColumns("leaky.sql", leakyDdl);
        assertThat(hits).hasSize(5);
        assertThat(hits).anyMatch(h -> h.contains("first_name"));
        assertThat(hits).anyMatch(h -> h.contains("date_of_birth"));
        assertThat(hits).anyMatch(h -> h.contains("uic"));
        assertThat(hits).anyMatch(h -> h.contains("guardian"));
        assertThat(hits).anyMatch(h -> h.contains("email"));
    }

    private static List<String> scanSqlForPiiColumns(String sourceName, String sql) {
        List<String> hits = new ArrayList<>();
        for (String column : FORBIDDEN_PII_COLUMNS) {
            Pattern pattern = Pattern.compile(
                    "(?<![a-z0-9])" + Pattern.quote(column) + "(?![a-z0-9])",
                    Pattern.CASE_INSENSITIVE);
            if (pattern.matcher(sql).find()) {
                hits.add(sourceName + " contains forbidden PII identifier: " + column);
            }
        }
        return hits;
    }
}
