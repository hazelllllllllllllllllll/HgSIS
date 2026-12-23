package org.hydrogen.domain.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.migration.MigrationModels.CommitBatchResult;
import org.hydrogen.domain.migration.MigrationModels.RollbackBatchResult;
import org.hydrogen.domain.migration.MigrationModels.StageBatchResult;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live SQL Server end-to-end verification for Wave 7 Track 16B ({@code T3-01}):
 * {@link HistoricalAttendanceEtlLoader}, {@link HistoricalTranscriptEtlLoader}, and
 * {@link HistoricalAttendanceTranscriptConfig} orchestrated through {@link MigrationStagingService}.
 *
 * <p>Proves dry-run validation -> atomic commit -> idempotent re-run (both SHA-256 duplicate detection and
 * reordered-CSV zero-duplicate re-run) -> clerk override / clerk lock / amended-transcript preservation ->
 * deterministic reverse-order rollback across all 4 domains ({@code ATTENDANCE_DAILY},
 * {@code ATTENDANCE_PERIOD}, {@code TRANSCRIPT_HISTORY}, {@code TERM_MARKS}).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HistoricalAttendanceTranscriptEtlTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-10-05T15:00:00Z"), ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static MigrationStagingService service;

    private static long districtAdminId;
    private static long clerkUserId;
    private static long homeSchoolId;
    private static long hostSchoolId;
    private static long year2023Id;
    private static long year2024Id;
    private static long student1Id;
    private static long student2Id;
    private static long sectionHomeId;
    private static long sectionHostId;
    private static long gradingPeriodS1Id;
    private static long codePresentId;
    private static long codeExcusedId;
    private static long codeTardyId;

    private static long existingDailyOverrideId;
    private static long existingDailyUpdatableId;
    private static long existingPeriodLockedId;
    private static long existingPeriodUpdatableId;
    private static long existingTranscriptAmendedId;
    private static long existingTranscriptUpdatableId;
    private static long existingTermMarkDraftId;

    @BeforeAll
    static void migrateAndSeed() {
        dbName = SharedSqlServer.createDatabase("t301_att_trans_etl");
        ds = pool(dbName);
        jdbc = JdbcClient.create(ds);

        TenantDescriptor tenant = new TenantDescriptor(
                "att-trans-test", "Historical Attendance Transcript Test District", Set.of("att-trans.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        // Wire all 4 domain loaders via HistoricalAttendanceTranscriptConfig.
        HistoricalAttendanceTranscriptConfig config = new HistoricalAttendanceTranscriptConfig();
        List<HistoricalDomainLoader> loaders = List.of(
                config.historicalAttendanceDailyLoader(),
                config.historicalAttendancePeriodLoader(),
                config.historicalTranscriptHistoryLoader(),
                config.historicalTermMarksLoader());
        service = new MigrationStagingService(loaders, new AppLockService(), FIXED_CLOCK);

        long districtId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.districts (slug, name) VALUES (N'att-trans-test', N'Historical Test District');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """);

        homeSchoolId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.schools (district_id, name, state_school_code, entity_type)
                VALUES (?, N'Central High School', N'01001', N'lea_school');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, districtId);

        hostSchoolId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.schools (district_id, name, state_school_code, entity_type)
                VALUES (?, N'Regional Career Tech Center', N'02002', N'unique_education_provider');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, districtId);

        districtAdminId = userWithRole("dadmin@att-trans.test", "District Admin", "district_admin");
        clerkUserId = userWithRole("clerk@att-trans.test", "Attendance Clerk", "school_admin");

        // Deliberately mix short (2023-24) and full (2024-2025) school_years.name formats.
        year2023Id = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                VALUES (N'2023-24', '2023-08-28', '2024-06-14', 0);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """);
        year2024Id = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                VALUES (N'2024-2025', '2024-08-26', '2025-06-13', 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """);

        student1Id = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (?, N'S-2001', N'Avery', N'Johnson', N'11', N'active');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, homeSchoolId);
        student2Id = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (?, N'S-2002', N'Jordan', N'Patel', N'11', N'active');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, homeSchoolId);

        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, end_date, status, is_primary)
                VALUES (?, ?, ?, '2024-08-26', '2025-06-13', N'active', 1),
                       (?, ?, ?, '2024-08-26', '2025-06-13', N'active', 1)
                """).params(student1Id, homeSchoolId, year2024Id, student2Id, homeSchoolId, year2024Id).update();

        long algCourseId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, gpa_weight_tier)
                VALUES (?, ?, N'ALG101', N'Algebra I', 1.00, N'standard');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, districtId, homeSchoolId);

        long cteCourseId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, gpa_weight_tier)
                VALUES (?, ?, N'CTE301', N'Robotics Engineering', 1.00, N'honors');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, districtId, homeSchoolId);

        sectionHomeId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number)
                VALUES (?, ?, NULL, ?, N'01');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, year2024Id, homeSchoolId, algCourseId);

        sectionHostId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number)
                VALUES (?, ?, ?, ?, N'02');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, year2024Id, homeSchoolId, hostSchoolId, cteCourseId);

        gradingPeriodS1Id = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status)
                VALUES (?, ?, N'S1', N'Semester 1', '2024-08-26', '2025-01-17', N'posted');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, year2024Id, homeSchoolId);

        codePresentId = attendanceCodeId("P");
        codeExcusedId = attendanceCodeId("E");
        codeTardyId = attendanceCodeId("T");

        // Pre-seed daily attendance: one clerk_override = 1 (must skip), one updatable (must update & restore).
        existingDailyOverrideId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.daily_attendances (
                    student_id, home_school_id, attendance_date, daily_status,
                    minutes_present, minutes_scheduled, attendance_ratio,
                    clerk_override, override_code_id, override_by_user_id
                ) VALUES (?, ?, '2024-10-01', N'absent_excused', 0, 360, 0.0000, 1, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, student1Id, homeSchoolId, codeExcusedId, clerkUserId);

        existingDailyUpdatableId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.daily_attendances (
                    student_id, home_school_id, attendance_date, daily_status,
                    minutes_present, minutes_scheduled, attendance_ratio, clerk_override
                ) VALUES (?, ?, '2024-10-01', N'tardy', 180, 360, 0.5000, 0);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, student2Id, homeSchoolId);

        // Pre-seed period attendance: one clerk_locked = 1 (must skip), one updatable teacher row.
        existingPeriodLockedId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.attendance_records (
                    student_id, section_id, school_id, attendance_date, attendance_code_id,
                    minutes_present, minutes_possible, comment, source,
                    recorded_by_user_id, clerk_locked, locked_by_user_id, locked_at
                ) VALUES (?, ?, ?, '2024-10-01', ?, 0, 50, N'Clerk verified excuse', N'clerk', ?, 1, ?, SYSUTCDATETIME());
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, student1Id, sectionHomeId, homeSchoolId, codeExcusedId, clerkUserId, clerkUserId);

        existingPeriodUpdatableId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.attendance_records (
                    student_id, section_id, school_id, attendance_date, attendance_code_id,
                    minutes_present, minutes_possible, comment, source, recorded_by_user_id, clerk_locked
                ) VALUES (?, ?, ?, '2024-10-01', ?, 35, 50, N'Initial teacher mark', N'teacher', ?, 0);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, student2Id, sectionHomeId, homeSchoolId, codeTardyId, clerkUserId);

        // Pre-seed transcript entries: one amended (must skip), one posted (must update & restore).
        existingTranscriptAmendedId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.transcript_entries (
                    student_id, school_year_id, school_id, course_code, course_title, term_label,
                    letter_grade, percentage, gpa_points, weighted_gpa_points,
                    credits_attempted, credits_earned, course_level, status, posted_by_user_id, amended_at
                ) VALUES (?, ?, ?, N'ALG101', N'Algebra I', N'S1', N'A', 95.000, 4.000, 4.000,
                          0.50, 0.50, N'regular', N'amended', ?, SYSUTCDATETIME());
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, student1Id, year2023Id, homeSchoolId, clerkUserId);

        existingTranscriptUpdatableId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.transcript_entries (
                    student_id, school_year_id, school_id, course_code, course_title, term_label,
                    letter_grade, percentage, gpa_points, weighted_gpa_points,
                    credits_attempted, credits_earned, course_level, status, posted_by_user_id
                ) VALUES (?, ?, ?, N'ALG101', N'Algebra I', N'S1', N'B', 84.000, 3.000, 3.000,
                          0.50, 0.50, N'regular', N'posted', ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, student2Id, year2023Id, homeSchoolId, clerkUserId);

        // Pre-seed term mark: draft mark that will be updated to approved and restored to draft on rollback.
        existingTermMarkDraftId = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.term_marks (
                    student_id, section_id, grading_period_id, school_year_id, school_id,
                    percentage, letter_grade, gpa_points, credits_attempted, credits_earned,
                    comment, status
                ) VALUES (?, ?, ?, ?, ?, 88.000, N'B+', 3.300, 0.50, 0.50, N'Prior draft', N'draft');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, student2Id, sectionHomeId, gradingPeriodS1Id, year2024Id, homeSchoolId);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void attendanceDailyDryRunCommitIdempotentRerunClerkOverridePreservationAndRollback() {
        assertThat(service.supportedDomains()).containsExactlyInAnyOrder(
                HistoricalDomain.ATTENDANCE_DAILY,
                HistoricalDomain.ATTENDANCE_PERIOD,
                HistoricalDomain.TRANSCRIPT_HISTORY,
                HistoricalDomain.TERM_MARKS);

        // Dry-run error blocks commit.
        byte[] badCsv = """
                student_sis_id,attendance_date,daily_status,attendance_ratio
                S-2001,2024-10-02,present,1.5000
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult badStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ATTENDANCE_DAILY, "daily_bad.csv", badCsv);
        assertThat(badStage.report().isReady()).isFalse();
        assertThatThrownBy(() -> service.commitBatch(ds, districtAdminId, badStage.batch().id()))
                .isInstanceOf(IllegalStateException.class);

        // Valid CSV: 1 skipped (clerk_override=1), 1 updated, 1 inserted.
        byte[] csv = """
                student_sis_id,attendance_date,daily_status,attendance_ratio,minutes_present,minutes_scheduled
                S-2001,2024-10-01,present,1.0000,360,360
                S-2002,2024-10-01,present,1.0000,360,360
                S-2001,2024-10-02,half_day_present,0.5000,180,360
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult staged = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ATTENDANCE_DAILY, "daily_2024.csv", csv);
        assertThat(staged.report().isReady()).isTrue();

        CommitBatchResult committed = service.commitBatch(ds, districtAdminId, staged.batch().id());
        assertThat(committed.alreadyCommitted()).isFalse();
        assertThat(committed.inserts()).isEqualTo(1);
        assertThat(committed.updates()).isEqualTo(1);
        assertThat(committed.skips()).isEqualTo(1);
        assertThat(committed.appliedKeysRecorded()).isEqualTo(2);

        // Clerk override row must remain completely untouched.
        record DailyState(String status, int present, int scheduled, BigDecimal ratio, boolean override) {}
        DailyState overridden = jdbc.sql("""
                        SELECT daily_status, minutes_present, minutes_scheduled, attendance_ratio, clerk_override
                        FROM dbo.daily_attendances WHERE id = ?
                        """)
                .param(existingDailyOverrideId)
                .query((rs, n) -> new DailyState(
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getInt("minutes_scheduled"),
                        rs.getBigDecimal("attendance_ratio"),
                        rs.getBoolean("clerk_override")))
                .single();
        assertThat(overridden.status()).isEqualTo("absent_excused");
        assertThat(overridden.override()).isTrue();
        assertThat(overridden.ratio()).isEqualByComparingTo("0.0000");

        // Updated row reflects new values.
        DailyState updated = jdbc.sql("""
                        SELECT daily_status, minutes_present, minutes_scheduled, attendance_ratio, clerk_override
                        FROM dbo.daily_attendances WHERE id = ?
                        """)
                .param(existingDailyUpdatableId)
                .query((rs, n) -> new DailyState(
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getInt("minutes_scheduled"),
                        rs.getBigDecimal("attendance_ratio"),
                        rs.getBoolean("clerk_override")))
                .single();
        assertThat(updated.status()).isEqualTo("present");
        assertThat(updated.present()).isEqualTo(360);
        assertThat(updated.ratio()).isEqualByComparingTo("1.0000");
        assertThat(count("dbo.daily_attendances")).isEqualTo(3);

        // Idempotent re-run #1: identical SHA-256 returns existing committed batch.
        StageBatchResult dupSha = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ATTENDANCE_DAILY, "daily_copy.csv", csv);
        assertThat(dupSha.duplicateCommittedBatch()).isTrue();
        assertThat(dupSha.existingCommittedBatchId()).isEqualTo(staged.batch().id());

        // Idempotent re-run #2: reordered CSV (different SHA-256) skips all 3 rows with zero mutations.
        byte[] reorderedCsv = """
                attendance_date,student_sis_id,daily_status,attendance_ratio,minutes_present,minutes_scheduled
                2024-10-02,S-2001,half_day_present,0.5000,180,360
                2024-10-01,S-2002,present,1.0000,360,360
                2024-10-01,S-2001,present,1.0000,360,360
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult rerunStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ATTENDANCE_DAILY, "daily_reordered.csv", reorderedCsv);
        CommitBatchResult rerunCommit = service.commitBatch(ds, districtAdminId, rerunStage.batch().id());
        assertThat(rerunCommit.inserts()).isZero();
        assertThat(rerunCommit.updates()).isZero();
        assertThat(rerunCommit.skips()).isEqualTo(3);
        assertThat(rerunCommit.appliedKeysRecorded()).isZero();
        assertThat(count("dbo.daily_attendances")).isEqualTo(3);

        // Full rollback of original batch deletes inserted row and restores updated row to exact prior snapshot.
        RollbackBatchResult rolledBack = service.rollbackBatch(ds, districtAdminId, staged.batch().id());
        assertThat(rolledBack.alreadyRolledBack()).isFalse();
        assertThat(rolledBack.keysReversed()).isEqualTo(2);
        assertThat(count("dbo.daily_attendances")).isEqualTo(2);

        DailyState restored = jdbc.sql("""
                        SELECT daily_status, minutes_present, minutes_scheduled, attendance_ratio, clerk_override
                        FROM dbo.daily_attendances WHERE id = ?
                        """)
                .param(existingDailyUpdatableId)
                .query((rs, n) -> new DailyState(
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getInt("minutes_scheduled"),
                        rs.getBigDecimal("attendance_ratio"),
                        rs.getBoolean("clerk_override")))
                .single();
        assertThat(restored.status()).isEqualTo("tardy");
        assertThat(restored.present()).isEqualTo(180);
        assertThat(restored.scheduled()).isEqualTo(360);
        assertThat(restored.ratio()).isEqualByComparingTo("0.5000");
        assertThat(restored.override()).isFalse();
    }

    @Test
    @Order(2)
    void attendancePeriodCommitHostSchoolSourceImportClerkLockedPreservationIdempotencyAndRollback() {
        byte[] csv = """
                student_sis_id,school_year,course_code,section_number,attendance_date,attendance_code,minutes_present,minutes_possible,comment
                S-2001,2024-25,ALG101,01,2024-10-01,P,50,50,Should not overwrite locked row
                S-2002,2024-2025,ALG101,01,2024-10-01,P,50,50,Updated from legacy export
                S-2001,2024-2025,CTE301,02,2024-10-02,T,40,50,Cross campus mark
                """.getBytes(StandardCharsets.UTF_8);

        StageBatchResult staged = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ATTENDANCE_PERIOD, "period_2024.csv", csv);
        assertThat(staged.report().isReady()).isTrue();

        CommitBatchResult committed = service.commitBatch(ds, districtAdminId, staged.batch().id());
        assertThat(committed.inserts()).isEqualTo(1);
        assertThat(committed.updates()).isEqualTo(1);
        assertThat(committed.skips()).isEqualTo(1);
        assertThat(committed.appliedKeysRecorded()).isEqualTo(2);

        record PeriodState(long schoolId, long codeId, Integer minPres, String source, String comment, boolean locked) {}

        // Clerk-locked row preserved untouched.
        PeriodState locked = jdbc.sql("""
                        SELECT school_id, attendance_code_id, minutes_present, source, comment, clerk_locked
                        FROM dbo.attendance_records WHERE id = ?
                        """)
                .param(existingPeriodLockedId)
                .query((rs, n) -> new PeriodState(
                        rs.getLong("school_id"),
                        rs.getLong("attendance_code_id"),
                        rs.getObject("minutes_present", Integer.class),
                        rs.getString("source"),
                        rs.getString("comment"),
                        rs.getBoolean("clerk_locked")))
                .single();
        assertThat(locked.locked()).isTrue();
        assertThat(locked.codeId()).isEqualTo(codeExcusedId);
        assertThat(locked.source()).isEqualTo("clerk");
        assertThat(locked.comment()).isEqualTo("Clerk verified excuse");

        // Updated row now has source='import' and code P.
        PeriodState updated = jdbc.sql("""
                        SELECT school_id, attendance_code_id, minutes_present, source, comment, clerk_locked
                        FROM dbo.attendance_records WHERE id = ?
                        """)
                .param(existingPeriodUpdatableId)
                .query((rs, n) -> new PeriodState(
                        rs.getLong("school_id"),
                        rs.getLong("attendance_code_id"),
                        rs.getObject("minutes_present", Integer.class),
                        rs.getString("source"),
                        rs.getString("comment"),
                        rs.getBoolean("clerk_locked")))
                .single();
        assertThat(updated.codeId()).isEqualTo(codePresentId);
        assertThat(updated.source()).isEqualTo("import");
        assertThat(updated.minPres()).isEqualTo(50);

        // Inserted cross-campus row records host_school_id as attendance school_id and source='import'.
        PeriodState inserted = jdbc.sql("""
                        SELECT school_id, attendance_code_id, minutes_present, source, comment, clerk_locked
                        FROM dbo.attendance_records
                        WHERE student_id = ? AND section_id = ? AND attendance_date = '2024-10-02'
                        """)
                .params(student1Id, sectionHostId)
                .query((rs, n) -> new PeriodState(
                        rs.getLong("school_id"),
                        rs.getLong("attendance_code_id"),
                        rs.getObject("minutes_present", Integer.class),
                        rs.getString("source"),
                        rs.getString("comment"),
                        rs.getBoolean("clerk_locked")))
                .single();
        assertThat(inserted.schoolId()).isEqualTo(hostSchoolId);
        assertThat(inserted.codeId()).isEqualTo(codeTardyId);
        assertThat(inserted.source()).isEqualTo("import");
        assertThat(inserted.minPres()).isEqualTo(40);
        assertThat(count("dbo.attendance_records")).isEqualTo(3);

        // Idempotent re-run with reordered CSV causes zero writes.
        byte[] reordered = """
                attendance_code,student_sis_id,school_year,course_code,section_number,attendance_date,minutes_present,minutes_possible,comment
                T,S-2001,2024-25,CTE301,02,2024-10-02,40,50,Cross campus mark
                P,S-2002,2024-25,ALG101,01,2024-10-01,50,50,Updated from legacy export
                P,S-2001,2024-2025,ALG101,01,2024-10-01,50,50,Should not overwrite locked row
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult rerunStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ATTENDANCE_PERIOD, "period_reordered.csv", reordered);
        CommitBatchResult rerunCommit = service.commitBatch(ds, districtAdminId, rerunStage.batch().id());
        assertThat(rerunCommit.inserts()).isZero();
        assertThat(rerunCommit.updates()).isZero();
        assertThat(rerunCommit.skips()).isEqualTo(3);

        // Rollback removes inserted row and restores teacher mark exactly.
        RollbackBatchResult rolledBack = service.rollbackBatch(ds, districtAdminId, staged.batch().id());
        assertThat(rolledBack.keysReversed()).isEqualTo(2);
        assertThat(count("dbo.attendance_records")).isEqualTo(2);

        PeriodState restored = jdbc.sql("""
                        SELECT school_id, attendance_code_id, minutes_present, source, comment, clerk_locked
                        FROM dbo.attendance_records WHERE id = ?
                        """)
                .param(existingPeriodUpdatableId)
                .query((rs, n) -> new PeriodState(
                        rs.getLong("school_id"),
                        rs.getLong("attendance_code_id"),
                        rs.getObject("minutes_present", Integer.class),
                        rs.getString("source"),
                        rs.getString("comment"),
                        rs.getBoolean("clerk_locked")))
                .single();
        assertThat(restored.codeId()).isEqualTo(codeTardyId);
        assertThat(restored.source()).isEqualTo("teacher");
        assertThat(restored.minPres()).isEqualTo(35);
        assertThat(restored.comment()).isEqualTo("Initial teacher mark");
    }

    @Test
    @Order(3)
    void transcriptHistoryCommitMultiYearTransferAmendedPreservationIdempotencyAndRollback() {
        // Dry-run blocks credits_earned > credits_attempted.
        byte[] badCsv = """
                student_sis_id,school_year,course_code,course_title,term_label,letter_grade,credits_attempted,credits_earned,gpa_points
                S-2001,2024-2025,ENG201,English 10,S1,A,0.50,1.00,4.000
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult badStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.TRANSCRIPT_HISTORY, "transcript_bad.csv", badCsv);
        assertThat(badStage.report().isReady()).isFalse();
        assertThatThrownBy(() -> service.commitBatch(ds, districtAdminId, badStage.batch().id()))
                .isInstanceOf(IllegalStateException.class);

        // Valid multi-year CSV:
        // - S-2001 2023-24 ALG101 S1 is 'amended' -> skipped
        // - S-2002 2023-24 ALG101 S1 is 'posted' -> updated (matches short year name '2023-24' from '2023-2024')
        // - S-2001 2024-25 BIO201 S2 is new transfer AP course -> inserted (matches '2024-2025')
        byte[] csv = """
                student_sis_id,school_year,course_code,course_title,term_label,letter_grade,percentage,credits_attempted,credits_earned,gpa_points,weighted_gpa_points,course_level,is_transfer,transfer_school_name,mmc_sub_requirement
                S-2001,2023-2024,ALG101,Algebra I,S1,C,75.000,0.50,0.50,2.000,2.000,regular,false,,algebra_1
                S-2002,2023-2024,ALG101,Algebra I Honors,S1,B+,88.500,0.50,0.50,3.300,3.800,honors,false,,algebra_1
                S-2001,2024-25,BIO201,AP Biology,S2,A,96.250,0.50,0.50,4.000,5.000,ap,true,Westside Prep,biology
                """.getBytes(StandardCharsets.UTF_8);

        StageBatchResult staged = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.TRANSCRIPT_HISTORY, "transcript_hist.csv", csv);
        assertThat(staged.report().isReady()).isTrue();

        CommitBatchResult committed = service.commitBatch(ds, districtAdminId, staged.batch().id());
        assertThat(committed.inserts()).isEqualTo(1);
        assertThat(committed.updates()).isEqualTo(1);
        assertThat(committed.skips()).isEqualTo(1);
        assertThat(committed.appliedKeysRecorded()).isEqualTo(2);

        record TranscriptState(
                String grade,
                BigDecimal pct,
                BigDecimal gpa,
                BigDecimal weighted,
                BigDecimal earned,
                boolean transfer,
                String transferSchool,
                String status,
                String mmc) {}

        // Amended transcript entry untouched.
        TranscriptState amended = jdbc.sql("""
                        SELECT letter_grade, percentage, gpa_points, weighted_gpa_points, credits_earned,
                               is_transfer, transfer_school_name, status, mmc_sub_requirement
                        FROM dbo.transcript_entries WHERE id = ?
                        """)
                .param(existingTranscriptAmendedId)
                .query((rs, n) -> new TranscriptState(
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("percentage"),
                        rs.getBigDecimal("gpa_points"),
                        rs.getBigDecimal("weighted_gpa_points"),
                        rs.getBigDecimal("credits_earned"),
                        rs.getBoolean("is_transfer"),
                        rs.getString("transfer_school_name"),
                        rs.getString("status"),
                        rs.getString("mmc_sub_requirement")))
                .single();
        assertThat(amended.status()).isEqualTo("amended");
        assertThat(amended.grade()).isEqualTo("A");
        assertThat(amended.gpa()).isEqualByComparingTo("4.000");

        // Inserted transfer entry has exact BigDecimal values and transfer metadata.
        TranscriptState inserted = jdbc.sql("""
                        SELECT letter_grade, percentage, gpa_points, weighted_gpa_points, credits_earned,
                               is_transfer, transfer_school_name, status, mmc_sub_requirement
                        FROM dbo.transcript_entries
                        WHERE student_id = ? AND school_year_id = ? AND course_code = N'BIO201'
                        """)
                .params(student1Id, year2024Id)
                .query((rs, n) -> new TranscriptState(
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("percentage"),
                        rs.getBigDecimal("gpa_points"),
                        rs.getBigDecimal("weighted_gpa_points"),
                        rs.getBigDecimal("credits_earned"),
                        rs.getBoolean("is_transfer"),
                        rs.getString("transfer_school_name"),
                        rs.getString("status"),
                        rs.getString("mmc_sub_requirement")))
                .single();
        assertThat(inserted.grade()).isEqualTo("A");
        assertThat(inserted.pct()).isEqualByComparingTo("96.250");
        assertThat(inserted.gpa()).isEqualByComparingTo("4.000");
        assertThat(inserted.weighted()).isEqualByComparingTo("5.000");
        assertThat(inserted.earned()).isEqualByComparingTo("0.50");
        assertThat(inserted.transfer()).isTrue();
        assertThat(inserted.transferSchool()).isEqualTo("Westside Prep");
        assertThat(inserted.mmc()).isEqualTo("biology");

        // Idempotent re-run with reordered CSV -> 0 inserts, 0 updates, 3 skips.
        byte[] reordered = """
                term_label,student_sis_id,school_year,course_code,course_title,letter_grade,percentage,credits_attempted,credits_earned,gpa_points,weighted_gpa_points,course_level,is_transfer,transfer_school_name,mmc_sub_requirement
                S2,S-2001,2024-2025,BIO201,AP Biology,A,96.25,0.5,0.5,4,5,ap,1,Westside Prep,biology
                S1,S-2002,2023-24,ALG101,Algebra I Honors,B+,88.5,0.5,0.5,3.3,3.8,honors,0,,algebra_1
                S1,S-2001,2023-24,ALG101,Algebra I,C,75,0.5,0.5,2,2,regular,0,,algebra_1
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult rerunStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.TRANSCRIPT_HISTORY, "transcript_reordered.csv", reordered);
        CommitBatchResult rerunCommit = service.commitBatch(ds, districtAdminId, rerunStage.batch().id());
        assertThat(rerunCommit.inserts()).isZero();
        assertThat(rerunCommit.updates()).isZero();
        assertThat(rerunCommit.skips()).isEqualTo(3);

        // Full rollback removes inserted transfer entry and restores updated entry.
        RollbackBatchResult rolledBack = service.rollbackBatch(ds, districtAdminId, staged.batch().id());
        assertThat(rolledBack.keysReversed()).isEqualTo(2);
        assertThat(count("dbo.transcript_entries")).isEqualTo(2);

        TranscriptState restored = jdbc.sql("""
                        SELECT letter_grade, percentage, gpa_points, weighted_gpa_points, credits_earned,
                               is_transfer, transfer_school_name, status, mmc_sub_requirement
                        FROM dbo.transcript_entries WHERE id = ?
                        """)
                .param(existingTranscriptUpdatableId)
                .query((rs, n) -> new TranscriptState(
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("percentage"),
                        rs.getBigDecimal("gpa_points"),
                        rs.getBigDecimal("weighted_gpa_points"),
                        rs.getBigDecimal("credits_earned"),
                        rs.getBoolean("is_transfer"),
                        rs.getString("transfer_school_name"),
                        rs.getString("status"),
                        rs.getString("mmc_sub_requirement")))
                .single();
        assertThat(restored.grade()).isEqualTo("B");
        assertThat(restored.pct()).isEqualByComparingTo("84.000");
        assertThat(restored.gpa()).isEqualByComparingTo("3.000");
        assertThat(restored.weighted()).isEqualByComparingTo("3.000");
        assertThat(restored.mmc()).isNull();
    }

    @Test
    @Order(4)
    void termMarksCommitApprovedStatusIdempotencyRollbackAndAuditAttribution() {
        byte[] csv = """
                student_sis_id,school_year,course_code,section_number,grading_period_code,letter_grade,percentage,gpa_points,credits_attempted,credits_earned,comment
                S-2001,2024-25,ALG101,01,S1,A,95.500,4.000,0.50,0.50,Imported final mark
                S-2002,2024-2025,ALG101,01,S1,A-,91.500,3.700,0.50,0.50,Promoted to approved
                """.getBytes(StandardCharsets.UTF_8);

        StageBatchResult staged = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.TERM_MARKS, "term_marks_2024.csv", csv);
        assertThat(staged.report().isReady()).isTrue();

        CommitBatchResult committed = service.commitBatch(ds, districtAdminId, staged.batch().id());
        assertThat(committed.inserts()).isEqualTo(1);
        assertThat(committed.updates()).isEqualTo(1);
        assertThat(committed.skips()).isZero();
        assertThat(committed.appliedKeysRecorded()).isEqualTo(2);

        record TermMarkState(
                String grade,
                BigDecimal pct,
                BigDecimal gpa,
                String status,
                Long approvedBy,
                boolean hasApprovedAt,
                String comment) {}

        TermMarkState inserted = jdbc.sql("""
                        SELECT letter_grade, percentage, gpa_points, status, approved_by_user_id,
                               CASE WHEN approved_at IS NOT NULL THEN 1 ELSE 0 END AS has_approved_at,
                               comment
                        FROM dbo.term_marks
                        WHERE student_id = ? AND section_id = ? AND grading_period_id = ?
                        """)
                .params(student1Id, sectionHomeId, gradingPeriodS1Id)
                .query((rs, n) -> new TermMarkState(
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("percentage"),
                        rs.getBigDecimal("gpa_points"),
                        rs.getString("status"),
                        rs.getObject("approved_by_user_id", Long.class),
                        rs.getInt("has_approved_at") == 1,
                        rs.getString("comment")))
                .single();
        assertThat(inserted.grade()).isEqualTo("A");
        assertThat(inserted.pct()).isEqualByComparingTo("95.500");
        assertThat(inserted.gpa()).isEqualByComparingTo("4.000");
        assertThat(inserted.status()).isEqualTo("approved");
        assertThat(inserted.approvedBy()).isEqualTo(districtAdminId);
        assertThat(inserted.hasApprovedAt()).isTrue();

        TermMarkState updated = jdbc.sql("""
                        SELECT letter_grade, percentage, gpa_points, status, approved_by_user_id,
                               CASE WHEN approved_at IS NOT NULL THEN 1 ELSE 0 END AS has_approved_at,
                               comment
                        FROM dbo.term_marks WHERE id = ?
                        """)
                .param(existingTermMarkDraftId)
                .query((rs, n) -> new TermMarkState(
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("percentage"),
                        rs.getBigDecimal("gpa_points"),
                        rs.getString("status"),
                        rs.getObject("approved_by_user_id", Long.class),
                        rs.getInt("has_approved_at") == 1,
                        rs.getString("comment")))
                .single();
        assertThat(updated.grade()).isEqualTo("A-");
        assertThat(updated.pct()).isEqualByComparingTo("91.500");
        assertThat(updated.status()).isEqualTo("approved");
        assertThat(updated.approvedBy()).isEqualTo(districtAdminId);

        // Idempotent re-run with reordered CSV -> 0 inserts, 0 updates, 2 skips.
        byte[] reordered = """
                grading_period_code,student_sis_id,school_year,course_code,section_number,letter_grade,percentage,gpa_points,credits_attempted,credits_earned,comment
                S1,S-2002,2024-25,ALG101,01,A-,91.5,3.7,0.5,0.5,Promoted to approved
                S1,S-2001,2024-2025,ALG101,01,A,95.5,4,0.5,0.5,Imported final mark
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult rerunStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.TERM_MARKS, "term_marks_reordered.csv", reordered);
        CommitBatchResult rerunCommit = service.commitBatch(ds, districtAdminId, rerunStage.batch().id());
        assertThat(rerunCommit.inserts()).isZero();
        assertThat(rerunCommit.updates()).isZero();
        assertThat(rerunCommit.skips()).isEqualTo(2);

        // Reconciliation JSON must remain PII-free.
        String reconJson = service.exportReconciliationJson(ds, districtAdminId, staged.batch().id());
        JsonNode recon = JSON.readTree(reconJson);
        assertThat(recon.path("domain").asText()).isEqualTo("term_marks");
        assertThat(recon.path("appliedCounts").path("inserts").asInt()).isEqualTo(1);
        assertThat(recon.path("appliedCounts").path("updates").asInt()).isEqualTo(1);
        assertThat(reconJson)
                .doesNotContain("S-2001")
                .doesNotContain("S-2002");

        // Full rollback removes inserted term mark and restores original draft row.
        RollbackBatchResult rolledBack = service.rollbackBatch(ds, districtAdminId, staged.batch().id());
        assertThat(rolledBack.keysReversed()).isEqualTo(2);
        assertThat(count("dbo.term_marks")).isEqualTo(1);

        TermMarkState restored = jdbc.sql("""
                        SELECT letter_grade, percentage, gpa_points, status, approved_by_user_id,
                               CASE WHEN approved_at IS NOT NULL THEN 1 ELSE 0 END AS has_approved_at,
                               comment
                        FROM dbo.term_marks WHERE id = ?
                        """)
                .param(existingTermMarkDraftId)
                .query((rs, n) -> new TermMarkState(
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("percentage"),
                        rs.getBigDecimal("gpa_points"),
                        rs.getString("status"),
                        rs.getObject("approved_by_user_id", Long.class),
                        rs.getInt("has_approved_at") == 1,
                        rs.getString("comment")))
                .single();
        assertThat(restored.grade()).isEqualTo("B+");
        assertThat(restored.pct()).isEqualByComparingTo("88.000");
        assertThat(restored.gpa()).isEqualByComparingTo("3.300");
        assertThat(restored.status()).isEqualTo("draft");
        assertThat(restored.approvedBy()).isNull();
        assertThat(restored.hasApprovedAt()).isFalse();
        assertThat(restored.comment()).isEqualTo("Prior draft");

        // Verify dbo.record_changes captured actor-attributed mutations across all 4 target tables.
        for (String table : List.of(
                "daily_attendances",
                "attendance_records",
                "transcript_entries",
                "term_marks")) {
            int audited = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.record_changes
                            WHERE table_name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                              AND actor_user_id = ?
                            """)
                    .params(table, districtAdminId)
                    .query(Integer.class)
                    .single();
            assertThat(audited).as("record_changes actor attribution on %s", table).isPositive();
        }
    }

    // ---- Test Helpers ----------------------------------------------------------------------------------

    private static long attendanceCodeId(String code) {
        return jdbc.sql("""
                        SELECT id FROM dbo.attendance_codes
                        WHERE code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        """)
                .param(code)
                .query(Long.class)
                .single();
    }

    private static long insertId(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }

    private static int count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }

    private static long userWithRole(String email, String displayName, String roleKey) {
        long uid = insertId("""
                SET NOCOUNT ON;
                INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, email, displayName);
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, NULL, 1
                FROM dbo.roles AS r
                WHERE r.role_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                """).params(uid, roleKey).update();
        return uid;
    }

    private static HikariDataSource pool(String db) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        cfg.setUsername(SharedSqlServer.username());
        cfg.setPassword(SharedSqlServer.password());
        cfg.setMaximumPoolSize(6);
        return new HikariDataSource(cfg);
    }
}
