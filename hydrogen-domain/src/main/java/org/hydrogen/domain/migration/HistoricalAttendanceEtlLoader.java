package org.hydrogen.domain.migration;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Objects;
import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry;
import org.hydrogen.domain.migration.MigrationModels.LoadRowOutcome;
import org.hydrogen.domain.migration.MigrationModels.StagedRowRecord;
import org.hydrogen.migrate.historical.AttendanceTranscriptSpecs;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalRowSpec;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link HistoricalDomainLoader} implementation for historical daily attendance
 * ({@link HistoricalDomain#ATTENDANCE_DAILY} -> {@code dbo.daily_attendances}) and historical period attendance
 * ({@link HistoricalDomain#ATTENDANCE_PERIOD} -> {@code dbo.attendance_records}).
 *
 * <p>Enforces:
 * <ul>
 *   <li>Natural-key idempotency on {@code (student_id, attendance_date)} for daily attendance and
 *       {@code (student_id, section_id, attendance_date)} for period attendance;</li>
 *   <li>Clerk-override preservation ({@code clerk_override = 1} on {@code dbo.daily_attendances} returns
 *       {@link LoadRowOutcome#SKIPPED}) and clerk-lock preservation ({@code clerk_locked = 1} on
 *       {@code dbo.attendance_records} returns {@link LoadRowOutcome#SKIPPED});</li>
 *   <li>{@code source = N'import'} on every inserted or updated {@code dbo.attendance_records} row;</li>
 *   <li>Full rollback safety using {@code SCOPE_IDENTITY()} (never {@code OUTPUT INSERTED.id}) and Jackson 3
 *       {@code priorSnapshotJson} restoration on {@code UPDATE} reversal.</li>
 * </ul>
 */
public final class HistoricalAttendanceEtlLoader implements HistoricalDomainLoader {

    public static final String TABLE_DAILY_ATTENDANCES = "dbo.daily_attendances";
    public static final String TABLE_ATTENDANCE_RECORDS = "dbo.attendance_records";

    private static final String IMPORT_SOURCE = "import";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HistoricalDomain domain;
    private final HistoricalRowSpec rowSpec;

    /** Creates a loader for {@link HistoricalDomain#ATTENDANCE_DAILY}. */
    public static HistoricalAttendanceEtlLoader dailyLoader() {
        return new HistoricalAttendanceEtlLoader(HistoricalDomain.ATTENDANCE_DAILY);
    }

    /** Creates a loader for {@link HistoricalDomain#ATTENDANCE_PERIOD}. */
    public static HistoricalAttendanceEtlLoader periodLoader() {
        return new HistoricalAttendanceEtlLoader(HistoricalDomain.ATTENDANCE_PERIOD);
    }

    public HistoricalAttendanceEtlLoader(HistoricalDomain domain) {
        this.domain = Objects.requireNonNull(domain, "domain");
        this.rowSpec = switch (domain) {
            case ATTENDANCE_DAILY -> AttendanceTranscriptSpecs.attendanceDailySpec();
            case ATTENDANCE_PERIOD -> AttendanceTranscriptSpecs.attendancePeriodSpec();
            default -> throw new IllegalArgumentException(
                    "HistoricalAttendanceEtlLoader supports only ATTENDANCE_DAILY and ATTENDANCE_PERIOD, got: "
                            + domain.code());
        };
    }

    @Override
    public HistoricalDomain domain() {
        return domain;
    }

    @Override
    public HistoricalRowSpec rowSpec() {
        return rowSpec;
    }

    @Override
    public LoadRowOutcome applyRow(
            Connection conn,
            long actorUserId,
            long batchId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(row, "row");
        Objects.requireNonNull(recorder, "recorder");
        return switch (domain) {
            case ATTENDANCE_DAILY -> applyDailyRow(conn, row, recorder);
            case ATTENDANCE_PERIOD -> applyPeriodRow(conn, actorUserId, row, recorder);
            default -> throw new IllegalStateException("Unsupported attendance domain: " + domain.code());
        };
    }

    @Override
    public void rollbackAppliedKey(Connection conn, long actorUserId, AppliedKeyEntry key) throws SQLException {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(key, "key");
        if (TABLE_DAILY_ATTENDANCES.equalsIgnoreCase(key.targetTable())) {
            rollbackDailyAttendance(conn, key);
        } else if (TABLE_ATTENDANCE_RECORDS.equalsIgnoreCase(key.targetTable())) {
            rollbackPeriodAttendance(conn, key);
        } else {
            throw new IllegalArgumentException("Unexpected target table for attendance rollback: " + key.targetTable());
        }
    }

    // ---- 1. ATTENDANCE_DAILY (dbo.daily_attendances) ---------------------------------------------------

    private record StudentRef(long id, long defaultSchoolId) {}

    private record ExistingDailyRow(
            long id,
            long homeSchoolId,
            String dailyStatus,
            int minutesPresent,
            int minutesScheduled,
            BigDecimal attendanceRatio,
            boolean clerkOverride,
            Long overrideCodeId,
            Long overrideByUserId,
            LocalDateTime computedAt) {}

    record DailyAttendanceSnapshot(
            long homeSchoolId,
            String dailyStatus,
            int minutesPresent,
            int minutesScheduled,
            String attendanceRatio,
            boolean clerkOverride,
            Long overrideCodeId,
            Long overrideByUserId,
            String computedAt) {}

    private LoadRowOutcome applyDailyRow(
            Connection conn,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        String sisId = requireField(row, "student_sis_id");
        LocalDate attendanceDate = parseRequiredDate(row, "attendance_date");
        String dailyStatus = requireField(row, "daily_status").toLowerCase(Locale.ROOT);
        BigDecimal attendanceRatio = parseExactDecimal(requireField(row, "attendance_ratio"), 4);
        int minutesPresent = parseOptionalInt(row.field("minutes_present"), 0);
        int minutesScheduled = parseOptionalInt(row.field("minutes_scheduled"), 0);

        StudentRef student = resolveStudent(conn, sisId, row.sourceLine());
        long homeSchoolId = resolveDailyHomeSchoolId(conn, student, attendanceDate, row.field("school_code"),
                row.sourceLine());

        ExistingDailyRow existing = findExistingDaily(conn, student.id(), attendanceDate);
        if (existing != null) {
            if (existing.clerkOverride()) {
                return LoadRowOutcome.SKIPPED;
            }
            if (existing.homeSchoolId() == homeSchoolId
                    && existing.dailyStatus().equalsIgnoreCase(dailyStatus)
                    && existing.minutesPresent() == minutesPresent
                    && existing.minutesScheduled() == minutesScheduled
                    && decimalsEqual(existing.attendanceRatio(), attendanceRatio)) {
                return LoadRowOutcome.SKIPPED;
            }

            DailyAttendanceSnapshot prior = new DailyAttendanceSnapshot(
                    existing.homeSchoolId(),
                    existing.dailyStatus(),
                    existing.minutesPresent(),
                    existing.minutesScheduled(),
                    existing.attendanceRatio().setScale(4, RoundingMode.UNNECESSARY).toPlainString(),
                    existing.clerkOverride(),
                    existing.overrideCodeId(),
                    existing.overrideByUserId(),
                    existing.computedAt() == null ? null : existing.computedAt().toString());
            String priorJson = JSON.writeValueAsString(prior);

            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.daily_attendances
                    SET home_school_id = ?,
                        daily_status = ?,
                        minutes_present = ?,
                        minutes_scheduled = ?,
                        attendance_ratio = ?,
                        computed_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, homeSchoolId);
                upd.setString(2, dailyStatus);
                upd.setInt(3, minutesPresent);
                upd.setInt(4, minutesScheduled);
                upd.setBigDecimal(5, attendanceRatio);
                upd.setLong(6, existing.id());
                upd.executeUpdate();
            }

            recorder.recordUpdate(row.id(), TABLE_DAILY_ATTENDANCES, existing.id(), priorJson);
            return LoadRowOutcome.UPDATED;
        }

        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.daily_attendances (
                    student_id, home_school_id, attendance_date, daily_status,
                    minutes_present, minutes_scheduled, attendance_ratio,
                    clerk_override, override_code_id, override_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, NULL, NULL);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, student.id());
            ps.setLong(2, homeSchoolId);
            ps.setDate(3, Date.valueOf(attendanceDate));
            ps.setString(4, dailyStatus);
            ps.setInt(5, minutesPresent);
            ps.setInt(6, minutesScheduled);
            ps.setBigDecimal(7, attendanceRatio);
        });

        recorder.recordInsert(row.id(), TABLE_DAILY_ATTENDANCES, insertedId);
        return LoadRowOutcome.INSERTED;
    }

    private void rollbackDailyAttendance(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            try (PreparedStatement del = conn.prepareStatement(
                    "DELETE FROM dbo.daily_attendances WHERE id = ?")) {
                del.setLong(1, key.targetRecordId());
                del.executeUpdate();
            }
            return;
        }
        if (key.isUpdate()) {
            DailyAttendanceSnapshot snap = JSON.readValue(key.priorSnapshotJson(), DailyAttendanceSnapshot.class);
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.daily_attendances
                    SET home_school_id = ?,
                        daily_status = ?,
                        minutes_present = ?,
                        minutes_scheduled = ?,
                        attendance_ratio = ?,
                        clerk_override = ?,
                        override_code_id = ?,
                        override_by_user_id = ?,
                        computed_at = COALESCE(?, computed_at),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, snap.homeSchoolId());
                upd.setString(2, snap.dailyStatus());
                upd.setInt(3, snap.minutesPresent());
                upd.setInt(4, snap.minutesScheduled());
                upd.setBigDecimal(5, new BigDecimal(snap.attendanceRatio()));
                upd.setBoolean(6, snap.clerkOverride());
                setNullableLong(upd, 7, snap.overrideCodeId());
                setNullableLong(upd, 8, snap.overrideByUserId());
                setNullableDateTime(upd, 9, snap.computedAt());
                upd.setLong(10, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- 2. ATTENDANCE_PERIOD (dbo.attendance_records) -------------------------------------------------

    private record SectionRef(long id, long schoolId, Long hostSchoolId) {
        long effectiveAttendanceSchoolId() {
            return hostSchoolId != null ? hostSchoolId : schoolId;
        }
    }

    private record ExistingPeriodRow(
            long id,
            long schoolId,
            long attendanceCodeId,
            Integer minutesPresent,
            Integer minutesPossible,
            String comment,
            String source,
            Long recordedByUserId,
            LocalDateTime recordedAt,
            boolean clerkLocked) {}

    record PeriodAttendanceSnapshot(
            long schoolId,
            long attendanceCodeId,
            Integer minutesPresent,
            Integer minutesPossible,
            String comment,
            String source,
            Long recordedByUserId,
            String recordedAt) {}

    private LoadRowOutcome applyPeriodRow(
            Connection conn,
            long actorUserId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        String sisId = requireField(row, "student_sis_id");
        LocalDate attendanceDate = parseRequiredDate(row, "attendance_date");
        String attendanceCode = requireField(row, "attendance_code");
        Integer minutesPresent = parseNullableInt(row.field("minutes_present"));
        Integer minutesPossible = parseNullableInt(row.field("minutes_possible"));
        String comment = blankToNull(row.field("comment"));

        StudentRef student = resolveStudent(conn, sisId, row.sourceLine());
        long attendanceCodeId = resolveAttendanceCodeId(conn, attendanceCode, row.sourceLine());
        SectionRef section = resolveSection(
                conn,
                row.field("section_id"),
                row.field("school_year"),
                row.field("course_code"),
                row.field("section_number"),
                row.field("school_code"),
                student.defaultSchoolId(),
                row.sourceLine());
        long effectiveSchoolId = section.effectiveAttendanceSchoolId();

        ExistingPeriodRow existing = findExistingPeriod(conn, student.id(), section.id(), attendanceDate);
        if (existing != null) {
            if (existing.clerkLocked()) {
                return LoadRowOutcome.SKIPPED;
            }
            if (existing.schoolId() == effectiveSchoolId
                    && existing.attendanceCodeId() == attendanceCodeId
                    && Objects.equals(existing.minutesPresent(), minutesPresent)
                    && Objects.equals(existing.minutesPossible(), minutesPossible)
                    && Objects.equals(existing.comment(), comment)
                    && IMPORT_SOURCE.equalsIgnoreCase(existing.source())) {
                return LoadRowOutcome.SKIPPED;
            }

            PeriodAttendanceSnapshot prior = new PeriodAttendanceSnapshot(
                    existing.schoolId(),
                    existing.attendanceCodeId(),
                    existing.minutesPresent(),
                    existing.minutesPossible(),
                    existing.comment(),
                    existing.source(),
                    existing.recordedByUserId(),
                    existing.recordedAt() == null ? null : existing.recordedAt().toString());
            String priorJson = JSON.writeValueAsString(prior);

            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.attendance_records
                    SET school_id = ?,
                        attendance_code_id = ?,
                        minutes_present = ?,
                        minutes_possible = ?,
                        comment = ?,
                        source = N'import',
                        recorded_by_user_id = ?,
                        recorded_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, effectiveSchoolId);
                upd.setLong(2, attendanceCodeId);
                setNullableInt(upd, 3, minutesPresent);
                setNullableInt(upd, 4, minutesPossible);
                setNullableString(upd, 5, comment);
                upd.setLong(6, actorUserId);
                upd.setLong(7, existing.id());
                upd.executeUpdate();
            }

            recorder.recordUpdate(row.id(), TABLE_ATTENDANCE_RECORDS, existing.id(), priorJson);
            return LoadRowOutcome.UPDATED;
        }

        long insertedId = insertReturningId(conn, """
                SET NOCOUNT ON;
                INSERT INTO dbo.attendance_records (
                    student_id, section_id, school_id, attendance_date, attendance_code_id,
                    minutes_present, minutes_possible, comment, source,
                    recorded_by_user_id, clerk_locked, locked_by_user_id, locked_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'import', ?, 0, NULL, NULL);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """, ps -> {
            ps.setLong(1, student.id());
            ps.setLong(2, section.id());
            ps.setLong(3, effectiveSchoolId);
            ps.setDate(4, Date.valueOf(attendanceDate));
            ps.setLong(5, attendanceCodeId);
            setNullableInt(ps, 6, minutesPresent);
            setNullableInt(ps, 7, minutesPossible);
            setNullableString(ps, 8, comment);
            ps.setLong(9, actorUserId);
        });

        recorder.recordInsert(row.id(), TABLE_ATTENDANCE_RECORDS, insertedId);
        return LoadRowOutcome.INSERTED;
    }

    private void rollbackPeriodAttendance(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            try (PreparedStatement del = conn.prepareStatement(
                    "DELETE FROM dbo.attendance_records WHERE id = ?")) {
                del.setLong(1, key.targetRecordId());
                del.executeUpdate();
            }
            return;
        }
        if (key.isUpdate()) {
            PeriodAttendanceSnapshot snap = JSON.readValue(key.priorSnapshotJson(), PeriodAttendanceSnapshot.class);
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.attendance_records
                    SET school_id = ?,
                        attendance_code_id = ?,
                        minutes_present = ?,
                        minutes_possible = ?,
                        comment = ?,
                        source = ?,
                        recorded_by_user_id = ?,
                        recorded_at = COALESCE(?, recorded_at),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, snap.schoolId());
                upd.setLong(2, snap.attendanceCodeId());
                setNullableInt(upd, 3, snap.minutesPresent());
                setNullableInt(upd, 4, snap.minutesPossible());
                setNullableString(upd, 5, snap.comment());
                upd.setString(6, snap.source());
                setNullableLong(upd, 7, snap.recordedByUserId());
                setNullableDateTime(upd, 8, snap.recordedAt());
                upd.setLong(9, key.targetRecordId());
                upd.executeUpdate();
            }
        }
    }

    // ---- Shared JDBC Lookup & Binding Helpers ----------------------------------------------------------

    private static StudentRef resolveStudent(Connection conn, String sisId, int sourceLine) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, school_id
                FROM dbo.students
                WHERE sis_id COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                """)) {
            ps.setString(1, sisId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": student could not be resolved in dbo.students");
                }
                return new StudentRef(rs.getLong("id"), rs.getLong("school_id"));
            }
        }
    }

    private static long resolveDailyHomeSchoolId(
            Connection conn,
            StudentRef student,
            LocalDate attendanceDate,
            String schoolCode,
            int sourceLine) throws SQLException {
        if (!schoolCode.isEmpty()) {
            return resolveSchoolId(conn, schoolCode, sourceLine);
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) school_id
                FROM dbo.enrollments
                WHERE student_id = ?
                  AND is_primary = 1
                  AND start_date <= ?
                  AND (end_date IS NULL OR end_date >= ?)
                ORDER BY start_date DESC, id DESC
                """)) {
            ps.setLong(1, student.id());
            Date sqlDate = Date.valueOf(attendanceDate);
            ps.setDate(2, sqlDate);
            ps.setDate(3, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("school_id");
                }
            }
        }
        return student.defaultSchoolId();
    }

    private static long resolveSchoolId(Connection conn, String schoolCode, int sourceLine) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.schools
                WHERE state_school_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                   OR name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY CASE WHEN state_school_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT THEN 0 ELSE 1 END,
                         id ASC
                """)) {
            ps.setString(1, schoolCode);
            ps.setString(2, schoolCode);
            ps.setString(3, schoolCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": school_code could not be resolved in dbo.schools");
                }
                return rs.getLong("id");
            }
        }
    }

    private static long resolveAttendanceCodeId(Connection conn, String code, int sourceLine) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.attendance_codes
                WHERE code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY active DESC, id ASC
                """)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": attendance_code could not be resolved in dbo.attendance_codes");
                }
                return rs.getLong("id");
            }
        }
    }

    private static long resolveSchoolYearId(Connection conn, String schoolYear, int sourceLine) throws SQLException {
        String full = AttendanceTranscriptSpecs.canonicalSchoolYear(schoolYear);
        String shortForm = AttendanceTranscriptSpecs.shortSchoolYear(schoolYear);
        if (full.isEmpty()) {
            throw new IllegalStateException("Line " + sourceLine + ": invalid school_year");
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.school_years
                WHERE name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                   OR name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            ps.setString(1, full);
            ps.setString(2, shortForm);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": school_year could not be resolved in dbo.school_years");
                }
                return rs.getLong("id");
            }
        }
    }

    private static SectionRef resolveSection(
            Connection conn,
            String rawSectionId,
            String schoolYear,
            String courseCode,
            String sectionNumber,
            String schoolCode,
            long preferredSchoolId,
            int sourceLine) throws SQLException {
        if (!rawSectionId.isEmpty()) {
            long sectionId = Long.parseLong(rawSectionId);
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id, school_id, host_school_id
                    FROM dbo.sections
                    WHERE id = ?
                    """)) {
                ps.setLong(1, sectionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException(
                                "Line " + sourceLine + ": section_id could not be resolved in dbo.sections");
                    }
                    return new SectionRef(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            nullableLong(rs, "host_school_id"));
                }
            }
        }

        long schoolYearId = resolveSchoolYearId(conn, schoolYear, sourceLine);
        if (!schoolCode.isEmpty()) {
            long schoolId = resolveSchoolId(conn, schoolCode, sourceLine);
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT TOP (1) s.id, s.school_id, s.host_school_id
                    FROM dbo.sections AS s
                    JOIN dbo.courses AS c ON c.id = s.course_id
                    WHERE s.school_year_id = ?
                      AND s.school_id = ?
                      AND c.course_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                      AND s.section_number COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                    ORDER BY s.active DESC, s.id ASC
                    """)) {
                ps.setLong(1, schoolYearId);
                ps.setLong(2, schoolId);
                ps.setString(3, courseCode);
                ps.setString(4, sectionNumber);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException(
                                "Line " + sourceLine + ": section could not be resolved in dbo.sections");
                    }
                    return new SectionRef(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            nullableLong(rs, "host_school_id"));
                }
            }
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) s.id, s.school_id, s.host_school_id
                FROM dbo.sections AS s
                JOIN dbo.courses AS c ON c.id = s.course_id
                WHERE s.school_year_id = ?
                  AND c.course_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND s.section_number COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY CASE WHEN s.school_id = ? THEN 0 ELSE 1 END, s.active DESC, s.id ASC
                """)) {
            ps.setLong(1, schoolYearId);
            ps.setString(2, courseCode);
            ps.setString(3, sectionNumber);
            ps.setLong(4, preferredSchoolId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException(
                            "Line " + sourceLine + ": section could not be resolved in dbo.sections");
                }
                return new SectionRef(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        nullableLong(rs, "host_school_id"));
            }
        }
    }

    private static ExistingDailyRow findExistingDaily(
            Connection conn,
            long studentId,
            LocalDate attendanceDate) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, home_school_id, daily_status, minutes_present, minutes_scheduled,
                       attendance_ratio, clerk_override, override_code_id, override_by_user_id, computed_at
                FROM dbo.daily_attendances
                WHERE student_id = ? AND attendance_date = ?
                """)) {
            ps.setLong(1, studentId);
            ps.setDate(2, Date.valueOf(attendanceDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExistingDailyRow(
                        rs.getLong("id"),
                        rs.getLong("home_school_id"),
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getInt("minutes_scheduled"),
                        rs.getBigDecimal("attendance_ratio"),
                        rs.getBoolean("clerk_override"),
                        nullableLong(rs, "override_code_id"),
                        nullableLong(rs, "override_by_user_id"),
                        rs.getObject("computed_at", LocalDateTime.class));
            }
        }
    }

    private static ExistingPeriodRow findExistingPeriod(
            Connection conn,
            long studentId,
            long sectionId,
            LocalDate attendanceDate) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, school_id, attendance_code_id, minutes_present, minutes_possible,
                       comment, source, recorded_by_user_id, recorded_at, clerk_locked
                FROM dbo.attendance_records
                WHERE student_id = ? AND section_id = ? AND attendance_date = ?
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, sectionId);
            ps.setDate(3, Date.valueOf(attendanceDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExistingPeriodRow(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getLong("attendance_code_id"),
                        nullableInt(rs, "minutes_present"),
                        nullableInt(rs, "minutes_possible"),
                        rs.getString("comment"),
                        rs.getString("source"),
                        nullableLong(rs, "recorded_by_user_id"),
                        rs.getObject("recorded_at", LocalDateTime.class),
                        rs.getBoolean("clerk_locked"));
            }
        }
    }

    @FunctionalInterface
    private interface SqlBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private static long insertReturningId(Connection conn, String sql, SqlBinder binder) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            boolean hasResult = ps.execute();
            while (!hasResult && ps.getUpdateCount() != -1) {
                hasResult = ps.getMoreResults();
            }
            if (!hasResult) {
                throw new SQLException("Expected generated SCOPE_IDENTITY() result set");
            }
            try (ResultSet rs = ps.getResultSet()) {
                if (!rs.next()) {
                    throw new SQLException("Empty generated SCOPE_IDENTITY() result set");
                }
                return rs.getLong(1);
            }
        }
    }

    private static String requireField(StagedRowRecord row, String name) {
        String val = row.field(name);
        if (val.isEmpty()) {
            throw new IllegalStateException("Line " + row.sourceLine() + ": missing required field " + name);
        }
        return val;
    }

    private static LocalDate parseRequiredDate(StagedRowRecord row, String name) {
        String raw = requireField(row, name);
        return HistoricalRowSpec.parseDate(raw)
                .orElseThrow(() -> new IllegalStateException(
                        "Line " + row.sourceLine() + ": invalid date for " + name));
    }

    private static BigDecimal parseExactDecimal(String raw, int scale) {
        return new BigDecimal(raw).stripTrailingZeros().setScale(scale, RoundingMode.UNNECESSARY);
    }

    private static int parseOptionalInt(String raw, int defaultValue) {
        return raw == null || raw.isEmpty() ? defaultValue : Integer.parseInt(raw);
    }

    private static Integer parseNullableInt(String raw) {
        return raw == null || raw.isEmpty() ? null : Integer.valueOf(raw);
    }

    private static String blankToNull(String raw) {
        return raw == null || raw.isEmpty() ? null : raw;
    }

    private static boolean decimalsEqual(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.compareTo(b) == 0;
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static Integer nullableInt(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.INTEGER);
        } else {
            ps.setInt(idx, val);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }

    private static void setNullableDateTime(PreparedStatement ps, int idx, String isoDateTime) throws SQLException {
        if (isoDateTime == null || isoDateTime.isBlank()) {
            ps.setNull(idx, Types.TIMESTAMP);
        } else {
            ps.setObject(idx, LocalDateTime.parse(isoDateTime));
        }
    }
}
