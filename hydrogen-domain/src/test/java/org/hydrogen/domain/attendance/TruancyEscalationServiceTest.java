package org.hydrogen.domain.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.AttendanceProductivityAccessDeniedException;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyActionResult;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyNoticeRenderModel;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyNoticeRow;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyPdfArtifact;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyPolicy;
import org.hydrogen.domain.attendance.AttendanceProductivityModels.TruancyWatchCandidate;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Live SQL Server domain tests for {@link TruancyEscalationService} (Track 2B / {@code V045}):
 * exact {@link BigDecimal} evaluation against {@code counts_toward_truancy} and chronic absenteeism
 * {@code >= 10.00%} with {@code min_enrolled_days} guard, counselor caseload isolation, notice lifecycle
 * (issue, duplicate rejection, conference log, resolve/refer), multilingual print rendering
 * ({@code en}/{@code es}/{@code ar} RTL/{@code bn}), Latin-script PDF vs non-Latin guard, and English
 * Michigan County ISD Referral Packet PDF with persisted 64-char {@code referral_packet_sha256}.
 */
class TruancyEscalationServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 20);

    private static AttendanceTestDb db;
    private static TruancyEscalationService service;

    private static long counselorUser;
    private static long studentTier1Arabic;
    private static long studentChronicExcused;
    private static long studentUnderMinDays;
    private static long studentTier3Spanish;

    @BeforeAll
    static void setup() throws Exception {
        db = AttendanceTestDb.create();
        AttendanceSettings settings = AttendanceTestDb.settingsAt(TODAY, LocalTime.of(10, 0));
        StudentScopeService studentScope = new StudentScopeService();
        AttendanceProductivityAccessService productivityAccess = new AttendanceProductivityAccessService(studentScope);
        service = new TruancyEscalationService(productivityAccess, studentScope, settings);

        counselorUser = db.createUser("counselor@att.test", "Jordan Counselor", "counselor", db.homeSchoolId);

        studentTier1Arabic = db.createStudentWithEnrollment(db.homeSchoolId, "TR-101", "Layla", "Mansour", "10");
        studentChronicExcused = db.createStudentWithEnrollment(db.homeSchoolId, "TR-102", "Owen", "Brooks", "10");
        studentUnderMinDays = db.createStudentWithEnrollment(db.homeSchoolId, "TR-103", "Priya", "Sen", "09");
        studentTier3Spanish = db.createStudentWithEnrollment(db.homeSchoolId, "TR-104", "Mateo", "Cruz", "11");

        // Assign ONLY studentTier1Arabic to counselorUser's caseload.
        db.jdbc().sql("""
                        INSERT INTO dbo.student_counselor_assignments
                            (student_id, school_id, school_year_id, counselor_user_id, is_primary,
                             assignment_reason, effective_from, active)
                        VALUES (?, ?, ?, ?, 1, N'manual_override', '2026-08-25', 1)
                        """)
                .params(studentTier1Arabic, db.homeSchoolId, db.schoolYearId, counselorUser)
                .update();

        // Guardian preferred languages
        linkGuardian(studentTier1Arabic, "Nadia", "Mansour", "Arabic");
        linkGuardian(studentTier3Spanish, "Elena", "Cruz", "Spanish");
        linkGuardian(studentUnderMinDays, "Asha", "Sen", "Bengali");

        // 1. studentTier1Arabic: 10 enrolled days, 3 unexcused -> Tier 1 (30.00% chronic also true)
        seedDailyDays(studentTier1Arabic, db.homeSchoolId, LocalDate.of(2026, 9, 1), 7, "present");
        seedDailyDays(studentTier1Arabic, db.homeSchoolId, LocalDate.of(2026, 9, 15), 3, "absent_unexcused");

        // 2. studentChronicExcused: 20 enrolled days, 0 unexcused, 3 excused -> 15.00% chronic_10pct ONLY
        seedDailyDays(studentChronicExcused, db.homeSchoolId, LocalDate.of(2026, 9, 1), 17, "present");
        seedDailyDays(studentChronicExcused, db.homeSchoolId, LocalDate.of(2026, 10, 1), 3, "absent_excused");

        // 3. studentUnderMinDays: 5 enrolled days (< min_enrolled_days 10), 1 excused -> 20% rate BUT guarded out!
        seedDailyDays(studentUnderMinDays, db.homeSchoolId, LocalDate.of(2026, 10, 1), 4, "present");
        seedDailyDays(studentUnderMinDays, db.homeSchoolId, LocalDate.of(2026, 10, 8), 1, "absent_excused");

        // 4. studentTier3Spanish: 20 enrolled days, 10 unexcused -> Tier 3 (50.00%)
        seedDailyDays(studentTier3Spanish, db.homeSchoolId, LocalDate.of(2026, 9, 1), 10, "present");
        seedDailyDays(studentTier3Spanish, db.homeSchoolId, LocalDate.of(2026, 10, 1), 10, "absent_unexcused");
    }

    @AfterAll
    static void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    @org.junit.jupiter.api.BeforeEach
    void resetNotices() {
        db.jdbc().sql("DELETE FROM dbo.attendance_truancy_notices").update();
    }

    @Test
    void evaluatesWatchQueueWithExactBigDecimalMathMinDaysGuardAndCounselorCaseloadIsolation() {
        List<TruancyWatchCandidate> clerkQueue = service.evaluateWatchQueue(
                db.ds, db.homeClerkUser, db.homeSchoolId, db.schoolYearId);

        assertThat(clerkQueue).extracting(TruancyWatchCandidate::sisId)
                .containsExactly("TR-104", "TR-102", "TR-101"); // priority order: tier_3, chronic_10pct, tier_1

        TruancyWatchCandidate tier3 = clerkQueue.get(0);
        assertThat(tier3.recommendedTier()).isEqualTo("tier_3");
        assertThat(tier3.unexcusedDays()).isEqualByComparingTo(new BigDecimal("10.00"));
        assertThat(tier3.absenceRatePct()).isEqualByComparingTo(new BigDecimal("50.00"));
        assertThat(tier3.preferredLanguage()).isEqualTo("es");
        assertThat(tier3.chronicFlag()).isTrue();

        TruancyWatchCandidate chronic = clerkQueue.get(1);
        assertThat(chronic.recommendedTier()).isEqualTo("chronic_10pct");
        assertThat(chronic.unexcusedDays()).isEqualByComparingTo(new BigDecimal("0.00"));
        assertThat(chronic.absenceRatePct()).isEqualByComparingTo(new BigDecimal("15.00"));
        assertThat(chronic.chronicFlag()).isTrue();

        TruancyWatchCandidate tier1 = clerkQueue.get(2);
        assertThat(tier1.recommendedTier()).isEqualTo("tier_1");
        assertThat(tier1.unexcusedDays()).isEqualByComparingTo(new BigDecimal("3.00"));
        assertThat(tier1.preferredLanguage()).isEqualTo("ar");

        // Counselor sees ONLY studentTier1Arabic (in caseload), never TR-102 or TR-104!
        List<TruancyWatchCandidate> counselorQueue = service.evaluateWatchQueue(
                db.ds, counselorUser, db.homeSchoolId, db.schoolYearId);
        assertThat(counselorQueue).extracting(TruancyWatchCandidate::sisId)
                .containsExactly("TR-101");

        // Teacher lacks attendance.truancy_manage -> denied.
        assertThatThrownBy(() -> service.evaluateWatchQueue(db.ds, db.teacherUser, db.homeSchoolId, db.schoolYearId))
                .isInstanceOf(AttendanceProductivityAccessDeniedException.class);
    }

    @Test
    void noticeLifecycleDuplicatePreventionMultilingualPrintAndIsdReferralPacketPdf() {
        // Issue Arabic Tier 1 notice for studentTier1Arabic.
        TruancyActionResult arIssued = service.issueNotice(
                db.ds, db.homeClerkUser, studentTier1Arabic, db.schoolYearId, "tier_1", "ar", "print_letter");
        assertThat(arIssued.ok()).isTrue();
        long arNoticeId = arIssued.noticeId();

        // Duplicate unresolved tier_1 in the same year is refused cleanly.
        TruancyActionResult dup = service.issueNotice(
                db.ds, db.homeClerkUser, studentTier1Arabic, db.schoolYearId, "tier_1", "ar", "print_letter");
        assertThat(dup.ok()).isFalse();
        assertThat(dup.error()).contains("already exists");

        // Printable notice renders RTL Arabic and supports switching to Bengali ('bn').
        TruancyNoticeRenderModel arPrint = service.buildPrintableNotice(
                db.ds, db.homeClerkUser, arNoticeId, "Canton Public Schools", null);
        assertThat(arPrint.languageCode()).isEqualTo("ar");
        assertThat(arPrint.rtl()).isTrue();
        assertThat(arPrint.localizedHeading()).contains("إشعار");
        assertThat(arPrint.absenceDates()).hasSize(3);

        TruancyNoticeRenderModel bnPrint = service.buildPrintableNotice(
                db.ds, db.homeClerkUser, arNoticeId, "Canton Public Schools", "bn");
        assertThat(bnPrint.languageCode()).isEqualTo("bn");
        assertThat(bnPrint.rtl()).isFalse();
        assertThat(bnPrint.localizedHeading()).contains("বিজ্ঞপ্তি");

        // Non-Latin notice PDF export returns Optional.empty() (never feeds Arabic glyphs to LiberationSans).
        Optional<TruancyPdfArtifact> arPdf = service.buildNoticePdf(
                db.ds, db.homeClerkUser, arNoticeId, "Canton Public Schools");
        assertThat(arPdf).isEmpty();

        // Issue Spanish Tier 3 notice for studentTier3Spanish -> Latin PDF succeeds.
        TruancyActionResult esIssued = service.issueNotice(
                db.ds, db.homeClerkUser, studentTier3Spanish, db.schoolYearId, "tier_3", "es", "certified_mail");
        assertThat(esIssued.ok()).isTrue();
        long esNoticeId = esIssued.noticeId();

        // Log parent conference and verify status transition.
        TruancyActionResult conf = service.logConference(
                db.ds, db.homeClerkUser, esNoticeId, LocalDate.of(2026, 11, 18),
                "Discussed morning bus pickup schedule and counseling check-ins.");
        assertThat(conf.ok()).isTrue();

        TruancyNoticeRow afterConf = service.findNotice(db.ds, db.homeClerkUser, esNoticeId).orElseThrow();
        assertThat(afterConf.status()).isEqualTo("conference_held");
        assertThat(afterConf.conferenceDate()).isEqualTo(LocalDate.of(2026, 11, 18));

        // Latin Spanish notice PDF renders valid %PDF bytes.
        Optional<TruancyPdfArtifact> esPdf = service.buildNoticePdf(
                db.ds, db.homeClerkUser, esNoticeId, "Canton Public Schools");
        assertThat(esPdf).isPresent();
        assertThat(new String(esPdf.get().pdfBytes(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // English County ISD Referral Packet PDF renders valid %PDF bytes and persists 64-char SHA-256.
        TruancyPdfArtifact isdPacket = service.buildIsdReferralPacketPdf(
                db.ds, db.homeClerkUser, esNoticeId, "Canton Public Schools", true);
        assertThat(new String(isdPacket.pdfBytes(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(isdPacket.sha256Hex()).matches("^[0-9a-f]{64}$");

        TruancyNoticeRow afterReferral = service.findNotice(db.ds, db.homeClerkUser, esNoticeId).orElseThrow();
        assertThat(afterReferral.status()).isEqualTo("referred_isd");
        assertThat(afterReferral.referralPacketSha256()).isEqualTo(isdPacket.sha256Hex());

        // Resolve Arabic Tier 1 notice.
        TruancyActionResult resolved = service.updateNoticeStatus(db.ds, db.homeClerkUser, arNoticeId, "resolved");
        assertThat(resolved.ok()).isTrue();
        assertThat(service.findNotice(db.ds, db.homeClerkUser, arNoticeId).orElseThrow().status()).isEqualTo("resolved");
    }

    @Test
    void districtAdminCanUpdatePolicyWhileCounselorIsRefused() {
        assertThatThrownBy(() -> service.updatePolicy(
                db.ds, counselorUser,
                new TruancyPolicy(
                        new BigDecimal("4.00"), new BigDecimal("6.00"), new BigDecimal("12.00"),
                        new BigDecimal("10.00"), 10, "en")))
                .isInstanceOf(AttendanceProductivityAccessDeniedException.class);

        TruancyActionResult invalidOrder = service.updatePolicy(
                db.ds, db.districtAdminUser,
                new TruancyPolicy(
                        new BigDecimal("5.00"), new BigDecimal("5.00"), new BigDecimal("10.00"),
                        new BigDecimal("10.00"), 10, "en"));
        assertThat(invalidOrder.ok()).isFalse();

        TruancyActionResult updated = service.updatePolicy(
                db.ds, db.districtAdminUser,
                new TruancyPolicy(
                        new BigDecimal("3.00"), new BigDecimal("6.00"), new BigDecimal("10.00"),
                        new BigDecimal("10.00"), 10, "es"));
        assertThat(updated.ok()).isTrue();
        TruancyPolicy loaded = service.loadPolicy(db.ds, db.districtAdminUser);
        assertThat(loaded.tier2UnexcusedDays()).isEqualByComparingTo(new BigDecimal("6.00"));
        assertThat(loaded.noticeLanguageFallback()).isEqualTo("es");

        // Restore defaults so test ordering stays deterministic.
        service.updatePolicy(
                db.ds, db.districtAdminUser,
                new TruancyPolicy(
                        new BigDecimal("3.00"), new BigDecimal("5.00"), new BigDecimal("10.00"),
                        new BigDecimal("10.00"), 10, "en"));
    }

    private static void seedDailyDays(long studentId, long schoolId, LocalDate start, int count, String status) {
        int minsPresent = "present".equals(status) ? 300 : 0;
        BigDecimal ratio = "present".equals(status) ? new BigDecimal("1.0000") : new BigDecimal("0.0000");
        LocalDate d = start;
        int written = 0;
        while (written < count) {
            if (!DailyAttendanceRollupService.isWeekend(d)) {
                db.jdbc().sql("""
                                MERGE dbo.daily_attendances AS t
                                USING (SELECT ? AS student_id, ? AS attendance_date) AS s
                                   ON t.student_id = s.student_id AND t.attendance_date = s.attendance_date
                                WHEN MATCHED THEN
                                    UPDATE SET daily_status = ?, minutes_present = ?, minutes_scheduled = 300, attendance_ratio = ?
                                WHEN NOT MATCHED THEN
                                    INSERT (student_id, home_school_id, attendance_date, daily_status,
                                            minutes_present, minutes_scheduled, attendance_ratio, clerk_override)
                                    VALUES (?, ?, ?, ?, ?, 300, ?, 0);
                                """)
                        .params(studentId, AttendanceDb.date(d), status, minsPresent, ratio,
                                studentId, schoolId, AttendanceDb.date(d), status, minsPresent, ratio)
                        .update();
                written++;
            }
            d = d.plusDays(1);
        }
    }

    private static void linkGuardian(long studentId, String first, String last, String preferredLang) {
        long gid = db.jdbc().sql("""
                        INSERT INTO dbo.guardians (first_name, last_name, preferred_language)
                        VALUES (?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(first, last, preferredLang)
                .query(Long.class)
                .single();
        db.jdbc().sql("""
                        INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority)
                        VALUES (?, ?, N'Parent', 1)
                        """)
                .params(studentId, gid)
                .update();
    }
}
