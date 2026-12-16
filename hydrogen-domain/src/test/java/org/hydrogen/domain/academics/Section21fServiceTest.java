package org.hydrogen.domain.academics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.academics.Section21fModels.CertificatedMentorOption;
import org.hydrogen.domain.academics.Section21fModels.LogTwiCmd;
import org.hydrogen.domain.academics.Section21fModels.Section21fDashboard;
import org.hydrogen.domain.academics.Section21fModels.Section21fRequestView;
import org.hydrogen.domain.academics.Section21fModels.SubmitRequestCmd;
import org.hydrogen.domain.academics.Section21fModels.TwiComplianceSummary;
import org.hydrogen.domain.academics.Section21fModels.TwoWayInteractionView;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server domain tests for {@link Section21fService} ({@code V066}, {@code MCL 388.1621f},
 * Michigan Pupil Accounting Manual § 5-O-D):
 * <ul>
 *   <li>Parent consent gate for minor students and age-18 self-consent allowance;</li>
 *   <li>Two-virtual-course-per-term entitlement cap and mandatory EDP alignment for 3+ requests;</li>
 *   <li>Certificated mentor validation (Michigan PIC or active teaching credential in
 *       {@code dbo.staff_credentials}, rejecting uncertificated staff and expired credentials);</li>
 *   <li>All 8 statutory denial grounds and mandatory written ISD appeal rights notice;</li>
 *   <li>4-week Count Day Wed-Tue two-way interaction compliance including 4-day break waivers;</li>
 *   <li>Scoped dashboard loading and RBAC / {@link StudentScopeService} enforcement.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class Section21fServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final LocalDate BASE_DATE = LocalDate.of(2026, 10, 15);
    private static final LocalDate FALL_COUNT_DAY = LocalDate.of(2026, 10, 7); // First Wednesday in October 2026

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static Section21fService service;

    private static long districtId;
    private static long schoolAId;
    private static long schoolBId;
    private static long schoolYearId;
    private static long countDayAuditId;

    private static long districtAdminUser;
    private static long schoolARegistrarUser;
    private static long picMentorTeacherUser;
    private static long credentialOnlyMentorUser;
    private static long uncertificatedUser;
    private static long expiredCredentialUser;
    private static long noPermUser;

    private static long minorStudentAId;
    private static long adultStudentAId;
    private static long schoolBStudentId;
    private static long guardianAId;

    private static long course1Id;
    private static long course2Id;
    private static long course3Id;
    private static long course4Id;

    private static long approvedRequestForTwiId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sec21f_svc");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        config.setUsername(SharedSqlServer.username());
        config.setPassword(SharedSqlServer.password());
        config.setMaximumPoolSize(8);
        ds = new HikariDataSource(config);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "sec21f-svc", "Lakeshore Public Schools", Set.of("sec21f-svc.test"),
                SharedSqlServer.jdbcUrl(dbName), null, null, null, null, null,
                TenantDescriptor.STATUS_ACTIVE), ds);

        jdbc = JdbcClient.create(ds);
        Clock fixedClock = Clock.fixed(BASE_DATE.atTime(LocalTime.of(10, 0)).atZone(DETROIT).toInstant(), DETROIT);
        service = new Section21fService(new StudentScopeService(), fixedClock);

        districtId = insert("INSERT INTO dbo.districts (slug, name, state_district_code) "
                + "VALUES (N'lakeshore', N'Lakeshore Public Schools', N'82015')");
        schoolAId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Lakeshore High', N'08201')");
        schoolBId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Riverbend High', N'08202')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");
        countDayAuditId = insert("""
                INSERT INTO dbo.count_day_audits (school_year_id, cycle_kind, count_date, status)
                VALUES (%d, N'fall_october', '%s', N'open')
                """.formatted(schoolYearId, FALL_COUNT_DAY));

        districtAdminUser = createUser("admin@sec21f.test", "Jordan Admin", "district_admin", null);
        schoolARegistrarUser = createUser("reg-a@sec21f.test", "Elena Registrar", "registrar", schoolAId);
        picMentorTeacherUser = createUser("pic-mentor@sec21f.test", "Morgan PicMentor", "teacher", schoolAId);
        credentialOnlyMentorUser = createUser("cred-mentor@sec21f.test", "Casey CredMentor", "teacher", schoolAId);
        uncertificatedUser = createUser("aide@sec21f.test", "Riley Uncertificated", "teacher", schoolAId);
        expiredCredentialUser = createUser("expired@sec21f.test", "Sam ExpiredCred", "teacher", schoolAId);
        noPermUser = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'noperm@sec21f.test', N'No Perm User')");

        // Certificated mentor #1: has 6-digit Michigan PIC on dbo.users.state_staff_id.
        jdbc.sql("UPDATE dbo.users SET state_staff_id = N'445566' WHERE id = ?")
                .param(picMentorTeacherUser)
                .update();

        // Certificated mentor #2: no PIC, but holds active unexpired teaching credential in dbo.staff_credentials.
        jdbc.sql("""
                INSERT INTO dbo.staff_credentials
                    (user_id, credential_number, credential_type, issued_on, expires_on, endorsements_json, status)
                VALUES (?, N'MI-STD-77889', N'standard_teaching', '2024-07-01', '2029-06-30', N'["EX"]', N'active')
                """)
                .param(credentialOnlyMentorUser)
                .update();

        // Expired credential user: no PIC and credential expired before BASE_DATE.
        jdbc.sql("""
                INSERT INTO dbo.staff_credentials
                    (user_id, credential_number, credential_type, issued_on, expires_on, endorsements_json, status)
                VALUES (?, N'MI-EXP-11223', N'professional_teaching', '2020-07-01', '2025-06-30', N'["DX"]', N'active')
                """)
                .param(expiredCredentialUser)
                .update();

        // Minor student (age 16 on 2026-10-15) and Adult student (age 18 on 2026-10-15) at School A.
        minorStudentAId = createStudent(schoolAId, "LS-1001", "Avery", "Patel", "11", LocalDate.of(2010, 4, 10));
        adultStudentAId = createStudent(schoolAId, "LS-1002", "Noah", "Bennett", "12", LocalDate.of(2008, 10, 15));
        schoolBStudentId = createStudent(schoolBId, "RB-2001", "Chloe", "Kim", "10", LocalDate.of(2011, 2, 18));

        guardianAId = insert("INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Priya', N'Patel', N'priya.patel@sec21f.test')");

        course1Id = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, delivery_mode, provider_name) "
                + "VALUES (" + districtId + ", " + schoolAId + ", N'V21F-CS1', N'AP Computer Science Principles', N'section_21f_virtual', N'Michigan Virtual')");
        course2Id = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, delivery_mode, provider_name) "
                + "VALUES (" + districtId + ", " + schoolAId + ", N'V21F-JPN1', N'Japanese I (Virtual)', N'section_21f_virtual', N'Michigan Virtual')");
        course3Id = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, delivery_mode, provider_name) "
                + "VALUES (" + districtId + ", " + schoolAId + ", N'V21F-AST', N'Astronomy (Virtual)', N'section_21f_virtual', N'Michigan Virtual')");
        course4Id = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, delivery_mode, provider_name) "
                + "VALUES (" + districtId + ", " + schoolAId + ", N'V21F-ECON', N'Macroeconomics (Virtual)', N'section_21f_virtual', N'Michigan Virtual')");
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        if (dbName != null) {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    @Order(1)
    void parentConsentGateBlocksMinorWithoutConsentAndAllowsAdultStudent() {
        // Minor under 18 without parent consent must be rejected.
        assertThatThrownBy(() -> service.submitRequest(ds, schoolARegistrarUser, new SubmitRequestCmd(
                minorStudentAId, schoolYearId, "S1", course1Id, null,
                false, null, null, false, "Missing parent signature")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Parent or guardian consent");

        // Minor under 18 WITH parent consent succeeds.
        Section21fRequestView minorReq1 = service.submitRequest(ds, schoolARegistrarUser, new SubmitRequestCmd(
                minorStudentAId, schoolYearId, "S1", course1Id, null,
                true, guardianAId, null, false, "Signed consent form on file"));
        assertThat(minorReq1.id()).isPositive();
        assertThat(minorReq1.parentConsentGiven()).isTrue();
        assertThat(minorReq1.parentConsentByGuardianId()).isEqualTo(guardianAId);
        assertThat(minorReq1.consentGuardianName()).isEqualTo("Priya Patel");
        assertThat(minorReq1.exceedsTwoCourseCap()).isFalse();
        assertThat(minorReq1.status()).isEqualTo("requested");
        assertThat(minorReq1.providerName()).isEqualTo("Michigan Virtual");
        approvedRequestForTwiId = minorReq1.id();

        // Adult student (turns 18 on BASE_DATE 2026-10-15) succeeds without parent consent.
        Section21fRequestView adultReq = service.submitRequest(ds, schoolARegistrarUser, new SubmitRequestCmd(
                adultStudentAId, schoolYearId, "S1", course1Id, "Michigan Virtual",
                false, null, null, false, "Adult student self-enrolled"));
        assertThat(adultReq.id()).isPositive();
        assertThat(adultReq.parentConsentGiven()).isFalse();
        assertThat(adultReq.status()).isEqualTo("requested");
    }

    @Test
    @Order(2)
    void twoCourseTermCapRequiresEdpAlignmentForThirdVirtualCourse() {
        // 2nd virtual course in S1 for minorStudentAId is within the 2-course statutory entitlement.
        Section21fRequestView minorReq2 = service.submitRequest(ds, schoolARegistrarUser, new SubmitRequestCmd(
                minorStudentAId, schoolYearId, "S1", course2Id, null,
                true, guardianAId, null, false, "Second virtual course in S1"));
        assertThat(minorReq2.exceedsTwoCourseCap()).isFalse();
        assertThat(minorReq2.edpAligned()).isFalse();

        // 3rd virtual course in S1 WITHOUT EDP alignment must fail.
        assertThatThrownBy(() -> service.submitRequest(ds, schoolARegistrarUser, new SubmitRequestCmd(
                minorStudentAId, schoolYearId, "S1", course3Id, null,
                true, guardianAId, null, false, "Third course without EDP")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("EDP");

        // 3rd virtual course in S1 WITH EDP alignment succeeds and sets exceedsTwoCourseCap = true.
        Section21fRequestView minorReq3 = service.submitRequest(ds, schoolARegistrarUser, new SubmitRequestCmd(
                minorStudentAId, schoolYearId, "S1", course3Id, null,
                true, guardianAId, null, true, "Aligned with STEM EDP"));
        assertThat(minorReq3.exceedsTwoCourseCap()).isTrue();
        assertThat(minorReq3.edpAligned()).isTrue();
    }

    @Test
    @Order(3)
    void approveRequestValidatesCertificatedMentorAndRejectsUncertificatedOrExpired() {
        // Uncertificated user (no PIC, no active teaching credential) must be rejected.
        assertThatThrownBy(() -> service.approveRequest(ds, schoolARegistrarUser, approvedRequestForTwiId, uncertificatedUser))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("certificated");

        // Expired credential user (no PIC, expired credential) must also be rejected.
        assertThatThrownBy(() -> service.approveRequest(ds, schoolARegistrarUser, approvedRequestForTwiId, expiredCredentialUser))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("certificated");

        // Staff member with Michigan PIC (dbo.users.state_staff_id) is accepted.
        Section21fRequestView approvedWithPic = service.approveRequest(
                ds, schoolARegistrarUser, approvedRequestForTwiId, picMentorTeacherUser);
        assertThat(approvedWithPic.status()).isEqualTo("approved");
        assertThat(approvedWithPic.mentorUserId()).isEqualTo(picMentorTeacherUser);
        assertThat(approvedWithPic.mentorPic()).isEqualTo("445566");
        assertThat(approvedWithPic.decidedByUserId()).isEqualTo(schoolARegistrarUser);

        // Staff member without PIC but with active teaching credential in dbo.staff_credentials is also accepted.
        Section21fRequestView secondReq = service.submitRequest(ds, schoolARegistrarUser, new SubmitRequestCmd(
                adultStudentAId, schoolYearId, "S2", course2Id, null,
                false, null, null, false, "Spring term virtual"));
        Section21fRequestView approvedWithCred = service.approveRequest(
                ds, schoolARegistrarUser, secondReq.id(), credentialOnlyMentorUser);
        assertThat(approvedWithCred.status()).isEqualTo("approved");
        assertThat(approvedWithCred.mentorUserId()).isEqualTo(credentialOnlyMentorUser);
    }

    @Test
    @Order(4)
    void denyRequestEnforcesEightStatutoryGroundsAndMandatoryIsdAppealNotice() {
        assertThat(Section21fService.STATUTORY_DENIAL_REASONS).hasSize(8);

        Section21fRequestView toDeny = service.submitRequest(ds, schoolARegistrarUser, new SubmitRequestCmd(
                adultStudentAId, schoolYearId, "S2", course4Id, null,
                false, null, null, false, "Candidate for statutory denial"));

        // Non-statutory denial reason must be rejected.
        assertThatThrownBy(() -> service.denyRequest(
                ds, schoolARegistrarUser, toDeny.id(), "budget_preference", BASE_DATE, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("8 statutory grounds");

        // Statutory reason WITHOUT written ISD appeal rights notice must be rejected.
        assertThatThrownBy(() -> service.denyRequest(
                ds, schoolARegistrarUser, toDeny.id(), "missing_prerequisite", BASE_DATE, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ISD appeal rights");

        // Statutory reason WITH written ISD appeal rights notice succeeds.
        Section21fRequestView denied = service.denyRequest(
                ds, schoolARegistrarUser, toDeny.id(), "missing_prerequisite", BASE_DATE, true);
        assertThat(denied.status()).isEqualTo("denied");
        assertThat(denied.denialReasonCode()).isEqualTo("missing_prerequisite");
        assertThat(denied.denialReasonLabel()).contains("prerequisite");
        assertThat(denied.denialWrittenNoticeSentOn()).isEqualTo(BASE_DATE);
        assertThat(denied.isdAppealRightsIncluded()).isTrue();
        assertThat(denied.decidedByUserId()).isEqualTo(schoolARegistrarUser);
    }

    @Test
    @Order(5)
    void fourWeekWedTueTwiComplianceAndBreakWaiverWorkEndToEnd() {
        // Uncertificated mentor rejected on TWI logging.
        assertThatThrownBy(() -> service.logTwoWayInteraction(ds, districtAdminUser, new LogTwiCmd(
                approvedRequestForTwiId, minorStudentAId, null, countDayAuditId,
                1, FALL_COUNT_DAY, FALL_COUNT_DAY.plusDays(6),
                uncertificatedUser, Instant.parse("2026-10-08T15:00:00Z"),
                "lms_message", true, Instant.parse("2026-10-08T16:00:00Z"),
                "Attempt by uncertificated staff", false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("certificated");

        // Blank course content summary rejected.
        assertThatThrownBy(() -> service.logTwoWayInteraction(ds, picMentorTeacherUser, new LogTwiCmd(
                approvedRequestForTwiId, minorStudentAId, null, countDayAuditId,
                1, FALL_COUNT_DAY, FALL_COUNT_DAY.plusDays(6),
                picMentorTeacherUser, Instant.parse("2026-10-08T15:00:00Z"),
                "lms_message", true, null, "   ", false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Course content summary");

        // Unverified outbound attempt in Week 1 does NOT satisfy Week 1 compliance.
        TwoWayInteractionView unverified = service.logTwoWayInteraction(ds, picMentorTeacherUser, new LogTwiCmd(
                approvedRequestForTwiId, minorStudentAId, null, countDayAuditId,
                1, FALL_COUNT_DAY, FALL_COUNT_DAY.plusDays(6),
                picMentorTeacherUser, Instant.parse("2026-10-07T14:00:00Z"),
                "email", false, null, "Sent Week 1 check-in email; awaiting student reply.", false));
        assertThat(unverified.twoWayVerified()).isFalse();

        TwiComplianceSummary afterUnverified = service.evaluateFourWeekTwiCompliance(
                ds, minorStudentAId, FALL_COUNT_DAY);
        assertThat(afterUnverified.completedWeeks()).isZero();
        assertThat(afterUnverified.compliant()).isFalse();
        assertThat(afterUnverified.weeks()).hasSize(4);
        assertThat(afterUnverified.weeks().get(0).weekStartsOn()).isEqualTo(LocalDate.of(2026, 10, 7));
        assertThat(afterUnverified.weeks().get(0).weekEndsOn()).isEqualTo(LocalDate.of(2026, 10, 13));
        assertThat(afterUnverified.weeks().get(3).weekStartsOn()).isEqualTo(LocalDate.of(2026, 10, 28));
        assertThat(afterUnverified.weeks().get(3).weekEndsOn()).isEqualTo(LocalDate.of(2026, 11, 3));

        // Mentored teacher logs verified two-way interactions for Weeks 1, 2, and 3.
        for (int week = 1; week <= 3; week++) {
            LocalDate wkStart = FALL_COUNT_DAY.plusDays((long) (week - 1) * 7L);
            LocalDate wkEnd = wkStart.plusDays(6);
            service.logTwoWayInteraction(ds, picMentorTeacherUser, new LogTwiCmd(
                    approvedRequestForTwiId, minorStudentAId, null, countDayAuditId,
                    week, wkStart, wkEnd,
                    picMentorTeacherUser, wkStart.plusDays(1).atTime(15, 0).atZone(DETROIT).toInstant(),
                    "lms_message", true, wkStart.plusDays(2).atTime(10, 0).atZone(DETROIT).toInstant(),
                    "Week " + week + " AP CSP algorithm module review with student response.", false));
        }

        TwiComplianceSummary afterThreeWeeks = service.evaluateFourWeekTwiCompliance(
                ds, minorStudentAId, FALL_COUNT_DAY);
        assertThat(afterThreeWeeks.completedWeeks()).isEqualTo(3);
        assertThat(afterThreeWeeks.compliant()).isFalse();

        // Week 4 satisfied via 4+ consecutive scheduled break days waiver (two_way_verified = 0, waiver = 1).
        LocalDate wk4Start = FALL_COUNT_DAY.plusDays(21);
        LocalDate wk4End = FALL_COUNT_DAY.plusDays(27);
        TwoWayInteractionView waiverLog = service.logTwoWayInteraction(ds, picMentorTeacherUser, new LogTwiCmd(
                approvedRequestForTwiId, minorStudentAId, null, countDayAuditId,
                4, wk4Start, wk4End,
                picMentorTeacherUser, wk4Start.atTime(9, 0).atZone(DETROIT).toInstant(),
                "break_waiver", false, null,
                "District scheduled 4-day intersession break; pupil accounting 4-day break waiver applied.", true));
        assertThat(waiverLog.fourDayBreakWaiver()).isTrue();

        TwiComplianceSummary afterFourWeeks = service.evaluateFourWeekTwiCompliance(
                ds, minorStudentAId, FALL_COUNT_DAY);
        assertThat(afterFourWeeks.completedWeeks()).isEqualTo(4);
        assertThat(afterFourWeeks.compliant()).isTrue();
        assertThat(afterFourWeeks.weeks().get(3).satisfied()).isTrue();
        assertThat(afterFourWeeks.weeks().get(3).breakWaiver()).isTrue();

        // Verify audit trigger recorded actor_user_id for TWI log.
        long auditCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = N'virtual_two_way_interactions'
                  AND record_id = ?
                  AND actor_user_id = ?
                """)
                .params(waiverLog.id(), picMentorTeacherUser)
                .query(Long.class)
                .single();
        assertThat(auditCount).isPositive();
    }

    @Test
    @Order(6)
    void dashboardScopingAndRbacAreEnforced() {
        // Unauthorized user denied dashboard.
        assertThatThrownBy(() -> service.loadDashboard(ds, noPermUser, null))
                .isInstanceOf(AcademicsAccessDeniedException.class);

        // Teacher lacks academics.section_21f_manage (cannot submit/approve/deny) but CAN log TWI for mentored student.
        assertThat(service.canManageSection21f(ds, picMentorTeacherUser)).isFalse();
        assertThat(service.canLogVirtualTwi(ds, picMentorTeacherUser)).isTrue();
        assertThatThrownBy(() -> service.submitRequest(ds, picMentorTeacherUser, new SubmitRequestCmd(
                minorStudentAId, schoolYearId, "S2", course4Id, null, true, guardianAId, null, false, null)))
                .isInstanceOf(AcademicsAccessDeniedException.class);

        // Teacher cannot log TWI for an unmentored student at School B.
        assertThatThrownBy(() -> service.logTwoWayInteraction(ds, picMentorTeacherUser, new LogTwiCmd(
                null, schoolBStudentId, null, countDayAuditId,
                1, FALL_COUNT_DAY, FALL_COUNT_DAY.plusDays(6),
                picMentorTeacherUser, Instant.parse("2026-10-08T15:00:00Z"),
                "email", true, null, "Out of scope student", false)))
                .isInstanceOf(AcademicsAccessDeniedException.class);

        // School-A registrar cannot request School-B dashboard or submit for School-B student.
        assertThatThrownBy(() -> service.loadDashboard(ds, schoolARegistrarUser, schoolBId))
                .isInstanceOf(AcademicsAccessDeniedException.class);
        assertThatThrownBy(() -> service.submitRequest(ds, schoolARegistrarUser, new SubmitRequestCmd(
                schoolBStudentId, schoolYearId, "S1", course1Id, null, true, null, null, false, null)))
                .isInstanceOf(AcademicsAccessDeniedException.class);

        // District admin dashboard includes requests, TWI compliance summaries, and ONLY certificated mentors.
        Section21fDashboard dash = service.loadDashboard(ds, districtAdminUser, schoolAId);
        assertThat(dash.canManageRequests()).isTrue();
        assertThat(dash.canLogTwi()).isTrue();
        assertThat(dash.activeCountDate()).isEqualTo(FALL_COUNT_DAY);
        assertThat(dash.requests()).isNotEmpty();
        assertThat(dash.twiCompliantStudentCount()).isEqualTo(1);
        assertThat(dash.mentorOptions())
                .extracting(CertificatedMentorOption::userId)
                .contains(picMentorTeacherUser, credentialOnlyMentorUser)
                .doesNotContain(uncertificatedUser, expiredCredentialUser);
    }

    // ---- Test Seeding Helpers --------------------------------------------------------------------------

    private static long createUser(String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'"
                + email + "', N'" + displayName + "')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                """)
                .params(userId, schoolId == null ? new SqlParameterValue(Types.BIGINT, null) : schoolId, roleKey)
                .update();
        return userId;
    }

    private static long createStudent(
            long schoolId,
            String sisId,
            String first,
            String last,
            String grade,
            LocalDate birthDate) {
        long studentId = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, grade_level, status, birth_date)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'active', '%s')
                """.formatted(schoolId, sisId, first, last, grade, birthDate));
        insert("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, N'%s', '2026-08-25', N'active', 1, N'home', 1.00, N'01')
                """.formatted(studentId, schoolId, schoolYearId, grade));
        return studentId;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
    }
}
