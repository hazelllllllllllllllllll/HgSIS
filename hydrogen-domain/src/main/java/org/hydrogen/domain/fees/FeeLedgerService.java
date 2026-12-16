package org.hydrogen.domain.fees;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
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
import org.hydrogen.domain.fees.FeeModels.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Core domain service for Michigan fee catalog management, immutable {@code DECIMAL(10,2)} double-entry
 * ledger postings, course/device/library/athletic charge assessments, automated household athletic family
 * caps, stigma-free athletic clearance rosters, waiver review posting, and FERPA Age-18-gated read-only
 * Parent/Student Portal summaries ({@code V028}/{@code V029}).
 */
public class FeeLedgerService {

    public static final Set<String> VALID_CATEGORIES = Set.of(
            "course_lab", "device_damage", "device_protection", "athletics", "ap_ib_exam",
            "field_trip", "library_textbook", "activity_club", "parking", "other");
    public static final Set<String> VALID_SEASONS = Set.of("fall", "winter", "spring", "year_round");
    public static final Set<String> VALID_LEVELS = Set.of("varsity", "jv", "freshman", "middle_school", "club");
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final BigDecimal PROTECTION_SECOND_INCIDENT_DEDUCTIBLE = new BigDecimal("25.00");
    private static final int LOCK_TIMEOUT_SECONDS = 10;

    private final FeeAccessService access;
    private final FeeWaiverCipherService waiverCipher;
    private final AppLockService locks;
    private final PortalAccessService portalAccess;

    public FeeLedgerService(
            FeeAccessService access,
            FeeWaiverCipherService waiverCipher,
            AppLockService locks,
            PortalAccessService portalAccess) {
        this.access = Objects.requireNonNull(access, "access");
        this.waiverCipher = Objects.requireNonNull(waiverCipher, "waiverCipher");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
    }

    // ---- District Settings -----------------------------------------------------------------------------

    public DistrictSettings loadSettings(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT gl_accounting_basis, default_cash_gl_fund11, default_cash_gl_fund29,
                               default_ar_gl_fund11, default_ar_gl_fund29, default_gateway_fee_gl,
                               drawer_variance_tolerance, default_opening_float, nsf_fee_amount,
                               high_balance_threshold, overdue_days_threshold, allow_portal_partial_payments,
                               neutral_waiver_label, sync_waivers_from_nutrition,
                               student_athletic_annual_cap, household_athletic_season_cap, household_athletic_annual_cap
                        FROM dbo.fee_district_settings
                        WHERE id = 1
                        """)
                .query((rs, n) -> new DistrictSettings(
                        rs.getString("gl_accounting_basis"),
                        rs.getString("default_cash_gl_fund11"),
                        rs.getString("default_cash_gl_fund29"),
                        rs.getString("default_ar_gl_fund11"),
                        rs.getString("default_ar_gl_fund29"),
                        rs.getString("default_gateway_fee_gl"),
                        rs.getBigDecimal("drawer_variance_tolerance"),
                        rs.getBigDecimal("default_opening_float"),
                        rs.getBigDecimal("nsf_fee_amount"),
                        rs.getBigDecimal("high_balance_threshold"),
                        rs.getInt("overdue_days_threshold"),
                        rs.getBoolean("allow_portal_partial_payments"),
                        rs.getString("neutral_waiver_label"),
                        rs.getBoolean("sync_waivers_from_nutrition"),
                        rs.getBigDecimal("student_athletic_annual_cap"),
                        rs.getBigDecimal("household_athletic_season_cap"),
                        rs.getBigDecimal("household_athletic_annual_cap")))
                .optional()
                .orElse(new DistrictSettings(
                        "cash", "11-0101-0000-000-0000-00000", "29-0101-0000-000-0000-00000",
                        "11-0121-0000-000-0000-00000", "29-0121-0000-000-0000-00000",
                        "11-0252-7410-000-0000-00000", FeeModels.ZERO, new BigDecimal("50.00"),
                        FeeModels.ZERO, new BigDecimal("100.00"), 30, true,
                        "District Fee Adjustment", false, null, null, null));
    }

    public DistrictSettings updateSettings(DataSource ds, long actorUserId, UpdateDistrictSettingsRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageCatalog()) {
            throw new SecurityException("Not authorized to update Fees district settings.");
        }
        String basis = req.glAccountingBasis() == null ? "cash" : req.glAccountingBasis().trim().toLowerCase(Locale.ROOT);
        if (!"cash".equals(basis) && !"modified_accrual".equals(basis)) {
            throw new IllegalArgumentException("GL accounting basis must be 'cash' or 'modified_accrual'.");
        }
        String cash11 = requireNonBlank(req.defaultCashGlFund11(), "Fund 11 cash GL account", 64);
        String cash29 = requireNonBlank(req.defaultCashGlFund29(), "Fund 29 cash GL account", 64);
        rejectFund25Gl(cash11);
        rejectFund25Gl(cash29);
        if (req.defaultArGlFund11() != null && !req.defaultArGlFund11().isBlank()) rejectFund25Gl(req.defaultArGlFund11());
        if (req.defaultArGlFund29() != null && !req.defaultArGlFund29().isBlank()) rejectFund25Gl(req.defaultArGlFund29());

        BigDecimal tol = requireNonNegative(req.drawerVarianceTolerance(), "Drawer variance tolerance");
        BigDecimal openingFloat = requireNonNegative(req.defaultOpeningFloat(), "Default opening float");
        BigDecimal nsfFee = requireNonNegative(req.nsfFeeAmount(), "Returned check fee");
        BigDecimal highBal = requireNonNegative(req.highBalanceThreshold(), "High balance threshold");
        if (req.overdueDaysThreshold() < 1 || req.overdueDaysThreshold() > 365) {
            throw new IllegalArgumentException("Overdue days threshold must be between 1 and 365.");
        }
        String neutralLabel = (req.neutralWaiverLabel() == null || req.neutralWaiverLabel().isBlank())
                ? "District Fee Adjustment" : truncate(req.neutralWaiverLabel().trim(), 100);
        rejectFrplLanguage(neutralLabel);

        BigDecimal stuCap = optionalNonNegative(req.studentAthleticAnnualCap(), "Student athletic annual cap");
        BigDecimal hhSeasonCap = optionalNonNegative(req.householdAthleticSeasonCap(), "Household athletic season cap");
        BigDecimal hhYearCap = optionalNonNegative(req.householdAthleticAnnualCap(), "Household athletic annual cap");

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.fee_district_settings
                        SET gl_accounting_basis = ?,
                            default_cash_gl_fund11 = ?,
                            default_cash_gl_fund29 = ?,
                            default_ar_gl_fund11 = ?,
                            default_ar_gl_fund29 = ?,
                            default_gateway_fee_gl = ?,
                            drawer_variance_tolerance = ?,
                            default_opening_float = ?,
                            nsf_fee_amount = ?,
                            high_balance_threshold = ?,
                            overdue_days_threshold = ?,
                            allow_portal_partial_payments = ?,
                            neutral_waiver_label = ?,
                            student_athletic_annual_cap = ?,
                            household_athletic_season_cap = ?,
                            household_athletic_annual_cap = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = 1
                        """)) {
                    ps.setString(1, basis);
                    ps.setString(2, cash11);
                    ps.setString(3, cash29);
                    setNullableString(ps, 4, req.defaultArGlFund11(), 64);
                    setNullableString(ps, 5, req.defaultArGlFund29(), 64);
                    setNullableString(ps, 6, req.defaultGatewayFeeGl(), 64);
                    ps.setBigDecimal(7, tol);
                    ps.setBigDecimal(8, openingFloat);
                    ps.setBigDecimal(9, nsfFee);
                    ps.setBigDecimal(10, highBal);
                    ps.setInt(11, req.overdueDaysThreshold());
                    ps.setBoolean(12, req.allowPortalPartialPayments());
                    ps.setString(13, neutralLabel);
                    setNullableDecimal(ps, 14, stuCap);
                    setNullableDecimal(ps, 15, hhSeasonCap);
                    setNullableDecimal(ps, 16, hhYearCap);
                    ps.setLong(17, actorUserId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update Fees district settings", e);
        }
        return loadSettings(ds);
    }

    // ---- Michigan Fee Catalog (Fund 11 General & Fund 29 Student Activity; rejects Fund 25) ------------

    public List<CatalogItem> listCatalogItems(DataSource ds, long actorUserId, Long schoolIdFilter, boolean activeOnly) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canAccessAnyFeesRoute()) {
            throw new SecurityException("Not authorized to view fee catalog.");
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT c.id, c.school_id, sc.name AS school_name, c.item_code, c.title, c.fee_category,
                       c.default_amount, c.course_id,
                       CASE WHEN co.id IS NULL THEN NULL
                            ELSE (co.course_code COLLATE DATABASE_DEFAULT + N' - ' + co.title COLLATE DATABASE_DEFAULT)
                       END AS course_label,
                       c.drop_grace_days, c.waiver_eligible, c.waiver_tier_a_pct, c.waiver_tier_b_pct,
                       c.fund_code, c.function_code, c.object_code, c.program_code, c.grant_code,
                       c.gl_revenue_account, c.michigan_fee_basis_note, c.active
                FROM dbo.fee_catalog_items AS c
                LEFT JOIN dbo.schools AS sc ON sc.id = c.school_id
                LEFT JOIN dbo.courses AS co ON co.id = c.course_id
                WHERE 1 = 1
                """);
        if (activeOnly) {
            sql.append(" AND c.active = 1 ");
        }
        if (schoolIdFilter != null) {
            sql.append(" AND (c.school_id IS NULL OR c.school_id = ?) ");
            params.add(schoolIdFilter);
        } else if (!desk.districtWide() && !desk.schoolIds().isEmpty()) {
            sql.append(" AND (c.school_id IS NULL OR c.school_id IN (");
            appendPlaceholders(sql, desk.schoolIds().size());
            sql.append(")) ");
            params.addAll(desk.schoolIds());
        }
        sql.append(" ORDER BY c.active DESC, c.fee_category, c.title, c.id");
        return JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query(FeeLedgerService::mapCatalogItem)
                .list();
    }

    public long createCatalogItem(DataSource ds, long actorUserId, SaveCatalogItemRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageCatalog()) {
            throw new SecurityException("Not authorized to manage fee catalog.");
        }
        if (req.schoolId() != null && !desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to manage catalog items for school " + req.schoolId());
        }
        String code = requireNonBlank(req.itemCode(), "Item code", 40).toUpperCase(Locale.ROOT);
        String title = requireNonBlank(req.title(), "Fee title", 160);
        String category = requireAllowed(req.feeCategory(), VALID_CATEGORIES, "Fee category");
        BigDecimal amount = requireNonNegative(req.defaultAmount(), "Default amount");
        String fundCode = (req.fundCode() == null || req.fundCode().isBlank())
                ? defaultFundForCategory(category) : req.fundCode().trim();
        if ("25".equals(fundCode)) {
            throw new IllegalArgumentException(
                    "Fund 25 (Food Service) cannot be commingled with general student fee accounts; use Fund 11 or Fund 29.");
        }
        String functionCode = (req.functionCode() == null || req.functionCode().isBlank())
                ? defaultFunctionForCategory(category) : truncate(req.functionCode().trim(), 8);
        String objectCode = (req.objectCode() == null || req.objectCode().isBlank())
                ? defaultObjectForCategory(category, fundCode) : truncate(req.objectCode().trim(), 8);
        String programCode = (req.programCode() == null || req.programCode().isBlank())
                ? "000" : truncate(req.programCode().trim(), 8);
        String grantCode = (req.grantCode() == null || req.grantCode().isBlank())
                ? "0000" : truncate(req.grantCode().trim(), 8);

        String eemCode = req.schoolId() == null ? "00000" : loadSchoolEemCode(JdbcClient.create(ds), req.schoolId());
        String glRevenue = (req.glRevenueAccount() == null || req.glRevenueAccount().isBlank())
                ? formatMpsamAccount(fundCode, objectCode, "0000", programCode, grantCode, eemCode)
                : truncate(req.glRevenueAccount().trim(), 64);
        rejectFund25Gl(glRevenue);

        BigDecimal tierA = req.waiverTierAPct() == null ? new BigDecimal("100.00") : FeeModels.money(req.waiverTierAPct());
        BigDecimal tierB = req.waiverTierBPct() == null ? new BigDecimal("50.00") : FeeModels.money(req.waiverTierBPct());
        validatePct(tierA, "Tier A waiver percent");
        validatePct(tierB, "Tier B waiver percent");

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.fee_catalog_items
                            (school_id, item_code, title, fee_category, default_amount, course_id, drop_grace_days,
                             waiver_eligible, waiver_tier_a_pct, waiver_tier_b_pct, fund_code, function_code,
                             object_code, program_code, grant_code, gl_revenue_account, michigan_fee_basis_note, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    setNullableLong(ps, 1, req.schoolId());
                    ps.setString(2, code);
                    ps.setString(3, title);
                    ps.setString(4, category);
                    ps.setBigDecimal(5, amount);
                    setNullableLong(ps, 6, req.courseId());
                    setNullableInt(ps, 7, req.dropGraceDays());
                    ps.setBoolean(8, req.waiverEligible());
                    ps.setBigDecimal(9, tierA);
                    ps.setBigDecimal(10, tierB);
                    ps.setString(11, fundCode);
                    setNullableString(ps, 12, functionCode, 8);
                    setNullableString(ps, 13, objectCode, 8);
                    setNullableString(ps, 14, programCode, 8);
                    setNullableString(ps, 15, grantCode, 8);
                    ps.setString(16, glRevenue);
                    setNullableString(ps, 17, req.michiganFeeBasisNote(), 300);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create fee catalog item", e);
        }
    }

    public void setCatalogItemActive(DataSource ds, long actorUserId, long catalogId, boolean active) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageCatalog()) {
            throw new SecurityException("Not authorized to update fee catalog.");
        }
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.fee_catalog_items SET active = ?, updated_at = SYSUTCDATETIME() WHERE id = ?
                        """)) {
                    ps.setBoolean(1, active);
                    ps.setLong(2, catalogId);
                    ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update fee catalog item status", e);
        }
    }

    // ---- Charge Assessment (Individual, Batch Course, Device Protection Plan, Library Return) ----------

    public AssessChargeResult assessCharge(DataSource ds, long actorUserId, AssessChargeRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.moduleEnabled() || !stuAccess.canAssessCharges()) {
            throw new SecurityException("Not authorized to assess fees for student " + req.studentId());
        }
        return locks.withTransactionLock(ds, "fees:student:" + req.studentId(), LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn ->
                        assessChargeInLockedTx(ds, jdbc, actorUserId, req, null, null));
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to assess fee charge", e);
            }
        });
    }

    /**
     * Idempotently assesses a course-linked fee catalog item to every active student enrolled in
     * sections of that course in the current school year.
     */
    public BatchAssessCourseResult batchAssessCourse(DataSource ds, long actorUserId, long catalogId, LocalDate dueOn) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canAssessCharges()) {
            throw new SecurityException("Not authorized to run batch course fee assessments.");
        }
        CatalogItem cat = loadCatalogItemById(JdbcClient.create(ds), catalogId)
                .orElseThrow(() -> new IllegalArgumentException("Fee catalog item not found: " + catalogId));
        if (cat.courseId() == null) {
            throw new IllegalArgumentException("Catalog item is not linked to a course.");
        }
        long sy = currentSchoolYearId(ds);
        record Target(long studentId, long schoolId, Long termId, long sectionId) {}
        List<Target> targets = JdbcClient.create(ds)
                .sql("""
                        SELECT ss.student_id, sec.school_id, sec.term_id, sec.id AS section_id
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        JOIN dbo.students AS st ON st.id = ss.student_id
                        WHERE sec.course_id = ?
                          AND sec.school_year_id = ?
                          AND ss.status = N'active'
                          AND st.status = N'active'
                        ORDER BY ss.student_id, sec.id
                        """)
                .params(cat.courseId(), sy)
                .query((rs, n) -> {
                    long tId = rs.getLong("term_id");
                    boolean tNull = rs.wasNull();
                    return new Target(rs.getLong("student_id"), rs.getLong("school_id"),
                            tNull ? null : tId, rs.getLong("section_id"));
                })
                .list();

        int assessed = 0;
        int skipped = 0;
        int autoAdjusted = 0;
        BigDecimal totalAssessed = FeeModels.ZERO;
        for (Target t : targets) {
            if (!desk.allowsSchool(t.schoolId())) {
                continue;
            }
            String idem = "course:" + t.studentId() + ":" + catalogId + ":" + sy + ":" + t.sectionId();
            AssessChargeResult res = assessCharge(ds, actorUserId, new AssessChargeRequest(
                    t.studentId(), catalogId, null, null, dueOn, t.termId(), t.sectionId(),
                    null, null, idem, false));
            if (res.duplicateSkipped()) {
                skipped++;
            } else {
                assessed++;
                totalAssessed = totalAssessed.add(res.assessedAmount());
                if (res.adjustedAmount().signum() > 0) {
                    autoAdjusted++;
                }
            }
        }
        return new BatchAssessCourseResult(catalogId, assessed, skipped, autoAdjusted, FeeModels.money(totalAssessed));
    }

    /**
     * Auto-reverses unpaid course fees when a student drops a section within {@code drop_grace_days}.
     * Returns the count of obligations reversed.
     */
    public int reverseDroppedCourseFee(DataSource ds, long actorUserId, long studentId, long sectionId, LocalDate droppedOn) {
        Objects.requireNonNull(ds, "ds");
        LocalDate dropDate = droppedOn != null ? droppedOn : LocalDate.now();
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.moduleEnabled() || !(stuAccess.canAssessCharges() || stuAccess.canVoidRefundAdjust())) {
            throw new SecurityException("Not authorized to reverse dropped course fees.");
        }
        return locks.withTransactionLock(ds, "fees:student:" + studentId, LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    record Candidate(long obId, long schoolId, long syId, BigDecimal rem, String fundCode,
                                     String glRev, Integer graceDays, LocalDate assessedDate, BigDecimal paidAmount) {}
                    List<Candidate> obs = jdbc.sql("""
                                    SELECT ob.id, ob.school_id, ob.school_year_id, ob.remaining_balance,
                                           ob.fund_code, ob.gl_revenue_account, cat.drop_grace_days,
                                           CAST(ob.assessed_at AS DATE) AS assessed_date, ob.paid_amount
                                    FROM dbo.fee_student_obligations AS ob
                                    JOIN dbo.fee_catalog_items AS cat ON cat.id = ob.fee_catalog_id
                                    WHERE ob.student_id = ? AND ob.section_id = ?
                                      AND ob.remaining_balance > 0.00
                                      AND ob.status IN (N'open', N'partially_paid')
                                    """)
                            .params(studentId, sectionId)
                            .query((rs, n) -> {
                                int gd = rs.getInt("drop_grace_days");
                                boolean gdNull = rs.wasNull();
                                Date ad = rs.getDate("assessed_date");
                                return new Candidate(
                                        rs.getLong("id"), rs.getLong("school_id"), rs.getLong("school_year_id"),
                                        rs.getBigDecimal("remaining_balance"), rs.getString("fund_code"),
                                        rs.getString("gl_revenue_account"), gdNull ? null : gd,
                                        ad != null ? ad.toLocalDate() : dropDate, rs.getBigDecimal("paid_amount"));
                            })
                            .list();
                    DistrictSettings settings = loadSettings(ds);
                    int count = 0;
                    for (Candidate c : obs) {
                        int grace = c.graceDays() == null ? 10 : c.graceDays();
                        if (!dropDate.isAfter(c.assessedDate().plusDays(grace)) && c.paidAmount().signum() == 0) {
                            long acctId = ensureAccount(jdbc, studentId);
                            BigDecimal rev = FeeModels.money(c.rem());
                            long txnId = postLedgerTxn(jdbc, acctId, studentId, c.schoolId(), c.syId(),
                                    "void_reversal", "course_drop_reversal", rev.negate(), "none",
                                    null, null, c.obId(), null, null, null, null,
                                    "Course drop grace period reversal", actorUserId);
                            insertAllocation(jdbc, txnId, c.obId(), rev.negate());
                            jdbc.sql("""
                                    UPDATE dbo.fee_student_obligations
                                    SET reversed_amount = reversed_amount + ?, remaining_balance = 0.00,
                                        status = N'reversed', updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """).params(rev, c.obId()).update();
                            if ("modified_accrual".equals(settings.glAccountingBasis())) {
                                String arGl = arGlForFund(settings, c.fundCode());
                                postBalancedGlLines(jdbc, txnId, c.schoolId(), c.syId(), dropDate, c.fundCode(),
                                        null, null, c.glRev(), arGl, rev, "Course drop reversal");
                            }
                            count++;
                        }
                    }
                    return count;
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to reverse dropped course fee", e);
            }
        });
    }

    /** 1-click "Item Returned - Reverse Fine" for library/textbook fines. */
    public long markLibraryItemReturned(DataSource ds, long actorUserId, long obligationId) {
        Objects.requireNonNull(ds, "ds");
        record ObInfo(long studentId, long schoolId, long syId, String category, String fundCode,
                      String glRev, BigDecimal rem, String itemRef) {}
        ObInfo ob = JdbcClient.create(ds)
                .sql("""
                        SELECT student_id, school_id, school_year_id, fee_category, fund_code,
                               gl_revenue_account, remaining_balance, item_reference
                        FROM dbo.fee_student_obligations
                        WHERE id = ?
                        """)
                .param(obligationId)
                .query((rs, n) -> new ObInfo(
                        rs.getLong("student_id"), rs.getLong("school_id"), rs.getLong("school_year_id"),
                        rs.getString("fee_category"), rs.getString("fund_code"), rs.getString("gl_revenue_account"),
                        rs.getBigDecimal("remaining_balance"), rs.getString("item_reference")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Obligation not found: " + obligationId));
        if (!"library_textbook".equals(ob.category())) {
            throw new IllegalArgumentException("Only library or textbook fines support item-returned reversal.");
        }
        var stuAccess = access.studentAccessFor(ds, actorUserId, ob.studentId());
        if (!stuAccess.moduleEnabled() || !(stuAccess.canAssessCharges() || stuAccess.canVoidRefundAdjust())) {
            throw new SecurityException("Not authorized to reverse library fine.");
        }
        return locks.withTransactionLock(ds, "fees:student:" + ob.studentId(), LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    BigDecimal rem = jdbc.sql("SELECT remaining_balance FROM dbo.fee_student_obligations WHERE id = ?")
                            .param(obligationId).query(BigDecimal.class).single();
                    rem = FeeModels.money(rem);
                    if (rem.signum() <= 0) {
                        throw new IllegalArgumentException("Fine has no remaining open balance to reverse.");
                    }
                    long acctId = ensureAccount(jdbc, ob.studentId());
                    String memo = ob.itemRef() == null || ob.itemRef().isBlank()
                            ? "Item returned - fine reversed"
                            : "Item returned (" + ob.itemRef() + ") - fine reversed";
                    long txnId = postLedgerTxn(jdbc, acctId, ob.studentId(), ob.schoolId(), ob.syId(),
                            "void_reversal", "item_returned_reversal", rem.negate(), "none",
                            null, null, obligationId, null, null, null, null, memo, actorUserId);
                    insertAllocation(jdbc, txnId, obligationId, rem.negate());
                    jdbc.sql("""
                            UPDATE dbo.fee_student_obligations
                            SET reversed_amount = reversed_amount + ?, remaining_balance = 0.00,
                                status = N'reversed', updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """).params(rem, obligationId).update();
                    DistrictSettings settings = loadSettings(ds);
                    if ("modified_accrual".equals(settings.glAccountingBasis())) {
                        postBalancedGlLines(jdbc, txnId, ob.schoolId(), ob.syId(), LocalDate.now(), ob.fundCode(),
                                null, null, ob.glRev(), arGlForFund(settings, ob.fundCode()), rem, memo);
                    }
                    return txnId;
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to reverse library fine", e);
            }
        });
    }

    // ---- Void, Refund, Manual Adjustment & Sibling Credit Transfer -------------------------------------

    public long postAdjustment(DataSource ds, long actorUserId, PostAdjustmentRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.moduleEnabled() || !stuAccess.canVoidRefundAdjust()) {
            throw new SecurityException("Not authorized to post fee voids, refunds, or adjustments.");
        }
        String txnType = req.txnType() == null ? "" : req.txnType().trim().toLowerCase(Locale.ROOT);
        BigDecimal amount = requirePositive(req.amount(), "Adjustment amount");
        String memo = requireNonBlank(req.memo(), "Adjustment memo", 300);
        rejectFrplLanguage(memo);

        if ("sibling_transfer".equals(txnType)) {
            if (req.targetSiblingStudentId() == null || req.targetSiblingStudentId() == req.studentId()) {
                throw new IllegalArgumentException("A different sibling student must be selected for credit transfer.");
            }
            return postSiblingCreditTransfer(ds, actorUserId, req.studentId(), req.targetSiblingStudentId(), amount, memo);
        }

        if (!Set.of("void_reversal", "waiver", "refund", "adjustment").contains(txnType)) {
            throw new IllegalArgumentException("Unsupported adjustment transaction type: " + txnType);
        }

        return locks.withTransactionLock(ds, "fees:student:" + req.studentId(), LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    DistrictSettings settings = loadSettings(ds);
                    long acctId = ensureAccount(jdbc, req.studentId());
                    long sy = currentSchoolYearId(ds);
                    long schoolId = studentSchoolId(jdbc, req.studentId());

                    if ("refund".equals(txnType)) {
                        BigDecimal currentBal = jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE id = ?")
                                .param(acctId).query(BigDecimal.class).single();
                        if (currentBal.signum() >= 0 || currentBal.abs().compareTo(amount) < 0) {
                            throw new IllegalArgumentException("Refund amount exceeds available student credit balance.");
                        }
                        long txnId = postLedgerTxn(jdbc, acctId, req.studentId(), schoolId, sy,
                                "refund", req.subtypeCode() != null ? req.subtypeCode() : "overpayment_refund",
                                amount, "check", null, null, req.obligationId(), null, null, null, null,
                                memo, actorUserId);
                        String revGl = formatMpsamAccount("11", "0199", "0000", "000", "0000",
                                loadSchoolEemCode(jdbc, schoolId));
                        postBalancedGlLines(jdbc, txnId, schoolId, sy, LocalDate.now(), "11",
                                null, "0199", revGl, settings.defaultCashGlFund11(), amount, memo);
                        return txnId;
                    }

                    // void_reversal, waiver, adjustment against a specific obligation (credit reduces balance)
                    if (req.obligationId() != null) {
                        record Ob(long id, long obSchoolId, long obSy, String fundCode, String glRev, BigDecimal rem) {}
                        Ob ob = jdbc.sql("""
                                        SELECT id, school_id, school_year_id, fund_code, gl_revenue_account, remaining_balance
                                        FROM dbo.fee_student_obligations
                                        WHERE id = ? AND student_id = ?
                                        """)
                                .params(req.obligationId(), req.studentId())
                                .query((rs, n) -> new Ob(rs.getLong("id"), rs.getLong("school_id"),
                                        rs.getLong("school_year_id"), rs.getString("fund_code"),
                                        rs.getString("gl_revenue_account"), rs.getBigDecimal("remaining_balance")))
                                .optional()
                                .orElseThrow(() -> new IllegalArgumentException("Obligation not found for student."));
                        BigDecimal rem = FeeModels.money(ob.rem());
                        if (amount.compareTo(rem) > 0) {
                            throw new IllegalArgumentException("Amount cannot exceed remaining balance of " + FeeModels.formatUsd(rem) + ".");
                        }
                        long txnId = postLedgerTxn(jdbc, acctId, req.studentId(), ob.obSchoolId(), ob.obSy(),
                                txnType, req.subtypeCode(), amount.negate(), "none",
                                null, null, ob.id(), null, null, null, null, memo, actorUserId);
                        insertAllocation(jdbc, txnId, ob.id(), amount.negate());
                        BigDecimal newRem = FeeModels.money(rem.subtract(amount));
                        if ("waiver".equals(txnType)) {
                            String nextStatus = newRem.signum() == 0 ? "waived" : "partially_paid";
                            jdbc.sql("""
                                    UPDATE dbo.fee_student_obligations
                                    SET waived_amount = waived_amount + ?, remaining_balance = ?, status = ?, updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """).params(amount, newRem, nextStatus, ob.id()).update();
                        } else {
                            String nextStatus = newRem.signum() == 0 ? "reversed" : "partially_paid";
                            jdbc.sql("""
                                    UPDATE dbo.fee_student_obligations
                                    SET reversed_amount = reversed_amount + ?, remaining_balance = ?, status = ?, updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """).params(amount, newRem, nextStatus, ob.id()).update();
                        }
                        if ("modified_accrual".equals(settings.glAccountingBasis())) {
                            postBalancedGlLines(jdbc, txnId, ob.obSchoolId(), ob.obSy(), LocalDate.now(),
                                    ob.fundCode(), null, null, ob.glRev(), arGlForFund(settings, ob.fundCode()), amount, memo);
                        }
                        return txnId;
                    }

                    // General account credit adjustment
                    return postLedgerTxn(jdbc, acctId, req.studentId(), schoolId, sy,
                            txnType, req.subtypeCode() != null ? req.subtypeCode() : "write_off",
                            amount.negate(), "none", null, null, null, null, null, null, null,
                            memo, actorUserId);
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to post ledger adjustment", e);
            }
        });
    }

    private long postSiblingCreditTransfer(
            DataSource ds, long actorUserId, long fromStudentId, long toStudentId, BigDecimal amount, String memo) {
        if (!areHouseholdSiblings(JdbcClient.create(ds), fromStudentId, toStudentId)) {
            throw new IllegalArgumentException("Credit transfers are permitted only between verified household siblings.");
        }
        long firstLock = Math.min(fromStudentId, toStudentId);
        long secondLock = Math.max(fromStudentId, toStudentId);
        return locks.withTransactionLock(ds, "fees:student:" + firstLock, LOCK_TIMEOUT_SECONDS, jdbc ->
                locks.withTransactionLock(ds, "fees:student:" + secondLock, LOCK_TIMEOUT_SECONDS, jdbc2 -> {
                    try {
                        return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                            long fromAcct = ensureAccount(jdbc2, fromStudentId);
                            long toAcct = ensureAccount(jdbc2, toStudentId);
                            BigDecimal fromBal = jdbc2.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE id = ?")
                                    .param(fromAcct).query(BigDecimal.class).single();
                            if (fromBal.signum() >= 0 || fromBal.abs().compareTo(amount) < 0) {
                                throw new IllegalArgumentException("Source student does not have enough credit balance to transfer.");
                            }
                            long sy = currentSchoolYearId(ds);
                            String pairUuid = UUID.randomUUID().toString();
                            long outTxn = postLedgerTxn(jdbc2, fromAcct, fromStudentId, studentSchoolId(jdbc2, fromStudentId), sy,
                                    "adjustment", "sibling_transfer_out", amount, "none",
                                    null, null, null, null, null, null, pairUuid, memo, actorUserId);
                            postLedgerTxn(jdbc2, toAcct, toStudentId, studentSchoolId(jdbc2, toStudentId), sy,
                                    "adjustment", "sibling_transfer_in", amount.negate(), "none",
                                    null, null, null, null, null, null, pairUuid, memo, actorUserId);
                            return outTxn;
                        });
                    } catch (SQLException e) {
                        throw new IllegalStateException("Failed to post sibling credit transfer", e);
                    }
                }));
    }

    // ---- Confidential Waiver Request Review (posts neutral District Fee Adjustment credits) ------------

    public void reviewWaiverRequest(
            DataSource ds, String districtSlug, long actorUserId, long requestId, ReviewWaiverRequest review) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(review, "review");
        ConfidentialWaiverRequest req = waiverCipher.loadDecryptedRequest(ds, districtSlug, actorUserId, requestId);
        var stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.moduleEnabled() || !stuAccess.canReviewWaivers()) {
            throw new SecurityException("Not authorized to review fee waiver requests.");
        }
        if (!"pending".equals(req.status())) {
            throw new IllegalArgumentException("Waiver request " + req.requestNumber() + " has already been reviewed.");
        }
        String decision = review.decision() == null ? "" : review.decision().trim().toLowerCase(Locale.ROOT);
        BigDecimal pct;
        String newStatus;
        switch (decision) {
            case "approved_full" -> {
                pct = HUNDRED;
                newStatus = "approved_full";
            }
            case "approved_partial" -> {
                if (review.approvedPct() == null || review.approvedPct().signum() <= 0
                        || review.approvedPct().compareTo(HUNDRED) > 0) {
                    throw new IllegalArgumentException("Approved percentage must be between 0.01 and 100.00.");
                }
                pct = FeeModels.money(review.approvedPct());
                newStatus = "approved_partial";
            }
            case "denied" -> {
                pct = null;
                newStatus = "denied";
            }
            default -> throw new IllegalArgumentException("Unsupported waiver decision: " + decision);
        }

        locks.withTransactionLock(ds, "fees:student:" + req.studentId(), LOCK_TIMEOUT_SECONDS, jdbc -> {
            waiverCipher.markRequestReviewed(ds, actorUserId, requestId, newStatus, pct, review.guardianResponseNote());
            if (pct != null && pct.signum() > 0) {
                try {
                    new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                        DistrictSettings settings = loadSettings(ds);
                        long acctId = ensureAccount(jdbc, req.studentId());
                        List<Long> targetObs = req.obligationIds();
                        if (targetObs.isEmpty()) {
                            targetObs = jdbc.sql("""
                                            SELECT ob.id
                                            FROM dbo.fee_student_obligations AS ob
                                            JOIN dbo.fee_catalog_items AS cat ON cat.id = ob.fee_catalog_id
                                            WHERE ob.student_id = ? AND ob.school_year_id = ?
                                              AND ob.remaining_balance > 0.00 AND cat.waiver_eligible = 1
                                              AND ob.status IN (N'open', N'partially_paid')
                                            """)
                                    .params(req.studentId(), req.schoolYearId())
                                    .query(Long.class)
                                    .list();
                        }
                        String subtype = pct.compareTo(HUNDRED) == 0 ? "fee_waiver_full" : "fee_waiver_partial";
                        for (Long obId : targetObs) {
                            record ObRow(long schoolId, long syId, String fundCode, String glRev, BigDecimal rem) {}
                            Optional<ObRow> obOpt = jdbc.sql("""
                                            SELECT school_id, school_year_id, fund_code, gl_revenue_account, remaining_balance
                                            FROM dbo.fee_student_obligations
                                            WHERE id = ? AND student_id = ? AND remaining_balance > 0.00
                                            """)
                                    .params(obId, req.studentId())
                                    .query((rs, n) -> new ObRow(rs.getLong("school_id"), rs.getLong("school_year_id"),
                                            rs.getString("fund_code"), rs.getString("gl_revenue_account"),
                                            rs.getBigDecimal("remaining_balance")))
                                    .optional();
                            if (obOpt.isEmpty()) continue;
                            ObRow ob = obOpt.get();
                            BigDecimal waiverAmt = FeeModels.money(
                                    ob.rem().multiply(pct).divide(HUNDRED, 2, RoundingMode.HALF_UP));
                            if (waiverAmt.compareTo(ob.rem()) > 0) {
                                waiverAmt = FeeModels.money(ob.rem());
                            }
                            if (waiverAmt.signum() <= 0) continue;
                            long txnId = postLedgerTxn(jdbc, acctId, req.studentId(), ob.schoolId(), ob.syId(),
                                    "waiver", subtype, waiverAmt.negate(), "none",
                                    null, null, obId, null, null, null, null,
                                    settings.neutralWaiverLabel(), actorUserId);
                            insertAllocation(jdbc, txnId, obId, waiverAmt.negate());
                            BigDecimal newRem = FeeModels.money(ob.rem().subtract(waiverAmt));
                            String nextStatus = newRem.signum() == 0 ? "waived" : "partially_paid";
                            jdbc.sql("""
                                    UPDATE dbo.fee_student_obligations
                                    SET waived_amount = waived_amount + ?, remaining_balance = ?,
                                        status = ?, updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """).params(waiverAmt, newRem, nextStatus, obId).update();
                            if ("modified_accrual".equals(settings.glAccountingBasis())) {
                                postBalancedGlLines(jdbc, txnId, ob.schoolId(), ob.syId(), LocalDate.now(),
                                        ob.fundCode(), null, null, ob.glRev(), arGlForFund(settings, ob.fundCode()),
                                        waiverAmt, settings.neutralWaiverLabel());
                            }
                        }
                    });
                } catch (SQLException e) {
                    throw new IllegalStateException("Failed to post approved fee waiver adjustments", e);
                }
            }
            return null;
        });
    }

    // ---- Athletics, Automated Household Family Cap Engine & Stigma-Free Clearance ----------------------

    public List<AthleticSeason> listAthleticSeasons(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canOpenAthleticsTab()) {
            throw new SecurityException("Not authorized to view athletic seasons.");
        }
        long sy = currentSchoolYearId(ds);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT s.id, s.school_year_id, s.school_id, sc.name AS school_name,
                               s.season_code, s.display_name, s.starts_on, s.ends_on,
                               s.withdrawal_refund_cutoff_on, s.household_season_cap_override, s.active
                        FROM dbo.fee_athletic_seasons AS s
                        LEFT JOIN dbo.schools AS sc ON sc.id = s.school_id
                        WHERE s.school_year_id = ?
                        ORDER BY s.starts_on, s.id
                        """)
                .param(sy)
                .query((rs, n) -> {
                    long schId = rs.getLong("school_id");
                    boolean schNull = rs.wasNull();
                    Date start = rs.getDate("starts_on");
                    Date end = rs.getDate("ends_on");
                    Date cutoff = rs.getDate("withdrawal_refund_cutoff_on");
                    return new AthleticSeason(
                            rs.getLong("id"), rs.getLong("school_year_id"), schNull ? null : schId,
                            rs.getString("school_name"), rs.getString("season_code"), rs.getString("display_name"),
                            start != null ? start.toLocalDate() : null,
                            end != null ? end.toLocalDate() : null,
                            cutoff != null ? cutoff.toLocalDate() : null,
                            rs.getBigDecimal("household_season_cap_override"),
                            rs.getBoolean("active"));
                })
                .list();
    }

    public long createAthleticSeason(DataSource ds, long actorUserId, CreateAthleticSeasonRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageAthletics()) {
            throw new SecurityException("Not authorized to create athletic seasons.");
        }
        if (req.schoolId() != null && !desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized for school " + req.schoolId());
        }
        String code = requireAllowed(req.seasonCode(), VALID_SEASONS, "Season code");
        String display = requireNonBlank(req.displayName(), "Season display name", 80);
        if (req.startsOn() == null || req.endsOn() == null || req.endsOn().isBefore(req.startsOn())) {
            throw new IllegalArgumentException("Season start and end dates are required, and end cannot precede start.");
        }
        BigDecimal capOverride = optionalNonNegative(req.householdSeasonCapOverride(), "Household season cap override");
        long sy = currentSchoolYearId(ds);
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.fee_athletic_seasons
                            (school_year_id, school_id, season_code, display_name, starts_on, ends_on,
                             withdrawal_refund_cutoff_on, household_season_cap_override, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, sy);
                    setNullableLong(ps, 2, req.schoolId());
                    ps.setString(3, code);
                    ps.setString(4, display);
                    ps.setDate(5, Date.valueOf(req.startsOn()));
                    ps.setDate(6, Date.valueOf(req.endsOn()));
                    if (req.withdrawalRefundCutoffOn() == null) ps.setNull(7, Types.DATE);
                    else ps.setDate(7, Date.valueOf(req.withdrawalRefundCutoffOn()));
                    setNullableDecimal(ps, 8, capOverride);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create athletic season", e);
        }
    }

    public List<AthleticProgram> listAthleticPrograms(DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canOpenAthleticsTab()) {
            throw new SecurityException("Not authorized to view athletic programs.");
        }
        long sy = currentSchoolYearId(ds);
        List<Object> params = new ArrayList<>();
        params.add(sy);
        StringBuilder sql = new StringBuilder("""
                SELECT p.id, p.season_id, sn.display_name AS season_display, sn.season_code,
                       p.school_id, sc.name AS school_name, p.sport_name, p.level_code,
                       p.fee_catalog_id, cat.title AS fee_title, cat.default_amount,
                       p.coach_user_id, p.requires_clearance, p.active,
                       (SELECT COUNT(*) FROM dbo.fee_athletic_enrollments ae
                        WHERE ae.program_id = p.id AND ae.roster_status = N'active') AS active_count,
                       (SELECT COUNT(*) FROM dbo.fee_athletic_enrollments ae
                        LEFT JOIN dbo.fee_student_obligations ob ON ob.id = ae.obligation_id
                        WHERE ae.program_id = p.id AND ae.roster_status = N'active'
                          AND (ae.obligation_id IS NULL OR ob.remaining_balance = 0.00)) AS cleared_count
                FROM dbo.fee_athletic_programs AS p
                JOIN dbo.fee_athletic_seasons AS sn ON sn.id = p.season_id
                JOIN dbo.schools AS sc ON sc.id = p.school_id
                JOIN dbo.fee_catalog_items AS cat ON cat.id = p.fee_catalog_id
                WHERE sn.school_year_id = ?
                """);
        if (schoolIdFilter != null) {
            if (!desk.allowsSchool(schoolIdFilter)) {
                throw new SecurityException("Not authorized for school " + schoolIdFilter);
            }
            sql.append(" AND p.school_id = ? ");
            params.add(schoolIdFilter);
        } else if (!desk.districtWide()) {
            if (desk.schoolIds().isEmpty()) return List.of();
            sql.append(" AND p.school_id IN (");
            appendPlaceholders(sql, desk.schoolIds().size());
            sql.append(") ");
            params.addAll(desk.schoolIds());
        }
        sql.append(" ORDER BY sn.starts_on, p.sport_name, p.level_code");
        return JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    long coachId = rs.getLong("coach_user_id");
                    boolean coachNull = rs.wasNull();
                    int activeCnt = rs.getInt("active_count");
                    int clearedCnt = rs.getInt("cleared_count");
                    return new AthleticProgram(
                            rs.getLong("id"), rs.getLong("season_id"), rs.getString("season_display"),
                            rs.getString("season_code"), rs.getLong("school_id"), rs.getString("school_name"),
                            rs.getString("sport_name"), rs.getString("level_code"),
                            rs.getLong("fee_catalog_id"), rs.getString("fee_title"),
                            rs.getBigDecimal("default_amount"), coachNull ? null : coachId,
                            rs.getBoolean("requires_clearance"), rs.getBoolean("active"),
                            activeCnt, clearedCnt, Math.max(0, activeCnt - clearedCnt));
                })
                .list();
    }

    public long createAthleticProgram(DataSource ds, long actorUserId, CreateAthleticProgramRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageAthletics()) {
            throw new SecurityException("Not authorized to create athletic programs.");
        }
        if (!desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized for school " + req.schoolId());
        }
        String sport = requireNonBlank(req.sportName(), "Sport name", 100);
        String level = requireAllowed(req.levelCode(), VALID_LEVELS, "Program level");
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.fee_athletic_programs
                            (season_id, school_id, sport_name, level_code, fee_catalog_id,
                             coach_user_id, requires_clearance, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.seasonId());
                    ps.setLong(2, req.schoolId());
                    ps.setString(3, sport);
                    ps.setString(4, level);
                    ps.setLong(5, req.feeCatalogId());
                    setNullableLong(ps, 6, req.coachUserId());
                    ps.setBoolean(7, req.requiresClearance());
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create athletic program", e);
        }
    }

    /**
     * Enrolls a student in an athletic program and atomically evaluates per-student annual,
     * per-household season, and per-household annual caps under {@code sp_getapplock('fees:household:' + capKey)},
     * followed by silent confidential waiver application.
     */
    public EnrollAthleteResult enrollAthlete(DataSource ds, long actorUserId, long programId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.moduleEnabled() || !stuAccess.canManageAthletics()) {
            throw new SecurityException("Not authorized to enroll student " + studentId + " in athletics.");
        }
        record ProgInfo(long programId, long seasonId, long schoolYearId, long schoolId, String sportName,
                        String levelCode, long feeCatalogId, BigDecimal seasonCapOverride) {}
        ProgInfo prog = JdbcClient.create(ds)
                .sql("""
                        SELECT p.id, p.season_id, sn.school_year_id, p.school_id, p.sport_name, p.level_code,
                               p.fee_catalog_id, sn.household_season_cap_override
                        FROM dbo.fee_athletic_programs AS p
                        JOIN dbo.fee_athletic_seasons AS sn ON sn.id = p.season_id
                        WHERE p.id = ?
                        """)
                .param(programId)
                .query((rs, n) -> new ProgInfo(
                        rs.getLong("id"), rs.getLong("season_id"), rs.getLong("school_year_id"),
                        rs.getLong("school_id"), rs.getString("sport_name"), rs.getString("level_code"),
                        rs.getLong("fee_catalog_id"), rs.getBigDecimal("household_season_cap_override")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Athletic program not found: " + programId));

        String capKey = resolveHouseholdCapKey(JdbcClient.create(ds), studentId);

        return locks.withTransactionLock(ds, "fees:household:" + capKey, LOCK_TIMEOUT_SECONDS, jdbc ->
                locks.withTransactionLock(ds, "fees:student:" + studentId, LOCK_TIMEOUT_SECONDS, jdbc2 -> {
                    try {
                        return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                            boolean exists = jdbc2.sql("""
                                            SELECT COUNT(*) FROM dbo.fee_athletic_enrollments
                                            WHERE program_id = ? AND student_id = ?
                                            """).params(programId, studentId).query(Integer.class).single() > 0;
                            if (exists) {
                                throw new IllegalArgumentException("Student is already on this program roster.");
                            }

                            CatalogItem cat = loadCatalogItemById(jdbc2, prog.feeCatalogId())
                                    .orElseThrow(() -> new IllegalStateException("Program fee catalog item missing."));
                            DistrictSettings settings = loadSettings(ds);
                            BigDecimal sportFee = FeeModels.money(cat.defaultAmount());

                            // Compute net non-reversed, non-family-cap athletic charges used so far.
                            BigDecimal studentYearUsed = sumBillableAthleticUsed(jdbc2, prog.schoolYearId(), null, studentId, null);
                            BigDecimal householdSeasonUsed = sumBillableAthleticUsed(jdbc2, prog.schoolYearId(), prog.seasonId(), null, capKey);
                            BigDecimal householdYearUsed = sumBillableAthleticUsed(jdbc2, prog.schoolYearId(), null, null, capKey);

                            BigDecimal billableAfterCap = sportFee;
                            if (settings.studentAthleticAnnualCap() != null) {
                                BigDecimal remStuYr = settings.studentAthleticAnnualCap().subtract(studentYearUsed).max(FeeModels.ZERO);
                                billableAfterCap = billableAfterCap.min(remStuYr);
                            }
                            BigDecimal effectiveSeasonCap = prog.seasonCapOverride() != null
                                    ? prog.seasonCapOverride() : settings.householdAthleticSeasonCap();
                            if (effectiveSeasonCap != null) {
                                BigDecimal remHhSeason = effectiveSeasonCap.subtract(householdSeasonUsed).max(FeeModels.ZERO);
                                billableAfterCap = billableAfterCap.min(remHhSeason);
                            }
                            if (settings.householdAthleticAnnualCap() != null) {
                                BigDecimal remHhYear = settings.householdAthleticAnnualCap().subtract(householdYearUsed).max(FeeModels.ZERO);
                                billableAfterCap = billableAfterCap.min(remHhYear);
                            }
                            billableAfterCap = FeeModels.money(billableAfterCap);
                            BigDecimal familyCapAdj = FeeModels.money(sportFee.subtract(billableAfterCap));

                            // Insert roster row first.
                            long enrollmentId;
                            try (PreparedStatement ps = conn.prepareStatement("""
                                    INSERT INTO dbo.fee_athletic_enrollments
                                        (program_id, student_id, school_year_id, household_cap_key, roster_status, enrolled_by_user_id)
                                    VALUES (?, ?, ?, ?, N'active', ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)) {
                                ps.setLong(1, programId);
                                ps.setLong(2, studentId);
                                ps.setLong(3, prog.schoolYearId());
                                ps.setString(4, capKey);
                                ps.setLong(5, actorUserId);
                                enrollmentId = readInsertedId(ps);
                            }

                            String desc = capitalizeLevel(prog.levelCode()) + " " + prog.sportName();
                            AssessChargeResult assessed = assessChargeInLockedTx(ds, jdbc2, actorUserId,
                                    new AssessChargeRequest(studentId, prog.feeCatalogId(), sportFee, desc,
                                            null, null, null, null, null,
                                            "ath:" + programId + ":" + studentId, false),
                                    enrollmentId, familyCapAdj);

                            jdbc2.sql("UPDATE dbo.fee_athletic_enrollments SET obligation_id = ? WHERE id = ?")
                                    .params(assessed.obligationId(), enrollmentId).update();

                            BigDecimal autoWaiverAmt = FeeModels.money(assessed.adjustedAmount().subtract(familyCapAdj).max(FeeModels.ZERO));
                            return new EnrollAthleteResult(
                                    enrollmentId,
                                    assessed.obligationId(),
                                    sportFee,
                                    familyCapAdj,
                                    autoWaiverAmt,
                                    assessed.remainingBalance(),
                                    assessed.remainingBalance().signum() == 0);
                        });
                    } catch (SQLException e) {
                        throw new IllegalStateException("Failed to enroll athlete", e);
                    }
                }));
    }

    public void removeAthleteFromRoster(DataSource ds, long actorUserId, long enrollmentId, String newStatus) {
        Objects.requireNonNull(ds, "ds");
        String cleanStatus = newStatus == null ? "" : newStatus.trim().toLowerCase(Locale.ROOT);
        if (!"cut".equals(cleanStatus) && !"withdrawn".equals(cleanStatus)) {
            throw new IllegalArgumentException("Removal status must be 'cut' or 'withdrawn'.");
        }
        record EnrRow(long studentId, Long obligationId, LocalDate cutoffOn) {}
        EnrRow row = JdbcClient.create(ds)
                .sql("""
                        SELECT ae.student_id, ae.obligation_id, sn.withdrawal_refund_cutoff_on
                        FROM dbo.fee_athletic_enrollments AS ae
                        JOIN dbo.fee_athletic_programs AS p ON p.id = ae.program_id
                        JOIN dbo.fee_athletic_seasons AS sn ON sn.id = p.season_id
                        WHERE ae.id = ?
                        """)
                .param(enrollmentId)
                .query((rs, n) -> {
                    long obId = rs.getLong("obligation_id");
                    boolean obNull = rs.wasNull();
                    Date cutoff = rs.getDate("withdrawal_refund_cutoff_on");
                    return new EnrRow(rs.getLong("student_id"), obNull ? null : obId,
                            cutoff != null ? cutoff.toLocalDate() : null);
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Athletic enrollment not found: " + enrollmentId));

        var stuAccess = access.studentAccessFor(ds, actorUserId, row.studentId());
        if (!stuAccess.moduleEnabled() || !stuAccess.canManageAthletics()) {
            throw new SecurityException("Not authorized to update athletic roster.");
        }
        locks.withTransactionLock(ds, "fees:student:" + row.studentId(), LOCK_TIMEOUT_SECONDS, jdbc -> {
            try {
                new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                    jdbc.sql("""
                            UPDATE dbo.fee_athletic_enrollments
                            SET roster_status = ?, status_changed_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """).params(cleanStatus, enrollmentId).update();
                    LocalDate today = LocalDate.now();
                    if (row.obligationId() != null && (row.cutoffOn() == null || !today.isAfter(row.cutoffOn()))) {
                        record Ob(long schoolId, long syId, String fundCode, String glRev, BigDecimal rem) {}
                        Optional<Ob> obOpt = jdbc.sql("""
                                        SELECT school_id, school_year_id, fund_code, gl_revenue_account, remaining_balance
                                        FROM dbo.fee_student_obligations
                                        WHERE id = ? AND remaining_balance > 0.00
                                        """)
                                .param(row.obligationId())
                                .query((rs, n) -> new Ob(rs.getLong("school_id"), rs.getLong("school_year_id"),
                                        rs.getString("fund_code"), rs.getString("gl_revenue_account"),
                                        rs.getBigDecimal("remaining_balance")))
                                .optional();
                        if (obOpt.isPresent()) {
                            Ob ob = obOpt.get();
                            BigDecimal rev = FeeModels.money(ob.rem());
                            long acctId = ensureAccount(jdbc, row.studentId());
                            String memo = "Athletic roster status updated (" + cleanStatus + ")";
                            long txnId = postLedgerTxn(jdbc, acctId, row.studentId(), ob.schoolId(), ob.syId(),
                                    "void_reversal", "athletic_roster_removal", rev.negate(), "none",
                                    null, null, row.obligationId(), null, null, null, null, memo, actorUserId);
                            insertAllocation(jdbc, txnId, row.obligationId(), rev.negate());
                            jdbc.sql("""
                                    UPDATE dbo.fee_student_obligations
                                    SET reversed_amount = reversed_amount + ?, remaining_balance = 0.00,
                                        status = N'reversed', updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """).params(rev, row.obligationId()).update();
                            DistrictSettings settings = loadSettings(ds);
                            if ("modified_accrual".equals(settings.glAccountingBasis())) {
                                postBalancedGlLines(jdbc, txnId, ob.schoolId(), ob.syId(), today, ob.fundCode(),
                                        null, null, ob.glRev(), arGlForFund(settings, ob.fundCode()), rev, memo);
                            }
                        }
                    }
                });
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to remove athlete from roster", e);
            }
            return null;
        });
    }

    /**
     * Stigma-free 4-column Athletic Clearance Roster.
     *
     * <p>NEVER selects or returns dollar balances, payment methods, waiver amounts, or family-cap flags.
     */
    public AthleticProgramClearanceView loadAthleticClearanceRoster(
            DataSource ds, long actorUserId, long programId, String clearanceFilter, String rosterStatusFilter) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canViewAthleticClearance() || desk.canManageAthletics())) {
            throw new SecurityException("Not authorized to view athletic clearance roster.");
        }
        record Head(long id, String seasonDisplay, String sport, String level, long schoolId, String schoolName) {}
        Head head = JdbcClient.create(ds)
                .sql("""
                        SELECT p.id, sn.display_name AS season_display, p.sport_name, p.level_code,
                               p.school_id, sc.name AS school_name
                        FROM dbo.fee_athletic_programs AS p
                        JOIN dbo.fee_athletic_seasons AS sn ON sn.id = p.season_id
                        JOIN dbo.schools AS sc ON sc.id = p.school_id
                        WHERE p.id = ?
                        """)
                .param(programId)
                .query((rs, n) -> new Head(rs.getLong("id"), rs.getString("season_display"),
                        rs.getString("sport_name"), rs.getString("level_code"),
                        rs.getLong("school_id"), rs.getString("school_name")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Athletic program not found: " + programId));
        if (!desk.allowsSchool(head.schoolId())) {
            throw new SecurityException("Not authorized for school " + head.schoolId());
        }

        List<AthleticClearanceRow> allRows = JdbcClient.create(ds)
                .sql("""
                        SELECT ae.id AS enrollment_id, ae.student_id, st.sis_id,
                               (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                               st.grade_level, ae.roster_status,
                               CASE WHEN ae.obligation_id IS NULL OR ob.remaining_balance = 0.00 THEN 1 ELSE 0 END AS is_cleared
                        FROM dbo.fee_athletic_enrollments AS ae
                        JOIN dbo.students AS st ON st.id = ae.student_id
                        LEFT JOIN dbo.fee_student_obligations AS ob ON ob.id = ae.obligation_id
                        WHERE ae.program_id = ?
                        ORDER BY st.last_name, st.first_name, ae.id
                        """)
                .param(programId)
                .query((rs, n) -> new AthleticClearanceRow(
                        rs.getLong("enrollment_id"),
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        rs.getString("roster_status"),
                        rs.getInt("is_cleared") == 1))
                .list();

        int onRoster = 0;
        int cleared = 0;
        int pending = 0;
        for (AthleticClearanceRow r : allRows) {
            if ("active".equals(r.rosterStatus())) {
                onRoster++;
                if (r.cleared()) cleared++;
                else pending++;
            }
        }

        String cf = clearanceFilter == null ? "all" : clearanceFilter.trim().toLowerCase(Locale.ROOT);
        String rf = rosterStatusFilter == null ? "all" : rosterStatusFilter.trim().toLowerCase(Locale.ROOT);
        List<AthleticClearanceRow> filtered = allRows.stream()
                .filter(r -> "all".equals(cf) || cf.isEmpty()
                        || ("cleared".equals(cf) && r.cleared())
                        || ("pending".equals(cf) && !r.cleared()))
                .filter(r -> "all".equals(rf) || rf.isEmpty() || rf.equals(r.rosterStatus()))
                .toList();

        return new AthleticProgramClearanceView(
                head.id(), head.seasonDisplay(), head.sport(), head.level(),
                head.schoolId(), head.schoolName(), onRoster, cleared, pending, filtered);
    }

    // ---- Student Account Queries & Ledger Reconciliation -----------------------------------------------

    public List<StudentAccountSummary> listStudentAccounts(
            DataSource ds, long actorUserId, Long schoolIdFilter, String query, boolean openOnly) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canViewAccounts()) {
            throw new SecurityException("Not authorized to view student fee accounts.");
        }
        if (schoolIdFilter != null && !desk.allowsSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized for school " + schoolIdFilter);
        }
        var scope = access.studentViewFilter(ds, actorUserId);
        if (scope.isNone()) return List.of();

        long sy = currentSchoolYearId(ds);
        List<Object> params = new ArrayList<>();
        params.add(sy);
        params.add(sy);
        params.add(sy);
        StringBuilder sql = new StringBuilder("""
                SELECT ISNULL(a.id, 0) AS account_id, s.id AS student_id, s.sis_id,
                       (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                       s.grade_level, s.school_id, sc.name AS school_name,
                       ISNULL(a.current_balance, 0.00) AS current_balance,
                       ISNULL((SELECT SUM(t.signed_amount) FROM dbo.fee_ledger_transactions t
                               WHERE t.student_id = s.id AND t.school_year_id = ? AND t.txn_type = N'charge'), 0.00) AS charged_sy,
                       ISNULL((SELECT SUM(ABS(t.signed_amount)) FROM dbo.fee_ledger_transactions t
                               WHERE t.student_id = s.id AND t.school_year_id = ? AND t.txn_type = N'payment'), 0.00) AS paid_sy,
                       ISNULL((SELECT SUM(ABS(t.signed_amount)) FROM dbo.fee_ledger_transactions t
                               WHERE t.student_id = s.id AND t.school_year_id = ? AND t.txn_type IN (N'waiver', N'void_reversal', N'adjustment')), 0.00) AS adj_sy,
                       ISNULL(a.check_payment_blocked, 0) AS check_payment_blocked,
                       a.cap_group_override_key,
                       a.last_activity_at
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                LEFT JOIN dbo.fee_student_accounts AS a ON a.student_id = s.id
                WHERE s.status = N'active'
                """);
        if (schoolIdFilter != null) {
            sql.append(" AND s.school_id = ? ");
            params.add(schoolIdFilter);
        }
        if (openOnly) {
            sql.append(" AND ISNULL(a.current_balance, 0.00) > 0.00 ");
        }
        if (query != null && !query.isBlank()) {
            String like = "%" + query.trim() + "%";
            sql.append(" AND (s.sis_id LIKE ? OR s.first_name LIKE ? OR s.last_name LIKE ?) ");
            params.add(like);
            params.add(like);
            params.add(like);
        }
        sql.append(" AND ").append(scope.sql());
        params.addAll(scope.params());
        sql.append(" ORDER BY ISNULL(a.current_balance, 0.00) DESC, s.last_name, s.first_name");

        return JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query(FeeLedgerService::mapAccountSummary)
                .list();
    }

    public StudentAccountSummary loadStudentAccountSummary(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.canOpenStudentFeesTab()) {
            throw new SecurityException("Not authorized to view fee account for student " + studentId);
        }
        return loadStudentAccountSummaryInternal(JdbcClient.create(ds), studentId, currentSchoolYearId(ds));
    }

    public List<StudentObligation> listStudentObligations(DataSource ds, long actorUserId, long studentId, boolean openOnly) {
        Objects.requireNonNull(ds, "ds");
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.canOpenStudentFeesTab()) {
            throw new SecurityException("Not authorized to view obligations for student " + studentId);
        }
        return loadObligationsInternal(JdbcClient.create(ds), List.of(studentId), openOnly);
    }

    public List<LedgerTransaction> listStudentLedger(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.canOpenStudentFeesTab()) {
            throw new SecurityException("Not authorized to view fee ledger for student " + studentId);
        }
        return loadLedgerInternal(JdbcClient.create(ds), studentId, 200);
    }

    public List<HouseholdMemberBalance> listHouseholdSiblings(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.canOpenStudentFeesTab()) {
            throw new SecurityException("Not authorized to view household balances for student " + studentId);
        }
        return loadHouseholdMembersInternal(JdbcClient.create(ds), studentId);
    }

    /** Verifies {@code fee_student_accounts.current_balance == SUM(fee_ledger_transactions.signed_amount)}. */
    public boolean verifyAccountReconciliation(DataSource ds, long studentId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        BigDecimal materialized = jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE student_id = ?")
                .param(studentId).query(BigDecimal.class).optional().orElse(FeeModels.ZERO);
        BigDecimal sum = jdbc.sql("SELECT ISNULL(SUM(signed_amount), 0.00) FROM dbo.fee_ledger_transactions WHERE student_id = ?")
                .param(studentId).query(BigDecimal.class).optional().orElse(FeeModels.ZERO);
        return FeeModels.money(materialized).compareTo(FeeModels.money(sum)) == 0;
    }

    // ---- Read-Only Parent & Student Portal Balance Summary (FERPA Age-18 Gated) ------------------------

    public PortalStudentFeeSummary loadPortalStudentFeeSummary(DataSource ds, long portalUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return PortalStudentFeeSummary.denied(false, studentId, "MODULE_DISABLED");
        }
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, portalUserId, studentId);
        if (!decision.allowed()) {
            return PortalStudentFeeSummary.denied(true, studentId, decision.status().name());
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        long sy = currentSchoolYearId(ds);
        StudentAccountSummary acct = loadStudentAccountSummaryInternal(jdbc, studentId, sy);
        List<StudentObligation> openObs = loadObligationsInternal(jdbc, List.of(studentId), true);
        List<LedgerTransaction> txns = loadLedgerInternal(jdbc, studentId, 50);
        List<ReceiptSummary> receipts = loadStudentReceiptsInternal(jdbc, studentId, 25);

        return new PortalStudentFeeSummary(
                true, true, AccessStatus.ALLOWED.name(), studentId,
                acct.sisId(), acct.displayName(), acct.gradeLevel(), acct.schoolName(),
                acct.currentBalance(), openObs, txns, receipts);
    }

    public PortalHouseholdFeeSummary loadPortalHouseholdFeeSummary(DataSource ds, long portalUserId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return new PortalHouseholdFeeSummary(false, FeeModels.ZERO, List.of(), 0);
        }
        PortalHomeView home = portalAccess.resolvePortalHome(ds, portalUserId);
        if (!home.hasAccess()) {
            return new PortalHouseholdFeeSummary(true, FeeModels.ZERO, List.of(), 0);
        }
        List<PortalStudentFeeSummary> permitted = new ArrayList<>();
        int excludedAge18 = 0;
        BigDecimal total = FeeModels.ZERO;

        if (home.primaryRole() == ViewerRole.STUDENT && home.ownStudentId() != null) {
            PortalStudentFeeSummary own = loadPortalStudentFeeSummary(ds, portalUserId, home.ownStudentId());
            if (own.allowed()) {
                permitted.add(own);
                total = total.add(own.currentBalance());
            }
        } else {
            for (var card : home.linkedStudents()) {
                if (card.accessStatus() == AccessStatus.AGE_18_CONSENT_REQUIRED) {
                    excludedAge18++;
                    continue;
                }
                PortalStudentFeeSummary stu = loadPortalStudentFeeSummary(ds, portalUserId, card.studentId());
                if (stu.allowed()) {
                    permitted.add(stu);
                    total = total.add(stu.currentBalance());
                } else if (AccessStatus.AGE_18_CONSENT_REQUIRED.name().equals(stu.accessStatus())) {
                    excludedAge18++;
                }
            }
        }
        return new PortalHouseholdFeeSummary(true, FeeModels.money(total), permitted, excludedAge18);
    }

    // ---- Package-Private Shared Ledger Primitives (used by FeeCashierService & FeePdfService) ----------

    AssessChargeResult assessChargeInLockedTx(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            AssessChargeRequest req,
            Long athleticEnrollmentId,
            BigDecimal athleticFamilyCapAdjustment) {
        if (req.idempotencyKey() != null && !req.idempotencyKey().isBlank()) {
            Optional<Long> existingOb = jdbc.sql("SELECT id FROM dbo.fee_student_obligations WHERE idempotency_key = ?")
                    .param(req.idempotencyKey().trim())
                    .query(Long.class)
                    .optional();
            if (existingOb.isPresent()) {
                StudentObligation ob = loadObligationsInternal(jdbc, List.of(req.studentId()), false).stream()
                        .filter(o -> o.id() == existingOb.get())
                        .findFirst()
                        .orElseThrow();
                return new AssessChargeResult(ob.id(), 0L, null, ob.assessedAmount(), ob.waivedAmount(), ob.remainingBalance(), true);
            }
        }

        CatalogItem cat = loadCatalogItemById(jdbc, req.feeCatalogId())
                .orElseThrow(() -> new IllegalArgumentException("Fee catalog item not found: " + req.feeCatalogId()));
        BigDecimal assessedAmt = req.overrideAmount() != null ? FeeModels.money(req.overrideAmount()) : cat.defaultAmount();
        if (assessedAmt.signum() <= 0) {
            throw new IllegalArgumentException("Assessed fee amount must be greater than $0.00.");
        }
        String description = (req.descriptionOverride() == null || req.descriptionOverride().isBlank())
                ? cat.title() : truncate(req.descriptionOverride().trim(), 200);
        rejectFrplLanguage(description);

        long schoolId = studentSchoolId(jdbc, req.studentId());
        long sy = currentSchoolYearId(ds);
        long acctId = ensureAccount(jdbc, req.studentId());
        DistrictSettings settings = loadSettings(ds);

        // Insert obligation row (SCOPE_IDENTITY avoids SQL Server Msg 334 on tables with AFTER INSERT triggers).
        long obligationId = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.fee_student_obligations
                            (account_id, student_id, school_id, school_year_id, term_id, fee_catalog_id,
                             section_id, athletic_enrollment_id, idempotency_key, description, fee_category,
                             fund_code, gl_revenue_account, assessed_amount, paid_amount, waived_amount,
                             reversed_amount, remaining_balance, due_on, asset_tag, item_reference, status, assessed_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0.00, 0.00, 0.00, ?, ?, ?, ?, N'open', ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(
                        acctId, req.studentId(), schoolId, sy,
                        sqlLong(req.termId()), cat.id(),
                        sqlLong(req.sectionId()), sqlLong(athleticEnrollmentId),
                        sqlStr(req.idempotencyKey() == null || req.idempotencyKey().isBlank() ? null : req.idempotencyKey().trim()),
                        description, cat.feeCategory(), cat.fundCode(), cat.glRevenueAccount(),
                        assessedAmt, assessedAmt,
                        sqlDate(req.dueOn()),
                        sqlStr(trimOrNull(req.assetTag(), 64)),
                        sqlStr(trimOrNull(req.itemReference(), 80)),
                        actorUserId)
                .query(Long.class)
                .single();

        // Post immutable charge ledger transaction.
        long chargeTxnId = postLedgerTxn(jdbc, acctId, req.studentId(), schoolId, sy,
                "charge", cat.feeCategory(), assessedAmt, "none",
                null, null, obligationId, null, null, null, null, description, actorUserId);
        insertAllocation(jdbc, chargeTxnId, obligationId, assessedAmt);

        if ("modified_accrual".equals(settings.glAccountingBasis())) {
            postBalancedGlLines(jdbc, chargeTxnId, schoolId, sy, LocalDate.now(), cat.fundCode(),
                    cat.functionCode(), cat.objectCode(), arGlForFund(settings, cat.fundCode()),
                    cat.glRevenueAccount(), assessedAmt, description);
        }

        BigDecimal remaining = assessedAmt;
        BigDecimal totalAdjusted = FeeModels.ZERO;
        Long lastAdjTxnId = null;

        // 1. Athletic family cap adjustment (if applicable).
        if (athleticFamilyCapAdjustment != null && athleticFamilyCapAdjustment.signum() > 0) {
            BigDecimal capAmt = athleticFamilyCapAdjustment.min(remaining);
            if (capAmt.signum() > 0) {
                lastAdjTxnId = applyNeutralWaiverToObligation(jdbc, settings, acctId, req.studentId(), schoolId, sy,
                        obligationId, cat.fundCode(), cat.glRevenueAccount(), capAmt,
                        "family_cap", "Athletic Family Cap Adjustment", actorUserId);
                remaining = FeeModels.money(remaining.subtract(capAmt));
                totalAdjusted = FeeModels.money(totalAdjusted.add(capAmt));
            }
        }

        // 2. Device Protection Plan tiered deductible for device_damage.
        if ("device_damage".equals(cat.feeCategory()) && remaining.signum() > 0) {
            BigDecimal protectionDiscount = computeProtectionPlanDiscount(jdbc, req.studentId(), sy, obligationId, remaining);
            if (protectionDiscount.signum() > 0) {
                lastAdjTxnId = applyNeutralWaiverToObligation(jdbc, settings, acctId, req.studentId(), schoolId, sy,
                        obligationId, cat.fundCode(), cat.glRevenueAccount(), protectionDiscount,
                        "protection_plan_deductible", "Device Protection Plan Adjustment", actorUserId);
                remaining = FeeModels.money(remaining.subtract(protectionDiscount));
                totalAdjusted = FeeModels.money(totalAdjusted.add(protectionDiscount));
            }
        }

        // 3. Automatic confidential waiver entitlement (silent neutral District Fee Adjustment; zero FRPL leakage).
        if (!req.skipAutoWaiver() && cat.waiverEligible() && remaining.signum() > 0) {
            WaiverTier tier = waiverCipher.resolveActiveEntitlementTier(ds, req.studentId(), sy, LocalDate.now());
            BigDecimal pct = switch (tier) {
                case TIER_A_FULL -> cat.waiverTierAPct();
                case TIER_B_PARTIAL -> cat.waiverTierBPct();
                case NONE -> FeeModels.ZERO;
            };
            if (pct.signum() > 0) {
                BigDecimal waiverAmt = FeeModels.money(remaining.multiply(pct).divide(HUNDRED, 2, RoundingMode.HALF_UP));
                if (waiverAmt.compareTo(remaining) > 0) waiverAmt = remaining;
                if (waiverAmt.signum() > 0) {
                    String subtype = tier == WaiverTier.TIER_A_FULL ? "fee_waiver_full" : "fee_waiver_partial";
                    lastAdjTxnId = applyNeutralWaiverToObligation(jdbc, settings, acctId, req.studentId(), schoolId, sy,
                            obligationId, cat.fundCode(), cat.glRevenueAccount(), waiverAmt,
                            subtype, settings.neutralWaiverLabel(), actorUserId);
                    remaining = FeeModels.money(remaining.subtract(waiverAmt));
                    totalAdjusted = FeeModels.money(totalAdjusted.add(waiverAmt));
                }
            }
        }

        return new AssessChargeResult(obligationId, chargeTxnId, lastAdjTxnId, assessedAmt, totalAdjusted, remaining, false);
    }

    private BigDecimal computeProtectionPlanDiscount(
            JdbcClient jdbc, long studentId, long sy, long currentObligationId, BigDecimal damageAmount) {
        boolean hasProtection = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.fee_student_obligations
                        WHERE student_id = ? AND school_year_id = ?
                          AND fee_category = N'device_protection'
                          AND remaining_balance = 0.00
                          AND status IN (N'paid', N'waived')
                        """).params(studentId, sy).query(Integer.class).single() > 0;
        if (!hasProtection) {
            return FeeModels.ZERO;
        }
        int priorIncidents = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.fee_student_obligations
                        WHERE student_id = ? AND school_year_id = ?
                          AND fee_category = N'device_damage'
                          AND id <> ?
                          AND status <> N'reversed'
                        """).params(studentId, sy, currentObligationId).query(Integer.class).single();
        if (priorIncidents == 0) {
            return damageAmount; // Incident #1: $0.00 deductible
        }
        if (priorIncidents == 1) {
            return damageAmount.subtract(PROTECTION_SECOND_INCIDENT_DEDUCTIBLE).max(FeeModels.ZERO); // Incident #2: $25 deductible
        }
        return FeeModels.ZERO; // Incident #3+: full repair cost
    }

    private long applyNeutralWaiverToObligation(
            JdbcClient jdbc, DistrictSettings settings, long acctId, long studentId, long schoolId, long sy,
            long obligationId, String fundCode, String glRevenueAccount, BigDecimal waiverAmt,
            String subtypeCode, String neutralMemo, long actorUserId) {
        long txnId = postLedgerTxn(jdbc, acctId, studentId, schoolId, sy,
                "waiver", subtypeCode, waiverAmt.negate(), "none",
                null, null, obligationId, null, null, null, null, neutralMemo, actorUserId);
        insertAllocation(jdbc, txnId, obligationId, waiverAmt.negate());
        BigDecimal curRem = jdbc.sql("SELECT remaining_balance FROM dbo.fee_student_obligations WHERE id = ?")
                .param(obligationId).query(BigDecimal.class).single();
        BigDecimal newRem = FeeModels.money(curRem.subtract(waiverAmt).max(FeeModels.ZERO));
        String nextStatus = newRem.signum() == 0 ? "waived" : "partially_paid";
        jdbc.sql("""
                UPDATE dbo.fee_student_obligations
                SET waived_amount = waived_amount + ?, remaining_balance = ?,
                    status = ?, updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """).params(waiverAmt, newRem, nextStatus, obligationId).update();
        if ("modified_accrual".equals(settings.glAccountingBasis())) {
            postBalancedGlLines(jdbc, txnId, schoolId, sy, LocalDate.now(), fundCode,
                    null, null, glRevenueAccount, arGlForFund(settings, fundCode), waiverAmt, neutralMemo);
        }
        return txnId;
    }

    long ensureAccount(JdbcClient jdbc, long studentId) {
        Optional<Long> existing = jdbc.sql("SELECT id FROM dbo.fee_student_accounts WHERE student_id = ?")
                .param(studentId).query(Long.class).optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        return jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.fee_student_accounts (student_id, current_balance)
                        VALUES (?, 0.00);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .param(studentId)
                .query(Long.class)
                .single();
    }

    long postLedgerTxn(
            JdbcClient jdbc,
            long accountId,
            long studentId,
            long schoolId,
            long schoolYearId,
            String txnType,
            String subtypeCode,
            BigDecimal signedAmount,
            String tenderType,
            String checkNumber,
            String terminalAuthRef,
            Long obligationId,
            Long receiptId,
            Long drawerId,
            Long reversesTxnId,
            String transferPairUuid,
            String memo,
            Long actorUserId) {
        return postLedgerTxn(
                jdbc, accountId, studentId, schoolId, schoolYearId, txnType, subtypeCode,
                signedAmount, tenderType, checkNumber, terminalAuthRef, obligationId,
                receiptId, drawerId, null, reversesTxnId, transferPairUuid, memo, actorUserId);
    }

    long postLedgerTxn(
            JdbcClient jdbc,
            long accountId,
            long studentId,
            long schoolId,
            long schoolYearId,
            String txnType,
            String subtypeCode,
            BigDecimal signedAmount,
            String tenderType,
            String checkNumber,
            String terminalAuthRef,
            Long obligationId,
            Long receiptId,
            Long drawerId,
            Long paymentIntentId,
            Long reversesTxnId,
            String transferPairUuid,
            String memo,
            Long actorUserId) {
        BigDecimal amt = FeeModels.money(signedAmount);
        if (amt.signum() == 0) {
            throw new IllegalArgumentException("Ledger transaction amount cannot be zero.");
        }
        rejectFrplLanguage(memo);
        BigDecimal curBal = jdbc.sql("SELECT current_balance FROM dbo.fee_student_accounts WHERE id = ?")
                .param(accountId).query(BigDecimal.class).single();
        BigDecimal newBal = FeeModels.money(curBal.add(amt));
        long txnId = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.fee_ledger_transactions
                            (account_id, student_id, school_id, school_year_id, txn_type, subtype_code,
                             signed_amount, balance_after, tender_type, check_number, terminal_auth_ref,
                             obligation_id, receipt_id, drawer_id, payment_intent_id, reverses_txn_id,
                             transfer_pair_uuid, memo, actor_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(accountId, studentId, schoolId, schoolYearId, txnType, sqlStr(subtypeCode),
                        amt, newBal, sqlStr(tenderType), sqlStr(trimOrNull(checkNumber, 32)),
                        sqlStr(trimOrNull(terminalAuthRef, 64)),
                        sqlLong(obligationId), sqlLong(receiptId), sqlLong(drawerId),
                        sqlLong(paymentIntentId), sqlLong(reversesTxnId), sqlStr(transferPairUuid),
                        truncate(memo, 300), sqlLong(actorUserId))
                .query(Long.class)
                .single();
        jdbc.sql("""
                UPDATE dbo.fee_student_accounts
                SET current_balance = ?, last_activity_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
                WHERE id = ?
                """).params(newBal, accountId).update();
        return txnId;
    }

    void insertAllocation(JdbcClient jdbc, long ledgerTxnId, long obligationId, BigDecimal allocatedAmount) {
        BigDecimal amt = FeeModels.money(allocatedAmount);
        if (amt.signum() == 0) return;
        jdbc.sql("""
                INSERT INTO dbo.fee_ledger_allocations (ledger_txn_id, obligation_id, allocated_amount)
                VALUES (?, ?, ?)
                """).params(ledgerTxnId, obligationId, amt).update();
    }

    /** Inserts one balanced Debit/Credit pair into append-only {@code dbo.fee_gl_journal_lines}. */
    void postBalancedGlLines(
            JdbcClient jdbc,
            long ledgerTxnId,
            long schoolId,
            long schoolYearId,
            LocalDate postingDate,
            String fundCode,
            String functionCode,
            String objectCode,
            String debitAccount,
            String creditAccount,
            BigDecimal amount,
            String description) {
        BigDecimal amt = FeeModels.money(amount);
        if (amt.signum() <= 0) {
            throw new IllegalArgumentException("GL posting amount must be positive.");
        }
        if ("25".equals(fundCode)) {
            throw new IllegalArgumentException("Fund 25 cannot be posted in Fees GL journal lines.");
        }
        String eem = loadSchoolEemCode(jdbc, schoolId);
        String desc = truncate(description == null ? "Fee ledger posting" : description, 200);
        Date postDt = Date.valueOf(postingDate != null ? postingDate : LocalDate.now());
        // Debit line
        jdbc.sql("""
                INSERT INTO dbo.fee_gl_journal_lines
                    (ledger_txn_id, school_id, school_year_id, posting_date, fund_code, function_code,
                     object_code, school_eem_code, gl_account_string, debit_amount, credit_amount, line_description)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0.00, ?)
                """).params(ledgerTxnId, schoolId, schoolYearId, postDt, fundCode, sqlStr(functionCode),
                sqlStr(objectCode), sqlStr(eem), debitAccount, amt, desc).update();
        // Credit line
        jdbc.sql("""
                INSERT INTO dbo.fee_gl_journal_lines
                    (ledger_txn_id, school_id, school_year_id, posting_date, fund_code, function_code,
                     object_code, school_eem_code, gl_account_string, debit_amount, credit_amount, line_description)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0.00, ?, ?)
                """).params(ledgerTxnId, schoolId, schoolYearId, postDt, fundCode, sqlStr(functionCode),
                sqlStr(objectCode), sqlStr(eem), creditAccount, amt, desc).update();
    }

    static String cashGlForFund(DistrictSettings settings, String fundCode) {
        return "29".equals(fundCode) ? settings.defaultCashGlFund29() : settings.defaultCashGlFund11();
    }

    static String arGlForFund(DistrictSettings settings, String fundCode) {
        if ("29".equals(fundCode)) {
            return (settings.defaultArGlFund29() != null && !settings.defaultArGlFund29().isBlank())
                    ? settings.defaultArGlFund29() : "29-0121-0000-000-0000-00000";
        }
        return (settings.defaultArGlFund11() != null && !settings.defaultArGlFund11().isBlank())
                ? settings.defaultArGlFund11() : "11-0121-0000-000-0000-00000";
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    List<HouseholdMemberBalance> loadHouseholdMembersInternal(JdbcClient jdbc, long studentId) {
        Set<Long> studentIds = new LinkedHashSet<>();
        studentIds.add(studentId);
        // 1. Siblings in same dbo.household_members household
        List<Long> hhSibs = jdbc.sql("""
                        SELECT DISTINCT hm2.student_id
                        FROM dbo.household_members AS hm1
                        JOIN dbo.household_members AS hm2 ON hm2.household_id = hm1.household_id
                        JOIN dbo.students AS st ON st.id = hm2.student_id AND st.status = N'active'
                        WHERE hm1.student_id = ? AND hm2.student_id IS NOT NULL
                        """)
                .param(studentId).query(Long.class).list();
        studentIds.addAll(hhSibs);

        // 2. Siblings sharing an active guardian without no_contact
        List<Long> gSibs = jdbc.sql("""
                        SELECT DISTINCT sg2.student_id
                        FROM dbo.student_guardians AS sg1
                        JOIN dbo.student_guardians AS sg2 ON sg2.guardian_id = sg1.guardian_id
                        JOIN dbo.students AS st ON st.id = sg2.student_id AND st.status = N'active'
                        WHERE sg1.student_id = ?
                          AND sg1.ended_at IS NULL AND sg2.ended_at IS NULL
                          AND sg1.flags_json NOT LIKE N'%no_contact%'
                          AND sg2.flags_json NOT LIKE N'%no_contact%'
                        """)
                .param(studentId).query(Long.class).list();
        studentIds.addAll(gSibs);

        List<Object> params = new ArrayList<>(studentIds);
        StringBuilder sql = new StringBuilder("""
                SELECT s.id AS student_id, s.sis_id,
                       (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                       s.grade_level, s.school_id, sc.name AS school_name,
                       ISNULL((SELECT SUM(ob.remaining_balance) FROM dbo.fee_student_obligations ob
                               WHERE ob.student_id = s.id AND ob.remaining_balance > 0.00
                                 AND ob.status IN (N'open', N'partially_paid')), 0.00) AS open_balance,
                       ISNULL(a.check_payment_blocked, 0) AS check_payment_blocked
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                LEFT JOIN dbo.fee_student_accounts AS a ON a.student_id = s.id
                WHERE s.id IN (
                """);
        appendPlaceholders(sql, studentIds.size());
        sql.append(") ORDER BY CASE WHEN s.id = ? THEN 0 ELSE 1 END, s.last_name, s.first_name");
        params.add(studentId);
        return jdbc.sql(sql.toString()).params(params)
                .query((rs, n) -> new HouseholdMemberBalance(
                        rs.getLong("student_id"), rs.getString("sis_id"), rs.getString("display_name"),
                        rs.getString("grade_level"), rs.getLong("school_id"), rs.getString("school_name"),
                        rs.getBigDecimal("open_balance"), rs.getBoolean("check_payment_blocked")))
                .list();
    }

    List<StudentObligation> loadObligationsInternal(JdbcClient jdbc, List<Long> studentIds, boolean openOnly) {
        if (studentIds == null || studentIds.isEmpty()) return List.of();
        List<Object> params = new ArrayList<>(studentIds);
        StringBuilder sql = new StringBuilder("""
                SELECT ob.id, ob.account_id, ob.student_id,
                       (st.first_name COLLATE DATABASE_DEFAULT + N' ' + st.last_name COLLATE DATABASE_DEFAULT) AS student_name,
                       ob.school_id, ob.school_year_id, ob.term_id, ob.fee_catalog_id,
                       ob.section_id, ob.athletic_enrollment_id, ob.description, ob.fee_category,
                       ob.fund_code, ob.gl_revenue_account, ob.assessed_amount, ob.paid_amount,
                       ob.waived_amount, ob.reversed_amount, ob.remaining_balance, ob.due_on,
                       ob.asset_tag, ob.item_reference, ob.status, ob.assessed_at
                FROM dbo.fee_student_obligations AS ob
                JOIN dbo.students AS st ON st.id = ob.student_id
                WHERE ob.student_id IN (
                """);
        appendPlaceholders(sql, studentIds.size());
        sql.append(") ");
        if (openOnly) {
            sql.append(" AND ob.remaining_balance > 0.00 AND ob.status IN (N'open', N'partially_paid') ");
        }
        sql.append(" ORDER BY ob.assessed_at DESC, ob.id DESC");
        return jdbc.sql(sql.toString()).params(params)
                .query(FeeLedgerService::mapObligation)
                .list();
    }

    List<LedgerTransaction> loadLedgerInternal(JdbcClient jdbc, long studentId, int limit) {
        return jdbc.sql("""
                        SELECT TOP (?) t.id, t.account_id, t.student_id, t.school_id, t.school_year_id,
                               t.txn_type, t.subtype_code, t.signed_amount, t.balance_after,
                               t.tender_type, t.check_number, t.terminal_auth_ref,
                               t.obligation_id, t.receipt_id, r.receipt_number,
                               t.drawer_id, t.reverses_txn_id, t.memo,
                               u.display_name AS actor_name, t.posted_at
                        FROM dbo.fee_ledger_transactions AS t
                        LEFT JOIN dbo.fee_receipts AS r ON r.id = t.receipt_id
                        LEFT JOIN dbo.users AS u ON u.id = t.actor_user_id
                        WHERE t.student_id = ?
                        ORDER BY t.posted_at DESC, t.id DESC
                        """)
                .params(limit, studentId)
                .query(FeeLedgerService::mapLedgerTxn)
                .list();
    }

    StudentAccountSummary loadStudentAccountSummaryInternal(JdbcClient jdbc, long studentId, long sy) {
        return jdbc.sql("""
                        SELECT ISNULL(a.id, 0) AS account_id, s.id AS student_id, s.sis_id,
                               (s.last_name COLLATE DATABASE_DEFAULT + N', ' + s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                               s.grade_level, s.school_id, sc.name AS school_name,
                               ISNULL(a.current_balance, 0.00) AS current_balance,
                               ISNULL((SELECT SUM(t.signed_amount) FROM dbo.fee_ledger_transactions t
                                       WHERE t.student_id = s.id AND t.school_year_id = ? AND t.txn_type = N'charge'), 0.00) AS charged_sy,
                               ISNULL((SELECT SUM(ABS(t.signed_amount)) FROM dbo.fee_ledger_transactions t
                                       WHERE t.student_id = s.id AND t.school_year_id = ? AND t.txn_type = N'payment'), 0.00) AS paid_sy,
                               ISNULL((SELECT SUM(ABS(t.signed_amount)) FROM dbo.fee_ledger_transactions t
                                       WHERE t.student_id = s.id AND t.school_year_id = ? AND t.txn_type IN (N'waiver', N'void_reversal', N'adjustment')), 0.00) AS adj_sy,
                               ISNULL(a.check_payment_blocked, 0) AS check_payment_blocked,
                               a.cap_group_override_key,
                               a.last_activity_at
                        FROM dbo.students AS s
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        LEFT JOIN dbo.fee_student_accounts AS a ON a.student_id = s.id
                        WHERE s.id = ?
                        """)
                .params(sy, sy, sy, studentId)
                .query(FeeLedgerService::mapAccountSummary)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    List<ReceiptSummary> loadStudentReceiptsInternal(JdbcClient jdbc, long studentId, int limit) {
        return jdbc.sql("""
                        SELECT DISTINCT TOP (?) r.id, r.receipt_number, r.school_id, sc.name AS school_name,
                               r.drawer_id, r.payer_name, r.total_amount, r.tender_summary_json,
                               u.display_name AS cashier_name, r.receipt_note, r.reprint_count, r.status, r.issued_at
                        FROM dbo.fee_receipts AS r
                        JOIN dbo.fee_ledger_transactions AS t ON t.receipt_id = r.id
                        JOIN dbo.schools AS sc ON sc.id = r.school_id
                        LEFT JOIN dbo.users AS u ON u.id = r.cashier_user_id
                        WHERE t.student_id = ?
                        ORDER BY r.issued_at DESC, r.id DESC
                        """)
                .params(limit, studentId)
                .query((rs, n) -> {
                    long drwId = rs.getLong("drawer_id");
                    boolean drwNull = rs.wasNull();
                    Timestamp ts = rs.getTimestamp("issued_at");
                    return new ReceiptSummary(
                            rs.getLong("id"), rs.getString("receipt_number"), rs.getLong("school_id"),
                            rs.getString("school_name"), drwNull ? null : drwId, rs.getString("payer_name"),
                            rs.getBigDecimal("total_amount"), rs.getString("tender_summary_json"),
                            rs.getString("cashier_name"), rs.getString("receipt_note"),
                            rs.getInt("reprint_count"), rs.getString("status"),
                            ts != null ? ts.toInstant() : Instant.now());
                })
                .list();
    }

    private BigDecimal sumBillableAthleticUsed(
            JdbcClient jdbc, long schoolYearId, Long seasonId, Long studentId, String householdCapKey) {
        List<Object> params = new ArrayList<>();
        params.add(schoolYearId);
        StringBuilder sql = new StringBuilder("""
                SELECT ISNULL(SUM(
                    ob.assessed_amount - ob.reversed_amount - ISNULL(cap.cap_waived, 0.00)
                ), 0.00)
                FROM dbo.fee_athletic_enrollments AS ae
                JOIN dbo.fee_athletic_programs AS p ON p.id = ae.program_id
                JOIN dbo.fee_student_obligations AS ob ON ob.id = ae.obligation_id
                OUTER APPLY (
                    SELECT SUM(ABS(lt.signed_amount)) AS cap_waived
                    FROM dbo.fee_ledger_transactions AS lt
                    WHERE lt.obligation_id = ob.id
                      AND lt.txn_type = N'waiver'
                      AND lt.subtype_code = N'family_cap'
                ) AS cap
                WHERE ae.school_year_id = ?
                  AND ae.roster_status = N'active'
                  AND ob.status <> N'reversed'
                """);
        if (seasonId != null) {
            sql.append(" AND p.season_id = ? ");
            params.add(seasonId);
        }
        if (studentId != null) {
            sql.append(" AND ae.student_id = ? ");
            params.add(studentId);
        }
        if (householdCapKey != null) {
            sql.append(" AND ae.household_cap_key = ? ");
            params.add(householdCapKey);
        }
        BigDecimal used = jdbc.sql(sql.toString()).params(params).query(BigDecimal.class).optional().orElse(FeeModels.ZERO);
        return FeeModels.money(used.max(FeeModels.ZERO));
    }

    private String resolveHouseholdCapKey(JdbcClient jdbc, long studentId) {
        Optional<String> override = jdbc.sql("""
                        SELECT cap_group_override_key FROM dbo.fee_student_accounts
                        WHERE student_id = ? AND cap_group_override_key IS NOT NULL
                        """).param(studentId).query(String.class).optional();
        if (override.isPresent() && !override.get().isBlank()) {
            return "ovr:" + override.get().trim();
        }
        Optional<Long> householdId = jdbc.sql("""
                        SELECT TOP (1) household_id FROM dbo.household_members
                        WHERE student_id = ? ORDER BY household_id ASC
                        """).param(studentId).query(Long.class).optional();
        if (householdId.isPresent()) {
            return "hh:" + householdId.get();
        }
        return "stu:" + studentId;
    }

    private boolean areHouseholdSiblings(JdbcClient jdbc, long studentA, long studentB) {
        return loadHouseholdMembersInternal(jdbc, studentA).stream()
                .anyMatch(m -> m.studentId() == studentB);
    }

    Optional<CatalogItem> loadCatalogItemById(JdbcClient jdbc, long catalogId) {
        return jdbc.sql("""
                        SELECT c.id, c.school_id, sc.name AS school_name, c.item_code, c.title, c.fee_category,
                               c.default_amount, c.course_id,
                               CASE WHEN co.id IS NULL THEN NULL
                                    ELSE (co.course_code COLLATE DATABASE_DEFAULT + N' - ' + co.title COLLATE DATABASE_DEFAULT)
                               END AS course_label,
                               c.drop_grace_days, c.waiver_eligible, c.waiver_tier_a_pct, c.waiver_tier_b_pct,
                               c.fund_code, c.function_code, c.object_code, c.program_code, c.grant_code,
                               c.gl_revenue_account, c.michigan_fee_basis_note, c.active
                        FROM dbo.fee_catalog_items AS c
                        LEFT JOIN dbo.schools AS sc ON sc.id = c.school_id
                        LEFT JOIN dbo.courses AS co ON co.id = c.course_id
                        WHERE c.id = ?
                        """)
                .param(catalogId)
                .query(FeeLedgerService::mapCatalogItem)
                .optional();
    }

    long currentSchoolYearId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
    }

    long studentSchoolId(JdbcClient jdbc, long studentId) {
        return jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    String loadSchoolEemCode(JdbcClient jdbc, long schoolId) {
        return jdbc.sql("SELECT state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(String.class)
                .optional()
                .filter(s -> !s.isBlank())
                .orElse("00000");
    }

    // ---- Static Mappers & Validators -------------------------------------------------------------------

    private static CatalogItem mapCatalogItem(ResultSet rs, int rowNum) throws SQLException {
        long schId = rs.getLong("school_id");
        boolean schNull = rs.wasNull();
        long courseId = rs.getLong("course_id");
        boolean courseNull = rs.wasNull();
        int grace = rs.getInt("drop_grace_days");
        boolean graceNull = rs.wasNull();
        return new CatalogItem(
                rs.getLong("id"), schNull ? null : schId, rs.getString("school_name"),
                rs.getString("item_code"), rs.getString("title"), rs.getString("fee_category"),
                rs.getBigDecimal("default_amount"), courseNull ? null : courseId, rs.getString("course_label"),
                graceNull ? null : grace, rs.getBoolean("waiver_eligible"),
                rs.getBigDecimal("waiver_tier_a_pct"), rs.getBigDecimal("waiver_tier_b_pct"),
                rs.getString("fund_code"), rs.getString("function_code"), rs.getString("object_code"),
                rs.getString("program_code"), rs.getString("grant_code"), rs.getString("gl_revenue_account"),
                rs.getString("michigan_fee_basis_note"), rs.getBoolean("active"));
    }

    private static StudentAccountSummary mapAccountSummary(ResultSet rs, int rowNum) throws SQLException {
        Timestamp lastTs = rs.getTimestamp("last_activity_at");
        return new StudentAccountSummary(
                rs.getLong("account_id"), rs.getLong("student_id"), rs.getString("sis_id"),
                rs.getString("display_name"), rs.getString("grade_level"),
                rs.getLong("school_id"), rs.getString("school_name"),
                rs.getBigDecimal("current_balance"), rs.getBigDecimal("charged_sy"),
                rs.getBigDecimal("paid_sy"), rs.getBigDecimal("adj_sy"),
                rs.getBoolean("check_payment_blocked"), rs.getString("cap_group_override_key"),
                lastTs != null ? lastTs.toInstant() : null);
    }

    private static StudentObligation mapObligation(ResultSet rs, int rowNum) throws SQLException {
        long termId = rs.getLong("term_id");
        boolean termNull = rs.wasNull();
        long secId = rs.getLong("section_id");
        boolean secNull = rs.wasNull();
        long athId = rs.getLong("athletic_enrollment_id");
        boolean athNull = rs.wasNull();
        Date due = rs.getDate("due_on");
        Timestamp assessedTs = rs.getTimestamp("assessed_at");
        return new StudentObligation(
                rs.getLong("id"), rs.getLong("account_id"), rs.getLong("student_id"),
                rs.getString("student_name"), rs.getLong("school_id"), rs.getLong("school_year_id"),
                termNull ? null : termId, rs.getLong("fee_catalog_id"),
                secNull ? null : secId, athNull ? null : athId,
                rs.getString("description"), rs.getString("fee_category"),
                rs.getString("fund_code"), rs.getString("gl_revenue_account"),
                rs.getBigDecimal("assessed_amount"), rs.getBigDecimal("paid_amount"),
                rs.getBigDecimal("waived_amount"), rs.getBigDecimal("reversed_amount"),
                rs.getBigDecimal("remaining_balance"),
                due != null ? due.toLocalDate() : null,
                rs.getString("asset_tag"), rs.getString("item_reference"), rs.getString("status"),
                assessedTs != null ? assessedTs.toInstant() : Instant.now());
    }

    private static LedgerTransaction mapLedgerTxn(ResultSet rs, int rowNum) throws SQLException {
        long obId = rs.getLong("obligation_id");
        boolean obNull = rs.wasNull();
        long rcptId = rs.getLong("receipt_id");
        boolean rcptNull = rs.wasNull();
        long drwId = rs.getLong("drawer_id");
        boolean drwNull = rs.wasNull();
        long revId = rs.getLong("reverses_txn_id");
        boolean revNull = rs.wasNull();
        Timestamp posted = rs.getTimestamp("posted_at");
        return new LedgerTransaction(
                rs.getLong("id"), rs.getLong("account_id"), rs.getLong("student_id"),
                rs.getLong("school_id"), rs.getLong("school_year_id"),
                rs.getString("txn_type"), rs.getString("subtype_code"),
                rs.getBigDecimal("signed_amount"), rs.getBigDecimal("balance_after"),
                rs.getString("tender_type"), rs.getString("check_number"), rs.getString("terminal_auth_ref"),
                obNull ? null : obId, rcptNull ? null : rcptId, rs.getString("receipt_number"),
                drwNull ? null : drwId, revNull ? null : revId,
                rs.getString("memo"), rs.getString("actor_name"),
                posted != null ? posted.toInstant() : Instant.now());
    }

    private static String defaultFundForCategory(String category) {
        return switch (category) {
            case "activity_club", "field_trip" -> "29";
            default -> "11";
        };
    }

    private static String defaultFunctionForCategory(String category) {
        return "athletics".equals(category) ? "0293" : "0110";
    }

    private static String defaultObjectForCategory(String category, String fundCode) {
        if ("29".equals(fundCode)) return "0179";
        return "athletics".equals(category) ? "0181" : "0199";
    }

    static String formatMpsamAccount(
            String fund, String majorOrFunc, String object, String program, String grant, String eemCode) {
        return fund + "-" + majorOrFunc + "-" + object + "-" + program + "-" + grant + "-" + eemCode;
    }

    private static void rejectFund25Gl(String glAccount) {
        if (glAccount != null && glAccount.trim().startsWith("25-")) {
            throw new IllegalArgumentException(
                    "Fund 25 (Food Service) GL accounts cannot be used in student fee accounts.");
        }
    }

    static void rejectFrplLanguage(String text) {
        if (text == null || text.isBlank()) return;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String forbidden : List.of("free lunch", "reduced lunch", "frpl", "snap", "tanf", "direct cert",
                "economically disadvantaged", "mckinney-vento")) {
            if (lower.contains(forbidden)) {
                throw new IllegalArgumentException(
                        "Operational fee text must remain neutral and cannot contain socioeconomic or nutrition eligibility terms.");
            }
        }
    }

    private static String capitalizeLevel(String level) {
        return switch (level) {
            case "varsity" -> "Varsity";
            case "jv" -> "JV";
            case "freshman" -> "Freshman";
            case "middle_school" -> "Middle School";
            case "club" -> "Club";
            default -> level;
        };
    }

    static void appendPlaceholders(StringBuilder sb, int count) {
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(", ");
            sb.append('?');
        }
    }

    static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) return rs.getLong(1);
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    static String requireNonBlank(String s, String label, int maxLen) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException(label + " is required.");
        return truncate(s.trim(), maxLen);
    }

    static String requireAllowed(String val, Set<String> allowed, String label) {
        if (val == null || val.isBlank()) throw new IllegalArgumentException(label + " is required.");
        String clean = val.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(clean)) throw new IllegalArgumentException("Unsupported " + label.toLowerCase(Locale.ROOT) + ": " + val);
        return clean;
    }

    static BigDecimal requireNonNegative(BigDecimal val, String label) {
        BigDecimal v = FeeModels.money(val);
        if (v.signum() < 0) throw new IllegalArgumentException(label + " cannot be negative.");
        return v;
    }

    static BigDecimal requirePositive(BigDecimal val, String label) {
        BigDecimal v = FeeModels.money(val);
        if (v.signum() <= 0) throw new IllegalArgumentException(label + " must be greater than $0.00.");
        return v;
    }

    private static BigDecimal optionalNonNegative(BigDecimal val, String label) {
        if (val == null) return null;
        return requireNonNegative(val, label);
    }

    private static void validatePct(BigDecimal pct, String label) {
        if (pct.signum() < 0 || pct.compareTo(HUNDRED) > 0) {
            throw new IllegalArgumentException(label + " must be between 0.00 and 100.00.");
        }
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static String trimOrNull(String s, int max) {
        if (s == null || s.isBlank()) return null;
        return truncate(s.trim(), max);
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) ps.setNull(idx, Types.BIGINT);
        else ps.setLong(idx, val);
    }

    private static void setNullableInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val == null) ps.setNull(idx, Types.INTEGER);
        else ps.setInt(idx, val);
    }

    private static void setNullableString(PreparedStatement ps, int idx, String val, int max) throws SQLException {
        String clean = trimOrNull(val, max);
        if (clean == null) ps.setNull(idx, Types.NVARCHAR);
        else ps.setString(idx, clean);
    }

    private static SqlParameterValue sqlLong(Long val) {
        return new SqlParameterValue(Types.BIGINT, val);
    }

    private static SqlParameterValue sqlStr(String val) {
        return new SqlParameterValue(Types.NVARCHAR, val);
    }

    private static SqlParameterValue sqlDate(LocalDate val) {
        return new SqlParameterValue(Types.DATE, val == null ? null : Date.valueOf(val));
    }

    private static void setNullableDecimal(PreparedStatement ps, int idx, BigDecimal val) throws SQLException {
        if (val == null) ps.setNull(idx, Types.DECIMAL);
        else ps.setBigDecimal(idx, val);
    }
}
