package org.hydrogen.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

/** Regression tests for the M7-1 review findings on the cutover planner (I-1 to I-5, M-6). */
class CutoverPlannerHardeningTest {

    private static final CutoverMappingProfile PROFILE = CutoverMappingProfile.builder("p", "MI", "2026-2027")
            .schools("100")
            .build();

    private static final String STU = "sis_id,state_student_id,first_name,last_name,birth_date,school_code\n";
    private static final String ENR = "sis_id,school_code,school_year,entry_date,exit_date,fte,enrollment_type\n";
    private static final String ONE_STUDENT = STU + "S1,,Zelphinia,Quartermaine,2010-01-01,100\n";

    private static final List<String> PII = List.of("Zelphinia", "Quartermaine", "Bob", "Ray", "S1", "SQ", "2010-01-01");

    // ---- I-1: identifier variants -------------------------------------------------------------------------

    static List<String[]> idVariants() {
        return List.of(
                new String[] {"case", "S1", "s1"},
                new String[] {"nbsp", "S1", "S1 "},
                new String[] {"zero-width space", "S1", "S1​"},
                new String[] {"internal NUL", "S1", "S\u00001"},
                new String[] {"full width", "ＳＱ", "SQ"});
    }

    @ParameterizedTest(name = "duplicate sis_id under fold: {0}")
    @MethodSource("idVariants")
    void sisIdVariantsAreDuplicates(String label, String a, String b) {
        String students = STU + a + ",,Zelphinia,Quartermaine,2010-01-01,100\n" + b + ",,Bob,Ray,2011-01-01,100\n";
        ReconciliationReport report = plan(PROFILE, students, ENR).report();
        assertThat(report.cutoverAllowed()).as(label).isFalse();
        assertThat(report.errors()).filteredOn(f -> f.code().equals("DUPLICATE_SIS_ID"))
                .extracting(Finding::lineNumber).containsExactly(2L, 3L);
        assertNoPii(report);
    }

    @ParameterizedTest(name = "duplicate state_student_id under fold: {0}")
    @MethodSource("idVariants")
    void stateIdVariantsAreDuplicates(String label, String a, String b) {
        String students = STU + "A," + a + ",Zelphinia,Quartermaine,2010-01-01,100\nB," + b + ",Bob,Ray,2011-01-01,100\n";
        ReconciliationReport report = plan(PROFILE, students, ENR).report();
        assertThat(report.cutoverAllowed()).as(label).isFalse();
        assertThat(report.errors()).filteredOn(f -> f.code().equals("DUPLICATE_STATE_STUDENT_ID"))
                .extracting(Finding::lineNumber).containsExactly(2L, 3L);
        assertNoPii(report);
    }

    @Test
    void controlAndFormatCharactersInIdsAreRefusedWithAClearCode() {
        String students = STU
                + "S\u00001,,Zelphinia,Quartermaine,2010-01-01,100\n"
                + "\"S\t2\",,Bob,Ray,2011-01-01,100\n"
                + "S3​,,Bob,Ray,2011-01-02,100\n"
                + "S4,\u00851234,Bob,Ray,2011-01-03,100\n"
                + " 　 ,,Bob,Ray,2011-01-04,100\n"
                + "S6,,Bob,Ray,2011-01-05,1\u000300\n";
        ReconciliationReport report = plan(PROFILE, students, ENR).report();
        assertThat(report.errors()).filteredOn(f -> f.code().equals("INVALID_ID_CHARACTER"))
                .extracting(f -> f.lineNumber() + ":" + f.message())
                .containsExactly(
                        "2:sis_id contains a control or format character",
                        "3:sis_id contains a control or format character",
                        "4:sis_id contains a control or format character",
                        "5:state_student_id contains a control or format character",
                        "6:sis_id contains a non-ASCII space character",
                        "7:school_code contains a control or format character");
        assertNoPii(report);
    }

    @Test
    void crossFileReferencesMustMatchExactlyAndVariantsAreFlagged() {
        // The enrollment spells the id differently. A loader joining on the stored value would not find the
        // student, so it is refused with its own code, and its FTE still counts against the same student.
        String enrollments = ENR
                + "S1,100,2026-2027,2026-09-01,,1.00,primary\n"
                + "s1,100,2026-2027,2026-09-01,,0.50,secondary\n"
                + "\uFF33\uFF11,100,2025-2026,2025-09-01,2026-06-01,1.00,primary\n"
                + "S404,100,2025-2026,2025-09-01,2026-06-01,1.00,primary\n";
        ReconciliationReport report = plan(PROFILE, ONE_STUDENT, enrollments).report();
        assertThat(report.errors()).extracting(f -> f.lineNumber() + ":" + f.code())
                .containsExactly("2:FTE_TOTAL_EXCEEDED", "3:FTE_TOTAL_EXCEEDED", "3:STUDENT_ID_VARIANT",
                        "4:STUDENT_ID_VARIANT", "5:ORPHAN_STUDENT");
        assertThat(report.errors()).filteredOn(f -> f.code().equals("STUDENT_ID_VARIANT")).first()
                .extracting(Finding::message)
                .isEqualTo("sis_id matches the student on line 2 only when case, width and spacing are ignored");
        assertNoPii(report);
    }

    // The line lists in duplicate and FTE messages are built once per group, not once per row.
    @Test
    void hugeDuplicateAndFteGroupsStayLinear() {
        int n = 60_000;
        StringBuilder students = new StringBuilder(STU);
        StringBuilder enrollments = new StringBuilder(ENR);
        for (int i = 0; i < n; i++) {
            students.append("S1,,Zelphinia,Quartermaine,2010-01-01,100\n");
            enrollments.append("S1,100,2026-2027,2026-09-01,,0.5,secondary\n");
        }
        ReconciliationReport report = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> plan(PROFILE, students.toString(), enrollments.toString()).report());
        assertThat(report.errors()).filteredOn(f -> f.code().equals("DUPLICATE_SIS_ID"))
                .hasSize((int) ReconciliationReport.MAX_FINDINGS_PER_CODE).first()
                .extracting(Finding::message)
                .isEqualTo("sis_id is also used on lines 3, 4, 5, 6, 7, 8, 9, 10, 11, 12 and " + (n - 11) + " more");
        assertThat(report.errors()).filteredOn(f -> f.code().equals("FTE_TOTAL_EXCEEDED"))
                .hasSize((int) ReconciliationReport.MAX_FINDINGS_PER_CODE).first()
                .extracting(Finding::message)
                .isEqualTo("concurrent FTE for this student in 2026-2027 totals 30000.0, above the 1.00 limit "
                        + "(lines 2, 3, 4, 5, 6, 7, 8, 9, 10, 11 and " + (n - 10) + " more)");
        // Every row was still flagged: the rest are counted, not listed.
        assertThat(report.errorCount()).isEqualTo(2L * n);
    }

    @Test
    void foldIsAComparisonKeyOnlyAndLeavesTheDigestAlone() {
        CutoverPlan plan = plan(PROFILE, STU + "Ab1,,Zelphinia,Quartermaine,2010-01-01,100\n", ENR);
        assertThat(plan.acceptedRecords()).singleElement().extracting(r -> r.get("sis_id")).isEqualTo("Ab1");
        assertThat(plan.canonicalText()).contains("sis_id=3:Ab1");
    }

    // ---- I-2: open enrollments ----------------------------------------------------------------------------

    private static final String TWO_FULL_YEAR_PRIMARIES = ENR
            + "S1,100,2026-2027,2026-09-01,2027-06-30,1.00,primary\n"
            + "S1,100,2026-2027,2026-09-01,2027-06-30,1.00,primary\n";

    @Test
    void overlappingFutureExitPrimariesTripTheChecksWithoutACutoverDate() {
        ReconciliationReport report = plan(PROFILE, ONE_STUDENT, TWO_FULL_YEAR_PRIMARIES).report();
        assertThat(report.cutoverAllowed()).isFalse();
        assertThat(report.errors()).extracting(f -> f.lineNumber() + ":" + f.code())
                .containsExactlyInAnyOrder("2:FTE_TOTAL_EXCEEDED", "3:FTE_TOTAL_EXCEEDED",
                        "2:MULTIPLE_OPEN_PRIMARY", "3:MULTIPLE_OPEN_PRIMARY");
        assertThat(report.errors()).filteredOn(f -> f.code().equals("FTE_TOTAL_EXCEEDED")).first()
                .extracting(Finding::message)
                .isEqualTo("concurrent FTE for this student in 2026-2027 totals 2.00, above the 1.00 limit (lines 2, 3)");
        assertNoPii(report);
    }

    @Test
    void overlappingFutureExitPrimariesTripTheChecksWithACutoverDate() {
        CutoverMappingProfile withDate = CutoverMappingProfile.builder("p", "MI", "2026-2027").schools("100")
                .cutoverDate(LocalDate.of(2026, 12, 13)).build();
        ReconciliationReport report = plan(withDate, ONE_STUDENT, TWO_FULL_YEAR_PRIMARIES).report();
        assertThat(report.errors()).extracting(f -> f.lineNumber() + ":" + f.code())
                .containsExactlyInAnyOrder("2:FTE_TOTAL_EXCEEDED", "3:FTE_TOTAL_EXCEEDED",
                        "2:MULTIPLE_OPEN_PRIMARY", "3:MULTIPLE_OPEN_PRIMARY");
    }

    @Test
    void sequentialMidYearTransferIsAcceptedInBothModes() {
        String transfer = ENR
                + "S1,100,2026-2027,2026-09-01,2026-12-01,1.00,primary\n"
                + "S1,100,2026-2027,2026-12-02,,1.00,primary\n";
        assertThat(plan(PROFILE, ONE_STUDENT, transfer).report().findings()).isEmpty();
        CutoverMappingProfile withDate = CutoverMappingProfile.builder("p", "MI", "2026-2027").schools("100")
                .cutoverDate(LocalDate.of(2026, 12, 13)).build();
        ReconciliationReport report = plan(withDate, ONE_STUDENT, transfer).report();
        assertThat(report.findings()).isEmpty();
        assertThat(report.totalOpenFte()).isEqualTo(new BigDecimal("1.00"));
    }

    @Test
    void overlapIsMeasuredAtEachDateNotPairwise() {
        // A overlaps B and B overlaps C, but no date has more than 1.00 enrolled.
        String chain = ENR
                + "S1,100,2026-2027,2026-09-01,2026-10-31,0.50,secondary\n"
                + "S1,100,2026-2027,2026-10-01,2026-12-31,0.50,secondary\n"
                + "S1,100,2026-2027,2026-11-01,,0.50,secondary\n";
        assertThat(plan(PROFILE, ONE_STUDENT, chain).report().findings()).isEmpty();

        // Only the rows enrolled on an over-limit date are flagged: line 4 never overlaps line 3.
        String peak = ENR
                + "S1,100,2026-2027,2026-09-01,,0.60,primary\n"
                + "S1,100,2026-2027,2026-10-01,2026-10-31,0.60,secondary\n"
                + "S1,100,2026-2027,2026-12-01,,0.30,secondary\n";
        ReconciliationReport report = plan(PROFILE, ONE_STUDENT, peak).report();
        assertThat(report.errors()).extracting(f -> f.lineNumber() + ":" + f.code())
                .containsExactly("2:FTE_TOTAL_EXCEEDED", "3:FTE_TOTAL_EXCEEDED");
        assertThat(report.errors().getFirst().message())
                .isEqualTo("concurrent FTE for this student in 2026-2027 totals 1.20, above the 1.00 limit (lines 2, 3)");
    }

    // Orchestrator ruling: an exit date equal to another enrollment's entry date is a handoff, not an overlap.
    private static final String HANDOFF = ENR
            + "S1,100,2026-2027,2026-09-01,2026-12-01,1.00,primary\n"
            + "S1,100,2026-2027,2026-12-01,,1.00,primary\n";

    @Test
    void sameDayHandoffPassesWithoutACutoverDate() {
        assertThat(plan(PROFILE, ONE_STUDENT, HANDOFF).report().findings()).isEmpty();
    }

    @Test
    void sameDayHandoffPassesWithACutoverDateBeforeTheHandoff() {
        // Both rows are open on 2026-11-15 (the first exits on or after it), but they only meet on the handoff day.
        CutoverMappingProfile withDate = CutoverMappingProfile.builder("p", "MI", "2026-2027").schools("100")
                .cutoverDate(LocalDate.of(2026, 11, 15)).build();
        ReconciliationReport report = plan(withDate, ONE_STUDENT, HANDOFF).report();
        assertThat(report.findings()).isEmpty();
        assertThat(report.totalOpenFte()).isEqualTo(new BigDecimal("2.00"));
    }

    @Test
    void oneSharedDayBeyondTheHandoffStillOverlaps() {
        String oneDay = ENR
                + "S1,100,2026-2027,2026-09-01,2026-12-02,1.00,primary\n"
                + "S1,100,2026-2027,2026-12-01,,1.00,primary\n";
        CutoverMappingProfile withDate = CutoverMappingProfile.builder("p", "MI", "2026-2027").schools("100")
                .cutoverDate(LocalDate.of(2026, 11, 15)).build();
        for (CutoverMappingProfile p : List.of(PROFILE, withDate)) {
            assertThat(plan(p, ONE_STUDENT, oneDay).report().errors())
                    .extracting(f -> f.lineNumber() + ":" + f.code())
                    .containsExactlyInAnyOrder("2:FTE_TOTAL_EXCEEDED", "3:FTE_TOTAL_EXCEEDED",
                            "2:MULTIPLE_OPEN_PRIMARY", "3:MULTIPLE_OPEN_PRIMARY");
        }
    }

    @Test
    void identicalRangesStillOverlapIncludingSingleDayEnrollments() {
        String singleDay = ENR
                + "S1,100,2026-2027,2026-12-01,2026-12-01,1.00,primary\n"
                + "S1,100,2026-2027,2026-12-01,2026-12-01,1.00,primary\n";
        assertThat(plan(PROFILE, ONE_STUDENT, singleDay).report().errors()).extracting(Finding::code)
                .contains("FTE_TOTAL_EXCEEDED", "MULTIPLE_OPEN_PRIMARY");
        // The full-year identical case is overlappingFutureExitPrimariesTripTheChecks*.
    }

    // ---- I-3: optional columns that carry checks ----------------------------------------------------------

    @Test
    void missingCheckColumnsAreRefusedUnlessDeclaredAbsent() {
        String noStateId = "sis_id,first_name,last_name,birth_date,school_code\n"
                + "A,Zelphinia,Quartermaine,2010-01-01,100\n";
        assertThatThrownBy(() -> plan(PROFILE, noStateId, ENR))
                .isInstanceOf(CutoverRefusedException.class)
                .hasMessage("student file is missing mapped column(s) 'state_student_id' (state_student_id)")
                .satisfies(e -> assertThat(((CutoverRefusedException) e).code()).isEqualTo("MISSING_COLUMN"));

        String noExitOrYear = "sis_id,school_code,entry_date,fte,enrollment_type\n";
        assertThatThrownBy(() -> plan(PROFILE, ONE_STUDENT, noExitOrYear))
                .isInstanceOf(CutoverRefusedException.class)
                .hasMessage("enrollment file is missing mapped column(s) 'school_year' (school_year), "
                        + "'exit_date' (exit_date)");

        CutoverMappingProfile declared = CutoverMappingProfile.builder("p", "MI", "2026-2027").schools("100")
                .absent(CutoverEntity.STUDENT, "state_student_id")
                .absent(CutoverEntity.ENROLLMENT, "school_year")
                .absent(CutoverEntity.ENROLLMENT, "exit_date")
                .build();
        ReconciliationReport report = plan(declared, noStateId, noExitOrYear + "A,100,2026-09-01,1,primary\n").report();
        assertThat(report.cutoverAllowed()).isTrue();
    }

    @Test
    void requiredOrUnknownFieldsCannotBeDeclaredAbsent() {
        assertThatThrownBy(() -> CutoverMappingProfile.builder("p", "MI", "2026-2027").schools("1")
                        .absent(CutoverEntity.STUDENT, "sis_id").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("required");
        assertThatThrownBy(() -> CutoverMappingProfile.builder("p", "MI", "2026-2027").schools("1")
                        .absent(CutoverEntity.STUDENT, "ssn").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ssn");
    }

    // ---- I-4: bounded decimals ----------------------------------------------------------------------------

    @Test
    void hugeDecimalsAreRefusedQuicklyAndNeverPrinted() {
        String hugeFte = "1" + "0".repeat(200_000);
        String tinyCredits = "0." + "0".repeat(200_000) + "1";
        ReconciliationReport report = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> plan(PROFILE,
                ONE_STUDENT,
                ENR + "S1,100,2026-2027,2026-09-01,," + hugeFte + ",primary\n"
                        + "S1,100,2026-2027,2026-09-01,," + hugeFte + ",secondary\n").report());
        assertThat(report.errors()).extracting(Finding::code).containsOnly("INVALID_DECIMAL");
        assertThat(report.summary().length()).isLessThan(2_000);

        CutoverPlan transcripts = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> new CutoverMigrationPlanner()
                .plan(PROFILE, new CutoverSources(in(ONE_STUDENT), in(ENR), null,
                        in("sis_id,school_year,course_code,mark,credits_attempted,credits_earned\n"
                                + "S1,2025-2026,M1,A,1," + tinyCredits + "\n"))));
        assertThat(transcripts.report().errors()).extracting(Finding::code).containsOnly("INVALID_DECIMAL");
    }

    @Test
    void decimalsAreBoundedToSixDigitsEachSide() {
        String enrollments = ENR
                + "S1,100,2026-2027,2026-09-01,2026-09-02,999999.999999,secondary\n"
                + "S1,100,2026-2027,2026-09-03,2026-09-04,1234567,secondary\n"
                + "S1,100,2026-2027,2026-09-05,2026-09-06,0.1234567,secondary\n"
                + "S1,100,2026-2027,2026-09-07,,.5,primary\n";
        ReconciliationReport report = plan(PROFILE, ONE_STUDENT, enrollments).report();
        assertThat(report.errors()).filteredOn(f -> f.code().equals("INVALID_DECIMAL"))
                .extracting(Finding::lineNumber).containsExactly(3L, 4L);
    }

    // ---- I-5: one budget per plan -------------------------------------------------------------------------

    @Test
    void planRunSizeCapCoversAllFiles() {
        StringBuilder enrollments = new StringBuilder(ENR);
        for (int i = 0; i < 50; i++) {
            enrollments.append("S1,100,2026-2027,2026-09-01,2026-09-02,0.1,secondary\n");
        }
        CutoverMigrationPlanner small = new CutoverMigrationPlanner(CsvReader.Limits.DEFAULT, 5_000);
        assertThatThrownBy(() -> small.plan(PROFILE, new CutoverSources(in(ONE_STUDENT), in(enrollments.toString()),
                        null, null)))
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("enrollment file")
                .hasMessageContaining("run size cap of 5000");
        assertThat(new CutoverMigrationPlanner(CsvReader.Limits.DEFAULT, 1_000_000).plan(PROFILE,
                new CutoverSources(in(ONE_STUDENT), in(enrollments.toString()), null, null)).report()
                .counts(CutoverEntity.ENROLLMENT).source())
                .isEqualTo(50);
    }

    // ---- M-6: the profile regex is applied per row --------------------------------------------------------

    @Test
    void stateIdPatternIsStillAppliedToEveryRow() {
        CutoverMappingProfile p = CutoverMappingProfile.builder("p", "MI", "2026-2027").schools("100")
                .stateStudentIdPattern("\\d{10}").build();
        String students = STU + "A,1234567890,Zelphinia,Quartermaine,2010-01-01,100\nB,12345,Bob,Ray,2011-01-01,100\n";
        assertThat(plan(p, students, ENR).report().errors())
                .extracting(f -> f.lineNumber() + ":" + f.code()).containsExactly("3:INVALID_STATE_STUDENT_ID");
    }


    // ---- re-review N-1: identifiers are length-capped before any normalisation ----------------------------

    @Test
    void overlongIdsAreRefusedBeforeNormalisation() {
        // U+FDFA expands 18-fold under NFKC; forty such ids used to exhaust a 1 GB heap in idKey.
        String expanding = "ﷺ".repeat(100_000);
        StringBuilder students = new StringBuilder(STU);
        for (int i = 0; i < 40; i++) {
            students.append(expanding).append(",,Zelphinia,Quartermaine,2010-01-01,100\n");
        }
        ReconciliationReport report = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> plan(PROFILE, students.toString(), ENR).report());
        assertThat(report.errors()).extracting(Finding::code).containsOnly("INVALID_ID_LENGTH");
        assertThat(report.errors()).hasSize(40).first().extracting(Finding::message)
                .isEqualTo("sis_id is longer than 64 characters");
        assertThat(report.summary()).doesNotContain("ﷺ");

        String sixtyFour = "A".repeat(64);
        String students2 = STU + sixtyFour + ",,Zelphinia,Quartermaine,2010-01-01,100\n"
                + "B" + sixtyFour + ",,Bob,Ray,2011-01-01,100\n";
        assertThat(plan(PROFILE, students2, ENR).report().errors())
                .extracting(f -> f.lineNumber() + ":" + f.code()).containsExactly("3:INVALID_ID_LENGTH");
    }

    @Test
    void nfcExpansionOfOrdinaryFieldsIsChargedToTheRunBudget() {
        // U+0958 (DEVANAGARI QA) is a composition exclusion: NFC turns each one into two chars.
        String name = "क़".repeat(2_000);
        String students = STU + "S1,,Zelphinia," + name + ",2010-01-01,100\n";
        long fileCost = students.length() + 12L * CsvReader.CELL_OVERHEAD_CHARS + 16;
        CutoverMigrationPlanner tight = new CutoverMigrationPlanner(CsvReader.Limits.DEFAULT, fileCost + 1_000);
        // Control: the same length without NFC expansion fits the same budget.
        String stable = STU + "S1,,Zelphinia," + "\u0915".repeat(2_000) + ",2010-01-01,100\n";
        assertThat(tight.plan(PROFILE, new CutoverSources(in(stable), in(ENR), null, null)).report().findings())
                .isEmpty();
        assertThatThrownBy(() -> tight.plan(PROFILE, new CutoverSources(in(students), in(ENR), null, null)))
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("student file line 2")
                .hasMessageContaining("run size cap");
    }

    // ---- re-review N-2: findings are capped per code and per file ------------------------------------------

    @Test
    void manyErrorsAreCappedPerCodeAndCountedAndThePlanIsStillRefused() {
        // The re-review input: 600k rows each raising about ten errors exhausted a 1 GB heap (the test JVM's).
        int n = 600_000;
        StringBuilder enrollments = new StringBuilder(
                "enrollment_id,sis_id,school_code,school_year,entry_date,exit_date,fte,enrollment_type\n");
        for (int i = 0; i < n; i++) {
            enrollments.append(",,,x,x,x,x,x\n");
        }
        CutoverPlan plan = assertTimeoutPreemptively(Duration.ofSeconds(60), () -> new CutoverMigrationPlanner(
                CsvReader.Limits.DEFAULT, Long.MAX_VALUE / 4).plan(PROFILE,
                new CutoverSources(in(ONE_STUDENT), in(enrollments.toString()), null, null)));
        enrollments.setLength(0);
        ReconciliationReport report = plan.report();
        assertThat(report.cutoverAllowed()).isFalse();
        assertThat(report.counts(CutoverEntity.ENROLLMENT)).isEqualTo(new EntityCounts(n, 0, n, 0));
        // MISSING_VALUE twice per row (sis_id, school_code), then year, entry, exit, fte and type.
        assertThat(report.errorCount()).isEqualTo(7L * n);
        Map<String, Long> kept = report.errors().stream()
                .collect(Collectors.groupingBy(Finding::code, Collectors.counting()));
        assertThat(kept).containsOnlyKeys("MISSING_VALUE", "INVALID_SCHOOL_YEAR", "INVALID_DATE",
                "INVALID_DECIMAL", "INVALID_ENROLLMENT_TYPE");
        assertThat(kept.values()).allSatisfy(c -> assertThat(c).isEqualTo(ReconciliationReport.MAX_FINDINGS_PER_CODE));
        // The kept findings are the lowest line numbers, whatever order they were raised in.
        assertThat(report.errors()).filteredOn(f -> f.code().equals("INVALID_DECIMAL"))
                .extracting(Finding::lineNumber).first().isEqualTo(2L);
        assertThat(report.suppressed()).contains(new Finding.Suppressed(Finding.Severity.ERROR, "INVALID_DECIMAL",
                CutoverEntity.ENROLLMENT, n - ReconciliationReport.MAX_FINDINGS_PER_CODE));
        assertThat(report.summary())
                .contains("Status: BLOCKED (" + (7L * n) + " errors, 0 warnings)")
                .contains("ERROR INVALID_DECIMAL enrollment: and " + (n - 1000) + " more not listed");
        assertThatThrownBy(plan::requireCutoverReady).hasMessageContaining((7L * n) + " preflight error(s)");
    }

    // ---- re-review N-3 and N-5: handoffs, same-day enrollments and closed overlaps --------------------------

    @Test
    void handoffChainThroughASameDayEnrollmentPassesInEitherOrder() {
        String a = "S1,100,2026-2027,2026-09-01,2026-12-01,1.00,primary\n";
        String b = "S1,100,2026-2027,2026-12-01,2026-12-01,1.00,primary\n";
        String c = "S1,100,2026-2027,2026-12-01,,1.00,primary\n";
        for (String order : List.of(a + b + c, c + b + a, b + a + c, c + a + b)) {
            assertThat(plan(PROFILE, ONE_STUDENT, ENR + order).report().findings()).as(order).isEmpty();
        }
    }

    @Test
    void identicalSameDayEnrollmentsAndASameDayInsideARangeStillOverlap() {
        String pair = ENR
                + "S1,100,2026-2027,2026-12-01,2026-12-01,1.00,primary\n"
                + "S1,100,2026-2027,2026-12-01,2026-12-01,1.00,primary\n";
        assertThat(plan(PROFILE, ONE_STUDENT, pair).report().errors()).extracting(f -> f.lineNumber() + ":" + f.code())
                .containsExactlyInAnyOrder("2:FTE_TOTAL_EXCEEDED", "3:FTE_TOTAL_EXCEEDED",
                        "2:MULTIPLE_OPEN_PRIMARY", "3:MULTIPLE_OPEN_PRIMARY");
        String inside = ENR
                + "S1,100,2026-2027,2026-11-01,2026-12-05,1.00,primary\n"
                + "S1,100,2026-2027,2026-12-01,2026-12-01,1.00,primary\n"
                + "S1,100,2026-2027,2026-12-05,,1.00,primary\n";
        // Line 3 sits strictly inside line 2; line 4 is a handoff from line 2 and never meets line 3.
        assertThat(plan(PROFILE, ONE_STUDENT, inside).report().errors()).extracting(f -> f.lineNumber() + ":" + f.code())
                .containsExactlyInAnyOrder("2:FTE_TOTAL_EXCEEDED", "3:FTE_TOTAL_EXCEEDED",
                        "2:MULTIPLE_OPEN_PRIMARY", "3:MULTIPLE_OPEN_PRIMARY");
    }

    @Test
    void overlapsThatClosedBeforeTheCutoverAreStillRefused() {
        CutoverMappingProfile summer = CutoverMappingProfile.builder("p", "MI", "2026-2027").schools("100")
                .cutoverDate(LocalDate.of(2027, 7, 15)).build();
        ReconciliationReport report = plan(summer, ONE_STUDENT, TWO_FULL_YEAR_PRIMARIES).report();
        assertThat(report.cutoverAllowed()).isFalse();
        assertThat(report.errors()).extracting(f -> f.lineNumber() + ":" + f.code())
                .containsExactlyInAnyOrder("2:FTE_TOTAL_EXCEEDED", "3:FTE_TOTAL_EXCEEDED",
                        "2:MULTIPLE_OPEN_PRIMARY", "3:MULTIPLE_OPEN_PRIMARY");
        // The cutover date still decides what is open: neither row is, so nothing counts toward open FTE.
        String closedTransfer = ENR
                + "S1,100,2026-2027,2026-09-01,2026-12-01,1.00,primary\n"
                + "S1,100,2026-2027,2026-12-01,2027-06-30,1.00,primary\n";
        ReconciliationReport ok = plan(summer, ONE_STUDENT, closedTransfer).report();
        assertThat(ok.findings()).isEmpty();
        assertThat(ok.totalOpenFte()).isEqualByComparingTo("0");
    }

    // ---- re-review minors: control characters in every field, non-ASCII spaces in ids -------------------------

    @Test
    void controlCharactersAreRefusedInEveryMappedField() {
        String students = STU
                + "S1,,Zelphinia\u0001,Quartermaine,2010-01-01,100\n"
                + "S2,,\u0000Bob,Ray,2011-01-01,100\n"
                + "S3,,Bob,Ray\u0085,2011-01-02,100\n"
                + "S4,,\"Bob\tJr\",Ray,2011-01-03,100\n"
                + "S5,,\"Bob\nJr\",Ray,2011-01-04,100\n";
        ReconciliationReport report = plan(PROFILE, students, ENR).report();
        assertThat(report.errors()).extracting(f -> f.lineNumber() + ":" + f.code() + ":" + f.message())
                .containsExactly(
                        "2:INVALID_CHARACTER:first_name contains a control character",
                        "3:INVALID_CHARACTER:first_name contains a control character",
                        "4:INVALID_CHARACTER:last_name contains a control character",
                        "6:INVALID_CHARACTER:first_name contains a control character");
        assertNoPii(report);
    }

    @Test
    void nonAsciiSpacesInsideIdsAreRefusedButAsciiSpacesAreKept() {
        String students = STU
                + "S 1,,Zelphinia,Quartermaine,2010-01-01,100\n"
                + "S 2,,Bob,Ray,2011-01-01,100\n"
                + "S 3,,Bob,Ray,2011-01-02,100\n";
        CutoverPlan plan = plan(PROFILE, students, ENR);
        assertThat(plan.report().errors()).extracting(f -> f.lineNumber() + ":" + f.message())
                .containsExactly("2:sis_id contains a non-ASCII space character",
                        "3:sis_id contains a non-ASCII space character");
        assertThat(plan.report().counts(CutoverEntity.STUDENT).accepted()).isEqualTo(1);
    }

    @Test
    void incrementalSha256MatchesSingleShotAcrossSurrogatePairChunkBoundaries() throws Exception {
        // Place a 2-char supplementary code point (U+1F3EB) straddling the 16,384-char chunk boundary.
        String payload = "a".repeat(16_383) + "\uD83C\uDFEB" + "日本語".repeat(6_000);
        String expected = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8)));
        assertThat(CutoverMigrationPlanner.sha256(payload)).isEqualTo(expected);
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private static CutoverPlan plan(CutoverMappingProfile profile, String students, String enrollments) {
        return new CutoverMigrationPlanner().plan(profile, new CutoverSources(in(students), in(enrollments), null, null));
    }

    private static InputStream in(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertNoPii(ReconciliationReport report) {
        for (String text : List.of(report.summary(), report.toString())) {
            for (String p : PII) {
                assertThat(text).as("diagnostic text must not contain fixture PII").doesNotContain(p);
            }
        }
        report.findings().forEach(f -> assertThat(f.message()).doesNotContainPattern("[\\p{Cc}\\p{Cf}]"));
    }
}
