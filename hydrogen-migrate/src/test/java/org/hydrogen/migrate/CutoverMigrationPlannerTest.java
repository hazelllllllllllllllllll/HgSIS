package org.hydrogen.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class CutoverMigrationPlannerTest {

    /** A legacy export whose column names differ from the canonical ones; the profile maps them. */
    private static final CutoverMappingProfile PROFILE = CutoverMappingProfile.builder("legacy-export-v3", "MI", "2026-2027")
            .map(CutoverEntity.STUDENT, "sis_id", "Student Number")
            .map(CutoverEntity.STUDENT, "state_student_id", "UIC")
            .map(CutoverEntity.STUDENT, "first_name", "First")
            .map(CutoverEntity.STUDENT, "last_name", "Last")
            .map(CutoverEntity.STUDENT, "birth_date", "DOB")
            .map(CutoverEntity.STUDENT, "school_code", "Building")
            .map(CutoverEntity.STUDENT, "grade_level", "Grade")
            .map(CutoverEntity.ENROLLMENT, "sis_id", "Student Number")
            .map(CutoverEntity.ENROLLMENT, "school_code", "Building")
            .map(CutoverEntity.ENROLLMENT, "school_year", "Year")
            .map(CutoverEntity.ENROLLMENT, "entry_date", "Entry")
            .map(CutoverEntity.ENROLLMENT, "exit_date", "Exit")
            .map(CutoverEntity.ENROLLMENT, "fte", "FTE")
            .map(CutoverEntity.ENROLLMENT, "enrollment_type", "Type")
            .map(CutoverEntity.GUARDIAN, "guardian_id", "Contact ID")
            .map(CutoverEntity.GUARDIAN, "sis_id", "Student Number")
            .map(CutoverEntity.TRANSCRIPT, "sis_id", "Student Number")
            .map(CutoverEntity.TRANSCRIPT, "school_year", "Year")
            .map(CutoverEntity.TRANSCRIPT, "course_code", "Course")
            .map(CutoverEntity.TRANSCRIPT, "credits_attempted", "Att")
            .map(CutoverEntity.TRANSCRIPT, "credits_earned", "Earn")
            .schools("01001", "01002")
            .datePatterns("M/d/yyyy", "yyyy-MM-dd")
            .stateStudentIdPattern("\\d{10}")
            .build();

    private static final String STUDENT_HEADER = "Student Number,UIC,First,Last,DOB,Building,Grade";
    private static final List<String> STUDENTS = List.of(
            "S100,1000000001,Jane,Doe,3/4/2011,01001,09",
            "S101,1000000002,José,\"Núñez, Jr.\",7/15/2010,01002,10",
            "S102,1000000003,Amir,Haddad,2012-01-02,01001,08");

    private static final String ENROLLMENT_HEADER = "Student Number,Building,Year,Entry,Exit,FTE,Type";
    private static final List<String> ENROLLMENTS = List.of(
            "S100,01001,2026-2027,8/25/2026,,1.00,primary",
            "S101,01002,2026-2027,8/25/2026,,0.75,P",
            "S101,01001,2026-2027,8/25/2026,,0.25,secondary",
            "S102,01001,2025-2026,8/26/2025,6/10/2026,1.00,primary",
            "S102,01001,,8/25/2026,,1,primary");

    private static final String GUARDIAN_HEADER = "Contact ID,Student Number,First_Name,Last_Name,Relationship";
    private static final List<String> GUARDIANS = List.of(
            "G1,S100,Pat,Doe,Mother",
            "G2,S101,María,Núñez,Guardian");

    private static final String TRANSCRIPT_HEADER = "Student Number,Year,Course,Course_Title,Mark,Status,Att,Earn";
    private static final List<String> TRANSCRIPTS = List.of(
            "S101,2025-2026,MATH9,\"Algebra I, Honors\",A,,1.0,1.0",
            "S101,2025-2026,ENG9,English 9,b+,,1,1",
            "S100,2025-2026,SCI8,Science 8,,transfer,0.5,0",
            "S102,2025-2026,ART8,Art,85,,0.5,0.50");

    /** Every name, birth date and identifier in the fixtures; none may appear in a diagnostic. */
    private static final List<String> PII = List.of(
            "S100", "S101", "S102", "S199", "1000000001", "1000000002", "1000000003", "1000000009",
            "Jane", "Doe", "José", "Núñez", "Amir", "Haddad", "Jose", "Nunez", "Pat", "María",
            "3/4/2011", "2011-03-04", "7/15/2010", "2010-07-15", "2012-01-02", "1/2/2012", "Janet", "Jonathan");

    private final CutoverMigrationPlanner planner = new CutoverMigrationPlanner();

    @Test
    void validMultiSchoolBundleIsReadyWithExactCountsTotalsAndDigest() throws Exception {
        CutoverPlan plan = plan(STUDENTS, ENROLLMENTS, GUARDIANS, TRANSCRIPTS);
        ReconciliationReport report = plan.report();

        assertThat(report.findings()).isEmpty();
        assertThat(report.cutoverAllowed()).isTrue();
        assertThat(report.counts(CutoverEntity.STUDENT)).isEqualTo(new EntityCounts(3, 3, 0, 0));
        assertThat(report.counts(CutoverEntity.ENROLLMENT)).isEqualTo(new EntityCounts(5, 5, 0, 0));
        assertThat(report.counts(CutoverEntity.GUARDIAN)).isEqualTo(new EntityCounts(2, 2, 0, 0));
        assertThat(report.counts(CutoverEntity.TRANSCRIPT)).isEqualTo(new EntityCounts(4, 4, 0, 0));
        // Open FTE: 1.00 + 0.75 + 0.25 + 1 (the 2025-2026 row is closed).
        assertThat(report.totalOpenFte()).isEqualTo(new BigDecimal("3.00"));
        assertThat(report.totalEarnedCredits()).isEqualTo(new BigDecimal("2.50"));

        String expectedDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(plan.canonicalText().getBytes(StandardCharsets.UTF_8)));
        assertThat(report.contentDigest()).isEqualTo(expectedDigest).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(plan.canonicalText()).startsWith("hydrogen-cutover-canonical/1\tstate=MI\tschoolYear=2026-2027\n");

        List<CanonicalRecord> records = plan.acceptedRecords();
        assertThat(records).hasSize(14);
        CanonicalRecord jose = records.stream()
                .filter(r -> r.entity() == CutoverEntity.STUDENT && r.get("sis_id").equals("S101"))
                .findFirst()
                .orElseThrow();
        assertThat(jose.get("birth_date")).isEqualTo("2010-07-15");
        assertThat(jose.get("last_name")).isEqualTo("Núñez, Jr.");
        assertThat(records).filteredOn(r -> r.entity() == CutoverEntity.ENROLLMENT)
                .extracting(r -> r.get("enrollment_type"))
                .containsOnly("primary", "secondary");
        assertThat(records).filteredOn(r -> r.entity() == CutoverEntity.ENROLLMENT && r.get("sis_id").equals("S102"))
                .extracting(r -> r.get("school_year"))
                .containsExactlyInAnyOrder("2025-2026", "2026-2027");
        assertThat(records).filteredOn(r -> r.entity() == CutoverEntity.TRANSCRIPT)
                .extracting(r -> r.get("mark"))
                .contains("B+", "85");

        assertThat(report.summary())
                .contains("Status: READY")
                .contains("student    source=3 accepted=3 rejected=0 warned=0")
                .contains("Total open FTE: 3.00")
                .contains("Total earned credits: 2.50")
                .contains(report.contentDigest());
        assertNoPii(report);
    }

    @Test
    void digestIgnoresRowOrderLineEndingsBomAndDecimalScaleButSeesOneFieldChange() {
        String digest = plan(STUDENTS, ENROLLMENTS, GUARDIANS, TRANSCRIPTS).report().contentDigest();
        assertThat(plan(STUDENTS, ENROLLMENTS, GUARDIANS, TRANSCRIPTS).report().contentDigest()).isEqualTo(digest);

        Random random = new Random(42);
        CutoverPlan shuffled = planner.plan(PROFILE, new CutoverSources(
                csv("﻿" + STUDENT_HEADER, shuffle(STUDENTS, random), "\r\n"),
                csv(ENROLLMENT_HEADER, shuffle(ENROLLMENTS, random), "\r\n"),
                csv("﻿" + GUARDIAN_HEADER, shuffle(GUARDIANS, random), "\n"),
                csv(TRANSCRIPT_HEADER, shuffle(TRANSCRIPTS, random), "\r\n")));
        assertThat(shuffled.report().contentDigest()).isEqualTo(digest);

        List<String> rescaled = new ArrayList<>(ENROLLMENTS);
        rescaled.set(0, "S100,01001,2026-2027,2026-08-25,,1.0000,primary");
        List<String> rescaledTranscripts = new ArrayList<>(TRANSCRIPTS);
        rescaledTranscripts.set(0, "S101,2025-2026,MATH9,\"Algebra I, Honors\",A,,1.000,1.000");
        ReconciliationReport base = plan(STUDENTS, ENROLLMENTS, GUARDIANS, TRANSCRIPTS).report();
        ReconciliationReport rescaledReport = plan(STUDENTS, rescaled, GUARDIANS, rescaledTranscripts).report();
        assertThat(rescaledReport.contentDigest()).isEqualTo(digest);
        assertThat(rescaledReport.totalOpenFte()).isEqualTo(base.totalOpenFte()).isEqualTo(new BigDecimal("3.00"));
        assertThat(rescaledReport.totalEarnedCredits()).isEqualTo(base.totalEarnedCredits());
        assertThat(rescaledReport.summary()).isEqualTo(base.summary()).doesNotContain("\r");
        assertThat(shuffled.report().counts()).isEqualTo(base.counts());
        assertThat(shuffled.report().totalOpenFte()).isEqualTo(base.totalOpenFte());

        List<String> changed = new ArrayList<>(STUDENTS);
        changed.set(2, "S102,1000000003,Amir,Haddad,2012-01-02,01001,09");
        assertThat(plan(changed, ENROLLMENTS, GUARDIANS, TRANSCRIPTS).report().contentDigest()).isNotEqualTo(digest);
    }

    @Test
    void duplicateStateStudentIdRejectsEveryRowSharingItAndBlocksCutover() {
        List<String> students = new ArrayList<>(STUDENTS);
        students.add("S199,1000000002,Jonathan,Smythe,5/5/2009,01002,11");
        CutoverPlan plan = plan(students, ENROLLMENTS, GUARDIANS, TRANSCRIPTS);
        ReconciliationReport report = plan.report();

        assertThat(report.cutoverAllowed()).isFalse();
        assertThat(report.errors()).extracting(Finding::code).containsOnly("DUPLICATE_STATE_STUDENT_ID");
        assertThat(report.errors()).extracting(Finding::lineNumber).containsExactly(3L, 5L);
        assertThat(report.errors().getFirst().message()).isEqualTo("state_student_id is also used on line 5");
        assertThat(report.counts(CutoverEntity.STUDENT)).isEqualTo(new EntityCounts(4, 2, 2, 0));
        assertThat(report.summary()).contains("Status: BLOCKED");
        assertThatThrownBy(plan::acceptedRecords).isInstanceOf(CutoverRefusedException.class).hasMessageContaining("2 preflight error");
        assertThatThrownBy(plan::requireCutoverReady).isInstanceOf(CutoverRefusedException.class);
        assertNoPii(report);
    }

    @Test
    void duplicateSisIdIsRefused() {
        List<String> students = new ArrayList<>(STUDENTS);
        students.add("S100,1000000009,Janet,Doe-Smith,3/4/2011,01001,09");
        ReconciliationReport report = plan(students, ENROLLMENTS, GUARDIANS, TRANSCRIPTS).report();
        assertThat(report.errors()).extracting(Finding::code).containsOnly("DUPLICATE_SIS_ID");
        assertThat(report.errors()).extracting(Finding::lineNumber).containsExactly(2L, 5L);
        assertNoPii(report);
    }

    @Test
    void fuzzyDuplicateIsAWarningThatDoesNotBlock() {
        List<String> students = new ArrayList<>(STUDENTS);
        // Same birth date, same last name ignoring accents and case, same first initial, new sis_id and state id.
        students.add("S199,1000000009,Jose,NUNEZ JR,2010-07-15,01002,10");
        ReconciliationReport report = plan(students, ENROLLMENTS, GUARDIANS, TRANSCRIPTS).report();

        assertThat(report.cutoverAllowed()).isTrue();
        assertThat(report.warnings()).extracting(Finding::code).containsOnly("FUZZY_DUPLICATE_STUDENT");
        assertThat(report.warnings()).extracting(Finding::lineNumber).containsExactly(3L, 5L);
        assertThat(report.counts(CutoverEntity.STUDENT)).isEqualTo(new EntityCounts(4, 4, 0, 2));
        assertNoPii(report);
    }

    @Test
    void openFteAboveOneAndNonpublicSharedAboveThreeQuartersAreRefused() {
        List<String> students = new ArrayList<>(STUDENTS);
        students.add("S199,1000000009,Kim,Park,2011-11-11,01002,09");
        List<String> enrollments = new ArrayList<>(ENROLLMENTS);
        enrollments.set(2, "S101,01001,2026-2027,8/25/2026,,0.50,secondary"); // 0.75 + 0.50 = 1.25
        enrollments.add("S199,01002,2026-2027,8/25/2026,,0.50,nonpublic");
        enrollments.add("S199,01001,2026-2027,8/25/2026,,0.30,shared"); // 0.80 nonpublic shared
        ReconciliationReport report = plan(students, enrollments, GUARDIANS, TRANSCRIPTS).report();

        assertThat(report.cutoverAllowed()).isFalse();
        assertThat(report.errors()).filteredOn(f -> f.code().equals("FTE_TOTAL_EXCEEDED"))
                .extracting(Finding::lineNumber)
                .containsExactly(3L, 4L);
        assertThat(report.errors()).filteredOn(f -> f.code().equals("FTE_TOTAL_EXCEEDED")).first()
                .extracting(Finding::message)
                .isEqualTo("concurrent FTE for this student in 2026-2027 totals 1.25, above the 1.00 limit (lines 3, 4)");
        assertThat(report.errors()).filteredOn(f -> f.code().equals("NONPUBLIC_FTE_EXCEEDED"))
                .extracting(Finding::lineNumber)
                .containsExactly(7L, 8L);
        assertThat(report.counts(CutoverEntity.ENROLLMENT)).isEqualTo(new EntityCounts(7, 3, 4, 0));
        // Rejected rows are left out of the FTE total: 1.00 (S100) + 1 (S102 open).
        assertThat(report.totalOpenFte()).isEqualByComparingTo("2");
        assertNoPii(report);
    }

    @Test
    void unreadableSchoolYearIsRejectedWithoutReachingFteMessages() {
        List<String> enrollments = new ArrayList<>(ENROLLMENTS);
        enrollments.set(1, "S101,01002,Zelphinia Q,8/25/2026,,0.75,primary");
        enrollments.set(2, "S101,01001,Zelphinia Q,8/25/2026,,0.75,primary");
        ReconciliationReport report = plan(STUDENTS, enrollments, GUARDIANS, TRANSCRIPTS).report();
        assertThat(report.cutoverAllowed()).isFalse();
        assertThat(report.errors()).extracting(Finding::code).containsOnly("INVALID_SCHOOL_YEAR");
        assertThat(report.summary()).doesNotContain("Zelphinia");
        assertThat(report.counts(CutoverEntity.ENROLLMENT)).isEqualTo(new EntityCounts(5, 3, 2, 0));
    }

    @Test
    void exactlyAtTheLimitsIsAccepted() {
        List<String> students = new ArrayList<>(STUDENTS);
        students.add("S199,1000000009,Kim,Park,2011-11-11,01002,09");
        List<String> enrollments = new ArrayList<>(ENROLLMENTS);
        enrollments.add("S199,01002,2026-2027,8/25/2026,,0.25,primary");
        enrollments.add("S199,01001,2026-2027,8/25/2026,,0.750,nonpublic");
        assertThat(plan(students, enrollments, GUARDIANS, TRANSCRIPTS).report().cutoverAllowed()).isTrue();
    }

    @Test
    void twoOpenPrimaryEnrollmentsInOneYearAreRefusedButAClosedOneIsNot() {
        List<String> enrollments = new ArrayList<>(ENROLLMENTS);
        enrollments.set(2, "S101,01001,2026-2027,8/25/2026,,0.25,primary");
        ReconciliationReport report = plan(STUDENTS, enrollments, GUARDIANS, TRANSCRIPTS).report();
        assertThat(report.errors()).extracting(Finding::code).containsOnly("MULTIPLE_OPEN_PRIMARY");
        assertThat(report.errors()).extracting(Finding::lineNumber).containsExactly(3L, 4L);
        assertThat(report.errors().getFirst().message())
                .isEqualTo("2 concurrent primary enrollments for this student in 2026-2027, at most 1 allowed (lines 3, 4)");
    }

    @Test
    void orphanForeignKeysAreRefused() {
        List<String> enrollments = new ArrayList<>(ENROLLMENTS);
        enrollments.add("S404,01001,2026-2027,8/25/2026,,1.00,primary");
        enrollments.add("S100,09999,2025-2026,8/25/2025,6/1/2026,1.00,primary");
        List<String> guardians = new ArrayList<>(GUARDIANS);
        guardians.add("G9,S404,Lee,Ray,Father");
        List<String> transcripts = new ArrayList<>(TRANSCRIPTS);
        transcripts.add("S404,2024-2025,HIST7,History,C,,1,1");
        ReconciliationReport report = plan(STUDENTS, enrollments, guardians, transcripts).report();

        assertThat(report.cutoverAllowed()).isFalse();
        assertThat(report.errors()).extracting(f -> f.entity() + ":" + f.lineNumber() + ":" + f.code())
                .containsExactly(
                        "ENROLLMENT:7:ORPHAN_STUDENT",
                        "ENROLLMENT:8:ORPHAN_SCHOOL",
                        "GUARDIAN:4:ORPHAN_STUDENT",
                        "TRANSCRIPT:6:ORPHAN_STUDENT");
        assertThat(report.errors()).allSatisfy(f -> assertThat(f.message()).doesNotContain("S404").doesNotContain("09999"));
        assertNoPii(report);
    }

    @Test
    void transcriptCreditAndMarkSanity() {
        List<String> transcripts = new ArrayList<>(TRANSCRIPTS);
        transcripts.add("S100,2025-2026,PE8,Gym,A,,-1,0");
        transcripts.add("S100,2025-2026,MUS8,Band,A,,0.5,1.0");
        transcripts.add("S100,2025-2026,LAT8,Latin,Q,,1,1");
        transcripts.add("S100,2025-2026,FR8,French,,,1,0");
        transcripts.add("S100,2025-2026,SP8,Spanish,Q,in_progress,1,0");
        transcripts.add("S100,2025-2026,CH8,Chess,101,,1,1");
        ReconciliationReport report = plan(STUDENTS, ENROLLMENTS, GUARDIANS, transcripts).report();

        assertThat(report.errors()).extracting(f -> f.lineNumber() + ":" + f.code())
                .containsExactly(
                        "6:INVALID_CREDITS",
                        "7:CREDITS_EARNED_EXCEED_ATTEMPTED",
                        "8:INVALID_MARK",
                        "9:INVALID_MARK",
                        "11:INVALID_MARK");
        assertThat(report.counts(CutoverEntity.TRANSCRIPT)).isEqualTo(new EntityCounts(10, 5, 5, 0));
    }

    @Test
    void badValuesAreReportedWithoutEchoingThem() {
        List<String> students = new ArrayList<>(STUDENTS);
        students.set(0, "S100,12345,Jane,Doe,31/31/2011,01001,09");
        List<String> enrollments = new ArrayList<>(ENROLLMENTS);
        enrollments.set(0, "S100,01001,2026-2027,8/25/2026,,one point oh,full-time");
        enrollments.add("S101,01002,2026-2027,9/1/2026,8/1/2026,0,secondary");
        ReconciliationReport report = plan(students, enrollments, GUARDIANS, TRANSCRIPTS).report();

        assertThat(report.errors()).extracting(f -> f.entity() + ":" + f.lineNumber() + ":" + f.code())
                .containsExactly(
                        "STUDENT:2:INVALID_DATE",
                        "STUDENT:2:INVALID_STATE_STUDENT_ID",
                        "ENROLLMENT:2:INVALID_DECIMAL",
                        "ENROLLMENT:2:INVALID_ENROLLMENT_TYPE",
                        "ENROLLMENT:7:INVALID_DATE_RANGE");
        assertThat(report.summary()).doesNotContain("31/31/2011").doesNotContain("12345").doesNotContain("one point oh")
                .doesNotContain("full-time");
        assertNoPii(report);
    }

    @Test
    void missingMappedColumnAndMalformedCsvFailClosedBeforeAnyReport() {
        assertThatThrownBy(() -> planner.plan(PROFILE, new CutoverSources(
                        csv("Student Number,First,Last,Building", List.of("S100,Jane,Doe,01001"), "\n"),
                        csv(ENROLLMENT_HEADER, ENROLLMENTS, "\n"), null, null)))
                .isInstanceOf(CutoverRefusedException.class)
                .hasMessage("student file is missing mapped column(s) 'uic' (state_student_id), 'dob' (birth_date), "
                        + "'grade' (grade_level)");

        // A mapped optional column that is absent must not silently disable the duplicate state id check.
        assertThatThrownBy(() -> planner.plan(PROFILE, new CutoverSources(
                        csv("Student Number,First,Last,DOB,Building,Grade",
                                List.of("S100,Jane,Doe,3/4/2011,01001,09"), "\n"),
                        csv(ENROLLMENT_HEADER, ENROLLMENTS, "\n"), null, null)))
                .isInstanceOf(CutoverRefusedException.class)
                .hasMessage("student file is missing mapped column(s) 'uic' (state_student_id)");
        // Likewise a missing exit date column would make every enrollment look open.
        assertThatThrownBy(() -> planner.plan(PROFILE, new CutoverSources(
                        csv(STUDENT_HEADER, STUDENTS, "\n"),
                        csv("Student Number,Building,Year,Entry,FTE,Type",
                                List.of("S100,01001,2026-2027,8/25/2026,1.00,primary"), "\n"), null, null)))
                .isInstanceOf(CutoverRefusedException.class)
                .hasMessage("enrollment file is missing mapped column(s) 'exit' (exit_date)");

        List<String> broken = new ArrayList<>(STUDENTS);
        broken.set(1, "S101,1000000002,José,\"Núñez,7/15/2010,01002,10");
        assertThatThrownBy(() -> plan(broken, ENROLLMENTS, GUARDIANS, TRANSCRIPTS))
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("student file line 3")
                .satisfies(e -> PII.forEach(p -> assertThat(e.getMessage()).doesNotContain(p)));
    }

    @Test
    void guardiansAndTranscriptsAreOptional() {
        ReconciliationReport report = planner.plan(PROFILE, new CutoverSources(
                csv(STUDENT_HEADER, STUDENTS, "\n"), csv(ENROLLMENT_HEADER, ENROLLMENTS, "\n"), null, null)).report();
        assertThat(report.cutoverAllowed()).isTrue();
        assertThat(report.counts(CutoverEntity.GUARDIAN)).isEqualTo(new EntityCounts(0, 0, 0, 0));
        assertThat(report.totalEarnedCredits()).isEqualByComparingTo("0");
    }

    @Test
    void profileRejectsUnknownCanonicalFieldsAndBadYears() {
        assertThatThrownBy(() -> CutoverMappingProfile.builder("p", "MI", "2026-2027")
                        .map(CutoverEntity.STUDENT, "ssn", "SSN").schools("1").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ssn");
        assertThatThrownBy(() -> CutoverMappingProfile.builder("p", "MI", "2026-2028").schools("1").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CutoverMappingProfile.builder("p", "Michigan", "2026-2027").schools("1").build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CutoverMappingProfile.builder("p", "MI", "2026-2027").build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    private CutoverPlan plan(List<String> students, List<String> enrollments, List<String> guardians,
            List<String> transcripts) {
        return planner.plan(PROFILE, new CutoverSources(
                csv(STUDENT_HEADER, students, "\n"),
                csv(ENROLLMENT_HEADER, enrollments, "\n"),
                csv(GUARDIAN_HEADER, guardians, "\n"),
                csv(TRANSCRIPT_HEADER, transcripts, "\n")));
    }

    private static InputStream csv(String header, List<String> rows, String eol) {
        StringBuilder sb = new StringBuilder(header).append(eol);
        rows.forEach(r -> sb.append(r).append(eol));
        return new ByteArrayInputStream(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> shuffle(List<String> rows, Random random) {
        List<String> copy = new ArrayList<>(rows);
        Collections.shuffle(copy, random);
        return copy;
    }

    private static void assertNoPii(ReconciliationReport report) {
        List<String> texts = new ArrayList<>();
        texts.add(report.summary());
        texts.add(report.toString());
        report.findings().forEach(f -> texts.add(f.message()));
        for (String text : texts) {
            for (String p : PII) {
                assertThat(text).as("diagnostic text must not contain fixture PII").doesNotContain(p);
            }
        }
    }
}
