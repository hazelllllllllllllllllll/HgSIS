package org.hydrogen.domain.sped.intake;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.ai.AiAssistantService;
import org.hydrogen.domain.ai.AiAvailability;
import org.hydrogen.domain.ai.AiDistrictSettings;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedAccommodationCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.AddExtendedGoalCommand;
import org.hydrogen.domain.sped.SpecialProgramsModels.UpdatePlanSectionsCommand;
import org.hydrogen.domain.sped.SpedAccessDecision;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedAccessService.ComplianceScope;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.domain.sped.SupportPlanService;
import org.hydrogen.domain.sped.SupportPlanService.AddPlanServiceLogCommand;
import org.hydrogen.domain.sped.SupportPlanService.CreateSupportPlanCommand;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.CommitTransferDraftCommand;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.CommitTransferDraftResult;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ConfidenceSummary;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ExtractedDocument;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.IntakeAiPosture;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParseDraftRequest;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParsedAccommodation;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParsedGoal;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.ParsedService;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.SourceQuote;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.TransferIepDraft;
import org.hydrogen.domain.sped.intake.TransferIepDraftModels.TransferIepDraftPayload;
import org.hydrogen.spi.AiProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strictly human-reviewed Transfer IEP intake parser and commit workflow ({@code T2-09}, {@code V093}).
 *
 * <p><strong>Hard Never-Auto-Commit Gate:</strong>
 * <ul>
 *   <li>{@link #parseAndSaveDraft} writes ONLY to {@code dbo.transfer_iep_intake_drafts} with
 *       {@code review_status = N'pending_review'} and {@code committed_support_plan_id = NULL}. It NEVER
 *       touches {@code dbo.support_plans}, {@code dbo.plan_goals}, {@code dbo.plan_accommodations},
 *       {@code dbo.plan_service_minutes}, or Tier 3 {@code dbo.plan_clinical_notes}.</li>
 *   <li>Only explicit {@link #commitDraft} by an authorized Tier 2+ SPED user with
 *       {@code staffAttested == true} creates a {@code transferred_in} draft plan (plus reviewed goals,
 *       accommodations, and service minutes) through {@link SupportPlanService} inside
 *       {@link ActorContextConnection}, and marks the staging row {@code committed_draft}.</li>
 *   <li>Tier 1 teachers ({@code ACCOMMODATIONS_ONLY}) and roles lacking {@code sped.transfer_intake}
 *       receive {@link SpedAccessDeniedException} (HTTP 403).</li>
 *   <li>When an optional {@link AiProvider} is installed AND both the provider
 *       ({@code ZdrStatus.VERIFIED && mayReceiveStudentData()}) and district settings
 *       ({@code enabled = 1, zdr_status = 'verified_none'}) confirm Zero Data Retention, structured
 *       extraction is requested from the provider and logged in {@code dbo.ai_usage_ledger} under
 *       {@code feature = N'iep_intake'}. Whenever AI is omitted, disabled, or ZDR-unverified, parsing
 *       falls back cleanly to deterministic heading/regex extraction with zero network egress.</li>
 * </ul>
 */
public class TransferIepParserService {

    private static final Logger log = LoggerFactory.getLogger(TransferIepParserService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int DRAFT_LOCK_SECONDS = 10;

    private static final Set<String> VALID_REVIEW_STATUSES = Set.of(
            TransferIepDraftModels.STATUS_PENDING_REVIEW,
            TransferIepDraftModels.STATUS_COMMITTED_DRAFT,
            TransferIepDraftModels.STATUS_DISCARDED);

    private static final String AI_SYSTEM_PROMPT = """
            You are a Special Education intake extraction assistant for a K-12 Student Information System.
            Extract structured fields strictly from the provided incoming transfer IEP text.
            Never fabricate information not supported by the document text. Return ONLY a single valid JSON object
            matching this exact schema (no markdown, no prose):
            {
              "planType": "iep" | "plan_504",
              "primaryDisabilityCode": "SLD|SLI|OHI|ASD|EI|CI|HI|VI|PI|TBI|ECDD|SXI|DB|null",
              "effectiveOn": "YYYY-MM-DD or null",
              "annualReviewDueOn": "YYYY-MM-DD or null",
              "reevalDueOn": "YYYY-MM-DD or null",
              "lreCode": "GEN_ED_80_PLUS|GEN_ED_40_79|GEN_ED_UNDER_40|SEPARATE_SCHOOL|null",
              "lreGenEdPct": 85.00,
              "plaafpSummary": "string or null",
              "plaafpAcademic": "string or null",
              "plaafpFunctional": "string or null",
              "goals": [
                {"domain": "Reading", "goalText": "...", "baseline": "...", "targetCriteria": "...",
                 "targetDate": "YYYY-MM-DD or null", "sourceQuote": "...", "confidence": 0.90}
              ],
              "accommodations": [
                {"category": "instructional|testing|behavioral|assistive_tech|environmental",
                 "description": "...", "appliesToHostSchools": true,
                 "accommodationScope": "classroom|district_assessment|state_assessment|all",
                 "sourceQuote": "...", "confidence": 0.90}
              ],
              "services": [
                {"serviceType": "...", "providerRole": "...", "minutesPerPeriod": 45.00,
                 "frequencyUnit": "week|month|grading_period", "setting": "...",
                 "sourceQuote": "...", "confidence": 0.85}
              ],
              "sourceQuotes": [
                {"field": "primaryDisabilityCode", "quote": "...", "confidence": 0.92}
              ],
              "confidenceByField": {
                "primaryDisabilityCode": 0.92,
                "dates": 0.88,
                "lre": 0.85,
                "plaafp": 0.85,
                "goals": 0.88,
                "accommodations": 0.90,
                "services": 0.86
              }
            }
            """;

    private static final DateTimeFormatter FLEX_MDY_SLASH =
            new DateTimeFormatterBuilder().appendPattern("M/d/yyyy").toFormatter(Locale.US);
    private static final DateTimeFormatter FLEX_MDY_DASH =
            new DateTimeFormatterBuilder().appendPattern("M-d-yyyy").toFormatter(Locale.US);
    private static final DateTimeFormatter FLEX_MONTH_NAME =
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMMM d, yyyy").toFormatter(Locale.US);
    private static final DateTimeFormatter FLEX_MONTH_ABBR =
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("MMM d, yyyy").toFormatter(Locale.US);

    private static final Pattern DATE_VALUE_PATTERN = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2}|\\d{1,2}[/-]\\d{1,2}[/-]\\d{4}|"
                    + "(?:January|February|March|April|May|June|July|August|September|October|November|December|"
                    + "Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\\.?\\s+\\d{1,2},?\\s+\\d{4})",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PCT_PATTERN = Pattern.compile("(\\d{1,3}(?:\\.\\d{1,2})?)\\s*%");
    private static final Pattern SERVICE_MINUTES_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d{1,2})?)\\s*(?:minutes?|mins?)\\s*(?:per|/|each)?\\s*(week|weekly|month|monthly|grading\\s*period|quarter|day|daily)?",
            Pattern.CASE_INSENSITIVE);

    private final SpedAccessService accessService;
    private final SupportPlanService supportPlanService;
    private final TransferIepTextExtractor textExtractor;
    private final AiAssistantService aiAssistantService;
    private final Supplier<List<AiProvider>> providerSupplier;
    private final AppLockService appLockService;

    public TransferIepParserService(
            SpedAccessService accessService,
            SupportPlanService supportPlanService) {
        this(accessService, supportPlanService, new TransferIepTextExtractor(), null, List::of, null);
    }

    public TransferIepParserService(
            SpedAccessService accessService,
            SupportPlanService supportPlanService,
            TransferIepTextExtractor textExtractor,
            AiAssistantService aiAssistantService,
            Supplier<List<AiProvider>> providerSupplier,
            AppLockService appLockService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.supportPlanService = Objects.requireNonNull(supportPlanService, "supportPlanService");
        this.textExtractor = Objects.requireNonNull(textExtractor, "textExtractor");
        this.aiAssistantService = aiAssistantService;
        this.providerSupplier = providerSupplier == null ? List::of : providerSupplier;
        this.appLockService = appLockService;
    }

    // ---- Authorization & AI Posture --------------------------------------------------------------------

    /** Checks whether {@code actorUserId} may open the Transfer IEP Intake workspace (Tier 2+ SPED only). */
    public boolean canAccessIntakeDesk(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        ComplianceScope permScope = accessService.resolveComplianceScope(
                ds, actorUserId, TransferIepDraftModels.PERM_TRANSFER_INTAKE);
        if (!permScope.hasAccess()) {
            return false;
        }
        return accessService.canViewSpedDesk(ds, actorUserId)
                && (accessService.hasPermission(ds, actorUserId, SpedAccessService.PERM_VIEW_PLANS)
                        || accessService.hasPermission(ds, actorUserId, SpedAccessService.PERM_MANAGE_IEP)
                        || accessService.hasPermission(ds, actorUserId, SpedAccessService.PERM_RESTRICTED));
    }

    /** Requires Transfer IEP Intake desk permission (Tier 2+ SPED); throws 403 otherwise. */
    public void requireIntakeDeskAccess(DataSource ds, long actorUserId) {
        if (!canAccessIntakeDesk(ds, actorUserId)) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks " + TransferIepDraftModels.PERM_TRANSFER_INTAKE
                            + " and Tier 2+ Special Education access.");
        }
    }

    /** Evaluates current AI ZDR posture without executing any outbound provider call. */
    public IntakeAiPosture evaluateAiPosture(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        Optional<AiProvider> providerOpt = resolveProvider(ds);
        if (aiAssistantService != null) {
            AiAvailability avail = aiAssistantService.availability(ds);
            boolean providerMatchesZdr = providerOpt.isPresent()
                    && providerOpt.get().zdrStatus() == AiProvider.ZdrStatus.VERIFIED
                    && providerOpt.get().mayReceiveStudentData();
            boolean active = avail.available() && providerMatchesZdr;
            return new IntakeAiPosture(
                    active,
                    avail.providerPresent() || providerOpt.isPresent(),
                    providerOpt.map(AiProvider::providerId).orElse(avail.detectedProviderId()),
                    avail.providerZdrVerified() && providerMatchesZdr,
                    avail.districtEnabled(),
                    avail.districtZdrVerified(),
                    active ? TransferIepDraftModels.MODE_AI_ZDR : TransferIepDraftModels.MODE_DETERMINISTIC,
                    active
                            ? "ZDR-verified AI drafting enabled (" + providerOpt.get().providerId()
                                    + "). Output always requires staff review before creating a support plan."
                            : "Deterministic local parser active (" + avail.reason() + "). Zero data leaves this server.");
        }

        // Direct check against dbo.ai_district_settings when AiAssistantService bean is not wired.
        DistrictAiRow settings = loadDistrictAiSettings(JdbcClient.create(ds));
        if (providerOpt.isEmpty()) {
            return new IntakeAiPosture(
                    false,
                    false,
                    null,
                    false,
                    settings.enabled(),
                    settings.zdrVerifiedNone(),
                    TransferIepDraftModels.MODE_DETERMINISTIC,
                    "Deterministic local parser active (no AI provider JAR installed). Zero data leaves this server.");
        }
        AiProvider provider = providerOpt.get();
        boolean providerZdr = provider.zdrStatus() == AiProvider.ZdrStatus.VERIFIED && provider.mayReceiveStudentData();
        boolean active = providerZdr && settings.enabled() && settings.zdrVerifiedNone();
        String summary;
        if (active) {
            summary = "ZDR-verified AI drafting enabled (" + provider.providerId()
                    + "). Output always requires staff review before creating a support plan.";
        } else if (!providerZdr) {
            summary = "Deterministic local parser active (AI provider Zero Data Retention is not verified).";
        } else if (!settings.zdrVerifiedNone()) {
            summary = "Deterministic local parser active (district Zero Data Retention status is not verified_none).";
        } else {
            summary = "Deterministic local parser active (district AI drafting is disabled).";
        }
        return new IntakeAiPosture(
                active,
                true,
                provider.providerId(),
                providerZdr,
                settings.enabled(),
                settings.zdrVerifiedNone(),
                active ? TransferIepDraftModels.MODE_AI_ZDR : TransferIepDraftModels.MODE_DETERMINISTIC,
                summary);
    }

    // ---- Parse Into Staging Draft (HARD NEVER-AUTO-COMMIT GATE) ----------------------------------------

    /**
     * Extracts text from an uploaded PDF or pasted transfer IEP text, parses structured draft fields via
     * ZDR-verified AI or deterministic fallback, and saves ONLY a {@code pending_review} row in
     * {@code dbo.transfer_iep_intake_drafts}.
     *
     * <p><strong>Invariant:</strong> This method NEVER inserts into or updates {@code dbo.support_plans}
     * or {@code dbo.plan_clinical_notes}.
     */
    public TransferIepDraft parseAndSaveDraft(DataSource ds, long actorUserId, ParseDraftRequest request) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(request, "request");
        if (request.studentId() <= 0) {
            throw new SpedValidationException("Select a student before parsing a transfer IEP.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = resolveAndVerifyStudentSchool(jdbc, request.studentId(), request.schoolId());
        requireStudentIntakeAccess(ds, actorUserId, request.studentId(), schoolId);

        ExtractedDocument extracted;
        if (request.pdfBytes() != null && request.pdfBytes().length > 0) {
            extracted = textExtractor.extractFromPdf(request.sourceFilename(), request.pdfBytes());
        } else if (request.pastedText() != null && !request.pastedText().isBlank()) {
            extracted = textExtractor.extractFromPastedText(request.sourceFilename(), request.pastedText());
        } else {
            throw new SpedValidationException("Upload a PDF file or paste transfer IEP text to parse.");
        }

        ParsedOutcome outcome = parseDocumentText(ds, jdbc, actorUserId, extracted.fullText());
        String payloadJson = JSON.writeValueAsString(outcome.payload());
        String confidenceJson = JSON.writeValueAsString(outcome.confidence());

        long draftId;
        try {
            draftId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.transfer_iep_intake_drafts (
                            student_id, school_id, source_filename, source_sha256,
                            extracted_text_excerpt, draft_payload_json, confidence_json,
                            review_status, committed_support_plan_id, uploaded_by_user_id,
                            reviewed_by_user_id, reviewed_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, N'pending_review', NULL, ?, NULL, NULL);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)) {
                    ps.setLong(1, request.studentId());
                    ps.setLong(2, schoolId);
                    ps.setString(3, extracted.sourceFilename());
                    ps.setString(4, extracted.sourceSha256());
                    ps.setString(5, extracted.excerpt());
                    ps.setString(6, payloadJson);
                    ps.setString(7, confidenceJson);
                    ps.setLong(8, actorUserId);
                    boolean hasResult = ps.execute();
                    while (!hasResult) {
                        if (ps.getUpdateCount() == -1) {
                            throw new IllegalStateException("Insert into transfer_iep_intake_drafts returned no key");
                        }
                        hasResult = ps.getMoreResults();
                    }
                    try (ResultSet rs = ps.getResultSet()) {
                        if (!rs.next()) {
                            throw new IllegalStateException("Insert into transfer_iep_intake_drafts returned empty key");
                        }
                        return rs.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to store transfer IEP intake draft", e);
        }

        return getDraft(ds, actorUserId, draftId);
    }

    // ---- List & Read Staging Drafts --------------------------------------------------------------------

    /** Lists transfer IEP intake drafts permitted for {@code actorUserId}, optionally filtered by status. */
    public List<TransferIepDraft> listDrafts(DataSource ds, long actorUserId, String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        requireIntakeDeskAccess(ds, actorUserId);

        String cleanStatus = null;
        if (statusFilter != null && !statusFilter.isBlank() && !"all".equalsIgnoreCase(statusFilter.trim())) {
            String candidate = statusFilter.trim().toLowerCase(Locale.ROOT);
            if (VALID_REVIEW_STATUSES.contains(candidate)) {
                cleanStatus = candidate;
            }
        }

        ComplianceScope scope = accessService.resolveComplianceScope(
                ds, actorUserId, TransferIepDraftModels.PERM_TRANSFER_INTAKE);
        List<Long> scopedSchools = loadTransferIntakeSchoolIds(JdbcClient.create(ds), actorUserId);

        StringBuilder sql = new StringBuilder("""
                SELECT d.id, d.student_id, st.sis_id, st.first_name, st.last_name,
                       d.school_id, sc.name AS school_name,
                       d.source_filename, d.source_sha256, d.extracted_text_excerpt,
                       d.draft_payload_json, d.confidence_json, d.review_status,
                       d.committed_support_plan_id, d.uploaded_by_user_id,
                       up.display_name AS uploaded_by_name,
                       d.reviewed_by_user_id, rev.display_name AS reviewed_by_name,
                       d.reviewed_at, d.created_at
                FROM dbo.transfer_iep_intake_drafts d
                JOIN dbo.students st ON st.id = d.student_id
                JOIN dbo.schools sc ON sc.id = d.school_id
                JOIN dbo.users up ON up.id = d.uploaded_by_user_id
                LEFT JOIN dbo.users rev ON rev.id = d.reviewed_by_user_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (cleanStatus != null) {
            sql.append(" AND d.review_status COLLATE DATABASE_DEFAULT = ?");
            params.add(cleanStatus);
        }
        if (!scope.districtWide()) {
            if (!scope.schoolIds().isEmpty()) {
                appendSchoolInClause(sql, params, scope.schoolIds());
            } else if (!scopedSchools.isEmpty()) {
                appendSchoolInClause(sql, params, scopedSchools);
            }
        }
        sql.append("""
                 ORDER BY CASE d.review_status COLLATE DATABASE_DEFAULT
                              WHEN N'pending_review' THEN 0
                              WHEN N'committed_draft' THEN 1
                              ELSE 2
                          END,
                          d.created_at DESC,
                          d.id DESC
                """);

        List<TransferIepDraft> rows = JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(TransferIepParserService::mapDraftRow)
                .list();

        List<TransferIepDraft> visible = new ArrayList<>(rows.size());
        for (TransferIepDraft draft : rows) {
            if (hasStudentIntakeAccess(ds, actorUserId, draft.studentId(), draft.schoolId())) {
                visible.add(draft);
            }
        }
        return List.copyOf(visible);
    }

    /** Loads one staging draft if {@code actorUserId} holds {@code sped.transfer_intake} + Tier 2+ SPED access. */
    public TransferIepDraft getDraft(DataSource ds, long actorUserId, long draftId) {
        Objects.requireNonNull(ds, "ds");
        requireIntakeDeskAccess(ds, actorUserId);
        if (draftId <= 0) {
            throw new SpedNotFoundException("Transfer IEP draft " + draftId + " not found");
        }
        TransferIepDraft draft = loadDraftById(JdbcClient.create(ds), draftId)
                .orElseThrow(() -> new SpedNotFoundException("Transfer IEP draft " + draftId + " not found"));
        requireStudentIntakeAccess(ds, actorUserId, draft.studentId(), draft.schoolId());
        return draft;
    }

    // ---- Explicit Human-Reviewed Commit (Requires staffAttested == true) -------------------------------

    /**
     * Commits a staff-reviewed and attested transfer IEP staging draft into a {@code transferred_in}
     * {@code dbo.support_plans} record (plus reviewed goals, accommodations, and related service minutes)
     * through {@link SupportPlanService}, and transitions the staging draft to {@code committed_draft}.
     *
     * <p>NEVER writes to Tier 3 {@code dbo.plan_clinical_notes} and NEVER activates a plan automatically.
     */
    public CommitTransferDraftResult commitDraft(
            DataSource ds, long actorUserId, CommitTransferDraftCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");

        if (!cmd.staffAttested()) {
            throw new SpedValidationException(
                    "Mandatory staff attestation is required before creating a transferred-in support plan draft.");
        }
        if (cmd.draftId() <= 0) {
            throw new SpedNotFoundException("Transfer IEP draft " + cmd.draftId() + " not found");
        }

        requireIntakeDeskAccess(ds, actorUserId);
        TransferIepDraft draft = loadDraftById(JdbcClient.create(ds), cmd.draftId())
                .orElseThrow(() -> new SpedNotFoundException("Transfer IEP draft " + cmd.draftId() + " not found"));
        requireStudentIntakeAccess(ds, actorUserId, draft.studentId(), draft.schoolId());

        String planType = normalizePlanType(cmd.planType());
        if (!accessService.canCreatePlan(ds, actorUserId, draft.studentId(), draft.schoolId(), planType)) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks permission to create a " + planType
                            + " support plan for student " + draft.studentId());
        }

        String lockKey = "sped:transfer_draft:" + draft.id();
        return withOptionalAppLock(ds, lockKey, () -> commitDraftLocked(ds, actorUserId, draft.id(), planType, cmd));
    }

    private CommitTransferDraftResult commitDraftLocked(
            DataSource ds,
            long actorUserId,
            long draftId,
            String planType,
            CommitTransferDraftCommand cmd) {
        JdbcClient jdbc = JdbcClient.create(ds);
        TransferIepDraft fresh = loadDraftById(jdbc, draftId)
                .orElseThrow(() -> new SpedNotFoundException("Transfer IEP draft " + draftId + " not found"));
        if (!fresh.isPendingReview()) {
            throw new SpedValidationException(
                    "Transfer IEP draft " + draftId + " has status '" + fresh.reviewStatus()
                            + "' and cannot be committed again.");
        }

        String disabilityCode = cleanMax(cmd.primaryDisabilityCode(), 20);
        String lreCode = cleanMax(cmd.lreCode(), 20);
        String plaafpAcademic = cleanMax(cmd.plaafpAcademic(), 8_000);
        String plaafpFunctional = cleanMax(cmd.plaafpFunctional(), 8_000);

        Map<String, Object> summaryMeta = new LinkedHashMap<>();
        summaryMeta.put("transferIntakeDraftId", fresh.id());
        summaryMeta.put("sourceFilename", fresh.sourceFilename());
        summaryMeta.put("sourceSha256", fresh.sourceSha256());
        summaryMeta.put("staffAttestedByUserId", actorUserId);
        if (plaafpAcademic != null) {
            summaryMeta.put("presentLevels", plaafpAcademic.length() > 500
                    ? plaafpAcademic.substring(0, 500)
                    : plaafpAcademic);
        }
        String summaryJson = JSON.writeValueAsString(summaryMeta);

        // Create strictly as status = 'transferred_in' (NEVER 'active').
        long planId = supportPlanService.createPlan(
                ds,
                actorUserId,
                new CreateSupportPlanCommand(
                        fresh.studentId(),
                        fresh.schoolId(),
                        planType,
                        "transferred_in",
                        cmd.effectiveOn(),
                        cmd.annualReviewDueOn(),
                        cmd.reevalDueOn(),
                        cmd.caseManagerUserId(),
                        disabilityCode,
                        lreCode,
                        summaryJson));

        // Populate structured PLAAFP / LRE % / disability sections via SupportPlanService.
        if (plaafpAcademic != null || plaafpFunctional != null || cmd.lreGenEdPct() != null
                || disabilityCode != null || lreCode != null) {
            supportPlanService.updatePlanSections(
                    ds,
                    actorUserId,
                    fresh.studentId(),
                    planId,
                    new UpdatePlanSectionsCommand(
                            null,
                            null,
                            null,
                            null,
                            disabilityCode,
                            null,
                            lreCode,
                            clampPctOrNull(cmd.lreGenEdPct()),
                            null,
                            null,
                            null,
                            plaafpAcademic,
                            plaafpFunctional,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null));
        }

        int goalsCreated = 0;
        for (int i = 0; i < cmd.goals().size(); i++) {
            ParsedGoal g = cmd.goals().get(i);
            if (g == null || g.goalText() == null || g.goalText().isBlank()) {
                continue;
            }
            String domain = (g.domain() == null || g.domain().isBlank()) ? "Academic" : cleanMax(g.domain(), 80);
            supportPlanService.addGoalWithDetails(
                    ds,
                    actorUserId,
                    fresh.studentId(),
                    new AddExtendedGoalCommand(
                            planId,
                            (short) (goalsCreated + 1),
                            domain,
                            cleanMax(g.goalText(), 2000),
                            cleanMax(g.baseline(), 1000),
                            cleanMax(g.targetCriteria(), 1000),
                            "not_started",
                            g.targetDate(),
                            null,
                            null,
                            null,
                            "each_grading_period",
                            null,
                            (goalsCreated + 1) * 10));
            goalsCreated++;
        }

        int accommodationsCreated = 0;
        for (int i = 0; i < cmd.accommodations().size(); i++) {
            ParsedAccommodation a = cmd.accommodations().get(i);
            if (a == null || a.description() == null || a.description().isBlank()) {
                continue;
            }
            String cat = normalizeAccommodationCategory(a.category());
            String scope = normalizeAccommodationScope(a.accommodationScope());
            supportPlanService.addAccommodationWithDetails(
                    ds,
                    actorUserId,
                    fresh.studentId(),
                    new AddExtendedAccommodationCommand(
                            planId,
                            cat,
                            cleanMax(a.description(), 1000),
                            a.appliesToHostSchools(),
                            (accommodationsCreated + 1) * 10,
                            scope,
                            null,
                            null,
                            false,
                            null));
            accommodationsCreated++;
        }

        int servicesCreated = 0;
        for (ParsedService s : cmd.services()) {
            if (s == null || s.serviceType() == null || s.serviceType().isBlank()) {
                continue;
            }
            BigDecimal mins = s.minutesPerPeriod() == null || s.minutesPerPeriod().compareTo(BigDecimal.ZERO) < 0
                    ? BigDecimal.ZERO
                    : s.minutesPerPeriod().setScale(2, RoundingMode.HALF_UP);
            String freq = normalizeFrequencyUnit(s.frequencyUnit());
            supportPlanService.addServiceLog(
                    ds,
                    actorUserId,
                    fresh.studentId(),
                    new AddPlanServiceLogCommand(
                            planId,
                            cleanMax(s.serviceType(), 100),
                            cleanMax(s.providerRole(), 100),
                            mins,
                            freq,
                            cleanMax(s.setting(), 100)));
            servicesCreated++;
        }

        TransferIepDraftPayload committedPayload = new TransferIepDraftPayload(
                planType,
                disabilityCode,
                cmd.effectiveOn(),
                cmd.annualReviewDueOn(),
                cmd.reevalDueOn(),
                lreCode,
                clampPctOrNull(cmd.lreGenEdPct()),
                fresh.payload().plaafpSummary(),
                plaafpAcademic,
                plaafpFunctional,
                cmd.goals(),
                cmd.accommodations(),
                cmd.services(),
                fresh.payload().sourceQuotes(),
                fresh.payload().extractionMode(),
                fresh.payload().aiProviderId());
        String updatedPayloadJson = JSON.writeValueAsString(committedPayload);

        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.transfer_iep_intake_drafts
                        SET review_status = N'committed_draft',
                            committed_support_plan_id = ?,
                            draft_payload_json = ?,
                            reviewed_by_user_id = ?,
                            reviewed_at = SYSUTCDATETIME()
                        WHERE id = ?
                          AND review_status COLLATE DATABASE_DEFAULT = N'pending_review'
                        """)) {
                    ps.setLong(1, planId);
                    ps.setString(2, updatedPayloadJson);
                    ps.setLong(3, actorUserId);
                    ps.setLong(4, draftId);
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedValidationException("Transfer IEP draft " + draftId + " was already reviewed.");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark transfer IEP draft committed", e);
        }

        return new CommitTransferDraftResult(
                draftId,
                planId,
                fresh.studentId(),
                "transferred_in",
                goalsCreated,
                accommodationsCreated,
                servicesCreated);
    }

    // ---- Discard Draft (Never Touches dbo.support_plans) -----------------------------------------------

    /** Marks a pending staging draft as {@code discarded} inside {@link ActorContextConnection}. */
    public TransferIepDraft discardDraft(DataSource ds, long actorUserId, long draftId) {
        Objects.requireNonNull(ds, "ds");
        requireIntakeDeskAccess(ds, actorUserId);
        TransferIepDraft draft = loadDraftById(JdbcClient.create(ds), draftId)
                .orElseThrow(() -> new SpedNotFoundException("Transfer IEP draft " + draftId + " not found"));
        requireStudentIntakeAccess(ds, actorUserId, draft.studentId(), draft.schoolId());

        if (!draft.isPendingReview()) {
            throw new SpedValidationException(
                    "Only pending_review drafts can be discarded (current status: " + draft.reviewStatus() + ").");
        }

        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.transfer_iep_intake_drafts
                        SET review_status = N'discarded',
                            reviewed_by_user_id = ?,
                            reviewed_at = SYSUTCDATETIME()
                        WHERE id = ?
                          AND review_status COLLATE DATABASE_DEFAULT = N'pending_review'
                        """)) {
                    ps.setLong(1, actorUserId);
                    ps.setLong(2, draftId);
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new SpedValidationException("Transfer IEP draft " + draftId + " was already reviewed.");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to discard transfer IEP draft", e);
        }

        return getDraft(ds, actorUserId, draftId);
    }

    // ---- AI + Deterministic Extraction Pipeline --------------------------------------------------------

    private record ParsedOutcome(TransferIepDraftPayload payload, ConfidenceSummary confidence) {}

    private ParsedOutcome parseDocumentText(DataSource ds, JdbcClient jdbc, long actorUserId, String fullText) {
        IntakeAiPosture posture = evaluateAiPosture(ds);
        Optional<AiProvider> providerOpt = resolveProvider(ds);

        if (providerOpt.isPresent() && (!posture.providerZdrVerified() || !posture.districtZdrVerified())) {
            // Audit ZDR block and fall back cleanly to local deterministic extraction.
            recordUsageLedger(jdbc, actorUserId, providerOpt.get().providerId(), 0, 0, "blocked_zdr");
            return parseDeterministically(fullText, posture.summary());
        }

        if (posture.aiActive() && providerOpt.isPresent()) {
            AiProvider provider = providerOpt.get();
            // Re-verify provider ZDR immediately before outbound call.
            if (provider.zdrStatus() == AiProvider.ZdrStatus.VERIFIED && provider.mayReceiveStudentData()) {
                try {
                    String promptBody = fullText.length() > 40_000 ? fullText.substring(0, 40_000) : fullText;
                    AiProvider.AiResponse response = provider.complete(new AiProvider.AiRequest(
                            AI_SYSTEM_PROMPT,
                            "Extract structured transfer IEP draft JSON from the following document text:\n\n" + promptBody,
                            true));
                    recordUsageLedger(
                            jdbc,
                            actorUserId,
                            provider.providerId(),
                            Math.max(0, response.inputTokens()),
                            Math.max(0, response.outputTokens()),
                            "succeeded");
                    Optional<ParsedOutcome> parsed = parseAiJsonResponse(response.text(), provider.providerId());
                    if (parsed.isPresent()) {
                        return parsed.get();
                    }
                    log.warn("AI provider '{}' returned non-JSON transfer IEP payload; falling back to deterministic parser",
                            provider.providerId());
                    return parseDeterministically(fullText, "AI response could not be parsed; deterministic parser used.");
                } catch (RuntimeException ex) {
                    recordUsageLedger(jdbc, actorUserId, provider.providerId(), 0, 0, "failed");
                    log.warn("AI provider '{}' failed during transfer IEP extraction; falling back to deterministic parser",
                            provider.providerId(), ex);
                    return parseDeterministically(fullText, "AI provider call failed; deterministic parser used.");
                }
            }
            recordUsageLedger(jdbc, actorUserId, provider.providerId(), 0, 0, "blocked_zdr");
        }

        return parseDeterministically(fullText, posture.summary());
    }

    private Optional<ParsedOutcome> parseAiJsonResponse(String rawText, String providerId) {
        if (rawText == null || rawText.isBlank()) {
            return Optional.empty();
        }
        String candidate = stripMarkdownCodeFences(rawText.trim());
        int braceStart = candidate.indexOf('{');
        int braceEnd = candidate.lastIndexOf('}');
        if (braceStart < 0 || braceEnd <= braceStart) {
            return Optional.empty();
        }
        String jsonSlice = candidate.substring(braceStart, braceEnd + 1);
        try {
            JsonNode root = JSON.readTree(jsonSlice);
            if (root == null || !root.isObject()) {
                return Optional.empty();
            }
            String planType = normalizePlanType(textOrNull(root, "planType"));
            String disability = normalizeDisabilityCode(textOrNull(root, "primaryDisabilityCode"));
            LocalDate effectiveOn = parseFlexibleDate(textOrNull(root, "effectiveOn"));
            LocalDate annualDue = parseFlexibleDate(textOrNull(root, "annualReviewDueOn"));
            LocalDate reevalDue = parseFlexibleDate(textOrNull(root, "reevalDueOn"));
            String lreCode = cleanMax(textOrNull(root, "lreCode"), 20);
            BigDecimal lrePct = clampPctOrNull(decimalOrNull(root.get("lreGenEdPct")));
            String plaafpSummary = cleanMax(textOrNull(root, "plaafpSummary"), 1500);
            String plaafpAcademic = cleanMax(textOrNull(root, "plaafpAcademic"), 8000);
            String plaafpFunctional = cleanMax(textOrNull(root, "plaafpFunctional"), 8000);
            if (plaafpSummary == null && plaafpAcademic != null) {
                plaafpSummary = plaafpAcademic.length() > 400 ? plaafpAcademic.substring(0, 400) : plaafpAcademic;
            }

            List<ParsedGoal> goals = new ArrayList<>();
            JsonNode goalsNode = root.get("goals");
            if (goalsNode != null && goalsNode.isArray()) {
                for (JsonNode g : goalsNode) {
                    String gt = cleanMax(textOrNull(g, "goalText"), 2000);
                    if (gt == null) {
                        continue;
                    }
                    String domain = cleanMax(textOrNull(g, "domain"), 80);
                    goals.add(new ParsedGoal(
                            domain != null ? domain : "Academic",
                            gt,
                            cleanMax(textOrNull(g, "baseline"), 1000),
                            cleanMax(textOrNull(g, "targetCriteria"), 1000),
                            parseFlexibleDate(textOrNull(g, "targetDate")),
                            cleanMax(textOrNull(g, "sourceQuote"), 400),
                            clampConfidence(decimalOrNull(g.get("confidence")), new BigDecimal("0.85"))));
                }
            }

            List<ParsedAccommodation> accommodations = new ArrayList<>();
            JsonNode accNode = root.get("accommodations");
            if (accNode != null && accNode.isArray()) {
                for (JsonNode a : accNode) {
                    String desc = cleanMax(textOrNull(a, "description"), 1000);
                    if (desc == null) {
                        continue;
                    }
                    boolean hostVisible = a.has("appliesToHostSchools") ? a.get("appliesToHostSchools").asBoolean(true) : true;
                    accommodations.add(new ParsedAccommodation(
                            normalizeAccommodationCategory(textOrNull(a, "category")),
                            desc,
                            hostVisible,
                            normalizeAccommodationScope(textOrNull(a, "accommodationScope")),
                            cleanMax(textOrNull(a, "sourceQuote"), 400),
                            clampConfidence(decimalOrNull(a.get("confidence")), new BigDecimal("0.85"))));
                }
            }

            List<ParsedService> services = new ArrayList<>();
            JsonNode svcNode = root.get("services");
            if (svcNode != null && svcNode.isArray()) {
                for (JsonNode s : svcNode) {
                    String st = cleanMax(textOrNull(s, "serviceType"), 100);
                    if (st == null) {
                        continue;
                    }
                    BigDecimal mins = decimalOrNull(s.get("minutesPerPeriod"));
                    if (mins == null || mins.compareTo(BigDecimal.ZERO) < 0) {
                        mins = new BigDecimal("30.00");
                    } else {
                        mins = mins.setScale(2, RoundingMode.HALF_UP);
                    }
                    services.add(new ParsedService(
                            st,
                            cleanMax(textOrNull(s, "providerRole"), 100),
                            mins,
                            normalizeFrequencyUnit(textOrNull(s, "frequencyUnit")),
                            cleanMax(textOrNull(s, "setting"), 100),
                            cleanMax(textOrNull(s, "sourceQuote"), 400),
                            clampConfidence(decimalOrNull(s.get("confidence")), new BigDecimal("0.85"))));
                }
            }

            List<SourceQuote> quotes = new ArrayList<>();
            JsonNode quotesNode = root.get("sourceQuotes");
            if (quotesNode != null && quotesNode.isArray()) {
                for (JsonNode q : quotesNode) {
                    String field = cleanMax(textOrNull(q, "field"), 60);
                    String qt = cleanMax(textOrNull(q, "quote"), 400);
                    if (field != null && qt != null) {
                        quotes.add(new SourceQuote(
                                field, qt, clampConfidence(decimalOrNull(q.get("confidence")), new BigDecimal("0.85"))));
                    }
                }
            }

            Map<String, BigDecimal> byField = new LinkedHashMap<>();
            JsonNode confNode = root.get("confidenceByField");
            if (confNode != null && confNode.isObject()) {
                for (String key : List.of(
                        "primaryDisabilityCode", "dates", "lre", "plaafp", "goals", "accommodations", "services")) {
                    if (confNode.has(key)) {
                        byField.put(key, clampConfidence(decimalOrNull(confNode.get(key)), new BigDecimal("0.85")));
                    }
                }
            }
            if (byField.isEmpty()) {
                byField.put("primaryDisabilityCode", disability != null ? new BigDecimal("0.90") : BigDecimal.ZERO.setScale(2));
                byField.put("dates", effectiveOn != null ? new BigDecimal("0.88") : BigDecimal.ZERO.setScale(2));
                byField.put("lre", lreCode != null ? new BigDecimal("0.86") : BigDecimal.ZERO.setScale(2));
                byField.put("plaafp", plaafpAcademic != null ? new BigDecimal("0.86") : BigDecimal.ZERO.setScale(2));
                byField.put("goals", !goals.isEmpty() ? new BigDecimal("0.88") : BigDecimal.ZERO.setScale(2));
                byField.put("accommodations", !accommodations.isEmpty() ? new BigDecimal("0.88") : BigDecimal.ZERO.setScale(2));
                byField.put("services", !services.isEmpty() ? new BigDecimal("0.86") : BigDecimal.ZERO.setScale(2));
            }
            BigDecimal overall = averageConfidence(byField);

            TransferIepDraftPayload payload = new TransferIepDraftPayload(
                    planType,
                    disability,
                    effectiveOn,
                    annualDue,
                    reevalDue,
                    lreCode,
                    lrePct,
                    plaafpSummary,
                    plaafpAcademic,
                    plaafpFunctional,
                    goals,
                    accommodations,
                    services,
                    quotes,
                    TransferIepDraftModels.MODE_AI_ZDR,
                    providerId);
            ConfidenceSummary confidence = new ConfidenceSummary(
                    overall,
                    byField,
                    TransferIepDraftModels.MODE_AI_ZDR,
                    true,
                    "Extracted with ZDR-verified provider '" + providerId + "'.");
            return Optional.of(new ParsedOutcome(payload, confidence));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    /** Deterministic heading/regex transfer IEP parser used whenever AI is absent, disabled, or ZDR-unverified. */
    ParsedOutcome parseDeterministically(String fullText, String aiReason) {
        String text = fullText == null ? "" : fullText;
        String lower = text.toLowerCase(Locale.ROOT);
        List<SourceQuote> quotes = new ArrayList<>();
        Map<String, BigDecimal> byField = new LinkedHashMap<>();

        // 1. Plan type
        String planType = (lower.contains("section 504") || lower.contains("504 plan")) && !lower.contains("individualized education program")
                ? "plan_504"
                : "iep";

        // 2. Primary disability code
        FieldHit disabilityHit = extractDisability(text);
        String disabilityCode = disabilityHit != null ? disabilityHit.value() : null;
        if (disabilityHit != null) {
            quotes.add(new SourceQuote("primaryDisabilityCode", disabilityHit.quote(), disabilityHit.confidence()));
            byField.put("primaryDisabilityCode", disabilityHit.confidence());
        } else {
            byField.put("primaryDisabilityCode", new BigDecimal("0.00"));
        }

        // 3. Key statutory dates
        DateHit effectiveHit = extractLabeledDate(text, List.of(
                "effective date", "iep effective", "initiation date", "iep date", "plan start", "meeting date"));
        DateHit annualHit = extractLabeledDate(text, List.of(
                "annual review due", "annual iep review", "annual review date", "next annual review", "annual review"));
        DateHit reevalHit = extractLabeledDate(text, List.of(
                "reevaluation due", "re-evaluation due", "triennial due", "triennial reevaluation",
                "reeval due", "next reevaluation", "reevaluation date"));

        LocalDate effectiveOn = effectiveHit != null ? effectiveHit.date() : null;
        LocalDate annualDue = annualHit != null ? annualHit.date() : null;
        LocalDate reevalDue = reevalHit != null ? reevalHit.date() : null;
        int datesFound = (effectiveOn != null ? 1 : 0) + (annualDue != null ? 1 : 0) + (reevalDue != null ? 1 : 0);
        if (effectiveHit != null) {
            quotes.add(new SourceQuote("effectiveOn", effectiveHit.quote(), new BigDecimal("0.82")));
        }
        if (annualHit != null) {
            quotes.add(new SourceQuote("annualReviewDueOn", annualHit.quote(), new BigDecimal("0.82")));
        }
        if (reevalHit != null) {
            quotes.add(new SourceQuote("reevalDueOn", reevalHit.quote(), new BigDecimal("0.82")));
        }
        byField.put("dates", datesFound == 0
                ? new BigDecimal("0.00")
                : BigDecimal.valueOf(datesFound * 0.28).min(new BigDecimal("0.85")).setScale(2, RoundingMode.HALF_UP));

        // 4. LRE code and Gen-Ed percentage
        LreHit lreHit = extractLre(text);
        String lreCode = lreHit != null ? lreHit.lreCode() : null;
        BigDecimal lrePct = lreHit != null ? lreHit.genEdPct() : null;
        if (lreHit != null) {
            quotes.add(new SourceQuote("lre", lreHit.quote(), lreHit.confidence()));
            byField.put("lre", lreHit.confidence());
        } else {
            byField.put("lre", new BigDecimal("0.00"));
        }

        // 5. Section slicing by headings
        Map<String, String> sections = splitByHeadings(text);

        // 6. PLAAFP
        String plaafpBlock = firstNonBlank(
                sections.get("plaafp"),
                extractInlineLabeledBlock(text, List.of("plaafp", "present levels of academic achievement", "present levels")));
        String plaafpAcademic = null;
        String plaafpFunctional = null;
        String plaafpSummary = null;
        if (plaafpBlock != null && !plaafpBlock.isBlank()) {
            String[] splitPlaafp = splitPlaafpAcademicAndFunctional(plaafpBlock);
            plaafpAcademic = cleanMax(splitPlaafp[0], 8000);
            plaafpFunctional = cleanMax(splitPlaafp[1], 8000);
            plaafpSummary = cleanMax(plaafpBlock, 500);
            quotes.add(new SourceQuote("plaafp", truncateQuote(plaafpBlock), new BigDecimal("0.78")));
            byField.put("plaafp", new BigDecimal("0.78"));
        } else {
            byField.put("plaafp", new BigDecimal("0.00"));
        }

        // 7. Measurable annual goals
        String goalsBlock = sections.get("goals");
        List<ParsedGoal> goals = extractGoals(goalsBlock != null ? goalsBlock : text, goalsBlock != null);
        byField.put("goals", goals.isEmpty() ? new BigDecimal("0.00") : new BigDecimal("0.76"));
        if (!goals.isEmpty() && goals.getFirst().sourceQuote() != null) {
            quotes.add(new SourceQuote("goals", goals.getFirst().sourceQuote(), new BigDecimal("0.76")));
        }

        // 8. Accommodations
        String accBlock = sections.get("accommodations");
        List<ParsedAccommodation> accommodations = extractAccommodations(accBlock != null ? accBlock : text, accBlock != null);
        byField.put("accommodations", accommodations.isEmpty() ? new BigDecimal("0.00") : new BigDecimal("0.80"));
        if (!accommodations.isEmpty() && accommodations.getFirst().sourceQuote() != null) {
            quotes.add(new SourceQuote("accommodations", accommodations.getFirst().sourceQuote(), new BigDecimal("0.80")));
        }

        // 9. Related service minutes
        String svcBlock = sections.get("services");
        List<ParsedService> services = extractServices(svcBlock != null ? svcBlock : text, svcBlock != null);
        byField.put("services", services.isEmpty() ? new BigDecimal("0.00") : new BigDecimal("0.78"));
        if (!services.isEmpty() && services.getFirst().sourceQuote() != null) {
            quotes.add(new SourceQuote("services", services.getFirst().sourceQuote(), new BigDecimal("0.78")));
        }

        BigDecimal overall = averageConfidence(byField);
        TransferIepDraftPayload payload = new TransferIepDraftPayload(
                planType,
                disabilityCode,
                effectiveOn,
                annualDue,
                reevalDue,
                lreCode,
                lrePct,
                plaafpSummary,
                plaafpAcademic,
                plaafpFunctional,
                goals,
                accommodations,
                services,
                quotes,
                TransferIepDraftModels.MODE_DETERMINISTIC,
                null);
        ConfidenceSummary confidence = new ConfidenceSummary(
                overall,
                byField,
                TransferIepDraftModels.MODE_DETERMINISTIC,
                false,
                aiReason);
        return new ParsedOutcome(payload, confidence);
    }

    // ---- Deterministic extraction helpers --------------------------------------------------------------

    private record FieldHit(String value, String quote, BigDecimal confidence) {}

    private record DateHit(LocalDate date, String quote) {}

    private record LreHit(String lreCode, BigDecimal genEdPct, String quote, BigDecimal confidence) {}

    private static final List<String[]> DISABILITY_PATTERNS = List.of(
            new String[] {"SLD", "specific learning disability", "learning disability", "\\bsld\\b"},
            new String[] {"SLI", "speech and language impairment", "speech/language impairment", "speech-language", "\\bsli\\b"},
            new String[] {"OHI", "other health impairment", "\\bohi\\b"},
            new String[] {"ASD", "autism spectrum disorder", "autism", "\\basd\\b"},
            new String[] {"EI", "emotional impairment", "emotional disturbance", "\\bei\\b"},
            new String[] {"CI", "cognitive impairment", "intellectual disability", "\\bci\\b"},
            new String[] {"HI", "hearing impairment", "deaf or hard of hearing", "\\bhi\\b"},
            new String[] {"VI", "visual impairment", "\\bvi\\b"},
            new String[] {"PI", "physical impairment", "orthopedic impairment", "\\bpi\\b"},
            new String[] {"TBI", "traumatic brain injury", "\\btbi\\b"},
            new String[] {"ECDD", "early childhood developmental delay", "\\becdd\\b"},
            new String[] {"SXI", "severe multiple impairment", "\\bsxi\\b"},
            new String[] {"DB", "deaf-blindness", "deafblind"});

    private static FieldHit extractDisability(String text) {
        String[] lines = text.split("\n");
        // Pass 1: explicitly labeled eligibility / disability line
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String low = trimmed.toLowerCase(Locale.ROOT);
            if (low.contains("disability") || low.contains("eligibility") || low.contains("impairment")) {
                String code = matchDisabilityCode(low);
                if (code != null) {
                    return new FieldHit(code, truncateQuote(trimmed), new BigDecimal("0.85"));
                }
            }
        }
        // Pass 2: anywhere in text
        String code = matchDisabilityCode(text.toLowerCase(Locale.ROOT));
        if (code != null) {
            return new FieldHit(code, "Matched disability category '" + code + "' in document text.", new BigDecimal("0.65"));
        }
        return null;
    }

    private static String matchDisabilityCode(String lowerText) {
        for (String[] entry : DISABILITY_PATTERNS) {
            String code = entry[0];
            for (int i = 1; i < entry.length; i++) {
                String token = entry[i];
                if (token.startsWith("\\b")) {
                    if (Pattern.compile(token, Pattern.CASE_INSENSITIVE).matcher(lowerText).find()) {
                        return code;
                    }
                } else if (lowerText.contains(token)) {
                    return code;
                }
            }
        }
        return null;
    }

    private static DateHit extractLabeledDate(String text, List<String> labels) {
        String[] lines = text.split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String low = trimmed.toLowerCase(Locale.ROOT);
            for (String label : labels) {
                int idx = low.indexOf(label);
                if (idx >= 0) {
                    String tail = trimmed.substring(idx);
                    Matcher m = DATE_VALUE_PATTERN.matcher(tail);
                    if (m.find()) {
                        LocalDate parsed = parseFlexibleDate(m.group(1));
                        if (parsed != null) {
                            return new DateHit(parsed, truncateQuote(trimmed));
                        }
                    }
                }
            }
        }
        return null;
    }

    private static LreHit extractLre(String text) {
        String[] lines = text.split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String low = trimmed.toLowerCase(Locale.ROOT);
            if (low.contains("lre") || low.contains("least restrictive") || low.contains("general education")
                    || low.contains("gen ed") || low.contains("placement")) {
                BigDecimal pct = null;
                Matcher pm = PCT_PATTERN.matcher(trimmed);
                if (pm.find()) {
                    pct = clampPctOrNull(parseDecimalSafe(pm.group(1)));
                }
                String code = inferLreCode(low, pct);
                if (code != null || pct != null) {
                    return new LreHit(code, pct, truncateQuote(trimmed), new BigDecimal("0.80"));
                }
            }
        }
        return null;
    }

    private static String inferLreCode(String lowerLine, BigDecimal pct) {
        if (lowerLine.contains("gen_ed_80_plus") || lowerLine.contains("lre-80") || lowerLine.contains("80% or more")) {
            return "GEN_ED_80_PLUS";
        }
        if (lowerLine.contains("gen_ed_40_79") || lowerLine.contains("40-79") || lowerLine.contains("40% to 79%")) {
            return "GEN_ED_40_79";
        }
        if (lowerLine.contains("gen_ed_under_40") || lowerLine.contains("less than 40%")) {
            return "GEN_ED_UNDER_40";
        }
        if (lowerLine.contains("separate school")) {
            return "SEPARATE_SCHOOL";
        }
        if (pct != null) {
            if (pct.compareTo(new BigDecimal("80")) >= 0) {
                return "GEN_ED_80_PLUS";
            }
            if (pct.compareTo(new BigDecimal("40")) >= 0) {
                return "GEN_ED_40_79";
            }
            return "GEN_ED_UNDER_40";
        }
        return null;
    }

    private static Map<String, String> splitByHeadings(String text) {
        Map<String, StringBuilder> builders = new LinkedHashMap<>();
        String activeSection = null;
        for (String rawLine : text.split("\n")) {
            String trimmed = rawLine.trim();
            String detectedHeading = classifyHeading(trimmed);
            if (detectedHeading != null) {
                activeSection = detectedHeading;
                // Keep any inline content after a colon on the heading line (e.g., "PLAAFP: Reads at...")
                int colon = trimmed.indexOf(':');
                if (colon > 0 && colon + 1 < trimmed.length()) {
                    String remainder = trimmed.substring(colon + 1).trim();
                    if (!remainder.isEmpty()) {
                        builders.computeIfAbsent(activeSection, k -> new StringBuilder())
                                .append(remainder).append('\n');
                    }
                }
                continue;
            }
            if (activeSection != null && !trimmed.isEmpty()) {
                builders.computeIfAbsent(activeSection, k -> new StringBuilder())
                        .append(trimmed).append('\n');
            }
        }
        Map<String, String> out = new LinkedHashMap<>();
        builders.forEach((k, v) -> out.put(k, v.toString().trim()));
        return out;
    }

    private static String classifyHeading(String trimmedLine) {
        if (trimmedLine.isEmpty() || trimmedLine.length() > 110) {
            return null;
        }
        String low = trimmedLine.toLowerCase(Locale.ROOT);
        // Strip leading numbering like "1.", "II.", "Section 3:"
        String normalized = low.replaceFirst("^(?:section\\s+\\d+[:.\\-\\s]*|[ivx]+\\.[\\s]*|\\d+\\.[\\s]*)", "").trim();
        String headPart = normalized.contains(":") ? normalized.substring(0, normalized.indexOf(':')).trim() : normalized;

        if (headPart.startsWith("plaafp") || headPart.startsWith("present levels")) {
            return "plaafp";
        }
        if (headPart.equals("annual goals") || headPart.equals("measurable annual goals")
                || headPart.equals("measurable goals") || headPart.equals("iep goals")
                || headPart.equals("goals") || headPart.startsWith("measurable annual goal")) {
            return "goals";
        }
        if (headPart.startsWith("accommodations") || headPart.startsWith("supplementary aids")
                || headPart.startsWith("classroom accommodations")
                || headPart.startsWith("accommodations and modifications")) {
            return "accommodations";
        }
        if (headPart.startsWith("related services") || headPart.startsWith("special education services")
                || headPart.startsWith("service minutes") || headPart.equals("services")
                || headPart.startsWith("program and related services")) {
            return "services";
        }
        if (headPart.startsWith("transition") || headPart.startsWith("signatures")
                || headPart.startsWith("participants") || headPart.startsWith("iep team")
                || headPart.startsWith("extended school year") || headPart.startsWith("state assessment")) {
            return "other";
        }
        return null;
    }

    private static String extractInlineLabeledBlock(String text, List<String> labels) {
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            String low = trimmed.toLowerCase(Locale.ROOT);
            for (String label : labels) {
                if (low.startsWith(label)) {
                    int colon = trimmed.indexOf(':');
                    if (colon > 0 && colon + 1 < trimmed.length()) {
                        return trimmed.substring(colon + 1).trim();
                    }
                }
            }
        }
        return null;
    }

    private static String[] splitPlaafpAcademicAndFunctional(String block) {
        String lower = block.toLowerCase(Locale.ROOT);
        int funcIdx = lower.indexOf("functional");
        if (funcIdx > 20) {
            String academic = block.substring(0, funcIdx).replaceFirst("(?i)^academic(?:\\s+performance|\\s+achievement)?\\s*[:\\-]\\s*", "").trim();
            String functional = block.substring(funcIdx).replaceFirst("(?i)^functional(?:\\s+performance)?\\s*[:\\-]\\s*", "").trim();
            return new String[] {academic.isBlank() ? block : academic, functional.isBlank() ? null : functional};
        }
        return new String[] {block, null};
    }

    private static List<ParsedGoal> extractGoals(String block, boolean fromDedicatedSection) {
        List<ParsedGoal> goals = new ArrayList<>();
        if (block == null || block.isBlank()) {
            return goals;
        }
        for (String rawLine : block.split("\n")) {
            String line = rawLine.trim();
            if (line.length() < 12) {
                continue;
            }
            boolean explicitGoalLine = line.matches("(?i)^(?:goal\\s*#?\\d+\\s*[:.\\-]|[-*•]\\s+|\\d+[.)]\\s+).*");
            if (!fromDedicatedSection && !line.matches("(?i)^goal\\s*#?\\d+\\s*[:.\\-].*")) {
                continue;
            }
            if (!explicitGoalLine && !fromDedicatedSection) {
                continue;
            }
            String cleaned = line.replaceFirst("^(?:[-*•]\\s+|\\d+[.)]\\s+)", "").trim();
            if (cleaned.toLowerCase(Locale.ROOT).startsWith("baseline:")
                    || cleaned.toLowerCase(Locale.ROOT).startsWith("criteria:")) {
                continue;
            }
            String domain = inferGoalDomain(cleaned);
            String baseline = extractInlineTag(cleaned, "baseline");
            String criteria = extractInlineTag(cleaned, "criteria");
            if (criteria == null) {
                criteria = extractInlineTag(cleaned, "target");
            }
            LocalDate targetDate = null;
            Matcher dm = DATE_VALUE_PATTERN.matcher(cleaned);
            if (dm.find()) {
                targetDate = parseFlexibleDate(dm.group(1));
            }
            goals.add(new ParsedGoal(
                    domain,
                    cleanMax(cleaned, 2000),
                    cleanMax(baseline, 1000),
                    cleanMax(criteria, 1000),
                    targetDate,
                    truncateQuote(line),
                    new BigDecimal("0.76")));
            if (goals.size() >= 12) {
                break;
            }
        }
        return goals;
    }

    private static List<ParsedAccommodation> extractAccommodations(String block, boolean fromDedicatedSection) {
        List<ParsedAccommodation> out = new ArrayList<>();
        if (block == null || block.isBlank()) {
            return out;
        }
        for (String rawLine : block.split("\n")) {
            String line = rawLine.trim();
            if (line.length() < 6) {
                continue;
            }
            boolean bulleted = line.matches("^(?:[-*•]\\s+|\\d+[.)]\\s+).*");
            if (!fromDedicatedSection && !line.toLowerCase(Locale.ROOT).startsWith("accommodation:")) {
                continue;
            }
            String cleaned = bulleted
                    ? line.replaceFirst("^(?:[-*•]\\s+|\\d+[.)]\\s+)", "").trim()
                    : line.replaceFirst("(?i)^accommodation\\s*[:\\-]\\s*", "").trim();
            if (cleaned.length() < 4) {
                continue;
            }
            String category = inferAccommodationCategory(cleaned);
            String scope = inferAccommodationScope(cleaned);
            boolean hostVisible = !"behavioral".equals(category) || cleaned.toLowerCase(Locale.ROOT).contains("host");
            out.add(new ParsedAccommodation(
                    category,
                    cleanMax(cleaned, 1000),
                    hostVisible,
                    scope,
                    truncateQuote(line),
                    new BigDecimal("0.80")));
            if (out.size() >= 20) {
                break;
            }
        }
        return out;
    }

    private static List<ParsedService> extractServices(String block, boolean fromDedicatedSection) {
        List<ParsedService> out = new ArrayList<>();
        if (block == null || block.isBlank()) {
            return out;
        }
        for (String rawLine : block.split("\n")) {
            String line = rawLine.trim();
            if (line.length() < 8) {
                continue;
            }
            Matcher m = SERVICE_MINUTES_PATTERN.matcher(line);
            if (!m.find()) {
                continue;
            }
            if (!fromDedicatedSection && !looksLikeServiceLine(line)) {
                continue;
            }
            BigDecimal mins = parseDecimalSafe(m.group(1));
            if (mins == null || mins.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            String freq = normalizeFrequencyUnit(m.group(2));
            String cleaned = line.replaceFirst("^(?:[-*•]\\s+|\\d+[.)]\\s+)", "").trim();
            String serviceType = inferServiceType(cleaned, m.start());
            String providerRole = inferProviderRole(cleaned);
            String setting = inferServiceSetting(cleaned);
            out.add(new ParsedService(
                    cleanMax(serviceType, 100),
                    cleanMax(providerRole, 100),
                    mins.setScale(2, RoundingMode.HALF_UP),
                    freq,
                    cleanMax(setting, 100),
                    truncateQuote(line),
                    new BigDecimal("0.78")));
            if (out.size() >= 15) {
                break;
            }
        }
        return out;
    }

    private static boolean looksLikeServiceLine(String line) {
        String low = line.toLowerCase(Locale.ROOT);
        return low.contains("speech") || low.contains("occupational") || low.contains("physical therapy")
                || low.contains("social work") || low.contains("resource room") || low.contains("specialized instruction")
                || low.contains("counseling") || low.contains("service");
    }

    private static String inferGoalDomain(String text) {
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("reading") || low.contains("comprehension") || low.contains("fluency") || low.contains("decoding")) {
            return "Reading";
        }
        if (low.contains("math") || low.contains("algebra") || low.contains("calculation") || low.contains("equation")) {
            return "Mathematics";
        }
        if (low.contains("writing") || low.contains("written expression") || low.contains("paragraph") || low.contains("essay")) {
            return "Written Expression";
        }
        if (low.contains("speech") || low.contains("articulation") || low.contains("language") || low.contains("expressive")) {
            return "Speech & Language";
        }
        if (low.contains("behavior") || low.contains("self-regulation") || low.contains("coping") || low.contains("on-task")) {
            return "Behavior / Social-Emotional";
        }
        if (low.contains("transition") || low.contains("postsecondary") || low.contains("vocational")) {
            return "Transition";
        }
        return "Academic";
    }

    private static String inferAccommodationCategory(String text) {
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("extended time") || low.contains("test") || low.contains("quiz") || low.contains("exam")
                || low.contains("assessment") || low.contains("read-aloud") || low.contains("read aloud")) {
            return "testing";
        }
        if (low.contains("speech-to-text") || low.contains("text-to-speech") || low.contains("calculator")
                || low.contains("assistive") || low.contains("audio") || low.contains("dictation")) {
            return "assistive_tech";
        }
        if (low.contains("break") || low.contains("behavior") || low.contains("redirection") || low.contains("check-in")) {
            return "behavioral";
        }
        if (low.contains("seating") || low.contains("headphones") || low.contains("quiet") || low.contains("distraction")) {
            return "environmental";
        }
        return "instructional";
    }

    private static String inferAccommodationScope(String text) {
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("state assessment") || low.contains("m-step") || low.contains("sat")) {
            return "state_assessment";
        }
        if (low.contains("district assessment") || low.contains("nwea")) {
            return "district_assessment";
        }
        if (low.contains("all") || low.contains("test") || low.contains("assessment")) {
            return "all";
        }
        return "classroom";
    }

    private static String inferServiceType(String cleaned, int minutesStartIdx) {
        String low = cleaned.toLowerCase(Locale.ROOT);
        if (low.contains("speech")) {
            return "Speech-Language Therapy";
        }
        if (low.contains("occupational")) {
            return "Occupational Therapy";
        }
        if (low.contains("physical therapy")) {
            return "Physical Therapy";
        }
        if (low.contains("social work")) {
            return "School Social Work";
        }
        if (low.contains("counseling")) {
            return "Counseling Services";
        }
        if (low.contains("resource room")) {
            return "Resource Room Instruction";
        }
        if (low.contains("specialized instruction") || low.contains("co-taught") || low.contains("reading intervention")) {
            return "Specialized Instruction";
        }
        int colon = cleaned.indexOf(':');
        if (colon > 2 && colon < 60) {
            return cleaned.substring(0, colon).trim();
        }
        int dash = cleaned.indexOf(" - ");
        if (dash > 2 && dash < 60) {
            return cleaned.substring(0, dash).trim();
        }
        if (minutesStartIdx > 4) {
            String prefix = cleaned.substring(0, Math.min(minutesStartIdx, cleaned.length())).replaceAll("[:\\-,\\s]+$", "").trim();
            if (!prefix.isEmpty()) {
                return prefix;
            }
        }
        return "Special Education Service";
    }

    private static String inferProviderRole(String text) {
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("slp") || low.contains("speech")) {
            return "SLP";
        }
        if (low.contains("occupational") || low.matches(".*\\bot\\b.*")) {
            return "OT";
        }
        if (low.contains("physical therapy") || low.matches(".*\\bpt\\b.*")) {
            return "PT";
        }
        if (low.contains("social work") || low.contains("ssw")) {
            return "School Social Worker";
        }
        if (low.contains("counselor") || low.contains("counseling")) {
            return "School Counselor";
        }
        return "Special Education Teacher";
    }

    private static String inferServiceSetting(String text) {
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("push-in") || low.contains("push in") || low.contains("general ed") || low.contains("co-taught")) {
            return "push_in";
        }
        if (low.contains("pull-out") || low.contains("pull out")) {
            return "pull_out";
        }
        if (low.contains("resource room")) {
            return "resource_room";
        }
        if (low.contains("individual") || low.contains("1:1")) {
            return "individual";
        }
        if (low.contains("consult")) {
            return "consult";
        }
        return "small_group";
    }

    private static String extractInlineTag(String line, String tag) {
        Pattern p = Pattern.compile("(?i)\\b" + Pattern.quote(tag) + "\\s*[:\\-]\\s*([^;.|]+)");
        Matcher m = p.matcher(line);
        return m.find() ? m.group(1).trim() : null;
    }

    // ---- Authorization & DB Helpers --------------------------------------------------------------------

    private void requireStudentIntakeAccess(DataSource ds, long actorUserId, long studentId, long schoolId) {
        if (!hasStudentIntakeAccess(ds, actorUserId, studentId, schoolId)) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks Tier 2+ transfer IEP intake access for student " + studentId);
        }
    }

    private boolean hasStudentIntakeAccess(DataSource ds, long actorUserId, long studentId, long schoolId) {
        if (!canAccessIntakeDesk(ds, actorUserId)) {
            return false;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!holdsTransferIntakeCoveringSchool(jdbc, actorUserId, schoolId)) {
            return false;
        }
        SpedAccessDecision decision = accessService.evaluateStudentAccess(ds, actorUserId, studentId);
        if (decision.tier().canViewFullPlan()) {
            return true;
        }
        return accessService.canCreatePlan(ds, actorUserId, studentId, schoolId, "iep");
    }

    private static boolean holdsTransferIntakeCoveringSchool(JdbcClient jdbc, long userId, long schoolId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        JOIN dbo.users u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = N'sped.transfer_intake'
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                        """)
                .params(userId, schoolId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private static List<Long> loadTransferIntakeSchoolIds(JdbcClient jdbc, long userId) {
        return jdbc.sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.roles r ON r.id = ura.role_id
                        JOIN dbo.role_permissions rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = N'sped.transfer_intake'
                          AND ura.school_id IS NOT NULL
                        """)
                .param(userId)
                .query(Long.class)
                .list();
    }

    private static long resolveAndVerifyStudentSchool(JdbcClient jdbc, long studentId, Long requestedSchoolId) {
        Optional<Long> openPrimary = jdbc.sql("""
                        SELECT TOP 1 e.school_id
                        FROM dbo.enrollments e
                        WHERE e.student_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        ORDER BY e.start_date DESC, e.id DESC
                        """)
                .param(studentId)
                .query(Long.class)
                .optional();
        Optional<Long> studentSchool = openPrimary.isPresent()
                ? openPrimary
                : jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                        .param(studentId)
                        .query(Long.class)
                        .optional();
        long homeSchoolId = studentSchool.orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
        if (requestedSchoolId != null && requestedSchoolId > 0 && requestedSchoolId.longValue() != homeSchoolId) {
            throw new SpedValidationException("Student does not belong to school " + requestedSchoolId);
        }
        return homeSchoolId;
    }

    private static Optional<TransferIepDraft> loadDraftById(JdbcClient jdbc, long draftId) {
        return jdbc.sql("""
                        SELECT d.id, d.student_id, st.sis_id, st.first_name, st.last_name,
                               d.school_id, sc.name AS school_name,
                               d.source_filename, d.source_sha256, d.extracted_text_excerpt,
                               d.draft_payload_json, d.confidence_json, d.review_status,
                               d.committed_support_plan_id, d.uploaded_by_user_id,
                               up.display_name AS uploaded_by_name,
                               d.reviewed_by_user_id, rev.display_name AS reviewed_by_name,
                               d.reviewed_at, d.created_at
                        FROM dbo.transfer_iep_intake_drafts d
                        JOIN dbo.students st ON st.id = d.student_id
                        JOIN dbo.schools sc ON sc.id = d.school_id
                        JOIN dbo.users up ON up.id = d.uploaded_by_user_id
                        LEFT JOIN dbo.users rev ON rev.id = d.reviewed_by_user_id
                        WHERE d.id = ?
                        """)
                .param(draftId)
                .query(TransferIepParserService::mapDraftRow)
                .optional();
    }

    private static TransferIepDraft mapDraftRow(ResultSet rs, int rowNum) throws SQLException {
        String payloadJson = rs.getString("draft_payload_json");
        String confJson = rs.getString("confidence_json");
        TransferIepDraftPayload payload = parseStoredPayload(payloadJson);
        ConfidenceSummary confidence = parseStoredConfidence(confJson, payload.extractionMode());
        long committedRaw = rs.getLong("committed_support_plan_id");
        Long committedPlanId = rs.wasNull() ? null : committedRaw;
        long revRaw = rs.getLong("reviewed_by_user_id");
        Long reviewedById = rs.wasNull() ? null : revRaw;
        String sha = rs.getString("source_sha256");

        return new TransferIepDraft(
                rs.getLong("id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("source_filename"),
                sha == null ? "" : sha.trim(),
                rs.getString("extracted_text_excerpt"),
                payloadJson,
                confJson,
                payload,
                confidence,
                rs.getString("review_status"),
                committedPlanId,
                rs.getLong("uploaded_by_user_id"),
                rs.getString("uploaded_by_name"),
                reviewedById,
                rs.getString("reviewed_by_name"),
                toInstant(rs.getTimestamp("reviewed_at")),
                toInstant(rs.getTimestamp("created_at")));
    }

    private static TransferIepDraftPayload parseStoredPayload(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return new TransferIepDraftPayload(
                    "iep", null, null, null, null, null, null, null, null, null,
                    List.of(), List.of(), List.of(), List.of(),
                    TransferIepDraftModels.MODE_DETERMINISTIC, null);
        }
        try {
            return JSON.readValue(rawJson, TransferIepDraftPayload.class);
        } catch (RuntimeException ex) {
            return new TransferIepDraftPayload(
                    "iep", null, null, null, null, null, null, null, null, null,
                    List.of(), List.of(), List.of(), List.of(),
                    TransferIepDraftModels.MODE_DETERMINISTIC, null);
        }
    }

    private static ConfidenceSummary parseStoredConfidence(String rawJson, String fallbackMode) {
        if (rawJson == null || rawJson.isBlank() || "{}".equals(rawJson.trim())) {
            return new ConfidenceSummary(BigDecimal.ZERO, Map.of(), fallbackMode, false, "");
        }
        try {
            return JSON.readValue(rawJson, ConfidenceSummary.class);
        } catch (RuntimeException ex) {
            return new ConfidenceSummary(BigDecimal.ZERO, Map.of(), fallbackMode, false, "");
        }
    }

    private Optional<AiProvider> resolveProvider(DataSource ds) {
        List<AiProvider> providers = providerSupplier.get();
        if (providers == null || providers.isEmpty()) {
            return Optional.empty();
        }
        String wantedProviderId = null;
        if (aiAssistantService != null) {
            AiDistrictSettings settings = aiAssistantService.getDistrictSettings(ds);
            wantedProviderId = settings.providerId();
        } else {
            wantedProviderId = loadDistrictAiSettings(JdbcClient.create(ds)).providerId();
        }
        if (wantedProviderId == null || wantedProviderId.isBlank()) {
            return Optional.of(providers.getFirst());
        }
        String target = wantedProviderId.trim();
        return providers.stream()
                .filter(p -> p.providerId() != null && p.providerId().equalsIgnoreCase(target))
                .findFirst();
    }

    private record DistrictAiRow(boolean enabled, String providerId, String zdrStatus) {
        boolean zdrVerifiedNone() {
            return AiDistrictSettings.ZDR_VERIFIED_NONE.equalsIgnoreCase(zdrStatus);
        }
    }

    private static DistrictAiRow loadDistrictAiSettings(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT enabled, provider_id, zdr_status
                        FROM dbo.ai_district_settings
                        WHERE id = 1
                        """)
                .query((rs, n) -> new DistrictAiRow(
                        rs.getBoolean("enabled"),
                        rs.getString("provider_id"),
                        rs.getString("zdr_status")))
                .optional()
                .orElse(new DistrictAiRow(false, null, AiDistrictSettings.ZDR_UNVERIFIED));
    }

    private static void recordUsageLedger(
            JdbcClient jdbc, long userId, String modelId, int inputTokens, int outputTokens, String status) {
        long estimatedMicros = Math.max(0L, inputTokens) * 3L + Math.max(0L, outputTokens) * 15L;
        jdbc.sql("""
                        INSERT INTO dbo.ai_usage_ledger
                            (user_id, feature, model_id, input_tokens, output_tokens, estimated_cost_micros, status)
                        VALUES (?, N'iep_intake', ?, ?, ?, ?, ?)
                        """)
                .params(
                        userId,
                        modelId == null || modelId.isBlank() ? "unknown" : modelId,
                        Math.max(0, inputTokens),
                        Math.max(0, outputTokens),
                        estimatedMicros,
                        status)
                .update();
    }

    private <T> T withOptionalAppLock(DataSource ds, String lockKey, Supplier<T> action) {
        if (appLockService == null) {
            return action.get();
        }
        return appLockService.withTransactionLock(ds, lockKey, DRAFT_LOCK_SECONDS, lockedJdbc -> action.get());
    }

    private static void appendSchoolInClause(StringBuilder sql, List<Object> params, Iterable<Long> schoolIds) {
        StringBuilder placeholders = new StringBuilder();
        for (Long sid : schoolIds) {
            if (sid == null) {
                continue;
            }
            if (!placeholders.isEmpty()) {
                placeholders.append(',');
            }
            placeholders.append('?');
            params.add(sid);
        }
        if (!placeholders.isEmpty()) {
            sql.append(" AND d.school_id IN (").append(placeholders).append(")");
        }
    }

    // ---- Normalization & parsing utilities -------------------------------------------------------------

    static LocalDate parseFlexibleDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.trim().replace(".", "");
        for (DateTimeFormatter fmt : List.of(
                DateTimeFormatter.ISO_LOCAL_DATE,
                FLEX_MDY_SLASH,
                FLEX_MDY_DASH,
                FLEX_MONTH_NAME,
                FLEX_MONTH_ABBR)) {
            try {
                return LocalDate.parse(cleaned, fmt);
            } catch (DateTimeParseException ignored) {
                // Try next pattern.
            }
        }
        // Handle "October 15 2026" without comma
        String withComma = cleaned.replaceFirst("(?i)^([A-Za-z]+\\s+\\d{1,2})\\s+(\\d{4})$", "$1, $2");
        if (!withComma.equals(cleaned)) {
            for (DateTimeFormatter fmt : List.of(FLEX_MONTH_NAME, FLEX_MONTH_ABBR)) {
                try {
                    return LocalDate.parse(withComma, fmt);
                } catch (DateTimeParseException ignored) {
                    // Ignore.
                }
            }
        }
        return null;
    }

    private static String normalizePlanType(String raw) {
        if (raw != null && raw.trim().toLowerCase(Locale.ROOT).contains("504")) {
            return "plan_504";
        }
        return "iep";
    }

    private static String normalizeDisabilityCode(String raw) {
        if (raw == null || raw.isBlank() || "null".equalsIgnoreCase(raw.trim())) {
            return null;
        }
        String matched = matchDisabilityCode(raw.trim().toLowerCase(Locale.ROOT));
        return matched != null ? matched : cleanMax(raw.trim().toUpperCase(Locale.ROOT), 20);
    }

    private static String normalizeAccommodationCategory(String raw) {
        if (raw == null || raw.isBlank()) {
            return "instructional";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (SupportPlanService.VALID_ACCOMMODATION_CATEGORIES.contains(norm)) {
            return norm;
        }
        return inferAccommodationCategory(norm);
    }

    private static String normalizeAccommodationScope(String raw) {
        if (raw == null || raw.isBlank()) {
            return "classroom";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (SupportPlanService.VALID_ACCOMMODATION_SCOPES.contains(norm)) {
            return norm;
        }
        return "classroom";
    }

    private static String normalizeFrequencyUnit(String raw) {
        if (raw == null || raw.isBlank()) {
            return "week";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (norm.startsWith("month")) {
            return "month";
        }
        if (norm.contains("grading") || norm.contains("quarter") || norm.contains("term")) {
            return "grading_period";
        }
        return "week";
    }

    private static String stripMarkdownCodeFences(String raw) {
        String s = raw;
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline > 0) {
                s = s.substring(firstNewline + 1);
            }
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
        }
        return s.trim();
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return null;
        }
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return null;
        }
        String val = child.asString();
        if (val == null || val.isBlank() || "null".equalsIgnoreCase(val.trim())) {
            return null;
        }
        return val.trim();
    }

    private static BigDecimal decimalOrNull(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        return parseDecimalSafe(node.asString());
    }

    private static BigDecimal parseDecimalSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static BigDecimal clampPctOrNull(BigDecimal value) {
        if (value == null) {
            return null;
        }
        if (value.compareTo(BigDecimal.ZERO) < 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        if (value.compareTo(new BigDecimal("100.00")) > 0) {
            return new BigDecimal("100.00");
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal clampConfidence(BigDecimal value, BigDecimal fallback) {
        BigDecimal v = value == null ? fallback : value;
        if (v.compareTo(BigDecimal.ZERO) < 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        if (v.compareTo(BigDecimal.ONE) > 0) {
            return BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP);
        }
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal averageConfidence(Map<String, BigDecimal> byField) {
        if (byField.isEmpty()) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;
        for (BigDecimal val : byField.values()) {
            if (val != null && val.compareTo(BigDecimal.ZERO) > 0) {
                sum = sum.add(val);
                count++;
            }
        }
        if (count == 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        return sum.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return (b != null && !b.isBlank()) ? b : null;
    }

    private static String truncateQuote(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().replaceAll("\\s+", " ");
        return trimmed.length() > 360 ? trimmed.substring(0, 360) + "..." : trimmed;
    }

    private static String cleanMax(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
