package org.hydrogen.domain.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.GoalProgressDocument;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.StudentHeader;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.BatchPublishProgressResult;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressEntry;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressEntryInput;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.GoalProgressReport;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PublishedProgressReportSummary;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.SaveGoalProgressReportCommand;
import org.hydrogen.domain.sped.SpedAccessService.ComplianceScope;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Domain service for Phase 2 Periodic IEP / Section 504 Goal Progress Reports synced with
 * {@code dbo.grading_periods}.
 *
 * <p>Supports grading-period entry capture ({@code sped.progress_manage}), locked batch publishing
 * to the Parent/Student Portal ({@code sped.progress_publish}, serialized via {@link AppLockService}
 * key {@code sped:progress:publish:{schoolId}:{gradingPeriodId}} for 30s) computing {@code pdf_sha256_hex}
 * over zero-egress {@link GoalProgressDocument} PDF packets rendered via
 * {@link PdfDocumentRenderer#renderGoalProgress(GoalProgressDocument)}, and portal-safe published
 * lookup with {@code guardian_viewed_at} tracking.
 */
public class SpedGoalProgressService {

    private static final int PUBLISH_LOCK_TIMEOUT_SECONDS = 30;
    private static final BigDecimal MAX_PROBE_SCORE = new BigDecimal("9999999.99");
    private static final BigDecimal MIN_PROBE_SCORE = new BigDecimal("-9999999.99");

    public static final Set<String> VALID_EDITABLE_STATUSES = Set.of("draft", "ready");
    public static final Set<String> VALID_PROGRESS_CODES = Set.of(
            "mastered", "sufficient_progress", "emerging_progress", "insufficient_progress", "not_introduced");
    public static final Set<String> VALID_PDF_LANGUAGES = Set.of("en", "es");

    private final SpedAccessService accessService;
    private final PdfDocumentRenderer pdfRenderer;
    private final AppLockService appLockService;

    public SpedGoalProgressService(
            SpedAccessService accessService,
            PdfDocumentRenderer pdfRenderer,
            AppLockService appLockService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.pdfRenderer = pdfRenderer != null ? pdfRenderer : new PdfDocumentRenderer();
        this.appLockService = appLockService;
    }

    // ---- 1. Load & Save Grading-Period Goal Progress Reports -------------------------------------------

    /**
     * Creates or updates a grading-period goal progress report ({@code draft} or {@code ready}) and upserts
     * per-goal progress entries. Refuses edits once a report has been published to the portal.
     */
    public GoalProgressReport saveProgressReport(
            DataSource ds, long actorUserId, SaveGoalProgressReportCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_PROGRESS_MANAGE);

        if (cmd.supportPlanId() <= 0 || cmd.gradingPeriodId() <= 0) {
            throw new SpedValidationException("supportPlanId and gradingPeriodId must be positive");
        }
        String status = (cmd.status() == null || cmd.status().isBlank())
                ? "draft"
                : normalizeEnum(cmd.status(), VALID_EDITABLE_STATUSES, "status");

        JdbcClient jdbc = JdbcClient.create(ds);
        PlanRef plan = loadPlanRef(jdbc, cmd.supportPlanId())
                .orElseThrow(() -> new SpedNotFoundException("Support plan " + cmd.supportPlanId() + " not found"));
        accessService.requirePlanTier(ds, actorUserId, plan.studentId(), plan.id(), SpedAccessTier.FULL_PLAN);

        GradingPeriodRef gp = loadGradingPeriodRef(jdbc, cmd.gradingPeriodId())
                .orElseThrow(() -> new SpedNotFoundException("Grading period " + cmd.gradingPeriodId() + " not found"));

        Set<Long> validGoalIds = new HashSet<>(jdbc.sql("""
                        SELECT id
                        FROM dbo.plan_goals
                        WHERE support_plan_id = ?
                        """)
                .param(plan.id())
                .query(Long.class)
                .list());

        record CleanEntry(
                long planGoalId,
                String progressCode,
                BigDecimal probeScoreValue,
                String probeScoreUnit,
                String narrative) {}

        List<CleanEntry> cleanEntries = new ArrayList<>(cmd.entries().size());
        Set<Long> seenGoals = new HashSet<>();
        for (GoalProgressEntryInput entry : cmd.entries()) {
            if (entry == null) {
                throw new SpedValidationException("Goal progress entry must not be null");
            }
            if (!validGoalIds.contains(entry.planGoalId())) {
                throw new SpedValidationException(
                        "plan_goal_id " + entry.planGoalId() + " does not belong to support plan " + plan.id());
            }
            if (!seenGoals.add(entry.planGoalId())) {
                throw new SpedValidationException(
                        "Duplicate progress entry for plan_goal_id " + entry.planGoalId());
            }
            String progressCode = normalizeEnum(entry.progressCode(), VALID_PROGRESS_CODES, "progress_code");
            BigDecimal probeScore = validateProbeScore(entry.probeScoreValue());
            String probeUnit = cleanOptional(entry.probeScoreUnit(), 40);
            String narrative = requireTrimmed(entry.narrative(), "narrative", 2000);
            cleanEntries.add(new CleanEntry(entry.planGoalId(), progressCode, probeScore, probeUnit, narrative));
        }

        long reportId = inAuditedTx(ds, actorUserId, null, 0, conn -> {
            Long existingId = null;
            String existingStatus = null;
            try (PreparedStatement find = conn.prepareStatement("""
                    SELECT id, status
                    FROM dbo.sped_goal_progress_reports WITH (UPDLOCK, HOLDLOCK)
                    WHERE support_plan_id = ? AND grading_period_id = ?
                    """)) {
                find.setLong(1, plan.id());
                find.setLong(2, gp.id());
                try (ResultSet rs = find.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong("id");
                        existingStatus = rs.getString("status");
                    }
                }
            }

            long resolvedReportId;
            if (existingId != null) {
                if ("published".equalsIgnoreCase(existingStatus)) {
                    throw new SpedValidationException(
                            "Goal progress report " + existingId + " is already published and cannot be modified");
                }
                resolvedReportId = existingId;
                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.sped_goal_progress_reports
                        SET status = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    upd.setString(1, status);
                    upd.setLong(2, resolvedReportId);
                    upd.executeUpdate();
                }
            } else {
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.sped_goal_progress_reports (
                            support_plan_id, student_id, school_id, grading_period_id,
                            status, published_to_portal
                        )
                        VALUES (?, ?, ?, ?, ?, 0)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ins.setLong(1, plan.id());
                    ins.setLong(2, plan.studentId());
                    ins.setLong(3, plan.schoolId());
                    ins.setLong(4, gp.id());
                    ins.setString(5, status);
                    ins.executeUpdate();
                    try (ResultSet keys = ins.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into sped_goal_progress_reports returned no key");
                        }
                        resolvedReportId = keys.getLong(1);
                    }
                }
            }

            for (CleanEntry entry : cleanEntries) {
                Long existingEntryId = null;
                try (PreparedStatement findE = conn.prepareStatement("""
                        SELECT id
                        FROM dbo.sped_goal_progress_entries
                        WHERE progress_report_id = ? AND plan_goal_id = ?
                        """)) {
                    findE.setLong(1, resolvedReportId);
                    findE.setLong(2, entry.planGoalId());
                    try (ResultSet rs = findE.executeQuery()) {
                        if (rs.next()) {
                            existingEntryId = rs.getLong("id");
                        }
                    }
                }

                if (existingEntryId != null) {
                    try (PreparedStatement updE = conn.prepareStatement("""
                            UPDATE dbo.sped_goal_progress_entries
                            SET progress_code = ?,
                                probe_score_value = ?,
                                probe_score_unit = ?,
                                narrative = ?,
                                recorded_by_user_id = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        updE.setString(1, entry.progressCode());
                        setNullableBigDecimal(updE, 2, entry.probeScoreValue());
                        setNullableString(updE, 3, entry.probeScoreUnit());
                        updE.setString(4, entry.narrative());
                        updE.setLong(5, actorUserId);
                        updE.setLong(6, existingEntryId);
                        updE.executeUpdate();
                    }
                } else {
                    try (PreparedStatement insE = conn.prepareStatement("""
                            INSERT INTO dbo.sped_goal_progress_entries (
                                progress_report_id, plan_goal_id, progress_code,
                                probe_score_value, probe_score_unit, narrative, recorded_by_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?)
                            """)) {
                        insE.setLong(1, resolvedReportId);
                        insE.setLong(2, entry.planGoalId());
                        insE.setString(3, entry.progressCode());
                        setNullableBigDecimal(insE, 4, entry.probeScoreValue());
                        setNullableString(insE, 5, entry.probeScoreUnit());
                        insE.setString(6, entry.narrative());
                        insE.setLong(7, actorUserId);
                        insE.executeUpdate();
                    }
                }
            }

            return resolvedReportId;
        });

        return loadReportWithEntries(JdbcClient.create(ds), reportId)
                .orElseThrow(() -> new SpedNotFoundException("Goal progress report " + reportId + " not found"));
    }

    public GoalProgressReport getProgressReport(DataSource ds, long actorUserId, long reportId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        GoalProgressReport report = loadReportWithEntries(jdbc, reportId)
                .orElseThrow(() -> new SpedNotFoundException("Goal progress report " + reportId + " not found"));
        accessService.requirePlanTier(ds, actorUserId, report.studentId(), report.supportPlanId(), SpedAccessTier.FULL_PLAN);
        return report;
    }

    public List<GoalProgressReport> listProgressReportsForPlan(
            DataSource ds, long actorUserId, long studentId, long supportPlanId) {
        Objects.requireNonNull(ds, "ds");
        accessService.requirePlanTier(ds, actorUserId, studentId, supportPlanId, SpedAccessTier.FULL_PLAN);
        JdbcClient jdbc = JdbcClient.create(ds);
        List<ReportHeaderRow> headers = jdbc.sql(REPORT_SELECT_SQL
                        + " WHERE r.support_plan_id = ? AND r.student_id = ?"
                        + " ORDER BY gp.ends_on DESC, r.id DESC")
                .params(supportPlanId, studentId)
                .query((rs, n) -> mapReportHeader(rs))
                .list();
        return attachEntries(jdbc, headers);
    }

    public List<GoalProgressReport> listProgressReportsForPeriod(
            DataSource ds, long actorUserId, Long schoolIdFilter, long gradingPeriodId) {
        Objects.requireNonNull(ds, "ds");
        ComplianceScope scope = resolveProgressReadScope(ds, actorUserId);
        if (!scope.hasAccess()) {
            throw new SpedAccessDeniedException("User " + actorUserId + " lacks goal progress access");
        }
        if (schoolIdFilter != null && schoolIdFilter > 0 && scope.hasEnrollmentReach() && !scope.coversSchool(schoolIdFilter)) {
            throw new SpedAccessDeniedException("User " + actorUserId + " cannot view school " + schoolIdFilter);
        }

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(REPORT_SELECT_SQL).append(" WHERE r.grading_period_id = ?");
        params.add(gradingPeriodId);
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND r.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (!appendPlanScope(sql, params, scope, actorUserId, "r.school_id", "r.support_plan_id", "sp.case_manager_user_id")) {
            return List.of();
        }
        sql.append(" ORDER BY st.last_name ASC, st.first_name ASC, r.id ASC");

        JdbcClient jdbc = JdbcClient.create(ds);
        List<ReportHeaderRow> headers = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapReportHeader(rs))
                .list();
        return attachEntries(jdbc, headers);
    }

    // ---- 2. Batch Publish to Parent/Student Portal + PDF SHA-256 Computation ---------------------------

    /** Convenience overload defaulting PDF digest language to {@code "en"}. */
    public BatchPublishProgressResult batchPublishToPortal(
            DataSource ds, String districtName, long actorUserId, long schoolId, long gradingPeriodId) {
        return batchPublishToPortal(ds, districtName, actorUserId, schoolId, gradingPeriodId, "en");
    }

    /**
     * Batch-publishes all {@code draft} and {@code ready} goal progress reports for
     * {@code (schoolId, gradingPeriodId)} within {@code actorUserId}'s scope, rendering each flat
     * {@link GoalProgressDocument} PDF via {@link PdfDocumentRenderer#renderGoalProgress(GoalProgressDocument)},
     * computing {@code pdf_sha256_hex}, and marking {@code status = 'published'}, {@code published_to_portal = 1}.
     *
     * <p>Serialized via {@link AppLockService} key {@code sped:progress:publish:{schoolId}:{gradingPeriodId}} (30s).
     */
    public BatchPublishProgressResult batchPublishToPortal(
            DataSource ds,
            String districtName,
            long actorUserId,
            long schoolId,
            long gradingPeriodId,
            String languageCode) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId <= 0 || gradingPeriodId <= 0) {
            throw new SpedValidationException("schoolId and gradingPeriodId must be positive");
        }
        accessService.requirePermission(ds, actorUserId, SpedAccessService.PERM_PROGRESS_PUBLISH);
        ComplianceScope scope = accessService.resolveComplianceScope(
                ds, actorUserId, SpedAccessService.PERM_PROGRESS_PUBLISH);
        if (!scope.hasAccess() || (scope.hasEnrollmentReach() && !scope.coversSchool(schoolId))) {
            throw new SpedAccessDeniedException(
                    "User " + actorUserId + " lacks progress publish authority for school " + schoolId);
        }
        String pdfLang = normalizePdfLanguage(languageCode);

        JdbcClient precheck = JdbcClient.create(ds);
        loadGradingPeriodRef(precheck, gradingPeriodId)
                .orElseThrow(() -> new SpedNotFoundException("Grading period " + gradingPeriodId + " not found"));

        String lockKey = "sped:progress:publish:" + schoolId + ":" + gradingPeriodId;
        return inAuditedTx(ds, actorUserId, lockKey, PUBLISH_LOCK_TIMEOUT_SECONDS, conn -> {
            JdbcClient txJdbc = JdbcClient.create(ds);
            List<Object> params = new ArrayList<>();
            StringBuilder sql = new StringBuilder(REPORT_SELECT_SQL)
                    .append(" WHERE r.school_id = ? AND r.grading_period_id = ? AND r.status IN (N'draft', N'ready')");
            params.add(schoolId);
            params.add(gradingPeriodId);
            if (scope.caseloadOnly()) {
                sql.append(" AND sp.case_manager_user_id = ?");
                params.add(actorUserId);
            } else if (scope.providerOnly()) {
                if (scope.assignedPlanIds().isEmpty()) {
                    return new BatchPublishProgressResult(schoolId, gradingPeriodId, 0, 0, List.of(), List.of());
                }
                sql.append(" AND r.support_plan_id IN (");
                appendPlaceholders(sql, scope.assignedPlanIds().size());
                sql.append(")");
                params.addAll(scope.assignedPlanIds());
            }
            sql.append(" ORDER BY r.id ASC");

            List<ReportHeaderRow> candidates = txJdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> mapReportHeader(rs))
                    .list();

            List<Long> publishedIds = new ArrayList<>();
            List<String> skippedReasons = new ArrayList<>();

            for (ReportHeaderRow header : candidates) {
                List<GoalProgressEntry> entries = loadEntriesForReport(txJdbc, header.id());
                if (entries.isEmpty()) {
                    skippedReasons.add("Report " + header.id() + " skipped: no goal progress entries recorded");
                    continue;
                }
                GoalProgressReport report = header.withEntries(entries);
                GoalProgressDocument doc = buildGoalProgressDocument(
                        txJdbc, districtName, report, LocalDate.now(ZoneOffset.UTC), pdfLang);
                byte[] pdfBytes = pdfRenderer.renderGoalProgress(doc);
                String sha256Hex = sha256Hex(pdfBytes);

                try (PreparedStatement upd = conn.prepareStatement("""
                        UPDATE dbo.sped_goal_progress_reports
                        SET status = N'published',
                            published_to_portal = 1,
                            published_at = SYSUTCDATETIME(),
                            published_by_user_id = ?,
                            pdf_sha256_hex = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                          AND status IN (N'draft', N'ready')
                        """)) {
                    upd.setLong(1, actorUserId);
                    upd.setString(2, sha256Hex);
                    upd.setLong(3, header.id());
                    int changed = upd.executeUpdate();
                    if (changed > 0) {
                        publishedIds.add(header.id());
                    }
                }
            }

            return new BatchPublishProgressResult(
                    schoolId,
                    gradingPeriodId,
                    publishedIds.size(),
                    skippedReasons.size(),
                    publishedIds,
                    skippedReasons);
        });
    }

    // ---- 3. Staff & Portal PDF Rendering + Guardian Viewed Timestamp -----------------------------------

    /** Renders a flat zero-egress {@link GoalProgressDocument} PDF for an authorized staff member (Tier 2+). */
    public byte[] renderProgressReportPdf(
            DataSource ds, String districtName, long actorUserId, long studentId, long reportId) {
        return renderProgressReportPdf(ds, districtName, actorUserId, studentId, reportId, "en");
    }

    public byte[] renderProgressReportPdf(
            DataSource ds,
            String districtName,
            long actorUserId,
            long studentId,
            long reportId,
            String languageCode) {
        Objects.requireNonNull(ds, "ds");
        String pdfLang = normalizePdfLanguage(languageCode);
        JdbcClient jdbc = JdbcClient.create(ds);
        GoalProgressReport report = loadReportWithEntries(jdbc, reportId)
                .orElseThrow(() -> new SpedNotFoundException("Goal progress report " + reportId + " not found"));
        if (report.studentId() != studentId) {
            throw new SpedNotFoundException("Goal progress report " + reportId + " does not belong to student " + studentId);
        }
        accessService.requirePlanTier(ds, actorUserId, studentId, report.supportPlanId(), SpedAccessTier.FULL_PLAN);

        LocalDate reportDate = resolveReportingDate(report);
        GoalProgressDocument doc = buildGoalProgressDocument(jdbc, districtName, report, reportDate, pdfLang);
        return pdfRenderer.renderGoalProgress(doc);
    }

    /**
     * Portal-safe lookup of published IEP/504 goal progress reports for {@code studentId}.
     * Callers MUST authorize via {@link org.hydrogen.domain.portals.PortalAccessService} first.
     */
    List<PublishedProgressReportSummary> listPublishedReportsForStudentInternal(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT r.id,
                               r.support_plan_id,
                               r.student_id,
                               sp.plan_type,
                               r.grading_period_id,
                               gp.code AS grading_period_code,
                               gp.name AS grading_period_name,
                               gp.starts_on,
                               gp.ends_on,
                               r.published_at,
                               r.pdf_sha256_hex,
                               r.guardian_viewed_at,
                               (SELECT COUNT(*) FROM dbo.sped_goal_progress_entries e
                                WHERE e.progress_report_id = r.id) AS goal_count
                        FROM dbo.sped_goal_progress_reports r
                        JOIN dbo.support_plans sp ON sp.id = r.support_plan_id
                        JOIN dbo.grading_periods gp ON gp.id = r.grading_period_id
                        WHERE r.student_id = ?
                          AND r.status = N'published'
                          AND r.published_to_portal = 1
                        ORDER BY gp.ends_on DESC, r.published_at DESC, r.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> new PublishedProgressReportSummary(
                        rs.getLong("id"),
                        rs.getLong("support_plan_id"),
                        rs.getLong("student_id"),
                        rs.getString("plan_type"),
                        rs.getLong("grading_period_id"),
                        rs.getString("grading_period_code"),
                        rs.getString("grading_period_name"),
                        localDate(rs.getDate("starts_on")),
                        localDate(rs.getDate("ends_on")),
                        utcInstant(rs, "published_at"),
                        rs.getString("pdf_sha256_hex"),
                        utcInstant(rs, "guardian_viewed_at"),
                        rs.getInt("goal_count")))
                .list();
    }

    /**
     * Portal-safe PDF renderer for a published progress report; logs {@code guardian_viewed_at} on first view.
     * Callers MUST authorize via {@link org.hydrogen.domain.portals.PortalAccessService} first.
     */
    byte[] renderPublishedReportPdfForPortal(
            DataSource ds,
            String districtName,
            long actorUserId,
            long studentId,
            long reportId,
            boolean recordViewedTimestamp,
            String languageCode) {
        Objects.requireNonNull(ds, "ds");
        String pdfLang = normalizePdfLanguage(languageCode);
        JdbcClient jdbc = JdbcClient.create(ds);
        GoalProgressReport report = loadReportWithEntries(jdbc, reportId)
                .orElseThrow(() -> new SpedNotFoundException("Goal progress report " + reportId + " not found"));
        if (report.studentId() != studentId || !report.isPublished() || !report.publishedToPortal()) {
            throw new SpedNotFoundException("Published goal progress report " + reportId + " not found for student " + studentId);
        }

        if (recordViewedTimestamp && report.guardianViewedAt() == null) {
            inAuditedTx(ds, actorUserId, null, 0, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.sped_goal_progress_reports
                        SET guardian_viewed_at = COALESCE(guardian_viewed_at, SYSUTCDATETIME()),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                          AND published_to_portal = 1
                        """)) {
                    ps.setLong(1, reportId);
                    ps.executeUpdate();
                    return null;
                }
            });
        }

        LocalDate reportDate = resolveReportingDate(report);
        GoalProgressDocument doc = buildGoalProgressDocument(jdbc, districtName, report, reportDate, pdfLang);
        return pdfRenderer.renderGoalProgress(doc);
    }

    // ---- Document assembly & JDBC helpers --------------------------------------------------------------

    private GoalProgressDocument buildGoalProgressDocument(
            JdbcClient jdbc,
            String districtName,
            GoalProgressReport report,
            LocalDate reportingDate,
            String languageCode) {
        StudentHeader studentHeader = loadStudentHeader(jdbc, report.studentId());
        DistrictHeader districtHeader = loadDistrictHeader(jdbc, districtName, report.schoolId(), report.schoolName());
        String caseManagerName = jdbc.sql("""
                        SELECT u.display_name
                        FROM dbo.support_plans sp
                        LEFT JOIN dbo.users u ON u.id = sp.case_manager_user_id
                        WHERE sp.id = ?
                        """)
                .param(report.supportPlanId())
                .query(String.class)
                .optional()
                .orElse("");

        Map<Long, String> benchmarkSummaryByGoal = loadBenchmarkSummaryByPlan(jdbc, report.supportPlanId());
        List<GoalProgressDocument.GoalProgressLine> lines = new ArrayList<>(report.entries().size());
        int fallbackNum = 1;
        for (GoalProgressEntry e : report.entries()) {
            int goalNum = (e.goalNumber() != null && e.goalNumber() > 0) ? e.goalNumber() : fallbackNum;
            fallbackNum++;
            String dataSummary = "";
            if (e.probeScoreValue() != null) {
                dataSummary = e.probeScoreValue().stripTrailingZeros().toPlainString()
                        + (e.probeScoreUnit() != null && !e.probeScoreUnit().isBlank()
                                ? " " + e.probeScoreUnit()
                                : "");
            }
            lines.add(new GoalProgressDocument.GoalProgressLine(
                    goalNum,
                    e.domain(),
                    e.goalText(),
                    e.targetCriteria() == null ? "" : e.targetCriteria(),
                    e.progressCode(),
                    e.progressLabel(),
                    dataSummary,
                    e.narrative(),
                    benchmarkSummaryByGoal.getOrDefault(e.planGoalId(), "")));
        }

        String planTypeLabel = "plan_504".equalsIgnoreCase(report.planType()) ? "Section 504" : "IEP";
        String gpLabel = (report.gradingPeriodName() != null && !report.gradingPeriodName().isBlank())
                ? report.gradingPeriodName() + " (" + report.gradingPeriodCode() + ")"
                : report.gradingPeriodCode();

        return new GoalProgressDocument(
                districtHeader,
                studentHeader,
                planTypeLabel,
                gpLabel,
                reportingDate,
                caseManagerName == null ? "" : caseManagerName,
                languageCode,
                lines);
    }

    private static Map<Long, String> loadBenchmarkSummaryByPlan(JdbcClient jdbc, long supportPlanId) {
        Map<Long, String> out = new HashMap<>();
        jdbc.sql("""
                        SELECT b.plan_goal_id,
                               COUNT(*) AS total_cnt,
                               SUM(CASE WHEN b.status = N'met' THEN 1 ELSE 0 END) AS met_cnt
                        FROM dbo.plan_goal_benchmarks b
                        JOIN dbo.plan_goals g ON g.id = b.plan_goal_id
                        WHERE g.support_plan_id = ?
                          AND b.active = 1
                        GROUP BY b.plan_goal_id
                        """)
                .param(supportPlanId)
                .query((rs, n) -> {
                    int total = rs.getInt("total_cnt");
                    int met = rs.getInt("met_cnt");
                    if (total > 0) {
                        out.put(rs.getLong("plan_goal_id"), met + " of " + total + " met");
                    }
                    return null;
                })
                .list();
        return out;
    }

    private StudentHeader loadStudentHeader(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT s.first_name,
                               s.last_name,
                               s.birth_date,
                               s.sis_id,
                               COALESCE(s.state_student_id, s.uic) AS state_id,
                               s.grade_level,
                               s.graduation_cohort_year,
                               (SELECT TOP 1 e.start_date
                                  FROM dbo.enrollments e
                                 WHERE e.student_id = s.id AND e.is_primary = 1
                                 ORDER BY e.start_date DESC, e.id DESC) AS entry_date
                        FROM dbo.students s
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    int grad = rs.getInt("graduation_cohort_year");
                    Integer gradYear = rs.wasNull() ? null : grad;
                    Date dob = rs.getDate("birth_date");
                    Date entry = rs.getDate("entry_date");
                    return new StudentHeader(
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            dob == null ? null : dob.toLocalDate(),
                            rs.getString("sis_id"),
                            rs.getString("state_id"),
                            rs.getString("grade_level"),
                            gradYear,
                            entry == null ? null : entry.toLocalDate());
                })
                .optional()
                .orElseThrow(() -> new SpedNotFoundException("Student " + studentId + " not found"));
    }

    private DistrictHeader loadDistrictHeader(
            JdbcClient jdbc, String districtName, long schoolId, String fallbackSchoolName) {
        String resolvedDistrictName = (districtName == null || districtName.isBlank())
                ? jdbc.sql("SELECT TOP 1 name FROM dbo.districts ORDER BY id ASC")
                        .query(String.class)
                        .optional()
                        .orElse("Hydrogen District")
                : districtName;
        record SchoolMeta(String name, String code) {}
        SchoolMeta school = jdbc.sql("SELECT name, state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query((rs, n) -> new SchoolMeta(rs.getString("name"), rs.getString("state_school_code")))
                .optional()
                .orElse(new SchoolMeta(fallbackSchoolName == null ? "" : fallbackSchoolName, ""));
        return new DistrictHeader(resolvedDistrictName, "", school.name(), school.code());
    }

    private record PlanRef(long id, long studentId, long schoolId, String planType) {}

    private record GradingPeriodRef(long id, String code, String name, LocalDate startsOn, LocalDate endsOn) {}

    private record ReportHeaderRow(
            long id,
            long supportPlanId,
            long studentId,
            String studentSisId,
            String studentFirstName,
            String studentLastName,
            long schoolId,
            String schoolName,
            String planType,
            long gradingPeriodId,
            String gradingPeriodCode,
            String gradingPeriodName,
            LocalDate gradingPeriodStartsOn,
            LocalDate gradingPeriodEndsOn,
            String status,
            boolean publishedToPortal,
            Instant publishedAt,
            Long publishedByUserId,
            String publishedByName,
            String pdfSha256Hex,
            Instant guardianViewedAt,
            Instant createdAt,
            Instant updatedAt) {

        GoalProgressReport withEntries(List<GoalProgressEntry> entries) {
            return new GoalProgressReport(
                    id, supportPlanId, studentId, studentSisId, studentFirstName, studentLastName,
                    schoolId, schoolName, planType, gradingPeriodId, gradingPeriodCode, gradingPeriodName,
                    gradingPeriodStartsOn, gradingPeriodEndsOn, status, publishedToPortal, publishedAt,
                    publishedByUserId, publishedByName, pdfSha256Hex, guardianViewedAt, createdAt, updatedAt,
                    entries);
        }
    }

    private Optional<PlanRef> loadPlanRef(JdbcClient jdbc, long planId) {
        return jdbc.sql("SELECT id, student_id, school_id, plan_type FROM dbo.support_plans WHERE id = ?")
                .param(planId)
                .query((rs, n) -> new PlanRef(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getString("plan_type")))
                .optional();
    }

    private Optional<GradingPeriodRef> loadGradingPeriodRef(JdbcClient jdbc, long gpId) {
        return jdbc.sql("SELECT id, code, name, starts_on, ends_on FROM dbo.grading_periods WHERE id = ?")
                .param(gpId)
                .query((rs, n) -> new GradingPeriodRef(
                        rs.getLong("id"),
                        rs.getString("code"),
                        rs.getString("name"),
                        localDate(rs.getDate("starts_on")),
                        localDate(rs.getDate("ends_on"))))
                .optional();
    }

    private Optional<GoalProgressReport> loadReportWithEntries(JdbcClient jdbc, long reportId) {
        Optional<ReportHeaderRow> header = jdbc.sql(REPORT_SELECT_SQL + " WHERE r.id = ?")
                .param(reportId)
                .query((rs, n) -> mapReportHeader(rs))
                .optional();
        if (header.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(header.get().withEntries(loadEntriesForReport(jdbc, reportId)));
    }

    private List<GoalProgressReport> attachEntries(JdbcClient jdbc, List<ReportHeaderRow> headers) {
        List<GoalProgressReport> out = new ArrayList<>(headers.size());
        for (ReportHeaderRow h : headers) {
            out.add(h.withEntries(loadEntriesForReport(jdbc, h.id())));
        }
        return List.copyOf(out);
    }

    private List<GoalProgressEntry> loadEntriesForReport(JdbcClient jdbc, long reportId) {
        return jdbc.sql("""
                        SELECT e.id,
                               e.progress_report_id,
                               e.plan_goal_id,
                               pg.goal_number,
                               pg.domain,
                               pg.goal_text,
                               pg.target_criteria,
                               e.progress_code,
                               e.probe_score_value,
                               e.probe_score_unit,
                               e.narrative,
                               e.recorded_by_user_id,
                               u.display_name AS recorded_by_name,
                               e.recorded_at,
                               e.updated_at
                        FROM dbo.sped_goal_progress_entries e
                        JOIN dbo.plan_goals pg ON pg.id = e.plan_goal_id
                        JOIN dbo.users u ON u.id = e.recorded_by_user_id
                        WHERE e.progress_report_id = ?
                        ORDER BY COALESCE(pg.goal_number, 32767) ASC, pg.sort_order ASC, pg.id ASC
                        """)
                .param(reportId)
                .query((rs, n) -> {
                    int gnRaw = rs.getInt("goal_number");
                    Integer goalNumber = rs.wasNull() ? null : gnRaw;
                    BigDecimal probe = rs.getBigDecimal("probe_score_value");
                    return new GoalProgressEntry(
                            rs.getLong("id"),
                            rs.getLong("progress_report_id"),
                            rs.getLong("plan_goal_id"),
                            goalNumber,
                            rs.getString("domain"),
                            rs.getString("goal_text"),
                            rs.getString("target_criteria"),
                            rs.getString("progress_code"),
                            probe == null ? null : probe.setScale(2, RoundingMode.HALF_UP),
                            rs.getString("probe_score_unit"),
                            rs.getString("narrative"),
                            rs.getLong("recorded_by_user_id"),
                            rs.getString("recorded_by_name"),
                            utcInstant(rs, "recorded_at"),
                            utcInstant(rs, "updated_at"));
                })
                .list();
    }

    private ComplianceScope resolveProgressReadScope(DataSource ds, long actorUserId) {
        ComplianceScope scope = accessService.resolveComplianceScope(
                ds, actorUserId, SpedAccessService.PERM_PROGRESS_MANAGE);
        if (scope.hasAccess()) {
            return scope;
        }
        scope = accessService.resolveComplianceScope(ds, actorUserId, SpedAccessService.PERM_PROGRESS_PUBLISH);
        if (scope.hasAccess()) {
            return scope;
        }
        return accessService.resolveComplianceScope(ds, actorUserId, SpedAccessService.PERM_VIEW_PLANS);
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
                    throw new IllegalStateException("Goal progress database write failed", e);
                }
            });
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            } catch (SQLException e) {
                throw new IllegalStateException("Goal progress database write failed", e);
            }
        });
    }

    private static final String REPORT_SELECT_SQL = """
            SELECT r.id,
                   r.support_plan_id,
                   r.student_id,
                   st.sis_id,
                   st.first_name,
                   st.last_name,
                   r.school_id,
                   sc.name AS school_name,
                   sp.plan_type,
                   r.grading_period_id,
                   gp.code AS grading_period_code,
                   gp.name AS grading_period_name,
                   gp.starts_on AS grading_period_starts_on,
                   gp.ends_on AS grading_period_ends_on,
                   r.status,
                   r.published_to_portal,
                   r.published_at,
                   r.published_by_user_id,
                   pu.display_name AS published_by_name,
                   r.pdf_sha256_hex,
                   r.guardian_viewed_at,
                   r.created_at,
                   r.updated_at
            FROM dbo.sped_goal_progress_reports r
            JOIN dbo.support_plans sp ON sp.id = r.support_plan_id
            JOIN dbo.students st ON st.id = r.student_id
            JOIN dbo.schools sc ON sc.id = r.school_id
            JOIN dbo.grading_periods gp ON gp.id = r.grading_period_id
            LEFT JOIN dbo.users pu ON pu.id = r.published_by_user_id
            """;

    private static ReportHeaderRow mapReportHeader(ResultSet rs) throws SQLException {
        return new ReportHeaderRow(
                rs.getLong("id"),
                rs.getLong("support_plan_id"),
                rs.getLong("student_id"),
                rs.getString("sis_id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("plan_type"),
                rs.getLong("grading_period_id"),
                rs.getString("grading_period_code"),
                rs.getString("grading_period_name"),
                localDate(rs.getDate("grading_period_starts_on")),
                localDate(rs.getDate("grading_period_ends_on")),
                rs.getString("status"),
                rs.getBoolean("published_to_portal"),
                utcInstant(rs, "published_at"),
                nullableLong(rs, "published_by_user_id"),
                rs.getString("published_by_name"),
                rs.getString("pdf_sha256_hex"),
                utcInstant(rs, "guardian_viewed_at"),
                utcInstant(rs, "created_at"),
                utcInstant(rs, "updated_at"));
    }

    private static LocalDate resolveReportingDate(GoalProgressReport report) {
        if (report.publishedAt() != null) {
            return LocalDate.ofInstant(report.publishedAt(), ZoneOffset.UTC);
        }
        if (report.gradingPeriodEndsOn() != null) {
            return report.gradingPeriodEndsOn();
        }
        return LocalDate.now(ZoneOffset.UTC);
    }

    private static String normalizePdfLanguage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "en";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_PDF_LANGUAGES.contains(norm)) {
            throw new SpedValidationException("Goal Progress PDF supports 'en' or 'es'; got: " + raw);
        }
        return norm;
    }

    private static BigDecimal validateProbeScore(BigDecimal raw) {
        if (raw == null) {
            return null;
        }
        BigDecimal scaled = raw.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(MIN_PROBE_SCORE) < 0 || scaled.compareTo(MAX_PROBE_SCORE) > 0) {
            throw new SpedValidationException("probe_score_value out of range");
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

    public static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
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

    private static void setNullableBigDecimal(PreparedStatement ps, int idx, BigDecimal val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.DECIMAL);
        } else {
            ps.setBigDecimal(idx, val);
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
