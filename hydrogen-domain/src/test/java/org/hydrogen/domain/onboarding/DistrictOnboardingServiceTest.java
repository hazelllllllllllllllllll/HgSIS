package org.hydrogen.domain.onboarding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.CheckStatus;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.LaunchStatus;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.LaunchpadSnapshot;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingAccessDeniedException;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingStage;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.OnboardingValidationException;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.ReadinessCheck;
import org.hydrogen.domain.onboarding.DistrictOnboardingModels.UpdatePlanCommand;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link DistrictOnboardingService} ({@code V049}).
 */
class DistrictOnboardingServiceTest {

    private final DistrictOnboardingService service = new DistrictOnboardingService();

    @Test
    void accessControlEnforcesOnboardingManageOrDistrictSettings() throws Exception {
        String dbName = SharedSqlServer.createDatabase("onb_svc_access");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "onb-acc", "Pinehurst Public Schools");
            JdbcClient db = JdbcClient.create(ds);

            long adminId = createUser(db, "admin@onb.test", "Jordan Admin", "active");
            long teacherId = createUser(db, "teacher@onb.test", "Riley Teacher", "active");
            long inactiveAdminId = createUser(db, "inactive@onb.test", "Morgan Inactive", "inactive");
            long onboardingSpecId = createUser(db, "lead@onb.test", "Casey Lead", "active");

            assignRole(db, adminId, "district_admin", null);
            assignRole(db, teacherId, "teacher", null);
            assignRole(db, inactiveAdminId, "district_admin", null);

            // Create a custom role holding ONLY district.onboarding_manage
            db.sql("""
                    INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by)
                    VALUES (N'onboarding_lead', N'Onboarding Lead', 0, N'none', N'district_only', N'district_admins')
                    """).update();
            long customRoleId = db.sql("SELECT id FROM dbo.roles WHERE role_key = N'onboarding_lead'")
                    .query(Long.class).single();
            db.sql("INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES (?, N'district.onboarding_manage')")
                    .param(customRoleId).update();
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(onboardingSpecId, customRoleId).update();

            assertThat(service.hasAccess(ds, adminId)).isTrue();
            assertThat(service.hasAccess(ds, onboardingSpecId)).isTrue();
            assertThat(service.hasAccess(ds, teacherId)).isFalse();
            assertThat(service.hasAccess(ds, inactiveAdminId)).isFalse();
            assertThat(service.hasAccess(ds, 0L)).isFalse();

            assertThatThrownBy(() -> service.requireAccess(ds, teacherId))
                    .isInstanceOf(OnboardingAccessDeniedException.class);
            assertThatThrownBy(() -> service.loadLaunchpad(ds, teacherId))
                    .isInstanceOf(OnboardingAccessDeniedException.class);
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void evaluatesSevenStagesUpdatesPlanAndManagesOverrides() throws Exception {
        String dbName = SharedSqlServer.createDatabase("onb_svc_stages");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "onb-stg", "Huron Valley Schools");
            JdbcClient db = JdbcClient.create(ds);

            long adminId = createUser(db, "admin@huron.test", "Avery Admin", "active");
            assignRole(db, adminId, "district_admin", null);

            LaunchpadSnapshot initial = service.loadLaunchpad(ds, adminId);
            assertThat(initial.totalStages()).isEqualTo(7);
            assertThat(initial.stages()).hasSize(7);
            assertThat(initial.state().status()).isEqualTo(LaunchStatus.IN_SETUP);
            assertThat(initial.state().sandboxMode()).isFalse();
            assertThat(initial.blockerCount()).isGreaterThan(0);

            // Stage 1 name check passes, terminology & modules start as ACTION_NEEDED
            OnboardingStage stage1 = initial.stages().getFirst();
            assertThat(stage1.number()).isEqualTo(1);
            assertThat(findCheck(initial, "identity.district_name").status()).isEqualTo(CheckStatus.COMPLETE);
            assertThat(findCheck(initial, "identity.terminology").status()).isEqualTo(CheckStatus.ACTION_NEEDED);

            // Stage 4 attendance codes seeded by V007 start COMPLETE; grading scales & bell periods start BLOCKER
            assertThat(findCheck(initial, "academics.attendance_codes").status()).isEqualTo(CheckStatus.COMPLETE);
            assertThat(findCheck(initial, "academics.grading_scales").status()).isEqualTo(CheckStatus.BLOCKER);
            assertThat(findCheck(initial, "academics.bell_periods").status()).isEqualTo(CheckStatus.BLOCKER);

            // Update plan & verify persistence + audit
            LocalDate targetDate = LocalDate.of(2027, 8, 24);
            service.updatePlan(ds, adminId, new UpdatePlanCommand(
                    targetDate, "Taylor Brooks", "Ready for fall roster sync."));
            LaunchpadSnapshot afterPlan = service.loadLaunchpad(ds, adminId);
            assertThat(afterPlan.state().targetGoLiveDate()).isEqualTo(targetDate);
            assertThat(afterPlan.state().implementationLead()).isEqualTo("Taylor Brooks");
            assertThat(afterPlan.state().handoffNotes()).isEqualTo("Ready for fall roster sync.");

            Long auditRows = db.sql("""
                    SELECT COUNT(*) FROM dbo.record_changes
                    WHERE table_name = N'district_onboarding_state'
                      AND operation = 'UPDATE'
                      AND actor_user_id = ?
                      AND column_name = N'implementation_lead'
                    """).param(adminId).query(Long.class).single();
            assertThat(auditRows).isGreaterThanOrEqualTo(1L);

            // Override optional checks and then clear one
            service.setStageOverride(ds, adminId, "import.guardians", true, "Importing family CSV next week.");
            service.setStageOverride(ds, adminId, "comms.integrations", true, "No regional hub enabled.");

            LaunchpadSnapshot withOverrides = service.loadLaunchpad(ds, adminId);
            ReadinessCheck guardianCheck = findCheck(withOverrides, "import.guardians");
            assertThat(guardianCheck.status()).isEqualTo(CheckStatus.SKIPPED);
            assertThat(guardianCheck.overrideNote()).isEqualTo("Importing family CSV next week.");
            assertThat(findCheck(withOverrides, "comms.integrations").status()).isEqualTo(CheckStatus.SKIPPED);

            service.setStageOverride(ds, adminId, "import.guardians", false, null);
            LaunchpadSnapshot clearedOverride = service.loadLaunchpad(ds, adminId);
            assertThat(findCheck(clearedOverride, "import.guardians").status()).isEqualTo(CheckStatus.ACTION_NEEDED);
            assertThat(findCheck(clearedOverride, "import.guardians").overrideNote()).isNull();

            // Required blocker and unknown keys cannot be skipped
            assertThatThrownBy(() -> service.setStageOverride(ds, adminId, "buildings.schools", true, "Skip"))
                    .isInstanceOf(OnboardingValidationException.class);
            assertThatThrownBy(() -> service.setStageOverride(ds, adminId, "golive.sandbox_cleared", true, "Skip"))
                    .isInstanceOf(OnboardingValidationException.class);
            assertThatThrownBy(() -> service.setStageOverride(ds, adminId, "does.not.exist", true, "Skip"))
                    .isInstanceOf(OnboardingValidationException.class);
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void sandboxModeSeedsIdempotentlyClearsCleanlyAndProtectsRealData() throws Exception {
        String dbName = SharedSqlServer.createDatabase("onb_svc_sandbox");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "onb-sbx", "Lakeshore Public Schools");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
            long adminId = createUser(db, "admin@lakeshore.test", "Jordan Admin", "active");
            assignRole(db, adminId, "district_admin", null);

            // Seed one real school before sandbox mode to prove clearSandboxData never deletes non-sandbox records
            db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code, active) VALUES (?, N'Lakeshore High', N'88001', 1)")
                    .param(districtId).update();

            // Load sandbox data
            service.loadSandboxData(ds, adminId);

            LaunchpadSnapshot afterLoad = service.loadLaunchpad(ds, adminId);
            assertThat(afterLoad.state().sandboxMode()).isTrue();
            assertThat(afterLoad.counts().schools()).isEqualTo(3); // 1 real + 2 sandbox
            assertThat(afterLoad.counts().schoolYears()).isEqualTo(1);
            assertThat(afterLoad.counts().terms()).isEqualTo(2);
            assertThat(afterLoad.counts().staff()).isEqualTo(5); // 1 admin + 4 sandbox staff
            assertThat(afterLoad.counts().students()).isEqualTo(15);
            assertThat(afterLoad.counts().guardians()).isEqualTo(8);
            assertThat(afterLoad.counts().sections()).isEqualTo(4);
            assertThat(afterLoad.counts().schedules()).isEqualTo(30);
            assertThat(findCheck(afterLoad, "golive.sandbox_cleared").status()).isEqualTo(CheckStatus.BLOCKER);

            // Calling loadSandboxData a second time is strictly idempotent
            service.loadSandboxData(ds, adminId);
            LaunchpadSnapshot afterSecondLoad = service.loadLaunchpad(ds, adminId);
            assertThat(afterSecondLoad.counts()).isEqualTo(afterLoad.counts());

            // Cannot mark district live while sandbox mode is active
            assertThatThrownBy(() -> service.markDistrictLive(ds, adminId))
                    .isInstanceOf(OnboardingValidationException.class)
                    .hasMessageContaining("Sandbox Mode");

            // Clear sandbox data and verify only sandbox:-tagged records are removed
            service.clearSandboxData(ds, adminId);

            LaunchpadSnapshot afterClear = service.loadLaunchpad(ds, adminId);
            assertThat(afterClear.state().sandboxMode()).isFalse();
            assertThat(afterClear.counts().schools()).isEqualTo(1); // Real school survived!
            assertThat(afterClear.counts().schoolYears()).isZero();
            assertThat(afterClear.counts().terms()).isZero();
            assertThat(afterClear.counts().staff()).isEqualTo(1); // Admin survived!
            assertThat(afterClear.counts().students()).isZero();
            assertThat(afterClear.counts().guardians()).isZero();
            assertThat(afterClear.counts().sections()).isZero();
            assertThat(afterClear.counts().schedules()).isZero();

            String survivingSchool = db.sql("SELECT name FROM dbo.schools").query(String.class).single();
            assertThat(survivingSchool).isEqualTo("Lakeshore High");

            Integer remainingSandboxTags = db.sql(
                    "SELECT COUNT(*) FROM dbo.onboarding_external_ids WHERE external_id LIKE N'sandbox:%'")
                    .query(Integer.class).single();
            assertThat(remainingSandboxTags).isZero();

            // Calling clearSandboxData when sandbox_mode == false is rejected
            assertThatThrownBy(() -> service.clearSandboxData(ds, adminId))
                    .isInstanceOf(OnboardingValidationException.class);

            // Committed live import job blocks loading sandbox data
            db.sql("""
                    INSERT INTO dbo.onboarding_import_jobs
                        (import_kind, file_name, file_sha256, status, created_by_user_id, committed_by_user_id, committed_at)
                    VALUES (N'csv_students', N'live_students.csv', ?, N'committed', ?, ?, SYSUTCDATETIME())
                    """).params("c".repeat(64), adminId, adminId).update();

            assertThatThrownBy(() -> service.loadSandboxData(ds, adminId))
                    .isInstanceOf(OnboardingValidationException.class)
                    .hasMessageContaining("committed");
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void markDistrictLiveEnforcesBlockersAndReopenSetupPreservesSandboxOff() throws Exception {
        String dbName = SharedSqlServer.createDatabase("onb_svc_golive");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "onb-live", "Keweenaw Area Schools");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
            long adminId = createUser(db, "admin@keweenaw.test", "Jordan Admin", "active");
            assignRole(db, adminId, "district_admin", null);

            // Blocked while required stages 1-4 have blockers
            assertThatThrownBy(() -> service.markDistrictLive(ds, adminId))
                    .isInstanceOf(OnboardingValidationException.class)
                    .hasMessageContaining("blocker");

            // Seed all required Stages 1-4 live operational data
            db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code, active) VALUES (?, N'Keweenaw High', N'91001', 1)")
                    .param(districtId).update();
            long schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id DESC").query(Long.class).single();

            db.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-2027', '2026-09-01', '2027-06-15', 1)")
                    .update();
            long yearId = db.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY id DESC").query(Long.class).single();

            db.sql("""
                    INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on, code, term_kind, is_current)
                    VALUES (?, NULL, N'Fall Semester', '2026-09-01', '2027-01-20', N'S1', N'semester', 1)
                    """).param(yearId).update();
            long termId = db.sql("SELECT TOP (1) id FROM dbo.terms ORDER BY id DESC").query(Long.class).single();

            // Weekday instructional day (2026-09-01 is Tuesday)
            db.sql("""
                    INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type, instructional_minutes)
                    VALUES (?, NULL, '2026-09-01', N'instructional', 375)
                    """).param(yearId).update();

            long teacherId = createUser(db, "teacher@keweenaw.test", "Sam Teacher", "active");
            assignRole(db, teacherId, "teacher", schoolId);

            db.sql("""
                    INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                    VALUES (?, N'K-1001', N'Maya', N'Sorensen', N'10', N'active')
                    """).param(schoolId).update();
            long studentId = db.sql("SELECT TOP (1) id FROM dbo.students ORDER BY id DESC").query(Long.class).single();

            db.sql("""
                    INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte)
                    VALUES (?, ?, ?, N'10', '2026-09-01', N'active', 1, N'home', 1.00)
                    """).params(studentId, schoolId, yearId).update();
            long enrollmentId = db.sql("SELECT TOP (1) id FROM dbo.enrollments ORDER BY id DESC").query(Long.class).single();

            db.sql("""
                    INSERT INTO dbo.grading_scales (school_id, name, is_default, scale_type, rules_json)
                    VALUES (NULL, N'Standard A-F', 1, N'letter', N'[{"letter":"A","minPct":90}]')
                    """).update();

            db.sql("""
                    INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active)
                    VALUES (?, ?, N'Regular Day', N'regular', 1, 1)
                    """).params(schoolId, yearId).update();
            long bellScheduleId = db.sql("SELECT TOP (1) id FROM dbo.bell_schedules ORDER BY id DESC").query(Long.class).single();

            db.sql("""
                    INSERT INTO dbo.bell_periods
                        (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, is_attendance_period, sort_order)
                    VALUES (?, 1, N'P1', N'Period 1', CAST('08:00:00' AS TIME(0)), CAST('08:55:00' AS TIME(0)), 55, 1, 1, 10)
                    """).param(bellScheduleId).update();
            long bellPeriodId = db.sql("SELECT TOP (1) id FROM dbo.bell_periods ORDER BY id DESC").query(Long.class).single();

            db.sql("""
                    INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, active)
                    VALUES (?, ?, N'ENG10', N'English 10', 1.00, 1)
                    """).params(districtId, schoolId).update();
            long courseId = db.sql("SELECT TOP (1) id FROM dbo.courses ORDER BY id DESC").query(Long.class).single();

            db.sql("""
                    INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, bell_period_id, room, active)
                    VALUES (?, ?, ?, ?, N'01', ?, N'105', 1)
                    """).params(yearId, termId, schoolId, courseId, bellPeriodId).update();
            long sectionId = db.sql("SELECT TOP (1) id FROM dbo.sections ORDER BY id DESC").query(Long.class).single();

            db.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                    .params(sectionId, teacherId).update();
            db.sql("""
                    INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, status)
                    VALUES (?, ?, ?, '2026-09-01', N'active')
                    """).params(studentId, sectionId, enrollmentId).update();

            LaunchpadSnapshot ready = service.loadLaunchpad(ds, adminId);
            assertThat(ready.blockerCount()).isZero();
            assertThat(findCheck(ready, "golive.zero_blockers").status()).isEqualTo(CheckStatus.COMPLETE);
            assertThat(findCheck(ready, "golive.sandbox_cleared").status()).isEqualTo(CheckStatus.COMPLETE);

            // Mark district live
            service.markDistrictLive(ds, adminId);

            LaunchpadSnapshot live = service.loadLaunchpad(ds, adminId);
            assertThat(live.state().status()).isEqualTo(LaunchStatus.LIVE);
            assertThat(live.state().sandboxMode()).isFalse();
            assertThat(live.state().launchedAt()).isNotNull();
            assertThat(findCheck(live, "golive.district_live").status()).isEqualTo(CheckStatus.COMPLETE);

            // Sandbox operations rejected while LIVE
            assertThatThrownBy(() -> service.loadSandboxData(ds, adminId))
                    .isInstanceOf(OnboardingValidationException.class);
            assertThatThrownBy(() -> service.clearSandboxData(ds, adminId))
                    .isInstanceOf(OnboardingValidationException.class);

            // Reopen setup returns to IN_SETUP and keeps sandbox_mode = 0
            service.reopenSetup(ds, adminId);
            LaunchpadSnapshot reopened = service.loadLaunchpad(ds, adminId);
            assertThat(reopened.state().status()).isEqualTo(LaunchStatus.IN_SETUP);
            assertThat(reopened.state().sandboxMode()).isFalse();
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    private static DataSource migrateFreshDistrict(String dbName, String slug, String name) {
        TenantDescriptor tenant = new TenantDescriptor(
                slug, name, Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        DataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient.create(ds)
                .sql("INSERT INTO dbo.districts (slug, name) VALUES (?, ?)")
                .params(slug, name)
                .update();
        return ds;
    }

    private static long createUser(JdbcClient db, String email, String displayName, String status) {
        db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, ?)")
                .params(email, displayName, status)
                .update();
        return db.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).single();
    }

    private static void assignRole(JdbcClient db, long userId, String roleKey, Long schoolId) {
        long roleId = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(userId, roleId).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(userId, roleId, schoolId).update();
        }
    }

    private static ReadinessCheck findCheck(LaunchpadSnapshot snapshot, String key) {
        return snapshot.stages().stream()
                .flatMap(s -> s.checks().stream())
                .filter(c -> key.equals(c.key()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing readiness check: " + key));
    }
}
