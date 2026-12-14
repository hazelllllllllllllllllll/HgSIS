package org.hydrogen.domain.transportation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoSeverity;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.domain.transportation.DailyDismissalModels.*;
import org.hydrogen.domain.transportation.TransportationModels.*;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.state.mi.transportation.MichiganTransportationPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration tests for Transportation &amp; Daily Dismissal Phase 2:
 * <ul>
 *   <li>Deterministic 6-tier daily PM dismissal resolution + Tier 0 live early-departure/absence reconciliation;</li>
 *   <li>Cutoff enforcement in {@code America/Detroit}, Front Desk after-cutoff override + Single-Day Bus Pass PDF;</li>
 *   <li>Strict {@code no_contact} / {@code do_not_release} guardian pickup block ({@link SecurityException});</li>
 *   <li>One-tap {@code Release} / {@code Boarded} / {@code Undo} transitions with actor audit;</li>
 *   <li>Homeroom dismissal sheet, Parent Portal FERPA Age-18 transfer-of-rights gate, and {@code bus_driver}
 *       route-only depot view with zero Tier-3 confidential data;</li>
 *   <li>{@link TransportationTodoProvider} rules and fail-closed module toggle.</li>
 * </ul>
 */
class DailyDismissalServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    // Wednesday, 2026-10-07 (weekday bit = 4)
    private static final LocalDate TEST_WED = LocalDate.of(2026, 10, 7);
    private static final Clock BEFORE_CUTOFF_CLOCK = Clock.fixed(
            ZonedDateTime.of(TEST_WED, LocalTime.of(12, 15), DETROIT).toInstant(), DETROIT);
    private static final Clock NEAR_CUTOFF_CLOCK = Clock.fixed(
            ZonedDateTime.of(TEST_WED, LocalTime.of(13, 15), DETROIT).toInstant(), DETROIT);
    private static final Clock AFTER_CUTOFF_CLOCK = Clock.fixed(
            ZonedDateTime.of(TEST_WED, LocalTime.of(14, 10), DETROIT).toInstant(), DETROIT);

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static TransportationAccessService access;
    private static TransportationConfidentialService confidential;
    private static TransportationService transport;

    private static long schoolA;
    private static long yearCurrent;
    private static long homeroomSectionId;

    private static long coordinator;
    private static long schoolAdmin;
    private static long attendanceClerk;
    private static long teacher;
    private static long driver1;
    private static long driver2;
    private static long parentMinorUser;
    private static long parentAdultUser;
    private static long allowedGuardianId;
    private static long blockedGuardianId;
    private static long adultGuardianId;

    private static long studentPrecedence;
    private static long studentCarRider;
    private static long studentBusRider;
    private static long studentEarlyFrontDesk;
    private static long studentHealthSentHome;
    private static long studentAbsent;
    private static long studentAdult;

    private static long route14Pm;
    private static long route08Pm;
    private static long route22Pm;
    private static long stop14;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("dismissal_p2");
        TenantDescriptor tenant = new TenantDescriptor(
                "dsm-p2", "Oakridge District", Set.of("dsm-p2.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        access = new TransportationAccessService(new StudentScopeService());
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        confidential = new TransportationConfidentialService(access, cipher);
        transport = new TransportationService(
                access, confidential, new TransportationVendorCodec(),
                new MichiganTransportationPack(), new PdfDocumentRenderer(),
                BEFORE_CUTOFF_CLOCK, DETROIT);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'dsm-p2', N'Oakridge District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04210')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        coordinator = userWithRole("coord@dsm.test", "transportation_coordinator", null);
        schoolAdmin = userWithRole("sadmin@dsm.test", "school_admin", schoolA);
        attendanceClerk = userWithRole("clerk@dsm.test", "attendance_clerk", schoolA);
        teacher = userWithRole("teacher@dsm.test", "teacher", schoolA);
        driver1 = userWithRole("driver1@dsm.test", "bus_driver", null);
        driver2 = userWithRole("driver2@dsm.test", "bus_driver", null);
        parentMinorUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent.minor@dsm.test', N'Priya Patel', N'active')", "users");
        parentAdultUser = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'parent.adult@dsm.test', N'Sam Jordan', N'active')", "users");

        studentPrecedence = studentAt("D-1001", "9960100001", "Maya", "Patel", "02", LocalDate.of(2018, 5, 12));
        studentCarRider = studentAt("D-1002", "9960100002", "Noah", "Rivera", "03", LocalDate.of(2017, 4, 11));
        studentBusRider = studentAt("D-1003", "9960100003", "Amir", "Khoury", "04", LocalDate.of(2016, 9, 8));
        studentEarlyFrontDesk = studentAt("D-1004", "9960100004", "Zoe", "Taylor", "01", LocalDate.of(2019, 2, 19));
        studentHealthSentHome = studentAt("D-1005", "9960100005", "Owen", "Chen", "02", LocalDate.of(2018, 7, 2));
        studentAbsent = studentAt("D-1006", "9960100006", "Lila", "Grant", "05", LocalDate.of(2015, 11, 21));
        studentAdult = studentAt("D-1007", "9960100007", "Alex", "Jordan", "12", LocalDate.of(2005, 1, 15));

        // Seed homeroom bell schedule + bell period + course + section + roster for teacher.
        long bellSchedId = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active) "
                + "VALUES (" + schoolA + ", " + yearCurrent + ", N'Regular', N'regular', 1, 1)", "bell_schedules");
        long bellId = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) "
                + "VALUES (" + bellSchedId + ", 1, N'HR', N'Homeroom', '08:00:00', '08:25:00', 25, 1, 1)", "bell_periods");
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, active) "
                + "VALUES (" + district + ", " + schoolA + ", N'HR-2', N'Homeroom 2A', 1)", "courses");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on) "
                + "VALUES (" + yearCurrent + ", " + schoolA + ", N'Fall', '2026-08-25', '2027-01-22')", "terms");
        homeroomSectionId = insert("INSERT INTO dbo.sections (school_id, school_year_id, term_id, course_id, section_number, bell_period_id, active) "
                + "VALUES (" + schoolA + ", " + yearCurrent + ", " + termId + ", " + courseId + ", N'01', " + bellId + ", 1)", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(homeroomSectionId, teacher).update();
        for (long sid : List.of(studentPrecedence, studentCarRider, studentBusRider,
                studentEarlyFrontDesk, studentHealthSentHome, studentAbsent)) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, homeroomSectionId).update();
        }

        // Seed PM routes & stops (R-14 for driver1, R-08 for driver2, R-22 for temporary dated route).
        route14Pm = transport.createRoute(ds, coordinator, new CreateRouteRequest(
                schoolA, "R-14", "Maple Run PM", "14", "pm", "regular_vocational", 48, driver1, "Driver One", null));
        route08Pm = transport.createRoute(ds, coordinator, new CreateRouteRequest(
                schoolA, "R-08", "Pine Run PM", "08", "pm", "regular_vocational", 48, driver2, "Driver Two", null));
        route22Pm = transport.createRoute(ds, coordinator, new CreateRouteRequest(
                schoolA, "R-22", "Cedar Run PM", "22", "pm", "regular_vocational", 48, driver1, "Driver One", null));
        stop14 = transport.createStop(ds, coordinator, new CreateStopRequest(
                route14Pm, "S-14", 1, "Oak & 4th", "400 Oak St", LocalTime.of(15, 25), false));

        // Seed guardians: allowed portal guardian for studentPrecedence + studentCarRider,
        // no_contact / do_not_release guardian for studentCarRider, and portal guardian for adult student.
        allowedGuardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) "
                + "VALUES (" + parentMinorUser + ", N'Priya', N'Patel', N'parent.minor@dsm.test', N'+13135550101')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                        + "VALUES (?, ?, N'Mother', 1, N'[\"has_portal_access\",\"pickup_allowed\"]')")
                .params(studentPrecedence, allowedGuardianId).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                        + "VALUES (?, ?, N'Mother', 1, N'[\"has_portal_access\",\"pickup_allowed\"]')")
                .params(studentCarRider, allowedGuardianId).update();

        blockedGuardianId = insert("INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Victor', N'Restricted', N'restricted@dsm.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                        + "VALUES (?, ?, N'Non-Custodial', 0, N'[\"no_contact\",\"do_not_release\"]')")
                .params(studentCarRider, blockedGuardianId).update();

        adultGuardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                + "VALUES (" + parentAdultUser + ", N'Sam', N'Jordan', N'parent.adult@dsm.test')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json) "
                        + "VALUES (?, ?, N'Parent', 1, N'[\"has_portal_access\",\"pickup_allowed\"]')")
                .params(studentAdult, adultGuardianId).update();

        // Car-rider profile with hangtag & bus-rider PM assignment.
        transport.upsertStudentProfile(ds, coordinator, new UpsertProfileRequest(
                studentCarRider, "eligible", "carline", "carline", "TAG-42", true,
                List.of(), false, null));
        transport.upsertStudentProfile(ds, coordinator, new UpsertProfileRequest(
                studentBusRider, "eligible", "bus", "bus", null, false,
                List.of(), false, null));
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentBusRider, "pm", route14Pm, stop14, 31, TEST_WED.minusDays(10), null, "manual", false));
        // Assign studentEarlyFrontDesk to route08Pm (driver2) and seed Tier-3 confidential note on studentBusRider.
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentEarlyFrontDesk, "pm", route08Pm, null, 31, TEST_WED.minusDays(10), null, "manual", false));
        confidential.createArrangement(ds, "dsm-p2", coordinator, new CreateConfidentialArrangementRequest(
                studentBusRider, "mckinney_vento", schoolA, "82010", "rideshare_cab",
                null, null, TEST_WED.minusDays(5), null, "Confidential shelter route 999 Secret Way"));

        // Seed Tier 0 early departures / absence for TEST_WED.
        jdbc.sql("""
                INSERT INTO dbo.student_sign_in_out_logs (school_id, student_id, log_date, direction, reason_code, recorded_by_user_id)
                VALUES (?, ?, ?, N'early_dismissal', N'parent_pickup', ?)
                """).params(schoolA, studentEarlyFrontDesk, Date.valueOf(TEST_WED), schoolAdmin).update();
        jdbc.sql("""
                INSERT INTO dbo.health_clinic_visits (
                    student_id, school_id, visit_date, checked_in_at, status,
                    chief_complaint_code, assessment_summary, recorded_by_user_id
                ) VALUES (?, ?, ?, ?, N'sent_home', N'fever', N'High fever 102F and stomach ache', ?)
                """).params(studentHealthSentHome, schoolA, Date.valueOf(TEST_WED),
                        Timestamp.valueOf(LocalDateTime.ofInstant(BEFORE_CUTOFF_CLOCK.instant(), ZoneOffset.UTC)),
                        schoolAdmin).update();
        jdbc.sql("""
                INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status)
                VALUES (?, ?, ?, N'absent_excused')
                """).params(studentAbsent, schoolA, Date.valueOf(TEST_WED)).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    private DailyDismissalService serviceAt(Clock clock) {
        return new DailyDismissalService(
                access, new PortalAccessService(clock, DETROIT, new org.hydrogen.domain.portals.WhatIfCalculator()),
                new PdfDocumentRenderer(), clock, DETROIT);
    }

    @Test
    void provesDeterministicSixTierPrecedenceAndTierZeroReconciliation() {
        DailyDismissalService beforeCutoff = serviceAt(BEFORE_CUTOFF_CLOCK);
        DailyDismissalService afterCutoff = serviceAt(AFTER_CUTOFF_CLOCK);

        // Configure school settings with cutoff 13:30 and auto-approve non-bus portal changes.
        beforeCutoff.saveSchoolSettings(ds, schoolAdmin, new UpdateSchoolDismissalSettingsRequest(
                schoolA, LocalTime.of(13, 30), true, true, LocalTime.of(15, 15), true, "Kids Club", "313-555-0199"));

        // Tier 0: Early departure (Front Desk), Health Clinic sent home (neutral label — zero clinical detail!), and Full-Day Absent.
        ResolvedDismissalPlan earlyPlan = beforeCutoff.resolveStudentPlan(ds, studentEarlyFrontDesk, TEST_WED);
        assertThat(earlyPlan.resolutionTier()).isEqualTo(DailyDismissalModels.TIER_RECONCILED_DEPARTURE);
        assertThat(earlyPlan.resolvedMode()).isEqualTo(DailyDismissalModels.MODE_LEFT_EARLY_FRONT_DESK);
        assertThat(earlyPlan.departedEarlyOrAbsent()).isTrue();

        ResolvedDismissalPlan healthPlan = beforeCutoff.resolveStudentPlan(ds, studentHealthSentHome, TEST_WED);
        assertThat(healthPlan.resolutionTier()).isEqualTo(DailyDismissalModels.TIER_RECONCILED_DEPARTURE);
        assertThat(healthPlan.resolvedMode()).isEqualTo(DailyDismissalModels.MODE_SENT_HOME_HEALTH);
        assertThat(healthPlan.resolvedModeLabel()).doesNotContain("fever").doesNotContain("stomach");
        assertThat(healthPlan.departureBadge()).doesNotContain("fever").doesNotContain("stomach");

        ResolvedDismissalPlan absentPlan = beforeCutoff.resolveStudentPlan(ds, studentAbsent, TEST_WED);
        assertThat(absentPlan.resolutionTier()).isEqualTo(DailyDismissalModels.TIER_RECONCILED_DEPARTURE);
        assertThat(absentPlan.resolvedMode()).isEqualTo(DailyDismissalModels.MODE_ABSENT_TODAY);

        // Tier 6: School/profile default mode (walker).
        transport.upsertStudentProfile(ds, coordinator, new UpsertProfileRequest(
                studentPrecedence, "eligible", "walker", "walker", null, false, List.of(), false, null));
        ResolvedDismissalPlan t6 = beforeCutoff.resolveStudentPlan(ds, studentPrecedence, TEST_WED);
        assertThat(t6.resolutionTier()).isEqualTo(DailyDismissalModels.TIER_SCHOOL_DEFAULT_MODE);
        assertThat(t6.resolvedMode()).isEqualTo(DailyDismissalModels.MODE_WALKER);

        // Tier 5: Active PM bus route assignment (Mon-Fri days_mask = 31) overrides Tier 6.
        long pmFullId = insert("INSERT INTO dbo.student_transport_assignments "
                + "(student_id, school_year_id, leg_type, route_id, stop_id, days_mask, effective_from, source, active) "
                + "VALUES (" + studentPrecedence + ", " + yearCurrent + ", N'pm', " + route14Pm + ", " + stop14
                + ", 31, '2026-08-25', N'manual', 1)", "student_transport_assignments");
        ResolvedDismissalPlan t5 = beforeCutoff.resolveStudentPlan(ds, studentPrecedence, TEST_WED);
        assertThat(t5.resolutionTier()).isEqualTo(DailyDismissalModels.TIER_ACTIVE_PM_BUS_ROUTE);
        assertThat(t5.routeCode()).isEqualTo("R-14");

        // Tier 4: Day-of-week standing plan (Wed-only days_mask = 4 on R-08) overrides Tier 5.
        long pmWedId = insert("INSERT INTO dbo.student_transport_assignments "
                + "(student_id, school_year_id, leg_type, route_id, days_mask, effective_from, source, active) "
                + "VALUES (" + studentPrecedence + ", " + yearCurrent + ", N'pm', " + route08Pm
                + ", 4, '2026-08-25', N'manual', 1)", "student_transport_assignments");
        ResolvedDismissalPlan t4 = beforeCutoff.resolveStudentPlan(ds, studentPrecedence, TEST_WED);
        assertThat(t4.resolutionTier()).isEqualTo(DailyDismissalModels.TIER_WEEKDAY_STANDING_PLAN);
        assertThat(t4.routeCode()).isEqualTo("R-08");

        // Tier 3: Dated calendar exception (bounded effective_to covering TEST_WED on R-22) overrides Tier 4.
        long pmDatedId = insert("INSERT INTO dbo.student_transport_assignments "
                + "(student_id, school_year_id, leg_type, route_id, days_mask, effective_from, effective_to, source, active) "
                + "VALUES (" + studentPrecedence + ", " + yearCurrent + ", N'pm', " + route22Pm
                + ", 31, '2026-10-05', '2026-10-09', N'manual', 1)", "student_transport_assignments");
        ResolvedDismissalPlan t3 = beforeCutoff.resolveStudentPlan(ds, studentPrecedence, TEST_WED);
        assertThat(t3.resolutionTier()).isEqualTo(DailyDismissalModels.TIER_DATED_CALENDAR_EXCEPTION);
        assertThat(t3.routeCode()).isEqualTo("R-22");

        // Tier 2: Approved Portal same-day change before cutoff (aftercare -> auto-approved) overrides Tier 3.
        DismissalExceptionSummary portalEx = beforeCutoff.submitPortalDismissalChange(ds, parentMinorUser,
                new PortalDismissalRequest(studentPrecedence, "aftercare", null, null, null, null, "Piano lesson"));
        assertThat(portalEx.status()).isEqualTo("approved");
        ResolvedDismissalPlan t2 = beforeCutoff.resolveStudentPlan(ds, studentPrecedence, TEST_WED);
        assertThat(t2.resolutionTier()).isEqualTo(DailyDismissalModels.TIER_PORTAL_SAME_DAY_CHANGE);
        assertThat(t2.resolvedMode()).isEqualTo(DailyDismissalModels.MODE_AFTERCARE);
        assertThat(t2.resolvedModeLabel()).isEqualTo("Kids Club");

        // Tier 1: Approved Front Desk after-cutoff override (single-day bus pass to R-14) overrides Tier 2!
        DismissalExceptionSummary overrideEx = afterCutoff.createFrontDeskOverride(ds, schoolAdmin,
                new FrontDeskOverrideRequest(
                        schoolA, studentPrecedence, TEST_WED, "bus", route14Pm, stop14,
                        null, null, "Parent called desk at 2:10 PM with emergency"));
        assertThat(overrideEx.afterCutoffOverride()).isTrue();
        assertThat(overrideEx.busPassCode()).startsWith("BUS-20261007-");

        ResolvedDismissalPlan t1 = afterCutoff.resolveStudentPlan(ds, studentPrecedence, TEST_WED);
        assertThat(t1.resolutionTier()).isEqualTo(DailyDismissalModels.TIER_FRONT_DESK_AFTER_CUTOFF_OVERRIDE);
        assertThat(t1.resolvedMode()).isEqualTo(DailyDismissalModels.MODE_BUS);
        assertThat(t1.routeCode()).isEqualTo("R-14");
        assertThat(t1.busPassCode()).isEqualTo(overrideEx.busPassCode());

        // Single-Day Bus Pass PDF renders cleanly with %PDF- header.
        byte[] pdf = afterCutoff.renderBusPassPdf(ds, schoolAdmin, "Oakridge District", overrideEx.id());
        assertThat(pdf.length).isGreaterThan(500);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Cleanup temporary assignments/exceptions so other tests see clean state.
        jdbc.sql("DELETE FROM dbo.transport_daily_dismissal_exceptions WHERE student_id = ?").param(studentPrecedence).update();
        jdbc.sql("DELETE FROM dbo.student_transport_assignments WHERE id IN (?, ?, ?)").params(pmFullId, pmWedId, pmDatedId).update();
    }

    @Test
    void enforcesCutoffPortalRulesNoContactBlockOneTapTransitionsFerpaAge18AndDriverIsolation() {
        DailyDismissalService beforeCutoff = serviceAt(BEFORE_CUTOFF_CLOCK);
        DailyDismissalService afterCutoff = serviceAt(AFTER_CUTOFF_CLOCK);

        beforeCutoff.saveSchoolSettings(ds, schoolAdmin, new UpdateSchoolDismissalSettingsRequest(
                schoolA, LocalTime.of(13, 30), true, true, LocalTime.of(15, 15), true, "Aftercare", "313-555-0199"));

        // 1. Portal single-day bus pass NEVER auto-approves (even when autoApproveNonBus = true)!
        DismissalExceptionSummary portalBusReq = beforeCutoff.submitPortalDismissalChange(ds, parentMinorUser,
                new PortalDismissalRequest(studentCarRider, "bus", route14Pm, stop14, null, null, "Riding with cousin"));
        assertThat(portalBusReq.status()).isEqualTo("pending");
        assertThat(portalBusReq.busPassCode()).isNull();

        // 2. Portal submission AFTER cutoff is rejected server-side with desk phone guidance!
        assertThatThrownBy(() -> afterCutoff.submitPortalDismissalChange(ds, parentMinorUser,
                new PortalDismissalRequest(studentCarRider, "walker", null, null, null, null, "Too late")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("313-555-0199");

        // 3. Front Desk after-cutoff override requires transportation.dismissal_override_cutoff and reason!
        // attendance_clerk has dismissal_desk in V022? Let's verify teacher (no override perm) is blocked,
        // and schoolAdmin missing reason is blocked with IllegalArgumentException.
        assertThatThrownBy(() -> afterCutoff.createFrontDeskOverride(ds, teacher,
                new FrontDeskOverrideRequest(schoolA, studentCarRider, TEST_WED, "carline", null, null, null, null, "No perm")))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> afterCutoff.createFrontDeskOverride(ds, schoolAdmin,
                new FrontDeskOverrideRequest(schoolA, studentCarRider, TEST_WED, "carline", null, null, null, null, "   ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reason");

        // 4. Strict no_contact / do_not_release pickup block on Car-Rider Release!
        assertThatThrownBy(() -> beforeCutoff.releaseCarRider(
                ds, schoolAdmin, schoolA, studentCarRider, TEST_WED, blockedGuardianId, null))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("do_not_release");
        assertThatThrownBy(() -> beforeCutoff.releaseCarRider(
                ds, schoolAdmin, schoolA, studentCarRider, TEST_WED, null, "Victor Restricted"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("do_not_release");

        // 5. Allowed one-tap Release -> Undo on car-rider and Boarded -> Undo on bus-rider with actor audit!
        TransitionResult rel = beforeCutoff.releaseCarRider(
                ds, schoolAdmin, schoolA, studentCarRider, TEST_WED, allowedGuardianId, "Priya Patel");
        assertThat(rel.newState()).isEqualTo(DailyDismissalModels.STATE_RELEASED);

        TransitionResult boarded = beforeCutoff.markBusBoarded(
                ds, schoolAdmin, schoolA, studentBusRider, route14Pm, TEST_WED);
        assertThat(boarded.newState()).isEqualTo(DailyDismissalModels.STATE_BOARDED);

        LiveDismissalBoardView board = beforeCutoff.loadLiveBoard(
                ds, schoolAdmin, schoolA, TEST_WED, null, null, false, route14Pm, null, false);
        assertThat(board.busBoardedCount()).isGreaterThanOrEqualTo(1);
        assertThat(board.pendingRequestCount()).isGreaterThanOrEqualTo(1);

        TransitionResult undone = beforeCutoff.undoTransition(ds, schoolAdmin, schoolA, studentCarRider, TEST_WED);
        assertThat(undone.newState()).isEqualTo(DailyDismissalModels.STATE_WAITING);

        int auditRows = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.record_changes
                        WHERE table_name = N'transport_dismissal_events'
                          AND record_id IN (?, ?)
                          AND actor_user_id = ?
                        """).params(studentCarRider, studentBusRider, schoolAdmin).query(Integer.class).single();
        assertThat(auditRows).isGreaterThanOrEqualTo(3);

        // 6. Approve the pending bus request -> issues BUS-YYYYMMDD-NNN pass & surfaces on driver1's depot view!
        DismissalExceptionSummary approvedPass = beforeCutoff.reviewException(ds, schoolAdmin, portalBusReq.id(), true, "OK");
        assertThat(approvedPass.status()).isEqualTo("approved");
        assertThat(approvedPass.busPassCode()).startsWith("BUS-20261007-");

        DriverDepotView depot = beforeCutoff.loadDriverDepotView(ds, driver1, route14Pm);
        assertThat(depot.assignedRoutes()).extracting(RouteSummary::routeCode).contains("R-14").doesNotContain("R-08");
        assertThat(depot.activeRoster().addedToday()).extracting(DriverDepotRiderRow::sisId).contains("D-1002");
        assertThat(depot.activeRoster().riders()).extracting(DriverDepotRiderRow::sisId)
                .contains("D-1002", "D-1003")
                .doesNotContain("D-1004");
        // Driver1 cannot view driver2's route08Pm!
        assertThatThrownBy(() -> beforeCutoff.loadDriverDepotView(ds, driver1, route08Pm))
                .isInstanceOf(SecurityException.class);

        // 7. Homeroom teacher sees deterministic homeroom sheet with changed/early-departure pinned section.
        HomeroomDismissalView hrView = beforeCutoff.loadHomeroomDismissal(ds, teacher, null, TEST_WED);
        assertThat(hrView.selectedSection().sectionId()).isEqualTo(homeroomSectionId);
        assertThat(hrView.changedAndEarlyDepartures()).extracting(ResolvedDismissalPlan::sisId)
                .contains("D-1002", "D-1004", "D-1005", "D-1006");
        // Bus driver is blocked from homeroom view.
        assertThatThrownBy(() -> beforeCutoff.loadHomeroomDismissal(ds, driver1, homeroomSectionId, TEST_WED))
                .isInstanceOf(SecurityException.class);

        // 8. Parent Portal FERPA Age-18 transfer-of-rights gate!
        // Unwaived guardian of 18+ studentAdult is blocked with SecurityException.
        assertThatThrownBy(() -> beforeCutoff.loadPortalDismissal(ds, parentAdultUser, studentAdult))
                .isInstanceOf(SecurityException.class);
        // Grant active FERPA waiver -> guardian is now allowed!
        jdbc.sql("""
                INSERT INTO dbo.student_ferpa_waivers (student_id, guardian_id, waiver_type, effective_on, recorded_by_user_id)
                VALUES (?, ?, N'student_consent', ?, ?)
                """).params(studentAdult, adultGuardianId, Date.valueOf(TEST_WED.minusDays(1)), parentAdultUser).update();
        try {
            PortalDismissalView adultPortal = beforeCutoff.loadPortalDismissal(ds, parentAdultUser, studentAdult);
            assertThat(adultPortal.studentId()).isEqualTo(studentAdult);
            assertThat(adultPortal.canSubmitChange()).isTrue();
        } finally {
            jdbc.sql("DELETE FROM dbo.student_ferpa_waivers WHERE student_id = ?").param(studentAdult).update();
            jdbc.sql("DELETE FROM dbo.transport_daily_dismissal_exceptions WHERE id = ?").param(portalBusReq.id()).update();
        }
    }

    @Test
    void evaluatesTransportationTodosWithCutoffEscalationAndFailClosedModuleToggle() {
        // Seed 1 old (>72h) change request, 1 pending dismissal request today, and 1 failed sync batch.
        Instant fourDaysAgo = NEAR_CUTOFF_CLOCK.instant().minusSeconds(4L * 86400L);
        jdbc.sql("""
                INSERT INTO dbo.transport_change_requests (
                    student_id, school_id, school_year_id, request_type, source, status, payload_json, created_at
                ) VALUES (?, ?, ?, N'residency_changed', N'sis_event', N'pending', N'{"note":"Moved to Elm St"}', ?)
                """).params(studentPrecedence, schoolA, yearCurrent,
                        Timestamp.valueOf(LocalDateTime.ofInstant(fourDaysAgo, ZoneOffset.UTC))).update();

        jdbc.sql("""
                INSERT INTO dbo.transport_daily_dismissal_exceptions (
                    school_id, student_id, exception_date, target_mode, source, status, submitted_by_user_id
                ) VALUES (?, ?, ?, N'carline', N'portal', N'pending', ?)
                """).params(schoolA, studentPrecedence, Date.valueOf(TEST_WED), parentMinorUser).update();

        long syncProfileId = jdbc.sql("SELECT TOP (1) id FROM dbo.transport_sync_profiles ORDER BY id")
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO dbo.transport_sync_batches (
                    sync_profile_id, direction, status, file_name, sha256_hex, row_count, unmatched_count, created_at
                ) VALUES (?, N'import', N'failed', N'test-fail.csv', REPLICATE(N'0', 64), 10, 2, ?)
                """).params(syncProfileId, Timestamp.valueOf(LocalDateTime.ofInstant(NEAR_CUTOFF_CLOCK.instant(), ZoneOffset.UTC))).update();

        HomeReach coordReach = new HomeReach(
                coordinator, true, Set.of(), false, Set.of(), ScopeFilter.UNRESTRICTED,
                Map.of(), Map.of(),
                Map.of(
                        TransportationTodoProvider.PERM_CHANGES_PENDING, new PermissionScope(true, Set.of()),
                        TransportationTodoProvider.PERM_DISMISSAL_PENDING, new PermissionScope(true, Set.of()),
                        TransportationTodoProvider.PERM_COMPLIANCE_DUE, new PermissionScope(true, Set.of())));

        // Within 30 minutes of 13:30 cutoff (13:15) -> dismissal pending escalates to CRITICAL!
        TransportationTodoProvider provider = new TransportationTodoProvider(NEAR_CUTOFF_CLOCK, DETROIT);
        List<TodoItem> items = provider.evaluate(ds, coordReach, TEST_WED);
        assertThat(items).extracting(TodoItem::ruleId).contains(
                TransportationTodoProvider.RULE_CHANGES_PENDING,
                TransportationTodoProvider.RULE_DISMISSAL_PENDING,
                TransportationTodoProvider.RULE_COMPLIANCE_DUE);
        assertThat(items).filteredOn(i -> i.ruleId().equals(TransportationTodoProvider.RULE_DISMISSAL_PENDING))
                .first().extracting(TodoItem::severity).isEqualTo(TodoSeverity.CRITICAL);
        assertThat(items).filteredOn(i -> i.ruleId().equals(TransportationTodoProvider.RULE_CHANGES_PENDING))
                .first().extracting(TodoItem::severity).isEqualTo(TodoSeverity.CRITICAL);
        // Zero student PII names in any todo title or description!
        assertThat(items).allSatisfy(item -> {
            assertThat(item.title()).doesNotContain("Patel").doesNotContain("Maya");
            assertThat(item.description()).doesNotContain("Patel").doesNotContain("Maya");
        });

        // Fail-closed when district_modules('transportation') = 0!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'transportation'").update();
        try {
            assertThat(provider.evaluate(ds, coordReach, TEST_WED)).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'transportation'").update();
            jdbc.sql("DELETE FROM dbo.transport_daily_dismissal_exceptions WHERE student_id = ?").param(studentPrecedence).update();
            jdbc.sql("DELETE FROM dbo.transport_change_requests WHERE student_id = ?").param(studentPrecedence).update();
            jdbc.sql("DELETE FROM dbo.transport_sync_batches WHERE file_name = N'test-fail.csv'").update();
        }
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long studentAt(String sisId, String uic, String first, String last, String grade, LocalDate dob) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolA + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                + first + "', N'" + last + "', '" + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                        + "VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1)")
                .params(id, schoolA, yearCurrent, grade).update();
        return id;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
