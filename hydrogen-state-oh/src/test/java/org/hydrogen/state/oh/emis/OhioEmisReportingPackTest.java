package org.hydrogen.state.oh.emis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionExportResult;
import org.hydrogen.spi.reporting.StateReportingPack.CollectionSpec;
import org.hydrogen.spi.reporting.StateReportingPack.CountDayEligibilityResult;
import org.hydrogen.spi.reporting.StateReportingPack.CourseLinkRecord;
import org.hydrogen.spi.reporting.StateReportingPack.DistrictSubmittingHeader;
import org.hydrogen.spi.reporting.StateReportingPack.SpecialEducationMsdsDetail;
import org.hydrogen.spi.reporting.StateReportingPack.StudentSubmissionRecord;
import org.hydrogen.spi.reporting.StateReportingPack.ValidationDiagnostic;
import org.hydrogen.state.oh.Ohio2025StateCompliancePack;
import org.hydrogen.state.oh.Ohio2026StateCompliancePack;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM tests for {@link OhioEmisReportingPack} and {@link OhioEmisValidator} covering all 8 EMIS collections,
 * ADM/FTE eligibility rules, validation failures, referential integrity, and zero-PII diagnostic guarantees.
 */
class OhioEmisReportingPackTest {

    private static final LocalDate FUNDING_DATE = LocalDate.of(2026, 10, 7);
    private final OhioEmisReportingPack pack = new OhioEmisReportingPack();
    private final OhioEmisValidator validator = new OhioEmisValidator();

    @Test
    void bothOhioCompliancePacksExposeReportingPackAndAllEightCollections() {
        assertThat(new Ohio2025StateCompliancePack().reportingPack()).containsInstanceOf(OhioEmisReportingPack.class);
        assertThat(new Ohio2026StateCompliancePack().reportingPack()).containsInstanceOf(OhioEmisReportingPack.class);

        List<CollectionSpec> specs = pack.supportedCollections();
        assertThat(specs).extracting(CollectionSpec::collectionCode).containsExactly(
                OhioEmisReportingPack.COLLECTION_FD,
                OhioEmisReportingPack.COLLECTION_FN,
                OhioEmisReportingPack.COLLECTION_FS,
                OhioEmisReportingPack.COLLECTION_GI,
                OhioEmisReportingPack.COLLECTION_GQ,
                OhioEmisReportingPack.COLLECTION_CN,
                OhioEmisReportingPack.COLLECTION_LN,
                OhioEmisReportingPack.COLLECTION_BUNDLE);
        assertThat(specs).allSatisfy(spec -> {
            assertThat(spec.mediaType()).isEqualTo("text/plain; charset=utf-8");
            assertThat(spec.fileExtension()).isEqualTo(".seq");
        });

        assertThatThrownBy(() -> pack.generateCollection("oh_emis_unknown", validHeader(), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pack.generateCollection(null, validHeader(), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void generatesAllSevenIndividualCollectionsAndCombinedBundleDeterministically() {
        DistrictSubmittingHeader header = validHeader();
        StudentSubmissionRecord studentA = validStudent(
                101L, "SIS-101", "OH1234567", "Patel", "Aarav", "012345",
                LocalDate.of(2026, 8, 24), null, new BigDecimal("0.60"), "home");
        StudentSubmissionRecord studentASplit = validStudent(
                101L, "SIS-101", "OH1234567", "Patel", "Aarav", "067890",
                LocalDate.of(2026, 8, 24), null, new BigDecimal("0.40"), "jvsd");
        StudentSubmissionRecord studentB = new StudentSubmissionRecord(
                102L, "SIS-102", "OH7654321", "Carter", "Maya", "L",
                LocalDate.of(2011, 4, 12), "F", "10", "012345",
                LocalDate.of(2026, 8, 24), null, "01", null, "2",
                new BigDecimal("1.00"), "foster_504", 180, 30, 2, 1,
                true, true, true, true, true);

        CourseLinkRecord course1 = new CourseLinkRecord(
                101L, "OH1234567", "012345", null, "MTH-101", "110050", "Algebra I",
                "OH998877", "CP", new BigDecimal("1.00"), new BigDecimal("1.00"), "A", false, false);
        CourseLinkRecord course2 = new CourseLinkRecord(
                102L, "OH7654321", "012345", "067890", "CCP-201", "050014", "Composition I",
                "OH554433", "IP", new BigDecimal("1.00"), new BigDecimal("0.50"), "B+", true, false);

        Map<Long, SpecialEducationMsdsDetail> sped = Map.of(
                102L, new SpecialEducationMsdsDetail(
                        102L, "10", List.of(), "IE13", "211000",
                        LocalDate.of(2024, 9, 15), LocalDate.of(2026, 9, 15), true, null, null));

        List<StudentSubmissionRecord> students = List.of(studentA, studentASplit, studentB);
        List<CourseLinkRecord> links = List.of(course1, course2);

        CollectionExportResult fd = pack.generateCollection(OhioEmisReportingPack.COLLECTION_FD, header, students, links, sped);
        CollectionExportResult fn = pack.generateCollection(OhioEmisReportingPack.COLLECTION_FN, header, students, links, sped);
        CollectionExportResult fs = pack.generateCollection(OhioEmisReportingPack.COLLECTION_FS, header, students, links, sped);
        CollectionExportResult gi = pack.generateCollection(OhioEmisReportingPack.COLLECTION_GI, header, students, links, sped);
        CollectionExportResult gq = pack.generateCollection(OhioEmisReportingPack.COLLECTION_GQ, header, students, links, sped);
        CollectionExportResult cn = pack.generateCollection(OhioEmisReportingPack.COLLECTION_CN, header, students, links, sped);
        CollectionExportResult ln = pack.generateCollection(OhioEmisReportingPack.COLLECTION_LN, header, students, links, sped);
        CollectionExportResult bundle = pack.generateCollection(OhioEmisReportingPack.COLLECTION_BUNDLE, header, students, links, sped);

        assertThat(List.of(fd, fn, fs, gi, gq, cn, ln, bundle)).allSatisfy(res -> {
            assertThat(res.ok()).isTrue();
            assertThat(res.diagnostics()).isEmpty();
            assertThat(res.mediaType()).isEqualTo("text/plain; charset=utf-8");
            assertThat(res.fileName()).endsWith("-043802.seq");
            assertThat(res.content()).isNotEmpty();
        });

        assertThat(gi.recordCount()).isEqualTo(2);
        assertThat(fn.recordCount()).isEqualTo(2);
        assertThat(fs.recordCount()).isEqualTo(3);
        assertThat(fd.recordCount()).isEqualTo(3);
        assertThat(gq.recordCount()).isGreaterThanOrEqualTo(6);
        assertThat(cn.recordCount()).isEqualTo(2);
        assertThat(ln.recordCount()).isEqualTo(2);

        int expectedBundleTotal = gi.recordCount() + fs.recordCount() + fd.recordCount()
                + fn.recordCount() + gq.recordCount() + cn.recordCount() + ln.recordCount();
        assertThat(bundle.recordCount()).isEqualTo(expectedBundleTotal);
        assertThat(bundle.fileName()).isEqualTo("emis-bundle-043802.seq");

        List<String> bundleLines = new String(bundle.content(), StandardCharsets.UTF_8).lines().toList();
        assertThat(bundleLines).hasSize(expectedBundleTotal);
        // Verify deterministic record-type block ordering: GI -> FS -> FD -> FN -> GQ -> CN -> LN
        List<String> distinctPrefixesInOrder = bundleLines.stream()
                .map(line -> line.substring(0, 2))
                .distinct()
                .toList();
        assertThat(distinctPrefixesInOrder).containsExactly("GI", "FS", "FD", "FN", "GQ", "CN", "LN");
    }

    @Test
    void evaluateCountDayEnforcesActiveOverlapBoundsAndSplitCap() {
        DistrictSubmittingHeader header = validHeader();
        StudentSubmissionRecord active = validStudent(
                1L, "SIS-1", "OH1000001", "A", "B", "012345",
                LocalDate.of(2026, 8, 24), null, new BigDecimal("1.00"), "home");
        StudentSubmissionRecord exited = validStudent(
                2L, "SIS-2", "OH1000002", "C", "D", "012345",
                LocalDate.of(2026, 8, 24), LocalDate.of(2026, 10, 1), new BigDecimal("1.00"), "home");
        StudentSubmissionRecord inverted = validStudent(
                3L, "SIS-3", "OH1000003", "E", "F", "012345",
                LocalDate.of(2026, 10, 15), LocalDate.of(2026, 10, 1), new BigDecimal("1.00"), "home");
        StudentSubmissionRecord badFte = validStudent(
                4L, "SIS-4", "OH1000004", "G", "H", "012345",
                LocalDate.of(2026, 8, 24), null, new BigDecimal("1.25"), "home");
        StudentSubmissionRecord splitA = validStudent(
                5L, "SIS-5", "OH1000005", "I", "J", "012345",
                LocalDate.of(2026, 8, 24), null, new BigDecimal("0.60"), "home");
        StudentSubmissionRecord splitB = validStudent(
                5L, "SIS-5", "OH1000005", "I", "J", "067890",
                LocalDate.of(2026, 8, 24), null, new BigDecimal("0.50"), "jvsd");

        List<CountDayEligibilityResult> results = pack.evaluateCountDay(
                header, List.of(active, exited, inverted, badFte, splitA, splitB));

        assertThat(results).hasSize(6);
        assertThat(results.get(0).eligible()).isTrue();
        assertThat(results.get(0).claimedFte()).isEqualTo(new BigDecimal("1.0000"));
        assertThat(results.get(1).eligible()).isFalse();
        assertThat(results.get(1).ruleCode()).isEqualTo(OhioEmisReportingPack.RULE_NOT_ACTIVE_ON_FUNDING_DATE);
        assertThat(results.get(2).eligible()).isFalse();
        assertThat(results.get(2).ruleCode()).isEqualTo(OhioEmisReportingPack.RULE_INVALID_DATE_RANGE);
        assertThat(results.get(3).eligible()).isFalse();
        assertThat(results.get(3).ruleCode()).isEqualTo(OhioEmisReportingPack.RULE_FTE_OUT_OF_RANGE);
        assertThat(results.get(4).eligible()).isFalse();
        assertThat(results.get(4).ruleCode()).isEqualTo(OhioEmisReportingPack.RULE_FTE_SPLIT_EXCEEDS_ONE);
        assertThat(results.get(5).eligible()).isFalse();
        assertThat(results.get(5).ruleCode()).isEqualTo(OhioEmisReportingPack.RULE_FTE_SPLIT_EXCEEDS_ONE);
    }

    @Test
    void validatorRejectsOverlappingFsStandingsSplitCapAndReferentialIntegrityViolations() {
        DistrictSubmittingHeader header = validHeader();
        // Overlapping FS dates at SAME building IRN 012345
        StudentSubmissionRecord overlap1 = validStudent(
                10L, "SIS-10", "OH2000010", "Kim", "Min", "012345",
                LocalDate.of(2026, 8, 24), LocalDate.of(2026, 11, 1), new BigDecimal("0.50"), "home");
        StudentSubmissionRecord overlap2 = validStudent(
                10L, "SIS-10", "OH2000010", "Kim", "Min", "012345",
                LocalDate.of(2026, 10, 15), null, new BigDecimal("0.60"), "home");

        CollectionExportResult failedOverlap = pack.generateCollection(
                OhioEmisReportingPack.COLLECTION_FS, header, List.of(overlap1, overlap2), List.of());
        assertThat(failedOverlap.ok()).isFalse();
        assertThat(failedOverlap.content()).isEmpty();
        assertThat(failedOverlap.diagnostics()).extracting(ValidationDiagnostic::code)
                .contains(OhioEmisValidator.CODE_OVERLAPPING_FS_STANDING, OhioEmisValidator.CODE_FTE_SPLIT_EXCEEDS_ONE);

        // Sequential non-overlapping dates at SAME building IRN 012345 -> VALID!
        StudentSubmissionRecord seq1 = validStudent(
                11L, "SIS-11", "OH2000011", "Lee", "Sam", "012345",
                LocalDate.of(2026, 8, 24), LocalDate.of(2026, 10, 10), new BigDecimal("1.00"), "home");
        StudentSubmissionRecord seq2 = validStudent(
                11L, "SIS-11", "OH2000011", "Lee", "Sam", "012345",
                LocalDate.of(2026, 10, 15), null, new BigDecimal("1.00"), "home");
        StudentSubmissionRecord seq1WithExit = new StudentSubmissionRecord(
                seq1.studentId(), seq1.sisId(), seq1.stateStudentId(), seq1.lastName(), seq1.firstName(),
                seq1.middleName(), seq1.birthDate(), seq1.gender(), seq1.gradeLevel(), seq1.stateSchoolCode(),
                seq1.entryDate(), seq1.exitDate(), seq1.entryCode(), "41", seq1.residencyCode(),
                seq1.fte(), seq1.enrollmentRole(), seq1.totalScheduledDays(), seq1.daysPresentOnCountDay(),
                0, 0, true, false, false, false, false);

        CollectionExportResult validSequential = pack.generateCollection(
                OhioEmisReportingPack.COLLECTION_FS, header, List.of(seq1WithExit, seq2), List.of());
        assertThat(validSequential.ok()).isTrue();
        assertThat(validSequential.recordCount()).isEqualTo(2);

        // Referential integrity: LN references an SSID absent from GI/FS student list
        CourseLinkRecord orphanCourse = new CourseLinkRecord(
                999L, "OH9999999", "012345", null, "ENG-101", "050014", "English 9",
                "OH111222", "CP", new BigDecimal("1.00"), new BigDecimal("1.00"), "A", false, false);
        CollectionExportResult orphanBundle = pack.generateCollection(
                OhioEmisReportingPack.COLLECTION_BUNDLE, header, List.of(seq2), List.of(orphanCourse));
        assertThat(orphanBundle.ok()).isFalse();
        assertThat(orphanBundle.diagnostics()).extracting(ValidationDiagnostic::code)
                .contains(OhioEmisValidator.CODE_MISSING_GI_REFERENCE);

        // Direct cross-record integrity helper
        List<ValidationDiagnostic> cross = validator.validateCrossRecordReferentialIntegrity(
                Set.of("OH1000001"),
                Set.of("OH1000001", "OH2000002"),
                Set.of("OH1000001", "OH3000003"),
                Set.of("OH4000004"),
                Set.of("OH5000005"));
        assertThat(cross).extracting(ValidationDiagnostic::code).contains(
                OhioEmisValidator.CODE_MISSING_GI_REFERENCE,
                OhioEmisValidator.CODE_MISSING_FS_REFERENCE,
                OhioEmisValidator.CODE_MISSING_FD_REFERENCE);
        assertThat(cross).allSatisfy(d -> assertThat(d.message())
                .doesNotContain("OH2000002")
                .doesNotContain("OH3000003")
                .doesNotContain("OH4000004")
                .doesNotContain("OH5000005"));
    }

    @Test
    void diagnosticsNeverLeakRawStudentPiiNamesDobsOrSsids() {
        String canarySsid = "bad-SSID-9999";
        String canaryLast = "CanaryLastNameXYZ";
        String canaryFirst = "CanaryFirstNameXYZ";
        LocalDate canaryDob = LocalDate.of(2011, 11, 29);

        DistrictSubmittingHeader badHeader = new DistrictSubmittingHeader("123", "Bad District", "", FUNDING_DATE, "District");
        StudentSubmissionRecord badStudent = new StudentSubmissionRecord(
                500L, "SIS-500", canarySsid, canaryLast, canaryFirst, "M",
                canaryDob, "Q", "09", "bad-irn",
                LocalDate.of(2026, 10, 20), LocalDate.of(2026, 10, 1), "01", null, "9",
                new BigDecimal("1.50"), "home", -1, -1, -1, -1,
                false, false, false, false, false);

        CourseLinkRecord badCourse = new CourseLinkRecord(
                500L, canarySsid, "bad-irn", "bad-host", "", "ABC", "Bad Course",
                "", "BOGUS", new BigDecimal("0.50"), new BigDecimal("1.00"), "A", false, false);

        CollectionExportResult result = pack.generateCollection(
                OhioEmisReportingPack.COLLECTION_BUNDLE, badHeader, List.of(badStudent), List.of(badCourse));

        assertThat(result.ok()).isFalse();
        assertThat(result.diagnostics()).isNotEmpty();
        assertThat(result.diagnostics()).allSatisfy(d -> {
            assertThat(d.message())
                    .doesNotContain(canarySsid)
                    .doesNotContain(canaryLast)
                    .doesNotContain(canaryFirst)
                    .doesNotContain(canaryDob.toString())
                    .doesNotContain("20111129")
                    .doesNotContain("bad-irn")
                    .doesNotContain("bad-host");
            assertThat(d.code()).doesNotContain(canarySsid);
        });
    }

    private static DistrictSubmittingHeader validHeader() {
        return new DistrictSubmittingHeader(
                "043802",
                "Columbus City Schools",
                "2026-2027",
                FUNDING_DATE,
                "District");
    }

    private static StudentSubmissionRecord validStudent(
            long studentId,
            String sisId,
            String ssid,
            String lastName,
            String firstName,
            String buildingIrn,
            LocalDate entryDate,
            LocalDate exitDate,
            BigDecimal fte,
            String role) {
        return new StudentSubmissionRecord(
                studentId, sisId, ssid, lastName, firstName, null,
                LocalDate.of(2012, 3, 15), "M", "09", buildingIrn,
                entryDate, exitDate, "01", exitDate == null ? null : "41", "1",
                fte, role, 180, 25, 1, 0,
                true, false, false, false, false);
    }
}
