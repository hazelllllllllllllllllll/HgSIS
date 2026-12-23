package org.hydrogen.domain.forms;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.fees.FeeModels;
import org.hydrogen.domain.fees.FeeModels.AssessChargeRequest;
import org.hydrogen.domain.fees.FeeModels.AssessChargeResult;
import org.hydrogen.domain.fees.FeeModels.DistrictSettings;
import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment;
import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition;
import org.hydrogen.domain.forms.DigitalFormModels.FormSubmission;
import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.hydrogen.domain.forms.DigitalFormModels.PortalSigningContext;
import org.hydrogen.domain.forms.DigitalFormModels.SubmitSignatureRequest;
import org.hydrogen.domain.portals.GuardianPortalFlags;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Append-only e-signature submission service for Digital Forms &amp; Field-Trip Slips ({@code V090}).
 *
 * <p>Enforces {@link PortalAccessService} custody/{@code no_contact} and FERPA Age-18 transfer-of-rights rules
 * (adult 18+ students sign directly unless an active {@code dbo.student_ferpa_waivers} record grants guardian
 * access), freezes template content + responses into {@code signed_snapshot_json}, computes a deterministic
 * lowercase hex SHA-256 digest ({@code content_sha256}), and optionally posts an idempotent {@code V028}
 * fee obligation ({@code form:<assignmentId>:student:<studentId>}) when Fees is active.
 */
public class DigitalFormSubmissionService {

    private static final int LOCK_SECONDS = 10;
    private static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final DigitalFormAccessService access;
    private final DigitalFormTemplateService templateService;
    private final DigitalFormAssignmentService assignmentService;
    private final PortalAccessService portalAccess;
    private final FeeLedgerService feeLedger;
    private final FeeAccessService feeAccess;
    private final AppLockService locks;
    private final Clock clock;

    public DigitalFormSubmissionService(
            DigitalFormAccessService access,
            DigitalFormTemplateService templateService,
            DigitalFormAssignmentService assignmentService,
            PortalAccessService portalAccess,
            FeeLedgerService feeLedger,
            FeeAccessService feeAccess,
            AppLockService locks,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.templateService = Objects.requireNonNull(templateService, "templateService");
        this.assignmentService = Objects.requireNonNull(assignmentService, "assignmentService");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.feeLedger = feeLedger;
        this.feeAccess = feeAccess;
        this.locks = locks != null ? locks : new AppLockService();
        this.clock = clock != null ? clock : Clock.system(DEFAULT_ZONE);
    }

    // ---- Portal Signing Context ------------------------------------------------------------------------

    public PortalSigningContext loadPortalSigningContext(
            DataSource ds,
            long actorUserId,
            long studentId,
            long assignmentId,
            String requestedLanguage) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw accessDeniedException(decision);
        }

        FormAssignment assignment = assignmentService.loadAssignmentUnchecked(ds, assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Form assignment not found: " + assignmentId));
        FormTemplate template = templateService.loadTemplateUnchecked(ds, assignment.templateId())
                .orElseThrow(() -> new IllegalStateException("Form template missing for assignment " + assignmentId));

        String signerRole = decision.viewerRole() == ViewerRole.STUDENT ? "student" : "guardian";
        FormSubmission existing = loadSubmissionByTuple(JdbcClient.create(ds), assignmentId, studentId, signerRole)
                .orElse(null);

        boolean targeted = assignmentService.isStudentTargetedByAssignment(ds, assignment, studentId);
        if (!targeted && existing == null) {
            throw new SecurityException("This form assignment does not apply to student " + studentId + ".");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentSnapshot student = loadStudentSnapshot(jdbc, studentId)
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        String blockedReason = evaluateSigningBlockReason(jdbc, decision, assignment, template, existing != null);
        boolean canSignNow = blockedReason == null;

        String preferredLang = resolvePreferredLanguage(jdbc, decision, requestedLanguage);
        FeePill feePill = resolveNeutralFeePill(jdbc, assignment, studentId, existing);

        return new PortalSigningContext(
                assignment,
                template,
                student.id(),
                student.sisId(),
                student.displayName(),
                student.gradeLevel(),
                student.schoolName(),
                signerRole,
                decision.guardianId(),
                decision.adultStudent(),
                decision.ferpaAdultConsentGranted(),
                canSignNow,
                blockedReason,
                existing,
                preferredLang,
                feePill.status(),
                feePill.obligationId());
    }

    // ---- Portal E-Signature Submission -----------------------------------------------------------------

    /**
     * Validates portal authorization (including custody/{@code no_contact} and FERPA Age-18), validates typed
     * field responses, optionally posts an idempotent {@code V028} fee charge ({@code form:<assignmentId>:student:<studentId>}),
     * and inserts an append-only row into {@code dbo.digital_form_submissions}.
     */
    public FormSubmission submitSignature(DataSource ds, long actorUserId, SubmitSignatureRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");

        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, request.studentId());
        if (!decision.allowed()) {
            throw accessDeniedException(decision);
        }

        FormAssignment assignment = assignmentService.loadAssignmentUnchecked(ds, request.assignmentId())
                .orElseThrow(() -> new IllegalArgumentException("Form assignment not found: " + request.assignmentId()));
        FormTemplate template = templateService.loadTemplateUnchecked(ds, assignment.templateId())
                .orElseThrow(() -> new IllegalStateException("Form template missing: " + assignment.templateId()));

        if (!assignmentService.isStudentTargetedByAssignment(ds, assignment, request.studentId())) {
            throw new SecurityException("This form assignment is not targeted to student " + request.studentId() + ".");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        String signerRole = decision.viewerRole() == ViewerRole.STUDENT ? "student" : "guardian";
        Long guardianId = decision.viewerRole() == ViewerRole.GUARDIAN ? decision.guardianId() : null;

        String blockReason = evaluateSigningBlockReason(jdbc, decision, assignment, template, false);
        if (blockReason != null) {
            throw new SecurityException(blockReason);
        }

        String signedName = request.signedName() == null ? "" : request.signedName().trim();
        if (signedName.isEmpty()) {
            throw new IllegalArgumentException("Typed signature name is required.");
        }
        if (signedName.length() > 160) {
            throw new IllegalArgumentException("Typed signature name must be at most 160 characters.");
        }

        String signedLanguage = DigitalFormModels.normalizeLanguage(request.signedLanguage());
        if (!DigitalFormModels.VALID_LANGUAGES.contains(signedLanguage)) {
            throw new IllegalArgumentException("Unsupported signed language: " + request.signedLanguage());
        }

        Map<String, Object> validatedResponses = validateResponses(template.fields(), request.responses());
        String responsesJson = JSON.writeValueAsString(validatedResponses);

        String signerIp = truncateOrNull(request.signerIp(), 64);
        String signerUserAgent = truncateOrNull(request.signerUserAgent(), 300);

        StudentSnapshot student = loadStudentSnapshot(jdbc, request.studentId())
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + request.studentId()));

        // Serialize per (assignment, student) to prevent duplicate submissions and double fee posts.
        String lockKey = "forms:sign:" + assignment.id() + ":" + student.id();
        return locks.withTransactionLock(ds, lockKey, LOCK_SECONDS, lockedJdbc -> {
            Optional<FormSubmission> alreadySigned = loadSubmissionByTuple(
                    lockedJdbc, assignment.id(), student.id(), signerRole);
            if (alreadySigned.isPresent()) {
                throw new IllegalStateException("This form has already been signed for this student and signer role.");
            }

            Instant signedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);

            // Optional V028 idempotent fee assessment BEFORE append-only submission INSERT.
            FeeAssessOutcome feeOutcome = maybeAssessFormFee(
                    ds, actorUserId, assignment, template, student, signerRole, decision.adultStudent());

            String signedSnapshotJson = buildCanonicalSnapshotJson(
                    assignment,
                    template,
                    student,
                    signerRole,
                    actorUserId,
                    guardianId,
                    signedName,
                    signedLanguage,
                    signerIp,
                    signedAt,
                    validatedResponses);

            String contentSha256 = computeContentSha256(
                    signedSnapshotJson, signerRole, actorUserId, signedName, signedAt);

            long submissionId = runAudited(ds, actorUserId, () -> lockedJdbc
                    .sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.digital_form_submissions (
                                assignment_id, student_id, signer_role, signer_user_id, guardian_id,
                                signed_name, signed_language, signer_ip, signer_user_agent, signed_at,
                                responses_json, signed_snapshot_json, content_sha256, fee_obligation_id
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(
                            assignment.id(),
                            student.id(),
                            signerRole,
                            actorUserId,
                            nullableBigInt(guardianId),
                            signedName,
                            signedLanguage,
                            nullableText(signerIp),
                            nullableText(signerUserAgent),
                            utcTimestamp(signedAt),
                            responsesJson,
                            signedSnapshotJson,
                            contentSha256,
                            nullableBigInt(feeOutcome.obligationId()))
                    .query(Long.class)
                    .single());

            return loadSubmissionById(lockedJdbc, submissionId, feeOutcome.syncStatus()).orElseThrow();
        });
    }

    // ---- Submission Reads for Portal & Staff PDF Export ------------------------------------------------

    public Optional<FormSubmission> findSubmissionForPortal(
            DataSource ds, long actorUserId, long studentId, long submissionId) {
        Objects.requireNonNull(ds, "ds");
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw accessDeniedException(decision);
        }
        Optional<FormSubmission> subOpt = loadSubmissionById(
                JdbcClient.create(ds), submissionId, DigitalFormModels.FEE_SYNC_NOT_APPLICABLE);
        if (subOpt.isEmpty()) {
            return Optional.empty();
        }
        FormSubmission sub = subOpt.get();
        if (sub.studentId() != studentId) {
            throw new SecurityException("Submission does not belong to student " + studentId + ".");
        }
        return Optional.of(sub);
    }

    public Optional<FormSubmission> findSubmissionForStaff(DataSource ds, long actorUserId, long submissionId) {
        Objects.requireNonNull(ds, "ds");
        Optional<FormSubmission> subOpt = loadSubmissionById(
                JdbcClient.create(ds), submissionId, DigitalFormModels.FEE_SYNC_NOT_APPLICABLE);
        if (subOpt.isEmpty()) {
            return Optional.empty();
        }
        FormSubmission sub = subOpt.get();
        if (!access.canTrackStudent(ds, actorUserId, sub.studentId())) {
            throw new SecurityException("Not authorized to view digital form submission " + submissionId + ".");
        }
        return Optional.of(sub);
    }

    public List<FormSubmission> listSubmissionsForAssignment(DataSource ds, long actorUserId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        FormAssignment assignment = assignmentService.loadAssignmentUnchecked(ds, assignmentId)
                .orElseThrow(() -> new IllegalArgumentException("Form assignment not found: " + assignmentId));
        access.requireTrack(ds, actorUserId, assignment.targetSchoolId(), assignment.targetSectionId());

        List<FormSubmission> all = JdbcClient.create(ds)
                .sql(SUBMISSION_SELECT_SQL + " WHERE sub.assignment_id = ? ORDER BY s.last_name, s.first_name, sub.signed_at ASC, sub.id ASC")
                .param(assignmentId)
                .query((rs, n) -> mapSubmission(rs, DigitalFormModels.FEE_SYNC_NOT_APPLICABLE))
                .list();

        List<FormSubmission> visible = new ArrayList<>();
        for (FormSubmission sub : all) {
            if (access.canTrackStudent(ds, actorUserId, sub.studentId())) {
                visible.add(sub);
            }
        }
        return List.copyOf(visible);
    }

    // ---- Deterministic SHA-256 Digest ------------------------------------------------------------------

    /**
     * Computes the deterministic lowercase 64-character hexadecimal SHA-256 digest over the canonical snapshot
     * JSON, signer role, signer user ID, typed signed name, and UTC ISO-8601 timestamp.
     */
    public static String computeContentSha256(
            String signedSnapshotJson,
            String signerRole,
            long signerUserId,
            String signedName,
            Instant signedAt) {
        Objects.requireNonNull(signedSnapshotJson, "signedSnapshotJson");
        Objects.requireNonNull(signerRole, "signerRole");
        Objects.requireNonNull(signedName, "signedName");
        Objects.requireNonNull(signedAt, "signedAt");

        String canonicalPayload = signedSnapshotJson
                + "|" + signerRole.trim().toLowerCase(Locale.ROOT)
                + "|" + signerUserId
                + "|" + signedName.trim()
                + "|" + signedAt.truncatedTo(ChronoUnit.MILLIS).toString();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable.", e);
        }
    }

    public static String idempotencyKeyForFormFee(long assignmentId, long studentId) {
        return "form:" + assignmentId + ":student:" + studentId;
    }

    public boolean isFeesModuleActive(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        if (feeLedger == null) {
            return false;
        }
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key COLLATE DATABASE_DEFAULT = N'fees'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    // ---- Optional Idempotent V028 Fee Bridge -----------------------------------------------------------

    private record FeeAssessOutcome(Long obligationId, String syncStatus) {}

    private FeeAssessOutcome maybeAssessFormFee(
            DataSource ds,
            long actorUserId,
            FormAssignment assignment,
            FormTemplate template,
            StudentSnapshot student,
            String signerRole,
            boolean adultStudent) {
        if (assignment.feeCatalogId() == null || !assignment.autoAssessFee()) {
            return new FeeAssessOutcome(null, DigitalFormModels.FEE_SYNC_NOT_APPLICABLE);
        }
        boolean shouldTriggerFee = "guardian".equals(signerRole)
                || ("student".equals(signerRole) && (adultStudent || "student".equals(template.signerAudience())));
        if (!shouldTriggerFee) {
            return new FeeAssessOutcome(null, DigitalFormModels.FEE_SYNC_NOT_APPLICABLE);
        }
        if (!isFeesModuleActive(ds)) {
            return new FeeAssessOutcome(null, DigitalFormModels.FEE_SYNC_MODULE_INACTIVE);
        }

        String idempotencyKey = idempotencyKeyForFormFee(assignment.id(), student.id());
        String description = truncateOrNull(assignment.title(), 200);
        String itemRef = truncateOrNull("FORM-" + assignment.id(), 80);

        if (canActorAssessViaFeeLedger(ds, actorUserId, student.id())) {
            AssessChargeResult res = feeLedger.assessCharge(ds, actorUserId, new AssessChargeRequest(
                    student.id(),
                    assignment.feeCatalogId(),
                    null,
                    description,
                    assignment.dueOn(),
                    null,
                    assignment.targetSectionId(),
                    null,
                    itemRef,
                    idempotencyKey,
                    false));
            return new FeeAssessOutcome(
                    res.obligationId(),
                    res.duplicateSkipped() ? DigitalFormModels.FEE_SYNC_EXISTING : DigitalFormModels.FEE_SYNC_POSTED);
        }

        return postFormFeeBridgeDirect(ds, actorUserId, assignment, student, description, itemRef, idempotencyKey);
    }

    private boolean canActorAssessViaFeeLedger(DataSource ds, long actorUserId, long studentId) {
        if (feeAccess == null || actorUserId <= 0) {
            return false;
        }
        var stuAccess = feeAccess.studentAccessFor(ds, actorUserId, studentId);
        return stuAccess.moduleEnabled() && stuAccess.canAssessCharges();
    }

    private FeeAssessOutcome postFormFeeBridgeDirect(
            DataSource ds,
            long actorUserId,
            FormAssignment assignment,
            StudentSnapshot student,
            String description,
            String itemRef,
            String idempotencyKey) {
        return locks.withTransactionLock(ds, "fees:student:" + student.id(), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    Optional<Long> existingId = jdbc.sql("""
                                    SELECT id
                                    FROM dbo.fee_student_obligations
                                    WHERE idempotency_key COLLATE DATABASE_DEFAULT = ?
                                    """)
                            .param(idempotencyKey)
                            .query(Long.class)
                            .optional();
                    if (existingId.isPresent()) {
                        return new FeeAssessOutcome(existingId.get(), DigitalFormModels.FEE_SYNC_EXISTING);
                    }

                    record CatRow(
                            long id,
                            String feeCategory,
                            BigDecimal defaultAmount,
                            String fundCode,
                            String glRevenue,
                            boolean active) {}
                    CatRow cat = jdbc.sql("""
                                    SELECT id, fee_category, default_amount, fund_code, gl_revenue_account, active
                                    FROM dbo.fee_catalog_items
                                    WHERE id = ?
                                    """)
                            .param(assignment.feeCatalogId())
                            .query((rs, n) -> new CatRow(
                                    rs.getLong("id"),
                                    rs.getString("fee_category"),
                                    rs.getBigDecimal("default_amount"),
                                    rs.getString("fund_code"),
                                    rs.getString("gl_revenue_account"),
                                    rs.getBoolean("active")))
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "Linked fee catalog item not found: " + assignment.feeCatalogId()));
                    if (!cat.active()) {
                        throw new IllegalStateException("Linked fee catalog item is inactive.");
                    }
                    if ("25".equals(cat.fundCode())) {
                        throw new IllegalStateException("Fund 25 cannot be assessed via digital forms.");
                    }
                    BigDecimal amount = FeeModels.money(cat.defaultAmount());
                    if (amount.signum() <= 0) {
                        return new FeeAssessOutcome(null, DigitalFormModels.FEE_SYNC_NOT_APPLICABLE);
                    }

                    long accountId = jdbc.sql("SELECT id FROM dbo.fee_student_accounts WHERE student_id = ?")
                            .param(student.id())
                            .query(Long.class)
                            .optional()
                            .orElseGet(() -> jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.fee_student_accounts (student_id, current_balance)
                                    VALUES (?, 0.00);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                                    .param(student.id())
                                    .query(Long.class)
                                    .single());

                    long obligationId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.fee_student_obligations (
                                account_id, student_id, school_id, school_year_id, fee_catalog_id,
                                section_id, idempotency_key, description, fee_category, fund_code, gl_revenue_account,
                                assessed_amount, paid_amount, waived_amount, reversed_amount, remaining_balance,
                                due_on, item_reference, status, assessed_by_user_id
                            ) VALUES (
                                ?, ?, ?, ?, ?,
                                ?, ?, ?, ?, ?, ?,
                                ?, 0.00, 0.00, 0.00, ?,
                                ?, ?, N'open', ?
                            );
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(
                                    accountId,
                                    student.id(),
                                    student.schoolId(),
                                    assignment.schoolYearId(),
                                    cat.id(),
                                    nullableBigInt(assignment.targetSectionId()),
                                    idempotencyKey,
                                    description,
                                    cat.feeCategory(),
                                    cat.fundCode(),
                                    cat.glRevenue(),
                                    amount,
                                    amount,
                                    nullableDate(assignment.dueOn()),
                                    nullableText(itemRef),
                                    actorUserId)
                            .query(Long.class)
                            .single();

                    BigDecimal curBal = jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE id = ?")
                            .param(accountId)
                            .query(BigDecimal.class)
                            .single();
                    BigDecimal newBal = FeeModels.money(curBal.add(amount));

                    long txnId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.fee_ledger_transactions (
                                account_id, student_id, school_id, school_year_id, txn_type, subtype_code,
                                signed_amount, balance_after, tender_type, obligation_id, memo, actor_user_id
                            ) VALUES (?, ?, ?, ?, N'charge', ?, ?, ?, N'none', ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(
                                    accountId,
                                    student.id(),
                                    student.schoolId(),
                                    assignment.schoolYearId(),
                                    cat.feeCategory(),
                                    amount,
                                    newBal,
                                    obligationId,
                                    description,
                                    actorUserId)
                            .query(Long.class)
                            .single();

                    jdbc.sql("""
                            INSERT INTO dbo.fee_ledger_allocations (ledger_txn_id, obligation_id, allocated_amount)
                            VALUES (?, ?, ?)
                            """)
                            .params(txnId, obligationId, amount)
                            .update();

                    jdbc.sql("""
                            UPDATE dbo.fee_student_accounts
                            SET current_balance = ?, last_activity_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(newBal, accountId)
                            .update();

                    DistrictSettings settings = feeLedger.loadSettings(ds);
                    if ("modified_accrual".equals(settings.glAccountingBasis())) {
                        postBridgeGlPair(
                                jdbc, txnId, student.schoolId(), assignment.schoolYearId(), cat.fundCode(),
                                arGlForFund(settings, cat.fundCode()), cat.glRevenue(), amount, description);
                    }
                    return new FeeAssessOutcome(obligationId, DigitalFormModels.FEE_SYNC_POSTED);
                }));
    }

    private static void postBridgeGlPair(
            JdbcClient jdbc,
            long txnId,
            long schoolId,
            long schoolYearId,
            String fundCode,
            String debitAccount,
            String creditAccount,
            BigDecimal amount,
            String description) {
        String eem = jdbc.sql("SELECT state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .filter(s -> !s.isBlank())
                .orElse("00000");
        Date postDt = Date.valueOf(LocalDate.now(ZoneOffset.UTC));
        String desc = truncateOrNull(description, 200);
        jdbc.sql("""
                INSERT INTO dbo.fee_gl_journal_lines (
                    ledger_txn_id, school_id, school_year_id, posting_date, fund_code,
                    function_code, object_code, school_eem_code, gl_account_string,
                    debit_amount, credit_amount, line_description
                ) VALUES (?, ?, ?, ?, ?, N'0110', N'0199', ?, ?, ?, 0.00, ?)
                """)
                .params(txnId, schoolId, schoolYearId, postDt, fundCode, eem, debitAccount, amount, desc)
                .update();
        jdbc.sql("""
                INSERT INTO dbo.fee_gl_journal_lines (
                    ledger_txn_id, school_id, school_year_id, posting_date, fund_code,
                    function_code, object_code, school_eem_code, gl_account_string,
                    debit_amount, credit_amount, line_description
                ) VALUES (?, ?, ?, ?, ?, N'0110', N'0199', ?, ?, 0.00, ?, ?)
                """)
                .params(txnId, schoolId, schoolYearId, postDt, fundCode, eem, creditAccount, amount, desc)
                .update();
    }

    private static String arGlForFund(DistrictSettings settings, String fundCode) {
        if ("29".equals(fundCode)) {
            return (settings.defaultArGlFund29() != null && !settings.defaultArGlFund29().isBlank())
                    ? settings.defaultArGlFund29() : "29-0121-0000-000-0000-00000";
        }
        return (settings.defaultArGlFund11() != null && !settings.defaultArGlFund11().isBlank())
                ? settings.defaultArGlFund11() : "11-0121-0000-000-0000-00000";
    }

    // ---- Signing Eligibility & Response Validation -----------------------------------------------------

    private static String evaluateSigningBlockReason(
            JdbcClient jdbc,
            AccessDecision decision,
            FormAssignment assignment,
            FormTemplate template,
            boolean alreadySigned) {
        if (alreadySigned) {
            return "You have already submitted a signature for this form.";
        }
        if (!assignment.isPublished()) {
            return "This form is no longer open for signatures.";
        }
        if (decision.viewerRole() == ViewerRole.GUARDIAN) {
            if (decision.guardianId() == null) {
                return "Guardian account is not linked to this student.";
            }
            record LinkFlags(Boolean educationalRights, String flagsJson) {}
            Optional<LinkFlags> linkOpt = jdbc.sql("""
                            SELECT TOP (1) educational_rights, flags_json
                            FROM dbo.student_guardians
                            WHERE student_id = ?
                              AND guardian_id = ?
                              AND ended_at IS NULL
                            ORDER BY id DESC
                            """)
                    .params(decision.studentId(), decision.guardianId())
                    .query((rs, n) -> {
                        boolean rightsKnown = rs.getObject("educational_rights") != null;
                        boolean rightsVal = rs.getBoolean("educational_rights");
                        return new LinkFlags(rightsKnown ? rightsVal : null, rs.getString("flags_json"));
                    })
                    .optional();
            if (linkOpt.isEmpty()) {
                return "No active guardian link exists for this student.";
            }
            LinkFlags link = linkOpt.get();
            if (Boolean.FALSE.equals(link.educationalRights())
                    || GuardianPortalFlags.hasCustodyOrReleaseBlock(link.flagsJson())) {
                return "Signing is restricted due to custody or no-contact settings on this guardian link.";
            }
            boolean portalAllowsFamily = "family".equals(assignment.portalTargets()) || "both".equals(assignment.portalTargets());
            boolean audienceAllowsGuardian = "guardian".equals(template.signerAudience()) || "both".equals(template.signerAudience());
            if (!portalAllowsFamily || !audienceAllowsGuardian) {
                return "This form requires a student signature rather than a guardian signature.";
            }
            return null;
        }
        if (decision.viewerRole() == ViewerRole.STUDENT) {
            if (decision.adultStudent()) {
                return null;
            }
            boolean portalAllowsStudent = "student".equals(assignment.portalTargets()) || "both".equals(assignment.portalTargets());
            boolean audienceAllowsStudent = "student".equals(template.signerAudience()) || "both".equals(template.signerAudience());
            if (!portalAllowsStudent || !audienceAllowsStudent) {
                return "This form requires a parent or guardian signature.";
            }
            return null;
        }
        return "Not authorized to sign this form.";
    }

    private static Map<String, Object> validateResponses(
            List<FormFieldDefinition> fields, Map<String, Object> submitted) {
        Map<String, Object> input = submitted == null ? Map.of() : submitted;
        Map<String, Object> cleaned = new TreeMap<>();

        for (FormFieldDefinition field : fields) {
            Object raw = input.get(field.key());
            switch (field.type()) {
                case "checkbox", "attestation" -> {
                    boolean checked = parseBooleanValue(raw);
                    if (field.required() && !checked) {
                        throw new IllegalArgumentException(
                                "Required confirmation field '" + field.key() + "' must be checked.");
                    }
                    cleaned.put(field.key(), checked);
                }
                case "yes_no" -> {
                    String yn = parseYesNoValue(raw);
                    if (field.required() && yn == null) {
                        throw new IllegalArgumentException(
                                "Required yes/no field '" + field.key() + "' must be answered.");
                    }
                    if (yn != null) {
                        cleaned.put(field.key(), yn);
                    }
                }
                case "date" -> {
                    String val = cleanStringValue(raw);
                    if (val == null) {
                        if (field.required()) {
                            throw new IllegalArgumentException("Required date field '" + field.key() + "' is missing.");
                        }
                    } else {
                        try {
                            LocalDate parsed = LocalDate.parse(val);
                            cleaned.put(field.key(), parsed.toString());
                        } catch (DateTimeParseException e) {
                            throw new IllegalArgumentException(
                                    "Date field '" + field.key() + "' must use ISO format YYYY-MM-DD.");
                        }
                    }
                }
                case "select" -> {
                    String val = cleanStringValue(raw);
                    if (val == null) {
                        if (field.required()) {
                            throw new IllegalArgumentException(
                                    "Required selection field '" + field.key() + "' must be chosen.");
                        }
                    } else {
                        if (!field.options().contains(val)) {
                            throw new IllegalArgumentException(
                                    "Invalid option '" + val + "' for field '" + field.key() + "'.");
                        }
                        cleaned.put(field.key(), val);
                    }
                }
                case "text", "emergency_contact" -> {
                    String val = cleanStringValue(raw);
                    if (val == null) {
                        if (field.required()) {
                            throw new IllegalArgumentException("Required field '" + field.key() + "' is missing.");
                        }
                    } else {
                        if (val.length() > 1000) {
                            throw new IllegalArgumentException(
                                    "Field '" + field.key() + "' must be at most 1000 characters.");
                        }
                        cleaned.put(field.key(), val);
                    }
                }
                default -> throw new IllegalArgumentException("Unsupported field type: " + field.type());
            }
        }
        return cleaned;
    }

    private static String buildCanonicalSnapshotJson(
            FormAssignment assignment,
            FormTemplate template,
            StudentSnapshot student,
            String signerRole,
            long signerUserId,
            Long guardianId,
            String signedName,
            String signedLanguage,
            String signerIp,
            Instant signedAt,
            Map<String, Object> validatedResponses) {
        LocalizedFormCopy copy = template.localizedCopy(signedLanguage);

        List<Map<String, Object>> frozenFields = new ArrayList<>();
        for (FormFieldDefinition f : template.fields()) {
            Map<String, Object> fMap = new TreeMap<>();
            fMap.put("key", f.key());
            fMap.put("label", copy.fieldLabels().getOrDefault(f.key(), f.key()));
            fMap.put("required", f.required());
            fMap.put("type", f.type());
            if (!f.options().isEmpty()) {
                fMap.put("options", f.options());
            }
            frozenFields.add(fMap);
        }

        Map<String, Object> snapshot = new TreeMap<>();
        snapshot.put("assignmentId", assignment.id());
        snapshot.put("assignmentTitle", assignment.title());
        snapshot.put("category", template.category());
        snapshot.put("fields", frozenFields);
        snapshot.put("guardianId", guardianId);
        snapshot.put("localizedBody", copy.body() == null ? "" : copy.body());
        snapshot.put("localizedTitle", copy.title() == null ? assignment.title() : copy.title());
        snapshot.put("responses", new TreeMap<>(validatedResponses));
        snapshot.put("schoolId", student.schoolId());
        snapshot.put("schoolName", student.schoolName());
        snapshot.put("signedAtUtc", signedAt.truncatedTo(ChronoUnit.MILLIS).toString());
        snapshot.put("signedLanguage", signedLanguage);
        snapshot.put("signedName", signedName);
        snapshot.put("signerIp", signerIp == null ? "" : signerIp);
        snapshot.put("signerRole", signerRole);
        snapshot.put("signerUserId", signerUserId);
        snapshot.put("studentDisplayName", student.displayName());
        snapshot.put("studentId", student.id());
        snapshot.put("studentSisId", student.sisId());
        snapshot.put("templateId", template.id());
        snapshot.put("templateKey", template.templateKey());
        snapshot.put("templateVersion", assignment.templateVersion());

        return JSON.writeValueAsString(snapshot);
    }

    // ---- Internal Queries & Mapping --------------------------------------------------------------------

    private static final String SUBMISSION_SELECT_SQL = """
            SELECT sub.id, sub.assignment_id, a.title AS assignment_title,
                   a.template_id, t.template_key, t.category, a.template_version,
                   sub.student_id, s.sis_id AS student_sis_id,
                   COALESCE(NULLIF(s.preferred_first_name, N''), s.first_name) COLLATE DATABASE_DEFAULT
                       + N' ' + s.last_name COLLATE DATABASE_DEFAULT AS student_display_name,
                   sch.name AS school_name,
                   sub.signer_role, sub.signer_user_id, sub.guardian_id,
                   sub.signed_name, sub.signed_language, sub.signer_ip, sub.signer_user_agent,
                   sub.signed_at, sub.responses_json, sub.signed_snapshot_json,
                   sub.content_sha256, sub.fee_obligation_id
            FROM dbo.digital_form_submissions AS sub
            JOIN dbo.digital_form_assignments AS a ON a.id = sub.assignment_id
            JOIN dbo.digital_form_templates AS t ON t.id = a.template_id
            JOIN dbo.students AS s ON s.id = sub.student_id
            JOIN dbo.schools AS sch ON sch.id = s.school_id
            """;

    private record StudentSnapshot(
            long id,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String gradeLevel,
            long schoolId,
            String schoolName) {

        String displayName() {
            String given = preferredFirstName != null && !preferredFirstName.isBlank()
                    ? preferredFirstName
                    : firstName;
            return given + " " + lastName;
        }
    }

    private record FeePill(String status, Long obligationId) {}

    private static Optional<StudentSnapshot> loadStudentSnapshot(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT TOP (1) s.id, s.sis_id, s.first_name, s.last_name, s.preferred_first_name,
                               COALESCE(e.grade_level COLLATE DATABASE_DEFAULT, s.grade_level COLLATE DATABASE_DEFAULT) AS grade_level,
                               COALESCE(e.school_id, s.school_id) AS school_id,
                               sch.name AS school_name
                        FROM dbo.students AS s
                        LEFT JOIN dbo.enrollments AS e
                            ON e.student_id = s.id
                           AND e.end_date IS NULL
                           AND (e.is_primary = 1 OR e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program')
                        JOIN dbo.schools AS sch ON sch.id = COALESCE(e.school_id, s.school_id)
                        WHERE s.id = ?
                        ORDER BY CASE WHEN e.is_primary = 1 THEN 0 ELSE 1 END, e.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> new StudentSnapshot(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name")))
                .optional();
    }

    private static Optional<FormSubmission> loadSubmissionById(
            JdbcClient jdbc, long submissionId, String feeSyncStatus) {
        return jdbc.sql(SUBMISSION_SELECT_SQL + " WHERE sub.id = ?")
                .param(submissionId)
                .query((rs, n) -> mapSubmission(rs, feeSyncStatus))
                .optional();
    }

    private static Optional<FormSubmission> loadSubmissionByTuple(
            JdbcClient jdbc, long assignmentId, long studentId, String signerRole) {
        return jdbc.sql(SUBMISSION_SELECT_SQL
                        + " WHERE sub.assignment_id = ? AND sub.student_id = ? AND sub.signer_role COLLATE DATABASE_DEFAULT = ?")
                .params(assignmentId, studentId, signerRole)
                .query((rs, n) -> mapSubmission(rs, DigitalFormModels.FEE_SYNC_NOT_APPLICABLE))
                .optional();
    }

    private static FormSubmission mapSubmission(ResultSet rs, String feeSyncStatus) throws SQLException {
        long id = rs.getLong("id");
        long assignmentId = rs.getLong("assignment_id");
        String assignmentTitle = rs.getString("assignment_title");
        long templateId = rs.getLong("template_id");
        String templateKey = rs.getString("template_key");
        String category = rs.getString("category");
        int templateVersion = rs.getInt("template_version");
        long studentId = rs.getLong("student_id");
        String studentSisId = rs.getString("student_sis_id");
        String studentDisplayName = rs.getString("student_display_name");
        String schoolName = rs.getString("school_name");
        String signerRole = rs.getString("signer_role");
        long signerUserId = rs.getLong("signer_user_id");

        long guardianRaw = rs.getLong("guardian_id");
        boolean guardianNull = rs.wasNull();
        String signedName = rs.getString("signed_name");
        String signedLanguage = rs.getString("signed_language");
        String signerIp = rs.getString("signer_ip");
        String signerUserAgent = rs.getString("signer_user_agent");
        Instant signedAt = DigitalFormTemplateService.readUtcInstant(rs, "signed_at");
        String responsesJson = rs.getString("responses_json");
        String signedSnapshotJson = rs.getString("signed_snapshot_json");
        String contentSha256 = rs.getString("content_sha256");

        long feeObRaw = rs.getLong("fee_obligation_id");
        boolean feeObNull = rs.wasNull();

        Map<String, Object> responses = (responsesJson == null || responsesJson.isBlank())
                ? Map.of()
                : JSON.readValue(responsesJson, MAP_TYPE);

        return new FormSubmission(
                id,
                assignmentId,
                assignmentTitle,
                templateId,
                templateKey,
                category,
                templateVersion,
                studentId,
                studentSisId,
                studentDisplayName,
                schoolName,
                signerRole,
                signerUserId,
                guardianNull ? null : guardianRaw,
                signedName,
                signedLanguage,
                signerIp,
                signerUserAgent,
                signedAt,
                responses,
                responsesJson,
                signedSnapshotJson,
                contentSha256,
                feeObNull ? null : feeObRaw,
                feeSyncStatus);
    }

    private static String resolvePreferredLanguage(
            JdbcClient jdbc, AccessDecision decision, String requestedLanguage) {
        if (requestedLanguage != null && !requestedLanguage.isBlank()) {
            return DigitalFormModels.normalizeLanguage(requestedLanguage);
        }
        if (decision.guardianId() != null) {
            String pref = jdbc.sql("SELECT preferred_language FROM dbo.guardians WHERE id = ?")
                    .param(decision.guardianId())
                    .query(String.class)
                    .optional()
                    .orElse(null);
            if (pref != null && !pref.isBlank()) {
                return DigitalFormModels.normalizeLanguage(pref);
            }
        }
        return "en";
    }

    private static FeePill resolveNeutralFeePill(
            JdbcClient jdbc, FormAssignment assignment, long studentId, FormSubmission existing) {
        if (assignment.feeCatalogId() == null) {
            return new FeePill(DigitalFormModels.FEE_STATUS_NOT_APPLICABLE, null);
        }
        String idemKey = idempotencyKeyForFormFee(assignment.id(), studentId);
        record ObRow(long id, BigDecimal remainingBalance) {}
        Optional<ObRow> obOpt = jdbc.sql("""
                        SELECT id, remaining_balance
                        FROM dbo.fee_student_obligations
                        WHERE idempotency_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .param(idemKey)
                .query((rs, n) -> new ObRow(rs.getLong("id"), rs.getBigDecimal("remaining_balance")))
                .optional();
        if (obOpt.isPresent()) {
            ObRow ob = obOpt.get();
            boolean cleared = ob.remainingBalance() != null && ob.remainingBalance().signum() <= 0;
            return new FeePill(
                    cleared ? DigitalFormModels.FEE_STATUS_PAID : DigitalFormModels.FEE_STATUS_OPEN,
                    ob.id());
        }
        return new FeePill(
                DigitalFormModels.FEE_STATUS_OPEN,
                existing != null ? existing.feeObligationId() : null);
    }

    private static SecurityException accessDeniedException(AccessDecision decision) {
        if (decision.status() == AccessStatus.AGE_18_CONSENT_REQUIRED) {
            return new SecurityException(
                    "FERPA Age-18 transfer of rights: adult student must sign directly unless an active FERPA waiver exists.");
        }
        return new SecurityException("Not authorized to access or sign forms for student " + decision.studentId() + ".");
    }

    private static boolean parseBooleanValue(Object raw) {
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        String s = raw.toString().trim().toLowerCase(Locale.ROOT);
        return "true".equals(s) || "1".equals(s) || "yes".equals(s) || "on".equals(s);
    }

    private static String parseYesNoValue(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Boolean b) {
            return b ? "yes" : "no";
        }
        String s = raw.toString().trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            return null;
        }
        if ("yes".equals(s) || "true".equals(s) || "1".equals(s)) {
            return "yes";
        }
        if ("no".equals(s) || "false".equals(s) || "0".equals(s)) {
            return "no";
        }
        throw new IllegalArgumentException("Expected 'yes' or 'no' value, got: " + raw);
    }

    private static String cleanStringValue(Object raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.toString().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncateOrNull(String raw, int max) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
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

    private static <T> T runAudited(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds))
                    .execute(status -> runAudited(ds, actorUserId, work));
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited digital form submission write failed.", e);
        }
    }
}
