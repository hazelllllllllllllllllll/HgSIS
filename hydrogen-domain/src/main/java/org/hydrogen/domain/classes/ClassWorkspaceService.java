package org.hydrogen.domain.classes;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.attendance.SeatingChartModels;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassHeaderContext;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassMessagingView;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassRosterStudent;
import org.hydrogen.domain.classes.ClassWorkspaceModels.ClassSubBinderView;
import org.hydrogen.domain.classes.ClassWorkspaceModels.SwitchableClass;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Domain service for the Unified Class Workspace ({@code /classes/**}), shared {@code Class Name} switcher context,
 * Roster &amp; Support view, per-section Digital Sub Binder, and Messages &amp; Reports summary.
 *
 * <p><b>Smart-Board-Safe Privacy Invariant:</b>
 * <ul>
 *   <li>{@link #loadRosterAndSupport} executes <b>zero</b> queries against {@code dbo.support_plans},
 *       {@code dbo.plan_accommodations}, {@code dbo.health_alerts}, or {@code dbo.student_el_profiles} unless
 *       {@code deskMode == true && !privacyBlurred}.</li>
 *   <li>When {@code !deskMode || privacyBlurred}, every student's {@code hasIep}, {@code has504},
 *       {@code hasHealthAlert}, and {@code hasEl} flags are strictly {@code false} and {@code accommodationSummary}
 *       is {@code null}.</li>
 * </ul>
 */
@Service
public class ClassWorkspaceService {

    private static final int MAX_ACCESSIBLE_CLASSES = 500;
    private static final int MAX_EMERGENCY_NOTES_LEN = 2000;
    private static final int MAX_ROOM_ROUTINES_LEN = 8000;
    private static final int MAX_RELIABLE_HELPERS_LEN = 500;
    private static final int MAX_NEIGHBOR_CONTACT_LEN = 200;
    private static final BigDecimal SEVENTY = new BigDecimal("70");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final DateTimeFormatter DOB_FORMAT = DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);

    private static final String ASSIGNED_TEACHER_PREDICATE = """
            EXISTS (
                SELECT 1
                FROM dbo.section_teachers st
                JOIN dbo.users tu ON tu.id = st.user_id AND tu.status = N'active'
                WHERE st.section_id = s.id
                  AND st.user_id = ?
                  AND st.active = 1
                  AND (st.starts_on IS NULL OR st.starts_on <= ?)
                  AND (st.ends_on IS NULL OR st.ends_on >= ?)
                  AND EXISTS (
                      SELECT 1
                      FROM dbo.user_role_assignments ura
                      JOIN dbo.roles r ON r.id = ura.role_id
                      WHERE ura.user_id = tu.id
                        AND ura.active = 1
                        AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        AND r.reach = N'own_classes'
                        AND (ura.school_id IS NULL
                             OR ura.school_id = s.school_id
                             OR ura.school_id = s.host_school_id)
                  )
            )""";

    private static final String BROAD_STAFF_PREDICATE = """
            EXISTS (
                SELECT 1
                FROM dbo.user_role_assignments sura
                JOIN dbo.users su ON su.id = sura.user_id AND su.status = N'active'
                JOIN dbo.role_permissions rp ON rp.role_id = sura.role_id
                WHERE sura.user_id = ?
                  AND sura.active = 1
                  AND (sura.ended_at IS NULL OR sura.ended_at > SYSUTCDATETIME())
                  AND rp.permission_key IN (
                      N'sections.view_any',
                      N'attendance.desk',
                      N'attendance.desk_school_wide',
                      N'attendance.record_marks',
                      N'gradebook.cover'
                  )
                  AND (sura.school_id IS NULL
                       OR sura.school_id = s.school_id
                       OR sura.school_id = s.host_school_id)
            )""";

    private final LmsFederationService lmsFederationService;

    public ClassWorkspaceService() {
        this((LmsFederationService) null);
    }

    @Autowired
    public ClassWorkspaceService(ObjectProvider<LmsFederationService> lmsFederationServiceProvider) {
        this(lmsFederationServiceProvider != null ? lmsFederationServiceProvider.getIfAvailable() : null);
    }

    public ClassWorkspaceService(LmsFederationService lmsFederationService) {
        this.lmsFederationService = lmsFederationService;
    }

    /** Whether an active section row exists in {@code dbo.sections}. */
    public boolean sectionExists(DataSource ds, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        if (sectionId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.sections WHERE id = ? AND active = 1")
                .param(sectionId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /** Whether {@code actorUserId} may open the unified class workspace for {@code sectionId}. */
    public boolean canAccessSection(DataSource ds, long actorUserId, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || sectionId <= 0) {
            return false;
        }
        Date today = Date.valueOf(SchedulingClock.today());
        Integer count = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.sections s WHERE s.id = ? AND s.active = 1 AND ("
                        + ASSIGNED_TEACHER_PREDICATE + " OR " + BROAD_STAFF_PREDICATE + ")")
                .params(sectionId, actorUserId, today, today, actorUserId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Lists all active sections in the current school year accessible to {@code actorUserId},
     * ordered by bell period sequence then course code.
     */
    public List<SwitchableClass> listAccessibleClasses(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Date today = Date.valueOf(SchedulingClock.today());

        record RawClass(
                long sectionId,
                long courseId,
                String courseCode,
                String courseTitle,
                String sectionNumber,
                String periodName,
                String periodCode,
                String room,
                String schoolName,
                int enrolledCount) {}

        List<RawClass> rows = jdbc.sql("""
                        SELECT TOP (?)
                               s.id AS section_id,
                               s.course_id,
                               c.course_code,
                               c.title AS course_title,
                               s.section_number,
                               bp.name AS period_name,
                               bp.code AS period_code,
                               s.room,
                               COALESCE(hsc.name, sc.name) AS school_name,
                               (SELECT COUNT(*)
                                FROM dbo.student_schedules ss
                                WHERE ss.section_id = s.id
                                  AND ss.status = N'active') AS enrolled_count
                        FROM dbo.sections s
                        JOIN dbo.school_years sy ON sy.id = s.school_year_id
                        JOIN dbo.courses c ON c.id = s.course_id
                        JOIN dbo.schools sc ON sc.id = s.school_id
                        LEFT JOIN dbo.schools hsc ON hsc.id = s.host_school_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                        WHERE s.active = 1
                          AND (sy.is_current = 1 OR (sy.starts_on <= ? AND sy.ends_on >= ?))
                          AND (%s OR %s)
                        ORDER BY CASE WHEN bp.sort_order IS NULL THEN 1 ELSE 0 END ASC,
                                 bp.sort_order ASC,
                                 c.course_code ASC,
                                 s.section_number ASC,
                                 s.id ASC
                        """.formatted(ASSIGNED_TEACHER_PREDICATE, BROAD_STAFF_PREDICATE))
                .params(MAX_ACCESSIBLE_CLASSES, today, today, actorUserId, today, today, actorUserId)
                .query((rs, n) -> new RawClass(
                        rs.getLong("section_id"),
                        rs.getLong("course_id"),
                        nonNull(rs.getString("course_code")),
                        nonNull(rs.getString("course_title")),
                        nonNull(rs.getString("section_number")),
                        rs.getString("period_name"),
                        rs.getString("period_code"),
                        clean(rs.getString("room")),
                        nonNull(rs.getString("school_name")),
                        rs.getInt("enrolled_count")))
                .list();

        if (rows.isEmpty()) {
            return List.of();
        }

        Set<Long> standardsCourseIds = loadStandardsEnabledCourseIds(
                jdbc, rows.stream().map(RawClass::courseId).distinct().toList());

        List<SwitchableClass> result = new ArrayList<>(rows.size());
        for (RawClass r : rows) {
            result.add(new SwitchableClass(
                    r.sectionId(),
                    r.courseCode(),
                    r.courseTitle(),
                    r.sectionNumber(),
                    formatPeriodLabel(r.periodName(), r.periodCode()),
                    r.room(),
                    r.schoolName(),
                    r.enrolledCount(),
                    standardsCourseIds.contains(r.courseId())));
        }
        return result;
    }

    /**
     * Loads the unified class workspace header context, live today attendance counters, missing assignment count,
     * standards-enabled flag, IEP student count (count-only, zero PII), and accessible class switcher options.
     */
    public Optional<ClassHeaderContext> loadHeaderContext(DataSource ds, long actorUserId, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        if (!canAccessSection(ds, actorUserId, sectionId)) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Date today = Date.valueOf(SchedulingClock.today());

        record SectionMeta(
                long sectionId,
                long courseId,
                String courseCode,
                String courseTitle,
                String sectionNumber,
                long schoolId,
                String schoolName,
                String room,
                String periodName,
                String periodCode,
                Integer minutesPerDay,
                int enrolledCount) {}

        Optional<SectionMeta> metaOpt = jdbc.sql("""
                        SELECT s.id AS section_id,
                               s.course_id,
                               c.course_code,
                               c.title AS course_title,
                               s.section_number,
                               COALESCE(s.host_school_id, s.school_id) AS effective_school_id,
                               COALESCE(hsc.name, sc.name) AS school_name,
                               s.room,
                               bp.name AS period_name,
                               bp.code AS period_code,
                               bp.instructional_minutes,
                               (SELECT COUNT(*)
                                FROM dbo.student_schedules ss
                                WHERE ss.section_id = s.id
                                  AND ss.status = N'active') AS enrolled_count
                        FROM dbo.sections s
                        JOIN dbo.courses c ON c.id = s.course_id
                        JOIN dbo.schools sc ON sc.id = s.school_id
                        LEFT JOIN dbo.schools hsc ON hsc.id = s.host_school_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                        WHERE s.id = ? AND s.active = 1
                        """)
                .param(sectionId)
                .query((rs, n) -> {
                    int mins = rs.getInt("instructional_minutes");
                    Integer minutesPerDay = rs.wasNull() ? null : mins;
                    return new SectionMeta(
                            rs.getLong("section_id"),
                            rs.getLong("course_id"),
                            nonNull(rs.getString("course_code")),
                            nonNull(rs.getString("course_title")),
                            nonNull(rs.getString("section_number")),
                            rs.getLong("effective_school_id"),
                            nonNull(rs.getString("school_name")),
                            clean(rs.getString("room")),
                            rs.getString("period_name"),
                            rs.getString("period_code"),
                            minutesPerDay,
                            rs.getInt("enrolled_count"));
                })
                .optional();

        if (metaOpt.isEmpty()) {
            return Optional.empty();
        }
        SectionMeta meta = metaOpt.get();

        // Today's attendance submission & P/T/A counts
        boolean submittedToday = false;
        int presentToday = 0;
        int tardyToday = 0;
        int absentToday = 0;
        try {
            Integer subCount = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.attendance_submissions
                            WHERE section_id = ? AND attendance_date = ?
                            """)
                    .params(sectionId, today)
                    .query(Integer.class)
                    .single();
            submittedToday = subCount != null && subCount > 0;

            int[] attCounts = jdbc.sql("""
                            SELECT ISNULL(SUM(CASE WHEN ac.counts_as_present = 1
                                                    AND ac.category NOT IN (N'tardy', N'tardy_excused') THEN 1 ELSE 0 END), 0) AS present_cnt,
                                   ISNULL(SUM(CASE WHEN ac.category IN (N'tardy', N'tardy_excused') THEN 1 ELSE 0 END), 0) AS tardy_cnt,
                                   ISNULL(SUM(CASE WHEN ac.counts_as_present = 0 THEN 1 ELSE 0 END), 0) AS absent_cnt
                            FROM dbo.attendance_records ar
                            JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                            WHERE ar.section_id = ? AND ar.attendance_date = ?
                            """)
                    .params(sectionId, today)
                    .query((rs, n) -> new int[] {
                        rs.getInt("present_cnt"),
                        rs.getInt("tardy_cnt"),
                        rs.getInt("absent_cnt")
                    })
                    .single();
            if (attCounts != null) {
                presentToday = attCounts[0];
                tardyToday = attCounts[1];
                absentToday = attCounts[2];
            }
        } catch (DataAccessException ignored) {
            // Degrade cleanly if attendance tables are unavailable.
        }

        // Missing assignments count
        int missingCount = 0;
        try {
            Integer cnt = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.gradebook_scores gs
                            JOIN dbo.assignments a ON a.id = gs.assignment_id
                            JOIN dbo.student_schedules ss
                                 ON ss.student_id = gs.student_id
                                AND ss.section_id = a.section_id
                                AND ss.status = N'active'
                            WHERE a.section_id = ?
                              AND a.active = 1
                              AND gs.status_code = N'missing'
                            """)
                    .param(sectionId)
                    .query(Integer.class)
                    .single();
            missingCount = cnt != null ? cnt : 0;
        } catch (DataAccessException ignored) {
            // Degrade cleanly if gradebook tables are absent.
        }

        // Standards enabled?
        boolean standardsEnabled = isStandardsEnabledForCourse(jdbc, meta.courseId());

        // Active IEP student count only (zero student PII!)
        int iepCount = 0;
        try {
            Integer cnt = jdbc.sql("""
                            SELECT COUNT(DISTINCT ss.student_id)
                            FROM dbo.student_schedules ss
                            JOIN dbo.support_plans sp ON sp.student_id = ss.student_id
                            WHERE ss.section_id = ?
                              AND ss.status = N'active'
                              AND sp.status = N'active'
                              AND sp.plan_type = N'iep'
                            """)
                    .param(sectionId)
                    .query(Integer.class)
                    .single();
            iepCount = cnt != null ? cnt : 0;
        } catch (DataAccessException ignored) {
            // Degrade cleanly if support_plans table is absent.
        }

        List<SwitchableClass> accessible = listAccessibleClasses(ds, actorUserId);

        String lmsCourseworkUrl = null;
        if (lmsFederationService != null) {
            try {
                lmsCourseworkUrl = lmsFederationService.resolveCourseworkUrl(ds, sectionId);
            } catch (RuntimeException ignored) {
                // Degrade cleanly if federation settings are unavailable.
            }
        }

        return Optional.of(new ClassHeaderContext(
                meta.sectionId(),
                meta.courseCode(),
                meta.courseTitle(),
                meta.sectionNumber(),
                meta.schoolId(),
                meta.schoolName(),
                meta.room(),
                formatPeriodLabel(meta.periodName(), meta.periodCode()),
                meta.minutesPerDay(),
                meta.enrolledCount(),
                submittedToday,
                presentToday,
                tardyToday,
                absentToday,
                missingCount,
                standardsEnabled,
                iepCount,
                accessible,
                lmsCourseworkUrl));
    }

    /**
     * Loads the active section roster with Local ID, State ID, DOB, grade, seat code, photo availability,
     * current grade percentage/letter, and primary guardian summary.
     *
     * <p>Confidential support flags ({@code hasIep}, {@code has504}, {@code hasHealthAlert}, {@code hasEl},
     * {@code accommodationSummary}) are populated ONLY when {@code deskMode && !privacyBlurred}.
     */
    public Optional<List<ClassRosterStudent>> loadRosterAndSupport(
            DataSource ds, long actorUserId, long sectionId, boolean deskMode, boolean privacyBlurred) {
        Objects.requireNonNull(ds, "ds");
        if (!canAccessSection(ds, actorUserId, sectionId)) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);

        record RawStudent(
                long studentId,
                String firstName,
                String lastName,
                String preferredFirstName,
                String localId,
                String stateId,
                LocalDate birthDate,
                String gradeLevel,
                String scheduleSeatNumber) {}

        List<RawStudent> rawStudents = jdbc.sql("""
                        SELECT st.id AS student_id,
                               st.first_name,
                               st.last_name,
                               st.preferred_first_name,
                               st.sis_id,
                               COALESCE(st.state_student_id, st.uic) AS state_id,
                               st.birth_date,
                               COALESCE(st.grade_level, e.grade_level) AS grade_level,
                               ss.seat_number
                        FROM dbo.student_schedules ss
                        JOIN dbo.students st ON st.id = ss.student_id
                        LEFT JOIN dbo.enrollments e ON e.id = ss.enrollment_id
                        WHERE ss.section_id = ?
                          AND ss.status = N'active'
                        ORDER BY LOWER(st.last_name) ASC, LOWER(st.first_name) ASC, st.id ASC
                        """)
                .param(sectionId)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    return new RawStudent(
                            rs.getLong("student_id"),
                            nonNull(rs.getString("first_name")),
                            nonNull(rs.getString("last_name")),
                            clean(rs.getString("preferred_first_name")),
                            clean(rs.getString("sis_id")),
                            clean(rs.getString("state_id")),
                            dob == null ? null : dob.toLocalDate(),
                            clean(rs.getString("grade_level")),
                            clean(rs.getString("seat_number")));
                })
                .list();

        if (rawStudents.isEmpty()) {
            return Optional.of(List.of());
        }

        List<Long> studentIds = rawStudents.stream().map(RawStudent::studentId).toList();
        String idsJson = sortedIdsJson(studentIds);

        Map<Long, String> chartSeats = loadChartSeatCodes(jdbc, sectionId);
        Set<Long> photoStudentIds = loadPhotoStudentIds(jdbc, idsJson);
        Map<Long, GradeSnapshot> gradesByStudent = loadCurrentGrades(jdbc, sectionId, idsJson);
        Map<Long, String> guardianSummaries = loadPrimaryGuardianSummaries(jdbc, idsJson);

        // Hard server-side Smart-Board-Safe gate: ZERO support/health/EL queries when deskMode is off or blurred.
        boolean revealSupport = deskMode && !privacyBlurred;
        Map<Long, SupportFlags> supportByStudent = revealSupport
                ? loadSupportFlags(jdbc, actorUserId, sectionId, idsJson)
                : Map.of();

        List<ClassRosterStudent> roster = new ArrayList<>(rawStudents.size());
        for (RawStudent s : rawStudents) {
            String displayName = (s.firstName() + " " + s.lastName()).trim();
            String preferred = (s.preferredFirstName() != null
                    && !s.preferredFirstName().equalsIgnoreCase(s.firstName()))
                    ? s.preferredFirstName()
                    : null;
            String initials = buildInitials(preferred != null ? preferred : s.firstName(), s.lastName());
            String dobStr = s.birthDate() == null ? null : DOB_FORMAT.format(s.birthDate());
            boolean hasPhoto = photoStudentIds.contains(s.studentId());
            String photoUrl = hasPhoto ? "/students/" + s.studentId() + "/photo" : null;
            String seatCode = chartSeats.getOrDefault(s.studentId(), s.scheduleSeatNumber());
            GradeSnapshot grade = gradesByStudent.get(s.studentId());
            String guardian = guardianSummaries.get(s.studentId());
            SupportFlags flags = revealSupport ? supportByStudent.get(s.studentId()) : null;

            roster.add(new ClassRosterStudent(
                    s.studentId(),
                    displayName,
                    preferred,
                    initials,
                    s.localId(),
                    s.stateId(),
                    dobStr,
                    s.gradeLevel(),
                    hasPhoto,
                    photoUrl,
                    seatCode,
                    grade != null ? grade.percent() : null,
                    grade != null ? grade.letter() : null,
                    guardian,
                    revealSupport && flags != null && flags.hasIep(),
                    revealSupport && flags != null && flags.has504(),
                    revealSupport && flags != null && flags.hasHealthAlert(),
                    revealSupport && flags != null && flags.hasEl(),
                    revealSupport && flags != null ? flags.accommodationSummary() : null));
        }
        return Optional.of(roster);
    }

    /** Loads the evergreen per-section substitute binder from {@code dbo.substitute_binders}. */
    public Optional<ClassSubBinderView> loadSubBinder(DataSource ds, long actorUserId, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        if (!canAccessSection(ds, actorUserId, sectionId)) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<ClassSubBinderView> existing = jdbc.sql("""
                        SELECT TOP (1)
                               id,
                               emergency_procedures,
                               room_routines,
                               trusted_helpers,
                               neighbor_contact,
                               updated_at
                        FROM dbo.substitute_binders
                        WHERE section_id = ?
                          AND plan_date IS NULL
                        ORDER BY updated_at DESC, id DESC
                        """)
                .param(sectionId)
                .query((rs, n) -> {
                    LocalDateTime updated = rs.getObject("updated_at", LocalDateTime.class);
                    return new ClassSubBinderView(
                            sectionId,
                            rs.getLong("id"),
                            nonNull(rs.getString("emergency_procedures")),
                            nonNull(rs.getString("room_routines")),
                            nonNull(rs.getString("trusted_helpers")),
                            nonNull(rs.getString("neighbor_contact")),
                            updated == null ? null : updated.toInstant(ZoneOffset.UTC),
                            true);
                })
                .optional();

        return Optional.of(existing.orElse(
                new ClassSubBinderView(sectionId, null, "", "", "", "", null, false)));
    }

    /**
     * Upserts the evergreen per-section substitute binder in {@code dbo.substitute_binders} using
     * {@link ActorContextConnection} for audit attribution.
     */
    public ClassSubBinderView saveSubBinder(
            DataSource ds,
            long actorUserId,
            long sectionId,
            String emergencyPlanNotes,
            String roomRoutines,
            String reliableHelpers,
            String neighborContact) {
        Objects.requireNonNull(ds, "ds");
        if (!canAccessSection(ds, actorUserId, sectionId)) {
            throw new SecurityException("Not authorized to update the substitute binder for section " + sectionId + ".");
        }

        String emergency = truncate(clean(emergencyPlanNotes), MAX_EMERGENCY_NOTES_LEN);
        String routines = truncate(clean(roomRoutines), MAX_ROOM_ROUTINES_LEN);
        String helpers = truncate(clean(reliableHelpers), MAX_RELIABLE_HELPERS_LEN);
        String neighbor = truncate(clean(neighborContact), MAX_NEIGHBOR_CONTACT_LEN);

        return inAuditedTransaction(ds, actorUserId, jdbc -> {
            record SecInfo(long schoolId, String title, long ownerTeacherUserId) {}
            SecInfo sec = jdbc.sql("""
                            SELECT COALESCE(s.host_school_id, s.school_id) AS effective_school_id,
                                   c.course_code,
                                   c.title AS course_title,
                                   s.section_number,
                                   COALESCE(
                                       (SELECT TOP (1) st.user_id
                                        FROM dbo.section_teachers st
                                        WHERE st.section_id = s.id AND st.active = 1
                                        ORDER BY CASE st.teacher_role WHEN N'primary' THEN 0 WHEN N'co_teacher' THEN 1 ELSE 2 END, st.id ASC),
                                       ?
                                   ) AS owner_teacher_id
                            FROM dbo.sections s
                            JOIN dbo.courses c ON c.id = s.course_id
                            WHERE s.id = ? AND s.active = 1
                            """)
                    .params(actorUserId, sectionId)
                    .query((rs, n) -> {
                        String composed = nonNull(rs.getString("course_code"))
                                + " " + nonNull(rs.getString("course_title"))
                                + " (\u00A7" + nonNull(rs.getString("section_number")) + ")";
                        return new SecInfo(
                                rs.getLong("effective_school_id"),
                                truncate(composed.trim(), 200),
                                rs.getLong("owner_teacher_id"));
                    })
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Section not found: " + sectionId));

            Optional<Long> existingId = jdbc.sql("""
                            SELECT TOP (1) id
                            FROM dbo.substitute_binders
                            WHERE section_id = ?
                              AND plan_date IS NULL
                            ORDER BY updated_at DESC, id DESC
                            """)
                    .param(sectionId)
                    .query(Long.class)
                    .optional();

            long binderId;
            if (existingId.isPresent()) {
                binderId = existingId.get();
                jdbc.sql("""
                                UPDATE dbo.substitute_binders
                                SET emergency_procedures = ?,
                                    room_routines = ?,
                                    trusted_helpers = ?,
                                    neighbor_contact = ?,
                                    updated_by_user_id = ?,
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                        .params(text(emergency), text(routines), text(helpers), text(neighbor), actorUserId, binderId)
                        .update();
            } else {
                binderId = jdbc.sql("""
                                INSERT INTO dbo.substitute_binders
                                    (school_id, teacher_user_id, section_id, plan_date, title,
                                     emergency_procedures, room_routines, trusted_helpers, neighbor_contact,
                                     resource_links_json, updated_by_user_id)
                                VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, N'[]', ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                """)
                        .params(sec.schoolId(), sec.ownerTeacherUserId(), sectionId, text(sec.title()),
                                text(emergency), text(routines), text(helpers), text(neighbor), actorUserId)
                        .query(Long.class)
                        .single();
            }

            LocalDateTime updated = jdbc.sql("SELECT updated_at FROM dbo.substitute_binders WHERE id = ?")
                    .param(binderId)
                    .query(LocalDateTime.class)
                    .single();

            return new ClassSubBinderView(
                    sectionId,
                    binderId,
                    nonNull(emergency),
                    nonNull(routines),
                    nonNull(helpers),
                    nonNull(neighbor),
                    updated == null ? Instant.now() : updated.toInstant(ZoneOffset.UTC),
                    true);
        });
    }

    /**
     * Loads the class messaging &amp; reports summary: enrolled count, families with email on file,
     * students with missing work, and students below 70%. Never exposes confidential support flags.
     */
    public Optional<ClassMessagingView> loadMessagingSummary(DataSource ds, long actorUserId, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        Optional<List<ClassRosterStudent>> rosterOpt = loadRosterAndSupport(ds, actorUserId, sectionId, false, false);
        if (rosterOpt.isEmpty()) {
            return Optional.empty();
        }
        List<ClassRosterStudent> roster = rosterOpt.get();
        if (roster.isEmpty()) {
            return Optional.of(new ClassMessagingView(sectionId, 0, 0, 0, 0, List.of()));
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        String idsJson = sortedIdsJson(roster.stream().map(ClassRosterStudent::studentId).toList());

        int familiesWithEmail = 0;
        try {
            Integer cnt = jdbc.sql("""
                            SELECT COUNT(DISTINCT sg.student_id)
                            FROM dbo.student_guardians sg
                            JOIN dbo.guardians g ON g.id = sg.guardian_id
                            WHERE sg.ended_at IS NULL
                              AND g.email IS NOT NULL
                              AND LEN(LTRIM(RTRIM(g.email))) > 0
                              AND sg.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            """)
                    .param(idsJson)
                    .query(Integer.class)
                    .single();
            familiesWithEmail = cnt != null ? cnt : 0;
        } catch (DataAccessException ignored) {
            // Degrade cleanly.
        }

        Set<Long> missingStudentIds = new HashSet<>();
        try {
            List<Long> ids = jdbc.sql("""
                            SELECT DISTINCT gs.student_id
                            FROM dbo.gradebook_scores gs
                            JOIN dbo.assignments a ON a.id = gs.assignment_id
                            WHERE a.section_id = ?
                              AND a.active = 1
                              AND gs.status_code = N'missing'
                              AND gs.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            """)
                    .params(sectionId, idsJson)
                    .query(Long.class)
                    .list();
            missingStudentIds.addAll(ids);
        } catch (DataAccessException ignored) {
            // Degrade cleanly.
        }

        List<ClassRosterStudent> missingStudents = new ArrayList<>();
        int below70 = 0;
        for (ClassRosterStudent s : roster) {
            if (missingStudentIds.contains(s.studentId())) {
                missingStudents.add(s);
            }
            if (s.currentPercent() != null && s.currentPercent().compareTo(SEVENTY) < 0) {
                below70++;
            }
        }

        return Optional.of(new ClassMessagingView(
                sectionId,
                roster.size(),
                familiesWithEmail,
                missingStudents.size(),
                below70,
                missingStudents));
    }

    // ---- Private batched query helpers ----------------------------------------------------------------------

    private record GradeSnapshot(BigDecimal percent, String letter) {}

    private record SupportFlags(
            boolean hasIep,
            boolean has504,
            boolean hasHealthAlert,
            boolean hasEl,
            String accommodationSummary) {}

    private static boolean isStandardsModuleEnabled(JdbcClient jdbc) {
        try {
            Integer enabled = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.district_modules
                            WHERE module_key = N'standards_grading' AND enabled = 1
                            """)
                    .query(Integer.class)
                    .single();
            return enabled != null && enabled > 0;
        } catch (DataAccessException ignored) {
            return false;
        }
    }

    private static boolean isStandardsEnabledForCourse(JdbcClient jdbc, long courseId) {
        if (!isStandardsModuleEnabled(jdbc)) {
            return false;
        }
        try {
            Integer cnt = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.course_standard_domains
                            WHERE course_id = ? AND active = 1
                            """)
                    .param(courseId)
                    .query(Integer.class)
                    .single();
            return cnt != null && cnt > 0;
        } catch (DataAccessException ignored) {
            return false;
        }
    }

    private static Set<Long> loadStandardsEnabledCourseIds(JdbcClient jdbc, List<Long> courseIds) {
        if (courseIds.isEmpty() || !isStandardsModuleEnabled(jdbc)) {
            return Set.of();
        }
        try {
            List<Long> matched = jdbc.sql("""
                            SELECT DISTINCT course_id
                            FROM dbo.course_standard_domains
                            WHERE active = 1
                              AND course_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            """)
                    .param(sortedIdsJson(courseIds))
                    .query(Long.class)
                    .list();
            return new HashSet<>(matched);
        } catch (DataAccessException ignored) {
            return Set.of();
        }
    }

    private static Map<Long, String> loadChartSeatCodes(JdbcClient jdbc, long sectionId) {
        Map<Long, String> result = new HashMap<>();
        try {
            jdbc.sql("""
                            SELECT ssa.student_id, ssa.seat_row, ssa.seat_col
                            FROM dbo.section_seat_assignments ssa
                            JOIN dbo.section_seating_charts ssc ON ssc.id = ssa.chart_id
                            WHERE ssc.section_id = ?
                            """)
                    .param(sectionId)
                    .query((rs, n) -> {
                        result.put(
                                rs.getLong("student_id"),
                                SeatingChartModels.coordinateLabel(rs.getInt("seat_row"), rs.getInt("seat_col")));
                        return null;
                    })
                    .list();
        } catch (DataAccessException ignored) {
            // Degrade gracefully when seating chart tables are absent.
        }
        return result;
    }

    private static Set<Long> loadPhotoStudentIds(JdbcClient jdbc, String idsJson) {
        try {
            Integer exists = jdbc.sql("SELECT CASE WHEN OBJECT_ID(N'dbo.student_photos', N'U') IS NOT NULL THEN 1 ELSE 0 END")
                    .query(Integer.class)
                    .single();
            if (exists == null || exists == 0) {
                return Set.of();
            }
            List<Long> ids = jdbc.sql("""
                            SELECT DISTINCT student_id
                            FROM dbo.student_photos
                            WHERE student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            """)
                    .param(idsJson)
                    .query(Long.class)
                    .list();
            return new HashSet<>(ids);
        } catch (DataAccessException ignored) {
            // Degrade gracefully on pre-V051 schemas.
            return Set.of();
        }
    }

    private static Map<Long, GradeSnapshot> loadCurrentGrades(JdbcClient jdbc, long sectionId, String idsJson) {
        Map<Long, GradeSnapshot> result = new HashMap<>();
        try {
            jdbc.sql("""
                            SELECT tm.student_id, tm.percentage, tm.letter_grade
                            FROM dbo.term_marks tm
                            WHERE tm.section_id = ?
                              AND tm.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            ORDER BY tm.grading_period_id DESC, tm.updated_at DESC, tm.id DESC
                            """)
                    .params(sectionId, idsJson)
                    .query((rs, n) -> {
                        long sid = rs.getLong("student_id");
                        BigDecimal pct = rs.getBigDecimal("percentage");
                        String letter = clean(rs.getString("letter_grade"));
                        if (pct != null || letter != null) {
                            result.putIfAbsent(sid, new GradeSnapshot(
                                    pct == null ? null : pct.setScale(1, RoundingMode.HALF_UP),
                                    letter));
                        }
                        return null;
                    })
                    .list();
        } catch (DataAccessException ignored) {
            // Degrade gracefully.
        }

        // Fallback to live raw points ratio for students without a synced term_marks row yet
        try {
            jdbc.sql("""
                            SELECT gs.student_id,
                                   SUM(CASE
                                           WHEN gs.status_code = N'missing' THEN CAST(0 AS DECIMAL(12,2))
                                           ELSE ISNULL(gs.raw_score, CAST(0 AS DECIMAL(12,2)))
                                       END) AS earned,
                                   SUM(a.points_possible) AS possible
                            FROM dbo.gradebook_scores gs
                            JOIN dbo.assignments a ON a.id = gs.assignment_id
                            WHERE a.section_id = ?
                              AND a.active = 1
                              AND a.counts_in_grade = 1
                              AND a.points_possible > 0
                              AND gs.status_code IN (N'scored', N'late', N'missing')
                              AND gs.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            GROUP BY gs.student_id
                            """)
                    .params(sectionId, idsJson)
                    .query((rs, n) -> {
                        long sid = rs.getLong("student_id");
                        if (!result.containsKey(sid)) {
                            BigDecimal earned = rs.getBigDecimal("earned");
                            BigDecimal possible = rs.getBigDecimal("possible");
                            if (earned != null && possible != null && possible.compareTo(BigDecimal.ZERO) > 0) {
                                BigDecimal pct = earned.multiply(HUNDRED)
                                        .divide(possible, 1, RoundingMode.HALF_UP);
                                result.put(sid, new GradeSnapshot(pct, letterFromPercent(pct)));
                            }
                        }
                        return null;
                    })
                    .list();
        } catch (DataAccessException ignored) {
            // Degrade gracefully.
        }
        return result;
    }

    private static Map<Long, String> loadPrimaryGuardianSummaries(JdbcClient jdbc, String idsJson) {
        Map<Long, String> result = new HashMap<>();
        try {
            jdbc.sql("""
                            SELECT sg.student_id,
                                   g.first_name,
                                   g.last_name,
                                   sg.relationship,
                                   g.phone_mobile,
                                   g.phone_home,
                                   g.email
                            FROM dbo.student_guardians sg
                            JOIN dbo.guardians g ON g.id = sg.guardian_id
                            WHERE sg.ended_at IS NULL
                              AND sg.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            ORDER BY ISNULL(sg.emergency_priority, 99) ASC, sg.id ASC
                            """)
                    .param(idsJson)
                    .query((rs, n) -> {
                        long sid = rs.getLong("student_id");
                        if (!result.containsKey(sid)) {
                            String first = clean(rs.getString("first_name"));
                            String last = clean(rs.getString("last_name"));
                            String name = ((first == null ? "" : first) + " " + (last == null ? "" : last)).trim();
                            String rel = clean(rs.getString("relationship"));
                            String phone = clean(rs.getString("phone_mobile"));
                            if (phone == null) {
                                phone = clean(rs.getString("phone_home"));
                            }
                            String email = clean(rs.getString("email"));
                            StringBuilder sb = new StringBuilder();
                            if (!name.isEmpty()) {
                                sb.append(name);
                            }
                            if (rel != null) {
                                if (!sb.isEmpty()) {
                                    sb.append(" (").append(rel).append(")");
                                } else {
                                    sb.append(rel);
                                }
                            }
                            String contact = phone != null ? phone : email;
                            if (contact != null) {
                                if (!sb.isEmpty()) {
                                    sb.append(" · ");
                                }
                                sb.append(contact);
                            }
                            if (!sb.isEmpty()) {
                                result.put(sid, sb.toString());
                            }
                        }
                        return null;
                    })
                    .list();
        } catch (DataAccessException ignored) {
            // Degrade gracefully.
        }
        return result;
    }

    /**
     * Loads Tier-1 support flags ONLY when called inside Private Desk Mode ({@code deskMode && !privacyBlurred}).
     * Never queries clinical notes, visit logs, MAR logs, or disability codes.
     */
    private static Map<Long, SupportFlags> loadSupportFlags(
            JdbcClient jdbc, long actorUserId, long sectionId, String idsJson) {
        Set<Long> iepStudents = new HashSet<>();
        Set<Long> plan504Students = new HashSet<>();
        Map<Long, List<String>> accommodationsByStudent = new LinkedHashMap<>();

        try {
            jdbc.sql("""
                            SELECT sp.student_id, sp.plan_type
                            FROM dbo.support_plans sp
                            WHERE sp.status = N'active'
                              AND sp.plan_type IN (N'iep', N'plan_504')
                              AND sp.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            """)
                    .param(idsJson)
                    .query((rs, n) -> {
                        long sid = rs.getLong("student_id");
                        String type = rs.getString("plan_type");
                        if ("iep".equalsIgnoreCase(type)) {
                            iepStudents.add(sid);
                        } else if ("plan_504".equalsIgnoreCase(type)) {
                            plan504Students.add(sid);
                        }
                        return null;
                    })
                    .list();

            jdbc.sql("""
                            SELECT sp.student_id, pa.description
                            FROM dbo.plan_accommodations pa
                            JOIN dbo.support_plans sp ON sp.id = pa.support_plan_id
                            WHERE sp.status = N'active'
                              AND sp.plan_type IN (N'iep', N'plan_504')
                              AND pa.active = 1
                              AND sp.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            ORDER BY pa.sort_order ASC, pa.id ASC
                            """)
                    .param(idsJson)
                    .query((rs, n) -> {
                        long sid = rs.getLong("student_id");
                        String desc = clean(rs.getString("description"));
                        if (desc != null) {
                            List<String> list = accommodationsByStudent.computeIfAbsent(sid, k -> new ArrayList<>());
                            if (list.size() < 3) {
                                list.add(desc);
                            }
                        }
                        return null;
                    })
                    .list();
        } catch (DataAccessException ignored) {
            // Degrade gracefully.
        }

        Set<Long> healthStudents = new HashSet<>();
        try {
            boolean healthEnabled = Boolean.TRUE.equals(jdbc.sql(
                            "SELECT enabled FROM dbo.district_modules WHERE module_key = N'health'")
                    .query(Boolean.class)
                    .optional()
                    .orElse(false));
            if (healthEnabled && canViewSectionHealthSafetyAlerts(jdbc, actorUserId, sectionId)) {
                List<Long> ids = jdbc.sql("""
                                SELECT DISTINCT ha.student_id
                                FROM dbo.health_alerts ha
                                JOIN dbo.sections sec ON sec.id = ?
                                WHERE ha.active = 1
                                  AND ha.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                                  AND (sec.host_school_id IS NULL
                                       OR ha.school_id = sec.host_school_id
                                       OR ha.applies_to_host_schools = 1)
                                """)
                        .params(sectionId, idsJson)
                        .query(Long.class)
                        .list();
                healthStudents.addAll(ids);
            }
        } catch (DataAccessException ignored) {
            // Degrade gracefully.
        }

        Set<Long> elStudents = new HashSet<>();
        try {
            List<Long> ids = jdbc.sql("""
                            SELECT DISTINCT el.student_id
                            FROM dbo.student_el_profiles el
                            WHERE el.el_status IN (N'active_el', N'flep_monitoring')
                              AND el.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                            """)
                    .param(idsJson)
                    .query(Long.class)
                    .list();
            elStudents.addAll(ids);
        } catch (DataAccessException ignored) {
            // Degrade gracefully.
        }

        Set<Long> allFlagged = new HashSet<>();
        allFlagged.addAll(iepStudents);
        allFlagged.addAll(plan504Students);
        allFlagged.addAll(healthStudents);
        allFlagged.addAll(elStudents);
        allFlagged.addAll(accommodationsByStudent.keySet());

        Map<Long, SupportFlags> result = new HashMap<>();
        for (Long sid : allFlagged) {
            List<String> acc = accommodationsByStudent.get(sid);
            String summary = (acc == null || acc.isEmpty()) ? null : truncate(String.join(" · ", acc), 220);
            result.put(sid, new SupportFlags(
                    iepStudents.contains(sid),
                    plan504Students.contains(sid),
                    healthStudents.contains(sid),
                    elStudents.contains(sid),
                    summary));
        }
        return result;
    }

    private static boolean canViewSectionHealthSafetyAlerts(JdbcClient jdbc, long actorUserId, long sectionId) {
        if (actorUserId <= 0 || sectionId <= 0) {
            return false;
        }
        Date today = Date.valueOf(SchedulingClock.today());
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.sections s
                        WHERE s.id = ?
                          AND s.active = 1
                          AND (
                              EXISTS (
                                  SELECT 1
                                  FROM dbo.user_role_assignments ura
                                  JOIN dbo.users u ON u.id = ura.user_id AND u.status = N'active'
                                  JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                                  WHERE ura.user_id = ?
                                    AND ura.active = 1
                                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                    AND rp.permission_key = N'health.view_safety_alerts'
                                    AND (ura.school_id IS NULL
                                         OR ura.school_id = s.school_id
                                         OR ura.school_id = s.host_school_id)
                              )
                              OR\s""" + ASSIGNED_TEACHER_PREDICATE + """
                          )
                        """)
                .params(sectionId, actorUserId, actorUserId, today, today)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static <T> T inAuditedTransaction(
            DataSource ds, long actorUserId, java.util.function.Function<JdbcClient, T> work) {
        return new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(JdbcClient.create(ds)));
            } catch (SQLException e) {
                throw new UncategorizedSQLException("Executing class workspace operation", null, e);
            }
        });
    }

    private static String sortedIdsJson(List<Long> ids) {
        Set<Long> sorted = new TreeSet<>();
        for (Long id : ids) {
            if (id != null && id > 0) {
                sorted.add(id);
            }
        }
        if (sorted.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (Long id : sorted) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(id);
        }
        sb.append(']');
        return sb.toString();
    }

    private static String formatPeriodLabel(String periodName, String periodCode) {
        String name = clean(periodName);
        if (name != null) {
            return name;
        }
        String code = clean(periodCode);
        return code != null ? code : "Unscheduled";
    }

    private static String buildInitials(String firstName, String lastName) {
        String f = clean(firstName);
        String l = clean(lastName);
        StringBuilder sb = new StringBuilder(2);
        if (f != null && !f.isEmpty()) {
            sb.append(Character.toUpperCase(f.charAt(0)));
        }
        if (l != null && !l.isEmpty()) {
            sb.append(Character.toUpperCase(l.charAt(0)));
        }
        return sb.isEmpty() ? "?" : sb.toString();
    }

    private static String letterFromPercent(BigDecimal pct) {
        if (pct == null) {
            return null;
        }
        if (pct.compareTo(new BigDecimal("93")) >= 0) return "A";
        if (pct.compareTo(new BigDecimal("90")) >= 0) return "A-";
        if (pct.compareTo(new BigDecimal("87")) >= 0) return "B+";
        if (pct.compareTo(new BigDecimal("83")) >= 0) return "B";
        if (pct.compareTo(new BigDecimal("80")) >= 0) return "B-";
        if (pct.compareTo(new BigDecimal("77")) >= 0) return "C+";
        if (pct.compareTo(new BigDecimal("73")) >= 0) return "C";
        if (pct.compareTo(new BigDecimal("70")) >= 0) return "C-";
        if (pct.compareTo(new BigDecimal("67")) >= 0) return "D+";
        if (pct.compareTo(new BigDecimal("63")) >= 0) return "D";
        if (pct.compareTo(new BigDecimal("60")) >= 0) return "D-";
        return "E";
    }

    private static Object text(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen);
    }
}
