package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.AssignServiceProviderCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.CosignDecisionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GroupStudentSessionItem;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.LogGroupServiceSessionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.LogServiceSessionCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceComplianceDashboard;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceComplianceRow;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceDeliverySession;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.ServiceProviderAssignment;
import org.hydrogen.domain.sped.SpedAccessService.ComplianceScope;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Domain service for Phase 2 Related-Service Delivery Capture, Provider Assignments,
 * Prescribed-vs-Delivered Compliance Variance Dashboard, and Clinical Supervisor Co-Sign Queue.
 *
 * <p>All writes execute inside {@link ActorContextConnection} so SQL Server triggers record the
 * authenticated actor in {@code dbo.record_changes}. Supervisor co-signs are serialized via
 * {@link AppLockService} ({@code sped:service:cosign:{sessionId}}, 5s timeout) and strictly
 * prohibit self-cosigning.
 */
public class SpedServiceDeliveryService {

    private static final int COSIGN_LOCK_TIMEOUT_SECONDS = 5;
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final BigDecimal MAX_SESSION_MINUTES = new BigDecimal("480.00");
    private static final BigDecimal MAX_COMPLIANCE_PCT = new BigDecimal("999.99");

    public static final Set<String> VALID_DISCIPLINES = Set.of(
            "slp", "ot", "pt", "ssw", "psych", "resource", "nursing",
            "audiology", "vision", "orientation_mobility", "at_specialist", "other");

    public static final Set<String> VALID_DELIVERY_MODES = Set.of(
            "individual", "small_group", "push_in", "consult", "teletherapy");

    public static final Set<String> VALID_SESSION_STATUSES = Set.of(
            "delivered", "partial", "student_absent", "provider_absent",
            "school_closed", "field_trip_testing", "refused");

    public static final Set<String> VALID_COSIGN_STATUSES = Set.of(
            "not_required", "pending_cosign", "cosigned", "returned_for_revision");

    private final SpedAccessService accessService;
    private final AppLockService appLockService;

    public SpedServiceDeliveryService(SpedAccessService accessService, AppLockService appLockService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.appLockService = appLockService;
    }

    // ---- 1. Related-Service Provider Assignments (dbo.plan_service_providers) --------------------------

    /**
     * Assigns a related-service provider to a support plan (and optional {@code plan_service_minutes} row).
     * Requires {@code sped.manage_iep} (for IEPs) or {@code sped.manage_504} / {@code sped.manage_iep}
     * (for Section 504 plans) on this plan.
     */
    public ServiceProviderAssignment assignServiceProvider(
            DataSource ds, long actorUserId, long studentId, AssignServiceProviderCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        if (cmd.supportPlanId() <= 0 || cmd.providerUserId() <= 0) {
            throw new SpedValidationException("supportPlanId and providerUserId must be positive");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        PlanRef plan = loadPlanRef(jdbc, cmd.supportPlanId())
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + cmd.supportPlanId() + " not found"));
        if (plan.studentId() != studentId) {
            throw new SpedNotFoundException("Support plan " + cmd.supportPlanId() + " does not belong to student " + studentId);
        }
        requirePlanManageAccess(ds, actorUserId, plan);

        String discipline = normalizeEnum(cmd.discipline(), VALID_DISCIPLINES, "discipline");
        String providerNpi = cleanOptional(cmd.providerNpi(), 16);
        if (providerNpi != null && !MichiganSpecialProgramsPack.isValidNpi(providerNpi)) {
            throw new SpedValidationException("provider_npi must be a valid 10-digit Luhn-checked NPI");
        }

        if (cmd.requiresCosign()) {
            if (cmd.supervisorUserId() == null || cmd.supervisorUserId() <= 0) {
                throw new SpedValidationException("supervisor_user_id is required when requires_cosign is true");
            }
            if (cmd.supervisorUserId().longValue() == cmd.providerUserId()) {
                throw new SpedValidationException("A provider cannot be assigned as their own clinical supervisor");
            }
        } else if (cmd.supervisorUserId() != null && cmd.supervisorUserId().longValue() == cmd.providerUserId()) {
            throw new SpedValidationException("A provider cannot be assigned as their own clinical supervisor");
        }

        LocalDate startsOn = cmd.startsOn() != null ? cmd.startsOn() : LocalDate.now();
        LocalDate endsOn = cmd.endsOn();
        if (endsOn != null && endsOn.isBefore(startsOn)) {
            throw new SpedValidationException("ends_on must not precede starts_on");
        }

        if (cmd.planServiceMinutesId() != null) {
            ServiceMinutesRef psm = loadServiceMinutesRef(jdbc, cmd.planServiceMinutesId())
                    .orElseThrow(() -> new SpedNotFoundException(
                            "Plan service minutes " + cmd.planServiceMinutesId() + " not found"));
            if (psm.supportPlanId() != plan.id()) {
                throw new SpedValidationException(
                        "plan_service_minutes_id " + cmd.planServiceMinutesId() + " does not belong to plan " + plan.id());
            }
        }

        long assignmentId = inAuditedTx(ds, actorUserId, null, 0, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.plan_service_providers (
                        support_plan_id, plan_service_minutes_id, student_id, provider_user_id,
                        discipline, provider_npi, requires_cosign, supervisor_user_id,
                        starts_on, ends_on, active, assigned_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, plan.id());
                setNullableLong(ps, 2, cmd.planServiceMinutesId());
                ps.setLong(3, plan.studentId());
                ps.setLong(4, cmd.providerUserId());
                ps.setString(5, discipline);
                setNullableString(ps, 6, providerNpi);
                ps.setBoolean(7, cmd.requiresCosign());
                setNullableLong(ps, 8, cmd.supervisorUserId());
                ps.setDate(9, Date.valueOf(startsOn));
                setNullableDate(ps, 10, endsOn);
                ps.setLong(11, actorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into plan_service_providers returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return loadProviderAssignmentById(JdbcClient.create(ds), assignmentId)
                .orElseThrow(() -> new SpedNotFoundException("Service provider assignment " + assignmentId + " not found"));
    }

    /** Ends an active related-service provider assignment cleanly without deleting historical records. */
    public ServiceProviderAssignment endServiceProviderAssignment(
            DataSource ds, long actorUserId, long studentId, long assignmentId, LocalDate endsOn) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        ServiceProviderAssignment existing = loadProviderAssignmentById(jdbc, assignmentId)
                .orElseThrow(() -> new SpedNotFoundException("Service provider assignment " + assignmentId + " not found"));
        if (existing.studentId() != studentId) {
            throw new SpedNotFoundException("Service provider assignment " + assignmentId + " does not belong to student " + studentId);
        }
        PlanRef plan = loadPlanRef(jdbc, existing.supportPlanId())
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + existing.supportPlanId() + " not found"));
        requirePlanManageAccess(ds, actorUserId, plan);

        LocalDate effectiveEnd = endsOn != null ? endsOn : LocalDate.now();
        if (effectiveEnd.isBefore(existing.startsOn())) {
            effectiveEnd = existing.startsOn();
        }
        final LocalDate finalEnd = effectiveEnd;

        inAuditedTx(ds, actorUserId, null, 0, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.plan_service_providers
                    SET active = 0,
                        ends_on = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setDate(1, Date.valueOf(finalEnd));
                ps.setLong(2, assignmentId);
                ps.executeUpdate();
                return null;
            }
        });

        return loadProviderAssignmentById(JdbcClient.create(ds), assignmentId)
                .orElseThrow(() -> new SpedNotFoundException("Service provider assignment " + assignmentId + " not found"));
    }

    public List<ServiceProviderAssignment> listServiceProvidersForPlan(
            DataSource ds, long actorUserId, long studentId, long supportPlanId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, supportPlanId, SpedAccessTier.FULL_PLAN);
        return JdbcClient.create(ds)
                .sql(PROVIDER_SELECT_SQL
                        + " WHERE psp.support_plan_id = ? AND psp.student_id = ?"
                        + " ORDER BY psp.active DESC, psp.starts_on DESC, psp.id DESC")
                .params(supportPlanId, studentId)
                .query((rs, n) -> mapProviderAssignment(rs))
                .list();
    }

    // ---- 2. Individual & Group Service Delivery Capture ------------------------------------------------

    /** Logs a single-student related-service delivery session. */
    public ServiceDeliverySession logServiceSession(
            DataSource ds, long actorUserId, LogServiceSessionCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_SERVICE_DELIVERY);

        LocalDate sessionDate = requireDate(cmd.sessionDate(), "session_date");
        validateTimeRange(cmd.startTimeLocal(), cmd.endTimeLocal());
        String deliveryMode = normalizeEnum(cmd.deliveryMode(), VALID_DELIVERY_MODES, "delivery_mode");
        String sessionStatus = normalizeEnum(cmd.sessionStatus(), VALID_SESSION_STATUSES, "session_status");
        BigDecimal deliveredMinutes = validateDeliveredMinutes(cmd.deliveredMinutes());
        BigDecimal makeupOwedMinutes = validateMakeupOwedMinutes(cmd.makeupOwedMinutes());
        String missedReason = cleanOptional(cmd.missedReasonCode(), 32);
        String cptCode = cleanOptionalUpper(cmd.cptHcpcsCode(), 16);
        String icd10Code = cleanOptionalUpper(cmd.icd10Code(), 16);
        String sessionNote = cleanOptional(cmd.sessionNote(), 1000);

        JdbcClient jdbc = JdbcClient.create(ds);
        ValidatedTarget target = validateAndAuthorizeTarget(
                ds, jdbc, actorUserId, cmd.supportPlanId(), cmd.planServiceMinutesId());
        String effectiveCpt = cptCode != null ? cptCode : target.defaultCptCode();
        String cosignStatus = resolveInitialCosignStatus(
                jdbc, target.supportPlanId(), target.planServiceMinutesId(), actorUserId);

        long sessionId = inAuditedTx(ds, actorUserId, null, 0, conn -> insertSessionRow(
                conn,
                target.supportPlanId(),
                target.planServiceMinutesId(),
                target.studentId(),
                target.schoolId(),
                actorUserId,
                sessionDate,
                cmd.startTimeLocal(),
                cmd.endTimeLocal(),
                deliveryMode,
                null,
                1,
                sessionStatus,
                missedReason,
                deliveredMinutes,
                cmd.makeupSession(),
                makeupOwedMinutes,
                effectiveCpt,
                icd10Code,
                sessionNote,
                cosignStatus));

        return loadSessionById(JdbcClient.create(ds), sessionId)
                .orElseThrow(() -> new SpedNotFoundException("Service delivery session " + sessionId + " not found"));
    }

    /**
     * Atomically logs a multi-student group related-service session, linking sibling rows with a shared
     * UUID {@code group_session_key} and setting {@code group_size} to the student count (1..25).
     */
    public List<ServiceDeliverySession> logGroupServiceSession(
            DataSource ds, long actorUserId, LogGroupServiceSessionCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_SERVICE_DELIVERY);

        if (cmd.items().isEmpty()) {
            throw new SpedValidationException("At least one student item is required for a group session");
        }
        if (cmd.items().size() > 25) {
            throw new SpedValidationException("Group session size cannot exceed 25 students");
        }
        LocalDate sessionDate = requireDate(cmd.sessionDate(), "session_date");
        validateTimeRange(cmd.startTimeLocal(), cmd.endTimeLocal());
        String defaultMode = cmd.items().size() > 1 ? "small_group" : "individual";
        String deliveryMode = (cmd.deliveryMode() == null || cmd.deliveryMode().isBlank())
                ? defaultMode
                : normalizeEnum(cmd.deliveryMode(), VALID_DELIVERY_MODES, "delivery_mode");

        JdbcClient jdbc = JdbcClient.create(ds);
        record PreparedItem(
                ValidatedTarget target,
                String sessionStatus,
                String missedReason,
                BigDecimal deliveredMinutes,
                boolean makeupSession,
                BigDecimal makeupOwedMinutes,
                String cptCode,
                String icd10Code,
                String sessionNote,
                String cosignStatus) {}

        List<PreparedItem> prepared = new ArrayList<>(cmd.items().size());
        for (GroupStudentSessionItem item : cmd.items()) {
            if (item == null) {
                throw new SpedValidationException("Group session item must not be null");
            }
            ValidatedTarget target = validateAndAuthorizeTarget(
                    ds, jdbc, actorUserId, item.supportPlanId(), item.planServiceMinutesId());
            String status = normalizeEnum(item.sessionStatus(), VALID_SESSION_STATUSES, "session_status");
            BigDecimal delivered = validateDeliveredMinutes(item.deliveredMinutes());
            BigDecimal owed = validateMakeupOwedMinutes(item.makeupOwedMinutes());
            String missed = cleanOptional(item.missedReasonCode(), 32);
            String cpt = cleanOptionalUpper(item.cptHcpcsCode(), 16);
            String effectiveCpt = cpt != null ? cpt : target.defaultCptCode();
            String icd10 = cleanOptionalUpper(item.icd10Code(), 16);
            String note = cleanOptional(item.sessionNote(), 1000);
            String cosignStatus = resolveInitialCosignStatus(
                    jdbc, target.supportPlanId(), target.planServiceMinutesId(), actorUserId);
            prepared.add(new PreparedItem(
                    target, status, missed, delivered, item.makeupSession(), owed,
                    effectiveCpt, icd10, note, cosignStatus));
        }

        int groupSize = prepared.size();
        String groupKey = groupSize > 1 ? UUID.randomUUID().toString() : null;

        List<Long> createdIds = inAuditedTx(ds, actorUserId, null, 0, conn -> {
            List<Long> ids = new ArrayList<>(prepared.size());
            for (PreparedItem item : prepared) {
                long id = insertSessionRow(
                        conn,
                        item.target().supportPlanId(),
                        item.target().planServiceMinutesId(),
                        item.target().studentId(),
                        item.target().schoolId(),
                        actorUserId,
                        sessionDate,
                        cmd.startTimeLocal(),
                        cmd.endTimeLocal(),
                        deliveryMode,
                        groupKey,
                        groupSize,
                        item.sessionStatus(),
                        item.missedReason(),
                        item.deliveredMinutes(),
                        item.makeupSession(),
                        item.makeupOwedMinutes(),
                        item.cptCode(),
                        item.icd10Code(),
                        item.sessionNote(),
                        item.cosignStatus());
                ids.add(id);
            }
            return ids;
        });

        JdbcClient reader = JdbcClient.create(ds);
        List<ServiceDeliverySession> out = new ArrayList<>(createdIds.size());
        for (long id : createdIds) {
            out.add(loadSessionById(reader, id)
                    .orElseThrow(() -> new SpedNotFoundException("Service delivery session " + id + " not found")));
        }
        return List.copyOf(out);
    }

    /**
     * Soft-voids a non-claimed related-service delivery session (never hard-deletes).
     * Refuses to void any session already linked to {@code dbo.sped_medicaid_claim_lines}.
     */
    public ServiceDeliverySession voidServiceSession(
            DataSource ds, long actorUserId, long sessionId, String voidReason) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_SERVICE_DELIVERY);

        String reason = requireTrimmed(voidReason, "void_reason", 300);
        JdbcClient jdbc = JdbcClient.create(ds);
        ServiceDeliverySession existing = loadSessionById(jdbc, sessionId)
                .orElseThrow(() -> new SpedNotFoundException("Service delivery session " + sessionId + " not found"));
        requireServiceDeliveryAccessToPlan(ds, actorUserId, existing.studentId(), existing.schoolId(), existing.supportPlanId());

        if (existing.isVoided()) {
            throw new SpedValidationException("Service delivery session " + sessionId + " is already voided");
        }

        Integer claimedCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.sped_medicaid_claim_lines
                        WHERE service_delivery_session_id = ?
                        """)
                .param(sessionId)
                .query(Integer.class)
                .single();
        if (claimedCount != null && claimedCount > 0) {
            throw new SpedValidationException(
                    "Service delivery session " + sessionId + " is linked to a Medicaid claim batch and cannot be voided");
        }

        inAuditedTx(ds, actorUserId, null, 0, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.sped_service_delivery_sessions
                    SET voided_at = SYSUTCDATETIME(),
                        void_reason = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND voided_at IS NULL
                    """)) {
                ps.setString(1, reason);
                ps.setLong(2, sessionId);
                ps.executeUpdate();
                return null;
            }
        });

        return loadSessionById(JdbcClient.create(ds), sessionId)
                .orElseThrow(() -> new SpedNotFoundException("Service delivery session " + sessionId + " not found"));
    }

    public List<ServiceDeliverySession> listSessionsForPlan(
            DataSource ds, long actorUserId, long studentId, long supportPlanId, boolean includeVoided) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, supportPlanId, SpedAccessTier.FULL_PLAN);
        String sql = SESSION_SELECT_SQL
                + " WHERE s.support_plan_id = ? AND s.student_id = ?"
                + (includeVoided ? "" : " AND s.voided_at IS NULL")
                + " ORDER BY s.session_date DESC, s.id DESC";
        return JdbcClient.create(ds)
                .sql(sql)
                .params(supportPlanId, studentId)
                .query((rs, n) -> mapSession(rs))
                .list();
    }

    // ---- 3. Prescribed-vs-Delivered Compliance Variance Dashboard --------------------------------------

    /**
     * Computes prescribed-vs-delivered compliance variance ({@code delivered_minutes / prescribed_minutes} %)
     * and makeup-minute balances across active {@code dbo.plan_service_minutes} rows visible to {@code actorUserId}.
     */
    public ServiceComplianceDashboard loadComplianceDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolIdFilter,
            Long providerUserIdFilter,
            LocalDate fromDate,
            LocalDate toDate) {
        Objects.requireNonNull(ds, "ds");
        ComplianceScope scope = resolveDashboardScope(ds, actorUserId);
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException("User " + actorUserId + " lacks service delivery compliance access");
        }
        if (schoolIdFilter != null && schoolIdFilter > 0 && scope.hasEnrollmentReach() && !scope.coversSchool(schoolIdFilter)) {
            throw new SpedAccessDeniedException("User " + actorUserId + " cannot view school " + schoolIdFilter);
        }

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT psm.id AS plan_service_minutes_id,
                       psm.support_plan_id,
                       sp.student_id,
                       st.sis_id,
                       st.first_name,
                       st.last_name,
                       sp.school_id,
                       sc.name AS school_name,
                       psm.service_type,
                       psm.service_category,
                       psm.provider_discipline,
                       psm.primary_provider_user_id,
                       pu.display_name AS primary_provider_name,
                       psm.minutes_per_period,
                       psm.frequency_unit,
                       COALESCE(sd.session_count, 0) AS session_count,
                       COALESCE(sd.delivered_minutes, CAST(0.00 AS DECIMAL(9,2))) AS delivered_minutes,
                       COALESCE(sd.makeup_owed_minutes, CAST(0.00 AS DECIMAL(9,2))) AS makeup_owed_minutes,
                       COALESCE(sd.pending_cosign_count, 0) AS pending_cosign_count
                FROM dbo.plan_service_minutes psm
                JOIN dbo.support_plans sp ON sp.id = psm.support_plan_id
                JOIN dbo.students st ON st.id = sp.student_id
                JOIN dbo.schools sc ON sc.id = sp.school_id
                LEFT JOIN dbo.users pu ON pu.id = psm.primary_provider_user_id
                OUTER APPLY (
                    SELECT COUNT(*) AS session_count,
                           CAST(COALESCE(SUM(s.delivered_minutes), 0.00) AS DECIMAL(9,2)) AS delivered_minutes,
                           CAST(COALESCE(SUM(s.makeup_owed_minutes), 0.00) AS DECIMAL(9,2)) AS makeup_owed_minutes,
                           SUM(CASE WHEN s.cosign_status = N'pending_cosign' THEN 1 ELSE 0 END) AS pending_cosign_count
                    FROM dbo.sped_service_delivery_sessions s
                    WHERE s.plan_service_minutes_id = psm.id
                      AND s.voided_at IS NULL
                """);
        if (fromDate != null) {
            sql.append(" AND s.session_date >= ?");
            params.add(Date.valueOf(fromDate));
        }
        if (toDate != null) {
            sql.append(" AND s.session_date <= ?");
            params.add(Date.valueOf(toDate));
        }
        sql.append("""
                ) sd
                WHERE sp.status = N'active'
                  AND psm.active = 1
                """);

        if (!appendPlanScope(sql, params, scope, actorUserId, "sp.school_id", "sp.id", "sp.case_manager_user_id")) {
            return new ServiceComplianceDashboard(0, 0, ZERO, ZERO, ZERO, 0, List.of());
        }
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND sp.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (providerUserIdFilter != null && providerUserIdFilter > 0) {
            sql.append("""
                     AND (psm.primary_provider_user_id = ?
                          OR EXISTS (
                              SELECT 1 FROM dbo.plan_service_providers psp
                              WHERE psp.support_plan_id = sp.id
                                AND psp.provider_user_id = ?
                                AND psp.active = 1
                                AND (psp.plan_service_minutes_id IS NULL OR psp.plan_service_minutes_id = psm.id)
                          ))
                    """);
            params.add(providerUserIdFilter);
            params.add(providerUserIdFilter);
        }
        sql.append(" ORDER BY st.last_name ASC, st.first_name ASC, psm.id ASC");

        List<ServiceComplianceRow> rows = JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    BigDecimal prescribed = scale2(rs.getBigDecimal("minutes_per_period"));
                    BigDecimal delivered = scale2(rs.getBigDecimal("delivered_minutes"));
                    BigDecimal makeupOwed = scale2(rs.getBigDecimal("makeup_owed_minutes"));
                    BigDecimal variance = delivered.subtract(prescribed).setScale(2, RoundingMode.HALF_UP);
                    BigDecimal pct = computeCompliancePct(delivered, prescribed);
                    return new ServiceComplianceRow(
                            rs.getLong("plan_service_minutes_id"),
                            rs.getLong("support_plan_id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getString("service_type"),
                            rs.getString("service_category"),
                            rs.getString("provider_discipline"),
                            nullableLong(rs, "primary_provider_user_id"),
                            rs.getString("primary_provider_name"),
                            prescribed,
                            rs.getString("frequency_unit"),
                            rs.getInt("session_count"),
                            delivered,
                            makeupOwed,
                            variance,
                            pct,
                            rs.getInt("pending_cosign_count"));
                })
                .list();

        BigDecimal totalPrescribed = ZERO;
        BigDecimal totalDelivered = ZERO;
        BigDecimal totalMakeupOwed = ZERO;
        int belowTarget = 0;
        int pendingCosign = 0;
        for (ServiceComplianceRow row : rows) {
            totalPrescribed = totalPrescribed.add(row.prescribedMinutesPerPeriod());
            totalDelivered = totalDelivered.add(row.deliveredMinutes());
            totalMakeupOwed = totalMakeupOwed.add(row.makeupOwedMinutes());
            if (row.compliancePct().compareTo(HUNDRED) < 0 || row.makeupOwedMinutes().compareTo(ZERO) > 0) {
                belowTarget++;
            }
            pendingCosign += row.pendingCosignCount();
        }

        return new ServiceComplianceDashboard(
                rows.size(),
                belowTarget,
                totalPrescribed.setScale(2, RoundingMode.HALF_UP),
                totalDelivered.setScale(2, RoundingMode.HALF_UP),
                totalMakeupOwed.setScale(2, RoundingMode.HALF_UP),
                pendingCosign,
                rows);
    }

    // ---- 4. Clinical Supervisor Co-Sign Queue ----------------------------------------------------------

    /** Lists non-voided sessions awaiting clinical supervisor co-sign within {@code actorUserId}'s scope. */
    public List<ServiceDeliverySession> listPendingCosignQueue(
            DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_SERVICE_COSIGN);
        ComplianceScope scope = accessService.resolveComplianceScope(ds, actorUserId, SpedAccessService.PERM_SERVICE_COSIGN);

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(SESSION_SELECT_SQL)
                .append(" WHERE s.voided_at IS NULL AND s.cosign_status = N'pending_cosign'");
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND s.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (scope.districtWide()) {
            // District-wide clinical supervisor sees all pending sessions across district.
        } else if (!scope.schoolIds().isEmpty()) {
            sql.append(" AND (s.school_id IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(") OR EXISTS (SELECT 1 FROM dbo.plan_service_providers psp"
                    + " WHERE psp.support_plan_id = s.support_plan_id"
                    + "   AND psp.provider_user_id = s.provider_user_id"
                    + "   AND psp.supervisor_user_id = ?"
                    + "   AND psp.active = 1))");
            params.addAll(scope.schoolIds());
            params.add(actorUserId);
        } else {
            // Supervisor with reach = 'none' sees only supervisees explicitly linked on plan_service_providers.
            sql.append(" AND EXISTS (SELECT 1 FROM dbo.plan_service_providers psp"
                    + " WHERE psp.support_plan_id = s.support_plan_id"
                    + "   AND psp.provider_user_id = s.provider_user_id"
                    + "   AND psp.supervisor_user_id = ?"
                    + "   AND psp.active = 1)");
            params.add(actorUserId);
        }
        sql.append(" ORDER BY s.session_date ASC, s.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapSession(rs))
                .list();
    }

    /** Convenience overload to approve or return a pending service session for clinical revision. */
    public ServiceDeliverySession cosignSession(DataSource ds, long actorUserId, long sessionId, boolean approve) {
        return cosignSession(ds, actorUserId, sessionId, new CosignDecisionCommand(approve, null));
    }

    /**
     * Approves ({@code cosigned}) or returns ({@code returned_for_revision}) a pending supervised session.
     * Serialized via {@link AppLockService} ({@code sped:service:cosign:{sessionId}}, 5s) and strictly blocks
     * self-cosigning ({@code provider_user_id == actorUserId}).
     */
    public ServiceDeliverySession cosignSession(
            DataSource ds, long actorUserId, long sessionId, CosignDecisionCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_SERVICE_COSIGN);

        String supervisorNote = cleanOptional(cmd.supervisorNote(), 400);
        String lockKey = "sped:service:cosign:" + sessionId;

        inAuditedTx(ds, actorUserId, lockKey, COSIGN_LOCK_TIMEOUT_SECONDS, conn -> {
            ServiceDeliverySession session = loadSessionByIdOnConn(conn, sessionId)
                    .orElseThrow(() -> new SpedNotFoundException("Service delivery session " + sessionId + " not found"));
            if (session.isVoided()) {
                throw new SpedValidationException("Cannot co-sign a voided service delivery session");
            }
            if (session.providerUserId() == actorUserId) {
                throw new SpedValidationException("Clinical supervisor cannot co-sign their own service delivery session");
            }
            if (!"pending_cosign".equalsIgnoreCase(session.cosignStatus())) {
                throw new SpedValidationException(
                        "Service delivery session " + sessionId + " is not pending co-sign (status=" + session.cosignStatus() + ")");
            }
            if (!canSupervisorCosignSession(ds, conn, actorUserId, session)) {
                throw new SpedAccessDeniedException(
                        "User " + actorUserId + " is not authorized to co-sign service session " + sessionId);
            }

            String nextStatus = cmd.approve() ? "cosigned" : "returned_for_revision";
            String updatedNote = session.sessionNote();
            if (supervisorNote != null) {
                String prefix = cmd.approve() ? "[Supervisor Note] " : "[Returned for Revision] ";
                String combined = (updatedNote == null || updatedNote.isBlank())
                        ? prefix + supervisorNote
                        : updatedNote + "\n" + prefix + supervisorNote;
                updatedNote = combined.length() > 1000 ? combined.substring(0, 1000) : combined;
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.sped_service_delivery_sessions
                    SET cosign_status = ?,
                        cosigned_by_user_id = ?,
                        cosigned_at = SYSUTCDATETIME(),
                        session_note = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND cosign_status = N'pending_cosign'
                      AND voided_at IS NULL
                    """)) {
                ps.setString(1, nextStatus);
                ps.setLong(2, actorUserId);
                setNullableString(ps, 3, updatedNote);
                ps.setLong(4, sessionId);
                int updated = ps.executeUpdate();
                if (updated == 0) {
                    throw new SpedValidationException("Service delivery session " + sessionId + " could not be co-signed");
                }
            }
            return null;
        });

        return loadSessionById(JdbcClient.create(ds), sessionId)
                .orElseThrow(() -> new SpedNotFoundException("Service delivery session " + sessionId + " not found"));
    }

    // ---- Internal helpers ------------------------------------------------------------------------------

    private record PlanRef(long id, long studentId, long schoolId, String planType, String status) {}

    private record ServiceMinutesRef(long id, long supportPlanId, String defaultCptCode, boolean active) {}

    private record ValidatedTarget(
            long supportPlanId,
            long planServiceMinutesId,
            long studentId,
            long schoolId,
            String defaultCptCode) {}

    private ValidatedTarget validateAndAuthorizeTarget(
            DataSource ds, JdbcClient jdbc, long actorUserId, long supportPlanId, long planServiceMinutesId) {
        if (supportPlanId <= 0 || planServiceMinutesId <= 0) {
            throw new SpedValidationException("supportPlanId and planServiceMinutesId must be positive");
        }
        PlanRef plan = loadPlanRef(jdbc, supportPlanId)
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + supportPlanId + " not found"));
        if ("exited".equalsIgnoreCase(plan.status())) {
            throw new SpedValidationException("Cannot log related services on an exited support plan");
        }
        ServiceMinutesRef psm = loadServiceMinutesRef(jdbc, planServiceMinutesId)
                .orElseThrow(() -> new SpedNotFoundException("Plan service minutes " + planServiceMinutesId + " not found"));
        if (psm.supportPlanId() != plan.id()) {
            throw new SpedValidationException(
                    "plan_service_minutes_id " + planServiceMinutesId + " does not belong to support plan " + plan.id());
        }
        requireServiceDeliveryAccessToPlan(ds, actorUserId, plan.studentId(), plan.schoolId(), plan.id());
        return new ValidatedTarget(plan.id(), psm.id(), plan.studentId(), plan.schoolId(), psm.defaultCptCode());
    }

    private void requirePlanManageAccess(DataSource ds, long actorUserId, PlanRef plan) {
        SpedAccessDecision decision = accessService.requirePlanTier(
                ds, actorUserId, plan.studentId(), plan.id(), SpedAccessTier.FULL_PLAN);
        boolean allowed = "iep".equalsIgnoreCase(plan.planType())
                ? decision.canManageIep()
                : (decision.canManage504() || decision.canManageIep());
        if (!allowed) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks manage permission for support plan " + plan.id());
        }
    }

    private void requireServiceDeliveryAccessToPlan(
            DataSource ds, long actorUserId, long studentId, long schoolId, long supportPlanId) {
        SpedAccessDecision decision = accessService.evaluatePlanAccess(ds, actorUserId, studentId, supportPlanId);
        if (decision.tier().canViewFullPlan()) {
            return;
        }
        if (accessService.hasStudentComplianceAccess(
                ds, actorUserId, studentId, schoolId, SpedAccessService.PERM_SERVICE_DELIVERY)) {
            return;
        }
        throw new SpedAccessDeniedException(
                "User " + actorUserId + " lacks service delivery access to support plan " + supportPlanId);
    }

    private boolean canSupervisorCosignSession(
            DataSource ds, Connection conn, long actorUserId, ServiceDeliverySession session) throws SQLException {
        ComplianceScope scope = accessService.resolveComplianceScope(ds, actorUserId, SpedAccessService.PERM_SERVICE_COSIGN);
        if (scope.coversSchool(session.schoolId())) {
            return true;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.plan_service_providers psp
                WHERE psp.support_plan_id = ?
                  AND psp.provider_user_id = ?
                  AND psp.supervisor_user_id = ?
                  AND psp.active = 1
                """)) {
            ps.setLong(1, session.supportPlanId());
            ps.setLong(2, session.providerUserId());
            ps.setLong(3, actorUserId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private ComplianceScope resolveDashboardScope(DataSource ds, long actorUserId) {
        ComplianceScope scope = accessService.resolveComplianceScope(
                ds, actorUserId, SpedAccessService.PERM_SERVICE_DELIVERY);
        if (scope.hasAccess()) {
            return scope;
        }
        scope = accessService.resolveComplianceScope(ds, actorUserId, SpedAccessService.PERM_VIEW_PLANS);
        if (scope.hasAccess()) {
            return scope;
        }
        return accessService.resolveComplianceScope(ds, actorUserId, SpedAccessService.PERM_SERVICE_COSIGN);
    }

    private static String resolveInitialCosignStatus(
            JdbcClient jdbc, long supportPlanId, long planServiceMinutesId, long providerUserId) {
        Integer requiresCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.plan_service_providers psp
                        WHERE psp.support_plan_id = ?
                          AND psp.provider_user_id = ?
                          AND psp.active = 1
                          AND psp.requires_cosign = 1
                          AND (psp.plan_service_minutes_id IS NULL OR psp.plan_service_minutes_id = ?)
                        """)
                .params(supportPlanId, providerUserId, planServiceMinutesId)
                .query(Integer.class)
                .single();
        return (requiresCount != null && requiresCount > 0) ? "pending_cosign" : "not_required";
    }

    private static long insertSessionRow(
            Connection conn,
            long supportPlanId,
            long planServiceMinutesId,
            long studentId,
            long schoolId,
            long providerUserId,
            LocalDate sessionDate,
            LocalTime startTimeLocal,
            LocalTime endTimeLocal,
            String deliveryMode,
            String groupSessionKey,
            int groupSize,
            String sessionStatus,
            String missedReasonCode,
            BigDecimal deliveredMinutes,
            boolean makeupSession,
            BigDecimal makeupOwedMinutes,
            String cptHcpcsCode,
            String icd10Code,
            String sessionNote,
            String cosignStatus) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.sped_service_delivery_sessions (
                    support_plan_id, plan_service_minutes_id, student_id, school_id, provider_user_id,
                    session_date, start_time_local, end_time_local, delivery_mode, group_session_key,
                    group_size, session_status, missed_reason_code, delivered_minutes, is_makeup_session,
                    makeup_owed_minutes, cpt_hcpcs_code, icd10_code, session_note, cosign_status
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, supportPlanId);
            ps.setLong(2, planServiceMinutesId);
            ps.setLong(3, studentId);
            ps.setLong(4, schoolId);
            ps.setLong(5, providerUserId);
            ps.setDate(6, Date.valueOf(sessionDate));
            setNullableTime(ps, 7, startTimeLocal);
            setNullableTime(ps, 8, endTimeLocal);
            ps.setString(9, deliveryMode);
            setNullableString(ps, 10, groupSessionKey);
            ps.setInt(11, groupSize);
            ps.setString(12, sessionStatus);
            setNullableString(ps, 13, missedReasonCode);
            ps.setBigDecimal(14, deliveredMinutes);
            ps.setBoolean(15, makeupSession);
            ps.setBigDecimal(16, makeupOwedMinutes);
            setNullableString(ps, 17, cptHcpcsCode);
            setNullableString(ps, 18, icd10Code);
            setNullableString(ps, 19, sessionNote);
            ps.setString(20, cosignStatus);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("Insert into sped_service_delivery_sessions returned no key");
                }
                return keys.getLong(1);
            }
        }
    }

    private Optional<PlanRef> loadPlanRef(JdbcClient jdbc, long planId) {
        return jdbc.sql("SELECT id, student_id, school_id, plan_type, status FROM dbo.support_plans WHERE id = ?")
                .param(planId)
                .query((rs, n) -> new PlanRef(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getString("plan_type"),
                        rs.getString("status")))
                .optional();
    }

    private Optional<ServiceMinutesRef> loadServiceMinutesRef(JdbcClient jdbc, long psmId) {
        return jdbc.sql("SELECT id, support_plan_id, default_cpt_code, active FROM dbo.plan_service_minutes WHERE id = ?")
                .param(psmId)
                .query((rs, n) -> new ServiceMinutesRef(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getString("default_cpt_code"),
                        rs.getBoolean("active")))
                .optional();
    }

    private Optional<ServiceProviderAssignment> loadProviderAssignmentById(JdbcClient jdbc, long id) {
        return jdbc.sql(PROVIDER_SELECT_SQL + " WHERE psp.id = ?")
                .param(id)
                .query((rs, n) -> mapProviderAssignment(rs))
                .optional();
    }

    private Optional<ServiceDeliverySession> loadSessionById(JdbcClient jdbc, long id) {
        return jdbc.sql(SESSION_SELECT_SQL + " WHERE s.id = ?")
                .param(id)
                .query((rs, n) -> mapSession(rs))
                .optional();
    }

    private Optional<ServiceDeliverySession> loadSessionByIdOnConn(Connection conn, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(SESSION_SELECT_SQL + " WHERE s.id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapSession(rs)) : Optional.empty();
            }
        }
    }

    private <T> T inAuditedTx(
            DataSource ds,
            long actorUserId,
            String lockKey,
            int lockTimeoutSeconds,
            ActorContextConnection.ConnectionCallback<T> work) {
        if (lockKey != null && appLockService != null) {
            return appLockService.withTransactionLock(ds, lockKey, lockTimeoutSeconds, jdbc -> {
                try {
                    return new ActorContextConnection(ds).callAs(actorUserId, work);
                } catch (SQLException e) {
                    throw new IllegalStateException("Service delivery database write failed", e);
                }
            });
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Service delivery database write failed", e);
            }
        });
    }

    private static final String PROVIDER_SELECT_SQL = """
            SELECT psp.id,
                   psp.support_plan_id,
                   psp.plan_service_minutes_id,
                   psp.student_id,
                   st.sis_id,
                   st.first_name,
                   st.last_name,
                   sp.school_id,
                   psp.provider_user_id,
                   pu.display_name AS provider_display_name,
                   psp.discipline,
                   psp.provider_npi,
                   psp.requires_cosign,
                   psp.supervisor_user_id,
                   su.display_name AS supervisor_display_name,
                   psp.starts_on,
                   psp.ends_on,
                   psp.active,
                   psp.assigned_by_user_id,
                   psp.created_at,
                   psp.updated_at
            FROM dbo.plan_service_providers psp
            JOIN dbo.support_plans sp ON sp.id = psp.support_plan_id
            JOIN dbo.students st ON st.id = psp.student_id
            JOIN dbo.users pu ON pu.id = psp.provider_user_id
            LEFT JOIN dbo.users su ON su.id = psp.supervisor_user_id
            """;

    private static final String SESSION_SELECT_SQL = """
            SELECT s.id,
                   s.support_plan_id,
                   s.plan_service_minutes_id,
                   s.student_id,
                   st.sis_id,
                   st.first_name,
                   st.last_name,
                   s.school_id,
                   s.provider_user_id,
                   pu.display_name AS provider_display_name,
                   psm.service_type,
                   psm.provider_discipline,
                   s.session_date,
                   s.start_time_local,
                   s.end_time_local,
                   s.delivery_mode,
                   s.group_session_key,
                   s.group_size,
                   s.session_status,
                   s.missed_reason_code,
                   s.delivered_minutes,
                   s.is_makeup_session,
                   s.makeup_owed_minutes,
                   s.cpt_hcpcs_code,
                   s.icd10_code,
                   s.session_note,
                   s.cosign_status,
                   s.cosigned_by_user_id,
                   cu.display_name AS cosigned_by_name,
                   s.cosigned_at,
                   s.voided_at,
                   s.void_reason,
                   s.created_at,
                   s.updated_at
            FROM dbo.sped_service_delivery_sessions s
            JOIN dbo.students st ON st.id = s.student_id
            JOIN dbo.plan_service_minutes psm ON psm.id = s.plan_service_minutes_id
            JOIN dbo.users pu ON pu.id = s.provider_user_id
            LEFT JOIN dbo.users cu ON cu.id = s.cosigned_by_user_id
            """;

    private static ServiceProviderAssignment mapProviderAssignment(ResultSet rs) throws SQLException {
        return new ServiceProviderAssignment(
                rs.getLong("id"),
                rs.getLong("support_plan_id"),
                nullableLong(rs, "plan_service_minutes_id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getLong("school_id"),
                rs.getLong("provider_user_id"),
                rs.getString("provider_display_name"),
                rs.getString("discipline"),
                rs.getString("provider_npi"),
                rs.getBoolean("requires_cosign"),
                nullableLong(rs, "supervisor_user_id"),
                rs.getString("supervisor_display_name"),
                localDate(rs.getDate("starts_on")),
                localDate(rs.getDate("ends_on")),
                rs.getBoolean("active"),
                nullableLong(rs, "assigned_by_user_id"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static ServiceDeliverySession mapSession(ResultSet rs) throws SQLException {
        return new ServiceDeliverySession(
                rs.getLong("id"),
                rs.getLong("support_plan_id"),
                rs.getLong("plan_service_minutes_id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getLong("school_id"),
                rs.getLong("provider_user_id"),
                rs.getString("provider_display_name"),
                rs.getString("service_type"),
                rs.getString("provider_discipline"),
                localDate(rs.getDate("session_date")),
                localTime(rs.getTime("start_time_local")),
                localTime(rs.getTime("end_time_local")),
                rs.getString("delivery_mode"),
                rs.getString("group_session_key"),
                rs.getInt("group_size"),
                rs.getString("session_status"),
                rs.getString("missed_reason_code"),
                scale2(rs.getBigDecimal("delivered_minutes")),
                rs.getBoolean("is_makeup_session"),
                scale2(rs.getBigDecimal("makeup_owed_minutes")),
                rs.getString("cpt_hcpcs_code"),
                rs.getString("icd10_code"),
                rs.getString("session_note"),
                rs.getString("cosign_status"),
                nullableLong(rs, "cosigned_by_user_id"),
                rs.getString("cosigned_by_name"),
                utcInstant(rs, "cosigned_at"),
                utcInstant(rs, "voided_at"),
                rs.getString("void_reason"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static BigDecimal computeCompliancePct(BigDecimal delivered, BigDecimal prescribed) {
        if (prescribed == null || prescribed.compareTo(BigDecimal.ZERO) <= 0) {
            return HUNDRED;
        }
        BigDecimal pct = delivered.multiply(HUNDRED).divide(prescribed, 2, RoundingMode.HALF_UP);
        return pct.compareTo(MAX_COMPLIANCE_PCT) > 0 ? MAX_COMPLIANCE_PCT : pct;
    }

    private static boolean appendPlanScope(
            StringBuilder sql,
            List<Object> params,
            ComplianceScope scope,
            long userId,
            String schoolCol,
            String planIdCol,
            String caseMgrCol) {
        if (scope.districtWide()) {
            return true;
        }
        if (!scope.schoolIds().isEmpty()) {
            sql.append(" AND ").append(schoolCol).append(" IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
            return true;
        }
        if (scope.caseloadOnly()) {
            sql.append(" AND ").append(caseMgrCol).append(" = ?");
            params.add(userId);
            return true;
        }
        if (scope.providerOnly()) {
            if (scope.assignedPlanIds().isEmpty()) {
                return false;
            }
            sql.append(" AND ").append(planIdCol).append(" IN (");
            appendPlaceholders(sql, scope.assignedPlanIds().size());
            sql.append(")");
            params.addAll(scope.assignedPlanIds());
            return true;
        }
        return false;
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
    }

    private static LocalDate requireDate(LocalDate date, String field) {
        if (date == null) {
            throw new SpedValidationException(field + " is required");
        }
        return date;
    }

    private static void validateTimeRange(LocalTime start, LocalTime end) {
        if (start != null && end != null && end.isBefore(start)) {
            throw new SpedValidationException("end_time_local must not precede start_time_local");
        }
    }

    private static BigDecimal validateDeliveredMinutes(BigDecimal raw) {
        if (raw == null) {
            throw new SpedValidationException("delivered_minutes is required");
        }
        BigDecimal scaled = raw.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(BigDecimal.ZERO) < 0 || scaled.compareTo(MAX_SESSION_MINUTES) > 0) {
            throw new SpedValidationException("delivered_minutes must be between 0.00 and 480.00");
        }
        return scaled;
    }

    private static BigDecimal validateMakeupOwedMinutes(BigDecimal raw) {
        if (raw == null) {
            return ZERO;
        }
        BigDecimal scaled = raw.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(BigDecimal.ZERO) < 0 || scaled.compareTo(MAX_SESSION_MINUTES) > 0) {
            throw new SpedValidationException("makeup_owed_minutes must be between 0.00 and 480.00");
        }
        return scaled;
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String field) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(norm)) {
            throw new SpedValidationException("Invalid " + field + ": " + raw);
        }
        return norm;
    }

    private static String requireTrimmed(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new SpedValidationException(field + " must be at most " + maxLen + " characters");
        }
        return trimmed;
    }

    private static String cleanOptional(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new SpedValidationException("Field exceeds maximum length of " + maxLen);
        }
        return trimmed;
    }

    private static String cleanOptionalUpper(String raw, int maxLen) {
        String clean = cleanOptional(raw, maxLen);
        return clean == null ? null : clean.toUpperCase(Locale.ROOT);
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v == null ? ZERO : v.setScale(2, RoundingMode.HALF_UP);
    }

    private static LocalDate localDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static LocalTime localTime(Time t) {
        return t == null ? null : t.toLocalTime();
    }

    private static Instant utcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(val));
        }
    }

    private static void setNullableTime(PreparedStatement ps, int idx, LocalTime val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.TIME);
        } else {
            ps.setTime(idx, Time.valueOf(val.withNano(0)));
        }
    }
}
