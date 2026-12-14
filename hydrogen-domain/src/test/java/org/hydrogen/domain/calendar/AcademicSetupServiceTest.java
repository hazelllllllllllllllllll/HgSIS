package org.hydrogen.domain.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.calendar.CalendarSetupModels.AttendanceCodeRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.CreateGradingPeriodCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.GradingPeriodRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.GradingScaleBandInput;
import org.hydrogen.domain.calendar.CalendarSetupModels.GradingScaleRecord;
import org.hydrogen.domain.calendar.CalendarSetupModels.SaveAttendanceCodeCommand;
import org.hydrogen.domain.calendar.CalendarSetupModels.SaveGradingScaleCommand;
import org.hydrogen.domain.grading.gradebook.GradingScaleRules;
import org.hydrogen.domain.grading.transcript.GradingScaleLoader;
import org.hydrogen.spi.grading.GradeBand;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link AcademicSetupService}:
 * grading period {@code open -> posted -> locked -> open (with unlockReason)} lifecycle + {@code record_changes}
 * audit, grading scale contiguity validation + live compatibility with {@link GradingScaleRules} and
 * {@link GradingScaleLoader}, and attendance code CRUD + safe delete refusal when referenced.
 */
class AcademicSetupServiceTest {

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static AcademicSetupService academicService;

    private static long districtId;
    private static long schoolId;
    private static long schoolYearId;
    private static long termId;
    private static long sectionId;
    private static long studentId;
    private static long districtAdminId;
    private static long teacherId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("academic_setup");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(
                new TenantDescriptor("acad", "Maple Creek Schools", Set.of("acad.test"),
                        SharedSqlServer.jdbcUrl(dbName), null,
                        SharedSqlServer.username(), SharedSqlServer.password(), null, null,
                        TenantDescriptor.STATUS_ACTIVE),
                ds);

        academicService = new AcademicSetupService(new CalendarAccessService(), new AppLockService());
        JdbcClient jdbc = JdbcClient.create(ds);

        districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'acad', N'Maple Creek Schools')");
        schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Maple High')");
        schoolYearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-07-01', '2027-06-30', 1)");
        termId = insert(jdbc, "INSERT INTO dbo.terms (school_year_id, name, code, starts_on, ends_on, is_current) "
                + "VALUES (" + schoolYearId + ", N'Semester 1', N'S1', '2026-09-01', '2027-01-22', 1)");
        long courseId = insert(jdbc, "INSERT INTO dbo.courses (district_id, course_code, title, credits) "
                + "VALUES (" + districtId + ", N'ENG101', N'English 9', 1.00)");
        sectionId = insert(jdbc, "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) "
                + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01')");
        studentId = insert(jdbc, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'AC-100', N'Avery', N'Stone', N'09', N'active')");

        districtAdminId = createUser(jdbc, "admin@acad.test", "District Admin", "district_admin", null);
        teacherId = createUser(jdbc, "teacher@acad.test", "Teacher", "teacher", schoolId);
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void gradingPeriodLifecycleAndAuditTrailWork() {
        GradingPeriodRecord mp1 = academicService.createGradingPeriod(ds, districtAdminId,
                new CreateGradingPeriodCommand(
                        schoolYearId, null, termId, "MP1", "Marking Period 1",
                        LocalDate.of(2026, 9, 1), LocalDate.of(2026, 11, 6),
                        Instant.parse("2026-11-10T22:00:00Z")));
        assertThat(mp1.status()).isEqualTo("open");

        GradingPeriodRecord posted = academicService.postGradingPeriod(ds, districtAdminId, mp1.id());
        assertThat(posted.status()).isEqualTo("posted");
        assertThat(posted.postedAt()).isNotNull();
        assertThat(posted.postedByUserId()).isEqualTo(districtAdminId);

        GradingPeriodRecord locked = academicService.lockGradingPeriod(ds, districtAdminId, mp1.id());
        assertThat(locked.status()).isEqualTo("locked");

        // Blank unlock reason is rejected.
        assertThatThrownBy(() -> academicService.unlockGradingPeriod(ds, districtAdminId, mp1.id(), "   "))
                .isInstanceOf(CalendarValidationException.class);

        GradingPeriodRecord reopened = academicService.unlockGradingPeriod(
                ds, districtAdminId, mp1.id(), "Grade correction approved by principal");
        assertThat(reopened.status()).isEqualTo("open");
        assertThat(reopened.unlockReason()).isEqualTo("Grade correction approved by principal");
        assertThat(reopened.unlockedByUserId()).isEqualTo(districtAdminId);

        // Verify dbo.record_changes captured lifecycle transitions with actor_user_id.
        List<String> statusChanges = JdbcClient.create(ds)
                .sql("""
                        SELECT CONCAT(operation, ':', ISNULL(old_value, 'null'), '->', ISNULL(new_value, 'null'), ':', actor_user_id)
                        FROM dbo.record_changes
                        WHERE table_name = N'grading_periods' AND record_id = ? AND column_name = N'status'
                        ORDER BY id
                        """)
                .param(mp1.id())
                .query(String.class)
                .list();
        assertThat(statusChanges).containsExactly(
                "INSERT:null->open:" + districtAdminId,
                "UPDATE:open->posted:" + districtAdminId,
                "UPDATE:posted->locked:" + districtAdminId,
                "UPDATE:locked->open:" + districtAdminId);

        // Teacher lacks academics.grading_setup -> CalendarAccessDeniedException.
        assertThatThrownBy(() -> academicService.lockGradingPeriod(ds, teacherId, mp1.id()))
                .isInstanceOf(CalendarAccessDeniedException.class);
    }

    @Test
    void gradingScaleContiguityValidationAndLiveLoaderCompatibility() {
        // Rejects non-zero floor.
        assertThatThrownBy(() -> AcademicSetupService.validateAndSerializeBands("letter", List.of(
                band("A", "90.00", "100.00", "4.000", true),
                band("B", "60.00", "89.99", "3.000", true))))
                .isInstanceOf(CalendarValidationException.class)
                .hasMessageContaining("0.00%");

        // Rejects gap between B- (80.00%) and C+ (79.00%).
        assertThatThrownBy(() -> AcademicSetupService.validateAndSerializeBands("letter", List.of(
                band("A", "90.00", "100.00", "4.000", true),
                band("B-", "80.00", "89.99", "2.700", true),
                band("C+", "70.00", "79.00", "2.300", true),
                band("E", "0.00", "69.99", "0.000", false))))
                .isInstanceOf(CalendarValidationException.class)
                .hasMessageContaining("Gap detected");

        // Rejects overlapping thresholds.
        assertThatThrownBy(() -> AcademicSetupService.validateAndSerializeBands("letter", List.of(
                band("A", "90.00", "100.00", "4.000", true),
                band("B", "80.00", "90.00", "3.000", true),
                band("E", "0.00", "79.99", "0.000", false))))
                .isInstanceOf(CalendarValidationException.class)
                .hasMessageContaining("Overlap detected");

        // Rejects duplicate letter marks.
        assertThatThrownBy(() -> AcademicSetupService.validateAndSerializeBands("letter", List.of(
                band("A", "90.00", "100.00", "4.000", true),
                band("a", "0.00", "89.99", "0.000", false))))
                .isInstanceOf(CalendarValidationException.class)
                .hasMessageContaining("Duplicate");

        // Persist valid contiguous scale as district default and prove BOTH GradingScaleRules and GradingScaleLoader parse it!
        GradingScaleRecord saved = academicService.createGradingScale(ds, districtAdminId,
                new SaveGradingScaleCommand(
                        null, null, "District Secondary A-E", true, "letter",
                        List.of(
                                new GradingScaleBandInput("A", new BigDecimal("93.00"), new BigDecimal("100.00"),
                                        new BigDecimal("4.000"), new BigDecimal("4.500"), new BigDecimal("5.000"), true),
                                new GradingScaleBandInput("B", new BigDecimal("83.00"), new BigDecimal("92.99"),
                                        new BigDecimal("3.000"), new BigDecimal("3.500"), new BigDecimal("4.000"), true),
                                new GradingScaleBandInput("C", new BigDecimal("73.00"), new BigDecimal("82.99"),
                                        new BigDecimal("2.000"), new BigDecimal("2.500"), new BigDecimal("3.000"), true),
                                new GradingScaleBandInput("D", new BigDecimal("60.00"), new BigDecimal("72.99"),
                                        new BigDecimal("1.000"), new BigDecimal("1.500"), new BigDecimal("2.000"), true),
                                new GradingScaleBandInput("E", new BigDecimal("0.00"), new BigDecimal("59.99"),
                                        new BigDecimal("0.000"), new BigDecimal("0.000"), new BigDecimal("0.000"), false))));

        assertThat(saved.isDefault()).isTrue();
        assertThat(saved.bands()).hasSize(5);

        GradingScaleRules.ResolvedScale rulesLoaded = GradingScaleRules.loadForSchool(JdbcClient.create(ds), schoolId);
        assertThat(rulesLoaded.scaleId()).isEqualTo(saved.id());
        assertThat(rulesLoaded.bands()).extracting(GradeBand::letter).containsExactly("A", "B", "C", "D", "E");
        assertThat(rulesLoaded.bands().getFirst().minPercent()).isEqualByComparingTo("93.00");

        List<GradeBand> transcriptLoaded = GradingScaleLoader.loadDefaultScale(ds, schoolId);
        assertThat(transcriptLoaded).extracting(GradeBand::letter).containsExactly("A", "B", "C", "D", "E");
        assertThat(transcriptLoaded.getLast().earnsCredit()).isFalse();
    }

    @Test
    void attendanceCodeCrudTruancyAndSafeDeleteRefusal() {
        // Create a custom field-trip code (unreferenced -> can be deleted).
        AttendanceCodeRecord ft = academicService.createAttendanceCode(ds, districtAdminId,
                new SaveAttendanceCodeCommand(
                        null, "FT", "Field trip", "school_related",
                        true, true, false, false, true, false, 90, true));
        assertThat(ft.code()).isEqualTo("FT");
        assertThat(ft.countsForCountDay()).isTrue();
        assertThat(ft.countsTowardTruancy()).isFalse();

        academicService.deleteAttendanceCode(ds, districtAdminId, ft.id());
        assertThat(academicService.findAttendanceCode(ds, ft.id())).isEmpty();

        // Create a truancy-counted code, reference it in dbo.attendance_records, and verify delete is REFUSED.
        AttendanceCodeRecord ua = academicService.createAttendanceCode(ds, districtAdminId,
                new SaveAttendanceCodeCommand(
                        null, "UA", "Unverified absence", "absent_unexcused",
                        false, false, true, false, false, true, 95, true));
        assertThat(ua.countsTowardTruancy()).isTrue();

        JdbcClient.create(ds).sql("""
                INSERT INTO dbo.attendance_records
                    (student_id, section_id, school_id, attendance_date, attendance_code_id, source)
                VALUES (?, ?, ?, ?, ?, N'teacher')
                """).params(studentId, sectionId, schoolId, Date.valueOf(LocalDate.of(2026, 9, 10)), ua.id()).update();

        assertThatThrownBy(() -> academicService.deleteAttendanceCode(ds, districtAdminId, ua.id()))
                .isInstanceOf(CalendarConflictException.class)
                .hasMessageContaining("Deactivate it instead");

        // Deactivating succeeds cleanly.
        AttendanceCodeRecord deactivated = academicService.toggleAttendanceCodeActive(ds, districtAdminId, ua.id(), false);
        assertThat(deactivated.active()).isFalse();
    }

    private static GradingScaleBandInput band(
            String letter, String min, String max, String gpa, boolean earnsCredit) {
        BigDecimal g = new BigDecimal(gpa);
        return new GradingScaleBandInput(letter, new BigDecimal(min), new BigDecimal(max), g, g, g, earnsCredit);
    }

    private static long createUser(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey).query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(uid, roleId, schoolId).update();
        return uid;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
