package org.hydrogen.domain.assets;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.api.WebhookService;
import org.hydrogen.domain.assets.AssetAccessService.DeskAccess;
import org.hydrogen.domain.assets.AssetAccessService.StudentAccess;
import static org.hydrogen.domain.assets.AssetModels.*;
import org.hydrogen.domain.assets.AssetModels.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Fleet catalog, asset model management, CSV bulk onboarding, asset detail &amp; immutable custody history,
 * lost/stolen lifecycle controls, district asset settings, Student Record {@code Assets} pivot, and read-only
 * FERPA Age-18-aware Parent Portal {@code Devices & Equipment} summary.
 */
public class AssetInventoryService {

    private static final int LOCK_SECONDS = 5;

    private final AssetAccessService access;
    private final AppLockService locks;
    private final PortalAccessService portalAccess;
    private final WebhookService webhookService;
    private final Clock clock;
    private final ZoneId districtZone;

    public AssetInventoryService(
            AssetAccessService access,
            AppLockService locks,
            PortalAccessService portalAccess,
            WebhookService webhookService,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.webhookService = webhookService;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    // ---- District Settings ------------------------------------------------------------------------------

    public AssetDistrictSettings loadSettings(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT withdrawal_guard_mode, transfer_device_policy, default_loaner_days,
                               repair_sla_days, adp_enabled, adp_annual_incidents_covered,
                               adp_deductible_cents, adp_annual_fee_cents,
                               require_agreement_before_checkout, fees_bridge_enabled, webhook_include_sis_id
                        FROM dbo.asset_district_settings
                        WHERE id = 1
                        """)
                .query((rs, n) -> new AssetDistrictSettings(
                        rs.getString("withdrawal_guard_mode"),
                        rs.getString("transfer_device_policy"),
                        rs.getInt("default_loaner_days"),
                        rs.getInt("repair_sla_days"),
                        rs.getBoolean("adp_enabled"),
                        rs.getInt("adp_annual_incidents_covered"),
                        rs.getInt("adp_deductible_cents"),
                        rs.getInt("adp_annual_fee_cents"),
                        rs.getBoolean("require_agreement_before_checkout"),
                        rs.getBoolean("fees_bridge_enabled"),
                        rs.getBoolean("webhook_include_sis_id")))
                .optional()
                .orElse(new AssetDistrictSettings(
                        "require_ack", "category_aware", 1, 5, false, 1, 0, 0, false, true, false));
    }

    public AssetDistrictSettings updateSettings(DataSource ds, long actorUserId, AssetDistrictSettings next) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(next, "next");
        access.requireSettingsManage(ds, actorUserId);

        if (!VALID_WITHDRAWAL_GUARD_MODES.contains(next.withdrawalGuardMode())) {
            throw new IllegalArgumentException("Invalid withdrawal guard mode.");
        }
        if (!VALID_TRANSFER_POLICIES.contains(next.transferDevicePolicy())) {
            throw new IllegalArgumentException("Invalid transfer device policy.");
        }
        if (next.defaultLoanerDays() < 1 || next.defaultLoanerDays() > 90) {
            throw new IllegalArgumentException("Default loaner days must be between 1 and 90.");
        }
        if (next.repairSlaDays() < 1 || next.repairSlaDays() > 60) {
            throw new IllegalArgumentException("Repair SLA days must be between 1 and 60.");
        }
        if (next.adpAnnualIncidentsCovered() < 0 || next.adpAnnualIncidentsCovered() > 20) {
            throw new IllegalArgumentException("ADP covered incidents must be between 0 and 20.");
        }
        if (next.adpDeductibleCents() < 0 || next.adpAnnualFeeCents() < 0) {
            throw new IllegalArgumentException("ADP currency amounts cannot be negative.");
        }

        runAudited(ds, actorUserId, jdbc -> {
            jdbc.sql("""
                    UPDATE dbo.asset_district_settings
                    SET withdrawal_guard_mode = ?,
                        transfer_device_policy = ?,
                        default_loaner_days = ?,
                        repair_sla_days = ?,
                        adp_enabled = ?,
                        adp_annual_incidents_covered = ?,
                        adp_deductible_cents = ?,
                        adp_annual_fee_cents = ?,
                        require_agreement_before_checkout = ?,
                        fees_bridge_enabled = ?,
                        webhook_include_sis_id = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = 1
                    """)
                    .params(
                            next.withdrawalGuardMode(),
                            next.transferDevicePolicy(),
                            next.defaultLoanerDays(),
                            next.repairSlaDays(),
                            next.adpEnabled(),
                            next.adpAnnualIncidentsCovered(),
                            next.adpDeductibleCents(),
                            next.adpAnnualFeeCents(),
                            next.requireAgreementBeforeCheckout(),
                            next.feesBridgeEnabled(),
                            next.webhookIncludeSisId(),
                            actorUserId)
                    .update();
            return null;
        });
        return loadSettings(ds);
    }

    // ---- Asset Models -----------------------------------------------------------------------------------

    public List<AssetModelView> listModels(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        access.requireDeskAccess(ds, actorUserId);
        return listModelsInternal(JdbcClient.create(ds));
    }

    public long createModel(DataSource ds, long actorUserId, CreateModelRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireCatalogManage(ds, actorUserId);

        String category = cleanLower(req.category());
        if (!VALID_CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("Unsupported asset category.");
        }
        String modelName = clean(req.modelName());
        if (modelName == null) {
            throw new IllegalArgumentException("Model name is required.");
        }
        if (req.defaultReplacementCostCents() < 0 || req.defaultChargerCostCents() < 0) {
            throw new IllegalArgumentException("Default replacement and charger costs must be zero or positive.");
        }
        if (req.defaultWarrantyMonths() != null
                && (req.defaultWarrantyMonths() < 0 || req.defaultWarrantyMonths() > 120)) {
            throw new IllegalArgumentException("Warranty months must be between 0 and 120.");
        }

        return runAudited(ds, actorUserId, jdbc -> jdbc.sql("""
                INSERT INTO dbo.asset_models (
                    category, manufacturer, model_name, model_number, isbn_13, subject_area,
                    is_serialized, default_replacement_cost_cents, default_charger_cost_cents,
                    default_warranty_months, active
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(
                        category,
                        nullableText(clean(req.manufacturer())),
                        modelName,
                        nullableText(clean(req.modelNumber())),
                        nullableText(clean(req.isbn13())),
                        nullableText(clean(req.subjectArea())),
                        req.serialized(),
                        req.defaultReplacementCostCents(),
                        req.defaultChargerCostCents(),
                        req.defaultWarrantyMonths() == null
                                ? new SqlParameterValue(Types.SMALLINT, null)
                                : req.defaultWarrantyMonths())
                .query(Long.class)
                .single());
    }

    // ---- Inventory Listing & Asset Creation -------------------------------------------------------------

    public InventoryPageView loadInventory(DataSource ds, long actorUserId, InventoryFilter filter) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireDeskAccess(ds, actorUserId);
        InventoryFilter f = filter == null
                ? new InventoryFilter(null, null, null, null, false, false, false, null)
                : filter;
        if (f.schoolId() != null && !desk.allowsSchool(f.schoolId())) {
            throw new SecurityException("Not authorized for the selected school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock.withZone(districtZone));
        List<Long> scopeSchools = desk.schoolIds().isEmpty() ? List.of(-1L) : List.copyOf(desk.schoolIds());

        // KPI counts scoped to actor's reachable schools (or selected school filter).
        StringBuilder kpiSql = new StringBuilder("""
                SELECT
                    COUNT(*) AS total_assets,
                    SUM(CASE WHEN a.lifecycle_state = N'in_stock' THEN 1 ELSE 0 END) AS in_stock,
                    SUM(CASE WHEN a.lifecycle_state = N'checked_out' THEN 1 ELSE 0 END) AS checked_out,
                    SUM(CASE WHEN a.lifecycle_state = N'loaner' THEN 1 ELSE 0 END) AS active_loaners,
                    SUM(CASE WHEN a.lifecycle_state = N'in_repair' THEN 1 ELSE 0 END) AS in_repair,
                    SUM(CASE WHEN a.lifecycle_state IN (N'lost', N'stolen') THEN 1 ELSE 0 END) AS lost_or_stolen
                FROM dbo.assets AS a
                WHERE a.lifecycle_state <> N'retired'
                """);
        Map<String, Object> kpiParams = new LinkedHashMap<>();
        if (f.schoolId() != null) {
            kpiSql.append(" AND a.current_school_id = :schoolId");
            kpiParams.put("schoolId", f.schoolId());
        } else if (!desk.districtWide()) {
            kpiSql.append(" AND a.current_school_id IN (:scopeSchools)");
            kpiParams.put("scopeSchools", scopeSchools);
        }

        FleetKpiCounts kpis = bindParams(jdbc, kpiSql.toString(), kpiParams)
                .query((rs, n) -> {
                    long total = rs.getLong("total_assets");
                    long inStock = rs.getLong("in_stock");
                    boolean inStockNull = rs.wasNull();
                    long checkedOut = rs.getLong("checked_out");
                    boolean checkedOutNull = rs.wasNull();
                    long loaners = rs.getLong("active_loaners");
                    boolean loanersNull = rs.wasNull();
                    long repair = rs.getLong("in_repair");
                    boolean repairNull = rs.wasNull();
                    long lostStolen = rs.getLong("lost_or_stolen");
                    boolean lostStolenNull = rs.wasNull();
                    return new FleetKpiCounts(
                            total,
                            inStockNull ? 0L : inStock,
                            checkedOutNull ? 0L : checkedOut,
                            loanersNull ? 0L : loaners,
                            repairNull ? 0L : repair,
                            lostStolenNull ? 0L : lostStolen);
                })
                .optional()
                .orElse(new FleetKpiCounts(0, 0, 0, 0, 0, 0));

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (250)
                    a.id, a.asset_tag, a.serial_number, a.model_id,
                    am.manufacturer, am.model_name, a.category,
                    a.home_school_id, a.current_school_id, sc.name AS current_school_name,
                    a.lifecycle_state, a.is_loaner_pool, a.condition_grade, a.storage_location,
                    a.warranty_expires_on,
                    aa.student_id, st.first_name, st.last_name, st.preferred_first_name, st.sis_id,
                    aa.assignment_kind, aa.due_on
                FROM dbo.assets AS a
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                JOIN dbo.schools AS sc ON sc.id = a.current_school_id
                LEFT JOIN dbo.asset_assignments AS aa ON aa.asset_id = a.id AND aa.returned_at IS NULL
                LEFT JOIN dbo.students AS st ON st.id = aa.student_id
                WHERE 1 = 1
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        if (f.schoolId() != null) {
            sql.append(" AND a.current_school_id = :schoolId");
            params.put("schoolId", f.schoolId());
        } else if (!desk.districtWide()) {
            sql.append(" AND a.current_school_id IN (:scopeSchools)");
            params.put("scopeSchools", scopeSchools);
        }
        String cat = cleanLower(f.category());
        if (cat != null && VALID_CATEGORIES.contains(cat)) {
            sql.append(" AND a.category = :category");
            params.put("category", cat);
        }
        String st = cleanLower(f.lifecycleState());
        if (st != null && VALID_LIFECYCLE_STATES.contains(st)) {
            sql.append(" AND a.lifecycle_state = :state");
            params.put("state", st);
        }
        if (f.modelId() != null && f.modelId() > 0) {
            sql.append(" AND a.model_id = :modelId");
            params.put("modelId", f.modelId());
        }
        if (f.loanerPoolOnly()) {
            sql.append(" AND a.is_loaner_pool = 1");
        }
        if (f.warrantyExpiringSoon()) {
            sql.append(" AND a.warranty_expires_on IS NOT NULL AND a.warranty_expires_on BETWEEN :today AND :soon");
            params.put("today", Date.valueOf(today));
            params.put("soon", Date.valueOf(today.plusDays(60)));
        }
        if (f.overdueLoanersOnly()) {
            sql.append(" AND aa.id IS NOT NULL AND aa.assignment_kind IN (N'daily_loaner', N'repair_swap_loaner')");
            sql.append(" AND aa.due_on IS NOT NULL AND aa.due_on < :today");
            params.put("today", Date.valueOf(today));
        }
        String q = clean(f.query());
        if (q != null) {
            sql.append("""
                     AND (
                         a.asset_tag LIKE :q
                         OR a.serial_number LIKE :q
                         OR am.isbn_13 LIKE :q
                         OR am.model_name LIKE :q
                         OR st.sis_id LIKE :q
                         OR st.last_name LIKE :q
                     )
                    """);
            params.put("q", "%" + q + "%");
        }
        sql.append(" ORDER BY a.asset_tag ASC");

        List<AssetListRow> rows = bindParams(jdbc, sql.toString(), params)
                .query((rs, n) -> {
                    long studentIdVal = rs.getLong("student_id");
                    boolean studentNull = rs.wasNull();
                    Date warranty = rs.getDate("warranty_expires_on");
                    Date due = rs.getDate("due_on");
                    String mfg = rs.getString("manufacturer");
                    String mName = rs.getString("model_name");
                    String modelDisplay = (mfg != null && !mfg.isBlank()
                            && !mName.toLowerCase(Locale.ROOT).startsWith(mfg.toLowerCase(Locale.ROOT)))
                            ? mfg + " " + mName
                            : mName;
                    String studentName = null;
                    if (!studentNull) {
                        String pref = rs.getString("preferred_first_name");
                        String first = (pref != null && !pref.isBlank()) ? pref : rs.getString("first_name");
                        studentName = first + " " + rs.getString("last_name");
                    }
                    return new AssetListRow(
                            rs.getLong("id"),
                            rs.getString("asset_tag"),
                            rs.getString("serial_number"),
                            rs.getLong("model_id"),
                            modelDisplay,
                            rs.getString("category"),
                            rs.getLong("home_school_id"),
                            rs.getLong("current_school_id"),
                            rs.getString("current_school_name"),
                            rs.getString("lifecycle_state"),
                            rs.getBoolean("is_loaner_pool"),
                            rs.getString("condition_grade"),
                            rs.getString("storage_location"),
                            warranty == null ? null : warranty.toLocalDate(),
                            studentNull ? null : studentIdVal,
                            studentName,
                            studentNull ? null : rs.getString("sis_id"),
                            rs.getString("assignment_kind"),
                            due == null ? null : due.toLocalDate());
                })
                .list();

        return new InventoryPageView(kpis, rows, listModelsInternal(jdbc));
    }

    public long createAsset(DataSource ds, long actorUserId, CreateAssetRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.requireCatalogManage(ds, actorUserId);

        String tag = clean(req.assetTag());
        if (tag == null) {
            throw new IllegalArgumentException("Asset tag is required.");
        }
        if (!desk.allowsSchool(req.homeSchoolId())) {
            throw new SecurityException("Not authorized to add assets to the selected school.");
        }
        String cond = cleanLower(req.conditionGrade());
        if (cond == null) {
            cond = "good";
        }
        if (!VALID_CONDITION_GRADES.contains(cond)) {
            throw new IllegalArgumentException("Invalid condition grade.");
        }
        if (req.purchaseCostCents() != null && req.purchaseCostCents() < 0) {
            throw new IllegalArgumentException("Purchase cost cannot be negative.");
        }
        if (req.purchasedOn() != null && req.warrantyExpiresOn() != null
                && req.warrantyExpiresOn().isBefore(req.purchasedOn())) {
            throw new IllegalArgumentException("Warranty expiration date cannot precede purchase date.");
        }

        final String finalCond = cond;
        final String serial = clean(req.serialNumber());

        return runAudited(ds, actorUserId, jdbc -> {
            String modelCategory = jdbc.sql("SELECT category FROM dbo.asset_models WHERE id = ?")
                    .param(req.modelId())
                    .query(String.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Selected asset model was not found."));

            long assetId = jdbc.sql("""
                    INSERT INTO dbo.assets (
                        asset_tag, serial_number, model_id, category, home_school_id, current_school_id,
                        funding_source, purchase_order_number, purchased_on, warranty_expires_on,
                        purchase_cost_cents, lifecycle_state, is_loaner_pool, condition_grade,
                        storage_location, notes
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'in_stock', ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            tag,
                            nullableText(serial),
                            req.modelId(),
                            modelCategory,
                            req.homeSchoolId(),
                            req.homeSchoolId(),
                            nullableText(clean(req.fundingSource())),
                            nullableText(clean(req.purchaseOrderNumber())),
                            nullableDate(req.purchasedOn()),
                            nullableDate(req.warrantyExpiresOn()),
                            req.purchaseCostCents() == null
                                    ? new SqlParameterValue(Types.INTEGER, null)
                                    : req.purchaseCostCents(),
                            req.loanerPool(),
                            finalCond,
                            nullableText(clean(req.storageLocation())),
                            nullableText(clean(req.notes())))
                    .query(Long.class)
                    .single();

            jdbc.sql("""
                    INSERT INTO dbo.asset_custody_events (
                        asset_id, school_id, event_type, from_state, to_state, condition_grade,
                        kiosk_mode, actor_user_id, summary
                    ) VALUES (?, ?, N'created', NULL, N'in_stock', ?, 0, ?, ?)
                    """)
                    .params(
                            assetId,
                            req.homeSchoolId(),
                            finalCond,
                            actorUserId,
                            "Cataloged asset " + tag)
                    .update();
            return assetId;
        });
    }

    /**
     * Bulk catalog CSV onboarding (headers: {@code asset_tag,serial_number,category,manufacturer,model_name,isbn_13,
     * replacement_cost_dollars,charger_cost_dollars,loaner_pool,storage_location}). Skips duplicate asset tags cleanly.
     */
    public CsvImportResult importCatalogCsv(DataSource ds, long actorUserId, long schoolId, byte[] csvBytes) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireCatalogManage(ds, actorUserId);
        if (!desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to import assets for the selected school.");
        }
        if (csvBytes == null || csvBytes.length == 0) {
            throw new IllegalArgumentException("CSV file is empty.");
        }

        List<String[]> parsedRows = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new ByteArrayInputStream(csvBytes), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    parsedRows.add(splitCsvLine(line));
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to read CSV file.", e);
        }
        if (parsedRows.size() < 2) {
            throw new IllegalArgumentException("CSV must include a header row and at least one data row.");
        }

        Map<String, Integer> headers = new LinkedHashMap<>();
        String[] headerRow = parsedRows.getFirst();
        for (int i = 0; i < headerRow.length; i++) {
            String h = headerRow[i].replace("\uFEFF", "").trim().toLowerCase(Locale.ROOT);
            headers.put(h, i);
        }
        if (!headers.containsKey("asset_tag") || !headers.containsKey("model_name")) {
            throw new IllegalArgumentException("CSV headers must include asset_tag and model_name.");
        }

        int created = 0;
        int duplicates = 0;
        List<String> errors = new ArrayList<>();
        JdbcClient jdbc = JdbcClient.create(ds);

        for (int r = 1; r < parsedRows.size(); r++) {
            String[] cols = parsedRows.get(r);
            String tag = csvCol(cols, headers, "asset_tag");
            String serial = csvCol(cols, headers, "serial_number");
            String category = csvCol(cols, headers, "category");
            if (category == null) {
                category = "chromebook";
            }
            category = category.toLowerCase(Locale.ROOT);
            String manufacturer = csvCol(cols, headers, "manufacturer");
            String modelName = csvCol(cols, headers, "model_name");
            String isbn = csvCol(cols, headers, "isbn_13");
            String replRaw = csvCol(cols, headers, "replacement_cost_dollars");
            String chgRaw = csvCol(cols, headers, "charger_cost_dollars");
            String loanerRaw = csvCol(cols, headers, "loaner_pool");
            String storage = csvCol(cols, headers, "storage_location");

            if (tag == null || modelName == null || !VALID_CATEGORIES.contains(category)) {
                errors.add("Row " + (r + 1) + ": missing asset_tag, model_name, or invalid category.");
                continue;
            }
            Integer existingTag = jdbc.sql("SELECT COUNT(*) FROM dbo.assets WHERE asset_tag = ?")
                    .param(tag)
                    .query(Integer.class)
                    .optional()
                    .orElse(0);
            if (existingTag > 0) {
                duplicates++;
                continue;
            }

            try {
                int replCents = parseDollarsToCents(replRaw);
                int chgCents = parseDollarsToCents(chgRaw);
                boolean loanerPool = "true".equalsIgnoreCase(loanerRaw) || "1".equals(loanerRaw)
                        || "yes".equalsIgnoreCase(loanerRaw);
                long modelId = findOrCreateModel(
                        ds, actorUserId, category, manufacturer, modelName, isbn, replCents, chgCents);
                createAsset(ds, actorUserId, new CreateAssetRequest(
                        tag, serial, modelId, schoolId, null, null, null, null, null,
                        loanerPool, "good", storage, null));
                created++;
            } catch (RuntimeException ex) {
                errors.add("Row " + (r + 1) + " (" + tag + "): " + ex.getMessage());
            }
        }
        return new CsvImportResult(parsedRows.size() - 1, created, duplicates, errors);
    }

    // ---- Asset Detail & Lifecycle Actions ---------------------------------------------------------------

    public Optional<AssetDetailView> loadAssetDetail(DataSource ds, long actorUserId, long assetId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireDeskAccess(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record CoreAsset(
                long id, String assetTag, String serialNumber, AssetModelView model, String category,
                long homeSchoolId, String homeSchoolName, long currentSchoolId, String currentSchoolName,
                String fundingSource, String poNumber, LocalDate purchasedOn, LocalDate warrantyExpiresOn,
                Integer purchaseCostCents, String lifecycleState, boolean loanerPool, String conditionGrade,
                String storageLocation, String mdmPlatform, String mdmDeviceId, String mdmOsVersion,
                String mdmOrgUnit, String mdmStatus, Instant mdmLastSeenAt, boolean manualLock,
                Instant retiredAt, String notes) {}

        Optional<CoreAsset> coreOpt = jdbc.sql("""
                SELECT a.id, a.asset_tag, a.serial_number, a.category,
                       a.home_school_id, hs.name AS home_school_name,
                       a.current_school_id, cs.name AS current_school_name,
                       a.funding_source, a.purchase_order_number, a.purchased_on, a.warranty_expires_on,
                       a.purchase_cost_cents, a.lifecycle_state, a.is_loaner_pool, a.condition_grade,
                       a.storage_location, a.mdm_platform, a.mdm_device_id, a.mdm_os_version,
                       a.mdm_org_unit, a.mdm_status, a.mdm_last_seen_at, a.manual_lock, a.retired_at, a.notes,
                       am.id AS m_id, am.category AS m_cat, am.manufacturer, am.model_name, am.model_number,
                       am.isbn_13, am.subject_area, am.is_serialized, am.default_replacement_cost_cents,
                       am.default_charger_cost_cents, am.default_warranty_months, am.active AS m_active
                FROM dbo.assets AS a
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                JOIN dbo.schools AS hs ON hs.id = a.home_school_id
                JOIN dbo.schools AS cs ON cs.id = a.current_school_id
                WHERE a.id = ?
                """)
                .param(assetId)
                .query((rs, n) -> {
                    Date purch = rs.getDate("purchased_on");
                    Date warr = rs.getDate("warranty_expires_on");
                    int costVal = rs.getInt("purchase_cost_cents");
                    boolean costNull = rs.wasNull();
                    int warrMonths = rs.getInt("default_warranty_months");
                    boolean warrMonthsNull = rs.wasNull();
                    Timestamp lastSeen = rs.getTimestamp("mdm_last_seen_at");
                    Timestamp retired = rs.getTimestamp("retired_at");
                    AssetModelView model = new AssetModelView(
                            rs.getLong("m_id"),
                            rs.getString("m_cat"),
                            rs.getString("manufacturer"),
                            rs.getString("model_name"),
                            rs.getString("model_number"),
                            rs.getString("isbn_13"),
                            rs.getString("subject_area"),
                            rs.getBoolean("is_serialized"),
                            rs.getInt("default_replacement_cost_cents"),
                            rs.getInt("default_charger_cost_cents"),
                            warrMonthsNull ? null : warrMonths,
                            rs.getBoolean("m_active"));
                    return new CoreAsset(
                            rs.getLong("id"), rs.getString("asset_tag"), rs.getString("serial_number"),
                            model, rs.getString("category"),
                            rs.getLong("home_school_id"), rs.getString("home_school_name"),
                            rs.getLong("current_school_id"), rs.getString("current_school_name"),
                            rs.getString("funding_source"), rs.getString("purchase_order_number"),
                            purch == null ? null : purch.toLocalDate(),
                            warr == null ? null : warr.toLocalDate(),
                            costNull ? null : costVal,
                            rs.getString("lifecycle_state"), rs.getBoolean("is_loaner_pool"),
                            rs.getString("condition_grade"), rs.getString("storage_location"),
                            rs.getString("mdm_platform"), rs.getString("mdm_device_id"),
                            rs.getString("mdm_os_version"), rs.getString("mdm_org_unit"),
                            rs.getString("mdm_status"),
                            lastSeen == null ? null : lastSeen.toInstant(),
                            rs.getBoolean("manual_lock"),
                            retired == null ? null : retired.toInstant(),
                            rs.getString("notes"));
                })
                .optional();

        if (coreOpt.isEmpty()) {
            return Optional.empty();
        }
        CoreAsset c = coreOpt.get();
        if (!desk.allowsSchool(c.currentSchoolId()) && !desk.allowsSchool(c.homeSchoolId())) {
            throw new SecurityException("Not authorized to view this asset.");
        }

        LocalDate today = LocalDate.now(clock.withZone(districtZone));
        ActiveAssignmentSummary active = loadActiveAssignmentForAsset(jdbc, assetId, today).orElse(null);
        List<CustodyEventView> history = loadCustodyHistoryForAsset(jdbc, assetId, 100);

        return Optional.of(new AssetDetailView(
                c.id(), c.assetTag(), c.serialNumber(), c.model(), c.category(),
                c.homeSchoolId(), c.homeSchoolName(), c.currentSchoolId(), c.currentSchoolName(),
                c.fundingSource(), c.poNumber(), c.purchasedOn(), c.warrantyExpiresOn(),
                c.purchaseCostCents(), c.lifecycleState(), c.loanerPool(), c.conditionGrade(),
                c.storageLocation(), c.mdmPlatform(), c.mdmDeviceId(), c.mdmOsVersion(),
                c.mdmOrgUnit(), c.mdmStatus(), c.mdmLastSeenAt(), c.manualLock(), c.retiredAt(),
                c.notes(), active, history));
    }

    public void markLostOrStolen(
            DataSource ds,
            long actorUserId,
            long assetId,
            String targetState,
            String policeReportNumber,
            boolean requestMdmDisable,
            String note) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireMdmDeviceActions(ds, actorUserId);
        String state = cleanLower(targetState);
        if (!"lost".equals(state) && !"stolen".equals(state)) {
            throw new IllegalArgumentException("Target state must be lost or stolen.");
        }

        Map<String, Object> webhookPayload = locks.withTransactionLock(ds, "asset:" + assetId, LOCK_SECONDS, jdbc ->
                runAuditedOnJdbc(ds, actorUserId, () -> {
                    record Row(String tag, String serial, String category, long schoolId, String schoolCode,
                               String currentState, String mdmPlatform, String mdmDeviceId) {}
                    Row asset = jdbc.sql("""
                            SELECT a.asset_tag, a.serial_number, a.category, a.current_school_id,
                                   sc.state_school_code, a.lifecycle_state, a.mdm_platform, a.mdm_device_id
                            FROM dbo.assets AS a
                            JOIN dbo.schools AS sc ON sc.id = a.current_school_id
                            WHERE a.id = ?
                            """)
                            .param(assetId)
                            .query((rs, n) -> new Row(
                                    rs.getString("asset_tag"), rs.getString("serial_number"),
                                    rs.getString("category"), rs.getLong("current_school_id"),
                                    rs.getString("state_school_code"), rs.getString("lifecycle_state"),
                                    rs.getString("mdm_platform"), rs.getString("mdm_device_id")))
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException("Asset not found."));
                    if (!desk.allowsSchool(asset.schoolId())) {
                        throw new SecurityException("Not authorized for this asset's school.");
                    }

                    jdbc.sql("""
                            UPDATE dbo.assets
                            SET lifecycle_state = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(state, assetId)
                            .update();

                    String eventType = "stolen".equals(state) ? "marked_stolen" : "marked_lost";
                    String cleanReport = clean(policeReportNumber);
                    String cleanNote = clean(note);
                    String summary = ("stolen".equals(state) ? "Marked stolen" : "Marked lost")
                            + (cleanReport != null ? " (police report " + cleanReport + ")" : "")
                            + (cleanNote != null ? " · " + cleanNote : "");

                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, school_id, event_type, from_state, to_state,
                                kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, ?, ?, ?, 0, ?, ?)
                            """)
                            .params(assetId, asset.schoolId(), eventType, asset.currentState(), state,
                                    actorUserId, truncate(summary, 400))
                            .update();

                    if (requestMdmDisable) {
                        jdbc.sql("""
                                INSERT INTO dbo.asset_custody_events (
                                    asset_id, school_id, event_type, from_state, to_state,
                                    kiosk_mode, actor_user_id, summary
                                ) VALUES (?, ?, N'mdm_disable_requested', ?, ?, 0, ?, ?)
                                """)
                                .params(assetId, asset.schoolId(), state, state, actorUserId,
                                        "Requested remote disable for " + asset.tag())
                                .update();
                    }

                    // FERPA-minimized webhook payload: ZERO student name, DOB, or address.
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("asset_id", assetId);
                    payload.put("asset_tag", asset.tag());
                    payload.put("serial_number", asset.serial());
                    payload.put("category", asset.category());
                    payload.put("mdm_platform", asset.mdmPlatform());
                    payload.put("mdm_device_id", asset.mdmDeviceId());
                    payload.put("new_state", state);
                    payload.put("recommended_action", requestMdmDisable ? "disable" : "notify");
                    payload.put("school_code", asset.schoolCode());
                    payload.put("police_report_on_file", cleanReport != null);
                    payload.put("occurred_at", clock.instant().toString());
                    return payload;
                }));

        if (webhookService != null && webhookPayload != null) {
            webhookService.enqueueEvent(ds, "asset.marked_lost_or_stolen", webhookPayload);
        }
    }

    public void recoverAsset(DataSource ds, long actorUserId, long assetId, String conditionGrade, String note) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireDeskAccess(ds, actorUserId);
        if (!desk.canMdmDeviceActions() && !desk.canManageCatalog()) {
            throw new SecurityException("Not authorized to recover lost or stolen assets.");
        }
        String cond = cleanLower(conditionGrade);
        if (cond == null || !VALID_CONDITION_GRADES.contains(cond)) {
            cond = "good";
        }
        final String finalCond = cond;

        locks.withTransactionLock(ds, "asset:" + assetId, LOCK_SECONDS, jdbc ->
                runAuditedOnJdbc(ds, actorUserId, () -> {
                    record Row(long schoolId, String state, String tag) {}
                    Row asset = jdbc.sql("SELECT current_school_id, lifecycle_state, asset_tag FROM dbo.assets WHERE id = ?")
                            .param(assetId)
                            .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3)))
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException("Asset not found."));
                    if (!desk.allowsSchool(asset.schoolId())) {
                        throw new SecurityException("Not authorized for this asset's school.");
                    }
                    jdbc.sql("""
                            UPDATE dbo.assets
                            SET lifecycle_state = N'in_stock', condition_grade = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(finalCond, assetId)
                            .update();
                    jdbc.sql("""
                            UPDATE dbo.asset_assignments
                            SET returned_at = SYSUTCDATETIME(),
                                returned_by_user_id = ?,
                                return_condition = ?,
                                clearance_status = CASE
                                    WHEN clearance_status IN (N'withdrawn_unreturned', N'transfer_return_needed')
                                    THEN N'cleared'
                                    ELSE clearance_status
                                END,
                                updated_at = SYSUTCDATETIME()
                            WHERE asset_id = ? AND returned_at IS NULL
                            """)
                            .params(actorUserId, finalCond, assetId)
                            .update();
                    String cleanNote = clean(note);
                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, school_id, event_type, from_state, to_state, condition_grade,
                                kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, N'recovered', ?, N'in_stock', ?, 0, ?, ?)
                            """)
                            .params(assetId, asset.schoolId(), asset.state(), finalCond, actorUserId,
                                    truncate("Recovered " + asset.tag() + (cleanNote != null ? " · " + cleanNote : ""), 400))
                            .update();
                    return null;
                }));
    }

    // ---- Collection Sessions ----------------------------------------------------------------------------

    public List<CollectionSessionView> listSessions(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireDeskAccess(ds, actorUserId);
        if (schoolId != null && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized for the selected school.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (50)
                    cs.id, cs.school_id, sc.name AS school_name, cs.school_year_id,
                    cs.session_kind, cs.title, cs.started_at, cs.closed_at
                FROM dbo.asset_collection_sessions AS cs
                JOIN dbo.schools AS sc ON sc.id = cs.school_id
                WHERE 1 = 1
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        if (schoolId != null) {
            sql.append(" AND cs.school_id = :schoolId");
            params.put("schoolId", schoolId);
        } else if (!desk.districtWide()) {
            sql.append(" AND cs.school_id IN (:scopeSchools)");
            params.put("scopeSchools", desk.schoolIds().isEmpty() ? List.of(-1L) : List.copyOf(desk.schoolIds()));
        }
        sql.append(" ORDER BY cs.started_at DESC, cs.id DESC");

        return bindParams(jdbc, sql.toString(), params)
                .query((rs, n) -> {
                    Timestamp started = rs.getTimestamp("started_at");
                    Timestamp closed = rs.getTimestamp("closed_at");
                    return new CollectionSessionView(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getLong("school_year_id"),
                            rs.getString("session_kind"),
                            rs.getString("title"),
                            started == null ? null : started.toInstant(),
                            closed == null ? null : closed.toInstant());
                })
                .list();
    }

    public long createSession(DataSource ds, long actorUserId, CreateSessionRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);
        if (!desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized for the selected school.");
        }
        String kind = cleanLower(req.sessionKind());
        if (!VALID_SESSION_KINDS.contains(kind)) {
            throw new IllegalArgumentException("Invalid session kind.");
        }
        String title = clean(req.title());
        if (title == null) {
            throw new IllegalArgumentException("Session title is required.");
        }

        return runAudited(ds, actorUserId, jdbc -> {
            long syId = requireCurrentSchoolYearId(jdbc);
            return jdbc.sql("""
                    INSERT INTO dbo.asset_collection_sessions (
                        school_id, school_year_id, session_kind, title, created_by_user_id
                    ) VALUES (?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(req.schoolId(), syId, kind, title, actorUserId)
                    .query(Long.class)
                    .single();
        });
    }

    // ---- Student Record Assets Pivot (/students/{id}/assets) --------------------------------------------

    public StudentAssetsTabView loadStudentAssetsTab(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentAccess stAccess = access.studentTabAccessFor(ds, actorUserId, studentId);
        if (!stAccess.moduleEnabled() || !stAccess.canViewStudentAssets()) {
            throw new SecurityException("Not authorized to view this student's equipment record.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock.withZone(districtZone));
        record YearInfo(long id, String name) {}
        YearInfo year = jdbc.sql("SELECT TOP (1) id, name FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query((rs, n) -> new YearInfo(rs.getLong("id"), rs.getString("name")))
                .optional()
                .orElse(new YearInfo(-1L, "Current year"));

        List<ActiveAssignmentSummary> assigned = loadActiveAssignmentsForStudent(jdbc, studentId, today);
        List<StudentRepairSummary> repairs = loadStudentRepairsParentSafe(jdbc, studentId);
        List<DamageAssessmentView> assessments = loadStudentAssessments(jdbc, studentId);
        AgreementStatusView agreement = year.id() > 0 ? loadAgreementForStudent(jdbc, studentId, year.id()).orElse(null) : null;
        List<CustodyEventView> history = loadCustodyHistoryForStudent(jdbc, studentId, 50);

        StudentHeaderAssetAlert alert = computeHeaderAlert(assigned);
        return new StudentAssetsTabView(studentId, year.name(), assigned, repairs, assessments, agreement, history, alert);
    }

    // ---- Read-Only Parent Portal Summary (FERPA Age-18 Aware!) ------------------------------------------

    /**
     * Loads the read-only Parent &amp; Student Portal {@code Devices & Equipment} card, gated strictly behind
     * {@link PortalAccessService#authorizeStudentAccess(DataSource, long, long)} so guardians of adult (18+)
     * students without an active {@code dbo.student_ferpa_waivers} record are blocked with
     * {@code AGE_18_CONSENT_REQUIRED}. Never exposes internal technician diagnosis or resolution notes.
     */
    public ParentPortalDevicesSummary loadParentPortalDevicesSummary(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return new ParentPortalDevicesSummary(false, false, "MODULE_DISABLED", studentId, List.of(), List.of(), null);
        }
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            return new ParentPortalDevicesSummary(
                    true, false, decision.status().name(), studentId, List.of(), List.of(), null);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock.withZone(districtZone));
        List<ActiveAssignmentSummary> assigned = loadActiveAssignmentsForStudent(jdbc, studentId, today);
        List<DamageAssessmentView> assessments = loadStudentAssessments(jdbc, studentId);
        long syId = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElse(-1L);
        AgreementStatusView agreement = syId > 0 ? loadAgreementForStudent(jdbc, studentId, syId).orElse(null) : null;

        return new ParentPortalDevicesSummary(
                true, true, decision.status().name(), studentId, assigned, assessments, agreement);
    }

    // ---- Shared internal query helpers ------------------------------------------------------------------

    static List<ActiveAssignmentSummary> loadActiveAssignmentsForStudent(
            JdbcClient jdbc, long studentId, LocalDate today) {
        return jdbc.sql("""
                SELECT aa.id AS assignment_id, aa.asset_id, a.asset_tag, a.serial_number, a.category,
                       am.manufacturer, am.model_name, am.default_replacement_cost_cents,
                       aa.student_id, st.first_name, st.last_name, st.preferred_first_name, st.sis_id, st.grade_level,
                       aa.school_id, sc.name AS school_name, aa.assignment_kind, aa.checked_out_at,
                       aa.due_on, aa.charger_issued, aa.case_issued, aa.clearance_status, aa.clearance_flagged_at
                FROM dbo.asset_assignments AS aa
                JOIN dbo.assets AS a ON a.id = aa.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                JOIN dbo.schools AS sc ON sc.id = aa.school_id
                LEFT JOIN dbo.students AS st ON st.id = aa.student_id
                WHERE aa.student_id = ?
                  AND aa.returned_at IS NULL
                ORDER BY aa.checked_out_at DESC, aa.id DESC
                """)
                .param(studentId)
                .query((rs, n) -> mapActiveAssignment(rs, today))
                .list();
    }

    static Optional<ActiveAssignmentSummary> loadActiveAssignmentForAsset(
            JdbcClient jdbc, long assetId, LocalDate today) {
        return jdbc.sql("""
                SELECT aa.id AS assignment_id, aa.asset_id, a.asset_tag, a.serial_number, a.category,
                       am.manufacturer, am.model_name, am.default_replacement_cost_cents,
                       aa.student_id, st.first_name, st.last_name, st.preferred_first_name, st.sis_id, st.grade_level,
                       aa.school_id, sc.name AS school_name, aa.assignment_kind, aa.checked_out_at,
                       aa.due_on, aa.charger_issued, aa.case_issued, aa.clearance_status, aa.clearance_flagged_at
                FROM dbo.asset_assignments AS aa
                JOIN dbo.assets AS a ON a.id = aa.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                JOIN dbo.schools AS sc ON sc.id = aa.school_id
                LEFT JOIN dbo.students AS st ON st.id = aa.student_id
                WHERE aa.asset_id = ?
                  AND aa.returned_at IS NULL
                """)
                .param(assetId)
                .query((rs, n) -> mapActiveAssignment(rs, today))
                .optional();
    }

    static ActiveAssignmentSummary mapActiveAssignment(ResultSet rs, LocalDate today) throws SQLException {
        long stId = rs.getLong("student_id");
        boolean stNull = rs.wasNull();
        Timestamp outTs = rs.getTimestamp("checked_out_at");
        Date dueDate = rs.getDate("due_on");
        LocalDate due = dueDate == null ? null : dueDate.toLocalDate();
        Timestamp flagTs = rs.getTimestamp("clearance_flagged_at");
        String mfg = rs.getString("manufacturer");
        String mName = rs.getString("model_name");
        String modelDisplay = (mfg != null && !mfg.isBlank()
                && !mName.toLowerCase(Locale.ROOT).startsWith(mfg.toLowerCase(Locale.ROOT)))
                ? mfg + " " + mName
                : mName;
        String stuName = null;
        if (!stNull) {
            String pref = rs.getString("preferred_first_name");
            String first = (pref != null && !pref.isBlank()) ? pref : rs.getString("first_name");
            stuName = first + " " + rs.getString("last_name");
        }
        String kind = rs.getString("assignment_kind");
        boolean overdue = due != null
                && due.isBefore(today)
                && ("daily_loaner".equals(kind) || "repair_swap_loaner".equals(kind));
        return new ActiveAssignmentSummary(
                rs.getLong("assignment_id"),
                rs.getLong("asset_id"),
                rs.getString("asset_tag"),
                rs.getString("serial_number"),
                rs.getString("category"),
                modelDisplay,
                stNull ? null : stId,
                stuName,
                stNull ? null : rs.getString("sis_id"),
                stNull ? null : rs.getString("grade_level"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                kind,
                outTs == null ? null : outTs.toInstant(),
                due,
                rs.getBoolean("charger_issued"),
                rs.getBoolean("case_issued"),
                rs.getString("clearance_status"),
                flagTs == null ? null : flagTs.toInstant(),
                rs.getInt("default_replacement_cost_cents"),
                overdue);
    }

    static StudentHeaderAssetAlert computeHeaderAlert(List<ActiveAssignmentSummary> assigned) {
        long unreturnedExit = assigned.stream()
                .filter(a -> "withdrawn_unreturned".equals(a.clearanceStatus())
                        || "transfer_return_needed".equals(a.clearanceStatus()))
                .count();
        if (unreturnedExit > 0) {
            String label = unreturnedExit == 1 ? "1 unreturned device" : unreturnedExit + " unreturned devices";
            return new StudentHeaderAssetAlert(label, "alert");
        }
        boolean overdueLoaner = assigned.stream().anyMatch(ActiveAssignmentSummary::overdueLoaner);
        if (overdueLoaner) {
            return new StudentHeaderAssetAlert("Loaner overdue", "warn");
        }
        return null;
    }

    private static List<AssetModelView> listModelsInternal(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT id, category, manufacturer, model_name, model_number, isbn_13, subject_area,
                       is_serialized, default_replacement_cost_cents, default_charger_cost_cents,
                       default_warranty_months, active
                FROM dbo.asset_models
                WHERE active = 1
                ORDER BY category, manufacturer, model_name
                """)
                .query((rs, n) -> {
                    int wm = rs.getInt("default_warranty_months");
                    boolean wmNull = rs.wasNull();
                    return new AssetModelView(
                            rs.getLong("id"),
                            rs.getString("category"),
                            rs.getString("manufacturer"),
                            rs.getString("model_name"),
                            rs.getString("model_number"),
                            rs.getString("isbn_13"),
                            rs.getString("subject_area"),
                            rs.getBoolean("is_serialized"),
                            rs.getInt("default_replacement_cost_cents"),
                            rs.getInt("default_charger_cost_cents"),
                            wmNull ? null : wm,
                            rs.getBoolean("active"));
                })
                .list();
    }

    private static List<CustodyEventView> loadCustodyHistoryForAsset(JdbcClient jdbc, long assetId, int limit) {
        return jdbc.sql("""
                SELECT TOP (?)
                    ce.id, ce.asset_id, a.asset_tag, ce.event_type, ce.from_state, ce.to_state,
                    ce.condition_grade, ce.kiosk_mode, ce.actor_user_id, u.display_name AS actor_name,
                    ce.occurred_at, ce.summary
                FROM dbo.asset_custody_events AS ce
                JOIN dbo.assets AS a ON a.id = ce.asset_id
                LEFT JOIN dbo.users AS u ON u.id = ce.actor_user_id
                WHERE ce.asset_id = ?
                ORDER BY ce.occurred_at DESC, ce.id DESC
                """)
                .params(limit, assetId)
                .query(AssetInventoryService::mapCustodyEvent)
                .list();
    }

    private static List<CustodyEventView> loadCustodyHistoryForStudent(JdbcClient jdbc, long studentId, int limit) {
        return jdbc.sql("""
                SELECT TOP (?)
                    ce.id, ce.asset_id, a.asset_tag, ce.event_type, ce.from_state, ce.to_state,
                    ce.condition_grade, ce.kiosk_mode, ce.actor_user_id, u.display_name AS actor_name,
                    ce.occurred_at, ce.summary
                FROM dbo.asset_custody_events AS ce
                JOIN dbo.assets AS a ON a.id = ce.asset_id
                LEFT JOIN dbo.users AS u ON u.id = ce.actor_user_id
                WHERE ce.student_id = ?
                ORDER BY ce.occurred_at DESC, ce.id DESC
                """)
                .params(limit, studentId)
                .query(AssetInventoryService::mapCustodyEvent)
                .list();
    }

    private static CustodyEventView mapCustodyEvent(ResultSet rs, int rowNum) throws SQLException {
        long actorId = rs.getLong("actor_user_id");
        boolean actorNull = rs.wasNull();
        Timestamp ts = rs.getTimestamp("occurred_at");
        return new CustodyEventView(
                rs.getLong("id"),
                rs.getLong("asset_id"),
                rs.getString("asset_tag"),
                rs.getString("event_type"),
                rs.getString("from_state"),
                rs.getString("to_state"),
                rs.getString("condition_grade"),
                rs.getBoolean("kiosk_mode"),
                actorNull ? null : actorId,
                rs.getString("actor_name"),
                ts == null ? null : ts.toInstant(),
                rs.getString("summary"));
    }

    private static List<StudentRepairSummary> loadStudentRepairsParentSafe(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT rt.id, rt.ticket_number, a.asset_tag, am.manufacturer, am.model_name,
                       rt.damage_code, rt.status, sw.asset_tag AS swap_tag, rt.reported_at
                FROM dbo.asset_repair_tickets AS rt
                JOIN dbo.assets AS a ON a.id = rt.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                LEFT JOIN dbo.assets AS sw ON sw.id = rt.swap_loaner_asset_id
                WHERE rt.student_id = ?
                ORDER BY rt.reported_at DESC, rt.id DESC
                """)
                .param(studentId)
                .query((rs, n) -> {
                    String mfg = rs.getString("manufacturer");
                    String mName = rs.getString("model_name");
                    String modelDisplay = (mfg != null && !mfg.isBlank()
                            && !mName.toLowerCase(Locale.ROOT).startsWith(mfg.toLowerCase(Locale.ROOT)))
                            ? mfg + " " + mName
                            : mName;
                    Timestamp ts = rs.getTimestamp("reported_at");
                    return new StudentRepairSummary(
                            rs.getLong("id"),
                            rs.getString("ticket_number"),
                            rs.getString("asset_tag"),
                            modelDisplay,
                            rs.getString("damage_code"),
                            rs.getString("status"),
                            rs.getString("swap_tag"),
                            ts == null ? null : ts.toInstant());
                })
                .list();
    }

    private static List<DamageAssessmentView> loadStudentAssessments(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT da.id, da.repair_ticket_id, da.assignment_id, da.asset_id,
                       a.asset_tag, am.manufacturer, am.model_name, da.student_id,
                       da.assessment_reason, da.coverage_type, da.adp_incident_number,
                       da.assessed_amount_cents, da.waived_amount_cents, da.billable_amount_cents,
                       da.fee_sync_status, da.external_fee_charge_id, da.created_at
                FROM dbo.asset_damage_assessments AS da
                JOIN dbo.assets AS a ON a.id = da.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                WHERE da.student_id = ?
                ORDER BY da.created_at DESC, da.id DESC
                """)
                .param(studentId)
                .query((rs, n) -> {
                    long rtId = rs.getLong("repair_ticket_id");
                    boolean rtNull = rs.wasNull();
                    long asgnId = rs.getLong("assignment_id");
                    boolean asgnNull = rs.wasNull();
                    int adpInc = rs.getInt("adp_incident_number");
                    boolean adpNull = rs.wasNull();
                    long extId = rs.getLong("external_fee_charge_id");
                    boolean extNull = rs.wasNull();
                    Timestamp ts = rs.getTimestamp("created_at");
                    String mfg = rs.getString("manufacturer");
                    String mName = rs.getString("model_name");
                    String modelDisplay = (mfg != null && !mfg.isBlank()
                            && !mName.toLowerCase(Locale.ROOT).startsWith(mfg.toLowerCase(Locale.ROOT)))
                            ? mfg + " " + mName
                            : mName;
                    return new DamageAssessmentView(
                            rs.getLong("id"),
                            rtNull ? null : rtId,
                            asgnNull ? null : asgnId,
                            rs.getLong("asset_id"),
                            rs.getString("asset_tag"),
                            modelDisplay,
                            rs.getLong("student_id"),
                            rs.getString("assessment_reason"),
                            rs.getString("coverage_type"),
                            adpNull ? null : adpInc,
                            rs.getInt("assessed_amount_cents"),
                            rs.getInt("waived_amount_cents"),
                            rs.getInt("billable_amount_cents"),
                            rs.getString("fee_sync_status"),
                            extNull ? null : extId,
                            ts == null ? null : ts.toInstant());
                })
                .list();
    }

    private static Optional<AgreementStatusView> loadAgreementForStudent(
            JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                SELECT agreement_version, aup_status, adp_enrolled, adp_fee_cents, signed_at
                FROM dbo.asset_agreements
                WHERE student_id = ? AND school_year_id = ?
                """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp("signed_at");
                    return new AgreementStatusView(
                            rs.getString("agreement_version"),
                            rs.getString("aup_status"),
                            rs.getBoolean("adp_enrolled"),
                            rs.getInt("adp_fee_cents"),
                            ts == null ? null : ts.toInstant());
                })
                .optional();
    }

    private long findOrCreateModel(
            DataSource ds, long actorUserId, String category, String manufacturer,
            String modelName, String isbn, int replCents, int chgCents) {
        JdbcClient jdbc = JdbcClient.create(ds);
        if (isbn != null) {
            Optional<Long> byIsbn = jdbc.sql("SELECT id FROM dbo.asset_models WHERE isbn_13 = ?")
                    .param(isbn)
                    .query(Long.class)
                    .optional();
            if (byIsbn.isPresent()) {
                return byIsbn.get();
            }
        }
        Optional<Long> byName = jdbc.sql("""
                SELECT TOP (1) id FROM dbo.asset_models
                WHERE category = ? AND model_name = ?
                  AND ((manufacturer IS NULL AND ? IS NULL) OR manufacturer = ?)
                """)
                .params(category, modelName, nullableText(manufacturer), nullableText(manufacturer))
                .query(Long.class)
                .optional();
        if (byName.isPresent()) {
            return byName.get();
        }
        return createModel(ds, actorUserId, new CreateModelRequest(
                category, manufacturer, modelName, null, isbn, null, true, replCents, chgCents, null));
    }

    private static long requireCurrentSchoolYearId(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No current school year is configured."));
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, java.util.function.Function<JdbcClient, T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(JdbcClient.create(ds)));
        } catch (SQLException e) {
            throw new IllegalStateException("Audited database operation failed.", e);
        }
    }

    private static <T> T runAuditedOnJdbc(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited transactional operation failed.", e);
        }
    }

    private static JdbcClient.StatementSpec bindParams(JdbcClient jdbc, String sql, Map<String, Object> params) {
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        for (Map.Entry<String, Object> e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        return spec;
    }

    private static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String cleanLower(String value) {
        String c = clean(value);
        return c == null ? null : c.toLowerCase(Locale.ROOT);
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableDate(LocalDate value) {
        return value == null ? new SqlParameterValue(Types.DATE, null) : Date.valueOf(value);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max);
    }

    private static String csvCol(String[] cols, Map<String, Integer> headers, String key) {
        Integer idx = headers.get(key);
        if (idx == null || idx >= cols.length) {
            return null;
        }
        return clean(cols[idx]);
    }

    private static int parseDollarsToCents(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        String cleaned = raw.replace("$", "").replace(",", "").trim();
        BigDecimal bd = new BigDecimal(cleaned);
        if (bd.signum() < 0) {
            throw new IllegalArgumentException("Monetary amount cannot be negative.");
        }
        return bd.movePointRight(2).intValueExact();
    }

    private static String[] splitCsvLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(ch);
                }
            } else {
                if (ch == '"') {
                    inQuotes = true;
                } else if (ch == ',') {
                    out.add(cur.toString());
                    cur.setLength(0);
                } else {
                    cur.append(ch);
                }
            }
        }
        out.add(cur.toString());
        return out.toArray(String[]::new);
    }
}
