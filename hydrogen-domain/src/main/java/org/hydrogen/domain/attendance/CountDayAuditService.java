package org.hydrogen.domain.attendance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Month;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.documents.CountDayAuditBinderDocument;
import org.hydrogen.documents.CountDayAuditBinderDocument.AbsenceReturnRow;
import org.hydrogen.documents.CountDayAuditBinderDocument.AlphaRow;
import org.hydrogen.documents.CountDayAuditBinderDocument.AttestationRow;
import org.hydrogen.documents.CountDayAuditBinderDocument.MasterTeacherRow;
import org.hydrogen.documents.CountDayAuditBinderRenderer;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayAccessDeniedException;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayAuditSummary;
import org.hydrogen.domain.attendance.CountDayAuditModels.CountDayWorkbenchSnapshot;
import org.hydrogen.domain.attendance.CountDayAuditModels.FrozenSectionMark;
import org.hydrogen.domain.attendance.CountDayAuditModels.StudentDeterminationView;
import org.hydrogen.domain.attendance.CountDayAuditModels.StudentSectionDeterminationView;
import org.hydrogen.domain.attendance.CountDayAuditModels.TeacherAttestationView;
import org.hydrogen.domain.attendance.CountDayAuditModels.TeacherPendingAttestation;
import org.hydrogen.domain.attendance.CountDayAuditModels.UpdateDeterminationRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Domain service for the Michigan Pupil Accounting Count Day Audit Workbench, Electronic Teacher
 * Attendance Attestation, and ISD Audit Binder PDF generation ({@code V054}).
 *
 * <p><b>Privacy &amp; Audit Invariants:</b>
 * <ul>
 *   <li>All mutations run inside {@link AttendanceDb#auditedInTransaction} so {@code dbo.record_changes}
 *       triggers capture {@code SESSION_CONTEXT(N'sis_actor_user_id')}.</li>
 *   <li>Electronic teacher attestations store ONLY SHA-256 hashes of client IP and User-Agent plus a
 *       canonical SHA-256 digest of the frozen Count Day section marks.</li>
 *   <li>ISD Audit Binder generation reads strictly operational pupil-accounting tables — zero Tier-3
 *       clinical, health, counseling, or housing-stability records are ever queried.</li>
 * </ul>
 */
@Service
public class CountDayAuditService {

    private static final ZoneId DEFAULT_ZONE = AttendanceSettings.DEFAULT_ZONE;
    private static final BigDecimal ZERO_FTE = new BigDecimal("0.0000");
    private static final BigDecimal ONE_FTE = new BigDecimal("1.0000");

    private static final Set<String> VALID_CYCLE_KINDS = Set.of("fall_october", "spring_february");
    private static final Set<String> VALID_AUDIT_STATUSES = Set.of(
            "present_on_count_day",
            "excused_30_day_returned",
            "unexcused_10_day_returned",
            "suspended_45_day_returned",
            "pending_10_day_return",
            "pending_30_day_return",
            "pending_45_day_return",
            "ineligible",
            "fte_split_review");
    // Michigan PAM § 1: non-student PD days (pd_counted) are strictly excluded from the 10-school-day return period.
    private static final Set<String> INSTRUCTIONAL_DAY_TYPES = Set.of(
            "instructional", "half_day", "count_day", "delayed_start", "early_release_weather");

    private final CountDayAuditBinderRenderer binderRenderer;
    private final Clock clock;

    public CountDayAuditService() {
        this(new CountDayAuditBinderRenderer(), Clock.system(DEFAULT_ZONE));
    }

    CountDayAuditService(CountDayAuditBinderRenderer binderRenderer, Clock clock) {
        this.binderRenderer = Objects.requireNonNull(binderRenderer, "binderRenderer");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- Permission Checks ------------------------------------------------------------------------------

    public boolean hasAuditAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return hasAnyPermission(ds, actorUserId,
                CountDayAuditModels.PERM_COUNT_DAY_AUDIT,
                CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
    }

    public boolean hasCertifyAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return hasAnyPermission(ds, actorUserId, CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
    }

    public boolean hasAttestAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return hasAnyPermission(ds, actorUserId,
                CountDayAuditModels.PERM_COUNT_DAY_ATTEST,
                CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
    }

    // ---- Workbench & Audit Lifecycle --------------------------------------------------------------------

    public CountDayWorkbenchSnapshot loadWorkbench(
            DataSource ds,
            long actorUserId,
            Long auditId,
            String statusFilter,
            Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = resolveScope(ds, actorUserId,
                CountDayAuditModels.PERM_COUNT_DAY_AUDIT,
                CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
        if (scope.isNone()) {
            throw new CountDayAccessDeniedException("You are not authorized to access the Count Day audit workbench.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearInfo currentYear = resolveCurrentSchoolYear(jdbc, null);
        boolean canCertify = hasCertifyAccess(ds, actorUserId);

        List<CountDayAuditSummary> audits = loadAuditSummaries(jdbc, scope);
        CountDayAuditSummary selected = null;
        if (auditId != null) {
            for (CountDayAuditSummary summary : audits) {
                if (summary.id() == auditId) {
                    selected = summary;
                    break;
                }
            }
        }
        if (selected == null && !audits.isEmpty()) {
            selected = audits.getFirst();
        }

        if (selected == null) {
            return new CountDayWorkbenchSnapshot(
                    currentYear.id(),
                    currentYear.name(),
                    canCertify,
                    audits,
                    null,
                    List.of(),
                    List.of());
        }

        String normalizedStatus = normalizeStatusFilter(statusFilter);
        List<StudentDeterminationView> determinations =
                loadDeterminations(jdbc, selected.id(), normalizedStatus, schoolIdFilter, scope);
        List<TeacherAttestationView> attestations =
                loadAttestationsForAudit(jdbc, selected.id(), selected.schoolYearId(), selected.countDate(), schoolIdFilter, scope);

        return new CountDayWorkbenchSnapshot(
                currentYear.id(),
                currentYear.name(),
                canCertify,
                audits,
                selected,
                determinations,
                attestations);
    }

    public CountDayAuditSummary createOrRefreshAudit(
            DataSource ds,
            long actorUserId,
            String cycleKind,
            LocalDate countDate) {
        return createOrRefreshAudit(ds, actorUserId, cycleKind, countDate, null);
    }

    public CountDayAuditSummary createOrRefreshAudit(
            DataSource ds,
            long actorUserId,
            String cycleKind,
            LocalDate countDate,
            String alternateDateReason) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = resolveScope(ds, actorUserId,
                CountDayAuditModels.PERM_COUNT_DAY_AUDIT,
                CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
        if (scope.isNone()) {
            throw new CountDayAccessDeniedException("You are not authorized to create or refresh Count Day audits.");
        }
        if (countDate == null) {
            throw new IllegalArgumentException("countDate is required.");
        }

        String normalizedCycle = normalizeCycleKind(cycleKind);
        boolean statutoryDateVerified = isStatutoryCountDate(normalizedCycle, countDate);
        String cleanedAltReason = truncate(AttendanceDb.clean(alternateDateReason), 300);

        JdbcClient readJdbc = JdbcClient.create(ds);
        SchoolYearInfo schoolYear = resolveCurrentSchoolYear(readJdbc, countDate);

        // Preload read-only data needed for 10-school-day, 30-calendar-day, 45-calendar-day suspended,
        // prior-attendance, and secondary per-section FTE proration calculations.
        CalendarIndex calendarIndex = loadCalendarIndex(readJdbc, schoolYear.id(), countDate);
        List<ActiveEnrollmentRow> activeEnrollments = loadActiveEnrollments(readJdbc, schoolYear.id(), countDate);
        LocalDate thirtyDayDeadline = countDate.plusDays(30);
        LocalDate fortyFiveDayDeadline = countDate.plusDays(45);

        CountDayAttendanceIndex countDayAttendance = loadCountDayAttendance(readJdbc, countDate);
        Set<Long> suspendedByDiscipline = loadSuspendedStudentIdsOnCountDay(readJdbc, countDate);
        PriorAttendanceIndex priorAttendance = loadPriorAttendance(readJdbc, schoolYear.startsOn(), countDate);
        ReturnAttendanceIndex returnAttendance = loadEarliestReturnDates(readJdbc, countDate, fortyFiveDayDeadline);
        Map<Long, List<Long>> scheduledSectionsByStudent = loadActiveScheduledSections(readJdbc, schoolYear.id(), countDate);

        LocalDate today = LocalDate.now(clock);
        LocalDate asOf = today.isBefore(countDate) ? countDate : today;

        Map<Long, LocalDate> tenDayDeadlinesBySchool = new HashMap<>();
        List<ComputedDetermination> computed = new ArrayList<>(activeEnrollments.size());
        List<ComputedSectionDetermination> computedSections = new ArrayList<>();
        for (ActiveEnrollmentRow enrollment : activeEnrollments) {
            LocalDate tenDayDeadline = tenDayDeadlinesBySchool.computeIfAbsent(
                    enrollment.schoolId(), sid -> computeTenDayDeadline(calendarIndex, sid, countDate));
            List<Long> sections = scheduledSectionsByStudent.getOrDefault(enrollment.studentId(), List.of());
            ComputedStudentResult result = computeStudentDetermination(
                    enrollment,
                    sections,
                    countDayAttendance,
                    suspendedByDiscipline.contains(enrollment.studentId()),
                    priorAttendance,
                    returnAttendance,
                    calendarIndex,
                    tenDayDeadline,
                    thirtyDayDeadline,
                    fortyFiveDayDeadline,
                    asOf);
            computed.add(result.determination());
            computedSections.addAll(result.sectionDeterminations());
        }

        long auditId = AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            long id = upsertAuditHeader(
                    conn,
                    schoolYear.id(),
                    normalizedCycle,
                    countDate,
                    fortyFiveDayDeadline,
                    statutoryDateVerified,
                    cleanedAltReason,
                    actorUserId);
            upsertDeterminations(conn, id, actorUserId, computed);
            upsertSectionDeterminations(conn, id, computedSections);
            recomputeAuditRollup(conn, id, true);
            return id;
        });

        return loadAuditSummaryById(readJdbc, auditId, scope);
    }

    public List<StudentSectionDeterminationView> loadSectionDeterminations(
            DataSource ds, long actorUserId, long auditId, Long studentId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = resolveScope(ds, actorUserId,
                CountDayAuditModels.PERM_COUNT_DAY_AUDIT,
                CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
        if (scope.isNone()) {
            throw new CountDayAccessDeniedException("You are not authorized to view Count Day section determinations.");
        }
        StringBuilder sql = new StringBuilder("""
                SELECT sd.id,
                       sd.audit_id,
                       sd.student_id,
                       sd.section_id,
                       c.course_code,
                       sec.section_number,
                       sd.section_fte,
                       sd.eligible,
                       sd.reason_code,
                       sd.twi_weeks_completed
                FROM dbo.count_day_student_section_determinations sd
                JOIN dbo.sections sec ON sec.id = sd.section_id
                JOIN dbo.courses c ON c.id = sec.course_id
                WHERE sd.audit_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(auditId);
        if (studentId != null) {
            sql.append(" AND sd.student_id = ?");
            params.add(studentId);
        }
        appendSchoolScopeClause(sql, params, "sec.school_id", scope, null);
        sql.append(" ORDER BY sd.student_id ASC, c.course_code ASC, sec.section_number ASC, sd.section_id ASC");
        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new StudentSectionDeterminationView(
                        rs.getLong("id"),
                        rs.getLong("audit_id"),
                        rs.getLong("student_id"),
                        rs.getLong("section_id"),
                        rs.getString("course_code"),
                        rs.getString("section_number"),
                        rs.getBigDecimal("section_fte").setScale(4, RoundingMode.HALF_UP),
                        rs.getBoolean("eligible"),
                        rs.getString("reason_code"),
                        rs.getInt("twi_weeks_completed")))
                .list();
    }

    public StudentDeterminationView updateDetermination(
            DataSource ds,
            long actorUserId,
            long auditId,
            long determinationId,
            UpdateDeterminationRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        SchoolScope scope = resolveScope(ds, actorUserId,
                CountDayAuditModels.PERM_COUNT_DAY_AUDIT,
                CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
        if (scope.isNone()) {
            throw new CountDayAccessDeniedException("You are not authorized to update Count Day determinations.");
        }

        BigDecimal normalizedFte = null;
        if (req.claimedFte() != null) {
            normalizedFte = req.claimedFte().setScale(4, RoundingMode.HALF_UP);
            if (normalizedFte.compareTo(ZERO_FTE) < 0 || normalizedFte.compareTo(ONE_FTE) > 0) {
                throw new IllegalArgumentException("claimedFte must be between 0.0000 and 1.0000.");
            }
        }
        String normalizedStatus = null;
        if (req.auditStatus() != null && !req.auditStatus().isBlank()) {
            normalizedStatus = req.auditStatus().trim().toLowerCase(Locale.ROOT);
            if (!VALID_AUDIT_STATUSES.contains(normalizedStatus)) {
                throw new IllegalArgumentException("Unsupported auditStatus: " + req.auditStatus());
            }
        }
        String cleanedNotes = truncate(AttendanceDb.clean(req.auditorNotes()), 500);
        String cleanedEvidence = truncate(AttendanceDb.clean(req.evidenceRef()), 200);

        BigDecimal finalFte = normalizedFte;
        String finalStatus = normalizedStatus;
        AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            String auditStatus = loadAuditStatus(conn, auditId);
            if ("locked".equals(auditStatus)) {
                throw new IllegalStateException("Count Day audit is locked and cannot be modified.");
            }
            Long targetSchoolId = loadDeterminationSchoolId(conn, auditId, determinationId);
            if (targetSchoolId == null) {
                throw new IllegalArgumentException("Determination " + determinationId + " not found for audit " + auditId + ".");
            }
            if (!scope.covers(targetSchoolId)) {
                throw new CountDayAccessDeniedException("You are not authorized to modify determinations for school " + targetSchoolId + ".");
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.count_day_student_determinations
                    SET claimed_fte = COALESCE(?, claimed_fte),
                        audit_status = COALESCE(?, audit_status),
                        return_date = ?,
                        auditor_notes = ?,
                        evidence_ref = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND audit_id = ?
                    """)) {
                if (finalFte == null) {
                    ps.setNull(1, Types.DECIMAL);
                } else {
                    ps.setBigDecimal(1, finalFte);
                }
                if (finalStatus == null) {
                    ps.setNull(2, Types.NVARCHAR);
                } else {
                    ps.setString(2, finalStatus);
                }
                if (req.returnDate() == null) {
                    ps.setNull(3, Types.DATE);
                } else {
                    ps.setDate(3, Date.valueOf(req.returnDate()));
                }
                if (cleanedNotes == null) {
                    ps.setNull(4, Types.NVARCHAR);
                } else {
                    ps.setString(4, cleanedNotes);
                }
                if (cleanedEvidence == null) {
                    ps.setNull(5, Types.NVARCHAR);
                } else {
                    ps.setString(5, cleanedEvidence);
                }
                ps.setLong(6, actorUserId);
                ps.setLong(7, determinationId);
                ps.setLong(8, auditId);
                ps.executeUpdate();
            }

            if ("open".equals(auditStatus)) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.count_day_audits SET status = N'in_review' WHERE id = ? AND status = N'open'")) {
                    ps.setLong(1, auditId);
                    ps.executeUpdate();
                }
            }

            recomputeAuditRollup(conn, auditId, false);
            return null;
        });

        return loadSingleDetermination(JdbcClient.create(ds), auditId, determinationId);
    }

    public CountDayAuditSummary lockAudit(DataSource ds, long actorUserId, long auditId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope certifyScope = resolveScope(ds, actorUserId, CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
        if (certifyScope.isNone()) {
            throw new CountDayAccessDeniedException("Certifying and locking Count Day audits requires attendance.count_day_certify.");
        }

        AttendanceDb.auditedInTransaction(ds, actorUserId, conn -> {
            AuditLockInfo lockInfo = loadAuditLockInfo(conn, auditId);
            if ("locked".equals(lockInfo.status())) {
                return null;
            }
            recomputeAuditRollup(conn, auditId, false);

            int pendingStudents = countPendingReturnDeterminations(conn, auditId);
            if (pendingStudents > 0) {
                throw new IllegalStateException(
                        "Cannot lock Count Day audit: " + pendingStudents
                                + " student determination(s) are still pending return.");
            }

            int unattestedSections = countUnattestedSections(conn, auditId, lockInfo.schoolYearId());
            if (unattestedSections > 0) {
                throw new IllegalStateException(
                        "Cannot lock Count Day audit: " + unattestedSections
                                + " active attendance-taking section(s) have not been attested.");
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.count_day_audits
                    SET status = N'locked',
                        locked_by_user_id = ?,
                        locked_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setLong(1, actorUserId);
                ps.setLong(2, auditId);
                ps.executeUpdate();
            }
            return null;
        });

        return loadAuditSummaryById(JdbcClient.create(ds), auditId, certifyScope);
    }

    // ---- Electronic Teacher Attestation & Principal Co-Sign ---------------------------------------------

    public List<TeacherPendingAttestation> loadMyAttestations(DataSource ds, long teacherUserId) {
        Objects.requireNonNull(ds, "ds");
        if (!hasAttestAccess(ds, teacherUserId)) {
            throw new CountDayAccessDeniedException("You are not authorized to attest Count Day attendance.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<ActiveAuditMeta> openAudits = jdbc.sql("""
                        SELECT id, school_year_id, cycle_kind, count_date
                        FROM dbo.count_day_audits
                        WHERE status COLLATE DATABASE_DEFAULT IN (N'open', N'in_review')
                        ORDER BY count_date DESC, id DESC
                        """)
                .query((rs, n) -> new ActiveAuditMeta(
                        rs.getLong("id"),
                        rs.getLong("school_year_id"),
                        rs.getString("cycle_kind"),
                        rs.getDate("count_date").toLocalDate()))
                .list();

        if (openAudits.isEmpty()) {
            return List.of();
        }

        List<TeacherPendingAttestation> results = new ArrayList<>();
        for (ActiveAuditMeta audit : openAudits) {
            List<TeacherSectionMeta> sections = jdbc.sql("""
                            SELECT sec.id AS section_id,
                                   sec.school_id,
                                   sc.name AS school_name,
                                   c.course_code,
                                   c.title AS course_title,
                                   sec.section_number,
                                   COALESCE(bp.name COLLATE DATABASE_DEFAULT, bp.code COLLATE DATABASE_DEFAULT, N'-') AS period_label,
                                   a.attested_at,
                                   a.attendance_snapshot_sha256,
                                   a.present_count AS stored_present,
                                   a.absent_count AS stored_absent,
                                   a.tardy_count AS stored_tardy
                            FROM dbo.section_teachers st
                            JOIN dbo.sections sec ON sec.id = st.section_id
                            JOIN dbo.schools sc ON sc.id = sec.school_id
                            JOIN dbo.courses c ON c.id = sec.course_id
                            LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                            LEFT JOIN dbo.count_day_teacher_attestations a
                                   ON a.audit_id = ?
                                  AND a.section_id = sec.id
                                  AND a.teacher_user_id = st.user_id
                            WHERE st.user_id = ?
                              AND st.active = 1
                              AND (st.starts_on IS NULL OR st.starts_on <= ?)
                              AND (st.ends_on IS NULL OR st.ends_on >= ?)
                              AND sec.active = 1
                              AND sec.takes_attendance = 1
                              AND sec.school_year_id = ?
                            ORDER BY sc.name, COALESCE(bp.sort_order, 999), c.course_code, sec.section_number
                            """)
                    .params(audit.id(), teacherUserId, Date.valueOf(audit.countDate()),
                            Date.valueOf(audit.countDate()), audit.schoolYearId())
                    .query((rs, n) -> {
                        Timestamp attTs = rs.getTimestamp("attested_at");
                        return new TeacherSectionMeta(
                                rs.getLong("section_id"),
                                rs.getLong("school_id"),
                                rs.getString("school_name"),
                                rs.getString("course_code"),
                                rs.getString("course_title"),
                                rs.getString("section_number"),
                                rs.getString("period_label"),
                                attTs != null,
                                attTs == null ? null : attTs.toInstant(),
                                rs.getString("attendance_snapshot_sha256"),
                                rs.getInt("stored_present"),
                                rs.getInt("stored_absent"),
                                rs.getInt("stored_tardy"));
                    })
                    .list();

            for (TeacherSectionMeta sec : sections) {
                SectionMarkSnapshot snapshot = loadFrozenSectionMarks(jdbc, audit.id(), sec.sectionId(), audit.countDate());
                int present = sec.alreadyAttested() ? sec.storedPresent() : snapshot.presentCount();
                int absent = sec.alreadyAttested() ? sec.storedAbsent() : snapshot.absentCount();
                int tardy = sec.alreadyAttested() ? sec.storedTardy() : snapshot.tardyCount();
                String sha = sec.alreadyAttested() && sec.storedSha256() != null
                        ? sec.storedSha256().trim()
                        : snapshot.snapshotSha256();

                results.add(new TeacherPendingAttestation(
                        audit.id(),
                        cycleLabelFor(audit.cycleKind()),
                        audit.countDate(),
                        sec.sectionId(),
                        sec.courseCode(),
                        sec.courseTitle(),
                        sec.sectionNumber(),
                        sec.periodLabel(),
                        sec.schoolName(),
                        snapshot.marks().size(),
                        present,
                        absent,
                        tardy,
                        sec.alreadyAttested(),
                        sec.attestedAt(),
                        sha,
                        snapshot.marks()));
            }
        }
        return results;
    }

    public TeacherAttestationView attestSection(
            DataSource ds,
            long teacherUserId,
            long auditId,
            long sectionId,
            String clientIp,
            String userAgent) {
        Objects.requireNonNull(ds, "ds");
        if (!hasAttestAccess(ds, teacherUserId)) {
            throw new CountDayAccessDeniedException("You are not authorized to sign Count Day teacher attestations.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        ActiveAuditMeta audit = jdbc.sql("""
                        SELECT id, school_year_id, cycle_kind, count_date, status
                        FROM dbo.count_day_audits
                        WHERE id = ?
                        """)
                .param(auditId)
                .query((rs, n) -> new ActiveAuditMeta(
                        rs.getLong("id"),
                        rs.getLong("school_year_id"),
                        rs.getString("cycle_kind"),
                        rs.getDate("count_date").toLocalDate(),
                        rs.getString("status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Count Day audit " + auditId + " not found."));

        if ("locked".equalsIgnoreCase(audit.status())) {
            throw new IllegalStateException("Count Day audit is locked and cannot accept new attestations.");
        }

        boolean assignedToSection = isTeacherAssignedToSection(jdbc, teacherUserId, sectionId);
        if (!assignedToSection && !hasCertifyAccess(ds, teacherUserId)) {
            throw new CountDayAccessDeniedException(
                    "You must be assigned to section " + sectionId + " or hold attendance.count_day_certify to attest it.");
        }

        Long sectionSchoolId = jdbc.sql("SELECT school_id FROM dbo.sections WHERE id = ?")
                .param(sectionId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Section " + sectionId + " not found."));

        SectionMarkSnapshot snapshot = loadFrozenSectionMarks(jdbc, auditId, sectionId, audit.countDate());
        String ipHash = sha256Hex(clientIp == null ? "" : clientIp.trim());
        String uaHash = sha256Hex(userAgent == null ? "" : userAgent.trim());

        long attestationId = AttendanceDb.auditedInTransaction(ds, teacherUserId, conn -> {
            String currentStatus = loadAuditStatus(conn, auditId);
            if ("locked".equalsIgnoreCase(currentStatus)) {
                throw new IllegalStateException("Count Day audit is locked and cannot accept new attestations.");
            }
            try (PreparedStatement check = conn.prepareStatement("""
                    SELECT id FROM dbo.count_day_teacher_attestations
                    WHERE audit_id = ? AND section_id = ? AND teacher_user_id = ?
                    """)) {
                check.setLong(1, auditId);
                check.setLong(2, sectionId);
                check.setLong(3, teacherUserId);
                try (ResultSet rs = check.executeQuery()) {
                    if (rs.next()) {
                        throw new IllegalStateException("Section " + sectionId + " has already been attested by this teacher.");
                    }
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.count_day_teacher_attestations
                        (audit_id, section_id, school_id, teacher_user_id, attested_at,
                         actor_ip_hash, user_agent_hash, attendance_snapshot_sha256,
                         present_count, absent_count, tardy_count)
                    VALUES (?, ?, ?, ?, SYSUTCDATETIME(), ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, auditId);
                ps.setLong(2, sectionId);
                ps.setLong(3, sectionSchoolId);
                ps.setLong(4, teacherUserId);
                ps.setString(5, ipHash);
                ps.setString(6, uaHash);
                ps.setString(7, snapshot.snapshotSha256());
                ps.setInt(8, snapshot.presentCount());
                ps.setInt(9, snapshot.absentCount());
                ps.setInt(10, snapshot.tardyCount());
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("Failed to retrieve generated attestation ID.");
                    }
                    long generatedId = keys.getLong(1);
                    freezeAttestedSectionMarks(conn, sectionId, audit.countDate(), teacherUserId);
                    return generatedId;
                }
            }
        });

        return loadSingleAttestationView(jdbc, attestationId);
    }

    public TeacherAttestationView cosignAttestation(
            DataSource ds,
            long principalUserId,
            long auditId,
            long attestationId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope certifyScope = resolveScope(ds, principalUserId, CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
        if (certifyScope.isNone()) {
            throw new CountDayAccessDeniedException("Principal co-signature requires attendance.count_day_certify.");
        }

        AttendanceDb.auditedInTransaction(ds, principalUserId, conn -> {
            String auditStatus = loadAuditStatus(conn, auditId);
            if ("locked".equalsIgnoreCase(auditStatus)) {
                throw new IllegalStateException("Count Day audit is locked and cannot be modified.");
            }
            Long attestationSchoolId = null;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT school_id FROM dbo.count_day_teacher_attestations WHERE id = ? AND audit_id = ?")) {
                ps.setLong(1, attestationId);
                ps.setLong(2, auditId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        attestationSchoolId = rs.getLong("school_id");
                    }
                }
            }
            if (attestationSchoolId == null) {
                throw new IllegalArgumentException("Attestation " + attestationId + " not found for audit " + auditId + ".");
            }
            if (!certifyScope.covers(attestationSchoolId)) {
                throw new CountDayAccessDeniedException(
                        "You are not authorized to co-sign attestations for school " + attestationSchoolId + ".");
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.count_day_teacher_attestations
                    SET principal_cosigned_by_user_id = ?,
                        principal_cosigned_at = SYSUTCDATETIME()
                    WHERE id = ? AND audit_id = ?
                    """)) {
                ps.setLong(1, principalUserId);
                ps.setLong(2, attestationId);
                ps.setLong(3, auditId);
                ps.executeUpdate();
            }
            return null;
        });

        return loadSingleAttestationView(JdbcClient.create(ds), attestationId);
    }

    // ---- ISD Audit Binder PDF Rendering -----------------------------------------------------------------

    public byte[] renderAuditBinderPdf(DataSource ds, long actorUserId, long auditId) {
        Objects.requireNonNull(ds, "ds");
        SchoolScope scope = resolveScope(ds, actorUserId,
                CountDayAuditModels.PERM_COUNT_DAY_AUDIT,
                CountDayAuditModels.PERM_COUNT_DAY_CERTIFY);
        if (scope.isNone()) {
            throw new CountDayAccessDeniedException("You are not authorized to export the ISD Count Day Audit Binder.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        CountDayAuditSummary audit = loadAuditSummaryById(jdbc, auditId, scope);
        DistrictHeader districtHeader = loadDistrictHeader(jdbc);
        List<StudentDeterminationView> determinations = loadDeterminations(jdbc, auditId, null, null, scope);
        List<TeacherAttestationView> attestations =
                loadAttestationsForAudit(jdbc, auditId, audit.schoolYearId(), audit.countDate(), null, scope);

        List<AlphaRow> alphaList = new ArrayList<>(determinations.size());
        List<AbsenceReturnRow> absenceReturnLog = new ArrayList<>();
        int totalStudents = determinations.size();
        int presentCount = 0;
        int returnedCount = 0;
        int pendingCount = 0;
        int ineligibleCount = 0;
        BigDecimal totalFte = ZERO_FTE;

        for (StudentDeterminationView det : determinations) {
            BigDecimal fte = det.claimedFte() == null ? ZERO_FTE : det.claimedFte();
            totalFte = totalFte.add(fte);
            switch (det.auditStatus()) {
                case "present_on_count_day" -> presentCount++;
                case "excused_30_day_returned", "unexcused_10_day_returned", "suspended_45_day_returned" -> returnedCount++;
                case "pending_10_day_return", "pending_30_day_return", "pending_45_day_return", "fte_split_review" -> pendingCount++;
                case "ineligible" -> ineligibleCount++;
                default -> { }
            }

            alphaList.add(new AlphaRow(
                    det.schoolName(),
                    det.studentName(),
                    det.localId(),
                    det.uic(),
                    det.gradeLevel(),
                    fte,
                    det.auditStatus(),
                    det.countDayCode(),
                    det.proratedSectionsEligible(),
                    det.proratedSectionsTotal()));

            boolean partialProration = det.proratedSectionsTotal() != null
                    && det.proratedSectionsEligible() != null
                    && det.proratedSectionsEligible() < det.proratedSectionsTotal();
            if (!"present_on_count_day".equals(det.auditStatus()) || partialProration) {
                absenceReturnLog.add(new AbsenceReturnRow(
                        det.schoolName(),
                        det.studentName(),
                        det.localId(),
                        det.uic(),
                        det.gradeLevel(),
                        det.auditStatus(),
                        det.countDayCode(),
                        det.returnDate(),
                        det.deadlineDate(),
                        det.daysRemaining(),
                        det.auditorNotes(),
                        det.evidenceRef(),
                        det.proratedSectionsEligible(),
                        det.proratedSectionsTotal()));
            }
        }

        List<AttestationRow> signedLedger = attestations.stream()
                .filter(TeacherAttestationView::attested)
                .map(a -> new AttestationRow(
                        a.schoolName(),
                        a.courseCode(),
                        a.courseTitle(),
                        a.sectionNumber(),
                        a.periodLabel(),
                        a.teacherName(),
                        a.presentCount(),
                        a.absentCount(),
                        a.tardyCount(),
                        a.attestedAt(),
                        a.snapshotSha256(),
                        a.principalCosigned(),
                        a.cosignedByName(),
                        a.cosignedAt()))
                .toList();

        List<MasterTeacherRow> masterTeacherList = attestations.stream()
                .map(a -> new MasterTeacherRow(
                        a.schoolName(),
                        a.teacherName(),
                        a.teacherPic(),
                        a.courseCode(),
                        a.courseTitle(),
                        a.sectionNumber(),
                        a.periodLabel(),
                        a.attested(),
                        a.attestedAt(),
                        a.principalCosigned(),
                        a.cosignedByName(),
                        a.cosignedAt()))
                .toList();

        CountDayAuditBinderDocument doc = new CountDayAuditBinderDocument(
                districtHeader,
                audit.cycleLabel(),
                audit.countDate(),
                audit.status(),
                LocalDate.now(clock),
                totalFte.setScale(4, RoundingMode.HALF_UP),
                totalStudents,
                presentCount,
                returnedCount,
                pendingCount,
                ineligibleCount,
                alphaList,
                absenceReturnLog,
                signedLedger,
                audit.fortyFiveDayDeadline(),
                masterTeacherList);

        return binderRenderer.renderPdf(doc);
    }

    // ---- Internal Calculation & Persistence Helpers -----------------------------------------------------

    private record SchoolScope(boolean districtWide, Set<Long> schoolIds) {
        static final SchoolScope NONE = new SchoolScope(false, Set.of());

        boolean isNone() {
            return !districtWide && schoolIds.isEmpty();
        }

        boolean covers(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    private record SchoolYearInfo(long id, String name, LocalDate startsOn) {}

    private record AuditLockInfo(long schoolYearId, String status) {}

    private record ActiveAuditMeta(long id, long schoolYearId, String cycleKind, LocalDate countDate, String status) {
        ActiveAuditMeta(long id, long schoolYearId, String cycleKind, LocalDate countDate) {
            this(id, schoolYearId, cycleKind, countDate, "open");
        }
    }

    private record ActiveEnrollmentRow(
            long studentId,
            long schoolId,
            String gradeLevel,
            BigDecimal enrolledFte,
            boolean fteSplitWarning) {}

    private record StudentSectionKey(long studentId, long sectionId) {}

    private record CountDayAttendanceInfo(
            boolean present,
            boolean excused,
            boolean suspended,
            String code) {}

    private record CountDayAttendanceIndex(
            Map<Long, CountDayAttendanceInfo> byStudent,
            Map<StudentSectionKey, CountDayAttendanceInfo> bySection) {
        CountDayAttendanceInfo studentMark(long studentId) {
            return byStudent.get(studentId);
        }

        CountDayAttendanceInfo sectionMark(long studentId, long sectionId) {
            return bySection.get(new StudentSectionKey(studentId, sectionId));
        }
    }

    private record PriorAttendanceIndex(
            Set<Long> anyPriorStudents,
            Set<StudentSectionKey> sectionPriorKeys) {
        boolean hasAnyPrior(long studentId) {
            return anyPriorStudents.contains(studentId);
        }
    }

    private record ReturnAttendanceIndex(
            Map<Long, LocalDate> byStudent,
            Map<StudentSectionKey, LocalDate> bySection) {
        LocalDate studentReturn(long studentId) {
            return byStudent.get(studentId);
        }

        LocalDate sectionReturn(long studentId, long sectionId) {
            return bySection.get(new StudentSectionKey(studentId, sectionId));
        }
    }

    private record ComputedSectionDetermination(
            long studentId,
            long sectionId,
            BigDecimal sectionFte,
            boolean eligible,
            String reasonCode,
            int twiWeeksCompleted) {}

    private record ComputedDetermination(
            long studentId,
            long schoolId,
            String gradeLevel,
            BigDecimal claimedFte,
            String auditStatus,
            String countDayCode,
            LocalDate returnDate,
            LocalDate deadlineDate,
            Integer daysRemaining,
            boolean priorAttendanceVerified,
            Integer proratedSectionsEligible,
            Integer proratedSectionsTotal) {}

    private record ComputedStudentResult(
            ComputedDetermination determination,
            List<ComputedSectionDetermination> sectionDeterminations) {}

    private record CalendarIndex(
            Map<LocalDate, String> districtDays,
            Map<Long, Map<LocalDate, String>> schoolDays) {

        boolean isInstructional(long schoolId, LocalDate date) {
            Map<LocalDate, String> own = schoolDays.get(schoolId);
            String dayType = own != null ? own.get(date) : null;
            if (dayType == null) {
                dayType = districtDays.get(date);
            }
            if (dayType != null) {
                return INSTRUCTIONAL_DAY_TYPES.contains(dayType.toLowerCase(Locale.ROOT));
            }
            DayOfWeek dow = date.getDayOfWeek();
            return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
        }
    }

    private record TeacherSectionMeta(
            long sectionId,
            long schoolId,
            String schoolName,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            String periodLabel,
            boolean alreadyAttested,
            Instant attestedAt,
            String storedSha256,
            int storedPresent,
            int storedAbsent,
            int storedTardy) {}

    private record SectionMarkSnapshot(
            List<FrozenSectionMark> marks,
            int presentCount,
            int absentCount,
            int tardyCount,
            String snapshotSha256) {}

    private boolean hasAnyPermission(DataSource ds, long userId, String... permissionKeys) {
        if (userId <= 0 || permissionKeys.length == 0) {
            return false;
        }
        return !resolveScope(ds, userId, permissionKeys).isNone();
    }

    private SchoolScope resolveScope(DataSource ds, long userId, String... permissionKeys) {
        if (userId <= 0 || permissionKeys.length == 0) {
            return SchoolScope.NONE;
        }
        String placeholders = String.join(", ", java.util.Collections.nCopies(permissionKeys.length, "?"));
        String sql = """
                SELECT DISTINCT ura.school_id
                FROM dbo.user_role_assignments ura
                JOIN dbo.users u ON u.id = ura.user_id
                JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status COLLATE DATABASE_DEFAULT = N'active'
                  AND rp.permission_key COLLATE DATABASE_DEFAULT IN (%s)
                """.formatted(placeholders);

        List<Object> params = new ArrayList<>(permissionKeys.length + 1);
        params.add(userId);
        params.addAll(List.of(permissionKeys));

        List<Long> rows = JdbcClient.create(ds)
                .sql(sql)
                .params(params)
                .query((rs, n) -> {
                    long schoolId = rs.getLong("school_id");
                    return rs.wasNull() ? null : schoolId;
                })
                .list();

        if (rows.isEmpty()) {
            return SchoolScope.NONE;
        }
        Set<Long> schools = new LinkedHashSet<>();
        for (Long sid : rows) {
            if (sid == null) {
                return new SchoolScope(true, Set.of());
            }
            schools.add(sid);
        }
        return new SchoolScope(false, Set.copyOf(schools));
    }

    private SchoolYearInfo resolveCurrentSchoolYear(JdbcClient jdbc, LocalDate targetDate) {
        var current = jdbc.sql("""
                        SELECT TOP (1) id, name, starts_on
                        FROM dbo.school_years
                        WHERE is_current = 1
                        ORDER BY id DESC
                        """)
                .query((rs, n) -> new SchoolYearInfo(
                        rs.getLong("id"), rs.getString("name"), rs.getDate("starts_on").toLocalDate()))
                .optional();
        if (current.isPresent()) {
            return current.get();
        }
        if (targetDate != null) {
            var matching = jdbc.sql("""
                            SELECT TOP (1) id, name, starts_on
                            FROM dbo.school_years
                            WHERE starts_on <= ? AND ends_on >= ?
                            ORDER BY id DESC
                            """)
                    .params(Date.valueOf(targetDate), Date.valueOf(targetDate))
                    .query((rs, n) -> new SchoolYearInfo(
                            rs.getLong("id"), rs.getString("name"), rs.getDate("starts_on").toLocalDate()))
                    .optional();
            if (matching.isPresent()) {
                return matching.get();
            }
        }
        return jdbc.sql("""
                        SELECT TOP (1) id, name, starts_on
                        FROM dbo.school_years
                        ORDER BY ends_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearInfo(
                        rs.getLong("id"), rs.getString("name"), rs.getDate("starts_on").toLocalDate()))
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year is configured in dbo.school_years."));
    }

    private CalendarIndex loadCalendarIndex(JdbcClient jdbc, long schoolYearId, LocalDate countDate) {
        Map<LocalDate, String> districtDays = new HashMap<>();
        Map<Long, Map<LocalDate, String>> schoolDays = new HashMap<>();

        jdbc.sql("""
                        SELECT school_id, calendar_date, day_type
                        FROM dbo.calendar_days
                        WHERE school_year_id = ?
                          AND calendar_date >= ?
                          AND calendar_date <= ?
                        """)
                .params(schoolYearId, Date.valueOf(countDate), Date.valueOf(countDate.plusDays(90)))
                .query(rs -> {
                    long sid = rs.getLong("school_id");
                    boolean districtWide = rs.wasNull();
                    LocalDate date = rs.getDate("calendar_date").toLocalDate();
                    String dayType = rs.getString("day_type");
                    if (districtWide) {
                        districtDays.put(date, dayType);
                    } else {
                        schoolDays.computeIfAbsent(sid, k -> new HashMap<>()).put(date, dayType);
                    }
                });

        return new CalendarIndex(districtDays, schoolDays);
    }

    private LocalDate computeTenDayDeadline(CalendarIndex calendar, long schoolId, LocalDate countDate) {
        int counted = 0;
        LocalDate candidate = countDate;
        LocalDate limit = countDate.plusDays(90);
        while (counted < 10 && candidate.isBefore(limit)) {
            candidate = candidate.plusDays(1);
            if (calendar.isInstructional(schoolId, candidate)) {
                counted++;
            }
        }
        return candidate;
    }

    private int countInstructionalDaysBetween(CalendarIndex calendar, long schoolId, LocalDate fromExclusive, LocalDate toInclusive) {
        if (!toInclusive.isAfter(fromExclusive)) {
            return 0;
        }
        int remaining = 0;
        LocalDate d = fromExclusive;
        while (d.isBefore(toInclusive)) {
            d = d.plusDays(1);
            if (calendar.isInstructional(schoolId, d)) {
                remaining++;
            }
        }
        return remaining;
    }

    private List<ActiveEnrollmentRow> loadActiveEnrollments(JdbcClient jdbc, long schoolYearId, LocalDate countDate) {
        record RawEnrollment(
                long studentId,
                long schoolId,
                String gradeLevel,
                boolean isPrimary,
                BigDecimal fte) {}

        List<RawEnrollment> rows = jdbc.sql("""
                        SELECT e.student_id,
                               e.school_id,
                               COALESCE(e.grade_level, s.grade_level) AS grade_level,
                               e.is_primary,
                               e.fte
                        FROM dbo.enrollments e
                        JOIN dbo.students s ON s.id = e.student_id
                        WHERE (e.school_year_id = ? OR e.school_year_id IS NULL)
                          AND e.start_date <= ?
                          AND (e.end_date IS NULL OR e.end_date >= ?)
                          AND s.status COLLATE DATABASE_DEFAULT = N'active'
                        ORDER BY e.student_id, e.is_primary DESC, e.id ASC
                        """)
                .params(schoolYearId, Date.valueOf(countDate), Date.valueOf(countDate))
                .query((rs, n) -> new RawEnrollment(
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getString("grade_level"),
                        rs.getBoolean("is_primary"),
                        rs.getBigDecimal("fte")))
                .list();

        Map<Long, List<RawEnrollment>> byStudent = new LinkedHashMap<>();
        for (RawEnrollment row : rows) {
            byStudent.computeIfAbsent(row.studentId(), k -> new ArrayList<>()).add(row);
        }

        List<ActiveEnrollmentRow> result = new ArrayList<>(byStudent.size());
        for (Map.Entry<Long, List<RawEnrollment>> entry : byStudent.entrySet()) {
            List<RawEnrollment> list = entry.getValue();
            RawEnrollment primary = list.getFirst();
            BigDecimal sumFte = ZERO_FTE;
            for (RawEnrollment r : list) {
                if (r.fte() != null) {
                    sumFte = sumFte.add(r.fte());
                }
            }
            boolean splitWarning = sumFte.compareTo(ONE_FTE) > 0;
            BigDecimal clamped = splitWarning ? ONE_FTE : sumFte.setScale(4, RoundingMode.HALF_UP);
            result.add(new ActiveEnrollmentRow(
                    primary.studentId(),
                    primary.schoolId(),
                    primary.gradeLevel(),
                    clamped,
                    splitWarning));
        }
        return result;
    }

    private CountDayAttendanceIndex loadCountDayAttendance(JdbcClient jdbc, LocalDate countDate) {
        Map<Long, CountDayAttendanceInfo> byStudent = new HashMap<>();
        Map<StudentSectionKey, CountDayAttendanceInfo> bySection = new HashMap<>();

        // 1. Period-level attendance_records on Count Day
        jdbc.sql("""
                        SELECT ar.student_id,
                               ar.section_id,
                               ac.code,
                               ac.category,
                               ac.counts_as_present,
                               ac.counts_for_count_day
                        FROM dbo.attendance_records ar
                        JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                        WHERE ar.attendance_date = ?
                        """)
                .param(Date.valueOf(countDate))
                .query(rs -> {
                    long studentId = rs.getLong("student_id");
                    long sectionId = rs.getLong("section_id");
                    String code = rs.getString("code");
                    String category = rs.getString("category");
                    boolean present = rs.getBoolean("counts_for_count_day") || rs.getBoolean("counts_as_present");
                    boolean suspended = !present && "suspended".equalsIgnoreCase(category);
                    boolean excused = !present && !suspended && "absent_excused".equalsIgnoreCase(category);
                    CountDayAttendanceInfo mark = new CountDayAttendanceInfo(present, excused, suspended, code);

                    bySection.put(new StudentSectionKey(studentId, sectionId), mark);

                    CountDayAttendanceInfo existing = byStudent.get(studentId);
                    if (existing == null) {
                        byStudent.put(studentId, mark);
                    } else if (present && !existing.present()) {
                        byStudent.put(studentId, mark);
                    } else if (!existing.present() && suspended && !existing.suspended()) {
                        byStudent.put(studentId, mark);
                    } else if (!existing.present() && !existing.suspended() && excused && !existing.excused()) {
                        byStudent.put(studentId, mark);
                    }
                });

        // 2. Fallback to daily_attendances for students without period-level marks
        jdbc.sql("""
                        SELECT da.student_id,
                               da.daily_status,
                               oc.code AS override_code,
                               oc.category AS override_category
                        FROM dbo.daily_attendances da
                        LEFT JOIN dbo.attendance_codes oc ON oc.id = da.override_code_id
                        WHERE da.attendance_date = ?
                        """)
                .param(Date.valueOf(countDate))
                .query(rs -> {
                    long studentId = rs.getLong("student_id");
                    if (byStudent.containsKey(studentId)) {
                        return;
                    }
                    String status = rs.getString("daily_status");
                    if (status == null || "not_in_session".equalsIgnoreCase(status)) {
                        return;
                    }
                    String overrideCode = rs.getString("override_code");
                    String overrideCategory = rs.getString("override_category");
                    boolean present = "present".equalsIgnoreCase(status)
                            || "half_day_present".equalsIgnoreCase(status)
                            || "tardy".equalsIgnoreCase(status);
                    boolean suspended = !present && ("suspended".equalsIgnoreCase(overrideCategory)
                            || "suspended".equalsIgnoreCase(status));
                    boolean excused = !present && !suspended && "absent_excused".equalsIgnoreCase(status);
                    String code = overrideCode != null ? overrideCode : (present ? "P" : suspended ? "OSS" : excused ? "E" : "A");
                    byStudent.put(studentId, new CountDayAttendanceInfo(present, excused, suspended, code));
                });

        return new CountDayAttendanceIndex(byStudent, bySection);
    }

    private Set<Long> loadSuspendedStudentIdsOnCountDay(JdbcClient jdbc, LocalDate countDate) {
        Set<Long> ids = new HashSet<>();
        Date sqlCountDate = Date.valueOf(countDate);
        jdbc.sql("""
                        SELECT DISTINCT da.student_id
                        FROM dbo.discipline_actions da
                        WHERE da.action_type COLLATE DATABASE_DEFAULT IN (
                                N'oss', N'out_of_school_suspension', N'expulsion', N'expulsion_hearing'
                              )
                          AND da.starts_on IS NOT NULL
                          AND da.starts_on <= ?
                          AND (
                                (da.ends_on IS NOT NULL AND da.ends_on >= ?)
                                OR (da.ends_on IS NULL AND (
                                        da.action_type COLLATE DATABASE_DEFAULT IN (N'expulsion', N'expulsion_hearing')
                                        OR DATEADD(DAY, CAST(CEILING(da.removal_days) AS INT), da.starts_on) >= ?
                                   ))
                              )
                        """)
                .params(sqlCountDate, sqlCountDate, sqlCountDate)
                .query(rs -> {
                    ids.add(rs.getLong("student_id"));
                });
        return ids;
    }

    private PriorAttendanceIndex loadPriorAttendance(JdbcClient jdbc, LocalDate schoolYearStart, LocalDate countDate) {
        Set<Long> anyPrior = new HashSet<>();
        Set<StudentSectionKey> sectionPrior = new HashSet<>();
        Date sqlStart = Date.valueOf(schoolYearStart);
        Date sqlCount = Date.valueOf(countDate);

        jdbc.sql("""
                        SELECT DISTINCT ar.student_id, ar.section_id
                        FROM dbo.attendance_records ar
                        JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                        WHERE ar.attendance_date >= ?
                          AND ar.attendance_date < ?
                          AND (ac.counts_for_count_day = 1 OR ac.counts_as_present = 1)
                        """)
                .params(sqlStart, sqlCount)
                .query(rs -> {
                    long studentId = rs.getLong("student_id");
                    long sectionId = rs.getLong("section_id");
                    anyPrior.add(studentId);
                    sectionPrior.add(new StudentSectionKey(studentId, sectionId));
                });

        jdbc.sql("""
                        SELECT DISTINCT da.student_id
                        FROM dbo.daily_attendances da
                        WHERE da.attendance_date >= ?
                          AND da.attendance_date < ?
                          AND da.daily_status COLLATE DATABASE_DEFAULT IN (N'present', N'half_day_present', N'tardy')
                        """)
                .params(sqlStart, sqlCount)
                .query(rs -> {
                    anyPrior.add(rs.getLong("student_id"));
                });

        return new PriorAttendanceIndex(anyPrior, sectionPrior);
    }

    private ReturnAttendanceIndex loadEarliestReturnDates(
            JdbcClient jdbc, LocalDate countDate, LocalDate maxDeadline) {
        Map<Long, LocalDate> byStudent = new HashMap<>();
        Map<StudentSectionKey, LocalDate> bySection = new HashMap<>();

        jdbc.sql("""
                        SELECT ar.student_id, ar.section_id, MIN(ar.attendance_date) AS first_return
                        FROM dbo.attendance_records ar
                        JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                        WHERE ar.attendance_date > ?
                          AND ar.attendance_date <= ?
                          AND (ac.counts_for_count_day = 1 OR ac.counts_as_present = 1)
                        GROUP BY ar.student_id, ar.section_id
                        """)
                .params(Date.valueOf(countDate), Date.valueOf(maxDeadline))
                .query(rs -> {
                    Date d = rs.getDate("first_return");
                    if (d != null) {
                        long studentId = rs.getLong("student_id");
                        long sectionId = rs.getLong("section_id");
                        LocalDate date = d.toLocalDate();
                        bySection.merge(new StudentSectionKey(studentId, sectionId), date,
                                (a, b) -> a.isBefore(b) ? a : b);
                        byStudent.merge(studentId, date, (a, b) -> a.isBefore(b) ? a : b);
                    }
                });

        jdbc.sql("""
                        SELECT da.student_id, MIN(da.attendance_date) AS first_return
                        FROM dbo.daily_attendances da
                        WHERE da.attendance_date > ?
                          AND da.attendance_date <= ?
                          AND da.daily_status COLLATE DATABASE_DEFAULT IN (N'present', N'half_day_present', N'tardy')
                        GROUP BY da.student_id
                        """)
                .params(Date.valueOf(countDate), Date.valueOf(maxDeadline))
                .query(rs -> {
                    Date d = rs.getDate("first_return");
                    if (d != null) {
                        LocalDate date = d.toLocalDate();
                        byStudent.merge(rs.getLong("student_id"), date, (a, b) -> a.isBefore(b) ? a : b);
                    }
                });

        return new ReturnAttendanceIndex(byStudent, bySection);
    }

    private Map<Long, List<Long>> loadActiveScheduledSections(JdbcClient jdbc, long schoolYearId, LocalDate countDate) {
        Map<Long, Set<Long>> sets = new HashMap<>();
        Date sqlCount = Date.valueOf(countDate);
        jdbc.sql("""
                        SELECT ss.student_id, ss.section_id
                        FROM dbo.student_schedules ss
                        JOIN dbo.sections sec ON sec.id = ss.section_id
                        WHERE sec.school_year_id = ?
                          AND sec.active = 1
                          AND sec.takes_attendance = 1
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                          AND ss.status COLLATE DATABASE_DEFAULT <> N'dropped'
                        ORDER BY ss.student_id ASC, ss.section_id ASC
                        """)
                .params(schoolYearId, sqlCount, sqlCount)
                .query(rs -> {
                    sets.computeIfAbsent(rs.getLong("student_id"), k -> new LinkedHashSet<>())
                            .add(rs.getLong("section_id"));
                });
        Map<Long, List<Long>> out = new HashMap<>(sets.size());
        for (Map.Entry<Long, Set<Long>> e : sets.entrySet()) {
            out.put(e.getKey(), List.copyOf(e.getValue()));
        }
        return out;
    }

    private record SingleOutcome(
            boolean eligible,
            boolean pending,
            String status,
            String code,
            LocalDate returnDate,
            LocalDate deadlineDate,
            Integer daysRemaining) {}

    private SingleOutcome evaluateSingleAttendance(
            long schoolId,
            CountDayAttendanceInfo mark,
            boolean disciplineSuspended,
            boolean priorAttended,
            LocalDate earliestReturn,
            CalendarIndex calendar,
            LocalDate tenDayDeadline,
            LocalDate thirtyDayDeadline,
            LocalDate fortyFiveDayDeadline,
            LocalDate asOf) {
        String code = mark == null ? (disciplineSuspended ? "OSS" : null) : mark.code();

        // 1. Present on Count Day
        if (mark != null && mark.present()) {
            return new SingleOutcome(true, false, "present_on_count_day", code, null, null, null);
        }

        // 2. Suspended / Expelled on Count Day -> 45 calendar day return period (requires prior attendance)
        boolean suspended = (mark != null && mark.suspended()) || disciplineSuspended;
        if (suspended) {
            if (!priorAttended) {
                return new SingleOutcome(false, false, "ineligible", code, null, fortyFiveDayDeadline, 0);
            }
            if (earliestReturn != null && !earliestReturn.isAfter(fortyFiveDayDeadline)) {
                return new SingleOutcome(true, false, "suspended_45_day_returned", code, earliestReturn, fortyFiveDayDeadline, 0);
            }
            if (!asOf.isAfter(fortyFiveDayDeadline)) {
                int remaining = (int) Math.max(0L, ChronoUnit.DAYS.between(asOf, fortyFiveDayDeadline));
                return new SingleOutcome(false, true, "pending_45_day_return", code, null, fortyFiveDayDeadline, remaining);
            }
            return new SingleOutcome(false, false, "ineligible", code, null, fortyFiveDayDeadline, 0);
        }

        // 3. Absent Excused -> 30 calendar day return period
        if (mark != null && mark.excused()) {
            if (earliestReturn != null && !earliestReturn.isAfter(thirtyDayDeadline)) {
                return new SingleOutcome(true, false, "excused_30_day_returned", code, earliestReturn, thirtyDayDeadline, 0);
            }
            if (!asOf.isAfter(thirtyDayDeadline)) {
                int remaining = (int) Math.max(0L, ChronoUnit.DAYS.between(asOf, thirtyDayDeadline));
                return new SingleOutcome(false, true, "pending_30_day_return", code, null, thirtyDayDeadline, remaining);
            }
            return new SingleOutcome(false, false, "ineligible", code, null, thirtyDayDeadline, 0);
        }

        // 4. Absent Unexcused (or unmarked) -> 10 instructional school days (requires prior attendance)
        if (!priorAttended) {
            return new SingleOutcome(false, false, "ineligible", code, null, tenDayDeadline, 0);
        }
        if (earliestReturn != null && !earliestReturn.isAfter(tenDayDeadline)) {
            return new SingleOutcome(true, false, "unexcused_10_day_returned", code, earliestReturn, tenDayDeadline, 0);
        }
        if (!asOf.isAfter(tenDayDeadline)) {
            int remaining = countInstructionalDaysBetween(calendar, schoolId, asOf, tenDayDeadline);
            return new SingleOutcome(false, true, "pending_10_day_return", code, null, tenDayDeadline, remaining);
        }
        return new SingleOutcome(false, false, "ineligible", code, null, tenDayDeadline, 0);
    }

    private ComputedStudentResult computeStudentDetermination(
            ActiveEnrollmentRow enrollment,
            List<Long> scheduledSections,
            CountDayAttendanceIndex countDayAttendance,
            boolean disciplineSuspended,
            PriorAttendanceIndex priorAttendance,
            ReturnAttendanceIndex returnAttendance,
            CalendarIndex calendar,
            LocalDate tenDayDeadline,
            LocalDate thirtyDayDeadline,
            LocalDate fortyFiveDayDeadline,
            LocalDate asOf) {
        long studentId = enrollment.studentId();
        boolean priorAttended = priorAttendance.hasAnyPrior(studentId);
        CountDayAttendanceInfo studentMark = countDayAttendance.studentMark(studentId);

        if (enrollment.fteSplitWarning()) {
            ComputedDetermination det = new ComputedDetermination(
                    studentId,
                    enrollment.schoolId(),
                    enrollment.gradeLevel(),
                    enrollment.enrolledFte(),
                    "fte_split_review",
                    studentMark == null ? null : studentMark.code(),
                    returnAttendance.studentReturn(studentId),
                    tenDayDeadline,
                    null,
                    priorAttended,
                    null,
                    scheduledSections.isEmpty() ? null : scheduledSections.size());
            return new ComputedStudentResult(det, List.of());
        }

        // Secondary multi-section per-class FTE proration (totalSections > 1)
        if (scheduledSections.size() > 1) {
            int totalSections = scheduledSections.size();
            BigDecimal nominalSectionFte = enrollment.enrolledFte()
                    .divide(BigDecimal.valueOf(totalSections), 4, RoundingMode.HALF_UP);

            int eligibleSections = 0;
            boolean anyPresent = false;
            boolean anySuspendedReturn = false;
            boolean anyExcusedReturn = false;
            boolean anyUnexcusedReturn = false;
            SingleOutcome highestPending = null;
            LocalDate latestReturn = null;
            LocalDate chosenDeadline = null;
            String representativeCode = studentMark == null ? (disciplineSuspended ? "OSS" : null) : studentMark.code();

            List<ComputedSectionDetermination> sectionRows = new ArrayList<>(totalSections);
            for (long sectionId : scheduledSections) {
                CountDayAttendanceInfo secMark = countDayAttendance.sectionMark(studentId, sectionId);
                LocalDate secReturn = returnAttendance.sectionReturn(studentId, sectionId);
                SingleOutcome out = evaluateSingleAttendance(
                        enrollment.schoolId(),
                        secMark,
                        disciplineSuspended,
                        priorAttended,
                        secReturn,
                        calendar,
                        tenDayDeadline,
                        thirtyDayDeadline,
                        fortyFiveDayDeadline,
                        asOf);
                if (representativeCode == null && out.code() != null) {
                    representativeCode = out.code();
                }
                if (out.eligible()) {
                    eligibleSections++;
                    switch (out.status()) {
                        case "present_on_count_day" -> anyPresent = true;
                        case "suspended_45_day_returned" -> anySuspendedReturn = true;
                        case "excused_30_day_returned" -> anyExcusedReturn = true;
                        case "unexcused_10_day_returned" -> anyUnexcusedReturn = true;
                        default -> { }
                    }
                    if (out.returnDate() != null && (latestReturn == null || out.returnDate().isAfter(latestReturn))) {
                        latestReturn = out.returnDate();
                    }
                    if (out.deadlineDate() != null) {
                        chosenDeadline = out.deadlineDate();
                    }
                } else if (out.pending()) {
                    if (highestPending == null || pendingPriority(out.status()) > pendingPriority(highestPending.status())) {
                        highestPending = out;
                    }
                } else if (chosenDeadline == null && out.deadlineDate() != null) {
                    chosenDeadline = out.deadlineDate();
                }

                sectionRows.add(new ComputedSectionDetermination(
                        studentId,
                        sectionId,
                        nominalSectionFte,
                        out.eligible(),
                        out.status(),
                        0));
            }

            BigDecimal proratedFte = enrollment.enrolledFte()
                    .multiply(BigDecimal.valueOf(eligibleSections))
                    .divide(BigDecimal.valueOf(totalSections), 4, RoundingMode.HALF_UP);

            String overallStatus;
            LocalDate overallReturn = null;
            LocalDate overallDeadline = chosenDeadline;
            Integer overallDaysRemaining = null;
            if (eligibleSections == totalSections) {
                if (anySuspendedReturn) {
                    overallStatus = "suspended_45_day_returned";
                    overallReturn = latestReturn;
                    overallDeadline = fortyFiveDayDeadline;
                    overallDaysRemaining = 0;
                } else if (anyExcusedReturn) {
                    overallStatus = "excused_30_day_returned";
                    overallReturn = latestReturn;
                    overallDeadline = thirtyDayDeadline;
                    overallDaysRemaining = 0;
                } else if (anyUnexcusedReturn) {
                    overallStatus = "unexcused_10_day_returned";
                    overallReturn = latestReturn;
                    overallDeadline = tenDayDeadline;
                    overallDaysRemaining = 0;
                } else {
                    overallStatus = "present_on_count_day";
                    overallDeadline = null;
                }
            } else if (highestPending != null) {
                overallStatus = highestPending.status();
                overallReturn = latestReturn;
                overallDeadline = highestPending.deadlineDate();
                overallDaysRemaining = highestPending.daysRemaining();
            } else if (eligibleSections > 0) {
                if (anyPresent) {
                    overallStatus = "present_on_count_day";
                } else if (anySuspendedReturn) {
                    overallStatus = "suspended_45_day_returned";
                    overallReturn = latestReturn;
                    overallDeadline = fortyFiveDayDeadline;
                    overallDaysRemaining = 0;
                } else if (anyExcusedReturn) {
                    overallStatus = "excused_30_day_returned";
                    overallReturn = latestReturn;
                    overallDeadline = thirtyDayDeadline;
                    overallDaysRemaining = 0;
                } else {
                    overallStatus = "unexcused_10_day_returned";
                    overallReturn = latestReturn;
                    overallDeadline = tenDayDeadline;
                    overallDaysRemaining = 0;
                }
            } else {
                overallStatus = "ineligible";
                overallDaysRemaining = 0;
            }

            ComputedDetermination det = new ComputedDetermination(
                    studentId,
                    enrollment.schoolId(),
                    enrollment.gradeLevel(),
                    proratedFte,
                    overallStatus,
                    representativeCode,
                    overallReturn,
                    overallDeadline,
                    overallDaysRemaining,
                    priorAttended,
                    eligibleSections,
                    totalSections);
            return new ComputedStudentResult(det, sectionRows);
        }

        // Daily-only (0 scheduled sections) or single-section enrollment
        SingleOutcome single = evaluateSingleAttendance(
                enrollment.schoolId(),
                studentMark,
                disciplineSuspended,
                priorAttended,
                returnAttendance.studentReturn(studentId),
                calendar,
                tenDayDeadline,
                thirtyDayDeadline,
                fortyFiveDayDeadline,
                asOf);

        BigDecimal claimedFte = single.eligible() ? enrollment.enrolledFte() : ZERO_FTE;
        Integer proratedTotal = scheduledSections.isEmpty() ? null : 1;
        Integer proratedEligible = scheduledSections.isEmpty() ? null : (single.eligible() ? 1 : 0);
        List<ComputedSectionDetermination> singleSectionRows = scheduledSections.isEmpty()
                ? List.of()
                : List.of(new ComputedSectionDetermination(
                        studentId,
                        scheduledSections.getFirst(),
                        enrollment.enrolledFte().setScale(4, RoundingMode.HALF_UP),
                        single.eligible(),
                        single.status(),
                        0));

        ComputedDetermination det = new ComputedDetermination(
                studentId,
                enrollment.schoolId(),
                enrollment.gradeLevel(),
                claimedFte,
                single.status(),
                single.code(),
                single.returnDate(),
                single.deadlineDate(),
                single.daysRemaining(),
                priorAttended,
                proratedEligible,
                proratedTotal);
        return new ComputedStudentResult(det, singleSectionRows);
    }

    private static int pendingPriority(String status) {
        return switch (status) {
            case "pending_45_day_return" -> 3;
            case "pending_30_day_return" -> 2;
            case "pending_10_day_return" -> 1;
            default -> 0;
        };
    }

    private long upsertAuditHeader(
            Connection conn,
            long schoolYearId,
            String cycleKind,
            LocalDate countDate,
            LocalDate fortyFiveDayDeadline,
            boolean statutoryDateVerified,
            String alternateDateReason,
            long actorUserId) throws SQLException {
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT id, status
                FROM dbo.count_day_audits WITH (UPDLOCK, HOLDLOCK)
                WHERE school_year_id = ?
                  AND cycle_kind COLLATE DATABASE_DEFAULT = ?
                """)) {
            find.setLong(1, schoolYearId);
            find.setString(2, cycleKind);
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    long existingId = rs.getLong("id");
                    String status = rs.getString("status");
                    if ("locked".equalsIgnoreCase(status)) {
                        throw new IllegalStateException("Count Day audit is locked and cannot be refreshed.");
                    }
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.count_day_audits
                            SET count_date = ?,
                                forty_five_day_deadline = ?,
                                statutory_date_verified = ?,
                                alternate_date_reason = COALESCE(?, alternate_date_reason),
                                refreshed_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setDate(1, Date.valueOf(countDate));
                        upd.setDate(2, Date.valueOf(fortyFiveDayDeadline));
                        upd.setBoolean(3, statutoryDateVerified);
                        setNullableString(upd, 4, alternateDateReason);
                        upd.setLong(5, existingId);
                        upd.executeUpdate();
                    }
                    return existingId;
                }
            }
        }

        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.count_day_audits
                    (school_year_id, cycle_kind, count_date, forty_five_day_deadline,
                     statutory_date_verified, alternate_date_reason,
                     status, created_by_user_id, created_at, refreshed_at)
                VALUES (?, ?, ?, ?, ?, ?, N'open', ?, SYSUTCDATETIME(), SYSUTCDATETIME())
                """, Statement.RETURN_GENERATED_KEYS)) {
            ins.setLong(1, schoolYearId);
            ins.setString(2, cycleKind);
            ins.setDate(3, Date.valueOf(countDate));
            ins.setDate(4, Date.valueOf(fortyFiveDayDeadline));
            ins.setBoolean(5, statutoryDateVerified);
            setNullableString(ins, 6, alternateDateReason);
            ins.setLong(7, actorUserId);
            ins.executeUpdate();
            try (ResultSet keys = ins.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new SQLException("Failed to retrieve generated Count Day audit ID.");
                }
                return keys.getLong(1);
            }
        }
    }

    private void upsertDeterminations(
            Connection conn,
            long auditId,
            long actorUserId,
            List<ComputedDetermination> rows) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        String mergeSql = """
                MERGE dbo.count_day_student_determinations WITH (HOLDLOCK) AS target
                USING (SELECT ? AS audit_id, ? AS student_id) AS src
                   ON target.audit_id = src.audit_id
                  AND target.student_id = src.student_id
                WHEN MATCHED THEN
                    UPDATE SET
                        school_id = ?,
                        grade_level = ?,
                        claimed_fte = ?,
                        audit_status = ?,
                        count_day_code = ?,
                        return_date = ?,
                        deadline_date = ?,
                        days_remaining = ?,
                        prior_attendance_verified = ?,
                        prorated_sections_eligible = ?,
                        prorated_sections_total = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                WHEN NOT MATCHED THEN
                    INSERT (audit_id, student_id, school_id, grade_level, claimed_fte, audit_status,
                            count_day_code, return_date, deadline_date, days_remaining,
                            prior_attendance_verified, prorated_sections_eligible, prorated_sections_total,
                            updated_by_user_id, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSUTCDATETIME());
                """;
        try (PreparedStatement ps = conn.prepareStatement(mergeSql)) {
            for (ComputedDetermination d : rows) {
                ps.setLong(1, auditId);
                ps.setLong(2, d.studentId());

                ps.setLong(3, d.schoolId());
                setNullableString(ps, 4, d.gradeLevel());
                ps.setBigDecimal(5, d.claimedFte());
                ps.setString(6, d.auditStatus());
                setNullableString(ps, 7, d.countDayCode());
                setNullableDate(ps, 8, d.returnDate());
                setNullableDate(ps, 9, d.deadlineDate());
                setNullableInt(ps, 10, d.daysRemaining());
                ps.setBoolean(11, d.priorAttendanceVerified());
                setNullableInt(ps, 12, d.proratedSectionsEligible());
                setNullableInt(ps, 13, d.proratedSectionsTotal());
                ps.setLong(14, actorUserId);

                ps.setLong(15, auditId);
                ps.setLong(16, d.studentId());
                ps.setLong(17, d.schoolId());
                setNullableString(ps, 18, d.gradeLevel());
                ps.setBigDecimal(19, d.claimedFte());
                ps.setString(20, d.auditStatus());
                setNullableString(ps, 21, d.countDayCode());
                setNullableDate(ps, 22, d.returnDate());
                setNullableDate(ps, 23, d.deadlineDate());
                setNullableInt(ps, 24, d.daysRemaining());
                ps.setBoolean(25, d.priorAttendanceVerified());
                setNullableInt(ps, 26, d.proratedSectionsEligible());
                setNullableInt(ps, 27, d.proratedSectionsTotal());
                ps.setLong(28, actorUserId);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void upsertSectionDeterminations(
            Connection conn,
            long auditId,
            List<ComputedSectionDetermination> rows) throws SQLException {
        Set<StudentSectionKey> currentKeys = new HashSet<>(rows.size());
        for (ComputedSectionDetermination row : rows) {
            currentKeys.add(new StudentSectionKey(row.studentId(), row.sectionId()));
        }

        // Remove stale section determination rows no longer present on refresh.
        List<Long> staleIds = new ArrayList<>();
        try (PreparedStatement sel = conn.prepareStatement("""
                SELECT id, student_id, section_id
                FROM dbo.count_day_student_section_determinations
                WHERE audit_id = ?
                """)) {
            sel.setLong(1, auditId);
            try (ResultSet rs = sel.executeQuery()) {
                while (rs.next()) {
                    StudentSectionKey key = new StudentSectionKey(rs.getLong("student_id"), rs.getLong("section_id"));
                    if (!currentKeys.contains(key)) {
                        staleIds.add(rs.getLong("id"));
                    }
                }
            }
        }
        if (!staleIds.isEmpty()) {
            try (PreparedStatement del = conn.prepareStatement(
                    "DELETE FROM dbo.count_day_student_section_determinations WHERE id = ?")) {
                for (long staleId : staleIds) {
                    del.setLong(1, staleId);
                    del.addBatch();
                }
                del.executeBatch();
            }
        }

        if (rows.isEmpty()) {
            return;
        }
        String mergeSql = """
                MERGE dbo.count_day_student_section_determinations WITH (HOLDLOCK) AS target
                USING (SELECT ? AS audit_id, ? AS student_id, ? AS section_id) AS src
                   ON target.audit_id = src.audit_id
                  AND target.student_id = src.student_id
                  AND target.section_id = src.section_id
                WHEN MATCHED THEN
                    UPDATE SET
                        section_fte = ?,
                        eligible = ?,
                        reason_code = ?,
                        twi_weeks_completed = ?
                WHEN NOT MATCHED THEN
                    INSERT (audit_id, student_id, section_id, section_fte, eligible, reason_code, twi_weeks_completed)
                    VALUES (?, ?, ?, ?, ?, ?, ?);
                """;
        try (PreparedStatement ps = conn.prepareStatement(mergeSql)) {
            for (ComputedSectionDetermination r : rows) {
                ps.setLong(1, auditId);
                ps.setLong(2, r.studentId());
                ps.setLong(3, r.sectionId());
                ps.setBigDecimal(4, r.sectionFte());
                ps.setBoolean(5, r.eligible());
                ps.setString(6, r.reasonCode());
                ps.setInt(7, r.twiWeeksCompleted());

                ps.setLong(8, auditId);
                ps.setLong(9, r.studentId());
                ps.setLong(10, r.sectionId());
                ps.setBigDecimal(11, r.sectionFte());
                ps.setBoolean(12, r.eligible());
                ps.setString(13, r.reasonCode());
                ps.setInt(14, r.twiWeeksCompleted());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void recomputeAuditRollup(Connection conn, long auditId, boolean touchRefreshedAt) throws SQLException {
        String sql = """
                UPDATE a
                SET total_students = agg.total_students,
                    present_count = agg.present_count,
                    returned_count = agg.returned_count,
                    pending_return_count = agg.pending_return_count,
                    ineligible_count = agg.ineligible_count,
                    total_claimed_fte = agg.total_claimed_fte
                    %s
                FROM dbo.count_day_audits a
                CROSS APPLY (
                    SELECT
                        COUNT(*) AS total_students,
                        COALESCE(SUM(CASE WHEN d.audit_status COLLATE DATABASE_DEFAULT = N'present_on_count_day' THEN 1 ELSE 0 END), 0) AS present_count,
                        COALESCE(SUM(CASE WHEN d.audit_status COLLATE DATABASE_DEFAULT IN (N'excused_30_day_returned', N'unexcused_10_day_returned', N'suspended_45_day_returned') THEN 1 ELSE 0 END), 0) AS returned_count,
                        COALESCE(SUM(CASE WHEN d.audit_status COLLATE DATABASE_DEFAULT IN (N'pending_10_day_return', N'pending_30_day_return', N'pending_45_day_return', N'fte_split_review') THEN 1 ELSE 0 END), 0) AS pending_return_count,
                        COALESCE(SUM(CASE WHEN d.audit_status COLLATE DATABASE_DEFAULT = N'ineligible' THEN 1 ELSE 0 END), 0) AS ineligible_count,
                        COALESCE(SUM(d.claimed_fte), 0.0000) AS total_claimed_fte
                    FROM dbo.count_day_student_determinations d
                    WHERE d.audit_id = a.id
                ) agg
                WHERE a.id = ?
                """.formatted(touchRefreshedAt ? ", refreshed_at = SYSUTCDATETIME()" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, auditId);
            ps.executeUpdate();
        }
    }

    private String loadAuditStatus(Connection conn, long auditId) throws SQLException {
        return loadAuditLockInfo(conn, auditId).status();
    }

    private AuditLockInfo loadAuditLockInfo(Connection conn, long auditId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT school_year_id, status FROM dbo.count_day_audits WHERE id = ?")) {
            ps.setLong(1, auditId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Count Day audit " + auditId + " not found.");
                }
                return new AuditLockInfo(rs.getLong("school_year_id"), rs.getString("status"));
            }
        }
    }

    private int countPendingReturnDeterminations(Connection conn, long auditId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.count_day_student_determinations
                WHERE audit_id = ?
                  AND audit_status COLLATE DATABASE_DEFAULT IN (
                      N'pending_10_day_return', N'pending_30_day_return', N'pending_45_day_return'
                  )
                """)) {
            ps.setLong(1, auditId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private int countUnattestedSections(Connection conn, long auditId, long schoolYearId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.sections sec
                WHERE sec.school_year_id = ?
                  AND sec.active = 1
                  AND sec.takes_attendance = 1
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.count_day_teacher_attestations a
                      WHERE a.audit_id = ?
                        AND a.section_id = sec.id
                  )
                """)) {
            ps.setLong(1, schoolYearId);
            ps.setLong(2, auditId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private void freezeAttestedSectionMarks(
            Connection conn, long sectionId, LocalDate countDate, long actorUserId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.attendance_records
                SET clerk_locked = 1,
                    locked_by_user_id = COALESCE(locked_by_user_id, ?),
                    locked_at = COALESCE(locked_at, SYSUTCDATETIME()),
                    updated_at = SYSUTCDATETIME()
                WHERE section_id = ?
                  AND attendance_date = ?
                  AND clerk_locked = 0
                """)) {
            ps.setLong(1, actorUserId);
            ps.setLong(2, sectionId);
            ps.setDate(3, Date.valueOf(countDate));
            ps.executeUpdate();
        }
    }

    private Long loadDeterminationSchoolId(Connection conn, long auditId, long determinationId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT school_id FROM dbo.count_day_student_determinations WHERE id = ? AND audit_id = ?")) {
            ps.setLong(1, determinationId);
            ps.setLong(2, auditId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("school_id") : null;
            }
        }
    }

    // ---- Read Queries -----------------------------------------------------------------------------------

    private record RawAuditRow(
            long id,
            long schoolYearId,
            String schoolYearName,
            String cycleKind,
            LocalDate countDate,
            String status,
            int totalStudents,
            int presentCount,
            int returnedCount,
            int pendingReturnCount,
            int ineligibleCount,
            BigDecimal totalClaimedFte,
            Instant refreshedAt,
            String lockedByName,
            Instant lockedAt,
            LocalDate fortyFiveDayDeadline,
            boolean statutoryDateVerified,
            String alternateDateReason) {}

    private List<CountDayAuditSummary> loadAuditSummaries(JdbcClient jdbc, SchoolScope scope) {
        List<RawAuditRow> rows = jdbc.sql("""
                        SELECT a.id,
                               a.school_year_id,
                               sy.name AS school_year_name,
                               a.cycle_kind,
                               a.count_date,
                               a.status,
                               a.total_students,
                               a.present_count,
                               a.returned_count,
                               a.pending_return_count,
                               a.ineligible_count,
                               a.total_claimed_fte,
                               a.refreshed_at,
                               lu.display_name AS locked_by_name,
                               a.locked_at,
                               a.forty_five_day_deadline,
                               a.statutory_date_verified,
                               a.alternate_date_reason
                        FROM dbo.count_day_audits a
                        JOIN dbo.school_years sy ON sy.id = a.school_year_id
                        LEFT JOIN dbo.users lu ON lu.id = a.locked_by_user_id
                        ORDER BY a.count_date DESC, a.id DESC
                        """)
                .query((rs, n) -> mapRawAuditRow(rs))
                .list();
        List<CountDayAuditSummary> result = new ArrayList<>(rows.size());
        for (RawAuditRow row : rows) {
            result.add(toAuditSummary(jdbc, row, scope));
        }
        return result;
    }

    private CountDayAuditSummary loadAuditSummaryById(JdbcClient jdbc, long auditId, SchoolScope scope) {
        RawAuditRow row = jdbc.sql("""
                        SELECT a.id,
                               a.school_year_id,
                               sy.name AS school_year_name,
                               a.cycle_kind,
                               a.count_date,
                               a.status,
                               a.total_students,
                               a.present_count,
                               a.returned_count,
                               a.pending_return_count,
                               a.ineligible_count,
                               a.total_claimed_fte,
                               a.refreshed_at,
                               lu.display_name AS locked_by_name,
                               a.locked_at,
                               a.forty_five_day_deadline,
                               a.statutory_date_verified,
                               a.alternate_date_reason
                        FROM dbo.count_day_audits a
                        JOIN dbo.school_years sy ON sy.id = a.school_year_id
                        LEFT JOIN dbo.users lu ON lu.id = a.locked_by_user_id
                        WHERE a.id = ?
                        """)
                .param(auditId)
                .query((rs, n) -> mapRawAuditRow(rs))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Count Day audit " + auditId + " not found."));
        return toAuditSummary(jdbc, row, scope);
    }

    private static RawAuditRow mapRawAuditRow(ResultSet rs) throws SQLException {
        Timestamp refreshedTs = rs.getTimestamp("refreshed_at");
        Timestamp lockedTs = rs.getTimestamp("locked_at");
        LocalDate countDate = rs.getDate("count_date").toLocalDate();
        Date deadline45 = rs.getDate("forty_five_day_deadline");
        return new RawAuditRow(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                rs.getString("cycle_kind"),
                countDate,
                rs.getString("status"),
                rs.getInt("total_students"),
                rs.getInt("present_count"),
                rs.getInt("returned_count"),
                rs.getInt("pending_return_count"),
                rs.getInt("ineligible_count"),
                rs.getBigDecimal("total_claimed_fte").setScale(4, RoundingMode.HALF_UP),
                refreshedTs == null ? null : refreshedTs.toInstant(),
                rs.getString("locked_by_name"),
                lockedTs == null ? null : lockedTs.toInstant(),
                deadline45 == null ? countDate.plusDays(45) : deadline45.toLocalDate(),
                rs.getBoolean("statutory_date_verified"),
                rs.getString("alternate_date_reason"));
    }

    private CountDayAuditSummary toAuditSummary(JdbcClient jdbc, RawAuditRow row, SchoolScope scope) {
        SectionAttestationCounts secCounts = loadSectionAttestationCounts(jdbc, row.id(), row.schoolYearId(), scope);
        return new CountDayAuditSummary(
                row.id(),
                row.schoolYearId(),
                row.schoolYearName(),
                row.cycleKind(),
                cycleLabelFor(row.cycleKind()),
                row.countDate(),
                row.status(),
                row.totalStudents(),
                row.presentCount(),
                row.returnedCount(),
                row.pendingReturnCount(),
                row.ineligibleCount(),
                row.totalClaimedFte(),
                secCounts.totalSections(),
                secCounts.attestedSections(),
                secCounts.cosignedSections(),
                row.refreshedAt(),
                row.lockedByName(),
                row.lockedAt(),
                row.fortyFiveDayDeadline(),
                row.statutoryDateVerified(),
                row.alternateDateReason());
    }

    private record SectionAttestationCounts(int totalSections, int attestedSections, int cosignedSections) {}

    private SectionAttestationCounts loadSectionAttestationCounts(
            JdbcClient jdbc, long auditId, long schoolYearId, SchoolScope scope) {
        StringBuilder secSql = new StringBuilder("""
                SELECT COUNT(*)
                FROM dbo.sections sec
                WHERE sec.school_year_id = ?
                  AND sec.active = 1
                  AND sec.takes_attendance = 1
                """);
        List<Object> secParams = new ArrayList<>();
        secParams.add(schoolYearId);
        appendSchoolScopeClause(secSql, secParams, "sec.school_id", scope, null);
        Integer total = jdbc.sql(secSql.toString()).params(secParams).query(Integer.class).single();

        StringBuilder attSql = new StringBuilder("""
                SELECT COUNT(DISTINCT a.section_id) AS attested_sections,
                       COUNT(DISTINCT CASE WHEN a.principal_cosigned_by_user_id IS NOT NULL THEN a.section_id END) AS cosigned_sections
                FROM dbo.count_day_teacher_attestations a
                WHERE a.audit_id = ?
                """);
        List<Object> attParams = new ArrayList<>();
        attParams.add(auditId);
        appendSchoolScopeClause(attSql, attParams, "a.school_id", scope, null);
        return jdbc.sql(attSql.toString())
                .params(attParams)
                .query((rs, n) -> new SectionAttestationCounts(
                        total == null ? 0 : total,
                        rs.getInt("attested_sections"),
                        rs.getInt("cosigned_sections")))
                .single();
    }

    private List<StudentDeterminationView> loadDeterminations(
            JdbcClient jdbc,
            long auditId,
            String statusFilter,
            Long schoolIdFilter,
            SchoolScope scope) {
        if (schoolIdFilter != null && !scope.covers(schoolIdFilter)) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT d.id,
                       d.audit_id,
                       d.student_id,
                       CONCAT(s.last_name, N', ', s.first_name) AS student_name,
                       s.sis_id,
                       COALESCE(NULLIF(s.state_student_id, N''), s.uic) AS uic,
                       d.school_id,
                       sc.name AS school_name,
                       d.grade_level,
                       d.claimed_fte,
                       d.audit_status,
                       d.count_day_code,
                       d.return_date,
                       d.deadline_date,
                       d.days_remaining,
                       d.auditor_notes,
                       d.evidence_ref,
                       d.updated_at,
                       d.prior_attendance_verified,
                       d.prorated_sections_eligible,
                       d.prorated_sections_total
                FROM dbo.count_day_student_determinations d
                JOIN dbo.students s ON s.id = d.student_id
                JOIN dbo.schools sc ON sc.id = d.school_id
                WHERE d.audit_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(auditId);

        if (statusFilter != null) {
            sql.append(" AND d.audit_status COLLATE DATABASE_DEFAULT = ?");
            params.add(statusFilter);
        }
        appendSchoolScopeClause(sql, params, "d.school_id", scope, schoolIdFilter);
        sql.append(" ORDER BY sc.name ASC, s.last_name ASC, s.first_name ASC, d.student_id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapDeterminationView(rs))
                .list();
    }

    private StudentDeterminationView loadSingleDetermination(JdbcClient jdbc, long auditId, long determinationId) {
        return jdbc.sql("""
                        SELECT d.id,
                               d.audit_id,
                               d.student_id,
                               CONCAT(s.last_name, N', ', s.first_name) AS student_name,
                               s.sis_id,
                               COALESCE(NULLIF(s.state_student_id, N''), s.uic) AS uic,
                               d.school_id,
                               sc.name AS school_name,
                               d.grade_level,
                               d.claimed_fte,
                               d.audit_status,
                               d.count_day_code,
                               d.return_date,
                               d.deadline_date,
                               d.days_remaining,
                               d.auditor_notes,
                               d.evidence_ref,
                               d.updated_at,
                               d.prior_attendance_verified,
                               d.prorated_sections_eligible,
                               d.prorated_sections_total
                        FROM dbo.count_day_student_determinations d
                        JOIN dbo.students s ON s.id = d.student_id
                        JOIN dbo.schools sc ON sc.id = d.school_id
                        WHERE d.audit_id = ? AND d.id = ?
                        """)
                .params(auditId, determinationId)
                .query((rs, n) -> mapDeterminationView(rs))
                .single();
    }

    private static StudentDeterminationView mapDeterminationView(ResultSet rs) throws SQLException {
        Date retDate = rs.getDate("return_date");
        Date deadDate = rs.getDate("deadline_date");
        int daysVal = rs.getInt("days_remaining");
        Integer daysRemaining = rs.wasNull() ? null : daysVal;
        int eligibleSecVal = rs.getInt("prorated_sections_eligible");
        Integer proratedEligible = rs.wasNull() ? null : eligibleSecVal;
        int totalSecVal = rs.getInt("prorated_sections_total");
        Integer proratedTotal = rs.wasNull() ? null : totalSecVal;
        Timestamp updatedTs = rs.getTimestamp("updated_at");
        return new StudentDeterminationView(
                rs.getLong("id"),
                rs.getLong("audit_id"),
                rs.getLong("student_id"),
                rs.getString("student_name"),
                rs.getString("sis_id"),
                rs.getString("uic"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("grade_level"),
                rs.getBigDecimal("claimed_fte").setScale(4, RoundingMode.HALF_UP),
                rs.getString("audit_status"),
                rs.getString("count_day_code"),
                retDate == null ? null : retDate.toLocalDate(),
                deadDate == null ? null : deadDate.toLocalDate(),
                daysRemaining,
                rs.getString("auditor_notes"),
                rs.getString("evidence_ref"),
                updatedTs == null ? null : updatedTs.toInstant(),
                rs.getBoolean("prior_attendance_verified"),
                proratedEligible,
                proratedTotal);
    }

    private List<TeacherAttestationView> loadAttestationsForAudit(
            JdbcClient jdbc,
            long auditId,
            long schoolYearId,
            LocalDate countDate,
            Long schoolIdFilter,
            SchoolScope scope) {
        if (schoolIdFilter != null && !scope.covers(schoolIdFilter)) {
            return List.of();
        }

        // 1. All persisted attestations for this audit
        StringBuilder attestedSql = new StringBuilder("""
                SELECT a.id AS attestation_id,
                       a.audit_id,
                       a.section_id,
                       a.school_id,
                       sc.name AS school_name,
                       c.course_code,
                       c.title AS course_title,
                       sec.section_number,
                       COALESCE(bp.name COLLATE DATABASE_DEFAULT, bp.code COLLATE DATABASE_DEFAULT, N'-') AS period_label,
                       a.teacher_user_id,
                       tu.display_name AS teacher_name,
                       sp.pic AS teacher_pic,
                       a.attested_at,
                       a.attendance_snapshot_sha256,
                       a.present_count,
                       a.absent_count,
                       a.tardy_count,
                       a.principal_cosigned_by_user_id,
                       cu.display_name AS cosigned_by_name,
                       a.principal_cosigned_at
                FROM dbo.count_day_teacher_attestations a
                JOIN dbo.sections sec ON sec.id = a.section_id
                JOIN dbo.schools sc ON sc.id = a.school_id
                JOIN dbo.courses c ON c.id = sec.course_id
                LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                JOIN dbo.users tu ON tu.id = a.teacher_user_id
                LEFT JOIN dbo.staff_profiles sp ON sp.user_id = a.teacher_user_id
                LEFT JOIN dbo.users cu ON cu.id = a.principal_cosigned_by_user_id
                WHERE a.audit_id = ?
                """);
        List<Object> attestedParams = new ArrayList<>();
        attestedParams.add(auditId);
        appendSchoolScopeClause(attestedSql, attestedParams, "a.school_id", scope, schoolIdFilter);
        attestedSql.append(" ORDER BY sc.name, COALESCE(bp.sort_order, 999), c.course_code, sec.section_number, tu.display_name");

        List<TeacherAttestationView> combined = new ArrayList<>();
        Set<String> seenSectionTeachers = new HashSet<>();

        List<TeacherAttestationView> attestedRows = jdbc.sql(attestedSql.toString())
                .params(attestedParams)
                .query((rs, n) -> mapAttestedView(rs))
                .list();
        for (TeacherAttestationView row : attestedRows) {
            combined.add(row);
            seenSectionTeachers.add(row.sectionId() + ":" + row.teacherUserId());
        }

        // 2. Unattested active attendance-taking sections with assigned teachers
        StringBuilder pendingSql = new StringBuilder("""
                SELECT sec.id AS section_id,
                       sec.school_id,
                       sc.name AS school_name,
                       c.course_code,
                       c.title AS course_title,
                       sec.section_number,
                       COALESCE(bp.name COLLATE DATABASE_DEFAULT, bp.code COLLATE DATABASE_DEFAULT, N'-') AS period_label,
                       st.user_id AS teacher_user_id,
                       tu.display_name AS teacher_name,
                       sp.pic AS teacher_pic
                FROM dbo.sections sec
                JOIN dbo.section_teachers st ON st.section_id = sec.id
                     AND st.active = 1
                     AND (st.starts_on IS NULL OR st.starts_on <= ?)
                     AND (st.ends_on IS NULL OR st.ends_on >= ?)
                JOIN dbo.schools sc ON sc.id = sec.school_id
                JOIN dbo.courses c ON c.id = sec.course_id
                LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                JOIN dbo.users tu ON tu.id = st.user_id
                LEFT JOIN dbo.staff_profiles sp ON sp.user_id = st.user_id
                WHERE sec.school_year_id = ?
                  AND sec.active = 1
                  AND sec.takes_attendance = 1
                """);
        List<Object> pendingParams = new ArrayList<>();
        pendingParams.add(Date.valueOf(countDate));
        pendingParams.add(Date.valueOf(countDate));
        pendingParams.add(schoolYearId);
        appendSchoolScopeClause(pendingSql, pendingParams, "sec.school_id", scope, schoolIdFilter);
        pendingSql.append(" ORDER BY sc.name, COALESCE(bp.sort_order, 999), c.course_code, sec.section_number, tu.display_name");

        List<TeacherAttestationView> pendingRows = jdbc.sql(pendingSql.toString())
                .params(pendingParams)
                .query((rs, n) -> new TeacherAttestationView(
                        null,
                        auditId,
                        rs.getLong("section_id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("section_number"),
                        rs.getString("period_label"),
                        rs.getLong("teacher_user_id"),
                        rs.getString("teacher_name"),
                        false,
                        null,
                        null,
                        0,
                        0,
                        0,
                        false,
                        null,
                        null,
                        rs.getString("teacher_pic")))
                .list();

        for (TeacherAttestationView row : pendingRows) {
            if (seenSectionTeachers.add(row.sectionId() + ":" + row.teacherUserId())) {
                combined.add(row);
            }
        }

        combined.sort(Comparator
                .comparing(TeacherAttestationView::schoolName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(TeacherAttestationView::periodLabel, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(TeacherAttestationView::courseCode, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(TeacherAttestationView::sectionNumber, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                .thenComparing(TeacherAttestationView::teacherName, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));

        return combined;
    }

    private TeacherAttestationView loadSingleAttestationView(JdbcClient jdbc, long attestationId) {
        return jdbc.sql("""
                        SELECT a.id AS attestation_id,
                               a.audit_id,
                               a.section_id,
                               a.school_id,
                               sc.name AS school_name,
                               c.course_code,
                               c.title AS course_title,
                               sec.section_number,
                               COALESCE(bp.name COLLATE DATABASE_DEFAULT, bp.code COLLATE DATABASE_DEFAULT, N'-') AS period_label,
                               a.teacher_user_id,
                               tu.display_name AS teacher_name,
                               sp.pic AS teacher_pic,
                               a.attested_at,
                               a.attendance_snapshot_sha256,
                               a.present_count,
                               a.absent_count,
                               a.tardy_count,
                               a.principal_cosigned_by_user_id,
                               cu.display_name AS cosigned_by_name,
                               a.principal_cosigned_at
                        FROM dbo.count_day_teacher_attestations a
                        JOIN dbo.sections sec ON sec.id = a.section_id
                        JOIN dbo.schools sc ON sc.id = a.school_id
                        JOIN dbo.courses c ON c.id = sec.course_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = sec.bell_period_id
                        JOIN dbo.users tu ON tu.id = a.teacher_user_id
                        LEFT JOIN dbo.staff_profiles sp ON sp.user_id = a.teacher_user_id
                        LEFT JOIN dbo.users cu ON cu.id = a.principal_cosigned_by_user_id
                        WHERE a.id = ?
                        """)
                .param(attestationId)
                .query((rs, n) -> mapAttestedView(rs))
                .single();
    }

    private static TeacherAttestationView mapAttestedView(ResultSet rs) throws SQLException {
        long id = rs.getLong("attestation_id");
        Timestamp attTs = rs.getTimestamp("attested_at");
        rs.getLong("principal_cosigned_by_user_id");
        boolean cosigned = !rs.wasNull();
        Timestamp cosignedTs = rs.getTimestamp("principal_cosigned_at");
        String sha = rs.getString("attendance_snapshot_sha256");
        return new TeacherAttestationView(
                id,
                rs.getLong("audit_id"),
                rs.getLong("section_id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("course_code"),
                rs.getString("course_title"),
                rs.getString("section_number"),
                rs.getString("period_label"),
                rs.getLong("teacher_user_id"),
                rs.getString("teacher_name"),
                true,
                attTs == null ? null : attTs.toInstant(),
                sha == null ? null : sha.trim(),
                rs.getInt("present_count"),
                rs.getInt("absent_count"),
                rs.getInt("tardy_count"),
                cosigned,
                rs.getString("cosigned_by_name"),
                cosignedTs == null ? null : cosignedTs.toInstant(),
                rs.getString("teacher_pic"));
    }

    private boolean isTeacherAssignedToSection(JdbcClient jdbc, long teacherUserId, long sectionId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.section_teachers
                        WHERE section_id = ? AND user_id = ? AND active = 1
                        """)
                .params(sectionId, teacherUserId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private SectionMarkSnapshot loadFrozenSectionMarks(
            JdbcClient jdbc, long auditId, long sectionId, LocalDate countDate) {
        record RawSectionMark(
                long studentId,
                String studentName,
                String localId,
                String markCode,
                String markLabel,
                String category,
                boolean countsAsPresent) {}

        List<RawSectionMark> raw = jdbc.sql("""
                        SELECT stu.id AS student_id,
                               CONCAT(stu.last_name, N', ', stu.first_name) AS student_name,
                               stu.sis_id,
                               COALESCE(ac.code, N'UNMARKED') AS mark_code,
                               COALESCE(ac.label, N'Unmarked') AS mark_label,
                               COALESCE(ac.category, N'unmarked') AS category,
                               COALESCE(ac.counts_as_present, 0) AS counts_as_present
                        FROM dbo.student_schedules ss
                        JOIN dbo.students stu ON stu.id = ss.student_id
                        LEFT JOIN dbo.attendance_records ar
                               ON ar.student_id = ss.student_id
                              AND ar.section_id = ss.section_id
                              AND ar.attendance_date = ?
                        LEFT JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                        WHERE ss.section_id = ?
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                          AND ss.status COLLATE DATABASE_DEFAULT <> N'dropped'
                        ORDER BY stu.last_name ASC, stu.first_name ASC, stu.id ASC
                        """)
                .params(Date.valueOf(countDate), sectionId, Date.valueOf(countDate), Date.valueOf(countDate))
                .query((rs, n) -> new RawSectionMark(
                        rs.getLong("student_id"),
                        rs.getString("student_name"),
                        rs.getString("sis_id"),
                        rs.getString("mark_code"),
                        rs.getString("mark_label"),
                        rs.getString("category"),
                        rs.getBoolean("counts_as_present")))
                .list();

        int present = 0;
        int absent = 0;
        int tardy = 0;
        List<FrozenSectionMark> marks = new ArrayList<>(raw.size());
        for (RawSectionMark row : raw) {
            marks.add(new FrozenSectionMark(
                    row.studentId(), row.studentName(), row.localId(), row.markCode(), row.markLabel()));
            String cat = row.category().toLowerCase(Locale.ROOT);
            if ("tardy".equals(cat) || "tardy_excused".equals(cat)) {
                tardy++;
            } else if (row.countsAsPresent()) {
                present++;
            } else if ("absent_unexcused".equals(cat) || "absent_excused".equals(cat) || "suspended".equals(cat)) {
                absent++;
            }
        }

        // Canonical SHA-256 sorted strictly by student_id ASC for cryptographic determinism.
        List<FrozenSectionMark> canonicalOrder = marks.stream()
                .sorted(Comparator.comparingLong(FrozenSectionMark::studentId))
                .toList();
        StringBuilder canonical = new StringBuilder(256);
        canonical.append("audit=").append(auditId)
                .append("|section=").append(sectionId)
                .append("|date=").append(countDate);
        for (FrozenSectionMark m : canonicalOrder) {
            canonical.append('\n')
                    .append(m.studentId()).append('|')
                    .append(m.localId() == null ? "" : m.localId()).append('|')
                    .append(m.markCode() == null ? "" : m.markCode());
        }

        return new SectionMarkSnapshot(
                List.copyOf(marks),
                present,
                absent,
                tardy,
                sha256Hex(canonical.toString()));
    }

    private DistrictHeader loadDistrictHeader(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (1)
                               name,
                               state_district_code,
                               street_line_1,
                               city,
                               state_code,
                               postal_code,
                               phone
                        FROM dbo.districts
                        ORDER BY id ASC
                        """)
                .query((rs, n) -> {
                    String name = rs.getString("name");
                    String code = rs.getString("state_district_code");
                    String address = formatAddress(
                            rs.getString("street_line_1"),
                            rs.getString("city"),
                            rs.getString("state_code"),
                            rs.getString("postal_code"));
                    String phone = rs.getString("phone");
                    return new DistrictHeader(
                            (name == null || name.isBlank()) ? "District" : name.trim(),
                            code == null ? "" : code.trim(),
                            "",
                            "",
                            address,
                            phone == null ? "" : phone.trim());
                })
                .optional()
                .orElseGet(() -> new DistrictHeader("District", "", "", ""));
    }

    private static void appendSchoolScopeClause(
            StringBuilder sql, List<Object> params, String columnExpr, SchoolScope scope, Long schoolIdFilter) {
        if (schoolIdFilter != null) {
            sql.append(" AND ").append(columnExpr).append(" = ?");
            params.add(schoolIdFilter);
            return;
        }
        if (!scope.districtWide()) {
            String placeholders = String.join(", ", java.util.Collections.nCopies(scope.schoolIds().size(), "?"));
            sql.append(" AND ").append(columnExpr).append(" IN (").append(placeholders).append(')');
            params.addAll(scope.schoolIds());
        }
    }

    // ---- Utility Helpers --------------------------------------------------------------------------------

    private static String normalizeCycleKind(String cycleKind) {
        if (cycleKind == null || cycleKind.isBlank()) {
            throw new IllegalArgumentException("cycleKind is required (fall_october or spring_february).");
        }
        String normalized = cycleKind.trim().toLowerCase(Locale.ROOT);
        if (!VALID_CYCLE_KINDS.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported cycleKind: " + cycleKind);
        }
        return normalized;
    }

    private static String normalizeStatusFilter(String statusFilter) {
        if (statusFilter == null || statusFilter.isBlank()) {
            return null;
        }
        String normalized = statusFilter.trim().toLowerCase(Locale.ROOT);
        if ("all".equals(normalized)) {
            return null;
        }
        return normalized;
    }

    /**
     * Checks whether {@code countDate} matches Michigan's statutory pupil membership count day
     * ({@code MCL 388.1606(8)}): 1st Wednesday of October for {@code fall_october}, or
     * 2nd Wednesday of February for {@code spring_february}.
     */
    public static boolean isStatutoryCountDate(String cycleKind, LocalDate countDate) {
        if (cycleKind == null || countDate == null) {
            return false;
        }
        String norm = cycleKind.trim().toLowerCase(Locale.ROOT);
        if ("fall_october".equals(norm)) {
            return countDate.getMonth() == Month.OCTOBER
                    && countDate.getDayOfWeek() == DayOfWeek.WEDNESDAY
                    && countDate.getDayOfMonth() <= 7;
        }
        if ("spring_february".equals(norm)) {
            return countDate.getMonth() == Month.FEBRUARY
                    && countDate.getDayOfWeek() == DayOfWeek.WEDNESDAY
                    && countDate.getDayOfMonth() >= 8
                    && countDate.getDayOfMonth() <= 14;
        }
        return false;
    }

    static String cycleLabelFor(String cycleKind) {
        if ("fall_october".equalsIgnoreCase(cycleKind)) {
            return "Fall Count Day (October)";
        }
        if ("spring_february".equalsIgnoreCase(cycleKind)) {
            return "Supplemental Count Day (February)";
        }
        return cycleKind == null ? "Count Day Audit" : cycleKind;
    }

    private static String formatAddress(String street, String city, String state, String postal) {
        StringBuilder out = new StringBuilder();
        if (street != null && !street.isBlank()) {
            out.append(street.trim());
        }
        StringBuilder cityState = new StringBuilder();
        if (city != null && !city.isBlank()) {
            cityState.append(city.trim());
        }
        if (state != null && !state.isBlank()) {
            if (!cityState.isEmpty()) {
                cityState.append(", ");
            }
            cityState.append(state.trim());
        }
        if (postal != null && !postal.isBlank()) {
            if (!cityState.isEmpty()) {
                cityState.append(' ');
            }
            cityState.append(postal.trim());
        }
        if (!cityState.isEmpty()) {
            if (!out.isEmpty()) {
                out.append(", ");
            }
            out.append(cityState);
        }
        return out.toString();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, value);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(value));
        }
    }

    private static void setNullableInt(PreparedStatement ps, int idx, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(idx, Types.INTEGER);
        } else {
            ps.setInt(idx, value);
        }
    }
}
