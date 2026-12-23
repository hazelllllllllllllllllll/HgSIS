package org.hydrogen.domain.schedulebuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.AttendanceMarkEntry;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.CreateBlockRequest;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.FlexWinBlock;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.FlexWinOffering;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.GenerateOfferingsRequest;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.GenerateOfferingsResult;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.OfferingRosterDetail;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.SignupRequest;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.SignupResult;
import org.hydrogen.domain.schedulebuilder.FlexWinModels.UpdateBlockRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration proofs for {@link FlexWinService} ({@code V093}):
 * <ul>
 *   <li>Permission scoping ({@code scheduling.flex_win}) across roles and schools;</li>
 *   <li>Block CRUD and idempotent dated offering generation across {@code dbo.rotation_days};</li>
 *   <li>Atomic sign-up &amp; mandate priority enforcement ({@code counselor_mandate > teacher_request >
 *       student_choice}), single-period conflict moves, and strict {@code max_seats} capacity;</li>
 *   <li>Atomic roll-call attendance marking, audit trigger coverage, and {@code sis_query} isolation on
 *       base tables vs. ownership-chained {@code reporting.flex_win_attendance_v}.</li>
 * </ul>
 */
class FlexWinServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static FlexWinService service;

    private static long schoolA;
    private static long schoolB;
    private static long yearId;
    private static long adminA;
    private static long counselorA;
    private static long teacherA;
    private static long clerkA;
    private static long teacherB;
    private static long periodFlex;
    private static long student1;
    private static long student2;
    private static long student3;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("flex_win_v093");
        tenant = new TenantDescriptor(
                "fw-a",
                "Flex WIN A",
                Set.of("fw-a.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(tenant.jdbcUrl());
        ds.setUsername(tenant.username());
        ds.setPassword(tenant.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);

        service = new FlexWinService();

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'fw-a', N'Flex WIN A')", "districts");
        yearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)",
                "school_years");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Oak Middle')",
                "schools");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Birch High')",
                "schools");

        adminA = userWithRole("admin@fw.test", "school_admin", schoolA);
        counselorA = userWithRole("counselor@fw.test", "counselor", schoolA);
        teacherA = userWithRole("teacher@fw.test", "teacher", schoolA);
        clerkA = userWithRole("clerk@fw.test", "attendance_clerk", schoolA);
        teacherB = userWithRole("teacherb@fw.test", "teacher", schoolB);

        long bellId = insert(
                "INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, is_default) VALUES ("
                        + schoolA + ", " + yearId + ", N'Regular', 1)",
                "bell_schedules");
        periodFlex = insert(
                "INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, sort_order) "
                        + "VALUES (" + bellId + ", 5, N'WIN', N'WIN Period', '13:00', '13:40', 40, 5)",
                "bell_periods");

        // Seed A/B rotation calendar for 3 consecutive school days.
        jdbc.sql("""
                        INSERT INTO dbo.rotation_days (school_id, school_year_id, calendar_date, in_session, day_code, bell_schedule_id)
                        VALUES (?, ?, '2026-10-05', 1, N'A', ?),
                               (?, ?, '2026-10-06', 1, N'B', ?),
                               (?, ?, '2026-10-07', 1, N'A', ?)
                        """)
                .params(schoolA, yearId, bellId, schoolA, yearId, bellId, schoolA, yearId, bellId)
                .update();

        student1 = studentAt(schoolA, yearId, "FW-1001", "Ava", "Patel", "08");
        student2 = studentAt(schoolA, yearId, "FW-1002", "Noah", "Kim", "08");
        student3 = studentAt(schoolA, yearId, "FW-1003", "Zoe", "Brooks", "08");
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void blockCrudRotationOfferingGenerationMandatePriorityRollCallAndReportingView() {
        // Attendance clerk lacks scheduling.flex_win; teacherB is scoped to schoolB only.
        assertThatThrownBy(() -> service.listBlocks(ds, clerkA, schoolA, false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.listBlocks(ds, teacherB, schoolA, false))
                .isInstanceOf(SecurityException.class);

        // 1. Create two Flex/WIN blocks at schoolA:
        //    - Math Lab (Day A only, max 2 seats, mandatePriority = true)
        //    - Robotics Enrichment (Daily, max 2 seats, mandatePriority = false)
        long mathBlockId = service.createBlock(ds, adminA, new CreateBlockRequest(
                schoolA, periodFlex, "A", "Algebra WIN Lab", FlexWinModels.CATEGORY_INTERVENTION,
                teacherA, "104", 2, true));
        long roboticsBlockId = service.createBlock(ds, counselorA, new CreateBlockRequest(
                schoolA, periodFlex, null, "Robotics Makerspace", FlexWinModels.CATEGORY_ENRICHMENT,
                counselorA, "108", 2, false));

        List<FlexWinBlock> blocks = service.listBlocks(ds, teacherA, schoolA, false);
        assertThat(blocks).hasSize(2);

        // Update block room cleanly.
        FlexWinBlock updatedBlock = service.updateBlock(ds, adminA, mathBlockId, new UpdateBlockRequest(
                periodFlex, "A", "Algebra WIN Lab", FlexWinModels.CATEGORY_REMEDIATION,
                teacherA, "104B", 2, true, true));
        assertThat(updatedBlock.room()).isEqualTo("104B");
        assertThat(updatedBlock.category()).isEqualTo(FlexWinModels.CATEGORY_REMEDIATION);

        // 2. Generate dated offerings across Oct 5 (A), Oct 6 (B), Oct 7 (A):
        //    Math Lab (Day A) -> 2 offerings (Oct 5, Oct 7)
        //    Robotics (Daily) -> 3 offerings (Oct 5, Oct 6, Oct 7)
        GenerateOfferingsResult gen1 = service.generateOfferings(ds, adminA, new GenerateOfferingsRequest(
                schoolA,
                LocalDate.of(2026, 10, 5),
                LocalDate.of(2026, 10, 7),
                Instant.parse("2026-10-01T12:00:00Z"),
                Instant.parse("2026-10-05T12:00:00Z")));
        assertThat(gen1.createdCount()).isEqualTo(5);
        assertThat(gen1.skippedExistingCount()).isZero();

        // Re-running generation is idempotent.
        GenerateOfferingsResult gen2 = service.generateOfferings(ds, adminA, new GenerateOfferingsRequest(
                schoolA,
                LocalDate.of(2026, 10, 5),
                LocalDate.of(2026, 10, 7),
                null,
                null));
        assertThat(gen2.createdCount()).isZero();
        assertThat(gen2.skippedExistingCount()).isEqualTo(5);

        List<FlexWinOffering> oct5Offerings = service.listOfferings(
                ds, teacherA, schoolA, LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 5));
        assertThat(oct5Offerings).hasSize(2);
        long mathOct5Id = oct5Offerings.stream()
                .filter(o -> o.flexWinBlockId() == mathBlockId)
                .findFirst().orElseThrow().id();
        long roboticsOct5Id = oct5Offerings.stream()
                .filter(o -> o.flexWinBlockId() == roboticsBlockId)
                .findFirst().orElseThrow().id();

        // 3. Enforce max_seats = 2 and priority hierarchy: counselor_mandate > teacher_request > student_choice.
        SignupResult s1 = service.assignStudent(ds, teacherA,
                new SignupRequest(mathOct5Id, student1, FlexWinModels.SOURCE_STUDENT_CHOICE));
        SignupResult s2 = service.assignStudent(ds, teacherA,
                new SignupRequest(mathOct5Id, student2, FlexWinModels.SOURCE_STUDENT_CHOICE));
        assertThat(s1.bumpedStudentId()).isNull();
        assertThat(s2.bumpedStudentId()).isNull();

        // 3rd student_choice fails because offering is full (2/2) and has no lower-priority seat to displace!
        assertThatThrownBy(() -> service.assignStudent(ds, teacherA,
                        new SignupRequest(mathOct5Id, student3, FlexWinModels.SOURCE_STUDENT_CHOICE)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("capacity");

        // Student3 signs up for Robotics on the same date/period, then counselor mandates Student3 into Math Lab:
        //   - Automatically removes Student3 from Robotics (movedFromOfferingId == roboticsOct5Id)
        //   - Displaces the most recent unmarked student_choice (student2) from Math Lab so seat count stays == 2!
        service.assignStudent(ds, teacherA,
                new SignupRequest(roboticsOct5Id, student3, FlexWinModels.SOURCE_STUDENT_CHOICE));
        SignupResult mandateRes = service.assignStudent(ds, counselorA,
                new SignupRequest(mathOct5Id, student3, FlexWinModels.SOURCE_COUNSELOR_MANDATE));
        assertThat(mandateRes.bumpedStudentId()).isEqualTo(student2);
        assertThat(mandateRes.movedFromOfferingId()).isEqualTo(roboticsOct5Id);

        // Lower-priority teacher_request cannot overwrite student3's counselor_mandate!
        assertThatThrownBy(() -> service.assignStudent(ds, teacherA,
                        new SignupRequest(mathOct5Id, student3, FlexWinModels.SOURCE_TEACHER_REQUEST)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("higher-priority");

        // Nor can teacher_request pull student3 out of Math Lab into Robotics on the same period!
        assertThatThrownBy(() -> service.assignStudent(ds, teacherA,
                        new SignupRequest(roboticsOct5Id, student3, FlexWinModels.SOURCE_TEACHER_REQUEST)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("higher-priority");

        // Verify seat count NEVER exceeded max_seats = 2.
        int enrolledCount = jdbc.sql("SELECT COUNT(*) FROM dbo.flex_win_signups WHERE offering_id = ?")
                .param(mathOct5Id)
                .query(Integer.class)
                .single();
        assertThat(enrolledCount).isEqualTo(2);

        // 4. Atomic roll-call attendance marking.
        int marked = service.markAttendance(ds, teacherA, mathOct5Id, List.of(
                new AttendanceMarkEntry(student1, FlexWinModels.ATTENDANCE_PRESENT),
                new AttendanceMarkEntry(student3, FlexWinModels.ATTENDANCE_TARDY)));
        assertThat(marked).isEqualTo(2);

        OfferingRosterDetail roster = service.getOfferingRoster(ds, teacherA, mathOct5Id).orElseThrow();
        assertThat(roster.offering().presentCount()).isEqualTo(1);
        assertThat(roster.offering().tardyCount()).isEqualTo(1);
        assertThat(roster.offering().unmarkedCount()).isZero();
        assertThat(roster.offering().mandateCount()).isEqualTo(1);
        assertThat(roster.roster()).hasSize(2);
        assertThat(roster.roster()).allSatisfy(su -> {
            assertThat(su.markedByUserId()).isEqualTo(teacherA);
            assertThat(su.markedAt()).isNotNull();
        });

        // Audit trigger logged signup attendance changes under teacherA.
        int audited = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'flex_win_signups' AND actor_user_id = ?
                        """)
                .param(teacherA)
                .query(Integer.class)
                .single();
        assertThat(audited).isGreaterThan(0);

        // 5. sis_query isolation: denied on base tables, scoped rows on reporting.flex_win_attendance_v.
        SisQueryRunner runner = new SisQueryRunner();
        assertThatThrownBy(() -> runner.queryAsUser(
                        tenant, adminA, "SELECT * FROM dbo.flex_win_signups", Duration.ofSeconds(5)))
                .hasCauseInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(229));

        var adminRows = runner.queryAsUser(
                tenant, adminA,
                "SELECT block_title, attendance_status FROM reporting.flex_win_attendance_v ORDER BY student_id",
                Duration.ofSeconds(5));
        assertThat(adminRows.rows()).hasSize(2);

        // Host teacherA sees their hosted block's attendance rows; schoolB teacherB sees 0 rows!
        var hostRows = runner.queryAsUser(
                tenant, teacherA,
                "SELECT block_title, attendance_status FROM reporting.flex_win_attendance_v",
                Duration.ofSeconds(5));
        assertThat(hostRows.rows()).hasSize(2);

        var otherSchoolRows = runner.queryAsUser(
                tenant, teacherB,
                "SELECT block_title FROM reporting.flex_win_attendance_v",
                Duration.ofSeconds(5));
        assertThat(otherSchoolRows.rows()).isEmpty();

        // Deactivate block cleanly.
        service.deactivateBlock(ds, adminA, roboticsBlockId);
        assertThat(service.listBlocks(ds, adminA, schoolA, false)).hasSize(1);
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert(
                "INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey)
                .update();
        return uid;
    }

    private static long studentAt(long schoolId, long yearId, String sisId, String first, String last, String grade) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'" + grade + "')",
                "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolId, yearId)
                .update();
        return sid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)")
                .param("dbo." + table)
                .query(Long.class)
                .single();
    }
}
