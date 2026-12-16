package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.sped.SpedAccessService.ComplianceScope;
import org.hydrogen.domain.sped.SpecialProgramsModels.CompleteMdrDeterminationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.MdrRemovalMonitoringStatus;
import org.hydrogen.domain.sped.SpecialProgramsModels.SaveBehaviorPlanCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedBehaviorPlan;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedMdrReview;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.MdrEvaluationInput;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.MdrEvaluationResult;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Phase 1 Functional Behavioral Assessments (FBA), Behavior Intervention Plans (BIP),
 * live {@code V014} {@code dbo.discipline_actions} cumulative {@code removal_days} monitoring, automatic
 * {@code dbo.sped_mdr_reviews} opening at {@code >= 10.00} removal days with a {@code +10 school days}
 * MARSE hearing deadline, IDEA 2-prong MDR determination + 45-school-day IAES validation via
 * {@link SpecialProgramsCompliancePack}, and write-back to {@code dbo.discipline_actions}.
 */
public class SpedBehaviorMdrService {

    private static final int LOCK_TIMEOUT_SECONDS = 10;
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static final Set<String> VALID_PLAN_KINDS = Set.of("fba", "bip", "fba_bip");
    public static final Set<String> VALID_BEHAVIOR_STATUSES = Set.of("draft", "active", "revised", "discontinued");
    public static final Set<String> VALID_MDR_STATUSES = Set.of("open", "scheduled", "completed", "cancelled");

    private final SpedAccessService accessService;
    private final SpedDistrictSettingsService settingsService;
    private final AppLockService appLockService;

    public SpedBehaviorMdrService(
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            AppLockService appLockService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.appLockService = appLockService;
    }

    // ---- FBA / BIP Authoring ---------------------------------------------------------------------------

    /** Creates or updates an FBA/BIP behavior plan linked to a support plan. */
    public SpedBehaviorPlan saveBehaviorPlan(DataSource ds, long actorUserId, SaveBehaviorPlanCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String kind = normalizeEnum(cmd.planKind(), VALID_PLAN_KINDS, "plan_kind");
        String status = cmd.status() == null || cmd.status().isBlank()
                ? "draft"
                : normalizeEnum(cmd.status(), VALID_BEHAVIOR_STATUSES, "status");
        String targetsJson = validateJsonOrDefault(cmd.targetBehaviorsJson(), "[]", "target_behaviors_json");
        String hypFunc = cleanMax(cmd.hypothesizedFunction(), 1000);
        String prevention = cleanMax(cmd.preventionStrategies(), 2000);
        String replacement = cleanMax(cmd.replacementBehaviors(), 2000);
        String consequences = cleanMax(cmd.responseConsequences(), 2000);
        String crisis = cleanMax(cmd.crisisSafetyProtocol(), 2000);

        JdbcClient jdbc = JdbcClient.create(ds);
        record PlanHead(long schoolId, String planType) {}
        PlanHead head = jdbc.sql("SELECT school_id, plan_type FROM dbo.support_plans WHERE id = ? AND student_id = ?")
                .params(cmd.supportPlanId(), cmd.studentId())
                .query((rs, n) -> new PlanHead(rs.getLong("school_id"), rs.getString("plan_type")))
                .optional()
                .orElseThrow(() -> new SpedNotFoundException(
                        "Support plan " + cmd.supportPlanId() + " not found for student " + cmd.studentId()));

        boolean allowedByMdr = accessService.hasStudentComplianceAccess(
                ds, actorUserId, cmd.studentId(), head.schoolId(), SpedAccessService.PERM_MDR_MANAGE);
        SpedAccessDecision planDecision = accessService.evaluatePlanAccess(
                ds, actorUserId, cmd.studentId(), cmd.supportPlanId());
        if (!allowedByMdr && !planDecision.canManagePlanType(head.planType())) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks permission to author FBA/BIP on plan " + cmd.supportPlanId());
        }

        long savedId = inAuditedTx(ds, actorUserId, null, conn -> {
            if (cmd.id() == null) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.sped_behavior_plans (
                            support_plan_id, student_id, plan_kind, status, effective_on, review_due_on,
                            target_behaviors_json, hypothesized_function, prevention_strategies,
                            replacement_behaviors, response_consequences, crisis_safety_protocol,
                            applies_to_host_schools, authored_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, cmd.supportPlanId());
                    ps.setLong(2, cmd.studentId());
                    ps.setString(3, kind);
                    ps.setString(4, status);
                    setNullableDate(ps, 5, cmd.effectiveOn());
                    setNullableDate(ps, 6, cmd.reviewDueOn());
                    ps.setString(7, targetsJson);
                    setNullableString(ps, 8, hypFunc);
                    setNullableString(ps, 9, prevention);
                    setNullableString(ps, 10, replacement);
                    setNullableString(ps, 11, consequences);
                    setNullableString(ps, 12, crisis);
                    ps.setBoolean(13, cmd.appliesToHostSchools());
                    ps.setLong(14, actorUserId);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into sped_behavior_plans returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            } else {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.sped_behavior_plans
                        SET plan_kind = ?,
                            status = ?,
                            effective_on = ?,
                            review_due_on = ?,
                            target_behaviors_json = ?,
                            hypothesized_function = ?,
                            prevention_strategies = ?,
                            replacement_behaviors = ?,
                            response_consequences = ?,
                            crisis_safety_protocol = ?,
                            applies_to_host_schools = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND support_plan_id = ? AND student_id = ?
                        """)) {
                    ps.setString(1, kind);
                    ps.setString(2, status);
                    setNullableDate(ps, 3, cmd.effectiveOn());
                    setNullableDate(ps, 4, cmd.reviewDueOn());
                    ps.setString(5, targetsJson);
                    setNullableString(ps, 6, hypFunc);
                    setNullableString(ps, 7, prevention);
                    setNullableString(ps, 8, replacement);
                    setNullableString(ps, 9, consequences);
                    setNullableString(ps, 10, crisis);
                    ps.setBoolean(11, cmd.appliesToHostSchools());
                    ps.setLong(12, cmd.id());
                    ps.setLong(13, cmd.supportPlanId());
                    ps.setLong(14, cmd.studentId());
                    if (ps.executeUpdate() == 0) {
                        throw new SpedNotFoundException("Behavior plan " + cmd.id() + " not found on plan " + cmd.supportPlanId());
                    }
                    return cmd.id();
                }
            }
        });

        return loadBehaviorPlanById(JdbcClient.create(ds), savedId)
                .orElseThrow(() -> new SpedNotFoundException("Behavior plan " + savedId + " not found"));
    }

    public List<SpedBehaviorPlan> listBehaviorPlansForPlan(
            DataSource ds, long actorUserId, long studentId, long supportPlanId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, supportPlanId, SpedAccessTier.FULL_PLAN);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT bp.id, bp.support_plan_id, bp.student_id, bp.plan_kind, bp.status,
                               bp.effective_on, bp.review_due_on, bp.target_behaviors_json,
                               bp.hypothesized_function, bp.prevention_strategies, bp.replacement_behaviors,
                               bp.response_consequences, bp.crisis_safety_protocol, bp.applies_to_host_schools,
                               bp.authored_by_user_id, u.display_name AS authored_by_name,
                               bp.created_at, bp.updated_at
                        FROM dbo.sped_behavior_plans bp
                        LEFT JOIN dbo.users u ON u.id = bp.authored_by_user_id
                        WHERE bp.support_plan_id = ? AND bp.student_id = ?
                        ORDER BY bp.updated_at DESC, bp.id DESC
                        """)
                .params(supportPlanId, studentId)
                .query((rs, n) -> mapBehaviorPlan(rs))
                .list();
    }

    // ---- V014 Discipline Hook & Live Cumulative Removal Monitoring -------------------------------------

    /** Maps a V014 discipline {@code behavior_code} to an IDEA 34 CFR 300.530(g) 45-day IAES special circumstance. */
    public static String specialCircumstanceForBehaviorCode(String behaviorCode) {
        if (behaviorCode == null || behaviorCode.isBlank()) {
            return SpecialProgramsCompliancePack.SPECIAL_CIRCUMSTANCE_NONE;
        }
        String norm = behaviorCode.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "weapon_firearm", "weapon_non_firearm", "weapons" ->
                    SpecialProgramsCompliancePack.SPECIAL_CIRCUMSTANCE_WEAPONS;
            case "substance_drugs", "illegal_drugs", "drugs" ->
                    SpecialProgramsCompliancePack.SPECIAL_CIRCUMSTANCE_ILLEGAL_DRUGS;
            case "serious_bodily_injury" ->
                    SpecialProgramsCompliancePack.SPECIAL_CIRCUMSTANCE_SERIOUS_BODILY_INJURY;
            default -> SpecialProgramsCompliancePack.SPECIAL_CIRCUMSTANCE_NONE;
        };
    }

    /** Returns {@code true} if {@code behaviorCode} qualifies for IDEA 45-school-day IAES special circumstances. */
    public static boolean isSpecialCircumstanceBehaviorCode(String behaviorCode) {
        return !SpecialProgramsCompliancePack.SPECIAL_CIRCUMSTANCE_NONE
                .equals(specialCircumstanceForBehaviorCode(behaviorCode));
    }

    /**
     * Hook invoked by {@code DisciplineService.addAction(...)} whenever a removal action with
     * {@code removal_days > 0} is recorded (backward-compatible overload that looks up {@code behavior_code}
     * from {@code dbo.discipline_incidents}).
     */
    public Optional<MdrRemovalMonitoringStatus> onDisciplineRemovalRecorded(
            DataSource ds,
            long actorUserId,
            long studentId,
            long schoolId,
            long schoolYearId,
            long incidentId,
            long actionId,
            BigDecimal currentRemovalDays,
            LocalDate removalDecisionOn) {
        return onDisciplineRemovalRecorded(
                ds, actorUserId, studentId, schoolId, schoolYearId,
                incidentId, actionId, currentRemovalDays, removalDecisionOn, null);
    }

    /**
     * Hook invoked by {@code DisciplineService.addAction(...)} whenever a removal action with
     * {@code removal_days > 0} is recorded. Serialized on {@code sped:mdr:student:{studentId}:{schoolYearId}}
     * so concurrent removals cannot open duplicate {@code dbo.sped_mdr_reviews} rows.
     *
     * <p>Detects IDEA 34 CFR 300.530(g) 45-school-day IAES special circumstances (weapons, illegal drugs,
     * serious bodily injury) from {@code behaviorCode}, enforces stay-put ({@code pending_mdr_hold}) when
     * cumulative removal days exceed 10, sets {@code iaes_45d} on special-circumstance removals, and
     * auto-opens (or updates) an open {@code dbo.sped_mdr_reviews} row with {@code mdr_due_on = +10 school days}.
     */
    public Optional<MdrRemovalMonitoringStatus> onDisciplineRemovalRecorded(
            DataSource ds,
            long actorUserId,
            long studentId,
            long schoolId,
            long schoolYearId,
            long incidentId,
            long actionId,
            BigDecimal currentRemovalDays,
            LocalDate removalDecisionOn,
            String behaviorCode) {
        Objects.requireNonNull(ds, "ds");
        if (currentRemovalDays == null || currentRemovalDays.compareTo(BigDecimal.ZERO) <= 0) {
            return Optional.empty();
        }
        if (!accessService.isModuleEnabled(ds)) {
            return Optional.empty();
        }

        LocalDate decisionDate = removalDecisionOn != null ? removalDecisionOn : LocalDate.now();
        SpedDistrictSettings settings = settingsService.getSettings(ds);
        SpecialProgramsCompliancePack pack = settingsService.compliancePack();

        String lockKey = "sped:mdr:student:" + studentId + ":" + schoolYearId;
        MdrRemovalMonitoringStatus status = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            Long activePlanId = findActivePlanIdOnConn(conn, studentId);
            boolean hasActivePlan = activePlanId != null;
            boolean hasPendingEval = hasPendingEvaluationOnConn(conn, studentId);

            BigDecimal cumulative = sumRemovalDaysOnConn(conn, studentId, schoolYearId);
            if (!hasActivePlan && !hasPendingEval) {
                return new MdrRemovalMonitoringStatus(
                        studentId, schoolId, schoolYearId, false, false, cumulative, false, false, null, null);
            }

            String effectiveBehaviorCode = (behaviorCode != null && !behaviorCode.isBlank())
                    ? behaviorCode
                    : findIncidentBehaviorCodeOnConn(conn, incidentId);
            String spiSpecialCircumstance = specialCircumstanceForBehaviorCode(effectiveBehaviorCode);
            String dbSpecialCircumstance = normalizeDbSpecialCircumstance(spiSpecialCircumstance);
            boolean hasSpecialCircumstance = dbSpecialCircumstance != null;

            BigDecimal triggerDays = settings.mdrTriggerRemovalDays();
            BigDecimal approachingDays = settings.mdrApproachingRemovalDays();
            boolean exceedsTenDays = cumulative.compareTo(triggerDays) > 0
                    || currentRemovalDays.compareTo(triggerDays) > 0;
            boolean meetsTrigger = cumulative.compareTo(triggerDays) >= 0
                    || currentRemovalDays.compareTo(triggerDays) > 0
                    || hasSpecialCircumstance;
            MdrEvaluationResult spiCheck = pack.evaluateMdr(new MdrEvaluationInput(
                    cumulative, currentRemovalDays, hasActivePlan, hasPendingEval, false, false,
                    spiSpecialCircumstance));
            boolean mdrRequired = meetsTrigger || spiCheck.mdrRequired();
            boolean approaching = !mdrRequired && cumulative.compareTo(approachingDays) >= 0;

            Long openMdrId = null;
            LocalDate openMdrDueOn = null;

            if (mdrRequired) {
                String actionStatus = hasSpecialCircumstance
                        ? "iaes_45d"
                        : (exceedsTenDays ? "pending_mdr_hold" : null);
                if (actionStatus != null) {
                    try (PreparedStatement markAction = conn.prepareStatement("""
                            UPDATE dbo.discipline_actions
                            SET idea_mdr_required = 1,
                                action_status = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        markAction.setString(1, actionStatus);
                        markAction.setLong(2, actionId);
                        markAction.executeUpdate();
                    }
                } else {
                    try (PreparedStatement markAction = conn.prepareStatement("""
                            UPDATE dbo.discipline_actions
                            SET idea_mdr_required = 1,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND idea_mdr_required = 0
                            """)) {
                        markAction.setLong(1, actionId);
                        markAction.executeUpdate();
                    }
                }

                try (PreparedStatement findOpen = conn.prepareStatement("""
                        SELECT TOP (1) id, mdr_due_on
                        FROM dbo.sped_mdr_reviews WITH (UPDLOCK, HOLDLOCK)
                        WHERE student_id = ?
                          AND school_year_id = ?
                          AND status IN (N'open', N'scheduled')
                        ORDER BY id DESC
                        """)) {
                    findOpen.setLong(1, studentId);
                    findOpen.setLong(2, schoolYearId);
                    try (ResultSet rs = findOpen.executeQuery()) {
                        if (rs.next()) {
                            openMdrId = rs.getLong("id");
                            openMdrDueOn = localDate(rs.getDate("mdr_due_on"));
                        }
                    }
                }

                if (openMdrId != null) {
                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.sped_mdr_reviews
                            SET cumulative_removal_days = ?,
                                triggering_incident_id = ?,
                                triggering_action_id = ?,
                                trigger_basis = CASE WHEN ? IS NOT NULL THEN N'special_circumstance_45d' ELSE trigger_basis END,
                                special_circumstance_iaes = COALESCE(?, special_circumstance_iaes),
                                iaes_max_school_days = CASE WHEN ? IS NOT NULL THEN COALESCE(iaes_max_school_days, 45) ELSE iaes_max_school_days END,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setBigDecimal(1, cumulative);
                        upd.setLong(2, incidentId);
                        upd.setLong(3, actionId);
                        setNullableString(upd, 4, dbSpecialCircumstance);
                        setNullableString(upd, 5, dbSpecialCircumstance);
                        setNullableString(upd, 6, dbSpecialCircumstance);
                        upd.setLong(7, openMdrId);
                        upd.executeUpdate();
                    }
                } else {
                    String triggerBasis;
                    if (hasSpecialCircumstance) {
                        triggerBasis = "special_circumstance_45d";
                    } else if (!hasActivePlan) {
                        triggerBasis = "basis_of_knowledge";
                    } else if (currentRemovalDays.compareTo(triggerDays) > 0) {
                        triggerBasis = "single_over_10_days";
                    } else {
                        triggerBasis = "cumulative_10_days";
                    }
                    openMdrDueOn = settingsService.addSchoolDays(
                            ds, schoolYearId, schoolId, decisionDate, pack.statutoryClocks().mdrHearingSchoolDays());

                    Long leadUserId = findCaseManagerUserIdOnConn(conn, activePlanId);
                    try (PreparedStatement ins = conn.prepareStatement("""
                            INSERT INTO dbo.sped_mdr_reviews (
                                student_id, school_id, school_year_id, support_plan_id,
                                triggering_incident_id, triggering_action_id, trigger_basis,
                                cumulative_removal_days, removal_decision_on, mdr_due_on,
                                status, special_circumstance_iaes, iaes_max_school_days, lead_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'open', ?, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ins.setLong(1, studentId);
                        ins.setLong(2, schoolId);
                        ins.setLong(3, schoolYearId);
                        setNullableLong(ins, 4, activePlanId);
                        ins.setLong(5, incidentId);
                        ins.setLong(6, actionId);
                        ins.setString(7, triggerBasis);
                        ins.setBigDecimal(8, cumulative);
                        ins.setDate(9, Date.valueOf(decisionDate));
                        ins.setDate(10, Date.valueOf(openMdrDueOn));
                        setNullableString(ins, 11, dbSpecialCircumstance);
                        if (hasSpecialCircumstance) {
                            ins.setShort(12, (short) 45);
                        } else {
                            ins.setNull(12, Types.SMALLINT);
                        }
                        setNullableLong(ins, 13, leadUserId != null ? leadUserId : actorUserId);
                        ins.executeUpdate();
                        try (ResultSet keys = ins.getGeneratedKeys()) {
                            if (keys.next()) {
                                openMdrId = keys.getLong(1);
                            }
                        }
                    }
                }
            }

            return new MdrRemovalMonitoringStatus(
                    studentId, schoolId, schoolYearId, hasActivePlan, hasPendingEval,
                    cumulative, approaching, mdrRequired, openMdrId, openMdrDueOn);
        });

        return Optional.ofNullable(status);
    }

    /**
     * Manually opens an IDEA 34 CFR 300.536(a)(2) pattern-of-removals Manifestation Determination Review
     * when a series of short-term removals constitutes a change of placement.
     */
    public SpedMdrReview openPatternOfRemovalsMdr(
            DataSource ds,
            long actorUserId,
            long studentId,
            long schoolId,
            long schoolYearId,
            Long triggeringIncidentId,
            Long triggeringActionId,
            LocalDate removalDecisionOn,
            String patternRationale) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, studentId, schoolId, SpedAccessService.PERM_MDR_MANAGE);
        LocalDate decisionDate = removalDecisionOn != null ? removalDecisionOn : LocalDate.now();
        String rationale = cleanMax(patternRationale, 2000);
        SpecialProgramsCompliancePack pack = settingsService.compliancePack();

        String lockKey = "sped:mdr:student:" + studentId + ":" + schoolYearId;
        long mdrId = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            Long activePlanId = findActivePlanIdOnConn(conn, studentId);
            boolean hasPendingEval = hasPendingEvaluationOnConn(conn, studentId);
            if (activePlanId == null && !hasPendingEval) {
                throw new SpedValidationException(
                        "Pattern-of-removals MDR requires an active IEP/504 plan or pending evaluation (basis of knowledge)");
            }
            BigDecimal cumulative = sumRemovalDaysOnConn(conn, studentId, schoolYearId);
            LocalDate dueOn = settingsService.addSchoolDays(
                    ds, schoolYearId, schoolId, decisionDate, pack.statutoryClocks().mdrHearingSchoolDays());
            Long leadUserId = findCaseManagerUserIdOnConn(conn, activePlanId);

            long insertedId;
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.sped_mdr_reviews (
                        student_id, school_id, school_year_id, support_plan_id,
                        triggering_incident_id, triggering_action_id, trigger_basis,
                        cumulative_removal_days, removal_decision_on, mdr_due_on,
                        status, determination_rationale, lead_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, N'pattern_of_removals', ?, ?, ?, N'open', ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ins.setLong(1, studentId);
                ins.setLong(2, schoolId);
                ins.setLong(3, schoolYearId);
                setNullableLong(ins, 4, activePlanId);
                setNullableLong(ins, 5, triggeringIncidentId);
                setNullableLong(ins, 6, triggeringActionId);
                ins.setBigDecimal(7, cumulative);
                ins.setDate(8, Date.valueOf(decisionDate));
                ins.setDate(9, Date.valueOf(dueOn));
                setNullableString(ins, 10, rationale);
                setNullableLong(ins, 11, leadUserId != null ? leadUserId : actorUserId);
                ins.executeUpdate();
                try (ResultSet keys = ins.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_mdr_reviews returned no key");
                    }
                    insertedId = keys.getLong(1);
                }
            }

            if (triggeringActionId != null) {
                try (PreparedStatement holdAction = conn.prepareStatement("""
                        UPDATE dbo.discipline_actions
                        SET idea_mdr_required = 1,
                            action_status = N'pending_mdr_hold',
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    holdAction.setLong(1, triggeringActionId);
                    holdAction.executeUpdate();
                }
            }
            return insertedId;
        });

        return loadMdrById(JdbcClient.create(ds), mdrId)
                .orElseThrow(() -> new SpedNotFoundException("MDR review " + mdrId + " not found"));
    }

    // ---- MDR Queue & 2-Prong Determination -------------------------------------------------------------

    public List<SpedMdrReview> listMdrReviews(
            DataSource ds, long actorUserId, String statusFilter, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        ComplianceScope scope = accessService.resolveComplianceScope(
                ds, actorUserId, SpedAccessService.PERM_MDR_MANAGE);
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException("User " + actorUserId + " lacks sped.mdr_manage access");
        }
        StringBuilder sql = new StringBuilder(MDR_SELECT_SQL + " WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (scope.districtWide()) {
            // no school restriction
        } else if (!scope.schoolIds().isEmpty()) {
            sql.append(" AND m.school_id IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
        } else if (scope.caseloadOnly()) {
            sql.append("""
                     AND (m.lead_user_id = ? OR EXISTS (
                         SELECT 1 FROM dbo.support_plans spx
                         WHERE spx.student_id = m.student_id
                           AND spx.case_manager_user_id = ?
                           AND spx.status <> N'exited'
                     ))""");
            params.add(actorUserId);
            params.add(actorUserId);
        } else if (scope.providerOnly() && !scope.assignedStudentIds().isEmpty()) {
            sql.append(" AND m.student_id IN (");
            appendPlaceholders(sql, scope.assignedStudentIds().size());
            sql.append(")");
            params.addAll(scope.assignedStudentIds());
        } else {
            return List.of();
        }

        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND m.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (statusFilter != null && !statusFilter.isBlank() && !"all".equalsIgnoreCase(statusFilter.trim())) {
            String cleanStatus = normalizeEnum(statusFilter, VALID_MDR_STATUSES, "status");
            sql.append(" AND m.status = ?");
            params.add(cleanStatus);
        }
        sql.append(" ORDER BY CASE m.status WHEN N'open' THEN 0 WHEN N'scheduled' THEN 1 ELSE 2 END, m.mdr_due_on ASC, m.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> mapMdrReview(rs)).list();
    }

    public SpedMdrReview getMdrReview(DataSource ds, long actorUserId, long mdrId) {
        Objects.requireNonNull(ds, "ds");
        SpedMdrReview mdr = loadMdrById(JdbcClient.create(ds), mdrId)
                .orElseThrow(() -> new SpedNotFoundException("MDR review " + mdrId + " not found"));
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, mdr.studentId(), mdr.schoolId(), SpedAccessService.PERM_MDR_MANAGE);
        return mdr;
    }

    /**
     * Completes the IDEA 34 CFR 300.530 two-prong Manifestation Determination Review via
     * {@link SpecialProgramsCompliancePack#evaluateMdr(MdrEvaluationInput)}, validates 45-school-day IAES
     * special-circumstance eligibility, determines required FBA/BIP follow-up, and writes back
     * {@code idea_mdr_required = 1} and {@code idea_mdr_completed_on} to {@code dbo.discipline_actions}.
     */
    public SpedMdrReview completeMdrDetermination(
            DataSource ds, long actorUserId, long mdrId, CompleteMdrDeterminationCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SpedMdrReview existing = getMdrReview(ds, actorUserId, mdrId);
        LocalDate heldOn = cmd.mdrHeldOn() != null ? cmd.mdrHeldOn() : LocalDate.now();
        String rationale = requireTrimmed(cmd.determinationRationale(), "determination_rationale", 2000);
        String iaesSummary = cleanMax(cmd.iaesPlacementSummary(), 1000);

        String dbSpecialCircumstance = normalizeDbSpecialCircumstance(cmd.specialCircumstanceIaes());
        String spiSpecialCircumstance = dbSpecialCircumstance == null
                ? SpecialProgramsCompliancePack.SPECIAL_CIRCUMSTANCE_NONE
                : dbSpecialCircumstance;

        SpecialProgramsCompliancePack pack = settingsService.compliancePack();
        String lockKey = "sped:mdr:student:" + existing.studentId() + ":" + existing.schoolYearId();

        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            boolean hasActivePlan = existing.supportPlanId() != null || findActivePlanIdOnConn(conn, existing.studentId()) != null;
            boolean hasPendingEval = hasPendingEvaluationOnConn(conn, existing.studentId());

            MdrEvaluationResult result = pack.evaluateMdr(new MdrEvaluationInput(
                    existing.cumulativeRemovalDays(),
                    ZERO,
                    hasActivePlan,
                    hasPendingEval || "basis_of_knowledge".equalsIgnoreCase(existing.triggerBasis()),
                    cmd.prong1CausedByDisability(),
                    cmd.prong2FailureToImplement(),
                    spiSpecialCircumstance));

            if (cmd.iaesMaxSchoolDays() != null) {
                if (!result.eligibleFor45DayIaes()) {
                    throw new SpedValidationException(
                            "45-school-day IAES placement is permitted ONLY for IDEA special circumstances "
                                    + "(weapons, illegal_drugs, or serious_bodily_injury)");
                }
                if (cmd.iaesMaxSchoolDays() < 1 || cmd.iaesMaxSchoolDays() > 45) {
                    throw new SpedValidationException("iaes_max_school_days must be between 1 and 45");
                }
            }
            Integer effectiveIaesDays = cmd.iaesMaxSchoolDays();
            if (effectiveIaesDays == null && result.eligibleFor45DayIaes() && iaesSummary != null) {
                effectiveIaesDays = 45;
            }

            String fbaBipAction;
            if (result.isManifestation()) {
                boolean hasActiveBip = hasActiveBipOnConn(conn, existing.studentId());
                fbaBipAction = hasActiveBip
                        ? SpecialProgramsCompliancePack.FBA_BIP_REVIEW_MODIFY
                        : SpecialProgramsCompliancePack.FBA_BIP_CONDUCT_NEW;
            } else {
                fbaBipAction = SpecialProgramsCompliancePack.FBA_BIP_NONE;
            }

            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.sped_mdr_reviews
                    SET mdr_held_on = ?,
                        status = N'completed',
                        prong1_caused_by_disability = ?,
                        prong2_failure_to_implement = ?,
                        is_manifestation = ?,
                        determination_rationale = ?,
                        fba_bip_action_required = ?,
                        linked_behavior_plan_id = COALESCE(?, linked_behavior_plan_id),
                        special_circumstance_iaes = ?,
                        iaes_max_school_days = ?,
                        iaes_placement_summary = ?,
                        parent_safeguards_provided_on = COALESCE(?, parent_safeguards_provided_on),
                        lead_user_id = COALESCE(lead_user_id, ?),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setDate(1, Date.valueOf(heldOn));
                upd.setBoolean(2, cmd.prong1CausedByDisability());
                upd.setBoolean(3, cmd.prong2FailureToImplement());
                upd.setBoolean(4, result.isManifestation());
                upd.setString(5, rationale);
                upd.setString(6, fbaBipAction);
                setNullableLong(upd, 7, cmd.linkedBehaviorPlanId());
                setNullableString(upd, 8, dbSpecialCircumstance);
                if (effectiveIaesDays == null) {
                    upd.setNull(9, Types.SMALLINT);
                } else {
                    upd.setShort(9, effectiveIaesDays.shortValue());
                }
                setNullableString(upd, 10, iaesSummary);
                setNullableDate(upd, 11, cmd.parentSafeguardsProvidedOn());
                upd.setLong(12, actorUserId);
                upd.setLong(13, mdrId);
                upd.executeUpdate();
            }

            // Write back completion date and final stay-put/IAES status to V014 dbo.discipline_actions.
            String finalActionStatus = result.eligibleFor45DayIaes()
                    ? "iaes_45d"
                    : (result.isManifestation() ? "reversed_manifestation" : "executed");
            if (existing.triggeringActionId() != null) {
                try (PreparedStatement wb = conn.prepareStatement("""
                        UPDATE dbo.discipline_actions
                        SET idea_mdr_required = 1,
                            idea_mdr_completed_on = ?,
                            action_status = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    wb.setDate(1, Date.valueOf(heldOn));
                    wb.setString(2, finalActionStatus);
                    wb.setLong(3, existing.triggeringActionId());
                    wb.executeUpdate();
                }
            }
            try (PreparedStatement wbAll = conn.prepareStatement("""
                    UPDATE da
                    SET da.idea_mdr_completed_on = ?,
                        da.action_status = CASE WHEN da.action_status = N'pending_mdr_hold' THEN ? ELSE da.action_status END,
                        da.updated_at = SYSUTCDATETIME()
                    FROM dbo.discipline_actions da
                    JOIN dbo.discipline_incidents di ON di.id = da.incident_id
                    WHERE da.student_id = ?
                      AND di.school_year_id = ?
                      AND da.idea_mdr_required = 1
                      AND da.idea_mdr_completed_on IS NULL
                    """)) {
                wbAll.setDate(1, Date.valueOf(heldOn));
                wbAll.setString(2, finalActionStatus);
                wbAll.setLong(3, existing.studentId());
                wbAll.setLong(4, existing.schoolYearId());
                wbAll.executeUpdate();
            }
            return null;
        });

        return loadMdrById(JdbcClient.create(ds), mdrId)
                .orElseThrow(() -> new SpedNotFoundException("MDR review " + mdrId + " not found"));
    }

    // ---- Internal queries & helpers --------------------------------------------------------------------

    private static final String MDR_SELECT_SQL = """
            SELECT m.id, m.student_id, st.sis_id, st.first_name, st.last_name,
                   m.school_id, sc.name AS school_name, m.school_year_id, m.support_plan_id,
                   m.triggering_incident_id, m.triggering_action_id, m.trigger_basis,
                   m.cumulative_removal_days, m.removal_decision_on, m.mdr_due_on, m.mdr_held_on,
                   m.status, m.prong1_caused_by_disability, m.prong2_failure_to_implement,
                   m.is_manifestation, m.determination_rationale, m.fba_bip_action_required,
                   m.linked_behavior_plan_id, m.special_circumstance_iaes, m.iaes_max_school_days,
                   m.iaes_placement_summary, m.parent_safeguards_provided_on, m.lead_user_id,
                   u.display_name AS lead_user_name, m.created_at, m.updated_at
            FROM dbo.sped_mdr_reviews m
            JOIN dbo.students st ON st.id = m.student_id
            JOIN dbo.schools sc ON sc.id = m.school_id
            LEFT JOIN dbo.users u ON u.id = m.lead_user_id
            """;

    private Optional<SpedMdrReview> loadMdrById(JdbcClient jdbc, long id) {
        return jdbc.sql(MDR_SELECT_SQL + " WHERE m.id = ?").param(id).query((rs, n) -> mapMdrReview(rs)).optional();
    }

    private Optional<SpedBehaviorPlan> loadBehaviorPlanById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT bp.id, bp.support_plan_id, bp.student_id, bp.plan_kind, bp.status,
                               bp.effective_on, bp.review_due_on, bp.target_behaviors_json,
                               bp.hypothesized_function, bp.prevention_strategies, bp.replacement_behaviors,
                               bp.response_consequences, bp.crisis_safety_protocol, bp.applies_to_host_schools,
                               bp.authored_by_user_id, u.display_name AS authored_by_name,
                               bp.created_at, bp.updated_at
                        FROM dbo.sped_behavior_plans bp
                        LEFT JOIN dbo.users u ON u.id = bp.authored_by_user_id
                        WHERE bp.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapBehaviorPlan(rs))
                .optional();
    }

    private static String findIncidentBehaviorCodeOnConn(java.sql.Connection conn, long incidentId)
            throws SQLException {
        if (incidentId <= 0) {
            return null;
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT behavior_code FROM dbo.discipline_incidents WHERE id = ?")) {
            ps.setLong(1, incidentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static Long findActivePlanIdOnConn(java.sql.Connection conn, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.support_plans
                WHERE student_id = ?
                  AND plan_type IN (N'iep', N'plan_504')
                  AND status = N'active'
                ORDER BY CASE WHEN plan_type = N'iep' THEN 0 ELSE 1 END, id DESC
                """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private static Long findCaseManagerUserIdOnConn(java.sql.Connection conn, Long planId) throws SQLException {
        if (planId == null) {
            return null;
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT case_manager_user_id FROM dbo.support_plans WHERE id = ?")) {
            ps.setLong(1, planId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long val = rs.getLong(1);
                    return rs.wasNull() ? null : val;
                }
                return null;
            }
        }
    }

    private static boolean hasPendingEvaluationOnConn(java.sql.Connection conn, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.sped_evaluations
                WHERE student_id = ?
                  AND status IN (N'reed_open', N'awaiting_consent', N'assessing', N'met_complete')
                """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static boolean hasActiveBipOnConn(java.sql.Connection conn, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.sped_behavior_plans
                WHERE student_id = ?
                  AND status = N'active'
                  AND plan_kind IN (N'bip', N'fba_bip')
                """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static BigDecimal sumRemovalDaysOnConn(java.sql.Connection conn, long studentId, long schoolYearId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT ISNULL(CAST(SUM(da.removal_days) AS DECIMAL(5,2)), CAST(0.00 AS DECIMAL(5,2)))
                FROM dbo.discipline_actions da
                JOIN dbo.discipline_incidents di ON di.id = da.incident_id
                WHERE da.student_id = ? AND di.school_year_id = ?
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, schoolYearId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    BigDecimal val = rs.getBigDecimal(1);
                    return val == null ? ZERO : val.setScale(2, RoundingMode.HALF_UP);
                }
                return ZERO;
            }
        }
    }

    private <T> T inAuditedTx(
            DataSource ds,
            long actorUserId,
            String lockKey,
            ActorContextConnection.ConnectionCallback<T> work) {
        if (lockKey != null && appLockService != null) {
            return appLockService.withTransactionLock(ds, lockKey, LOCK_TIMEOUT_SECONDS, jdbc -> {
                try {
                    return new ActorContextConnection(ds).callAs(actorUserId, work);
                } catch (SQLException e) {
                    throw new IllegalStateException("Special Programs MDR write failed", e);
                }
            });
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Special Programs MDR write failed", e);
            }
        });
    }

    private static SpedBehaviorPlan mapBehaviorPlan(ResultSet rs) throws SQLException {
        return new SpedBehaviorPlan(
                rs.getLong("id"),
                rs.getLong("support_plan_id"),
                rs.getLong("student_id"),
                rs.getString("plan_kind"),
                rs.getString("status"),
                localDate(rs.getDate("effective_on")),
                localDate(rs.getDate("review_due_on")),
                rs.getString("target_behaviors_json"),
                rs.getString("hypothesized_function"),
                rs.getString("prevention_strategies"),
                rs.getString("replacement_behaviors"),
                rs.getString("response_consequences"),
                rs.getString("crisis_safety_protocol"),
                rs.getBoolean("applies_to_host_schools"),
                rs.getLong("authored_by_user_id"),
                rs.getString("authored_by_name"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static SpedMdrReview mapMdrReview(ResultSet rs) throws SQLException {
        BigDecimal rem = rs.getBigDecimal("cumulative_removal_days");
        int iaesRaw = rs.getInt("iaes_max_school_days");
        Integer iaesDays = rs.wasNull() ? null : iaesRaw;
        return new SpedMdrReview(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                nullableLong(rs, "support_plan_id"),
                nullableLong(rs, "triggering_incident_id"),
                nullableLong(rs, "triggering_action_id"),
                rs.getString("trigger_basis"),
                rem == null ? ZERO : rem.setScale(2, RoundingMode.HALF_UP),
                localDate(rs.getDate("removal_decision_on")),
                localDate(rs.getDate("mdr_due_on")),
                localDate(rs.getDate("mdr_held_on")),
                rs.getString("status"),
                nullableBoolean(rs, "prong1_caused_by_disability"),
                nullableBoolean(rs, "prong2_failure_to_implement"),
                nullableBoolean(rs, "is_manifestation"),
                rs.getString("determination_rationale"),
                rs.getString("fba_bip_action_required"),
                nullableLong(rs, "linked_behavior_plan_id"),
                rs.getString("special_circumstance_iaes"),
                iaesDays,
                rs.getString("iaes_placement_summary"),
                localDate(rs.getDate("parent_safeguards_provided_on")),
                nullableLong(rs, "lead_user_id"),
                rs.getString("lead_user_name"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static String normalizeDbSpecialCircumstance(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "none" -> null;
            case "weapons" -> "weapons";
            case "drugs", "illegal_drugs" -> "illegal_drugs";
            case "serious_bodily_injury" -> "serious_bodily_injury";
            default -> throw new SpedValidationException(
                    "Invalid special_circumstance_iaes: '" + raw
                            + "' (expected none, weapons, illegal_drugs, or serious_bodily_injury)");
        };
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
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

    private static String cleanMax(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new SpedValidationException("Field exceeds maximum length of " + maxLen);
        }
        return trimmed;
    }

    private static String validateJsonOrDefault(String raw, String defaultJson, String field) {
        if (raw == null || raw.isBlank()) {
            return defaultJson;
        }
        String trimmed = raw.trim();
        try {
            JSON.readTree(trimmed);
            return trimmed;
        } catch (RuntimeException e) {
            throw new SpedValidationException(field + " must be valid JSON");
        }
    }

    private static LocalDate localDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant utcInstant(ResultSet rs, String col) throws SQLException {
        LocalDateTime ldt = rs.getObject(col, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static Boolean nullableBoolean(ResultSet rs, String col) throws SQLException {
        boolean val = rs.getBoolean(col);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DATE);
        } else {
            ps.setDate(idx, Date.valueOf(val));
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.NVARCHAR);
        } else {
            ps.setString(idx, val);
        }
    }
}
