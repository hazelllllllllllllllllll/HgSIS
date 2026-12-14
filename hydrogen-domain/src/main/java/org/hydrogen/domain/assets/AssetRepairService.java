package org.hydrogen.domain.assets;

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
import java.time.temporal.ChronoUnit;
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
import org.hydrogen.domain.assets.AssetFeeBridge.FeeChargeRequest;
import org.hydrogen.domain.assets.AssetFeeBridge.PostedFeeCharge;
import org.hydrogen.domain.assets.AssetPhase2Models.*;
import static org.hydrogen.domain.assets.AssetPhase2Models.*;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 2 domain service for 1:1 Devices, Chromebooks &amp; Asset Tracking:
 * <ul>
 *   <li>Repair Ticket Queue &amp; Vendor RMA lifecycle ({@code dbo.asset_repair_tickets});</li>
 *   <li>1-Transaction Atomic Loaner-Swap &amp; Swap-Back serialized via {@link AppLockService}
 *       with append-only {@code dbo.asset_custody_events};</li>
 *   <li>Damage Assessment &amp; Warranty/ADP billing wired to {@link AssetFeeBridge}
 *       ({@link FeesAssetFeeBridge} live posting when {@code fees = 1}, graceful offline settlement
 *       when {@code fees = 0});</li>
 *   <li>Lost/Stolen marking emitting FERPA-minimized device-only {@code asset.marked_lost_or_stolen}
 *       outbound webhooks via {@link WebhookService} plus delivery audit inspection &amp; retry.</li>
 * </ul>
 */
public class AssetRepairService {

    private static final int LOCK_SECONDS = 10;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AssetAccessService access;
    private final AppLockService locks;
    private final AssetFeeBridge feeBridge;
    private final WebhookService webhookService;
    private final Clock clock;
    private final ZoneId districtZone;

    public AssetRepairService(
            AssetAccessService access,
            AppLockService locks,
            AssetFeeBridge feeBridge,
            WebhookService webhookService,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = locks != null ? locks : new AppLockService();
        this.feeBridge = feeBridge != null ? feeBridge : new NoOpAssetFeeBridge();
        this.webhookService = webhookService;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.districtZone = districtZone != null ? districtZone : ZoneId.of("America/Detroit");
    }

    public record TechnicianOption(long userId, String displayName) {}

    // ---- 1. Repair Ticket Queue & Detail ----------------------------------------------------------------

    public RepairQueueView loadRepairQueue(DataSource ds, long actorUserId, RepairFilter filter) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireRepairsManage(ds, actorUserId);
        RepairFilter f = filter == null ? new RepairFilter(null, "open", null, null, null) : filter;
        if (f.schoolId() != null && !desk.allowsSchool(f.schoolId())) {
            throw new SecurityException("Not authorized for the selected school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        int slaDays = loadRepairSlaDays(jdbc);
        Instant now = clock.instant();
        Instant slaCutoff = now.minus(slaDays, ChronoUnit.DAYS);
        LocalDate firstOfMonth = LocalDate.now(clock.withZone(districtZone)).withDayOfMonth(1);
        Instant monthStart = firstOfMonth.atStartOfDay(districtZone).toInstant();
        List<Long> scopeSchools = desk.schoolIds().isEmpty() ? List.of(-1L) : List.copyOf(desk.schoolIds());

        StringBuilder kpiSql = new StringBuilder("""
                SELECT
                    SUM(CASE WHEN rt.status IN (N'open', N'diagnosed', N'awaiting_parts', N'sent_to_vendor', N'repaired_ready') THEN 1 ELSE 0 END) AS open_cnt,
                    SUM(CASE WHEN rt.status IN (N'open', N'diagnosed', N'awaiting_parts', N'sent_to_vendor') AND rt.reported_at <= :slaCutoff THEN 1 ELSE 0 END) AS past_sla_cnt,
                    SUM(CASE WHEN rt.status = N'repaired_ready' THEN 1 ELSE 0 END) AS swap_back_cnt,
                    SUM(CASE WHEN rt.status = N'closed' AND rt.closed_at >= :monthStart THEN 1 ELSE 0 END) AS closed_month_cnt
                FROM dbo.asset_repair_tickets AS rt
                WHERE 1 = 1
                """);
        Map<String, Object> kpiParams = new LinkedHashMap<>();
        kpiParams.put("slaCutoff", LocalDateTime.ofInstant(slaCutoff, ZoneOffset.UTC));
        kpiParams.put("monthStart", LocalDateTime.ofInstant(monthStart, ZoneOffset.UTC));
        if (f.schoolId() != null) {
            kpiSql.append(" AND rt.school_id = :schoolId");
            kpiParams.put("schoolId", f.schoolId());
        } else if (!desk.districtWide()) {
            kpiSql.append(" AND rt.school_id IN (:scopeSchools)");
            kpiParams.put("scopeSchools", scopeSchools);
        }

        RepairQueueKpis kpis = bindParams(jdbc, kpiSql.toString(), kpiParams)
                .query((rs, n) -> {
                    long openCnt = rs.getLong("open_cnt");
                    boolean openNull = rs.wasNull();
                    long pastSla = rs.getLong("past_sla_cnt");
                    boolean slaNull = rs.wasNull();
                    long swapBack = rs.getLong("swap_back_cnt");
                    boolean sbNull = rs.wasNull();
                    long closedMonth = rs.getLong("closed_month_cnt");
                    boolean cmNull = rs.wasNull();
                    return new RepairQueueKpis(
                            openNull ? 0L : openCnt,
                            slaNull ? 0L : pastSla,
                            sbNull ? 0L : swapBack,
                            cmNull ? 0L : closedMonth,
                            slaDays);
                })
                .optional()
                .orElse(new RepairQueueKpis(0, 0, 0, 0, slaDays));

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (250)
                    rt.id, rt.ticket_number, rt.asset_id, a.asset_tag, a.serial_number, a.category,
                    am.manufacturer, am.model_name,
                    rt.student_id, st.first_name, st.last_name, st.preferred_first_name, st.sis_id,
                    rt.school_id, sc.name AS school_name,
                    rt.damage_code, rt.severity, rt.status, rt.reported_at, rt.closed_at,
                    rt.swap_loaner_asset_id, sw.asset_tag AS swap_loaner_tag,
                    rt.vendor_name, rt.rma_number,
                    da.billable_amount_cents, da.fee_sync_status
                FROM dbo.asset_repair_tickets AS rt
                JOIN dbo.assets AS a ON a.id = rt.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                JOIN dbo.schools AS sc ON sc.id = rt.school_id
                LEFT JOIN dbo.students AS st ON st.id = rt.student_id
                LEFT JOIN dbo.assets AS sw ON sw.id = rt.swap_loaner_asset_id
                OUTER APPLY (
                    SELECT TOP (1) d.billable_amount_cents, d.fee_sync_status
                    FROM dbo.asset_damage_assessments AS d
                    WHERE d.repair_ticket_id = rt.id
                    ORDER BY d.id DESC
                ) AS da
                WHERE 1 = 1
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        if (f.schoolId() != null) {
            sql.append(" AND rt.school_id = :schoolId");
            params.put("schoolId", f.schoolId());
        } else if (!desk.districtWide()) {
            sql.append(" AND rt.school_id IN (:scopeSchools)");
            params.put("scopeSchools", scopeSchools);
        }

        String bucket = cleanLower(f.bucket());
        if (bucket == null || "open".equals(bucket)) {
            sql.append(" AND rt.status IN (N'open', N'diagnosed', N'awaiting_parts', N'sent_to_vendor', N'repaired_ready')");
        } else if ("awaiting_parts".equals(bucket)) {
            sql.append(" AND rt.status IN (N'awaiting_parts', N'sent_to_vendor')");
        } else if ("repaired_ready".equals(bucket)) {
            sql.append(" AND rt.status = N'repaired_ready'");
        } else if ("pending_assessment".equals(bucket)) {
            sql.append(" AND rt.student_id IS NOT NULL AND da.fee_sync_status IS NULL AND rt.status <> N'cancelled'");
        } else if ("closed".equals(bucket)) {
            sql.append(" AND rt.status IN (N'closed', N'unrepairable_retired', N'cancelled')");
        } else if ("backlog".equals(bucket)) {
            sql.append(" AND ((rt.status IN (N'open', N'diagnosed', N'awaiting_parts', N'sent_to_vendor') AND rt.reported_at <= :slaCutoff) OR rt.status = N'repaired_ready')");
            params.put("slaCutoff", LocalDateTime.ofInstant(slaCutoff, ZoneOffset.UTC));
        }

        String dmg = cleanLower(f.damageCode());
        if (dmg != null && AssetModels.VALID_DAMAGE_CODES.contains(dmg)) {
            sql.append(" AND rt.damage_code = :damageCode");
            params.put("damageCode", dmg);
        }
        String sev = cleanLower(f.severity());
        if (sev != null && VALID_SEVERITIES.contains(sev)) {
            sql.append(" AND rt.severity = :severity");
            params.put("severity", sev);
        }
        String q = clean(f.query());
        if (q != null) {
            sql.append("""
                     AND (
                         rt.ticket_number LIKE :q
                         OR a.asset_tag LIKE :q
                         OR a.serial_number LIKE :q
                         OR rt.rma_number LIKE :q
                         OR st.sis_id LIKE :q
                         OR st.last_name LIKE :q
                     )
                    """);
            params.put("q", "%" + q + "%");
        }
        sql.append(" ORDER BY CASE WHEN rt.status = N'repaired_ready' THEN 0 WHEN rt.status IN (N'closed', N'cancelled', N'unrepairable_retired') THEN 2 ELSE 1 END, rt.reported_at ASC, rt.id DESC");

        List<RepairTicketSummary> tickets = bindParams(jdbc, sql.toString(), params)
                .query((rs, n) -> mapTicketSummary(rs, now, slaDays))
                .list();

        return new RepairQueueView(kpis, tickets);
    }

    public Optional<RepairTicketDetail> loadRepairDetail(DataSource ds, long actorUserId, long ticketId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireRepairsManage(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        int slaDays = loadRepairSlaDays(jdbc);
        Instant now = clock.instant();
        LocalDate today = LocalDate.now(clock.withZone(districtZone));

        record CoreTicket(
                long id, String number, long assetId, String assetTag, String serialNumber, String category,
                String modelDisplay, String assetState, LocalDate warrantyExpiresOn, int defaultReplCents,
                int defaultChgCents, Long assignmentId, Long studentId, String studentName, String studentSisId,
                long schoolId, String schoolName, String damageCode, String severity, String status,
                Instant reportedAt, Long assignedTechId, String assignedTechName,
                Long swapLoanerAssetId, String swapLoanerTag, Long swapLoanerAssignmentId,
                String vendorName, String rmaNumber, Instant sentAt, Instant returnedAt,
                String diagnosisNotes, String resolutionNotes, Instant closedAt) {}

        Optional<CoreTicket> coreOpt = jdbc.sql("""
                SELECT rt.id, rt.ticket_number, rt.asset_id, a.asset_tag, a.serial_number, a.category,
                       am.manufacturer, am.model_name, a.lifecycle_state, a.warranty_expires_on,
                       am.default_replacement_cost_cents, am.default_charger_cost_cents,
                       rt.assignment_id, rt.student_id, st.first_name, st.last_name, st.preferred_first_name, st.sis_id,
                       rt.school_id, sc.name AS school_name,
                       rt.damage_code, rt.severity, rt.status, rt.reported_at,
                       rt.assigned_tech_user_id, tu.display_name AS tech_name,
                       rt.swap_loaner_asset_id, sw.asset_tag AS swap_loaner_tag, rt.swap_loaner_assignment_id,
                       rt.vendor_name, rt.rma_number, rt.sent_to_vendor_at, rt.returned_from_vendor_at,
                       rt.diagnosis_notes, rt.resolution_notes, rt.closed_at
                FROM dbo.asset_repair_tickets AS rt
                JOIN dbo.assets AS a ON a.id = rt.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                JOIN dbo.schools AS sc ON sc.id = rt.school_id
                LEFT JOIN dbo.students AS st ON st.id = rt.student_id
                LEFT JOIN dbo.users AS tu ON tu.id = rt.assigned_tech_user_id
                LEFT JOIN dbo.assets AS sw ON sw.id = rt.swap_loaner_asset_id
                WHERE rt.id = ?
                """)
                .param(ticketId)
                .query((rs, n) -> {
                    Date warrDate = rs.getDate("warranty_expires_on");
                    long asgnId = rs.getLong("assignment_id");
                    boolean asgnNull = rs.wasNull();
                    long stId = rs.getLong("student_id");
                    boolean stNull = rs.wasNull();
                    long techId = rs.getLong("assigned_tech_user_id");
                    boolean techNull = rs.wasNull();
                    long swAsset = rs.getLong("swap_loaner_asset_id");
                    boolean swAssetNull = rs.wasNull();
                    long swAsgn = rs.getLong("swap_loaner_assignment_id");
                    boolean swAsgnNull = rs.wasNull();
                    Timestamp repTs = rs.getTimestamp("reported_at");
                    Timestamp sentTs = rs.getTimestamp("sent_to_vendor_at");
                    Timestamp retTs = rs.getTimestamp("returned_from_vendor_at");
                    Timestamp closedTs = rs.getTimestamp("closed_at");
                    return new CoreTicket(
                            rs.getLong("id"), rs.getString("ticket_number"), rs.getLong("asset_id"),
                            rs.getString("asset_tag"), rs.getString("serial_number"), rs.getString("category"),
                            formatModelDisplay(rs.getString("manufacturer"), rs.getString("model_name")),
                            rs.getString("lifecycle_state"),
                            warrDate == null ? null : warrDate.toLocalDate(),
                            rs.getInt("default_replacement_cost_cents"),
                            rs.getInt("default_charger_cost_cents"),
                            asgnNull ? null : asgnId,
                            stNull ? null : stId,
                            stNull ? null : formatStudentName(
                                    rs.getString("first_name"), rs.getString("preferred_first_name"), rs.getString("last_name")),
                            stNull ? null : rs.getString("sis_id"),
                            rs.getLong("school_id"), rs.getString("school_name"),
                            rs.getString("damage_code"), rs.getString("severity"), rs.getString("status"),
                            repTs == null ? now : repTs.toInstant(),
                            techNull ? null : techId, rs.getString("tech_name"),
                            swAssetNull ? null : swAsset, rs.getString("swap_loaner_tag"),
                            swAsgnNull ? null : swAsgn,
                            rs.getString("vendor_name"), rs.getString("rma_number"),
                            sentTs == null ? null : sentTs.toInstant(),
                            retTs == null ? null : retTs.toInstant(),
                            rs.getString("diagnosis_notes"), rs.getString("resolution_notes"),
                            closedTs == null ? null : closedTs.toInstant());
                })
                .optional();

        if (coreOpt.isEmpty()) {
            return Optional.empty();
        }
        CoreTicket c = coreOpt.get();
        if (!desk.allowsSchool(c.schoolId())) {
            throw new SecurityException("Not authorized to view repair tickets for another school.");
        }

        List<DamageAssessmentView> assessments = loadAssessmentsForTicket(jdbc, ticketId);
        boolean feesSetting = jdbc.sql("SELECT fees_bridge_enabled FROM dbo.asset_district_settings WHERE id = 1")
                .query(Boolean.class)
                .optional()
                .orElse(true);
        boolean feesBridgeLive = feesSetting && feeBridge.isFeesModuleActive(ds);
        AdpCoverageSummary adp = buildAdpCoverageSummary(
                jdbc, c.studentId(), c.damageCode(), c.defaultReplCents(), c.defaultChgCents());

        Instant endRef = c.closedAt() != null ? c.closedAt() : now;
        long ageDays = Math.max(0L, ChronoUnit.DAYS.between(c.reportedAt(), endRef));
        boolean pastSla = c.closedAt() == null
                && !"repaired_ready".equals(c.status())
                && !"cancelled".equals(c.status())
                && !"unrepairable_retired".equals(c.status())
                && ageDays >= slaDays;
        boolean inWarranty = c.warrantyExpiresOn() != null && !c.warrantyExpiresOn().isBefore(today);

        return Optional.of(new RepairTicketDetail(
                c.id(), c.number(), c.assetId(), c.assetTag(), c.serialNumber(), c.category(),
                c.modelDisplay(), c.assetState(), c.warrantyExpiresOn(), inWarranty,
                c.assignmentId(), c.studentId(), c.studentName(), c.studentSisId(),
                c.schoolId(), c.schoolName(), c.damageCode(), c.severity(), c.status(),
                c.reportedAt(), ageDays, pastSla, c.assignedTechId(), c.assignedTechName(),
                c.swapLoanerAssetId(), c.swapLoanerTag(), c.swapLoanerAssignmentId(),
                c.vendorName(), c.rmaNumber(), c.sentAt(), c.returnedAt(),
                c.diagnosisNotes(), c.resolutionNotes(), c.closedAt(),
                feesBridgeLive, adp, assessments));
    }

    public List<TechnicianOption> listTechnicians(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireRepairsManage(ds, actorUserId);
        if (!desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized for the selected school.");
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT u.id, u.display_name
                        FROM dbo.users AS u
                        JOIN dbo.user_role_assignments AS ura ON ura.user_id = u.id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        WHERE u.status = N'active'
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key = N'assets.repairs_manage'
                        ORDER BY u.display_name ASC, u.id ASC
                        """)
                .param(schoolId)
                .query((rs, n) -> new TechnicianOption(rs.getLong("id"), rs.getString("display_name")))
                .list();
    }

    // ---- 2. Open & Update Repair Tickets (Vendor RMA Workflow) ------------------------------------------

    public long openRepairTicket(DataSource ds, long actorUserId, OpenRepairRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.requireRepairsManage(ds, actorUserId);

        String damageCode = cleanLower(req.damageCode());
        if (damageCode == null || !AssetModels.VALID_DAMAGE_CODES.contains(damageCode)) {
            throw new IllegalArgumentException("Choose a valid damage code.");
        }
        String severity = cleanLower(req.severity());
        if (severity == null) {
            severity = "moderate";
        }
        if (!VALID_SEVERITIES.contains(severity)) {
            throw new IllegalArgumentException("Choose a valid severity.");
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        AssetRow preAsset = resolveAsset(preJdbc, req.assetId(), req.assetBarcode())
                .orElseThrow(() -> new IllegalArgumentException("No asset matched that tag or ID."));
        if (!desk.allowsSchool(preAsset.currentSchoolId())) {
            throw new SecurityException("Not authorized to open repair tickets for another school.");
        }

        final String finalDamage = damageCode;
        final String finalSeverity = severity;
        record OpenedTicket(long id, String number, String tag, String serial) {}

        OpenedTicket opened = locks.withTransactionLock(ds, "asset:" + preAsset.id(), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    AssetRow asset = findAssetById(jdbc, preAsset.id()).orElseThrow();
                    Optional<OpenCustodyRow> openCustody = findOpenCustody(jdbc, asset.id());
                    Long assignmentId = openCustody.map(OpenCustodyRow::assignmentId).orElse(null);
                    Long studentId = openCustody.map(OpenCustodyRow::studentId).orElse(null);

                    if (!"in_repair".equals(asset.lifecycleState())) {
                        jdbc.sql("""
                                UPDATE dbo.assets
                                SET lifecycle_state = N'in_repair',
                                    condition_grade = N'damaged',
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                                .param(asset.id())
                                .update();
                    }

                    String ticketNumber = nextTicketNumber(jdbc);
                    long ticketId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.asset_repair_tickets (
                                ticket_number, asset_id, assignment_id, student_id, school_id,
                                damage_code, severity, status, reported_by_user_id, diagnosis_notes
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, N'open', ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(
                                    ticketNumber, asset.id(), nullableLong(assignmentId), nullableLong(studentId),
                                    asset.currentSchoolId(), finalDamage, finalSeverity, actorUserId,
                                    nullableText(clean(req.diagnosisNotes())))
                            .query(Long.class)
                            .single();

                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, ?, ?, ?, N'repair_opened', ?, N'in_repair', N'damaged', 0, ?, ?)
                            """)
                            .params(
                                    asset.id(), nullableLong(assignmentId), ticketId, nullableLong(studentId),
                                    asset.currentSchoolId(), asset.lifecycleState(), actorUserId,
                                    truncate("Opened repair ticket " + ticketNumber + " (" + AssetModels.damageCodeLabel(finalDamage) + ")", 400))
                            .update();

                    return new OpenedTicket(ticketId, ticketNumber, asset.assetTag(), asset.serialNumber());
                }));

        emitRepairWebhook(ds, "asset.repair_opened", opened.number(), opened.tag(), opened.serial(),
                finalDamage, "open", null);
        return opened.id();
    }

    public RepairTicketDetail updateRepairTicket(
            DataSource ds, long actorUserId, long ticketId, UpdateRepairRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.requireRepairsManage(ds, actorUserId);

        String targetStatus = normalizeRepairStatus(req.status());
        if (targetStatus == null || !VALID_REPAIR_STATUSES.contains(targetStatus)) {
            throw new IllegalArgumentException("Invalid repair ticket status.");
        }
        String damageCode = cleanLower(req.damageCode());
        if (damageCode != null && !AssetModels.VALID_DAMAGE_CODES.contains(damageCode)) {
            throw new IllegalArgumentException("Invalid damage code.");
        }
        String severity = cleanLower(req.severity());
        if (severity != null && !VALID_SEVERITIES.contains(severity)) {
            throw new IllegalArgumentException("Invalid severity.");
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        record TicketBase(long id, String number, long assetId, long schoolId, Long studentId,
                          String currentStatus, String currentDamage, String currentSeverity,
                          Instant sentAt, Instant returnedAt, Long swapLoanerAssetId) {}
        TicketBase pre = preJdbc.sql("""
                SELECT id, ticket_number, asset_id, school_id, student_id, status, damage_code, severity,
                       sent_to_vendor_at, returned_from_vendor_at, swap_loaner_asset_id
                FROM dbo.asset_repair_tickets
                WHERE id = ?
                """)
                .param(ticketId)
                .query((rs, n) -> {
                    long stId = rs.getLong("student_id");
                    boolean stNull = rs.wasNull();
                    long swId = rs.getLong("swap_loaner_asset_id");
                    boolean swNull = rs.wasNull();
                    Timestamp sTs = rs.getTimestamp("sent_to_vendor_at");
                    Timestamp rTs = rs.getTimestamp("returned_from_vendor_at");
                    return new TicketBase(
                            rs.getLong("id"), rs.getString("ticket_number"), rs.getLong("asset_id"),
                            rs.getLong("school_id"), stNull ? null : stId,
                            rs.getString("status"), rs.getString("damage_code"), rs.getString("severity"),
                            sTs == null ? null : sTs.toInstant(),
                            rTs == null ? null : rTs.toInstant(),
                            swNull ? null : swId);
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Repair ticket not found."));

        if (!desk.allowsSchool(pre.schoolId())) {
            throw new SecurityException("Not authorized to update repair tickets for another school.");
        }

        String finalDamage = damageCode != null ? damageCode : pre.currentDamage();
        String finalSeverity = severity != null ? severity : pre.currentSeverity();
        Instant now = clock.instant();
        Instant effectiveSentAt = req.sentToVendorOn() != null
                ? req.sentToVendorOn().atStartOfDay(ZoneOffset.UTC).toInstant()
                : ("sent_to_vendor".equals(targetStatus) && pre.sentAt() == null ? now : pre.sentAt());
        Instant effectiveReturnedAt = req.returnedFromVendorOn() != null
                ? req.returnedFromVendorOn().atStartOfDay(ZoneOffset.UTC).toInstant()
                : ("repaired_ready".equals(targetStatus) && effectiveSentAt != null && pre.returnedAt() == null ? now : pre.returnedAt());

        boolean isClosing = "closed".equals(targetStatus) || "cancelled".equals(targetStatus)
                || "unrepairable_retired".equals(targetStatus);

        record ClosedWebhookInfo(String tag, String serial, String swapTag) {}
        ClosedWebhookInfo closedInfo = locks.withTransactionLock(ds, "asset:" + pre.assetId(), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    AssetRow asset = findAssetById(jdbc, pre.assetId()).orElseThrow();
                    jdbc.sql("""
                            UPDATE dbo.asset_repair_tickets
                            SET status = ?,
                                damage_code = ?,
                                severity = ?,
                                assigned_tech_user_id = ?,
                                vendor_name = ?,
                                rma_number = ?,
                                sent_to_vendor_at = ?,
                                returned_from_vendor_at = ?,
                                diagnosis_notes = ?,
                                resolution_notes = ?,
                                closed_at = CASE WHEN ? = 1 THEN COALESCE(closed_at, SYSUTCDATETIME()) ELSE NULL END,
                                closed_by_user_id = CASE WHEN ? = 1 THEN COALESCE(closed_by_user_id, ?) ELSE NULL END,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(
                                    targetStatus,
                                    finalDamage,
                                    finalSeverity,
                                    nullableLong(req.assignedTechUserId()),
                                    nullableText(clean(req.vendorName())),
                                    nullableText(clean(req.rmaNumber())),
                                    nullableUtcTimestamp(effectiveSentAt),
                                    nullableUtcTimestamp(effectiveReturnedAt),
                                    nullableText(clean(req.diagnosisNotes())),
                                    nullableText(clean(req.resolutionNotes())),
                                    isClosing ? 1 : 0,
                                    isClosing ? 1 : 0,
                                    actorUserId,
                                    ticketId)
                            .update();

                    if ("unrepairable_retired".equals(targetStatus) && !"retired".equals(asset.lifecycleState())) {
                        jdbc.sql("""
                                UPDATE dbo.assets
                                SET lifecycle_state = N'retired', retired_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                                .param(asset.id())
                                .update();
                        jdbc.sql("""
                                INSERT INTO dbo.asset_custody_events (
                                    asset_id, repair_ticket_id, student_id, school_id, event_type,
                                    from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                ) VALUES (?, ?, ?, ?, N'retired', ?, N'retired', N'damaged', 0, ?, ?)
                                """)
                                .params(asset.id(), ticketId, nullableLong(pre.studentId()), pre.schoolId(),
                                        asset.lifecycleState(), actorUserId,
                                        "Retired unrepairable device · ticket " + pre.number())
                                .update();
                    } else if (("closed".equals(targetStatus) || "cancelled".equals(targetStatus))
                            && !"closed".equals(pre.currentStatus()) && !"cancelled".equals(pre.currentStatus())) {
                        String nextState = asset.lifecycleState();
                        if ("in_repair".equals(asset.lifecycleState())) {
                            boolean stillOpen = findOpenCustody(jdbc, asset.id()).isPresent();
                            nextState = stillOpen ? "checked_out" : "in_stock";
                            jdbc.sql("""
                                    UPDATE dbo.assets
                                    SET lifecycle_state = ?, condition_grade = N'good', updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(nextState, asset.id())
                                    .update();
                        }
                        jdbc.sql("""
                                INSERT INTO dbo.asset_custody_events (
                                    asset_id, repair_ticket_id, student_id, school_id, event_type,
                                    from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                ) VALUES (?, ?, ?, ?, N'repair_closed', ?, ?, N'good', 0, ?, ?)
                                """)
                                .params(asset.id(), ticketId, nullableLong(pre.studentId()), pre.schoolId(),
                                        asset.lifecycleState(), nextState, actorUserId,
                                        truncate("Closed repair ticket " + pre.number() + " (" + repairStatusLabel(targetStatus) + ")", 400))
                                .update();
                    }

                    String swapTag = pre.swapLoanerAssetId() == null ? null
                            : jdbc.sql("SELECT asset_tag FROM dbo.assets WHERE id = ?")
                                    .param(pre.swapLoanerAssetId())
                                    .query(String.class)
                                    .optional()
                                    .orElse(null);
                    return isClosing ? new ClosedWebhookInfo(asset.assetTag(), asset.serialNumber(), swapTag) : null;
                }));

        if (closedInfo != null) {
            emitRepairWebhook(ds, "asset.repair_closed", pre.number(), closedInfo.tag(), closedInfo.serial(),
                    finalDamage, targetStatus, closedInfo.swapTag());
        }

        return loadRepairDetail(ds, actorUserId, ticketId).orElseThrow();
    }

    // ---- 3. 1-Transaction Atomic Loaner-Swap & Swap-Back ------------------------------------------------

    public LoanerSwapResult loanerSwap(DataSource ds, long actorUserId, LoanerSwapRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        long startedNs = System.nanoTime();
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canKioskScan() || desk.canManageRepairs())) {
            throw new SecurityException("Not authorized to perform loaner swaps.");
        }

        String brokenCode = clean(req.brokenAssetBarcode());
        String loanerCode = clean(req.loanerAssetBarcode());
        if (brokenCode == null || loanerCode == null) {
            return swapError("INVALID_BARCODE", "Scan both the broken device and a pool loaner.", "", startedNs);
        }
        String damageCode = cleanLower(req.damageCode());
        if (damageCode == null || !AssetModels.VALID_DAMAGE_CODES.contains(damageCode)) {
            damageCode = "cracked_screen";
        }
        String severity = cleanLower(req.severity());
        if (severity == null || !VALID_SEVERITIES.contains(severity)) {
            severity = "moderate";
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        Optional<AssetRow> brokenOpt = findAssetByBarcode(preJdbc, brokenCode);
        if (brokenOpt.isEmpty()) {
            return swapError("ASSET_NOT_FOUND", "Broken device not found: " + brokenCode, "", startedNs);
        }
        Optional<AssetRow> loanerOpt = findAssetByBarcode(preJdbc, loanerCode);
        if (loanerOpt.isEmpty()) {
            return swapError("LOANER_NOT_FOUND", "Loaner device not found: " + loanerCode, "", startedNs);
        }
        AssetRow preBroken = brokenOpt.get();
        AssetRow preLoaner = loanerOpt.get();
        if (preBroken.id() == preLoaner.id()) {
            return swapError("SAME_ASSET", "Loaner must be a different device than the broken asset.", "", startedNs);
        }
        if (!desk.allowsSchool(preBroken.currentSchoolId()) || !desk.allowsSchool(preLoaner.currentSchoolId())) {
            throw new SecurityException("Not authorized for one or both assets' schools.");
        }

        long firstLockId = Math.min(preBroken.id(), preLoaner.id());
        long secondLockId = Math.max(preBroken.id(), preLoaner.id());
        final String finalDamage = damageCode;
        final String finalSeverity = severity;

        LoanerSwapResult result = locks.withTransactionLock(ds, "asset:" + firstLockId, LOCK_SECONDS, outerJdbc ->
                locks.withTransactionLock(ds, "asset:" + secondLockId, LOCK_SECONDS, jdbc ->
                        runAudited(ds, actorUserId, () -> {
                            AssetRow broken = findAssetById(jdbc, preBroken.id()).orElseThrow();
                            AssetRow loaner = findAssetById(jdbc, preLoaner.id()).orElseThrow();

                            Optional<OpenCustodyRow> brokenOpenOpt = findOpenCustody(jdbc, broken.id());
                            if (brokenOpenOpt.isEmpty() || brokenOpenOpt.get().studentId() == null) {
                                return swapError("NOT_CHECKED_OUT",
                                        broken.assetTag() + " has no active student assignment",
                                        "Scan the student's active device first.", startedNs);
                            }
                            if (!loaner.loanerPool()) {
                                return swapError("NOT_LOANER_POOL",
                                        loaner.assetTag() + " is not in the loaner pool",
                                        "Select a device flagged as a pool loaner.", startedNs);
                            }
                            if (!"in_stock".equals(loaner.lifecycleState()) || findOpenCustody(jdbc, loaner.id()).isPresent()) {
                                return swapError("LOANER_UNAVAILABLE",
                                        loaner.assetTag() + " is not available in stock",
                                        "Scan an available pool loaner.", startedNs);
                            }

                            OpenCustodyRow brokenOpen = brokenOpenOpt.get();
                            long studentId = brokenOpen.studentId();
                            long schoolId = brokenOpen.schoolId();
                            long syId = requireCurrentSchoolYearId(jdbc);
                            LocalDate dueOn = req.loanerDueOn() != null
                                    ? req.loanerDueOn()
                                    : LocalDate.now(clock.withZone(districtZone)).plusDays(14);

                            // 1. Return broken primary asset & mark in_repair.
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
                                    SET lifecycle_state = N'in_repair',
                                        condition_grade = N'damaged',
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .param(broken.id())
                                    .update();

                            // 2. Check out pool loaner to the same student.
                            long loanerAssignId = jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.asset_assignments (
                                        asset_id, student_id, staff_user_id, school_id, school_year_id,
                                        assignment_kind, checked_out_by_user_id, due_on,
                                        charger_issued, case_issued, clearance_status, notes
                                    ) VALUES (?, ?, NULL, ?, ?, N'repair_swap_loaner', ?, ?, 0, 0, N'none', ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                                    .params(loaner.id(), studentId, schoolId, syId, actorUserId,
                                            Date.valueOf(dueOn),
                                            truncate("Swap loaner for " + broken.assetTag(), 500))
                                    .query(Long.class)
                                    .single();
                            jdbc.sql("""
                                    UPDATE dbo.assets
                                    SET lifecycle_state = N'loaner',
                                        current_school_id = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(schoolId, loaner.id())
                                    .update();

                            // 3. Open repair ticket linked to swap_loaner_asset_id & swap_loaner_assignment_id.
                            String ticketNumber = nextTicketNumber(jdbc);
                            long ticketId = jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.asset_repair_tickets (
                                        ticket_number, asset_id, assignment_id, student_id, school_id,
                                        damage_code, severity, status, reported_by_user_id,
                                        swap_loaner_asset_id, swap_loaner_assignment_id, diagnosis_notes
                                    ) VALUES (?, ?, ?, ?, ?, ?, ?, N'open', ?, ?, ?, ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                                    .params(ticketNumber, broken.id(), brokenOpen.assignmentId(), studentId, schoolId,
                                            finalDamage, finalSeverity, actorUserId, loaner.id(), loanerAssignId,
                                            nullableText(clean(req.notes())))
                                    .query(Long.class)
                                    .single();

                            // 4. Append immutable custody events for BOTH devices inside the single transaction.
                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                        from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, ?, ?, ?, N'loaner_swapped_out', ?, N'in_repair', N'damaged', 1, ?, ?)
                                    """)
                                    .params(broken.id(), brokenOpen.assignmentId(), ticketId, studentId, schoolId,
                                            broken.lifecycleState(), actorUserId,
                                            truncate("Swapped for loaner " + loaner.assetTag() + " · ticket " + ticketNumber, 400))
                                    .update();
                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                        from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, ?, ?, ?, N'loaner_swapped_out', N'in_stock', N'loaner', ?, 1, ?, ?)
                                    """)
                                    .params(loaner.id(), loanerAssignId, ticketId, studentId, schoolId,
                                            loaner.conditionGrade(), actorUserId,
                                            truncate("Issued as swap loaner to " + brokenOpen.holderName() + " · ticket " + ticketNumber, 400))
                                    .update();

                            return new LoanerSwapResult(
                                    true, "LOANER_SWAPPED",
                                    "Loaner swapped · " + broken.assetTag() + " in repair · " + loaner.assetTag() + " to " + brokenOpen.holderName(),
                                    "Ticket " + ticketNumber + " · " + AssetModels.damageCodeLabel(finalDamage),
                                    elapsedMs(startedNs),
                                    broken.id(), broken.assetTag(), loaner.id(), loaner.assetTag(),
                                    loanerAssignId, studentId, brokenOpen.holderName(), ticketId, ticketNumber);
                        })));

        if (result.ok()) {
            emitRepairWebhook(ds, "asset.repair_opened", result.repairTicketNumber(),
                    result.brokenAssetTag(), preBroken.serialNumber(), finalDamage, "open", result.loanerAssetTag());
        }
        return result;
    }

    /**
     * Atomically returns the temporary swap loaner to stock, re-issues the repaired primary asset to the student,
     * closes the repair ticket, and appends {@code loaner_swapped_back} custody events for both devices.
     *
     * <p>Accepts either an explicit {@code repairTicketId} OR a {@code primaryAssetBarcode} / {@code loanerAssetBarcode}
     * pair so kiosk technicians never have to look up numeric ticket IDs.
     */
    public LoanerSwapBackResult swapBack(
            DataSource ds,
            long actorUserId,
            Long repairTicketId,
            String primaryAssetBarcode,
            String loanerAssetBarcode,
            String resolutionNotes) {
        Objects.requireNonNull(ds, "ds");
        long startedNs = System.nanoTime();
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canKioskScan() || desk.canManageRepairs())) {
            throw new SecurityException("Not authorized to perform loaner swap-backs.");
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        Optional<InternalSwapTicket> ticketOpt = Optional.empty();
        if (repairTicketId != null && repairTicketId > 0) {
            ticketOpt = findTicketById(preJdbc, repairTicketId);
        } else {
            String primaryCode = clean(primaryAssetBarcode);
            String loanerCode = clean(loanerAssetBarcode);
            if (primaryCode != null) {
                Optional<AssetRow> primaryAsset = findAssetByBarcode(preJdbc, primaryCode);
                if (primaryAsset.isPresent()) {
                    ticketOpt = findOpenSwapTicketByPrimary(preJdbc, primaryAsset.get().id());
                }
            }
            if (ticketOpt.isEmpty() && loanerCode != null) {
                Optional<AssetRow> loanerAsset = findAssetByBarcode(preJdbc, loanerCode);
                if (loanerAsset.isPresent()) {
                    ticketOpt = findOpenSwapTicketByLoaner(preJdbc, loanerAsset.get().id());
                }
            }
        }

        if (ticketOpt.isEmpty()) {
            return swapBackError("TICKET_NOT_FOUND",
                    "No open loaner-swap ticket matched those devices",
                    "Scan the repaired primary device or the returning swap loaner.", startedNs);
        }
        InternalSwapTicket preTicket = ticketOpt.get();
        if (!desk.allowsSchool(preTicket.schoolId())) {
            throw new SecurityException("Not authorized for this repair ticket's school.");
        }
        if (preTicket.swapLoanerAssetId() == null || preTicket.studentId() == null) {
            return swapBackError("NO_SWAP_LOANER",
                    "Ticket " + preTicket.number() + " does not have an active student swap loaner", "", startedNs);
        }
        if ("closed".equals(preTicket.status()) || "cancelled".equals(preTicket.status())) {
            return swapBackError("ALREADY_CLOSED",
                    "Ticket " + preTicket.number() + " is already " + preTicket.status(), "", startedNs);
        }

        long firstLockId = Math.min(preTicket.primaryAssetId(), preTicket.swapLoanerAssetId());
        long secondLockId = Math.max(preTicket.primaryAssetId(), preTicket.swapLoanerAssetId());

        LoanerSwapBackResult result = locks.withTransactionLock(ds, "asset:" + firstLockId, LOCK_SECONDS, outerJdbc ->
                locks.withTransactionLock(ds, "asset:" + secondLockId, LOCK_SECONDS, jdbc ->
                        runAudited(ds, actorUserId, () -> {
                            AssetRow primary = findAssetById(jdbc, preTicket.primaryAssetId()).orElseThrow();
                            AssetRow loaner = findAssetById(jdbc, preTicket.swapLoanerAssetId()).orElseThrow();

                            // If technician scanned a specific loaner barcode, confirm it matches the ticket's loaner.
                            String scannedLoaner = clean(loanerAssetBarcode);
                            if (scannedLoaner != null
                                    && !scannedLoaner.equalsIgnoreCase(loaner.assetTag())
                                    && (loaner.serialNumber() == null || !scannedLoaner.equalsIgnoreCase(loaner.serialNumber()))) {
                                return swapBackError("LOANER_MISMATCH",
                                        "Expected swap loaner " + loaner.assetTag() + " for ticket " + preTicket.number(),
                                        "Scanned " + scannedLoaner + " instead.", startedNs);
                            }

                            record StuInfo(long id, String name, long schoolId) {}
                            StuInfo student = jdbc.sql("""
                                    SELECT id, first_name, preferred_first_name, last_name, school_id
                                    FROM dbo.students
                                    WHERE id = ?
                                    """)
                                    .param(preTicket.studentId())
                                    .query((rs, n) -> new StuInfo(
                                            rs.getLong("id"),
                                            formatStudentName(rs.getString("first_name"),
                                                    rs.getString("preferred_first_name"), rs.getString("last_name")),
                                            rs.getLong("school_id")))
                                    .single();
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
                                    SET lifecycle_state = N'in_stock',
                                        condition_grade = N'good',
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .param(loaner.id())
                                    .update();

                            // 2. Re-assign repaired primary device to student.
                            jdbc.sql("""
                                    UPDATE dbo.asset_assignments
                                    SET returned_at = SYSUTCDATETIME(),
                                        returned_by_user_id = ?,
                                        return_condition = N'good',
                                        updated_at = SYSUTCDATETIME()
                                    WHERE asset_id = ? AND returned_at IS NULL
                                    """)
                                    .params(actorUserId, primary.id())
                                    .update();

                            long newAssignId = jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.asset_assignments (
                                        asset_id, student_id, staff_user_id, school_id, school_year_id,
                                        assignment_kind, checked_out_by_user_id, charger_issued, case_issued,
                                        clearance_status, notes
                                    ) VALUES (?, ?, NULL, ?, ?, N'primary_1to1', ?, 0, 0, N'none', ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                                    .params(primary.id(), student.id(), student.schoolId(), syId, actorUserId,
                                            truncate("Re-issued after repair " + preTicket.number(), 500))
                                    .query(Long.class)
                                    .single();

                            jdbc.sql("""
                                    UPDATE dbo.assets
                                    SET lifecycle_state = N'checked_out',
                                        condition_grade = N'good',
                                        current_school_id = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(student.schoolId(), primary.id())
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
                                    .params(nullableText(clean(resolutionNotes)), actorUserId, preTicket.id())
                                    .update();

                            // 4. Append dual loaner_swapped_back custody events.
                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                        from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, ?, ?, ?, N'loaner_swapped_back', N'loaner', N'in_stock', N'good', 1, ?, ?)
                                    """)
                                    .params(loaner.id(), nullableLong(preTicket.swapLoanerAssignId()), preTicket.id(),
                                            student.id(), student.schoolId(), actorUserId,
                                            truncate("Returned swap loaner on swap-back · " + preTicket.number(), 400))
                                    .update();

                            jdbc.sql("""
                                    INSERT INTO dbo.asset_custody_events (
                                        asset_id, assignment_id, repair_ticket_id, student_id, school_id, event_type,
                                        from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                                    ) VALUES (?, ?, ?, ?, ?, N'loaner_swapped_back', ?, N'checked_out', N'good', 1, ?, ?)
                                    """)
                                    .params(primary.id(), newAssignId, preTicket.id(), student.id(), student.schoolId(),
                                            primary.lifecycleState(), actorUserId,
                                            truncate("Re-issued repaired device to " + student.name() + " · " + preTicket.number(), 400))
                                    .update();

                            return new LoanerSwapBackResult(
                                    true, "LOANER_SWAPPED_BACK",
                                    "Swap-back complete · " + loaner.assetTag() + " returned · " + primary.assetTag() + " re-issued to " + student.name(),
                                    "Ticket " + preTicket.number() + " closed",
                                    elapsedMs(startedNs),
                                    primary.id(), primary.assetTag(), loaner.id(), loaner.assetTag(),
                                    newAssignId, student.id(), student.name(), preTicket.id(), preTicket.number());
                        })));

        if (result.ok()) {
            String serial = findAssetById(preJdbc, preTicket.primaryAssetId()).map(AssetRow::serialNumber).orElse(null);
            emitRepairWebhook(ds, "asset.repair_closed", preTicket.number(),
                    result.primaryAssetTag(), serial, preTicket.damageCode(), "closed", result.loanerAssetTag());
        }
        return result;
    }

    // ---- 4. Damage Assessment & Live FeesAssetFeeBridge / Offline Settlement ----------------------------

    public DamageAssessmentView assessDamage(
            DataSource ds, long actorUserId, long ticketId, AssessDamageRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.requireDamageAssess(ds, actorUserId);

        String coverage = cleanLower(req.coverageType());
        if (coverage == null || !AssetModels.VALID_COVERAGE_TYPES.contains(coverage)) {
            throw new IllegalArgumentException("Choose a valid damage coverage type.");
        }
        if (req.assessedAmountCents() < 0 || req.waivedAmountCents() < 0
                || req.waivedAmountCents() > req.assessedAmountCents()) {
            throw new IllegalArgumentException("Waived amount must be between $0.00 and the assessed amount.");
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        record TicketRef(long id, String number, long assetId, String assetTag, Long assignmentId,
                         Long studentId, long schoolId, String damageCode) {}
        TicketRef ticket = preJdbc.sql("""
                SELECT rt.id, rt.ticket_number, rt.asset_id, a.asset_tag, rt.assignment_id,
                       rt.student_id, rt.school_id, rt.damage_code
                FROM dbo.asset_repair_tickets AS rt
                JOIN dbo.assets AS a ON a.id = rt.asset_id
                WHERE rt.id = ?
                """)
                .param(ticketId)
                .query((rs, n) -> {
                    long asgnId = rs.getLong("assignment_id");
                    boolean asgnNull = rs.wasNull();
                    long stId = rs.getLong("student_id");
                    boolean stNull = rs.wasNull();
                    return new TicketRef(
                            rs.getLong("id"), rs.getString("ticket_number"), rs.getLong("asset_id"),
                            rs.getString("asset_tag"), asgnNull ? null : asgnId,
                            stNull ? null : stId, rs.getLong("school_id"), rs.getString("damage_code"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Repair ticket not found."));

        if (!desk.allowsSchool(ticket.schoolId())) {
            throw new SecurityException("Not authorized to assess damage for another school.");
        }
        if (ticket.studentId() == null) {
            throw new IllegalArgumentException("This repair ticket is not linked to a student.");
        }

        String rawReason = cleanLower(req.assessmentReason());
        if (rawReason == null) {
            rawReason = ticket.damageCode();
        }
        String reason = VALID_ASSESSMENT_REASONS.contains(rawReason) ? rawReason : "other";
        int assessed = req.assessedAmountCents();
        int waived = req.waivedAmountCents();
        if (("manufacturer_warranty".equals(coverage)
                || "normal_wear_waived".equals(coverage)
                || "police_report_waived".equals(coverage)) && waived == 0) {
            waived = assessed;
        }
        int billable = assessed - waived;
        String policeReport = clean(req.policeReportNumber());
        String notes = clean(req.notes());

        final int finalWaived = waived;
        long assessmentId = locks.withTransactionLock(ds, "asset:" + ticket.assetId(), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    long syId = requireCurrentSchoolYearId(jdbc);
                    Integer adpIncident = null;
                    if ("accidental_damage_plan".equals(coverage)) {
                        int prior = jdbc.sql("""
                                SELECT COUNT(*)
                                FROM dbo.asset_damage_assessments
                                WHERE student_id = ? AND school_year_id = ? AND coverage_type = N'accidental_damage_plan'
                                """)
                                .params(ticket.studentId(), syId)
                                .query(Integer.class)
                                .optional()
                                .orElse(0);
                        adpIncident = Math.min(20, prior + 1);
                    }

                    boolean feesBridgeSetting = jdbc.sql("SELECT fees_bridge_enabled FROM dbo.asset_district_settings WHERE id = 1")
                            .query(Boolean.class)
                            .optional()
                            .orElse(true);

                    String initialSync;
                    if (billable <= 0) {
                        initialSync = finalWaived > 0 ? "waived" : "none";
                    } else if (!feesBridgeSetting || !feeBridge.isFeesModuleActive(ds)) {
                        initialSync = "fees_module_inactive";
                    } else {
                        initialSync = "pending_bridge";
                    }

                    long id = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.asset_damage_assessments (
                                repair_ticket_id, assignment_id, asset_id, student_id, school_id, school_year_id,
                                assessment_reason, coverage_type, adp_incident_number, police_report_number,
                                assessed_amount_cents, waived_amount_cents, billable_amount_cents,
                                fee_sync_status, notes, assessed_by_user_id, waived_by_user_id
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(
                                    ticket.id(),
                                    nullableLong(ticket.assignmentId()),
                                    ticket.assetId(),
                                    ticket.studentId(),
                                    ticket.schoolId(),
                                    syId,
                                    reason,
                                    coverage,
                                    adpIncident == null ? new SqlParameterValue(Types.TINYINT, null) : adpIncident,
                                    nullableText(policeReport),
                                    assessed,
                                    finalWaived,
                                    billable,
                                    initialSync,
                                    nullableText(notes),
                                    actorUserId,
                                    finalWaived > 0 ? actorUserId : new SqlParameterValue(Types.BIGINT, null))
                            .query(Long.class)
                            .single();

                    if ("pending_bridge".equals(initialSync)) {
                        String chargeDesc = "Asset damage · " + ticket.assetTag() + " · "
                                + AssetModels.damageCodeLabel(reason) + " (" + ticket.number() + ")";
                        Optional<PostedFeeCharge> posted = feeBridge.postCharge(ds, new FeeChargeRequest(
                                id, ticket.studentId(), ticket.schoolId(), syId,
                                reason, chargeDesc, billable, actorUserId));
                        if (posted.isPresent()) {
                            jdbc.sql("""
                                    UPDATE dbo.asset_damage_assessments
                                    SET fee_sync_status = N'posted_to_fees',
                                        external_fee_charge_id = ?,
                                        fee_synced_at = SYSUTCDATETIME(),
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(posted.get().externalFeeChargeId(), id)
                                    .update();
                        } else {
                            jdbc.sql("""
                                    UPDATE dbo.asset_damage_assessments
                                    SET fee_sync_status = N'fees_module_inactive',
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .param(id)
                                    .update();
                        }
                    }
                    return id;
                }));

        return loadAssessmentById(preJdbc, assessmentId).orElseThrow();
    }

    /**
     * Settles an existing damage assessment via {@code paid_offline} (when Fees is inactive) or {@code waive}
     * (voiding the bridged Fees obligation if one was posted).
     */
    public DamageAssessmentView settleDamageAssessment(
            DataSource ds, long actorUserId, long ticketId, long assessmentId, String settlementAction, String note) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireDamageAssess(ds, actorUserId);
        String action = cleanLower(settlementAction);
        if (!"paid_offline".equals(action) && !"waive".equals(action)) {
            throw new IllegalArgumentException("Settlement action must be 'paid_offline' or 'waive'.");
        }

        JdbcClient preJdbc = JdbcClient.create(ds);
        record AssessRow(long id, Long repairTicketId, long assetId, long schoolId, int assessedCents,
                         String feeSyncStatus, Long externalFeeChargeId) {}
        AssessRow row = preJdbc.sql("""
                SELECT id, repair_ticket_id, asset_id, school_id, assessed_amount_cents,
                       fee_sync_status, external_fee_charge_id
                FROM dbo.asset_damage_assessments
                WHERE id = ?
                """)
                .param(assessmentId)
                .query((rs, n) -> {
                    long rtId = rs.getLong("repair_ticket_id");
                    boolean rtNull = rs.wasNull();
                    long extId = rs.getLong("external_fee_charge_id");
                    boolean extNull = rs.wasNull();
                    return new AssessRow(
                            rs.getLong("id"), rtNull ? null : rtId, rs.getLong("asset_id"),
                            rs.getLong("school_id"), rs.getInt("assessed_amount_cents"),
                            rs.getString("fee_sync_status"), extNull ? null : extId);
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Damage assessment not found."));

        if (ticketId > 0 && row.repairTicketId() != null && !row.repairTicketId().equals(ticketId)) {
            throw new IllegalArgumentException("Damage assessment does not belong to this repair ticket.");
        }
        if (!desk.allowsSchool(row.schoolId())) {
            throw new SecurityException("Not authorized for this assessment's school.");
        }

        String cleanNote = clean(note);
        locks.withTransactionLock(ds, "asset:" + row.assetId(), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    if ("paid_offline".equals(action)) {
                        if ("posted_to_fees".equals(row.feeSyncStatus())) {
                            throw new IllegalArgumentException(
                                    "Charges posted to Fees must be collected in the Fees cashier workspace.");
                        }
                        jdbc.sql("""
                                UPDATE dbo.asset_damage_assessments
                                SET fee_sync_status = N'paid_offline',
                                    notes = COALESCE(?, notes),
                                    updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)
                                .params(nullableText(cleanNote), assessmentId)
                                .update();
                    } else {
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
                                .params(actorUserId, nullableText(cleanNote), assessmentId)
                                .update();
                        if (row.externalFeeChargeId() != null && feeBridge.isFeesModuleActive(ds)) {
                            feeBridge.voidCharge(ds, row.externalFeeChargeId(),
                                    cleanNote != null ? cleanNote : "Damage assessment waived in Assets",
                                    actorUserId);
                        }
                    }
                    return null;
                }));

        return loadAssessmentById(preJdbc, assessmentId).orElseThrow();
    }

    // ---- 5. Lost/Stolen Marking (Device-Only FERPA-Minimized Webhook) & Delivery Audit ------------------

    /**
     * Marks an asset {@code lost} or {@code stolen}, records append-only custody events, and enqueues a
     * FERPA-minimized {@code asset.marked_lost_or_stolen} outbound webhook via {@link WebhookService}
     * carrying ONLY device identifiers ({@code asset_id}, {@code asset_tag}, {@code serial_number},
     * {@code category}, {@code mdm_platform}, {@code mdm_device_id}, {@code school_code}) — zero student
     * name, date of birth, email, or home address.
     */
    public List<WebhookService.QueuedWebhookDelivery> markLostOrStolen(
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
            throw new IllegalArgumentException("Target state must be 'lost' or 'stolen'.");
        }

        Map<String, Object> webhookPayload = locks.withTransactionLock(ds, "asset:" + assetId, LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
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
                                        truncate("Requested remote disable for " + asset.tag(), 400))
                                .update();
                    }

                    // Strict FERPA-minimized device-only payload: ZERO student name, DOB, email, or address.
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
            return webhookService.enqueueEvent(ds, "asset.marked_lost_or_stolen", webhookPayload);
        }
        return List.of();
    }

    public List<LostStolenWebhookRow> listAssetWebhooks(
            DataSource ds, long actorUserId, String eventTypeFilter, String statusFilter, String query, int limit) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canMdmSync() || desk.canMdmDeviceActions())) {
            throw new SecurityException("Not authorized to view asset webhook delivery audit.");
        }
        int capped = Math.max(1, Math.min(limit, 200));
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (:lim)
                    d.id, d.webhook_endpoint_id, e.name AS endpoint_name, e.url AS endpoint_url,
                    d.event_id, d.event_type, d.payload_json, d.status, d.attempt_count,
                    d.last_http_status, d.last_error_code, d.created_at, d.delivered_at
                FROM dbo.webhook_deliveries AS d
                JOIN dbo.webhook_endpoints AS e ON e.id = d.webhook_endpoint_id
                WHERE d.event_type LIKE N'asset.%'
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("lim", capped);

        String ev = clean(eventTypeFilter);
        if (ev != null && !"all".equalsIgnoreCase(ev)) {
            sql.append(" AND d.event_type = :eventType");
            params.put("eventType", ev);
        }
        String st = cleanLower(statusFilter);
        if (st != null && !"all".equals(st)) {
            if ("failed".equals(st)) {
                sql.append(" AND d.status = N'dead_letter'");
            } else if ("pending".equals(st)) {
                sql.append(" AND d.status IN (N'pending', N'retrying')");
            } else {
                sql.append(" AND d.status = :status");
                params.put("status", st);
            }
        }
        String q = clean(query);
        if (q != null) {
            sql.append(" AND (d.payload_json LIKE :q OR e.name LIKE :q OR e.url LIKE :q)");
            params.put("q", "%" + q + "%");
        }
        sql.append(" ORDER BY d.created_at DESC, d.id DESC");

        return bindParams(JdbcClient.create(ds), sql.toString(), params)
                .query((rs, n) -> {
                    int httpVal = rs.getInt("last_http_status");
                    boolean httpNull = rs.wasNull();
                    Timestamp createdTs = rs.getTimestamp("created_at");
                    Timestamp deliveredTs = rs.getTimestamp("delivered_at");
                    String payloadJson = rs.getString("payload_json");
                    String assetTag = extractJsonDataField(payloadJson, "asset_tag");
                    String serial = extractJsonDataField(payloadJson, "serial_number");
                    String mdmDeviceId = extractJsonDataField(payloadJson, "mdm_device_id");
                    String newState = extractJsonDataField(payloadJson, "new_state");
                    return new LostStolenWebhookRow(
                            rs.getLong("id"),
                            rs.getLong("webhook_endpoint_id"),
                            rs.getString("endpoint_name"),
                            rs.getString("endpoint_url"),
                            rs.getString("event_id"),
                            rs.getString("event_type"),
                            assetTag,
                            serial,
                            mdmDeviceId,
                            newState,
                            rs.getString("status"),
                            rs.getInt("attempt_count"),
                            httpNull ? null : httpVal,
                            rs.getString("last_error_code"),
                            payloadJson,
                            createdTs == null ? null : createdTs.toInstant(),
                            deliveredTs == null ? null : deliveredTs.toInstant());
                })
                .list();
    }

    public WebhookAuditKpis loadWebhookAuditKpis(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canMdmSync() || desk.canMdmDeviceActions())) {
            throw new SecurityException("Not authorized to view asset webhook delivery audit.");
        }
        Instant since30d = clock.instant().minus(30, ChronoUnit.DAYS);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT
                            SUM(CASE WHEN status = N'delivered' AND created_at >= ? THEN 1 ELSE 0 END) AS deliv,
                            SUM(CASE WHEN status IN (N'pending', N'retrying') THEN 1 ELSE 0 END) AS pend,
                            SUM(CASE WHEN status = N'dead_letter' THEN 1 ELSE 0 END) AS fail_cnt,
                            SUM(CASE WHEN event_type = N'asset.marked_lost_or_stolen' AND created_at >= ? THEN 1 ELSE 0 END) AS ls_cnt
                        FROM dbo.webhook_deliveries
                        WHERE event_type LIKE N'asset.%'
                        """)
                .params(LocalDateTime.ofInstant(since30d, ZoneOffset.UTC),
                        LocalDateTime.ofInstant(since30d, ZoneOffset.UTC))
                .query((rs, n) -> {
                    long deliv = rs.getLong("deliv");
                    boolean delivNull = rs.wasNull();
                    long pend = rs.getLong("pend");
                    boolean pendNull = rs.wasNull();
                    long fail = rs.getLong("fail_cnt");
                    boolean failNull = rs.wasNull();
                    long ls = rs.getLong("ls_cnt");
                    boolean lsNull = rs.wasNull();
                    return new WebhookAuditKpis(
                            delivNull ? 0L : deliv,
                            pendNull ? 0L : pend,
                            failNull ? 0L : fail,
                            lsNull ? 0L : ls);
                })
                .optional()
                .orElse(new WebhookAuditKpis(0, 0, 0, 0));
    }

    public void retryAssetWebhook(DataSource ds, long actorUserId, long deliveryId) {
        Objects.requireNonNull(ds, "ds");
        access.requireMdmSync(ds, actorUserId);
        int updated = runAudited(ds, actorUserId, () -> JdbcClient.create(ds)
                .sql("""
                        UPDATE dbo.webhook_deliveries
                        SET status = N'pending',
                            next_attempt_at = SYSUTCDATETIME(),
                            last_error_code = NULL
                        WHERE id = ?
                          AND event_type LIKE N'asset.%'
                          AND status IN (N'dead_letter', N'retrying')
                        """)
                .param(deliveryId)
                .update());
        if (updated == 0) {
            throw new IllegalArgumentException("Asset webhook delivery is not eligible for retry.");
        }
    }

    // ---- Internal Helpers -------------------------------------------------------------------------------

    private void emitRepairWebhook(
            DataSource ds, String eventType, String ticketNumber, String assetTag, String serialNumber,
            String damageCode, String status, String swapLoanerTag) {
        if (webhookService == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ticket_number", ticketNumber);
        payload.put("asset_tag", assetTag);
        payload.put("serial_number", serialNumber);
        payload.put("damage_code", damageCode);
        payload.put("status", status);
        payload.put("swap_loaner_asset_tag", swapLoanerTag);
        payload.put("occurred_at", clock.instant().toString());
        webhookService.enqueueEvent(ds, eventType, payload);
    }

    private AdpCoverageSummary buildAdpCoverageSummary(
            JdbcClient jdbc, Long studentId, String damageCode, int defaultReplCents, int defaultChgCents) {
        record AdpCfg(boolean enabled, int covered, int deductible) {}
        AdpCfg cfg = jdbc.sql("""
                SELECT adp_enabled, adp_annual_incidents_covered, adp_deductible_cents
                FROM dbo.asset_district_settings
                WHERE id = 1
                """)
                .query((rs, n) -> new AdpCfg(
                        rs.getBoolean("adp_enabled"),
                        rs.getInt("adp_annual_incidents_covered"),
                        rs.getInt("adp_deductible_cents")))
                .optional()
                .orElse(new AdpCfg(false, 1, 0));

        boolean enrolled = false;
        int prior = 0;
        if (studentId != null) {
            long syId = jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                    .query(Long.class).optional().orElse(-1L);
            if (syId > 0) {
                enrolled = jdbc.sql("""
                        SELECT adp_enrolled FROM dbo.asset_agreements
                        WHERE student_id = ? AND school_year_id = ?
                        """)
                        .params(studentId, syId)
                        .query(Boolean.class)
                        .optional()
                        .orElse(false);
                prior = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.asset_damage_assessments
                        WHERE student_id = ? AND school_year_id = ? AND coverage_type = N'accidental_damage_plan'
                        """)
                        .params(studentId, syId)
                        .query(Integer.class)
                        .optional()
                        .orElse(0);
            }
        }
        int suggested;
        if ("missing_charger".equals(damageCode)) {
            suggested = Math.max(0, defaultChgCents);
        } else if ("cracked_screen".equals(damageCode) || "missing_keys".equals(damageCode)
                || "broken_hinge".equals(damageCode)) {
            suggested = defaultReplCents > 0 ? Math.min(defaultReplCents, Math.max(3500, defaultReplCents / 4)) : 4500;
        } else {
            suggested = Math.max(0, defaultReplCents);
        }
        return new AdpCoverageSummary(cfg.enabled(), enrolled, cfg.covered(), prior, prior + 1, cfg.deductible(), suggested);
    }

    private List<DamageAssessmentView> loadAssessmentsForTicket(JdbcClient jdbc, long ticketId) {
        return jdbc.sql("""
                SELECT da.id, da.repair_ticket_id, da.assignment_id, da.asset_id,
                       a.asset_tag, am.manufacturer, am.model_name, da.student_id,
                       da.assessment_reason, da.coverage_type, da.adp_incident_number,
                       da.police_report_number, da.assessed_amount_cents, da.waived_amount_cents,
                       da.billable_amount_cents, da.fee_sync_status, da.external_fee_charge_id,
                       da.fee_synced_at, da.notes, da.created_at
                FROM dbo.asset_damage_assessments AS da
                JOIN dbo.assets AS a ON a.id = da.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                WHERE da.repair_ticket_id = ?
                ORDER BY da.id DESC
                """)
                .param(ticketId)
                .query(AssetRepairService::mapAssessmentView)
                .list();
    }

    private Optional<DamageAssessmentView> loadAssessmentById(JdbcClient jdbc, long assessmentId) {
        return jdbc.sql("""
                SELECT da.id, da.repair_ticket_id, da.assignment_id, da.asset_id,
                       a.asset_tag, am.manufacturer, am.model_name, da.student_id,
                       da.assessment_reason, da.coverage_type, da.adp_incident_number,
                       da.police_report_number, da.assessed_amount_cents, da.waived_amount_cents,
                       da.billable_amount_cents, da.fee_sync_status, da.external_fee_charge_id,
                       da.fee_synced_at, da.notes, da.created_at
                FROM dbo.asset_damage_assessments AS da
                JOIN dbo.assets AS a ON a.id = da.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                WHERE da.id = ?
                """)
                .param(assessmentId)
                .query(AssetRepairService::mapAssessmentView)
                .optional();
    }

    private static DamageAssessmentView mapAssessmentView(ResultSet rs, int rowNum) throws SQLException {
        long rtId = rs.getLong("repair_ticket_id");
        boolean rtNull = rs.wasNull();
        long asgnId = rs.getLong("assignment_id");
        boolean asgnNull = rs.wasNull();
        int adpInc = rs.getInt("adp_incident_number");
        boolean adpNull = rs.wasNull();
        long extId = rs.getLong("external_fee_charge_id");
        boolean extNull = rs.wasNull();
        Timestamp syncedTs = rs.getTimestamp("fee_synced_at");
        Timestamp createdTs = rs.getTimestamp("created_at");
        return new DamageAssessmentView(
                rs.getLong("id"),
                rtNull ? null : rtId,
                asgnNull ? null : asgnId,
                rs.getLong("asset_id"),
                rs.getString("asset_tag"),
                formatModelDisplay(rs.getString("manufacturer"), rs.getString("model_name")),
                rs.getLong("student_id"),
                rs.getString("assessment_reason"),
                rs.getString("coverage_type"),
                adpNull ? null : adpInc,
                rs.getString("police_report_number"),
                rs.getInt("assessed_amount_cents"),
                rs.getInt("waived_amount_cents"),
                rs.getInt("billable_amount_cents"),
                rs.getString("fee_sync_status"),
                extNull ? null : extId,
                syncedTs == null ? null : syncedTs.toInstant(),
                rs.getString("notes"),
                createdTs == null ? null : createdTs.toInstant());
    }

    private static RepairTicketSummary mapTicketSummary(ResultSet rs, Instant now, int slaDays) throws SQLException {
        long stId = rs.getLong("student_id");
        boolean stNull = rs.wasNull();
        long swId = rs.getLong("swap_loaner_asset_id");
        boolean swNull = rs.wasNull();
        int billable = rs.getInt("billable_amount_cents");
        boolean billNull = rs.wasNull();
        Timestamp repTs = rs.getTimestamp("reported_at");
        Timestamp closedTs = rs.getTimestamp("closed_at");
        Instant reportedAt = repTs == null ? now : repTs.toInstant();
        Instant endRef = closedTs == null ? now : closedTs.toInstant();
        long ageDays = Math.max(0L, ChronoUnit.DAYS.between(reportedAt, endRef));
        String status = rs.getString("status");
        boolean pastSla = closedTs == null
                && !"repaired_ready".equals(status)
                && !"cancelled".equals(status)
                && !"unrepairable_retired".equals(status)
                && ageDays >= slaDays;
        return new RepairTicketSummary(
                rs.getLong("id"),
                rs.getString("ticket_number"),
                rs.getLong("asset_id"),
                rs.getString("asset_tag"),
                rs.getString("serial_number"),
                rs.getString("category"),
                formatModelDisplay(rs.getString("manufacturer"), rs.getString("model_name")),
                stNull ? null : stId,
                stNull ? null : formatStudentName(
                        rs.getString("first_name"), rs.getString("preferred_first_name"), rs.getString("last_name")),
                stNull ? null : rs.getString("sis_id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("damage_code"),
                rs.getString("severity"),
                status,
                reportedAt,
                ageDays,
                pastSla,
                swNull ? null : swId,
                rs.getString("swap_loaner_tag"),
                rs.getString("vendor_name"),
                rs.getString("rma_number"),
                billNull ? null : billable,
                rs.getString("fee_sync_status"));
    }

    private record AssetRow(long id, String assetTag, String serialNumber, String category,
                            long currentSchoolId, String lifecycleState, String conditionGrade, boolean loanerPool) {}

    private record OpenCustodyRow(long assignmentId, Long studentId, long schoolId, String holderName) {}

    private static Optional<AssetRow> resolveAsset(JdbcClient jdbc, Long assetId, String barcode) {
        if (assetId != null && assetId > 0) {
            return findAssetById(jdbc, assetId);
        }
        String b = clean(barcode);
        return b == null ? Optional.empty() : findAssetByBarcode(jdbc, b);
    }

    private static Optional<AssetRow> findAssetById(JdbcClient jdbc, long assetId) {
        return jdbc.sql("""
                SELECT id, asset_tag, serial_number, category, current_school_id,
                       lifecycle_state, condition_grade, is_loaner_pool
                FROM dbo.assets
                WHERE id = ?
                """)
                .param(assetId)
                .query((rs, n) -> new AssetRow(
                        rs.getLong("id"), rs.getString("asset_tag"), rs.getString("serial_number"),
                        rs.getString("category"), rs.getLong("current_school_id"),
                        rs.getString("lifecycle_state"), rs.getString("condition_grade"),
                        rs.getBoolean("is_loaner_pool")))
                .optional();
    }

    private static Optional<AssetRow> findAssetByBarcode(JdbcClient jdbc, String barcode) {
        return jdbc.sql("""
                SELECT TOP (1) id, asset_tag, serial_number, category, current_school_id,
                       lifecycle_state, condition_grade, is_loaner_pool
                FROM dbo.assets
                WHERE asset_tag = ? OR serial_number = ?
                ORDER BY CASE WHEN asset_tag = ? THEN 0 ELSE 1 END
                """)
                .params(barcode, barcode, barcode)
                .query((rs, n) -> new AssetRow(
                        rs.getLong("id"), rs.getString("asset_tag"), rs.getString("serial_number"),
                        rs.getString("category"), rs.getLong("current_school_id"),
                        rs.getString("lifecycle_state"), rs.getString("condition_grade"),
                        rs.getBoolean("is_loaner_pool")))
                .optional();
    }

    private static Optional<OpenCustodyRow> findOpenCustody(JdbcClient jdbc, long assetId) {
        return jdbc.sql("""
                SELECT aa.id, aa.student_id, aa.school_id,
                       st.first_name, st.preferred_first_name, st.last_name, u.display_name AS staff_name
                FROM dbo.asset_assignments AS aa
                LEFT JOIN dbo.students AS st ON st.id = aa.student_id
                LEFT JOIN dbo.users AS u ON u.id = aa.staff_user_id
                WHERE aa.asset_id = ? AND aa.returned_at IS NULL
                """)
                .param(assetId)
                .query((rs, n) -> {
                    long stId = rs.getLong("student_id");
                    boolean stNull = rs.wasNull();
                    String holder = stNull
                            ? Objects.requireNonNullElse(rs.getString("staff_name"), "Borrower")
                            : formatStudentName(rs.getString("first_name"), rs.getString("preferred_first_name"), rs.getString("last_name"));
                    return new OpenCustodyRow(rs.getLong("id"), stNull ? null : stId, rs.getLong("school_id"), holder);
                })
                .optional();
    }

    private static <T> Optional<T> querySwapTicket(JdbcClient jdbc, String whereClause, long paramVal,
                                                   org.springframework.jdbc.core.RowMapper<T> mapper) {
        return jdbc.sql("""
                SELECT TOP (1) id, ticket_number, asset_id, student_id, school_id,
                       swap_loaner_asset_id, swap_loaner_assignment_id, status, damage_code
                FROM dbo.asset_repair_tickets
                WHERE\s""" + whereClause + " ORDER BY id DESC")
                .param(paramVal)
                .query(mapper)
                .optional();
    }

    private record InternalSwapTicket(long id, String number, long primaryAssetId, Long studentId, long schoolId,
                                      Long swapLoanerAssetId, Long swapLoanerAssignId, String status, String damageCode) {}

    private static Optional<InternalSwapTicket> loadSwapTicketGeneric(JdbcClient jdbc, String whereClause, long paramVal) {
        return querySwapTicket(jdbc, whereClause, paramVal, (rs, n) -> {
            long stId = rs.getLong("student_id");
            boolean stNull = rs.wasNull();
            long swAsset = rs.getLong("swap_loaner_asset_id");
            boolean swAssetNull = rs.wasNull();
            long swAsgn = rs.getLong("swap_loaner_assignment_id");
            boolean swAsgnNull = rs.wasNull();
            return new InternalSwapTicket(
                    rs.getLong("id"), rs.getString("ticket_number"), rs.getLong("asset_id"),
                    stNull ? null : stId, rs.getLong("school_id"),
                    swAssetNull ? null : swAsset, swAsgnNull ? null : swAsgn,
                    rs.getString("status"), rs.getString("damage_code"));
        });
    }

    private static Optional<InternalSwapTicket> findTicketById(JdbcClient jdbc, long id) {
        return loadSwapTicketGeneric(jdbc, "id = ?", id);
    }

    private static Optional<InternalSwapTicket> findOpenSwapTicketByPrimary(JdbcClient jdbc, long assetId) {
        return loadSwapTicketGeneric(jdbc,
                "asset_id = ? AND swap_loaner_asset_id IS NOT NULL AND status NOT IN (N'closed', N'cancelled')", assetId);
    }

    private static Optional<InternalSwapTicket> findOpenSwapTicketByLoaner(JdbcClient jdbc, long loanerId) {
        return loadSwapTicketGeneric(jdbc,
                "swap_loaner_asset_id = ? AND status NOT IN (N'closed', N'cancelled')", loanerId);
    }

    private static int loadRepairSlaDays(JdbcClient jdbc) {
        return jdbc.sql("SELECT repair_sla_days FROM dbo.asset_district_settings WHERE id = 1")
                .query(Integer.class)
                .optional()
                .orElse(5);
    }

    private String nextTicketNumber(JdbcClient jdbc) {
        int year = LocalDate.now(clock.withZone(districtZone)).getYear();
        long seq = jdbc.sql("SELECT COALESCE(MAX(id), 0) + 1 FROM dbo.asset_repair_tickets")
                .query(Long.class)
                .optional()
                .orElse(1L);
        return String.format(Locale.ROOT, "REP-%d-%05d", year, seq);
    }

    private static long requireCurrentSchoolYearId(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP (1) id FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No current school year is configured."));
    }

    private static String extractJsonDataField(String payloadJson, String fieldName) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(payloadJson);
            JsonNode data = root.path("data");
            JsonNode val = data.path(fieldName);
            return val.isString() ? val.asString() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String formatModelDisplay(String manufacturer, String modelName) {
        if (manufacturer != null && !manufacturer.isBlank()
                && !modelName.toLowerCase(Locale.ROOT).startsWith(manufacturer.toLowerCase(Locale.ROOT))) {
            return manufacturer + " " + modelName;
        }
        return modelName;
    }

    private static String formatStudentName(String first, String preferred, String last) {
        String given = (preferred != null && !preferred.isBlank()) ? preferred : first;
        return (given == null ? "" : given) + " " + (last == null ? "" : last);
    }

    private static LoanerSwapResult swapError(String code, String headline, String detail, long startedNs) {
        return new LoanerSwapResult(false, code, headline, detail, elapsedMs(startedNs),
                null, null, null, null, null, null, null, null, null);
    }

    private static LoanerSwapBackResult swapBackError(String code, String headline, String detail, long startedNs) {
        return new LoanerSwapBackResult(false, code, headline, detail, elapsedMs(startedNs),
                null, null, null, null, null, null, null, null, null);
    }

    private static long elapsedMs(long startedNs) {
        return Math.max(1L, (System.nanoTime() - startedNs) / 1_000_000L);
    }

    private static JdbcClient.StatementSpec bindParams(JdbcClient jdbc, String sql, Map<String, Object> params) {
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        for (Map.Entry<String, Object> e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        return spec;
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, java.util.function.Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited asset repair transaction failed.", e);
        }
    }

    private static Object nullableLong(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableUtcTimestamp(Instant value) {
        return value == null
                ? new SqlParameterValue(Types.TIMESTAMP, null)
                : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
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

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
