package org.hydrogen.spi.conformance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.LoadedPlugins;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.PluginSecurityException;
import org.hydrogen.spi.PluginTrust;
import org.hydrogen.spi.SignedPluginLoader;
import org.hydrogen.spi.SpiVersion;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StateCompliancePackRegistry;
import org.hydrogen.spi.StudentFieldValidator;
import org.hydrogen.spi.attendance.CountDayInput;
import org.hydrogen.spi.attendance.CountDayReport;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.spi.reporting.StateReportingPack;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionExportResult;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionSpec;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.ValidationDiagnostic;

/**
 * Reusable conformance contract verifier for any {@link StateCompliancePack} implementation and its
 * signed drop-in plugin JAR.
 *
 * <p>Verifies:
 * <ul>
 *   <li>{@link PackKey} identity, {@link SpiVersion#CURRENT}, and {@link StateCompliancePackRegistry} registration;</li>
 *   <li>{@link StudentFieldValidator} determinism and zero-PII violation hygiene;</li>
 *   <li>Optional attendance-threshold evaluator boundary checks (exact {@link BigDecimal}, fail-closed negative input);</li>
 *   <li>{@link GraduationAuditor} deterministic evaluation and fail-closed negative-credit rejection;</li>
 *   <li>{@link CountDayAuditor} deterministic empty evaluation and fail-closed {@code null} rejection;</li>
 *   <li>{@link StateReportingPack} collection specs, unsupported-code refusal, empty eligibility, and fail-closed header check;</li>
 *   <li>{@link SignedPluginLoader} trusted load, isolated classloader, {@link StatePackBytecodeGuard} compliance,
 *       and fail-closed refusal of unsigned plugin archives.</li>
 * </ul>
 */
public final class StatePackConformanceContract {

    private static final String PII_CANARY = "CANARY_RAW_PII_99123";

    private StatePackConformanceContract() {}

    /** Verifies all core SPI contracts on a single {@link StateCompliancePack} instance. */
    public static void verifyPack(StateCompliancePack pack) {
        Objects.requireNonNull(pack, "pack");

        verifyPackIdentity(pack);
        verifyStudentFieldValidator(pack.studentFieldValidator());
        verifyGraduationAuditor(pack.graduationAuditor());
        verifyCountDayAuditor(pack.countDayAuditor());

        Optional<StateReportingPack> reporting = pack.reportingPack();
        assertThat(reporting).as("reportingPack() Optional must not be null").isNotNull();
        reporting.ifPresent(StatePackConformanceContract::verifyReportingPack);

        // Must register cleanly into the shared SPI registry.
        StateCompliancePackRegistry registry = new StateCompliancePackRegistry(List.of(pack));
        assertThat(registry.require(pack.stateCode(), pack.schoolYearStart())).isSameAs(pack);
    }

    /** Verifies identity invariants ({@link PackKey}, {@link SpiVersion}, state student ID label). */
    public static void verifyPackIdentity(StateCompliancePack pack) {
        assertThat(pack.spiVersion())
                .as("pack.spiVersion() must match SpiVersion.CURRENT")
                .isEqualTo(SpiVersion.CURRENT);
        assertThat(pack.stateCode())
                .as("stateCode must be a 2-letter uppercase postal code")
                .matches("^[A-Z]{2}$");
        assertThat(pack.schoolYearStart())
                .as("schoolYearStart must be within [2000, 2150]")
                .isBetween(2000, 2150);
        assertThat(pack.key())
                .as("pack.key() must equal new PackKey(stateCode, schoolYearStart)")
                .isEqualTo(new PackKey(pack.stateCode(), pack.schoolYearStart()));
        assertThat(pack.stateStudentIdLabel())
                .as("stateStudentIdLabel must be non-blank")
                .isNotBlank();
    }

    /** Verifies {@link StudentFieldValidator} accepts empty maps cleanly and never echoes raw PII in messages. */
    public static void verifyStudentFieldValidator(StudentFieldValidator validator) {
        assertThat(validator).as("studentFieldValidator() must not be null").isNotNull();

        List<StudentFieldValidator.FieldViolation> emptyResult = validator.validate(Map.of());
        assertThat(emptyResult).as("empty field map must produce zero violations").isEmpty();

        List<StudentFieldValidator.FieldViolation> probe = validator.validate(Map.of(
                "state_student_id", PII_CANARY,
                "residency_code", PII_CANARY));
        assertThat(probe).isNotNull();
        for (StudentFieldValidator.FieldViolation v : probe) {
            assertThat(v.field()).isNotBlank();
            assertThat(v.code()).isNotBlank();
            assertThat(v.message())
                    .as("FieldViolation message must never echo raw student PII")
                    .isNotBlank()
                    .doesNotContain(PII_CANARY);
        }
    }

    /**
     * Verifies a state attendance-threshold evaluator (e.g., Ohio HB 410 hours or state truancy threshold):
     * below-threshold is false, exact threshold is true, and negative input fails closed with
     * {@link IllegalArgumentException}.
     */
    public static void verifyAttendanceThresholds(
            BigDecimal threshold,
            Function<BigDecimal, Boolean> triggersThreshold) {
        Objects.requireNonNull(threshold, "threshold");
        Objects.requireNonNull(triggersThreshold, "triggersThreshold");
        assertThat(threshold.signum()).as("threshold must be positive").isPositive();

        BigDecimal justBelow = threshold.subtract(new BigDecimal("0.01"));
        assertThat(triggersThreshold.apply(BigDecimal.ZERO))
                .as("0.00 must not trigger threshold " + threshold)
                .isFalse();
        assertThat(triggersThreshold.apply(justBelow))
                .as(justBelow + " must not trigger threshold " + threshold)
                .isFalse();
        assertThat(triggersThreshold.apply(threshold))
                .as("exact threshold " + threshold + " must trigger")
                .isTrue();
        assertThatThrownBy(() -> triggersThreshold.apply(new BigDecimal("-0.01")))
                .as("negative attendance hours/days must fail closed")
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Verifies {@link GraduationAuditor} determinism on empty transcripts and fail-closed negative credit refusal. */
    public static void verifyGraduationAuditor(GraduationAuditor auditor) {
        assertThat(auditor).as("graduationAuditor() must not be null").isNotNull();

        GraduationAuditInput empty = new GraduationAuditInput(List.of(), List.of(), List.of(), null);
        GraduationAudit first = auditor.audit(empty);
        GraduationAudit second = auditor.audit(empty);

        assertThat(first).as("audit(empty) must return non-null GraduationAudit").isNotNull();
        assertThat(first).as("graduation audit must be deterministic").isEqualTo(second);
        assertThat(first.areas()).as("areas list must not be null").isNotNull();
        assertThat(first.totalEarned()).isNotNull().isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(first.totalRequired()).isNotNull().isGreaterThanOrEqualTo(BigDecimal.ZERO);

        GraduationAuditInput negativeCredit = new GraduationAuditInput(
                List.of(),
                List.of(new TranscriptEntry(
                        1L, "NEG-101", "Invalid Negative Credit", "F", null, true, "ela",
                        new BigDecimal("1.00"), new BigDecimal("-1.00"), true,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, false, false, null)),
                List.of(),
                null);
        assertThatThrownBy(() -> auditor.audit(negativeCredit))
                .as("negative credits must be rejected fail-closed")
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** Verifies {@link CountDayAuditor} determinism on empty inputs and fail-closed null rejection. */
    public static void verifyCountDayAuditor(CountDayAuditor auditor) {
        assertThat(auditor).as("countDayAuditor() must not be null").isNotNull();

        assertThatThrownBy(() -> auditor.audit(null))
                .as("countDayAuditor().audit(null) must fail closed")
                .isInstanceOfAny(NullPointerException.class, IllegalArgumentException.class);

        LocalDate fundingDate = LocalDate.of(2026, 10, 7);
        CountDayInput empty = new CountDayInput(
                fundingDate,
                fundingDate,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                null);

        CountDayReport first = auditor.audit(empty);
        CountDayReport second = auditor.audit(empty);

        assertThat(first).as("audit(empty) must return non-null CountDayReport").isNotNull();
        assertThat(first).as("count day audit must be deterministic").isEqualTo(second);
        assertThat(first.countDay()).isEqualTo(fundingDate);
        assertThat(first.rows()).isEmpty();
        assertThat(first.summary()).isNotNull();
        assertThat(first.summary().totalStudents()).isZero();
        assertThat(first.summary().countableFte()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    /** Verifies {@link StateReportingPack} collection specs, fail-closed unknown codes, and empty evaluation. */
    public static void verifyReportingPack(StateReportingPack reportingPack) {
        assertThat(reportingPack).as("reportingPack must not be null").isNotNull();

        List<CollectionSpec> specs = reportingPack.supportedCollections();
        assertThat(specs).as("supportedCollections() must be non-empty").isNotEmpty();

        Set<String> codes = new LinkedHashSet<>();
        for (CollectionSpec spec : specs) {
            assertThat(spec).isNotNull();
            assertThat(spec.collectionCode()).as("collectionCode").isNotBlank();
            assertThat(codes.add(spec.collectionCode()))
                    .as("duplicate collectionCode: " + spec.collectionCode())
                    .isTrue();
            assertThat(spec.label()).as("label for " + spec.collectionCode()).isNotBlank();
            assertThat(spec.mediaType()).as("mediaType for " + spec.collectionCode()).isNotBlank();
            assertThat(spec.fileExtension())
                    .as("fileExtension for " + spec.collectionCode())
                    .startsWith(".");
        }

        DistrictSubmittingHeader header = new DistrictSubmittingHeader(
                "000001", "Conformance District", "2026-2027", LocalDate.of(2026, 10, 7), "District");
        assertThat(reportingPack.evaluateCountDay(header, List.of()))
                .as("evaluateCountDay on empty student list must be empty")
                .isEmpty();

        assertThatThrownBy(() -> reportingPack.generateCollection(
                "unknown_conformance_collection", header, List.of(), List.of()))
                .as("unsupported collection code must fail closed")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reportingPack.generateCollection(null, header, List.of(), List.of()))
                .as("null collection code must fail closed")
                .isInstanceOf(IllegalArgumentException.class);

        // Passing null header to first supported collection must either return ERROR diagnostics with empty content
        // or throw IllegalArgumentException/NullPointerException (never silently emit a valid file).
        String firstCode = specs.getFirst().collectionCode();
        try {
            CollectionExportResult nullHeaderResult = reportingPack.generateCollection(
                    firstCode, null, List.of(), List.of());
            assertThat(nullHeaderResult.ok())
                    .as("null header must not succeed for collection " + firstCode)
                    .isFalse();
            assertThat(nullHeaderResult.content())
                    .as("failed export must emit zero bytes")
                    .isEmpty();
            assertThat(nullHeaderResult.diagnostics())
                    .as("failed export must include at least one ERROR diagnostic")
                    .anyMatch(d -> "ERROR".equals(d.severity()));
            for (ValidationDiagnostic d : nullHeaderResult.diagnostics()) {
                assertThat(d.message()).isNotBlank();
            }
        } catch (IllegalArgumentException | NullPointerException expected) {
            // Fail-closed exception is also acceptable.
        }
    }

    /**
     * Full end-to-end signed plugin JAR verification:
     * <ol>
     *   <li>Runs {@link StatePackBytecodeGuard#assertJarCompliant(Path)};</li>
     *   <li>Verifies {@code unsignedJar} (if supplied) is refused fail-closed with {@link PluginSecurityException.Reason#UNSIGNED};</li>
     *   <li>Loads {@code signedJar} through {@link SignedPluginLoader} with isolated classloader;</li>
     *   <li>Registers all discovered packs in {@link StateCompliancePackRegistry} and asserts {@code expectedKeys};</li>
     *   <li>Runs {@link #verifyPack(StateCompliancePack)} on every loaded pack.</li>
     * </ol>
     */
    public static void verifySignedPluginJar(
            Path signedJar,
            Path unsignedJarOrNull,
            PluginTrust trust,
            Set<PackKey> expectedKeys,
            ClassLoader parentLoader) throws IOException {
        Objects.requireNonNull(signedJar, "signedJar");
        Objects.requireNonNull(trust, "trust");
        Objects.requireNonNull(expectedKeys, "expectedKeys");
        assertThat(expectedKeys).as("expectedKeys must be non-empty").isNotEmpty();

        StatePackBytecodeGuard.assertJarCompliant(signedJar);

        ClassLoader effectiveParent = parentLoader != null
                ? parentLoader
                : StatePackConformanceContract.class.getClassLoader();
        SignedPluginLoader loader = new SignedPluginLoader(trust, effectiveParent);

        if (unsignedJarOrNull != null) {
            assertThatThrownBy(() -> loader.load(unsignedJarOrNull))
                    .as("unsigned plugin JAR must be refused fail-closed")
                    .isInstanceOf(PluginSecurityException.class)
                    .satisfies(e -> assertThat(((PluginSecurityException) e).reason())
                            .isEqualTo(PluginSecurityException.Reason.UNSIGNED));
        }

        try (LoadedPlugins plugins = loader.load(signedJar)) {
            List<StateCompliancePack> packs = plugins.services(StateCompliancePack.class);
            StateCompliancePackRegistry registry = new StateCompliancePackRegistry(packs);
            assertThat(registry.keys()).containsExactlyInAnyOrderElementsOf(expectedKeys);

            for (StateCompliancePack pack : packs) {
                assertThat(pack.getClass().getClassLoader())
                        .as("plugin pack must load from isolated plugin URLClassLoader")
                        .isNotSameAs(effectiveParent);
                verifyPack(pack);
            }
        }
    }
}
