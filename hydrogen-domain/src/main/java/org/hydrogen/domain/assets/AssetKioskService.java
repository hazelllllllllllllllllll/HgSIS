package org.hydrogen.domain.assets;

import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.assets.AssetAccessService.DeskAccess;
import org.hydrogen.domain.assets.AssetFeeBridge.FeeChargeRequest;
import org.hydrogen.domain.assets.AssetFeeBridge.PostedFeeCharge;
import static org.hydrogen.domain.assets.AssetModels.*;
import org.hydrogen.domain.assets.AssetModels.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Sub-2-second Barcode Kiosk engine ({@code /assets/scan}) and damage assessment bridge:
 * <ul>
 *   <li>Scoped minimal-identity borrower lookup safe for {@code reach = 'none'} IT/Media roles;</li>
 *   <li>Single-custody checkout serialized via {@link AppLockService} ({@code asset:<id>}) and backstopped
 *       by {@code ux_asset_assignments_open_asset WHERE returned_at IS NULL};</li>
 *   <li>Device-only June collection with {@code [1]}-{@code [6]} condition hotkeys, automatic repair ticket
 *       opening, missing-charger damage assessment, and automatic withdrawal clearance;</li>
 *   <li>1-transaction atomic Loaner Swap (deadlock-free sorted lock order on primary &amp; loaner assets)
 *       and 1-transaction Swap-Back;</li>
 *   <li>Shelf inventory audit and safe append-only undo.</li>
 * </ul>
 */
public class AssetKioskService {

    private static final int LOCK_SECONDS = 5;

    private final AssetAccessService access;
    private final AppLockService locks;
    private final AssetFeeBridge feeBridge;
    private final Clock clock;
    private final ZoneId districtZone;

    public AssetKioskService(
            AssetAccessService access,
            AppLockService locks,
            AssetFeeBridge feeBridge,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.feeBridge = Objects.requireNonNull(feeBridge, "feeBridge");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    // ---- Scoped Minimal-Identity Borrower Lookup (safe for reach = 'none' roles) -----------------------

    public List<BorrowerLookupResult> lookupBorrower(DataSource ds, long actorUserId, String query) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);
        String q = clean(query);
        if (q == null) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock.withZone(districtZone));
        long syId = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElse(-1L);

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (10)
                    st.id AS student_id, st.sis_id, st.first_name, st.last_name, st.preferred_first_name,
                    st.grade_level, st.school_id, sc.name AS school_name, st.status,
                    COALESCE(agr.aup_status, N'pending') AS agreement_status,
                    ISNULL(agr.adp_enrolled, CAST(0 AS BIT)) AS adp_enrolled,
                    (SELECT COUNT(*) FROM dbo.asset_assignments aa
                     WHERE aa.student_id = st.id AND aa.returned_at IS NULL) AS open_count,
                    (SELECT COUNT(*) FROM dbo.asset_assignments aa
                     WHERE aa.student_id = st.id AND aa.returned_at IS NULL
                       AND aa.assignment_kind IN (N'daily_loaner', N'repair_swap_loaner')
                       AND aa.due_on IS NOT NULL AND aa.due_on < :today) AS overdue_count,
                    (SELECT COUNT(*) FROM dbo.asset_assignments aa
                     WHERE aa.student_id = st.id AND aa.returned_at IS NULL
                       AND aa.clearance_status IN (N'withdrawn_unreturned', N'transfer_return_needed')) AS flagged_count
                FROM dbo.students AS st
                JOIN dbo.schools AS sc ON sc.id = st.school_id
                LEFT JOIN dbo.asset_agreements AS agr
                    ON agr.student_id = st.id AND agr.school_year_id = :syId
                WHERE (
                    st.sis_id = :exact
                    OR st.state_student_id = :exact
                    OR st.sis_id LIKE :prefix
                    OR st.last_name LIKE :like
                    OR st.first_name LIKE :like
                )
                """);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("today", Date.valueOf(today));
        params.put("syId", syId);
        params.put("exact", q);
        params.put("prefix", q + "%");
        params.put("like", "%" + q + "%");

        if (!desk.districtWide()) {
            sql.append(" AND st.school_id IN (:scopeSchools)");
            params.put("scopeSchools", desk.schoolIds().isEmpty() ? List.of(-1L) : List.copyOf(desk.schoolIds()));
        }
        sql.append(" ORDER BY CASE WHEN st.sis_id = :exact THEN 0 WHEN st.state_student_id = :exact THEN 1 ELSE 2 END, st.last_name, st.first_name");

        return bindParams(jdbc, sql.toString(), params)
                .query((rs, n) -> new BorrowerLookupResult(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("status"),
                        rs.getString("agreement_status"),
                        rs.getBoolean("adp_enrolled"),
                        rs.getInt("open_count"),
                        rs.getInt("overdue_count"),
                        rs.getInt("flagged_count")))
                .list();
    }

    // ---- 1. Checkout / August Distribution --------------------------------------------------------------

    public KioskActionResult checkout(DataSource ds, long actorUserId, CheckoutRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        long startedNs = System.nanoTime();
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);

        String barcode = clean(req.assetBarcode());
        if (barcode == null) {
            return errorResult("INVALID_BARCODE", "Scan an asset tag or serial number.", "", startedNs);
        }
        String kind = cleanLower(req.assignmentKind());
        if (kind == null) {
            kind = "primary_1to1";
        }
        if (!VALID_ASSIGNMENT_KINDS.contains(kind) || "staff_issue".equals(kind)) {
            return errorResult("INVALID_KIND", "Choose a valid student assignment kind.", "", startedNs);
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        Optional<AssetHeader> assetOpt = findAssetByBarcode(preJdbc, barcode);
        if (assetOpt.isEmpty()) {
            return errorResult("ASSET_NOT_FOUND", "No asset matches " + barcode, "Check the tag or add it in Inventory.", startedNs);
        }
        AssetHeader preAsset = assetOpt.get();
        if (!desk.allowsSchool(preAsset.currentSchoolId())) {
            throw new SecurityException("Not authorized to check out assets from another school.");
        }

        final String finalKind = kind;
        try {
            return locks.withTransactionLock(ds, "asset:" + preAsset.id(), LOCK_SECONDS, jdbc ->
                    runAuditedOnJdbc(ds, actorUserId, () -> {
                        AssetHeader asset = findAssetById(jdbc, preAsset.id()).orElseThrow();
                        StudentDir student = findStudentDir(jdbc, req.studentId())
                                .orElseThrow(() -> new IllegalArgumentException("Student not found."));
                        if (!desk.allowsSchool(student.schoolId())) {
                            throw new SecurityException("Not authorized to check out assets to a student outside your school scope.");
                        }

                        if ("in_repair".equals(asset.lifecycleState())
                                || "retired".equals(asset.lifecycleState())
                                || "lost".equals(asset.lifecycleState())
                                || "stolen".equals(asset.lifecycleState())) {
                            return errorResult("UNAVAILABLE_STATE",
                                    asset.assetTag() + " cannot be checked out (" + stateLabel(asset.lifecycleState()) + ")",
                                    "Return the item to stock before assigning it.", startedNs);
                        }

                        // Check active open assignment under lock.
                        Optional<OpenCustody> existing = findOpenCustody(jdbc, asset.id());
                        if (existing.isPresent()) {
                            OpenCustody cur = existing.get();
                            if (!req.forceReassign()) {
                                return new KioskActionResult(
                                        false, "ALREADY_CHECKED_OUT",
                                        asset.assetTag() + " is checked out to another student",
                                        "Currently held by " + cur.holderName() + ". Use Check in and reassign to transfer custody.",
                                        elapsedMs(startedNs),
                                        asset.id(), asset.assetTag(), asset.serialNumber(), asset.modelDisplay(),
                                        cur.assignmentId(), cur.studentId(), cur.holderName(),
                                        null, null, null, null, false, false, true, cur.holderName());
                            }
                            // Explicit Check-In & Re-Assign in the same locked transaction.
                            jdbc.sql("""
                                    UPDATE dbo.asset_assignments
                                    SET returned_at = SYSUTCDATETIME(),
                                        returned_by_user_id = ?,
                                        return_condition = N'good',
                                        clearance_status = CASE
                                            WHEN clearance_status IN (N'withdrawn_unreturned', N'transfer_return_needed')
                                            THEN N'cleared'
                                            ELSE clearance_status
                                        END,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(actorUserId, cur.assignmentId())
                                    .update();
                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, student_id, school_id, event_type,
                                        from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, ?, ?, N'returned', ?, N'in_stock', N'good', 1, ?, ?)
                                    """)
                                    .params(asset.id(), cur.assignmentId(), nullableLong(cur.studentId()),
                                            asset.currentSchoolId(), asset.lifecycleState(), actorUserId,
                                            "Checked in during reassignment from " + cur.holderName())
                                    .update();
                        }

                        long syId = requireCurrentSchoolYearId(jdbc);
                        LocalDate today = LocalDate.now(clock.withZone(districtZone));
                        LocalDate effectiveDue = req.dueOn();
                        if (effectiveDue == null && "daily_loaner".equals(finalKind)) {
                            int loanerDays = jdbc.sql("SELECT default_loaner_days FROM dbo.asset_district_settings WHERE id = 1")
                                    .query(Integer.class)
                                    .optional()
                                    .orElse(1);
                            effectiveDue = today.plusDays(Math.max(1, loanerDays) - 1L);
                        }

                        long assignmentId = jdbc.sql("""
                                INSERT INTO dbo.asset_assignments (
                                    asset_id, student_id, staff_user_id, school_id, school_year_id,
                                    assignment_kind, collection_session_id, checked_out_by_user_id,
                                    due_on, charger_issued, case_issued, clearance_status, notes
                                ) VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, N'none', ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                """)
                                .params(
                                        asset.id(),
                                        student.id(),
                                        student.schoolId(),
                                        syId,
                                        finalKind,
                                        nullableLong(req.sessionId()),
                                        actorUserId,
                                        nullableDate(effectiveDue),
                                        req.chargerIssued(),
                                        req.caseIssued(),
                                        nullableText(clean(req.notes())))
                                .query(Long.class)
                                .single();

                        String nextState = ("daily_loaner".equals(finalKind) || "repair_swap_loaner".equals(finalKind))
                                ? "loaner"
                                : "checked_out";
                        jdbc.sql("""
                                UPDATE dbo.assets
                                SET lifecycle_state = ?, current_school_id = ?, updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                                .params(nextState, student.schoolId(), asset.id())
                                .update();

                        String summary = "Checked out to " + student.displayName()
                                + (req.chargerIssued() ? " · +charger" : "")
                                + (req.caseIssued() ? " · +case" : "");
                        jdbc.sql("""
                                INSERT INTO dbo.asset_custody_events (
                                    asset_id, assignment_id, student_id, school_id, event_type,
                                    from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                ) VALUES (?, ?, ?, ?, N'checked_out', ?, ?, ?, 1, ?, ?)
                                """)
                                .params(asset.id(), assignmentId, student.id(), student.schoolId(),
                                        asset.lifecycleState(), nextState, asset.conditionGrade(),
                                        actorUserId, truncate(summary, 400))
                                .update();

                        long ms = elapsedMs(startedNs);
                        String detail = asset.modelDisplay()
                                + (asset.serialNumber() != null ? " · SN " + asset.serialNumber() : "");
                        return new KioskActionResult(
                                true, "CHECKED_OUT",
                                "Checked out · " + asset.assetTag() + " to " + student.displayName(),
                                detail, ms,
                                asset.id(), asset.assetTag(), asset.serialNumber(), asset.modelDisplay(),
                                assignmentId, student.id(), student.displayName(),
                                null, null, null, null, false, false, false, null);
                    }));
        } catch (DataIntegrityViolationException e) {
            return errorResult("CONFLICT", preAsset.assetTag() + " is already assigned.",
                    "Another station checked out this asset simultaneously.", startedNs);
        }
    }

    // ---- 2. Return / Bulk June Collection with [1]-[6] Condition Hotkeys -------------------------------

    public KioskActionResult collectReturn(DataSource ds, long actorUserId, CollectionReturnRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        long startedNs = System.nanoTime();
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);

        String barcode = clean(req.assetBarcode());
        if (barcode == null) {
            return errorResult("INVALID_BARCODE", "Scan an asset tag or serial number.", "", startedNs);
        }
        int hotkey = req.conditionHotkey() < 1 || req.conditionHotkey() > 6 ? 1 : req.conditionHotkey();

        JdbcClient preJdbc = JdbcClient.create(ds);
        Optional<AssetHeader> assetOpt = findAssetByBarcode(preJdbc, barcode);
        if (assetOpt.isEmpty()) {
            return errorResult("ASSET_NOT_FOUND", "No asset matches " + barcode, "Verify the barcode label.", startedNs);
        }
        AssetHeader preAsset = assetOpt.get();
        if (!desk.allowsSchool(preAsset.currentSchoolId())) {
            throw new SecurityException("Not authorized to collect assets for another school.");
        }

        return locks.withTransactionLock(ds, "asset:" + preAsset.id(), LOCK_SECONDS, jdbc ->
                runAuditedOnJdbc(ds, actorUserId, () -> {
                    AssetHeader asset = findAssetById(jdbc, preAsset.id()).orElseThrow();
                    Optional<OpenCustody> openOpt = findOpenCustody(jdbc, asset.id());
                    if (openOpt.isEmpty()) {
                        return errorResult("NOT_CHECKED_OUT",
                                asset.assetTag() + " is not currently checked out",
                                "Current state: " + stateLabel(asset.lifecycleState()), startedNs);
                    }
                    OpenCustody open = openOpt.get();
                    boolean wasFlagged = "withdrawn_unreturned".equals(open.clearanceStatus())
                            || "transfer_return_needed".equals(open.clearanceStatus());

                    boolean opensRepair = hotkey >= 3 && hotkey <= 6;
                    boolean missingCharger = hotkey == 2;
                    String returnCondition = opensRepair ? "damaged" : (missingCharger ? "fair" : "good");
                    String nextState = opensRepair ? "in_repair" : "in_stock";
                    boolean chargerReturned = !missingCharger && req.chargerReturned();

                    jdbc.sql("""
                            UPDATE dbo.asset_assignments
                            SET returned_at = SYSUTCDATETIME(),
                                returned_by_user_id = ?,
                                return_condition = ?,
                                charger_returned = ?,
                                case_returned = ?,
                                clearance_status = CASE
                                    WHEN clearance_status IN (N'withdrawn_unreturned', N'transfer_return_needed')
                                    THEN N'cleared'
                                    ELSE clearance_status
                                END,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(actorUserId, returnCondition, chargerReturned, req.caseReturned(), open.assignmentId())
                            .update();

                    jdbc.sql("""
                            UPDATE dbo.assets
                            SET lifecycle_state = ?, condition_grade = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(nextState, returnCondition, asset.id())
                            .update();

                    String cleanNote = clean(req.notes());
                    String returnSummary = switch (hotkey) {
                        case 2 -> "Returned · missing charger";
                        case 3 -> "Returned · cracked screen";
                        case 4 -> "Returned · missing keys";
                        case 5 -> "Returned · liquid damage";
                        case 6 -> "Returned · held for inspection";
                        default -> "Returned in good condition";
                    } + (wasFlagged ? " · withdrawal cleared" : "")
                      + (cleanNote != null ? " · " + cleanNote : "");

                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, assignment_id, student_id, school_id, event_type,
                                from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, ?, ?, N'returned', ?, ?, ?, 1, ?, ?)
                            """)
                            .params(asset.id(), open.assignmentId(), nullableLong(open.studentId()),
                                    asset.currentSchoolId(), asset.lifecycleState(), nextState,
                                    returnCondition, actorUserId, truncate(returnSummary, 400))
                            .update();

                    Long ticketId = null;
                    String ticketNumber = null;

                    if (missingCharger && open.studentId() != null) {
                        int chargerCents = Math.max(0, asset.defaultChargerCostCents());
                        long syId = requireCurrentSchoolYearId(jdbc);
                        createAssessmentLocked(ds, jdbc, actorUserId, asset.currentSchoolId(), syId,
                                null, open.assignmentId(), asset.id(), open.studentId(),
                                "missing_charger", "billable_repair", null, chargerCents, 0,
                                "Missing charger recorded during kiosk collection.");
                    } else if (opensRepair) {
                        String damageCode = switch (hotkey) {
                            case 3 -> "cracked_screen";
                            case 4 -> "missing_keys";
                            case 5 -> "water_damage";
                            default -> "other";
                        };
                        String severity = (hotkey == 5) ? "major" : "moderate";
                        ticketNumber = nextTicketNumber(jdbc);
                        ticketId = jdbc.sql("""
                                INSERT INTO dbo.asset_repair_tickets (
                                    ticket_number, asset_id, assignment_id, student_id, school_id,
                                    damage_code, severity, status, reported_by_user_id, diagnosis_notes
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, N'open', ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                """)
                                .params(ticketNumber, asset.id(), open.assignmentId(),
                                        nullableLong(open.studentId()), asset.currentSchoolId(),
                                        damageCode, severity, actorUserId, nullableText(cleanNote))
                                .query(Long.class)
                                .single();

                        jdbc.sql("""
                                INSERT INTO dbo.asset_custody_events (
                                    asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                    from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                ) VALUES (?, ?, ?, ?, ?, N'repair_opened', N'in_repair', N'in_repair', N'damaged', 1, ?, ?)
                                """)
                                .params(asset.id(), open.assignmentId(), ticketId,
                                        nullableLong(open.studentId()), asset.currentSchoolId(),
                                        actorUserId, "Opened repair ticket " + ticketNumber + " (" + damageCodeLabel(damageCode) + ")")
                                .update();
                    }

                    long ms = elapsedMs(startedNs);
                    String headline;
                    String detail;
                    if (wasFlagged) {
                        headline = "Withdrawal equipment cleared · " + asset.assetTag();
                        detail = open.holderName() + " · " + asset.modelDisplay();
                    } else if (missingCharger) {
                        headline = "Returned · missing charger · " + asset.assetTag();
                        detail = "Damage noted for review (" + formatCents(asset.defaultChargerCostCents()) + ")";
                    } else if (opensRepair) {
                        headline = "Returned to repair · " + asset.assetTag() + " (" + ticketNumber + ")";
                        detail = open.holderName() + " · " + asset.modelDisplay();
                    } else {
                        headline = "Returned · " + asset.assetTag() + " from " + open.holderName();
                        detail = asset.modelDisplay() + " · returned to stock";
                    }

                    return new KioskActionResult(
                            true,
                            opensRepair ? "RETURNED_TO_REPAIR" : (missingCharger ? "RETURNED_MISSING_CHARGER" : "RETURNED"),
                            headline, detail, ms,
                            asset.id(), asset.assetTag(), asset.serialNumber(), asset.modelDisplay(),
                            open.assignmentId(), open.studentId(), open.holderName(),
                            ticketId, ticketNumber, null, null,
                            missingCharger || opensRepair, wasFlagged, false, null);
                }));
    }

    // ---- 3. 1-Transaction Atomic Loaner Swap & Swap-Back ------------------------------------------------

    /**
     * Atomically receives a student's damaged primary device, opens a repair ticket, and checks out a pool
     * loaner linked directly to the repair ticket inside a single SQL Server transaction with deadlock-free
     * sorted application locks ({@code asset:<minId>}, then {@code asset:<maxId>}).
     */
    public KioskActionResult loanerSwap(DataSource ds, long actorUserId, LoanerSwapRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        long startedNs = System.nanoTime();
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);

        String brokenCode = clean(req.brokenAssetBarcode());
        String loanerCode = clean(req.loanerAssetBarcode());
        if (brokenCode == null || loanerCode == null) {
            return errorResult("INVALID_BARCODE", "Scan both the broken device and a pool loaner.", "", startedNs);
        }
        String damageCode = cleanLower(req.damageCode());
        if (damageCode == null || !VALID_DAMAGE_CODES.contains(damageCode)) {
            damageCode = "cracked_screen";
        }
        String severity = cleanLower(req.severity());
        if (severity == null || !java.util.Set.of("minor", "moderate", "major", "total_loss").contains(severity)) {
            severity = "moderate";
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        Optional<AssetHeader> brokenOpt = findAssetByBarcode(preJdbc, brokenCode);
        Optional<AssetHeader> loanerOpt = findAssetByBarcode(preJdbc, loanerCode);
        if (brokenOpt.isEmpty()) {
            return errorResult("ASSET_NOT_FOUND", "Broken device not found: " + brokenCode, "", startedNs);
        }
        if (loanerOpt.isEmpty()) {
            return errorResult("LOANER_NOT_FOUND", "Loaner device not found: " + loanerCode, "", startedNs);
        }
        AssetHeader preBroken = brokenOpt.get();
        AssetHeader preLoaner = loanerOpt.get();
        if (preBroken.id() == preLoaner.id()) {
            return errorResult("SAME_ASSET", "Loaner must be a different asset than the broken device.", "", startedNs);
        }
        if (!desk.allowsSchool(preBroken.currentSchoolId()) || !desk.allowsSchool(preLoaner.currentSchoolId())) {
            throw new SecurityException("Not authorized for one or both assets' schools.");
        }

        long firstLockId = Math.min(preBroken.id(), preLoaner.id());
        long secondLockId = Math.max(preBroken.id(), preLoaner.id());
        final String finalDamage = damageCode;
        final String finalSeverity = severity;

        return locks.withTransactionLock(ds, "asset:" + firstLockId, LOCK_SECONDS, outerJdbc ->
                locks.withTransactionLock(ds, "asset:" + secondLockId, LOCK_SECONDS, jdbc ->
                        runAuditedOnJdbc(ds, actorUserId, () -> {
                            AssetHeader broken = findAssetById(jdbc, preBroken.id()).orElseThrow();
                            AssetHeader loaner = findAssetById(jdbc, preLoaner.id()).orElseThrow();

                            Optional<OpenCustody> brokenOpenOpt = findOpenCustody(jdbc, broken.id());
                            if (brokenOpenOpt.isEmpty() || brokenOpenOpt.get().studentId() == null) {
                                return errorResult("NOT_CHECKED_OUT",
                                        broken.assetTag() + " is not currently checked out to a student",
                                        "Scan the student's active device first.", startedNs);
                            }
                            if (!"in_stock".equals(loaner.lifecycleState()) || findOpenCustody(jdbc, loaner.id()).isPresent()) {
                                return errorResult("LOANER_UNAVAILABLE",
                                        loaner.assetTag() + " is not available in stock",
                                        "Scan an available pool loaner.", startedNs);
                            }

                            OpenCustody brokenOpen = brokenOpenOpt.get();
                            long studentId = brokenOpen.studentId();
                            long schoolId = brokenOpen.schoolId();
                            long syId = requireCurrentSchoolYearId(jdbc);
                            LocalDate dueOn = req.loanerDueOn() != null
                                    ? req.loanerDueOn()
                                    : LocalDate.now(clock.withZone(districtZone)).plusDays(14);

                            // 1. Return broken device into in_repair state.
                            jdbc.sql("""
                                    UPDATE dbo.asset_assignments
                                    SET returned_at = SYSUTCDATETIME(),
                                        returned_by_user_id = ?,
                                        return_condition = N'damaged',
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(actorUserId, brokenOpen.assignmentId())
                                    .update();
                            jdbc.sql("""
                                    UPDATE dbo.assets
                                    SET lifecycle_state = N'in_repair', condition_grade = N'damaged', updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .param(broken.id())
                                    .update();

                            // 2. Check out temporary swap loaner to the same student.
                            long loanerAssignId = jdbc.sql("""
                                    INSERT INTO dbo.asset_assignments (
                                        asset_id, student_id, staff_user_id, school_id, school_year_id,
                                        assignment_kind, checked_out_by_user_id, due_on,
                                        charger_issued, case_issued, clearance_status, notes
                                    ) VALUES (?, ?, NULL, ?, ?, N'repair_swap_loaner', ?, ?, 0, 0, N'none', ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                    """)
                                    .params(loaner.id(), studentId, schoolId, syId, actorUserId,
                                            nullableDate(dueOn),
                                            nullableText("Swap loaner for " + broken.assetTag()))
                                    .query(Long.class)
                                    .single();

                            jdbc.sql("""
                                    UPDATE dbo.assets
                                    SET lifecycle_state = N'loaner', current_school_id = ?, updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(schoolId, loaner.id())
                                    .update();

                            // 3. Open repair ticket linked to both the broken assignment and swap loaner assignment.
                            String ticketNumber = nextTicketNumber(jdbc);
                            long ticketId = jdbc.sql("""
                                    INSERT INTO dbo.asset_repair_tickets (
                                        ticket_number, asset_id, assignment_id, student_id, school_id,
                                        damage_code, severity, status, reported_by_user_id,
                                        swap_loaner_asset_id, swap_loaner_assignment_id, diagnosis_notes
                                    ) VALUES (?, ?, ?, ?, ?, ?, ?, N'open', ?, ?, ?, ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                    """)
                                    .params(ticketNumber, broken.id(), brokenOpen.assignmentId(), studentId, schoolId,
                                            finalDamage, finalSeverity, actorUserId, loaner.id(), loanerAssignId,
                                            nullableText(clean(req.notes())))
                                    .query(Long.class)
                                    .single();

                            // 4. Write append-only custody events for BOTH assets inside the same transaction.
                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                        from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, ?, ?, ?, N'loaner_swapped_out', ?, N'in_repair', N'damaged', 1, ?, ?)
                                    """)
                                    .params(broken.id(), brokenOpen.assignmentId(), ticketId, studentId, schoolId,
                                            broken.lifecycleState(), actorUserId,
                                            "Swapped for loaner " + loaner.assetTag() + " · ticket " + ticketNumber)
                                    .update();

                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                        from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, ?, ?, ?, N'loaner_swapped_out', N'in_stock', N'loaner', ?, 1, ?, ?)
                                    """)
                                    .params(loaner.id(), loanerAssignId, ticketId, studentId, schoolId,
                                            loaner.conditionGrade(), actorUserId,
                                            "Issued as swap loaner to " + brokenOpen.holderName() + " · ticket " + ticketNumber)
                                    .update();

                            return new KioskActionResult(
                                    true, "LOANER_SWAPPED",
                                    "Loaner swapped · " + broken.assetTag() + " to repair, " + loaner.assetTag() + " to " + brokenOpen.holderName(),
                                    "Ticket " + ticketNumber + " · " + damageCodeLabel(finalDamage),
                                    elapsedMs(startedNs),
                                    broken.id(), broken.assetTag(), broken.serialNumber(), broken.modelDisplay(),
                                    loanerAssignId, studentId, brokenOpen.holderName(),
                                    ticketId, ticketNumber, loaner.id(), loaner.assetTag(),
                                    true, false, false, null);
                        })));
    }

    /** Atomically returns the temporary swap loaner to stock and re-issues the repaired primary device. */
    public KioskActionResult swapBackLoaner(DataSource ds, long actorUserId, SwapBackRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        long startedNs = System.nanoTime();
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);

        JdbcClient preJdbc = JdbcClient.create(ds);
        record TicketInfo(long id, String number, long primaryAssetId, Long studentId, long schoolId,
                          Long swapLoanerAssetId, Long swapLoanerAssignId, String status) {}
        TicketInfo preTicket = preJdbc.sql("""
                SELECT id, ticket_number, asset_id, student_id, school_id,
                       swap_loaner_asset_id, swap_loaner_assignment_id, status
                FROM dbo.asset_repair_tickets
                WHERE id = ?
                """)
                .param(req.repairTicketId())
                .query((rs, n) -> {
                    long stId = rs.getLong("student_id");
                    boolean stNull = rs.wasNull();
                    long swAsset = rs.getLong("swap_loaner_asset_id");
                    boolean swAssetNull = rs.wasNull();
                    long swAssign = rs.getLong("swap_loaner_assignment_id");
                    boolean swAssignNull = rs.wasNull();
                    return new TicketInfo(
                            rs.getLong("id"), rs.getString("ticket_number"), rs.getLong("asset_id"),
                            stNull ? null : stId, rs.getLong("school_id"),
                            swAssetNull ? null : swAsset, swAssignNull ? null : swAssign,
                            rs.getString("status"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Repair ticket not found."));

        if (!desk.allowsSchool(preTicket.schoolId())) {
            throw new SecurityException("Not authorized for this repair ticket's school.");
        }
        if (preTicket.swapLoanerAssetId() == null || preTicket.studentId() == null) {
            throw new IllegalArgumentException("Repair ticket does not have an active student swap loaner.");
        }

        long firstLockId = Math.min(preTicket.primaryAssetId(), preTicket.swapLoanerAssetId());
        long secondLockId = Math.max(preTicket.primaryAssetId(), preTicket.swapLoanerAssetId());

        return locks.withTransactionLock(ds, "asset:" + firstLockId, LOCK_SECONDS, outerJdbc ->
                locks.withTransactionLock(ds, "asset:" + secondLockId, LOCK_SECONDS, jdbc ->
                        runAuditedOnJdbc(ds, actorUserId, () -> {
                            AssetHeader primary = findAssetById(jdbc, preTicket.primaryAssetId()).orElseThrow();
                            AssetHeader loaner = findAssetById(jdbc, preTicket.swapLoanerAssetId()).orElseThrow();
                            StudentDir student = findStudentDir(jdbc, preTicket.studentId()).orElseThrow();
                            long syId = requireCurrentSchoolYearId(jdbc);

                            // 1. Return swap loaner to stock.
                            jdbc.sql("""
                                    UPDATE dbo.asset_assignments
                                    SET returned_at = SYSUTCDATETIME(),
                                        returned_by_user_id = ?,
                                        return_condition = N'good',
                                        updated_at = SYSUTCDATETIME()
                                    WHERE asset_id = ? AND returned_at IS NULL
                                    """)
                                    .params(actorUserId, loaner.id())
                                    .update();
                            jdbc.sql("""
                                    UPDATE dbo.assets
                                    SET lifecycle_state = N'in_stock', condition_grade = N'good', updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .param(loaner.id())
                                    .update();

                            // 2. Re-issue primary device to the student.
                            long newAssignId = jdbc.sql("""
                                    INSERT INTO dbo.asset_assignments (
                                        asset_id, student_id, staff_user_id, school_id, school_year_id,
                                        assignment_kind, checked_out_by_user_id, charger_issued, case_issued,
                                        clearance_status, notes
                                    ) VALUES (?, ?, NULL, ?, ?, N'primary_1to1', ?, 0, 0, N'none', ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                                    """)
                                    .params(primary.id(), student.id(), student.schoolId(), syId, actorUserId,
                                            "Swapped back after repair " + preTicket.number())
                                    .query(Long.class)
                                    .single();

                            jdbc.sql("""
                                    UPDATE dbo.assets
                                    SET lifecycle_state = N'checked_out', condition_grade = N'good', updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .param(primary.id())
                                    .update();

                            // 3. Close repair ticket.
                            jdbc.sql("""
                                    UPDATE dbo.asset_repair_tickets
                                    SET status = N'closed',
                                        resolution_notes = COALESCE(?, resolution_notes),
                                        closed_at = SYSUTCDATETIME(),
                                        closed_by_user_id = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(nullableText(clean(req.resolutionNotes())), actorUserId, preTicket.id())
                                    .update();

                            // 4. Append loaner_swapped_back custody events on both assets.
                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                        from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, ?, ?, ?, N'loaner_swapped_back', N'loaner', N'in_stock', N'good', 1, ?, ?)
                                    """)
                                    .params(loaner.id(), nullableLong(preTicket.swapLoanerAssignId()), preTicket.id(),
                                            student.id(), student.schoolId(), actorUserId,
                                            "Returned swap loaner on swap-back · " + preTicket.number())
                                    .update();

                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                        from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, ?, ?, ?, N'loaner_swapped_back', ?, N'checked_out', N'good', 1, ?, ?)
                                    """)
                                    .params(primary.id(), newAssignId, preTicket.id(), student.id(), student.schoolId(),
                                            primary.lifecycleState(), actorUserId,
                                            "Re-issued repaired device to " + student.displayName() + " · " + preTicket.number())
                                    .update();

                            return new KioskActionResult(
                                    true, "LOANER_SWAPPED_BACK",
                                    "Swap-back complete · " + primary.assetTag() + " returned to " + student.displayName(),
                                    "Loaner " + loaner.assetTag() + " returned to stock · ticket " + preTicket.number() + " closed",
                                    elapsedMs(startedNs),
                                    primary.id(), primary.assetTag(), primary.serialNumber(), primary.modelDisplay(),
                                    newAssignId, student.id(), student.displayName(),
                                    preTicket.id(), preTicket.number(), loaner.id(), loaner.assetTag(),
                                    false, false, false, null);
                        })));
    }

    // ---- 4. Inventory Audit Scan & Undo Last Checkout ---------------------------------------------------

    public KioskActionResult auditScan(DataSource ds, long actorUserId, AuditScanRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        long startedNs = System.nanoTime();
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);
        if (!desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to audit assets at this school.");
        }
        String barcode = clean(req.assetBarcode());
        if (barcode == null) {
            return errorResult("INVALID_BARCODE", "Scan an asset tag or serial number.", "", startedNs);
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        Optional<AssetHeader> assetOpt = findAssetByBarcode(preJdbc, barcode);
        if (assetOpt.isEmpty()) {
            return errorResult("ASSET_NOT_FOUND", "No asset matches " + barcode, "", startedNs);
        }
        AssetHeader preAsset = assetOpt.get();
        if (!desk.allowsSchool(preAsset.currentSchoolId())) {
            throw new SecurityException("Not authorized for this asset's school.");
        }

        String loc = clean(req.storageLocation());
        return locks.withTransactionLock(ds, "asset:" + preAsset.id(), LOCK_SECONDS, jdbc ->
                runAuditedOnJdbc(ds, actorUserId, () -> {
                    if (loc != null) {
                        jdbc.sql("UPDATE dbo.assets SET storage_location = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                                .params(loc, preAsset.id())
                                .update();
                    }
                    String summary = "Audit verified at " + (loc != null ? loc : "selected building");
                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, school_id, event_type, from_state, to_state, condition_grade,
                                kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, N'audit_verified', ?, ?, ?, 1, ?, ?)
                            """)
                            .params(preAsset.id(), req.schoolId(), preAsset.lifecycleState(),
                                    preAsset.lifecycleState(), preAsset.conditionGrade(), actorUserId, summary)
                            .update();
                    return new KioskActionResult(
                            true, "AUDIT_VERIFIED",
                            "Verified · " + preAsset.assetTag(),
                            preAsset.modelDisplay() + (loc != null ? " · " + loc : ""),
                            elapsedMs(startedNs),
                            preAsset.id(), preAsset.assetTag(), preAsset.serialNumber(), preAsset.modelDisplay(),
                            null, null, null, null, null, null, null, false, false, false, null);
                }));
    }

    /**
     * Reverses an accidental recent checkout by closing the open assignment and appending a compensating
     * {@code returned} custody event (preserving append-only {@code asset_custody_events}).
     */
    public KioskActionResult undoCheckout(DataSource ds, long actorUserId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        long startedNs = System.nanoTime();
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);

        JdbcClient preJdbc = JdbcClient.create(ds);
        Optional<Long> assetIdOpt = preJdbc.sql("""
                SELECT asset_id FROM dbo.asset_assignments
                WHERE id = ? AND returned_at IS NULL
                """)
                .param(assignmentId)
                .query(Long.class)
                .optional();
        if (assetIdOpt.isEmpty()) {
            return errorResult("NOTHING_TO_UNDO", "Last scan cannot be undone or was already returned.", "", startedNs);
        }
        long assetId = assetIdOpt.get();

        return locks.withTransactionLock(ds, "asset:" + assetId, LOCK_SECONDS, jdbc ->
                runAuditedOnJdbc(ds, actorUserId, () -> {
                    AssetHeader asset = findAssetById(jdbc, assetId).orElseThrow();
                    if (!desk.allowsSchool(asset.currentSchoolId())) {
                        throw new SecurityException("Not authorized for this asset's school.");
                    }
                    Optional<OpenCustody> openOpt = findOpenCustody(jdbc, assetId);
                    if (openOpt.isEmpty() || openOpt.get().assignmentId() != assignmentId) {
                        return errorResult("NOTHING_TO_UNDO", "Assignment is no longer open.", "", startedNs);
                    }
                    OpenCustody open = openOpt.get();
                    jdbc.sql("""
                            UPDATE dbo.asset_assignments
                            SET returned_at = SYSUTCDATETIME(),
                                returned_by_user_id = ?,
                                return_condition = N'good',
                                notes = N'Undone in kiosk',
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(actorUserId, assignmentId)
                            .update();
                    jdbc.sql("""
                            UPDATE dbo.assets
                            SET lifecycle_state = N'in_stock', updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .param(assetId)
                            .update();
                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, assignment_id, student_id, school_id, event_type,
                                from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, ?, ?, N'returned', ?, N'in_stock', N'good', 1, ?, ?)
                            """)
                            .params(assetId, assignmentId, nullableLong(open.studentId()), asset.currentSchoolId(),
                                    asset.lifecycleState(), actorUserId, "Undid kiosk checkout for " + open.holderName())
                            .update();
                    return new KioskActionResult(
                            true, "UNDONE",
                            "Undid checkout · " + asset.assetTag(),
                            "Returned to stock",
                            elapsedMs(startedNs),
                            assetId, asset.assetTag(), asset.serialNumber(), asset.modelDisplay(),
                            assignmentId, open.studentId(), open.holderName(),
                            null, null, null, null, false, false, false, null);
                }));
    }

    // ---- 5. Damage Assessment & Optional AssetFeeBridge Sync --------------------------------------------

    public DamageAssessmentView createDamageAssessment(
            DataSource ds, long actorUserId, CreateDamageAssessmentRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.requireDamageAssess(ds, actorUserId);

        if (!VALID_COVERAGE_TYPES.contains(cleanLower(req.coverageType()))) {
            throw new IllegalArgumentException("Invalid coverage type.");
        }
        if (req.assessedAmountCents() < 0 || req.waivedAmountCents() < 0
                || req.waivedAmountCents() > req.assessedAmountCents()) {
            throw new IllegalArgumentException("Waived amount must be between 0 and the assessed amount.");
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        AssetHeader asset = findAssetById(preJdbc, req.assetId())
                .orElseThrow(() -> new IllegalArgumentException("Asset not found."));
        if (!desk.allowsSchool(asset.currentSchoolId())) {
            throw new SecurityException("Not authorized for this asset's school.");
        }

        long assessmentId = locks.withTransactionLock(ds, "asset:" + req.assetId(), LOCK_SECONDS, jdbc ->
                runAuditedOnJdbc(ds, actorUserId, () -> {
                    long syId = requireCurrentSchoolYearId(jdbc);
                    return createAssessmentLocked(
                            ds, jdbc, actorUserId, asset.currentSchoolId(), syId,
                            req.repairTicketId(), req.assignmentId(), req.assetId(), req.studentId(),
                            cleanLower(req.assessmentReason()), cleanLower(req.coverageType()),
                            clean(req.policeReportNumber()), req.assessedAmountCents(), req.waivedAmountCents(),
                            clean(req.notes()));
                }));

        return preJdbc.sql("""
                SELECT da.id, da.repair_ticket_id, da.assignment_id, da.asset_id,
                       a.asset_tag, am.manufacturer, am.model_name, da.student_id,
                       da.assessment_reason, da.coverage_type, da.adp_incident_number,
                       da.assessed_amount_cents, da.waived_amount_cents, da.billable_amount_cents,
                       da.fee_sync_status, da.external_fee_charge_id, da.created_at
                FROM dbo.asset_damage_assessments AS da
                JOIN dbo.assets AS a ON a.id = da.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                WHERE da.id = ?
                """)
                .param(assessmentId)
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
                            rs.getLong("id"), rtNull ? null : rtId, asgnNull ? null : asgnId,
                            rs.getLong("asset_id"), rs.getString("asset_tag"), modelDisplay,
                            rs.getLong("student_id"), rs.getString("assessment_reason"),
                            rs.getString("coverage_type"), adpNull ? null : adpInc,
                            rs.getInt("assessed_amount_cents"), rs.getInt("waived_amount_cents"),
                            rs.getInt("billable_amount_cents"), rs.getString("fee_sync_status"),
                            extNull ? null : extId, ts == null ? null : ts.toInstant());
                })
                .single();
    }

    public void waiveDamageAssessment(DataSource ds, long actorUserId, long assessmentId, String reason) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireDamageAssess(ds, actorUserId);

        record AssessRow(long assetId, long schoolId, int assessedCents, Long externalFeeChargeId) {}
        JdbcClient preJdbc = JdbcClient.create(ds);
        AssessRow row = preJdbc.sql("""
                SELECT asset_id, school_id, assessed_amount_cents, external_fee_charge_id
                FROM dbo.asset_damage_assessments
                WHERE id = ?
                """)
                .param(assessmentId)
                .query((rs, n) -> {
                    long ext = rs.getLong("external_fee_charge_id");
                    boolean extNull = rs.wasNull();
                    return new AssessRow(rs.getLong("asset_id"), rs.getLong("school_id"),
                            rs.getInt("assessed_amount_cents"), extNull ? null : ext);
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Damage assessment not found."));

        if (!desk.allowsSchool(row.schoolId())) {
            throw new SecurityException("Not authorized for this assessment's school.");
        }

        locks.withTransactionLock(ds, "asset:" + row.assetId(), LOCK_SECONDS, jdbc ->
                runAuditedOnJdbc(ds, actorUserId, () -> {
                    jdbc.sql("""
                            UPDATE dbo.asset_damage_assessments
                            SET waived_amount_cents = assessed_amount_cents,
                                billable_amount_cents = 0,
                                fee_sync_status = N'waived',
                                waived_by_user_id = ?,
                                notes = COALESCE(?, notes),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(actorUserId, nullableText(clean(reason)), assessmentId)
                            .update();
                    if (row.externalFeeChargeId() != null && feeBridge.isFeesModuleActive(ds)) {
                        feeBridge.voidCharge(ds, row.externalFeeChargeId(),
                                clean(reason) == null ? "Waived in Assets" : clean(reason), actorUserId);
                    }
                    return null;
                }));
    }

    // ---- 6. Recent Scans & Session Tally ----------------------------------------------------------------

    public List<RecentScanRow> listRecentScans(DataSource ds, long actorUserId, Long schoolId, int limit) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);
        if (schoolId != null && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized for the selected school.");
        }
        int capped = Math.max(1, Math.min(limit, 25));
        JdbcClient jdbc = JdbcClient.create(ds);
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (:lim)
                    ce.id, ce.occurred_at, ce.event_type, a.asset_tag,
                    am.manufacturer, am.model_name,
                    st.first_name, st.last_name, st.preferred_first_name,
                    ce.summary, ce.condition_grade
                FROM dbo.asset_custody_events AS ce
                JOIN dbo.assets AS a ON a.id = ce.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                LEFT JOIN dbo.students AS st ON st.id = ce.student_id
                WHERE ce.kiosk_mode = 1
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("lim", capped);
        if (schoolId != null) {
            sql.append(" AND ce.school_id = :schoolId");
            params.put("schoolId", schoolId);
        } else if (!desk.districtWide()) {
            sql.append(" AND ce.school_id IN (:scopeSchools)");
            params.put("scopeSchools", desk.schoolIds().isEmpty() ? List.of(-1L) : List.copyOf(desk.schoolIds()));
        }
        sql.append(" ORDER BY ce.occurred_at DESC, ce.id DESC");

        return bindParams(jdbc, sql.toString(), params)
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp("occurred_at");
                    String mfg = rs.getString("manufacturer");
                    String mName = rs.getString("model_name");
                    String modelDisplay = (mfg != null && !mfg.isBlank()
                            && !mName.toLowerCase(Locale.ROOT).startsWith(mfg.toLowerCase(Locale.ROOT)))
                            ? mfg + " " + mName
                            : mName;
                    String fn = rs.getString("first_name");
                    String pref = rs.getString("preferred_first_name");
                    String ln = rs.getString("last_name");
                    String borrower = fn == null ? "" : (((pref != null && !pref.isBlank()) ? pref : fn) + " " + ln);
                    String type = rs.getString("event_type");
                    String cond = rs.getString("condition_grade");
                    String tone = ("damaged".equals(cond) || "repair_opened".equals(type) || "fair".equals(cond))
                            ? "warn"
                            : "ok";
                    return new RecentScanRow(
                            rs.getLong("id"),
                            ts == null ? null : ts.toInstant(),
                            type,
                            rs.getString("asset_tag"),
                            modelDisplay,
                            borrower,
                            rs.getString("summary"),
                            tone);
                })
                .list();
    }

    public KioskSessionTally loadTodayTally(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireKioskAccess(ds, actorUserId);
        if (schoolId != null && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized for the selected school.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Instant startOfDay = LocalDate.now(clock.withZone(districtZone)).atStartOfDay(districtZone).toInstant();
        StringBuilder sql = new StringBuilder("""
                SELECT
                    SUM(CASE WHEN event_type IN (N'checked_out', N'loaner_swapped_out') THEN 1 ELSE 0 END) AS co,
                    SUM(CASE WHEN event_type IN (N'returned', N'loaner_swapped_back') THEN 1 ELSE 0 END) AS ret,
                    SUM(CASE WHEN event_type = N'repair_opened' OR condition_grade IN (N'damaged', N'fair') THEN 1 ELSE 0 END) AS dmg,
                    SUM(CASE WHEN event_type = N'audit_verified' THEN 1 ELSE 0 END) AS aud
                FROM dbo.asset_custody_events
                WHERE kiosk_mode = 1
                  AND occurred_at >= :since
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("since", Timestamp.from(startOfDay));
        if (schoolId != null) {
            sql.append(" AND school_id = :schoolId");
            params.put("schoolId", schoolId);
        } else if (!desk.districtWide()) {
            sql.append(" AND school_id IN (:scopeSchools)");
            params.put("scopeSchools", desk.schoolIds().isEmpty() ? List.of(-1L) : List.copyOf(desk.schoolIds()));
        }
        return bindParams(jdbc, sql.toString(), params)
                .query((rs, n) -> {
                    long co = rs.getLong("co");
                    boolean coNull = rs.wasNull();
                    long ret = rs.getLong("ret");
                    boolean retNull = rs.wasNull();
                    long dmg = rs.getLong("dmg");
                    boolean dmgNull = rs.wasNull();
                    long aud = rs.getLong("aud");
                    boolean audNull = rs.wasNull();
                    return new KioskSessionTally(
                            coNull ? 0L : co,
                            retNull ? 0L : ret,
                            dmgNull ? 0L : dmg,
                            audNull ? 0L : aud);
                })
                .optional()
                .orElse(new KioskSessionTally(0, 0, 0, 0));
    }

    // ---- Internal helpers -------------------------------------------------------------------------------

    private long createAssessmentLocked(
            DataSource ds, JdbcClient jdbc, long actorUserId, long schoolId, long syId,
            Long repairTicketId, Long assignmentId, long assetId, long studentId,
            String reason, String coverageType, String policeReport,
            int assessedCents, int waivedCents, String notes) {
        int billable = assessedCents - waivedCents;
        Integer adpIncident = null;
        if ("accidental_damage_plan".equals(coverageType)) {
            int prior = jdbc.sql("""
                    SELECT COUNT(*) FROM dbo.asset_damage_assessments
                    WHERE student_id = ? AND school_year_id = ? AND coverage_type = N'accidental_damage_plan'
                    """)
                    .params(studentId, syId)
                    .query(Integer.class)
                    .optional()
                    .orElse(0);
            adpIncident = prior + 1;
        }

        boolean feesBridgeSetting = jdbc.sql("SELECT fees_bridge_enabled FROM dbo.asset_district_settings WHERE id = 1")
                .query(Boolean.class)
                .optional()
                .orElse(true);

        String initialSyncStatus;
        if (billable <= 0) {
            initialSyncStatus = waivedCents > 0 ? "waived" : "none";
        } else if (!feesBridgeSetting || !feeBridge.isFeesModuleActive(ds)) {
            initialSyncStatus = "fees_module_inactive";
        } else {
            initialSyncStatus = "pending_bridge";
        }

        long assessmentId = jdbc.sql("""
                INSERT INTO dbo.asset_damage_assessments (
                    repair_ticket_id, assignment_id, asset_id, student_id, school_id, school_year_id,
                    assessment_reason, coverage_type, adp_incident_number, police_report_number,
                    assessed_amount_cents, waived_amount_cents, billable_amount_cents,
                    fee_sync_status, notes, assessed_by_user_id, waived_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                """)
                .params(
                        nullableLong(repairTicketId),
                        nullableLong(assignmentId),
                        assetId,
                        studentId,
                        schoolId,
                        syId,
                        reason == null ? "other" : reason,
                        coverageType,
                        adpIncident == null ? new SqlParameterValue(Types.TINYINT, null) : adpIncident,
                        nullableText(policeReport),
                        assessedCents,
                        waivedCents,
                        billable,
                        initialSyncStatus,
                        nullableText(notes),
                        actorUserId,
                        waivedCents > 0 ? actorUserId : new SqlParameterValue(Types.BIGINT, null))
                .query(Long.class)
                .single();

        if ("pending_bridge".equals(initialSyncStatus)) {
            Optional<PostedFeeCharge> posted = feeBridge.postCharge(ds, new FeeChargeRequest(
                    assessmentId, studentId, schoolId, syId,
                    reason == null ? "other" : reason,
                    "Asset damage assessment #" + assessmentId,
                    billable, actorUserId));
            if (posted.isPresent()) {
                jdbc.sql("""
                        UPDATE dbo.asset_damage_assessments
                        SET fee_sync_status = N'posted_to_fees',
                            external_fee_charge_id = ?,
                            fee_synced_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(posted.get().externalFeeChargeId(), assessmentId)
                        .update();
            } else {
                jdbc.sql("""
                        UPDATE dbo.asset_damage_assessments
                        SET fee_sync_status = N'fees_module_inactive', updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .param(assessmentId)
                        .update();
            }
        }
        return assessmentId;
    }

    private record AssetHeader(
            long id, String assetTag, String serialNumber, String category, String modelDisplay,
            long currentSchoolId, String lifecycleState, String conditionGrade,
            boolean loanerPool, int defaultReplacementCostCents, int defaultChargerCostCents) {}

    private record StudentDir(long id, String sisId, String firstName, String lastName,
                              String preferredFirstName, long schoolId) {
        String displayName() {
            String given = (preferredFirstName != null && !preferredFirstName.isBlank()) ? preferredFirstName : firstName;
            return given + " " + lastName;
        }
    }

    private record OpenCustody(long assignmentId, Long studentId, long schoolId, String holderName, String clearanceStatus) {}

    private static Optional<AssetHeader> findAssetByBarcode(JdbcClient jdbc, String barcode) {
        return jdbc.sql("""
                SELECT TOP (1)
                    a.id, a.asset_tag, a.serial_number, a.category,
                    am.manufacturer, am.model_name, a.current_school_id,
                    a.lifecycle_state, a.condition_grade, a.is_loaner_pool,
                    am.default_replacement_cost_cents, am.default_charger_cost_cents
                FROM dbo.assets AS a
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                WHERE a.asset_tag = ? OR a.serial_number = ?
                ORDER BY CASE WHEN a.asset_tag = ? THEN 0 ELSE 1 END
                """)
                .params(barcode, barcode, barcode)
                .query((rs, n) -> mapAssetHeader(rs))
                .optional();
    }

    private static Optional<AssetHeader> findAssetById(JdbcClient jdbc, long assetId) {
        return jdbc.sql("""
                SELECT a.id, a.asset_tag, a.serial_number, a.category,
                       am.manufacturer, am.model_name, a.current_school_id,
                       a.lifecycle_state, a.condition_grade, a.is_loaner_pool,
                       am.default_replacement_cost_cents, am.default_charger_cost_cents
                FROM dbo.assets AS a
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                WHERE a.id = ?
                """)
                .param(assetId)
                .query((rs, n) -> mapAssetHeader(rs))
                .optional();
    }

    private static AssetHeader mapAssetHeader(java.sql.ResultSet rs) throws SQLException {
        String mfg = rs.getString("manufacturer");
        String mName = rs.getString("model_name");
        String modelDisplay = (mfg != null && !mfg.isBlank()
                && !mName.toLowerCase(Locale.ROOT).startsWith(mfg.toLowerCase(Locale.ROOT)))
                ? mfg + " " + mName
                : mName;
        return new AssetHeader(
                rs.getLong("id"), rs.getString("asset_tag"), rs.getString("serial_number"),
                rs.getString("category"), modelDisplay, rs.getLong("current_school_id"),
                rs.getString("lifecycle_state"), rs.getString("condition_grade"),
                rs.getBoolean("is_loaner_pool"),
                rs.getInt("default_replacement_cost_cents"), rs.getInt("default_charger_cost_cents"));
    }

    private static Optional<StudentDir> findStudentDir(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT id, sis_id, first_name, last_name, preferred_first_name, school_id
                FROM dbo.students
                WHERE id = ?
                """)
                .param(studentId)
                .query((rs, n) -> new StudentDir(
                        rs.getLong("id"), rs.getString("sis_id"),
                        rs.getString("first_name"), rs.getString("last_name"),
                        rs.getString("preferred_first_name"), rs.getLong("school_id")))
                .optional();
    }

    private static Optional<OpenCustody> findOpenCustody(JdbcClient jdbc, long assetId) {
        return jdbc.sql("""
                SELECT aa.id, aa.student_id, aa.school_id, aa.clearance_status,
                       st.first_name, st.last_name, st.preferred_first_name, u.display_name AS staff_name
                FROM dbo.asset_assignments AS aa
                LEFT JOIN dbo.students AS st ON st.id = aa.student_id
                LEFT JOIN dbo.users AS u ON u.id = aa.staff_user_id
                WHERE aa.asset_id = ? AND aa.returned_at IS NULL
                """)
                .param(assetId)
                .query((rs, n) -> {
                    long stId = rs.getLong("student_id");
                    boolean stNull = rs.wasNull();
                    String holder;
                    if (!stNull) {
                        String pref = rs.getString("preferred_first_name");
                        String first = (pref != null && !pref.isBlank()) ? pref : rs.getString("first_name");
                        holder = first + " " + rs.getString("last_name");
                    } else {
                        holder = rs.getString("staff_name");
                    }
                    return new OpenCustody(rs.getLong("id"), stNull ? null : stId,
                            rs.getLong("school_id"), holder == null ? "Borrower" : holder,
                            rs.getString("clearance_status"));
                })
                .optional();
    }

    private String nextTicketNumber(JdbcClient jdbc) {
        int year = LocalDate.now(clock.withZone(districtZone)).getYear();
        long nextSeq = jdbc.sql("SELECT COALESCE(MAX(id), 0) + 1 FROM dbo.asset_repair_tickets")
                .query(Long.class)
                .optional()
                .orElse(1L);
        return String.format(Locale.ROOT, "REP-%d-%05d", year, nextSeq);
    }

    private static long requireCurrentSchoolYearId(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No current school year is configured."));
    }

    private static KioskActionResult errorResult(String code, String headline, String detail, long startedNs) {
        return new KioskActionResult(
                false, code, headline, detail, elapsedMs(startedNs),
                null, null, null, null, null, null, null, null, null, null, null,
                false, false, false, null);
    }

    private static long elapsedMs(long startedNs) {
        return Math.max(1L, (System.nanoTime() - startedNs) / 1_000_000L);
    }

    private static <T> T runAuditedOnJdbc(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited kiosk transaction failed.", e);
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
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String cleanLower(String value) {
        String c = clean(value);
        return c == null ? null : c.toLowerCase(Locale.ROOT);
    }

    private static Object nullableLong(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableDate(LocalDate value) {
        return value == null ? new SqlParameterValue(Types.DATE, null) : Date.valueOf(value);
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
