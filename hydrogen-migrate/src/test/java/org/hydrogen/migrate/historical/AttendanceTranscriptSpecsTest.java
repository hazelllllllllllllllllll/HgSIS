package org.hydrogen.migrate.historical;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.hydrogen.migrate.historical.HistoricalValidationReport.Finding;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM validation contract tests for {@link AttendanceTranscriptSpecs} covering all four historical
 * domains ({@code ATTENDANCE_DAILY}, {@code ATTENDANCE_PERIOD}, {@code TRANSCRIPT_HISTORY}, {@code TERM_MARKS}).
 */
class AttendanceTranscriptSpecsTest {

    private final HistoricalCsvValidator validator =
            new HistoricalCsvValidator(AttendanceTranscriptSpecs.allSpecs());

    @Test
    void allSpecsExposesAllFourDomainsWithExpectedHeadersAndSchoolYearHelpers() {
        List<HistoricalRowSpec> specs = AttendanceTranscriptSpecs.allSpecs();
        assertThat(specs).extracting(HistoricalRowSpec::domain).containsExactly(
                HistoricalDomain.ATTENDANCE_DAILY,
                HistoricalDomain.ATTENDANCE_PERIOD,
                HistoricalDomain.TRANSCRIPT_HISTORY,
                HistoricalDomain.TERM_MARKS);
        assertThat(validator.registeredDomains()).containsExactlyInAnyOrder(
                HistoricalDomain.ATTENDANCE_DAILY,
                HistoricalDomain.ATTENDANCE_PERIOD,
                HistoricalDomain.TRANSCRIPT_HISTORY,
                HistoricalDomain.TERM_MARKS);

        assertThat(AttendanceTranscriptSpecs.canonicalSchoolYear("2024-25")).isEqualTo("2024-2025");
        assertThat(AttendanceTranscriptSpecs.canonicalSchoolYear("2024-2025")).isEqualTo("2024-2025");
        assertThat(AttendanceTranscriptSpecs.canonicalSchoolYear("2024-2026")).isEmpty();
        assertThat(AttendanceTranscriptSpecs.shortSchoolYear("2024-2025")).isEqualTo("2024-25");
        assertThat(AttendanceTranscriptSpecs.shortSchoolYear("2024-25")).isEqualTo("2024-25");
    }

    @Test
    void attendanceDailyValidatesCanonicalDigestsWarningsErrorsAndPiiFreeFindings() {
        String csvA = """
                student_sis_id,attendance_date,daily_status,attendance_ratio,minutes_present,minutes_scheduled
                S-1001,2024-10-02,present,1.0000,360,360
                S-1002,2024-10-02,half_day_present,0.5000,180,360
                S-1003,2024-10-02,present,0.0000,0,360
                """;
        String csvB = """
                ATTENDANCE_RATIO,DAILY_STATUS,MINUTES_SCHEDULED,MINUTES_PRESENT,ATTENDANCE_DATE,STUDENT_SIS_ID
                0,PRESENT,360,0,10/2/2024,S-1003
                0.5,HALF_DAY_PRESENT,360,180,10/02/2024,S-1002
                1,present,360,360,2024-10-02,S-1001
                """;

        HistoricalValidationReport repA = validator.validate(
                HistoricalDomain.ATTENDANCE_DAILY, "daily_a.csv", csvA.getBytes(StandardCharsets.UTF_8));
        HistoricalValidationReport repB = validator.validate(
                HistoricalDomain.ATTENDANCE_DAILY, "daily_b.csv", csvB.getBytes(StandardCharsets.UTF_8));

        assertThat(repA.isReady()).isTrue();
        assertThat(repB.isReady()).isTrue();
        assertThat(repA.validRows()).isEqualTo(2);
        assertThat(repA.warningRows()).isEqualTo(1);
        assertThat(repA.warnings()).extracting(Finding::code).containsExactly("ZERO_RATIO_PRESENT");
        assertThat(repA.canonicalDigestSha256()).isEqualTo(repB.canonicalDigestSha256());

        String invalidCsv = """
                student_sis_id,attendance_date,daily_status,attendance_ratio,minutes_present,minutes_scheduled
                S-BAD-1,2023-02-29,present,1.0000,360,360
                S-BAD-2,2024-10-02,unknown_status,1.2500,360,360
                S-BAD-3,2024-10-02,present,0.12345,360,360
                S-BAD-4,2024-10-02,present,-0.01,-5,360
                """;
        HistoricalValidationReport bad = validator.validate(
                HistoricalDomain.ATTENDANCE_DAILY, "daily_bad.csv", invalidCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(bad.isReady()).isFalse();
        assertThat(bad.errorRows()).isEqualTo(4);
        assertThat(bad.errors()).extracting(Finding::code).contains(
                "INVALID_DATE",
                "INVALID_DAILY_STATUS",
                "OUT_OF_RANGE",
                "INVALID_SCALE");
        assertThat(bad.toSummaryText())
                .doesNotContain("S-BAD-1")
                .doesNotContain("S-BAD-2")
                .doesNotContain("unknown_status")
                .doesNotContain("0.12345");
        assertThat(bad.toSummaryJson())
                .doesNotContain("S-BAD-1")
                .doesNotContain("unknown_status");
    }

    @Test
    void attendancePeriodValidatesMinutesNaturalKeyCrossYearFormatAndBannedClinicalColumns() {
        String validCsv = """
                student_sis_id,school_year,course_code,section_number,attendance_date,attendance_code,minutes_present,minutes_possible,comment
                S-2001,2024-25,ALG101,01,2024-10-03,p,50,50,On time
                S-2002,2024-2025,ALG101,01,10/3/2024,T,42,50,Late arrival
                """;
        HistoricalValidationReport ok = validator.validate(
                HistoricalDomain.ATTENDANCE_PERIOD, "period_ok.csv", validCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(ok.isReady()).isTrue();
        assertThat(ok.validRows()).isEqualTo(2);
        assertThat(ok.rows().get(0).canonicalPayload().get("school_year")).isEqualTo("2024-2025");
        assertThat(ok.rows().get(0).canonicalPayload().get("attendance_code")).isEqualTo("P");

        // Duplicate across YYYY-YY vs YYYY-YYYY + minutes_present > minutes_possible + invalid school year.
        String badCsv = """
                student_sis_id,school_year,course_code,section_number,attendance_date,attendance_code,minutes_present,minutes_possible
                S-2001,2024-25,ALG101,01,2024-10-03,P,50,50
                S-2001,2024-2025,ALG101,01,10/03/2024,A,0,50
                S-2002,2024-2025,ALG101,01,2024-10-03,P,60,50
                S-2003,2024-2026,ALG101,01,2024-10-03,P,50,50
                """;
        HistoricalValidationReport bad = validator.validate(
                HistoricalDomain.ATTENDANCE_PERIOD, "period_bad.csv", badCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(bad.isReady()).isFalse();
        assertThat(bad.errors()).extracting(Finding::code).contains(
                "DUPLICATE_NATURAL_KEY",
                "MINUTES_EXCEED_POSSIBLE",
                "INVALID_SCHOOL_YEAR");
        assertThat(bad.toSummaryText()).doesNotContain("S-2001").doesNotContain("S-2002").doesNotContain("S-2003");

        String clinicalCsv = """
                student_sis_id,school_year,course_code,section_number,attendance_date,attendance_code,health_clinical_notes
                S-2001,2024-2025,ALG101,01,2024-10-03,P,Sensitive text
                """;
        HistoricalValidationReport banned = validator.validate(
                HistoricalDomain.ATTENDANCE_PERIOD, "period_banned.csv", clinicalCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(banned.isReady()).isFalse();
        assertThat(banned.errors()).extracting(Finding::code).contains("BANNED_CLINICAL_COLUMN");
        assertThat(banned.toSummaryText()).doesNotContain("Sensitive text");
    }

    @Test
    void transcriptHistoryValidatesCreditsGpaTransferFlagsMmcAndPercentageBounds() {
        String validCsv = """
                student_sis_id,school_year,course_code,course_title,term_label,letter_grade,credits_attempted,credits_earned,gpa_points,weighted_gpa_points,percentage,course_level,is_transfer,transfer_school_name,mmc_sub_requirement
                S-3001,2023-24,ALG101,Algebra I,S1,A,0.50,0.50,4.000,4.500,96.500,honors,false,,algebra_1
                S-3002,2024-2025,BIO201,AP Biology,S2,A-,0.50,0.50,3.700,4.700,92.000,ap,true,Northside High,biology
                S-3003,2024-2025,ENG101,English 9,S1,B,0.50,0.50,3.000,2.500,85.000,regular,true,,
                """;
        HistoricalValidationReport ok = validator.validate(
                HistoricalDomain.TRANSCRIPT_HISTORY, "transcripts_ok.csv", validCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(ok.isReady()).isTrue();
        assertThat(ok.validRows()).isEqualTo(2);
        assertThat(ok.warningRows()).isEqualTo(1);
        assertThat(ok.warnings()).extracting(Finding::code)
                .containsExactlyInAnyOrder("WEIGHTED_BELOW_UNWEIGHTED", "MISSING_TRANSFER_SCHOOL");

        String badCsv = """
                student_sis_id,school_year,course_code,course_title,term_label,letter_grade,credits_attempted,credits_earned,gpa_points,percentage,course_level,mmc_sub_requirement
                S-BAD-T1,2024-2025,ALG101,Algebra I,S1,A,0.50,1.00,4.000,95.0,regular,algebra_1
                S-BAD-T2,2024-2025,ALG101,Algebra I,S1,A,0.50,0.50,-0.500,105.000,invalid_lvl,bad_mmc
                S-BAD-T3,2024-2025,ALG101,Algebra I,S1,A,0.555,0.50,4.1234,90.1234,regular,
                """;
        HistoricalValidationReport bad = validator.validate(
                HistoricalDomain.TRANSCRIPT_HISTORY, "transcripts_bad.csv", badCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(bad.isReady()).isFalse();
        assertThat(bad.errorRows()).isEqualTo(3);
        assertThat(bad.errors()).extracting(Finding::code).contains(
                "CREDITS_EARNED_EXCEEDS_ATTEMPTED",
                "OUT_OF_RANGE",
                "INVALID_COURSE_LEVEL",
                "INVALID_MMC_SUB_REQUIREMENT",
                "INVALID_SCALE");
        assertThat(bad.toSummaryText())
                .doesNotContain("S-BAD-T1")
                .doesNotContain("S-BAD-T2")
                .doesNotContain("invalid_lvl")
                .doesNotContain("bad_mmc");
    }

    @Test
    void termMarksValidatesRequiredMarkPresenceCreditsPercentageGpaAndNaturalKey() {
        String validCsv = """
                student_sis_id,school_year,course_code,section_number,grading_period_code,letter_grade,percentage,gpa_points,credits_attempted,credits_earned,comment
                S-4001,2024-25,ALG101,01,S1,A-,91.5,3.7,0.50,0.50,Strong work
                S-4002,2024-2025,ALG101,01,S1,,84.250,3.000,0.50,0.50,
                """;
        HistoricalValidationReport ok = validator.validate(
                HistoricalDomain.TERM_MARKS, "term_marks_ok.csv", validCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(ok.isReady()).isTrue();
        assertThat(ok.validRows()).isEqualTo(2);
        assertThat(ok.rows().get(0).canonicalPayload().get("percentage")).isEqualTo("91.500");
        assertThat(ok.rows().get(0).canonicalPayload().get("gpa_points")).isEqualTo("3.700");

        String badCsv = """
                student_sis_id,school_year,course_code,section_number,grading_period_code,letter_grade,percentage,gpa_points,credits_attempted,credits_earned
                S-4001,2024-2025,ALG101,01,S1,,,3.500,0.50,0.50
                S-4002,2024-2025,ALG101,01,S1,A,101.000,11.000,0.50,0.75
                S-4003,2024-2025,ALG101,01,S1,B,85.000,3.000,0.50,0.50
                S-4003,2024-25,ALG101,01,S1,B+,88.000,3.300,0.50,0.50
                """;
        HistoricalValidationReport bad = validator.validate(
                HistoricalDomain.TERM_MARKS, "term_marks_bad.csv", badCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(bad.isReady()).isFalse();
        assertThat(bad.errorRows()).isEqualTo(3);
        assertThat(bad.errors()).extracting(Finding::code).contains(
                "MISSING_MARK_VALUE",
                "OUT_OF_RANGE",
                "CREDITS_EARNED_EXCEEDS_ATTEMPTED",
                "DUPLICATE_NATURAL_KEY");
        assertThat(bad.toSummaryText())
                .doesNotContain("S-4001")
                .doesNotContain("S-4002")
                .doesNotContain("S-4003");
    }
}
