package org.hydrogen.domain.counseling;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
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
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.counseling.CounselingAccessService.DeskAccess;
import org.hydrogen.domain.counseling.CounselingAccessService.StudentCounselingAccess;
import static org.hydrogen.domain.counseling.CounselingModels.*;
import org.hydrogen.domain.counseling.CounselingModels.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.spi.counseling.CounselingCompliancePack;
import org.hydrogen.spi.counseling.CounselingCompliancePack.CareerPathwaySpec;
import org.hydrogen.spi.counseling.CounselingCompliancePack.PersonalCurriculumInput;
import org.hydrogen.spi.counseling.CounselingCompliancePack.PersonalCurriculumValidation;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAudit.AreaProgress;
import org.hydrogen.spi.grading.GraduationAudit.FailedCourse;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Michigan Grade 7-12 Educational Development Plan (MCL 380.1278b), 4-year planned course sequence,
 * live Earned &amp; Projected {@link MichiganMmcAudit}, persistent Personal Curriculum overrides,
 * zero-egress EDP PDF, and FERPA Age-18-gated Parent/Student Portal EDP summary &amp; acknowledgement.
 */
public class CounselingEdpService {

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final List<String> PLAN_GRADES = List.of("08", "09", "10", "11", "12");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final MichiganMmcAudit MMC_AUDIT = new MichiganMmcAudit();

    private static final Map<String, String> GOAL_LABELS = Map.of(
            "four_year_university", "Four-year university",
            "community_college", "Community college",
            "apprenticeship_trades", "Apprenticeship / skilled trades",
            "cte_certification", "CTE certification",
            "military", "Military",
            "workforce", "Direct workforce",
            "undecided", "Exploring");

    private static final Map<String, String> AREA_LABELS = Map.of(
            "ela", "English Language Arts",
            "math", "Mathematics",
            "science", "Science",
            "social_studies", "Social Studies",
            "world_language", "World Languages",
            "vp_arts", "Visual, Performing & Applied Arts",
            "pe_health", "Physical Education & Health",
            "personal_finance", "Personal Finance",
            "elective", "Electives");

    private static final Map<String, String> BASIS_LABELS = Map.of(
            "iep_modification", "IEP modification",
            "transfer_student", "Transfer student",
            "enrichment_substitution", "Enrichment substitution",
            "algebra_ii_modification", "Algebra II modification",
            "pe_health_cte_substitution", "PE / Health CTE substitution",
            "world_language_cte_substitution", "World Language CTE / VP Arts substitution");

    private final CounselingAccessService access;
    private final CounselingCaseloadService caseloads;
    private final CounselingCompliancePack counselingPack;
    private final PortalAccessService portalAccess;
    private final PdfDocumentRenderer pdfRenderer;

    public CounselingEdpService(
            CounselingAccessService access,
            CounselingCaseloadService caseloads,
            CounselingCompliancePack counselingPack,
            PortalAccessService portalAccess,
            PdfDocumentRenderer pdfRenderer) {
        this.access = Objects.requireNonNull(access, "access");
        this.caseloads = Objects.requireNonNull(caseloads, "caseloads");
        this.counselingPack = Objects.requireNonNull(counselingPack, "counselingPack");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
    }

    // ---- Compliance Tracker (/counseling/edp) -----------------------------------------------------------

    public EdpTrackerView loadEdpTracker(
            DataSource ds, long actorUserId, Long schoolId, String gradeFilter, String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.canOpenEdpPivot()) {
            throw new SecurityException("Not authorized to view EDP compliance tracker.");
        }
        if (schoolId != null && !desk.allowsSchoolForDesk(schoolId)) {
            throw new SecurityException("Not authorized for school " + schoolId);
        }
        long yearId = caseloads.currentSchoolYearId(ds);
        String yearName = caseloads.schoolYearName(ds, yearId);
        JdbcClient jdbc = JdbcClient.create(ds);

        Map<String, String> pathwayLabels = pathwayLabelMap();
        Set<String> requiredGrades = counselingPack.requiredEdpGrades();
        boolean useCaseloadOnly = desk.hasCaseloadReach() && !desk.hasEnrollmentReach();

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT st.id AS student_id, st.sis_id, st.first_name, st.last_name,
                       COALESCE(e.grade_level, st.grade_level) AS grade_level,
                       sc.name AS school_name,
                       edp.status AS edp_status, edp.primary_pathway_code,
                       ISNULL(edp.personal_curriculum_active, 0) AS pc_active,
                       edp.reviewed_on, edp.student_acknowledged_at, edp.guardian_acknowledged_at,
                       ISNULL((SELECT CAST(SUM(pc.planned_credits) AS DECIMAL(9,2))
                               FROM dbo.student_edp_planned_courses pc
                               WHERE pc.edp_id = edp.id AND pc.status <> N'waived'), CAST(0.00 AS DECIMAL(9,2))) AS planned_total
                FROM dbo.enrollments AS e
                JOIN dbo.students AS st ON st.id = e.student_id
                JOIN dbo.schools AS sc ON sc.id = e.school_id
                LEFT JOIN dbo.student_edps AS edp
                  ON edp.student_id = st.id AND edp.school_year_id = e.school_year_id
                WHERE e.is_primary = 1
                  AND e.end_date IS NULL
                  AND st.status = N'active'
                  AND (? <= 0 OR e.school_year_id = ?)
                """);
        params.add(yearId);
        params.add(yearId);
        if (schoolId != null) {
            sql.append(" AND e.school_id = ? ");
            params.add(schoolId);
        } else if (!desk.districtWide()) {
            Set<Long> schools = desk.visibleSchoolIds();
            if (schools.isEmpty()) {
                return new EdpTrackerView(yearId, yearName, 0, 0, 0, 0, 0, ZERO, List.of());
            }
            sql.append(" AND e.school_id IN (")
                    .append(schools.stream().map(id -> "?").collect(Collectors.joining(",")))
                    .append(") ");
            params.addAll(schools);
        }
        if (useCaseloadOnly) {
            sql.append(" AND EXISTS (SELECT 1 FROM sis_internal.student_in_counselor_caseload(st.id, ?, e.school_id, e.school_year_id)) ");
            params.add(actorUserId);
        }
        sql.append(" ORDER BY st.last_name, st.first_name, st.id");

        String normGradeFilter = MichiganCounselingPack.normalizeGrade(gradeFilter);
        String filterStatus = statusFilter == null ? "all" : statusFilter.trim().toLowerCase(Locale.ROOT);

        int totalRequired = 0, reviewed = 0, inProgress = 0, notStarted = 0, pcCount = 0;
        List<EdpTrackerRow> rows = new ArrayList<>();

        record Raw(
                long studentId, String sisId, String displayName, String gradeLevel, String schoolName,
                String status, String pathwayCode, boolean pcActive, LocalDate reviewedOn,
                boolean stuAck, boolean guardAck, BigDecimal plannedTotal) {}

        List<Raw> rawList = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Date rev = rs.getDate("reviewed_on");
                    Timestamp sa = rs.getTimestamp("student_acknowledged_at");
                    Timestamp ga = rs.getTimestamp("guardian_acknowledged_at");
                    BigDecimal planned = rs.getBigDecimal("planned_total");
                    return new Raw(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("last_name") + ", " + rs.getString("first_name"),
                            rs.getString("grade_level"),
                            rs.getString("school_name"),
                            rs.getString("edp_status"),
                            rs.getString("primary_pathway_code"),
                            rs.getInt("pc_active") == 1,
                            rev != null ? rev.toLocalDate() : null,
                            sa != null,
                            ga != null,
                            planned == null ? ZERO : planned.setScale(2, RoundingMode.HALF_UP));
                })
                .list();

        for (Raw r : rawList) {
            String normGrade = MichiganCounselingPack.normalizeGrade(r.gradeLevel());
            if (normGrade == null || !requiredGrades.contains(normGrade)) {
                continue;
            }
            totalRequired++;
            String status = r.status() == null ? "not_started" : r.status();
            switch (status) {
                case "reviewed_current_year" -> reviewed++;
                case "in_progress" -> inProgress++;
                default -> notStarted++;
            }
            if (r.pcActive()) {
                pcCount++;
            }

            if (normGradeFilter != null && !normGradeFilter.equals(normGrade)) {
                continue;
            }
            boolean matchStatus = switch (filterStatus) {
                case "not_started" -> "not_started".equals(status);
                case "in_progress" -> "in_progress".equals(status);
                case "reviewed_current_year" -> "reviewed_current_year".equals(status);
                case "personal_curriculum" -> r.pcActive();
                case "missing_ack" -> "reviewed_current_year".equals(status) && !r.stuAck() && !r.guardAck();
                default -> true;
            };
            if (!matchStatus) {
                continue;
            }
            String counselorName = caseloads.resolveAssignedCounselor(ds, r.studentId(), yearId)
                    .map(ResolvedCounselor::counselorName)
                    .orElse("");
            rows.add(new EdpTrackerRow(
                    r.studentId(),
                    r.sisId(),
                    r.displayName(),
                    normGrade,
                    r.schoolName(),
                    counselorName,
                    status,
                    r.pathwayCode() == null ? null : pathwayLabels.getOrDefault(r.pathwayCode(), r.pathwayCode()),
                    r.pcActive(),
                    r.reviewedOn(),
                    r.stuAck(),
                    r.guardAck(),
                    r.plannedTotal()));
        }

        BigDecimal pct = totalRequired == 0
                ? ZERO
                : BigDecimal.valueOf(reviewed * 100L)
                        .divide(BigDecimal.valueOf(totalRequired), 1, RoundingMode.HALF_UP);

        return new EdpTrackerView(yearId, yearName, totalRequired, reviewed, inProgress, notStarted, pcCount, pct, rows);
    }

    // ---- Student EDP Workspace (/students/{id}/counseling/edp) ------------------------------------------

    public StudentEdpWorkspace loadStudentEdpWorkspace(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || (!sa.canViewTier1() && !sa.canViewTier2())) {
            throw new SecurityException("Not authorized to view EDP for student " + studentId);
        }
        return loadWorkspaceInternal(ds, studentId);
    }

    private StudentEdpWorkspace loadWorkspaceInternal(DataSource ds, long studentId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        long yearId = caseloads.currentSchoolYearId(ds);
        String yearName = caseloads.schoolYearName(ds, yearId);

        record StuMeta(long schoolId, String gradeLevel, Integer graduationCohortYear) {}
        StuMeta stu = jdbc.sql("SELECT school_id, grade_level, graduation_cohort_year FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query((rs, n) -> {
                    int cohort = rs.getInt("graduation_cohort_year");
                    Integer cohortObj = rs.wasNull() ? null : cohort;
                    return new StuMeta(rs.getLong("school_id"), rs.getString("grade_level"), cohortObj);
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        StudentEdpRecord edp = loadEdpRecord(jdbc, studentId, stu.schoolId(), yearId, yearName);
        ResolvedCounselor counselor = caseloads.resolveAssignedCounselor(ds, studentId, yearId).orElse(null);

        List<PlannedCourseItem> plannedCourses = edp.id() > 0 ? loadPlannedCourses(jdbc, edp.id()) : List.of();
        Map<String, List<PlannedCourseItem>> byGrade = new LinkedHashMap<>();
        Map<String, BigDecimal> creditsByGrade = new LinkedHashMap<>();
        for (String g : PLAN_GRADES) {
            byGrade.put(g, new ArrayList<>());
            creditsByGrade.put(g, ZERO);
        }
        for (PlannedCourseItem item : plannedCourses) {
            byGrade.computeIfAbsent(item.targetGradeLevel(), k -> new ArrayList<>()).add(item);
            creditsByGrade.merge(item.targetGradeLevel(), item.plannedCredits(), BigDecimal::add);
        }

        List<PersonalCurriculumOverrideRecord> pcOverrides = loadPersonalCurriculumRecords(jdbc, studentId);
        // Only apply approved Personal Curriculum overrides (never unapproved drafts — P1-21).
        List<CurriculumOverride> spiOverrides = pcOverrides.stream()
                .filter(o -> o.active() && o.approvedOn() != null)
                .map(o -> new CurriculumOverride(o.mmcRequirementArea(), o.requiredCredits()))
                .toList();

        List<TranscriptEntry> earnedEntries = loadEarnedTranscriptEntries(jdbc, studentId);
        List<TranscriptEntry> scheduledEntries = loadScheduledProjectedEntries(jdbc, studentId, yearId);
        List<TranscriptEntry> plannedEntries = toPlannedTranscriptEntries(plannedCourses);

        List<TranscriptEntry> allProjected = new ArrayList<>(earnedEntries.size() + scheduledEntries.size() + plannedEntries.size());
        allProjected.addAll(earnedEntries);
        allProjected.addAll(scheduledEntries);
        allProjected.addAll(plannedEntries);

        Integer cohortYear = stu.graduationCohortYear();
        Integer ninthGradeEntryYear = cohortYear != null ? cohortYear - 4 : null;
        List<GraduationAuditInput.Requirement> requirements = loadRequirementsForCohort(jdbc, cohortYear);
        GraduationAudit earnedAudit = MMC_AUDIT.audit(
                new GraduationAuditInput(requirements, earnedEntries, spiOverrides, stu.gradeLevel(), ninthGradeEntryYear),
                cohortYear);
        GraduationAudit projectedAudit = MMC_AUDIT.audit(
                new GraduationAuditInput(requirements, allProjected, spiOverrides, stu.gradeLevel(), ninthGradeEntryYear),
                cohortYear);

        Set<String> failedAreas = findUnrecoveredFailureAreas(earnedEntries, earnedAudit.failedCourses());
        Map<String, AreaProgress> projByArea = new HashMap<>();
        for (AreaProgress ap : projectedAudit.areas()) {
            projByArea.put(ap.area(), ap);
        }
        List<DualMmcAreaRow> dualRows = new ArrayList<>();
        for (AreaProgress ea : earnedAudit.areas()) {
            AreaProgress pa = projByArea.getOrDefault(ea.area(), ea);
            dualRows.add(new DualMmcAreaRow(
                    ea.area(),
                    ea.label(),
                    ea.required(),
                    ea.earned(),
                    pa.earned(),
                    ea.met(),
                    pa.met(),
                    ea.personalCurriculumOverride() != null,
                    failedAreas.contains(ea.area())));
        }

        boolean seniorMathPlanned = hasSeniorYearMath(jdbc, studentId, plannedCourses);
        List<CourseOption> catalog = loadCourseCatalog(jdbc, stu.schoolId());

        return new StudentEdpWorkspace(
                studentId, yearId, yearName, edp, counselor, counselingPack.careerPathways(),
                byGrade, creditsByGrade, dualRows, earnedAudit, projectedAudit,
                seniorMathPlanned, pcOverrides, catalog);
    }

    // ---- EDP Profile & Annual Review Writes -------------------------------------------------------------

    public long saveEdpProfile(DataSource ds, long actorUserId, long studentId, SaveEdpRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canManageEdp()) {
            throw new SecurityException("Not authorized to edit EDP for student " + studentId);
        }
        long schoolId = requireStudentSchoolId(ds, studentId);
        long yearId = caseloads.currentSchoolYearId(ds);
        if (yearId <= 0) {
            throw new IllegalArgumentException("No active school year found.");
        }

        Set<String> validPathways = counselingPack.careerPathways().stream()
                .map(CareerPathwaySpec::code)
                .collect(Collectors.toSet());
        String primary = blankToNull(req.primaryPathwayCode());
        if (primary != null && !validPathways.contains(primary)) {
            throw new IllegalArgumentException("Unsupported primary career pathway: " + primary);
        }
        String secondary = blankToNull(req.secondaryPathwayCode());
        if (secondary != null && !validPathways.contains(secondary)) {
            throw new IllegalArgumentException("Unsupported secondary career pathway: " + secondary);
        }
        String goal = blankToNull(req.postsecondaryGoalCode());
        if (goal != null && !VALID_POSTSECONDARY_GOALS.contains(goal)) {
            throw new IllegalArgumentException("Unsupported postsecondary goal: " + goal);
        }
        String url = blankToNull(req.externalPortfolioUrl());
        if (url != null && !url.toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new IllegalArgumentException("External career portfolio link must begin with https://.");
        }
        if (url != null && url.length() > 500) {
            throw new IllegalArgumentException("External career portfolio link exceeds 500 characters.");
        }
        List<String> interests = req.careerInterests().stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        String interestsJson = JSON.writeValueAsString(interests);
        String summary = blankToNull(req.counselorSummary());
        if (summary != null && summary.length() > 1000) {
            summary = summary.substring(0, 1000);
        }
        final String finalSummary = summary;

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                Long existingId = findEdpId(conn, studentId, yearId);
                if (existingId != null) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.student_edps
                            SET primary_pathway_code = ?, secondary_pathway_code = ?,
                                postsecondary_goal_code = ?, career_interests_json = ?,
                                external_portfolio_url = ?, counselor_summary = ?,
                                status = CASE WHEN status = N'not_started' THEN N'in_progress' ELSE status END,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        setNullableString(ps, 1, primary);
                        setNullableString(ps, 2, secondary);
                        setNullableString(ps, 3, goal);
                        ps.setString(4, interestsJson);
                        setNullableString(ps, 5, url);
                        setNullableString(ps, 6, finalSummary);
                        ps.setLong(7, existingId);
                        ps.executeUpdate();
                        return existingId;
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.student_edps
                            (student_id, school_id, school_year_id, primary_pathway_code, secondary_pathway_code,
                             postsecondary_goal_code, career_interests_json, external_portfolio_url,
                             personal_curriculum_active, status, counselor_summary)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, N'in_progress', ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, studentId);
                    ps.setLong(2, schoolId);
                    ps.setLong(3, yearId);
                    setNullableString(ps, 4, primary);
                    setNullableString(ps, 5, secondary);
                    setNullableString(ps, 6, goal);
                    ps.setString(7, interestsJson);
                    setNullableString(ps, 8, url);
                    setNullableString(ps, 9, finalSummary);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save student EDP", e);
        }
    }

    public long recordAnnualReview(
            DataSource ds, long actorUserId, long studentId, LocalDate reviewedOn, String summary) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canManageEdp()) {
            throw new SecurityException("Not authorized to record annual EDP review for student " + studentId);
        }
        long schoolId = requireStudentSchoolId(ds, studentId);
        long yearId = caseloads.currentSchoolYearId(ds);
        LocalDate reviewDate = reviewedOn != null ? reviewedOn : LocalDate.now();
        String cleanSummary = blankToNull(summary);
        if (cleanSummary != null && cleanSummary.length() > 1000) {
            cleanSummary = cleanSummary.substring(0, 1000);
        }
        final String finalSummary = cleanSummary;

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                Long existingId = findEdpId(conn, studentId, yearId);
                if (existingId != null) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.student_edps
                            SET status = N'reviewed_current_year',
                                reviewed_on = ?,
                                reviewed_by_user_id = ?,
                                counselor_summary = COALESCE(?, counselor_summary),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        ps.setDate(1, Date.valueOf(reviewDate));
                        ps.setLong(2, actorUserId);
                        setNullableString(ps, 3, finalSummary);
                        ps.setLong(4, existingId);
                        ps.executeUpdate();
                        return existingId;
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.student_edps
                            (student_id, school_id, school_year_id, status, reviewed_on, reviewed_by_user_id, counselor_summary)
                        VALUES (?, ?, ?, N'reviewed_current_year', ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, studentId);
                    ps.setLong(2, schoolId);
                    ps.setLong(3, yearId);
                    ps.setDate(4, Date.valueOf(reviewDate));
                    ps.setLong(5, actorUserId);
                    setNullableString(ps, 6, finalSummary);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record annual EDP review", e);
        }
    }

    // ---- 4-Year Planned Courses -------------------------------------------------------------------------

    public long addPlannedCourse(DataSource ds, long actorUserId, long studentId, AddPlannedCourseRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canManageEdp()) {
            throw new SecurityException("Not authorized to edit planned courses for student " + studentId);
        }
        String grade = MichiganCounselingPack.normalizeGrade(req.targetGradeLevel());
        if (grade == null || !VALID_EDP_GRADES.contains(grade)) {
            throw new IllegalArgumentException("Target grade level must be 08, 09, 10, 11, or 12.");
        }
        String termSlot = blankToNull(req.termSlot()) == null ? "full_year" : req.termSlot().trim().toLowerCase(Locale.ROOT);
        long schoolId = requireStudentSchoolId(ds, studentId);
        long yearId = caseloads.currentSchoolYearId(ds);

        String code = blankToNull(req.courseCode());
        String title = blankToNull(req.courseTitle());
        String mmcArea = blankToNull(req.mmcRequirementArea());
        BigDecimal credits = req.plannedCredits();

        if (req.courseId() != null && req.courseId() > 0) {
            record CRow(String code, String title, BigDecimal credits, String mmc) {}
            CRow course = JdbcClient.create(ds)
                    .sql("SELECT course_code, title, credits, mmc_requirement_area FROM dbo.courses WHERE id = ?")
                    .param(req.courseId())
                    .query((rs, n) -> new CRow(
                            rs.getString("course_code"),
                            rs.getString("title"),
                            rs.getBigDecimal("credits"),
                            rs.getString("mmc_requirement_area")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Course not found: " + req.courseId()));
            code = course.code();
            title = course.title();
            if (credits == null) {
                credits = course.credits();
            }
            if (mmcArea == null) {
                mmcArea = course.mmc();
            }
        }
        if (title == null) {
            throw new IllegalArgumentException("Course title is required.");
        }
        if (mmcArea == null || !VALID_MMC_AREAS.contains(mmcArea.toLowerCase(Locale.ROOT))) {
            mmcArea = "elective";
        } else {
            mmcArea = mmcArea.toLowerCase(Locale.ROOT);
        }
        BigDecimal finalCredits = credits == null
                ? new BigDecimal("1.00")
                : credits.setScale(2, RoundingMode.HALF_UP);
        if (finalCredits.compareTo(ZERO) < 0 || finalCredits.compareTo(new BigDecimal("4.00")) > 0) {
            throw new IllegalArgumentException("Planned credits must be between 0.00 and 4.00.");
        }
        final String finalCode = code;
        final String finalTitle = title.length() > 160 ? title.substring(0, 160) : title;
        final String finalArea = mmcArea;

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                long edpId = ensureEdpRow(conn, studentId, schoolId, yearId);
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.student_edp_planned_courses
                            (edp_id, student_id, target_grade_level, term_slot, course_id, course_code,
                             course_title, mmc_requirement_area, planned_credits, status, sort_order)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'planned', 0);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, edpId);
                    ps.setLong(2, studentId);
                    ps.setString(3, grade);
                    ps.setString(4, termSlot);
                    if (req.courseId() != null && req.courseId() > 0) {
                        ps.setLong(5, req.courseId());
                    } else {
                        ps.setNull(5, Types.BIGINT);
                    }
                    setNullableString(ps, 6, finalCode);
                    ps.setString(7, finalTitle);
                    ps.setString(8, finalArea);
                    ps.setBigDecimal(9, finalCredits);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to add planned EDP course", e);
        }
    }

    public void removePlannedCourse(DataSource ds, long actorUserId, long studentId, long plannedCourseId) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canManageEdp()) {
            throw new SecurityException("Not authorized to edit planned courses for student " + studentId);
        }
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.student_edp_planned_courses
                        SET status = N'waived', updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND student_id = ?
                        """)) {
                    ps.setLong(1, plannedCourseId);
                    ps.setLong(2, studentId);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to remove planned EDP course", e);
        }
    }

    // ---- Persistent Personal Curriculum Overrides (MCL 380.1278b(5)) ------------------------------------

    public List<CurriculumOverride> loadActivePersonalCurriculumOverrides(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        // Strictly return approved Personal Curriculum overrides only (MCL 380.1278b(5)-(9) / P1-21).
        return JdbcClient.create(ds)
                .sql("""
                        SELECT mmc_requirement_area, required_credits
                        FROM dbo.student_personal_curriculum_overrides
                        WHERE student_id = ?
                          AND active = 1
                          AND approved_on IS NOT NULL
                        ORDER BY id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> new CurriculumOverride(
                        rs.getString("mmc_requirement_area"),
                        rs.getBigDecimal("required_credits")))
                .list();
    }

    public long savePersonalCurriculumOverride(
            DataSource ds, long actorUserId, long studentId, SavePersonalCurriculumRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canManagePersonalCurriculum()) {
            throw new SecurityException("Not authorized to manage Personal Curriculum overrides for student " + studentId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = requireStudentSchoolId(ds, studentId);
        long yearId = caseloads.currentSchoolYearId(ds);

        boolean hasActiveIep = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.support_plans
                        WHERE student_id = ? AND plan_type = N'iep' AND status = N'active'
                        """)
                .param(studentId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;

        boolean hasTransferEntries = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.transcript_entries
                        WHERE student_id = ? AND is_transfer = 1
                        """)
                .param(studentId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;

        PersonalCurriculumValidation validation = counselingPack.validatePersonalCurriculum(
                new PersonalCurriculumInput(
                        req.mmcRequirementArea(),
                        req.requiredCredits(),
                        req.modificationBasis(),
                        hasActiveIep,
                        hasTransferEntries));
        if (!validation.valid()) {
            throw new PersonalCurriculumValidationException(validation.errors());
        }

        String rationale = blankToNull(req.rationale());
        if (rationale == null) {
            throw new IllegalArgumentException("Personal Curriculum rationale is required.");
        }
        if (rationale.length() > 1000) {
            rationale = rationale.substring(0, 1000);
        }
        LocalDate requestedOn = req.parentRequestedOn() != null ? req.parentRequestedOn() : LocalDate.now();
        LocalDate approvedOn = req.approvedOn();
        LocalDate reviewDue = req.annualReviewDueOn() != null
                ? req.annualReviewDueOn()
                : (approvedOn != null ? approvedOn.plusYears(1) : requestedOn.plusYears(1));
        final String finalRationale = rationale;

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                // Deactivate prior active override for this area (never hard-delete).
                try (PreparedStatement deact = conn.prepareStatement("""
                        UPDATE dbo.student_personal_curriculum_overrides
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE student_id = ? AND mmc_requirement_area = ? AND active = 1
                        """)) {
                    deact.setLong(1, studentId);
                    deact.setString(2, validation.area());
                    deact.executeUpdate();
                }

                long overrideId;
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.student_personal_curriculum_overrides
                            (student_id, school_id, mmc_requirement_area, required_credits, modification_basis,
                             parent_requested_on, approved_on, approved_by_user_id, annual_review_due_on,
                             rationale, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ins.setLong(1, studentId);
                    ins.setLong(2, schoolId);
                    ins.setString(3, validation.area());
                    ins.setBigDecimal(4, validation.requestedCredits());
                    ins.setString(5, req.modificationBasis().trim().toLowerCase(Locale.ROOT));
                    ins.setDate(6, Date.valueOf(requestedOn));
                    if (approvedOn != null) {
                        ins.setDate(7, Date.valueOf(approvedOn));
                        ins.setLong(8, actorUserId);
                    } else {
                        ins.setNull(7, Types.DATE);
                        ins.setNull(8, Types.BIGINT);
                    }
                    ins.setDate(9, Date.valueOf(reviewDue));
                    ins.setString(10, finalRationale);
                    overrideId = readInsertedId(ins);
                }

                // Mark EDP personal_curriculum_active = 1 only once the Personal Curriculum is approved (P1-21).
                if (yearId > 0 && approvedOn != null) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.student_edps
                            SET personal_curriculum_active = 1, updated_at = SYSUTCDATETIME()
                            WHERE student_id = ? AND school_year_id = ?
                            """)) {
                        upd.setLong(1, studentId);
                        upd.setLong(2, yearId);
                        upd.executeUpdate();
                    }
                }
                return overrideId;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save Personal Curriculum override", e);
        }
    }

    /** Approves a pending Personal Curriculum draft and marks the student's current EDP as PC-active. */
    public void approvePersonalCurriculumOverride(
            DataSource ds, long actorUserId, long studentId, long overrideId, LocalDate approvedOn) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canManagePersonalCurriculum()) {
            throw new SecurityException("Not authorized to approve Personal Curriculum overrides for student " + studentId);
        }
        LocalDate effectiveApproval = approvedOn != null ? approvedOn : LocalDate.now();
        long yearId = caseloads.currentSchoolYearId(ds);
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.student_personal_curriculum_overrides
                        SET approved_on = ?,
                            approved_by_user_id = ?,
                            annual_review_due_on = COALESCE(annual_review_due_on, ?),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND student_id = ? AND active = 1
                        """)) {
                    ps.setDate(1, Date.valueOf(effectiveApproval));
                    ps.setLong(2, actorUserId);
                    ps.setDate(3, Date.valueOf(effectiveApproval.plusYears(1)));
                    ps.setLong(4, overrideId);
                    ps.setLong(5, studentId);
                    int updated = ps.executeUpdate();
                    if (updated == 0) {
                        throw new IllegalArgumentException(
                                "Active Personal Curriculum override " + overrideId + " not found for student " + studentId);
                    }
                }
                if (yearId > 0) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.student_edps
                            SET personal_curriculum_active = 1, updated_at = SYSUTCDATETIME()
                            WHERE student_id = ? AND school_year_id = ?
                            """)) {
                        upd.setLong(1, studentId);
                        upd.setLong(2, yearId);
                        upd.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to approve Personal Curriculum override", e);
        }
    }

    public void deactivatePersonalCurriculumOverride(
            DataSource ds, long actorUserId, long studentId, long overrideId) {
        Objects.requireNonNull(ds, "ds");
        StudentCounselingAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canManagePersonalCurriculum()) {
            throw new SecurityException("Not authorized to deactivate Personal Curriculum overrides for student " + studentId);
        }
        long yearId = caseloads.currentSchoolYearId(ds);
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.student_personal_curriculum_overrides
                        SET active = 0, updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND student_id = ?
                        """)) {
                    ps.setLong(1, overrideId);
                    ps.setLong(2, studentId);
                    ps.executeUpdate();
                }
                int remaining = 0;
                try (PreparedStatement cnt = conn.prepareStatement(
                        "SELECT COUNT(*) FROM dbo.student_personal_curriculum_overrides WHERE student_id = ? AND active = 1 AND approved_on IS NOT NULL")) {
                    cnt.setLong(1, studentId);
                    try (ResultSet rs = cnt.executeQuery()) {
                        if (rs.next()) remaining = rs.getInt(1);
                    }
                }
                if (remaining == 0 && yearId > 0) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.student_edps
                            SET personal_curriculum_active = 0, updated_at = SYSUTCDATETIME()
                            WHERE student_id = ? AND school_year_id = ?
                            """)) {
                        upd.setLong(1, studentId);
                        upd.setLong(2, yearId);
                        upd.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to deactivate Personal Curriculum override", e);
        }
    }

    // ---- Zero-Egress EDP & 4-Year Plan PDF (PdfDocumentRenderer) ----------------------------------------

    public byte[] renderEdpPdf(DataSource ds, long actorUserId, String districtName, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentEdpWorkspace ws = loadStudentEdpWorkspace(ds, actorUserId, studentId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record StuHeader(String sisId, String displayName, String gradeLevel, String schoolName, String buildingCode) {}
        StuHeader stu = jdbc.sql("""
                        SELECT s.sis_id, s.first_name, s.last_name, s.grade_level,
                               sc.name AS school_name, sc.state_school_code
                        FROM dbo.students AS s
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new StuHeader(
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"),
                        rs.getString("school_name"),
                        rs.getString("state_school_code")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        DistrictHeader header = new DistrictHeader(
                districtName == null || districtName.isBlank() ? "Hydrogen District" : districtName,
                "",
                stu.schoolName(),
                stu.buildingCode());

        List<List<String>> rows = new ArrayList<>();
        StudentEdpRecord edp = ws.edp();
        rows.add(List.of("EDP Profile", "Primary Career Pathway",
                edp.primaryPathwayLabel() == null ? "Not selected" : edp.primaryPathwayLabel(),
                "MCL 380.1278b"));
        rows.add(List.of("EDP Profile", "Postsecondary Goal",
                edp.postsecondaryGoalLabel() == null ? "Not selected" : edp.postsecondaryGoalLabel(),
                ws.assignedCounselor() == null ? "Unassigned" : "Counselor: " + ws.assignedCounselor().counselorName()));
        if (!edp.careerInterests().isEmpty()) {
            rows.add(List.of("EDP Profile", "Career Interests", String.join(", ", edp.careerInterests()), "-"));
        }

        for (String grade : PLAN_GRADES) {
            List<PlannedCourseItem> items = ws.plannedByGrade().getOrDefault(grade, List.of());
            String gradeHeading = "08".equals(grade) ? "Grade 8 HS Credit" : "Grade " + grade;
            if (items.isEmpty()) {
                rows.add(List.of("4-Year Plan", gradeHeading, "No planned courses recorded", "0.00 cr"));
            } else {
                for (PlannedCourseItem c : items) {
                    String codeTitle = c.courseCode() != null && !c.courseCode().isBlank()
                            ? c.courseCode() + " - " + c.courseTitle() : c.courseTitle();
                    rows.add(List.of("4-Year Plan", gradeHeading, codeTitle,
                            c.plannedCredits() + " cr (" + AREA_LABELS.getOrDefault(c.mmcRequirementArea(), c.mmcRequirementArea()) + ")"));
                }
            }
        }

        for (DualMmcAreaRow area : ws.mmcAreas()) {
            String pcTag = area.hasPersonalCurriculum() ? " [PC Override]" : "";
            String status = area.projectedMet() ? "Met (Projected)" : "Short";
            rows.add(List.of("MMC Audit", area.label() + pcTag,
                    "Required: " + area.required() + " | Earned: " + area.earned() + " | Projected: " + area.projected(),
                    status));
        }

        rows.add(List.of("Annual Review", "Counselor Review",
                edp.reviewedOn() == null ? "Not yet reviewed" : edp.reviewedOn().toString(),
                edp.reviewedByName() == null ? "-" : edp.reviewedByName()));
        rows.add(List.of("Annual Review", "Student / Guardian Acknowledgement",
                "Student: " + (edp.studentAcknowledgedAt() == null ? "Pending" : edp.studentAcknowledgedAt().toString()),
                "Guardian: " + (edp.guardianAcknowledgedAt() == null ? "Pending" : edp.guardianAcknowledgedAt().toString())));

        String subtitle = "Student: " + stu.displayName()
                + " | SIS ID: " + (stu.sisId() == null ? "-" : stu.sisId())
                + " | Grade: " + (stu.gradeLevel() == null ? "-" : stu.gradeLevel())
                + " | School Year: " + ws.schoolYearName();

        TabularReportDocument doc = new TabularReportDocument(
                "Educational Development Plan (EDP) and Four-Year Course Plan",
                subtitle,
                Instant.now(),
                header,
                List.of("Section", "Item", "Details", "Credits / Status"),
                rows);
        return pdfRenderer.renderTabularReport(doc);
    }

    // ---- Parent / Student Portal Read-Only EDP Summary & Annual Review Acknowledgement ------------------

    /**
     * Loads the read-only Michigan 7-12 EDP summary for the Parent or Student Portal.
     * Strictly gated by {@link PortalAccessService#authorizeStudentAccess} (FERPA Age-18 blocks guardians
     * without an active {@code dbo.student_ferpa_waivers} row; adult students retain full access).
     */
    public PortalEdpSummary loadPortalEdpSummary(DataSource ds, long portalUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return PortalEdpSummary.disabled(studentId);
        }
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, portalUserId, studentId);
        if (!decision.allowed()) {
            throw new SecurityException("Portal access denied (" + decision.status() + ") for student " + studentId);
        }

        StudentEdpWorkspace ws = loadWorkspaceInternal(ds, studentId);
        String grade = JdbcClient.create(ds)
                .sql("SELECT grade_level FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(String.class)
                .optional()
                .orElse(null);
        String normGrade = MichiganCounselingPack.normalizeGrade(grade);
        boolean required = normGrade != null && counselingPack.requiredEdpGrades().contains(normGrade);
        boolean allowAck = JdbcClient.create(ds)
                .sql("SELECT allow_portal_edp_ack FROM dbo.counseling_district_settings WHERE id = 1")
                .query(Boolean.class)
                .optional()
                .orElse(true);

        StudentEdpRecord edp = ws.edp();
        return new PortalEdpSummary(
                true,
                required,
                studentId,
                ws.schoolYearName(),
                ws.assignedCounselor() == null ? null : ws.assignedCounselor().counselorName(),
                edp.status(),
                edp.primaryPathwayLabel(),
                edp.secondaryPathwayLabel(),
                edp.postsecondaryGoalLabel(),
                edp.careerInterests(),
                edp.reviewedOn(),
                allowAck,
                edp.studentAcknowledgedAt(),
                edp.guardianAcknowledgedAt(),
                ws.plannedByGrade(),
                ws.mmcAreas(),
                ws.earnedAudit().totalEarned(),
                ws.projectedAudit().totalEarned(),
                ws.earnedAudit().totalRequired());
    }

    /**
     * Records a one-click Parent or Student annual EDP review acknowledgement (MCL 380.1278b),
     * strictly gated by {@link PortalAccessService#authorizeStudentAccess} (FERPA Age-18 enforced).
     */
    public void acknowledgePortalEdpReview(DataSource ds, long portalUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Counseling module is disabled.");
        }
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, portalUserId, studentId);
        if (!decision.allowed()) {
            throw new SecurityException("Portal access denied (" + decision.status() + ") for student " + studentId);
        }
        boolean allowAck = JdbcClient.create(ds)
                .sql("SELECT allow_portal_edp_ack FROM dbo.counseling_district_settings WHERE id = 1")
                .query(Boolean.class)
                .optional()
                .orElse(true);
        if (!allowAck) {
            throw new IllegalStateException("Portal EDP acknowledgement is disabled by district settings.");
        }

        long schoolId = requireStudentSchoolId(ds, studentId);
        long yearId = caseloads.currentSchoolYearId(ds);
        try {
            new ActorContextConnection(ds).callAs(portalUserId, conn -> {
                long edpId = ensureEdpRow(conn, studentId, schoolId, yearId);
                if (decision.viewerRole() == ViewerRole.STUDENT) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.student_edps
                            SET student_acknowledged_at = SYSUTCDATETIME(),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        ps.setLong(1, edpId);
                        ps.executeUpdate();
                    }
                } else if (decision.viewerRole() == ViewerRole.GUARDIAN) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.student_edps
                            SET guardian_acknowledged_at = SYSUTCDATETIME(),
                                guardian_acknowledged_by_id = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        if (decision.guardianId() != null) {
                            ps.setLong(1, decision.guardianId());
                        } else {
                            ps.setNull(1, Types.BIGINT);
                        }
                        ps.setLong(2, edpId);
                        ps.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record Portal EDP acknowledgement", e);
        }
    }

    // ---- Internal loaders -------------------------------------------------------------------------------

    private StudentEdpRecord loadEdpRecord(
            JdbcClient jdbc, long studentId, long schoolId, long yearId, String yearName) {
        Map<String, String> pathwayLabels = pathwayLabelMap();
        return jdbc.sql("""
                        SELECT e.id, e.student_id, e.school_id, e.school_year_id,
                               e.primary_pathway_code, e.secondary_pathway_code, e.postsecondary_goal_code,
                               e.career_interests_json, e.external_portfolio_url, e.personal_curriculum_active,
                               e.status, e.reviewed_on, u.display_name AS reviewed_by_name,
                               e.student_acknowledged_at, e.guardian_acknowledged_at, e.guardian_acknowledged_by_id,
                               e.counselor_summary
                        FROM dbo.student_edps AS e
                        LEFT JOIN dbo.users AS u ON u.id = e.reviewed_by_user_id
                        WHERE e.student_id = ? AND e.school_year_id = ?
                        """)
                .params(studentId, yearId)
                .query((rs, n) -> {
                    String pCode = rs.getString("primary_pathway_code");
                    String sCode = rs.getString("secondary_pathway_code");
                    String gCode = rs.getString("postsecondary_goal_code");
                    Date rev = rs.getDate("reviewed_on");
                    Timestamp stuAck = rs.getTimestamp("student_acknowledged_at");
                    Timestamp guardAck = rs.getTimestamp("guardian_acknowledged_at");
                    long guardBy = rs.getLong("guardian_acknowledged_by_id");
                    boolean guardByNull = rs.wasNull();
                    return new StudentEdpRecord(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            yearName,
                            pCode,
                            pCode == null ? null : pathwayLabels.getOrDefault(pCode, pCode),
                            sCode,
                            sCode == null ? null : pathwayLabels.getOrDefault(sCode, sCode),
                            gCode,
                            gCode == null ? null : GOAL_LABELS.getOrDefault(gCode, gCode),
                            parseStringList(rs.getString("career_interests_json")),
                            rs.getString("external_portfolio_url"),
                            rs.getBoolean("personal_curriculum_active"),
                            rs.getString("status"),
                            rev != null ? rev.toLocalDate() : null,
                            rs.getString("reviewed_by_name"),
                            stuAck != null ? stuAck.toInstant() : null,
                            guardAck != null ? guardAck.toInstant() : null,
                            guardByNull ? null : guardBy,
                            rs.getString("counselor_summary"));
                })
                .optional()
                .orElseGet(() -> new StudentEdpRecord(
                        0L, studentId, schoolId, yearId, yearName,
                        null, null, null, null, null, null,
                        List.of(), null, false, "not_started",
                        null, null, null, null, null, null));
    }

    private List<PlannedCourseItem> loadPlannedCourses(JdbcClient jdbc, long edpId) {
        return jdbc.sql("""
                        SELECT id, edp_id, student_id, target_grade_level, term_slot,
                               course_id, course_code, course_title, mmc_requirement_area,
                               planned_credits, status, sort_order
                        FROM dbo.student_edp_planned_courses
                        WHERE edp_id = ? AND status <> N'waived'
                        ORDER BY target_grade_level ASC, sort_order ASC, id ASC
                        """)
                .param(edpId)
                .query((rs, n) -> {
                    long cId = rs.getLong("course_id");
                    boolean cIdNull = rs.wasNull();
                    return new PlannedCourseItem(
                            rs.getLong("id"),
                            rs.getLong("edp_id"),
                            rs.getLong("student_id"),
                            rs.getString("target_grade_level"),
                            rs.getString("term_slot"),
                            cIdNull ? null : cId,
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("mmc_requirement_area"),
                            rs.getBigDecimal("planned_credits").setScale(2, RoundingMode.HALF_UP),
                            rs.getString("status"),
                            rs.getInt("sort_order"));
                })
                .list();
    }

    private List<PersonalCurriculumOverrideRecord> loadPersonalCurriculumRecords(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT pc.id, pc.student_id, pc.school_id, pc.mmc_requirement_area,
                               pc.required_credits, pc.modification_basis, pc.parent_requested_on,
                               pc.approved_on, pc.approved_by_user_id, u.display_name AS approved_by_name,
                               pc.annual_review_due_on, pc.rationale, pc.active
                        FROM dbo.student_personal_curriculum_overrides AS pc
                        LEFT JOIN dbo.users AS u ON u.id = pc.approved_by_user_id
                        WHERE pc.student_id = ? AND pc.active = 1
                        ORDER BY pc.id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    String area = rs.getString("mmc_requirement_area");
                    String basis = rs.getString("modification_basis");
                    Date reqOn = rs.getDate("parent_requested_on");
                    Date appOn = rs.getDate("approved_on");
                    Date dueOn = rs.getDate("annual_review_due_on");
                    long appBy = rs.getLong("approved_by_user_id");
                    boolean appByNull = rs.wasNull();
                    return new PersonalCurriculumOverrideRecord(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            area,
                            AREA_LABELS.getOrDefault(area, area),
                            rs.getBigDecimal("required_credits").setScale(2, RoundingMode.HALF_UP),
                            basis,
                            BASIS_LABELS.getOrDefault(basis, basis),
                            reqOn != null ? reqOn.toLocalDate() : null,
                            appOn != null ? appOn.toLocalDate() : null,
                            appByNull ? null : appBy,
                            rs.getString("approved_by_name"),
                            dueOn != null ? dueOn.toLocalDate() : null,
                            rs.getString("rationale"),
                            rs.getBoolean("active"));
                })
                .list();
    }

    private List<TranscriptEntry> loadEarnedTranscriptEntries(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT id, course_code, course_title, letter_grade, subject_area,
                               credits_attempted, credits_earned, retake_excluded
                        FROM dbo.transcript_entries
                        WHERE student_id = ? AND status = N'posted'
                        ORDER BY id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    BigDecimal att = rs.getBigDecimal("credits_attempted");
                    BigDecimal earn = rs.getBigDecimal("credits_earned");
                    boolean excl = rs.getBoolean("retake_excluded");
                    return new TranscriptEntry(
                            rs.getLong("id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("letter_grade"),
                            "standard",
                            true,
                            rs.getString("subject_area"),
                            att == null ? ZERO : att,
                            earn == null ? ZERO : earn,
                            true,
                            att == null ? ZERO : att,
                            BigDecimal.ZERO,
                            BigDecimal.ZERO,
                            excl,
                            excl,
                            null);
                })
                .list();
    }

    private List<TranscriptEntry> loadScheduledProjectedEntries(JdbcClient jdbc, long studentId, long yearId) {
        if (yearId <= 0) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT ss.id, c.course_code, c.title, c.mmc_requirement_area, c.credits, c.high_school_credit
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        WHERE ss.student_id = ?
                          AND ss.status = N'active'
                          AND sec.school_year_id = ?
                          AND c.high_school_credit = 1
                        """)
                .params(studentId, yearId)
                .query((rs, n) -> {
                    BigDecimal cr = rs.getBigDecimal("credits");
                    BigDecimal credits = cr == null ? ZERO : cr;
                    return new TranscriptEntry(
                            -1_000_000L - rs.getLong("id"),
                            rs.getString("course_code"),
                            rs.getString("title"),
                            "IP",
                            "standard",
                            true,
                            rs.getString("mmc_requirement_area"),
                            credits,
                            credits,
                            false,
                            ZERO,
                            BigDecimal.ZERO,
                            BigDecimal.ZERO,
                            false,
                            false,
                            null);
                })
                .list();
    }

    private static List<TranscriptEntry> toPlannedTranscriptEntries(List<PlannedCourseItem> planned) {
        List<TranscriptEntry> out = new ArrayList<>();
        for (PlannedCourseItem item : planned) {
            if ("completed".equals(item.status()) || "scheduled".equals(item.status())) {
                continue;
            }
            out.add(new TranscriptEntry(
                    -2_000_000L - item.id(),
                    item.courseCode(),
                    item.courseTitle(),
                    "PL",
                    "standard",
                    true,
                    item.mmcRequirementArea(),
                    item.plannedCredits(),
                    item.plannedCredits(),
                    false,
                    ZERO,
                    BigDecimal.ZERO,
                    BigDecimal.ZERO,
                    false,
                    false,
                    null));
        }
        return out;
    }

    private static Set<String> findUnrecoveredFailureAreas(
            List<TranscriptEntry> earned, List<FailedCourse> failed) {
        if (failed.isEmpty()) {
            return Set.of();
        }
        Set<Long> failedIds = failed.stream().map(FailedCourse::entryId).collect(Collectors.toSet());
        Set<String> areas = new HashSet<>();
        for (TranscriptEntry e : earned) {
            if (failedIds.contains(e.id()) && e.mmcRequirementArea() != null) {
                areas.add(e.mmcRequirementArea());
            }
        }
        return areas;
    }

    private static boolean hasSeniorYearMath(
            JdbcClient jdbc, long studentId, List<PlannedCourseItem> plannedCourses) {
        BigDecimal seniorMath = ZERO;
        for (PlannedCourseItem c : plannedCourses) {
            if ("12".equals(c.targetGradeLevel()) && "math".equals(c.mmcRequirementArea())) {
                seniorMath = seniorMath.add(c.plannedCredits());
            }
        }
        if (seniorMath.compareTo(new BigDecimal("1.00")) >= 0) {
            return true;
        }
        BigDecimal earnedSeniorMath = jdbc.sql("""
                        SELECT COALESCE(SUM(credits_earned), CAST(0.00 AS DECIMAL(5,2)))
                        FROM dbo.transcript_entries
                        WHERE student_id = ?
                          AND status = N'posted'
                          AND subject_area = N'math'
                          AND grade_level IN (N'12')
                        """)
                .param(studentId)
                .query(BigDecimal.class)
                .optional()
                .orElse(ZERO);
        return seniorMath.add(earnedSeniorMath).compareTo(new BigDecimal("1.00")) >= 0;
    }

    private List<GraduationAuditInput.Requirement> loadRequirementsForCohort(JdbcClient jdbc, Integer cohortYear) {
        if (cohortYear == null || cohortYear < MichiganMmcAudit.PERSONAL_FINANCE_COHORT_START) {
            return MichiganMmcAudit.defaultRequirements();
        }
        record PolicyRow(BigDecimal pfCredits, String substitutionArea) {}
        Optional<PolicyRow> policy = jdbc.sql("""
                        SELECT TOP (1) personal_finance_credits, substitution_area
                        FROM dbo.district_graduation_requirements
                        WHERE cohort_year_from <= ?
                        ORDER BY cohort_year_from DESC
                        """)
                .param(cohortYear)
                .query((rs, n) -> new PolicyRow(
                        rs.getBigDecimal("personal_finance_credits"),
                        rs.getString("substitution_area")))
                .optional();
        return policy.map(p -> MichiganMmcAudit.defaultRequirements(cohortYear, p.pfCredits(), p.substitutionArea()))
                .orElseGet(() -> MichiganMmcAudit.defaultRequirements(cohortYear));
    }

    private List<CourseOption> loadCourseCatalog(JdbcClient jdbc, long schoolId) {
        return jdbc.sql("""
                        SELECT id, course_code, title, credits, mmc_requirement_area
                        FROM dbo.courses
                        WHERE active = 1
                          AND high_school_credit = 1
                          AND (school_id IS NULL OR school_id = ?)
                        ORDER BY course_code ASC, title ASC
                        """)
                .param(schoolId)
                .query((rs, n) -> {
                    BigDecimal cr = rs.getBigDecimal("credits");
                    return new CourseOption(
                            rs.getLong("id"),
                            rs.getString("course_code"),
                            rs.getString("title"),
                            cr == null ? new BigDecimal("1.00") : cr.setScale(2, RoundingMode.HALF_UP),
                            rs.getString("mmc_requirement_area"));
                })
                .list();
    }

    private Map<String, String> pathwayLabelMap() {
        return counselingPack.careerPathways().stream()
                .collect(Collectors.toMap(CareerPathwaySpec::code, CareerPathwaySpec::label, (a, b) -> a));
    }

    private static long requireStudentSchoolId(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    private static Long findEdpId(java.sql.Connection conn, long studentId, long yearId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM dbo.student_edps WHERE student_id = ? AND school_year_id = ?")) {
            ps.setLong(1, studentId);
            ps.setLong(2, yearId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static long ensureEdpRow(java.sql.Connection conn, long studentId, long schoolId, long yearId) throws SQLException {
        Long existing = findEdpId(conn, studentId, yearId);
        if (existing != null) {
            return existing;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.student_edps (student_id, school_id, school_year_id, status)
                VALUES (?, ?, ?, N'in_progress');
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, schoolId);
            ps.setLong(3, yearId);
            return readInsertedId(ps);
        }
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> list = JSON.readValue(json, STRING_LIST);
            return list == null ? List.of() : List.copyOf(list);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String blankToNull(String s) {
        return (s == null || s.trim().isEmpty()) ? null : s.trim();
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) return rs.getLong(1);
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }
}
