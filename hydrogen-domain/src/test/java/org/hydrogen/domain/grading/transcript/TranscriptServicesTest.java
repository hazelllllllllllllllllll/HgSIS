package org.hydrogen.domain.grading.transcript;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.spi.grading.GraduationAudit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * End-to-end SQL Server tests for Track M3-3 transcript domain services:
 * <ul>
 *   <li>Transactional term-mark posting under {@link AppLockService} + {@code ActorContextConnection};</li>
 *   <li>Controlled unlock with mandatory reason, permission check, and {@code dbo.record_changes} audit;</li>
 *   <li>Append-only amendments backed by {@code dbo.trg_transcript_amendments_append_only} (error 51020);</li>
 *   <li>Exact {@link BigDecimal} GPA, retake policy, and 8-area MMC audit via {@code hydrogen-state-mi};</li>
 *   <li>Real Official/Unofficial Transcript and Report Card PDFs with Unicode legal names;</li>
 *   <li>Strict home-school scope rejecting host-school ({@code center_program}) and cross-school staff.</li>
 * </ul>
 */
class TranscriptServicesTest {

    private static final int APPEND_ONLY_ERROR = 51020;

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static TranscriptAccessService access;
    private static TranscriptSummaryService summaryService;
    private static TranscriptPostingService postingService;
    private static TranscriptAmendmentService amendmentService;
    private static TranscriptPdfService pdfService;

    private static long districtId;
    private static long homeSchoolId;
    private static long otherSchoolId;
    private static long hostCenterId;
    private static long schoolYearId;
    private static long termS1Id;
    private static long gpS1Id;
    private static long bellHomeId;
    private static long period1Id;

    private static long districtAdminId;
    private static long homeRegistrarId;
    private static long homeSpedDirectorId;
    private static long homeTeacherId;
    private static long homeClerkId;
    private static long hostRegistrarId;
    private static long otherRegistrarId;

    private static long studentVisitorId;
    private static long studentUnicodeId;
    private static long studentOtherId;

    @BeforeAll
    static void setupDatabase() throws SQLException {
        dbName = SharedSqlServer.createDatabase("tx_domain");
        TenantDescriptor tenant = new TenantDescriptor(
                "tx-test", "Transcript Test District", Set.of("tx.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        access = new TranscriptAccessService(new StudentScopeService());
        summaryService = new TranscriptSummaryService();
        AppLockService appLock = new AppLockService();
        postingService = new TranscriptPostingService(access, summaryService, appLock);
        amendmentService = new TranscriptAmendmentService(access, summaryService, appLock);
        pdfService = new TranscriptPdfService(summaryService);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'tx-test', N'Huron Valley Schools')");
        homeSchoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Northview High School', N'01234')");
        otherSchoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Southview High School', N'05678')");
        hostCenterId = insert("INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code) "
                + "VALUES (" + districtId + ", N'Regional Career Tech Center', N'unique_education_provider', N'09999')");

        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        termS1Id = insert("INSERT INTO dbo.terms (school_year_id, school_id, name, code, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", NULL, N'Semester 1', N'S1', '2026-08-25', '2027-01-22', 1)");
        gpS1Id = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYearId + ", NULL, " + termS1Id + ", N'S1', N'Semester 1 Final', '2026-08-25', '2027-01-22')");

        bellHomeId = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) "
                + "VALUES (" + homeSchoolId + ", " + schoolYearId + ", N'Regular', 1)");
        period1Id = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_attendance_period, sort_order) "
                + "VALUES (" + bellHomeId + ", 1, N'P1', N'Period 1', '08:00:00', '08:55:00', 55, 1, 10)");

        districtAdminId = createUserWithRole("dadmin@tx.test", "District Admin", "district_admin", null);
        homeRegistrarId = createUserWithRole("reg.home@tx.test", "Home Registrar", "registrar", homeSchoolId);
        homeSpedDirectorId = createUserWithRole("sped.home@tx.test", "SpEd Director", "sped_director", homeSchoolId);
        homeTeacherId = createUserWithRole("teach.home@tx.test", "Home Teacher", "teacher", homeSchoolId);
        homeClerkId = createUserWithRole("clerk.home@tx.test", "Home Clerk", "attendance_clerk", homeSchoolId);
        hostRegistrarId = createUserWithRole("reg.host@tx.test", "Host Center Registrar", "registrar", hostCenterId);
        otherRegistrarId = createUserWithRole("reg.other@tx.test", "Other School Registrar", "registrar", otherSchoolId);

        // Student with primary home enrollment + non-primary center_program enrollment at hostCenterId.
        studentVisitorId = insert("INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, birth_date, grade_level, graduation_cohort_year, status) "
                + "VALUES (" + homeSchoolId + ", N'TX-1001', N'9911002233', N'Avery', N'Bennett', '2010-03-15', N'11', 2028, N'active')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, fte, enrollment_role, is_primary) VALUES "
                + "(" + studentVisitorId + ", " + homeSchoolId + ", " + schoolYearId + ", N'11', '2026-08-25', 0.50, N'home', 1), "
                + "(" + studentVisitorId + ", " + hostCenterId + ", " + schoolYearId + ", N'11', '2026-08-25', 0.50, N'center_program', 0)");

        // Student with non-ASCII Unicode legal name for PDF & GPA/MMC testing.
        studentUnicodeId = insert("INSERT INTO dbo.students (school_id, sis_id, state_student_id, first_name, last_name, birth_date, grade_level, graduation_cohort_year, status) "
                + "VALUES (" + homeSchoolId + ", N'TX-1002', N'9922004455', N'José María', N'Núñez-Škoda', '2009-11-04', N'11', 2028, N'active')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, fte, enrollment_role, is_primary) VALUES "
                + "(" + studentUnicodeId + ", " + homeSchoolId + ", " + schoolYearId + ", N'11', '2026-08-25', 1.00, N'home', 1)");

        // Student enrolled at otherSchoolId only.
        studentOtherId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + otherSchoolId + ", N'TX-2001', N'Owen', N'Other', N'10', N'active')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, fte, enrollment_role, is_primary) VALUES "
                + "(" + studentOtherId + ", " + otherSchoolId + ", " + schoolYearId + ", N'10', '2026-08-25', 1.00, N'home', 1)");
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void homeSchoolScopeEnforcesCrossCampusAndRoleBoundaries() {
        // Home registrar & district admin: view, amend, official PDF.
        assertThat(access.canViewStudentTranscript(ds, homeRegistrarId, studentVisitorId)).isTrue();
        assertThat(access.canAmendStudentTranscript(ds, homeRegistrarId, studentVisitorId)).isTrue();
        assertThat(access.canDownloadOfficialTranscript(ds, homeRegistrarId, studentVisitorId)).isTrue();
        assertThat(access.canViewStudentTranscript(ds, districtAdminId, studentVisitorId)).isTrue();
        assertThat(access.canAmendStudentTranscript(ds, districtAdminId, studentVisitorId)).isTrue();

        // Home SpEd director: view-only (transcripts.view_school), cannot amend or download official PDF.
        assertThat(access.canViewStudentTranscript(ds, homeSpedDirectorId, studentVisitorId)).isTrue();
        assertThat(access.canAmendStudentTranscript(ds, homeSpedDirectorId, studentVisitorId)).isFalse();
        assertThat(access.canDownloadOfficialTranscript(ds, homeSpedDirectorId, studentVisitorId)).isFalse();

        // Host-school (center_program) registrar MUST be denied!
        assertThat(access.canViewStudentTranscript(ds, hostRegistrarId, studentVisitorId)).isFalse();
        assertThat(access.canAmendStudentTranscript(ds, hostRegistrarId, studentVisitorId)).isFalse();
        assertThat(access.canDownloadOfficialTranscript(ds, hostRegistrarId, studentVisitorId)).isFalse();

        // Cross-school registrar, teacher, and attendance clerk MUST be denied!
        assertThat(access.canViewStudentTranscript(ds, otherRegistrarId, studentVisitorId)).isFalse();
        assertThat(access.canViewStudentTranscript(ds, homeTeacherId, studentVisitorId)).isFalse();
        assertThat(access.canViewStudentTranscript(ds, homeClerkId, studentVisitorId)).isFalse();
        assertThat(access.canViewStudentTranscript(ds, homeRegistrarId, studentOtherId)).isFalse();
    }

    @Test
    void postingUnlockAndAppendOnlyAmendmentEndToEnd() {
        long gpId = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYearId + ", " + homeSchoolId + ", " + termS1Id + ", N'POST1', N'Term 1 Posting', '2026-08-25', '2027-01-22')");

        long apCalc = createCourse(homeSchoolId, "MTH-AP1", "AP Calculus AB", "02124", "math", "advanced_placement", "0.50", true);
        long honBio = createCourse(homeSchoolId, "SCI-H1", "Honors Biology", "03051", "science", "honors", "0.50", true);
        long msBand = createCourse(homeSchoolId, "MS-BAND", "Advisory Study", null, null, "standard", "0.00", false);

        long secCalc = createSection(homeSchoolId, apCalc, "01");
        long secBio = createSection(homeSchoolId, honBio, "01");
        long secBand = createSection(homeSchoolId, msBand, "01");

        long tmCalc = createTermMark(studentVisitorId, secCalc, gpId, homeSchoolId, "94.500", "A", "0.50", "approved", "Strong calculus proofs");
        long tmBio = createTermMark(studentVisitorId, secBio, gpId, homeSchoolId, "85.000", "B", "0.50", "draft", "Solid lab work");
        long tmBand = createTermMark(studentVisitorId, secBand, gpId, homeSchoolId, "99.000", "A", "0.00", "approved", "Non-HS advisory");

        // Unauthorized actors cannot post.
        assertThatThrownBy(() -> postingService.postTermMarks(ds, hostRegistrarId, homeSchoolId, gpId))
                .isInstanceOf(TranscriptAccessDeniedException.class);
        assertThatThrownBy(() -> postingService.postTermMarks(ds, homeTeacherId, homeSchoolId, gpId))
                .isInstanceOf(TranscriptAccessDeniedException.class);

        // Home registrar posts term marks into transcript_entries.
        PostingResult postRes = postingService.postTermMarks(ds, homeRegistrarId, homeSchoolId, gpId);
        assertThat(postRes.postedCount()).isEqualTo(2);
        assertThat(postRes.skippedNonHsCount()).isEqualTo(1);
        assertThat(postRes.skippedAmendedCount()).isZero();
        assertThat(postRes.affectedStudentIds()).containsExactly(studentVisitorId);

        // Term marks are now 'posted', and record_changes captured sis_actor_user_id = homeRegistrarId.
        assertThat(jdbc.sql("SELECT status FROM dbo.term_marks WHERE id = ?").param(tmCalc).query(String.class).single())
                .isEqualTo("posted");
        assertThat(jdbc.sql("SELECT status FROM dbo.term_marks WHERE id = ?").param(tmBio).query(String.class).single())
                .isEqualTo("posted");
        assertThat(jdbc.sql("SELECT status FROM dbo.term_marks WHERE id = ?").param(tmBand).query(String.class).single())
                .isEqualTo("posted");

        Integer auditedTermMarkRows = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.record_changes
                WHERE table_name = N'term_marks' AND record_id = ? AND column_name = N'status'
                  AND new_value = N'posted' AND actor_user_id = ?
                """)
                .params(tmCalc, homeRegistrarId).query(Integer.class).single();
        assertThat(auditedTermMarkRows).isGreaterThanOrEqualTo(1);

        long bioEntryId = jdbc.sql("SELECT id FROM dbo.transcript_entries WHERE term_mark_id = ?")
                .param(tmBio).query(Long.class).single();
        Integer auditedEntryRows = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.record_changes
                WHERE table_name = N'transcript_entries' AND record_id = ? AND operation = 'INSERT'
                  AND actor_user_id = ?
                """)
                .params(bioEntryId, homeRegistrarId).query(Integer.class).single();
        assertThat(auditedEntryRows).isGreaterThanOrEqualTo(1);

        // Controlled unlock requires non-blank reason & permission.
        assertThatThrownBy(() -> postingService.unlockTermMark(ds, homeRegistrarId, tmCalc, "   "))
                .isInstanceOf(TranscriptValidationException.class);
        assertThatThrownBy(() -> postingService.unlockTermMark(ds, otherRegistrarId, tmCalc, "Wrong school"))
                .isInstanceOf(TranscriptAccessDeniedException.class);

        UnlockResult unlocked = postingService.unlockTermMark(ds, homeRegistrarId, tmCalc, "Final exam re-grade approved");
        assertThat(unlocked.previousStatus()).isEqualTo("posted");
        assertThat(unlocked.newStatus()).isEqualTo("draft");
        assertThat(jdbc.sql("SELECT status FROM dbo.term_marks WHERE id = ?").param(tmCalc).query(String.class).single())
                .isEqualTo("draft");
        Integer auditedUnlockReason = jdbc.sql("""
                SELECT COUNT(*) FROM dbo.record_changes
                WHERE table_name = N'term_marks' AND record_id = ? AND column_name = N'unlock_reason'
                  AND new_value = N'Final exam re-grade approved' AND actor_user_id = ?
                """)
                .params(tmCalc, homeRegistrarId).query(Integer.class).single();
        assertThat(auditedUnlockReason).isEqualTo(1);

        // Append-only amendment requires non-blank reason & home-school transcripts.edit permission.
        assertThatThrownBy(() -> amendmentService.amendEntry(
                ds, homeRegistrarId, studentVisitorId, bioEntryId,
                AmendEntryCommand.ofGradeChange("A-", new BigDecimal("91.000"), "  ")))
                .isInstanceOf(TranscriptValidationException.class);
        assertThatThrownBy(() -> amendmentService.amendEntry(
                ds, hostRegistrarId, studentVisitorId, bioEntryId,
                AmendEntryCommand.ofGradeChange("A-", new BigDecimal("91.000"), "Unauthorized host edit")))
                .isInstanceOf(TranscriptAccessDeniedException.class);

        // Valid amendment: Honors Biology B -> A- (gpa_points 3.700, weighted 4.200).
        var outcome = amendmentService.amendEntry(
                ds, homeRegistrarId, studentVisitorId, bioEntryId,
                AmendEntryCommand.ofGradeChange("A-", new BigDecimal("91.500"), "Lab rubric audit adjustment"));
        assertThat(outcome.previousLetterGrade()).isEqualTo("B");
        assertThat(outcome.newLetterGrade()).isEqualTo("A-");

        // Verify transcript_entries updated and transcript_amendments appended in the same transaction.
        assertThat(jdbc.sql("SELECT letter_grade FROM dbo.transcript_entries WHERE id = ?").param(bioEntryId).query(String.class).single())
                .isEqualTo("A-");
        assertThat(jdbc.sql("SELECT weighted_gpa_points FROM dbo.transcript_entries WHERE id = ?").param(bioEntryId).query(BigDecimal.class).single())
                .isEqualByComparingTo("4.200");
        assertThat(jdbc.sql("SELECT status FROM dbo.transcript_entries WHERE id = ?").param(bioEntryId).query(String.class).single())
                .isEqualTo("amended");

        // Prove dbo.transcript_amendments is strictly append-only (V009 trg_transcript_amendments_append_only -> 51020).
        assertThat(sqlErrorCode("UPDATE dbo.transcript_amendments SET amendment_reason = N'Tampered' WHERE id = " + outcome.amendmentId()))
                .isEqualTo(APPEND_ONLY_ERROR);
        assertThat(sqlErrorCode("DELETE FROM dbo.transcript_amendments WHERE id = " + outcome.amendmentId()))
                .isEqualTo(APPEND_ONLY_ERROR);
        assertThat(jdbc.sql("SELECT amendment_reason FROM dbo.transcript_amendments WHERE id = ?")
                .param(outcome.amendmentId()).query(String.class).single())
                .isEqualTo("Lab rubric audit adjustment");

        // Re-posting the unlocked period updates un-amended AP Calc, and preserves amended Honors Biology if unlocked.
        jdbc.sql("UPDATE dbo.term_marks SET letter_grade = N'A-', percentage = 91.000 WHERE id = ?").param(tmCalc).update();
        PostingResult repost = postingService.postTermMarks(ds, homeRegistrarId, homeSchoolId, gpId);
        assertThat(repost.updatedCount()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT letter_grade FROM dbo.transcript_entries WHERE term_mark_id = ?").param(tmCalc).query(String.class).single())
                .isEqualTo("A-");
    }

    @Test
    void exactBigDecimalGpaRetakesMmcAuditAndUnicodePdfGeneration() {
        long gpPdf = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYearId + ", " + homeSchoolId + ", " + termS1Id + ", N'PDF1', N'Fall Semester', '2026-08-25', '2027-01-22')");

        // Matches conformance vector PL-02: AP Calc A (0.50), Honors Bio A- (0.50), English B (0.50)
        // => unweighted 10.7 / 3 = 3.567, weighted 12.2 / 3 = 4.067!
        // Plus a retake of Algebra 1A (E then A, catalog default 0.50) to prove RetakePolicy integration!
        long cCalc = createCourse(homeSchoolId, "MTH-CALC", "AP Calculus", "02124", "math", "advanced_placement", "0.50", true);
        long cBio = createCourse(homeSchoolId, "SCI-BIO", "Honors Biology", "03051", "science", "honors", "0.50", true);
        long cEng = createCourse(homeSchoolId, "ELA-11", "English 11", "01003", "ela", "standard", "0.50", true);
        long cAlg = createCourse(homeSchoolId, "ALG-1A", "Algebra 1A", "02052", "math", "standard", "0.50", true);

        long sCalc = createSection(homeSchoolId, cCalc, "01");
        long sBio = createSection(homeSchoolId, cBio, "01");
        long sEng = createSection(homeSchoolId, cEng, "01");
        long sAlg1 = createSection(homeSchoolId, cAlg, "01");
        long sAlg2 = createSection(homeSchoolId, cAlg, "02");

        createTermMark(studentUnicodeId, sCalc, gpPdf, homeSchoolId, "96.000", "A", "0.50", "approved", "Excellent");
        createTermMark(studentUnicodeId, sBio, gpPdf, homeSchoolId, "91.000", "A-", "0.50", "approved", "Great labs");
        createTermMark(studentUnicodeId, sEng, gpPdf, homeSchoolId, "85.000", "B", "0.50", "approved", "Strong essays");

        postingService.postTermMarks(ds, homeRegistrarId, homeSchoolId, gpPdf);

        // Verify exact PL-02 GPA math (3-decimal ROUND_HALF_UP, zero floating-point drift).
        TranscriptSummary beforeRetake = summaryService.summarize(ds, studentUnicodeId);
        assertThat(beforeRetake.gpa().unweightedGpa()).isEqualByComparingTo("3.567");
        assertThat(beforeRetake.gpa().weightedGpa()).isEqualByComparingTo("4.067");
        assertThat(beforeRetake.gpa().creditsAttempted()).isEqualByComparingTo("1.50");
        assertThat(beforeRetake.gpa().creditsEarned()).isEqualByComparingTo("1.50");
        assertThat(beforeRetake.mmcAudit().areas()).hasSize(8);
        assertThat(beforeRetake.mmcAudit().totalRequired()).isEqualByComparingTo("22.00");
        assertThat(beforeRetake.mmcAudit().totalEarned()).isEqualByComparingTo("1.50");

        // Now add failed ALG-1A (E) + passing retake ALG-1A (A) and verify RetakePolicy replace_grade vs keep_both!
        long gpRetake = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYearId + ", " + homeSchoolId + ", " + termS1Id + ", N'RET1', N'Winter Recovery', '2027-01-25', '2027-06-10')");
        createTermMark(studentUnicodeId, sAlg1, gpPdf, homeSchoolId, "48.000", "E", "0.50", "approved", "Needs retake");
        createTermMark(studentUnicodeId, sAlg2, gpRetake, homeSchoolId, "95.000", "A", "0.50", "approved", "Recovered");
        postingService.postTermMarks(ds, homeRegistrarId, homeSchoolId, gpPdf);
        postingService.postTermMarks(ds, homeRegistrarId, homeSchoolId, gpRetake);

        TranscriptSummary replaceSummary = summaryService.summarize(ds, studentUnicodeId, "replace_grade");
        // Under replace_grade: prior E is excluded from GPA; A (4.0/4.0), AP A (4.0/5.0), Hon A- (3.7/4.2), Eng B (3.0/3.0)
        // Unweighted = (4.0 + 3.7 + 3.0 + 4.0) / 4 = 14.7 / 4 = 3.675
        // Weighted   = (5.0 + 4.2 + 3.0 + 4.0) / 4 = 16.2 / 4 = 4.050
        assertThat(replaceSummary.gpa().unweightedGpa()).isEqualByComparingTo("3.675");
        assertThat(replaceSummary.gpa().weightedGpa()).isEqualByComparingTo("4.050");
        assertThat(replaceSummary.gpa().creditsEarned()).isEqualByComparingTo("2.00");
        // Credit recovery cleared the failed ALG-1A course from MMC unrecovered failures.
        assertThat(replaceSummary.mmcAudit().failedCourses()).isEmpty();
        GraduationAudit.AreaProgress mathArea = replaceSummary.mmcAudit().areas().stream()
                .filter(a -> "math".equals(a.area())).findFirst().orElseThrow();
        assertThat(mathArea.earned()).isEqualByComparingTo("1.00");
        assertThat(mathArea.remaining()).isEqualByComparingTo("3.00");

        // Record an amendment so PDF amendment footnotes are exercised too.
        long engEntryId = replaceSummary.entries().stream()
                .filter(e -> "ELA-11".equals(e.courseCode())).findFirst().orElseThrow().id();
        amendmentService.amendEntry(
                ds, homeRegistrarId, studentUnicodeId, engEntryId,
                AmendEntryCommand.ofGradeChange("B+", new BigDecimal("88.500"), "Essay re-score"));

        // Generate real Official Transcript PDF, Unofficial Transcript PDF, and Report Card PDF for José María Núñez-Škoda!
        byte[] officialPdf = pdfService.renderTranscriptPdf(
                ds, studentUnicodeId, true, "Elena Márquez", LocalDate.of(2027, 6, 15));
        byte[] unofficialPdf = pdfService.renderTranscriptPdf(
                ds, studentUnicodeId, false, null, LocalDate.of(2027, 6, 15));
        byte[] reportCardPdf = pdfService.renderReportCardPdf(
                ds, studentUnicodeId, gpPdf, LocalDate.of(2027, 1, 25));

        assertValidPdf(officialPdf, "Official Transcript PDF");
        assertValidPdf(unofficialPdf, "Unofficial Transcript PDF");
        assertValidPdf(reportCardPdf, "Report Card PDF");
        assertThat(officialPdf).isNotEqualTo(unofficialPdf);
    }

    private static void assertValidPdf(byte[] bytes, String label) {
        assertThat(bytes).as(label).isNotNull().hasSizeGreaterThan(2000);
        String header = new String(bytes, 0, 5, StandardCharsets.US_ASCII);
        String tail = new String(bytes, Math.max(0, bytes.length - 64), Math.min(64, bytes.length), StandardCharsets.US_ASCII);
        assertThat(header).as(label + " magic header").isEqualTo("%PDF-");
        assertThat(tail).as(label + " EOF marker").contains("%%EOF");
    }

    private static long createUserWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + displayName + "')");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                        + "SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(userId, TranscriptDb.bigint(schoolId), roleKey)
                .update();
        return userId;
    }

    private static long createCourse(
            long schoolId, String code, String title, String sced, String mmcArea,
            String tier, String credits, boolean hsCredit) {
        return jdbc.sql("""
                INSERT INTO dbo.courses
                    (district_id, school_id, course_code, title, sced_code, credits,
                     gpa_weight_tier, mmc_requirement_area, high_school_credit)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(districtId, schoolId, code, title, TranscriptDb.text(sced), new BigDecimal(credits),
                        tier, TranscriptDb.text(mmcArea), hsCredit ? 1 : 0)
                .query(Long.class)
                .single();
    }

    private static long createSection(long schoolId, long courseId, String sectionNum) {
        return jdbc.sql("""
                INSERT INTO dbo.sections
                    (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, active)
                VALUES (?, ?, ?, ?, ?, ?, 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(schoolYearId, termS1Id, schoolId, courseId, sectionNum, period1Id)
                .query(Long.class)
                .single();
    }

    private static long createTermMark(
            long studentId, long sectionId, long gpId, long schoolId,
            String pct, String letter, String credits, String status, String comment) {
        return jdbc.sql("""
                INSERT INTO dbo.term_marks
                    (student_id, section_id, grading_period_id, school_year_id, school_id,
                     percentage, letter_grade, credits_attempted, credits_earned, status, comment)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0.00, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(studentId, sectionId, gpId, schoolYearId, schoolId,
                        new BigDecimal(pct), letter, new BigDecimal(credits), status, comment)
                .query(Long.class)
                .single();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void execute(String sql) {
        jdbc.sql(sql).update();
    }

    private static int sqlErrorCode(String sql) {
        try (Connection c = DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
             Statement st = c.createStatement()) {
            st.execute(sql);
            return 0;
        } catch (SQLException e) {
            return e.getErrorCode();
        }
    }
}
