package org.hydrogen.domain.api;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.api.ApiV1QueryService.Page;
import org.hydrogen.domain.api.MobileApiV1Models.AnnouncementDto;
import org.hydrogen.domain.api.MobileApiV1Models.AssignmentGradeDto;
import org.hydrogen.domain.api.MobileApiV1Models.AttendanceCodeOptionDto;
import org.hydrogen.domain.api.MobileApiV1Models.AttendanceEventDto;
import org.hydrogen.domain.api.MobileApiV1Models.AttendanceMarkInput;
import org.hydrogen.domain.api.MobileApiV1Models.AttendanceSubmissionResultDto;
import org.hydrogen.domain.api.MobileApiV1Models.BehaviorChipDto;
import org.hydrogen.domain.api.MobileApiV1Models.BehaviorChipsCatalogDto;
import org.hydrogen.domain.api.MobileApiV1Models.BehaviorIncidentSummaryDto;
import org.hydrogen.domain.api.MobileApiV1Models.BehaviorReferralInput;
import org.hydrogen.domain.api.MobileApiV1Models.BehaviorReferralResultDto;
import org.hydrogen.domain.api.MobileApiV1Models.CafeteriaSummaryDto;
import org.hydrogen.domain.api.MobileApiV1Models.FeeSummaryDto;
import org.hydrogen.domain.api.MobileApiV1Models.FormSignInput;
import org.hydrogen.domain.api.MobileApiV1Models.LinkedStudentDto;
import org.hydrogen.domain.api.MobileApiV1Models.MeDto;
import org.hydrogen.domain.api.MobileApiV1Models.MessageEntryDto;
import org.hydrogen.domain.api.MobileApiV1Models.MessageThreadDetailDto;
import org.hydrogen.domain.api.MobileApiV1Models.MessageThreadSummaryDto;
import org.hydrogen.domain.api.MobileApiV1Models.MobileApiForbiddenException;
import org.hydrogen.domain.api.MobileApiV1Models.MobileApiValidationException;
import org.hydrogen.domain.api.MobileApiV1Models.MobileSchoolDto;
import org.hydrogen.domain.api.MobileApiV1Models.MobileStudentFormDto;
import org.hydrogen.domain.api.MobileApiV1Models.PbisRecognitionDto;
import org.hydrogen.domain.api.MobileApiV1Models.ScheduleSectionDto;
import org.hydrogen.domain.api.MobileApiV1Models.SectionGradeSummaryDto;
import org.hydrogen.domain.api.MobileApiV1Models.SectionRosterDto;
import org.hydrogen.domain.api.MobileApiV1Models.SectionRosterStudentDto;
import org.hydrogen.domain.api.MobileApiV1Models.StudentAssignmentItemDto;
import org.hydrogen.domain.api.MobileApiV1Models.StudentAttendanceDto;
import org.hydrogen.domain.api.MobileApiV1Models.StudentBehaviorOverviewDto;
import org.hydrogen.domain.api.MobileApiV1Models.StudentServicesOverviewDto;
import org.hydrogen.domain.api.MobileApiV1Models.TeacherSectionDto;
import org.hydrogen.domain.api.MobileApiV1Models.TransportationSummaryDto;
import org.hydrogen.domain.attendance.AttendanceAccessService;
import org.hydrogen.domain.attendance.AttendanceCode;
import org.hydrogen.domain.attendance.AttendanceCodeRepository;
import org.hydrogen.domain.attendance.AttendanceSettings;
import org.hydrogen.domain.attendance.DailyAttendanceRollupService;
import org.hydrogen.domain.attendance.TakeClassAttendanceService;
import org.hydrogen.domain.attendance.TakeClassAttendanceService.MarkInput;
import org.hydrogen.domain.attendance.TakeClassAttendanceService.SubmitResult;
import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService;
import org.hydrogen.domain.discipline.DisciplineBehaviorConfigService.BehaviorChip;
import org.hydrogen.domain.discipline.DisciplineTaxonomy;
import org.hydrogen.domain.forms.DigitalFormAccessService;
import org.hydrogen.domain.forms.DigitalFormAssignmentService;
import org.hydrogen.domain.forms.DigitalFormModels.FormSubmission;
import org.hydrogen.domain.forms.DigitalFormModels.PortalFormSummary;
import org.hydrogen.domain.forms.DigitalFormModels.SubmitSignatureRequest;
import org.hydrogen.domain.forms.DigitalFormSubmissionService;
import org.hydrogen.domain.forms.DigitalFormTemplateService;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.LinkedStudentCard;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.portals.WhatIfCalculator.AssignmentEntry;
import org.hydrogen.domain.portals.WhatIfCalculator.AssignmentProjection;
import org.hydrogen.domain.portals.WhatIfCalculator.CategorySpec;
import org.hydrogen.domain.portals.WhatIfCalculator.GradingScale;
import org.hydrogen.domain.portals.WhatIfCalculator.ProjectionResult;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.search.StudentPhotoService;
import org.hydrogen.domain.search.UnifiedSearchModels.StudentPhotoBinary;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedComplianceDocumentService;
import org.hydrogen.domain.sped.SpedCustomFormService;
import org.hydrogen.domain.sped.SpedCustomFormService.SignSpedPortalFormCommand;
import org.hydrogen.domain.sped.SpedCustomFormService.SpedPlanFormView;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Scope-, reach-, and confidentiality-gated domain service for the standalone SIS Mobile API v1
 * ({@code /api/v1/**}).
 *
 * <p>Security &amp; compliance invariants:
 * <ul>
 *   <li>Every student endpoint enforces FERPA reach via {@link StudentScopeService}, active teacher section
 *       assignment ({@link AttendanceAccessService}), and {@link PortalAccessService} (including guardian portal
 *       flags and the FERPA Age-18 Transfer of Rights gate).</li>
 *   <li>Student services overviews NEVER leak USDA meal eligibility determinations, raw residential addresses,
 *       McKinney-Vento / Foster Care arrangements, or Michigan ACP / sheltered stop locations.</li>
 *   <li>Message threads are strictly scoped to active participants (sender or FERPA-permitted recipient); all
 *       writes execute inside transactions via {@link ActorContextConnection}.</li>
 * </ul>
 */
@Service
public class MobileApiV1Service {

    private static final int MAX_RECENT_ASSIGNMENTS = 20;
    private static final int MAX_STUDENT_ASSIGNMENTS = 100;
    private static final int MAX_BEHAVIOR_RECOGNITIONS = 20;
    private static final int MAX_BEHAVIOR_INCIDENTS = 50;
    private static final int MAX_REPLY_LENGTH = 4000;
    private static final int MAX_REFERRAL_SUMMARY_LENGTH = 1000;
    private static final int MAX_PREVIEW_LENGTH = 160;
    private static final int MAX_IN_CHUNK = ApiV1QueryService.MAX_IN_CHUNK;
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final String ORIGIN_MOBILE_REPLY = "mobile_reply";
    private static final List<String> MOBILE_BEHAVIOR_LOCATIONS = List.of(
            "classroom", "hallway", "cafeteria", "bus", "gym", "recess", "restroom", "online", "other");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final StudentScopeService studentScope;
    private final PortalAccessService portalAccess;
    private final StudentPhotoService studentPhotoService;
    private final AttendanceAccessService attendanceAccess;
    private final TakeClassAttendanceService takeClassAttendance;
    private final AttendanceCodeRepository attendanceCodeRepository;
    private final DigitalFormAssignmentService digitalFormAssignmentService;
    private final DigitalFormSubmissionService digitalFormSubmissionService;
    private final SpedCustomFormService spedCustomFormService;
    private final DisciplineBehaviorConfigService behaviorConfigService;
    private final WhatIfCalculator gradeCalculator;

    @Autowired
    public MobileApiV1Service(
            StudentScopeService studentScope,
            PortalAccessService portalAccess,
            ObjectProvider<StudentPhotoService> studentPhotoProvider,
            ObjectProvider<AttendanceAccessService> attendanceAccessProvider,
            ObjectProvider<TakeClassAttendanceService> takeClassAttendanceProvider,
            ObjectProvider<AttendanceCodeRepository> attendanceCodeProvider,
            ObjectProvider<DigitalFormAssignmentService> digitalFormAssignmentProvider,
            ObjectProvider<DigitalFormSubmissionService> digitalFormSubmissionProvider,
            ObjectProvider<SpedCustomFormService> spedCustomFormProvider,
            ObjectProvider<DisciplineBehaviorConfigService> behaviorConfigProvider) {
        this(
                studentScope,
                portalAccess,
                studentPhotoProvider.getIfAvailable(StudentPhotoService::new),
                attendanceAccessProvider.getIfAvailable(() -> new AttendanceAccessService(studentScope)),
                takeClassAttendanceProvider.getIfAvailable(() -> new TakeClassAttendanceService(
                        new AttendanceCodeRepository(),
                        new DailyAttendanceRollupService(AttendanceSettings.defaults()))),
                attendanceCodeProvider.getIfAvailable(AttendanceCodeRepository::new),
                digitalFormAssignmentProvider.getIfAvailable(),
                digitalFormSubmissionProvider.getIfAvailable(),
                spedCustomFormProvider.getIfAvailable(),
                behaviorConfigProvider.getIfAvailable(DisciplineBehaviorConfigService::new));
    }

    public MobileApiV1Service(
            StudentScopeService studentScope,
            PortalAccessService portalAccess,
            StudentPhotoService studentPhotoService,
            AttendanceAccessService attendanceAccess,
            TakeClassAttendanceService takeClassAttendance) {
        this(
                studentScope,
                portalAccess,
                studentPhotoService,
                attendanceAccess,
                takeClassAttendance,
                new AttendanceCodeRepository(),
                null,
                null,
                null,
                new DisciplineBehaviorConfigService());
    }

    private MobileApiV1Service(
            StudentScopeService studentScope,
            PortalAccessService portalAccess,
            StudentPhotoService studentPhotoService,
            AttendanceAccessService attendanceAccess,
            TakeClassAttendanceService takeClassAttendance,
            AttendanceCodeRepository attendanceCodeRepository,
            DigitalFormAssignmentService digitalFormAssignmentService,
            DigitalFormSubmissionService digitalFormSubmissionService,
            SpedCustomFormService spedCustomFormService,
            DisciplineBehaviorConfigService behaviorConfigService) {
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.studentPhotoService = Objects.requireNonNull(studentPhotoService, "studentPhotoService");
        this.attendanceAccess = Objects.requireNonNull(attendanceAccess, "attendanceAccess");
        this.takeClassAttendance = Objects.requireNonNull(takeClassAttendance, "takeClassAttendance");
        this.attendanceCodeRepository = attendanceCodeRepository != null
                ? attendanceCodeRepository
                : new AttendanceCodeRepository();
        if (digitalFormAssignmentService != null && digitalFormSubmissionService != null) {
            this.digitalFormAssignmentService = digitalFormAssignmentService;
            this.digitalFormSubmissionService = digitalFormSubmissionService;
        } else {
            DigitalFormAccessService dfAccess = new DigitalFormAccessService(this.studentScope);
            DigitalFormTemplateService dfTemplate = new DigitalFormTemplateService(dfAccess);
            DigitalFormAssignmentService dfAssign = digitalFormAssignmentService != null
                    ? digitalFormAssignmentService
                    : new DigitalFormAssignmentService(dfAccess, dfTemplate, this.portalAccess);
            DigitalFormSubmissionService dfSubmit = digitalFormSubmissionService != null
                    ? digitalFormSubmissionService
                    : new DigitalFormSubmissionService(
                            dfAccess, dfTemplate, dfAssign, this.portalAccess, null, null, null, null);
            this.digitalFormAssignmentService = dfAssign;
            this.digitalFormSubmissionService = dfSubmit;
        }
        this.spedCustomFormService = spedCustomFormService != null
                ? spedCustomFormService
                : defaultSpedCustomFormService(this.portalAccess);
        this.behaviorConfigService = behaviorConfigService != null
                ? behaviorConfigService
                : new DisciplineBehaviorConfigService();
        this.gradeCalculator = new WhatIfCalculator();
    }

    private static SpedCustomFormService defaultSpedCustomFormService(PortalAccessService portalAccess) {
        SpedAccessService spedAccess = new SpedAccessService();
        SpedDistrictSettingsService settings = new SpedDistrictSettingsService(spedAccess);
        SpedComplianceDocumentService compliance =
                new SpedComplianceDocumentService(spedAccess, settings, portalAccess, null);
        return new SpedCustomFormService(spedAccess, portalAccess, compliance, settings);
    }

    // ---- 1. Profile / Me --------------------------------------------------------------------------------

    /**
     * Loads the signed-in user's mobile profile, active roles, FERPA-filtered linked students, and optional
     * LMS federation base URL (gracefully {@code null} when {@code dbo.lms_federation_settings} is absent).
     */
    public Optional<MeDto> loadMe(DataSource ds, TenantDescriptor tenant, long userId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(tenant, "tenant");
        JdbcClient jdbc = JdbcClient.create(ds);

        record UserRow(long id, String email, String displayName) {}
        Optional<UserRow> userOpt = jdbc.sql("""
                SELECT id, email, display_name
                FROM dbo.users
                WHERE id = ? AND status = N'active'
                """)
                .param(userId)
                .query((rs, n) -> new UserRow(
                        rs.getLong("id"),
                        rs.getString("email"),
                        rs.getString("display_name")))
                .optional();
        if (userOpt.isEmpty()) {
            return Optional.empty();
        }
        UserRow user = userOpt.get();

        LinkedHashSet<String> roles = new LinkedHashSet<>(jdbc.sql("""
                SELECT DISTINCT r.role_key
                FROM dbo.user_role_assignments ura
                JOIN dbo.roles r ON r.id = ura.role_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                ORDER BY r.role_key
                """)
                .param(userId)
                .query(String.class)
                .list());

        PortalHomeView portalHome = portalAccess.resolvePortalHome(ds, userId);
        if (portalHome.primaryRole() == ViewerRole.GUARDIAN || hasGuardianRecord(jdbc, userId)) {
            roles.add("guardian");
        }
        if (portalHome.ownStudentId() != null || portalHome.primaryRole() == ViewerRole.STUDENT) {
            roles.add("student");
        }

        List<LinkedStudentDto> linkedStudents = portalHome.linkedStudents().stream()
                .map(MobileApiV1Service::toLinkedStudentDto)
                .toList();

        String districtName = tenant.displayName();
        if (districtName == null || districtName.isBlank()) {
            districtName = jdbc.sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id")
                    .query(String.class)
                    .optional()
                    .orElse(tenant.slug());
        }

        String lmsBaseUrl = loadOptionalLmsBaseUrl(jdbc);

        return Optional.of(new MeDto(
                user.id(),
                user.email(),
                user.displayName(),
                List.copyOf(roles),
                tenant.slug(),
                districtName,
                linkedStudents,
                lmsBaseUrl));
    }

    // ---- 2. Student Schedule ----------------------------------------------------------------------------

    /** Loads active scheduled sections for {@code studentId} if within {@code actorUserId}'s FERPA reach. */
    public Optional<List<ScheduleSectionDto>> loadStudentSchedule(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!canAccessStudentAcademic(ds, actorUserId, studentId)) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);

        record RawSection(
                long sectionId,
                String courseCode,
                String courseTitle,
                String sectionNumber,
                String periodLabel,
                String room,
                String termName) {}

        List<RawSection> rows = jdbc.sql("""
                SELECT sec.id AS section_id,
                       c.course_code,
                       c.title AS course_title,
                       sec.section_number,
                       COALESCE(NULLIF(LTRIM(RTRIM(bp.name)), N'') COLLATE DATABASE_DEFAULT, bp.code COLLATE DATABASE_DEFAULT) AS period_label,
                       sec.room,
                       t.name AS term_name
                FROM dbo.student_schedules ss
                JOIN dbo.sections sec ON sec.id = ss.section_id
                JOIN dbo.courses c ON c.id = sec.course_id
                LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                LEFT JOIN dbo.terms t ON t.id = sec.term_id
                WHERE ss.student_id = ?
                  AND ss.status = N'active'
                  AND sec.active = 1
                ORDER BY ISNULL(bp.sort_order, 9999),
                         ISNULL(bp.period_number, 9999),
                         c.course_code,
                         sec.section_number,
                         sec.id
                """)
                .param(studentId)
                .query((rs, n) -> new RawSection(
                        rs.getLong("section_id"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getString("period_label"),
                        rs.getString("room"),
                        rs.getString("term_name")))
                .list();

        if (rows.isEmpty()) {
            return Optional.of(List.of());
        }

        Map<Long, String> teacherBySection = loadSectionTeacherNamesBatch(
                jdbc, rows.stream().map(RawSection::sectionId).toList());

        List<ScheduleSectionDto> result = new ArrayList<>(rows.size());
        for (RawSection r : rows) {
            result.add(new ScheduleSectionDto(
                    r.sectionId(),
                    r.courseCode(),
                    r.courseTitle(),
                    r.sectionNumber(),
                    r.periodLabel(),
                    r.room(),
                    teacherBySection.getOrDefault(r.sectionId(), "Unassigned"),
                    r.termName()));
        }
        return Optional.of(List.copyOf(result));
    }

    // ---- 3. Student Grades ------------------------------------------------------------------------------

    /** Loads per-section published current grades and recent assignments for {@code studentId}. */
    public Optional<List<SectionGradeSummaryDto>> loadStudentGrades(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!studentScope.canView(ds, actorUserId, studentId)
                && !attendanceAccess.canViewStudentAttendance(ds, actorUserId, studentId)) {
            AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
            if (!decision.allowed()) {
                return Optional.empty();
            }
            if (!decision.canViewGrades()) {
                throw new MobileApiForbiddenException(
                        "grades_restricted", "Grade access is not permitted for this student link.");
            }
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record SectionRow(
                long sectionId,
                long schoolId,
                long schoolYearId,
                Long termId,
                String courseCode,
                String courseTitle) {}

        List<SectionRow> sections = jdbc.sql("""
                SELECT sec.id AS section_id,
                       sec.school_id,
                       sec.school_year_id,
                       sec.term_id,
                       c.course_code,
                       c.title AS course_title
                FROM dbo.student_schedules ss
                JOIN dbo.sections sec ON sec.id = ss.section_id
                JOIN dbo.courses c ON c.id = sec.course_id
                WHERE ss.student_id = ?
                  AND ss.status = N'active'
                  AND sec.active = 1
                ORDER BY c.course_code, sec.section_number, sec.id
                """)
                .param(studentId)
                .query((rs, n) -> {
                    long term = rs.getLong("term_id");
                    Long termId = rs.wasNull() ? null : term;
                    return new SectionRow(
                            rs.getLong("section_id"),
                            rs.getLong("school_id"),
                            rs.getLong("school_year_id"),
                            termId,
                            rs.getString("course_code"),
                            rs.getString("course_title"));
                })
                .list();

        if (sections.isEmpty()) {
            return Optional.of(List.of());
        }

        LocalDate today = portalAccess.todayInDistrictZone();
        List<SectionGradeSummaryDto> summaries = new ArrayList<>(sections.size());

        for (SectionRow sec : sections) {
            GradingScale scale = loadScaleForSchool(jdbc, sec.schoolId());

            record PeriodRow(long id, String name) {}
            Optional<PeriodRow> periodOpt = jdbc.sql("""
                    SELECT TOP (1) id, name
                    FROM dbo.grading_periods
                    WHERE school_year_id = ?
                      AND (school_id IS NULL OR school_id = ?)
                      AND (? IS NULL OR term_id IS NULL OR term_id = ?)
                    ORDER BY CASE WHEN starts_on <= ? AND ends_on >= ? THEN 0 ELSE 1 END,
                             starts_on DESC, id DESC
                    """)
                    .params(
                            sec.schoolYearId(),
                            sec.schoolId(),
                            sec.termId() == null ? new SqlParameterValue(Types.BIGINT, null) : sec.termId(),
                            sec.termId() == null ? new SqlParameterValue(Types.BIGINT, null) : sec.termId(),
                            Date.valueOf(today),
                            Date.valueOf(today))
                    .query((rs, n) -> new PeriodRow(rs.getLong("id"), rs.getString("name")))
                    .optional();

            List<CategorySpec> categories = jdbc.sql("""
                    SELECT id, name, weight_percent, drop_lowest
                    FROM dbo.assignment_categories
                    WHERE section_id = ? AND active = 1
                    ORDER BY sort_order, id
                    """)
                    .param(sec.sectionId())
                    .query((rs, n) -> new CategorySpec(
                            rs.getLong("id"),
                            rs.getString("name"),
                            rs.getBigDecimal("weight_percent"),
                            rs.getInt("drop_lowest")))
                    .list();

            List<AssignmentEntry> publishedAssignments = periodOpt.isEmpty() ? List.of() : jdbc.sql("""
                    SELECT a.id AS assignment_id, a.category_id, ac.name AS category_name, a.title,
                           a.due_date, a.points_possible, a.counts_in_grade, a.extra_credit,
                           gs.raw_score, gs.status_code
                    FROM dbo.assignments a
                    LEFT JOIN dbo.assignment_categories ac ON ac.id = a.category_id
                    LEFT JOIN dbo.gradebook_scores gs ON gs.assignment_id = a.id AND gs.student_id = ?
                    WHERE a.section_id = ?
                      AND a.grading_period_id = ?
                      AND a.published = 1
                      AND a.active = 1
                    ORDER BY a.sort_order, a.due_date, a.id
                    """)
                    .params(studentId, sec.sectionId(), periodOpt.get().id())
                    .query((rs, n) -> {
                        long catVal = rs.getLong("category_id");
                        Long catId = rs.wasNull() ? null : catVal;
                        Date due = rs.getDate("due_date");
                        return new AssignmentEntry(
                                rs.getLong("assignment_id"),
                                catId,
                                rs.getString("category_name"),
                                rs.getString("title"),
                                due == null ? null : due.toLocalDate(),
                                rs.getBigDecimal("points_possible"),
                                rs.getBoolean("counts_in_grade"),
                                rs.getBoolean("extra_credit"),
                                rs.getBigDecimal("raw_score"),
                                rs.getString("status_code"));
                    })
                    .list();

            record TermMarkRow(BigDecimal percentage, String letterGrade) {}
            Optional<TermMarkRow> postedMark = periodOpt.isEmpty() ? Optional.empty() : jdbc.sql("""
                    SELECT percentage, letter_grade
                    FROM dbo.term_marks
                    WHERE student_id = ?
                      AND section_id = ?
                      AND grading_period_id = ?
                      AND status IN (N'posted', N'approved')
                    """)
                    .params(studentId, sec.sectionId(), periodOpt.get().id())
                    .query((rs, n) -> new TermMarkRow(
                            rs.getBigDecimal("percentage"),
                            rs.getString("letter_grade")))
                    .optional();

            ProjectionResult projection = gradeCalculator.project(categories, publishedAssignments, Map.of(), scale);

            BigDecimal currentPercent = postedMark.map(TermMarkRow::percentage)
                    .map(p -> p.setScale(2, RoundingMode.HALF_UP))
                    .orElse(projection.current().percentage());
            String letterGrade = postedMark.map(TermMarkRow::letterGrade)
                    .filter(s -> !s.isBlank())
                    .orElse(projection.current().letterGrade());

            List<AssignmentGradeDto> recentAssignments = projection.assignments().stream()
                    .map(AssignmentProjection::assignment)
                    .sorted(Comparator
                            .comparing(AssignmentEntry::dueDate, Comparator.nullsLast(Comparator.reverseOrder()))
                            .thenComparing(AssignmentEntry::assignmentId, Comparator.reverseOrder()))
                    .limit(MAX_RECENT_ASSIGNMENTS)
                    .map(a -> new AssignmentGradeDto(
                            a.assignmentId(),
                            a.title(),
                            a.categoryName(),
                            a.dueDate(),
                            a.actualScore(),
                            a.pointsPossible(),
                            a.statusCode()))
                    .toList();

            summaries.add(new SectionGradeSummaryDto(
                    sec.sectionId(),
                    sec.courseCode(),
                    sec.courseTitle(),
                    periodOpt.map(PeriodRow::name).orElse(null),
                    currentPercent,
                    letterGrade,
                    projection.current().missingCount(),
                    recentAssignments));
        }

        return Optional.of(List.copyOf(summaries));
    }

    // ---- 4. Student Attendance --------------------------------------------------------------------------

    /** Loads attendance summary counts and recent period/daily events for {@code studentId}. */
    public Optional<StudentAttendanceDto> loadStudentAttendance(
            DataSource ds, long actorUserId, long studentId, int limit) {
        Objects.requireNonNull(ds, "ds");
        int cappedLimit = ApiV1QueryService.clampLimit(limit);

        if (!studentScope.canView(ds, actorUserId, studentId)
                && !attendanceAccess.canViewStudentAttendance(ds, actorUserId, studentId)) {
            AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
            if (!decision.allowed()) {
                return Optional.empty();
            }
            if (!decision.canViewAttendance()) {
                throw new MobileApiForbiddenException(
                        "attendance_restricted", "Attendance access is not permitted for this student link.");
            }
        }

        JdbcClient jdbc = JdbcClient.create(ds);

        record DailyRow(
                LocalDate date,
                String status,
                int minutesPresent,
                int minutesScheduled) {}

        List<DailyRow> dailyRows = jdbc.sql("""
                SELECT attendance_date, daily_status, minutes_present, minutes_scheduled
                FROM dbo.daily_attendances
                WHERE student_id = ?
                  AND daily_status <> N'not_in_session'
                ORDER BY attendance_date DESC
                """)
                .param(studentId)
                .query((rs, n) -> new DailyRow(
                        rs.getDate("attendance_date").toLocalDate(),
                        rs.getString("daily_status"),
                        rs.getInt("minutes_present"),
                        rs.getInt("minutes_scheduled")))
                .list();

        List<AttendanceEventDto> periodEvents = jdbc.sql("""
                SELECT TOP (?)
                       ar.attendance_date,
                       ar.section_id,
                       c.course_code,
                       c.title AS course_title,
                       COALESCE(NULLIF(LTRIM(RTRIM(bp.name)), N'') COLLATE DATABASE_DEFAULT, bp.code COLLATE DATABASE_DEFAULT) AS period_label,
                       ac.code,
                       ac.label AS code_label,
                       ac.category,
                       ar.minutes_present,
                       ar.minutes_possible,
                       ar.comment
                FROM dbo.attendance_records ar
                JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                JOIN dbo.sections sec ON sec.id = ar.section_id
                JOIN dbo.courses c ON c.id = sec.course_id
                LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                WHERE ar.student_id = ?
                ORDER BY ar.attendance_date DESC, ISNULL(bp.sort_order, 9999) DESC, ar.id DESC
                """)
                .params(cappedLimit, studentId)
                .query((rs, n) -> {
                    int minP = rs.getInt("minutes_present");
                    Integer minutesPresent = rs.wasNull() ? null : minP;
                    int minPoss = rs.getInt("minutes_possible");
                    Integer minutesPossible = rs.wasNull() ? null : minPoss;
                    return new AttendanceEventDto(
                            rs.getDate("attendance_date").toLocalDate(),
                            rs.getLong("section_id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("period_label"),
                            rs.getString("code"),
                            rs.getString("code_label"),
                            rs.getString("category"),
                            minutesPresent,
                            minutesPossible,
                            rs.getString("comment"));
                })
                .list();

        int presentCount = 0;
        int absentCount = 0;
        int tardyCount = 0;
        int excusedCount = 0;
        BigDecimal attendedEquivalent = BigDecimal.ZERO;
        int totalCounted = 0;

        if (!dailyRows.isEmpty()) {
            for (DailyRow day : dailyRows) {
                totalCounted++;
                switch (day.status()) {
                    case "present" -> {
                        presentCount++;
                        attendedEquivalent = attendedEquivalent.add(BigDecimal.ONE);
                    }
                    case "half_day_present" -> {
                        presentCount++;
                        attendedEquivalent = attendedEquivalent.add(new BigDecimal("0.50"));
                    }
                    case "tardy" -> {
                        tardyCount++;
                        attendedEquivalent = attendedEquivalent.add(BigDecimal.ONE);
                    }
                    case "absent_excused" -> excusedCount++;
                    case "absent_unexcused" -> absentCount++;
                    default -> {
                    }
                }
            }
        } else {
            record CategoryCount(String category, boolean countsAsPresent, int cnt) {}
            List<CategoryCount> counts = jdbc.sql("""
                    SELECT ac.category, ac.counts_as_present, COUNT(*) AS cnt
                    FROM dbo.attendance_records ar
                    JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                    WHERE ar.student_id = ?
                    GROUP BY ac.category, ac.counts_as_present
                    """)
                    .param(studentId)
                    .query((rs, n) -> new CategoryCount(
                            rs.getString("category"),
                            rs.getBoolean("counts_as_present"),
                            rs.getInt("cnt")))
                    .list();
            for (CategoryCount cc : counts) {
                totalCounted += cc.cnt();
                switch (cc.category()) {
                    case "present", "school_related" -> {
                        presentCount += cc.cnt();
                        attendedEquivalent = attendedEquivalent.add(BigDecimal.valueOf(cc.cnt()));
                    }
                    case "tardy", "tardy_excused" -> {
                        tardyCount += cc.cnt();
                        attendedEquivalent = attendedEquivalent.add(BigDecimal.valueOf(cc.cnt()));
                    }
                    case "absent_excused" -> excusedCount += cc.cnt();
                    case "absent_unexcused" -> absentCount += cc.cnt();
                    case "suspended" -> {
                        if (cc.countsAsPresent()) {
                            presentCount += cc.cnt();
                            attendedEquivalent = attendedEquivalent.add(BigDecimal.valueOf(cc.cnt()));
                        } else {
                            absentCount += cc.cnt();
                        }
                    }
                    default -> {
                    }
                }
            }
        }

        BigDecimal ratePercent = totalCounted > 0
                ? attendedEquivalent.multiply(HUNDRED).divide(BigDecimal.valueOf(totalCounted), 2, RoundingMode.HALF_UP)
                : new BigDecimal("100.00");

        List<AttendanceEventDto> events = periodEvents;
        if (events.isEmpty() && !dailyRows.isEmpty()) {
            events = dailyRows.stream()
                    .limit(cappedLimit)
                    .map(d -> new AttendanceEventDto(
                            d.date(),
                            null,
                            null,
                            null,
                            null,
                            dailyStatusCode(d.status()),
                            dailyStatusLabel(d.status()),
                            d.status(),
                            d.minutesPresent(),
                            d.minutesScheduled(),
                            null))
                    .toList();
        }

        return Optional.of(new StudentAttendanceDto(
                presentCount,
                absentCount,
                tardyCount,
                excusedCount,
                ratePercent,
                events));
    }

    // ---- 5. Student Photo -------------------------------------------------------------------------------

    /** Loads the current portrait binary for {@code studentId} if within {@code actorUserId}'s FERPA reach. */
    public Optional<StudentPhotoBinary> loadStudentPhoto(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!canAccessStudentAcademic(ds, actorUserId, studentId)) {
            return Optional.empty();
        }
        return studentPhotoService.loadCurrentPhoto(ds, studentId);
    }

    // ---- 6. Student Services Overview (Transportation, Cafeteria, Fees) ---------------------------------

    /**
     * Loads a non-sensitive operational overview of transportation, cafeteria balance, and open fee charges for
     * {@code studentId}.
     *
     * <p>Never exposes USDA meal eligibility determinations, confidential McKinney-Vento/Foster Care status, or
     * Michigan ACP / sheltered stop addresses.
     */
    public Optional<StudentServicesOverviewDto> loadStudentServicesOverview(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!studentScope.canView(ds, actorUserId, studentId)
                && !portalAccess.authorizeStudentAccess(ds, actorUserId, studentId).allowed()) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);

        TransportationSummaryDto transportation = loadTransportationSummary(jdbc, studentId);
        CafeteriaSummaryDto cafeteria = loadCafeteriaSummary(jdbc, studentId);
        FeeSummaryDto fees = loadFeeSummary(jdbc, studentId);

        return Optional.of(new StudentServicesOverviewDto(studentId, transportation, cafeteria, fees));
    }

    // ---- 7. Section Attendance Submission ---------------------------------------------------------------

    /**
     * Submits section attendance for {@code sectionId} on {@code date} inside an audited transaction
     * ({@link ActorContextConnection}), strictly enforcing teacher assignment or clerk permission.
     */
    public AttendanceSubmissionResultDto submitSectionAttendance(
            DataSource ds,
            long actorUserId,
            long sectionId,
            LocalDate date,
            List<AttendanceMarkInput> marks) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = date != null ? date : attendanceAccess.today();
        if (sectionId <= 0) {
            throw new IllegalArgumentException("sectionId must be positive.");
        }
        if (!attendanceAccess.canTakeAttendanceForSection(ds, actorUserId, sectionId, effectiveDate)) {
            throw new MobileApiForbiddenException(
                    "attendance_write_forbidden",
                    "Only an assigned teacher or authorized attendance clerk may submit attendance for this section.");
        }

        Map<Long, MarkInput> markMap = new LinkedHashMap<>();
        if (marks != null) {
            for (AttendanceMarkInput item : marks) {
                if (item == null || item.studentId() <= 0) {
                    throw new IllegalArgumentException("Each attendance mark must include a positive studentId.");
                }
                if (markMap.containsKey(item.studentId())) {
                    throw new IllegalArgumentException("Duplicate attendance mark for studentId " + item.studentId() + ".");
                }
                markMap.put(
                        item.studentId(),
                        new MarkInput(item.code(), item.minutesPresent(), item.comment(), item.comment() != null));
            }
        }

        SubmitResult result = takeClassAttendance.submitSectionAttendance(
                ds, actorUserId, sectionId, effectiveDate, markMap);
        if (!result.ok()) {
            throw new IllegalArgumentException(result.error() != null ? result.error() : "Attendance submission failed.");
        }

        return new AttendanceSubmissionResultDto(
                sectionId,
                effectiveDate,
                result.savedCount(),
                result.skippedLockedCount(),
                result.totalRosterCount(),
                result.submissionId());
    }

    // ---- 8. Messages (Strictly Participant-Scoped) ------------------------------------------------------

    /** Lists message threads where {@code actorUserId} is an active participant (newest first, keyset-paged). */
    public Page<MessageThreadSummaryDto> listMessageThreads(
            DataSource ds, long actorUserId, int limit, Long afterId) {
        Objects.requireNonNull(ds, "ds");
        int lim = ApiV1QueryService.clampLimit(limit);
        if (afterId != null && afterId < 0) {
            throw new IllegalArgumentException("afterId must not be negative");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isUserActive(jdbc, actorUserId)) {
            return new Page<>(List.of(), lim, null);
        }

        ParticipantScope participant = resolveParticipantScope(ds, jdbc, actorUserId);
        List<Object> params = new ArrayList<>();
        params.add(lim + 1);

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?)
                       b.id AS thread_id,
                       b.title AS subject,
                       b.school_id,
                       sc.name AS school_name,
                       u.display_name AS sender_name,
                       b.priority,
                       b.body_text,
                       COALESCE(b.sent_at, b.created_at) AS root_sent_at,
                       ISNULL(rep.reply_count, 0) AS reply_count,
                       rep.latest_reply_body,
                       rep.latest_reply_at
                FROM dbo.outreach_broadcasts b
                LEFT JOIN dbo.schools sc ON sc.id = b.school_id
                LEFT JOIN dbo.users u ON u.id = b.created_by_user_id
                OUTER APPLY (
                    SELECT COUNT(*) AS reply_count,
                           MAX(COALESCE(r.sent_at, r.created_at)) AS latest_reply_at,
                           (SELECT TOP (1) r2.body_text
                            FROM dbo.outreach_broadcasts r2
                            WHERE JSON_VALUE(r2.audience_filter_json, N'$.origin') = N'mobile_reply'
                              AND TRY_CAST(JSON_VALUE(r2.audience_filter_json, N'$.parentThreadId') AS BIGINT) = b.id
                            ORDER BY r2.created_at DESC, r2.id DESC) AS latest_reply_body
                    FROM dbo.outreach_broadcasts r
                    WHERE JSON_VALUE(r.audience_filter_json, N'$.origin') = N'mobile_reply'
                      AND TRY_CAST(JSON_VALUE(r.audience_filter_json, N'$.parentThreadId') AS BIGINT) = b.id
                ) rep
                WHERE b.status IN (N'sending', N'completed')
                  AND ISNULL(JSON_VALUE(b.audience_filter_json, N'$.origin'), N'broadcast') <> N'mobile_reply'
                """);

        if (afterId != null) {
            sql.append(" AND b.id < ?");
            params.add(afterId);
        }
        appendParticipantPredicate(sql, params, participant);
        sql.append(" ORDER BY b.id DESC");

        List<MessageThreadSummaryDto> fetched = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long schVal = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : schVal;
                    String schoolName = rs.getString("school_name");
                    String senderName = rs.getString("sender_name");
                    int replyCount = rs.getInt("reply_count");
                    String latestBody = rs.getString("latest_reply_body");
                    if (latestBody == null || latestBody.isBlank()) {
                        latestBody = rs.getString("body_text");
                    }
                    Instant rootSentAt = readUtcInstant(rs, "root_sent_at");
                    Instant latestReplyAt = readUtcInstant(rs, "latest_reply_at");
                    Instant lastAt = latestReplyAt != null ? latestReplyAt : rootSentAt;
                    return new MessageThreadSummaryDto(
                            rs.getLong("thread_id"),
                            rs.getString("subject"),
                            schoolId,
                            schoolName == null ? "District-wide" : schoolName,
                            senderName == null ? "School Office" : senderName,
                            rs.getString("priority"),
                            abbreviate(latestBody, MAX_PREVIEW_LENGTH),
                            1 + replyCount,
                            lastAt);
                })
                .list();

        return toDescendingPage(fetched, lim, MessageThreadSummaryDto::threadId);
    }

    /** Loads one message thread and all chronological replies if and only if {@code actorUserId} is a participant. */
    public Optional<MessageThreadDetailDto> loadMessageThread(DataSource ds, long actorUserId, long threadId) {
        Objects.requireNonNull(ds, "ds");
        if (threadId <= 0) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isUserActive(jdbc, actorUserId)) {
            return Optional.empty();
        }

        Optional<ThreadRootRow> rootOpt = findParticipantThreadRoot(ds, jdbc, actorUserId, threadId);
        if (rootOpt.isEmpty()) {
            return Optional.empty();
        }
        ThreadRootRow root = rootOpt.get();

        List<MessageEntryDto> messages = new ArrayList<>();
        messages.add(new MessageEntryDto(
                root.id(),
                root.id(),
                root.senderUserId(),
                root.senderName(),
                root.bodyText(),
                root.sentAt()));

        List<MessageEntryDto> replies = jdbc.sql("""
                SELECT r.id,
                       r.created_by_user_id,
                       u.display_name AS sender_name,
                       r.body_text,
                       COALESCE(r.sent_at, r.created_at) AS sent_at
                FROM dbo.outreach_broadcasts r
                LEFT JOIN dbo.users u ON u.id = r.created_by_user_id
                WHERE JSON_VALUE(r.audience_filter_json, N'$.origin') = N'mobile_reply'
                  AND TRY_CAST(JSON_VALUE(r.audience_filter_json, N'$.parentThreadId') AS BIGINT) = ?
                ORDER BY r.created_at ASC, r.id ASC
                """)
                .param(threadId)
                .query((rs, n) -> {
                    long senderVal = rs.getLong("created_by_user_id");
                    Long senderId = rs.wasNull() ? null : senderVal;
                    String senderName = rs.getString("sender_name");
                    return new MessageEntryDto(
                            rs.getLong("id"),
                            threadId,
                            senderId,
                            senderName == null ? "User" : senderName,
                            rs.getString("body_text"),
                            readUtcInstant(rs, "sent_at"));
                })
                .list();
        messages.addAll(replies);

        return Optional.of(new MessageThreadDetailDto(
                root.id(),
                root.subject(),
                root.schoolId(),
                root.schoolName(),
                root.priority(),
                root.sentAt(),
                messages));
    }

    /**
     * Posts a reply to {@code threadId} inside an audited {@link ActorContextConnection} transaction, strictly
     * requiring {@code actorUserId} to be a participant in {@code threadId}.
     */
    public Optional<MessageEntryDto> postMessageReply(
            DataSource ds, long actorUserId, long threadId, String body) {
        Objects.requireNonNull(ds, "ds");
        String trimmedBody = body == null ? "" : body.trim();
        if (trimmedBody.isEmpty()) {
            throw new IllegalArgumentException("Message reply body is required.");
        }
        if (trimmedBody.length() > MAX_REPLY_LENGTH) {
            throw new IllegalArgumentException(
                    "Message reply body must be at most " + MAX_REPLY_LENGTH + " characters.");
        }
        if (threadId <= 0) {
            return Optional.empty();
        }

        JdbcClient checkJdbc = JdbcClient.create(ds);
        Optional<String> senderNameOpt = checkJdbc.sql(
                        "SELECT display_name FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(actorUserId)
                .query(String.class)
                .optional();
        if (senderNameOpt.isEmpty()) {
            return Optional.empty();
        }

        Optional<ThreadRootRow> rootOpt = findParticipantThreadRoot(ds, checkJdbc, actorUserId, threadId);
        if (rootOpt.isEmpty()) {
            return Optional.empty();
        }
        ThreadRootRow root = rootOpt.get();
        String replyTitle = buildReplyTitle(root.subject());
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("origin", ORIGIN_MOBILE_REPLY);
        metadata.put("parentThreadId", threadId);
        String filterJson = JSON.writeValueAsString(metadata);

        return Optional.of(inAuditedTx(ds, actorUserId, jdbc -> {
            long replyId = jdbc.sql("""
                    INSERT INTO dbo.outreach_broadcasts
                        (school_id, title, body_text, channels_json, priority, audience_filter_json,
                         status, sent_at, created_by_user_id, updated_at)
                    VALUES (?, ?, ?, N'[]', N'routine', ?, N'completed', SYSUTCDATETIME(), ?, SYSUTCDATETIME());
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            root.schoolId() == null
                                    ? new SqlParameterValue(Types.BIGINT, null)
                                    : root.schoolId(),
                            replyTitle,
                            trimmedBody,
                            filterJson,
                            actorUserId)
                    .query(Long.class)
                    .single();

            Instant sentAt = jdbc.sql("SELECT COALESCE(sent_at, created_at) AS sent_at FROM dbo.outreach_broadcasts WHERE id = ?")
                    .param(replyId)
                    .query((rs, n) -> readUtcInstant(rs, "sent_at"))
                    .optional()
                    .orElseGet(Instant::now);

            return new MessageEntryDto(
                    replyId,
                    threadId,
                    actorUserId,
                    senderNameOpt.get(),
                    trimmedBody,
                    sentAt);
        }));
    }

    // ---- 9. Announcements -------------------------------------------------------------------------------

    /** Lists active district and school announcements visible to {@code actorUserId} (newest first, keyset-paged). */
    public Page<AnnouncementDto> listAnnouncements(
            DataSource ds, long actorUserId, int limit, Long afterId) {
        Objects.requireNonNull(ds, "ds");
        int lim = ApiV1QueryService.clampLimit(limit);
        if (afterId != null && afterId < 0) {
            throw new IllegalArgumentException("afterId must not be negative");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isUserActive(jdbc, actorUserId)) {
            return new Page<>(List.of(), lim, null);
        }

        VisibleSchools schools = resolveVisibleSchools(ds, jdbc, actorUserId);

        List<Object> params = new ArrayList<>();
        params.add(lim + 1);
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?)
                       b.id,
                       b.school_id,
                       sc.name AS school_name,
                       b.title,
                       b.body_text,
                       b.priority,
                       u.display_name AS published_by_name,
                       COALESCE(b.sent_at, b.created_at) AS published_at
                FROM dbo.outreach_broadcasts b
                LEFT JOIN dbo.schools sc ON sc.id = b.school_id
                LEFT JOIN dbo.users u ON u.id = b.created_by_user_id
                WHERE b.status IN (N'sending', N'completed')
                  AND b.priority IN (N'routine', N'emergency')
                  AND ISNULL(JSON_VALUE(b.audience_filter_json, N'$.origin'), N'broadcast') <> N'mobile_reply'
                  AND JSON_VALUE(b.audience_filter_json, N'$.sectionId') IS NULL
                """);

        if (afterId != null) {
            sql.append(" AND b.id < ?");
            params.add(afterId);
        }
        if (!schools.districtWide()) {
            if (schools.schoolIds().isEmpty()) {
                sql.append(" AND b.school_id IS NULL");
            } else {
                List<Long> schoolList = new ArrayList<>(schools.schoolIds());
                if (schoolList.size() > MAX_IN_CHUNK) {
                    schoolList = schoolList.subList(0, MAX_IN_CHUNK);
                }
                sql.append(" AND (b.school_id IS NULL OR b.school_id IN (")
                        .append(placeholders(schoolList.size()))
                        .append("))");
                params.addAll(schoolList);
            }
        }
        sql.append(" ORDER BY b.id DESC");

        List<AnnouncementDto> fetched = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long schVal = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : schVal;
                    String schoolName = rs.getString("school_name");
                    String author = rs.getString("published_by_name");
                    return new AnnouncementDto(
                            rs.getLong("id"),
                            schoolId,
                            schoolName == null ? "District-wide" : schoolName,
                            rs.getString("title"),
                            rs.getString("body_text"),
                            rs.getString("priority"),
                            author == null ? "District Office" : author,
                            readUtcInstant(rs, "published_at"));
                })
                .list();

        return toDescendingPage(fetched, lim, AnnouncementDto::id);
    }

    // ---- 10. Active District School Directory & LMS Mode Metadata ---------------------------------------

    /**
     * Lists active schools in the current district along with campus label, aggregate grade span, and LMS mode
     * metadata ({@code lmsEnabled} and {@code lmsProviderLabel}). Contains zero student PII.
     */
    public Optional<List<MobileSchoolDto>> listSchools(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!isUserActive(jdbc, actorUserId)) {
            return Optional.empty();
        }

        record SchoolRow(
                long id,
                String schoolCode,
                String name,
                String campusName,
                boolean lmsEnabled) {}

        List<SchoolRow> schoolRows = jdbc.sql("""
                SELECT s.id,
                       s.state_school_code,
                       s.name,
                       c.name AS campus_name,
                       s.lms_enabled
                FROM dbo.schools s
                LEFT JOIN dbo.campuses c ON c.id = s.campus_id
                WHERE s.active = 1
                ORDER BY s.name ASC, s.id ASC
                """)
                .query((rs, n) -> new SchoolRow(
                        rs.getLong("id"),
                        rs.getString("state_school_code"),
                        rs.getString("name"),
                        rs.getString("campus_name"),
                        rs.getBoolean("lms_enabled")))
                .list();

        if (schoolRows.isEmpty()) {
            return Optional.of(List.of());
        }

        Map<Long, String[]> gradeSpanBySchool = loadSchoolGradeSpans(jdbc);
        Map<Long, String> externalLmsBySchool = loadExternalLmsProvidersBySchool(jdbc);

        List<MobileSchoolDto> out = new ArrayList<>(schoolRows.size());
        for (SchoolRow row : schoolRows) {
            String[] span = gradeSpanBySchool.get(row.id());
            String gradeLow = span != null ? span[0] : null;
            String gradeHigh = span != null ? span[1] : null;
            String providerLabel = row.lmsEnabled()
                    ? "Integrated LMS"
                    : externalLmsBySchool.getOrDefault(row.id(), "External LMS");
            out.add(new MobileSchoolDto(
                    row.id(),
                    row.schoolCode(),
                    row.name(),
                    row.campusName(),
                    gradeLow,
                    gradeHigh,
                    row.lmsEnabled(),
                    providerLabel));
        }
        return Optional.of(List.copyOf(out));
    }

    // ---- 11. Student Assignments (Across Sections or Filtered by Section) -------------------------------

    /**
     * Loads up to 100 published assignments across {@code studentId}'s active sections (optionally filtered to
     * {@code sectionId}), enforcing the exact same FERPA grade reach check as {@link #loadStudentGrades}.
     */
    public Optional<List<StudentAssignmentItemDto>> loadStudentAssignments(
            DataSource ds, long actorUserId, long studentId, Long sectionId) {
        Objects.requireNonNull(ds, "ds");
        if (sectionId != null && sectionId <= 0) {
            throw new IllegalArgumentException("sectionId must be positive.");
        }
        if (!studentScope.canView(ds, actorUserId, studentId)
                && !attendanceAccess.canViewStudentAttendance(ds, actorUserId, studentId)) {
            AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
            if (!decision.allowed()) {
                return Optional.empty();
            }
            if (!decision.canViewGrades()) {
                throw new MobileApiForbiddenException(
                        "grades_restricted", "Grade access is not permitted for this student link.");
            }
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<Object> params = new ArrayList<>();
        params.add(MAX_STUDENT_ASSIGNMENTS);
        params.add(studentId);
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?)
                       a.id AS assignment_id,
                       sec.id AS section_id,
                       c.course_code,
                       c.title AS course_title,
                       a.title,
                       ac.name AS category_name,
                       a.due_date,
                       gs.raw_score,
                       a.points_possible,
                       gs.status_code
                FROM dbo.student_schedules ss
                JOIN dbo.sections sec ON sec.id = ss.section_id AND sec.active = 1
                JOIN dbo.courses c ON c.id = sec.course_id
                JOIN dbo.assignments a ON a.section_id = sec.id AND a.published = 1 AND a.active = 1
                LEFT JOIN dbo.assignment_categories ac ON ac.id = a.category_id
                LEFT JOIN dbo.gradebook_scores gs ON gs.assignment_id = a.id AND gs.student_id = ss.student_id
                WHERE ss.student_id = ?
                  AND ss.status = N'active'
                """);
        if (sectionId != null) {
            sql.append(" AND sec.id = ?");
            params.add(sectionId);
        }
        sql.append(" ORDER BY a.due_date DESC, a.id DESC");

        List<StudentAssignmentItemDto> items = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Date due = rs.getDate("due_date");
                    String statusCode = rs.getString("status_code");
                    boolean missing = "missing".equalsIgnoreCase(statusCode);
                    return new StudentAssignmentItemDto(
                            rs.getLong("assignment_id"),
                            rs.getLong("section_id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("title"),
                            rs.getString("category_name"),
                            due == null ? null : due.toLocalDate(),
                            rs.getBigDecimal("raw_score"),
                            rs.getBigDecimal("points_possible"),
                            statusCode,
                            missing);
                })
                .list();

        return Optional.of(List.copyOf(items));
    }

    // ---- 12. Student Behavior & PBIS Overview -----------------------------------------------------------

    /**
     * Loads PBIS points total, recent positive recognitions, and strictly self-scoped behavior incident summaries
     * for {@code studentId}. Never leaks other students' names, witness names, or internal admin investigation notes.
     */
    public Optional<StudentBehaviorOverviewDto> loadStudentBehavior(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!canAccessStudentAcademic(ds, actorUserId, studentId)) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);

        Long currentYearId = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElse(null);

        int pbisPointsTotal;
        if (currentYearId != null) {
            Integer sum = jdbc.sql("""
                    SELECT COALESCE(SUM(points_delta), 0)
                    FROM dbo.pbis_point_ledger
                    WHERE student_id = ? AND school_year_id = ?
                    """)
                    .params(studentId, currentYearId)
                    .query(Integer.class)
                    .single();
            pbisPointsTotal = sum == null ? 0 : sum;
        } else {
            Integer sum = jdbc.sql("""
                    SELECT COALESCE(SUM(points_delta), 0)
                    FROM dbo.pbis_point_ledger
                    WHERE student_id = ?
                    """)
                    .param(studentId)
                    .query(Integer.class)
                    .single();
            pbisPointsTotal = sum == null ? 0 : sum;
        }

        List<PbisRecognitionDto> recognitions = jdbc.sql("""
                SELECT TOP (?)
                       l.created_at,
                       ex.label AS expectation_label,
                       l.points_delta,
                       l.note
                FROM dbo.pbis_point_ledger l
                LEFT JOIN dbo.pbis_expectations ex ON ex.id = l.expectation_id
                WHERE l.student_id = ?
                  AND l.entry_type = N'earn'
                  AND NOT EXISTS (
                      SELECT 1 FROM dbo.pbis_point_ledger rev WHERE rev.reversed_ledger_id = l.id
                  )
                ORDER BY l.created_at DESC, l.id DESC
                """)
                .params(MAX_BEHAVIOR_RECOGNITIONS, studentId)
                .query((rs, n) -> {
                    Instant createdAt = readUtcInstant(rs, "created_at");
                    LocalDate date = createdAt == null
                            ? portalAccess.todayInDistrictZone()
                            : createdAt.atZone(ZoneOffset.UTC).toLocalDate();
                    String expectation = rs.getString("expectation_label");
                    return new PbisRecognitionDto(
                            date,
                            (expectation == null || expectation.isBlank()) ? "Recognition" : expectation,
                            rs.getInt("points_delta"),
                            rs.getString("note"));
                })
                .list();

        List<BehaviorIncidentSummaryDto> incidents = jdbc.sql("""
                SELECT TOP (?)
                       di.id AS incident_id,
                       di.occurred_on,
                       di.behavior_code,
                       di.severity,
                       di.status,
                       sc.name AS school_name
                FROM dbo.discipline_participants dp
                JOIN dbo.discipline_incidents di ON di.id = dp.incident_id
                JOIN dbo.schools sc ON sc.id = di.school_id
                WHERE dp.student_id = ?
                ORDER BY di.occurred_on DESC, di.id DESC
                """)
                .params(MAX_BEHAVIOR_INCIDENTS, studentId)
                .query((rs, n) -> {
                    Date occurred = rs.getDate("occurred_on");
                    String behaviorCode = rs.getString("behavior_code");
                    return new BehaviorIncidentSummaryDto(
                            rs.getLong("incident_id"),
                            occurred == null ? null : occurred.toLocalDate(),
                            DisciplineTaxonomy.label(DisciplineTaxonomy.BEHAVIORS, behaviorCode),
                            rs.getString("severity"),
                            rs.getString("status"),
                            rs.getString("school_name"));
                })
                .list();

        return Optional.of(new StudentBehaviorOverviewDto(
                studentId, pbisPointsTotal, recognitions, incidents));
    }

    // ---- 13. Student Digital Forms & Portal-Shared IEP/504 Forms ----------------------------------------

    /**
     * Lists unified pending and signed digital forms ({@code df-<id>}) and portal-shared IEP/504 custom forms
     * ({@code sped-<id>}) for {@code studentId}, enforcing FERPA reach, guardian custody, {@code no_contact}, and
     * Age-18 Transfer of Rights.
     */
    public Optional<List<MobileStudentFormDto>> listStudentForms(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision portalDecision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        boolean staffReach = !portalDecision.allowed() && studentScope.canView(ds, actorUserId, studentId);
        if (!portalDecision.allowed() && !staffReach) {
            return Optional.empty();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<MobileStudentFormDto> combined = new ArrayList<>();

        if (portalDecision.allowed()) {
            boolean guardianCanSign = portalDecision.viewerRole() == ViewerRole.GUARDIAN
                    && portalDecision.guardianId() != null
                    && guardianHasLegalSigningRights(jdbc, studentId, portalDecision.guardianId());

            List<PortalFormSummary> digitalForms =
                    digitalFormAssignmentService.listPortalFormsForStudent(ds, actorUserId, studentId, "en");
            for (PortalFormSummary f : digitalForms) {
                boolean canSign = f.viewerCanSign();
                if (portalDecision.viewerRole() == ViewerRole.GUARDIAN && !guardianCanSign) {
                    canSign = false;
                }
                String status = f.viewerAlreadySigned()
                        ? "signed"
                        : (f.overdue() ? "overdue" : ("closed".equalsIgnoreCase(f.status()) ? "closed" : "pending"));
                combined.add(new MobileStudentFormDto(
                        "df-" + f.assignmentId(),
                        "digital_form",
                        f.assignmentId(),
                        (f.localizedTitle() != null && !f.localizedTitle().isBlank()) ? f.localizedTitle() : f.title(),
                        f.category(),
                        status,
                        f.dueOn(),
                        f.signedAt(),
                        f.signedName(),
                        canSign));
            }

            boolean spedPortalEsignEnabled = isSpedPortalEsignatureEnabled(jdbc);
            boolean canSignSpedAsViewer = spedPortalEsignEnabled && (
                    portalDecision.adultStudent()
                            ? portalDecision.viewerRole() == ViewerRole.STUDENT
                            : guardianCanSign);
            try {
                List<SpedPlanFormView> spedForms =
                        spedCustomFormService.listPortalFormsForStudent(ds, actorUserId, studentId);
                for (SpedPlanFormView sf : spedForms) {
                    boolean canSign = canSignSpedAsViewer && sf.shareWithFamily() && !sf.isSigned();
                    combined.add(new MobileStudentFormDto(
                            "sped-" + sf.id(),
                            "sped_form",
                            sf.id(),
                            sf.title(),
                            sf.category(),
                            sf.isSigned() ? "signed" : "pending",
                            null,
                            sf.signedAt(),
                            sf.signedByName(),
                            canSign));
                }
            } catch (SpedAccessDeniedException ignoredNoContact) {
                // Guardian with no_contact receives zero SpEd portal forms.
            }
        } else {
            // Staff reader with StudentScopeService reach: read-only digital form summary (never canSign, zero SpEd tier-2 leakage).
            List<MobileStudentFormDto> staffDigitalForms = loadStaffReadOnlyDigitalForms(jdbc, studentId);
            combined.addAll(staffDigitalForms);
        }

        combined.sort(Comparator
                .comparing((MobileStudentFormDto d) -> "signed".equals(d.status()))
                .thenComparing(MobileStudentFormDto::dueDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(MobileStudentFormDto::formKey));
        return Optional.of(List.copyOf(combined));
    }

    /**
     * Electronically signs a digital form ({@code df-<id>}) or portal-shared IEP/504 form ({@code sped-<id>}) for
     * {@code studentId}, enforcing custody, {@code no_contact}, Age-18 Transfer of Rights, and SHA-256 audit rules.
     */
    public Optional<MobileStudentFormDto> signStudentForm(
            DataSource ds,
            long actorUserId,
            long studentId,
            String formKey,
            FormSignInput input,
            String signerIp,
            String signerUserAgent) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        String cleanKey = formKey == null ? "" : formKey.trim().toLowerCase(Locale.ROOT);
        if (cleanKey.startsWith("df-")) {
            long assignmentId = parseFormRecordId(cleanKey.substring(3), formKey);
            return signDigitalForm(ds, actorUserId, studentId, assignmentId, input, signerIp, signerUserAgent);
        }
        if (cleanKey.startsWith("sped-")) {
            long formId = parseFormRecordId(cleanKey.substring(5), formKey);
            return signSpedForm(ds, actorUserId, studentId, formId, input);
        }
        throw new MobileApiValidationException("invalid_form_key", "Form key must start with 'df-' or 'sped-'.");
    }

    private Optional<MobileStudentFormDto> signDigitalForm(
            DataSource ds,
            long actorUserId,
            long studentId,
            long assignmentId,
            FormSignInput input,
            String signerIp,
            String signerUserAgent) {
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw new MobileApiForbiddenException(
                    "form_sign_forbidden", "Not authorized to sign forms for this student.");
        }
        try {
            FormSubmission submission = digitalFormSubmissionService.submitSignature(
                    ds,
                    actorUserId,
                    new SubmitSignatureRequest(
                            assignmentId,
                            studentId,
                            input.typedSignatureName(),
                            "en",
                            input.responses(),
                            signerIp,
                            signerUserAgent));

            var assignmentOpt = digitalFormAssignmentService.loadAssignmentUnchecked(ds, assignmentId);
            String title = assignmentOpt.map(a -> a.title()).orElse("Digital Form");
            String category = assignmentOpt.map(a -> a.category()).orElse("general");
            LocalDate dueOn = assignmentOpt.map(a -> a.dueOn()).orElse(null);

            return Optional.of(new MobileStudentFormDto(
                    "df-" + assignmentId,
                    "digital_form",
                    assignmentId,
                    title,
                    category,
                    "signed",
                    dueOn,
                    submission.signedAt(),
                    submission.signedName(),
                    false));
        } catch (SecurityException denied) {
            throw new MobileApiForbiddenException("form_sign_forbidden", denied.getMessage());
        } catch (IllegalArgumentException | IllegalStateException validation) {
            throw new MobileApiValidationException("form_validation_failed", validation.getMessage());
        }
    }

    private Optional<MobileStudentFormDto> signSpedForm(
            DataSource ds,
            long actorUserId,
            long studentId,
            long formId,
            FormSignInput input) {
        Map<String, String> fieldValues = new LinkedHashMap<>();
        input.responses().forEach((k, v) -> {
            if (k != null && v != null) {
                fieldValues.put(k, String.valueOf(v));
            }
        });
        try {
            SpedPlanFormView signed = spedCustomFormService.signPortalForm(
                    ds,
                    actorUserId,
                    new SignSpedPortalFormCommand(studentId, formId, input.typedSignatureName(), fieldValues));
            return Optional.of(new MobileStudentFormDto(
                    "sped-" + signed.id(),
                    "sped_form",
                    signed.id(),
                    signed.title(),
                    signed.category(),
                    "signed",
                    null,
                    signed.signedAt(),
                    signed.signedByName(),
                    false));
        } catch (SpedAccessDeniedException denied) {
            throw new MobileApiForbiddenException("form_sign_forbidden", denied.getMessage());
        } catch (SpedValidationException validation) {
            throw new MobileApiValidationException("form_validation_failed", validation.getMessage());
        } catch (SpedNotFoundException notFound) {
            return Optional.empty();
        }
    }

    // ---- 14. Teacher Sections & Section Attendance Roster -----------------------------------------------

    /** Lists active sections taught by the signed-in staff member (students & guardians receive HTTP 403). */
    public List<TeacherSectionDto> listTeacherSections(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        requireActiveStaffRole(jdbc, actorUserId);

        LocalDate today = attendanceAccess.today();
        Date sqlToday = Date.valueOf(today);

        return jdbc.sql("""
                SELECT sec.id AS section_id,
                       sec.school_id,
                       sc.name AS school_name,
                       c.course_code,
                       c.title AS course_title,
                       sec.section_number,
                       COALESCE(NULLIF(LTRIM(RTRIM(bp.name)), N'') COLLATE DATABASE_DEFAULT, bp.code COLLATE DATABASE_DEFAULT) AS period_label,
                       sec.room,
                       t.name AS term_name,
                       (SELECT COUNT(*)
                        FROM dbo.student_schedules ss
                        WHERE ss.section_id = sec.id
                          AND ss.status = N'active'
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)) AS enrolled_count,
                       CASE WHEN EXISTS (
                           SELECT 1
                           FROM dbo.attendance_submissions sub
                           WHERE sub.section_id = sec.id
                             AND sub.attendance_date = ?
                       ) THEN 1 ELSE 0 END AS attendance_taken_today
                FROM dbo.section_teachers st
                JOIN dbo.sections sec ON sec.id = st.section_id AND sec.active = 1
                JOIN dbo.schools sc ON sc.id = sec.school_id
                JOIN dbo.courses c ON c.id = sec.course_id
                LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                LEFT JOIN dbo.terms t ON t.id = sec.term_id
                WHERE st.user_id = ?
                  AND st.active = 1
                  AND (st.starts_on IS NULL OR st.starts_on <= ?)
                  AND (st.ends_on IS NULL OR st.ends_on >= ?)
                ORDER BY ISNULL(bp.sort_order, 9999),
                         ISNULL(bp.period_number, 9999),
                         c.course_code,
                         sec.section_number,
                         sec.id
                """)
                .params(sqlToday, sqlToday, sqlToday, actorUserId, sqlToday, sqlToday)
                .query((rs, n) -> new TeacherSectionDto(
                        rs.getLong("section_id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getString("period_label"),
                        rs.getString("room"),
                        rs.getString("term_name"),
                        rs.getInt("enrolled_count"),
                        rs.getInt("attendance_taken_today") == 1))
                .list();
    }

    /**
     * Loads the attendance roster and selectable attendance codes for {@code sectionId} on {@code date},
     * strictly verifying teacher/staff attendance access via {@link AttendanceAccessService}.
     */
    public SectionRosterDto loadSectionRoster(
            DataSource ds, long actorUserId, long sectionId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        if (sectionId <= 0) {
            throw new IllegalArgumentException("sectionId must be positive.");
        }
        LocalDate effectiveDate = date != null ? date : attendanceAccess.today();
        if (!attendanceAccess.canTakeAttendanceForSection(ds, actorUserId, sectionId, effectiveDate)) {
            throw new MobileApiForbiddenException(
                    "section_roster_forbidden",
                    "Only an assigned teacher or authorized attendance clerk may view this section roster.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        String courseTitle = jdbc.sql("""
                SELECT c.title
                FROM dbo.sections sec
                JOIN dbo.courses c ON c.id = sec.course_id
                WHERE sec.id = ?
                """)
                .param(sectionId)
                .query(String.class)
                .optional()
                .orElse("Class Section");

        boolean isClerk = attendanceAccess.canRecordClerkMarksForSection(ds, actorUserId, sectionId);
        List<AttendanceCode> rawCodes = isClerk
                ? attendanceCodeRepository.listActive(ds)
                : attendanceCodeRepository.listTeacherSelectable(ds);
        List<AttendanceCodeOptionDto> codeOptions = rawCodes.stream()
                .map(c -> new AttendanceCodeOptionDto(
                        c.code(),
                        c.label(),
                        c.category(),
                        c.countsAsPresent(),
                        c.defaultPresent(),
                        c.teacherSelectable()))
                .toList();

        Date sqlDate = Date.valueOf(effectiveDate);
        List<SectionRosterStudentDto> students = jdbc.sql("""
                SELECT st.id AS student_id,
                       st.sis_id,
                       COALESCE(NULLIF(LTRIM(RTRIM(st.preferred_first_name)), N''), st.first_name) + N' ' + st.last_name AS display_name,
                       st.grade_level,
                       ac.code AS current_code,
                       ar.minutes_present,
                       ISNULL(ar.clerk_locked, 0) AS locked
                FROM dbo.student_schedules ss
                JOIN dbo.students st ON st.id = ss.student_id
                LEFT JOIN dbo.attendance_records ar
                  ON ar.student_id = ss.student_id
                 AND ar.section_id = ss.section_id
                 AND ar.attendance_date = ?
                LEFT JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                WHERE ss.section_id = ?
                  AND ss.status = N'active'
                  AND ss.start_date <= ?
                  AND (ss.end_date IS NULL OR ss.end_date >= ?)
                ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC
                """)
                .params(sqlDate, sectionId, sqlDate, sqlDate)
                .query((rs, n) -> {
                    int minP = rs.getInt("minutes_present");
                    Integer minutesPresent = rs.wasNull() ? null : minP;
                    return new SectionRosterStudentDto(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("display_name"),
                            rs.getString("grade_level"),
                            rs.getString("current_code"),
                            minutesPresent,
                            rs.getBoolean("locked"));
                })
                .list();

        return new SectionRosterDto(sectionId, courseTitle, effectiveDate, codeOptions, students);
    }

    // ---- 15. Staff Behavior Quick-Chips & Referral Creation ---------------------------------------------

    /** Loads effective behavior quick-chips, already-tried classroom strategies, and locations (staff only). */
    public BehaviorChipsCatalogDto loadBehaviorChipsCatalog(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId != null && schoolId <= 0) {
            throw new IllegalArgumentException("schoolId must be positive.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        requireActiveStaffRole(jdbc, actorUserId);

        List<BehaviorChip> effective = behaviorConfigService.listEffectiveChips(ds, schoolId);
        List<BehaviorChipDto> chips = effective.stream()
                .map(c -> new BehaviorChipDto(
                        c.id(),
                        c.severityTier(),
                        c.label(),
                        c.msdsBehaviorCode(),
                        c.sortOrder()))
                .toList();
        return new BehaviorChipsCatalogDto(
                chips,
                DisciplineBehaviorConfigService.DEFAULT_ALREADY_TRIED_STRATEGIES,
                MOBILE_BEHAVIOR_LOCATIONS);
    }

    /**
     * Creates a behavior referral inside an audited {@link ActorContextConnection} transaction, strictly requiring
     * an active staff role AND FERPA student visibility.
     */
    public BehaviorReferralResultDto createBehaviorReferral(
            DataSource ds, long actorUserId, BehaviorReferralInput input) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(input, "input");
        JdbcClient checkJdbc = JdbcClient.create(ds);
        requireActiveStaffRole(checkJdbc, actorUserId);

        if (input.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        if (!studentScope.canView(ds, actorUserId, input.studentId())
                && !attendanceAccess.canViewStudentAttendance(ds, actorUserId, input.studentId())) {
            throw new MobileApiForbiddenException(
                    "student_out_of_scope", "Student is outside your authorized FERPA scope.");
        }

        String behaviorCode = input.behaviorCode() == null ? "" : input.behaviorCode().trim().toLowerCase(Locale.ROOT);
        if (!DisciplineTaxonomy.BEHAVIORS.containsKey(behaviorCode)) {
            throw new IllegalArgumentException("Invalid behaviorCode: " + input.behaviorCode());
        }
        String severity = input.severity() == null ? "" : input.severity().trim().toLowerCase(Locale.ROOT);
        if (!DisciplineTaxonomy.SEVERITIES.containsKey(severity)) {
            throw new IllegalArgumentException("Invalid severity: " + input.severity());
        }
        String rawLocation = input.location() == null ? "" : input.location().trim().toLowerCase(Locale.ROOT);
        String dbLocationCode = normalizeReferralLocationCode(rawLocation);

        String summary = input.summary() == null ? "" : input.summary().trim();
        if (summary.isEmpty() || summary.length() > MAX_REFERRAL_SUMMARY_LENGTH) {
            throw new IllegalArgumentException(
                    "Referral summary must be between 1 and " + MAX_REFERRAL_SUMMARY_LENGTH + " characters.");
        }

        String participantNotes = buildReferralParticipantNotes(rawLocation, dbLocationCode, input.alreadyTried());
        LocalDate occurredOn = attendanceAccess.today();
        String incidentNumber = "INC-" + occurredOn.getYear() + "-"
                + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);

        long incidentId = inAuditedTx(ds, actorUserId, jdbc -> {
            long schoolId = jdbc.sql("""
                    SELECT TOP (1) COALESCE(e.school_id, s.school_id)
                    FROM dbo.students s
                    LEFT JOIN dbo.enrollments e
                      ON e.student_id = s.id
                     AND e.end_date IS NULL
                    WHERE s.id = ?
                    ORDER BY CASE WHEN e.is_primary = 1 THEN 0 ELSE 1 END, e.id DESC
                    """)
                    .param(input.studentId())
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Student not found."));

            long schoolYearId = jdbc.sql("""
                    SELECT TOP (1) id
                    FROM dbo.school_years
                    ORDER BY CASE WHEN is_current = 1 THEN 0 ELSE 1 END, id DESC
                    """)
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalStateException("No school year is configured."));

            long newIncidentId = jdbc.sql("""
                    SET NOCOUNT ON;
                    INSERT INTO dbo.discipline_incidents (
                        school_id, school_year_id, incident_number, occurred_on,
                        location_code, behavior_code, severity, seclusion_used, restraint_used,
                        status, summary, reported_by_user_id, assigned_admin_user_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, N'open', ?, ?, NULL);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)
                    .params(
                            schoolId,
                            schoolYearId,
                            incidentNumber,
                            Date.valueOf(occurredOn),
                            dbLocationCode,
                            behaviorCode,
                            severity,
                            summary,
                            actorUserId)
                    .query(Long.class)
                    .single();

            jdbc.sql("""
                    INSERT INTO dbo.discipline_participants (incident_id, student_id, role, notes)
                    VALUES (?, ?, N'offender', ?)
                    """)
                    .params(
                            newIncidentId,
                            input.studentId(),
                            participantNotes == null
                                    ? new SqlParameterValue(Types.NVARCHAR, null)
                                    : participantNotes)
                    .update();

            return newIncidentId;
        });

        return new BehaviorReferralResultDto(incidentId, "open", occurredOn);
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private static Map<Long, String[]> loadSchoolGradeSpans(JdbcClient jdbc) {
        record SchoolGrade(long schoolId, String gradeLevel) {}
        List<SchoolGrade> rows = jdbc.sql("""
                SELECT DISTINCT e.school_id, e.grade_level
                FROM dbo.enrollments e
                JOIN dbo.students s ON s.id = e.student_id
                WHERE e.end_date IS NULL
                  AND e.status = N'active'
                  AND s.status = N'active'
                  AND e.grade_level IS NOT NULL
                  AND LTRIM(RTRIM(e.grade_level)) <> N''
                """)
                .query((rs, n) -> new SchoolGrade(rs.getLong("school_id"), rs.getString("grade_level").trim()))
                .list();

        Map<Long, List<String>> grouped = new LinkedHashMap<>();
        for (SchoolGrade row : rows) {
            grouped.computeIfAbsent(row.schoolId(), k -> new ArrayList<>()).add(row.gradeLevel());
        }
        Map<Long, String[]> spans = new LinkedHashMap<>();
        grouped.forEach((schoolId, grades) -> {
            grades.sort(Comparator.comparingInt(MobileApiV1Service::gradeRank).thenComparing(String::compareToIgnoreCase));
            spans.put(schoolId, new String[] {grades.get(0), grades.get(grades.size() - 1)});
        });
        return spans;
    }

    private static int gradeRank(String rawGrade) {
        String g = rawGrade == null ? "" : rawGrade.trim().toUpperCase(Locale.ROOT);
        if (g.equals("PK") || g.equals("PRE-K") || g.equals("PREK") || g.equals("ECSE")) {
            return -1;
        }
        if (g.equals("K") || g.equals("KG") || g.equals("KINDERGARTEN") || g.equals("Y5") || g.equals("DK")) {
            return 0;
        }
        try {
            return Integer.parseInt(g);
        } catch (NumberFormatException ignored) {
            return 99;
        }
    }

    private static Map<Long, String> loadExternalLmsProvidersBySchool(JdbcClient jdbc) {
        try {
            Integer tablesPresent = jdbc.sql("""
                    SELECT CASE
                        WHEN OBJECT_ID(N'dbo.integration_school_scopes', N'U') IS NOT NULL
                         AND OBJECT_ID(N'dbo.integration_connections', N'U') IS NOT NULL
                        THEN 1 ELSE 0 END
                    """)
                    .query(Integer.class)
                    .single();
            if (tablesPresent == null || tablesPresent == 0) {
                return Map.of();
            }
            record ScopeRow(long schoolId, String serviceKey) {}
            List<ScopeRow> rows = jdbc.sql("""
                    SELECT iss.school_id, ic.service_key
                    FROM dbo.integration_school_scopes iss
                    JOIN dbo.integration_connections ic ON ic.id = iss.connection_id
                    WHERE iss.enabled = 1
                      AND ic.status IN (N'connected', N'attention')
                      AND LOWER(ic.service_key) IN (
                          N'canvas', N'schoology', N'google_classroom', N'brightspace', N'blackboard', N'clever'
                      )
                    ORDER BY iss.school_id ASC,
                             CASE LOWER(ic.service_key)
                                 WHEN N'canvas' THEN 0
                                 WHEN N'schoology' THEN 1
                                 WHEN N'google_classroom' THEN 2
                                 WHEN N'brightspace' THEN 3
                                 WHEN N'blackboard' THEN 4
                                 ELSE 5
                             END,
                             ic.id ASC
                    """)
                    .query((rs, n) -> new ScopeRow(rs.getLong("school_id"), rs.getString("service_key")))
                    .list();
            Map<Long, String> out = new LinkedHashMap<>();
            for (ScopeRow row : rows) {
                out.putIfAbsent(row.schoolId(), formatExternalLmsLabel(row.serviceKey()));
            }
            return out;
        } catch (DataAccessException ex) {
            return Map.of();
        }
    }

    private static String formatExternalLmsLabel(String serviceKey) {
        if (serviceKey == null || serviceKey.isBlank()) {
            return "External LMS";
        }
        return switch (serviceKey.trim().toLowerCase(Locale.ROOT)) {
            case "canvas" -> "Canvas LMS";
            case "schoology" -> "Schoology";
            case "google_classroom" -> "Google Classroom";
            case "brightspace" -> "Brightspace";
            case "blackboard" -> "Blackboard";
            case "clever" -> "Clever / OneRoster";
            default -> "External LMS";
        };
    }

    private static boolean guardianHasLegalSigningRights(JdbcClient jdbc, long studentId, long guardianId) {
        record LinkFlags(Boolean educationalRights, String flagsJson) {}
        Optional<LinkFlags> linkOpt = jdbc.sql("""
                SELECT TOP (1) educational_rights, flags_json
                FROM dbo.student_guardians
                WHERE student_id = ? AND guardian_id = ? AND ended_at IS NULL
                ORDER BY id DESC
                """)
                .params(studentId, guardianId)
                .query((rs, n) -> {
                    boolean known = rs.getObject("educational_rights") != null;
                    boolean val = rs.getBoolean("educational_rights");
                    return new LinkFlags(known ? val : null, rs.getString("flags_json"));
                })
                .optional();
        if (linkOpt.isEmpty()) {
            return false;
        }
        LinkFlags link = linkOpt.get();
        return !Boolean.FALSE.equals(link.educationalRights())
                && !GuardianPortalFlags.hasCustodyOrReleaseBlock(link.flagsJson());
    }

    private static boolean isSpedPortalEsignatureEnabled(JdbcClient jdbc) {
        try {
            Integer present = jdbc.sql("""
                    SELECT CASE
                        WHEN OBJECT_ID(N'dbo.sped_district_settings', N'U') IS NOT NULL
                         AND COL_LENGTH(N'dbo.sped_district_settings', N'allow_portal_esignature') IS NOT NULL
                        THEN 1 ELSE 0 END
                    """)
                    .query(Integer.class)
                    .single();
            if (present == null || present == 0) {
                return true;
            }
            return jdbc.sql("SELECT TOP (1) allow_portal_esignature FROM dbo.sped_district_settings ORDER BY id ASC")
                    .query(Boolean.class)
                    .optional()
                    .orElse(true);
        } catch (DataAccessException ex) {
            return true;
        }
    }

    private List<MobileStudentFormDto> loadStaffReadOnlyDigitalForms(JdbcClient jdbc, long studentId) {
        LocalDate today = portalAccess.todayInDistrictZone();
        List<MobileStudentFormDto> rows = jdbc.sql("""
                SELECT a.id AS assignment_id,
                       a.title,
                       t.category,
                       a.status AS assignment_status,
                       a.due_on,
                       sub.signed_at,
                       sub.signed_name
                FROM dbo.digital_form_assignments a
                JOIN dbo.digital_form_templates t ON t.id = a.template_id
                OUTER APPLY (
                    SELECT TOP (1) s.signed_at, s.signed_name
                    FROM dbo.digital_form_submissions s
                    WHERE s.assignment_id = a.id AND s.student_id = ?
                    ORDER BY s.signed_at DESC, s.id DESC
                ) sub
                WHERE (a.status = N'published' OR sub.signed_at IS NOT NULL)
                  AND (
                      a.target_student_id = ?
                      OR (a.target_scope = N'school' AND a.target_school_id IN (
                          SELECT e.school_id FROM dbo.enrollments e WHERE e.student_id = ? AND e.end_date IS NULL
                          UNION SELECT st.school_id FROM dbo.students st WHERE st.id = ?
                      ))
                      OR (a.target_scope = N'grade' AND a.target_grade_level = (
                          SELECT st.grade_level FROM dbo.students st WHERE st.id = ?
                      ) AND (a.target_school_id IS NULL OR a.target_school_id IN (
                          SELECT e.school_id FROM dbo.enrollments e WHERE e.student_id = ? AND e.end_date IS NULL
                          UNION SELECT st.school_id FROM dbo.students st WHERE st.id = ?
                      )))
                      OR (a.target_scope = N'section' AND a.target_section_id IN (
                          SELECT ss.section_id FROM dbo.student_schedules ss
                          WHERE ss.student_id = ? AND ss.status = N'active'
                      ))
                      OR (a.target_scope = N'group' AND a.target_group_id IN (
                          SELECT sgm.group_id FROM dbo.student_group_members sgm WHERE sgm.student_id = ?
                      ))
                  )
                ORDER BY CASE WHEN sub.signed_at IS NULL THEN 0 ELSE 1 END, a.due_on ASC, a.id DESC
                """)
                .params(studentId, studentId, studentId, studentId, studentId, studentId, studentId, studentId, studentId)
                .query((rs, n) -> {
                    long assignmentId = rs.getLong("assignment_id");
                    Date due = rs.getDate("due_on");
                    LocalDate dueDate = due == null ? null : due.toLocalDate();
                    Instant signedAt = readUtcInstant(rs, "signed_at");
                    String status;
                    if (signedAt != null) {
                        status = "signed";
                    } else if (dueDate != null && today.isAfter(dueDate)) {
                        status = "overdue";
                    } else {
                        status = "pending";
                    }
                    return new MobileStudentFormDto(
                            "df-" + assignmentId,
                            "digital_form",
                            assignmentId,
                            rs.getString("title"),
                            rs.getString("category"),
                            status,
                            dueDate,
                            signedAt,
                            rs.getString("signed_name"),
                            false);
                })
                .list();
        return List.copyOf(rows);
    }

    private static long parseFormRecordId(String idPart, String rawFormKey) {
        try {
            long id = Long.parseLong(idPart);
            if (id <= 0) {
                throw new MobileApiValidationException("invalid_form_key", "Invalid form key: " + rawFormKey);
            }
            return id;
        } catch (NumberFormatException ex) {
            throw new MobileApiValidationException("invalid_form_key", "Invalid form key: " + rawFormKey);
        }
    }

    private static void requireActiveStaffRole(JdbcClient jdbc, long actorUserId) {
        Integer count = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.user_role_assignments ura
                JOIN dbo.roles r ON r.id = ura.role_id
                JOIN dbo.users u ON u.id = ura.user_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status = N'active'
                  AND r.role_key NOT IN (N'guardian', N'student')
                """)
                .param(actorUserId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new MobileApiForbiddenException(
                    "staff_role_required", "An active staff or teacher role is required for this endpoint.");
        }
    }

    private static String normalizeReferralLocationCode(String rawLocation) {
        if (rawLocation == null || rawLocation.isBlank()) {
            throw new IllegalArgumentException("location is required.");
        }
        String mapped = switch (rawLocation) {
            case "recess" -> "playground";
            case "restroom" -> "other";
            default -> rawLocation;
        };
        if (!DisciplineTaxonomy.LOCATIONS.containsKey(mapped)) {
            throw new IllegalArgumentException("Invalid location: " + rawLocation);
        }
        return mapped;
    }

    private static String buildReferralParticipantNotes(
            String rawLocation, String dbLocationCode, List<String> alreadyTried) {
        List<String> parts = new ArrayList<>();
        if (!rawLocation.equals(dbLocationCode) && !"recess".equals(rawLocation)) {
            parts.add("Location detail: " + rawLocation);
        }
        if (alreadyTried != null && !alreadyTried.isEmpty()) {
            List<String> cleaned = alreadyTried.stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (!cleaned.isEmpty()) {
                parts.add("Already tried: " + String.join(", ", cleaned));
            }
        }
        if (parts.isEmpty()) {
            return null;
        }
        String joined = String.join(" | ", parts);
        return joined.length() > 1000 ? joined.substring(0, 1000) : joined;
    }

    private boolean canAccessStudentAcademic(DataSource ds, long actorUserId, long studentId) {
        return studentScope.canView(ds, actorUserId, studentId)
                || attendanceAccess.canViewStudentAttendance(ds, actorUserId, studentId)
                || portalAccess.authorizeStudentAccess(ds, actorUserId, studentId).allowed();
    }

    private static boolean hasGuardianRecord(JdbcClient jdbc, long userId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.guardians WHERE user_id = ?")
                .param(userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static boolean isUserActive(JdbcClient jdbc, long userId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(userId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static LinkedStudentDto toLinkedStudentDto(LinkedStudentCard card) {
        return new LinkedStudentDto(
                card.studentId(),
                card.sisId(),
                card.displayName(),
                card.gradeLevel(),
                card.schoolName(),
                card.relationship(),
                card.allowed(),
                card.adultStudent(),
                card.canViewGrades(),
                card.canViewAttendance());
    }

    private static String loadOptionalLmsBaseUrl(JdbcClient jdbc) {
        try {
            Integer present = jdbc.sql("""
                    SELECT CASE
                        WHEN OBJECT_ID(N'dbo.lms_federation_settings', N'U') IS NOT NULL
                         AND COL_LENGTH(N'dbo.lms_federation_settings', N'lms_base_url') IS NOT NULL
                        THEN 1 ELSE 0 END
                    """)
                    .query(Integer.class)
                    .single();
            if (present == null || present == 0) {
                return null;
            }
            Integer hasEnabledCol = jdbc.sql("""
                    SELECT CASE
                        WHEN COL_LENGTH(N'dbo.lms_federation_settings', N'enabled') IS NOT NULL
                        THEN 1 ELSE 0 END
                    """)
                    .query(Integer.class)
                    .single();
            String query = (hasEnabledCol != null && hasEnabledCol == 1)
                    ? """
                      SELECT TOP (1) lms_base_url
                      FROM dbo.lms_federation_settings
                      WHERE enabled = 1
                        AND lms_base_url IS NOT NULL
                        AND LTRIM(RTRIM(lms_base_url)) <> N''
                      ORDER BY id DESC
                      """
                    : """
                      SELECT TOP (1) lms_base_url
                      FROM dbo.lms_federation_settings
                      WHERE lms_base_url IS NOT NULL
                        AND LTRIM(RTRIM(lms_base_url)) <> N''
                      ORDER BY id DESC
                      """;
            return jdbc.sql(query)
                    .query(String.class)
                    .optional()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .orElse(null);
        } catch (DataAccessException ex) {
            return null;
        }
    }

    private static Map<Long, String> loadSectionTeacherNamesBatch(JdbcClient jdbc, List<Long> sectionIds) {
        if (sectionIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<String>> grouped = new LinkedHashMap<>();
        for (List<Long> chunk : chunks(sectionIds)) {
            jdbc.sql("""
                    SELECT st.section_id, u.display_name
                    FROM dbo.section_teachers st
                    JOIN dbo.users u ON u.id = st.user_id
                    WHERE st.section_id IN (""" + placeholders(chunk.size()) + """
                    )
                      AND st.active = 1
                    ORDER BY st.section_id,
                             CASE WHEN st.teacher_role = N'primary' THEN 0 ELSE 1 END,
                             st.id
                    """)
                    .params(new ArrayList<>(chunk))
                    .query((rs, n) -> {
                        grouped.computeIfAbsent(rs.getLong("section_id"), k -> new ArrayList<>())
                                .add(rs.getString("display_name"));
                        return null;
                    })
                    .list();
        }
        Map<Long, String> out = new LinkedHashMap<>();
        grouped.forEach((secId, names) -> out.put(secId, String.join(", ", names)));
        return out;
    }

    private static GradingScale loadScaleForSchool(JdbcClient jdbc, long schoolId) {
        Optional<String> rulesJson = jdbc.sql("""
                SELECT TOP (1) rules_json
                FROM dbo.grading_scales
                WHERE is_default = 1 AND (school_id = ? OR school_id IS NULL)
                ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, id
                """)
                .params(schoolId, schoolId)
                .query(String.class)
                .optional();
        return rulesJson.map(GradingScale::fromRulesJson).orElseGet(GradingScale::michiganDefault);
    }

    private TransportationSummaryDto loadTransportationSummary(JdbcClient jdbc, long studentId) {
        boolean addressProtected = isStudentAddressConfidential(jdbc, studentId);

        record ProfileRow(String eligibilityStatus, String defaultAmMode, String defaultPmMode) {}
        Optional<ProfileRow> profileOpt = jdbc.sql("""
                SELECT TOP (1) stp.eligibility_status, stp.default_am_mode, stp.default_pm_mode
                FROM dbo.student_transport_profiles stp
                LEFT JOIN dbo.school_years sy ON sy.id = stp.school_year_id
                WHERE stp.student_id = ?
                ORDER BY CASE WHEN sy.is_current = 1 THEN 0 ELSE 1 END, stp.school_year_id DESC, stp.id DESC
                """)
                .param(studentId)
                .query((rs, n) -> new ProfileRow(
                        rs.getString("eligibility_status"),
                        rs.getString("default_am_mode"),
                        rs.getString("default_pm_mode")))
                .optional();

        LocalDate today = portalAccess.todayInDistrictZone();
        record LegRow(String legType, String routeCode, String stopDescription, boolean curbToCurb, boolean hasStop) {}
        List<LegRow> legs = jdbc.sql("""
                SELECT sta.leg_type,
                       tr.route_code,
                       ts.description AS stop_description,
                       ISNULL(ts.is_curb_to_curb, 0) AS is_curb_to_curb,
                       CASE WHEN ts.id IS NOT NULL THEN 1 ELSE 0 END AS has_stop
                FROM dbo.student_transport_assignments sta
                JOIN dbo.transport_routes tr ON tr.id = sta.route_id AND tr.active = 1
                LEFT JOIN dbo.transport_stops ts ON ts.id = sta.stop_id AND ts.active = 1
                LEFT JOIN dbo.school_years sy ON sy.id = sta.school_year_id
                WHERE sta.student_id = ?
                  AND sta.active = 1
                  AND sta.leg_type IN (N'am', N'pm')
                  AND sta.effective_from <= ?
                  AND (sta.effective_to IS NULL OR sta.effective_to >= ?)
                ORDER BY CASE WHEN sy.is_current = 1 THEN 0 ELSE 1 END, sta.effective_from DESC, sta.id DESC
                """)
                .params(studentId, Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> new LegRow(
                        rs.getString("leg_type"),
                        rs.getString("route_code"),
                        rs.getString("stop_description"),
                        rs.getBoolean("is_curb_to_curb"),
                        rs.getInt("has_stop") == 1))
                .list();

        String amRouteCode = null;
        String amStopLabel = null;
        String pmRouteCode = null;
        String pmStopLabel = null;
        for (LegRow leg : legs) {
            String safeStopLabel = resolveSafeStopLabel(leg.hasStop(), leg.stopDescription(), leg.curbToCurb(), addressProtected);
            if ("am".equalsIgnoreCase(leg.legType()) && amRouteCode == null) {
                amRouteCode = leg.routeCode();
                amStopLabel = safeStopLabel;
            } else if ("pm".equalsIgnoreCase(leg.legType()) && pmRouteCode == null) {
                pmRouteCode = leg.routeCode();
                pmStopLabel = safeStopLabel;
            }
        }

        return new TransportationSummaryDto(
                profileOpt.map(ProfileRow::eligibilityStatus).orElse(null),
                profileOpt.map(ProfileRow::defaultAmMode).orElse(null),
                profileOpt.map(ProfileRow::defaultPmMode).orElse(null),
                amRouteCode,
                amStopLabel,
                pmRouteCode,
                pmStopLabel);
    }

    private static String resolveSafeStopLabel(
            boolean hasStop, String description, boolean curbToCurb, boolean addressProtected) {
        if (!hasStop) {
            return null;
        }
        if (addressProtected) {
            // Never expose ACP or shelter-protected stop locations.
            return "Confidential stop";
        }
        if (curbToCurb) {
            return "Curb-to-curb stop";
        }
        return description == null || description.isBlank() ? null : description.trim();
    }

    private static boolean isStudentAddressConfidential(JdbcClient jdbc, long studentId) {
        Integer acpOrShelter = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.household_members hm
                JOIN dbo.households h ON h.id = hm.household_id
                WHERE hm.student_id = ?
                  AND h.address_confidentiality_mode <> N'standard'
                """)
                .param(studentId)
                .query(Integer.class)
                .single();
        if (acpOrShelter != null && acpOrShelter > 0) {
            return true;
        }

        Integer confidentialTransport = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.transport_confidential_arrangements
                WHERE student_id = ? AND status = N'active'
                """)
                .param(studentId)
                .query(Integer.class)
                .single();
        if (confidentialTransport != null && confidentialTransport > 0) {
            return true;
        }

        List<String> guardianFlags = jdbc.sql("""
                SELECT flags_json
                FROM dbo.student_guardians
                WHERE student_id = ? AND ended_at IS NULL
                """)
                .param(studentId)
                .query(String.class)
                .list();
        for (String flagsJson : guardianFlags) {
            if (GuardianPortalFlags.fromLink(Boolean.TRUE, flagsJson).custodyRestrictions()) {
                return true;
            }
        }
        return false;
    }

    private static CafeteriaSummaryDto loadCafeteriaSummary(JdbcClient jdbc, long studentId) {
        record AccountRow(long id, long balanceCents, String status) {}
        Optional<AccountRow> accountOpt = jdbc.sql("""
                SELECT id, balance_cents, status
                FROM dbo.cafeteria_accounts
                WHERE student_id = ? AND account_type = N'student'
                """)
                .param(studentId)
                .query((rs, n) -> new AccountRow(
                        rs.getLong("id"),
                        rs.getLong("balance_cents"),
                        rs.getString("status")))
                .optional();
        if (accountOpt.isEmpty()) {
            return new CafeteriaSummaryDto(0L, "none", 0);
        }
        AccountRow account = accountOpt.get();
        Integer recentCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.cafeteria_ledger_transactions
                WHERE account_id = ?
                  AND created_at >= DATEADD(DAY, -30, SYSUTCDATETIME())
                """)
                .param(account.id())
                .query(Integer.class)
                .single();
        return new CafeteriaSummaryDto(
                account.balanceCents(),
                account.status(),
                recentCount == null ? 0 : recentCount);
    }

    private static FeeSummaryDto loadFeeSummary(JdbcClient jdbc, long studentId) {
        record FeeRow(BigDecimal openBalance, int openCount) {}
        FeeRow row = jdbc.sql("""
                SELECT ISNULL(SUM(remaining_balance), 0.00) AS open_balance,
                       COUNT(*) AS open_count
                FROM dbo.fee_student_obligations
                WHERE student_id = ?
                  AND status IN (N'open', N'partially_paid')
                  AND remaining_balance > 0.00
                """)
                .param(studentId)
                .query((rs, n) -> new FeeRow(
                        rs.getBigDecimal("open_balance"),
                        rs.getInt("open_count")))
                .single();
        BigDecimal balance = row.openBalance() == null ? BigDecimal.ZERO : row.openBalance();
        long openBalanceCents = balance.movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        return new FeeSummaryDto(openBalanceCents, row.openCount());
    }

    private record ParticipantScope(
            long userId,
            Long guardianId,
            Long ownStudentId,
            List<Long> portalAllowedStudentIds) {}

    private ParticipantScope resolveParticipantScope(DataSource ds, JdbcClient jdbc, long actorUserId) {
        Long guardianId = jdbc.sql("SELECT TOP (1) id FROM dbo.guardians WHERE user_id = ?")
                .param(actorUserId)
                .query(Long.class)
                .optional()
                .orElse(null);
        PortalHomeView home = portalAccess.resolvePortalHome(ds, actorUserId);
        List<Long> allowedStudents = portalAccess.portalVisibleStudentIds(ds, actorUserId);
        return new ParticipantScope(actorUserId, guardianId, home.ownStudentId(), allowedStudents);
    }

    private static void appendParticipantPredicate(
            StringBuilder sql, List<Object> params, ParticipantScope scope) {
        List<String> branches = new ArrayList<>();
        branches.add("b.created_by_user_id = ?");
        params.add(scope.userId());

        if (scope.guardianId() != null) {
            if (scope.portalAllowedStudentIds().isEmpty()) {
                branches.add("""
                        EXISTS (
                            SELECT 1
                            FROM dbo.outreach_deliveries d
                            WHERE d.broadcast_id = b.id
                              AND d.guardian_id = ?
                              AND d.student_id IS NULL
                        )""");
                params.add(scope.guardianId());
            } else {
                List<Long> bounded = scope.portalAllowedStudentIds().size() > MAX_IN_CHUNK
                        ? scope.portalAllowedStudentIds().subList(0, MAX_IN_CHUNK)
                        : scope.portalAllowedStudentIds();
                branches.add("""
                        EXISTS (
                            SELECT 1
                            FROM dbo.outreach_deliveries d
                            WHERE d.broadcast_id = b.id
                              AND d.guardian_id = ?
                              AND (d.student_id IS NULL OR d.student_id IN ("""
                        + placeholders(bounded.size()) + "))\n)");
                params.add(scope.guardianId());
                params.addAll(bounded);
            }
        }

        if (scope.ownStudentId() != null) {
            branches.add("""
                    EXISTS (
                        SELECT 1
                        FROM dbo.outreach_deliveries d
                        WHERE d.broadcast_id = b.id
                          AND d.student_id = ?
                    )""");
            params.add(scope.ownStudentId());
        }

        sql.append(" AND (").append(String.join(" OR ", branches)).append(')');
    }

    private record ThreadRootRow(
            long id,
            String subject,
            Long schoolId,
            String schoolName,
            String priority,
            String bodyText,
            Long senderUserId,
            String senderName,
            Instant sentAt) {}

    private Optional<ThreadRootRow> findParticipantThreadRoot(
            DataSource ds, JdbcClient jdbc, long actorUserId, long threadId) {
        ParticipantScope participant = resolveParticipantScope(ds, jdbc, actorUserId);
        List<Object> params = new ArrayList<>();
        params.add(threadId);
        StringBuilder sql = new StringBuilder("""
                SELECT b.id,
                       b.title,
                       b.school_id,
                       sc.name AS school_name,
                       b.priority,
                       b.body_text,
                       b.created_by_user_id,
                       u.display_name AS sender_name,
                       COALESCE(b.sent_at, b.created_at) AS sent_at
                FROM dbo.outreach_broadcasts b
                LEFT JOIN dbo.schools sc ON sc.id = b.school_id
                LEFT JOIN dbo.users u ON u.id = b.created_by_user_id
                WHERE b.id = ?
                  AND b.status IN (N'sending', N'completed')
                  AND ISNULL(JSON_VALUE(b.audience_filter_json, N'$.origin'), N'broadcast') <> N'mobile_reply'
                """);
        appendParticipantPredicate(sql, params, participant);

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long schVal = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : schVal;
                    long senderVal = rs.getLong("created_by_user_id");
                    Long senderId = rs.wasNull() ? null : senderVal;
                    String schoolName = rs.getString("school_name");
                    String senderName = rs.getString("sender_name");
                    return new ThreadRootRow(
                            rs.getLong("id"),
                            rs.getString("title"),
                            schoolId,
                            schoolName == null ? "District-wide" : schoolName,
                            rs.getString("priority"),
                            rs.getString("body_text"),
                            senderId,
                            senderName == null ? "School Office" : senderName,
                            readUtcInstant(rs, "sent_at"));
                })
                .optional();
    }

    private record VisibleSchools(boolean districtWide, Set<Long> schoolIds) {}

    private VisibleSchools resolveVisibleSchools(DataSource ds, JdbcClient jdbc, long actorUserId) {
        List<Long> roleSchools = jdbc.sql("""
                SELECT DISTINCT ura.school_id
                FROM dbo.user_role_assignments ura
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                """)
                .param(actorUserId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return rs.wasNull() ? -1L : s;
                })
                .list();

        if (roleSchools.contains(-1L)) {
            return new VisibleSchools(true, Set.of());
        }

        Set<Long> schoolIds = new LinkedHashSet<>();
        for (Long s : roleSchools) {
            if (s != null && s > 0) {
                schoolIds.add(s);
            }
        }

        // Schools where the user actively teaches a section
        jdbc.sql("""
                SELECT DISTINCT sec.school_id, sec.host_school_id
                FROM dbo.section_teachers st
                JOIN dbo.sections sec ON sec.id = st.section_id AND sec.active = 1
                WHERE st.user_id = ? AND st.active = 1
                """)
                .param(actorUserId)
                .query((rs, n) -> {
                    schoolIds.add(rs.getLong("school_id"));
                    long host = rs.getLong("host_school_id");
                    if (!rs.wasNull()) {
                        schoolIds.add(host);
                    }
                    return null;
                })
                .list();

        // Schools for portal-visible students (guardian/student tokens)
        List<Long> portalStudentIds = portalAccess.portalVisibleStudentIds(ds, actorUserId);
        for (List<Long> chunk : chunks(portalStudentIds)) {
            String ph = placeholders(chunk.size());
            schoolIds.addAll(jdbc.sql("SELECT DISTINCT school_id FROM dbo.students WHERE id IN (" + ph + ")")
                    .params(new ArrayList<>(chunk))
                    .query(Long.class)
                    .list());
            schoolIds.addAll(jdbc.sql(
                            "SELECT DISTINCT school_id FROM dbo.enrollments WHERE end_date IS NULL AND student_id IN ("
                                    + ph + ")")
                    .params(new ArrayList<>(chunk))
                    .query(Long.class)
                    .list());
        }

        return new VisibleSchools(false, Set.copyOf(schoolIds));
    }

    private static <T> Page<T> toDescendingPage(
            List<T> fetched, int limit, java.util.function.ToLongFunction<T> idOf) {
        boolean hasMore = fetched.size() > limit;
        List<T> slice = hasMore ? fetched.subList(0, limit) : fetched;
        Long nextAfterId = hasMore && !slice.isEmpty() ? idOf.applyAsLong(slice.get(slice.size() - 1)) : null;
        return new Page<>(List.copyOf(slice), limit, nextAfterId);
    }

    private static String buildReplyTitle(String subject) {
        String base = subject == null || subject.isBlank() ? "Message" : subject.trim();
        String prefixed = base.toLowerCase(Locale.ROOT).startsWith("re:") ? base : "Re: " + base;
        return prefixed.length() > 200 ? prefixed.substring(0, 200) : prefixed;
    }

    private static String abbreviate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String clean = text.trim().replaceAll("\\s+", " ");
        if (clean.length() <= maxLen) {
            return clean;
        }
        return clean.substring(0, Math.max(0, maxLen - 1)).trim() + "…";
    }

    private static String dailyStatusCode(String dailyStatus) {
        return switch (dailyStatus == null ? "" : dailyStatus) {
            case "present" -> "P";
            case "half_day_present" -> "HD";
            case "tardy" -> "T";
            case "absent_excused" -> "E";
            case "absent_unexcused" -> "A";
            default -> dailyStatus;
        };
    }

    private static String dailyStatusLabel(String dailyStatus) {
        return switch (dailyStatus == null ? "" : dailyStatus) {
            case "present" -> "Present";
            case "half_day_present" -> "Half day present";
            case "tardy" -> "Tardy";
            case "absent_excused" -> "Absent (excused)";
            case "absent_unexcused" -> "Absent (unexcused)";
            default -> dailyStatus;
        };
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(column);
        return ts != null ? ts.toInstant() : null;
    }

    private static List<List<Long>> chunks(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<Long> distinct = new ArrayList<>(new LinkedHashSet<>(ids));
        List<List<Long>> out = new ArrayList<>();
        for (int i = 0; i < distinct.size(); i += MAX_IN_CHUNK) {
            out.add(distinct.subList(i, Math.min(distinct.size(), i + MAX_IN_CHUNK)));
        }
        return out;
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static <T> T inAuditedTx(DataSource ds, long actorUserId, Function<JdbcClient, T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> inAuditedTx(ds, actorUserId, work));
        }
        Supplier<T> action = () -> work.apply(JdbcClient.create(ds));
        if (actorUserId <= 0) {
            return action.get();
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, c -> action.get());
        } catch (SQLException e) {
            throw new UncategorizedSQLException("Setting audit actor context", null, e);
        }
    }
}
