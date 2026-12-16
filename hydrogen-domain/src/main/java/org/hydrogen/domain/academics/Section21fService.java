package org.hydrogen.domain.academics;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.academics.Section21fModels.CertificatedMentorOption;
import org.hydrogen.domain.academics.Section21fModels.CountDayAuditOption;
import org.hydrogen.domain.academics.Section21fModels.CourseOption;
import org.hydrogen.domain.academics.Section21fModels.LogTwiCmd;
import org.hydrogen.domain.academics.Section21fModels.SchoolOption;
import org.hydrogen.domain.academics.Section21fModels.SchoolYearOption;
import org.hydrogen.domain.academics.Section21fModels.Section21fDashboard;
import org.hydrogen.domain.academics.Section21fModels.Section21fRequestView;
import org.hydrogen.domain.academics.Section21fModels.StudentOption;
import org.hydrogen.domain.academics.Section21fModels.SubmitRequestCmd;
import org.hydrogen.domain.academics.Section21fModels.TwiComplianceSummary;
import org.hydrogen.domain.academics.Section21fModels.TwiWeekStatus;
import org.hydrogen.domain.academics.Section21fModels.TwoWayInteractionView;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Domain service enforcing Michigan {@code MCL 388.1621f} virtual course entitlement and
 * Michigan Pupil Accounting Manual § 5-O-D 4-week Count Day two-way interaction compliance
 * ({@code V066}):
 * <ul>
 *   <li>Parent/guardian consent gate for minor students (under age 18);</li>
 *   <li>Two-virtual-course-per-term statutory entitlement and EDP alignment gate for requests
 *       exceeding two virtual courses in the same term;</li>
 *   <li>Certificated mentor validation against {@code dbo.users.state_staff_id},
 *       {@code dbo.staff_profiles.pic}, and active teaching credentials in
 *       {@code dbo.staff_credentials} ({@code V041});</li>
 *   <li>Strict 8-ground statutory denial enforcement with mandatory written ISD appeal notice;</li>
 *   <li>4-week Count Day Wed-Tue two-way interaction logging (including 4-day break waivers) and
 *       per-student compliance evaluation.</li>
 * </ul>
 */
@Service
public class Section21fService {

    /** The 8 exclusive Michigan statutory denial grounds under MCL 388.1621f(5). */
    public static final Map<String, String> STATUTORY_DENIAL_REASONS = Section21fModels.STATUTORY_DENIAL_REASONS;

    /** Allowed two-way interaction channels under Michigan Pupil Accounting Manual § 5-O-D. */
    public static final Map<String, String> TWI_CHANNELS = Section21fModels.TWI_CHANNELS;

    private static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");
    private static final int ENTITLEMENT_TERM_CAP = 2;
    private static final int ADULT_AGE_YEARS = 18;
    private static final int COUNT_PERIOD_WEEKS = 4;

    private static final Set<String> TEACHING_CREDENTIAL_TYPES = Set.of(
            "standard_teaching",
            "professional_teaching",
            "advanced_professional",
            "interim",
            "daily_permit",
            "full_year_permit",
            "expert_in_residence");

    private final StudentScopeService studentScopeService;
    private final Clock clock;

    @Autowired
    public Section21fService(StudentScopeService studentScopeService) {
        this(studentScopeService != null ? studentScopeService : new StudentScopeService(), Clock.system(DEFAULT_ZONE));
    }

    public Section21fService() {
        this(new StudentScopeService(), Clock.system(DEFAULT_ZONE));
    }

    public Section21fService(StudentScopeService studentScopeService, Clock clock) {
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- Permission Helpers ----------------------------------------------------------------------------

    public boolean canManageSection21f(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return !resolvePermissionScope(ds, actorUserId, Section21fModels.PERM_SECTION_21F_MANAGE).isNone();
    }

    public boolean canLogVirtualTwi(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return !resolvePermissionScope(ds, actorUserId, Section21fModels.PERM_VIRTUAL_TWI_LOG).isNone();
    }

    // ---- 1. Submit Section 21f Request -----------------------------------------------------------------

    /**
     * Submits a Michigan Section 21f virtual course request, enforcing minor parent consent
     * ({@code MCL 388.1621f(1)}) and the 2-course/term entitlement cap with mandatory EDP alignment
     * for 3+ virtual courses in a term ({@code MCL 388.1621f(2)}).
     */
    public Section21fRequestView submitRequest(DataSource ds, long actorUserId, SubmitRequestCmd cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        PermissionScope permScope = requireScope(
                ds,
                actorUserId,
                Section21fModels.PERM_SECTION_21F_MANAGE,
                "You are not authorized to manage Section 21f virtual course requests.");

        String cleanTerm = trimToNull(cmd.termCode(), 32);
        if (cleanTerm == null) {
            throw new IllegalArgumentException("Term code is required.");
        }
        String cleanProvider = trimToNull(cmd.providerName(), 200);
        String cleanNotes = trimToNull(cmd.notes(), 500);

        LocalDate today = LocalDate.now(clock);
        Instant now = clock.instant();

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            StudentMeta student = loadStudentMeta(jdbc, cmd.studentId());
            ensureStudentInManageScope(ds, actorUserId, permScope, student);
            ensureSchoolYearExists(jdbc, cmd.schoolYearId());
            CourseMeta course = loadCourseMeta(jdbc, cmd.courseId());

            boolean isAdult = isAdultStudent(student.birthDate(), today);
            if (!isAdult && !cmd.parentConsentGiven()) {
                throw new IllegalArgumentException(
                        "Parent or guardian consent is required under MCL 388.1621f for students under age 18.");
            }
            if (cmd.parentConsentByGuardianId() != null) {
                ensureGuardianExists(jdbc, cmd.parentConsentByGuardianId());
            }

            long activeTermCount = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.section_21f_requests
                    WHERE student_id = ?
                      AND school_year_id = ?
                      AND term_code COLLATE DATABASE_DEFAULT = ?
                      AND status COLLATE DATABASE_DEFAULT NOT IN (N'denied', N'withdrawn')
                    """)
                    .params(cmd.studentId(), cmd.schoolYearId(), cleanTerm)
                    .query(Long.class)
                    .single();

            boolean exceedsCap = activeTermCount >= ENTITLEMENT_TERM_CAP;
            if (exceedsCap && !cmd.edpAligned()) {
                throw new IllegalArgumentException(
                        "Requests exceeding two virtual courses per term require district approval aligned with the student's Educational Development Plan (EDP) under MCL 388.1621f(2).");
            }

            String effectiveProvider = cleanProvider != null ? cleanProvider : trimToNull(course.providerName(), 200);
            Instant consentTimestamp = cmd.parentConsentGiven()
                    ? (cmd.parentConsentAt() != null ? cmd.parentConsentAt() : now)
                    : null;

            long requestId = jdbc.sql("""
                    INSERT INTO dbo.section_21f_requests
                        (student_id, school_year_id, term_code, course_id, provider_name,
                         parent_consent_given, parent_consent_by_guardian_id, parent_consent_at,
                         exceeds_two_course_cap, edp_aligned, status, notes)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'requested', ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            cmd.studentId(),
                            cmd.schoolYearId(),
                            cleanTerm,
                            cmd.courseId(),
                            nullableText(effectiveProvider),
                            cmd.parentConsentGiven(),
                            nullableBigint(cmd.parentConsentByGuardianId()),
                            nullableTimestamp(consentTimestamp),
                            exceedsCap,
                            cmd.edpAligned(),
                            nullableText(cleanNotes))
                    .query(Long.class)
                    .single();

            return loadRequestById(jdbc, requestId);
        });
    }

    // ---- 2. Approve Request with Certificated Mentor Validation ----------------------------------------

    /**
     * Approves a Section 21f request and assigns a Michigan-certificated mentor validated against
     * {@code dbo.users.state_staff_id} / {@code dbo.staff_profiles.pic} OR an active teaching
     * credential in {@code dbo.staff_credentials} ({@code V041}).
     */
    public Section21fRequestView approveRequest(
            DataSource ds,
            long actorUserId,
            long requestId,
            long mentorUserId) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(
                ds,
                actorUserId,
                Section21fModels.PERM_SECTION_21F_MANAGE,
                "You are not authorized to approve Section 21f virtual course requests.");

        LocalDate today = LocalDate.now(clock);
        Instant now = clock.instant();

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            RequestTarget target = loadRequestTarget(jdbc, requestId);
            StudentMeta student = loadStudentMeta(jdbc, target.studentId());
            ensureStudentInManageScope(ds, actorUserId, permScope, student);

            if ("withdrawn".equalsIgnoreCase(target.status()) || "denied".equalsIgnoreCase(target.status())) {
                throw new IllegalStateException(
                        "Denied or withdrawn Section 21f requests cannot be approved without an ISD appeal.");
            }

            ensureCertificatedMentor(jdbc, mentorUserId, today);

            jdbc.sql("""
                    UPDATE dbo.section_21f_requests
                    SET status = N'approved',
                        mentor_user_id = ?,
                        denial_reason_code = NULL,
                        denial_written_notice_sent_on = NULL,
                        isd_appeal_rights_included = 0,
                        decided_by_user_id = ?,
                        decided_at = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(mentorUserId, actorUserId, Timestamp.from(now), requestId)
                    .update();

            return loadRequestById(jdbc, requestId);
        });
    }

    // ---- 3. Deny Request on 8 Statutory Grounds + Mandatory ISD Appeal Rights --------------------------

    /**
     * Denies a Section 21f request strictly on one of the 8 statutory grounds in
     * {@link #STATUTORY_DENIAL_REASONS} and requires written notice of Intermediate School District
     * (ISD) appeal rights per {@code MCL 388.1621f(5)}.
     */
    public Section21fRequestView denyRequest(
            DataSource ds,
            long actorUserId,
            long requestId,
            String denialReasonCode,
            LocalDate writtenNoticeSentOn,
            boolean isdAppealRightsIncluded) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(
                ds,
                actorUserId,
                Section21fModels.PERM_SECTION_21F_MANAGE,
                "You are not authorized to deny Section 21f virtual course requests.");

        String normalizedReason = normalizeStatutoryDenialReason(denialReasonCode);
        if (!isdAppealRightsIncluded) {
            throw new IllegalArgumentException(
                    "Written notice of ISD appeal rights is mandatory for every Section 21f denial under MCL 388.1621f(5).");
        }
        LocalDate noticeDate = writtenNoticeSentOn != null ? writtenNoticeSentOn : LocalDate.now(clock);
        Instant now = clock.instant();

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            RequestTarget target = loadRequestTarget(jdbc, requestId);
            StudentMeta student = loadStudentMeta(jdbc, target.studentId());
            ensureStudentInManageScope(ds, actorUserId, permScope, student);

            if ("withdrawn".equalsIgnoreCase(target.status())) {
                throw new IllegalStateException("Withdrawn Section 21f requests cannot be denied.");
            }

            jdbc.sql("""
                    UPDATE dbo.section_21f_requests
                    SET status = N'denied',
                        denial_reason_code = ?,
                        denial_written_notice_sent_on = ?,
                        isd_appeal_rights_included = 1,
                        decided_by_user_id = ?,
                        decided_at = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(
                            normalizedReason,
                            Date.valueOf(noticeDate),
                            actorUserId,
                            Timestamp.from(now),
                            requestId)
                    .update();

            return loadRequestById(jdbc, requestId);
        });
    }

    // ---- 4. Log 4-Week Count Day Two-Way Interaction ---------------------------------------------------

    /**
     * Records a Count Day Week 1-4 Wed-Tue two-way interaction (or 4-day scheduled break waiver)
     * with certificated mentor verification per Michigan Pupil Accounting Manual § 5-O-D.
     */
    public TwoWayInteractionView logTwoWayInteraction(DataSource ds, long actorUserId, LogTwiCmd cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        PermissionScope permScope = requireScope(
                ds,
                actorUserId,
                Section21fModels.PERM_VIRTUAL_TWI_LOG,
                "You are not authorized to log virtual two-way interactions.");

        if (cmd.countWeekNumber() < 1 || cmd.countWeekNumber() > COUNT_PERIOD_WEEKS) {
            throw new IllegalArgumentException("Count week number must be between 1 and 4.");
        }
        if (cmd.weekStartsOn() == null || cmd.weekEndsOn() == null) {
            throw new IllegalArgumentException("Week start and end dates are required.");
        }
        if (cmd.weekEndsOn().isBefore(cmd.weekStartsOn())) {
            throw new IllegalArgumentException("Week end date must be on or after the week start date.");
        }
        String channel = normalizeTwiChannel(cmd.channel());
        String summary = trimToNull(cmd.courseContentSummary(), 500);
        if (summary == null) {
            throw new IllegalArgumentException("Course content summary is required for two-way interaction logs.");
        }

        boolean effectiveBreakWaiver = cmd.fourDayBreakWaiver() || "break_waiver".equals(channel);
        Instant effectiveInteractionAt = cmd.interactionAt() != null ? cmd.interactionAt() : clock.instant();
        final Instant effectiveRespondedAt = (cmd.twoWayVerified()
                && cmd.studentRespondedAt() == null
                && !effectiveBreakWaiver)
                ? effectiveInteractionAt
                : cmd.studentRespondedAt();

        LocalDate today = LocalDate.now(clock);

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            StudentMeta student = loadStudentMeta(jdbc, cmd.studentId());
            ensureStudentInTwiScope(ds, jdbc, actorUserId, permScope, student);
            ensureCertificatedMentor(jdbc, cmd.mentorUserId(), today);

            if (cmd.section21fRequestId() != null) {
                RequestTarget req = loadRequestTarget(jdbc, cmd.section21fRequestId());
                if (req.studentId() != cmd.studentId()) {
                    throw new IllegalArgumentException("Section 21f request does not belong to the selected student.");
                }
            }
            if (cmd.sectionId() != null) {
                ensureSectionExists(jdbc, cmd.sectionId());
            }
            if (cmd.countDayAuditId() != null) {
                ensureCountDayAuditExists(jdbc, cmd.countDayAuditId());
            }

            long twiId = jdbc.sql("""
                    INSERT INTO dbo.virtual_two_way_interactions
                        (section_21f_request_id, student_id, section_id, count_day_audit_id,
                         count_week_number, week_starts_on, week_ends_on, mentor_user_id,
                         interaction_at, channel, two_way_verified, student_responded_at,
                         course_content_summary, is_four_day_break_waiver)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            nullableBigint(cmd.section21fRequestId()),
                            cmd.studentId(),
                            nullableBigint(cmd.sectionId()),
                            nullableBigint(cmd.countDayAuditId()),
                            cmd.countWeekNumber(),
                            Date.valueOf(cmd.weekStartsOn()),
                            Date.valueOf(cmd.weekEndsOn()),
                            cmd.mentorUserId(),
                            Timestamp.from(effectiveInteractionAt),
                            channel,
                            cmd.twoWayVerified(),
                            nullableTimestamp(effectiveRespondedAt),
                            summary,
                            effectiveBreakWaiver)
                    .query(Long.class)
                    .single();

            return loadInteractionById(jdbc, twiId);
        });
    }

    // ---- 5. Evaluate 4-Week Count Day Wed-Tue Compliance -----------------------------------------------

    /**
     * Evaluates Michigan Pupil Accounting Manual § 5-O-D 4-week Count Day Wed-Tue compliance for
     * {@code studentId} across {@code [countDate..+6]}, {@code [+7..+13]}, {@code [+14..+20]}, and
     * {@code [+21..+27]}. A week is satisfied when at least one row for that week has
     * {@code two_way_verified = 1} or {@code is_four_day_break_waiver = 1}.
     */
    public TwiComplianceSummary evaluateFourWeekTwiCompliance(
            DataSource ds,
            long studentId,
            LocalDate countDate) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(countDate, "countDate");
        JdbcClient jdbc = JdbcClient.create(ds);
        StudentMeta student = loadStudentMeta(jdbc, studentId);
        return evaluateComplianceForStudent(jdbc, student, countDate);
    }

    // ---- 6. Load Scoped Dashboard ----------------------------------------------------------------------

    public Section21fDashboard loadDashboard(DataSource ds, long actorUserId, Long schoolId) {
        return loadDashboard(ds, actorUserId, schoolId, null);
    }

    public Section21fDashboard loadDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            LocalDate countDateOverride) {
        Objects.requireNonNull(ds, "ds");

        PermissionScope manageScope = resolvePermissionScope(ds, actorUserId, Section21fModels.PERM_SECTION_21F_MANAGE);
        PermissionScope twiScope = resolvePermissionScope(ds, actorUserId, Section21fModels.PERM_VIRTUAL_TWI_LOG);
        boolean canManage = !manageScope.isNone();
        boolean canLogTwi = !twiScope.isNone();
        if (!canManage && !canLogTwi) {
            throw new AcademicsAccessDeniedException(
                    "You are not authorized to access Michigan Section 21f Virtual & Two-Way Interactions.");
        }

        PermissionScope combinedScope = mergeScopes(manageScope, twiScope);
        if (schoolId != null && !combinedScope.allowsSchool(schoolId)) {
            throw new AcademicsAccessDeniedException(
                    "You are not authorized to view Section 21f data for that school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock);

        List<SchoolOption> schools = loadSchools(jdbc, combinedScope);
        List<SchoolYearOption> schoolYears = loadSchoolYears(jdbc);
        List<CourseOption> courses = loadCourses(jdbc, combinedScope, schoolId);
        List<CertificatedMentorOption> mentors = loadCertificatedMentors(jdbc, today);
        List<CountDayAuditOption> audits = loadCountDayAudits(jdbc);
        LocalDate activeCountDate = resolveActiveCountDate(countDateOverride, audits, today);

        List<StudentOption> scopedStudents = loadScopedStudents(
                ds, jdbc, actorUserId, combinedScope, schoolId, today);
        Map<Long, StudentOption> studentById = new LinkedHashMap<>();
        for (StudentOption st : scopedStudents) {
            studentById.put(st.studentId(), st);
        }

        List<Section21fRequestView> requests = loadScopedRequests(
                ds, jdbc, actorUserId, combinedScope, schoolId);
        List<TwoWayInteractionView> recentInteractions = loadScopedInteractions(
                ds, jdbc, actorUserId, combinedScope, schoolId);

        int pendingCount = 0;
        int approvedOrEnrolledCount = 0;
        int deniedCount = 0;
        Set<Long> trackedStudentIds = new LinkedHashSet<>();

        for (Section21fRequestView req : requests) {
            String st = req.status() == null ? "" : req.status().toLowerCase(Locale.ROOT);
            switch (st) {
                case "requested", "appealed_isd" -> {
                    pendingCount++;
                    trackedStudentIds.add(req.studentId());
                }
                case "approved", "enrolled" -> {
                    approvedOrEnrolledCount++;
                    trackedStudentIds.add(req.studentId());
                }
                case "denied" -> deniedCount++;
                default -> {
                    // withdrawn rows do not require active TWI tracking
                }
            }
        }
        for (TwoWayInteractionView twi : recentInteractions) {
            trackedStudentIds.add(twi.studentId());
        }

        List<TwiComplianceSummary> summaries = new ArrayList<>();
        int compliantCount = 0;
        int nonCompliantCount = 0;
        for (Long sid : trackedStudentIds) {
            StudentOption opt = studentById.get(sid);
            StudentMeta meta = opt != null
                    ? new StudentMeta(opt.studentId(), opt.schoolId(), opt.schoolName(),
                            opt.displayName(), opt.localId(), opt.gradeLevel(), opt.birthDate())
                    : loadStudentMeta(jdbc, sid);
            TwiComplianceSummary summary = evaluateComplianceForStudent(jdbc, meta, activeCountDate);
            summaries.add(summary);
            if (summary.compliant()) {
                compliantCount++;
            } else {
                nonCompliantCount++;
            }
        }

        summaries.sort(Comparator
                .comparing(TwiComplianceSummary::compliant)
                .thenComparingInt(TwiComplianceSummary::completedWeeks)
                .thenComparing(TwiComplianceSummary::studentName, String.CASE_INSENSITIVE_ORDER)
                .thenComparingLong(TwiComplianceSummary::studentId));

        return new Section21fDashboard(
                schools,
                schoolYears,
                scopedStudents,
                courses,
                mentors,
                audits,
                activeCountDate,
                requests,
                recentInteractions,
                summaries,
                pendingCount,
                approvedOrEnrolledCount,
                deniedCount,
                compliantCount,
                nonCompliantCount,
                canManage,
                canLogTwi);
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private record PermissionScope(boolean districtWide, Set<Long> schoolIds) {
        boolean isNone() {
            return !districtWide && schoolIds.isEmpty();
        }

        boolean allowsSchool(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    private record StudentMeta(
            long id,
            long schoolId,
            String schoolName,
            String fullName,
            String localId,
            String gradeLevel,
            LocalDate birthDate) {}

    private record CourseMeta(long id, String courseCode, String title, String providerName) {}

    private record RequestTarget(long id, long studentId, String status) {}

    private record QualifyingTwiHit(
            int weekNumber,
            LocalDate weekStartsOn,
            LocalDate weekEndsOn,
            boolean twoWayVerified,
            boolean breakWaiver,
            String channel,
            Instant interactionAt,
            String mentorName) {}

    private TwiComplianceSummary evaluateComplianceForStudent(
            JdbcClient jdbc,
            StudentMeta student,
            LocalDate countDate) {
        LocalDate periodEnd = countDate.plusDays(27);

        List<QualifyingTwiHit> hits = jdbc.sql("""
                SELECT t.count_week_number,
                       t.week_starts_on,
                       t.week_ends_on,
                       t.two_way_verified,
                       t.is_four_day_break_waiver,
                       t.channel,
                       t.interaction_at,
                       u.display_name AS mentor_name
                FROM dbo.virtual_two_way_interactions AS t
                JOIN dbo.users AS u ON u.id = t.mentor_user_id
                WHERE t.student_id = ?
                  AND (t.two_way_verified = 1 OR t.is_four_day_break_waiver = 1)
                  AND t.week_starts_on <= ?
                  AND t.week_ends_on >= ?
                ORDER BY t.count_week_number ASC, t.two_way_verified DESC, t.interaction_at DESC, t.id DESC
                """)
                .params(student.id(), Date.valueOf(periodEnd), Date.valueOf(countDate))
                .query((rs, n) -> {
                    Timestamp iat = rs.getTimestamp("interaction_at");
                    return new QualifyingTwiHit(
                            rs.getInt("count_week_number"),
                            rs.getDate("week_starts_on").toLocalDate(),
                            rs.getDate("week_ends_on").toLocalDate(),
                            rs.getBoolean("two_way_verified"),
                            rs.getBoolean("is_four_day_break_waiver"),
                            rs.getString("channel"),
                            iat == null ? null : iat.toInstant(),
                            rs.getString("mentor_name"));
                })
                .list();

        Map<Integer, QualifyingTwiHit> byWeek = new HashMap<>();
        for (int week = 1; week <= COUNT_PERIOD_WEEKS; week++) {
            LocalDate weekStart = countDate.plusDays((long) (week - 1) * 7L);
            LocalDate weekEnd = weekStart.plusDays(6);
            for (QualifyingTwiHit hit : hits) {
                if (hit.weekNumber() == week
                        && !hit.weekStartsOn().isAfter(weekEnd)
                        && !hit.weekEndsOn().isBefore(weekStart)) {
                    byWeek.putIfAbsent(week, hit);
                    break;
                }
            }
        }

        List<TwiWeekStatus> weekStatuses = new ArrayList<>(COUNT_PERIOD_WEEKS);
        int completedWeeks = 0;
        for (int week = 1; week <= COUNT_PERIOD_WEEKS; week++) {
            LocalDate weekStart = countDate.plusDays((long) (week - 1) * 7L);
            LocalDate weekEnd = weekStart.plusDays(6);
            QualifyingTwiHit hit = byWeek.get(week);
            if (hit != null) {
                completedWeeks++;
                weekStatuses.add(new TwiWeekStatus(
                        week,
                        weekStart,
                        weekEnd,
                        true,
                        hit.breakWaiver(),
                        hit.channel(),
                        hit.interactionAt(),
                        hit.mentorName()));
            } else {
                weekStatuses.add(new TwiWeekStatus(
                        week,
                        weekStart,
                        weekEnd,
                        false,
                        false,
                        null,
                        null,
                        null));
            }
        }

        return new TwiComplianceSummary(
                student.id(),
                student.fullName(),
                student.localId(),
                student.gradeLevel(),
                student.schoolId(),
                student.schoolName(),
                countDate,
                completedWeeks,
                completedWeeks == COUNT_PERIOD_WEEKS,
                weekStatuses);
    }

    private void ensureCertificatedMentor(JdbcClient jdbc, long mentorUserId, LocalDate today) {
        if (mentorUserId <= 0) {
            throw new IllegalArgumentException("A certificated mentor user ID is required.");
        }
        record MentorCheckRow(
                String userStatus,
                String stateStaffId,
                String profilePic,
                String employmentStatus) {}

        MentorCheckRow mentor = jdbc.sql("""
                SELECT u.status AS user_status,
                       u.state_staff_id,
                       sp.pic AS profile_pic,
                       sp.employment_status
                FROM dbo.users AS u
                LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                WHERE u.id = ?
                """)
                .param(mentorUserId)
                .query((rs, n) -> new MentorCheckRow(
                        rs.getString("user_status"),
                        rs.getString("state_staff_id"),
                        rs.getString("profile_pic"),
                        rs.getString("employment_status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Selected mentor user was not found."));

        if (!"active".equalsIgnoreCase(mentor.userStatus())) {
            throw new IllegalArgumentException("Assigned mentor must be an active staff account.");
        }
        if (mentor.employmentStatus() != null
                && !"active".equalsIgnoreCase(mentor.employmentStatus())
                && !"contracted".equalsIgnoreCase(mentor.employmentStatus())) {
            throw new IllegalArgumentException("Assigned mentor must have active staff employment status.");
        }

        boolean hasPic = trimToNull(mentor.stateStaffId(), 32) != null
                || trimToNull(mentor.profilePic(), 16) != null;
        if (hasPic) {
            return;
        }

        long activeTeachingCredentials = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.staff_credentials
                WHERE user_id = ?
                  AND status COLLATE DATABASE_DEFAULT = N'active'
                  AND (expires_on IS NULL OR expires_on >= ?)
                  AND credential_type COLLATE DATABASE_DEFAULT IN (
                      N'standard_teaching',
                      N'professional_teaching',
                      N'advanced_professional',
                      N'interim',
                      N'daily_permit',
                      N'full_year_permit',
                      N'expert_in_residence'
                  )
                """)
                .params(mentorUserId, Date.valueOf(today))
                .query(Long.class)
                .single();

        if (activeTeachingCredentials <= 0) {
            throw new IllegalArgumentException(
                    "Assigned mentor must be an active certificated staff member with a Michigan PIC or active teaching credential.");
        }
    }

    private List<CertificatedMentorOption> loadCertificatedMentors(JdbcClient jdbc, LocalDate today) {
        return jdbc.sql("""
                SELECT u.id,
                       u.display_name,
                       u.email,
                       COALESCE(NULLIF(LTRIM(RTRIM(sp.pic COLLATE DATABASE_DEFAULT)), N''),
                                NULLIF(LTRIM(RTRIM(u.state_staff_id COLLATE DATABASE_DEFAULT)), N'')) AS pic,
                       cred.credential_type
                FROM dbo.users AS u
                LEFT JOIN dbo.staff_profiles AS sp ON sp.user_id = u.id
                OUTER APPLY (
                    SELECT TOP (1) sc.credential_type
                    FROM dbo.staff_credentials AS sc
                    WHERE sc.user_id = u.id
                      AND sc.status COLLATE DATABASE_DEFAULT = N'active'
                      AND (sc.expires_on IS NULL OR sc.expires_on >= ?)
                      AND sc.credential_type COLLATE DATABASE_DEFAULT IN (
                          N'standard_teaching',
                          N'professional_teaching',
                          N'advanced_professional',
                          N'interim',
                          N'daily_permit',
                          N'full_year_permit',
                          N'expert_in_residence'
                      )
                    ORDER BY CASE WHEN sc.expires_on IS NULL THEN 1 ELSE 0 END, sc.expires_on DESC, sc.id DESC
                ) AS cred
                WHERE u.status COLLATE DATABASE_DEFAULT = N'active'
                  AND (sp.employment_status IS NULL
                       OR sp.employment_status COLLATE DATABASE_DEFAULT IN (N'active', N'contracted'))
                  AND (
                      NULLIF(LTRIM(RTRIM(sp.pic COLLATE DATABASE_DEFAULT)), N'') IS NOT NULL
                      OR NULLIF(LTRIM(RTRIM(u.state_staff_id COLLATE DATABASE_DEFAULT)), N'') IS NOT NULL
                      OR cred.credential_type IS NOT NULL
                  )
                ORDER BY u.display_name ASC, u.id ASC
                """)
                .param(Date.valueOf(today))
                .query((rs, n) -> {
                    String pic = trimToNull(rs.getString("pic"), 32);
                    String credType = trimToNull(rs.getString("credential_type"), 32);
                    String summary = formatMentorCredentialSummary(pic, credType);
                    return new CertificatedMentorOption(
                            rs.getLong("id"),
                            rs.getString("display_name"),
                            rs.getString("email"),
                            pic,
                            summary);
                })
                .list();
    }

    private List<StudentOption> loadScopedStudents(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            PermissionScope permScope,
            Long schoolId,
            LocalDate today) {
        ScopeFilter viewFilter = studentScopeService.viewFilter(ds, actorUserId);

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (500)
                       s.id,
                       s.school_id,
                       sc.name AS school_name,
                       s.first_name,
                       s.last_name,
                       s.preferred_first_name,
                       s.sis_id,
                       COALESCE(s.grade_level, N'') AS grade_level,
                       s.birth_date
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.merged_into_student_id IS NULL
                  AND s.status COLLATE DATABASE_DEFAULT = N'active'
                """);
        List<Object> params = new ArrayList<>();
        appendStudentAccessClause(sql, viewFilter, actorUserId, params);
        if (!permScope.districtWide()) {
            appendInClause(sql, " AND s.school_id", permScope.schoolIds(), params);
        }
        if (schoolId != null) {
            sql.append(" AND s.school_id = ?");
            params.add(schoolId);
        }
        sql.append(" ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    LocalDate birthDate = dob == null ? null : dob.toLocalDate();
                    String preferred = trimToNull(rs.getString("preferred_first_name"), 100);
                    String first = preferred != null ? preferred : rs.getString("first_name");
                    String last = rs.getString("last_name");
                    String display = (last != null ? last.strip() : "") + ", " + (first != null ? first.strip() : "");
                    return new StudentOption(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            display,
                            rs.getString("sis_id"),
                            rs.getString("grade_level"),
                            birthDate,
                            isAdultStudent(birthDate, today));
                })
                .list();
    }

    private List<Section21fRequestView> loadScopedRequests(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            PermissionScope permScope,
            Long schoolId) {
        ScopeFilter viewFilter = studentScopeService.viewFilter(ds, actorUserId);

        StringBuilder sql = new StringBuilder(REQUEST_SELECT_SQL);
        sql.append(" WHERE s.merged_into_student_id IS NULL");
        List<Object> params = new ArrayList<>();
        appendStudentAccessClause(sql, viewFilter, actorUserId, params);
        if (!permScope.districtWide()) {
            appendInClause(sql, " AND s.school_id", permScope.schoolIds(), params);
        }
        if (schoolId != null) {
            sql.append(" AND s.school_id = ?");
            params.add(schoolId);
        }
        sql.append(" ORDER BY sy.starts_on DESC, r.created_at DESC, r.id DESC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapRequestView(rs))
                .list();
    }

    private List<TwoWayInteractionView> loadScopedInteractions(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            PermissionScope permScope,
            Long schoolId) {
        ScopeFilter viewFilter = studentScopeService.viewFilter(ds, actorUserId);

        StringBuilder sql = new StringBuilder(INTERACTION_SELECT_SQL);
        sql.append(" WHERE s.merged_into_student_id IS NULL");
        List<Object> params = new ArrayList<>();
        appendStudentAccessClause(sql, viewFilter, actorUserId, params);
        if (!permScope.districtWide()) {
            appendInClause(sql, " AND s.school_id", permScope.schoolIds(), params);
        }
        if (schoolId != null) {
            sql.append(" AND s.school_id = ?");
            params.add(schoolId);
        }
        sql.append(" ORDER BY t.interaction_at DESC, t.id DESC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapInteractionView(rs))
                .list();
    }

    private void appendStudentAccessClause(
            StringBuilder sql,
            ScopeFilter viewFilter,
            long actorUserId,
            List<Object> params) {
        if (viewFilter.isUnrestricted()) {
            return;
        }
        if (viewFilter.isNone()) {
            sql.append("""
                     AND EXISTS (
                        SELECT 1 FROM dbo.section_21f_requests AS mr
                        WHERE mr.student_id = s.id
                          AND mr.mentor_user_id = ?
                          AND mr.status COLLATE DATABASE_DEFAULT NOT IN (N'denied', N'withdrawn')
                    )
                    """);
            params.add(actorUserId);
            return;
        }
        sql.append(" AND ((").append(viewFilter.sql()).append(") OR EXISTS (")
                .append("SELECT 1 FROM dbo.section_21f_requests AS mr ")
                .append("WHERE mr.student_id = s.id AND mr.mentor_user_id = ? ")
                .append("AND mr.status COLLATE DATABASE_DEFAULT NOT IN (N'denied', N'withdrawn')))");
        params.addAll(viewFilter.params());
        params.add(actorUserId);
    }

    private void ensureStudentInManageScope(
            DataSource ds,
            long actorUserId,
            PermissionScope permScope,
            StudentMeta student) {
        if (!permScope.allowsSchool(student.schoolId())
                || !studentScopeService.canView(ds, actorUserId, student.id())) {
            throw new AcademicsAccessDeniedException(
                    "You are not authorized to manage Section 21f requests for that student.");
        }
    }

    private void ensureStudentInTwiScope(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            PermissionScope permScope,
            StudentMeta student) {
        if (!permScope.allowsSchool(student.schoolId())) {
            throw new AcademicsAccessDeniedException(
                    "You are not authorized to log virtual two-way interactions for that school.");
        }
        if (studentScopeService.canView(ds, actorUserId, student.id())) {
            return;
        }
        long mentoredCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.section_21f_requests
                WHERE student_id = ?
                  AND mentor_user_id = ?
                  AND status COLLATE DATABASE_DEFAULT NOT IN (N'denied', N'withdrawn')
                """)
                .params(student.id(), actorUserId)
                .query(Long.class)
                .single();
        if (mentoredCount <= 0) {
            throw new AcademicsAccessDeniedException(
                    "You are not authorized to log virtual two-way interactions for that student.");
        }
    }

    private Section21fRequestView loadRequestById(JdbcClient jdbc, long requestId) {
        return jdbc.sql(REQUEST_SELECT_SQL + " WHERE r.id = ?")
                .param(requestId)
                .query((rs, n) -> mapRequestView(rs))
                .single();
    }

    private TwoWayInteractionView loadInteractionById(JdbcClient jdbc, long twiId) {
        return jdbc.sql(INTERACTION_SELECT_SQL + " WHERE t.id = ?")
                .param(twiId)
                .query((rs, n) -> mapInteractionView(rs))
                .single();
    }

    private StudentMeta loadStudentMeta(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT s.id,
                       s.school_id,
                       sc.name AS school_name,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       COALESCE(s.grade_level, N'') AS grade_level,
                       s.birth_date
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.id = ?
                  AND s.merged_into_student_id IS NULL
                """)
                .param(studentId)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    return new StudentMeta(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            formatFullName(rs.getString("first_name"), rs.getString("last_name")),
                            rs.getString("sis_id"),
                            rs.getString("grade_level"),
                            dob == null ? null : dob.toLocalDate());
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found."));
    }

    private CourseMeta loadCourseMeta(JdbcClient jdbc, long courseId) {
        return jdbc.sql("""
                SELECT id, course_code, title, provider_name
                FROM dbo.courses
                WHERE id = ?
                """)
                .param(courseId)
                .query((rs, n) -> new CourseMeta(
                        rs.getLong("id"),
                        rs.getString("course_code"),
                        rs.getString("title"),
                        rs.getString("provider_name")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Course not found."));
    }

    private RequestTarget loadRequestTarget(JdbcClient jdbc, long requestId) {
        return jdbc.sql("""
                SELECT id, student_id, status
                FROM dbo.section_21f_requests
                WHERE id = ?
                """)
                .param(requestId)
                .query((rs, n) -> new RequestTarget(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getString("status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Section 21f request not found."));
    }

    private List<SchoolOption> loadSchools(JdbcClient jdbc, PermissionScope scope) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, COALESCE(state_school_code, N'') AS code, name
                FROM dbo.schools
                WHERE active = 1
                """);
        List<Object> params = new ArrayList<>();
        if (!scope.districtWide()) {
            appendInClause(sql, " AND id", scope.schoolIds(), params);
        }
        sql.append(" ORDER BY name, id");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("code"), rs.getString("name")))
                .list();
    }

    private List<SchoolYearOption> loadSchoolYears(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT id, name, starts_on, ends_on, is_current
                FROM dbo.school_years
                ORDER BY starts_on DESC, id DESC
                """)
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate(),
                        rs.getBoolean("is_current")))
                .list();
    }

    private List<CourseOption> loadCourses(JdbcClient jdbc, PermissionScope scope, Long schoolId) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, course_code, title, delivery_mode, provider_name
                FROM dbo.courses
                WHERE active = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolId != null) {
            sql.append(" AND (school_id IS NULL OR school_id = ?)");
            params.add(schoolId);
        } else if (!scope.districtWide()) {
            sql.append(" AND (school_id IS NULL");
            if (!scope.schoolIds().isEmpty()) {
                sql.append(" OR school_id IN (");
                boolean first = true;
                for (Long sid : scope.schoolIds()) {
                    if (!first) {
                        sql.append(", ");
                    }
                    sql.append("?");
                    params.add(sid);
                    first = false;
                }
                sql.append(")");
            }
            sql.append(")");
        }
        sql.append(" ORDER BY CASE WHEN delivery_mode COLLATE DATABASE_DEFAULT = N'section_21f_virtual' THEN 0 ELSE 1 END, course_code ASC, id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new CourseOption(
                        rs.getLong("id"),
                        rs.getString("course_code"),
                        rs.getString("title"),
                        rs.getString("delivery_mode"),
                        rs.getString("provider_name")))
                .list();
    }

    private List<CountDayAuditOption> loadCountDayAudits(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT id, school_year_id, cycle_kind, count_date, status
                FROM dbo.count_day_audits
                ORDER BY count_date DESC, id DESC
                """)
                .query((rs, n) -> new CountDayAuditOption(
                        rs.getLong("id"),
                        rs.getLong("school_year_id"),
                        rs.getString("cycle_kind"),
                        rs.getDate("count_date").toLocalDate(),
                        rs.getString("status")))
                .list();
    }

    private PermissionScope resolvePermissionScope(DataSource ds, long actorUserId, String permissionKey) {
        if (actorUserId <= 0) {
            return new PermissionScope(false, Set.of());
        }
        List<Long> schoolIds = JdbcClient.create(ds).sql("""
                SELECT ura.school_id
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.users AS u ON u.id = ura.user_id
                JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status COLLATE DATABASE_DEFAULT = N'active'
                  AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                """)
                .params(actorUserId, permissionKey)
                .query((rs, n) -> {
                    long sid = rs.getLong("school_id");
                    return rs.wasNull() ? null : sid;
                })
                .list();

        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        for (Long sid : schoolIds) {
            if (sid == null) {
                districtWide = true;
            } else {
                schools.add(sid);
            }
        }
        return new PermissionScope(districtWide, Set.copyOf(schools));
    }

    private PermissionScope requireScope(DataSource ds, long actorUserId, String permissionKey, String message) {
        PermissionScope scope = resolvePermissionScope(ds, actorUserId, permissionKey);
        if (scope.isNone()) {
            throw new AcademicsAccessDeniedException(message);
        }
        return scope;
    }

    private static PermissionScope mergeScopes(PermissionScope a, PermissionScope b) {
        if (a.districtWide() || b.districtWide()) {
            return new PermissionScope(true, Set.of());
        }
        Set<Long> merged = new LinkedHashSet<>(a.schoolIds());
        merged.addAll(b.schoolIds());
        return new PermissionScope(false, Set.copyOf(merged));
    }

    private <T> T runAuditedTransaction(DataSource ds, long actorUserId, Function<JdbcClient, T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(JdbcClient.create(ds)));
            } catch (SQLException e) {
                throw new IllegalStateException("Audited Section 21f transaction failed.", e);
            }
        });
    }

    private static void ensureSchoolYearExists(JdbcClient jdbc, long schoolYearId) {
        long count = jdbc.sql("SELECT COUNT(*) FROM dbo.school_years WHERE id = ?")
                .param(schoolYearId)
                .query(Long.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException("School year not found.");
        }
    }

    private static void ensureGuardianExists(JdbcClient jdbc, long guardianId) {
        long count = jdbc.sql("SELECT COUNT(*) FROM dbo.guardians WHERE id = ?")
                .param(guardianId)
                .query(Long.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException("Consenting guardian not found.");
        }
    }

    private static void ensureSectionExists(JdbcClient jdbc, long sectionId) {
        long count = jdbc.sql("SELECT COUNT(*) FROM dbo.sections WHERE id = ?")
                .param(sectionId)
                .query(Long.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException("Section not found.");
        }
    }

    private static void ensureCountDayAuditExists(JdbcClient jdbc, long auditId) {
        long count = jdbc.sql("SELECT COUNT(*) FROM dbo.count_day_audits WHERE id = ?")
                .param(auditId)
                .query(Long.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException("Count Day audit not found.");
        }
    }

    private static boolean isAdultStudent(LocalDate birthDate, LocalDate asOfDate) {
        return birthDate != null && !birthDate.plusYears(ADULT_AGE_YEARS).isAfter(asOfDate);
    }

    private static String normalizeStatutoryDenialReason(String raw) {
        String clean = trimToNull(raw, 48);
        if (clean == null) {
            throw new IllegalArgumentException(
                    "A Michigan statutory denial reason under MCL 388.1621f(5) is required.");
        }
        String norm = clean.toLowerCase(Locale.ROOT);
        if (!STATUTORY_DENIAL_REASONS.containsKey(norm)) {
            throw new IllegalArgumentException(
                    "Denial reason '" + clean + "' is not one of the 8 statutory grounds under MCL 388.1621f(5).");
        }
        return norm;
    }

    private static String normalizeTwiChannel(String raw) {
        String clean = trimToNull(raw, 32);
        if (clean == null) {
            throw new IllegalArgumentException("Interaction channel is required.");
        }
        String norm = clean.toLowerCase(Locale.ROOT);
        if (!TWI_CHANNELS.containsKey(norm)) {
            throw new IllegalArgumentException("Unsupported two-way interaction channel: " + clean);
        }
        return norm;
    }

    private static LocalDate resolveActiveCountDate(
            LocalDate overrideDate,
            List<CountDayAuditOption> audits,
            LocalDate today) {
        if (overrideDate != null) {
            return overrideDate;
        }
        if (audits != null && !audits.isEmpty()) {
            return audits.getFirst().countDate();
        }
        LocalDate fallCount = LocalDate.of(today.getYear(), Month.OCTOBER, 1)
                .with(TemporalAdjusters.firstInMonth(DayOfWeek.WEDNESDAY));
        LocalDate springCount = LocalDate.of(today.getYear(), Month.FEBRUARY, 1)
                .with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.WEDNESDAY));
        if (!today.isBefore(fallCount)) {
            return fallCount;
        }
        if (!today.isBefore(springCount)) {
            return springCount;
        }
        return LocalDate.of(today.getYear() - 1, Month.OCTOBER, 1)
                .with(TemporalAdjusters.firstInMonth(DayOfWeek.WEDNESDAY));
    }

    private static String formatMentorCredentialSummary(String pic, String credentialType) {
        List<String> parts = new ArrayList<>(2);
        if (pic != null) {
            parts.add("PIC " + pic);
        }
        if (credentialType != null) {
            parts.add(formatCredentialTypeLabel(credentialType));
        }
        return parts.isEmpty() ? "Certificated Staff" : String.join(" · ", parts);
    }

    private static String formatCredentialTypeLabel(String type) {
        if (type == null || type.isBlank()) {
            return "";
        }
        return switch (type.strip().toLowerCase(Locale.ROOT)) {
            case "standard_teaching" -> "Standard Teaching";
            case "professional_teaching" -> "Professional Teaching";
            case "advanced_professional" -> "Advanced Professional";
            case "interim" -> "Interim Teaching";
            case "daily_permit" -> "Daily Permit";
            case "full_year_permit" -> "Full-Year Permit";
            case "expert_in_residence" -> "Expert in Residence";
            default -> TEACHING_CREDENTIAL_TYPES.contains(type) ? type : type.replace('_', ' ');
        };
    }

    private static Section21fRequestView mapRequestView(ResultSet rs) throws SQLException {
        long consentGuardian = rs.getLong("parent_consent_by_guardian_id");
        Long consentGuardianId = rs.wasNull() ? null : consentGuardian;
        Timestamp consentAtTs = rs.getTimestamp("parent_consent_at");

        long mentor = rs.getLong("mentor_user_id");
        Long mentorUserId = rs.wasNull() ? null : mentor;

        String denialCode = rs.getString("denial_reason_code");
        String denialLabel = denialCode == null ? null : STATUTORY_DENIAL_REASONS.getOrDefault(denialCode, denialCode);
        Date noticeSent = rs.getDate("denial_written_notice_sent_on");

        long decider = rs.getLong("decided_by_user_id");
        Long decidedByUserId = rs.wasNull() ? null : decider;
        Timestamp decidedAtTs = rs.getTimestamp("decided_at");
        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp updatedTs = rs.getTimestamp("updated_at");

        return new Section21fRequestView(
                rs.getLong("id"),
                rs.getLong("student_id"),
                formatFullName(rs.getString("student_first_name"), rs.getString("student_last_name")),
                rs.getString("sis_id"),
                rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                rs.getString("term_code"),
                rs.getLong("course_id"),
                rs.getString("course_code"),
                rs.getString("course_title"),
                rs.getString("provider_name"),
                rs.getBoolean("parent_consent_given"),
                consentGuardianId,
                formatNullableFullName(rs.getString("guardian_first_name"), rs.getString("guardian_last_name")),
                consentAtTs == null ? null : consentAtTs.toInstant(),
                mentorUserId,
                rs.getString("mentor_name"),
                rs.getString("mentor_pic"),
                rs.getBoolean("exceeds_two_course_cap"),
                rs.getBoolean("edp_aligned"),
                rs.getString("status"),
                denialCode,
                denialLabel,
                noticeSent == null ? null : noticeSent.toLocalDate(),
                rs.getBoolean("isd_appeal_rights_included"),
                decidedByUserId,
                rs.getString("decided_by_name"),
                decidedAtTs == null ? null : decidedAtTs.toInstant(),
                rs.getString("notes"),
                createdTs == null ? Instant.EPOCH : createdTs.toInstant(),
                updatedTs == null ? Instant.EPOCH : updatedTs.toInstant());
    }

    private static TwoWayInteractionView mapInteractionView(ResultSet rs) throws SQLException {
        long reqIdVal = rs.getLong("section_21f_request_id");
        Long reqId = rs.wasNull() ? null : reqIdVal;
        long secIdVal = rs.getLong("section_id");
        Long secId = rs.wasNull() ? null : secIdVal;
        long auditIdVal = rs.getLong("count_day_audit_id");
        Long auditId = rs.wasNull() ? null : auditIdVal;

        Timestamp interactionTs = rs.getTimestamp("interaction_at");
        Timestamp respondedTs = rs.getTimestamp("student_responded_at");
        Timestamp createdTs = rs.getTimestamp("created_at");

        return new TwoWayInteractionView(
                rs.getLong("id"),
                reqId,
                rs.getLong("student_id"),
                formatFullName(rs.getString("student_first_name"), rs.getString("student_last_name")),
                rs.getString("sis_id"),
                rs.getLong("school_id"),
                secId,
                auditId,
                rs.getInt("count_week_number"),
                rs.getDate("week_starts_on").toLocalDate(),
                rs.getDate("week_ends_on").toLocalDate(),
                rs.getLong("mentor_user_id"),
                rs.getString("mentor_name"),
                rs.getString("mentor_pic"),
                interactionTs == null ? Instant.EPOCH : interactionTs.toInstant(),
                rs.getString("channel"),
                rs.getBoolean("two_way_verified"),
                respondedTs == null ? null : respondedTs.toInstant(),
                rs.getString("course_content_summary"),
                rs.getBoolean("is_four_day_break_waiver"),
                createdTs == null ? Instant.EPOCH : createdTs.toInstant());
    }

    private static String formatFullName(String first, String last) {
        String f = first == null ? "" : first.strip();
        String l = last == null ? "" : last.strip();
        if (f.isEmpty()) {
            return l;
        }
        if (l.isEmpty()) {
            return f;
        }
        return f + " " + l;
    }

    private static String formatNullableFullName(String first, String last) {
        String combined = formatFullName(first, last);
        return combined.isEmpty() ? null : combined;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static Object nullableBigint(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableTimestamp(Instant value) {
        return value == null ? new SqlParameterValue(Types.TIMESTAMP, null) : Timestamp.from(value);
    }

    private static void appendInClause(StringBuilder sql, String prefix, Set<Long> ids, List<Object> params) {
        if (ids == null || ids.isEmpty()) {
            sql.append(" AND 1 = 0");
            return;
        }
        sql.append(prefix).append(" IN (");
        boolean first = true;
        for (Long id : ids) {
            if (!first) {
                sql.append(", ");
            }
            sql.append("?");
            params.add(id);
            first = false;
        }
        sql.append(")");
    }

    private static final String REQUEST_SELECT_SQL = """
            SELECT r.id,
                   r.student_id,
                   s.first_name AS student_first_name,
                   s.last_name AS student_last_name,
                   s.sis_id,
                   COALESCE(s.grade_level, N'') AS grade_level,
                   s.school_id,
                   sc.name AS school_name,
                   r.school_year_id,
                   sy.name AS school_year_name,
                   r.term_code,
                   r.course_id,
                   c.course_code,
                   c.title AS course_title,
                   r.provider_name,
                   r.parent_consent_given,
                   r.parent_consent_by_guardian_id,
                   g.first_name AS guardian_first_name,
                   g.last_name AS guardian_last_name,
                   r.parent_consent_at,
                   r.mentor_user_id,
                   mu.display_name AS mentor_name,
                   COALESCE(NULLIF(LTRIM(RTRIM(msp.pic COLLATE DATABASE_DEFAULT)), N''),
                            NULLIF(LTRIM(RTRIM(mu.state_staff_id COLLATE DATABASE_DEFAULT)), N'')) AS mentor_pic,
                   r.exceeds_two_course_cap,
                   r.edp_aligned,
                   r.status,
                   r.denial_reason_code,
                   r.denial_written_notice_sent_on,
                   r.isd_appeal_rights_included,
                   r.decided_by_user_id,
                   du.display_name AS decided_by_name,
                   r.decided_at,
                   r.notes,
                   r.created_at,
                   r.updated_at
            FROM dbo.section_21f_requests AS r
            JOIN dbo.students AS s ON s.id = r.student_id
            JOIN dbo.schools AS sc ON sc.id = s.school_id
            JOIN dbo.school_years AS sy ON sy.id = r.school_year_id
            JOIN dbo.courses AS c ON c.id = r.course_id
            LEFT JOIN dbo.guardians AS g ON g.id = r.parent_consent_by_guardian_id
            LEFT JOIN dbo.users AS mu ON mu.id = r.mentor_user_id
            LEFT JOIN dbo.staff_profiles AS msp ON msp.user_id = r.mentor_user_id
            LEFT JOIN dbo.users AS du ON du.id = r.decided_by_user_id
            """;

    private static final String INTERACTION_SELECT_SQL = """
            SELECT TOP (250)
                   t.id,
                   t.section_21f_request_id,
                   t.student_id,
                   s.first_name AS student_first_name,
                   s.last_name AS student_last_name,
                   s.sis_id,
                   s.school_id,
                   t.section_id,
                   t.count_day_audit_id,
                   t.count_week_number,
                   t.week_starts_on,
                   t.week_ends_on,
                   t.mentor_user_id,
                   mu.display_name AS mentor_name,
                   COALESCE(NULLIF(LTRIM(RTRIM(msp.pic COLLATE DATABASE_DEFAULT)), N''),
                            NULLIF(LTRIM(RTRIM(mu.state_staff_id COLLATE DATABASE_DEFAULT)), N'')) AS mentor_pic,
                   t.interaction_at,
                   t.channel,
                   t.two_way_verified,
                   t.student_responded_at,
                   t.course_content_summary,
                   t.is_four_day_break_waiver,
                   t.created_at
            FROM dbo.virtual_two_way_interactions AS t
            JOIN dbo.students AS s ON s.id = t.student_id
            JOIN dbo.users AS mu ON mu.id = t.mentor_user_id
            LEFT JOIN dbo.staff_profiles AS msp ON msp.user_id = t.mentor_user_id
            """;
}
