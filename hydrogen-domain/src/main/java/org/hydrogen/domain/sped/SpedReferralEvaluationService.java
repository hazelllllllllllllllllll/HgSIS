package org.hydrogen.domain.sped;

import java.nio.charset.StandardCharsets;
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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.sped.SpedAccessService.ComplianceScope;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddEvaluationAssessmentCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDashboardSummary;
import org.hydrogen.domain.sped.SpecialProgramsModels.ComplianceDeadlineItem;
import org.hydrogen.domain.sped.SpecialProgramsModels.CreateEvaluationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.CreateSpedReferralCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.DecryptedEvaluationAssessment;
import org.hydrogen.domain.sped.SpecialProgramsModels.EvaluationAssessment;
import org.hydrogen.domain.sped.SpecialProgramsModels.FinalizeEligibilityCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.RecordEvaluationConsentCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedEvaluation;
import org.hydrogen.domain.sped.SpecialProgramsModels.SpedReferral;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.WrappedDek;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Domain service for Phase 1 Child Find referral intake, 1-click Counseling MTSS referral ingest
 * ({@code V030} {@code dbo.counseling_support_referrals}), REED creation, parent evaluation consent
 * (starting the Michigan MARSE 30-school-day or federal 60-calendar-day clock via
 * {@link SpecialProgramsCompliancePack}), Multidisciplinary Evaluation Team (MET) assessments with
 * Tier-3A AES-256-GCM sealed report encryption, eligibility determination, and unified compliance
 * deadline dashboard queries.
 */
public class SpedReferralEvaluationService {

    public static final String CRYPTO_PURPOSE = "sped-eval-assessments";
    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final int LOCK_TIMEOUT_SECONDS = 10;

    public static final Set<String> VALID_REFERRAL_TRACKS =
            Set.of("idea_initial", "idea_reeval", "section_504", "early_on_part_c");
    public static final Set<String> VALID_REFERRAL_SOURCES =
            Set.of("counseling_mtss", "parent_request", "teacher_staff", "transfer_in", "outside_agency", "early_on");
    public static final Set<String> VALID_REFERRAL_STATUSES = Set.of(
            "received", "reed_in_progress", "consent_requested", "evaluating",
            "declined_pwn_issued", "completed", "withdrawn");
    public static final Set<String> VALID_EVALUATION_TYPES = Set.of(
            "initial_iep", "triennial_reeval", "early_reeval", "initial_504", "reeval_504", "dismissal_eval");
    public static final Set<String> VALID_CLOCK_BASES = Set.of(
            "mi_30_school_days", "federal_60_calendar_days", "section_504_reasonable");
    public static final Set<String> VALID_ELIGIBILITY_OUTCOMES = Set.of(
            "eligible_iep", "eligible_504", "not_eligible", "continued_eligible", "exited_no_longer_eligible");
    public static final Set<String> VALID_ASSESSMENT_DOMAINS = Set.of(
            "academic", "cognitive_psych", "speech_language", "occupational_therapy",
            "physical_therapy", "social_emotional_behavior", "adaptive", "vision_hearing",
            "medical_health", "transition_vocational", "observation");
    public static final Set<String> VALID_ASSESSMENT_STATUSES =
            Set.of("assigned", "in_progress", "completed", "waived");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final SpedAccessService accessService;
    private final SpedDistrictSettingsService settingsService;
    private final DistrictEnvelopeCipher cipher;
    private final AppLockService appLockService;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    public SpedReferralEvaluationService(
            SpedAccessService accessService,
            SpedDistrictSettingsService settingsService,
            DistrictEnvelopeCipher cipher,
            AppLockService appLockService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.settingsService = Objects.requireNonNull(settingsService, "settingsService");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
        this.appLockService = appLockService;
    }

    /** Exact AAD binding a sealed MET evaluation assessment ciphertext to its district, assessment, and student. */
    public static String assessmentAadContext(String districtSlug, long assessmentId, long studentId) {
        return normalizeSlug(districtSlug) + "|eval_assessment:" + assessmentId + "|student:" + studentId;
    }

    // ---- Child Find Referrals --------------------------------------------------------------------------

    /** Creates a direct Child Find referral and computes its statutory school-day response deadline. */
    public SpedReferral createReferral(DataSource ds, long actorUserId, CreateSpedReferralCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String track = normalizeEnum(cmd.referralTrack(), VALID_REFERRAL_TRACKS, "referral_track");
        String source = normalizeEnum(cmd.referralSource(), VALID_REFERRAL_SOURCES, "referral_source");
        String reason = requireTrimmed(cmd.reasonSummary(), "reason_summary", 2000);
        String mtssJson = validateJsonOrDefault(cmd.mtssEvidenceJson(), "{}", "mtss_evidence_json");
        LocalDate receivedOn = cmd.receivedOn() != null ? cmd.receivedOn() : LocalDate.now();

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0
                ? cmd.schoolId()
                : resolveStudentSchoolId(jdbc, cmd.studentId());
        long schoolYearId = cmd.schoolYearId() != null && cmd.schoolYearId() > 0
                ? cmd.schoolYearId()
                : settingsService.resolveCurrentSchoolYearId(ds);

        accessService.requireStudentComplianceAccess(
                ds, actorUserId, cmd.studentId(), schoolId, SpedAccessService.PERM_REFERRALS_MANAGE);

        SpedDistrictSettings settings = settingsService.getSettings(ds);
        LocalDate responseDueOn = settingsService.addSchoolDays(
                ds, schoolYearId, schoolId, receivedOn, settings.referralResponseSchoolDays());

        long referralId = inAuditedTx(ds, actorUserId, null, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.sped_referrals (
                        student_id, school_id, school_year_id, counseling_referral_id,
                        referral_track, referral_source, received_on, response_due_on,
                        status, reason_summary, mtss_evidence_json, assigned_user_id, created_by_user_id
                    )
                    VALUES (?, ?, ?, NULL, ?, ?, ?, ?, N'received', ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, schoolId);
                ps.setLong(3, schoolYearId);
                ps.setString(4, track);
                ps.setString(5, source);
                ps.setDate(6, Date.valueOf(receivedOn));
                ps.setDate(7, Date.valueOf(responseDueOn));
                ps.setString(8, reason);
                ps.setString(9, mtssJson);
                setNullableLong(ps, 10, cmd.assignedUserId() != null ? cmd.assignedUserId() : actorUserId);
                ps.setLong(11, actorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_referrals returned no key");
                    }
                    return keys.getLong(1);
                }
            }
        });

        return loadReferralById(JdbcClient.create(ds), referralId)
                .orElseThrow(() -> new SpedNotFoundException("Referral " + referralId + " not found"));
    }

    /**
     * One-click ingest of a {@code V030} {@code dbo.counseling_support_referrals} record into
     * {@code dbo.sped_referrals}, serialized via {@link AppLockService} ({@code sped:referral:counseling:{id}})
     * to prevent duplicate intake, computing the school-day response deadline while skipping configured
     * {@code no_school} calendar days, and transitioning the counseling referral to
     * {@code accepted_plan_started} atomically.
     */
    public SpedReferral ingestCounselingReferral(
            DataSource ds,
            long actorUserId,
            long counselingReferralId,
            Long assignedUserId,
            LocalDate receivedOn) {
        Objects.requireNonNull(ds, "ds");
        if (counselingReferralId <= 0) {
            throw new SpedValidationException("counselingReferralId must be positive");
        }
        String lockKey = "sped:referral:counseling:" + counselingReferralId;
        long referralId = inAuditedTx(ds, actorUserId, lockKey, conn -> {
            long studentId;
            long schoolId;
            long schoolYearId;
            String counselingType;
            String counselingStatus;
            String concernSummary;
            String mtssEvidenceJson;

            try (PreparedStatement read = conn.prepareStatement("""
                    SELECT student_id, school_id, school_year_id, referral_type, status,
                           concern_summary, mtss_evidence_json
                    FROM dbo.counseling_support_referrals WITH (UPDLOCK, HOLDLOCK)
                    WHERE id = ?
                    """)) {
                read.setLong(1, counselingReferralId);
                try (ResultSet rs = read.executeQuery()) {
                    if (!rs.next()) {
                        throw new SpedNotFoundException(
                                "Counseling support referral " + counselingReferralId + " not found");
                    }
                    studentId = rs.getLong("student_id");
                    schoolId = rs.getLong("school_id");
                    schoolYearId = rs.getLong("school_year_id");
                    counselingType = rs.getString("referral_type");
                    counselingStatus = rs.getString("status");
                    concernSummary = rs.getString("concern_summary");
                    mtssEvidenceJson = rs.getString("mtss_evidence_json");
                }
            }

            accessService.requireStudentComplianceAccess(
                    ds, actorUserId, studentId, schoolId, SpedAccessService.PERM_REFERRALS_MANAGE);

            try (PreparedStatement dup = conn.prepareStatement(
                    "SELECT COUNT(*) FROM dbo.sped_referrals WHERE counseling_referral_id = ?")) {
                dup.setLong(1, counselingReferralId);
                try (ResultSet rs = dup.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        throw new SpedValidationException(
                                "Counseling referral " + counselingReferralId + " has already been ingested");
                    }
                }
            }

            if (!"submitted".equalsIgnoreCase(counselingStatus)
                    && !"under_review".equalsIgnoreCase(counselingStatus)) {
                throw new SpedValidationException(
                        "Counseling referral " + counselingReferralId + " cannot be ingested from status '"
                                + counselingStatus + "'");
            }

            String track = "plan_504".equalsIgnoreCase(counselingType) ? "section_504" : "idea_initial";
            LocalDate effectiveReceived = receivedOn != null ? receivedOn : LocalDate.now();
            SpedDistrictSettings settings = settingsService.getSettings(ds);
            LocalDate responseDueOn = settingsService.addSchoolDays(
                    ds, schoolYearId, schoolId, effectiveReceived, settings.referralResponseSchoolDays());

            String safeEvidence = (mtssEvidenceJson == null || mtssEvidenceJson.isBlank())
                    ? "{}"
                    : mtssEvidenceJson;
            String safeReason = (concernSummary == null || concernSummary.isBlank())
                    ? "Ingested from Counseling MTSS referral #" + counselingReferralId
                    : concernSummary.trim();

            long createdId;
            try (PreparedStatement ins = conn.prepareStatement("""
                    INSERT INTO dbo.sped_referrals (
                        student_id, school_id, school_year_id, counseling_referral_id,
                        referral_track, referral_source, received_on, response_due_on,
                        status, reason_summary, mtss_evidence_json, assigned_user_id, created_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, N'counseling_mtss', ?, ?, N'received', ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ins.setLong(1, studentId);
                ins.setLong(2, schoolId);
                ins.setLong(3, schoolYearId);
                ins.setLong(4, counselingReferralId);
                ins.setString(5, track);
                ins.setDate(6, Date.valueOf(effectiveReceived));
                ins.setDate(7, Date.valueOf(responseDueOn));
                ins.setString(8, safeReason);
                ins.setString(9, safeEvidence);
                setNullableLong(ins, 10, assignedUserId != null ? assignedUserId : actorUserId);
                ins.setLong(11, actorUserId);
                ins.executeUpdate();
                try (ResultSet keys = ins.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_referrals returned no key");
                    }
                    createdId = keys.getLong(1);
                }
            }

            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.counseling_support_referrals
                    SET status = N'accepted_plan_started',
                        reviewed_by_user_id = ?,
                        reviewed_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, actorUserId);
                upd.setLong(2, counselingReferralId);
                upd.executeUpdate();
            }

            return createdId;
        });

        return loadReferralById(JdbcClient.create(ds), referralId)
                .orElseThrow(() -> new SpedNotFoundException("Referral " + referralId + " not found"));
    }

    /** Lists Child Find referrals visible within {@code actorUserId}'s compliance scope. */
    public List<SpedReferral> listReferrals(
            DataSource ds, long actorUserId, String statusFilter, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        ComplianceScope scope = accessService.resolveComplianceScope(
                ds, actorUserId, SpedAccessService.PERM_REFERRALS_MANAGE);
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException("User " + actorUserId + " lacks sped.referrals_manage access");
        }

        StringBuilder sql = new StringBuilder(REFERRAL_SELECT_SQL + " WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        appendScopeFilter(sql, params, scope, actorUserId, "r.school_id", "r.student_id", "r.assigned_user_id");

        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND r.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (statusFilter != null && !statusFilter.isBlank() && !"all".equalsIgnoreCase(statusFilter.trim())) {
            String cleanStatus = normalizeEnum(statusFilter, VALID_REFERRAL_STATUSES, "status");
            sql.append(" AND r.status = ?");
            params.add(cleanStatus);
        }
        sql.append(" ORDER BY r.response_due_on ASC, r.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> mapReferral(rs)).list();
    }

    public SpedReferral getReferral(DataSource ds, long actorUserId, long referralId) {
        Objects.requireNonNull(ds, "ds");
        SpedReferral ref = loadReferralById(JdbcClient.create(ds), referralId)
                .orElseThrow(() -> new SpedNotFoundException("Referral " + referralId + " not found"));
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, ref.studentId(), ref.schoolId(), SpedAccessService.PERM_REFERRALS_MANAGE);
        return ref;
    }

    public SpedReferral updateReferralStatus(
            DataSource ds, long actorUserId, long referralId, String newStatus, LocalDate respondedOn) {
        Objects.requireNonNull(ds, "ds");
        String cleanStatus = normalizeEnum(newStatus, VALID_REFERRAL_STATUSES, "status");
        SpedReferral existing = getReferral(ds, actorUserId, referralId);
        inAuditedTx(ds, actorUserId, null, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.sped_referrals
                    SET status = ?,
                        responded_on = COALESCE(?, responded_on),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, cleanStatus);
                setNullableDate(ps, 2, respondedOn);
                ps.setLong(3, existing.id());
                ps.executeUpdate();
            }
            return null;
        });
        return loadReferralById(JdbcClient.create(ds), referralId)
                .orElseThrow(() -> new SpedNotFoundException("Referral " + referralId + " not found"));
    }

    // ---- REED, Evaluation Consent Clock & Eligibility Determination ------------------------------------

    /** Creates a REED / Evaluation record and transitions any linked referral to {@code reed_in_progress}. */
    public SpedEvaluation createEvaluation(DataSource ds, long actorUserId, CreateEvaluationCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String evalType = normalizeEnum(cmd.evaluationType(), VALID_EVALUATION_TYPES, "evaluation_type");
        String defaultClock = evalType.contains("504") ? "section_504_reasonable" : "mi_30_school_days";
        String clockBasis = cmd.clockBasis() == null || cmd.clockBasis().isBlank()
                ? defaultClock
                : normalizeEnum(cmd.clockBasis(), VALID_CLOCK_BASES, "clock_basis");
        String reedJson = validateJsonOrDefault(cmd.reedSummaryJson(), "{}", "reed_summary_json");
        String initialStatus = cmd.reedCompletedOn() != null ? "awaiting_consent" : "reed_open";

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = cmd.schoolId() != null && cmd.schoolId() > 0
                ? cmd.schoolId()
                : resolveStudentSchoolId(jdbc, cmd.studentId());
        long schoolYearId = cmd.schoolYearId() != null && cmd.schoolYearId() > 0
                ? cmd.schoolYearId()
                : settingsService.resolveCurrentSchoolYearId(ds);

        accessService.requireStudentComplianceAccess(
                ds, actorUserId, cmd.studentId(), schoolId, SpedAccessService.PERM_EVALUATIONS_MANAGE);

        long evalId = inAuditedTx(ds, actorUserId, null, conn -> {
            long id;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.sped_evaluations (
                        student_id, school_id, school_year_id, referral_id, prior_support_plan_id,
                        evaluation_type, status, reed_completed_on, additional_data_needed,
                        reed_summary_json, clock_basis, lead_evaluator_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, cmd.studentId());
                ps.setLong(2, schoolId);
                ps.setLong(3, schoolYearId);
                setNullableLong(ps, 4, cmd.referralId());
                setNullableLong(ps, 5, cmd.priorSupportPlanId());
                ps.setString(6, evalType);
                ps.setString(7, initialStatus);
                setNullableDate(ps, 8, cmd.reedCompletedOn());
                ps.setBoolean(9, cmd.additionalDataNeeded());
                ps.setString(10, reedJson);
                ps.setString(11, clockBasis);
                setNullableLong(ps, 12, cmd.leadEvaluatorUserId() != null ? cmd.leadEvaluatorUserId() : actorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_evaluations returned no key");
                    }
                    id = keys.getLong(1);
                }
            }

            if (cmd.referralId() != null) {
                try (PreparedStatement refUpd = conn.prepareStatement("""
                        UPDATE dbo.sped_referrals
                        SET status = CASE WHEN status = N'received' THEN N'reed_in_progress' ELSE status END,
                            responded_on = COALESCE(responded_on, CAST(SYSUTCDATETIME() AS DATE)),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND student_id = ?
                        """)) {
                    refUpd.setLong(1, cmd.referralId());
                    refUpd.setLong(2, cmd.studentId());
                    refUpd.executeUpdate();
                }
            }
            return id;
        });

        return loadEvaluationById(JdbcClient.create(ds), evalId)
                .orElseThrow(() -> new SpedNotFoundException("Evaluation " + evalId + " not found"));
    }

    /**
     * Records parent evaluation consent and starts the Michigan MARSE 30-school-day (or federal
     * 60-calendar-day) evaluation clock via {@link SpecialProgramsCompliancePack} under
     * {@code sped:eval:{evaluationId}}.
     */
    public SpedEvaluation recordEvaluationConsent(
            DataSource ds, long actorUserId, long evaluationId, RecordEvaluationConsentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        if (cmd.parentConsentReceivedOn() == null) {
            throw new SpedValidationException("parent_consent_received_on is required");
        }
        String extensionReason = cleanMax(cmd.extensionReason(), 500);
        if (cmd.mutuallyExtendedDueOn() != null && extensionReason == null) {
            throw new SpedValidationException("extension_reason is required when setting mutually_extended_due_on");
        }

        String lockKey = "sped:eval:" + evaluationId;
        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            SpedEvaluation existing = loadEvaluationByIdOnConn(conn, evaluationId)
                    .orElseThrow(() -> new SpedNotFoundException("Evaluation " + evaluationId + " not found"));
            accessService.requireStudentComplianceAccess(
                    ds, actorUserId, existing.studentId(), existing.schoolId(), SpedAccessService.PERM_EVALUATIONS_MANAGE);

            String effectiveClock = (cmd.clockBasis() == null || cmd.clockBasis().isBlank())
                    ? existing.clockBasis()
                    : normalizeEnum(cmd.clockBasis(), VALID_CLOCK_BASES, "clock_basis");

            SpedDistrictSettings settings = settingsService.getSettings(ds);
            LocalDate consentOn = cmd.parentConsentReceivedOn();
            LocalDate statutoryDue;
            if ("federal_60_calendar_days".equals(effectiveClock)) {
                statutoryDue = consentOn.plusDays(settings.evalFederalCalendarDays());
            } else {
                statutoryDue = settingsService.addSchoolDays(
                        ds, existing.schoolYearId(), existing.schoolId(), consentOn, settings.evalConsentSchoolDays());
            }

            if (cmd.mutuallyExtendedDueOn() != null && cmd.mutuallyExtendedDueOn().isBefore(statutoryDue)) {
                throw new SpedValidationException("mutually_extended_due_on cannot precede statutory_due_on");
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.sped_evaluations
                    SET consent_requested_on = COALESCE(?, consent_requested_on),
                        parent_consent_received_on = ?,
                        clock_basis = ?,
                        statutory_due_on = ?,
                        mutually_extended_due_on = ?,
                        extension_reason = ?,
                        status = N'assessing',
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                setNullableDate(ps, 1, cmd.consentRequestedOn());
                ps.setDate(2, Date.valueOf(consentOn));
                ps.setString(3, effectiveClock);
                ps.setDate(4, Date.valueOf(statutoryDue));
                setNullableDate(ps, 5, cmd.mutuallyExtendedDueOn());
                setNullableString(ps, 6, extensionReason);
                ps.setLong(7, evaluationId);
                ps.executeUpdate();
            }

            if (existing.referralId() != null) {
                try (PreparedStatement refUpd = conn.prepareStatement("""
                        UPDATE dbo.sped_referrals
                        SET status = N'evaluating',
                            responded_on = COALESCE(responded_on, ?),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    refUpd.setDate(1, Date.valueOf(consentOn));
                    refUpd.setLong(2, existing.referralId());
                    refUpd.executeUpdate();
                }
            }
            return null;
        });

        return loadEvaluationById(JdbcClient.create(ds), evaluationId)
                .orElseThrow(() -> new SpedNotFoundException("Evaluation " + evaluationId + " not found"));
    }

    /**
     * Adds an individual Multidisciplinary Evaluation Team (MET) assessment. When {@code isTier3Sealed} is
     * {@code true}, requires Tier-3A clinical authorization and encrypts {@code sealedReportPlaintext} in JVM
     * memory via {@link DistrictEnvelopeCipher} with AAD
     * {@code district_slug|eval_assessment:{id}|student:{studentId}} so plaintext never reaches SQL Server.
     */
    public EvaluationAssessment addEvaluationAssessment(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long evaluationId,
            AddEvaluationAssessmentCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        SpedEvaluation eval = loadEvaluationById(JdbcClient.create(ds), evaluationId)
                .orElseThrow(() -> new SpedNotFoundException("Evaluation " + evaluationId + " not found"));
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, eval.studentId(), eval.schoolId(), SpedAccessService.PERM_EVALUATIONS_MANAGE);

        String domain = normalizeEnum(cmd.domain(), VALID_ASSESSMENT_DOMAINS, "domain");
        String instrument = requireTrimmed(cmd.instrumentName(), "instrument_name", 200);
        String evaluatorName = cleanMax(cmd.evaluatorName(), 160);
        String status = cmd.status() == null || cmd.status().isBlank()
                ? (cmd.administeredOn() != null ? "completed" : "assigned")
                : normalizeEnum(cmd.status(), VALID_ASSESSMENT_STATUSES, "status");
        String educationalSummary = cleanMax(cmd.educationalSummary(), 2000);

        String slug = null;
        String sealedPlaintext = null;
        if (cmd.tier3Sealed()) {
            accessService.requireTier3ClinicalAccessForStudent(ds, actorUserId, eval.studentId(), eval.schoolId());
            slug = normalizeSlug(districtSlug);
            if (cmd.sealedReportPlaintext() == null || cmd.sealedReportPlaintext().isBlank()) {
                throw new SpedValidationException("sealedReportPlaintext is required when tier3Sealed is true");
            }
            sealedPlaintext = cmd.sealedReportPlaintext().trim();
        }

        final String finalSlug = slug;
        final String finalSealedPlaintext = sealedPlaintext;

        long assessmentId = inAuditedTx(ds, actorUserId, null, conn -> {
            long id;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.sped_evaluation_assessments (
                        evaluation_id, student_id, domain, instrument_name, evaluator_user_id,
                        evaluator_name, administered_on, status, is_tier3_sealed,
                        educational_summary, report_ciphertext, kek_version
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, NULL, NULL)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, evaluationId);
                ps.setLong(2, eval.studentId());
                ps.setString(3, domain);
                ps.setString(4, instrument);
                setNullableLong(ps, 5, cmd.evaluatorUserId() != null ? cmd.evaluatorUserId() : actorUserId);
                setNullableString(ps, 6, evaluatorName);
                setNullableDate(ps, 7, cmd.administeredOn());
                ps.setString(8, status);
                setNullableString(ps, 9, educationalSummary);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into sped_evaluation_assessments returned no key");
                    }
                    id = keys.getLong(1);
                }
            }

            if (cmd.tier3Sealed()) {
                WrappedDek dek = currentDekForDistrict(finalSlug);
                String aad = assessmentAadContext(finalSlug, id, eval.studentId());
                byte[] ctBytes = cipher.encrypt(dek, finalSealedPlaintext.getBytes(StandardCharsets.UTF_8), aad);
                String envelope = encodeEnvelope(dek, ctBytes);
                try (PreparedStatement seal = conn.prepareStatement("""
                        UPDATE dbo.sped_evaluation_assessments
                        SET is_tier3_sealed = 1,
                            report_ciphertext = ?,
                            kek_version = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    seal.setString(1, envelope);
                    seal.setString(2, dek.kekVersion());
                    seal.setLong(3, id);
                    seal.executeUpdate();
                }
            }
            return id;
        });

        return loadAssessmentMetadataById(JdbcClient.create(ds), assessmentId)
                .orElseThrow(() -> new SpedNotFoundException("Evaluation assessment " + assessmentId + " not found"));
    }

    /** Lists MET assessments metadata for an evaluation (NEVER returns ciphertext or decrypted sealed reports). */
    public List<EvaluationAssessment> listEvaluationAssessments(
            DataSource ds, long actorUserId, long evaluationId) {
        Objects.requireNonNull(ds, "ds");
        SpedEvaluation eval = loadEvaluationById(JdbcClient.create(ds), evaluationId)
                .orElseThrow(() -> new SpedNotFoundException("Evaluation " + evaluationId + " not found"));
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, eval.studentId(), eval.schoolId(), SpedAccessService.PERM_EVALUATIONS_MANAGE);

        return JdbcClient.create(ds)
                .sql("""
                        SELECT a.id, a.evaluation_id, a.student_id, a.domain, a.instrument_name,
                               a.evaluator_user_id, COALESCE(a.evaluator_name, u.display_name) AS evaluator_name,
                               a.administered_on, a.status, a.is_tier3_sealed, a.educational_summary,
                               CAST(CASE WHEN a.report_ciphertext IS NOT NULL AND LEN(a.report_ciphertext) > 0 THEN 1 ELSE 0 END AS BIT) AS has_sealed_report,
                               a.kek_version, a.created_at, a.updated_at
                        FROM dbo.sped_evaluation_assessments a
                        LEFT JOIN dbo.users u ON u.id = a.evaluator_user_id
                        WHERE a.evaluation_id = ?
                        ORDER BY a.id ASC
                        """)
                .param(evaluationId)
                .query((rs, n) -> mapAssessmentMetadata(rs))
                .list();
    }

    /**
     * Strictly Tier-3A-only decryption of a sealed MET evaluation assessment report.
     *
     * @throws SpedAccessDeniedException if {@code actorUserId} lacks Tier-3A clinical access for this student
     * @throws EnvelopeCryptoException if ciphertext, KEK version, district slug, assessment ID, or student ID AAD was tampered with
     */
    public DecryptedEvaluationAssessment decryptEvaluationAssessment(
            DataSource ds, String districtSlug, long actorUserId, long evaluationId, long assessmentId) {
        Objects.requireNonNull(ds, "ds");
        String slug = normalizeSlug(districtSlug);
        SpedEvaluation eval = loadEvaluationById(JdbcClient.create(ds), evaluationId)
                .orElseThrow(() -> new SpedNotFoundException("Evaluation " + evaluationId + " not found"));
        accessService.requireTier3ClinicalAccessForStudent(ds, actorUserId, eval.studentId(), eval.schoolId());

        record SealedRow(EvaluationAssessment meta, String ciphertext) {}
        SealedRow row = JdbcClient.create(ds)
                .sql("""
                        SELECT a.id, a.evaluation_id, a.student_id, a.domain, a.instrument_name,
                               a.evaluator_user_id, COALESCE(a.evaluator_name, u.display_name) AS evaluator_name,
                               a.administered_on, a.status, a.is_tier3_sealed, a.educational_summary,
                               CAST(CASE WHEN a.report_ciphertext IS NOT NULL AND LEN(a.report_ciphertext) > 0 THEN 1 ELSE 0 END AS BIT) AS has_sealed_report,
                               a.kek_version, a.report_ciphertext, a.created_at, a.updated_at
                        FROM dbo.sped_evaluation_assessments a
                        LEFT JOIN dbo.users u ON u.id = a.evaluator_user_id
                        WHERE a.id = ? AND a.evaluation_id = ?
                        """)
                .params(assessmentId, evaluationId)
                .query((rs, n) -> new SealedRow(mapAssessmentMetadata(rs), rs.getString("report_ciphertext")))
                .optional()
                .orElseThrow(() -> new SpedNotFoundException(
                        "Evaluation assessment " + assessmentId + " not found on evaluation " + evaluationId));

        if (!row.meta().tier3Sealed() || row.ciphertext() == null || row.ciphertext().isBlank()) {
            return new DecryptedEvaluationAssessment(row.meta(), null);
        }

        String expectedAad = assessmentAadContext(slug, row.meta().id(), row.meta().studentId());
        String plaintext = decryptEnvelope(row.ciphertext(), slug, row.meta().kekVersion(), expectedAad);
        return new DecryptedEvaluationAssessment(row.meta(), plaintext);
    }

    /** Finalizes MET eligibility determination, validating disability categories and computing triennial due date. */
    public SpedEvaluation finalizeEligibility(
            DataSource ds, long actorUserId, long evaluationId, FinalizeEligibilityCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        String outcome = normalizeEnum(cmd.eligibilityOutcome(), VALID_ELIGIBILITY_OUTCOMES, "eligibility_outcome");
        LocalDate metCompletedOn = cmd.metCompletedOn() != null ? cmd.metCompletedOn() : LocalDate.now();

        SpecialProgramsCompliancePack pack = settingsService.compliancePack();
        String primaryCode = cleanMax(cmd.determinedPrimaryDisability(), 20);
        if ("eligible_iep".equals(outcome) || "continued_eligible".equals(outcome)) {
            if (primaryCode == null || pack.findDisabilityCategory(primaryCode).isEmpty()) {
                throw new SpedValidationException(
                        "A valid primary disability category is required for IEP eligibility outcome '" + outcome + "'");
            }
            primaryCode = pack.findDisabilityCategory(primaryCode).get().code();
        } else if (primaryCode != null && pack.findDisabilityCategory(primaryCode).isPresent()) {
            primaryCode = pack.findDisabilityCategory(primaryCode).get().code();
        }

        List<String> secCodes = new ArrayList<>();
        if (cmd.determinedSecondaryDisabilities() != null) {
            for (String raw : cmd.determinedSecondaryDisabilities()) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                var spec = pack.findDisabilityCategory(raw);
                if (spec.isEmpty()) {
                    throw new SpedValidationException("Unknown secondary disability category: " + raw);
                }
                if (!spec.get().code().equalsIgnoreCase(primaryCode) && !secCodes.contains(spec.get().code())) {
                    secCodes.add(spec.get().code());
                }
            }
        }
        String secJson = JSON.writeValueAsString(secCodes);
        String impairment504 = cleanMax(cmd.section504ImpairmentSummary(), 1000);
        boolean eligible = "eligible_iep".equals(outcome)
                || "eligible_504".equals(outcome)
                || "continued_eligible".equals(outcome);
        LocalDate nextTriennial = cmd.nextTriennialDueOn() != null
                ? cmd.nextTriennialDueOn()
                : (eligible ? pack.triennialReevaluationDueDate(metCompletedOn) : null);

        final String finalPrimary = primaryCode;
        String lockKey = "sped:eval:" + evaluationId;
        inAuditedTx(ds, actorUserId, lockKey, conn -> {
            SpedEvaluation existing = loadEvaluationByIdOnConn(conn, evaluationId)
                    .orElseThrow(() -> new SpedNotFoundException("Evaluation " + evaluationId + " not found"));
            accessService.requireStudentComplianceAccess(
                    ds, actorUserId, existing.studentId(), existing.schoolId(), SpedAccessService.PERM_EVALUATIONS_MANAGE);

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.sped_evaluations
                    SET met_completed_on = ?,
                        eligibility_outcome = ?,
                        determined_primary_disability = ?,
                        determined_secondary_json = ?,
                        section_504_impairment_summary = ?,
                        next_triennial_due_on = ?,
                        status = N'eligibility_finalized',
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setDate(1, Date.valueOf(metCompletedOn));
                ps.setString(2, outcome);
                setNullableString(ps, 3, finalPrimary);
                ps.setString(4, secJson);
                setNullableString(ps, 5, impairment504);
                setNullableDate(ps, 6, nextTriennial);
                ps.setLong(7, evaluationId);
                ps.executeUpdate();
            }

            if (existing.referralId() != null) {
                try (PreparedStatement refUpd = conn.prepareStatement("""
                        UPDATE dbo.sped_referrals
                        SET status = N'completed',
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    refUpd.setLong(1, existing.referralId());
                    refUpd.executeUpdate();
                }
            }
            return null;
        });

        return loadEvaluationById(JdbcClient.create(ds), evaluationId)
                .orElseThrow(() -> new SpedNotFoundException("Evaluation " + evaluationId + " not found"));
    }

    public List<SpedEvaluation> listEvaluations(
            DataSource ds, long actorUserId, String statusFilter, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        ComplianceScope scope = accessService.resolveComplianceScope(
                ds, actorUserId, SpedAccessService.PERM_EVALUATIONS_MANAGE);
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException("User " + actorUserId + " lacks sped.evaluations_manage access");
        }
        StringBuilder sql = new StringBuilder(EVALUATION_SELECT_SQL + " WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        appendScopeFilter(sql, params, scope, actorUserId, "e.school_id", "e.student_id", "e.lead_evaluator_user_id");
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND e.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (statusFilter != null && !statusFilter.isBlank() && !"all".equalsIgnoreCase(statusFilter.trim())) {
            sql.append(" AND e.status = ?");
            params.add(statusFilter.trim().toLowerCase(Locale.ROOT));
        }
        sql.append(" ORDER BY COALESCE(e.mutually_extended_due_on, e.statutory_due_on) ASC, e.id DESC");
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> mapEvaluation(rs)).list();
    }

    public SpedEvaluation getEvaluation(DataSource ds, long actorUserId, long evaluationId) {
        Objects.requireNonNull(ds, "ds");
        SpedEvaluation eval = loadEvaluationById(JdbcClient.create(ds), evaluationId)
                .orElseThrow(() -> new SpedNotFoundException("Evaluation " + evaluationId + " not found"));
        accessService.requireStudentComplianceAccess(
                ds, actorUserId, eval.studentId(), eval.schoolId(), SpedAccessService.PERM_EVALUATIONS_MANAGE);
        return eval;
    }

    // ---- Unified Compliance Deadlines Dashboard --------------------------------------------------------

    /**
     * Loads the scoped Compliance Deadlines Dashboard combining active IEP/504 annual reviews, triennials,
     * open referrals, open evaluations, and open MDRs. Zero clinical notes or sealed reports are queried.
     */
    public ComplianceDashboardSummary loadComplianceDashboard(
            DataSource ds, long actorUserId, Long schoolIdFilter, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        if (!accessService.canViewSpedDesk(ds, actorUserId)) {
            throw new SpedAccessDeniedException("User " + actorUserId + " may not access Special Programs deadlines");
        }
        LocalDate refDate = today != null ? today : LocalDate.now();
        ComplianceScope scope = accessService.resolveComplianceScope(ds, actorUserId, SpedAccessService.PERM_DESK);
        if (!scope.hasAccess()) {
            scope = accessService.resolveComplianceScope(ds, actorUserId, SpedAccessService.PERM_VIEW_PLANS);
        }
        if (!scope.hasAccess()) {
            return new ComplianceDashboardSummary(0, 0, 0, 0, 0, 0, 0, List.of());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        SpedDistrictSettings settings = settingsService.getSettings(ds);
        List<ComplianceDeadlineItem> items = new ArrayList<>();

        // 1. Annual reviews & triennials on active plans
        StringBuilder planSql = new StringBuilder("""
                SELECT sp.id, sp.student_id, st.sis_id, st.first_name, st.last_name,
                       sp.school_id, sc.name AS school_name, sp.status, sp.case_manager_user_id,
                       sp.annual_review_due_on, sp.reeval_due_on
                FROM dbo.support_plans sp
                JOIN dbo.students st ON st.id = sp.student_id
                JOIN dbo.schools sc ON sc.id = sp.school_id
                WHERE sp.status = N'active' AND sp.plan_type IN (N'iep', N'plan_504')
                """);
        List<Object> planParams = new ArrayList<>();
        appendPlanScopeFilter(planSql, planParams, scope, actorUserId, "sp.school_id", "sp.id", "sp.case_manager_user_id");
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            planSql.append(" AND sp.school_id = ?");
            planParams.add(schoolIdFilter);
        }
        jdbc.sql(planSql.toString()).params(planParams).query((rs, n) -> {
            long id = rs.getLong("id");
            long sid = rs.getLong("student_id");
            String sisId = rs.getString("sis_id");
            String fn = rs.getString("first_name");
            String ln = rs.getString("last_name");
            long schId = rs.getLong("school_id");
            String schName = rs.getString("school_name");
            String st = rs.getString("status");
            Long cm = nullableLong(rs, "case_manager_user_id");
            LocalDate annual = localDate(rs.getDate("annual_review_due_on"));
            LocalDate tri = localDate(rs.getDate("reeval_due_on"));
            if (annual != null) {
                items.add(toDeadlineItem("annual_review", id, id, sid, sisId, fn, ln, schId, schName, annual, st, cm,
                        refDate, settings.annualReviewWarnDays(), settings.annualReviewEarlyWarnDays()));
            }
            if (tri != null) {
                items.add(toDeadlineItem("triennial_reeval", id, id, sid, sisId, fn, ln, schId, schName, tri, st, cm,
                        refDate, settings.annualReviewWarnDays(), settings.triennialWarnDays()));
            }
            return null;
        }).list();

        // 2. Open referrals
        StringBuilder refSql = new StringBuilder("""
                SELECT r.id, r.student_id, st.sis_id, st.first_name, st.last_name,
                       r.school_id, sc.name AS school_name, r.status, r.assigned_user_id, r.response_due_on
                FROM dbo.sped_referrals r
                JOIN dbo.students st ON st.id = r.student_id
                JOIN dbo.schools sc ON sc.id = r.school_id
                WHERE r.status IN (N'received', N'reed_in_progress', N'consent_requested')
                """);
        List<Object> refParams = new ArrayList<>();
        appendScopeFilter(refSql, refParams, scope, actorUserId, "r.school_id", "r.student_id", "r.assigned_user_id");
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            refSql.append(" AND r.school_id = ?");
            refParams.add(schoolIdFilter);
        }
        int[] openReferrals = {0};
        jdbc.sql(refSql.toString()).params(refParams).query((rs, n) -> {
            openReferrals[0]++;
            LocalDate due = localDate(rs.getDate("response_due_on"));
            if (due != null) {
                items.add(toDeadlineItem("referral_response", rs.getLong("id"), null,
                        rs.getLong("student_id"), rs.getString("sis_id"), rs.getString("first_name"),
                        rs.getString("last_name"), rs.getLong("school_id"), rs.getString("school_name"),
                        due, rs.getString("status"), nullableLong(rs, "assigned_user_id"),
                        refDate, settings.annualReviewWarnDays(), settings.annualReviewEarlyWarnDays()));
            }
            return null;
        }).list();

        // 3. Open evaluations
        StringBuilder evalSql = new StringBuilder("""
                SELECT e.id, e.student_id, st.sis_id, st.first_name, st.last_name,
                       e.school_id, sc.name AS school_name, e.status, e.lead_evaluator_user_id,
                       COALESCE(e.mutually_extended_due_on, e.statutory_due_on) AS eff_due_on
                FROM dbo.sped_evaluations e
                JOIN dbo.students st ON st.id = e.student_id
                JOIN dbo.schools sc ON sc.id = e.school_id
                WHERE e.status IN (N'reed_open', N'awaiting_consent', N'assessing', N'met_complete')
                """);
        List<Object> evalParams = new ArrayList<>();
        appendScopeFilter(evalSql, evalParams, scope, actorUserId, "e.school_id", "e.student_id", "e.lead_evaluator_user_id");
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            evalSql.append(" AND e.school_id = ?");
            evalParams.add(schoolIdFilter);
        }
        int[] openEvaluations = {0};
        jdbc.sql(evalSql.toString()).params(evalParams).query((rs, n) -> {
            openEvaluations[0]++;
            LocalDate due = localDate(rs.getDate("eff_due_on"));
            if (due != null) {
                items.add(toDeadlineItem("evaluation_due", rs.getLong("id"), null,
                        rs.getLong("student_id"), rs.getString("sis_id"), rs.getString("first_name"),
                        rs.getString("last_name"), rs.getLong("school_id"), rs.getString("school_name"),
                        due, rs.getString("status"), nullableLong(rs, "lead_evaluator_user_id"),
                        refDate, settings.annualReviewWarnDays(), settings.annualReviewEarlyWarnDays()));
            }
            return null;
        }).list();

        // 4. Open MDR reviews
        StringBuilder mdrSql = new StringBuilder("""
                SELECT m.id, m.support_plan_id, m.student_id, st.sis_id, st.first_name, st.last_name,
                       m.school_id, sc.name AS school_name, m.status, m.lead_user_id, m.mdr_due_on
                FROM dbo.sped_mdr_reviews m
                JOIN dbo.students st ON st.id = m.student_id
                JOIN dbo.schools sc ON sc.id = m.school_id
                WHERE m.status IN (N'open', N'scheduled')
                """);
        List<Object> mdrParams = new ArrayList<>();
        appendScopeFilter(mdrSql, mdrParams, scope, actorUserId, "m.school_id", "m.student_id", "m.lead_user_id");
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            mdrSql.append(" AND m.school_id = ?");
            mdrParams.add(schoolIdFilter);
        }
        int[] openMdrs = {0};
        jdbc.sql(mdrSql.toString()).params(mdrParams).query((rs, n) -> {
            openMdrs[0]++;
            LocalDate due = localDate(rs.getDate("mdr_due_on"));
            if (due != null) {
                items.add(toDeadlineItem("mdr_hearing", rs.getLong("id"), nullableLong(rs, "support_plan_id"),
                        rs.getLong("student_id"), rs.getString("sis_id"), rs.getString("first_name"),
                        rs.getString("last_name"), rs.getLong("school_id"), rs.getString("school_name"),
                        due, rs.getString("status"), nullableLong(rs, "lead_user_id"),
                        refDate, settings.annualReviewWarnDays(), settings.annualReviewEarlyWarnDays()));
            }
            return null;
        }).list();

        items.sort(Comparator.comparing(ComplianceDeadlineItem::dueOn)
                .thenComparing(ComplianceDeadlineItem::deadlineType)
                .thenComparingLong(ComplianceDeadlineItem::entityId));

        int overdue = 0;
        int due30 = 0;
        int due60 = 0;
        int onTrack = 0;
        for (ComplianceDeadlineItem item : items) {
            switch (item.urgencyBand()) {
                case "overdue" -> overdue++;
                case "due_30" -> due30++;
                case "due_60" -> due60++;
                default -> onTrack++;
            }
        }
        return new ComplianceDashboardSummary(
                overdue, due30, due60, onTrack, openReferrals[0], openEvaluations[0], openMdrs[0], items);
    }

    // ---- Internal encryption, SQL & mapping helpers ----------------------------------------------------

    private WrappedDek currentDekForDistrict(String districtSlug) {
        return districtDeks.compute(districtSlug, (slug, existing) -> {
            if (existing == null || cipher.needsRewrap(existing)) {
                return cipher.generateDek(slug, CRYPTO_PURPOSE);
            }
            return existing;
        });
    }

    private static String encodeEnvelope(WrappedDek dek, byte[] ciphertextBytes) {
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertextBytes));
        return JSON.writeValueAsString(node);
    }

    private String decryptEnvelope(
            String storedCiphertext,
            String expectedDistrictSlug,
            String expectedKekVersion,
            String expectedAad) {
        if (storedCiphertext == null || storedCiphertext.isBlank()) {
            throw new EnvelopeCryptoException("Sealed evaluation assessment ciphertext is empty");
        }
        JsonNode root;
        try {
            root = JSON.readTree(storedCiphertext);
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Sealed evaluation assessment ciphertext envelope is malformed", e);
        }
        if (root == null || root.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
            throw new EnvelopeCryptoException("Unsupported sealed evaluation assessment ciphertext version");
        }
        String encodedDek = root.path("dek").asString(null);
        String encodedCt = root.path("ct").asString(null);
        if (encodedDek == null || encodedCt == null) {
            throw new EnvelopeCryptoException("Sealed evaluation assessment ciphertext envelope missing required fields");
        }
        WrappedDek dek = WrappedDek.decode(encodedDek);
        if (!dek.districtSlug().equals(expectedDistrictSlug)
                || !CRYPTO_PURPOSE.equals(dek.purpose())
                || (expectedKekVersion != null && !dek.kekVersion().equals(expectedKekVersion))) {
            throw new EnvelopeCryptoException(
                    "Authentication failed: wrong key, wrong district binding, or corrupted assessment data");
        }
        byte[] ctBytes;
        try {
            ctBytes = Base64.getUrlDecoder().decode(encodedCt);
        } catch (IllegalArgumentException e) {
            throw new EnvelopeCryptoException("Sealed evaluation assessment ciphertext is not valid base64url", e);
        }
        byte[] plainBytes = cipher.decrypt(dek, ctBytes, expectedAad);
        return new String(plainBytes, StandardCharsets.UTF_8);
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
                    throw new IllegalStateException("Special Programs evaluation write failed", e);
                }
            });
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Special Programs evaluation write failed", e);
            }
        });
    }

    private static final String REFERRAL_SELECT_SQL = """
            SELECT r.id, r.student_id, st.sis_id, st.first_name, st.last_name,
                   r.school_id, sc.name AS school_name, r.school_year_id,
                   r.counseling_referral_id, r.referral_track, r.referral_source,
                   r.received_on, r.response_due_on, r.responded_on, r.status,
                   r.reason_summary, r.mtss_evidence_json, r.assigned_user_id,
                   u.display_name AS assigned_user_name, r.created_by_user_id,
                   r.created_at, r.updated_at
            FROM dbo.sped_referrals r
            JOIN dbo.students st ON st.id = r.student_id
            JOIN dbo.schools sc ON sc.id = r.school_id
            LEFT JOIN dbo.users u ON u.id = r.assigned_user_id
            """;

    private static final String EVALUATION_SELECT_SQL = """
            SELECT e.id, e.student_id, st.sis_id, st.first_name, st.last_name,
                   e.school_id, sc.name AS school_name, e.school_year_id,
                   e.referral_id, e.prior_support_plan_id, e.evaluation_type, e.status,
                   e.reed_completed_on, e.additional_data_needed, e.reed_summary_json,
                   e.consent_requested_on, e.parent_consent_received_on, e.clock_basis,
                   e.statutory_due_on, e.mutually_extended_due_on, e.extension_reason,
                   e.met_completed_on, e.eligibility_outcome, e.determined_primary_disability,
                   e.determined_secondary_json, e.section_504_impairment_summary,
                   e.next_triennial_due_on, e.lead_evaluator_user_id,
                   u.display_name AS lead_evaluator_name, e.created_at, e.updated_at
            FROM dbo.sped_evaluations e
            JOIN dbo.students st ON st.id = e.student_id
            JOIN dbo.schools sc ON sc.id = e.school_id
            LEFT JOIN dbo.users u ON u.id = e.lead_evaluator_user_id
            """;

    private Optional<SpedReferral> loadReferralById(JdbcClient jdbc, long id) {
        return jdbc.sql(REFERRAL_SELECT_SQL + " WHERE r.id = ?")
                .param(id)
                .query((rs, n) -> mapReferral(rs))
                .optional();
    }

    private Optional<SpedEvaluation> loadEvaluationById(JdbcClient jdbc, long id) {
        return jdbc.sql(EVALUATION_SELECT_SQL + " WHERE e.id = ?")
                .param(id)
                .query((rs, n) -> mapEvaluation(rs))
                .optional();
    }

    private Optional<SpedEvaluation> loadEvaluationByIdOnConn(java.sql.Connection conn, long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(EVALUATION_SELECT_SQL + " WHERE e.id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapEvaluation(rs)) : Optional.empty();
            }
        }
    }

    private Optional<EvaluationAssessment> loadAssessmentMetadataById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT a.id, a.evaluation_id, a.student_id, a.domain, a.instrument_name,
                               a.evaluator_user_id, COALESCE(a.evaluator_name, u.display_name) AS evaluator_name,
                               a.administered_on, a.status, a.is_tier3_sealed, a.educational_summary,
                               CAST(CASE WHEN a.report_ciphertext IS NOT NULL AND LEN(a.report_ciphertext) > 0 THEN 1 ELSE 0 END AS BIT) AS has_sealed_report,
                               a.kek_version, a.created_at, a.updated_at
                        FROM dbo.sped_evaluation_assessments a
                        LEFT JOIN dbo.users u ON u.id = a.evaluator_user_id
                        WHERE a.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapAssessmentMetadata(rs))
                .optional();
    }

    private static SpedReferral mapReferral(ResultSet rs) throws SQLException {
        return new SpedReferral(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                nullableLong(rs, "counseling_referral_id"),
                rs.getString("referral_track"),
                rs.getString("referral_source"),
                localDate(rs.getDate("received_on")),
                localDate(rs.getDate("response_due_on")),
                localDate(rs.getDate("responded_on")),
                rs.getString("status"),
                rs.getString("reason_summary"),
                rs.getString("mtss_evidence_json"),
                nullableLong(rs, "assigned_user_id"),
                rs.getString("assigned_user_name"),
                rs.getLong("created_by_user_id"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static SpedEvaluation mapEvaluation(ResultSet rs) throws SQLException {
        return new SpedEvaluation(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                nullableLong(rs, "referral_id"),
                nullableLong(rs, "prior_support_plan_id"),
                rs.getString("evaluation_type"),
                rs.getString("status"),
                localDate(rs.getDate("reed_completed_on")),
                rs.getBoolean("additional_data_needed"),
                rs.getString("reed_summary_json"),
                localDate(rs.getDate("consent_requested_on")),
                localDate(rs.getDate("parent_consent_received_on")),
                rs.getString("clock_basis"),
                localDate(rs.getDate("statutory_due_on")),
                localDate(rs.getDate("mutually_extended_due_on")),
                rs.getString("extension_reason"),
                localDate(rs.getDate("met_completed_on")),
                rs.getString("eligibility_outcome"),
                rs.getString("determined_primary_disability"),
                parseStringList(rs.getString("determined_secondary_json")),
                rs.getString("section_504_impairment_summary"),
                localDate(rs.getDate("next_triennial_due_on")),
                nullableLong(rs, "lead_evaluator_user_id"),
                rs.getString("lead_evaluator_name"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static EvaluationAssessment mapAssessmentMetadata(ResultSet rs) throws SQLException {
        return new EvaluationAssessment(
                rs.getLong("id"),
                rs.getLong("evaluation_id"),
                rs.getLong("student_id"),
                rs.getString("domain"),
                rs.getString("instrument_name"),
                nullableLong(rs, "evaluator_user_id"),
                rs.getString("evaluator_name"),
                localDate(rs.getDate("administered_on")),
                rs.getString("status"),
                rs.getBoolean("is_tier3_sealed"),
                rs.getString("educational_summary"),
                rs.getBoolean("has_sealed_report"),
                rs.getString("kek_version"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static ComplianceDeadlineItem toDeadlineItem(
            String type,
            long entityId,
            Long supportPlanId,
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            long schoolId,
            String schoolName,
            LocalDate dueOn,
            String status,
            Long ownerUserId,
            LocalDate today,
            int warnDays,
            int earlyWarnDays) {
        long days = ChronoUnit.DAYS.between(today, dueOn);
        String band;
        if (days < 0) {
            band = "overdue";
        } else if (days <= warnDays) {
            band = "due_30";
        } else if (days <= earlyWarnDays) {
            band = "due_60";
        } else {
            band = "on_track";
        }
        return new ComplianceDeadlineItem(
                type, entityId, supportPlanId, studentId, sisId, firstName, lastName,
                schoolId, schoolName, dueOn, status, ownerUserId, days, band);
    }

    private static void appendScopeFilter(
            StringBuilder sql,
            List<Object> params,
            ComplianceScope scope,
            long userId,
            String schoolCol,
            String studentCol,
            String ownerCol) {
        if (scope.districtWide()) {
            return;
        }
        if (!scope.schoolIds().isEmpty()) {
            sql.append(" AND ").append(schoolCol).append(" IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
            return;
        }
        if (scope.caseloadOnly()) {
            sql.append(" AND (").append(ownerCol).append(" = ? OR EXISTS (")
                    .append("SELECT 1 FROM dbo.support_plans spx WHERE spx.student_id = ").append(studentCol)
                    .append(" AND spx.case_manager_user_id = ? AND spx.status <> N'exited'))");
            params.add(userId);
            params.add(userId);
            return;
        }
        if (scope.providerOnly()) {
            if (scope.assignedStudentIds().isEmpty()) {
                sql.append(" AND 1 = 0");
            } else {
                sql.append(" AND ").append(studentCol).append(" IN (");
                appendPlaceholders(sql, scope.assignedStudentIds().size());
                sql.append(")");
                params.addAll(scope.assignedStudentIds());
            }
            return;
        }
        sql.append(" AND 1 = 0");
    }

    private static void appendPlanScopeFilter(
            StringBuilder sql,
            List<Object> params,
            ComplianceScope scope,
            long userId,
            String schoolCol,
            String planIdCol,
            String caseMgrCol) {
        if (scope.districtWide()) {
            return;
        }
        if (!scope.schoolIds().isEmpty()) {
            sql.append(" AND ").append(schoolCol).append(" IN (");
            appendPlaceholders(sql, scope.schoolIds().size());
            sql.append(")");
            params.addAll(scope.schoolIds());
            return;
        }
        if (scope.caseloadOnly()) {
            sql.append(" AND ").append(caseMgrCol).append(" = ?");
            params.add(userId);
            return;
        }
        if (scope.providerOnly()) {
            if (scope.assignedPlanIds().isEmpty()) {
                sql.append(" AND 1 = 0");
            } else {
                sql.append(" AND ").append(planIdCol).append(" IN (");
                appendPlaceholders(sql, scope.assignedPlanIds().size());
                sql.append(")");
                params.addAll(scope.assignedPlanIds());
            }
            return;
        }
        sql.append(" AND 1 = 0");
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) sql.append(',');
            sql.append('?');
        }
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

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(json, STRING_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String normalizeSlug(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException("District slug is required");
        }
        return raw.trim().toLowerCase(Locale.ROOT);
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
