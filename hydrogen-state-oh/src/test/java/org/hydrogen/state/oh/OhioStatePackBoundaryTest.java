package org.hydrogen.state.oh;

import static com.tngtech.archunit.base.DescribedPredicate.or;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackages;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.type;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewPrimitiveArrayInstruction;
import java.math.BigDecimal;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.state.oh.attendance.OhioAttendanceThresholds;
import org.hydrogen.state.oh.attendance.OhioEmisAdmAuditor;
import org.hydrogen.state.oh.grading.OhioGraduationAudit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Proves the Ohio pack is pure computation against {@code hydrogen-spi} only: no JDBC, network, file system,
 * reflection or process spawning, no Spring, JPA/Hibernate, Jackson, servlet API, host module or Michigan pack, so a
 * signed drop-in JAR can never reach a {@code DataSource} and bypass {@code StudentScope} / {@code sis_query} /
 * {@code @AuditsStudentAccess}; and that credit and hours math never touches {@code double} or {@code float}.
 *
 * <p>Every rule has a negative control that imports <em>one</em> deliberately bad fixture class (never the whole
 * test-classes directory) and shows the rule really fires.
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

    /**
     * Everything an Ohio class may touch: itself, the SPI and the JDK, minus the JDK's escape hatches (JDBC, network,
     * file system, reflection, process spawning).
     */
    private static final ArchRule ONLY_SPI_AND_PURE_JDK = noClasses()
            .should().dependOnClassesThat(or(
                    resideOutsideOfPackages("org.hydrogen.state.oh..", "org.hydrogen.spi..", "java.."),
                    resideInAnyPackage("java.sql..", "java.net..", "java.nio.file..", "java.lang.reflect.."),
                    type(ProcessBuilder.class),
                    type(Runtime.class)))
            .allowEmptyShould(false);

    /** Opcodes that do float / double arithmetic, comparison, conversion, array access or storage. */
    private static final Pattern FLOATING_POINT_OPCODE = Pattern.compile(
            "[DF](ADD|SUB|MUL|DIV|REM|NEG|CMPL|CMPG|CONST_\\d|A?LOAD(_\\d)?|A?STORE(_\\d)?|RETURN)|[ILDF]2[DF]|[DF]2[IL]");

    @Test
    void ohioMainClassesDependOnNeitherJdbcNorSpringNorJpaNorJacksonNorHostNorMichigan() throws URISyntaxException {
        NO_FORBIDDEN_DEPENDENCIES.check(importMain());
    }

    @Test
    void ohioMainClassesTouchOnlyOhioSpiAndThePureJdk() throws URISyntaxException {
        ONLY_SPI_AND_PURE_JDK.check(importMain());
    }

    @Test
    void scannerReallyReadsTheJava25ClassFiles() throws URISyntaxException {
        JavaClasses ohio = importMain();

        assertThat(ohio.contain(Ohio2025StateCompliancePack.class)).isTrue();
        assertThat(ohio.contain(Ohio2026StateCompliancePack.class)).isTrue();
        assertThat(ohio.contain(OhioStudentFieldValidator.class)).isTrue();
        assertThat(ohio.contain(OhioEmisAdmAuditor.class)).isTrue();
        assertThat(ohio.contain(OhioAttendanceThresholds.class)).isTrue();
        assertThat(ohio.contain(OhioGraduationAudit.class)).isTrue();
        // 6 top-level classes plus the nested records / enums / helpers of the audit and thresholds
        assertThat(ohio.size()).as("imported class count").isGreaterThanOrEqualTo(8);
        // the pack genuinely implements the SPI, so "no violations" above is not about an empty import
        assertThat(ohio.get(Ohio2026StateCompliancePack.class).getAllRawInterfaces())
                .extracting(c -> c.getName()).contains(StateCompliancePack.class.getName());
    }

    // ---- negative controls for the dependency rules ------------------------------------------------------------

    @Test
    void negativeControlTheForbiddenPackageRuleCatchesAJdbcDependency() {
        JavaClasses control = new ClassFileImporter().importClasses(JdbcUsingControlFixture.class);
        assertThat(control).as("exactly the one fixture class is imported").hasSize(1);

        EvaluationResult forbidden = NO_FORBIDDEN_DEPENDENCIES.evaluate(control);

        assertThat(forbidden.hasViolation()).as("java.sql.Connection must violate the forbidden-package rule").isTrue();
        assertThat(forbidden.getFailureReport().getDetails().toString()).contains("java.sql.Connection");
    }

    @ParameterizedTest
    @ValueSource(classes = {JdbcUsingControlFixture.class, NetUsingControlFixture.class, FileUsingControlFixture.class,
            ReflectionUsingControlFixture.class, ProcessUsingControlFixture.class, RuntimeUsingControlFixture.class})
    void negativeControlTheAllowListCatchesEveryJdkEscapeHatch(Class<?> fixture) {
        JavaClasses control = new ClassFileImporter().importClasses(fixture);
        assertThat(control).as("exactly the one fixture class is imported").hasSize(1);

        EvaluationResult allowList = ONLY_SPI_AND_PURE_JDK.evaluate(control);

        assertThat(allowList.hasViolation()).as(fixture.getSimpleName() + " must violate the allow-list").isTrue();
    }

    @Test
    void positiveControlTheAllowListAcceptsPureBigDecimalMath() {
        JavaClasses control = new ClassFileImporter().importClasses(PureControlFixture.class);
        assertThat(control).hasSize(1);

        assertThat(ONLY_SPI_AND_PURE_JDK.evaluate(control).hasViolation())
                .as("a class using only java.lang / java.math must pass, or the rule flags everything").isFalse();
    }

    // ---- floating point --------------------------------------------------------------------------------------

    @Test
    void creditAndHoursMathUsesNoDoubleOrFloat() throws Exception {
        List<String> offenders = new ArrayList<>();
        int scannedMethods = 0;
        for (Path file : classFiles(classesDirOf(OhioStateCompliancePack.class))) {
            ClassModel model = ClassFile.of().parse(Files.readAllBytes(file));
            scannedMethods += model.methods().size();
            offenders.addAll(floatingPointUses(model));
        }

        // The pack has about 80 methods after the Count Day logic was removed; 40 is a floor that still proves the
        // scan read real code rather than an empty directory.
        assertThat(scannedMethods).as("scanned methods").isGreaterThan(40);
        assertThat(offenders).as("float/double usage in the Ohio pack").isEmpty();
    }

    @Test
    void negativeControlTheScannerCatchesDoubleArithmetic() throws IOException {
        assertThat(floatingPointUses(parse(DoubleMathControlFixture.class))).anyMatch(h -> h.contains("DMUL"));
    }

    @Test
    void negativeControlTheScannerCatchesBigDecimalValueOfADoubleLiteral() throws IOException {
        List<String> hits = floatingPointUses(parse(BigDecimalFromDoubleControlFixture.class));

        assertThat(hits).as("the ldc2_w double constant").anyMatch(h -> h.contains("double constant 0.1"));
        assertThat(hits).as("the (D) descriptor of BigDecimal.valueOf").anyMatch(h -> h.contains("invokes valueOf(D)"));
    }

    @Test
    void negativeControlTheScannerCatchesADoubleField() throws IOException {
        assertThat(floatingPointUses(parse(DoubleFieldControlFixture.class)))
                .anyMatch(h -> h.contains("field cachedCredits has type D"));
    }

    @Test
    void negativeControlTheScannerCatchesFloatArrayAccess() throws IOException {
        List<String> hits = floatingPointUses(parse(FloatArrayControlFixture.class));

        assertThat(hits).anyMatch(h -> h.contains("NEWARRAY float"));
        assertThat(hits).anyMatch(h -> h.contains("FASTORE"));
        assertThat(hits).anyMatch(h -> h.contains("FALOAD"));
    }

    @Test
    void longConstantsAreNotFloatingPoint() throws IOException {
        // ldc2_w also loads long constants; those are exact integers (the audit's magnitude guards compare longs), so
        // only the double ones are reported.
        assertThat(floatingPointUses(parse(LongConstantControlFixture.class))).isEmpty();
    }

    /** Every place a class declares, loads, stores, computes with or passes a {@code float} or {@code double}. */
    private static List<String> floatingPointUses(ClassModel model) {
        String owner = model.thisClass().asInternalName();
        List<String> hits = new ArrayList<>();
        for (FieldModel field : model.fields()) {
            String descriptor = field.fieldTypeSymbol().descriptorString();
            if (hasPrimitiveFloatingPoint(descriptor)) {
                hits.add(owner + " field " + field.fieldName().stringValue() + " has type " + descriptor);
            }
        }
        for (MethodModel method : model.methods()) {
            String where = owner + "." + method.methodName().stringValue();
            String descriptor = method.methodTypeSymbol().descriptorString();
            if (hasPrimitiveFloatingPoint(descriptor)) {
                hits.add(where + " has a float/double in its signature " + descriptor);
            }
            for (CodeElement element : method.code().map(CodeModel::elementList).orElse(List.of())) {
                if (!(element instanceof Instruction i)) {
                    continue;
                }
                if (FLOATING_POINT_OPCODE.matcher(i.opcode().name()).matches()) {
                    hits.add(where + " uses " + i.opcode().name());
                }
                switch (element) {
                    case ConstantInstruction c when c.constantValue() instanceof Double d ->
                            hits.add(where + " loads double constant " + d + " (" + i.opcode().name() + ")");
                    case ConstantInstruction c when c.constantValue() instanceof Float f ->
                            hits.add(where + " loads float constant " + f + " (" + i.opcode().name() + ")");
                    case InvokeInstruction inv when hasPrimitiveFloatingPoint(inv.typeSymbol().descriptorString()) ->
                            hits.add(where + " invokes " + inv.name().stringValue() + inv.typeSymbol().descriptorString());
                    case InvokeDynamicInstruction indy
                            when hasPrimitiveFloatingPoint(indy.typeSymbol().descriptorString()) ->
                            hits.add(where + " invokedynamic " + indy.typeSymbol().descriptorString());
                    case FieldInstruction f when hasPrimitiveFloatingPoint(f.typeSymbol().descriptorString()) ->
                            hits.add(where + " accesses field " + f.name().stringValue() + " of type "
                                    + f.typeSymbol().descriptorString());
                    case NewPrimitiveArrayInstruction a
                            when a.typeKind() == TypeKind.DOUBLE || a.typeKind() == TypeKind.FLOAT ->
                            hits.add(where + " uses NEWARRAY " + a.typeKind().name().toLowerCase());
                    default -> { }
                }
            }
        }
        return hits;
    }

    private static boolean hasPrimitiveFloatingPoint(String descriptor) {
        // Strip object types (Ljava/lang/Double;) so the D / F inside a class name is not mistaken for a primitive.
        String stripped = descriptor.replaceAll("L[^;]*;", "");
        return stripped.indexOf('D') >= 0 || stripped.indexOf('F') >= 0;
    }

    private static ClassModel parse(Class<?> type) throws IOException {
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        try (InputStream in = type.getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            return ClassFile.of().parse(in.readAllBytes());
        }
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

    // ---- fixtures (test sources only) ------------------------------------------------------------------------

    static final class JdbcUsingControlFixture {
        java.sql.Connection connection;
    }

    static final class NetUsingControlFixture {
        java.net.URI endpoint;
    }

    static final class FileUsingControlFixture {
        java.nio.file.Path spool;
    }

    static final class ReflectionUsingControlFixture {
        java.lang.reflect.Method backdoor;
    }

    static final class ProcessUsingControlFixture {
        ProcessBuilder shell;
    }

    static final class RuntimeUsingControlFixture {
        Runtime runtime;
    }

    static final class PureControlFixture {
        static BigDecimal half(BigDecimal credits) {
            return credits.divide(BigDecimal.TWO);
        }
    }

    static final class DoubleMathControlFixture {
        static double scale(int credits) {
            return credits * 0.5d;
        }
    }

    static final class BigDecimalFromDoubleControlFixture {
        static BigDecimal tenth() {
            return BigDecimal.valueOf(0.1);
        }
    }

    static final class DoubleFieldControlFixture {
        BigDecimal credits;
        double cachedCredits;
    }

    static final class FloatArrayControlFixture {
        static Object roundTrip(Object unused) {
            float[] values = new float[1];
            values[0] = 2;
            return values[0] > 1 ? "big" : "small";
        }
    }

    static final class LongConstantControlFixture {
        static boolean huge(long magnitude) {
            return magnitude > 1_000_000_000_000L;
        }
    }
}
