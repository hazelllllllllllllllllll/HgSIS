package org.hydrogen.domain.ferpa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.SqlParameterValue;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.enrollment.GuardianLink;
import org.hydrogen.domain.enrollment.GuardianService;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.DirectoryInfoUse;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.FerpaDisclosureLogRow;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.RecordDisclosureRequest;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentDirectoryOptOutState;
import org.hydrogen.domain.outreach.AttendanceCalloutRequest;
import org.hydrogen.domain.outreach.AttendanceCalloutRun;
import org.hydrogen.domain.outreach.AttendanceCalloutService;
import org.hydrogen.domain.outreach.BroadcastComposeRequest;
import org.hydrogen.domain.outreach.BroadcastPreview;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.outreach.OutreachBroadcastService;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachPriority;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.hydrogen.domain.printing.PrintStudioModels.PrintStudioSnapshot;
import org.hydrogen.domain.printing.PrintStudioModels.StudioFilter;
import org.hydrogen.domain.printing.PrintStudioService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.search.StudentPhotoService;
import org.hydrogen.domain.visitors.VisitorAccessService;
import org.hydrogen.domain.visitors.VisitorModels.CheckInRequest;
import org.hydrogen.domain.visitors.VisitorModels.CheckInResult;
import org.hydrogen.domain.visitors.VisitorModels.StudentLogRequest;
import org.hydrogen.domain.visitors.VisitorModels.WatchlistRequest;
import org.hydrogen.domain.visitors.VisitorService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration and unit verification for Track C1-B (P0-04, P0-05, P0-06, P0-07):
 * <ul>
 *   <li>FERPA Age-18 &amp; postsecondary eligibility gating with {@code dbo.student_ferpa_waivers} across
 *       {@link FerpaComplianceService}, {@link OutreachBroadcastService}, {@link AttendanceCalloutService},
 *       and {@link PrintStudioService} (while keeping {@code 34 CFR § 99.36} emergency broadcasts active);</li>
 *   <li>Per-use and {@code all_directory} opt-out management ({@code 34 CFR § 99.37} / {@code MCL 380.1136(6)});</li>
 *   <li>Immutable {@code 34 CFR § 99.32} disclosure logging ({@code dbo.ferpa_disclosure_logs}, error {@code 51030});</li>
 *   <li>Fail-closed custody/PPO/release flag blocking and watchlist hard-blocking with zero clerk override
 *       bypass in {@link VisitorService}, plus audited updates via {@link GuardianService#updateCustodyFlags}.</li>
 * </ul>
 */
class FerpaComplianceServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 10, 15);
    private static final Clock FIXED_CLOCK =
            Clock.fixed(TODAY.atTime(LocalTime.NOON).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static FerpaComplianceService ferpaService;
    private static GuardianService guardianService;
    private static VisitorService visitorService;
    private static OutreachBroadcastService broadcastService;
    private static AttendanceCalloutService calloutService;
    private static PrintStudioService printStudioService;
    private static StudentPhotoService photoService;

    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminUserId;
    private static long clerkUserId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("ferpa_domain");
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        cfg.setUsername(SharedSqlServer.username());
        cfg.setPassword(SharedSqlServer.password());
        cfg.setMaximumPoolSize(6);
        ds = new HikariDataSource(cfg);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "ferpa-dom", "FERPA Domain District", Set.of("ferpa-dom.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE), ds);

        jdbc = JdbcClient.create(ds);

        ferpaService = new FerpaComplianceService();
        guardianService = new GuardianService();
        visitorService = new VisitorService(new VisitorAccessService());
        photoService = new StudentPhotoService(ferpaService);

        OutreachSettings settings = OutreachSettings.defaults().withClock(FIXED_CLOCK);
        OutreachComplianceGuard guard = new OutreachComplianceGuard(new ContactOptOutService(), settings);
        OutreachAccessService outreachAccess = new OutreachAccessService(new StudentScopeService());
        broadcastService = new OutreachBroadcastService(outreachAccess, guard, ferpaService);
        calloutService = new AttendanceCalloutService(outreachAccess, guard, ferpaService);
        printStudioService = new PrintStudioService(
                new StudentScopeService(), photoService, new org.hydrogen.documents.PrintStudioRenderer(),
                FIXED_CLOCK, ferpaService);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'ferpa-dom', N'FERPA Domain District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Oakridge High')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");

        adminUserId = createUserWithRole("admin@ferpa.test", "Jordan Admin", "district_admin", null);
        clerkUserId = createUserWithRole("clerk@ferpa.test", "Sam Clerk", "attendance_clerk", schoolId);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void eligibleStudentAge18AndPostsecondaryGatingHonorsFerpaWaivers() {
        assertThat(FerpaComplianceService.isEligibleStudent(LocalDate.of(2008, 10, 15), false, TODAY)).isTrue();
        assertThat(FerpaComplianceService.isEligibleStudent(LocalDate.of(2008, 10, 16), false, TODAY)).isFalse();
        assertThat(FerpaComplianceService.isEligibleStudent(LocalDate.of(2011, 5, 1), true, TODAY)).isTrue();
        assertThat(FerpaComplianceService.isEligibleStudent(null, false, TODAY)).isFalse();

        // Adult student (18+) with guardian and NO waiver -> blocked for routine/attendance, allowed for emergency.
        long adultStudentId = createStudent("A-1801", "Jordan", "Adult", "12", LocalDate.of(2008, 1, 10), false);
        long adultGuardianId = createGuardian("Pat", "Adult", "pat.adult@ferpa.test", "313-555-0181");
        linkGuardian(adultStudentId, adultGuardianId, "Mother", "[]");

        // Postsecondary minor (<18) with active FERPA waiver -> allowed.
        long postsecStudentId = createStudent("A-1802", "Casey", "College", "11", LocalDate.of(2010, 4, 2), true);
        long postsecGuardianId = createGuardian("Morgan", "College", "morgan.college@ferpa.test", "313-555-0182");
        linkGuardian(postsecStudentId, postsecGuardianId, "Father", "[]");

        assertThat(ferpaService.canContactGuardianForStudent(
                ds, adultStudentId, adultGuardianId, LocalDate.of(2008, 1, 10), false, TODAY)).isFalse();
        assertThat(ferpaService.canContactGuardianForStudent(
                ds, postsecStudentId, postsecGuardianId, LocalDate.of(2010, 4, 2), true, TODAY)).isFalse();

        // Record active waiver for Casey's guardian.
        jdbc.sql("""
                INSERT INTO dbo.student_ferpa_waivers
                    (student_id, guardian_id, waiver_type, effective_on, recorded_by_user_id)
                VALUES (?, ?, N'student_consent', '2026-09-01', ?)
                """).params(postsecStudentId, postsecGuardianId, adminUserId).update();

        assertThat(ferpaService.hasActiveParentFerpaWaiver(ds, postsecStudentId, postsecGuardianId, TODAY)).isTrue();
        assertThat(ferpaService.canContactGuardianForStudent(
                ds, postsecStudentId, postsecGuardianId, LocalDate.of(2010, 4, 2), true, TODAY)).isTrue();

        // OutreachBroadcastService: routine broadcast excludes unwaived 18+ guardian, includes waived postsecondary guardian.
        BroadcastPreview routine = broadcastService.preview(ds, adminUserId, new BroadcastComposeRequest(
                schoolId, "12", null, OutreachPriority.ROUTINE, List.of(OutreachChannel.EMAIL),
                "Senior Check-In", "Please review your schedule.", null));
        assertThat(routine.reachableGuardians()).isZero();
        assertThat(routine.excludedRestrictedGuardians()).isGreaterThanOrEqualTo(1);

        // Emergency broadcast under 34 CFR 99.36 remains allowed even for 18+ student without waiver.
        BroadcastPreview emergency = broadcastService.preview(ds, adminUserId, new BroadcastComposeRequest(
                schoolId, "12", null, OutreachPriority.EMERGENCY, List.of(OutreachChannel.EMAIL),
                "Weather Shelter Alert", "Immediate shelter in place.", null));
        assertThat(emergency.reachableGuardians()).isGreaterThanOrEqualTo(1);

        // AttendanceCalloutService: unexcused absence for adultStudentId skips unwaived guardian.
        jdbc.sql("""
                INSERT INTO dbo.daily_attendances
                    (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio)
                VALUES (?, ?, ?, N'absent_unexcused', 0, 360, 0.0000)
                """).params(adultStudentId, schoolId, java.sql.Date.valueOf(TODAY)).update();

        var calloutResult = calloutService.triggerCallout(ds, adminUserId, new AttendanceCalloutRequest(
                schoolId, TODAY, List.of(OutreachChannel.EMAIL), null, null));
        assertThat(calloutResult.ok()).isTrue();
        AttendanceCalloutRun run = calloutResult.value();
        assertThat(run.queuedCount()).isZero();
        assertThat(run.excludedRestrictedCount()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void directoryOptOutResolutionAndAllDirectoryWildcardWorkAndAudit() {
        List<DirectoryInfoUse> uses = ferpaService.listDirectoryUses(ds);
        assertThat(uses).extracting(DirectoryInfoUse::useKey)
                .contains("yearbook", "student_photos", "military_recruiters", "higher_ed_recruiters");

        long studentId = createStudent("D-2001", "Maya", "OptOut", "10", LocalDate.of(2011, 3, 15), false);
        assertThat(ferpaService.isDirectoryOptedOut(ds, studentId, "student_photos")).isFalse();
        assertThat(photoService.isPhotoDirectoryOptedOut(ds, studentId)).isFalse();

        // Opt out of specific use only.
        StudentDirectoryOptOutState state = ferpaService.saveStudentDirectoryOptOuts(
                ds, adminUserId, studentId, "staff", Set.of("student_photos", "military_recruiters"), "Signed form");
        assertThat(state.allDirectoryOptedOut()).isFalse();
        assertThat(state.isOptedOut("student_photos")).isTrue();
        assertThat(state.isOptedOut("military_recruiters")).isTrue();
        assertThat(state.isOptedOut("yearbook")).isFalse();
        assertThat(ferpaService.isDirectoryOptedOut(ds, studentId, "student_photos")).isTrue();
        assertThat(ferpaService.isDirectoryOptedOut(ds, studentId, "yearbook")).isFalse();
        assertThat(photoService.isPhotoDirectoryOptedOut(ds, studentId)).isTrue();

        // PrintStudioService snapshot reflects photo directory opt-out accurately.
        PrintStudioSnapshot snap = printStudioService.loadStudioSnapshot(
                ds, adminUserId, new StudioFilter(schoolId, "10", null, "D-2001"));
        assertThat(snap.matchedStudents()).hasSize(1);
        assertThat(snap.matchedStudents().getFirst().photoDirectoryOptedOut()).isTrue();

        // Opt out of all_directory blocks every directory use key.
        ferpaService.saveStudentDirectoryOptOuts(
                ds, adminUserId, studentId, "parent_portal", Set.of("all_directory"), "Full withhold");
        assertThat(ferpaService.isDirectoryOptedOut(ds, studentId, "yearbook")).isTrue();
        assertThat(ferpaService.isDirectoryOptedOut(ds, studentId, "honor_roll")).isTrue();
        assertThat(ferpaService.isDirectoryOptedOut(ds, studentId, "student_photos")).isTrue();
    }

    @Test
    void disclosureLoggingValidatesEmergencyThreatNotesAndEnforcesImmutability() {
        long studentId = createStudent("L-3001", "Noah", "Disclosure", "09", LocalDate.of(2012, 7, 20), false);

        // Health/safety emergency requires articulable threat notes under 34 CFR 99.36.
        assertThatThrownBy(() -> ferpaService.recordDisclosure(ds, adminUserId, new RecordDisclosureRequest(
                studentId, "County Health Dept", "Wayne County", "health_safety_emergency",
                "Emergency communicable exposure notification", List.of("health_alert"), true, "  ", "manual")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Articulable");

        FerpaDisclosureLogRow saved = ferpaService.recordDisclosure(ds, adminUserId, new RecordDisclosureRequest(
                studentId, "Receiving Registrar", "Lakeside District", "transfer_enrollment",
                "Enrollment transfer request", List.of("transcript", "attendance"), true, null, "ca60_transfer"));
        assertThat(saved.id()).isPositive();
        assertThat(saved.recipientParty()).isEqualTo("Receiving Registrar");
        assertThat(saved.recordCategories()).containsExactly("transcript", "attendance");
        assertThat(saved.disclosedByName()).isEqualTo("Jordan Admin");

        List<FerpaDisclosureLogRow> history = ferpaService.listDisclosuresForStudent(ds, studentId);
        assertThat(history).hasSize(1);
        assertThat(history.getFirst().id()).isEqualTo(saved.id());

        // Attempting to UPDATE or DELETE the disclosure log triggers SQL error 51030.
        Throwable err = catchThrowableOfType(
                () -> jdbc.sql("DELETE FROM dbo.ferpa_disclosure_logs WHERE id = ?").param(saved.id()).update(),
                Throwable.class);
        assertThat(err).isNotNull();
        assertThat(sqlErrorCode(err)).isEqualTo(51030);
    }

    @Test
    void failClosedCustodyFlagsAndWatchlistHardBlockVisitorReleaseWithZeroClerkOverride() {
        // Pure unit verification of fail-closed GuardianPortalFlags parser.
        assertThat(GuardianPortalFlags.hasCustodyOrReleaseBlock("[\"do_not_release\"]")).isTrue();
        assertThat(GuardianPortalFlags.hasCustodyOrReleaseBlock("[\"custody_order\"]")).isTrue();
        assertThat(GuardianPortalFlags.hasCustodyOrReleaseBlock("{\"custody_restricted\": true}")).isTrue();
        assertThat(GuardianPortalFlags.hasCustodyOrReleaseBlock("{\"do_not_release\": \"true\"}")).isTrue();
        assertThat(GuardianPortalFlags.hasCustodyOrReleaseBlock("not-json-at-all")).isTrue();
        assertThat(GuardianPortalFlags.hasCustodyOrReleaseBlock("[]")).isFalse();

        long studentId = createStudent("V-4001", "Elena", "Safety", "08", LocalDate.of(2013, 2, 14), false);
        long restrictedGuardianId = createGuardian("Victor", "Restricted", "v@ferpa.test", "734-555-0190");
        linkGuardian(studentId, restrictedGuardianId, "Father", "[]");

        // Update custody flags through GuardianService (audited by V061 trigger).
        var flagResult = guardianService.updateCustodyFlags(
                ds, adminUserId, studentId, restrictedGuardianId,
                Set.of("custody_order", "do_not_release", "pickup_allowed"),
                "Case #2026-PPO-778",
                LocalDate.of(2028, 1, 1));
        assertThat(flagResult.ok()).isTrue();

        // pickup_allowed must be stripped automatically when a restriction flag is set.
        GuardianLink updated = guardianService.links(ds, studentId).stream()
                .filter(l -> l.guardianId() == restrictedGuardianId)
                .findFirst().orElseThrow();
        assertThat(updated.hasAnyCustodyRestriction()).isTrue();
        assertThat(updated.hasFlag("custody_order")).isTrue();
        assertThat(updated.hasFlag("do_not_release")).isTrue();
        assertThat(updated.hasFlag("pickup_allowed")).isFalse();
        assertThat(updated.courtOrderReference()).isEqualTo("Case #2026-PPO-778");

        // VisitorService hard-blocks early dismissal even with a clerk override note!
        assertThatThrownBy(() -> visitorService.recordStudentSignInOut(ds, clerkUserId, new StudentLogRequest(
                schoolId, studentId, "early_dismissal", "family_emergency",
                "Victor Restricted", null, true, "Clerk tried to override", LocalTime.of(13, 0))))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Release blocked");

        // JSON object custody flag {"custody_restricted": true} also fails closed on check-in and release.
        long objGuardianId = createGuardian("Alex", "JsonObj", "a@ferpa.test", "734-555-0191");
        linkGuardian(studentId, objGuardianId, "Uncle", "{\"custody_restricted\": true}");
        CheckInResult objCheckIn = visitorService.checkInVisitor(ds, clerkUserId, new CheckInRequest(
                schoolId, "guardian", "Alex", "JsonObj", null, "Front desk", null, studentId, null));
        assertThat(objCheckIn.flagged()).isTrue();
        assertThat(objCheckIn.screeningStatus()).isEqualTo("flagged_custody");
        assertThatThrownBy(() -> visitorService.recordStudentSignInOut(ds, clerkUserId, new StudentLogRequest(
                schoolId, studentId, "early_dismissal", "illness",
                "Alex JsonObj", null, true, "Override attempt", LocalTime.of(13, 15))))
                .isInstanceOf(SecurityException.class);

        // Watchlist person (NOT a guardian on file) attempting student sign-out MUST be hard-blocked with ZERO override!
        visitorService.addWatchlistEntry(ds, adminUserId, new WatchlistRequest(
                null, "Marcus", "Watchlisted", null, "protective_order", "PPO active 734-555-0199", null, null));
        assertThatThrownBy(() -> visitorService.recordStudentSignInOut(ds, clerkUserId, new StudentLogRequest(
                schoolId, studentId, "early_dismissal", "other",
                "Marcus Watchlisted", null, true, "Parent phoned in override", LocalTime.of(14, 0))))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("watchlist");
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private static long createStudent(
            String sisId, String first, String last, String grade, LocalDate dob, boolean postsecondary) {
        long id = insert("""
                INSERT INTO dbo.students
                    (school_id, sis_id, first_name, last_name, grade_level, birth_date, is_postsecondary_eligible, status)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', '%s', %d, N'active')
                """.formatted(schoolId, sisId, first, last, grade, dob.toString(), postsecondary ? 1 : 0));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, status)
                VALUES (?, ?, ?, ?, '2026-08-25', 1, N'active')
                """).params(id, schoolId, schoolYearId, grade).update();
        return id;
    }

    private static long createGuardian(String first, String last, String email, String mobile) {
        return insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_phone_kind)
                VALUES (N'%s', N'%s', N'%s', N'%s', N'mobile')
                """.formatted(first, last, email, mobile));
    }

    private static void linkGuardian(long studentId, long guardianId, String rel, String flagsJson) {
        jdbc.sql("""
                INSERT INTO dbo.student_guardians
                    (student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority, flags_json)
                VALUES (?, ?, ?, 1, 1, 1, ?)
                """).params(studentId, guardianId, rel, flagsJson).update();
    }

    private static long createUserWithRole(String email, String name, String roleKey, Long targetSchoolId) {
        long userId = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + name + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                """).params(userId, new SqlParameterValue(Types.BIGINT, targetSchoolId), roleKey).update();
        return userId;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }

    private static int sqlErrorCode(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx) {
                return sqlEx.getErrorCode();
            }
            cur = cur.getCause();
        }
        return -1;
    }
}
