package org.hydrogen.domain.cafeteria;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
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
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService.StudentCafeteriaAccess;
import org.hydrogen.domain.cafeteria.CafeteriaEligibilityCipherService.EncryptedEnvelope;
import org.hydrogen.domain.cafeteria.CafeteriaModels.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.CarryoverSchedule;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.EligibilityCandidate;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.IncomeEligibilityResult;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.IncomeEntry;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.SelectedVerificationCase;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.VerificationCandidate;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack.VerificationSampleResult;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Core Phase 1 service for Cafeteria POS &amp; Child Nutrition ({@code V026}/{@code V027}):
 * <ul>
 *   <li>District &amp; school Fund 25 settings (including {@code full_pos} vs {@code eligibility_only} mode);</li>
 *   <li>Tier-3 USDA 7 CFR 245.6 Eligibility Desk, CEPI Direct Certification CSV import + fuzzy near-match
 *       review + automatic {@code dbo.household_members} sibling extension;</li>
 *   <li>Encrypted household Meal Benefits / Michigan Education Benefits Form (EBF) applications and
 *       Determining Official review workflow (prospective effective date, precedence-preserving);</li>
 *   <li>30-operating-day prior-year carryover engine using resolved school calendars;</li>
 *   <li>Annual USDA 3% Federal Verification workbench (Oct 1 – Nov 15) and FNS-742 reporting;</li>
 *   <li>Zero-egress Eligibility Determination Notice PDFs ({@link PdfDocumentRenderer});</li>
 *   <li>Live MSDS {@code EconomicallyDisadvantaged} derivation contract;</li>
 *   <li>Student {@code Cafeteria} profile (Tier-1 operational chips + Tier-3 confidential eligibility);</li>
 *   <li>Read-only Parent Portal Meal Benefits card with zero overt identification.</li>
 * </ul>
 */
public class CafeteriaEligibilityService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Long>> LONG_LIST = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final CafeteriaAccessService access;
    private final CafeteriaEligibilityCipherService cipherService;
    private final ChildNutritionCompliancePack nutritionPack;
    private final PdfDocumentRenderer pdfRenderer;
    private final PortalAccessService portalAccess;
    private final Clock clock;
    private final ZoneId districtZone;

    public CafeteriaEligibilityService(
            CafeteriaAccessService access,
            CafeteriaEligibilityCipherService cipherService,
            ChildNutritionCompliancePack nutritionPack,
            PdfDocumentRenderer pdfRenderer,
            PortalAccessService portalAccess) {
        this(access, cipherService, nutritionPack, pdfRenderer, portalAccess,
                Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public CafeteriaEligibilityService(
            CafeteriaAccessService access,
            CafeteriaEligibilityCipherService cipherService,
            ChildNutritionCompliancePack nutritionPack,
            PdfDocumentRenderer pdfRenderer,
            PortalAccessService portalAccess,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.cipherService = Objects.requireNonNull(cipherService, "cipherService");
        this.nutritionPack = Objects.requireNonNull(nutritionPack, "nutritionPack");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    // ---- 1. District & School Settings (Fund 25 & Deployment Mode) -------------------------------------

    public DistrictSettings loadDistrictSettings(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || (!desk.canManageSettings() && !desk.canViewDesk() && !desk.canOpenEligibilityWorkspace())) {
            throw new SecurityException("Not authorized to view cafeteria settings.");
        }
        return readDistrictSettings(JdbcClient.create(ds));
    }

    public DistrictSettings updateDistrictSettings(
            DataSource ds, long actorUserId, UpdateDistrictSettingsRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageSettings()) {
            throw new SecurityException("Not authorized to update district cafeteria settings.");
        }

        String mode = req.posEnabled() ? "full_pos" : "eligibility_only";
        String fund25 = normalizeTrimmed(req.fund25Code(), "Fund 25 code", 16);
        String pinScope = "district".equalsIgnoreCase(req.pinScope()) ? "district" : "school";
        int retention = Math.max(3, Math.min(10, req.retentionFiscalYears()));
        int varianceAlert = Math.max(0, req.shiftVarianceAlertCents());

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_district_settings
                        SET pos_enabled = ?,
                            deployment_mode = ?,
                            state_universal_free_meals = ?,
                            fund_25_code = ?,
                            allow_reimbursable_negative = ?,
                            block_alacarte_below_cents = ?,
                            low_balance_threshold_cents = ?,
                            shift_variance_alert_cents = ?,
                            auto_add_reimbursable_on_scan = ?,
                            pin_scope = ?,
                            retention_fiscal_years = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setBoolean(1, req.posEnabled());
                    ps.setString(2, mode);
                    ps.setBoolean(3, req.stateUniversalFreeMeals());
                    ps.setString(4, fund25);
                    ps.setBoolean(5, req.allowReimbursableNegative());
                    ps.setInt(6, req.blockAlacarteBelowCents());
                    ps.setInt(7, req.lowBalanceThresholdCents());
                    ps.setInt(8, varianceAlert);
                    ps.setBoolean(9, req.autoAddReimbursableOnScan());
                    ps.setString(10, pinScope);
                    ps.setInt(11, retention);
                    ps.setLong(12, actorUserId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update cafeteria district settings", e);
        }
        return readDistrictSettings(JdbcClient.create(ds));
    }

    public List<SchoolSettings> listSchoolSettings(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || (!desk.canManageSettings() && !desk.canOpenEligibilityWorkspace())) {
            throw new SecurityException("Not authorized to view school cafeteria settings.");
        }
        List<SchoolSettings> all = JdbcClient.create(ds)
                .sql("""
                        SELECT sc.id AS school_id, sc.name AS school_name,
                               COALESCE(cs.meal_program_mode, N'standard_nslp') AS meal_program_mode,
                               cs.cep_group_code, cs.cep_isp_pct, cs.cep_free_claiming_pct, cs.cep_cycle_start_year,
                               COALESCE(cs.classroom_lunch_count_enabled, CAST(0 AS BIT)) AS classroom_lunch_count_enabled,
                               cs.lunch_count_cutoff_time,
                               COALESCE(cs.attendance_factor_pct, CAST(93.00 AS DECIMAL(5,2))) AS attendance_factor_pct,
                               COALESCE(cs.breakfast_enabled, CAST(1 AS BIT)) AS breakfast_enabled,
                               COALESCE(cs.lunch_enabled, CAST(1 AS BIT)) AS lunch_enabled,
                               COALESCE(cs.snack_enabled, CAST(0 AS BIT)) AS snack_enabled,
                               COALESCE(cs.supper_enabled, CAST(0 AS BIT)) AS supper_enabled
                        FROM dbo.schools AS sc
                        LEFT JOIN dbo.cafeteria_school_settings AS cs ON cs.school_id = sc.id
                        WHERE sc.active = 1
                        ORDER BY sc.name, sc.id
                        """)
                .query((rs, n) -> {
                    int cepYearRaw = rs.getInt("cep_cycle_start_year");
                    boolean cepYearNull = rs.wasNull();
                    Time cutoffRaw = rs.getTime("lunch_count_cutoff_time");
                    return new SchoolSettings(
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getString("meal_program_mode"),
                            rs.getString("cep_group_code"),
                            rs.getBigDecimal("cep_isp_pct"),
                            rs.getBigDecimal("cep_free_claiming_pct"),
                            cepYearNull ? null : cepYearRaw,
                            rs.getBoolean("classroom_lunch_count_enabled"),
                            cutoffRaw != null ? cutoffRaw.toLocalTime() : LocalTime.of(9, 15),
                            rs.getBigDecimal("attendance_factor_pct"),
                            rs.getBoolean("breakfast_enabled"),
                            rs.getBoolean("lunch_enabled"),
                            rs.getBoolean("snack_enabled"),
                            rs.getBoolean("supper_enabled"));
                })
                .list();
        return all.stream().filter(s -> desk.allowsSchool(s.schoolId())).toList();
    }

    public void updateSchoolSettings(DataSource ds, long actorUserId, UpdateSchoolSettingsRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageSettings() || !desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to update settings for school " + req.schoolId());
        }
        String mode = normalizeMealProgramMode(req.mealProgramMode());
        String cepGroup = req.cepGroupCode() == null || req.cepGroupCode().isBlank() ? null : req.cepGroupCode().trim();
        LocalTime cutoff = req.lunchCountCutoffTime() != null ? req.lunchCountCutoffTime() : LocalTime.of(9, 15);
        BigDecimal attFactor = req.attendanceFactorPct() != null ? req.attendanceFactorPct() : new BigDecimal("93.00");
        if (attFactor.compareTo(new BigDecimal("50.00")) < 0 || attFactor.compareTo(new BigDecimal("100.00")) > 0) {
            throw new IllegalArgumentException("Attendance factor must be between 50.00 and 100.00.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        MERGE dbo.cafeteria_school_settings AS tgt
                        USING (SELECT ? AS school_id) AS src ON tgt.school_id = src.school_id
                        WHEN MATCHED THEN
                            UPDATE SET meal_program_mode = ?,
                                       cep_group_code = ?,
                                       classroom_lunch_count_enabled = ?,
                                       lunch_count_cutoff_time = ?,
                                       attendance_factor_pct = ?,
                                       breakfast_enabled = ?,
                                       lunch_enabled = ?,
                                       snack_enabled = ?,
                                       supper_enabled = ?,
                                       updated_by_user_id = ?,
                                       updated_at = SYSUTCDATETIME()
                        WHEN NOT MATCHED THEN
                            INSERT (school_id, meal_program_mode, cep_group_code, classroom_lunch_count_enabled,
                                    lunch_count_cutoff_time, attendance_factor_pct, breakfast_enabled,
                                    lunch_enabled, snack_enabled, supper_enabled, updated_by_user_id)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        """)) {
                    ps.setLong(1, req.schoolId());
                    ps.setString(2, mode);
                    if (cepGroup == null) ps.setNull(3, Types.NVARCHAR); else ps.setString(3, cepGroup);
                    ps.setBoolean(4, req.classroomLunchCountEnabled());
                    ps.setTime(5, Time.valueOf(cutoff));
                    ps.setBigDecimal(6, attFactor);
                    ps.setBoolean(7, req.breakfastEnabled());
                    ps.setBoolean(8, req.lunchEnabled());
                    ps.setBoolean(9, req.snackEnabled());
                    ps.setBoolean(10, req.supperEnabled());
                    ps.setLong(11, actorUserId);

                    ps.setLong(12, req.schoolId());
                    ps.setString(13, mode);
                    if (cepGroup == null) ps.setNull(14, Types.NVARCHAR); else ps.setString(14, cepGroup);
                    ps.setBoolean(15, req.classroomLunchCountEnabled());
                    ps.setTime(16, Time.valueOf(cutoff));
                    ps.setBigDecimal(17, attFactor);
                    ps.setBoolean(18, req.breakfastEnabled());
                    ps.setBoolean(19, req.lunchEnabled());
                    ps.setBoolean(20, req.snackEnabled());
                    ps.setBoolean(21, req.supperEnabled());
                    ps.setLong(22, actorUserId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save school cafeteria settings", e);
        }
    }

    public List<GlMappingRow> listGlMappings(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || (!desk.canManageSettings() && !desk.canClaimsAndGl())) {
            throw new SecurityException("Not authorized to view Fund 25 GL mappings.");
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, mapping_key, category_code, debit_account_code, credit_account_code, description, active
                        FROM dbo.cafeteria_gl_mappings
                        ORDER BY id
                        """)
                .query((rs, n) -> new GlMappingRow(
                        rs.getLong("id"),
                        rs.getString("mapping_key"),
                        rs.getString("category_code"),
                        rs.getString("debit_account_code"),
                        rs.getString("credit_account_code"),
                        rs.getString("description"),
                        rs.getBoolean("active")))
                .list();
    }

    // ---- 2. Tier-3 Eligibility Desk Dashboard ----------------------------------------------------------

    public EligibilityDeskDashboard loadEligibilityDesk(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = requireTier3Read(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveCurrentYear(jdbc);
        DistrictSettings settings = readDistrictSettings(jdbc);
        LocalDate today = today();

        int nearMatches = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_direct_cert_rows AS r
                        JOIN dbo.cafeteria_direct_cert_batches AS b ON b.id = r.batch_id
                        WHERE b.school_year_id = ? AND r.match_status = N'pending_review'
                        """)
                .param(year.id()).query(Integer.class).optional().orElse(0);

        int appsToReview = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_applications
                        WHERE school_year_id = ? AND final_status IN (N'pending', N'incomplete')
                        """)
                .param(year.id()).query(Integer.class).optional().orElse(0);

        CarryoverDashboard carryover = loadCarryoverMonitor(ds, actorUserId, today);

        int verifOpen = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_verification_cases
                        WHERE school_year_id = ? AND stage <> N'completed'
                        """)
                .param(year.id()).query(Integer.class).optional().orElse(0);

        boolean verifSeason = (today.getMonth() == Month.OCTOBER)
                || (today.getMonth() == Month.NOVEMBER && today.getDayOfMonth() <= 15);

        String expectedCheckpoint = expectedDirectCertCheckpoint(today, year.startsOn());
        boolean checkpointDone = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_direct_cert_batches
                        WHERE school_year_id = ? AND checkpoint_code = ?
                        """)
                .params(year.id(), expectedCheckpoint)
                .query(Integer.class).optional().orElse(0) > 0;

        // Build merged "Next up" queue (near matches + pending apps + open verification cases).
        List<NextUpItem> nextUp = new ArrayList<>();
        List<DirectCertNearMatchRow> topNear = listPendingNearMatchesInternal(jdbc, year.id(), 5);
        for (DirectCertNearMatchRow row : topNear) {
            String name = (row.rawLastName() != null ? row.rawLastName() : "")
                    + ", " + (row.rawFirstName() != null ? row.rawFirstName() : "");
            nextUp.add(new NextUpItem("Direct cert near-match", name.trim(), 0,
                    "Review", "/cafeteria/eligibility/direct-cert"));
        }

        List<ApplicationSummary> topApps = listApplications(ds, actorUserId, "pending", null, null);
        for (ApplicationSummary app : topApps.stream().limit(5).toList()) {
            int age = (int) Math.max(0, ChronoUnit.DAYS.between(
                    app.submittedAt().atZone(districtZone).toLocalDate(), today));
            nextUp.add(new NextUpItem(
                    "michigan_ebf".equals(app.formType()) ? "Education Benefits Form" : "Meal application",
                    app.householdDisplayLabel(),
                    age,
                    "Review",
                    "/cafeteria/eligibility/applications/" + app.id()));
        }

        for (CarryoverMonitorRow cRow : carryover.rows().stream().filter(CarryoverMonitorRow::warningZone).limit(5).toList()) {
            nextUp.add(new NextUpItem(
                    "Carryover expiring",
                    cRow.displayName(),
                    cRow.currentOperatingDay(),
                    "Open carryover",
                    "/cafeteria/eligibility/carryover"));
        }

        if (desk.canManageEligibility()) {
            List<VerificationCaseSummary> openCases = loadVerificationCasesInternal(jdbc, year.id()).stream()
                    .filter(c -> !"completed".equals(c.stage()))
                    .limit(5)
                    .toList();
            for (VerificationCaseSummary vc : openCases) {
                nextUp.add(new NextUpItem(
                        "Verification case",
                        vc.householdDisplayLabel(),
                        0,
                        "Open",
                        "/cafeteria/eligibility/verification"));
            }
        }

        return new EligibilityDeskDashboard(
                year.id(),
                year.name(),
                settings.deploymentMode(),
                nearMatches,
                appsToReview,
                carryover.expiringWithin5DaysCount(),
                verifOpen,
                verifSeason,
                formatCheckpointLabel(expectedCheckpoint),
                checkpointDone,
                nextUp);
    }

    // ---- 3. Direct Certification CSV Import, Fuzzy Match & Sibling Extension ---------------------------

    public DirectCertPageView loadDirectCertPage(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Read(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveCurrentYear(jdbc);

        List<DirectCertBatchSummary> batches = jdbc.sql("""
                        SELECT TOP 10 b.id, b.school_year_id, b.checkpoint_code, b.file_name,
                               b.total_rows, b.matched_count, b.near_match_count,
                               b.sibling_extended_count, b.unmatched_count,
                               COALESCE(u.display_name, N'Staff') AS imported_by_name, b.imported_at
                        FROM dbo.cafeteria_direct_cert_batches AS b
                        LEFT JOIN dbo.users AS u ON u.id = b.imported_by_user_id
                        WHERE b.school_year_id = ?
                        ORDER BY b.imported_at DESC, b.id DESC
                        """)
                .param(year.id())
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp("imported_at");
                    return new DirectCertBatchSummary(
                            rs.getLong("id"),
                            rs.getLong("school_year_id"),
                            rs.getString("checkpoint_code"),
                            rs.getString("file_name"),
                            rs.getInt("total_rows"),
                            rs.getInt("matched_count"),
                            rs.getInt("near_match_count"),
                            rs.getInt("sibling_extended_count"),
                            rs.getInt("unmatched_count"),
                            rs.getString("imported_by_name"),
                            ts != null ? ts.toInstant() : Instant.now());
                })
                .list();

        List<DirectCertNearMatchRow> nearMatches = listPendingNearMatchesInternal(jdbc, year.id(), 100);
        List<SiblingExtensionCandidate> siblingCandidates = findPendingSiblingExtensionsInternal(jdbc, year.id());
        DirectCertBatchSummary lastBatch = batches.isEmpty() ? null : batches.getFirst();

        return new DirectCertPageView(
                year.id(), year.name(), lastBatch, batches, nearMatches, siblingCandidates);
    }

    /**
     * Imports a CEPI MSDS Direct Certification CSV ({@code uic,last_name,first_name,birth_date,program_code,case_number}),
     * auto-matches exact UICs, queues near-matches for clerk confirmation, encrypts case numbers via
     * {@link CafeteriaEligibilityCipherService}, applies prospective USDA determinations, and automatically
     * runs household sibling extensions via {@code dbo.household_members}.
     */
    public DirectCertImportResult importDirectCertCsv(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            String checkpointCode,
            String fileName,
            byte[] csvBytes) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Manage(ds, actorUserId);
        if (csvBytes == null || csvBytes.length == 0) {
            throw new IllegalArgumentException("Direct certification CSV file is empty.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveCurrentYear(jdbc);
        String cleanCheckpoint = normalizeCheckpoint(checkpointCode);
        String cleanFile = (fileName == null || fileName.isBlank()) ? "direct-cert.csv" : fileName.trim();
        if (cleanFile.length() > 200) {
            cleanFile = cleanFile.substring(0, 200);
        }
        String sha256 = sha256Hex(csvBytes);

        List<CsvDirectCertLine> lines = parseDirectCertCsv(new String(csvBytes, StandardCharsets.UTF_8));
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("No data rows found in Direct Certification CSV.");
        }

        List<StudentLookup> activeStudents = loadActiveStudents(jdbc, year.id());
        Map<String, StudentLookup> byStateId = new LinkedHashMap<>();
        for (StudentLookup s : activeStudents) {
            if (s.stateStudentId() != null && !s.stateStudentId().isBlank()) {
                byStateId.put(s.stateStudentId().trim().toLowerCase(Locale.ROOT), s);
            }
        }

        LocalDate determinedOn = today();
        final String finalFileName = cleanFile;
        long batchId;
        try {
            batchId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.cafeteria_direct_cert_batches
                            (school_year_id, checkpoint_code, file_name, sha256_hex, total_rows, imported_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, year.id());
                    ps.setString(2, cleanCheckpoint);
                    ps.setString(3, finalFileName);
                    ps.setString(4, sha256);
                    ps.setInt(5, lines.size());
                    ps.setLong(6, actorUserId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create direct certification batch", e);
        }

        int exactCount = 0;
        int nearCount = 0;
        int unmatchedCount = 0;
        int siblingCount = 0;
        int rowIndex = 0;

        for (CsvDirectCertLine line : lines) {
            rowIndex++;
            String programCode = normalizeProgramCode(line.programCode());
            EncryptedEnvelope caseEnvelope = null;
            if (line.caseNumber() != null && !line.caseNumber().isBlank()) {
                caseEnvelope = cipherService.encrypt(
                        districtSlug,
                        year.id(),
                        CafeteriaEligibilityCipherService.KIND_DIRECT_CERT_CASE,
                        "batch-" + batchId + "-row-" + rowIndex,
                        line.caseNumber().trim());
            }

            StudentLookup exact = line.uic() != null && !line.uic().isBlank()
                    ? byStateId.get(line.uic().trim().toLowerCase(Locale.ROOT))
                    : null;

            Long matchedId = null;
            Long candidateId = null;
            BigDecimal score = BigDecimal.ZERO;
            String matchStatus;

            if (exact != null) {
                matchedId = exact.studentId();
                score = new BigDecimal("100.00");
                matchStatus = "matched";
                exactCount++;
            } else {
                NearMatchCandidate best = findBestNearMatch(line, activeStudents);
                if (best != null) {
                    candidateId = best.student().studentId();
                    score = best.score();
                    matchStatus = "pending_review";
                    nearCount++;
                } else {
                    matchStatus = "unmatched";
                    unmatchedCount++;
                }
            }

            insertDirectCertRow(ds, actorUserId, batchId, matchedId, candidateId, line, programCode,
                    caseEnvelope, score, matchStatus);

            if (matchedId != null) {
                String basisCode = "direct_cert_" + programCode;
                String targetStatus = "medicaid_reduced".equals(programCode)
                        ? ChildNutritionCompliancePack.STATUS_REDUCED
                        : ChildNutritionCompliancePack.STATUS_FREE;
                applyProspectiveEligibility(
                        ds, actorUserId, matchedId, year.id(), targetStatus, basisCode,
                        null, batchId, null, false, null,
                        nutritionPack.isCepIdentifiedBasis(basisCode), determinedOn);

                if (nutritionPack.extendsToHouseholdSiblings(programCode)) {
                    siblingCount += extendEligibilityToSiblings(
                            ds, jdbc, actorUserId, matchedId, year.id(), targetStatus, programCode, batchId, determinedOn);
                }
            }
        }

        // Update batch summary counters.
        try {
            final int fx = exactCount;
            final int fn = nearCount;
            final int fs = siblingCount;
            final int fu = unmatchedCount;
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_direct_cert_batches
                        SET matched_count = ?, near_match_count = ?, sibling_extended_count = ?, unmatched_count = ?
                        WHERE id = ?
                        """)) {
                    ps.setInt(1, fx);
                    ps.setInt(2, fn);
                    ps.setInt(3, fs);
                    ps.setInt(4, fu);
                    ps.setLong(5, batchId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update direct certification batch totals", e);
        }

        return new DirectCertImportResult(
                batchId, cleanCheckpoint, cleanFile, lines.size(), exactCount, nearCount, unmatchedCount, siblingCount);
    }

    public int resolveNearMatch(DataSource ds, long actorUserId, long rowId, boolean confirm) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Manage(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record RowInfo(long id, long batchId, long schoolYearId, Long candidateStudentId, String programCode, String status) {}
        RowInfo row = jdbc.sql("""
                        SELECT r.id, r.batch_id, b.school_year_id, r.candidate_student_id, r.program_code, r.match_status
                        FROM dbo.cafeteria_direct_cert_rows AS r
                        JOIN dbo.cafeteria_direct_cert_batches AS b ON b.id = r.batch_id
                        WHERE r.id = ?
                        """)
                .param(rowId)
                .query((rs, n) -> {
                    long cand = rs.getLong("candidate_student_id");
                    boolean candNull = rs.wasNull();
                    return new RowInfo(
                            rs.getLong("id"), rs.getLong("batch_id"), rs.getLong("school_year_id"),
                            candNull ? null : cand, rs.getString("program_code"), rs.getString("match_status"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Direct certification row not found: " + rowId));

        if (!"pending_review".equals(row.status())) {
            throw new IllegalArgumentException("Direct certification row is already resolved.");
        }

        if (!confirm) {
            try {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.cafeteria_direct_cert_rows
                            SET match_status = N'ignored', resolved_by_user_id = ?, resolved_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        ps.setLong(1, actorUserId);
                        ps.setLong(2, rowId);
                        ps.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to reject near match", e);
            }
            return 0;
        }

        if (row.candidateStudentId() == null) {
            throw new IllegalArgumentException("No candidate student is associated with this near-match row.");
        }

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_direct_cert_rows
                        SET matched_student_id = ?, match_status = N'matched',
                            resolved_by_user_id = ?, resolved_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setLong(1, row.candidateStudentId());
                    ps.setLong(2, actorUserId);
                    ps.setLong(3, rowId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to confirm near match", e);
        }

        String basisCode = "direct_cert_" + row.programCode();
        String targetStatus = "medicaid_reduced".equals(row.programCode())
                ? ChildNutritionCompliancePack.STATUS_REDUCED
                : ChildNutritionCompliancePack.STATUS_FREE;
        LocalDate determinedOn = today();
        applyProspectiveEligibility(
                ds, actorUserId, row.candidateStudentId(), row.schoolYearId(), targetStatus, basisCode,
                null, row.batchId(), null, false, null,
                nutritionPack.isCepIdentifiedBasis(basisCode), determinedOn);

        int extended = 0;
        if (nutritionPack.extendsToHouseholdSiblings(row.programCode())) {
            extended = extendEligibilityToSiblings(
                    ds, jdbc, actorUserId, row.candidateStudentId(), row.schoolYearId(),
                    targetStatus, row.programCode(), row.batchId(), determinedOn);
        }
        return extended;
    }

    public int applyPendingSiblingExtensions(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Manage(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveCurrentYear(jdbc);
        LocalDate determinedOn = today();
        List<SiblingExtensionCandidate> candidates = findPendingSiblingExtensionsInternal(jdbc, year.id());
        int applied = 0;
        for (SiblingExtensionCandidate c : candidates) {
            boolean cepIdentified = !"medicaid_reduced".equalsIgnoreCase(c.sourceProgramCode())
                    && !"direct_cert_medicaid_reduced".equalsIgnoreCase(c.sourceProgramCode());
            boolean updated = applyProspectiveEligibility(
                    ds, actorUserId, c.siblingStudentId(), year.id(),
                    c.targetEligibilityStatus(), "direct_cert_sibling_ext",
                    null, null, c.sourceStudentId(), false, null, cepIdentified, determinedOn);
            if (updated) {
                applied++;
            }
        }
        return applied;
    }

    // ---- 4. Household Applications (FRL & Michigan EBF) ------------------------------------------------

    public long submitApplication(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            SubmitApplicationRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        String channel = "parent_portal".equalsIgnoreCase(req.submissionChannel()) ? "parent_portal" : "paper_desk";
        if ("paper_desk".equals(channel)) {
            requireTier3Manage(ds, actorUserId);
        } else {
            if (!access.isModuleEnabled(ds)) {
                throw new SecurityException("Cafeteria module is disabled.");
            }
            if (req.studentIds().isEmpty()) {
                throw new IllegalArgumentException("At least one student must be listed on a meal benefits application.");
            }
            for (Long studentId : req.studentIds()) {
                if (studentId == null || !portalAccess.authorizeStudentAccess(ds, actorUserId, studentId).allowed()) {
                    throw new SecurityException("Not authorized to submit a meal benefits application for student " + studentId);
                }
            }
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = req.schoolYearId() > 0 ? resolveYearById(jdbc, req.schoolYearId()) : resolveCurrentYear(jdbc);
        String formType = "michigan_ebf".equalsIgnoreCase(req.formType()) ? "michigan_ebf" : "nslp_frl";
        String hhLabel = normalizeTrimmed(req.householdDisplayLabel(), "Household name", 160);
        String lang = (req.languageCode() == null || req.languageCode().isBlank()) ? "en" : req.languageCode().trim().toLowerCase(Locale.ROOT);
        int hhSize = Math.max(1, Math.min(30, req.householdSize()));

        String appNumber = "APP-" + year.startsOn().getYear() + "-"
                + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);

        // Evaluate USDA recommendation in JVM memory before encrypting sensitive payload.
        String recommendation;
        Integer annualIncomeBucket = null;
        String categorical = (req.categoricalProgram() == null || req.categoricalProgram().isBlank())
                ? null : req.categoricalProgram().trim().toLowerCase(Locale.ROOT);

        if (req.signerName() == null || req.signerName().isBlank()) {
            recommendation = ChildNutritionCompliancePack.STATUS_INCOMPLETE;
        } else if (categorical != null && req.categoricalCaseNumber() != null && !req.categoricalCaseNumber().isBlank()) {
            recommendation = ChildNutritionCompliancePack.STATUS_FREE;
        } else {
            List<IncomeEntry> entries = req.incomes().stream()
                    .map(l -> new IncomeEntry(l.memberName(), Math.max(0, l.amountCents()), l.frequency()))
                    .toList();
            IncomeEligibilityResult eval = nutritionPack.evaluateIncomeEligibility(
                    year.startsOn().getYear(), hhSize, entries);
            recommendation = eval.recommendedStatus();
            annualIncomeBucket = eval.normalizedAnnualIncomeCents();
        }

        ApplicationSensitivePayload sensitive = new ApplicationSensitivePayload(
                req.signerName() == null ? "" : req.signerName().trim(),
                req.lastFourSsn() == null ? "" : req.lastFourSsn().trim(),
                req.categoricalCaseNumber() == null ? "" : req.categoricalCaseNumber().trim(),
                categorical == null ? "" : categorical,
                req.adultMemberNames(),
                req.incomes(),
                req.householdNotes() == null ? "" : req.householdNotes().trim());

        String plaintextJson = JSON.writeValueAsString(sensitive);
        EncryptedEnvelope encrypted = cipherService.encrypt(
                districtSlug, year.id(), CafeteriaEligibilityCipherService.KIND_APPLICATION, appNumber, plaintextJson);
        String studentIdsJson = JSON.writeValueAsString(req.studentIds());
        String initialStatus = ChildNutritionCompliancePack.STATUS_INCOMPLETE.equals(recommendation) ? "incomplete" : "pending";

        try {
            Integer finalAnnual = annualIncomeBucket;
            String finalCat = categorical;
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.cafeteria_applications
                            (application_number, school_year_id, form_type, household_id, household_display_label,
                             submitted_by_guardian_user_id, submission_channel, language_code, household_size,
                             computed_recommendation, final_status, student_ids_json,
                             sensitive_payload_ciphertext, kek_version, annual_income_cents_bucket, categorical_basis)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setString(1, appNumber);
                    ps.setLong(2, year.id());
                    ps.setString(3, formType);
                    if (req.householdId() == null) ps.setNull(4, Types.BIGINT); else ps.setLong(4, req.householdId());
                    ps.setString(5, hhLabel);
                    if ("parent_portal".equals(channel)) ps.setLong(6, actorUserId); else ps.setNull(6, Types.BIGINT);
                    ps.setString(7, channel);
                    ps.setString(8, lang);
                    ps.setInt(9, hhSize);
                    ps.setString(10, recommendation);
                    ps.setString(11, initialStatus);
                    ps.setString(12, studentIdsJson);
                    ps.setString(13, encrypted.ciphertextJson());
                    ps.setString(14, encrypted.kekVersion());
                    if (finalAnnual == null) ps.setNull(15, Types.INTEGER); else ps.setInt(15, finalAnnual);
                    if (finalCat == null) ps.setNull(16, Types.NVARCHAR); else ps.setString(16, finalCat);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save household meal benefits application", e);
        }
    }

    public List<ApplicationSummary> listApplications(
            DataSource ds, long actorUserId, String statusFilter, String formTypeFilter, String search) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Read(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveCurrentYear(jdbc);

        List<ApplicationSummary> all = jdbc.sql("""
                        SELECT id, application_number, school_year_id, form_type, household_display_label,
                               household_size, submission_channel, language_code, computed_recommendation,
                               final_status, verification_status, student_ids_json, submitted_at, reviewed_at
                        FROM dbo.cafeteria_applications
                        WHERE school_year_id = ?
                        ORDER BY submitted_at DESC, id DESC
                        """)
                .param(year.id())
                .query((rs, n) -> {
                    List<Long> stuIds = parseLongList(rs.getString("student_ids_json"));
                    Timestamp subTs = rs.getTimestamp("submitted_at");
                    Timestamp revTs = rs.getTimestamp("reviewed_at");
                    return new ApplicationSummary(
                            rs.getLong("id"),
                            rs.getString("application_number"),
                            rs.getLong("school_year_id"),
                            rs.getString("form_type"),
                            rs.getString("household_display_label"),
                            stuIds.size(),
                            rs.getInt("household_size"),
                            rs.getString("submission_channel"),
                            rs.getString("language_code"),
                            rs.getString("computed_recommendation"),
                            rs.getString("final_status"),
                            rs.getString("verification_status"),
                            subTs != null ? subTs.toInstant() : Instant.now(),
                            revTs != null ? revTs.toInstant() : null);
                })
                .list();

        String stFilter = statusFilter == null ? "" : statusFilter.trim().toLowerCase(Locale.ROOT);
        String ftFilter = formTypeFilter == null ? "" : formTypeFilter.trim().toLowerCase(Locale.ROOT);
        String q = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);

        return all.stream()
                .filter(a -> stFilter.isEmpty() || stFilter.equals(a.finalStatus()))
                .filter(a -> ftFilter.isEmpty() || ftFilter.equals(a.formType()))
                .filter(a -> q.isEmpty()
                        || a.householdDisplayLabel().toLowerCase(Locale.ROOT).contains(q)
                        || a.applicationNumber().toLowerCase(Locale.ROOT).contains(q))
                .toList();
    }

    public ApplicationDetail loadApplicationDetail(
            DataSource ds, String districtSlug, long actorUserId, long applicationId) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Read(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record RawApp(
                ApplicationSummary summary,
                String studentIdsJson,
                String ciphertext,
                String reviewerNote,
                String reviewedByName) {}

        RawApp raw = jdbc.sql("""
                        SELECT a.id, a.application_number, a.school_year_id, a.form_type, a.household_display_label,
                               a.household_size, a.submission_channel, a.language_code, a.computed_recommendation,
                               a.final_status, a.verification_status, a.student_ids_json,
                               a.sensitive_payload_ciphertext, a.reviewer_note, a.submitted_at, a.reviewed_at,
                               u.display_name AS reviewed_by_name
                        FROM dbo.cafeteria_applications AS a
                        LEFT JOIN dbo.users AS u ON u.id = a.reviewed_by_user_id
                        WHERE a.id = ?
                        """)
                .param(applicationId)
                .query((rs, n) -> {
                    String sJson = rs.getString("student_ids_json");
                    List<Long> stuIds = parseLongList(sJson);
                    Timestamp subTs = rs.getTimestamp("submitted_at");
                    Timestamp revTs = rs.getTimestamp("reviewed_at");
                    ApplicationSummary summary = new ApplicationSummary(
                            rs.getLong("id"),
                            rs.getString("application_number"),
                            rs.getLong("school_year_id"),
                            rs.getString("form_type"),
                            rs.getString("household_display_label"),
                            stuIds.size(),
                            rs.getInt("household_size"),
                            rs.getString("submission_channel"),
                            rs.getString("language_code"),
                            rs.getString("computed_recommendation"),
                            rs.getString("final_status"),
                            rs.getString("verification_status"),
                            subTs != null ? subTs.toInstant() : Instant.now(),
                            revTs != null ? revTs.toInstant() : null);
                    return new RawApp(
                            summary, sJson, rs.getString("sensitive_payload_ciphertext"),
                            rs.getString("reviewer_note"), rs.getString("reviewed_by_name"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Application not found: " + applicationId));

        String plaintextJson = cipherService.decrypt(
                districtSlug,
                raw.summary().schoolYearId(),
                CafeteriaEligibilityCipherService.KIND_APPLICATION,
                raw.summary().applicationNumber(),
                raw.ciphertext());
        ApplicationSensitivePayload payload = JSON.readValue(plaintextJson, ApplicationSensitivePayload.class);

        List<ApplicationStudentLink> matched = loadApplicationStudents(jdbc, parseLongList(raw.studentIdsJson()));
        return new ApplicationDetail(
                raw.summary(), matched, payload, raw.reviewerNote(), raw.reviewedByName(), today());
    }

    public void reviewApplication(
            DataSource ds, long actorUserId, long applicationId, ReviewApplicationRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        requireTier3Manage(ds, actorUserId);

        String decision = normalizeApplicationDecision(req.decisionStatus());
        String note = req.reviewerNote() == null ? null : req.reviewerNote().trim();
        JdbcClient jdbc = JdbcClient.create(ds);

        record AppRow(long id, long schoolYearId, String formType, String studentIdsJson, String categoricalBasis) {}
        AppRow app = jdbc.sql("""
                        SELECT id, school_year_id, form_type, student_ids_json, categorical_basis
                        FROM dbo.cafeteria_applications
                        WHERE id = ?
                        """)
                .param(applicationId)
                .query((rs, n) -> new AppRow(
                        rs.getLong("id"), rs.getLong("school_year_id"), rs.getString("form_type"),
                        rs.getString("student_ids_json"), rs.getString("categorical_basis")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Application not found: " + applicationId));

        Timestamp reviewedAtUtc = Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_applications
                        SET final_status = ?,
                            reviewer_note = ?,
                            reviewed_by_user_id = ?,
                            reviewed_at = ?,
                            notice_sent_at = CASE WHEN ? IN (N'approved_free', N'approved_reduced', N'denied_paid')
                                                  THEN ? ELSE notice_sent_at END,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, decision);
                    if (note == null || note.isEmpty()) ps.setNull(2, Types.NVARCHAR); else ps.setString(2, note);
                    ps.setLong(3, actorUserId);
                    ps.setTimestamp(4, reviewedAtUtc);
                    ps.setString(5, decision);
                    ps.setTimestamp(6, reviewedAtUtc);
                    ps.setLong(7, applicationId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record application review decision", e);
        }

        if ("approved_free".equals(decision) || "approved_reduced".equals(decision) || "denied_paid".equals(decision)) {
            String eligStatus = switch (decision) {
                case "approved_free" -> ChildNutritionCompliancePack.STATUS_FREE;
                case "approved_reduced" -> ChildNutritionCompliancePack.STATUS_REDUCED;
                default -> ChildNutritionCompliancePack.STATUS_PAID;
            };
            String basis;
            if ("denied_paid".equals(decision)) {
                basis = "paid_default";
            } else if (app.categoricalBasis() != null && !app.categoricalBasis().isBlank()) {
                basis = "app_categorical";
            } else if ("michigan_ebf".equals(app.formType())) {
                basis = "ebf_income";
            } else {
                basis = "app_income";
            }
            LocalDate effectiveFrom = today();
            for (Long studentId : parseLongList(app.studentIdsJson())) {
                applyProspectiveEligibility(
                        ds, actorUserId, studentId, app.schoolYearId(), eligStatus, basis,
                        applicationId, null, null, false, null, false, effectiveFrom);
            }
        }
    }

    // ---- 5. 30-Operating-Day Prior-Year Carryover ------------------------------------------------------

    /**
     * Rolls over active prior-year Free/Reduced students into {@code currentSchoolYearId} with
     * {@code is_carryover = 1} and {@code carryover_expires_on} set to each school's 30th operating day.
     */
    public int runCarryoverRollover(
            DataSource ds, long actorUserId, long priorSchoolYearId, long currentSchoolYearId) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Manage(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo currentYear = resolveYearById(jdbc, currentSchoolYearId);

        record PriorRow(long studentId, long schoolId, String eligibilityStatus) {}
        List<PriorRow> priorEligible = jdbc.sql("""
                        SELECT ce.student_id, e.school_id, ce.eligibility_status
                        FROM dbo.cafeteria_student_eligibility AS ce
                        JOIN dbo.enrollments AS e
                          ON e.student_id = ce.student_id
                         AND e.school_year_id = ?
                         AND e.is_primary = 1
                         AND e.end_date IS NULL
                        WHERE ce.school_year_id = ?
                          AND ce.active = 1
                          AND ce.eligibility_status IN (N'free', N'reduced')
                          AND NOT EXISTS (
                              SELECT 1 FROM dbo.cafeteria_student_eligibility AS cur
                              WHERE cur.student_id = ce.student_id
                                AND cur.school_year_id = ?
                                AND cur.active = 1
                          )
                        """)
                .params(currentSchoolYearId, priorSchoolYearId, currentSchoolYearId)
                .query((rs, n) -> new PriorRow(
                        rs.getLong("student_id"), rs.getLong("school_id"), rs.getString("eligibility_status")))
                .list();

        Map<Long, CarryoverSchedule> scheduleCache = new LinkedHashMap<>();
        int created = 0;
        for (PriorRow row : priorEligible) {
            CarryoverSchedule schedule = scheduleCache.computeIfAbsent(
                    row.schoolId(),
                    schId -> computeCarryoverForSchool(jdbc, currentYear, schId));
            boolean applied = applyProspectiveEligibility(
                    ds, actorUserId, row.studentId(), currentSchoolYearId,
                    row.eligibilityStatus(), "carryover",
                    null, null, null, true, schedule.expiresOn(),
                    false, currentYear.startsOn());
            if (applied) {
                created++;
            }
        }
        return created;
    }

    public CarryoverDashboard loadCarryoverMonitor(DataSource ds, long actorUserId, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Read(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveCurrentYear(jdbc);
        LocalDate refDate = asOfDate != null ? asOfDate : today();

        record RawCarry(long eligId, long studentId, String sisId, String first, String last,
                        long schoolId, String schoolName, String grade, LocalDate expiresOn) {}
        List<RawCarry> rawRows = jdbc.sql("""
                        SELECT ce.id AS elig_id, ce.student_id, st.sis_id, st.first_name, st.last_name,
                               st.school_id, sc.name AS school_name, st.grade_level, ce.carryover_expires_on
                        FROM dbo.cafeteria_student_eligibility AS ce
                        JOIN dbo.students AS st ON st.id = ce.student_id
                        JOIN dbo.schools AS sc ON sc.id = st.school_id
                        WHERE ce.school_year_id = ?
                          AND ce.active = 1
                          AND ce.is_carryover = 1
                        ORDER BY ce.carryover_expires_on ASC, st.last_name, st.first_name
                        """)
                .param(year.id())
                .query((rs, n) -> {
                    Date exp = rs.getDate("carryover_expires_on");
                    return new RawCarry(
                            rs.getLong("elig_id"), rs.getLong("student_id"), rs.getString("sis_id"),
                            rs.getString("first_name"), rs.getString("last_name"),
                            rs.getLong("school_id"), rs.getString("school_name"), rs.getString("grade_level"),
                            exp != null ? exp.toLocalDate() : year.startsOn().plusDays(42));
                })
                .list();

        int renewedCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_student_eligibility
                        WHERE school_year_id = ? AND active = 1 AND is_carryover = 0
                          AND eligibility_status IN (N'free', N'reduced')
                        """)
                .param(year.id()).query(Integer.class).optional().orElse(0);

        Map<Long, List<LocalDate>> calendarCache = new LinkedHashMap<>();
        List<CarryoverMonitorRow> monitorRows = new ArrayList<>(rawRows.size());
        int expiringSoon = 0;

        for (RawCarry r : rawRows) {
            List<LocalDate> opDays = calendarCache.computeIfAbsent(
                    r.schoolId(), sId -> resolveOperatingDates(jdbc, year, sId));
            int elapsed = (int) opDays.stream().filter(d -> !d.isAfter(refDate)).count();
            int currentDay = Math.min(ChildNutritionCompliancePack.DEFAULT_CARRYOVER_OPERATING_DAYS, Math.max(1, elapsed));
            int remaining = (int) opDays.stream()
                    .filter(d -> d.isAfter(refDate) && !d.isAfter(r.expiresOn()))
                    .count();
            boolean warning = remaining <= ChildNutritionCompliancePack.DEFAULT_CARRYOVER_WARNING_DAYS;
            if (warning) {
                expiringSoon++;
            }
            monitorRows.add(new CarryoverMonitorRow(
                    r.eligId(), r.studentId(), r.sisId(), r.last() + ", " + r.first(),
                    r.schoolId(), r.schoolName(), r.grade(),
                    currentDay, ChildNutritionCompliancePack.DEFAULT_CARRYOVER_OPERATING_DAYS,
                    r.expiresOn(), remaining, warning));
        }

        return new CarryoverDashboard(
                year.id(), year.name(), monitorRows.size(), expiringSoon, renewedCount, monitorRows);
    }

    public int expireElapsedCarryovers(DataSource ds, long actorUserId, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Manage(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveCurrentYear(jdbc);
        LocalDate refDate = asOfDate != null ? asOfDate : today();

        List<Long> expiredStudents = jdbc.sql("""
                        SELECT student_id
                        FROM dbo.cafeteria_student_eligibility
                        WHERE school_year_id = ?
                          AND active = 1
                          AND is_carryover = 1
                          AND carryover_expires_on < ?
                        """)
                .params(year.id(), Date.valueOf(refDate))
                .query(Long.class)
                .list();

        int transitioned = 0;
        for (Long studentId : expiredStudents) {
            forceTransitionEligibility(
                    ds, actorUserId, studentId, year.id(),
                    ChildNutritionCompliancePack.STATUS_PAID, "paid_default",
                    null, null, null, false, null, false, refDate);
            transitioned++;
        }
        return transitioned;
    }

    // ---- 6. USDA 3% Federal Verification Workbench (Oct 1 - Nov 15 & FNS-742) --------------------------

    public VerificationSampleResult drawVerificationSample(
            DataSource ds, long actorUserId, Long schoolYearId, String samplingMethod, long seed) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Manage(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = schoolYearId != null ? resolveYearById(jdbc, schoolYearId) : resolveCurrentYear(jdbc);

        // October 1 pool (7 CFR 245.6a(c)(3)): approved income/categorical NSLP applications approved on
        // or before October 1 of the school year (exclude CEP-only michigan_ebf and post-Oct-1 approvals).
        LocalDate oct1 = LocalDate.of(year.startsOn().getYear(), Month.OCTOBER, 1);
        Timestamp oct1ExclusiveUtc = Timestamp.valueOf(LocalDateTime.ofInstant(
                oct1.plusDays(1).atStartOfDay(districtZone).toInstant(), ZoneOffset.UTC));
        List<VerificationCandidate> pool = jdbc.sql("""
                        SELECT id, application_number, final_status, household_size,
                               COALESCE(annual_income_cents_bucket, 0) AS annual_income_cents,
                               CASE WHEN categorical_basis IS NOT NULL AND LEN(categorical_basis) > 0
                                    THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS categorical_bypass
                        FROM dbo.cafeteria_applications
                        WHERE school_year_id = ?
                          AND form_type = N'nslp_frl'
                          AND final_status IN (N'approved_free', N'approved_reduced')
                          AND verification_status = N'not_selected'
                          AND COALESCE(reviewed_at, submitted_at) < ?
                        ORDER BY id
                        """)
                .params(year.id(), oct1ExclusiveUtc)
                .query((rs, n) -> new VerificationCandidate(
                        rs.getLong("id"),
                        rs.getString("application_number"),
                        "approved_free".equals(rs.getString("final_status"))
                                ? ChildNutritionCompliancePack.STATUS_FREE
                                : ChildNutritionCompliancePack.STATUS_REDUCED,
                        rs.getInt("household_size"),
                        rs.getInt("annual_income_cents"),
                        rs.getBoolean("categorical_bypass")))
                .list();

        VerificationSampleResult result = nutritionPack.selectVerificationSample(
                year.startsOn().getYear(), samplingMethod, seed, pool);

        int seq = 0;
        for (SelectedVerificationCase sc : result.selectedCases()) {
            seq++;
            String caseCode = "VER-" + year.startsOn().getYear() + "-" + String.format(Locale.ROOT, "%03d", seq);
            try {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.cafeteria_verification_cases
                                (school_year_id, application_id, case_code, sampling_method, sampling_seed,
                                 error_prone, original_status, stage, assigned_user_id)
                            VALUES (?, ?, ?, ?, ?, ?, ?, N'selected', ?)
                            """)) {
                        ps.setLong(1, year.id());
                        ps.setLong(2, sc.applicationId());
                        ps.setString(3, caseCode);
                        ps.setString(4, result.samplingMethod());
                        ps.setLong(5, seed);
                        ps.setBoolean(6, sc.errorProne());
                        ps.setString(7, sc.currentStatus());
                        ps.setLong(8, actorUserId);
                        ps.executeUpdate();
                    }
                    try (PreparedStatement up = conn.prepareStatement("""
                            UPDATE dbo.cafeteria_applications
                            SET verification_status = N'selected', updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        up.setLong(1, sc.applicationId());
                        up.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to persist verification case", e);
            }
        }
        return result;
    }

    public VerificationDashboard loadVerificationDashboard(DataSource ds, long actorUserId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Read(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = schoolYearId != null ? resolveYearById(jdbc, schoolYearId) : resolveCurrentYear(jdbc);
        List<VerificationCaseSummary> cases = loadVerificationCasesInternal(jdbc, year.id());

        LocalDate today = today();
        LocalDate deadline = LocalDate.of(year.startsOn().getYear(), Month.NOVEMBER, 15);
        int daysRemaining = (int) ChronoUnit.DAYS.between(today, deadline);
        boolean urgent = daysRemaining <= 14;

        int responsesIn = 0;
        int noResponse = 0;
        int adverseDue = 0;
        for (VerificationCaseSummary c : cases) {
            if (c.responseReceivedOn() != null || "response_received".equals(c.stage()) || "completed".equals(c.stage())) {
                responsesIn++;
            } else {
                noResponse++;
            }
            if ("adverse_notice".equals(c.stage())) {
                adverseDue++;
            }
        }

        return new VerificationDashboard(
                year.id(), year.name(), deadline, daysRemaining, urgent,
                cases.size(), responsesIn, noResponse, adverseDue, cases);
    }

    /** Records the mandatory USDA 7 CFR 245.6a(f)(6) follow-up contact timestamp on a verification case. */
    public void recordVerificationFollowUp(DataSource ds, long actorUserId, long caseId, String notes) {
        updateVerificationCase(ds, actorUserId, caseId, "followup", null, notes);
    }

    /**
     * Records a 10-calendar-day advance written adverse-action notice (USDA 7 CFR 245.6a(j)) on a
     * verification case. Rejects any {@code effectiveOn} earlier than {@code noticeSentOn + 10 days}.
     */
    public void sendVerificationAdverseNotice(
            DataSource ds,
            long actorUserId,
            long caseId,
            LocalDate noticeSentOn,
            LocalDate effectiveOn,
            String notes) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Manage(ds, actorUserId);
        LocalDate sentDate = noticeSentOn != null ? noticeSentOn : today();
        LocalDate effDate = effectiveOn != null ? effectiveOn : sentDate.plusDays(10);
        if (effDate.isBefore(sentDate.plusDays(10))) {
            throw new IllegalArgumentException(
                    "USDA 7 CFR 245.6a(j) requires at least 10 calendar days advance adverse-action notice "
                            + "(effective date must be on or after " + sentDate.plusDays(10) + ").");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Long applicationId = jdbc.sql("SELECT application_id FROM dbo.cafeteria_verification_cases WHERE id = ?")
                .param(caseId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Verification case not found: " + caseId));

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_verification_cases
                        SET stage = N'adverse_notice',
                            adverse_notice_sent_on = ?,
                            adverse_effective_on = ?,
                            notes = COALESCE(?, notes),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setDate(1, Date.valueOf(sentDate));
                    ps.setDate(2, Date.valueOf(effDate));
                    if (notes == null || notes.isBlank()) ps.setNull(3, Types.NVARCHAR); else ps.setString(3, notes.trim());
                    ps.setLong(4, caseId);
                    ps.executeUpdate();
                }
                try (PreparedStatement up = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_applications
                        SET verification_status = N'adverse_notice_sent',
                            verification_adverse_due_on = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    up.setDate(1, Date.valueOf(effDate));
                    up.setLong(2, applicationId);
                    up.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to send verification adverse-action notice", e);
        }
    }

    /** Resolves a verification case with final outcome, enforcing follow-up and 10-day adverse-notice gates. */
    public void resolveVerificationCase(
            DataSource ds, long actorUserId, long caseId, String finalResult, String notes) {
        if (finalResult == null || finalResult.isBlank()) {
            throw new IllegalArgumentException("A final verification result is required.");
        }
        updateVerificationCase(ds, actorUserId, caseId, "completed", finalResult, notes);
    }

    public void updateVerificationCase(
            DataSource ds,
            long actorUserId,
            long caseId,
            String stage,
            String finalResult,
            String notes) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Manage(ds, actorUserId);
        String cleanStage = normalizeVerificationStage(stage);
        String cleanResult = (finalResult == null || finalResult.isBlank()) ? null : normalizeVerificationResult(finalResult);
        LocalDate today = today();
        Timestamp nowUtc = Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        LocalDate adverseEffective = "adverse_notice".equals(cleanStage) ? today.plusDays(10) : null;

        JdbcClient jdbc = JdbcClient.create(ds);
        record CaseLink(
                long id,
                long applicationId,
                long schoolYearId,
                String studentIdsJson,
                Timestamp followUpContactAt,
                LocalDate adverseNoticeSentOn,
                LocalDate adverseEffectiveOn) {}
        CaseLink link = jdbc.sql("""
                        SELECT vc.id, vc.application_id, vc.school_year_id, a.student_ids_json,
                               vc.follow_up_contact_at, vc.adverse_notice_sent_on, vc.adverse_effective_on
                        FROM dbo.cafeteria_verification_cases AS vc
                        JOIN dbo.cafeteria_applications AS a ON a.id = vc.application_id
                        WHERE vc.id = ?
                        """)
                .param(caseId)
                .query((rs, n) -> new CaseLink(
                        rs.getLong("id"),
                        rs.getLong("application_id"),
                        rs.getLong("school_year_id"),
                        rs.getString("student_ids_json"),
                        rs.getTimestamp("follow_up_contact_at"),
                        toLocalDate(rs.getDate("adverse_notice_sent_on")),
                        toLocalDate(rs.getDate("adverse_effective_on"))))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Verification case not found: " + caseId));

        if ("completed".equals(cleanStage) && cleanResult != null) {
            // 7 CFR 245.6a(f)(6): mandatory documented follow-up contact before non-response termination.
            if ("no_response_to_paid".equals(cleanResult) && link.followUpContactAt() == null) {
                throw new IllegalStateException(
                        "USDA 7 CFR 245.6a(f)(6) requires a documented follow-up contact before terminating "
                                + "meal benefits for non-response.");
            }
            // 7 CFR 245.6a(j): mandatory 10-calendar-day advance adverse-action notice before benefit reduction/termination.
            if (isAdverseVerificationResult(cleanResult)) {
                if (link.adverseNoticeSentOn() == null || link.adverseEffectiveOn() == null) {
                    throw new IllegalStateException(
                            "USDA 7 CFR 245.6a(j) requires a written adverse-action notice at least 10 calendar days "
                                    + "before reducing or terminating Free/Reduced meal benefits.");
                }
                LocalDate minEffective = link.adverseNoticeSentOn().plusDays(10);
                if (link.adverseEffectiveOn().isBefore(minEffective)) {
                    throw new IllegalStateException(
                            "USDA 7 CFR 245.6a(j) requires adverse_effective_on (" + link.adverseEffectiveOn()
                                    + ") to be at least 10 calendar days after adverse_notice_sent_on ("
                                    + link.adverseNoticeSentOn() + ").");
                }
                if (today.isBefore(link.adverseEffectiveOn())) {
                    throw new IllegalStateException(
                            "Cannot reduce or terminate meal benefits before the 10-calendar-day adverse notice "
                                    + "effective date (" + link.adverseEffectiveOn() + ").");
                }
            }
        }

        String appVerifStatus = switch (cleanStage) {
            case "first_request", "followup" -> "notice_sent";
            case "adverse_notice" -> "adverse_notice_sent";
            case "completed" -> switch (cleanResult == null ? "no_change" : cleanResult) {
                case "no_change" -> "verified_no_change";
                case "no_response_to_paid" -> "terminated_no_response";
                default -> "verified_changed";
            };
            default -> "selected";
        };

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_verification_cases
                        SET stage = ?,
                            first_request_sent_on = CASE WHEN ? = N'first_request' AND first_request_sent_on IS NULL THEN ? ELSE first_request_sent_on END,
                            followup_sent_on = CASE WHEN ? = N'followup' AND followup_sent_on IS NULL THEN ? ELSE followup_sent_on END,
                            follow_up_contact_at = CASE WHEN ? = N'followup' AND follow_up_contact_at IS NULL THEN ? ELSE follow_up_contact_at END,
                            response_received_on = CASE WHEN ? = N'response_received' AND response_received_on IS NULL THEN ? ELSE response_received_on END,
                            adverse_notice_sent_on = CASE WHEN ? = N'adverse_notice' AND adverse_notice_sent_on IS NULL THEN ? ELSE adverse_notice_sent_on END,
                            adverse_effective_on = COALESCE(?, adverse_effective_on),
                            final_result = COALESCE(?, final_result),
                            notes = COALESCE(?, notes),
                            completed_by_user_id = CASE WHEN ? = N'completed' THEN ? ELSE completed_by_user_id END,
                            completed_at = CASE WHEN ? = N'completed' THEN SYSUTCDATETIME() ELSE completed_at END,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, cleanStage);
                    ps.setString(2, cleanStage);
                    ps.setDate(3, Date.valueOf(today));
                    ps.setString(4, cleanStage);
                    ps.setDate(5, Date.valueOf(today));
                    ps.setString(6, cleanStage);
                    ps.setTimestamp(7, nowUtc);
                    ps.setString(8, cleanStage);
                    ps.setDate(9, Date.valueOf(today));
                    ps.setString(10, cleanStage);
                    ps.setDate(11, Date.valueOf(today));
                    if (adverseEffective == null) ps.setNull(12, Types.DATE); else ps.setDate(12, Date.valueOf(adverseEffective));
                    if (cleanResult == null) ps.setNull(13, Types.NVARCHAR); else ps.setString(13, cleanResult);
                    if (notes == null || notes.isBlank()) ps.setNull(14, Types.NVARCHAR); else ps.setString(14, notes.trim());
                    ps.setString(15, cleanStage);
                    ps.setLong(16, actorUserId);
                    ps.setString(17, cleanStage);
                    ps.setLong(18, caseId);
                    ps.executeUpdate();
                }
                try (PreparedStatement up = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_applications
                        SET verification_status = ?,
                            verification_adverse_due_on = COALESCE(?, verification_adverse_due_on),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    up.setString(1, appVerifStatus);
                    if (adverseEffective == null) up.setNull(2, Types.DATE); else up.setDate(2, Date.valueOf(adverseEffective));
                    up.setLong(3, link.applicationId());
                    up.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update verification case", e);
        }

        // If verification completed with a benefit change, transition enrolled students prospectively.
        if ("completed".equals(cleanStage) && cleanResult != null && !"no_change".equals(cleanResult)) {
            String newStatus = switch (cleanResult) {
                case "free_to_reduced" -> ChildNutritionCompliancePack.STATUS_REDUCED;
                case "reduced_to_free" -> ChildNutritionCompliancePack.STATUS_FREE;
                default -> ChildNutritionCompliancePack.STATUS_PAID;
            };
            for (Long studentId : parseLongList(link.studentIdsJson())) {
                forceTransitionEligibility(
                        ds, actorUserId, studentId, link.schoolYearId(),
                        newStatus, "verification_adjusted", link.applicationId(),
                        null, null, false, null, false, today);
            }
        }
    }

    private static boolean isAdverseVerificationResult(String result) {
        return "free_to_reduced".equals(result)
                || "free_to_paid".equals(result)
                || "reduced_to_paid".equals(result)
                || "no_response_to_paid".equals(result);
    }

    public Fns742Summary buildFns742Summary(DataSource ds, long actorUserId, Long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Read(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = schoolYearId != null ? resolveYearById(jdbc, schoolYearId) : resolveCurrentYear(jdbc);
        List<VerificationCaseSummary> cases = loadVerificationCasesInternal(jdbc, year.id());

        String method = cases.isEmpty() ? ChildNutritionCompliancePack.VERIF_STANDARD_3PCT_ERROR_PRONE : cases.getFirst().samplingMethod();
        int noChange = 0, f2r = 0, f2p = 0, r2f = 0, r2p = 0, noResp = 0, pending = 0;
        for (VerificationCaseSummary c : cases) {
            if (!"completed".equals(c.stage()) || c.finalResult() == null) {
                pending++;
            } else {
                switch (c.finalResult()) {
                    case "no_change" -> noChange++;
                    case "free_to_reduced" -> f2r++;
                    case "free_to_paid" -> f2p++;
                    case "reduced_to_free" -> r2f++;
                    case "reduced_to_paid" -> r2p++;
                    case "no_response_to_paid" -> noResp++;
                    default -> pending++;
                }
            }
        }
        return new Fns742Summary(
                year.id(), year.name(), method, cases.size(),
                noChange, f2r, f2p, r2f, r2p, noResp, pending);
    }

    // ---- 7. Zero-Egress Determination Notice PDFs (hydrogen-documents) ---------------------------------

    public byte[] renderApplicationDeterminationNoticePdf(
            DataSource ds, long actorUserId, String districtName, long applicationId) {
        Objects.requireNonNull(ds, "ds");
        requireTier3Read(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record AppNotice(String appNumber, String hhLabel, String formType, String finalStatus,
                         String schoolYearName, LocalDate reviewedDate, String note) {}
        AppNotice app = jdbc.sql("""
                        SELECT a.application_number, a.household_display_label, a.form_type,
                               a.final_status, sy.name AS year_name, a.reviewed_at, a.reviewer_note
                        FROM dbo.cafeteria_applications AS a
                        JOIN dbo.school_years AS sy ON sy.id = a.school_year_id
                        WHERE a.id = ?
                        """)
                .param(applicationId)
                .query((rs, n) -> {
                    Timestamp rev = rs.getTimestamp("reviewed_at");
                    return new AppNotice(
                            rs.getString("application_number"),
                            rs.getString("household_display_label"),
                            rs.getString("form_type"),
                            rs.getString("final_status"),
                            rs.getString("year_name"),
                            rev != null ? rev.toInstant().atZone(districtZone).toLocalDate() : today(),
                            rs.getString("reviewer_note"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Application not found: " + applicationId));

        String determinationLabel = switch (app.finalStatus()) {
            case "approved_free" -> "Approved for Free Meal Benefits";
            case "approved_reduced" -> "Approved for Reduced-Price Meal Benefits";
            case "denied_paid" -> "Not Eligible (Paid Meal Rate)";
            case "incomplete" -> "Incomplete - Additional Information Requested";
            default -> "Pending Review";
        };
        String formLabel = "michigan_ebf".equals(app.formType())
                ? "Michigan Education Benefits Form" : "Meal Benefits Application";

        return renderDeterminationPdfInternal(
                jdbc, districtName, null, app.schoolYearName(), app.appNumber(),
                app.hhLabel(), formLabel, determinationLabel, app.reviewedDate(), app.note());
    }

    public byte[] renderStudentDeterminationNoticePdf(
            DataSource ds, long actorUserId, String districtName, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentCafeteriaAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canViewConfidentialEligibility()) {
            throw new SecurityException("Not authorized to download eligibility determination notice for student " + studentId);
        }
        return renderStudentNoticeUnchecked(JdbcClient.create(ds), districtName, studentId);
    }

    // ---- 8. Live MSDS EconomicallyDisadvantaged Contract -----------------------------------------------

    /**
     * Live domain contract for state reporting ({@code CepiMsdsXmlWriter}): returns {@code true} when
     * the student holds an active Free or Reduced eligibility determination for {@code schoolYearId},
     * without exposing income, case numbers, or Free-vs-Reduced details.
     */
    public boolean isEconomicallyDisadvantaged(DataSource ds, long studentId, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return false;
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_student_eligibility
                        WHERE student_id = ?
                          AND school_year_id = ?
                          AND active = 1
                          AND eligibility_status IN (N'free', N'reduced')
                        """)
                .params(studentId, schoolYearId)
                .query(Integer.class)
                .optional()
                .orElse(0) > 0;
    }

    public Set<Long> findEconomicallyDisadvantagedStudentIds(DataSource ds, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return Set.of();
        }
        List<Long> ids = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT student_id
                        FROM dbo.cafeteria_student_eligibility
                        WHERE school_year_id = ?
                          AND active = 1
                          AND eligibility_status IN (N'free', N'reduced')
                        """)
                .param(schoolYearId)
                .query(Long.class)
                .list();
        return Set.copyOf(ids);
    }

    // ---- 9. Student Profile Cafeteria Pivot ------------------------------------------------------------

    public StudentCafeteriaProfile loadStudentCafeteriaProfile(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentCafeteriaAccess sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.canViewAny()) {
            throw new SecurityException("Not authorized to view cafeteria record for student " + studentId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);

        List<OperationalAllergyChip> chips = new ArrayList<>();
        if (sa.canViewOperational()) {
            // Read-only V017 severe food allergies (only when health module is enabled) + cafeteria dietary notes.
            boolean healthEnabled = jdbc.sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'health'")
                    .query(Boolean.class).optional().orElse(false);
            if (healthEnabled) {
                chips.addAll(jdbc.sql("""
                                SELECT compact_chip_label, COALESCE(allergen_tags_json, N'[]') AS allergen_tags_json
                                FROM dbo.health_alerts
                                WHERE student_id = ? AND active = 1 AND applies_to_cafeteria = 1
                                ORDER BY id
                                """)
                        .param(studentId)
                        .query((rs, n) -> new OperationalAllergyChip(
                                "health_alert",
                                rs.getString("compact_chip_label"),
                                true,
                                parseStringList(rs.getString("allergen_tags_json"))))
                        .list());
            }
            chips.addAll(jdbc.sql("""
                            SELECT cashier_banner_text, hard_stop, allergen_tags_json
                            FROM dbo.cafeteria_dietary_notes
                            WHERE student_id = ? AND active = 1
                            ORDER BY id
                            """)
                    .param(studentId)
                    .query((rs, n) -> new OperationalAllergyChip(
                            "dietary_note",
                            rs.getString("cashier_banner_text"),
                            rs.getBoolean("hard_stop"),
                            parseStringList(rs.getString("allergen_tags_json"))))
                    .list());
        }

        // Tier-3 eligibility is strictly omitted (null) for all non-Tier-3 roles!
        StudentEligibilityRecord confidential = null;
        if (sa.canViewConfidentialEligibility()) {
            YearInfo year = resolveCurrentYear(jdbc);
            confidential = loadActiveStudentEligibility(jdbc, studentId, year.id()).orElse(null);
        }

        return new StudentCafeteriaProfile(
                studentId, sa.canViewOperational(), sa.canViewConfidentialEligibility(), chips, confidential);
    }

    // ---- 10. Read-Only Parent Portal Meal Benefits Card (ZERO Overt Identification!) -------------------

    public PortalMealBenefitsCard loadPortalMealBenefitsCard(DataSource ds, long portalUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return PortalMealBenefitsCard.disabled(studentId);
        }
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, portalUserId, studentId);
        if (!decision.allowed()) {
            throw new SecurityException("Not authorized to view meal benefits card for student " + studentId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        YearInfo year = resolveCurrentYear(jdbc);

        String schoolMode = jdbc.sql("""
                        SELECT COALESCE(cs.meal_program_mode, N'standard_nslp')
                        FROM dbo.students AS st
                        LEFT JOIN dbo.cafeteria_school_settings AS cs ON cs.school_id = st.school_id
                        WHERE st.id = ?
                        """)
                .param(studentId).query(String.class).optional().orElse("standard_nslp");
        String formTitle = "cep".equalsIgnoreCase(schoolMode)
                ? "Education Benefits Form" : "Meal Benefits Application";

        // Check active eligibility record (without EVER exposing its Free/Reduced/Paid value on the card!).
        Optional<LocalDate> activeDeterminedOn = jdbc.sql("""
                        SELECT effective_from
                        FROM dbo.cafeteria_student_eligibility
                        WHERE student_id = ? AND school_year_id = ? AND active = 1
                        """)
                .params(studentId, year.id())
                .query((rs, n) -> {
                    Date d = rs.getDate("effective_from");
                    return d != null ? d.toLocalDate() : today();
                })
                .optional();

        // Look up latest application mentioning this student in current school year.
        record PortalApp(String appNumber, String finalStatus, String studentIdsJson, LocalDate updatedOn) {}
        List<PortalApp> apps = jdbc.sql("""
                        SELECT application_number, final_status, student_ids_json, updated_at
                        FROM dbo.cafeteria_applications
                        WHERE school_year_id = ?
                        ORDER BY submitted_at DESC, id DESC
                        """)
                .param(year.id())
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp("updated_at");
                    return new PortalApp(
                            rs.getString("application_number"),
                            rs.getString("final_status"),
                            rs.getString("student_ids_json"),
                            ts != null ? ts.toInstant().atZone(districtZone).toLocalDate() : today());
                })
                .list();

        Optional<PortalApp> matchedApp = apps.stream()
                .filter(a -> parseLongList(a.studentIdsJson()).contains(studentId))
                .findFirst();

        // Neutral card status ONLY — identical for Approved Free, Approved Reduced, and Denied Paid!
        if (activeDeterminedOn.isPresent()) {
            return new PortalMealBenefitsCard(
                    true, studentId, year.name(), formTitle,
                    "decision_ready", "Decision ready", false, true,
                    matchedApp.map(PortalApp::appNumber).orElse(null),
                    activeDeterminedOn.get());
        }
        if (matchedApp.isPresent()) {
            PortalApp app = matchedApp.get();
            if ("incomplete".equals(app.finalStatus())) {
                return new PortalMealBenefitsCard(
                        true, studentId, year.name(), formTitle,
                        "more_info_needed", "More information needed", true, false,
                        app.appNumber(), app.updatedOn());
            }
            if ("pending".equals(app.finalStatus())) {
                return new PortalMealBenefitsCard(
                        true, studentId, year.name(), formTitle,
                        "submitted", "Submitted · under review", false, false,
                        app.appNumber(), app.updatedOn());
            }
            return new PortalMealBenefitsCard(
                    true, studentId, year.name(), formTitle,
                    "decision_ready", "Decision ready", false, true,
                    app.appNumber(), app.updatedOn());
        }
        return new PortalMealBenefitsCard(
                true, studentId, year.name(), formTitle,
                "not_started", "Not started", false, false, null, null);
    }

    public byte[] renderPortalDeterminationNoticePdf(
            DataSource ds, long portalUserId, String districtName, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Cafeteria module is disabled.");
        }
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, portalUserId, studentId);
        if (!decision.allowed()) {
            throw new SecurityException("Not authorized to download meal benefits decision notice for student " + studentId);
        }
        return renderStudentNoticeUnchecked(JdbcClient.create(ds), districtName, studentId);
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private DeskAccess requireTier3Read(DataSource ds, long actorUserId) {
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canViewEligibilityConfidential()) {
            throw new SecurityException("Not authorized for Tier-3 confidential meal eligibility.");
        }
        return desk;
    }

    private DeskAccess requireTier3Manage(DataSource ds, long actorUserId) {
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageEligibility()) {
            throw new SecurityException("Not authorized to manage Tier-3 confidential meal eligibility.");
        }
        return desk;
    }

    private DistrictSettings readDistrictSettings(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT pos_enabled, deployment_mode, state_universal_free_meals, fund_25_code,
                               allow_reimbursable_negative, block_alacarte_below_cents,
                               low_balance_threshold_cents, shift_variance_alert_cents,
                               auto_add_reimbursable_on_scan, pin_scope, retention_fiscal_years,
                               low_balance_schedule_cron
                        FROM dbo.cafeteria_district_settings
                        WHERE id = 1
                        """)
                .query((rs, n) -> new DistrictSettings(
                        rs.getBoolean("pos_enabled"),
                        rs.getString("deployment_mode"),
                        rs.getBoolean("state_universal_free_meals"),
                        rs.getString("fund_25_code"),
                        rs.getBoolean("allow_reimbursable_negative"),
                        rs.getInt("block_alacarte_below_cents"),
                        rs.getInt("low_balance_threshold_cents"),
                        rs.getInt("shift_variance_alert_cents"),
                        rs.getBoolean("auto_add_reimbursable_on_scan"),
                        rs.getString("pin_scope"),
                        rs.getInt("retention_fiscal_years"),
                        rs.getString("low_balance_schedule_cron")))
                .optional()
                .orElse(new DistrictSettings(
                        true, "full_pos", true, "25", true, 0, 500, 200, true, "school", 3, null));
    }

    private boolean applyProspectiveEligibility(
            DataSource ds,
            long actorUserId,
            long studentId,
            long schoolYearId,
            String targetStatus,
            String basisCode,
            Long sourceAppId,
            Long sourceDcBatchId,
            Long extendedFromStudentId,
            boolean carryover,
            LocalDate carryoverExpiresOn,
            boolean cepIdentified,
            LocalDate effectiveFrom) {
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<StudentEligibilityRecord> existingOpt = loadActiveStudentEligibility(jdbc, studentId, schoolYearId);
        if (existingOpt.isPresent()) {
            StudentEligibilityRecord existing = existingOpt.get();
            EligibilityCandidate currentCand = new EligibilityCandidate(
                    existing.eligibilityStatus(), existing.basisCode(), existing.cepIdentified(), existing.effectiveFrom());
            EligibilityCandidate incomingCand = new EligibilityCandidate(
                    targetStatus, basisCode, cepIdentified, effectiveFrom);
            EligibilityCandidate winner = nutritionPack.resolvePrecedence(List.of(currentCand, incomingCand))
                    .orElse(incomingCand);
            // Never downgrade a higher-precedence existing determination (e.g., Direct Cert SNAP stays over income app).
            if (winner == currentCand) {
                return false;
            }
        }
        forceTransitionEligibility(
                ds, actorUserId, studentId, schoolYearId, targetStatus, basisCode,
                sourceAppId, sourceDcBatchId, extendedFromStudentId, carryover, carryoverExpiresOn,
                cepIdentified, effectiveFrom);
        return true;
    }

    private void forceTransitionEligibility(
            DataSource ds,
            long actorUserId,
            long studentId,
            long schoolYearId,
            String targetStatus,
            String basisCode,
            Long sourceAppId,
            Long sourceDcBatchId,
            Long extendedFromStudentId,
            boolean carryover,
            LocalDate carryoverExpiresOn,
            boolean cepIdentified,
            LocalDate effectiveFrom) {
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement deactivate = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_student_eligibility
                        SET active = 0,
                            effective_to = CASE WHEN effective_from <= ? THEN ? ELSE effective_from END
                        WHERE student_id = ? AND school_year_id = ? AND active = 1
                        """)) {
                    deactivate.setDate(1, Date.valueOf(effectiveFrom));
                    deactivate.setDate(2, Date.valueOf(effectiveFrom));
                    deactivate.setLong(3, studentId);
                    deactivate.setLong(4, schoolYearId);
                    deactivate.executeUpdate();
                }
                try (PreparedStatement insert = conn.prepareStatement("""
                        INSERT INTO dbo.cafeteria_student_eligibility
                            (student_id, school_year_id, eligibility_status, basis_code,
                             source_application_id, source_dc_batch_id, extended_from_student_id,
                             is_carryover, carryover_expires_on, is_cep_identified,
                             effective_from, active, determined_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                        """)) {
                    insert.setLong(1, studentId);
                    insert.setLong(2, schoolYearId);
                    insert.setString(3, targetStatus);
                    insert.setString(4, basisCode);
                    if (sourceAppId == null) insert.setNull(5, Types.BIGINT); else insert.setLong(5, sourceAppId);
                    if (sourceDcBatchId == null) insert.setNull(6, Types.BIGINT); else insert.setLong(6, sourceDcBatchId);
                    if (extendedFromStudentId == null) insert.setNull(7, Types.BIGINT); else insert.setLong(7, extendedFromStudentId);
                    insert.setBoolean(8, carryover);
                    if (carryoverExpiresOn == null) insert.setNull(9, Types.DATE); else insert.setDate(9, Date.valueOf(carryoverExpiresOn));
                    insert.setBoolean(10, cepIdentified);
                    insert.setDate(11, Date.valueOf(effectiveFrom));
                    insert.setLong(12, actorUserId);
                    insert.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write student meal eligibility record", e);
        }
    }

    private int extendEligibilityToSiblings(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            long sourceStudentId,
            long schoolYearId,
            String targetStatus,
            String programCode,
            Long batchId,
            LocalDate determinedOn) {
        List<Long> siblingIds = jdbc.sql("""
                        SELECT DISTINCT hm2.student_id
                        FROM dbo.household_members AS hm1
                        JOIN dbo.household_members AS hm2
                          ON hm2.household_id = hm1.household_id
                         AND hm2.student_id IS NOT NULL
                         AND hm2.student_id <> hm1.student_id
                        JOIN dbo.enrollments AS e
                          ON e.student_id = hm2.student_id
                         AND e.school_year_id = ?
                         AND e.is_primary = 1
                         AND e.end_date IS NULL
                        WHERE hm1.student_id = ?
                        """)
                .params(schoolYearId, sourceStudentId)
                .query(Long.class)
                .list();

        boolean cepIdentified = !"medicaid_reduced".equalsIgnoreCase(programCode);
        int extended = 0;
        for (Long sibId : siblingIds) {
            boolean applied = applyProspectiveEligibility(
                    ds, actorUserId, sibId, schoolYearId, targetStatus, "direct_cert_sibling_ext",
                    null, batchId, sourceStudentId, false, null, cepIdentified, determinedOn);
            if (applied) {
                extended++;
            }
        }
        return extended;
    }

    private List<SiblingExtensionCandidate> findPendingSiblingExtensionsInternal(JdbcClient jdbc, long schoolYearId) {
        return jdbc.sql("""
                        SELECT DISTINCT
                            hm1.household_id,
                            COALESCE(h.street_line_1 COLLATE DATABASE_DEFAULT, N'Household #' + CAST(hm1.household_id AS NVARCHAR(20))) AS hh_label,
                            src.student_id AS source_student_id,
                            srcSt.last_name + N', ' + srcSt.first_name AS source_student_name,
                            src.basis_code AS source_program_code,
                            hm2.student_id AS sibling_student_id,
                            sibSt.last_name + N', ' + sibSt.first_name AS sibling_display_name,
                            sibSt.sis_id AS sibling_sis_id,
                            sc.name AS sibling_school_name,
                            src.eligibility_status AS target_status
                        FROM dbo.cafeteria_student_eligibility AS src
                        JOIN dbo.students AS srcSt ON srcSt.id = src.student_id
                        JOIN dbo.household_members AS hm1 ON hm1.student_id = src.student_id
                        JOIN dbo.households AS h ON h.id = hm1.household_id
                        JOIN dbo.household_members AS hm2
                          ON hm2.household_id = hm1.household_id
                         AND hm2.student_id IS NOT NULL
                         AND hm2.student_id <> src.student_id
                        JOIN dbo.students AS sibSt ON sibSt.id = hm2.student_id
                        JOIN dbo.schools AS sc ON sc.id = sibSt.school_id
                        JOIN dbo.enrollments AS e
                          ON e.student_id = hm2.student_id
                         AND e.school_year_id = ?
                         AND e.is_primary = 1
                         AND e.end_date IS NULL
                        LEFT JOIN dbo.cafeteria_student_eligibility AS cur
                          ON cur.student_id = hm2.student_id
                         AND cur.school_year_id = ?
                         AND cur.active = 1
                        WHERE src.school_year_id = ?
                          AND src.active = 1
                          AND src.basis_code IN (
                              N'direct_cert_snap', N'direct_cert_tanf', N'direct_cert_fdpir',
                              N'direct_cert_medicaid_free', N'direct_cert_medicaid_reduced')
                          AND (
                              cur.id IS NULL
                              OR cur.eligibility_status = N'paid'
                              OR (src.eligibility_status = N'free' AND (cur.eligibility_status = N'reduced' OR cur.is_carryover = 1))
                              OR (src.eligibility_status = N'reduced' AND cur.is_carryover = 1)
                          )
                        ORDER BY hm1.household_id, sibling_display_name
                        """)
                .params(schoolYearId, schoolYearId, schoolYearId)
                .query((rs, n) -> new SiblingExtensionCandidate(
                        rs.getLong("household_id"),
                        rs.getString("hh_label"),
                        rs.getLong("source_student_id"),
                        rs.getString("source_student_name"),
                        rs.getString("source_program_code"),
                        rs.getLong("sibling_student_id"),
                        rs.getString("sibling_display_name"),
                        rs.getString("sibling_sis_id"),
                        rs.getString("sibling_school_name"),
                        rs.getString("target_status")))
                .list();
    }

    private List<DirectCertNearMatchRow> listPendingNearMatchesInternal(JdbcClient jdbc, long schoolYearId, int limit) {
        return jdbc.sql("""
                        SELECT TOP (?) r.id AS row_id, r.batch_id, r.uic_raw, r.raw_first_name, r.raw_last_name,
                               r.raw_birth_date, r.program_code, r.candidate_student_id, r.match_score,
                               st.first_name AS cand_first, st.last_name AS cand_last,
                               st.sis_id AS cand_sis_id, st.birth_date AS cand_dob
                        FROM dbo.cafeteria_direct_cert_rows AS r
                        JOIN dbo.cafeteria_direct_cert_batches AS b ON b.id = r.batch_id
                        LEFT JOIN dbo.students AS st ON st.id = r.candidate_student_id
                        WHERE b.school_year_id = ?
                          AND r.match_status = N'pending_review'
                        ORDER BY r.match_score DESC, r.id ASC
                        """)
                .params(limit, schoolYearId)
                .query((rs, n) -> {
                    long candId = rs.getLong("candidate_student_id");
                    boolean candNull = rs.wasNull();
                    Date rawDob = rs.getDate("raw_birth_date");
                    Date candDob = rs.getDate("cand_dob");
                    String candLast = rs.getString("cand_last");
                    String candFirst = rs.getString("cand_first");
                    String candName = candLast != null ? candLast + ", " + (candFirst == null ? "" : candFirst) : "";
                    return new DirectCertNearMatchRow(
                            rs.getLong("row_id"),
                            rs.getLong("batch_id"),
                            rs.getString("uic_raw"),
                            rs.getString("raw_first_name"),
                            rs.getString("raw_last_name"),
                            rawDob != null ? rawDob.toLocalDate() : null,
                            rs.getString("program_code"),
                            candNull ? null : candId,
                            candName,
                            rs.getString("cand_sis_id"),
                            candDob != null ? candDob.toLocalDate() : null,
                            rs.getBigDecimal("match_score"));
                })
                .list();
    }

    private Optional<StudentEligibilityRecord> loadActiveStudentEligibility(
            JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT ce.id, ce.student_id, ce.school_year_id, sy.name AS year_name,
                               ce.eligibility_status, ce.basis_code, ce.is_carryover, ce.carryover_expires_on,
                               ce.is_cep_identified, ce.effective_from, ce.effective_to, ce.determined_at,
                               COALESCE(a.verification_status, N'not_selected') AS verification_status
                        FROM dbo.cafeteria_student_eligibility AS ce
                        JOIN dbo.school_years AS sy ON sy.id = ce.school_year_id
                        LEFT JOIN dbo.cafeteria_applications AS a ON a.id = ce.source_application_id
                        WHERE ce.student_id = ? AND ce.school_year_id = ? AND ce.active = 1
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    Date carryExp = rs.getDate("carryover_expires_on");
                    Date effFrom = rs.getDate("effective_from");
                    Date effTo = rs.getDate("effective_to");
                    Timestamp detTs = rs.getTimestamp("determined_at");
                    return new StudentEligibilityRecord(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("school_year_id"),
                            rs.getString("year_name"),
                            rs.getString("eligibility_status"),
                            rs.getString("basis_code"),
                            rs.getBoolean("is_carryover"),
                            carryExp != null ? carryExp.toLocalDate() : null,
                            rs.getBoolean("is_cep_identified"),
                            effFrom != null ? effFrom.toLocalDate() : today(),
                            effTo != null ? effTo.toLocalDate() : null,
                            rs.getString("verification_status"),
                            detTs != null ? detTs.toInstant() : Instant.now());
                })
                .optional();
    }

    private byte[] renderStudentNoticeUnchecked(JdbcClient jdbc, String districtName, long studentId) {
        YearInfo year = resolveCurrentYear(jdbc);
        record StuMeta(String displayName, String sisId, long schoolId, String schoolName) {}
        StuMeta stu = jdbc.sql("""
                        SELECT st.first_name, st.last_name, st.sis_id, st.school_id, sc.name AS school_name
                        FROM dbo.students AS st
                        JOIN dbo.schools AS sc ON sc.id = st.school_id
                        WHERE st.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new StuMeta(
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("sis_id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        StudentEligibilityRecord rec = loadActiveStudentEligibility(jdbc, studentId, year.id())
                .orElseThrow(() -> new IllegalArgumentException("No active meal benefits determination on file."));

        String detLabel = switch (rec.eligibilityStatus()) {
            case "free" -> "Approved for Free Meal Benefits";
            case "reduced" -> "Approved for Reduced-Price Meal Benefits";
            default -> "Paid Meal Rate";
        };
        return renderDeterminationPdfInternal(
                jdbc, districtName, stu.schoolName(), year.name(),
                "STU-" + stu.sisId(), stu.displayName(),
                "Student Meal Benefits Notice (" + rec.basisCode() + ")",
                detLabel, rec.effectiveFrom(), null);
    }

    private byte[] renderDeterminationPdfInternal(
            JdbcClient jdbc,
            String districtName,
            String schoolName,
            String schoolYearName,
            String referenceNo,
            String recipientLabel,
            String formLabel,
            String determinationLabel,
            LocalDate effectiveDate,
            String reviewerNote) {
        String safeDistrict = (districtName == null || districtName.isBlank()) ? "District" : districtName.trim();
        DistrictHeader header = new DistrictHeader(safeDistrict, "", schoolName == null ? "Nutrition Desk" : schoolName, "");

        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of("Reference number", referenceNo));
        rows.add(List.of("School year", schoolYearName));
        rows.add(List.of("Household / student", recipientLabel));
        rows.add(List.of("Form / basis", formLabel));
        rows.add(List.of("Determination", determinationLabel));
        rows.add(List.of("Effective date (prospective)", effectiveDate.toString()));
        if (reviewerNote != null && !reviewerNote.isBlank()) {
            rows.add(List.of("Additional note", reviewerNote));
        }
        rows.add(List.of("Hearing & appeal rights",
                "If you disagree with this decision, you may discuss it with the Nutrition Desk or request a fair hearing under USDA 7 CFR 245.7."));
        rows.add(List.of("USDA non-discrimination",
                "In accordance with federal civil rights law and USDA civil rights regulations, this institution is prohibited from discriminating on the basis of race, color, national origin, sex, disability, age, or reprisal."));

        TabularReportDocument doc = new TabularReportDocument(
                "Eligibility Determination Notice",
                "Confidential USDA 7 CFR 245.6 Meal Benefits Notice",
                Instant.now(clock),
                header,
                List.of("Field", "Details"),
                rows);
        return pdfRenderer.renderTabularReport(doc);
    }

    private CarryoverSchedule computeCarryoverForSchool(JdbcClient jdbc, YearInfo year, long schoolId) {
        List<LocalDate> operatingDates = resolveOperatingDates(jdbc, year, schoolId);
        return nutritionPack.computeCarryoverExpiry(
                year.startsOn(), operatingDates, ChildNutritionCompliancePack.DEFAULT_CARRYOVER_OPERATING_DAYS);
    }

    /**
     * Resolves operating school days using Hydrogen's calendar precedence:
     * {@code rotation_days.in_session} -> school {@code calendar_days} -> district {@code calendar_days} -> Mon-Fri.
     */
    private List<LocalDate> resolveOperatingDates(JdbcClient jdbc, YearInfo year, long schoolId) {
        Map<LocalDate, Boolean> rotationMap = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT calendar_date, in_session
                        FROM dbo.rotation_days
                        WHERE school_id = ? AND school_year_id = ?
                        """)
                .params(schoolId, year.id())
                .query((rs, n) -> {
                    Date d = rs.getDate("calendar_date");
                    if (d != null) {
                        rotationMap.put(d.toLocalDate(), rs.getBoolean("in_session"));
                    }
                    return 0;
                }).list();

        Map<LocalDate, String> schoolCal = new LinkedHashMap<>();
        Map<LocalDate, String> districtCal = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT school_id, calendar_date, day_type
                        FROM dbo.calendar_days
                        WHERE school_year_id = ? AND (school_id = ? OR school_id IS NULL)
                        """)
                .params(year.id(), schoolId)
                .query((rs, n) -> {
                    long sch = rs.getLong("school_id");
                    boolean schNull = rs.wasNull();
                    Date d = rs.getDate("calendar_date");
                    String type = rs.getString("day_type");
                    if (d != null && type != null) {
                        if (schNull) districtCal.put(d.toLocalDate(), type);
                        else schoolCal.put(d.toLocalDate(), type);
                    }
                    return 0;
                }).list();

        List<LocalDate> result = new ArrayList<>();
        LocalDate end = year.startsOn().plusDays(120);
        if (year.endsOn() != null && year.endsOn().isBefore(end)) {
            end = year.endsOn();
        }
        for (LocalDate d = year.startsOn(); !d.isAfter(end); d = d.plusDays(1)) {
            if (rotationMap.containsKey(d)) {
                if (Boolean.TRUE.equals(rotationMap.get(d))) result.add(d);
            } else if (schoolCal.containsKey(d)) {
                if (isOperatingDayType(schoolCal.get(d))) result.add(d);
            } else if (districtCal.containsKey(d)) {
                if (isOperatingDayType(districtCal.get(d))) result.add(d);
            } else {
                DayOfWeek dow = d.getDayOfWeek();
                if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                    result.add(d);
                }
            }
        }
        return result;
    }

    private static boolean isOperatingDayType(String dayType) {
        return "instructional".equalsIgnoreCase(dayType)
                || "half_day".equalsIgnoreCase(dayType)
                || "count_day".equalsIgnoreCase(dayType);
    }

    private List<VerificationCaseSummary> loadVerificationCasesInternal(JdbcClient jdbc, long schoolYearId) {
        return jdbc.sql("""
                        SELECT vc.id, vc.case_code, vc.application_id, a.application_number,
                               a.household_display_label, vc.sampling_method, vc.error_prone,
                               vc.original_status, vc.stage, vc.first_request_sent_on, vc.followup_sent_on,
                               vc.response_received_on, vc.adverse_notice_sent_on, vc.adverse_effective_on,
                               vc.final_result, vc.notes
                        FROM dbo.cafeteria_verification_cases AS vc
                        JOIN dbo.cafeteria_applications AS a ON a.id = vc.application_id
                        WHERE vc.school_year_id = ?
                        ORDER BY vc.case_code
                        """)
                .param(schoolYearId)
                .query((rs, n) -> new VerificationCaseSummary(
                        rs.getLong("id"),
                        rs.getString("case_code"),
                        rs.getLong("application_id"),
                        rs.getString("application_number"),
                        rs.getString("household_display_label"),
                        rs.getString("sampling_method"),
                        rs.getBoolean("error_prone"),
                        rs.getString("original_status"),
                        rs.getString("stage"),
                        toLocalDate(rs.getDate("first_request_sent_on")),
                        toLocalDate(rs.getDate("followup_sent_on")),
                        toLocalDate(rs.getDate("response_received_on")),
                        toLocalDate(rs.getDate("adverse_notice_sent_on")),
                        toLocalDate(rs.getDate("adverse_effective_on")),
                        rs.getString("final_result"),
                        rs.getString("notes")))
                .list();
    }

    private List<ApplicationStudentLink> loadApplicationStudents(JdbcClient jdbc, List<Long> studentIds) {
        if (studentIds.isEmpty()) {
            return List.of();
        }
        List<ApplicationStudentLink> result = new ArrayList<>();
        for (Long id : studentIds) {
            jdbc.sql("""
                            SELECT st.id, st.sis_id, st.first_name, st.last_name, st.grade_level, sc.name AS school_name
                            FROM dbo.students AS st
                            JOIN dbo.schools AS sc ON sc.id = st.school_id
                            WHERE st.id = ?
                            """)
                    .param(id)
                    .query((rs, n) -> new ApplicationStudentLink(
                            rs.getLong("id"),
                            rs.getString("sis_id"),
                            rs.getString("last_name") + ", " + rs.getString("first_name"),
                            rs.getString("grade_level"),
                            rs.getString("school_name")))
                    .optional()
                    .ifPresent(result::add);
        }
        return result;
    }

    private record StudentLookup(long studentId, String stateStudentId, String firstName, String lastName, LocalDate birthDate) {}
    private record CsvDirectCertLine(String uic, String lastName, String firstName, LocalDate birthDate, String programCode, String caseNumber) {}
    private record NearMatchCandidate(StudentLookup student, BigDecimal score) {}

    private List<StudentLookup> loadActiveStudents(JdbcClient jdbc, long schoolYearId) {
        return jdbc.sql("""
                        SELECT st.id, COALESCE(st.state_student_id, st.uic) AS state_id,
                               st.first_name, st.last_name, st.birth_date
                        FROM dbo.students AS st
                        JOIN dbo.enrollments AS e
                          ON e.student_id = st.id AND e.school_year_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        """)
                .param(schoolYearId)
                .query((rs, n) -> new StudentLookup(
                        rs.getLong("id"),
                        rs.getString("state_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        toLocalDate(rs.getDate("birth_date"))))
                .list();
    }

    private static NearMatchCandidate findBestNearMatch(CsvDirectCertLine line, List<StudentLookup> students) {
        if (line.lastName() == null || line.lastName().isBlank()) {
            return null;
        }
        String targetLast = line.lastName().trim().toLowerCase(Locale.ROOT);
        String targetFirst = line.firstName() == null ? "" : line.firstName().trim().toLowerCase(Locale.ROOT);
        NearMatchCandidate best = null;
        for (StudentLookup st : students) {
            String stLast = st.lastName() == null ? "" : st.lastName().trim().toLowerCase(Locale.ROOT);
            String stFirst = st.firstName() == null ? "" : st.firstName().trim().toLowerCase(Locale.ROOT);
            int score = 0;
            if (stLast.equals(targetLast)) {
                score += 45;
            }
            if (line.birthDate() != null && line.birthDate().equals(st.birthDate())) {
                score += 35;
            }
            if (!targetFirst.isEmpty() && !stFirst.isEmpty()) {
                if (stFirst.equals(targetFirst)) {
                    score += 20;
                } else if (stFirst.charAt(0) == targetFirst.charAt(0)) {
                    score += 10;
                }
            }
            if (score >= 70) {
                BigDecimal bdScore = BigDecimal.valueOf(score).setScale(2);
                if (best == null || bdScore.compareTo(best.score()) > 0) {
                    best = new NearMatchCandidate(st, bdScore);
                }
            }
        }
        return best;
    }

    private void insertDirectCertRow(
            DataSource ds,
            long actorUserId,
            long batchId,
            Long matchedStudentId,
            Long candidateStudentId,
            CsvDirectCertLine line,
            String programCode,
            EncryptedEnvelope caseEnvelope,
            BigDecimal score,
            String matchStatus) {
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.cafeteria_direct_cert_rows
                            (batch_id, matched_student_id, candidate_student_id, uic_raw,
                             raw_first_name, raw_last_name, raw_birth_date, program_code,
                             case_number_ciphertext, kek_version, match_score, match_status)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    ps.setLong(1, batchId);
                    if (matchedStudentId == null) ps.setNull(2, Types.BIGINT); else ps.setLong(2, matchedStudentId);
                    if (candidateStudentId == null) ps.setNull(3, Types.BIGINT); else ps.setLong(3, candidateStudentId);
                    if (line.uic() == null || line.uic().isBlank()) ps.setNull(4, Types.NVARCHAR); else ps.setString(4, line.uic().trim());
                    if (line.firstName() == null || line.firstName().isBlank()) ps.setNull(5, Types.NVARCHAR); else ps.setString(5, line.firstName().trim());
                    if (line.lastName() == null || line.lastName().isBlank()) ps.setNull(6, Types.NVARCHAR); else ps.setString(6, line.lastName().trim());
                    if (line.birthDate() == null) ps.setNull(7, Types.DATE); else ps.setDate(7, Date.valueOf(line.birthDate()));
                    ps.setString(8, programCode);
                    if (caseEnvelope == null) {
                        ps.setNull(9, Types.NVARCHAR);
                        ps.setNull(10, Types.NVARCHAR);
                    } else {
                        ps.setString(9, caseEnvelope.ciphertextJson());
                        ps.setString(10, caseEnvelope.kekVersion());
                    }
                    ps.setBigDecimal(11, score);
                    ps.setString(12, matchStatus);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to insert direct certification row", e);
        }
    }

    private static List<CsvDirectCertLine> parseDirectCertCsv(String csv) {
        List<CsvDirectCertLine> out = new ArrayList<>();
        String[] rawLines = csv.replace("\r\n", "\n").replace("\r", "\n").split("\n");
        boolean headerSkipped = false;
        for (String raw : rawLines) {
            if (raw == null || raw.isBlank()) continue;
            List<String> cols = splitCsvLine(raw);
            if (!headerSkipped) {
                headerSkipped = true;
                String first = cols.isEmpty() ? "" : cols.getFirst().trim().toLowerCase(Locale.ROOT);
                if (first.contains("uic") || first.contains("state") || first.contains("student")) {
                    continue;
                }
            }
            String uic = col(cols, 0);
            String last = col(cols, 1);
            String first = col(cols, 2);
            LocalDate dob = parseDateOrNull(col(cols, 3));
            String program = col(cols, 4);
            String caseNo = col(cols, 5);
            if (program.isBlank()) {
                program = "snap";
            }
            out.add(new CsvDirectCertLine(uic, last, first, dob, program, caseNo));
        }
        return out;
    }

    private static List<String> splitCsvLine(String line) {
        List<String> cols = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (ch == ',' && !inQuotes) {
                cols.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        cols.add(cur.toString().trim());
        return cols;
    }

    private static String col(List<String> cols, int idx) {
        return idx < cols.size() ? cols.get(idx) : "";
    }

    private static LocalDate parseDateOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private record YearInfo(long id, String name, LocalDate startsOn, LocalDate endsOn) {}

    private YearInfo resolveCurrentYear(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP 1 id, name, starts_on, ends_on FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query((rs, n) -> new YearInfo(
                        rs.getLong("id"), rs.getString("name"),
                        toLocalDate(rs.getDate("starts_on")), toLocalDate(rs.getDate("ends_on"))))
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
    }

    private YearInfo resolveYearById(JdbcClient jdbc, long yearId) {
        return jdbc.sql("SELECT id, name, starts_on, ends_on FROM dbo.school_years WHERE id = ?")
                .param(yearId)
                .query((rs, n) -> new YearInfo(
                        rs.getLong("id"), rs.getString("name"),
                        toLocalDate(rs.getDate("starts_on")), toLocalDate(rs.getDate("ends_on"))))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("School year not found: " + yearId));
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(districtZone));
    }

    private static LocalDate toLocalDate(Date sqlDate) {
        return sqlDate != null ? sqlDate.toLocalDate() : null;
    }

    private static List<Long> parseLongList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<Long> parsed = JSON.readValue(json, LONG_LIST);
            return parsed == null ? List.of() : List.copyOf(new LinkedHashSet<>(parsed));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<String> parsed = JSON.readValue(json, STRING_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String expectedDirectCertCheckpoint(LocalDate today, LocalDate yearStart) {
        if (yearStart == null || !today.isAfter(yearStart.plusMonths(3))) {
            return "boy";
        }
        if (!today.isAfter(yearStart.plusMonths(6))) {
            return "month_3";
        }
        return "month_6";
    }

    private static String formatCheckpointLabel(String checkpoint) {
        return switch (checkpoint) {
            case "boy" -> "Beginning of year";
            case "month_3" -> "+3 months";
            case "month_6" -> "+6 months";
            default -> "Ad hoc";
        };
    }

    private static String normalizeCheckpoint(String raw) {
        String clean = raw == null ? "adhoc" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "boy", "month_3", "month_6", "adhoc" -> clean;
            default -> "adhoc";
        };
    }

    private static String normalizeProgramCode(String raw) {
        String clean = raw == null ? "snap" : raw.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return switch (clean) {
            case "snap", "tanf", "fdpir", "foster", "homeless", "migrant", "head_start",
                 "medicaid_free", "medicaid_reduced" -> clean;
            default -> throw new IllegalArgumentException("Unsupported direct certification program code: " + raw);
        };
    }

    private static String normalizeMealProgramMode(String raw) {
        String clean = raw == null ? "standard_nslp" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "standard_nslp", "cep", "provision_2" -> clean;
            default -> throw new IllegalArgumentException("Unsupported meal program mode: " + raw);
        };
    }

    private static String normalizeApplicationDecision(String raw) {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "pending", "incomplete", "approved_free", "approved_reduced", "denied_paid", "withdrawn" -> clean;
            default -> throw new IllegalArgumentException("Unsupported application decision: " + raw);
        };
    }

    private static String normalizeVerificationStage(String raw) {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "selected", "first_request", "followup", "response_received", "adverse_notice", "completed" -> clean;
            default -> throw new IllegalArgumentException("Unsupported verification stage: " + raw);
        };
    }

    private static String normalizeVerificationResult(String raw) {
        String clean = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (clean) {
            case "no_change", "free_to_reduced", "free_to_paid", "reduced_to_free", "reduced_to_paid", "no_response_to_paid" -> clean;
            default -> throw new IllegalArgumentException("Unsupported verification result: " + raw);
        };
    }

    private static String normalizeTrimmed(String s, String field, int maxLen) {
        if (s == null || s.trim().isEmpty()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String t = s.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }
}
