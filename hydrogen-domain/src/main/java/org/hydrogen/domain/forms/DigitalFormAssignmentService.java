package org.hydrogen.domain.forms;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.ferpa.FerpaComplianceModels.StudentEligibility;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.forms.DigitalFormModels.AssignmentTrackerView;
import org.hydrogen.domain.forms.DigitalFormModels.CompletionRosterRow;
import org.hydrogen.domain.forms.DigitalFormModels.CreateAssignmentRequest;
import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment;
import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate;
import org.hydrogen.domain.forms.DigitalFormModels.FormsWorkspaceAccess;
import org.hydrogen.domain.forms.DigitalFormModels.PendingPortalFormItem;
import org.hydrogen.domain.forms.DigitalFormModels.PortalFormSummary;
import org.hydrogen.domain.forms.DigitalFormModels.SchoolOption;
import org.hydrogen.domain.forms.DigitalFormModels.SectionOption;
import org.hydrogen.domain.forms.DigitalFormModels.StudentGroupOption;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manages Digital Form assignments ({@code dbo.digital_form_assignments}), multi-scope audience targeting
 * ({@code school}, {@code grade}, {@code section}, {@code group}, {@code student}), staff completion trackers
 * with neutral fee pills, and Family/Student Portal pending action items ({@code V090}).
 */
public class DigitalFormAssignmentService {

    private static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");

    private final DigitalFormAccessService access;
    private final DigitalFormTemplateService templateService;
    private final PortalAccessService portalAccess;
    private final FerpaComplianceService ferpaService;
    private final Clock clock;

    public DigitalFormAssignmentService(
            DigitalFormAccessService access,
            DigitalFormTemplateService templateService,
            PortalAccessService portalAccess,
            FerpaComplianceService ferpaService,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.templateService = Objects.requireNonNull(templateService, "templateService");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.ferpaService = ferpaService != null ? ferpaService : new FerpaComplianceService();
        this.clock = clock != null ? clock : Clock.system(DEFAULT_ZONE);
    }

    public DigitalFormAssignmentService(
            DigitalFormAccessService access,
            DigitalFormTemplateService templateService,
            PortalAccessService portalAccess) {
        this(access, templateService, portalAccess, new FerpaComplianceService(), Clock.system(DEFAULT_ZONE));
    }

    // ---- Assignment Authoring & Lifecycle --------------------------------------------------------------

    public FormAssignment createAssignment(DataSource ds, long actorUserId, CreateAssignmentRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        FormTemplate template = templateService.loadTemplateUnchecked(ds, request.templateId())
                .orElseThrow(() -> new IllegalArgumentException("Form template not found: " + request.templateId()));
        if (!template.active()) {
            throw new IllegalArgumentException("Cannot assign an inactive form template.");
        }

        String targetScope = requireAllowed(
                request.targetScope(), DigitalFormModels.VALID_TARGET_SCOPES, "targetScope");
        JdbcClient jdbc = JdbcClient.create(ds);

        Long resolvedSchoolId = request.targetSchoolId();
        String resolvedGrade = cleanOrNull(request.targetGradeLevel());
        Long resolvedSectionId = request.targetSectionId();
        Long resolvedGroupId = request.targetGroupId();
        Long resolvedStudentId = request.targetStudentId();

        switch (targetScope) {
            case "school" -> {
                if (resolvedSchoolId == null || resolvedSchoolId <= 0) {
                    throw new IllegalArgumentException("targetSchoolId is required when targetScope = 'school'.");
                }
                requireActiveSchool(jdbc, resolvedSchoolId);
                resolvedGrade = null;
                resolvedSectionId = null;
                resolvedGroupId = null;
                resolvedStudentId = null;
            }
            case "grade" -> {
                if (resolvedGrade == null) {
                    throw new IllegalArgumentException("targetGradeLevel is required when targetScope = 'grade'.");
                }
                if (resolvedSchoolId != null) {
                    requireActiveSchool(jdbc, resolvedSchoolId);
                }
                resolvedSectionId = null;
                resolvedGroupId = null;
                resolvedStudentId = null;
            }
            case "section" -> {
                if (resolvedSectionId == null || resolvedSectionId <= 0) {
                    throw new IllegalArgumentException("targetSectionId is required when targetScope = 'section'.");
                }
                resolvedSchoolId = jdbc.sql("SELECT school_id FROM dbo.sections WHERE id = ? AND active = 1")
                        .param(resolvedSectionId)
                        .query(Long.class)
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Active section not found: " + request.targetSectionId()));
                resolvedGrade = null;
                resolvedGroupId = null;
                resolvedStudentId = null;
            }
            case "group" -> {
                if (resolvedGroupId == null || resolvedGroupId <= 0) {
                    throw new IllegalArgumentException("targetGroupId is required when targetScope = 'group'.");
                }
                Integer grpExists = jdbc.sql("SELECT COUNT(*) FROM dbo.student_groups WHERE id = ?")
                        .param(resolvedGroupId)
                        .query(Integer.class)
                        .single();
                if (grpExists == null || grpExists == 0) {
                    throw new IllegalArgumentException("Student group not found: " + resolvedGroupId);
                }
                if (resolvedSchoolId != null) {
                    requireActiveSchool(jdbc, resolvedSchoolId);
                }
                resolvedGrade = null;
                resolvedSectionId = null;
                resolvedStudentId = null;
            }
            case "student" -> {
                if (resolvedStudentId == null || resolvedStudentId <= 0) {
                    throw new IllegalArgumentException("targetStudentId is required when targetScope = 'student'.");
                }
                resolvedSchoolId = jdbc.sql("""
                                SELECT TOP (1) COALESCE(e.school_id, s.school_id)
                                FROM dbo.students AS s
                                LEFT JOIN dbo.enrollments AS e
                                    ON e.student_id = s.id
                                   AND e.end_date IS NULL
                                   AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                                WHERE s.id = ?
                                  AND s.status COLLATE DATABASE_DEFAULT = N'active'
                                ORDER BY CASE WHEN e.is_primary = 1 THEN 0 ELSE 1 END, e.id DESC
                                """)
                        .param(resolvedStudentId)
                        .query(Long.class)
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Active student not found: " + request.targetStudentId()));
                resolvedGrade = null;
                resolvedSectionId = null;
                resolvedGroupId = null;
            }
            default -> throw new IllegalArgumentException("Unsupported targetScope: " + targetScope);
        }

        access.requireManage(ds, actorUserId, resolvedSchoolId);

        long schoolYearId = resolveSchoolYearId(jdbc, request.schoolYearId());
        String title = cleanOrNull(request.title());
        if (title == null) {
            title = template.englishTitle();
        }
        if (title.length() > 200) {
            throw new IllegalArgumentException("Assignment title must be at most 200 characters.");
        }

        String portalTargets = cleanOrNull(request.portalTargets());
        if (portalTargets == null) {
            portalTargets = defaultPortalTargets(template.signerAudience());
        } else {
            portalTargets = requireAllowed(portalTargets, DigitalFormModels.VALID_PORTAL_TARGETS, "portalTargets");
        }

        Long feeCatalogId = request.feeCatalogId();
        if (feeCatalogId != null) {
            DigitalFormTemplateService.validateFeeCatalogLink(jdbc, feeCatalogId);
        }
        if (request.autoAssessFee() && feeCatalogId == null) {
            throw new IllegalArgumentException("autoAssessFee requires a linked fee catalog item.");
        }

        String status = request.publishImmediately() ? "published" : "draft";
        Instant publishedAt = request.publishImmediately()
                ? clock.instant().truncatedTo(ChronoUnit.MILLIS)
                : null;

        final Long fSchoolId = resolvedSchoolId;
        final String fGrade = resolvedGrade;
        final Long fSectionId = resolvedSectionId;
        final Long fGroupId = resolvedGroupId;
        final Long fStudentId = resolvedStudentId;
        final String fTitle = title;
        final String fPortalTargets = portalTargets;

        long id = runAudited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.digital_form_assignments (
                            template_id, template_version, school_year_id, title, target_scope,
                            target_school_id, target_grade_level, target_section_id, target_group_id, target_student_id,
                            portal_targets, fee_catalog_id, auto_assess_fee, due_on, status, published_at,
                            created_by_user_id
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(
                        template.id(),
                        template.versionNumber(),
                        schoolYearId,
                        fTitle,
                        targetScope,
                        nullableBigInt(fSchoolId),
                        nullableText(fGrade),
                        nullableBigInt(fSectionId),
                        nullableBigInt(fGroupId),
                        nullableBigInt(fStudentId),
                        fPortalTargets,
                        nullableBigInt(feeCatalogId),
                        request.autoAssessFee(),
                        nullableDate(request.dueOn()),
                        status,
                        nullableUtcTimestamp(publishedAt),
                        actorUserId)
                .query(Long.class)
                .single());

        return loadAssignmentUnchecked(ds, id).orElseThrow();
    }

    public FormAssignment publishAssignment(DataSource ds, long actorUserId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        FormAssignment existing = loadAssignmentUnchecked(ds, assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Form assignment not found: " + assignmentId));
        access.requireManage(ds, actorUserId, existing.targetSchoolId());
        if ("closed".equalsIgnoreCase(existing.status())) {
            throw new IllegalStateException("Closed form assignments cannot be republished.");
        }
        if ("published".equalsIgnoreCase(existing.status())) {
            return existing;
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        runAudited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.digital_form_assignments
                        SET status = N'published',
                            published_at = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .params(utcTimestamp(now), assignmentId)
                .update());
        return loadAssignmentUnchecked(ds, assignmentId).orElseThrow();
    }

    public FormAssignment closeAssignment(DataSource ds, long actorUserId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        FormAssignment existing = loadAssignmentUnchecked(ds, assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Form assignment not found: " + assignmentId));
        access.requireManage(ds, actorUserId, existing.targetSchoolId());
        if ("closed".equalsIgnoreCase(existing.status())) {
            return existing;
        }
        runAudited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.digital_form_assignments
                        SET status = N'closed',
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                .param(assignmentId)
                .update());
        return loadAssignmentUnchecked(ds, assignmentId).orElseThrow();
    }

    // ---- Assignment Queries ----------------------------------------------------------------------------

    public Optional<FormAssignment> findAssignment(DataSource ds, long actorUserId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        Optional<FormAssignment> found = loadAssignmentUnchecked(ds, assignmentId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        FormAssignment a = found.get();
        access.requireTrack(ds, actorUserId, a.targetSchoolId(), a.targetSectionId());
        return found;
    }

    /** Internal lookup used after authorization has already been verified. */
    public Optional<FormAssignment> loadAssignmentUnchecked(DataSource ds, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        if (assignmentId <= 0) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql(ASSIGNMENT_SELECT_SQL + " WHERE a.id = ?")
                .param(assignmentId)
                .query(DigitalFormAssignmentService::mapAssignment)
                .optional();
    }

    public List<FormAssignment> listAssignments(
            DataSource ds, long actorUserId, Long schoolIdFilter, String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        FormsWorkspaceAccess workspace = access.workspaceAccessFor(ds, actorUserId);
        if (!workspace.hasAnyFormsAccess()) {
            throw new SecurityException("Not authorized to view digital form assignments.");
        }
        if (schoolIdFilter != null && !workspace.canTrackSchool(schoolIdFilter) && !workspace.canManageSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized to view digital form assignments for school " + schoolIdFilter + ".");
        }

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(ASSIGNMENT_SELECT_SQL);
        sql.append(" WHERE 1 = 1 ");

        String cleanStatus = cleanOrNull(statusFilter);
        if (cleanStatus != null) {
            String normalizedStatus = requireAllowed(
                    cleanStatus, DigitalFormModels.VALID_ASSIGNMENT_STATUSES, "status");
            sql.append(" AND a.status COLLATE DATABASE_DEFAULT = ? ");
            params.add(normalizedStatus);
        }

        if (schoolIdFilter != null) {
            sql.append(" AND (a.target_school_id IS NULL OR a.target_school_id = ?) ");
            params.add(schoolIdFilter);
        } else if (!workspace.districtWideTrack() && !workspace.districtWideManage()) {
            if (workspace.teacherSectionOnlyTrack()) {
                if (workspace.teacherSectionIds().isEmpty()) {
                    return List.of();
                }
                String secPlaceholders = placeholders(workspace.teacherSectionIds().size());
                String schPlaceholders = workspace.trackSchoolIds().isEmpty()
                        ? null
                        : placeholders(workspace.trackSchoolIds().size());
                sql.append(" AND (a.target_section_id IN (").append(secPlaceholders).append(")");
                params.addAll(workspace.teacherSectionIds());
                if (schPlaceholders != null) {
                    sql.append(" OR (a.target_scope COLLATE DATABASE_DEFAULT <> N'section' AND (a.target_school_id IS NULL OR a.target_school_id IN (")
                            .append(schPlaceholders).append(")))");
                    params.addAll(workspace.trackSchoolIds());
                }
                sql.append(") ");
            } else {
                Set<Long> allowedSchools = new LinkedHashSet<>();
                allowedSchools.addAll(workspace.manageSchoolIds());
                allowedSchools.addAll(workspace.trackSchoolIds());
                if (allowedSchools.isEmpty()) {
                    return List.of();
                }
                sql.append(" AND (a.target_school_id IS NULL OR a.target_school_id IN (")
                        .append(placeholders(allowedSchools.size())).append(")) ");
                params.addAll(allowedSchools);
            }
        }

        sql.append(" ORDER BY CASE WHEN a.status COLLATE DATABASE_DEFAULT = N'published' THEN 0 "
                + "WHEN a.status COLLATE DATABASE_DEFAULT = N'draft' THEN 1 ELSE 2 END, "
                + "CASE WHEN a.due_on IS NULL THEN 1 ELSE 0 END, a.due_on ASC, a.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(DigitalFormAssignmentService::mapAssignment)
                .list();
    }

    // ---- Completion Tracker ----------------------------------------------------------------------------

    public AssignmentTrackerView loadTracker(
            DataSource ds, long actorUserId, long assignmentId, String statusFilter, String searchQuery) {
        Objects.requireNonNull(ds, "ds");
        FormAssignment assignment = loadAssignmentUnchecked(ds, assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Form assignment not found: " + assignmentId));
        FormsWorkspaceAccess workspace = access.requireTrack(
                ds, actorUserId, assignment.targetSchoolId(), assignment.targetSectionId());
        return buildTrackerView(ds, actorUserId, workspace, assignment, statusFilter, searchQuery);
    }

    /** Package-private tracker helper for {@link DigitalFormReminderService} after {@code forms.remind} is verified. */
    AssignmentTrackerView loadTrackerForReminder(
            DataSource ds, long actorUserId, FormsWorkspaceAccess workspace, FormAssignment assignment) {
        return buildTrackerView(ds, actorUserId, workspace, assignment, null, null);
    }

    private AssignmentTrackerView buildTrackerView(
            DataSource ds,
            long actorUserId,
            FormsWorkspaceAccess workspace,
            FormAssignment assignment,
            String statusFilter,
            String searchQuery) {
        long assignmentId = assignment.id();

        List<TargetedStudentRow> targeted = loadTargetedStudentsForActor(ds, actorUserId, workspace, assignment);
        if (targeted.isEmpty()) {
            return new AssignmentTrackerView(assignment, 0, 0, 0, 0, List.of());
        }

        Set<Long> studentIds = new LinkedHashSet<>();
        for (TargetedStudentRow s : targeted) {
            studentIds.add(s.studentId());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock);

        Map<Long, StudentEligibility> eligibilityByStudent = ferpaService.loadStudentEligibilityBatch(ds, studentIds);
        Set<String> activeWaiverPairs = ferpaService.loadActiveWaiverPairs(ds, studentIds, today);
        Set<Long> studentsWithAnyWaiver = new LinkedHashSet<>();
        for (String pair : activeWaiverPairs) {
            int colon = pair.indexOf(':');
            if (colon > 0) {
                try {
                    studentsWithAnyWaiver.add(Long.parseLong(pair.substring(0, colon)));
                } catch (NumberFormatException ignored) {
                    // ignore malformed key
                }
            }
        }

        Map<Long, SubmissionSummary> guardianSubs = new HashMap<>();
        Map<Long, SubmissionSummary> studentSubs = new HashMap<>();
        loadSubmissionsByStudent(jdbc, assignmentId, guardianSubs, studentSubs);

        Map<Long, FeeStatusSnapshot> feeByStudent = assignment.feeCatalogId() != null
                ? loadNeutralFeeStatuses(jdbc, assignmentId, studentIds)
                : Map.of();

        String normalizedStatusFilter = cleanOrNull(statusFilter);
        if (normalizedStatusFilter != null) {
            normalizedStatusFilter = normalizedStatusFilter.toLowerCase(Locale.ROOT);
        }
        String normalizedQuery = cleanOrNull(searchQuery);
        if (normalizedQuery != null) {
            normalizedQuery = normalizedQuery.toLowerCase(Locale.ROOT);
        }

        int signedCount = 0;
        int pendingCount = 0;
        int overdueCount = 0;
        List<CompletionRosterRow> filteredRows = new ArrayList<>();

        for (TargetedStudentRow st : targeted) {
            StudentEligibility elig = eligibilityByStudent.get(st.studentId());
            boolean adult = elig != null
                    ? FerpaComplianceService.isEligibleStudent(elig.birthDate(), elig.postsecondaryEligible(), today)
                    : PortalAccessService.isAdultStudent(st.birthDate(), today);
            boolean hasAdultWaiver = studentsWithAnyWaiver.contains(st.studentId());

            SubmissionSummary gSub = guardianSubs.get(st.studentId());
            SubmissionSummary sSub = studentSubs.get(st.studentId());
            boolean guardianSigned = gSub != null;
            boolean studentSigned = sSub != null;

            boolean guardianRequired;
            boolean studentRequired;
            boolean complete;
            switch (assignment.signerAudience()) {
                case "guardian" -> {
                    if (adult && !hasAdultWaiver) {
                        guardianRequired = false;
                        studentRequired = true;
                        complete = studentSigned || guardianSigned;
                    } else if (adult) {
                        guardianRequired = true;
                        studentRequired = false;
                        complete = guardianSigned || studentSigned;
                    } else {
                        guardianRequired = true;
                        studentRequired = false;
                        complete = guardianSigned;
                    }
                }
                case "student" -> {
                    guardianRequired = false;
                    studentRequired = true;
                    complete = studentSigned;
                }
                case "both" -> {
                    if (adult && !hasAdultWaiver) {
                        guardianRequired = false;
                        studentRequired = true;
                        complete = studentSigned;
                    } else {
                        guardianRequired = true;
                        studentRequired = true;
                        complete = guardianSigned && studentSigned;
                    }
                }
                default -> {
                    guardianRequired = true;
                    studentRequired = false;
                    complete = guardianSigned;
                }
            }

            String completionStatus;
            if (complete) {
                completionStatus = DigitalFormModels.COMPLETION_SIGNED;
                signedCount++;
            } else if (assignment.dueOn() != null && today.isAfter(assignment.dueOn())) {
                completionStatus = DigitalFormModels.COMPLETION_OVERDUE;
                overdueCount++;
            } else {
                completionStatus = DigitalFormModels.COMPLETION_PENDING;
                pendingCount++;
            }

            String feeStatus = DigitalFormModels.FEE_STATUS_NOT_APPLICABLE;
            Long feeObligationId = null;
            if (assignment.feeCatalogId() != null) {
                FeeStatusSnapshot snap = feeByStudent.get(st.studentId());
                if (snap != null) {
                    feeStatus = snap.neutralStatus();
                    feeObligationId = snap.obligationId();
                } else {
                    feeStatus = DigitalFormModels.FEE_STATUS_OPEN;
                    feeObligationId = gSub != null && gSub.feeObligationId() != null
                            ? gSub.feeObligationId()
                            : (sSub != null ? sSub.feeObligationId() : null);
                }
            }

            CompletionRosterRow row = new CompletionRosterRow(
                    st.studentId(),
                    st.sisId(),
                    st.displayName(),
                    st.gradeLevel(),
                    st.schoolId(),
                    st.schoolName(),
                    adult,
                    completionStatus,
                    guardianRequired,
                    guardianSigned,
                    gSub != null ? gSub.id() : null,
                    gSub != null ? gSub.signedAt() : null,
                    gSub != null ? gSub.signedName() : null,
                    studentRequired,
                    studentSigned,
                    sSub != null ? sSub.id() : null,
                    sSub != null ? sSub.signedAt() : null,
                    sSub != null ? sSub.signedName() : null,
                    feeStatus,
                    feeObligationId);

            if (normalizedStatusFilter != null && !normalizedStatusFilter.equals(completionStatus)) {
                continue;
            }
            if (normalizedQuery != null) {
                boolean matchesName = row.studentDisplayName().toLowerCase(Locale.ROOT).contains(normalizedQuery);
                boolean matchesSis = row.sisId() != null && row.sisId().toLowerCase(Locale.ROOT).contains(normalizedQuery);
                if (!matchesName && !matchesSis) {
                    continue;
                }
            }
            filteredRows.add(row);
        }

        return new AssignmentTrackerView(
                assignment,
                targeted.size(),
                signedCount,
                pendingCount,
                overdueCount,
                filteredRows);
    }

    // ---- Portal Integration (Track 12C PortalController & PortalFormsController) -----------------------

    /**
     * Lists pending (unsigned) published digital forms for {@code studentId} matching {@code viewerRole}
     * ({@code "GUARDIAN"} / {@code "guardian"} or {@code "STUDENT"} / {@code "student"}).
     *
     * <p>Called by {@code PortalController.computeActionItems(...)} after portal access is already verified.
     */
    public List<PendingPortalFormItem> listPendingActionItemsForStudent(
            DataSource ds, long studentId, String viewerRole) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0 || viewerRole == null || viewerRole.isBlank()) {
            return List.of();
        }
        String role = viewerRole.trim().toLowerCase(Locale.ROOT);
        boolean isGuardian = "guardian".equals(role) || "family".equals(role);
        boolean isStudent = "student".equals(role);
        if (!isGuardian && !isStudent) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock);
        LocalDate birthDate = loadStudentBirthDate(jdbc, studentId);
        boolean adult = PortalAccessService.isAdultStudent(birthDate, today);

        List<FormAssignment> targeting = loadPublishedAssignmentsForStudent(jdbc, studentId, today);
        if (targeting.isEmpty()) {
            return List.of();
        }

        Set<String> signedKeys = loadStudentSignedKeys(jdbc, studentId);
        List<PendingPortalFormItem> items = new ArrayList<>();

        for (FormAssignment a : targeting) {
            if (isGuardian) {
                boolean portalMatch = "family".equals(a.portalTargets()) || "both".equals(a.portalTargets());
                boolean audienceMatch = "guardian".equals(a.signerAudience()) || "both".equals(a.signerAudience());
                if (!portalMatch || !audienceMatch) {
                    continue;
                }
                if (signedKeys.contains(a.id() + ":guardian")) {
                    continue;
                }
                boolean overdue = a.dueOn() != null && today.isAfter(a.dueOn());
                items.add(new PendingPortalFormItem(
                        a.id(),
                        studentId,
                        a.title(),
                        a.category(),
                        a.signerAudience(),
                        "guardian",
                        a.dueOn(),
                        overdue,
                        a.feeCatalogId() != null,
                        a.feeAmount(),
                        "/portal/students/" + studentId + "/forms/" + a.id()));
            } else {
                boolean allowedForStudent;
                if (adult) {
                    allowedForStudent = true;
                } else {
                    boolean portalMatch = "student".equals(a.portalTargets()) || "both".equals(a.portalTargets());
                    boolean audienceMatch = "student".equals(a.signerAudience()) || "both".equals(a.signerAudience());
                    allowedForStudent = portalMatch && audienceMatch;
                }
                if (!allowedForStudent) {
                    continue;
                }
                if (signedKeys.contains(a.id() + ":student")) {
                    continue;
                }
                boolean overdue = a.dueOn() != null && today.isAfter(a.dueOn());
                items.add(new PendingPortalFormItem(
                        a.id(),
                        studentId,
                        a.title(),
                        a.category(),
                        a.signerAudience(),
                        "student",
                        a.dueOn(),
                        overdue,
                        a.feeCatalogId() != null,
                        a.feeAmount(),
                        "/portal/students/" + studentId + "/forms/" + a.id()));
            }
        }

        items.sort(Comparator
                .comparing(PendingPortalFormItem::overdue).reversed()
                .thenComparing(PendingPortalFormItem::dueOn, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(PendingPortalFormItem::assignmentId));
        return List.copyOf(items);
    }

    /**
     * Lists all digital forms visible in the Family or Student Portal for {@code studentId}, strictly enforcing
     * {@link PortalAccessService#authorizeStudentAccess(DataSource, long, long)} (custody, {@code no_contact},
     * and FERPA Age-18).
     */
    public List<PortalFormSummary> listPortalFormsForStudent(
            DataSource ds, long actorUserId, long studentId, String preferredLanguage) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw new SecurityException("Not authorized to view portal forms for student " + studentId + ".");
        }

        String lang = DigitalFormModels.normalizeLanguage(preferredLanguage);
        String viewerSignerRole = decision.viewerRole() == ViewerRole.STUDENT ? "student" : "guardian";
        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock);

        List<FormAssignment> targeting = loadPublishedOrSignedAssignmentsForStudent(jdbc, studentId, today);
        if (targeting.isEmpty()) {
            return List.of();
        }

        Map<Long, SubmissionSummary> viewerSubmissions = loadStudentSubmissionsForRole(jdbc, studentId, viewerSignerRole);
        Map<Long, FeeStatusSnapshot> feeByAssignment = loadNeutralFeeStatusesForStudent(jdbc, studentId);

        List<PortalFormSummary> summaries = new ArrayList<>();
        for (FormAssignment a : targeting) {
            boolean roleMatches;
            if (decision.viewerRole() == ViewerRole.GUARDIAN) {
                roleMatches = ("family".equals(a.portalTargets()) || "both".equals(a.portalTargets()))
                        && ("guardian".equals(a.signerAudience()) || "both".equals(a.signerAudience()));
            } else if (decision.adultStudent()) {
                roleMatches = true;
            } else {
                roleMatches = ("student".equals(a.portalTargets()) || "both".equals(a.portalTargets()))
                        && ("student".equals(a.signerAudience()) || "both".equals(a.signerAudience()));
            }

            SubmissionSummary sub = viewerSubmissions.get(a.id());
            if (!roleMatches && sub == null) {
                continue;
            }
            if (!a.isPublished() && sub == null) {
                continue;
            }

            String localizedTitle = templateService.loadTemplateUnchecked(ds, a.templateId())
                    .map(t -> t.localizedCopy(lang).title())
                    .filter(t -> t != null && !t.isBlank())
                    .orElse(a.title());

            boolean alreadySigned = sub != null;
            boolean canSign = a.isPublished() && roleMatches && !alreadySigned;
            boolean overdue = !alreadySigned && a.dueOn() != null && today.isAfter(a.dueOn());

            String feeStatus = DigitalFormModels.FEE_STATUS_NOT_APPLICABLE;
            Long feeObligationId = null;
            if (a.feeCatalogId() != null) {
                FeeStatusSnapshot snap = feeByAssignment.get(a.id());
                if (snap != null) {
                    feeStatus = snap.neutralStatus();
                    feeObligationId = snap.obligationId();
                } else {
                    feeStatus = DigitalFormModels.FEE_STATUS_OPEN;
                    feeObligationId = sub != null ? sub.feeObligationId() : null;
                }
            }

            summaries.add(new PortalFormSummary(
                    a.id(),
                    a.templateId(),
                    a.templateKey(),
                    a.category(),
                    a.title(),
                    localizedTitle,
                    a.signerAudience(),
                    a.portalTargets(),
                    a.dueOn(),
                    overdue,
                    a.status(),
                    canSign,
                    alreadySigned,
                    sub != null ? sub.id() : null,
                    sub != null ? sub.signedAt() : null,
                    sub != null ? sub.signedName() : null,
                    sub != null ? sub.contentSha256() : null,
                    a.feeCatalogId() != null,
                    a.feeTitle(),
                    a.feeAmount(),
                    feeStatus,
                    feeObligationId));
        }

        summaries.sort(Comparator
                .comparing(PortalFormSummary::viewerAlreadySigned)
                .thenComparing(PortalFormSummary::overdue, Comparator.reverseOrder())
                .thenComparing(PortalFormSummary::dueOn, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(PortalFormSummary::assignmentId));
        return List.copyOf(summaries);
    }

    // ---- Target Resolution Helpers (Shared with Submission & Reminder Services) ------------------------

    public boolean isStudentTargetedByAssignment(DataSource ds, FormAssignment assignment, long studentId) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(assignment, "assignment");
        if (studentId <= 0) {
            return false;
        }
        LocalDate today = LocalDate.now(clock);
        JdbcClient jdbc = JdbcClient.create(ds);
        return switch (assignment.targetScope()) {
            case "student" -> assignment.targetStudentId() != null
                    && assignment.targetStudentId().longValue() == studentId
                    && isActiveStudent(jdbc, studentId);
            case "school" -> {
                Integer c = jdbc.sql("""
                                SELECT COUNT(*)
                                FROM dbo.students AS s
                                JOIN dbo.enrollments AS e ON e.student_id = s.id
                                WHERE s.id = ?
                                  AND s.status COLLATE DATABASE_DEFAULT = N'active'
                                  AND e.end_date IS NULL
                                  AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                                  AND e.school_id = ?
                                """)
                        .params(studentId, assignment.targetSchoolId())
                        .query(Integer.class)
                        .single();
                yield c != null && c > 0;
            }
            case "grade" -> {
                List<Object> params = new ArrayList<>();
                StringBuilder sql = new StringBuilder("""
                        SELECT COUNT(*)
                        FROM dbo.students AS s
                        JOIN dbo.enrollments AS e ON e.student_id = s.id
                        WHERE s.id = ?
                          AND s.status COLLATE DATABASE_DEFAULT = N'active'
                          AND e.end_date IS NULL
                          AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                          AND COALESCE(e.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) = ?
                        """);
                params.add(studentId);
                params.add(assignment.targetGradeLevel());
                if (assignment.targetSchoolId() != null) {
                    sql.append(" AND e.school_id = ? ");
                    params.add(assignment.targetSchoolId());
                }
                Integer c = jdbc.sql(sql.toString()).params(params).query(Integer.class).single();
                yield c != null && c > 0;
            }
            case "section" -> {
                Integer c = jdbc.sql("""
                                SELECT COUNT(*)
                                FROM dbo.students AS s
                                JOIN dbo.student_schedules AS ss ON ss.student_id = s.id
                                WHERE s.id = ?
                                  AND s.status COLLATE DATABASE_DEFAULT = N'active'
                                  AND ss.section_id = ?
                                  AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                                  AND ss.start_date <= ?
                                  AND (ss.end_date IS NULL OR ss.end_date >= ?)
                                """)
                        .params(studentId, assignment.targetSectionId(), Date.valueOf(today), Date.valueOf(today))
                        .query(Integer.class)
                        .single();
                yield c != null && c > 0;
            }
            case "group" -> {
                List<Object> params = new ArrayList<>();
                StringBuilder sql = new StringBuilder("""
                        SELECT COUNT(*)
                        FROM dbo.students AS s
                        JOIN dbo.student_group_members AS gm ON gm.student_id = s.id
                        WHERE s.id = ?
                          AND s.status COLLATE DATABASE_DEFAULT = N'active'
                          AND gm.group_id = ?
                        """);
                params.add(studentId);
                params.add(assignment.targetGroupId());
                if (assignment.targetSchoolId() != null) {
                    sql.append("""
                             AND EXISTS (
                                 SELECT 1
                                 FROM dbo.enrollments AS e
                                 WHERE e.student_id = s.id
                                   AND e.end_date IS NULL
                                   AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                                   AND e.school_id = ?
                             )
                            """);
                    params.add(assignment.targetSchoolId());
                }
                Integer c = jdbc.sql(sql.toString()).params(params).query(Integer.class).single();
                yield c != null && c > 0;
            }
            default -> false;
        };
    }

    public List<Long> resolveTargetStudentIds(DataSource ds, FormAssignment assignment) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(assignment, "assignment");
        List<TargetedStudentRow> rows = loadTargetedStudentsUnfiltered(JdbcClient.create(ds), assignment);
        return rows.stream().map(TargetedStudentRow::studentId).toList();
    }

    // ---- Builder & Assignment Picklist Helpers ---------------------------------------------------------

    public List<SchoolOption> listTargetableSchools(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        List<Long> schoolIds = access.accessibleSchoolIds(ds, actorUserId, false);
        if (schoolIds.isEmpty()) {
            return List.of();
        }
        return JdbcClient.create(ds)
                .sql("SELECT id, name FROM dbo.schools WHERE active = 1 AND id IN ("
                        + placeholders(schoolIds.size()) + ") ORDER BY name, id")
                .params(schoolIds)
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    public List<SectionOption> listTargetableSections(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        FormsWorkspaceAccess workspace = access.workspaceAccessFor(ds, actorUserId);
        if (!workspace.hasAnyFormsAccess()) {
            throw new SecurityException("Not authorized to list sections for digital forms.");
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (200) sec.id, sec.school_id, sch.name AS school_name,
                       c.course_code, c.title AS course_title, sec.section_number
                FROM dbo.sections AS sec
                JOIN dbo.schools AS sch ON sch.id = sec.school_id
                JOIN dbo.courses AS c ON c.id = sec.course_id
                WHERE sec.active = 1
                  AND sch.active = 1
                """);
        if (schoolId != null) {
            if (!workspace.canTrackSchool(schoolId) && !workspace.canManageSchool(schoolId)) {
                throw new SecurityException("Not authorized to list sections for school " + schoolId + ".");
            }
            sql.append(" AND sec.school_id = ? ");
            params.add(schoolId);
        } else if (!workspace.districtWideTrack() && !workspace.districtWideManage()) {
            if (workspace.teacherSectionOnlyTrack()) {
                if (workspace.teacherSectionIds().isEmpty()) {
                    return List.of();
                }
                sql.append(" AND sec.id IN (").append(placeholders(workspace.teacherSectionIds().size())).append(") ");
                params.addAll(workspace.teacherSectionIds());
            } else {
                Set<Long> schools = new LinkedHashSet<>();
                schools.addAll(workspace.manageSchoolIds());
                schools.addAll(workspace.trackSchoolIds());
                if (schools.isEmpty()) {
                    return List.of();
                }
                sql.append(" AND sec.school_id IN (").append(placeholders(schools.size())).append(") ");
                params.addAll(schools);
            }
        }
        sql.append(" ORDER BY sch.name, c.course_code, sec.section_number, sec.id");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new SectionOption(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("section_number")))
                .list();
    }

    public List<StudentGroupOption> listTargetableGroups(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        FormsWorkspaceAccess workspace = access.workspaceAccessFor(ds, actorUserId);
        if (!workspace.hasAnyFormsAccess()) {
            throw new SecurityException("Not authorized to list student groups for digital forms.");
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT g.id, g.name, g.description,
                               (SELECT COUNT(*) FROM dbo.student_group_members AS gm WHERE gm.group_id = g.id) AS member_count
                        FROM dbo.student_groups AS g
                        ORDER BY g.name, g.id
                        """)
                .query((rs, n) -> new StudentGroupOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("description"),
                        rs.getInt("member_count")))
                .list();
    }

    // ---- Internal Queries & Mapping --------------------------------------------------------------------

    private static final String ASSIGNMENT_SELECT_SQL = """
            SELECT a.id, a.template_id, t.template_key, t.category, t.signer_audience,
                   a.template_version, a.school_year_id, a.title, a.target_scope,
                   a.target_school_id, sc.name AS target_school_name,
                   a.target_grade_level, a.target_section_id,
                   CASE WHEN sec.id IS NULL THEN NULL
                        ELSE (co.course_code COLLATE DATABASE_DEFAULT + N' - '
                              + co.title COLLATE DATABASE_DEFAULT + N' (Sec '
                              + sec.section_number COLLATE DATABASE_DEFAULT + N')')
                   END AS target_section_label,
                   a.target_group_id, grp.name AS target_group_name,
                   a.target_student_id, a.portal_targets,
                   a.fee_catalog_id, fci.title AS fee_title, fci.default_amount AS fee_amount,
                   a.auto_assess_fee, a.due_on, a.status, a.published_at,
                   a.created_by_user_id, a.created_at, a.updated_at
            FROM dbo.digital_form_assignments AS a
            JOIN dbo.digital_form_templates AS t ON t.id = a.template_id
            LEFT JOIN dbo.schools AS sc ON sc.id = a.target_school_id
            LEFT JOIN dbo.sections AS sec ON sec.id = a.target_section_id
            LEFT JOIN dbo.courses AS co ON co.id = sec.course_id
            LEFT JOIN dbo.student_groups AS grp ON grp.id = a.target_group_id
            LEFT JOIN dbo.fee_catalog_items AS fci ON fci.id = a.fee_catalog_id
            """;

    private record TargetedStudentRow(
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String gradeLevel,
            LocalDate birthDate,
            long schoolId,
            String schoolName) {

        String displayName() {
            String given = preferredFirstName != null && !preferredFirstName.isBlank()
                    ? preferredFirstName
                    : firstName;
            return given + " " + lastName;
        }
    }

    private record SubmissionSummary(
            long id,
            long studentId,
            String signerRole,
            String signedName,
            Instant signedAt,
            String contentSha256,
            Long feeObligationId) {}

    private record FeeStatusSnapshot(long obligationId, String neutralStatus) {}

    private List<TargetedStudentRow> loadTargetedStudentsForActor(
            DataSource ds, long actorUserId, FormsWorkspaceAccess workspace, FormAssignment assignment) {
        JdbcClient jdbc = JdbcClient.create(ds);
        List<TargetedStudentRow> all = loadTargetedStudentsUnfiltered(jdbc, assignment);
        if (all.isEmpty() || workspace.districtWideTrack() || workspace.districtWideRemind()) {
            return all;
        }
        LocalDate today = LocalDate.now(clock);
        if (workspace.teacherSectionOnlyTrack()) {
            if (workspace.teacherSectionIds().isEmpty()) {
                return List.of();
            }
            List<Object> params = new ArrayList<>(workspace.teacherSectionIds());
            params.add(Date.valueOf(today));
            params.add(Date.valueOf(today));
            Set<Long> sectionStudents = new LinkedHashSet<>(jdbc.sql(
                            "SELECT DISTINCT student_id FROM dbo.student_schedules "
                                    + "WHERE section_id IN (" + placeholders(workspace.teacherSectionIds().size()) + ") "
                                    + "AND status COLLATE DATABASE_DEFAULT = N'active' "
                                    + "AND start_date <= ? "
                                    + "AND (end_date IS NULL OR end_date >= ?)")
                    .params(params)
                    .query(Long.class)
                    .list());
            return all.stream().filter(r -> sectionStudents.contains(r.studentId())).toList();
        }
        ScopeFilter scope = access.studentScope().viewFilter(ds, actorUserId);
        if (scope.isUnrestricted()) {
            return all;
        }
        if (scope.isNone()) {
            return List.of();
        }
        Set<Long> allowedIds = new LinkedHashSet<>();
        List<Long> candidateIds = all.stream().map(TargetedStudentRow::studentId).toList();
        for (int start = 0; start < candidateIds.size(); start += 500) {
            List<Long> chunk = candidateIds.subList(start, Math.min(start + 500, candidateIds.size()));
            List<Object> params = new ArrayList<>(chunk);
            params.addAll(scope.params());
            allowedIds.addAll(jdbc.sql("SELECT s.id FROM dbo.students AS s WHERE s.id IN ("
                            + placeholders(chunk.size()) + ") AND (" + scope.sql() + ")")
                    .params(params)
                    .query(Long.class)
                    .list());
        }
        return all.stream().filter(r -> allowedIds.contains(r.studentId())).toList();
    }

    private List<TargetedStudentRow> loadTargetedStudentsUnfiltered(JdbcClient jdbc, FormAssignment assignment) {
        LocalDate today = LocalDate.now(clock);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT
                       s.id AS student_id,
                       s.sis_id,
                       s.first_name,
                       s.last_name,
                       s.preferred_first_name,
                       COALESCE(e.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) AS grade_level,
                       s.birth_date,
                       COALESCE(e.school_id, s.school_id) AS school_id,
                       sch.name AS school_name
                FROM dbo.students AS s
                LEFT JOIN dbo.enrollments AS e
                    ON e.student_id = s.id
                   AND e.end_date IS NULL
                   AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                JOIN dbo.schools AS sch ON sch.id = COALESCE(e.school_id, s.school_id)
                WHERE s.status COLLATE DATABASE_DEFAULT = N'active'
                  AND sch.active = 1
                """);

        switch (assignment.targetScope()) {
            case "school" -> {
                sql.append(" AND e.id IS NOT NULL AND e.school_id = ? ");
                params.add(assignment.targetSchoolId());
            }
            case "grade" -> {
                sql.append(" AND e.id IS NOT NULL "
                        + "AND COALESCE(e.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) = ? ");
                params.add(assignment.targetGradeLevel());
                if (assignment.targetSchoolId() != null) {
                    sql.append(" AND e.school_id = ? ");
                    params.add(assignment.targetSchoolId());
                }
            }
            case "section" -> {
                sql.append("""
                         AND EXISTS (
                             SELECT 1
                             FROM dbo.student_schedules AS ss
                             WHERE ss.student_id = s.id
                               AND ss.section_id = ?
                               AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                               AND ss.start_date <= ?
                               AND (ss.end_date IS NULL OR ss.end_date >= ?)
                         )
                        """);
                params.add(assignment.targetSectionId());
                params.add(Date.valueOf(today));
                params.add(Date.valueOf(today));
            }
            case "group" -> {
                sql.append("""
                         AND EXISTS (
                             SELECT 1
                             FROM dbo.student_group_members AS gm
                             WHERE gm.student_id = s.id
                               AND gm.group_id = ?
                         )
                        """);
                params.add(assignment.targetGroupId());
                if (assignment.targetSchoolId() != null) {
                    sql.append(" AND COALESCE(e.school_id, s.school_id) = ? ");
                    params.add(assignment.targetSchoolId());
                }
            }
            case "student" -> {
                sql.append(" AND s.id = ? ");
                params.add(assignment.targetStudentId());
            }
            default -> {
                return List.of();
            }
        }

        sql.append(" ORDER BY s.last_name, s.first_name, s.id");

        List<TargetedStudentRow> raw = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    return new TargetedStudentRow(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("preferred_first_name"),
                            rs.getString("grade_level"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getLong("school_id"),
                            rs.getString("school_name"));
                })
                .list();

        // Deduplicate by student_id in case a student has two non-center enrollments.
        Map<Long, TargetedStudentRow> unique = new LinkedHashMap<>();
        for (TargetedStudentRow row : raw) {
            unique.putIfAbsent(row.studentId(), row);
        }
        return List.copyOf(unique.values());
    }

    private List<FormAssignment> loadPublishedAssignmentsForStudent(JdbcClient jdbc, long studentId, LocalDate today) {
        return jdbc.sql(ASSIGNMENT_SELECT_SQL + """
                 WHERE a.status COLLATE DATABASE_DEFAULT = N'published'
                   AND (
                       (a.target_scope COLLATE DATABASE_DEFAULT = N'student' AND a.target_student_id = ?)
                       OR (a.target_scope COLLATE DATABASE_DEFAULT = N'school' AND EXISTS (
                           SELECT 1 FROM dbo.enrollments AS e
                           WHERE e.student_id = ? AND e.end_date IS NULL
                             AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                             AND e.school_id = a.target_school_id
                       ))
                       OR (a.target_scope COLLATE DATABASE_DEFAULT = N'grade' AND EXISTS (
                           SELECT 1
                           FROM dbo.students AS st
                           JOIN dbo.enrollments AS e ON e.student_id = st.id
                           WHERE st.id = ? AND e.end_date IS NULL
                             AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                             AND COALESCE(e.grade_level COLLATE DATABASE_DEFAULT, st.grade_level COLLATE DATABASE_DEFAULT)
                                 = a.target_grade_level COLLATE DATABASE_DEFAULT
                             AND (a.target_school_id IS NULL OR e.school_id = a.target_school_id)
                       ))
                       OR (a.target_scope COLLATE DATABASE_DEFAULT = N'section' AND EXISTS (
                           SELECT 1 FROM dbo.student_schedules AS ss
                           WHERE ss.student_id = ?
                             AND ss.section_id = a.target_section_id
                             AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                             AND ss.start_date <= ?
                             AND (ss.end_date IS NULL OR ss.end_date >= ?)
                       ))
                       OR (a.target_scope COLLATE DATABASE_DEFAULT = N'group' AND EXISTS (
                           SELECT 1 FROM dbo.student_group_members AS gm
                           WHERE gm.student_id = ?
                             AND gm.group_id = a.target_group_id
                       ) AND (a.target_school_id IS NULL OR EXISTS (
                           SELECT 1 FROM dbo.enrollments AS e
                           WHERE e.student_id = ? AND e.end_date IS NULL
                             AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                             AND e.school_id = a.target_school_id
                       )))
                   )
                 ORDER BY CASE WHEN a.due_on IS NULL THEN 1 ELSE 0 END, a.due_on ASC, a.id ASC
                """)
                .params(studentId, studentId, studentId, studentId,
                        Date.valueOf(today), Date.valueOf(today), studentId, studentId)
                .query(DigitalFormAssignmentService::mapAssignment)
                .list();
    }

    private List<FormAssignment> loadPublishedOrSignedAssignmentsForStudent(
            JdbcClient jdbc, long studentId, LocalDate today) {
        List<FormAssignment> published = loadPublishedAssignmentsForStudent(jdbc, studentId, today);
        List<FormAssignment> signedHistorical = jdbc.sql(ASSIGNMENT_SELECT_SQL + """
                 WHERE a.status COLLATE DATABASE_DEFAULT <> N'published'
                   AND EXISTS (
                       SELECT 1 FROM dbo.digital_form_submissions AS sub
                       WHERE sub.assignment_id = a.id
                         AND sub.student_id = ?
                   )
                 ORDER BY a.id DESC
                """)
                .param(studentId)
                .query(DigitalFormAssignmentService::mapAssignment)
                .list();

        Map<Long, FormAssignment> merged = new LinkedHashMap<>();
        for (FormAssignment a : published) {
            merged.put(a.id(), a);
        }
        for (FormAssignment a : signedHistorical) {
            merged.putIfAbsent(a.id(), a);
        }
        return List.copyOf(merged.values());
    }

    private static void loadSubmissionsByStudent(
            JdbcClient jdbc,
            long assignmentId,
            Map<Long, SubmissionSummary> guardianSubs,
            Map<Long, SubmissionSummary> studentSubs) {
        List<SubmissionSummary> rows = jdbc.sql("""
                        SELECT id, student_id, signer_role, signed_name, signed_at, content_sha256, fee_obligation_id
                        FROM dbo.digital_form_submissions
                        WHERE assignment_id = ?
                        """)
                .param(assignmentId)
                .query((rs, n) -> {
                    long obId = rs.getLong("fee_obligation_id");
                    boolean obNull = rs.wasNull();
                    return new SubmissionSummary(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getString("signer_role"),
                            rs.getString("signed_name"),
                            DigitalFormTemplateService.readUtcInstant(rs, "signed_at"),
                            rs.getString("content_sha256"),
                            obNull ? null : obId);
                })
                .list();
        for (SubmissionSummary s : rows) {
            if ("guardian".equalsIgnoreCase(s.signerRole())) {
                guardianSubs.put(s.studentId(), s);
            } else if ("student".equalsIgnoreCase(s.signerRole())) {
                studentSubs.put(s.studentId(), s);
            }
        }
    }

    private static Set<String> loadStudentSignedKeys(JdbcClient jdbc, long studentId) {
        return new LinkedHashSet<>(jdbc.sql("""
                        SELECT CAST(assignment_id AS NVARCHAR(32)) + N':' + LOWER(signer_role)
                        FROM dbo.digital_form_submissions
                        WHERE student_id = ?
                        """)
                .param(studentId)
                .query(String.class)
                .list());
    }

    private static Map<Long, SubmissionSummary> loadStudentSubmissionsForRole(
            JdbcClient jdbc, long studentId, String signerRole) {
        record Row(long assignmentId, SubmissionSummary summary) {}
        List<Row> rows = jdbc.sql("""
                        SELECT id, assignment_id, student_id, signer_role, signed_name, signed_at,
                               content_sha256, fee_obligation_id
                        FROM dbo.digital_form_submissions
                        WHERE student_id = ?
                          AND signer_role COLLATE DATABASE_DEFAULT = ?
                        """)
                .params(studentId, signerRole)
                .query((rs, n) -> {
                    long obId = rs.getLong("fee_obligation_id");
                    boolean obNull = rs.wasNull();
                    return new Row(
                            rs.getLong("assignment_id"),
                            new SubmissionSummary(
                                    rs.getLong("id"),
                                    rs.getLong("student_id"),
                                    rs.getString("signer_role"),
                                    rs.getString("signed_name"),
                                    DigitalFormTemplateService.readUtcInstant(rs, "signed_at"),
                                    rs.getString("content_sha256"),
                                    obNull ? null : obId));
                })
                .list();
        Map<Long, SubmissionSummary> map = new HashMap<>();
        for (Row r : rows) {
            map.put(r.assignmentId(), r.summary());
        }
        return map;
    }

    /**
     * Loads strictly neutral fee statuses ({@code paid} vs {@code open}) for targeted students without
     * exposing waiver/adjustment status or confidential benefit indicators.
     */
    private static Map<Long, FeeStatusSnapshot> loadNeutralFeeStatuses(
            JdbcClient jdbc, long assignmentId, Set<Long> studentIds) {
        Map<Long, FeeStatusSnapshot> result = new HashMap<>();
        List<Long> idList = new ArrayList<>(studentIds);
        String prefix = "form:" + assignmentId + ":student:";
        for (int start = 0; start < idList.size(); start += 500) {
            List<Long> chunk = idList.subList(start, Math.min(start + 500, idList.size()));
            List<String> keys = chunk.stream().map(sid -> prefix + sid).toList();
            record ObRow(long id, long studentId, BigDecimal remainingBalance, String status) {}
            List<ObRow> obs = jdbc.sql("""
                            SELECT id, student_id, remaining_balance, status
                            FROM dbo.fee_student_obligations
                            WHERE idempotency_key COLLATE DATABASE_DEFAULT IN ("""
                            + placeholders(keys.size()) + ")")
                    .params(keys)
                    .query((rs, n) -> new ObRow(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getBigDecimal("remaining_balance"),
                            rs.getString("status")))
                    .list();
            for (ObRow ob : obs) {
                boolean cleared = ob.remainingBalance() != null && ob.remainingBalance().signum() <= 0;
                result.put(ob.studentId(), new FeeStatusSnapshot(
                        ob.id(),
                        cleared ? DigitalFormModels.FEE_STATUS_PAID : DigitalFormModels.FEE_STATUS_OPEN));
            }
        }
        return result;
    }

    private static Map<Long, FeeStatusSnapshot> loadNeutralFeeStatusesForStudent(JdbcClient jdbc, long studentId) {
        record ObRow(long id, String idemKey, BigDecimal remainingBalance) {}
        List<ObRow> obs = jdbc.sql("""
                        SELECT id, idempotency_key, remaining_balance
                        FROM dbo.fee_student_obligations
                        WHERE student_id = ?
                          AND idempotency_key COLLATE DATABASE_DEFAULT LIKE N'form:%:student:%'
                        """)
                .param(studentId)
                .query((rs, n) -> new ObRow(
                        rs.getLong("id"),
                        rs.getString("idempotency_key"),
                        rs.getBigDecimal("remaining_balance")))
                .list();
        Map<Long, FeeStatusSnapshot> map = new HashMap<>();
        String suffix = ":student:" + studentId;
        for (ObRow ob : obs) {
            if (ob.idemKey() == null || !ob.idemKey().startsWith("form:") || !ob.idemKey().endsWith(suffix)) {
                continue;
            }
            String mid = ob.idemKey().substring("form:".length(), ob.idemKey().length() - suffix.length());
            try {
                long assignmentId = Long.parseLong(mid);
                boolean cleared = ob.remainingBalance() != null && ob.remainingBalance().signum() <= 0;
                map.put(assignmentId, new FeeStatusSnapshot(
                        ob.id(),
                        cleared ? DigitalFormModels.FEE_STATUS_PAID : DigitalFormModels.FEE_STATUS_OPEN));
            } catch (NumberFormatException ignored) {
                // ignore unrelated key
            }
        }
        return map;
    }

    static FormAssignment mapAssignment(ResultSet rs, int rowNum) throws SQLException {
        long id = rs.getLong("id");
        long templateId = rs.getLong("template_id");
        String templateKey = rs.getString("template_key");
        String category = rs.getString("category");
        String signerAudience = rs.getString("signer_audience");
        int templateVersion = rs.getInt("template_version");
        long schoolYearId = rs.getLong("school_year_id");
        String title = rs.getString("title");
        String targetScope = rs.getString("target_scope");

        long targetSchoolRaw = rs.getLong("target_school_id");
        boolean targetSchoolNull = rs.wasNull();
        String targetSchoolName = rs.getString("target_school_name");
        String targetGradeLevel = rs.getString("target_grade_level");

        long targetSectionRaw = rs.getLong("target_section_id");
        boolean targetSectionNull = rs.wasNull();
        String targetSectionLabel = rs.getString("target_section_label");

        long targetGroupRaw = rs.getLong("target_group_id");
        boolean targetGroupNull = rs.wasNull();
        String targetGroupName = rs.getString("target_group_name");

        long targetStudentRaw = rs.getLong("target_student_id");
        boolean targetStudentNull = rs.wasNull();
        String portalTargets = rs.getString("portal_targets");

        long feeCatRaw = rs.getLong("fee_catalog_id");
        boolean feeCatNull = rs.wasNull();
        String feeTitle = rs.getString("fee_title");
        BigDecimal feeAmount = rs.getBigDecimal("fee_amount");
        boolean autoAssessFee = rs.getBoolean("auto_assess_fee");
        Date dueOnDate = rs.getDate("due_on");
        String status = rs.getString("status");
        Instant publishedAt = DigitalFormTemplateService.readUtcInstant(rs, "published_at");

        long createdByRaw = rs.getLong("created_by_user_id");
        boolean createdByNull = rs.wasNull();
        Instant createdAt = DigitalFormTemplateService.readUtcInstant(rs, "created_at");
        Instant updatedAt = DigitalFormTemplateService.readUtcInstant(rs, "updated_at");

        return new FormAssignment(
                id,
                templateId,
                templateKey,
                category,
                signerAudience,
                templateVersion,
                schoolYearId,
                title,
                targetScope,
                targetSchoolNull ? null : targetSchoolRaw,
                targetSchoolName,
                targetGradeLevel,
                targetSectionNull ? null : targetSectionRaw,
                targetSectionLabel,
                targetGroupNull ? null : targetGroupRaw,
                targetGroupName,
                targetStudentNull ? null : targetStudentRaw,
                portalTargets,
                feeCatNull ? null : feeCatRaw,
                feeTitle,
                feeAmount,
                autoAssessFee,
                dueOnDate == null ? null : dueOnDate.toLocalDate(),
                status,
                publishedAt,
                createdByNull ? null : createdByRaw,
                createdAt,
                updatedAt);
    }

    private static LocalDate loadStudentBirthDate(JdbcClient jdbc, long studentId) {
        return jdbc.sql("SELECT birth_date FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query((rs, n) -> {
                    Date d = rs.getDate("birth_date");
                    return d == null ? null : d.toLocalDate();
                })
                .optional()
                .orElse(null);
    }

    private static boolean isActiveStudent(JdbcClient jdbc, long studentId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.students
                        WHERE id = ? AND status COLLATE DATABASE_DEFAULT = N'active'
                        """)
                .param(studentId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static long resolveSchoolYearId(JdbcClient jdbc, Long requestedSchoolYearId) {
        if (requestedSchoolYearId != null && requestedSchoolYearId > 0) {
            Integer exists = jdbc.sql("SELECT COUNT(*) FROM dbo.school_years WHERE id = ?")
                    .param(requestedSchoolYearId)
                    .query(Integer.class)
                    .single();
            if (exists == null || exists == 0) {
                throw new IllegalArgumentException("School year not found: " + requestedSchoolYearId);
            }
            return requestedSchoolYearId;
        }
        return jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No current school year configured."));
    }

    private static void requireActiveSchool(JdbcClient jdbc, long schoolId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.schools WHERE id = ? AND active = 1")
                .param(schoolId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new IllegalArgumentException("Active school not found: " + schoolId);
        }
    }

    private static String defaultPortalTargets(String signerAudience) {
        return switch (signerAudience) {
            case "student" -> "student";
            case "both" -> "both";
            default -> "family";
        };
    }

    private static String requireAllowed(String raw, Set<String> allowed, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported " + label + ": " + raw);
        }
        return normalized;
    }

    private static String cleanOrNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    private static Object nullableBigInt(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableDate(LocalDate value) {
        return value == null ? new SqlParameterValue(Types.DATE, null) : Date.valueOf(value);
    }

    private static Timestamp utcTimestamp(Instant instant) {
        return Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    private static Object nullableUtcTimestamp(Instant instant) {
        return instant == null ? new SqlParameterValue(Types.TIMESTAMP, null) : utcTimestamp(instant);
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> runAudited(ds, actorUserId, work));
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited digital form assignment write failed.", e);
        }
    }
}
