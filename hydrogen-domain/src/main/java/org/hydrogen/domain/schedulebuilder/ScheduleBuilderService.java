package org.hydrogen.domain.schedulebuilder;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.RequestFact;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.SectionFact;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.*;
import org.hydrogen.domain.scheduling.SchedulingScopeService;
import org.hydrogen.domain.scheduling.SchedulingScopeService.SchoolScope;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Orchestrates Master Schedule Builder ({@code V016}) operations:
 * <ul>
 *   <li>Course request collection (primary &amp; alternate) scoped via {@link SchedulingScopeService};</li>
 *   <li>Draft scenario &amp; section editing with live {@link ConflictMatrixEngine} collision checks;</li>
 *   <li>Automated constraint-respecting seat loading via {@link ScheduleSeatLoader};</li>
 *   <li>Atomic {@link #publishScenario} promoting draft sections, teacher assignments, and student schedules
 *       into live {@code dbo.sections}, {@code dbo.section_teachers}, and {@code dbo.student_schedules}.</li>
 * </ul>
 */
public class ScheduleBuilderService {

    private final SchedulingScopeService scope;

    public ScheduleBuilderService(SchedulingScopeService scope) {
        this.scope = Objects.requireNonNull(scope, "scope");
    }

    // ---- Course Requests --------------------------------------------------------------------------------

    public List<CourseRequestRow> listCourseRequests(DataSource ds, long userId, Long schoolIdFilter) {
        SchoolScope view = requireViewScope(ds, userId);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT cr.id, cr.school_id, sc.name AS school_name,
                       cr.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                       cr.course_id, c.course_code, c.title AS course_title, cr.priority, cr.notes
                FROM dbo.course_requests AS cr
                JOIN dbo.schools AS sc ON sc.id = cr.school_id
                JOIN dbo.school_years AS sy ON sy.id = cr.school_year_id AND sy.is_current = 1
                JOIN dbo.students AS st ON st.id = cr.student_id
                JOIN dbo.courses AS c ON c.id = cr.course_id
                WHERE cr.request_status = N'active'
                """);
        sql.append(schoolScopeClause("cr.school_id", view, params));
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            if (!view.allows(schoolIdFilter)) {
                throw new SecurityException("Not authorized to view course requests for school " + schoolIdFilter);
            }
            sql.append(" AND cr.school_id = ?");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY sc.name, c.course_code, st.last_name, st.first_name");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> new CourseRequestRow(
                rs.getLong("id"), rs.getLong("school_id"), rs.getString("school_name"),
                rs.getLong("student_id"), rs.getString("sis_id"), rs.getString("first_name"),
                rs.getString("last_name"), rs.getString("grade_level"), rs.getLong("course_id"),
                rs.getString("course_code"), rs.getString("course_title"),
                rs.getString("priority"), rs.getString("notes"))).list();
    }

    public long addCourseRequest(DataSource ds, long userId, AddCourseRequestInput in) {
        Objects.requireNonNull(in, "in");
        SchoolScope edit = requireEditScope(ds, userId);
        if (!edit.allows(in.schoolId())) {
            throw new SecurityException("Not authorized to add course requests at school " + in.schoolId());
        }
        String priority = normalizePriority(in.priority());
        long yearId = currentSchoolYearId(ds);
        String cleanNotes = trimToNull(in.notes(), 400);

        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.course_requests (
                            school_id, school_year_id, student_id, course_id, priority, request_status, notes, requested_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, N'active', ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, in.schoolId());
                    ps.setLong(2, yearId);
                    ps.setLong(3, in.studentId());
                    ps.setLong(4, in.courseId());
                    ps.setString(5, priority);
                    setNullableString(ps, 6, cleanNotes);
                    ps.setLong(7, userId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            if (e.getErrorCode() == 2601 || e.getErrorCode() == 2627) {
                throw new IllegalArgumentException("Student already has an active request for this course.");
            }
            throw new IllegalStateException("Failed to add course request", e);
        }
    }

    public void withdrawCourseRequest(DataSource ds, long userId, long requestId) {
        SchoolScope edit = requireEditScope(ds, userId);
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.course_requests WHERE id = ?")
                .param(requestId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Course request not found: " + requestId));
        if (!edit.allows(schoolId)) {
            throw new SecurityException("Not authorized to withdraw course request " + requestId);
        }
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.course_requests
                           SET request_status = N'withdrawn', updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setLong(1, requestId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to withdraw course request", e);
        }
    }

    // ---- Scenarios --------------------------------------------------------------------------------------

    public List<ScenarioSummary> listScenarios(DataSource ds, long userId, Long schoolIdFilter) {
        SchoolScope view = requireViewScope(ds, userId);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT ss.id, ss.school_id, sc.name AS school_name, ss.school_year_id, sy.name AS school_year_name,
                       ss.term_id, t.name AS term_name, ss.name, ss.status, ss.placement_rate_pct,
                       ss.last_loaded_at, ss.published_at,
                       ISNULL(sec.cnt, 0) AS section_count,
                       ISNULL(sec.seats, 0) AS total_seats,
                       ISNULL(pl.cnt, 0) AS placed_count
                FROM dbo.schedule_scenarios AS ss
                JOIN dbo.schools AS sc ON sc.id = ss.school_id
                JOIN dbo.school_years AS sy ON sy.id = ss.school_year_id
                LEFT JOIN dbo.terms AS t ON t.id = ss.term_id
                OUTER APPLY (
                    SELECT COUNT(*) AS cnt, ISNULL(SUM(max_seats), 0) AS seats
                    FROM dbo.scenario_sections WHERE scenario_id = ss.id
                ) AS sec
                OUTER APPLY (
                    SELECT COUNT(*) AS cnt FROM dbo.scenario_placements WHERE scenario_id = ss.id
                ) AS pl
                WHERE 1 = 1
                """);
        sql.append(schoolScopeClause("ss.school_id", view, params));
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            if (!view.allows(schoolIdFilter)) {
                throw new SecurityException("Not authorized to view scenarios for school " + schoolIdFilter);
            }
            sql.append(" AND ss.school_id = ?");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY CASE ss.status WHEN N'draft' THEN 0 WHEN N'published' THEN 1 ELSE 2 END, ss.updated_at DESC, ss.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(ScheduleBuilderService::mapScenarioSummary).list();
    }

    public long createScenario(DataSource ds, long userId, CreateScenarioRequest req) {
        Objects.requireNonNull(req, "req");
        SchoolScope edit = requireEditScope(ds, userId);
        if (!edit.allows(req.schoolId())) {
            throw new SecurityException("Not authorized to create schedule scenarios at school " + req.schoolId());
        }
        String name = trimToNull(req.name(), 120);
        if (name == null) {
            throw new IllegalArgumentException("Scenario name is required.");
        }
        long yearId = currentSchoolYearId(ds);
        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.schedule_scenarios (school_id, school_year_id, term_id, name, status, created_by_user_id)
                        VALUES (?, ?, ?, ?, N'draft', ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.schoolId());
                    ps.setLong(2, yearId);
                    if (req.termId() == null) {
                        ps.setNull(3, Types.BIGINT);
                    } else {
                        ps.setLong(3, req.termId());
                    }
                    ps.setString(4, name);
                    ps.setLong(5, userId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create schedule scenario", e);
        }
    }

    public Optional<ScenarioDetail> getScenarioDetail(DataSource ds, long userId, long scenarioId) {
        SchoolScope view = requireViewScope(ds, userId);
        SchoolScope edit = scope.masterEditScope(ds, userId);
        JdbcClient jdbc = JdbcClient.create(ds);

        Optional<ScenarioSummary> summaryOpt = jdbc.sql("""
                        SELECT ss.id, ss.school_id, sc.name AS school_name, ss.school_year_id, sy.name AS school_year_name,
                               ss.term_id, t.name AS term_name, ss.name, ss.status, ss.placement_rate_pct,
                               ss.last_loaded_at, ss.published_at,
                               ISNULL(sec.cnt, 0) AS section_count,
                               ISNULL(sec.seats, 0) AS total_seats,
                               ISNULL(pl.cnt, 0) AS placed_count
                        FROM dbo.schedule_scenarios AS ss
                        JOIN dbo.schools AS sc ON sc.id = ss.school_id
                        JOIN dbo.school_years AS sy ON sy.id = ss.school_year_id
                        LEFT JOIN dbo.terms AS t ON t.id = ss.term_id
                        OUTER APPLY (
                            SELECT COUNT(*) AS cnt, ISNULL(SUM(max_seats), 0) AS seats
                            FROM dbo.scenario_sections WHERE scenario_id = ss.id
                        ) AS sec
                        OUTER APPLY (
                            SELECT COUNT(*) AS cnt FROM dbo.scenario_placements WHERE scenario_id = ss.id
                        ) AS pl
                        WHERE ss.id = ?
                        """)
                .param(scenarioId)
                .query(ScheduleBuilderService::mapScenarioSummary)
                .optional();

        if (summaryOpt.isEmpty()) {
            return Optional.empty();
        }
        ScenarioSummary summary = summaryOpt.get();
        if (!view.allows(summary.schoolId())) {
            throw new SecurityException("Not authorized to view schedule scenario " + scenarioId);
        }

        List<ScenarioSectionRow> sections = listScenarioSections(jdbc, scenarioId);
        List<RequestFact> requestFacts = loadRequestFacts(jdbc, summary.schoolId(), summary.schoolYearId());
        List<SectionFact> sectionFacts = toSectionFacts(sections);
        ConflictMatrixReport report = ConflictMatrixEngine.analyze(requestFacts, sectionFacts);

        return Optional.of(new ScenarioDetail(summary, sections, report, edit.allows(summary.schoolId())));
    }

    public long addScenarioSection(DataSource ds, long userId, long scenarioId, AddScenarioSectionRequest req) {
        Objects.requireNonNull(req, "req");
        ScenarioSummary scen = requireDraftScenarioForEdit(ds, userId, scenarioId);
        String secNum = trimToNull(req.sectionNumber(), 24);
        if (secNum == null) {
            throw new IllegalArgumentException("Section number is required.");
        }
        if (req.maxSeats() <= 0 || req.maxSeats() > 200) {
            throw new IllegalArgumentException("Max seats must be between 1 and 200.");
        }
        String day = trimToNull(req.rotationDayCode(), 16);
        if (day != null) {
            day = day.toUpperCase(Locale.ROOT);
        }
        String finalDay = day;
        String room = trimToNull(req.room(), 40);

        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                long id;
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.scenario_sections (
                            scenario_id, course_id, section_number, bell_period_id, rotation_day_code,
                            teacher_user_id, room, max_seats
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, scen.id());
                    ps.setLong(2, req.courseId());
                    ps.setString(3, secNum);
                    ps.setLong(4, req.bellPeriodId());
                    setNullableString(ps, 5, finalDay);
                    if (req.teacherUserId() == null || req.teacherUserId() <= 0) {
                        ps.setNull(6, Types.BIGINT);
                    } else {
                        ps.setLong(6, req.teacherUserId());
                    }
                    setNullableString(ps, 7, room);
                    ps.setInt(8, req.maxSeats());
                    id = readInsertedId(ps);
                }
                touchScenario(conn, scen.id());
                return id;
            });
        } catch (SQLException e) {
            if (e.getErrorCode() == 2601 || e.getErrorCode() == 2627) {
                throw new IllegalArgumentException("Section " + secNum + " already exists for that course in this scenario.");
            }
            throw new IllegalStateException("Failed to add draft section", e);
        }
    }

    public void deleteScenarioSection(DataSource ds, long userId, long scenarioId, long scenarioSectionId) {
        ScenarioSummary scen = requireDraftScenarioForEdit(ds, userId, scenarioId);
        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement delPl = conn.prepareStatement(
                        "DELETE FROM dbo.scenario_placements WHERE scenario_id = ? AND scenario_section_id = ?")) {
                    delPl.setLong(1, scen.id());
                    delPl.setLong(2, scenarioSectionId);
                    delPl.executeUpdate();
                }
                try (PreparedStatement delSec = conn.prepareStatement(
                        "DELETE FROM dbo.scenario_sections WHERE scenario_id = ? AND id = ?")) {
                    delSec.setLong(1, scen.id());
                    delSec.setLong(2, scenarioSectionId);
                    delSec.executeUpdate();
                }
                touchScenario(conn, scen.id());
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to remove draft section", e);
        }
    }

    /**
     * Runs {@link ScheduleSeatLoader} against active course requests and draft sections for {@code scenarioId},
     * persisting placements in {@code dbo.scenario_placements} and updating {@code placement_rate_pct}.
     */
    public SeatLoadResult runSeatLoader(DataSource ds, long userId, long scenarioId) {
        ScenarioSummary scen = requireDraftScenarioForEdit(ds, userId, scenarioId);
        JdbcClient jdbc = JdbcClient.create(ds);
        List<ScenarioSectionRow> sections = listScenarioSections(jdbc, scenarioId);
        List<RequestFact> requestFacts = loadRequestFacts(jdbc, scen.schoolId(), scen.schoolYearId());
        SeatLoadResult result = ScheduleSeatLoader.load(requestFacts, toSectionFacts(sections));

        try {
            new ActorContextConnection(ds).callAs(userId, conn -> {
                try (PreparedStatement clear = conn.prepareStatement(
                        "DELETE FROM dbo.scenario_placements WHERE scenario_id = ?")) {
                    clear.setLong(1, scenarioId);
                    clear.executeUpdate();
                }
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.scenario_placements (scenario_id, student_id, scenario_section_id, course_request_id, placement_status)
                        VALUES (?, ?, ?, ?, N'placed')
                        """)) {
                    for (PlacementAssignment p : result.placements()) {
                        ins.setLong(1, scenarioId);
                        ins.setLong(2, p.studentId());
                        ins.setLong(3, p.scenarioSectionId());
                        if (p.courseRequestId() == null) {
                            ins.setNull(4, Types.BIGINT);
                        } else {
                            ins.setLong(4, p.courseRequestId());
                        }
                        ins.executeUpdate();
                    }
                }
                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.schedule_scenarios
                           SET last_loaded_at = SYSUTCDATETIME(),
                               placement_rate_pct = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    upd.setBigDecimal(1, result.placementRatePct());
                    upd.setLong(2, scenarioId);
                    upd.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to persist automated seat placements", e);
        }
        return result;
    }

    /**
     * Atomically promotes a draft scenario into the live master schedule ({@code dbo.sections},
     * {@code dbo.section_teachers}, and {@code dbo.student_schedules}) inside one audited transaction.
     * Refuses if the scenario has already been published or has teacher/room double-bookings.
     */
    public PublishResult publishScenario(DataSource ds, long userId, long scenarioId, LocalDate startDate) {
        if (startDate == null) {
            throw new IllegalArgumentException("Schedule start date is required.");
        }
        ScenarioSummary scen = requireDraftScenarioForEdit(ds, userId, scenarioId);
        JdbcClient jdbc = JdbcClient.create(ds);
        List<ScenarioSectionRow> sections = listScenarioSections(jdbc, scenarioId);
        if (sections.isEmpty()) {
            throw new IllegalStateException("Add at least one draft section before publishing.");
        }
        List<RequestFact> requests = loadRequestFacts(jdbc, scen.schoolId(), scen.schoolYearId());
        ConflictMatrixReport report = ConflictMatrixEngine.analyze(requests, toSectionFacts(sections));
        boolean hasTeacherOrRoomConflict = report.resourceCollisions().stream()
                .anyMatch(c -> "teacher".equals(c.kind()) || "room".equals(c.kind()));
        if (hasTeacherOrRoomConflict) {
            throw new IllegalStateException(
                    "Resolve teacher or room period collisions before publishing this scenario.");
        }

        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                // Lock scenario row to prevent double-publish.
                try (PreparedStatement lock = conn.prepareStatement(
                        "SELECT status FROM dbo.schedule_scenarios WITH (UPDLOCK, HOLDLOCK) WHERE id = ?")) {
                    lock.setLong(1, scenarioId);
                    try (ResultSet rs = lock.executeQuery()) {
                        if (!rs.next()) {
                            throw new IllegalArgumentException("Scenario not found: " + scenarioId);
                        }
                        if (!"draft".equals(rs.getString(1))) {
                            throw new IllegalStateException("Scenario is already " + rs.getString(1) + ".");
                        }
                    }
                }

                Map<Long, Long> draftToLiveSection = new HashMap<>();
                int sectionsCreated = 0;
                int teachersCreated = 0;

                for (ScenarioSectionRow sec : sections) {
                    long liveSectionId;
                    try (PreparedStatement insSec = conn.prepareStatement("""
                            INSERT INTO dbo.sections (
                                school_year_id, term_id, school_id, course_id, section_number,
                                bell_period_id, rotation_day_code, room, max_enrollment, takes_attendance, active
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 1);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        insSec.setLong(1, scen.schoolYearId());
                        if (scen.termId() == null) {
                            insSec.setNull(2, Types.BIGINT);
                        } else {
                            insSec.setLong(2, scen.termId());
                        }
                        insSec.setLong(3, scen.schoolId());
                        insSec.setLong(4, sec.courseId());
                        insSec.setString(5, sec.sectionNumber());
                        insSec.setLong(6, sec.bellPeriodId());
                        setNullableString(insSec, 7, sec.rotationDayCode());
                        setNullableString(insSec, 8, sec.room());
                        insSec.setInt(9, sec.maxSeats());
                        liveSectionId = readInsertedId(insSec);
                    }
                    draftToLiveSection.put(sec.id(), liveSectionId);
                    sectionsCreated++;

                    try (PreparedStatement linkSec = conn.prepareStatement(
                            "UPDATE dbo.scenario_sections SET published_section_id = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")) {
                        linkSec.setLong(1, liveSectionId);
                        linkSec.setLong(2, sec.id());
                        linkSec.executeUpdate();
                    }

                    if (sec.teacherUserId() != null) {
                        try (PreparedStatement insTeacher = conn.prepareStatement("""
                                INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active)
                                VALUES (?, ?, N'primary', ?, 1)
                                """)) {
                            insTeacher.setLong(1, liveSectionId);
                            insTeacher.setLong(2, sec.teacherUserId());
                            insTeacher.setDate(3, Date.valueOf(startDate));
                            insTeacher.executeUpdate();
                            teachersCreated++;
                        }
                    }
                }

                // Promote scenario_placements -> dbo.student_schedules.
                int schedulesCreated = 0;
                List<long[]> placementPairs = new ArrayList<>();
                try (PreparedStatement readPl = conn.prepareStatement(
                        "SELECT student_id, scenario_section_id FROM dbo.scenario_placements WHERE scenario_id = ?")) {
                    readPl.setLong(1, scenarioId);
                    try (ResultSet rs = readPl.executeQuery()) {
                        while (rs.next()) {
                            placementPairs.add(new long[] {rs.getLong(1), rs.getLong(2)});
                        }
                    }
                }

                for (long[] pair : placementPairs) {
                    long studentId = pair[0];
                    Long liveSectionId = draftToLiveSection.get(pair[1]);
                    if (liveSectionId == null) {
                        continue;
                    }
                    try (PreparedStatement insSched = conn.prepareStatement("""
                            INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, status)
                            SELECT ?, ?, (
                                SELECT TOP (1) e.id FROM dbo.enrollments e
                                WHERE e.student_id = ? AND e.end_date IS NULL
                                ORDER BY e.is_primary DESC, e.id ASC
                            ), ?, N'active'
                            """)) {
                        insSched.setLong(1, studentId);
                        insSched.setLong(2, liveSectionId);
                        insSched.setLong(3, studentId);
                        insSched.setDate(4, Date.valueOf(startDate));
                        insSched.executeUpdate();
                        schedulesCreated++;
                    }
                }

                try (PreparedStatement markPub = conn.prepareStatement("""
                        UPDATE dbo.schedule_scenarios
                           SET status = N'published',
                               published_at = SYSUTCDATETIME(),
                               published_by_user_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    markPub.setLong(1, userId);
                    markPub.setLong(2, scenarioId);
                    markPub.executeUpdate();
                }

                return new PublishResult(scenarioId, sectionsCreated, teachersCreated, schedulesCreated, startDate);
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to publish schedule scenario " + scenarioId, e);
        }
    }

    // ---- Pickers for UI forms ---------------------------------------------------------------------------

    public List<CourseOption> listCoursesForSchool(DataSource ds, long schoolId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, course_code, title
                        FROM dbo.courses
                        WHERE active = 1 AND (school_id IS NULL OR school_id = ?)
                        ORDER BY course_code, title
                        """)
                .param(schoolId)
                .query((rs, n) -> new CourseOption(rs.getLong("id"), rs.getString("course_code"), rs.getString("title")))
                .list();
    }

    public List<PeriodOption> listPeriodsForSchool(DataSource ds, long schoolId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT bp.id, bs.school_id, bp.code, bp.name
                        FROM dbo.bell_periods AS bp
                        JOIN dbo.bell_schedules AS bs ON bs.id = bp.bell_schedule_id
                        WHERE bs.school_id = ? AND bs.active = 1
                        ORDER BY bs.is_default DESC, bp.sort_order ASC, bp.id ASC
                        """)
                .param(schoolId)
                .query((rs, n) -> new PeriodOption(
                        rs.getLong("id"), rs.getLong("school_id"), rs.getString("code"), rs.getString("name")))
                .list();
    }

    public List<TeacherOption> listTeachers(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT u.id, u.display_name, u.email
                        FROM dbo.users AS u
                        JOIN dbo.user_role_assignments AS ura ON ura.user_id = u.id AND ura.active = 1
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        WHERE u.status = N'active' AND r.role_key IN (N'teacher', N'school_admin', N'district_admin')
                        ORDER BY u.display_name, u.email
                        """)
                .query((rs, n) -> new TeacherOption(rs.getLong("id"), rs.getString("display_name"), rs.getString("email")))
                .list();
    }

    public List<StudentOption> listStudentsForSchools(DataSource ds, SchoolScope schoolScope) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (200) s.id, s.school_id, s.sis_id, s.first_name, s.last_name, s.grade_level
                FROM dbo.students AS s
                WHERE s.status = N'active'
                """);
        sql.append(schoolScopeClause("s.school_id", schoolScope, params));
        sql.append(" ORDER BY s.last_name, s.first_name, s.id");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> new StudentOption(
                rs.getLong("id"), rs.getLong("school_id"), rs.getString("sis_id"),
                rs.getString("first_name"), rs.getString("last_name"), rs.getString("grade_level"))).list();
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private SchoolScope requireViewScope(DataSource ds, long userId) {
        SchoolScope s = scope.masterViewScope(ds, userId);
        if (s.isNone()) {
            throw new SecurityException("Not authorized to view Master Schedule Builder");
        }
        return s;
    }

    private SchoolScope requireEditScope(DataSource ds, long userId) {
        SchoolScope s = scope.masterEditScope(ds, userId);
        if (s.isNone()) {
            throw new SecurityException("Not authorized to edit Master Schedule Builder");
        }
        return s;
    }

    private ScenarioSummary requireDraftScenarioForEdit(DataSource ds, long userId, long scenarioId) {
        SchoolScope edit = requireEditScope(ds, userId);
        ScenarioSummary summary = JdbcClient.create(ds)
                .sql("""
                        SELECT ss.id, ss.school_id, sc.name AS school_name, ss.school_year_id, sy.name AS school_year_name,
                               ss.term_id, t.name AS term_name, ss.name, ss.status, ss.placement_rate_pct,
                               ss.last_loaded_at, ss.published_at, 0 AS section_count, 0 AS total_seats, 0 AS placed_count
                        FROM dbo.schedule_scenarios AS ss
                        JOIN dbo.schools AS sc ON sc.id = ss.school_id
                        JOIN dbo.school_years AS sy ON sy.id = ss.school_year_id
                        LEFT JOIN dbo.terms AS t ON t.id = ss.term_id
                        WHERE ss.id = ?
                        """)
                .param(scenarioId)
                .query(ScheduleBuilderService::mapScenarioSummary)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Scenario not found: " + scenarioId));
        if (!edit.allows(summary.schoolId())) {
            throw new SecurityException("Not authorized to edit schedule scenario " + scenarioId);
        }
        if (!"draft".equals(summary.status())) {
            throw new IllegalStateException("Scenario '" + summary.name() + "' is " + summary.status() + " and cannot be modified.");
        }
        return summary;
    }

    private static List<ScenarioSectionRow> listScenarioSections(JdbcClient jdbc, long scenarioId) {
        return jdbc.sql("""
                        SELECT s.id, s.scenario_id, s.course_id, c.course_code, c.title AS course_title,
                               s.section_number, s.bell_period_id, bp.code AS period_code, bp.name AS period_name,
                               s.rotation_day_code, s.teacher_user_id, u.display_name AS teacher_name,
                               s.room, s.max_seats, s.published_section_id,
                               (SELECT COUNT(*) FROM dbo.scenario_placements pl WHERE pl.scenario_section_id = s.id) AS placed_seats
                        FROM dbo.scenario_sections AS s
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        LEFT JOIN dbo.users AS u ON u.id = s.teacher_user_id
                        WHERE s.scenario_id = ?
                        ORDER BY bp.sort_order ASC, c.course_code ASC, s.section_number ASC
                        """)
                .param(scenarioId)
                .query((rs, n) -> {
                    long tId = rs.getLong("teacher_user_id");
                    Long teacherId = rs.wasNull() ? null : tId;
                    long pubId = rs.getLong("published_section_id");
                    Long publishedSectionId = rs.wasNull() ? null : pubId;
                    return new ScenarioSectionRow(
                            rs.getLong("id"), rs.getLong("scenario_id"), rs.getLong("course_id"),
                            rs.getString("course_code"), rs.getString("course_title"),
                            rs.getString("section_number"), rs.getLong("bell_period_id"),
                            rs.getString("period_code"), rs.getString("period_name"),
                            rs.getString("rotation_day_code"), teacherId, rs.getString("teacher_name"),
                            rs.getString("room"), rs.getInt("max_seats"), rs.getInt("placed_seats"),
                            publishedSectionId);
                })
                .list();
    }

    private static List<RequestFact> loadRequestFacts(JdbcClient jdbc, long schoolId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT cr.id, cr.student_id, cr.course_id, c.course_code, c.title, cr.priority
                        FROM dbo.course_requests AS cr
                        JOIN dbo.courses AS c ON c.id = cr.course_id
                        WHERE cr.school_id = ? AND cr.school_year_id = ? AND cr.request_status = N'active'
                        ORDER BY cr.student_id, cr.id
                        """)
                .params(schoolId, schoolYearId)
                .query((rs, n) -> new RequestFact(
                        rs.getLong("id"), rs.getLong("student_id"), rs.getLong("course_id"),
                        rs.getString("course_code"), rs.getString("title"), rs.getString("priority")))
                .list();
    }

    private static List<SectionFact> toSectionFacts(List<ScenarioSectionRow> rows) {
        return rows.stream().map(r -> new SectionFact(
                r.id(), r.courseId(), r.courseCode(), r.courseTitle(), r.sectionNumber(),
                r.bellPeriodId(), r.periodCode(), r.rotationDayCode(), r.teacherUserId(),
                r.teacherName(), r.room(), r.maxSeats())).toList();
    }

    private static ScenarioSummary mapScenarioSummary(ResultSet rs, int rowNum) throws SQLException {
        long tId = rs.getLong("term_id");
        Long termId = rs.wasNull() ? null : tId;
        BigDecimal rate = rs.getBigDecimal("placement_rate_pct");
        Timestamp loaded = rs.getTimestamp("last_loaded_at");
        Timestamp pub = rs.getTimestamp("published_at");
        return new ScenarioSummary(
                rs.getLong("id"), rs.getLong("school_id"), rs.getString("school_name"),
                rs.getLong("school_year_id"), rs.getString("school_year_name"),
                termId, rs.getString("term_name"), rs.getString("name"), rs.getString("status"),
                rs.getInt("section_count"), rs.getInt("total_seats"), rs.getInt("placed_count"),
                rate, loaded != null ? loaded.toInstant() : null, pub != null ? pub.toInstant() : null);
    }

    private static String schoolScopeClause(String col, SchoolScope s, List<Object> params) {
        if (s.unrestricted()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" AND ").append(col).append(" IN (");
        int i = 0;
        for (Long id : s.schoolIds()) {
            if (i++ > 0) sb.append(", ");
            sb.append('?');
            params.add(id);
        }
        sb.append(')');
        return sb.toString();
    }

    private static long currentSchoolYearId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, ends_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year is configured."));
    }

    private static void touchScenario(java.sql.Connection conn, long scenarioId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE dbo.schedule_scenarios SET updated_at = SYSUTCDATETIME() WHERE id = ?")) {
            ps.setLong(1, scenarioId);
            ps.executeUpdate();
        }
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static String normalizePriority(String raw) {
        if (raw == null || raw.isBlank()) {
            return "primary";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (!"primary".equals(lower) && !"alternate".equals(lower)) {
            throw new IllegalArgumentException("Priority must be 'primary' or 'alternate'.");
        }
        return lower;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }
}
