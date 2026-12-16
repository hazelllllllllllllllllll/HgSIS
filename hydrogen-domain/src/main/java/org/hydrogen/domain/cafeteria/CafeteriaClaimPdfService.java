package org.hydrogen.domain.cafeteria;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.cafeteria.CafeteriaAccessService.DeskAccess;
import org.hydrogen.domain.cafeteria.CafeteriaPhase2Models.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.spi.cafeteria.ChildNutritionCompliancePack;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * USDA / MDE Monthly Meal Claim aggregation, {@code V007} Attendance Edit Checks, and zero-egress
 * Monthly Claim Audit Packet PDF renderer ({@code V026}/{@code V027}).
 *
 * <p>Aggregates completed reimbursable breakfast and lunch counts strictly from append-only
 * {@code dbo.cafeteria_ledger_transactions} joined to {@code dbo.cafeteria_pos_sales}, cross-checks
 * every serving day against {@code V007} {@code dbo.daily_attendances} / {@code dbo.attendance_records}
 * and the school's attendance-factor cap, enforces 7 CFR 210.23(c) 3+1 fiscal-year audit retention,
 * and renders zero-egress aggregate PDFs (zero individual student rows) via {@link PdfDocumentRenderer}.
 */
public class CafeteriaClaimPdfService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");

    // Standard USDA NSLP / SBP & Michigan School Meals planning rates for aggregate claim estimation.
    private static final BigDecimal RATE_BREAKFAST_FREE = new BigDecimal("2.37");
    private static final BigDecimal RATE_BREAKFAST_REDUCED = new BigDecimal("2.07");
    private static final BigDecimal RATE_BREAKFAST_PAID = new BigDecimal("0.39");
    private static final BigDecimal RATE_LUNCH_FREE = new BigDecimal("4.43");
    private static final BigDecimal RATE_LUNCH_REDUCED = new BigDecimal("4.03");
    private static final BigDecimal RATE_LUNCH_PAID = new BigDecimal("0.42");
    private static final BigDecimal RATE_MI_STATE_BREAKFAST = new BigDecimal("1.98");
    private static final BigDecimal RATE_MI_STATE_LUNCH = new BigDecimal("4.01");

    private final CafeteriaAccessService access;
    private final PdfDocumentRenderer pdfRenderer;
    private final Clock clock;
    private final ZoneId districtZone;

    public CafeteriaClaimPdfService(CafeteriaAccessService access, PdfDocumentRenderer pdfRenderer) {
        this(access, pdfRenderer,
                Clock.system(PortalAccessService.DISTRICT_ZONE), PortalAccessService.DISTRICT_ZONE);
    }

    public CafeteriaClaimPdfService(
            CafeteriaAccessService access,
            PdfDocumentRenderer pdfRenderer,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    /**
     * Runs USDA / MDE daily attendance-factor and {@code V007} actual daily-attendance edit checks
     * for one school and claim month.
     */
    public EditCheckResult runEditChecks(
            DataSource ds, long actorUserId, long schoolId, int claimYear, int claimMonth) {
        Objects.requireNonNull(ds, "ds");
        requireClaimsAccess(ds, actorUserId, schoolId);
        YearMonth ym = YearMonth.of(claimYear, claimMonth);
        LocalDate start = ym.atDay(1);
        LocalDate end = ym.atEndOfMonth();
        JdbcClient jdbc = JdbcClient.create(ds);

        String schoolName = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .orElse("School");

        record SchoolEditConfig(String mealProgramMode, BigDecimal factorPct) {}
        SchoolEditConfig schoolCfg = jdbc.sql("""
                        SELECT meal_program_mode, attendance_factor_pct
                        FROM dbo.cafeteria_school_settings
                        WHERE school_id = ?
                        """)
                .param(schoolId)
                .query((rs, n) -> new SchoolEditConfig(
                        rs.getString("meal_program_mode"),
                        rs.getBigDecimal("attendance_factor_pct")))
                .optional()
                .orElse(new SchoolEditConfig(ChildNutritionCompliancePack.MODE_STANDARD_NSLP, new BigDecimal("93.00")));
        BigDecimal factorPct = schoolCfg.factorPct() != null ? schoolCfg.factorPct() : new BigDecimal("93.00");
        boolean isCep = ChildNutritionCompliancePack.MODE_CEP.equalsIgnoreCase(schoolCfg.mealProgramMode());

        int enrolled = jdbc.sql("""
                        SELECT COUNT(DISTINCT e.student_id)
                        FROM dbo.enrollments AS e
                        JOIN dbo.school_years AS sy ON sy.id = e.school_year_id AND sy.is_current = 1
                        WHERE e.school_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                        """)
                .param(schoolId)
                .query(Integer.class)
                .optional()
                .orElse(0);
        if (enrolled == 0) {
            enrolled = jdbc.sql("SELECT COUNT(*) FROM dbo.students WHERE school_id = ? AND status = N'active'")
                    .param(schoolId)
                    .query(Integer.class)
                    .optional()
                    .orElse(0);
        }

        // Per-category (Free / Reduced / Paid) eligible student counts for 7 CFR 210.8(a)(3)(ii).
        int eligibleFree = jdbc.sql("""
                        SELECT COUNT(DISTINCT ce.student_id)
                        FROM dbo.cafeteria_student_eligibility AS ce
                        JOIN dbo.school_years AS sy ON sy.id = ce.school_year_id AND sy.is_current = 1
                        JOIN dbo.students AS st ON st.id = ce.student_id
                        WHERE st.school_id = ?
                          AND st.status = N'active'
                          AND ce.active = 1
                          AND ce.eligibility_status = N'free'
                          AND (ce.is_carryover = 0 OR ce.carryover_expires_on IS NULL OR ce.carryover_expires_on >= ?)
                        """)
                .params(schoolId, Date.valueOf(end))
                .query(Integer.class)
                .optional()
                .orElse(0);
        int eligibleReduced = jdbc.sql("""
                        SELECT COUNT(DISTINCT ce.student_id)
                        FROM dbo.cafeteria_student_eligibility AS ce
                        JOIN dbo.school_years AS sy ON sy.id = ce.school_year_id AND sy.is_current = 1
                        JOIN dbo.students AS st ON st.id = ce.student_id
                        WHERE st.school_id = ?
                          AND st.status = N'active'
                          AND ce.active = 1
                          AND ce.eligibility_status = N'reduced'
                          AND (ce.is_carryover = 0 OR ce.carryover_expires_on IS NULL OR ce.carryover_expires_on >= ?)
                        """)
                .params(schoolId, Date.valueOf(end))
                .query(Integer.class)
                .optional()
                .orElse(0);
        int eligiblePaid = Math.max(0, enrolled - eligibleFree - eligibleReduced);

        int factorCap = attendanceFactorCap(enrolled, factorPct);
        int freeFactorCap = attendanceFactorCap(eligibleFree, factorPct);
        int reducedFactorCap = attendanceFactorCap(eligibleReduced, factorPct);
        int paidFactorCap = attendanceFactorCap(eligiblePaid, factorPct);

        record MealDayTier(LocalDate serviceDate, String mealPeriod, String claimingTier, int count) {}
        List<MealDayTier> rawMealDays = jdbc.sql("""
                        SELECT s.service_date, s.meal_period, s.claiming_tier_snapshot, COUNT(DISTINCT s.id) AS reimb_cnt
                        FROM dbo.cafeteria_ledger_transactions AS t
                        JOIN dbo.cafeteria_pos_sales AS s ON s.id = t.sale_id
                        WHERE t.entry_type = N'pos_sale'
                          AND s.school_id = ?
                          AND s.service_date BETWEEN ? AND ?
                          AND s.status = N'completed'
                          AND s.sync_conflict = 0
                          AND s.contains_reimbursable_meal = 1
                          AND s.claiming_tier_snapshot NOT IN (N'adult', N'guest')
                        GROUP BY s.service_date, s.meal_period, s.claiming_tier_snapshot
                        ORDER BY s.service_date ASC, s.meal_period ASC
                        """)
                .params(schoolId, Date.valueOf(start), Date.valueOf(end))
                .query((rs, n) -> new MealDayTier(
                        rs.getDate("service_date").toLocalDate(),
                        rs.getString("meal_period"),
                        rs.getString("claiming_tier_snapshot"),
                        rs.getInt("reimb_cnt")))
                .list();

        record DayPeriodKey(LocalDate serviceDate, String mealPeriod) {}
        final class DayPeriodCounts {
            int total;
            int free;
            int reduced;
            int paid;
        }
        Map<DayPeriodKey, DayPeriodCounts> byDayPeriod = new LinkedHashMap<>();
        for (MealDayTier row : rawMealDays) {
            DayPeriodCounts counts = byDayPeriod.computeIfAbsent(
                    new DayPeriodKey(row.serviceDate(), row.mealPeriod()), k -> new DayPeriodCounts());
            counts.total += row.count();
            String tier = row.claimingTier() == null ? "" : row.claimingTier().toLowerCase(Locale.ROOT);
            if ("free".equals(tier)) {
                counts.free += row.count();
            } else if ("reduced".equals(tier)) {
                counts.reduced += row.count();
            } else if ("paid".equals(tier)) {
                counts.paid += row.count();
            }
        }

        Map<LocalDate, Integer> presentByDate = new HashMap<>();
        jdbc.sql("""
                        SELECT p.attendance_date, COUNT(DISTINCT p.student_id) AS present_cnt
                        FROM (
                            SELECT da.attendance_date, da.student_id
                            FROM dbo.daily_attendances AS da
                            WHERE da.home_school_id = ?
                              AND da.attendance_date BETWEEN ? AND ?
                              AND da.daily_status IN (N'present', N'half_day_present', N'tardy')
                            UNION
                            SELECT ar.attendance_date, ar.student_id
                            FROM dbo.attendance_records AS ar
                            JOIN dbo.attendance_codes AS ac ON ac.id = ar.attendance_code_id
                            WHERE ar.school_id = ?
                              AND ar.attendance_date BETWEEN ? AND ?
                              AND ac.counts_as_present = 1
                        ) AS p
                        GROUP BY p.attendance_date
                        """)
                .params(schoolId, Date.valueOf(start), Date.valueOf(end),
                        schoolId, Date.valueOf(start), Date.valueOf(end))
                .query((rs, n) -> {
                    presentByDate.put(rs.getDate("attendance_date").toLocalDate(), rs.getInt("present_cnt"));
                    return null;
                })
                .list();

        List<EditCheckDayRow> rows = new ArrayList<>(byDayPeriod.size());
        int warnings = 0;
        for (Map.Entry<DayPeriodKey, DayPeriodCounts> entry : byDayPeriod.entrySet()) {
            DayPeriodKey key = entry.getKey();
            DayPeriodCounts counts = entry.getValue();
            int present = presentByDate.getOrDefault(key.serviceDate(), 0);
            String status;
            String message;
            if (present == 0) {
                status = "attendance_unrecorded";
                message = "No present attendance recorded in V007 for this serving date.";
                warnings++;
            } else if (counts.total > present) {
                status = "exceeds_present";
                message = "Reimbursable meals claimed (" + counts.total + ") exceed present students (" + present + ").";
                warnings++;
            } else if (factorCap > 0 && counts.total > factorCap) {
                status = "exceeds_attendance_factor";
                message = "Reimbursable meals claimed (" + counts.total + ") exceed attendance-factor cap (" + factorCap + ").";
                warnings++;
            } else {
                status = "ok";
                message = "Within V007 present attendance and attendance-factor cap.";
            }
            rows.add(new EditCheckDayRow(
                    key.serviceDate(), key.mealPeriod(), counts.total, present, factorCap, status, message));

            // 7 CFR 210.8(a)(3)(ii): per-category Free / Reduced / Paid attendance-adjusted edit checks.
            if (!isCep) {
                if (counts.free > freeFactorCap) {
                    warnings++;
                    rows.add(new EditCheckDayRow(
                            key.serviceDate(),
                            key.mealPeriod() + ":free",
                            counts.free,
                            present,
                            freeFactorCap,
                            "exceeds_category_factor",
                            "Free meals claimed (" + counts.free + ") exceed Free attendance-adjusted cap ("
                                    + freeFactorCap + " of " + eligibleFree + " eligible)."));
                }
                if (counts.reduced > reducedFactorCap) {
                    warnings++;
                    rows.add(new EditCheckDayRow(
                            key.serviceDate(),
                            key.mealPeriod() + ":reduced",
                            counts.reduced,
                            present,
                            reducedFactorCap,
                            "exceeds_category_factor",
                            "Reduced meals claimed (" + counts.reduced + ") exceed Reduced attendance-adjusted cap ("
                                    + reducedFactorCap + " of " + eligibleReduced + " eligible)."));
                }
                if (counts.paid > paidFactorCap) {
                    warnings++;
                    rows.add(new EditCheckDayRow(
                            key.serviceDate(),
                            key.mealPeriod() + ":paid",
                            counts.paid,
                            present,
                            paidFactorCap,
                            "exceeds_category_factor",
                            "Paid meals claimed (" + counts.paid + ") exceed Paid attendance-adjusted cap ("
                                    + paidFactorCap + " of " + eligiblePaid + " eligible)."));
                }
            }
        }

        return new EditCheckResult(
                schoolId,
                schoolName,
                claimYear,
                claimMonth,
                factorPct,
                enrolled,
                warnings,
                warnings == 0,
                rows);
    }

    /**
     * Aggregates monthly reimbursable breakfasts and lunches from append-only
     * {@code dbo.cafeteria_ledger_transactions}, runs {@code V007} edit checks, and upserts the
     * monthly claim snapshot into {@code dbo.cafeteria_monthly_claims}.
     */
    public MonthlyClaimReport buildMonthlyClaim(
            DataSource ds, long actorUserId, long schoolId, int claimYear, int claimMonth) {
        Objects.requireNonNull(ds, "ds");
        requireClaimsAccess(ds, actorUserId, schoolId);
        YearMonth ym = YearMonth.of(claimYear, claimMonth);
        LocalDate start = ym.atDay(1);
        LocalDate end = ym.atEndOfMonth();
        JdbcClient jdbc = JdbcClient.create(ds);

        long schoolYearId = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No active school year found."));
        String schoolName = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .orElse("School");

        record SchoolProg(String mode, BigDecimal cepFreePct) {}
        SchoolProg prog = jdbc.sql("""
                        SELECT meal_program_mode, cep_free_claiming_pct
                        FROM dbo.cafeteria_school_settings
                        WHERE school_id = ?
                        """)
                .param(schoolId)
                .query((rs, n) -> new SchoolProg(
                        rs.getString("meal_program_mode"),
                        rs.getBigDecimal("cep_free_claiming_pct")))
                .optional()
                .orElse(new SchoolProg(ChildNutritionCompliancePack.MODE_STANDARD_NSLP, null));

        int retentionYears = jdbc.sql("SELECT retention_fiscal_years FROM dbo.cafeteria_district_settings WHERE id = 1")
                .query(Integer.class)
                .optional()
                .orElse(3);

        record AggRow(String period, String tier, boolean reimbursable, boolean stateUniversal, int cnt) {}
        List<AggRow> aggs = jdbc.sql("""
                        SELECT s.meal_period,
                               s.claiming_tier_snapshot,
                               s.contains_reimbursable_meal,
                               s.state_universal_subsidized,
                               COUNT(DISTINCT s.id) AS sale_cnt
                        FROM dbo.cafeteria_ledger_transactions AS t
                        JOIN dbo.cafeteria_pos_sales AS s ON s.id = t.sale_id
                        WHERE t.entry_type = N'pos_sale'
                          AND s.school_id = ?
                          AND s.service_date BETWEEN ? AND ?
                          AND s.status = N'completed'
                          AND s.sync_conflict = 0
                        GROUP BY s.meal_period, s.claiming_tier_snapshot, s.contains_reimbursable_meal, s.state_universal_subsidized
                        """)
                .params(schoolId, Date.valueOf(start), Date.valueOf(end))
                .query((rs, n) -> new AggRow(
                        rs.getString("meal_period"),
                        rs.getString("claiming_tier_snapshot"),
                        rs.getBoolean("contains_reimbursable_meal"),
                        rs.getBoolean("state_universal_subsidized"),
                        rs.getInt("sale_cnt")))
                .list();

        int operatingDays = jdbc.sql("""
                        SELECT COUNT(DISTINCT s.service_date)
                        FROM dbo.cafeteria_ledger_transactions AS t
                        JOIN dbo.cafeteria_pos_sales AS s ON s.id = t.sale_id
                        WHERE t.entry_type = N'pos_sale'
                          AND s.school_id = ?
                          AND s.service_date BETWEEN ? AND ?
                          AND s.status = N'completed'
                          AND s.sync_conflict = 0
                          AND s.contains_reimbursable_meal = 1
                        """)
                .params(schoolId, Date.valueOf(start), Date.valueOf(end))
                .query(Integer.class)
                .optional()
                .orElse(0);

        int bFree = 0, bReduced = 0, bPaid = 0, bCepTotal = 0, bStateUniv = 0;
        int lFree = 0, lReduced = 0, lPaid = 0, lCepTotal = 0, lStateUniv = 0;
        int nonReimb = 0;
        boolean isCep = ChildNutritionCompliancePack.MODE_CEP.equalsIgnoreCase(prog.mode());

        for (AggRow row : aggs) {
            if (!row.reimbursable() || "adult".equalsIgnoreCase(row.tier()) || "guest".equalsIgnoreCase(row.tier())) {
                nonReimb += row.cnt();
                continue;
            }
            if ("breakfast".equalsIgnoreCase(row.period())) {
                if (isCep || row.tier().startsWith("cep_")) {
                    bCepTotal += row.cnt();
                } else if ("free".equalsIgnoreCase(row.tier())) {
                    bFree += row.cnt();
                } else if ("reduced".equalsIgnoreCase(row.tier())) {
                    bReduced += row.cnt();
                    if (row.stateUniversal()) bStateUniv += row.cnt();
                } else {
                    bPaid += row.cnt();
                    if (row.stateUniversal()) bStateUniv += row.cnt();
                }
            } else if ("lunch".equalsIgnoreCase(row.period())) {
                if (isCep || row.tier().startsWith("cep_")) {
                    lCepTotal += row.cnt();
                } else if ("free".equalsIgnoreCase(row.tier())) {
                    lFree += row.cnt();
                } else if ("reduced".equalsIgnoreCase(row.tier())) {
                    lReduced += row.cnt();
                    if (row.stateUniversal()) lStateUniv += row.cnt();
                } else {
                    lPaid += row.cnt();
                    if (row.stateUniversal()) lStateUniv += row.cnt();
                }
            }
        }

        // P1-31: Fail closed when a CEP school has no configured cep_free_claiming_pct (NEVER default to 100%).
        if ((isCep || bCepTotal > 0 || lCepTotal > 0) && prog.cepFreePct() == null) {
            throw new IllegalStateException(
                    "CEP school " + schoolId + " has no configured cep_free_claiming_pct (ISP x 1.6); "
                            + "configure CEP claiming percentages before building or certifying monthly claims.");
        }
        BigDecimal cepFreePct = prog.cepFreePct() != null ? prog.cepFreePct() : BigDecimal.ZERO;
        int bCepFree = bCepTotal == 0 ? 0
                : BigDecimal.valueOf(bCepTotal).multiply(cepFreePct).divide(HUNDRED, 0, RoundingMode.HALF_UP).intValue();
        int bCepPaid = Math.max(0, bCepTotal - bCepFree);
        int lCepFree = lCepTotal == 0 ? 0
                : BigDecimal.valueOf(lCepTotal).multiply(cepFreePct).divide(HUNDRED, 0, RoundingMode.HALF_UP).intValue();
        int lCepPaid = Math.max(0, lCepTotal - lCepFree);

        BigDecimal estFederal = RATE_BREAKFAST_FREE.multiply(BigDecimal.valueOf(bFree + bCepFree))
                .add(RATE_BREAKFAST_REDUCED.multiply(BigDecimal.valueOf(bReduced)))
                .add(RATE_BREAKFAST_PAID.multiply(BigDecimal.valueOf(bPaid + bCepPaid)))
                .add(RATE_LUNCH_FREE.multiply(BigDecimal.valueOf(lFree + lCepFree)))
                .add(RATE_LUNCH_REDUCED.multiply(BigDecimal.valueOf(lReduced)))
                .add(RATE_LUNCH_PAID.multiply(BigDecimal.valueOf(lPaid + lCepPaid)))
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal estState = RATE_MI_STATE_BREAKFAST.multiply(BigDecimal.valueOf(bStateUniv))
                .add(RATE_MI_STATE_LUNCH.multiply(BigDecimal.valueOf(lStateUniv)))
                .setScale(2, RoundingMode.HALF_UP);

        EditCheckResult editCheck = runEditChecks(ds, actorUserId, schoolId, claimYear, claimMonth);
        LocalDate retainUntil = computeRetentionDate(claimYear, claimMonth, retentionYears);

        Map<String, Object> summaryMap = new LinkedHashMap<>();
        summaryMap.put("breakfastFree", bFree);
        summaryMap.put("breakfastReduced", bReduced);
        summaryMap.put("breakfastPaid", bPaid);
        summaryMap.put("breakfastCepFree", bCepFree);
        summaryMap.put("breakfastCepPaid", bCepPaid);
        summaryMap.put("breakfastStateUniversal", bStateUniv);
        summaryMap.put("lunchFree", lFree);
        summaryMap.put("lunchReduced", lReduced);
        summaryMap.put("lunchPaid", lPaid);
        summaryMap.put("lunchCepFree", lCepFree);
        summaryMap.put("lunchCepPaid", lCepPaid);
        summaryMap.put("lunchStateUniversal", lStateUniv);
        summaryMap.put("nonReimbursable", nonReimb);
        String countsJson = JSON.writeValueAsString(summaryMap);

        record ExistingClaim(long id, String status, String explanation, LocalDate retainUntil, Instant certifiedAt) {}
        ExistingClaim existing = jdbc.sql("""
                        SELECT id, status, edit_check_explanation, retain_until_date, certified_at
                        FROM dbo.cafeteria_monthly_claims
                        WHERE school_id = ? AND claim_year = ? AND claim_month = ?
                        """)
                .params(schoolId, claimYear, claimMonth)
                .query((rs, n) -> {
                    Date ret = rs.getDate("retain_until_date");
                    LocalDateTime cert = rs.getObject("certified_at", LocalDateTime.class);
                    return new ExistingClaim(
                            rs.getLong("id"),
                            rs.getString("status"),
                            rs.getString("edit_check_explanation"),
                            ret == null ? null : ret.toLocalDate(),
                            cert == null ? null : cert.toInstant(ZoneOffset.UTC));
                })
                .optional()
                .orElse(null);

        long claimId;
        String status;
        String explanation;
        Instant certifiedAt;
        LocalDate effectiveRetain;
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

        if (existing == null) {
            try {
                claimId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.cafeteria_monthly_claims (
                                school_year_id, school_id, claim_year, claim_month, meal_program_mode,
                                operating_days, counts_summary_json,
                                estimated_federal_reimb_dollars, estimated_state_reimb_dollars,
                                edit_check_warning_count, status, retain_until_date, created_at, updated_at
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'draft', ?, ?, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setLong(1, schoolYearId);
                        ps.setLong(2, schoolId);
                        ps.setShort(3, (short) claimYear);
                        ps.setByte(4, (byte) claimMonth);
                        ps.setString(5, prog.mode());
                        ps.setByte(6, (byte) Math.min(31, operatingDays));
                        ps.setString(7, countsJson);
                        ps.setBigDecimal(8, estFederal);
                        ps.setBigDecimal(9, estState);
                        ps.setInt(10, editCheck.warningCount());
                        ps.setDate(11, Date.valueOf(retainUntil));
                        ps.setObject(12, nowUtc);
                        ps.setObject(13, nowUtc);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            keys.next();
                            return keys.getLong(1);
                        }
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to save monthly USDA claim draft.", e);
            }
            status = "draft";
            explanation = null;
            certifiedAt = null;
            effectiveRetain = retainUntil;
        } else {
            claimId = existing.id();
            status = existing.status();
            explanation = existing.explanation();
            certifiedAt = existing.certifiedAt();
            effectiveRetain = existing.retainUntil() != null ? existing.retainUntil() : retainUntil;
            if ("draft".equals(status)) {
                try {
                    new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.cafeteria_monthly_claims
                                SET meal_program_mode = ?,
                                    operating_days = ?,
                                    counts_summary_json = ?,
                                    estimated_federal_reimb_dollars = ?,
                                    estimated_state_reimb_dollars = ?,
                                    edit_check_warning_count = ?,
                                    retain_until_date = ?,
                                    updated_at = ?
                                WHERE id = ?
                                """)) {
                            ps.setString(1, prog.mode());
                            ps.setByte(2, (byte) Math.min(31, operatingDays));
                            ps.setString(3, countsJson);
                            ps.setBigDecimal(4, estFederal);
                            ps.setBigDecimal(5, estState);
                            ps.setInt(6, editCheck.warningCount());
                            ps.setDate(7, Date.valueOf(retainUntil));
                            ps.setObject(8, nowUtc);
                            ps.setLong(9, claimId);
                            ps.executeUpdate();
                        }
                    });
                } catch (SQLException e) {
                    throw new IllegalStateException("Failed to refresh monthly USDA claim draft.", e);
                }
            }
        }

        return new MonthlyClaimReport(
                claimId,
                schoolYearId,
                schoolId,
                schoolName,
                claimYear,
                claimMonth,
                prog.mode(),
                operatingDays,
                bFree, bReduced, bPaid, bCepFree, bCepPaid, bStateUniv,
                lFree, lReduced, lPaid, lCepFree, lCepPaid, lStateUniv,
                nonReimb,
                estFederal,
                estState,
                editCheck.warningCount(),
                explanation,
                status,
                effectiveRetain,
                certifiedAt,
                editCheck);
    }

    /** Certifies a monthly claim snapshot, blocking open offline duplicate conflicts and requiring an explanation for edit-check warnings. */
    public MonthlyClaimReport certifyMonthlyClaim(
            DataSource ds,
            long actorUserId,
            long schoolId,
            int claimYear,
            int claimMonth,
            String editCheckExplanation) {
        Objects.requireNonNull(ds, "ds");
        requireClaimsAccess(ds, actorUserId, schoolId);
        YearMonth ym = YearMonth.of(claimYear, claimMonth);
        LocalDate start = ym.atDay(1);
        LocalDate end = ym.atEndOfMonth();
        JdbcClient jdbc = JdbcClient.create(ds);

        // P1-30: Block monthly claim certification while any unresolved offline duplicate/sync conflict exists.
        int openConflicts = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.cafeteria_pos_sales AS s
                        WHERE s.school_id = ?
                          AND s.service_date BETWEEN ? AND ?
                          AND s.status = N'completed'
                          AND (
                              s.sync_conflict = 1
                              OR EXISTS (
                                  SELECT 1 FROM dbo.cafeteria_sync_conflicts AS c
                                  WHERE c.sale_id = s.id AND c.status = N'open'
                              )
                          )
                        """)
                .params(schoolId, Date.valueOf(start), Date.valueOf(end))
                .query(Integer.class)
                .optional()
                .orElse(0);
        if (openConflicts > 0) {
            throw new IllegalStateException(
                    "Cannot certify monthly claim while " + openConflicts
                            + " unresolved offline duplicate/sync conflict(s) remain open for " + ym + ".");
        }

        MonthlyClaimReport draft = buildMonthlyClaim(ds, actorUserId, schoolId, claimYear, claimMonth);
        String cleanNote = editCheckExplanation == null ? "" : editCheckExplanation.trim();
        if (draft.editCheckWarningCount() > 0 && cleanNote.isEmpty()) {
            throw new IllegalArgumentException(
                    "An edit-check explanation is required before certifying a month with attendance warnings.");
        }
        Instant now = clock.instant();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.cafeteria_monthly_claims
                        SET status = N'certified',
                            edit_check_explanation = ?,
                            certified_by_user_id = ?,
                            certified_at = ?,
                            updated_at = ?
                        WHERE id = ?
                        """)) {
                    if (!cleanNote.isEmpty()) {
                        ps.setString(1, cleanNote);
                    } else {
                        ps.setNull(1, Types.NVARCHAR);
                    }
                    ps.setLong(2, actorUserId);
                    ps.setObject(3, nowUtc);
                    ps.setObject(4, nowUtc);
                    ps.setLong(5, draft.claimId());
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to certify monthly USDA claim.", e);
        }
        return buildMonthlyClaim(ds, actorUserId, schoolId, claimYear, claimMonth);
    }

    /**
     * Renders a zero-egress USDA Monthly Claim &amp; V007 Edit-Check Audit Packet PDF via {@link PdfDocumentRenderer}.
     *
     * <p>Contains strictly building-level aggregates (zero individual student names or eligibility rows).
     */
    public byte[] renderMonthlyClaimPdf(
            DataSource ds,
            long actorUserId,
            String districtName,
            long schoolId,
            int claimYear,
            int claimMonth) {
        Objects.requireNonNull(ds, "ds");
        MonthlyClaimReport report = buildMonthlyClaim(ds, actorUserId, schoolId, claimYear, claimMonth);
        String schoolCode = JdbcClient.create(ds)
                .sql("SELECT COALESCE(state_school_code, N'') FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .orElse("");

        String safeDistrict = (districtName == null || districtName.isBlank()) ? "District" : districtName.trim();
        String monthLabel = Month.of(claimMonth).name().charAt(0)
                + Month.of(claimMonth).name().substring(1).toLowerCase(Locale.ROOT)
                + " " + claimYear;
        DistrictHeader header = new DistrictHeader(safeDistrict, "", report.schoolName(), schoolCode);

        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of("Claim period", monthLabel, report.status().toUpperCase(Locale.ROOT)));
        rows.add(List.of("Meal program mode", formatProgramMode(report.mealProgramMode()),
                report.operatingDays() + " operating day(s)"));
        rows.add(List.of("Audit retention (7 CFR 210.23(c))",
                "Retain until " + report.retainUntilDate(), "Current FY + 3 fiscal years"));
        rows.add(List.of("Breakfast (SBP) - Free / Reduced / Paid",
                report.breakfastFree() + " / " + report.breakfastReduced() + " / " + report.breakfastPaid(),
                "Total: " + report.totalReimbursableBreakfasts()));
        if (report.breakfastCepFree() > 0 || report.breakfastCepPaid() > 0) {
            rows.add(List.of("Breakfast (CEP split)",
                    "Free: " + report.breakfastCepFree() + ", Paid: " + report.breakfastCepPaid(),
                    "CEP ISP x 1.6"));
        }
        rows.add(List.of("Lunch (NSLP) - Free / Reduced / Paid",
                report.lunchFree() + " / " + report.lunchReduced() + " / " + report.lunchPaid(),
                "Total: " + report.totalReimbursableLunches()));
        if (report.lunchCepFree() > 0 || report.lunchCepPaid() > 0) {
            rows.add(List.of("Lunch (CEP split)",
                    "Free: " + report.lunchCepFree() + ", Paid: " + report.lunchCepPaid(),
                    "CEP ISP x 1.6"));
        }
        rows.add(List.of("Michigan School Meals state supplement",
                "Breakfasts: " + report.breakfastStateUniversal() + ", Lunches: " + report.lunchStateUniversal(),
                "Est. state: $" + report.estimatedStateReimbDollars().toPlainString()));
        rows.add(List.of("Estimated federal reimbursement",
                "$" + report.estimatedFederalReimbDollars().toPlainString(),
                "Non-reimbursable sales: " + report.nonReimbursableCount()));
        rows.add(List.of("V007 Attendance Edit Check",
                report.editCheck().allPassed()
                        ? "All serving days passed"
                        : report.editCheckWarningCount() + " serving day warning(s)",
                "Factor: " + report.editCheck().attendanceFactorPct() + "% (enrolled: "
                        + report.editCheck().enrolledCount() + ")"));
        if (report.editCheckExplanation() != null && !report.editCheckExplanation().isBlank()) {
            rows.add(List.of("Director edit-check explanation", report.editCheckExplanation(), "Recorded"));
        }
        for (EditCheckDayRow day : report.editCheck().days()) {
            rows.add(List.of(
                    day.serviceDate().toString() + " (" + day.mealPeriod() + ")",
                    "Claimed: " + day.reimbursableClaimed() + " | Present: " + day.studentsPresent()
                            + " | Cap: " + day.attendanceFactorCap(),
                    day.status().toUpperCase(Locale.ROOT)));
        }

        TabularReportDocument doc = new TabularReportDocument(
                "USDA / MDE Monthly Meal Claim Summary",
                report.schoolName() + " - " + monthLabel + " (Aggregate Building Counts Only)",
                Instant.now(clock),
                header,
                List.of("Section / Serving Date", "Counts & Details", "Status / Total"),
                rows);
        return pdfRenderer.renderTabularReport(doc);
    }

    private void requireClaimsAccess(DataSource ds, long actorUserId, long schoolId) {
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled()) {
            throw new SecurityException("Cafeteria module is disabled.");
        }
        if (!desk.posEnabled()) {
            throw new IllegalStateException("Monthly POS claims are disabled in eligibility-only mode.");
        }
        if (!desk.canClaimsAndGl()) {
            throw new SecurityException("Not authorized to view or certify monthly USDA claims.");
        }
        if (!desk.allowsSchool(schoolId)) {
            throw new SecurityException("School is outside your cafeteria claims reach.");
        }
    }

    private static int attendanceFactorCap(int eligibleCount, BigDecimal factorPct) {
        if (eligibleCount <= 0) {
            return 0;
        }
        return BigDecimal.valueOf(eligibleCount)
                .multiply(factorPct)
                .divide(HUNDRED, 0, RoundingMode.CEILING)
                .intValue();
    }

    private static LocalDate computeRetentionDate(int claimYear, int claimMonth, int retentionYears) {
        // Federal/Michigan school fiscal year ends June 30; retain current FY + retentionYears (min 3).
        int fyEndYear = claimMonth >= 7 ? claimYear + 1 : claimYear;
        int years = Math.max(3, retentionYears);
        return LocalDate.of(fyEndYear + years, Month.JUNE, 30);
    }

    private static String formatProgramMode(String mode) {
        if (mode == null) {
            return "Standard NSLP / SBP";
        }
        return switch (mode.toLowerCase(Locale.ROOT)) {
            case "cep" -> "Community Eligibility Provision (CEP)";
            case "provision_2" -> "Provision 2";
            default -> "Standard NSLP / SBP";
        };
    }
}
