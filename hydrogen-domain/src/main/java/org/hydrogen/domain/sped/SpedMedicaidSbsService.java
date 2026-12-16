package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.CreateMedicaidBatchCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidClaimBatch;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidClaimLine;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidConsentRecord;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidEligibleSession;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.MedicaidExportPayload;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.UpsertMedicaidConsentCommand;
import org.hydrogen.domain.sped.SpedAccessService.ComplianceScope;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.MedicaidClaimValidationInput;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.MedicaidClaimValidationResult;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Phase 2 Michigan School-Based Services (SBS / Medicaid) claiming.
 *
 * <p>Strictly gated on {@code sped.medicaid_billing} AND
 * {@code dbo.sped_district_settings.medicaid_sbs_enabled = 1}. Produces immutable, locally staged
 * 837P-compatible CSV/JSON export files with SHA-256 checksums and performs <strong>zero external
 * network egress</strong>.
 *
 * <p>Batch creation and finalization are serialized via {@link AppLockService}
 * ({@code sped:medicaid:batch:{schoolYearId}}, 30s) and backed by SQL Server's
 * {@code uq_sped_medicaid_session_once} constraint and {@code THROW 51022} immutability triggers.
 */
public class SpedMedicaidSbsService {

    private static final int BATCH_LOCK_TIMEOUT_SECONDS = 30;
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final String PLACE_OF_SERVICE_SCHOOL = "03";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static final Set<String> VALID_CONSENT_STATUSES = Set.of(
            "not_requested", "consented", "declined", "revoked");

    public static final Set<String> VALID_EXPORT_FORMATS = Set.of("csv_837p", "json_837p");

    private final SpedAccessService accessService;
    private final SpedDistrictSettingsService settingsService;
    private final SpecialProgramsCompliancePack compliancePack;
    private final AppLockService appLockService;

    public SpedMedicaidSbsService(
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            SpecialProgramsCompliancePack compliancePack,
            AppLockService appLockService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.compliancePack = compliancePack != null ? compliancePack : MichiganSpecialProgramsPack.INSTANCE;
        this.appLockService = appLockService;
    }

    // ---- 1. Parent Medicaid Billing Consent & Annual Notice Ledger -------------------------------------

    /**
     * Records or updates one-time parent Medicaid billing consent ({@code 34 CFR 300.154(d)}),
     * annual written notification date, and physician referral/NPI metadata in {@code dbo.sped_medicaid_consents}.
     */
    public MedicaidConsentRecord upsertMedicaidConsent(
            DataSource ds, long actorUserId, UpsertMedicaidConsentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        requireMedicaidEnabled(ds);
        if (cmd.studentId() <= 0) {
            throw new SpedValidationException("studentId must be positive");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = resolveStudentSchoolId(jdbc, cmd.studentId());
        requireConsentManageAccess(ds, actorUserId, cmd.studentId(), schoolId);

        String consentStatus = normalizeEnum(cmd.consentStatus(), VALID_CONSENT_STATUSES, "consent_status");
        String beneficiaryId = cleanOptional(cmd.medicaidBeneficiaryId(), 32);
        String physicianNpi = cleanOptional(cmd.physicianNpi(), 16);
        if (physicianNpi != null && !MichiganSpecialProgramsPack.isValidNpi(physicianNpi)) {
            throw new SpedValidationException("physician_npi must be a valid 10-digit Luhn-checked NPI");
        }

        LocalDate consentedOn = cmd.consentedOn();
        LocalDate revokedOn = cmd.revokedOn();
        if ("consented".equals(consentStatus)) {
            if (consentedOn == null) {
                consentedOn = LocalDate.now();
            }
            revokedOn = null;
        } else if ("revoked".equals(consentStatus)) {
            if (revokedOn == null) {
                revokedOn = LocalDate.now();
            }
        }
        final LocalDate finalConsentedOn = consentedOn;
        final LocalDate finalRevokedOn = revokedOn;

        inAuditedTx(ds, actorUserId, null, 0, conn -> {
            Long existingId = null;
            try (PreparedStatement find = conn.prepareStatement("""
                    SELECT id
                    FROM dbo.sped_medicaid_consents WITH (UPDLOCK, HOLDLOCK)
                    WHERE student_id = ?
                    """)) {
                find.setLong(1, cmd.studentId());
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong("id");
                    }
                }
            }

            if (existingId != null) {
                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.sped_medicaid_consents
                        SET medicaid_beneficiary_id = ?,
                            consent_status = ?,
                            consent_signature_id = ?,
                            consented_on = ?,
                            revoked_on = ?,
                            last_annual_notice_on = ?,
                            physician_referral_on = ?,
                            physician_npi = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    setNullableString(upd, 1, beneficiaryId);
                    upd.setString(2, consentStatus);
                    setNullableLong(upd, 3, cmd.consentSignatureId());
                    setNullableDate(upd, 4, finalConsentedOn);
                    setNullableDate(upd, 5, finalRevokedOn);
                    setNullableDate(upd, 6, cmd.lastAnnualNoticeOn());
                    setNullableDate(upd, 7, cmd.physicianReferralOn());
                    setNullableString(upd, 8, physicianNpi);
                    upd.setLong(9, existingId);
                    upd.executeUpdate();
                }
            } else {
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.sped_medicaid_consents (
                            student_id, medicaid_beneficiary_id, consent_status, consent_signature_id,
                            consented_on, revoked_on, last_annual_notice_on,
                            physician_referral_on, physician_npi
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    ins.setLong(1, cmd.studentId());
                    setNullableString(ins, 2, beneficiaryId);
                    ins.setString(3, consentStatus);
                    setNullableLong(ins, 4, cmd.consentSignatureId());
                    setNullableDate(ins, 5, finalConsentedOn);
                    setNullableDate(ins, 6, finalRevokedOn);
                    setNullableDate(ins, 7, cmd.lastAnnualNoticeOn());
                    setNullableDate(ins, 8, cmd.physicianReferralOn());
                    setNullableString(ins, 9, physicianNpi);
                    ins.executeUpdate();
                }
            }
            return null;
        });

        return loadConsentByStudent(JdbcClient.create(ds), cmd.studentId())
                .orElseThrow(() -> new SpedNotFoundException("Medicaid consent for student " + cmd.studentId() + " not found"));
    }

    /** Revokes an existing student Medicaid billing consent cleanly. */
    public MedicaidConsentRecord revokeMedicaidConsent(
            DataSource ds, long actorUserId, long studentId, LocalDate revokedOn) {
        Objects.requireNonNull(ds, "ds");
        requireMedicaidEnabled(ds);
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = resolveStudentSchoolId(jdbc, studentId);
        requireConsentManageAccess(ds, actorUserId, studentId, schoolId);

        MedicaidConsentRecord existing = loadConsentByStudent(jdbc, studentId)
                .orElseThrow(() -> new SpedNotFoundException("Medicaid consent for student " + studentId + " not found"));
        return upsertMedicaidConsent(ds, actorUserId, new UpsertMedicaidConsentCommand(
                studentId,
                existing.medicaidBeneficiaryId(),
                "revoked",
                existing.consentSignatureId(),
                existing.consentedOn(),
                revokedOn != null ? revokedOn : LocalDate.now(),
                existing.lastAnnualNoticeOn(),
                existing.physicianReferralOn(),
                existing.physicianNpi()));
    }

    public Optional<MedicaidConsentRecord> getMedicaidConsent(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        requireMedicaidEnabled(ds);
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = resolveStudentSchoolId(jdbc, studentId);
        requireConsentManageAccess(ds, actorUserId, studentId, schoolId);
        return loadConsentByStudent(jdbc, studentId);
    }

    // ---- 2. Claimable Delivered Session Discovery & Compliance Validation ------------------------------

    /**
     * Discovers unclaimed delivered related-service sessions that meet database pre-conditions
     * ({@code session_status = 'delivered'}, {@code cosign_status IN ('not_required', 'cosigned')},
     * active parent Medicaid consent, not voided, and not already claimed in
     * {@code dbo.sped_medicaid_claim_lines}), validating every candidate through
     * {@link SpecialProgramsCompliancePack#validateMedicaidClaim(MedicaidClaimValidationInput)}.
     */
    public List<MedicaidEligibleSession> listEligibleSessions(
            DataSource ds, long actorUserId, LocalDate fromDate, LocalDate toDate, boolean billableOnly) {
        Objects.requireNonNull(ds, "ds");
        SpedDistrictSettings settings = requireMedicaidEnabled(ds);
        ComplianceScope scope = requireBillingScope(ds, actorUserId);
        return discoverEligibleSessionsInternal(JdbcClient.create(ds), scope, settings, fromDate, toDate, billableOnly);
    }

    // ---- 3. Draft Batch Creation & Immutable Finalization ----------------------------------------------

    /**
     * Creates a draft Michigan SBS claim batch ({@code dbo.sped_medicaid_claim_batches} +
     * {@code dbo.sped_medicaid_claim_lines} with {@code finalized = 0}), serialized on
     * {@code sped:medicaid:batch:{schoolYearId}} (30s).
     *
     * <p>Every included session must be delivered, co-signed (if supervised), covered by active parent
     * Medicaid consent, unclaimed, and validated as billable by {@link SpecialProgramsCompliancePack}.
     */
    public MedicaidClaimBatch createDraftBatch(
            DataSource ds, long actorUserId, CreateMedicaidBatchCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SpedDistrictSettings settings = requireMedicaidEnabled(ds);
        ComplianceScope scope = requireBillingScope(ds, actorUserId);

        String exportFormat = (cmd.exportFormat() == null || cmd.exportFormat().isBlank())
                ? "csv_837p"
                : normalizeEnum(cmd.exportFormat(), VALID_EXPORT_FORMATS, "export_format");
        if (cmd.serviceFromDate() == null || cmd.serviceToDate() == null) {
            throw new SpedValidationException("service_from_date and service_to_date are required");
        }
        if (cmd.serviceToDate().isBefore(cmd.serviceFromDate())) {
            throw new SpedValidationException("service_to_date must not precede service_from_date");
        }
        long schoolYearId = (cmd.schoolYearId() != null && cmd.schoolYearId() > 0)
                ? cmd.schoolYearId()
                : settingsService.resolveCurrentSchoolYearId(ds);
        String batchCode = (cmd.batchCode() == null || cmd.batchCode().isBlank())
                ? "MI-SBS-" + cmd.serviceFromDate() + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT)
                : requireTrimmed(cmd.batchCode(), "batch_code", 40);

        String lockKey = "sped:medicaid:batch:" + schoolYearId;
        long batchId = inAuditedTx(ds, actorUserId, lockKey, BATCH_LOCK_TIMEOUT_SECONDS, conn -> {
            JdbcClient txJdbc = JdbcClient.create(ds);
            List<MedicaidEligibleSession> discovered = discoverEligibleSessionsInternal(
                    txJdbc, scope, settings, cmd.serviceFromDate(), cmd.serviceToDate(), false);

            List<MedicaidEligibleSession> selected;
            if (!cmd.sessionIds().isEmpty()) {
                Map<Long, MedicaidEligibleSession> byId = new HashMap<>();
                for (MedicaidEligibleSession s : discovered) {
                    byId.put(s.sessionId(), s);
                }
                Set<Long> requested = new LinkedHashSet<>(cmd.sessionIds());
                selected = new ArrayList<>(requested.size());
                for (Long requestedId : requested) {
                    if (requestedId == null || requestedId <= 0) {
                        throw new SpedValidationException("Requested service session id must be positive");
                    }
                    MedicaidEligibleSession candidate = byId.get(requestedId);
                    if (candidate == null) {
                        throw new SpedValidationException(explainIneligibleSession(txJdbc, requestedId));
                    }
                    if (!candidate.billable()) {
                        throw new SpedValidationException("Session " + requestedId + " failed Medicaid SBS validation: "
                                + String.join("; ", candidate.blockingErrors()));
                    }
                    selected.add(candidate);
                }
            } else {
                selected = discovered.stream().filter(MedicaidEligibleSession::billable).toList();
            }

            if (selected.isEmpty()) {
                throw new SpedValidationException("No eligible billable Medicaid SBS sessions found for this batch");
            }

            BigDecimal totalUnits = ZERO;
            for (MedicaidEligibleSession s : selected) {
                totalUnits = totalUnits.add(s.computedUnits());
            }
            totalUnits = totalUnits.setScale(2, RoundingMode.HALF_UP);

            long createdBatchId;
            try (PreparedStatement insBatch = conn.prepareStatement("""
                    INSERT INTO dbo.sped_medicaid_claim_batches (
                        school_year_id, batch_code, export_format, service_from_date, service_to_date,
                        status, line_count, total_units, created_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, N'draft', ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                insBatch.setLong(1, schoolYearId);
                insBatch.setString(2, batchCode);
                insBatch.setString(3, exportFormat);
                insBatch.setDate(4, Date.valueOf(cmd.serviceFromDate()));
                insBatch.setDate(5, Date.valueOf(cmd.serviceToDate()));
                insBatch.setInt(6, selected.size());
                insBatch.setBigDecimal(7, totalUnits);
                insBatch.setLong(8, actorUserId);
                insBatch.executeUpdate();
                try (ResultSet keys = insBatch.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_medicaid_claim_batches returned no key");
                    }
                    createdBatchId = keys.getLong(1);
                }
            }

            try (PreparedStatement insLine = conn.prepareStatement("""
                    INSERT INTO dbo.sped_medicaid_claim_lines (
                        batch_id, service_delivery_session_id, student_id, service_date,
                        cpt_hcpcs_code, icd10_code, service_units,
                        rendering_provider_user_id, rendering_provider_npi,
                        supervising_provider_user_id, supervising_provider_npi, finalized
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    """)) {
                for (MedicaidEligibleSession s : selected) {
                    insLine.setLong(1, createdBatchId);
                    insLine.setLong(2, s.sessionId());
                    insLine.setLong(3, s.studentId());
                    insLine.setDate(4, Date.valueOf(s.sessionDate()));
                    insLine.setString(5, s.cptHcpcsCode());
                    insLine.setString(6, s.icd10Code());
                    insLine.setBigDecimal(7, s.computedUnits().setScale(2, RoundingMode.HALF_UP));
                    insLine.setLong(8, s.renderingProviderUserId());
                    insLine.setString(9, s.renderingProviderNpi());
                    setNullableLong(insLine, 10, s.supervisingProviderUserId());
                    setNullableString(insLine, 11, s.supervisingProviderNpi());
                    insLine.executeUpdate();
                }
            }

            return createdBatchId;
        });

        return loadBatchWithLines(JdbcClient.create(ds), batchId)
                .orElseThrow(() -> new SpedNotFoundException("Medicaid claim batch " + batchId + " not found"));
    }

    /**
     * Immutably finalizes a draft Medicaid SBS claim batch under {@link AppLockService} key
     * {@code sped:medicaid:batch:{schoolYearId}} (30s): locks every line with {@code finalized = 1},
     * computes {@code payload_sha256_hex} over the canonical local 837P export payload, and transitions
     * the batch header to {@code status = 'finalized'}. Once finalized, SQL Server {@code THROW 51022}
     * triggers prevent any UPDATE or DELETE on both the batch and its lines.
     */
    public MedicaidClaimBatch finalizeBatch(DataSource ds, long actorUserId, long batchId) {
        Objects.requireNonNull(ds, "ds");
        SpedDistrictSettings settings = requireMedicaidEnabled(ds);
        requireBillingScope(ds, actorUserId);

        MedicaidClaimBatch pre = loadBatchWithLines(JdbcClient.create(ds), batchId)
                .orElseThrow(() -> new SpedNotFoundException("Medicaid claim batch " + batchId + " not found"));
        if (pre.isFinalized()) {
            throw new SpedValidationException("Medicaid claim batch " + batchId + " is already finalized");
        }

        String lockKey = "sped:medicaid:batch:" + pre.schoolYearId();
        inAuditedTx(ds, actorUserId, lockKey, BATCH_LOCK_TIMEOUT_SECONDS, conn -> {
            JdbcClient txJdbc = JdbcClient.create(ds);
            MedicaidClaimBatch current = loadBatchWithLines(txJdbc, batchId)
                    .orElseThrow(() -> new SpedNotFoundException("Medicaid claim batch " + batchId + " not found"));
            if (current.isFinalized()) {
                throw new SpedValidationException("Medicaid claim batch " + batchId + " is already finalized");
            }
            if (current.lines().isEmpty()) {
                throw new SpedValidationException("Cannot finalize an empty Medicaid claim batch");
            }

            // Re-verify each line's session, active consented IEP, 12-month annual notice, beneficiary ID,
            // and individual Type-1 rendering/supervising NPI before sealing immutably (34 CFR 300.154(d)).
            String districtNpi = settings.districtMedicaidNpi() == null ? "" : settings.districtMedicaidNpi().trim();
            BigDecimal totalUnits = ZERO;
            for (MedicaidClaimLine line : current.lines()) {
                if (!MichiganSpecialProgramsPack.isValidNpi(line.renderingProviderNpi())
                        || (!districtNpi.isEmpty() && districtNpi.equals(line.renderingProviderNpi().trim()))) {
                    throw new SpedValidationException(
                            "Session " + line.serviceDeliverySessionId()
                                    + " requires a valid individual Type-1 rendering provider NPI (district Type-2 NPI cannot be substituted)");
                }
                Integer validRow = txJdbc.sql("""
                                SELECT COUNT(*)
                                FROM dbo.sped_service_delivery_sessions s
                                JOIN dbo.support_plans sp
                                  ON sp.id = s.support_plan_id
                                 AND sp.status = N'active'
                                 AND sp.plan_type = N'iep'
                                 AND (
                                     sp.parent_consent_status IN (N'consented', N'waived_annual')
                                     OR EXISTS (
                                         SELECT 1
                                         FROM dbo.sped_consent_signatures cs
                                         WHERE cs.student_id = sp.student_id
                                           AND cs.consent_purpose = N'initial_iep_services'
                                           AND cs.decision = N'consented'
                                           AND (cs.support_plan_id = sp.id OR cs.support_plan_id IS NULL)
                                     )
                                 )
                                JOIN dbo.plan_service_minutes psm
                                  ON psm.id = s.plan_service_minutes_id
                                 AND (psm.starts_on IS NULL OR s.session_date >= psm.starts_on)
                                 AND (psm.ends_on IS NULL OR s.session_date <= psm.ends_on)
                                JOIN dbo.sped_medicaid_consents mc
                                  ON mc.student_id = s.student_id
                                 AND mc.consent_status = N'consented'
                                 AND mc.revoked_on IS NULL
                                 AND mc.medicaid_beneficiary_id IS NOT NULL
                                 AND LEN(LTRIM(RTRIM(mc.medicaid_beneficiary_id))) > 0
                                 AND mc.last_annual_notice_on IS NOT NULL
                                 AND mc.last_annual_notice_on >= DATEADD(YEAR, -1, s.session_date)
                                WHERE s.id = ?
                                  AND s.voided_at IS NULL
                                  AND s.session_status = N'delivered'
                                  AND s.cosign_status IN (N'not_required', N'cosigned')
                                """)
                        .param(line.serviceDeliverySessionId())
                        .query(Integer.class)
                        .single();
                if (validRow == null || validRow == 0) {
                    throw new SpedValidationException(
                            "Session " + line.serviceDeliverySessionId()
                                    + " is no longer eligible for Medicaid SBS finalization "
                                    + "(check active consented IEP, 12-month annual notice, beneficiary ID, co-sign, or void status)");
                }
                boolean needsSupervisorNpi = line.supervisingProviderUserId() != null;
                if (!needsSupervisorNpi) {
                    String cosignSt = txJdbc.sql("SELECT cosign_status FROM dbo.sped_service_delivery_sessions WHERE id = ?")
                            .param(line.serviceDeliverySessionId())
                            .query(String.class)
                            .optional()
                            .orElse("");
                    needsSupervisorNpi = "cosigned".equalsIgnoreCase(cosignSt);
                }
                if (needsSupervisorNpi) {
                    if (!MichiganSpecialProgramsPack.isValidNpi(line.supervisingProviderNpi())
                            || (!districtNpi.isEmpty() && districtNpi.equals(line.supervisingProviderNpi().trim()))) {
                        throw new SpedValidationException(
                                "Supervised session " + line.serviceDeliverySessionId()
                                        + " requires a valid individual Type-1 supervising provider NPI "
                                        + "(district Type-2 NPI cannot be substituted)");
                    }
                }
                totalUnits = totalUnits.add(line.serviceUnits());
            }
            totalUnits = totalUnits.setScale(2, RoundingMode.HALF_UP);

            byte[] payloadBytes = buildExportBytes(current, current.lines(), settings, current.exportFormat(), totalUnits);
            String payloadSha256 = sha256Hex(payloadBytes);

            try (PreparedStatement lockLines = conn.prepareStatement("""
                    UPDATE dbo.sped_medicaid_claim_lines
                    SET finalized = 1
                    WHERE batch_id = ?
                      AND finalized = 0
                    """)) {
                lockLines.setLong(1, batchId);
                lockLines.executeUpdate();
            }

            try (PreparedStatement lockBatch = conn.prepareStatement("""
                    UPDATE dbo.sped_medicaid_claim_batches
                    SET status = N'finalized',
                        line_count = ?,
                        total_units = ?,
                        payload_sha256_hex = ?,
                        finalized_by_user_id = ?,
                        finalized_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND status = N'draft'
                    """)) {
                lockBatch.setInt(1, current.lines().size());
                lockBatch.setBigDecimal(2, totalUnits);
                lockBatch.setString(3, payloadSha256);
                lockBatch.setLong(4, actorUserId);
                lockBatch.setLong(5, batchId);
                int updated = lockBatch.executeUpdate();
                if (updated == 0) {
                    throw new SpedValidationException("Medicaid claim batch " + batchId + " could not be finalized");
                }
            }
            return null;
        });

        return loadBatchWithLines(JdbcClient.create(ds), batchId)
                .orElseThrow(() -> new SpedNotFoundException("Medicaid claim batch " + batchId + " not found"));
    }

    // ---- 4. Batch Retrieval & Local Zero-Egress 837P CSV/JSON Export -----------------------------------

    public MedicaidClaimBatch getBatch(DataSource ds, long actorUserId, long batchId) {
        Objects.requireNonNull(ds, "ds");
        requireMedicaidEnabled(ds);
        requireBillingScope(ds, actorUserId);
        return loadBatchWithLines(JdbcClient.create(ds), batchId)
                .orElseThrow(() -> new SpedNotFoundException("Medicaid claim batch " + batchId + " not found"));
    }

    public List<MedicaidClaimBatch> listBatches(DataSource ds, long actorUserId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        requireMedicaidEnabled(ds);
        requireBillingScope(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        List<BatchHeaderRow> headers = (schoolYearId != null && schoolYearId > 0)
                ? jdbc.sql(BATCH_SELECT_SQL + " WHERE b.school_year_id = ? ORDER BY b.created_at DESC, b.id DESC")
                        .param(schoolYearId)
                        .query((rs, n) -> mapBatchHeader(rs))
                        .list()
                : jdbc.sql(BATCH_SELECT_SQL + " ORDER BY b.created_at DESC, b.id DESC")
                        .query((rs, n) -> mapBatchHeader(rs))
                        .list();
        List<MedicaidClaimBatch> out = new ArrayList<>(headers.size());
        for (BatchHeaderRow h : headers) {
            out.add(h.withLines(loadLinesForBatch(jdbc, h.id())));
        }
        return List.copyOf(out);
    }

    /** Generates local zero-egress 837P CSV or JSON staging export bytes for {@code batchId}. */
    public MedicaidExportPayload exportBatchPayload(
            DataSource ds, long actorUserId, long batchId, String formatOverride) {
        Objects.requireNonNull(ds, "ds");
        SpedDistrictSettings settings = requireMedicaidEnabled(ds);
        requireBillingScope(ds, actorUserId);

        MedicaidClaimBatch batch = loadBatchWithLines(JdbcClient.create(ds), batchId)
                .orElseThrow(() -> new SpedNotFoundException("Medicaid claim batch " + batchId + " not found"));
        String format = (formatOverride == null || formatOverride.isBlank())
                ? batch.exportFormat()
                : normalizeEnum(formatOverride, VALID_EXPORT_FORMATS, "export_format");

        byte[] bytes = buildExportBytes(batch, batch.lines(), settings, format, batch.totalUnits());
        String sha256 = sha256Hex(bytes);
        String ext = "json_837p".equals(format) ? "json" : "csv";
        String contentType = "json_837p".equals(format)
                ? "application/json; charset=utf-8"
                : "text/csv; charset=utf-8";
        String safeCode = batch.batchCode().replaceAll("[^A-Za-z0-9._-]", "_");
        String fileName = safeCode + "_837p." + ext;

        return new MedicaidExportPayload(batch.id(), batch.batchCode(), format, fileName, contentType, sha256, bytes);
    }

    // ---- Internal Discovery, Validation & Canonical Export Builders ------------------------------------

    private List<MedicaidEligibleSession> discoverEligibleSessionsInternal(
            JdbcClient jdbc,
            ComplianceScope scope,
            SpedDistrictSettings settings,
            LocalDate fromDate,
            LocalDate toDate,
            boolean billableOnly) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT s.id AS session_id,
                       s.support_plan_id,
                       s.plan_service_minutes_id,
                       s.student_id,
                       st.sis_id,
                       st.first_name,
                       st.last_name,
                       mc.medicaid_beneficiary_id,
                       mc.physician_referral_on,
                       s.school_id,
                       s.session_date,
                       COALESCE(psp.discipline, psm.provider_discipline, N'other') AS provider_discipline,
                       s.provider_user_id,
                       pu.display_name AS rendering_provider_name,
                       psp.provider_npi AS rendering_provider_npi,
                       CAST(CASE WHEN COALESCE(psp.requires_cosign, 0) = 1 OR s.cosign_status = N'cosigned'
                                 THEN 1 ELSE 0 END AS BIT) AS provider_requires_cosign,
                       s.cosign_status,
                       CASE WHEN s.cosign_status = N'cosigned' THEN s.cosigned_by_user_id
                            ELSE psp.supervisor_user_id END AS supervising_provider_user_id,
                       su.display_name AS supervising_provider_name,
                       sup_npi.provider_npi AS supervising_provider_npi,
                       COALESCE(s.cpt_hcpcs_code, psm.default_cpt_code) AS cpt_hcpcs_code,
                       s.icd10_code,
                       s.delivered_minutes,
                       s.group_size
                FROM dbo.sped_service_delivery_sessions s
                JOIN dbo.students st ON st.id = s.student_id
                JOIN dbo.support_plans sp
                  ON sp.id = s.support_plan_id
                 AND sp.status = N'active'
                 AND sp.plan_type = N'iep'
                 AND (
                     sp.parent_consent_status IN (N'consented', N'waived_annual')
                     OR EXISTS (
                         SELECT 1
                         FROM dbo.sped_consent_signatures cs
                         WHERE cs.student_id = sp.student_id
                           AND cs.consent_purpose = N'initial_iep_services'
                           AND cs.decision = N'consented'
                           AND (cs.support_plan_id = sp.id OR cs.support_plan_id IS NULL)
                     )
                 )
                JOIN dbo.plan_service_minutes psm
                  ON psm.id = s.plan_service_minutes_id
                 AND (psm.starts_on IS NULL OR s.session_date >= psm.starts_on)
                 AND (psm.ends_on IS NULL OR s.session_date <= psm.ends_on)
                JOIN dbo.users pu ON pu.id = s.provider_user_id
                JOIN dbo.sped_medicaid_consents mc
                  ON mc.student_id = s.student_id
                 AND mc.consent_status = N'consented'
                 AND mc.revoked_on IS NULL
                 AND mc.medicaid_beneficiary_id IS NOT NULL
                 AND LEN(LTRIM(RTRIM(mc.medicaid_beneficiary_id))) > 0
                 AND mc.last_annual_notice_on IS NOT NULL
                 AND mc.last_annual_notice_on >= DATEADD(YEAR, -1, s.session_date)
                OUTER APPLY (
                    SELECT TOP (1) p.discipline, p.provider_npi, p.requires_cosign, p.supervisor_user_id
                    FROM dbo.plan_service_providers p
                    WHERE p.support_plan_id = s.support_plan_id
                      AND p.provider_user_id = s.provider_user_id
                      AND (p.plan_service_minutes_id = s.plan_service_minutes_id OR p.plan_service_minutes_id IS NULL)
                    ORDER BY CASE WHEN p.plan_service_minutes_id = s.plan_service_minutes_id THEN 0 ELSE 1 END,
                             p.active DESC, p.id DESC
                ) psp
                LEFT JOIN dbo.users su
                  ON su.id = CASE WHEN s.cosign_status = N'cosigned' THEN s.cosigned_by_user_id
                                  ELSE psp.supervisor_user_id END
                OUTER APPLY (
                    SELECT TOP (1) sp2.provider_npi
                    FROM dbo.plan_service_providers sp2
                    WHERE sp2.provider_user_id = CASE WHEN s.cosign_status = N'cosigned' THEN s.cosigned_by_user_id
                                                      ELSE psp.supervisor_user_id END
                      AND sp2.provider_npi IS NOT NULL
                    ORDER BY sp2.active DESC, sp2.id DESC
                ) sup_npi
                WHERE s.voided_at IS NULL
                  AND s.session_status = N'delivered'
                  AND s.cosign_status IN (N'not_required', N'cosigned')
                  AND NOT EXISTS (
                      SELECT 1 FROM dbo.sped_medicaid_claim_lines l
                      WHERE l.service_delivery_session_id = s.id
                  )
                """);
        if (fromDate != null) {
            sql.append(" AND s.session_date >= ?");
            params.add(Date.valueOf(fromDate));
        }
        if (toDate != null) {
            sql.append(" AND s.session_date <= ?");
            params.add(Date.valueOf(toDate));
        }
        if (!scope.districtWide()) {
            if (scope.schoolIds().isEmpty()) {
                return List.of();
            }
            sql.append(" AND s.school_id IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
        }
        sql.append(" ORDER BY s.session_date ASC, s.id ASC");

        List<MedicaidEligibleSession> evaluated = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    boolean requiresCosign = rs.getBoolean("provider_requires_cosign");
                    String cosignStatus = rs.getString("cosign_status");
                    boolean sessionCosigned = "cosigned".equalsIgnoreCase(cosignStatus);
                    Long supUserId = (requiresCosign || sessionCosigned)
                            ? nullableLong(rs, "supervising_provider_user_id")
                            : null;
                    String supName = (requiresCosign || sessionCosigned)
                            ? rs.getString("supervising_provider_name")
                            : null;
                    String supNpi = (requiresCosign || sessionCosigned)
                            ? rs.getString("supervising_provider_npi")
                            : null;

                    String discipline = rs.getString("provider_discipline");
                    String renderingNpi = rs.getString("rendering_provider_npi");
                    String cpt = rs.getString("cpt_hcpcs_code");
                    String icd10 = rs.getString("icd10_code");
                    BigDecimal deliveredMins = scale2(rs.getBigDecimal("delivered_minutes"));
                    int groupSize = rs.getInt("group_size");
                    boolean physicianReferralOnFile = rs.getDate("physician_referral_on") != null;

                    MedicaidClaimValidationResult validation = compliancePack.validateMedicaidClaim(
                            new MedicaidClaimValidationInput(
                                    discipline,
                                    requiresCosign,
                                    sessionCosigned,
                                    true,
                                    physicianReferralOnFile,
                                    cpt,
                                    icd10,
                                    deliveredMins,
                                    groupSize,
                                    renderingNpi,
                                    supNpi));

                    List<String> blockingErrors = new ArrayList<>(validation.blockingErrors());
                    String districtNpi = settings.districtMedicaidNpi() == null ? "" : settings.districtMedicaidNpi().trim();
                    if (!districtNpi.isEmpty()) {
                        if (renderingNpi != null && districtNpi.equals(renderingNpi.trim())) {
                            blockingErrors.add(
                                    "Rendering provider NPI must be an individual Type-1 clinician NPI, not the district Type-2 billing NPI.");
                        }
                        if ((requiresCosign || sessionCosigned)
                                && supNpi != null
                                && districtNpi.equals(supNpi.trim())) {
                            blockingErrors.add(
                                    "Supervising provider NPI must be an individual Type-1 clinician NPI, not the district Type-2 billing NPI.");
                        }
                    }
                    boolean billable = validation.billable() && blockingErrors.isEmpty();
                    BigDecimal computedUnits = billable
                            ? validation.computedUnits().setScale(2, RoundingMode.HALF_UP)
                            : ZERO;

                    return new MedicaidEligibleSession(
                            rs.getLong("session_id"),
                            rs.getLong("support_plan_id"),
                            rs.getLong("plan_service_minutes_id"),
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            rs.getString("medicaid_beneficiary_id"),
                            rs.getLong("school_id"),
                            localDate(rs.getDate("session_date")),
                            discipline,
                            rs.getLong("provider_user_id"),
                            rs.getString("rendering_provider_name"),
                            renderingNpi,
                            requiresCosign,
                            cosignStatus,
                            supUserId,
                            supName,
                            supNpi,
                            cpt == null ? null : cpt.trim().toUpperCase(Locale.ROOT),
                            icd10 == null ? null : icd10.trim().toUpperCase(Locale.ROOT),
                            deliveredMins,
                            groupSize,
                            true,
                            physicianReferralOnFile,
                            billable,
                            computedUnits,
                            List.copyOf(blockingErrors),
                            validation.warnings());
                })
                .list();

        if (billableOnly) {
            return evaluated.stream().filter(MedicaidEligibleSession::billable).toList();
        }
        return evaluated;
    }

    private String explainIneligibleSession(JdbcClient jdbc, long sessionId) {
        Integer claimed = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.sped_medicaid_claim_lines
                        WHERE service_delivery_session_id = ?
                        """)
                .param(sessionId)
                .query(Integer.class)
                .single();
        if (claimed != null && claimed > 0) {
            return "Service session " + sessionId + " has already been claimed in an existing Medicaid SBS batch";
        }
        record SessionDiag(
                String sessionStatus,
                String cosignStatus,
                boolean voided,
                LocalDate sessionDate,
                String consentStatus,
                String beneficiaryId,
                LocalDate lastAnnualNoticeOn,
                String planType,
                String planStatus,
                String planConsentStatus,
                boolean hasIepConsentSig) {}
        Optional<SessionDiag> diag = jdbc.sql("""
                        SELECT s.session_status,
                               s.cosign_status,
                               CAST(CASE WHEN s.voided_at IS NOT NULL THEN 1 ELSE 0 END AS BIT) AS is_voided,
                               s.session_date,
                               mc.consent_status,
                               mc.medicaid_beneficiary_id,
                               mc.last_annual_notice_on,
                               sp.plan_type,
                               sp.status AS plan_status,
                               sp.parent_consent_status,
                               CAST(CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.sped_consent_signatures cs
                                   WHERE cs.student_id = sp.student_id
                                     AND cs.consent_purpose = N'initial_iep_services'
                                     AND cs.decision = N'consented'
                                     AND (cs.support_plan_id = sp.id OR cs.support_plan_id IS NULL)
                               ) THEN 1 ELSE 0 END AS BIT) AS has_iep_consent_sig
                        FROM dbo.sped_service_delivery_sessions s
                        LEFT JOIN dbo.support_plans sp ON sp.id = s.support_plan_id
                        LEFT JOIN dbo.sped_medicaid_consents mc ON mc.student_id = s.student_id
                        WHERE s.id = ?
                        """)
                .param(sessionId)
                .query((rs, n) -> new SessionDiag(
                        rs.getString("session_status"),
                        rs.getString("cosign_status"),
                        rs.getBoolean("is_voided"),
                        localDate(rs.getDate("session_date")),
                        rs.getString("consent_status"),
                        rs.getString("medicaid_beneficiary_id"),
                        localDate(rs.getDate("last_annual_notice_on")),
                        rs.getString("plan_type"),
                        rs.getString("plan_status"),
                        rs.getString("parent_consent_status"),
                        rs.getBoolean("has_iep_consent_sig")))
                .optional();
        if (diag.isEmpty()) {
            return "Service session " + sessionId + " not found";
        }
        SessionDiag d = diag.get();
        if (d.voided()) {
            return "Service session " + sessionId + " has been voided";
        }
        if (!"delivered".equalsIgnoreCase(d.sessionStatus())) {
            return "Service session " + sessionId + " must have status 'delivered' (actual=" + d.sessionStatus() + ")";
        }
        if ("pending_cosign".equalsIgnoreCase(d.cosignStatus())
                || "returned_for_revision".equalsIgnoreCase(d.cosignStatus())) {
            return "Service session " + sessionId + " requires clinical supervisor co-sign before Medicaid claiming (cosign_status="
                    + d.cosignStatus() + ")";
        }
        if (!"iep".equalsIgnoreCase(d.planType()) || !"active".equalsIgnoreCase(d.planStatus())) {
            return "An active IEP is required before Medicaid SBS claiming for session " + sessionId;
        }
        if (!"consented".equalsIgnoreCase(d.planConsentStatus())
                && !"waived_annual".equalsIgnoreCase(d.planConsentStatus())
                && !d.hasIepConsentSig()) {
            return "Parent-consented IEP authorization is required before Medicaid SBS claiming for session " + sessionId;
        }
        if (!"consented".equalsIgnoreCase(d.consentStatus())) {
            return "Active parent Medicaid billing consent is required before claiming session " + sessionId;
        }
        if (d.beneficiaryId() == null || d.beneficiaryId().isBlank()) {
            return "A non-blank Medicaid beneficiary ID is required before claiming session " + sessionId;
        }
        if (d.lastAnnualNoticeOn() == null
                || (d.sessionDate() != null && d.lastAnnualNoticeOn().isBefore(d.sessionDate().minusYears(1)))) {
            return "Annual written Medicaid notification within 12 months of session date (34 CFR 300.154(d)(2)(v)) is required for session "
                    + sessionId;
        }
        return "Service session " + sessionId + " is outside the batch service date range or billing scope";
    }

    private static byte[] buildExportBytes(
            MedicaidClaimBatch batch,
            List<MedicaidClaimLine> lines,
            SpedDistrictSettings settings,
            String format,
            BigDecimal totalUnits) {
        String isdCode = safe(settings.districtIsdCode());
        String billingNpi = safe(settings.districtMedicaidNpi());
        if ("json_837p".equals(format)) {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("schemaVersion", "mi-sbs-837p-v1");
            root.put("placeOfService", PLACE_OF_SERVICE_SCHOOL);
            root.put("batchCode", batch.batchCode());
            root.put("districtIsdCode", isdCode);
            root.put("billingProviderNpi", billingNpi);
            root.put("serviceFromDate", batch.serviceFromDate().toString());
            root.put("serviceToDate", batch.serviceToDate().toString());
            root.put("lineCount", lines.size());
            root.put("totalUnits", totalUnits.setScale(2, RoundingMode.HALF_UP).toPlainString());
            List<Map<String, Object>> lineNodes = new ArrayList<>(lines.size());
            for (MedicaidClaimLine line : lines) {
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("claimLineId", line.id());
                node.put("sessionId", line.serviceDeliverySessionId());
                node.put("studentSisId", safe(line.studentSisId()));
                node.put("medicaidBeneficiaryId", safe(line.medicaidBeneficiaryId()));
                node.put("serviceDate", line.serviceDate().toString());
                node.put("cptHcpcsCode", line.cptHcpcsCode());
                node.put("icd10Code", line.icd10Code());
                node.put("serviceUnits", line.serviceUnits().setScale(2, RoundingMode.HALF_UP).toPlainString());
                node.put("renderingProviderNpi", line.renderingProviderNpi());
                node.put("supervisingProviderNpi", safe(line.supervisingProviderNpi()));
                node.put("placeOfService", PLACE_OF_SERVICE_SCHOOL);
                lineNodes.add(node);
            }
            root.put("lines", lineNodes);
            return JSON.writeValueAsString(root).getBytes(StandardCharsets.UTF_8);
        }

        StringBuilder csv = new StringBuilder();
        csv.append("batch_code,district_isd_code,billing_provider_npi,claim_line_id,session_id,")
                .append("student_sis_id,medicaid_beneficiary_id,service_date,cpt_hcpcs_code,icd10_code,")
                .append("service_units,rendering_provider_npi,supervising_provider_npi,place_of_service\n");
        for (MedicaidClaimLine line : lines) {
            csv.append(csvCell(batch.batchCode())).append(',')
                    .append(csvCell(isdCode)).append(',')
                    .append(csvCell(billingNpi)).append(',')
                    .append(line.id()).append(',')
                    .append(line.serviceDeliverySessionId()).append(',')
                    .append(csvCell(safe(line.studentSisId()))).append(',')
                    .append(csvCell(safe(line.medicaidBeneficiaryId()))).append(',')
                    .append(line.serviceDate()).append(',')
                    .append(csvCell(line.cptHcpcsCode())).append(',')
                    .append(csvCell(line.icd10Code())).append(',')
                    .append(line.serviceUnits().setScale(2, RoundingMode.HALF_UP).toPlainString()).append(',')
                    .append(csvCell(line.renderingProviderNpi())).append(',')
                    .append(csvCell(safe(line.supervisingProviderNpi()))).append(',')
                    .append(PLACE_OF_SERVICE_SCHOOL)
                    .append('\n');
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String csvCell(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        boolean needsQuotes = value.indexOf(',') >= 0
                || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0;
        if (!needsQuotes) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    // ---- Gate & Query Helpers --------------------------------------------------------------------------

    private SpedDistrictSettings requireMedicaidEnabled(DataSource ds) {
        SpedDistrictSettings settings = settingsService.getSettings(ds);
        if (!settings.medicaidSbsEnabled()) {
            throw new SpedValidationException(
                    "Michigan SBS / Medicaid claiming is disabled in Special Programs district settings");
        }
        return settings;
    }

    private ComplianceScope requireBillingScope(DataSource ds, long actorUserId) {
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_MEDICAID_BILLING);
        ComplianceScope scope = accessService.resolveComplianceScope(
                ds, actorUserId, SpedAccessService.PERM_MEDICAID_BILLING);
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException("User " + actorUserId + " lacks Medicaid SBS billing scope");
        }
        return scope;
    }

    private void requireConsentManageAccess(DataSource ds, long actorUserId, long studentId, long schoolId) {
        boolean allowed = accessService.hasStudentComplianceAccess(
                        ds, actorUserId, studentId, schoolId, SpedAccessService.PERM_MEDICAID_BILLING)
                || accessService.hasStudentComplianceAccess(
                        ds, actorUserId, studentId, schoolId, SpedAccessService.PERM_COMPLIANCE_NOTICES);
        if (!allowed) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks Medicaid consent access for student " + studentId);
        }
    }

    private Optional<MedicaidConsentRecord> loadConsentByStudent(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT mc.id,
                               mc.student_id,
                               st.sis_id,
                               st.first_name,
                               st.last_name,
                               mc.medicaid_beneficiary_id,
                               mc.consent_status,
                               mc.consent_signature_id,
                               mc.consented_on,
                               mc.revoked_on,
                               mc.last_annual_notice_on,
                               mc.physician_referral_on,
                               mc.physician_npi,
                               mc.created_at,
                               mc.updated_at
                        FROM dbo.sped_medicaid_consents mc
                        JOIN dbo.students st ON st.id = mc.student_id
                        WHERE mc.student_id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new MedicaidConsentRecord(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("medicaid_beneficiary_id"),
                        rs.getString("consent_status"),
                        nullableLong(rs, "consent_signature_id"),
                        localDate(rs.getDate("consented_on")),
                        localDate(rs.getDate("revoked_on")),
                        localDate(rs.getDate("last_annual_notice_on")),
                        localDate(rs.getDate("physician_referral_on")),
                        rs.getString("physician_npi"),
                        utcInstant(rs, "created_at"),
                        utcInstant(rs, "updated_at")))
                .optional();
    }

    private record BatchHeaderRow(
            long id,
            long schoolYearId,
            String batchCode,
            String exportFormat,
            LocalDate serviceFromDate,
            LocalDate serviceToDate,
            String status,
            int lineCount,
            BigDecimal totalUnits,
            String payloadSha256Hex,
            long createdByUserId,
            Long finalizedByUserId,
            Instant finalizedAt,
            Instant createdAt) {

        MedicaidClaimBatch withLines(List<MedicaidClaimLine> lines) {
            return new MedicaidClaimBatch(
                    id, schoolYearId, batchCode, exportFormat, serviceFromDate, serviceToDate,
                    status, lineCount, totalUnits, payloadSha256Hex, createdByUserId,
                    finalizedByUserId, finalizedAt, createdAt, lines);
        }
    }

    private Optional<MedicaidClaimBatch> loadBatchWithLines(JdbcClient jdbc, long batchId) {
        Optional<BatchHeaderRow> header = jdbc.sql(BATCH_SELECT_SQL + " WHERE b.id = ?")
                .param(batchId)
                .query((rs, n) -> mapBatchHeader(rs))
                .optional();
        if (header.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(header.get().withLines(loadLinesForBatch(jdbc, batchId)));
    }

    private List<MedicaidClaimLine> loadLinesForBatch(JdbcClient jdbc, long batchId) {
        return jdbc.sql("""
                        SELECT l.id,
                               l.batch_id,
                               l.service_delivery_session_id,
                               l.student_id,
                               st.sis_id,
                               st.first_name,
                               st.last_name,
                               mc.medicaid_beneficiary_id,
                               l.service_date,
                               l.cpt_hcpcs_code,
                               l.icd10_code,
                               l.service_units,
                               l.rendering_provider_user_id,
                               l.rendering_provider_npi,
                               l.supervising_provider_user_id,
                               l.supervising_provider_npi,
                               l.finalized,
                               l.created_at
                        FROM dbo.sped_medicaid_claim_lines l
                        JOIN dbo.students st ON st.id = l.student_id
                        LEFT JOIN dbo.sped_medicaid_consents mc ON mc.student_id = l.student_id
                        WHERE l.batch_id = ?
                        ORDER BY l.service_date ASC, l.id ASC
                        """)
                .param(batchId)
                .query((rs, n) -> new MedicaidClaimLine(
                        rs.getLong("id"),
                        rs.getLong("batch_id"),
                        rs.getLong("service_delivery_session_id"),
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("medicaid_beneficiary_id"),
                        localDate(rs.getDate("service_date")),
                        rs.getString("cpt_hcpcs_code"),
                        rs.getString("icd10_code"),
                        scale2(rs.getBigDecimal("service_units")),
                        rs.getLong("rendering_provider_user_id"),
                        rs.getString("rendering_provider_npi"),
                        nullableLong(rs, "supervising_provider_user_id"),
                        rs.getString("supervising_provider_npi"),
                        rs.getBoolean("finalized"),
                        utcInstant(rs, "created_at")))
                .list();
    }

    private static final String BATCH_SELECT_SQL = """
            SELECT b.id,
                   b.school_year_id,
                   b.batch_code,
                   b.export_format,
                   b.service_from_date,
                   b.service_to_date,
                   b.status,
                   b.line_count,
                   b.total_units,
                   b.payload_sha256_hex,
                   b.created_by_user_id,
                   b.finalized_by_user_id,
                   b.finalized_at,
                   b.created_at
            FROM dbo.sped_medicaid_claim_batches b
            """;

    private static BatchHeaderRow mapBatchHeader(ResultSet rs) throws SQLException {
        return new BatchHeaderRow(
                rs.getLong("id"),
                rs.getLong("school_year_id"),
                rs.getString("batch_code"),
                rs.getString("export_format"),
                localDate(rs.getDate("service_from_date")),
                localDate(rs.getDate("service_to_date")),
                rs.getString("status"),
                rs.getInt("line_count"),
                scale2(rs.getBigDecimal("total_units")),
                rs.getString("payload_sha256_hex"),
                rs.getLong("created_by_user_id"),
                nullableLong(rs, "finalized_by_user_id"),
                utcInstant(rs, "finalized_at"),
                utcInstant(rs, "created_at"));
    }

    private static long resolveStudentSchoolId(JdbcClient jdbc, long studentId) {
        Optional<Long> openPrimary = jdbc.sql("""
                        SELECT TOP (1) e.school_id
                        FROM dbo.enrollments e
                        WHERE e.student_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        ORDER BY e.start_date DESC, e.id DESC
                        """)
                .param(studentId)
                .query(Long.class)
                .optional();
        if (openPrimary.isPresent()) {
            return openPrimary.get();
        }
        return jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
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
                    throw new IllegalStateException("Medicaid SBS database write failed", e);
                }
            });
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Medicaid SBS database write failed", e);
            }
        });
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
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

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v == null ? ZERO : v.setScale(2, RoundingMode.HALF_UP);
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
}
