package org.hydrogen.state.oh;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.state.oh.attendance.OhioEmisAttendanceAudit;
import org.hydrogen.state.oh.grading.OhioGraduationAudit;
import org.junit.jupiter.api.Test;

/**
 * Proves the Ohio pack is pure computation against {@code hydrogen-spi} only: no JDBC, Spring, JPA/Hibernate, Jackson,
 * servlet API, host module or Michigan pack, so a signed drop-in JAR can never reach a {@code DataSource} and bypass
 * {@code StudentScope} / {@code sis_query} / {@code @AuditsStudentAccess}; and that credit/FTE/hours math never touches
 * {@code double} or {@code float}.
 */
class OhioStatePackBoundaryTest {

    private static final ArchRule NO_FORBIDDEN_DEPENDENCIES = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage(
                    "java.sql..", "javax.sql..",
                    "org.springframework..",
                    "jakarta.persistence..", "javax.persistence..", "org.hibernate..",
                    "com.fasterxml.jackson..", "tools.jackson..",
                    "jakarta.servlet..", "javax.servlet..",
                    "org.hydrogen.db..", "org.hydrogen.domain..", "org.hydrogen.web..", "org.hydrogen.app..",
                    "org.hydrogen.state.mi..");

    /** Everything an Ohio class may touch: itself, the SPI and the JDK. */
    private static final ArchRule ONLY_SPI_AND_JDK = noClasses()
            .should().dependOnClassesThat().resideOutsideOfPackages(
                    "org.hydrogen.state.oh..", "org.hydrogen.spi..", "java..")
            .allowEmptyShould(false);

    /** Opcodes that do float / double arithmetic, comparison, conversion or storage. */
    private static final Pattern FLOATING_POINT_OPCODE = Pattern.compile(
            "[DF](ADD|SUB|MUL|DIV|REM|NEG|CMPL|CMPG|CONST_\\d|LOAD(_\\d)?|STORE(_\\d)?|RETURN)|[ILDF]2[DF]|[DF]2[IL]");

    @Test
    void ohioMainClassesDependOnNeitherJdbcNorSpringNorJpaNorJacksonNorHostNorMichigan() throws URISyntaxException {
        JavaClasses ohio = importMain();

        NO_FORBIDDEN_DEPENDENCIES.check(ohio);
    }

    @Test
    void ohioMainClassesTouchOnlyOhioSpiAndTheJdk() throws URISyntaxException {
        ONLY_SPI_AND_JDK.check(importMain());
    }

    @Test
    void scannerReallyReadsTheJava25ClassFiles() throws URISyntaxException {
        JavaClasses ohio = importMain();

        assertThat(ohio.contain(Ohio2025StateCompliancePack.class)).isTrue();
        assertThat(ohio.contain(Ohio2026StateCompliancePack.class)).isTrue();
        assertThat(ohio.contain(OhioStudentFieldValidator.class)).isTrue();
        assertThat(ohio.contain(OhioEmisAttendanceAudit.class)).isTrue();
        assertThat(ohio.contain(OhioGraduationAudit.class)).isTrue();
        assertThat(ohio.size()).as("imported class count").isGreaterThanOrEqualTo(8);
        // the pack genuinely implements the SPI, so "no violations" above is not about an empty import
        assertThat(ohio.get(Ohio2026StateCompliancePack.class).getAllRawInterfaces())
                .extracting(c -> c.getName()).contains(StateCompliancePack.class.getName());
    }

    @Test
    void negativeControlTheRuleDoesCatchAJdbcDependency() throws URISyntaxException {
        JavaClasses control = new ClassFileImporter().importPath(classesDirOf(JdbcUsingControlFixture.class));
        assertThat(control.contain(JdbcUsingControlFixture.class)).isTrue();

        EvaluationResult forbidden = NO_FORBIDDEN_DEPENDENCIES.evaluate(control);
        EvaluationResult allowlist = ONLY_SPI_AND_JDK.evaluate(control);

        assertThat(forbidden.hasViolation()).as("java.sql.Connection must violate the forbidden-package rule").isTrue();
        assertThat(forbidden.getFailureReport().getDetails().toString()).contains("java.sql.Connection");
        assertThat(allowlist.hasViolation()).as("java.sql.Connection must violate the allow-list rule").isTrue();
    }

    @Test
    void creditFteAndHoursMathUsesNoDoubleOrFloatArithmetic() throws Exception {
        List<String> offenders = new ArrayList<>();
        int scannedMethods = 0;
        for (Path file : classFiles(classesDirOf(OhioStateCompliancePack.class))) {
            ClassModel model = ClassFile.of().parse(Files.readAllBytes(file));
            for (MethodModel method : model.methods()) {
                scannedMethods++;
                String descriptor = method.methodTypeSymbol().descriptorString();
                if (descriptor.matches(".*[DF].*") && descriptorHasPrimitiveFloatingPoint(descriptor)) {
                    offenders.add(model.thisClass().asInternalName() + "." + method.methodName().stringValue()
                            + " has a float/double in its signature " + descriptor);
                }
                for (var code : method.code().map(CodeModel::elementList).orElse(List.of())) {
                    if (code instanceof Instruction i && FLOATING_POINT_OPCODE.matcher(i.opcode().name()).matches()) {
                        offenders.add(model.thisClass().asInternalName() + "." + method.methodName().stringValue()
                                + " uses " + i.opcode().name());
                    }
                }
            }
        }

        assertThat(scannedMethods).as("scanned methods").isGreaterThan(50);
        assertThat(offenders).as("float/double usage in the Ohio pack").isEmpty();
    }

    @Test
    void negativeControlTheFloatingPointScannerDoesCatchDoubleMath() throws Exception {
        Path file = classFiles(classesDirOf(DoubleMathControlFixture.class)).stream()
                .filter(p -> p.getFileName().toString().equals("OhioStatePackBoundaryTest$DoubleMathControlFixture.class"))
                .findFirst().orElseThrow();
        ClassModel model = ClassFile.of().parse(Files.readAllBytes(file));
        List<String> hits = new ArrayList<>();
        for (MethodModel method : model.methods()) {
            for (var code : method.code().map(CodeModel::elementList).orElse(List.of())) {
                if (code instanceof Instruction i && FLOATING_POINT_OPCODE.matcher(i.opcode().name()).matches()) {
                    hits.add(i.opcode().name());
                }
            }
        }

        assertThat(hits).as("control fixture must be flagged").isNotEmpty().contains("DMUL");
    }

    private static boolean descriptorHasPrimitiveFloatingPoint(String descriptor) {
        // Strip object types (Ljava/lang/String;) so the D / F inside a class name is not mistaken for a primitive.
        String stripped = descriptor.replaceAll("L[^;]*;", "");
        return stripped.indexOf('D') >= 0 || stripped.indexOf('F') >= 0;
    }

    private static JavaClasses importMain() throws URISyntaxException {
        return new ClassFileImporter().importPath(classesDirOf(OhioStateCompliancePack.class));
    }

    private static Path classesDirOf(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static List<Path> classFiles(Path root) throws IOException {
        assertThat(root).as("classes directory").isDirectory();
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(p -> p.toString().endsWith(".class")).toList();
        }
    }

    /** Deliberately depends on java.sql; lives in test sources only. */
    static final class JdbcUsingControlFixture {
        java.sql.Connection connection;
    }

    /** Deliberately does double arithmetic; lives in test sources only. */
    static final class DoubleMathControlFixture {
        static double scale(int credits) {
            return credits * 0.5d;
        }
    }
}
