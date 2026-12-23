package org.hydrogen.domain.migration;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.domain.migration.MigrationModels.AppliedKeyEntry;
import org.hydrogen.domain.migration.MigrationModels.LoadRowOutcome;
import org.hydrogen.domain.migration.MigrationModels.StagedRowRecord;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.hydrogen.migrate.historical.HistoricalRowSpec;
import org.hydrogen.migrate.historical.SpedHistoricalSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Historical Special Education ETL loader ({@code V012}/{@code V038}/{@code V068}) supporting:
 * <ul>
 *   <li>{@link HistoricalDomain#SPED_PLAN}: idempotent upsert into {@code dbo.support_plans} (including
 *       IEP/504 dates, disability/LRE codes, and MARSE 7/10/15-school-day FAPE/consent/implementation dates)
 *       and optional {@code dbo.plan_accommodations};</li>
 *   <li>{@link HistoricalDomain#SPED_SERVICE_MINUTES}: idempotent upsert into {@code dbo.plan_service_minutes}
 *       with exact {@code DECIMAL(6,2)} {@code minutes_per_period}, {@code frequency_unit},
 *       {@code provider_role}, and {@code setting}.</li>
 * </ul>
 *
 * <p><b>Strict Security &amp; SQL Server Invariants:</b>
 * <ul>
 *   <li>ZERO writes to Tier-3 {@code dbo.plan_clinical_notes};</li>
 *   <li>NEVER uses {@code OUTPUT INSERTED.id} on tables with {@code AFTER INSERT} audit triggers (always uses
 *       {@code SET NOCOUNT ON; INSERT ...; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);});</li>
 *   <li>Records every inserted or updated primary key via {@link AppliedKeyRecorder} with full
 *       {@code priorSnapshotJson} for deterministic reverse-order rollback.</li>
 * </ul>
 */
public final class HistoricalSpedEtlLoader implements HistoricalDomainLoader {

    public static final String TABLE_SUPPORT_PLANS = "dbo.support_plans";
    public static final String TABLE_PLAN_ACCOMMODATIONS = "dbo.plan_accommodations";
    public static final String TABLE_PLAN_SERVICE_MINUTES = "dbo.plan_service_minutes";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HistoricalDomain domain;
    private final HistoricalRowSpec rowSpec;

    private HistoricalSpedEtlLoader(HistoricalDomain domain, HistoricalRowSpec rowSpec) {
        this.domain = Objects.requireNonNull(domain, "domain");
        this.rowSpec = Objects.requireNonNull(rowSpec, "rowSpec");
    }

    /** Creates the {@link HistoricalDomain#SPED_PLAN} ETL loader. */
    public static HistoricalSpedEtlLoader forSpedPlans() {
        return new HistoricalSpedEtlLoader(HistoricalDomain.SPED_PLAN, SpedHistoricalSpec.spedPlanSpec());
    }

    /** Creates the {@link HistoricalDomain#SPED_SERVICE_MINUTES} ETL loader. */
    public static HistoricalSpedEtlLoader forSpedServiceMinutes() {
        return new HistoricalSpedEtlLoader(
                HistoricalDomain.SPED_SERVICE_MINUTES, SpedHistoricalSpec.spedServiceMinutesSpec());
    }

    @Override
    public HistoricalDomain domain() {
        return domain;
    }

    @Override
    public HistoricalRowSpec rowSpec() {
        return rowSpec;
    }

    @Override
    public LoadRowOutcome applyRow(
            Connection conn,
            long actorUserId,
            long batchId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        return switch (domain) {
            case SPED_PLAN -> applySpedPlanRow(conn, actorUserId, row, recorder);
            case SPED_SERVICE_MINUTES -> applyServiceMinutesRow(conn, row, recorder);
            default -> throw new IllegalStateException("Unsupported SPED ETL domain: " + domain);
        };
    }

    @Override
    public void rollbackAppliedKey(Connection conn, long actorUserId, AppliedKeyEntry key) throws SQLException {
        String table = key.targetTable() == null ? "" : key.targetTable().strip().toLowerCase(Locale.ROOT);
        switch (table) {
            case TABLE_PLAN_ACCOMMODATIONS -> rollbackAccommodation(conn, key);
            case TABLE_SUPPORT_PLANS -> rollbackSupportPlan(conn, key);
            case TABLE_PLAN_SERVICE_MINUTES -> rollbackServiceMinutes(conn, key);
            default -> throw new IllegalStateException(
                    "HistoricalSpedEtlLoader cannot roll back unexpected target table: " + key.targetTable());
        }
    }

    // ---- 1. SPED_PLAN Apply & Rollback -----------------------------------------------------------------

    private LoadRowOutcome applySpedPlanRow(
            Connection conn,
            long actorUserId,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        StudentRef student = resolveStudentOrThrow(conn, row);
        long schoolId = resolveSchoolId(conn, row.field("school_code"), student.schoolId());

        String planType = requiredLower(row, "plan_type");
        LocalDate effectiveOn = requiredDate(row, "effective_on");
        String status = optionalLowerOrDefault(row, "status", "active");
        LocalDate annualReviewDueOn = optionalDate(row, "annual_review_due_on");
        LocalDate reevalDueOn = optionalDate(row, "reeval_due_on");
        String primaryDisabilityCode = blankToNull(row.field("primary_disability_code"));
        String lreCode = blankToNull(row.field("lre_code"));
        BigDecimal lreGenEdPct = optionalDecimalScale2(row, "lre_gen_ed_pct");
        boolean esyRequired = optionalBoolOrDefault(row, "esy_required", false);
        LocalDate initialIepDate = optionalDate(row, "initial_iep_date");
        LocalDate meetingHeldOn = optionalDate(row, "meeting_held_on");
        LocalDate exitedOn = optionalDate(row, "exited_on");
        String exitReasonCode = blankToNull(row.field("exit_reason_code"));
        String primaryProgramServiceCode = blankToNull(row.field("primary_program_service_code"));
        String stateAssessmentPathway = blankToNull(optionalLowerOrNull(row, "state_assessment_pathway"));
        String parentConsentStatus = optionalLowerOrDefault(row, "parent_consent_status", "not_requested");
        LocalDate fapeNoticeDueOn = optionalDate(row, "fape_notice_due_on");
        LocalDate fapeNoticeDeliveredOn = optionalDate(row, "fape_notice_delivered_on");
        String fapeNoticeDeliveryMethod = blankToNull(row.field("fape_notice_delivery_method"));
        LocalDate parentConsentDueOn = optionalDate(row, "parent_consent_due_on");
        LocalDate implementationDueOn = optionalDate(row, "implementation_due_on");
        LocalDate implementationStartedOn = optionalDate(row, "implementation_started_on");

        ExistingPlan existing = findExistingSupportPlan(conn, student.id(), planType, effectiveOn);
        long planId;
        LoadRowOutcome planOutcome;

        if (existing == null) {
            planId = insertReturningId(conn, """
                    SET NOCOUNT ON;
                    INSERT INTO dbo.support_plans (
                        student_id, school_id, plan_type, status,
                        effective_on, annual_review_due_on, reeval_due_on,
                        primary_disability_code, lre_code, lre_gen_ed_pct,
                        esy_required, initial_iep_date, meeting_held_on,
                        exited_on, exit_reason_code, primary_program_service_code,
                        state_assessment_pathway, parent_consent_status,
                        fape_notice_due_on, fape_notice_delivered_on, fape_notice_delivery_method,
                        parent_consent_due_on, implementation_due_on, implementation_started_on,
                        created_by_user_id
                    ) VALUES (
                        ?, ?, ?, ?,
                        ?, ?, ?,
                        ?, ?, ?,
                        ?, ?, ?,
                        ?, ?, ?,
                        ?, ?,
                        ?, ?, ?,
                        ?, ?, ?,
                        ?
                    );
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """, ps -> {
                ps.setLong(1, student.id());
                ps.setLong(2, schoolId);
                ps.setString(3, planType);
                ps.setString(4, status);
                setDate(ps, 5, effectiveOn);
                setDate(ps, 6, annualReviewDueOn);
                setDate(ps, 7, reevalDueOn);
                setString(ps, 8, primaryDisabilityCode);
                setString(ps, 9, lreCode);
                setDecimal(ps, 10, lreGenEdPct);
                ps.setBoolean(11, esyRequired);
                setDate(ps, 12, initialIepDate);
                setDate(ps, 13, meetingHeldOn);
                setDate(ps, 14, exitedOn);
                setString(ps, 15, exitReasonCode);
                setString(ps, 16, primaryProgramServiceCode);
                setString(ps, 17, stateAssessmentPathway);
                ps.setString(18, parentConsentStatus);
                setDate(ps, 19, fapeNoticeDueOn);
                setDate(ps, 20, fapeNoticeDeliveredOn);
                setString(ps, 21, fapeNoticeDeliveryMethod);
                setDate(ps, 22, parentConsentDueOn);
                setDate(ps, 23, implementationDueOn);
                setDate(ps, 24, implementationStartedOn);
                if (actorUserId > 0) {
                    ps.setLong(25, actorUserId);
                } else {
                    ps.setNull(25, Types.BIGINT);
                }
            });
            recorder.recordInsert(row.id(), TABLE_SUPPORT_PLANS, planId);
            planOutcome = LoadRowOutcome.INSERTED;
        } else {
            planId = existing.id();
            boolean changed = existing.schoolId() != schoolId
                    || !Objects.equals(existing.status(), status)
                    || !Objects.equals(existing.annualReviewDueOn(), annualReviewDueOn)
                    || !Objects.equals(existing.reevalDueOn(), reevalDueOn)
                    || !Objects.equals(existing.primaryDisabilityCode(), primaryDisabilityCode)
                    || !Objects.equals(existing.lreCode(), lreCode)
                    || !decimalsEqual(existing.lreGenEdPct(), lreGenEdPct)
                    || existing.esyRequired() != esyRequired
                    || !Objects.equals(existing.initialIepDate(), initialIepDate)
                    || !Objects.equals(existing.meetingHeldOn(), meetingHeldOn)
                    || !Objects.equals(existing.exitedOn(), exitedOn)
                    || !Objects.equals(existing.exitReasonCode(), exitReasonCode)
                    || !Objects.equals(existing.primaryProgramServiceCode(), primaryProgramServiceCode)
                    || !Objects.equals(existing.stateAssessmentPathway(), stateAssessmentPathway)
                    || !Objects.equals(existing.parentConsentStatus(), parentConsentStatus)
                    || !Objects.equals(existing.fapeNoticeDueOn(), fapeNoticeDueOn)
                    || !Objects.equals(existing.fapeNoticeDeliveredOn(), fapeNoticeDeliveredOn)
                    || !Objects.equals(existing.fapeNoticeDeliveryMethod(), fapeNoticeDeliveryMethod)
                    || !Objects.equals(existing.parentConsentDueOn(), parentConsentDueOn)
                    || !Objects.equals(existing.implementationDueOn(), implementationDueOn)
                    || !Objects.equals(existing.implementationStartedOn(), implementationStartedOn);

            if (changed) {
                String snapshot = existing.toSnapshotJson();
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.support_plans
                        SET school_id = ?,
                            status = ?,
                            annual_review_due_on = ?,
                            reeval_due_on = ?,
                            primary_disability_code = ?,
                            lre_code = ?,
                            lre_gen_ed_pct = ?,
                            esy_required = ?,
                            initial_iep_date = ?,
                            meeting_held_on = ?,
                            exited_on = ?,
                            exit_reason_code = ?,
                            primary_program_service_code = ?,
                            state_assessment_pathway = ?,
                            parent_consent_status = ?,
                            fape_notice_due_on = ?,
                            fape_notice_delivered_on = ?,
                            fape_notice_delivery_method = ?,
                            parent_consent_due_on = ?,
                            implementation_due_on = ?,
                            implementation_started_on = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setLong(1, schoolId);
                    ps.setString(2, status);
                    setDate(ps, 3, annualReviewDueOn);
                    setDate(ps, 4, reevalDueOn);
                    setString(ps, 5, primaryDisabilityCode);
                    setString(ps, 6, lreCode);
                    setDecimal(ps, 7, lreGenEdPct);
                    ps.setBoolean(8, esyRequired);
                    setDate(ps, 9, initialIepDate);
                    setDate(ps, 10, meetingHeldOn);
                    setDate(ps, 11, exitedOn);
                    setString(ps, 12, exitReasonCode);
                    setString(ps, 13, primaryProgramServiceCode);
                    setString(ps, 14, stateAssessmentPathway);
                    ps.setString(15, parentConsentStatus);
                    setDate(ps, 16, fapeNoticeDueOn);
                    setDate(ps, 17, fapeNoticeDeliveredOn);
                    setString(ps, 18, fapeNoticeDeliveryMethod);
                    setDate(ps, 19, parentConsentDueOn);
                    setDate(ps, 20, implementationDueOn);
                    setDate(ps, 21, implementationStartedOn);
                    ps.setLong(22, planId);
                    ps.executeUpdate();
                }
                recorder.recordUpdate(row.id(), TABLE_SUPPORT_PLANS, planId, snapshot);
                planOutcome = LoadRowOutcome.UPDATED;
            } else {
                planOutcome = LoadRowOutcome.SKIPPED;
            }
        }

        // Optional inline accommodation upsert (dbo.plan_accommodations).
        String accommCategory = blankToNull(optionalLowerOrNull(row, "accommodation_category"));
        String accommDescription = blankToNull(row.field("accommodation_description"));
        if (accommCategory != null && accommDescription != null) {
            String scope = optionalLowerOrDefault(row, "accommodation_scope", "classroom");
            boolean appliesToHost = optionalBoolOrDefault(row, "applies_to_host_schools", true);
            boolean isModification = optionalBoolOrDefault(row, "is_modification", false);
            LoadRowOutcome accommOutcome = upsertAccommodation(
                    conn, row.id(), planId, accommCategory, accommDescription,
                    scope, appliesToHost, isModification, recorder);
            if (planOutcome == LoadRowOutcome.SKIPPED && accommOutcome != LoadRowOutcome.SKIPPED) {
                return accommOutcome;
            }
        }

        return planOutcome;
    }

    private LoadRowOutcome upsertAccommodation(
            Connection conn,
            long stagedRowId,
            long supportPlanId,
            String category,
            String description,
            String scope,
            boolean appliesToHost,
            boolean isModification,
            AppliedKeyRecorder recorder) throws SQLException {
        ExistingAccommodation existing = findExistingAccommodation(conn, supportPlanId, category, description);
        if (existing == null) {
            long accommId = insertReturningId(conn, """
                    SET NOCOUNT ON;
                    INSERT INTO dbo.plan_accommodations (
                        support_plan_id, category, description,
                        applies_to_host_schools, active, sort_order,
                        accommodation_scope, is_modification
                    ) VALUES (?, ?, ?, ?, 1, 0, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """, ps -> {
                ps.setLong(1, supportPlanId);
                ps.setString(2, category);
                ps.setString(3, description);
                ps.setBoolean(4, appliesToHost);
                ps.setString(5, scope);
                ps.setBoolean(6, isModification);
            });
            recorder.recordInsert(stagedRowId, TABLE_PLAN_ACCOMMODATIONS, accommId);
            return LoadRowOutcome.INSERTED;
        }

        boolean changed = !Objects.equals(existing.accommodationScope(), scope)
                || existing.appliesToHostSchools() != appliesToHost
                || existing.isModification() != isModification
                || !existing.active();
        if (!changed) {
            return LoadRowOutcome.SKIPPED;
        }

        String snapshot = existing.toSnapshotJson();
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.plan_accommodations
                SET accommodation_scope = ?,
                    applies_to_host_schools = ?,
                    is_modification = ?,
                    active = 1,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            ps.setString(1, scope);
            ps.setBoolean(2, appliesToHost);
            ps.setBoolean(3, isModification);
            ps.setLong(4, existing.id());
            ps.executeUpdate();
        }
        recorder.recordUpdate(stagedRowId, TABLE_PLAN_ACCOMMODATIONS, existing.id(), snapshot);
        return LoadRowOutcome.UPDATED;
    }

    private void rollbackSupportPlan(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM dbo.support_plans WHERE id = ?")) {
                ps.setLong(1, key.targetRecordId());
                ps.executeUpdate();
            }
            return;
        }
        JsonNode snap = requireSnapshot(key);
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.support_plans
                SET school_id = ?,
                    status = ?,
                    annual_review_due_on = ?,
                    reeval_due_on = ?,
                    primary_disability_code = ?,
                    lre_code = ?,
                    lre_gen_ed_pct = ?,
                    esy_required = ?,
                    initial_iep_date = ?,
                    meeting_held_on = ?,
                    exited_on = ?,
                    exit_reason_code = ?,
                    primary_program_service_code = ?,
                    state_assessment_pathway = ?,
                    parent_consent_status = ?,
                    fape_notice_due_on = ?,
                    fape_notice_delivered_on = ?,
                    fape_notice_delivery_method = ?,
                    parent_consent_due_on = ?,
                    implementation_due_on = ?,
                    implementation_started_on = ?,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            ps.setLong(1, snap.path("school_id").asLong());
            ps.setString(2, snap.path("status").asString("active"));
            setDate(ps, 3, jsonDate(snap, "annual_review_due_on"));
            setDate(ps, 4, jsonDate(snap, "reeval_due_on"));
            setString(ps, 5, jsonString(snap, "primary_disability_code"));
            setString(ps, 6, jsonString(snap, "lre_code"));
            setDecimal(ps, 7, jsonDecimal(snap, "lre_gen_ed_pct"));
            ps.setBoolean(8, snap.path("esy_required").asBoolean(false));
            setDate(ps, 9, jsonDate(snap, "initial_iep_date"));
            setDate(ps, 10, jsonDate(snap, "meeting_held_on"));
            setDate(ps, 11, jsonDate(snap, "exited_on"));
            setString(ps, 12, jsonString(snap, "exit_reason_code"));
            setString(ps, 13, jsonString(snap, "primary_program_service_code"));
            setString(ps, 14, jsonString(snap, "state_assessment_pathway"));
            ps.setString(15, snap.path("parent_consent_status").asString("not_requested"));
            setDate(ps, 16, jsonDate(snap, "fape_notice_due_on"));
            setDate(ps, 17, jsonDate(snap, "fape_notice_delivered_on"));
            setString(ps, 18, jsonString(snap, "fape_notice_delivery_method"));
            setDate(ps, 19, jsonDate(snap, "parent_consent_due_on"));
            setDate(ps, 20, jsonDate(snap, "implementation_due_on"));
            setDate(ps, 21, jsonDate(snap, "implementation_started_on"));
            ps.setLong(22, key.targetRecordId());
            ps.executeUpdate();
        }
    }

    private void rollbackAccommodation(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM dbo.plan_accommodations WHERE id = ?")) {
                ps.setLong(1, key.targetRecordId());
                ps.executeUpdate();
            }
            return;
        }
        JsonNode snap = requireSnapshot(key);
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.plan_accommodations
                SET accommodation_scope = ?,
                    applies_to_host_schools = ?,
                    is_modification = ?,
                    active = ?,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            ps.setString(1, snap.path("accommodation_scope").asString("classroom"));
            ps.setBoolean(2, snap.path("applies_to_host_schools").asBoolean(true));
            ps.setBoolean(3, snap.path("is_modification").asBoolean(false));
            ps.setBoolean(4, snap.path("active").asBoolean(true));
            ps.setLong(5, key.targetRecordId());
            ps.executeUpdate();
        }
    }

    // ---- 2. SPED_SERVICE_MINUTES Apply & Rollback ------------------------------------------------------

    private LoadRowOutcome applyServiceMinutesRow(
            Connection conn,
            StagedRowRecord row,
            AppliedKeyRecorder recorder) throws SQLException {
        StudentRef student = resolveStudentOrThrow(conn, row);
        String planType = requiredLower(row, "plan_type");
        LocalDate planEffectiveOn = requiredDate(row, "plan_effective_on");

        ExistingPlan parentPlan = findExistingSupportPlan(conn, student.id(), planType, planEffectiveOn);
        if (parentPlan == null) {
            throw new IllegalStateException(
                    "Parent support plan not found for staged line " + row.sourceLine()
                            + "; commit SPED_PLAN batch before SPED_SERVICE_MINUTES.");
        }

        String serviceType = row.field("service_type");
        String frequencyUnit = requiredLower(row, "frequency_unit");
        BigDecimal minutesPerPeriod = requiredDecimalScale2(row, "minutes_per_period");
        String providerRole = blankToNull(row.field("provider_role"));
        String setting = blankToNull(row.field("setting"));
        String serviceCategory = optionalLowerOrDefault(row, "service_category", "related_service");
        String providerDiscipline = blankToNull(optionalLowerOrNull(row, "provider_discipline"));
        LocalDate startsOn = optionalDate(row, "starts_on");
        LocalDate endsOn = optionalDate(row, "ends_on");
        boolean isGroupEligible = optionalBoolOrDefault(row, "is_group_eligible", true);
        boolean medicaidCandidate = optionalBoolOrDefault(row, "medicaid_billable_candidate", false);
        String defaultCptCode = blankToNull(row.field("default_cpt_code"));
        boolean active = optionalBoolOrDefault(row, "active", true);

        ExistingServiceMinutes existing = findExistingServiceMinutes(
                conn, parentPlan.id(), serviceType, frequencyUnit);

        if (existing == null) {
            long id = insertReturningId(conn, """
                    SET NOCOUNT ON;
                    INSERT INTO dbo.plan_service_minutes (
                        support_plan_id, service_type, provider_role,
                        minutes_per_period, frequency_unit, setting,
                        active, service_category, provider_discipline,
                        starts_on, ends_on, is_group_eligible,
                        medicaid_billable_candidate, default_cpt_code
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """, ps -> {
                ps.setLong(1, parentPlan.id());
                ps.setString(2, serviceType);
                setString(ps, 3, providerRole);
                ps.setBigDecimal(4, minutesPerPeriod);
                ps.setString(5, frequencyUnit);
                setString(ps, 6, setting);
                ps.setBoolean(7, active);
                ps.setString(8, serviceCategory);
                setString(ps, 9, providerDiscipline);
                setDate(ps, 10, startsOn);
                setDate(ps, 11, endsOn);
                ps.setBoolean(12, isGroupEligible);
                ps.setBoolean(13, medicaidCandidate);
                setString(ps, 14, defaultCptCode);
            });
            recorder.recordInsert(row.id(), TABLE_PLAN_SERVICE_MINUTES, id);
            return LoadRowOutcome.INSERTED;
        }

        boolean changed = !Objects.equals(existing.providerRole(), providerRole)
                || !decimalsEqual(existing.minutesPerPeriod(), minutesPerPeriod)
                || !Objects.equals(existing.setting(), setting)
                || !Objects.equals(existing.serviceCategory(), serviceCategory)
                || !Objects.equals(existing.providerDiscipline(), providerDiscipline)
                || !Objects.equals(existing.startsOn(), startsOn)
                || !Objects.equals(existing.endsOn(), endsOn)
                || existing.isGroupEligible() != isGroupEligible
                || existing.medicaidBillableCandidate() != medicaidCandidate
                || !Objects.equals(existing.defaultCptCode(), defaultCptCode)
                || existing.active() != active;

        if (!changed) {
            return LoadRowOutcome.SKIPPED;
        }

        String snapshot = existing.toSnapshotJson();
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.plan_service_minutes
                SET provider_role = ?,
                    minutes_per_period = ?,
                    setting = ?,
                    active = ?,
                    service_category = ?,
                    provider_discipline = ?,
                    starts_on = ?,
                    ends_on = ?,
                    is_group_eligible = ?,
                    medicaid_billable_candidate = ?,
                    default_cpt_code = ?,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            setString(ps, 1, providerRole);
            ps.setBigDecimal(2, minutesPerPeriod);
            setString(ps, 3, setting);
            ps.setBoolean(4, active);
            ps.setString(5, serviceCategory);
            setString(ps, 6, providerDiscipline);
            setDate(ps, 7, startsOn);
            setDate(ps, 8, endsOn);
            ps.setBoolean(9, isGroupEligible);
            ps.setBoolean(10, medicaidCandidate);
            setString(ps, 11, defaultCptCode);
            ps.setLong(12, existing.id());
            ps.executeUpdate();
        }
        recorder.recordUpdate(row.id(), TABLE_PLAN_SERVICE_MINUTES, existing.id(), snapshot);
        return LoadRowOutcome.UPDATED;
    }

    private void rollbackServiceMinutes(Connection conn, AppliedKeyEntry key) throws SQLException {
        if (key.isInsert()) {
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM dbo.plan_service_minutes WHERE id = ?")) {
                ps.setLong(1, key.targetRecordId());
                ps.executeUpdate();
            }
            return;
        }
        JsonNode snap = requireSnapshot(key);
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE dbo.plan_service_minutes
                SET provider_role = ?,
                    minutes_per_period = ?,
                    setting = ?,
                    active = ?,
                    service_category = ?,
                    provider_discipline = ?,
                    starts_on = ?,
                    ends_on = ?,
                    is_group_eligible = ?,
                    medicaid_billable_candidate = ?,
                    default_cpt_code = ?,
                    updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """)) {
            setString(ps, 1, jsonString(snap, "provider_role"));
            BigDecimal priorMinutes = jsonDecimal(snap, "minutes_per_period");
            ps.setBigDecimal(2, priorMinutes == null ? BigDecimal.ZERO.setScale(2) : priorMinutes);
            setString(ps, 3, jsonString(snap, "setting"));
            ps.setBoolean(4, snap.path("active").asBoolean(true));
            ps.setString(5, snap.path("service_category").asString("related_service"));
            setString(ps, 6, jsonString(snap, "provider_discipline"));
            setDate(ps, 7, jsonDate(snap, "starts_on"));
            setDate(ps, 8, jsonDate(snap, "ends_on"));
            ps.setBoolean(9, snap.path("is_group_eligible").asBoolean(true));
            ps.setBoolean(10, snap.path("medicaid_billable_candidate").asBoolean(false));
            setString(ps, 11, jsonString(snap, "default_cpt_code"));
            ps.setLong(12, key.targetRecordId());
            ps.executeUpdate();
        }
    }

    // ---- Database Lookups & Snapshot Records -----------------------------------------------------------

    private record StudentRef(long id, long schoolId) {}

    private static StudentRef resolveStudentOrThrow(Connection conn, StagedRowRecord row) throws SQLException {
        String sisId = row.field("student_sis_id");
        if (sisId.isEmpty() && row.studentSisId() != null) {
            sisId = row.studentSisId().strip();
        }
        if (sisId.isEmpty()) {
            throw new IllegalStateException("Missing student_sis_id on staged line " + row.sourceLine());
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id, school_id
                FROM dbo.students
                WHERE sis_id COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            ps.setString(1, sisId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new StudentRef(rs.getLong("id"), rs.getLong("school_id"));
                }
            }
        }
        throw new IllegalStateException("Target student record not found for staged line " + row.sourceLine());
    }

    private static long resolveSchoolId(Connection conn, String schoolCode, long fallbackSchoolId) throws SQLException {
        if (schoolCode == null || schoolCode.isBlank()) {
            return fallbackSchoolId;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.schools
                WHERE state_school_code COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                   OR name COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            String trimmed = schoolCode.strip();
            ps.setString(1, trimmed);
            ps.setString(2, trimmed);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong("id");
                }
            }
        }
        return fallbackSchoolId;
    }

    private record ExistingPlan(
            long id,
            long schoolId,
            String status,
            LocalDate annualReviewDueOn,
            LocalDate reevalDueOn,
            String primaryDisabilityCode,
            String lreCode,
            BigDecimal lreGenEdPct,
            boolean esyRequired,
            LocalDate initialIepDate,
            LocalDate meetingHeldOn,
            LocalDate exitedOn,
            String exitReasonCode,
            String primaryProgramServiceCode,
            String stateAssessmentPathway,
            String parentConsentStatus,
            LocalDate fapeNoticeDueOn,
            LocalDate fapeNoticeDeliveredOn,
            String fapeNoticeDeliveryMethod,
            LocalDate parentConsentDueOn,
            LocalDate implementationDueOn,
            LocalDate implementationStartedOn) {

        String toSnapshotJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("school_id", schoolId);
            m.put("status", status);
            m.put("annual_review_due_on", dateStr(annualReviewDueOn));
            m.put("reeval_due_on", dateStr(reevalDueOn));
            m.put("primary_disability_code", primaryDisabilityCode);
            m.put("lre_code", lreCode);
            m.put("lre_gen_ed_pct", lreGenEdPct == null ? null : lreGenEdPct.toPlainString());
            m.put("esy_required", esyRequired);
            m.put("initial_iep_date", dateStr(initialIepDate));
            m.put("meeting_held_on", dateStr(meetingHeldOn));
            m.put("exited_on", dateStr(exitedOn));
            m.put("exit_reason_code", exitReasonCode);
            m.put("primary_program_service_code", primaryProgramServiceCode);
            m.put("state_assessment_pathway", stateAssessmentPathway);
            m.put("parent_consent_status", parentConsentStatus);
            m.put("fape_notice_due_on", dateStr(fapeNoticeDueOn));
            m.put("fape_notice_delivered_on", dateStr(fapeNoticeDeliveredOn));
            m.put("fape_notice_delivery_method", fapeNoticeDeliveryMethod);
            m.put("parent_consent_due_on", dateStr(parentConsentDueOn));
            m.put("implementation_due_on", dateStr(implementationDueOn));
            m.put("implementation_started_on", dateStr(implementationStartedOn));
            return JSON.writeValueAsString(m);
        }
    }

    private static ExistingPlan findExistingSupportPlan(
            Connection conn,
            long studentId,
            String planType,
            LocalDate effectiveOn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1)
                       id, school_id, status, annual_review_due_on, reeval_due_on,
                       primary_disability_code, lre_code, lre_gen_ed_pct, esy_required,
                       initial_iep_date, meeting_held_on, exited_on, exit_reason_code,
                       primary_program_service_code, state_assessment_pathway, parent_consent_status,
                       fape_notice_due_on, fape_notice_delivered_on, fape_notice_delivery_method,
                       parent_consent_due_on, implementation_due_on, implementation_started_on
                FROM dbo.support_plans
                WHERE student_id = ?
                  AND plan_type COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND effective_on = ?
                ORDER BY id ASC
                """)) {
            ps.setLong(1, studentId);
            ps.setString(2, planType);
            ps.setDate(3, Date.valueOf(effectiveOn));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExistingPlan(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("status"),
                        readDate(rs, "annual_review_due_on"),
                        readDate(rs, "reeval_due_on"),
                        rs.getString("primary_disability_code"),
                        rs.getString("lre_code"),
                        rs.getBigDecimal("lre_gen_ed_pct"),
                        rs.getBoolean("esy_required"),
                        readDate(rs, "initial_iep_date"),
                        readDate(rs, "meeting_held_on"),
                        readDate(rs, "exited_on"),
                        rs.getString("exit_reason_code"),
                        rs.getString("primary_program_service_code"),
                        rs.getString("state_assessment_pathway"),
                        rs.getString("parent_consent_status"),
                        readDate(rs, "fape_notice_due_on"),
                        readDate(rs, "fape_notice_delivered_on"),
                        rs.getString("fape_notice_delivery_method"),
                        readDate(rs, "parent_consent_due_on"),
                        readDate(rs, "implementation_due_on"),
                        readDate(rs, "implementation_started_on"));
            }
        }
    }

    private record ExistingAccommodation(
            long id,
            String accommodationScope,
            boolean appliesToHostSchools,
            boolean isModification,
            boolean active) {

        String toSnapshotJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("accommodation_scope", accommodationScope);
            m.put("applies_to_host_schools", appliesToHostSchools);
            m.put("is_modification", isModification);
            m.put("active", active);
            return JSON.writeValueAsString(m);
        }
    }

    private static ExistingAccommodation findExistingAccommodation(
            Connection conn,
            long supportPlanId,
            String category,
            String description) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id, accommodation_scope, applies_to_host_schools, is_modification, active
                FROM dbo.plan_accommodations
                WHERE support_plan_id = ?
                  AND category COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND description COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            ps.setLong(1, supportPlanId);
            ps.setString(2, category);
            ps.setString(3, description);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExistingAccommodation(
                        rs.getLong("id"),
                        rs.getString("accommodation_scope"),
                        rs.getBoolean("applies_to_host_schools"),
                        rs.getBoolean("is_modification"),
                        rs.getBoolean("active"));
            }
        }
    }

    private record ExistingServiceMinutes(
            long id,
            String providerRole,
            BigDecimal minutesPerPeriod,
            String setting,
            String serviceCategory,
            String providerDiscipline,
            LocalDate startsOn,
            LocalDate endsOn,
            boolean isGroupEligible,
            boolean medicaidBillableCandidate,
            String defaultCptCode,
            boolean active) {

        String toSnapshotJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("provider_role", providerRole);
            m.put("minutes_per_period", minutesPerPeriod == null ? null : minutesPerPeriod.toPlainString());
            m.put("setting", setting);
            m.put("service_category", serviceCategory);
            m.put("provider_discipline", providerDiscipline);
            m.put("starts_on", dateStr(startsOn));
            m.put("ends_on", dateStr(endsOn));
            m.put("is_group_eligible", isGroupEligible);
            m.put("medicaid_billable_candidate", medicaidBillableCandidate);
            m.put("default_cpt_code", defaultCptCode);
            m.put("active", active);
            return JSON.writeValueAsString(m);
        }
    }

    private static ExistingServiceMinutes findExistingServiceMinutes(
            Connection conn,
            long supportPlanId,
            String serviceType,
            String frequencyUnit) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1)
                       id, provider_role, minutes_per_period, setting, service_category,
                       provider_discipline, starts_on, ends_on, is_group_eligible,
                       medicaid_billable_candidate, default_cpt_code, active
                FROM dbo.plan_service_minutes
                WHERE support_plan_id = ?
                  AND service_type COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                  AND frequency_unit COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                ORDER BY id ASC
                """)) {
            ps.setLong(1, supportPlanId);
            ps.setString(2, serviceType);
            ps.setString(3, frequencyUnit);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new ExistingServiceMinutes(
                        rs.getLong("id"),
                        rs.getString("provider_role"),
                        rs.getBigDecimal("minutes_per_period"),
                        rs.getString("setting"),
                        rs.getString("service_category"),
                        rs.getString("provider_discipline"),
                        readDate(rs, "starts_on"),
                        readDate(rs, "ends_on"),
                        rs.getBoolean("is_group_eligible"),
                        rs.getBoolean("medicaid_billable_candidate"),
                        rs.getString("default_cpt_code"),
                        rs.getBoolean("active"));
            }
        }
    }

    // ---- JDBC & Parsing Utilities ----------------------------------------------------------------------

    @FunctionalInterface
    private interface SqlBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private static long insertReturningId(Connection conn, String sql, SqlBinder binder) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            binder.bind(ps);
            boolean hasResult = ps.execute();
            while (!hasResult && ps.getUpdateCount() != -1) {
                hasResult = ps.getMoreResults();
            }
            if (!hasResult) {
                throw new SQLException("Expected generated SCOPE_IDENTITY() result set");
            }
            try (ResultSet rs = ps.getResultSet()) {
                if (!rs.next()) {
                    throw new SQLException("Empty generated SCOPE_IDENTITY() result set");
                }
                return rs.getLong(1);
            }
        }
    }

    private static JsonNode requireSnapshot(AppliedKeyEntry key) {
        if (key.priorSnapshotJson() == null || key.priorSnapshotJson().isBlank()) {
            throw new IllegalStateException(
                    "Missing priorSnapshotJson for UPDATE rollback on " + key.targetTable()
                            + " id=" + key.targetRecordId());
        }
        return JSON.readTree(key.priorSnapshotJson());
    }

    private static String requiredLower(StagedRowRecord row, String field) {
        String val = row.field(field);
        if (val.isEmpty()) {
            throw new IllegalStateException("Missing required field '" + field + "' on line " + row.sourceLine());
        }
        return val.toLowerCase(Locale.ROOT);
    }

    private static String optionalLowerOrDefault(StagedRowRecord row, String field, String defaultValue) {
        String val = row.field(field);
        return val.isEmpty() ? defaultValue : val.toLowerCase(Locale.ROOT);
    }

    private static String optionalLowerOrNull(StagedRowRecord row, String field) {
        String val = row.field(field);
        return val.isEmpty() ? null : val.toLowerCase(Locale.ROOT);
    }

    private static LocalDate requiredDate(StagedRowRecord row, String field) {
        return HistoricalRowSpec.parseDate(row.field(field))
                .orElseThrow(() -> new IllegalStateException(
                        "Invalid required date '" + field + "' on line " + row.sourceLine()));
    }

    private static LocalDate optionalDate(StagedRowRecord row, String field) {
        String raw = row.field(field);
        return raw.isEmpty() ? null : HistoricalRowSpec.parseDate(raw).orElse(null);
    }

    private static BigDecimal requiredDecimalScale2(StagedRowRecord row, String field) {
        BigDecimal d = HistoricalRowSpec.parseDecimal(row.field(field))
                .orElseThrow(() -> new IllegalStateException(
                        "Invalid required decimal '" + field + "' on line " + row.sourceLine()));
        return d.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static BigDecimal optionalDecimalScale2(StagedRowRecord row, String field) {
        String raw = row.field(field);
        if (raw.isEmpty()) {
            return null;
        }
        return HistoricalRowSpec.parseDecimal(raw)
                .map(d -> d.setScale(2, RoundingMode.UNNECESSARY))
                .orElse(null);
    }

    private static boolean optionalBoolOrDefault(StagedRowRecord row, String field, boolean defaultValue) {
        String raw = row.field(field);
        if (raw.isEmpty()) {
            return defaultValue;
        }
        return HistoricalRowSpec.parseBoolean(raw).orElse(defaultValue);
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.strip();
    }

    private static String dateStr(LocalDate d) {
        return d == null ? null : d.toString();
    }

    private static LocalDate readDate(ResultSet rs, String col) throws SQLException {
        Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
    }

    private static void setDate(PreparedStatement ps, int index, LocalDate value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DATE);
        } else {
            ps.setDate(index, Date.valueOf(value));
        }
    }

    private static void setString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setDecimal(PreparedStatement ps, int index, BigDecimal value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DECIMAL);
        } else {
            ps.setBigDecimal(index, value);
        }
    }

    private static boolean decimalsEqual(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.compareTo(b) == 0;
    }

    private static String jsonString(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return (child == null || child.isNull()) ? null : child.asString();
    }

    private static LocalDate jsonDate(JsonNode node, String field) {
        String text = jsonString(node, field);
        return (text == null || text.isBlank()) ? null : LocalDate.parse(text);
    }

    private static BigDecimal jsonDecimal(JsonNode node, String field) {
        String text = jsonString(node, field);
        return (text == null || text.isBlank()) ? null : new BigDecimal(text);
    }
}
