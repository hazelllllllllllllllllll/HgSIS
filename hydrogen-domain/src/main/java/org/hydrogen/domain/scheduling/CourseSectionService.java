package org.hydrogen.domain.scheduling;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Manages district courses, class sections (including cross-campus {@code host_school_id} sections),
 * section teacher assignments, and cross-campus travel buffers.
 */
public final class CourseSectionService {

    public static final Set<String> GPA_WEIGHT_TIERS = Set.of(
            "standard", "honors", "advanced_placement", "ib", "dual_enrollment", "none");
    public static final Set<String> TEACHER_ROLES = Set.of(
            "primary", "co_teacher", "substitute", "aide");

    private static final String SELECT_SECTION = """
            SELECT s.id, s.school_year_id, sy.name AS school_year_name,
                   s.term_id, t.name AS term_name,
                   s.school_id, sc.name AS school_name,
                   s.host_school_id, hsc.name AS host_school_name,
                   s.course_id, c.course_code, c.title AS course_title,
                   s.section_number,
                   s.bell_period_id, bp.code AS period_code, bp.name AS period_name, bp.starts_at, bp.ends_at,
                   s.rotation_day_code, s.room, s.max_enrollment,
                   (SELECT COUNT(*) FROM dbo.student_schedules ss
                    WHERE ss.section_id = s.id
                      AND (ss.status = N'active'
                           OR (ss.status = N'dropped' AND ss.end_date > ?))) AS active_enrollment_count,
                   (SELECT STRING_AGG(u.display_name, N', ') WITHIN GROUP (ORDER BY st.teacher_role, u.display_name)
                    FROM dbo.section_teachers st
                    JOIN dbo.users u ON u.id = st.user_id
                    WHERE st.section_id = s.id AND st.active = 1) AS teacher_names,
                   s.takes_attendance, s.active, s.edlink_id
            FROM dbo.sections s
            JOIN dbo.school_years sy ON sy.id = s.school_year_id
            JOIN dbo.schools sc ON sc.id = s.school_id
            JOIN dbo.courses c ON c.id = s.course_id
            LEFT JOIN dbo.schools hsc ON hsc.id = s.host_school_id
            LEFT JOIN dbo.terms t ON t.id = s.term_id
            LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
            """;

    // ---- Courses ------------------------------------------------------------------------------------

    public ServiceResult<Long> createCourse(DataSource ds, CourseInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Problem> problems = validateCourse(jdbc, input);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        BigDecimal credits = input.credits() == null ? new BigDecimal("1.00") : input.credits();
        String tier = input.gpaWeightTier() == null || input.gpaWeightTier().isBlank()
                ? "standard"
                : input.gpaWeightTier().trim();
        try {
            long id = SchedulingDb.insertId(jdbc, """
                    INSERT INTO dbo.courses
                        (district_id, school_id, course_code, title, department, sced_code, credits,
                         gpa_weight_tier, mmc_requirement_area, high_school_credit, active)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                    """,
                    input.districtId(),
                    SchedulingDb.bigint(input.schoolId()),
                    input.courseCode().trim(),
                    input.title().trim(),
                    SchedulingDb.text(SchedulingDb.clean(input.department())),
                    SchedulingDb.text(SchedulingDb.clean(input.scedCode())),
                    credits,
                    tier,
                    SchedulingDb.text(SchedulingDb.clean(input.mmcRequirementArea())),
                    input.highSchoolCredit());
            return ServiceResult.ok(id);
        } catch (RuntimeException e) {
            Problem p = SchedulingDb.asProblem(e);
            if (p != null) {
                return ServiceResult.failed(List.of(p));
            }
            throw e;
        }
    }

    public ServiceResult<Void> updateCourse(DataSource ds, long courseId, CourseInput input, boolean active) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Course> currentOpt = findCourse(ds, courseId);
        if (currentOpt.isEmpty()) {
            return ServiceResult.failed("courseId", "That course was not found.");
        }
        Course current = currentOpt.get();
        List<Problem> problems = validateCourse(jdbc, input);
        if (current.edlinkId() != null
                && (!current.courseCode().equalsIgnoreCase(SchedulingDb.clean(input.courseCode()))
                        || !current.title().equals(SchedulingDb.clean(input.title())))) {
            problems.add(Problem.of("courseCode", "Course code and title are managed by roster sync on synced courses."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        BigDecimal credits = input.credits() == null ? current.credits() : input.credits();
        String tier = input.gpaWeightTier() == null || input.gpaWeightTier().isBlank()
                ? current.gpaWeightTier()
                : input.gpaWeightTier().trim();
        try {
            jdbc.sql("""
                    UPDATE dbo.courses
                    SET school_id = ?, course_code = ?, title = ?, department = ?, sced_code = ?,
                        credits = ?, gpa_weight_tier = ?, mmc_requirement_area = ?, high_school_credit = ?,
                        active = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(
                            SchedulingDb.bigint(input.schoolId()),
                            input.courseCode().trim(),
                            input.title().trim(),
                            SchedulingDb.text(SchedulingDb.clean(input.department())),
                            SchedulingDb.text(SchedulingDb.clean(input.scedCode())),
                            credits,
                            tier,
                            SchedulingDb.text(SchedulingDb.clean(input.mmcRequirementArea())),
                            input.highSchoolCredit(),
                            active,
                            courseId)
                    .update();
            return ServiceResult.ok(null);
        } catch (RuntimeException e) {
            Problem p = SchedulingDb.asProblem(e);
            if (p != null) {
                return ServiceResult.failed(List.of(p));
            }
            throw e;
        }
    }

    public Optional<Course> findCourse(DataSource ds, long courseId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, district_id, school_id, course_code, title, department, sced_code, credits,
                               gpa_weight_tier, mmc_requirement_area, high_school_credit, active, edlink_id
                        FROM dbo.courses WHERE id = ?
                        """)
                .param(courseId)
                .query(CourseSectionService::mapCourse)
                .optional();
    }

    public List<Course> listCourses(DataSource ds, Long schoolId, boolean activeOnly) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, district_id, school_id, course_code, title, department, sced_code, credits,
                       gpa_weight_tier, mmc_requirement_area, high_school_credit, active, edlink_id
                FROM dbo.courses WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolId != null) {
            sql.append(" AND (school_id IS NULL OR school_id = ?)");
            params.add(schoolId);
        }
        if (activeOnly) {
            sql.append(" AND active = 1");
        }
        sql.append(" ORDER BY course_code ASC, title ASC, id ASC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(CourseSectionService::mapCourse).list();
    }

    // ---- Sections -----------------------------------------------------------------------------------

    public ServiceResult<Long> createSection(DataSource ds, SectionInput input) {
        return createSection(ds, null, input);
    }

    /**
     * Creates a section. When {@code actorUserId} is non-null the insert runs inside
     * {@link org.hydrogen.db.audit.ActorContextConnection} so audit triggers name the actor.
     */
    public ServiceResult<Long> createSection(DataSource ds, Long actorUserId, SectionInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Problem> problems = validateSection(jdbc, input);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        Long hostSchoolId = effectiveHost(input);
        try {
            long id = SchedulingDb.audited(ds, actorUserId, () -> SchedulingDb.insertId(jdbc, """
                    INSERT INTO dbo.sections
                        (school_year_id, term_id, school_id, host_school_id, course_id, section_number,
                         bell_period_id, rotation_day_code, room, max_enrollment, takes_attendance, active)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                    """,
                    input.schoolYearId(),
                    SchedulingDb.bigint(input.termId()),
                    input.schoolId(),
                    SchedulingDb.bigint(hostSchoolId),
                    input.courseId(),
                    input.sectionNumber().trim(),
                    SchedulingDb.bigint(input.bellPeriodId()),
                    SchedulingDb.text(SchedulingDb.cleanUpper(input.rotationDayCode())),
                    SchedulingDb.text(SchedulingDb.clean(input.room())),
                    SchedulingDb.integer(input.maxEnrollment()),
                    input.takesAttendance()));
            return ServiceResult.ok(id);
        } catch (RuntimeException e) {
            Problem p = SchedulingDb.asProblem(e);
            if (p != null) {
                return ServiceResult.failed(List.of(p));
            }
            throw e;
        }
    }

    public ServiceResult<Void> updateSection(DataSource ds, long sectionId, SectionInput input, boolean active) {
        return updateSection(ds, null, sectionId, input, active);
    }

    /**
     * Updates a section. When {@code actorUserId} is non-null the update runs inside
     * {@link org.hydrogen.db.audit.ActorContextConnection} so audit triggers name the actor.
     */
    public ServiceResult<Void> updateSection(
            DataSource ds, Long actorUserId, long sectionId, SectionInput input, boolean active) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Section> currentOpt = findSection(ds, sectionId);
        if (currentOpt.isEmpty()) {
            return ServiceResult.failed("sectionId", "That section was not found.");
        }
        Section current = currentOpt.get();
        List<Problem> problems = validateSection(jdbc, input);
        if (current.edlinkId() != null
                && (current.schoolId() != input.schoolId()
                        || current.courseId() != input.courseId()
                        || !current.sectionNumber().equalsIgnoreCase(SchedulingDb.clean(input.sectionNumber())))) {
            problems.add(Problem.of("sectionNumber", "School, course, and section number are managed by roster sync."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        Long hostSchoolId = effectiveHost(input);
        SchedulingDb.audited(ds, actorUserId, () -> jdbc.sql("""
                UPDATE dbo.sections
                SET term_id = ?, school_id = ?, host_school_id = ?, course_id = ?, section_number = ?,
                    bell_period_id = ?, rotation_day_code = ?, room = ?, max_enrollment = ?,
                    takes_attendance = ?, active = ?, updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)
                .params(
                        SchedulingDb.bigint(input.termId()),
                        input.schoolId(),
                        SchedulingDb.bigint(hostSchoolId),
                        input.courseId(),
                        input.sectionNumber().trim(),
                        SchedulingDb.bigint(input.bellPeriodId()),
                        SchedulingDb.text(SchedulingDb.cleanUpper(input.rotationDayCode())),
                        SchedulingDb.text(SchedulingDb.clean(input.room())),
                        SchedulingDb.integer(input.maxEnrollment()),
                        input.takesAttendance(),
                        active,
                        sectionId)
                .update());
        return ServiceResult.ok(null);
    }

    public Optional<Section> findSection(DataSource ds, long sectionId) {
        return findSection(ds, sectionId, SchedulingClock.today());
    }

    /** The section, with its seat count taken as of {@code today} (pending drops still hold a seat). */
    public Optional<Section> findSection(DataSource ds, long sectionId, LocalDate today) {
        return JdbcClient.create(ds)
                .sql(SELECT_SECTION + " WHERE s.id = ?")
                .params(SchedulingDb.date(today), sectionId)
                .query(CourseSectionService::mapSection)
                .optional();
    }

    /**
     * Lists active sections matching the given optional filters. {@code allowedSchoolIds} (when non-null)
     * restricts results to sections offered or hosted by one of those schools.
     */
    public List<Section> listSections(
            DataSource ds,
            Long schoolYearId,
            Long schoolId,
            Long termId,
            String periodCode,
            String rotationDayCode,
            Set<Long> allowedSchoolIds) {
        return listSections(ds, schoolYearId, schoolId, termId, periodCode, rotationDayCode, allowedSchoolIds,
                SchedulingClock.today());
    }

    /** {@link #listSections(DataSource, Long, Long, Long, String, String, Set)} with seat counts as of {@code today}. */
    public List<Section> listSections(
            DataSource ds,
            Long schoolYearId,
            Long schoolId,
            Long termId,
            String periodCode,
            String rotationDayCode,
            Set<Long> allowedSchoolIds,
            LocalDate today) {
        if (allowedSchoolIds != null && allowedSchoolIds.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder(SELECT_SECTION).append(" WHERE s.active = 1");
        List<Object> params = new ArrayList<>();
        params.add(SchedulingDb.date(today));
        if (schoolYearId != null) {
            sql.append(" AND s.school_year_id = ?");
            params.add(schoolYearId);
        }
        if (schoolId != null) {
            sql.append(" AND (s.school_id = ? OR s.host_school_id = ?)");
            params.add(schoolId);
            params.add(schoolId);
        }
        if (allowedSchoolIds != null) {
            String placeholders = String.join(", ", allowedSchoolIds.stream().map(id -> "?").toList());
            sql.append(" AND (s.school_id IN (").append(placeholders).append(")")
                    .append(" OR s.host_school_id IN (").append(placeholders).append("))");
            params.addAll(allowedSchoolIds);
            params.addAll(allowedSchoolIds);
        }
        if (termId != null) {
            sql.append(" AND s.term_id = ?");
            params.add(termId);
        }
        String cleanPeriod = SchedulingDb.clean(periodCode);
        if (cleanPeriod != null) {
            sql.append(" AND bp.code = ?");
            params.add(cleanPeriod);
        }
        String cleanDay = SchedulingDb.cleanUpper(rotationDayCode);
        if (cleanDay != null) {
            if ("DAILY".equals(cleanDay)) {
                sql.append(" AND s.rotation_day_code IS NULL");
            } else {
                sql.append(" AND (s.rotation_day_code = ? OR s.rotation_day_code IS NULL)");
                params.add(cleanDay);
            }
        }
        sql.append(" ORDER BY COALESCE(bp.sort_order, 9999) ASC, bp.starts_at ASC, c.course_code ASC, s.section_number ASC, s.id ASC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(CourseSectionService::mapSection).list();
    }

    // ---- Section teachers ---------------------------------------------------------------------------

    public ServiceResult<Long> assignTeacher(
            DataSource ds, long sectionId, long userId, String teacherRole, LocalDate startsOn, LocalDate endsOn) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        List<Problem> problems = new ArrayList<>();
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.sections WHERE id = ?", sectionId)) {
            problems.add(Problem.of("sectionId", "That section was not found."));
        }
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.users WHERE id = ?", userId)) {
            problems.add(Problem.of("userId", "That staff member was not found."));
        }
        String role = teacherRole == null || teacherRole.isBlank() ? "primary" : teacherRole.trim();
        if (!TEACHER_ROLES.contains(role)) {
            problems.add(Problem.of("teacherRole", "Choose a valid teacher role."));
        }
        if (startsOn != null && endsOn != null && endsOn.isBefore(startsOn)) {
            problems.add(Problem.of("endsOn", "The teacher assignment end date cannot be before its start date."));
        }
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        try {
            long id = SchedulingDb.insertId(jdbc, """
                    INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, ends_on, active)
                    VALUES (?, ?, ?, ?, ?, 1)
                    """,
                    sectionId, userId, role, SchedulingDb.date(startsOn), SchedulingDb.date(endsOn));
            return ServiceResult.ok(id);
        } catch (RuntimeException e) {
            Problem p = SchedulingDb.asProblem(e);
            if (p != null) {
                return ServiceResult.failed(List.of(p));
            }
            throw e;
        }
    }

    public ServiceResult<Void> endTeacherAssignment(DataSource ds, long assignmentId, LocalDate endsOn) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<SectionTeacher> existing = jdbc.sql("""
                SELECT st.id, st.section_id, st.user_id, u.display_name, st.teacher_role,
                       st.starts_on, st.ends_on, st.active, st.edlink_id
                FROM dbo.section_teachers st
                JOIN dbo.users u ON u.id = st.user_id
                WHERE st.id = ?
                """).param(assignmentId).query(CourseSectionService::mapTeacher).optional();
        if (existing.isEmpty()) {
            return ServiceResult.failed("assignmentId", "That teacher assignment was not found.");
        }
        SectionTeacher st = existing.get();
        LocalDate effectiveEnd = endsOn == null ? SchedulingClock.today() : endsOn;
        if (st.startsOn() != null && effectiveEnd.isBefore(st.startsOn())) {
            return ServiceResult.failed("endsOn", "The assignment end date cannot be before its start date.");
        }
        jdbc.sql("""
                UPDATE dbo.section_teachers
                SET active = 0, ends_on = ?, updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """).params(SchedulingDb.date(effectiveEnd), assignmentId).update();
        return ServiceResult.ok(null);
    }

    public List<SectionTeacher> listTeachers(DataSource ds, long sectionId, boolean activeOnly) {
        String sql = """
                SELECT st.id, st.section_id, st.user_id, u.display_name, st.teacher_role,
                       st.starts_on, st.ends_on, st.active, st.edlink_id
                FROM dbo.section_teachers st
                JOIN dbo.users u ON u.id = st.user_id
                WHERE st.section_id = ?
                """ + (activeOnly ? " AND st.active = 1" : "")
                + " ORDER BY st.active DESC, st.teacher_role ASC, u.display_name ASC, st.id ASC";
        return JdbcClient.create(ds).sql(sql).param(sectionId).query(CourseSectionService::mapTeacher).list();
    }

    // ---- Travel buffers & directory helpers ---------------------------------------------------------

    public ServiceResult<Long> setTravelBuffer(DataSource ds, long fromSchoolId, long toSchoolId, int travelMinutes) {
        Objects.requireNonNull(ds, "ds");
        if (fromSchoolId == toSchoolId) {
            return ServiceResult.failed("toSchoolId", "Choose two different buildings for a travel buffer.");
        }
        if (travelMinutes < 0 || travelMinutes > 240) {
            return ServiceResult.failed("travelMinutes", "Travel buffer must be between 0 and 240 minutes.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        long id = SchedulingDb.inTransaction(ds, () -> {
            Optional<Long> existing = jdbc.sql("""
                    SELECT id FROM dbo.campus_travel_buffers WHERE from_school_id = ? AND to_school_id = ?
                    """).params(fromSchoolId, toSchoolId).query(Long.class).optional();
            if (existing.isPresent()) {
                jdbc.sql("""
                        UPDATE dbo.campus_travel_buffers
                        SET travel_minutes = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """).params(travelMinutes, existing.get()).update();
                return existing.get();
            }
            return SchedulingDb.insertId(jdbc, """
                    INSERT INTO dbo.campus_travel_buffers (from_school_id, to_school_id, travel_minutes)
                    VALUES (?, ?, ?)
                    """, fromSchoolId, toSchoolId, travelMinutes);
        });
        return ServiceResult.ok(id);
    }

    public List<TermOption> listTerms(DataSource ds, Long schoolYearId, Long schoolId) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, school_year_id, school_id, code, name, term_kind, starts_on, ends_on, is_current
                FROM dbo.terms WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolYearId != null) {
            sql.append(" AND school_year_id = ?");
            params.add(schoolYearId);
        }
        if (schoolId != null) {
            sql.append(" AND (school_id IS NULL OR school_id = ?)");
            params.add(schoolId);
        }
        sql.append(" ORDER BY starts_on ASC, name ASC, id ASC");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long sc = rs.getLong("school_id");
                    Long termSchoolId = rs.wasNull() ? null : sc;
                    return new TermOption(
                            rs.getLong("id"),
                            rs.getLong("school_year_id"),
                            termSchoolId,
                            rs.getString("code"),
                            rs.getString("name"),
                            rs.getString("term_kind"),
                            rs.getObject("starts_on", LocalDate.class),
                            rs.getObject("ends_on", LocalDate.class),
                            rs.getBoolean("is_current"));
                })
                .list();
    }

    /** Host buildings each school may place sections at: active {@code school_program_links}, keyed by sending school. */
    public java.util.Map<Long, Set<Long>> activeHostLinks(DataSource ds) {
        java.util.Map<Long, Set<Long>> links = new java.util.LinkedHashMap<>();
        JdbcClient.create(ds)
                .sql("SELECT sending_school_id, host_school_id FROM dbo.school_program_links WHERE active = 1")
                .query(rs -> {
                    links.computeIfAbsent(rs.getLong("sending_school_id"), k -> new java.util.LinkedHashSet<>())
                            .add(rs.getLong("host_school_id"));
                });
        return links;
    }

    public Optional<Long> currentSchoolYearId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, ends_on DESC, id DESC")
                .query(Long.class)
                .optional();
    }

    public Optional<Long> currentDistrictId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC")
                .query(Long.class)
                .optional();
    }

    // ---- validation & mappers -----------------------------------------------------------------------

    private static List<Problem> validateCourse(JdbcClient jdbc, CourseInput input) {
        List<Problem> problems = new ArrayList<>();
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.districts WHERE id = ?", input.districtId())) {
            problems.add(Problem.of("districtId", "That district was not found."));
        }
        if (input.schoolId() != null
                && !exists(jdbc, "SELECT COUNT(*) FROM dbo.schools WHERE id = ?", input.schoolId())) {
            problems.add(Problem.of("schoolId", "That school was not found."));
        }
        String code = SchedulingDb.clean(input.courseCode());
        if (code == null || code.length() > 40) {
            problems.add(Problem.of("courseCode", "Enter a course code of 1 to 40 characters."));
        }
        String title = SchedulingDb.clean(input.title());
        if (title == null || title.length() > 160) {
            problems.add(Problem.of("title", "Enter a course title of 1 to 160 characters."));
        }
        if (input.credits() != null && input.credits().signum() < 0) {
            problems.add(Problem.of("credits", "Course credits cannot be negative."));
        }
        String tier = input.gpaWeightTier() == null || input.gpaWeightTier().isBlank()
                ? "standard"
                : input.gpaWeightTier().trim();
        if (!GPA_WEIGHT_TIERS.contains(tier)) {
            problems.add(Problem.of("gpaWeightTier", "Choose a valid GPA weight tier."));
        }
        return problems;
    }

    private static List<Problem> validateSection(JdbcClient jdbc, SectionInput input) {
        List<Problem> problems = new ArrayList<>();
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.school_years WHERE id = ?", input.schoolYearId())) {
            problems.add(Problem.of("schoolYearId", "That school year was not found."));
        }
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.schools WHERE id = ? AND active = 1", input.schoolId())) {
            problems.add(Problem.of("schoolId", "Choose an active offering school."));
        }
        Long hostSchoolId = effectiveHost(input);
        if (hostSchoolId != null) {
            if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.schools WHERE id = ? AND active = 1", hostSchoolId)) {
                problems.add(Problem.of("hostSchoolId", "Choose an active host building."));
            } else if (!exists(jdbc, """
                    SELECT COUNT(*) FROM dbo.school_program_links
                    WHERE sending_school_id = ? AND host_school_id = ? AND active = 1
                    """, input.schoolId(), hostSchoolId)) {
                problems.add(Problem.of("hostSchoolId",
                        "The offering school has no active program link to that host building."));
            }
        }
        // The course and term belong to the offering school or to the whole district.
        if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.courses WHERE id = ? AND active = 1", input.courseId())) {
            problems.add(Problem.of("courseId", "Choose an active course."));
        } else if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.courses WHERE id = ? AND (school_id IS NULL OR school_id = ?)",
                input.courseId(), input.schoolId())) {
            problems.add(Problem.of("courseId", "That course belongs to another school."));
        }
        if (input.termId() != null) {
            if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.terms WHERE id = ? AND school_year_id = ?",
                    input.termId(), input.schoolYearId())) {
                problems.add(Problem.of("termId", "That term does not belong to the chosen school year."));
            } else if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.terms WHERE id = ? AND (school_id IS NULL OR school_id = ?)",
                    input.termId(), input.schoolId())) {
                problems.add(Problem.of("termId", "That term belongs to another school."));
            }
        }
        // The section meets on the bells of the building it meets in: the host when hosted, else the offering school.
        if (input.bellPeriodId() != null) {
            long meetsAt = hostSchoolId != null ? hostSchoolId : input.schoolId();
            if (!exists(jdbc, "SELECT COUNT(*) FROM dbo.bell_periods WHERE id = ?", input.bellPeriodId())) {
                problems.add(Problem.of("bellPeriodId", "That bell period was not found."));
            } else if (!exists(jdbc, """
                    SELECT COUNT(*) FROM dbo.bell_periods bp
                    JOIN dbo.bell_schedules bs ON bs.id = bp.bell_schedule_id
                    WHERE bp.id = ? AND bs.school_id = ? AND bs.school_year_id = ?
                    """, input.bellPeriodId(), meetsAt, input.schoolYearId())) {
                problems.add(Problem.of("bellPeriodId",
                        "Choose a bell period from the building where the section meets, for the same school year."));
            }
        }
        String sectionNo = SchedulingDb.clean(input.sectionNumber());
        if (sectionNo == null || sectionNo.length() > 24) {
            problems.add(Problem.of("sectionNumber", "Enter a section number of 1 to 24 characters."));
        }
        String dayCode = SchedulingDb.cleanUpper(input.rotationDayCode());
        if (dayCode != null && dayCode.length() > 16) {
            problems.add(Problem.of("rotationDayCode", "Rotation day code can be at most 16 characters."));
        }
        String room = SchedulingDb.clean(input.room());
        if (room != null && room.length() > 40) {
            problems.add(Problem.of("room", "Room can be at most 40 characters."));
        }
        if (input.maxEnrollment() != null && input.maxEnrollment() < 0) {
            problems.add(Problem.of("maxEnrollment", "Maximum enrollment cannot be negative."));
        }
        return problems;
    }

    /** The host building, or {@code null} when the section meets at its offering school. */
    private static Long effectiveHost(SectionInput input) {
        return input.hostSchoolId() != null && input.hostSchoolId().longValue() == input.schoolId()
                ? null
                : input.hostSchoolId();
    }

    private static boolean exists(JdbcClient jdbc, String countSql, Object... params) {
        return jdbc.sql(countSql).params(params).query(Long.class).single() > 0;
    }

    private static Course mapCourse(ResultSet rs, int n) throws SQLException {
        long sc = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : sc;
        return new Course(
                rs.getLong("id"),
                rs.getLong("district_id"),
                schoolId,
                rs.getString("course_code"),
                rs.getString("title"),
                rs.getString("department"),
                rs.getString("sced_code"),
                rs.getBigDecimal("credits"),
                rs.getString("gpa_weight_tier"),
                rs.getString("mmc_requirement_area"),
                rs.getBoolean("high_school_credit"),
                rs.getBoolean("active"),
                rs.getString("edlink_id"));
    }

    static Section mapSection(ResultSet rs, int n) throws SQLException {
        long term = rs.getLong("term_id");
        Long termId = rs.wasNull() ? null : term;
        long host = rs.getLong("host_school_id");
        Long hostId = rs.wasNull() ? null : host;
        long period = rs.getLong("bell_period_id");
        Long periodId = rs.wasNull() ? null : period;
        int max = rs.getInt("max_enrollment");
        Integer maxEnrollment = rs.wasNull() ? null : max;
        return new Section(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                termId,
                rs.getString("term_name"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                hostId,
                rs.getString("host_school_name"),
                rs.getLong("course_id"),
                rs.getString("course_code"),
                rs.getString("course_title"),
                rs.getString("section_number"),
                periodId,
                rs.getString("period_code"),
                rs.getString("period_name"),
                rs.getObject("starts_at", LocalTime.class),
                rs.getObject("ends_at", LocalTime.class),
                rs.getString("rotation_day_code"),
                rs.getString("room"),
                maxEnrollment,
                rs.getInt("active_enrollment_count"),
                rs.getString("teacher_names"),
                rs.getBoolean("takes_attendance"),
                rs.getBoolean("active"),
                rs.getString("edlink_id"));
    }

    private static SectionTeacher mapTeacher(ResultSet rs, int n) throws SQLException {
        return new SectionTeacher(
                rs.getLong("id"),
                rs.getLong("section_id"),
                rs.getLong("user_id"),
                rs.getString("display_name"),
                rs.getString("teacher_role"),
                rs.getObject("starts_on", LocalDate.class),
                rs.getObject("ends_on", LocalDate.class),
                rs.getBoolean("active"),
                rs.getString("edlink_id"));
    }
}
