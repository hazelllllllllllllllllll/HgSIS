package org.hydrogen.domain.outreach;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.outreach.OutreachAccessService.SchoolScope;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for Track M5-4 domain compliance, broadcast scoping, audit triggers,
 * and household-deduplicated attendance callouts.
 */
class OutreachDomainIntegrationTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final Instant DAYTIME =
            ZonedDateTime.of(2026, 9, 14, 10, 30, 0, 0, DETROIT).toInstant();
    private static final Instant QUIET_NIGHT =
            ZonedDateTime.of(2026, 9, 14, 22, 15, 0, 0, DETROIT).toInstant();
    private static final LocalDate CALLOUT_DATE = LocalDate.of(2026, 9, 14);

    private static String dbName;
    private static DataSource ds;

    private static long districtId;
    private static long schoolYearId;
    private static long schoolAId;
    private static long schoolBId;
    private static long sectionAId;
    private static long sectionBId;

    private static long districtAdminId;
    private static long schoolAAdminId;
    private static long schoolBAdminId;
    private static long teacherAId;

    private static long studentA1Id;
    private static long studentA2SiblingId;
    private static long studentA3OptOutId;
    private static long studentA4RestrictedId;
    private static long studentB1Id;

    private static long guardianSharedHouseholdId;
    private static long guardianOptedOutId;
    private static long guardianCustodyRestrictedId;
    private static long guardianNoNotificationsId;
    private static long guardianSchoolBId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("m5_outreach_dom");
        ds = SharedSqlServer.dataSource(dbName);

        TenantDescriptor tenant = new TenantDescriptor(
                "outreach-dom", "Outreach District", Set.of("outreach-dom.test"),
                SharedSqlServer.jdbcUrl(dbName), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, (DriverManagerDataSource) ds);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'outreach-dom', N'Outreach District')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");

        schoolAId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Canton High')");
        schoolBId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Salem High')");

        long courseId = insert("INSERT INTO dbo.courses (district_id, course_code, title) "
                + "VALUES (" + districtId + ", N'ENG10', N'English 10')");
        sectionAId = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYearId + ", " + schoolAId + ", " + courseId + ", N'01', 1)");
        sectionBId = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYearId + ", " + schoolBId + ", " + courseId + ", N'02', 1)");

        districtAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@outreach.test', N'District Admin')");
        schoolAAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'aadmin@outreach.test', N'Canton Principal')");
        schoolBAdminId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'badmin@outreach.test', N'Salem Principal')");
        teacherAId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@outreach.test', N'Classroom Teacher')");

        assignRole(districtAdminId, "district_admin", null);
        assignRole(schoolAAdminId, "school_admin", schoolAId);
        assignRole(schoolBAdminId, "school_admin", schoolBId);
        assignRole(teacherAId, "teacher", schoolAId);

        // Students at School A:
        // studentA1 and studentA2Sibling share a household and guardianSharedHousehold (+17345550101)
        studentA1Id = enrollStudent("CA-101", "Maya", "Sibling", "10", schoolAId);
        studentA2SiblingId = enrollStudent("CA-102", "Leo", "Sibling", "10", schoolAId);
        studentA3OptOutId = enrollStudent("CA-103", "Noor", "OptedOut", "11", schoolAId);
        studentA4RestrictedId = enrollStudent("CA-104", "Evan", "Restricted", "11", schoolAId);

        // Student at School B:
        studentB1Id = enrollStudent("SA-201", "Toby", "OtherSchool", "10", schoolBId);

        execute("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES "
                + "(" + studentA1Id + ", " + sectionAId + ", '2026-08-25', N'active'), "
                + "(" + studentB1Id + ", " + sectionBId + ", '2026-08-25', N'active')");

        long householdId = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'400 Main St', N'Canton', N'MI', N'48188')");
        guardianSharedHouseholdId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Elena', N'Sibling', N'elena.sibling@example.org', N'(734) 555-0101', N'mobile')
                """);
        execute("INSERT INTO dbo.household_members (household_id, student_id) VALUES "
                + "(" + householdId + ", " + studentA1Id + "), (" + householdId + ", " + studentA2SiblingId + ")");
        execute("INSERT INTO dbo.household_members (household_id, guardian_id) VALUES ("
                + householdId + ", " + guardianSharedHouseholdId + ")");

        execute("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority) VALUES "
                + "(" + studentA1Id + ", " + guardianSharedHouseholdId + ", N'Mother', 1, 1, 1), "
                + "(" + studentA2SiblingId + ", " + guardianSharedHouseholdId + ", N'Mother', 1, 1, 1)");

        guardianOptedOutId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Samir', N'OptedOut', N'samir.optout@example.org', N'734-555-0102', N'mobile')
                """);
        execute("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority) VALUES "
                + "(" + studentA3OptOutId + ", " + guardianOptedOutId + ", N'Father', 1, 1, 1)");

        // Custody-restricted guardian AND notifications-disabled guardian linked to studentA4RestrictedId:
        guardianCustodyRestrictedId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Restricted', N'Parent', N'restricted.custody@example.org', N'+17345550103', N'mobile')
                """);
        guardianNoNotificationsId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Silent', N'Guardian', N'silent.notify@example.org', N'+17345550104', N'mobile')
                """);
        execute("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json)
                VALUES
                    (%d, %d, N'Parent', 0, N'["no_contact","custody_restrictions"]'),
                    (%d, %d, N'Aunt', 1, N'{"receive_notifications":0}')
                """.formatted(
                studentA4RestrictedId, guardianCustodyRestrictedId,
                studentA4RestrictedId, guardianNoNotificationsId));

        guardianSchoolBId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'Blair', N'SalemParent', N'blair.salem@example.org', N'+17345550201', N'mobile')
                """);
        execute("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) VALUES "
                + "(" + studentB1Id + ", " + guardianSchoolBId + ", N'Mother', 1, 1)");
    }

    @AfterAll
    static void dropDb() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void stopSuppressesRoutineMessagesAndEmergencyNeverOverridesSmsCarrierStopWhileAllowingVoiceAndEmail()
            throws SQLException {
        OutreachStack stack = stackAt(DAYTIME);

        // Opt out Samir (+17345550102) on SMS, Voice, and Email.
        assertThat(stack.optOuts.recordOptOut(
                ds, schoolAAdminId, OutreachChannel.SMS, "(734) 555-0102",
                ContactOptOutService.SOURCE_INBOUND_STOP, "STOP").ok()).isTrue();
        assertThat(stack.optOuts.recordOptOut(
                ds, schoolAAdminId, OutreachChannel.VOICE, "734-555-0102",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "OPT_OUT").ok()).isTrue();
        assertThat(stack.optOuts.recordOptOut(
                ds, schoolAAdminId, OutreachChannel.EMAIL, "samir.optout@example.org",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "UNSUBSCRIBE").ok()).isTrue();

        // Verify record_changes audit captured actorUserId on sms_opt_outs trigger.
        assertThat(strings("SELECT CAST(actor_user_id AS NVARCHAR(20)) FROM dbo.record_changes WHERE table_name = N'sms_opt_outs'"))
                .contains(String.valueOf(schoolAAdminId));

        // 1) Standard (routine) broadcast to Grade 11 at School A (contains Noor [opted out] + Evan [custody/no-notify]):
        ServiceResult<OutreachBroadcast> routineResult = stack.broadcasts.createAndEnqueue(
                ds,
                schoolAAdminId,
                new BroadcastComposeRequest(
                        schoolAId, "11", null, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.SMS, OutreachChannel.VOICE, OutreachChannel.EMAIL),
                        "Grade 11 Newsletter", "Course selection starts Monday.", null));
        assertThat(routineResult.ok()).isTrue();

        List<OutreachDelivery> routineDeliveries =
                stack.broadcasts.listDeliveries(ds, schoolAAdminId, routineResult.value().id());
        // Custody-restricted (+17345550103) and receive_notifications=0 (+17345550104) MUST NOT appear at all!
        assertThat(routineDeliveries)
                .extracting(OutreachDelivery::destination)
                .doesNotContain("+17345550103", "restricted.custody@example.org", "+17345550104", "silent.notify@example.org");
        // All 3 channels for Samir (+17345550102 / samir.optout@example.org) are suppressed_opt_out!
        assertThat(routineDeliveries).hasSize(3);
        assertThat(routineDeliveries)
                .extracting(OutreachDelivery::status)
                .containsOnly("suppressed_opt_out");

        // 2) Emergency broadcast to Grade 11 at School A:
        //    - Voice & Email bypass opt-out -> queued!
        //    - SMS strictly respects carrier STOP (sms_stop_never_override) -> suppressed_opt_out + error_code='suppressed_carrier_stop'!
        //    - Custody-restricted and receive_notifications=0 guardians STILL excluded even on emergency!
        ServiceResult<OutreachBroadcast> emergencyResult = stack.broadcasts.createAndEnqueue(
                ds,
                schoolAAdminId,
                new BroadcastComposeRequest(
                        schoolAId, "11", null, OutreachPriority.EMERGENCY,
                        List.of(OutreachChannel.SMS, OutreachChannel.VOICE, OutreachChannel.EMAIL),
                        "Water Main Break", "Early dismissal at 12:30 PM.", null));
        assertThat(emergencyResult.ok()).isTrue();
        assertThat(emergencyResult.value().suppressedCarrierStopCount()).isEqualTo(1);

        List<OutreachDelivery> emergencyDeliveries =
                stack.broadcasts.listDeliveries(ds, schoolAAdminId, emergencyResult.value().id());
        assertThat(emergencyDeliveries).hasSize(3);
        assertThat(emergencyDeliveries)
                .extracting(OutreachDelivery::destination)
                .doesNotContain("+17345550103", "+17345550104", "restricted.custody@example.org", "silent.notify@example.org");

        OutreachDelivery smsEmergency = emergencyDeliveries.stream()
                .filter(d -> d.channel() == OutreachChannel.SMS)
                .findFirst()
                .orElseThrow();
        assertThat(smsEmergency.status()).isEqualTo("suppressed_opt_out");
        assertThat(smsEmergency.errorCode()).isEqualTo("suppressed_carrier_stop");
        assertThat(smsEmergency.auditOutcome()).isEqualTo("suppressed_carrier_stop");
        assertThat(smsEmergency.isCarrierStopSuppressed()).isTrue();

        OutreachDelivery voiceEmergency = emergencyDeliveries.stream()
                .filter(d -> d.channel() == OutreachChannel.VOICE)
                .findFirst()
                .orElseThrow();
        assertThat(voiceEmergency.status()).isEqualTo("queued");

        OutreachDelivery emailEmergency = emergencyDeliveries.stream()
                .filter(d -> d.channel() == OutreachChannel.EMAIL)
                .findFirst()
                .orElseThrow();
        assertThat(emailEmergency.status()).isEqualTo("queued");

        // Verify record_changes audit trigger recorded actorUserId on outreach_broadcasts.
        assertThat(strings("SELECT CAST(actor_user_id AS NVARCHAR(20)) FROM dbo.record_changes "
                + "WHERE table_name = N'outreach_broadcasts' AND record_id = " + emergencyResult.value().id()))
                .containsOnly(String.valueOf(schoolAAdminId));

        // Clean up opt-outs for subsequent tests by revoking them.
        assertThat(stack.optOuts.processInboundSmsKeyword(ds, "+17345550102", "START")).isTrue();
        assertThat(stack.optOuts.revokeOptOut(
                ds, schoolAAdminId, OutreachChannel.VOICE, "+17345550102",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "START").ok()).isTrue();
        assertThat(stack.optOuts.revokeOptOut(
                ds, schoolAAdminId, OutreachChannel.EMAIL, "samir.optout@example.org",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "START").ok()).isTrue();
    }

    @Test
    void quietHoursSuppressNonEmergencySmsAndVoiceWhileAllowingEmailAndEmergencyCalls() {
        OutreachStack nightStack = stackAt(QUIET_NIGHT);

        // Non-emergency broadcast at 22:15 America/Detroit: SMS and Voice suppressed_quiet_hours; Email queued!
        BroadcastPreview nightPreview = nightStack.broadcasts.preview(
                ds,
                schoolAAdminId,
                new BroadcastComposeRequest(
                        schoolAId, null, sectionAId, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.SMS, OutreachChannel.VOICE, OutreachChannel.EMAIL),
                        "Nightly Reminder", "Bring permission slips.", null));
        assertThat(nightPreview.matchedStudents()).isEqualTo(1);
        assertThat(nightPreview.totalQueued()).isEqualTo(1); // email only
        assertThat(nightPreview.totalSuppressedQuietHours()).isEqualTo(2); // sms + voice

        ServiceResult<OutreachBroadcast> nightRoutine = nightStack.broadcasts.createAndEnqueue(
                ds,
                schoolAAdminId,
                new BroadcastComposeRequest(
                        schoolAId, null, sectionAId, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.SMS, OutreachChannel.VOICE, OutreachChannel.EMAIL),
                        "Nightly Reminder", "Bring permission slips.", null));
        assertThat(nightRoutine.ok()).isTrue();

        List<OutreachDelivery> nightDeliveries =
                nightStack.broadcasts.listDeliveries(ds, schoolAAdminId, nightRoutine.value().id());
        assertThat(nightDeliveries)
                .filteredOn(d -> d.channel().isPhoneChannel())
                .extracting(OutreachDelivery::status)
                .containsOnly("suppressed_quiet_hours");
        assertThat(nightDeliveries)
                .filteredOn(d -> d.channel() == OutreachChannel.EMAIL)
                .extracting(OutreachDelivery::status)
                .containsOnly("queued");

        // Emergency broadcast at 22:15 America/Detroit bypasses quiet hours for all channels!
        ServiceResult<OutreachBroadcast> nightEmergency = nightStack.broadcasts.createAndEnqueue(
                ds,
                schoolAAdminId,
                new BroadcastComposeRequest(
                        schoolAId, null, sectionAId, OutreachPriority.EMERGENCY,
                        List.of(OutreachChannel.SMS, OutreachChannel.VOICE),
                        "Snow Closure", "Schools closed tomorrow due to ice storm.", null));
        assertThat(nightEmergency.ok()).isTrue();
        assertThat(nightStack.broadcasts.listDeliveries(ds, schoolAAdminId, nightEmergency.value().id()))
                .extracting(OutreachDelivery::status)
                .containsOnly("queued");
    }

    @Test
    void schoolScopedAdminCannotPreviewBroadcastCalloutOrReadAcrossSchools() {
        OutreachStack stack = stackAt(DAYTIME);

        // School A admin targeting School B -> denied!
        assertThatThrownBy(() -> stack.broadcasts.preview(
                ds,
                schoolAAdminId,
                new BroadcastComposeRequest(
                        schoolBId, null, null, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.EMAIL), "Cross-school attempt", "Blocked", null)))
                .isInstanceOf(OutreachAccessDeniedException.class);

        // School A admin targeting District-Wide (schoolId = null) -> denied!
        assertThatThrownBy(() -> stack.broadcasts.createAndEnqueue(
                ds,
                schoolAAdminId,
                new BroadcastComposeRequest(
                        null, null, null, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.EMAIL), "District blast attempt", "Blocked", null)))
                .isInstanceOf(OutreachAccessDeniedException.class);

        // School A admin targeting a section belonging to School B -> denied!
        assertThatThrownBy(() -> stack.broadcasts.preview(
                ds,
                schoolAAdminId,
                new BroadcastComposeRequest(
                        null, null, sectionBId, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.EMAIL), "Cross-school section attempt", "Blocked", null)))
                .isInstanceOf(OutreachAccessDeniedException.class);

        // School A admin triggering attendance callout for School B -> denied!
        assertThatThrownBy(() -> stack.callouts.triggerCallout(
                ds, schoolAAdminId, new AttendanceCalloutRequest(schoolBId, CALLOUT_DATE, List.of(OutreachChannel.VOICE))))
                .isInstanceOf(OutreachAccessDeniedException.class);

        // Classroom teacher lacking outreach.use -> denied!
        assertThatThrownBy(() -> stack.broadcasts.listBroadcasts(ds, teacherAId, schoolAId, 10))
                .isInstanceOf(OutreachAccessDeniedException.class);

        // School B admin creates a broadcast at School B; School A admin cannot open it or see it in listBroadcasts!
        ServiceResult<OutreachBroadcast> schoolBBroadcast = stack.broadcasts.createAndEnqueue(
                ds,
                schoolBAdminId,
                new BroadcastComposeRequest(
                        schoolBId, null, null, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.EMAIL), "Salem High Update", "Go Rocks!", null));
        assertThat(schoolBBroadcast.ok()).isTrue();

        assertThat(stack.broadcasts.listBroadcasts(ds, schoolAAdminId, null, 50))
                .extracting(OutreachBroadcast::id)
                .doesNotContain(schoolBBroadcast.value().id());
        assertThatThrownBy(() -> stack.broadcasts.findBroadcast(ds, schoolAAdminId, schoolBBroadcast.value().id()))
                .isInstanceOf(OutreachAccessDeniedException.class);

        // District admin CAN view both schools and broadcast district-wide!
        ServiceResult<OutreachBroadcast> districtWide = stack.broadcasts.createAndEnqueue(
                ds,
                districtAdminId,
                new BroadcastComposeRequest(
                        null, "10", null, OutreachPriority.ROUTINE,
                        List.of(OutreachChannel.EMAIL), "District Grade 10 Info", "PSAT date announced.", null));
        assertThat(districtWide.ok()).isTrue();
        List<OutreachDelivery> districtDeliveries =
                stack.broadcasts.listDeliveries(ds, districtAdminId, districtWide.value().id());
        // Siblings Maya + Leo deduplicate to 1 email (elena.sibling@example.org) + School B Toby (blair.salem@example.org) = 2!
        assertThat(districtDeliveries)
                .extracting(OutreachDelivery::destination)
                .containsExactlyInAnyOrder("elena.sibling@example.org", "blair.salem@example.org");
    }

    @Test
    void attendanceCalloutDeduplicatesHouseholdSiblingsSkipsOptedOutPhonesAndExcludesCustodyRestrictedGuardians()
            throws SQLException {
        OutreachStack stack = stackAt(DAYTIME);

        // Seed daily_attendances for CALLOUT_DATE at School A:
        // - studentA1 & studentA2Sibling: BOTH absent_unexcused (share household & guardian phone +17345550101)
        // - studentA3OptOut: absent_unexcused (guardian phone +17345550102 opted out of SMS only!)
        // - studentA4Restricted: absent_unexcused (guardians are custody-restricted and receive_notifications=0)
        // - studentB1: absent_unexcused at School B (must not appear in School A's callout!)
        execute("""
                INSERT INTO dbo.daily_attendances
                    (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio)
                VALUES
                    (%d, %d, '%s', N'absent_unexcused', 0, 360, 0.0000),
                    (%d, %d, '%s', N'absent_unexcused', 0, 360, 0.0000),
                    (%d, %d, '%s', N'absent_unexcused', 0, 360, 0.0000),
                    (%d, %d, '%s', N'absent_unexcused', 0, 360, 0.0000),
                    (%d, %d, '%s', N'absent_unexcused', 0, 360, 0.0000)
                """.formatted(
                studentA1Id, schoolAId, CALLOUT_DATE,
                studentA2SiblingId, schoolAId, CALLOUT_DATE,
                studentA3OptOutId, schoolAId, CALLOUT_DATE,
                studentA4RestrictedId, schoolAId, CALLOUT_DATE,
                studentB1Id, schoolBId, CALLOUT_DATE));

        // Opt out +17345550102 from SMS (leaving Voice active).
        stack.optOuts.recordOptOut(
                ds, schoolAAdminId, OutreachChannel.SMS, "+17345550102",
                ContactOptOutService.SOURCE_INBOUND_STOP, "STOP");

        // Also save an attendance_callout_rules row for School A.
        ServiceResult<AttendanceCalloutRule> ruleRes = stack.callouts.saveRule(
                ds, schoolAAdminId, schoolAId, "Morning Unexcused Callout",
                LocalTime.of(9, 45), List.of("A"), List.of(OutreachChannel.VOICE, OutreachChannel.SMS), true);
        assertThat(ruleRes.ok()).isTrue();
        assertThat(stack.callouts.listRules(ds, schoolAAdminId, schoolAId))
                .extracting(AttendanceCalloutRule::name)
                .contains("Morning Unexcused Callout");

        ServiceResult<AttendanceCalloutRun> runRes = stack.callouts.triggerCallout(
                ds,
                schoolAAdminId,
                new AttendanceCalloutRequest(
                        schoolAId, CALLOUT_DATE,
                        List.of(OutreachChannel.VOICE, OutreachChannel.SMS),
                        ruleRes.value().id(), null));
        assertThat(runRes.ok()).isTrue();
        AttendanceCalloutRun run = runRes.value();

        // 4 absent students at School A; 2 restricted guardians excluded;
        // Elena (+17345550101): 1 voice queued + 1 SMS queued (deduplicated across 2 absent siblings!)
        // Samir (+17345550102): 1 voice queued + 1 SMS suppressed_opt_out!
        assertThat(run.unexcusedStudentCount()).isEqualTo(4);
        assertThat(run.excludedRestrictedCount()).isEqualTo(2);
        assertThat(run.queuedCount()).isEqualTo(3);
        assertThat(run.suppressedOptOutCount()).isEqualTo(1);

        List<OutreachDelivery> deliveries =
                stack.broadcasts.listDeliveries(ds, schoolAAdminId, run.broadcastId());
        assertThat(deliveries).hasSize(4);

        // Shared sibling household phone +17345550101 appears ONCE for voice and ONCE for sms (never twice!).
        assertThat(deliveries)
                .filteredOn(d -> "+17345550101".equals(d.destination()))
                .extracting(OutreachDelivery::channel)
                .containsExactlyInAnyOrder(OutreachChannel.VOICE, OutreachChannel.SMS);

        // Opted-out SMS for +17345550102 is suppressed_opt_out while Voice is queued.
        assertThat(deliveries)
                .filteredOn(d -> "+17345550102".equals(d.destination()) && d.channel() == OutreachChannel.SMS)
                .singleElement()
                .satisfies(d -> assertThat(d.status()).isEqualTo("suppressed_opt_out"));
        assertThat(deliveries)
                .filteredOn(d -> "+17345550102".equals(d.destination()) && d.channel() == OutreachChannel.VOICE)
                .singleElement()
                .satisfies(d -> assertThat(d.status()).isEqualTo("queued"));

        // Restricted & School B phones never contacted.
        assertThat(deliveries)
                .extracting(OutreachDelivery::destination)
                .doesNotContain("+17345550103", "+17345550104", "+17345550201");

        assertThat(stack.callouts.listCalloutRuns(ds, schoolAAdminId, schoolAId, 10))
                .extracting(AttendanceCalloutRun::broadcastId)
                .contains(run.broadcastId());

        assertThat(stack.optOuts.processInboundSmsKeyword(ds, "+17345550102", "START")).isTrue();
    }

    // ---- M5-4 audit hardening ----------------------------------------------------------------------------

    @Test
    void aBareUseClerkCanRecordButNotLiftAnOptOutAndNobodyOnStaffCanLiftACarrierStop() throws SQLException {
        OutreachStack stack = stackAt(DAYTIME);
        long school = newSchool("Stop Guard High");
        newFamily(school, "STP-1", "+17345550401", null);
        newFamily(school, "STP-2", "+17345550402", null);
        long clerk = newUser("clerk-stop@outreach.test", "attendance_clerk", school);
        long admin = newUser("admin-stop@outreach.test", "school_admin", school);

        // The clerk is a working outreach user: they may record an opt-out...
        assertThat(stack.access.useScope(ds, clerk).allowsSchool(school)).isTrue();
        assertThat(stack.optOuts.recordOptOut(ds, clerk, OutreachChannel.SMS, "+17345550401",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "STOP").ok()).isTrue();
        // ...but not lift one, even one a clerk recorded.
        assertThatThrownBy(() -> stack.optOuts.revokeOptOut(ds, clerk, OutreachChannel.SMS, "+17345550401",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "START"))
                .isInstanceOf(OutreachAccessDeniedException.class);
        assertThat(optOutState("+17345550401")).isEqualTo("1|staff_override");
        // A manager can lift a staff-recorded opt-out.
        assertThat(stack.optOuts.revokeOptOut(ds, admin, OutreachChannel.SMS, "+17345550401",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "START").ok()).isTrue();
        assertThat(optOutState("+17345550401")).isEqualTo("0|staff_override");

        // A subscriber's carrier STOP cannot be lifted by staff: not a school manager, not a district admin,
        // and passing source=inbound_start does not get round it.
        assertThat(stack.optOuts.processInboundSmsKeyword(ds, "+17345550402", "STOP")).isTrue();
        assertThat(optOutState("+17345550402")).isEqualTo("1|inbound_stop");
        for (long actor : new long[] {admin, districtAdminId}) {
            assertThatThrownBy(() -> stack.optOuts.revokeOptOut(ds, actor, OutreachChannel.SMS, "+17345550402",
                    ContactOptOutService.SOURCE_INBOUND_START, "START"))
                    .isInstanceOf(OutreachAccessDeniedException.class)
                    .hasMessageContaining("START");
        }
        assertThat(optOutState("+17345550402")).isEqualTo("1|inbound_stop");

        // Recording the same number again as staff must not relabel the STOP as a staff row.
        assertThat(stack.optOuts.recordOptOut(ds, admin, OutreachChannel.SMS, "+17345550402",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "OPT_OUT").ok()).isTrue();
        assertThat(optOutState("+17345550402")).isEqualTo("1|inbound_stop");
        assertThatThrownBy(() -> stack.optOuts.revokeOptOut(ds, admin, OutreachChannel.SMS, "+17345550402",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "START"))
                .isInstanceOf(OutreachAccessDeniedException.class);

        // Only the subscriber replying START lifts it.
        assertThat(stack.optOuts.processInboundSmsKeyword(ds, "+17345550402", "START")).isTrue();
        assertThat(optOutState("+17345550402")).isEqualTo("0|inbound_start");
    }

    @Test
    void theOptOutLedgerIsLimitedToContactsOfFamiliesInTheActorsSchools() throws SQLException {
        OutreachStack stack = stackAt(DAYTIME);
        long schoolOne = newSchool("Ledger One High");
        long schoolTwo = newSchool("Ledger Two High");
        newFamily(schoolOne, "LDG-1", "+17345550411", null);
        newFamily(schoolTwo, "LDG-2", "+17345550412", null);
        long adminOne = newUser("admin-ledger1@outreach.test", "school_admin", schoolOne);
        long adminTwo = newUser("admin-ledger2@outreach.test", "school_admin", schoolTwo);
        stack.optOuts.recordOptOut(ds, districtAdminId, OutreachChannel.SMS, "+17345550411",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "STOP");
        stack.optOuts.recordOptOut(ds, districtAdminId, OutreachChannel.SMS, "+17345550412",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "STOP");
        stack.optOuts.recordOptOut(ds, districtAdminId, OutreachChannel.EMAIL, "ldg-1@example.org",
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "UNSUBSCRIBE");
        // A number no guardian of theirs uses is never shown to a school-scoped actor.
        stack.optOuts.recordOptOut(ds, districtAdminId, OutreachChannel.SMS, "+17345559999",
                ContactOptOutService.SOURCE_INBOUND_STOP, "STOP");
        // An address too long to store as-is is kept as a hash; it must still read back as the address for the
        // school that owns it and for the district, and stay invisible to the other school.
        String longEmail = "very.long.guardian.address.ledger@example.org";
        long longEmailStudent = enrollStudent("LDG-3", "Kid", "LongMail", "07", schoolTwo);
        long longEmailGuardian = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Long', N'Mail', N'" + longEmail + "', N'+17345550413')");
        execute("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                + "VALUES (" + longEmailStudent + ", " + longEmailGuardian + ", N'Parent', 1, 1)");
        stack.optOuts.recordOptOut(ds, districtAdminId, OutreachChannel.EMAIL, longEmail,
                ContactOptOutService.SOURCE_STAFF_OVERRIDE, "UNSUBSCRIBE");
        assertThat(strings("SELECT phone_e164 FROM dbo.sms_opt_outs WHERE phone_e164 LIKE N'email#%'"))
                .as("the long address is stored hashed").isNotEmpty();

        SchoolScope scopeOne = stack.access.useScope(ds, adminOne);
        SchoolScope scopeTwo = stack.access.useScope(ds, adminTwo);
        SchoolScope district = stack.access.useScope(ds, districtAdminId);
        assertThat(district.allowsDistrictWide()).isTrue();

        assertThat(stack.optOuts.listOptOuts(ds, scopeOne, false, 100))
                .extracting(ContactOptOutEntry::destination)
                .contains("+17345550411", "ldg-1@example.org")
                .doesNotContain("+17345550412", "+17345559999");
        assertThat(stack.optOuts.listOptOuts(ds, scopeOne, false, 500))
                .extracting(ContactOptOutEntry::destination)
                .doesNotContain(longEmail);
        assertThat(stack.optOuts.listOptOuts(ds, scopeTwo, false, 100))
                .extracting(ContactOptOutEntry::destination)
                .contains("+17345550412", longEmail)
                .doesNotContain("+17345550411", "ldg-1@example.org", "+17345559999");
        assertThat(stack.optOuts.listOptOuts(ds, district, false, 100))
                .extracting(ContactOptOutEntry::destination)
                .contains("+17345550411", "+17345550412", "+17345559999", longEmail);
        // The scope filter runs before the row cap, so other schools' newer rows cannot push a school's own out.
        assertThat(stack.optOuts.listOptOuts(ds, scopeOne, false, 1)).hasSize(1);
        assertThat(stack.optOuts.listOptOuts(ds, SchoolScope.NONE, false, 100)).isEmpty();
    }

    @Test
    void emergencyBroadcastsNeedManageOrDistrictAndDistrictWideNeedsDistrictAtNoSchool() throws SQLException {
        OutreachStack stack = stackAt(DAYTIME);
        long school = newSchool("Emergency Gate High");
        newFamily(school, "EMG-1", "+17345550421", null);
        long clerk = newUser("clerk-emg@outreach.test", "attendance_clerk", school);
        long admin = newUser("admin-emg@outreach.test", "school_admin", school);
        BroadcastComposeRequest routine = new BroadcastComposeRequest(school, null, null,
                OutreachPriority.ROUTINE, List.of(OutreachChannel.EMAIL), "Picture day", "Retakes Friday.", null);
        BroadcastComposeRequest emergency = new BroadcastComposeRequest(school, null, null,
                OutreachPriority.EMERGENCY, List.of(OutreachChannel.EMAIL), "Lockdown", "Stay inside.", null);

        assertThat(stack.broadcasts.createAndEnqueue(ds, clerk, routine).ok()).isTrue();
        assertThatThrownBy(() -> stack.broadcasts.preview(ds, clerk, emergency))
                .isInstanceOf(OutreachAccessDeniedException.class);
        assertThatThrownBy(() -> stack.broadcasts.createAndEnqueue(ds, clerk, emergency))
                .isInstanceOf(OutreachAccessDeniedException.class);
        assertThat(stack.broadcasts.createAndEnqueue(ds, admin, emergency).ok()).isTrue();

        // A school-scoped manager cannot send an emergency to another school.
        BroadcastComposeRequest otherSchool = new BroadcastComposeRequest(schoolAId, null, null,
                OutreachPriority.EMERGENCY, List.of(OutreachChannel.EMAIL), "Lockdown", "Stay inside.", null);
        assertThatThrownBy(() -> stack.broadcasts.createAndEnqueue(ds, admin, otherSchool))
                .isInstanceOf(OutreachAccessDeniedException.class);

        // District-wide ("no school") needs outreach.district on an assignment that itself has no school.
        long districtRoleAtOneSchool = newUser("dist-at-school@outreach.test", "district_admin", school);
        SchoolScope scopedDistrict = stack.access.useScope(ds, districtRoleAtOneSchool);
        assertThat(scopedDistrict.allowsDistrictWide()).isFalse();
        assertThat(scopedDistrict.allowsSchool(school)).isTrue();
        assertThat(scopedDistrict.allowsSchool(schoolBId)).isFalse();
        assertThat(stack.access.manageScope(ds, districtRoleAtOneSchool).allowsDistrictWide()).isFalse();

        long clerkEverywhere = newUser("clerk-everywhere@outreach.test", "attendance_clerk", null);
        SchoolScope everywhere = stack.access.useScope(ds, clerkEverywhere);
        assertThat(everywhere.allowsDistrictWide()).isFalse();
        assertThat(everywhere.allowsSchool(schoolAId)).isTrue();
        assertThat(everywhere.allowsSchool(school)).isTrue();
        assertThat(stack.access.manageScope(ds, clerkEverywhere).isNone()).isTrue();

        assertThat(stack.access.useScope(ds, districtAdminId).allowsDistrictWide()).isTrue();
        assertThat(stack.access.manageScope(ds, districtAdminId).allowsDistrictWide()).isTrue();
    }

    @Test
    void unreadableFlagsFailClosedTextsGoToMobileOnlyAndARepeatCalloutIsRefused() throws SQLException {
        OutreachStack stack = stackAt(DAYTIME);
        long school = newSchool("Hardening High");
        newFamily(school, "HRD-1", "+17345550431", "[{\"x\":1}]");
        long[] healthy = newFamily(school, "HRD-2", "+17345550432", "[]");
        // A guardian who has only a home landline and a work line: voice may dial them, texts may not.
        long landlineStudent = enrollStudent("HRD-3", "Lena", "Landline", "07", school);
        long landlineGuardian = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_home, phone_work, preferred_phone_kind)
                VALUES (N'Lou', N'Landline', N'hrd-3@example.org', N'734-555-0433', N'734-555-0434', N'home')
                """);
        execute("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                + "VALUES (" + landlineStudent + ", " + landlineGuardian + ", N'Parent', 1, 1)");
        long admin = newUser("admin-hrd@outreach.test", "school_admin", school);

        // Unreadable flags fail closed: that guardian is never contacted and is counted as restricted.
        BroadcastPreview preview = stack.broadcasts.preview(ds, admin, new BroadcastComposeRequest(school, null, null,
                OutreachPriority.ROUTINE, List.of(OutreachChannel.SMS, OutreachChannel.VOICE),
                "Hardening", "Hello.", null));
        assertThat(OutreachComplianceGuard.hasMalformedFlags("[{\"x\":1}]")).isTrue();
        assertThat(OutreachComplianceGuard.hasMalformedFlags("[\"pickup_allowed\"]")).isFalse();
        assertThat(preview.excludedRestrictedGuardians()).isEqualTo(1);

        OutreachBroadcast created = stack.broadcasts.createAndEnqueue(ds, admin, new BroadcastComposeRequest(
                school, null, null, OutreachPriority.ROUTINE, List.of(OutreachChannel.SMS, OutreachChannel.VOICE),
                "Hardening", "Hello.", null)).value();
        List<OutreachDelivery> rows = stack.broadcasts.listDeliveries(ds, admin, created.id());
        assertThat(rows).extracting(OutreachDelivery::destination).doesNotContain("+17345550431");
        // SMS only to the mobile number; the landline guardian is reached by voice (their preferred home line).
        assertThat(rows).filteredOn(d -> d.channel() == OutreachChannel.SMS)
                .extracting(OutreachDelivery::destination).containsExactly("+17345550432");
        assertThat(rows).filteredOn(d -> d.channel() == OutreachChannel.VOICE)
                .extracting(OutreachDelivery::destination)
                .containsExactlyInAnyOrder("+17345550432", "+17345550433");

        // Repeat attendance callout for the same school and date: the second is refused, not sent.
        LocalDate date = LocalDate.of(2026, 9, 15);
        execute("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, "
                + "minutes_present, minutes_scheduled, attendance_ratio) VALUES (" + healthy[0] + ", " + school
                + ", '" + date + "', N'absent_unexcused', 0, 360, 0.0000)");
        AttendanceCalloutRequest request = new AttendanceCalloutRequest(school, date, List.of(OutreachChannel.VOICE));
        ServiceResult<AttendanceCalloutRun> first = stack.callouts.triggerCallout(ds, admin, request);
        assertThat(first.ok()).isTrue();
        assertThat(first.value().queuedCount()).isEqualTo(1);
        ServiceResult<AttendanceCalloutRun> second = stack.callouts.triggerCallout(ds, admin, request);
        assertThat(second.ok()).isFalse();
        assertThat(second.problems().get(0).message()).contains("already");
        assertThat(longs("SELECT COUNT(*) FROM dbo.outreach_broadcasts WHERE priority = N'attendance' "
                + "AND school_id = " + school)).containsExactly(1L);
        // A different date is a different run.
        assertThat(stack.callouts.triggerCallout(ds, admin,
                new AttendanceCalloutRequest(school, date.plusDays(1), List.of(OutreachChannel.VOICE))).ok()).isTrue();
        // A landline-only guardian gets no attendance text.
        execute("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, "
                + "minutes_present, minutes_scheduled, attendance_ratio) VALUES (" + landlineStudent + ", " + school
                + ", '" + date.plusDays(2) + "', N'absent_unexcused', 0, 360, 0.0000)");
        ServiceResult<AttendanceCalloutRun> textOnly = stack.callouts.triggerCallout(ds, admin,
                new AttendanceCalloutRequest(school, date.plusDays(2), List.of(OutreachChannel.SMS)));
        assertThat(textOnly.ok()).isTrue();
        assertThat(stack.broadcasts.listDeliveries(ds, admin, textOnly.value().broadcastId())).isEmpty();
    }

    @Test
    void aCalloutThatOnlyEverSuppressedRowsDoesNotBlockTheRealRunForThatSchoolAndDate() throws SQLException {
        long school = newSchool("Quiet Callout High");
        long[] family = newFamily(school, "QCH-1", "+17345550441", null);
        long admin = newUser("admin-qch@outreach.test", "school_admin", school);
        LocalDate date = LocalDate.of(2026, 9, 16);
        execute("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, "
                + "minutes_present, minutes_scheduled, attendance_ratio) VALUES (" + family[0] + ", " + school
                + ", '" + date + "', N'absent_unexcused', 0, 360, 0.0000)");
        AttendanceCalloutRequest request = new AttendanceCalloutRequest(school, date, List.of(OutreachChannel.VOICE));

        // Run at night: every call is held back by quiet hours, so nobody was called.
        ServiceResult<AttendanceCalloutRun> night = stackAt(QUIET_NIGHT).callouts.triggerCallout(ds, admin, request);
        assertThat(night.ok()).isTrue();
        assertThat(night.value().queuedCount()).isZero();
        // The daytime run for the same school and date is therefore not a duplicate.
        ServiceResult<AttendanceCalloutRun> day = stackAt(DAYTIME).callouts.triggerCallout(ds, admin, request);
        assertThat(day.ok()).isTrue();
        assertThat(day.value().queuedCount()).isEqualTo(1);
        // And now it is.
        assertThat(stackAt(DAYTIME).callouts.triggerCallout(ds, admin, request).ok()).isFalse();
    }

    private static long newSchool(String name) {
        try {
            return insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'" + name + "')");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long newUser(String email, String roleKey, Long schoolId) {
        try {
            long id = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')");
            assignRole(id, roleKey, schoolId);
            return id;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns {studentId, guardianId, studentGuardianId}; grade 07 keeps these out of other tests' audiences. */
    private static long[] newFamily(long school, String sisId, String mobile, String flagsJson) {
        try {
            long student = enrollStudent(sisId, "Kid" + sisId, "Family", "07", school);
            long guardian = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, "
                    + "preferred_phone_kind) VALUES (N'Parent', N'" + sisId + "', N'" + sisId.toLowerCase()
                    + "@example.org', N'" + mobile + "', N'mobile')");
            long link = insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, "
                    + "educational_rights, lives_with" + (flagsJson == null ? "" : ", flags_json") + ") VALUES ("
                    + student + ", " + guardian + ", N'Parent', 1, 1"
                    + (flagsJson == null ? "" : ", N'" + flagsJson + "'") + ")");
            return new long[] {student, guardian, link};
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String optOutState(String key) throws SQLException {
        List<String> rows = strings("SELECT CAST(opted_out AS NVARCHAR(1)) + N'|' + source "
                + "FROM dbo.sms_opt_outs WHERE phone_e164 = N'" + key + "'");
        return rows.isEmpty() ? "absent" : rows.get(0);
    }

    private static List<Long> longs(String sql) throws SQLException {
        return strings(sql).stream().map(Long::valueOf).toList();
    }

    private record OutreachStack(
            ContactOptOutService optOuts,
            OutreachComplianceGuard guard,
            OutreachAccessService access,
            OutreachBroadcastService broadcasts,
            AttendanceCalloutService callouts) {}

    private static OutreachStack stackAt(Instant fixedInstant) {
        OutreachSettings settings = new OutreachSettings(
                Clock.fixed(fixedInstant, DETROIT),
                DETROIT,
                LocalTime.of(21, 0),
                LocalTime.of(7, 0));
        OutreachAccessService access = new OutreachAccessService(new StudentScopeService());
        ContactOptOutService optOuts = new ContactOptOutService(access);
        OutreachComplianceGuard guard = new OutreachComplianceGuard(optOuts, settings);
        return new OutreachStack(
                optOuts,
                guard,
                access,
                new OutreachBroadcastService(access, guard),
                new AttendanceCalloutService(access, guard));
    }

    private static long enrollStudent(String sisId, String first, String last, String grade, long schoolId)
            throws SQLException {
        long studentId = insert("""
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'active')
                """.formatted(schoolId, sisId, first, last, grade));
        execute("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status)
                VALUES (%d, %d, %d, N'%s', 1, N'home', 1.00, '2026-08-25', N'active')
                """.formatted(studentId, schoolId, schoolYearId, grade));
        return studentId;
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + (schoolId == null ? "NULL" : schoolId)
                + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static List<String> strings(String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                rows.add(rs.getString(1));
            }
        }
        return rows;
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
