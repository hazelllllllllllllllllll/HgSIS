package org.hydrogen.domain.assets;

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
import org.hydrogen.domain.assets.AssetFeeBridge.FeeChargeRequest;
import org.hydrogen.domain.assets.AssetFeeBridge.PostedFeeCharge;
import static org.hydrogen.domain.assets.AssetModels.*;
import org.hydrogen.domain.assets.AssetModels.*;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Non-Blocking Withdrawal &amp; Intra-District Transfer Equipment Guard service ({@code V032}).
 *
 * <p>Never hard-blocks a statutory student withdrawal or transfer:
 * <ul>
 *   <li>{@link #previewWithdrawalGuard(DataSource, long)} surfaces unreturned equipment inside
 *       {@code students/enrollments.jte} with category-aware transfer splitting (1:1 devices follow the
 *       student; textbooks, instruments, calculators, and athletic gear flag return to origin school);</li>
 *   <li>{@link #onStudentWithdrawn(DataSource, long, long)} flags all open assignments
 *       {@code clearance_status = 'withdrawn_unreturned'}, appends {@code withdrawal_flagged} custody events,
 *       and optionally emits {@code asset.withdrawn_unreturned} webhook;</li>
 *   <li>{@link #onStudentTransferred(DataSource, long, long, long, long)} applies the district's
 *       {@code transfer_device_policy} ({@code category_aware} default);</li>
 *   <li>Drives {@code /assets/withdrawals} clearance queue and quiet-by-default {@code student_header.jte} chips.</li>
 * </ul>
 */
public class AssetWithdrawalGuardService {

    private static final int LOCK_SECONDS = 5;

    private final AssetAccessService access;
    private final AppLockService locks;
    private final AssetFeeBridge feeBridge;
    private final WebhookService webhookService;
    private final Clock clock;
    private final ZoneId districtZone;

    public AssetWithdrawalGuardService(
            AssetAccessService access,
            AppLockService locks,
            AssetFeeBridge feeBridge,
            WebhookService webhookService,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = Objects.requireNonNull(locks, "locks");
        this.feeBridge = Objects.requireNonNull(feeBridge, "feeBridge");
        this.webhookService = webhookService;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    /**
     * Builds the non-blocking equipment guard preview for a student's Withdraw or Transfer panel.
     * Returns {@link Optional#empty()} when the {@code assets} module is disabled.
     */
    public Optional<WithdrawalGuardSummary> previewWithdrawalGuard(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds) || studentId <= 0) {
            return Optional.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);

        record Policy(String guardMode, String transferPolicy) {}
        Policy policy = jdbc.sql("""
                SELECT withdrawal_guard_mode, transfer_device_policy
                FROM dbo.asset_district_settings
                WHERE id = 1
                """)
                .query((rs, n) -> new Policy(rs.getString(1), rs.getString(2)))
                .optional()
                .orElse(new Policy("require_ack", "category_aware"));

        String schoolName = jdbc.sql("""
                SELECT sc.name
                FROM dbo.students AS st
                JOIN dbo.schools AS sc ON sc.id = st.school_id
                WHERE st.id = ?
                """)
                .param(studentId)
                .query(String.class)
                .optional()
                .orElse("Current school");

        LocalDate today = LocalDate.now(clock.withZone(districtZone));
        List<ActiveAssignmentSummary> open = AssetInventoryService.loadActiveAssignmentsForStudent(jdbc, studentId, today);
        List<GuardAssetItem> all = new ArrayList<>(open.size());
        List<GuardAssetItem> returns = new ArrayList<>();
        List<GuardAssetItem> follows = new ArrayList<>();
        int totalCents = 0;

        for (ActiveAssignmentSummary item : open) {
            boolean followsStudent = shouldFollowStudentOnTransfer(policy.transferPolicy(), item.category());
            GuardAssetItem g = new GuardAssetItem(
                    item.assignmentId(), item.assetId(), item.assetTag(), item.serialNumber(),
                    item.category(), item.modelDisplay(), item.assignmentKind(),
                    item.chargerIssued(), item.caseIssued(), item.replacementCostCents(), followsStudent);
            all.add(g);
            if (followsStudent) {
                follows.add(g);
            } else {
                returns.add(g);
            }
            totalCents += Math.max(0, item.replacementCostCents());
        }

        return Optional.of(new WithdrawalGuardSummary(
                studentId, schoolName, policy.guardMode(), policy.transferPolicy(),
                all, returns, follows, totalCents));
    }

    /**
     * Post-withdrawal hook called after {@code EnrollmentService.withdraw(...)} completes.
     * Never blocks withdrawal; returns the count of flagged unreturned assignments.
     */
    public int onStudentWithdrawn(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds) || studentId <= 0) {
            return 0;
        }
        List<String> flaggedTags = new ArrayList<>();
        String[] schoolCodeHolder = new String[1];
        String[] sisIdHolder = new String[1];

        int flagged = runAudited(ds, actorUserId, jdbc -> {
            record OpenRow(long assignId, long assetId, String tag, long schoolId, String state,
                           String schoolCode, String sisId) {}
            List<OpenRow> open = jdbc.sql("""
                    SELECT aa.id, aa.asset_id, a.asset_tag, aa.school_id, a.lifecycle_state,
                           sc.state_school_code, st.sis_id
                    FROM dbo.asset_assignments AS aa
                    JOIN dbo.assets AS a ON a.id = aa.asset_id
                    JOIN dbo.schools AS sc ON sc.id = aa.school_id
                    JOIN dbo.students AS st ON st.id = aa.student_id
                    WHERE aa.student_id = ?
                      AND aa.returned_at IS NULL
                      AND aa.clearance_status <> N'withdrawn_unreturned'
                    """)
                    .param(studentId)
                    .query((rs, n) -> new OpenRow(
                            rs.getLong("id"), rs.getLong("asset_id"), rs.getString("asset_tag"),
                            rs.getLong("school_id"), rs.getString("lifecycle_state"),
                            rs.getString("state_school_code"), rs.getString("sis_id")))
                    .list();

            for (OpenRow row : open) {
                jdbc.sql("""
                        UPDATE dbo.asset_assignments
                        SET clearance_status = N'withdrawn_unreturned',
                            clearance_flagged_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .param(row.assignId())
                        .update();
                jdbc.sql("""
                        INSERT INTO dbo.asset_custody_events (
                            asset_id, assignment_id, student_id, school_id, event_type,
                            from_state, to_state, kiosk_mode, actor_user_id, summary
                        ) VALUES (?, ?, ?, ?, N'withdrawal_flagged', ?, ?, 0, ?, ?)
                        """)
                        .params(row.assetId(), row.assignId(), studentId, row.schoolId(),
                                row.state(), row.state(), actorUserId,
                                "Flagged unreturned on student withdrawal (" + row.tag() + ")")
                        .update();
                flaggedTags.add(row.tag());
                schoolCodeHolder[0] = row.schoolCode();
                sisIdHolder[0] = row.sisId();
            }
            return open.size();
        });

        if (flagged > 0 && webhookService != null) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("school_code", schoolCodeHolder[0]);
            payload.put("student_sis_id", sisIdHolder[0]);
            payload.put("unreturned_count", flagged);
            payload.put("asset_tags", flaggedTags);
            payload.put("occurred_at", clock.instant().toString());
            webhookService.enqueueEvent(ds, "asset.withdrawn_unreturned", payload);
        }
        return flagged;
    }

    /**
     * Post-transfer hook called after {@code EnrollmentService.transfer(...)} completes.
     * Applies {@code dbo.asset_district_settings.transfer_device_policy}:
     * <ul>
     *   <li>{@code category_aware} (default): 1:1 computing devices follow the student to {@code toSchoolId}
     *       with an {@code inter_school_transferred} custody event; textbooks, instruments, calculators,
     *       and athletic gear are flagged {@code transfer_return_needed} at {@code fromSchoolId};</li>
     *   <li>{@code return_all_to_origin}: all open assignments are flagged {@code transfer_return_needed};</li>
     *   <li>{@code all_follow_student}: all open assignments transfer to {@code toSchoolId}.</li>
     * </ul>
     */
    public TransferOutcome onStudentTransferred(
            DataSource ds, long actorUserId, long studentId, long fromSchoolId, long toSchoolId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds) || studentId <= 0 || fromSchoolId == toSchoolId) {
            return new TransferOutcome(0, 0);
        }

        return runAudited(ds, actorUserId, jdbc -> {
            String policy = jdbc.sql("SELECT transfer_device_policy FROM dbo.asset_district_settings WHERE id = 1")
                    .query(String.class)
                    .optional()
                    .orElse("category_aware");

            String toSchoolName = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?")
                    .param(toSchoolId)
                    .query(String.class)
                    .optional()
                    .orElse("receiving school");

            record OpenRow(long assignId, long assetId, String tag, String category, long schoolId, String state) {}
            List<OpenRow> open = jdbc.sql("""
                    SELECT aa.id, aa.asset_id, a.asset_tag, a.category, aa.school_id, a.lifecycle_state
                    FROM dbo.asset_assignments AS aa
                    JOIN dbo.assets AS a ON a.id = aa.asset_id
                    WHERE aa.student_id = ?
                      AND aa.returned_at IS NULL
                    """)
                    .param(studentId)
                    .query((rs, n) -> new OpenRow(
                            rs.getLong("id"), rs.getLong("asset_id"), rs.getString("asset_tag"),
                            rs.getString("category"), rs.getLong("school_id"), rs.getString("lifecycle_state")))
                    .list();

            int followed = 0;
            int flaggedReturn = 0;
            for (OpenRow row : open) {
                if (shouldFollowStudentOnTransfer(policy, row.category())) {
                    jdbc.sql("UPDATE dbo.assets SET current_school_id = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                            .params(toSchoolId, row.assetId())
                            .update();
                    jdbc.sql("UPDATE dbo.asset_assignments SET school_id = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")
                            .params(toSchoolId, row.assignId())
                            .update();
                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, assignment_id, student_id, school_id, event_type,
                                from_state, to_state, kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, ?, ?, N'inter_school_transferred', ?, ?, 0, ?, ?)
                            """)
                            .params(row.assetId(), row.assignId(), studentId, toSchoolId,
                                    row.state(), row.state(), actorUserId,
                                    "Followed student transfer to " + toSchoolName)
                            .update();
                    followed++;
                } else {
                    jdbc.sql("""
                            UPDATE dbo.asset_assignments
                            SET clearance_status = N'transfer_return_needed',
                                clearance_flagged_at = SYSUTCDATETIME(),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .param(row.assignId())
                            .update();
                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, assignment_id, student_id, school_id, event_type,
                                from_state, to_state, kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, ?, ?, N'withdrawal_flagged', ?, ?, 0, ?, ?)
                            """)
                            .params(row.assetId(), row.assignId(), studentId, row.schoolId(),
                                    row.state(), row.state(), actorUserId,
                                    "Return required before transfer (" + row.tag() + ")")
                            .update();
                    flaggedReturn++;
                }
            }
            return new TransferOutcome(followed, flaggedReturn);
        });
    }

    public record TransferOutcome(int transferredWithStudent, int flaggedForOriginReturn) {}

    public static boolean shouldFollowStudentOnTransfer(String policy, String category) {
        if ("all_follow_student".equals(policy)) {
            return true;
        }
        if ("return_all_to_origin".equals(policy)) {
            return false;
        }
        return category != null && FOLLOW_STUDENT_CATEGORIES.contains(category.toLowerCase(Locale.ROOT));
    }

    // ---- Clearance Queue (/assets/withdrawals) ----------------------------------------------------------

    public ClearanceQueueView loadClearanceQueue(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireWithdrawalClearance(ds, actorUserId);
        if (schoolId != null && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized for the selected school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<Long> scopeSchools = desk.schoolIds().isEmpty() ? List.of(-1L) : List.copyOf(desk.schoolIds());

        StringBuilder sql = new StringBuilder("""
                SELECT
                    aa.student_id,
                    st.sis_id,
                    st.first_name,
                    st.last_name,
                    st.preferred_first_name,
                    st.grade_level,
                    aa.school_id,
                    sc.name AS school_name,
                    MAX(CASE WHEN aa.clearance_status = N'withdrawn_unreturned' THEN 1 ELSE 0 END) AS has_withdrawn,
                    MAX(DATEDIFF(DAY, COALESCE(aa.clearance_flagged_at, aa.checked_out_at), SYSUTCDATETIME())) AS days_flagged,
                    COUNT(*) AS item_count,
                    SUM(am.default_replacement_cost_cents) AS replacement_cents
                FROM dbo.asset_assignments AS aa
                JOIN dbo.assets AS a ON a.id = aa.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                JOIN dbo.students AS st ON st.id = aa.student_id
                JOIN dbo.schools AS sc ON sc.id = aa.school_id
                WHERE aa.returned_at IS NULL
                  AND aa.clearance_status IN (N'withdrawn_unreturned', N'transfer_return_needed')
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        if (schoolId != null) {
            sql.append(" AND aa.school_id = :schoolId");
            params.put("schoolId", schoolId);
        } else if (!desk.districtWide()) {
            sql.append(" AND aa.school_id IN (:scopeSchools)");
            params.put("scopeSchools", scopeSchools);
        }
        sql.append("""
                 GROUP BY aa.student_id, st.sis_id, st.first_name, st.last_name,
                          st.preferred_first_name, st.grade_level, aa.school_id, sc.name
                 ORDER BY days_flagged DESC, st.last_name, st.first_name
                """);

        List<ClearanceQueueStudentRow> rows = bindParams(jdbc, sql.toString(), params)
                .query((rs, n) -> {
                    String pref = rs.getString("preferred_first_name");
                    String first = (pref != null && !pref.isBlank()) ? pref : rs.getString("first_name");
                    String name = first + " " + rs.getString("last_name");
                    int repl = rs.getInt("replacement_cents");
                    boolean replNull = rs.wasNull();
                    long days = rs.getLong("days_flagged");
                    boolean daysNull = rs.wasNull();
                    return new ClearanceQueueStudentRow(
                            rs.getLong("student_id"),
                            rs.getString("sis_id"),
                            name,
                            rs.getString("grade_level"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            rs.getInt("has_withdrawn") == 1 ? "Withdrawn" : "Transfer",
                            daysNull ? 0L : Math.max(0L, days),
                            rs.getInt("item_count"),
                            replNull ? 0 : repl);
                })
                .list();

        Instant monthStart = LocalDate.now(clock.withZone(districtZone)).withDayOfMonth(1)
                .atStartOfDay(districtZone).toInstant();
        StringBuilder clearedSql = new StringBuilder("""
                SELECT COUNT(DISTINCT student_id)
                FROM dbo.asset_assignments
                WHERE clearance_status = N'cleared'
                  AND returned_at >= :monthStart
                """);
        Map<String, Object> clearedParams = new LinkedHashMap<>();
        clearedParams.put("monthStart", Timestamp.from(monthStart));
        if (schoolId != null) {
            clearedSql.append(" AND school_id = :schoolId");
            clearedParams.put("schoolId", schoolId);
        } else if (!desk.districtWide()) {
            clearedSql.append(" AND school_id IN (:scopeSchools)");
            clearedParams.put("scopeSchools", scopeSchools);
        }
        long clearedThisMonth = bindParams(jdbc, clearedSql.toString(), clearedParams)
                .query(Long.class)
                .optional()
                .orElse(0L);

        long overThree = rows.stream().filter(r -> r.daysFlagged() > 3).count();
        int totalRepl = rows.stream().mapToInt(ClearanceQueueStudentRow::replacementCents).sum();
        ClearanceQueueKpis kpis = new ClearanceQueueKpis(rows.size(), overThree, totalRepl, clearedThisMonth);
        return new ClearanceQueueView(kpis, rows);
    }

    public Optional<ClearanceStudentDetailView> loadClearanceDetail(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireWithdrawalClearance(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record Stu(long id, String sisId, String name, String grade, long schoolId, String schoolName, String status) {}
        Optional<Stu> stuOpt = jdbc.sql("""
                SELECT st.id, st.sis_id, st.first_name, st.last_name, st.preferred_first_name,
                       st.grade_level, st.school_id, sc.name AS school_name, st.status
                FROM dbo.students AS st
                JOIN dbo.schools AS sc ON sc.id = st.school_id
                WHERE st.id = ?
                """)
                .param(studentId)
                .query((rs, n) -> {
                    String pref = rs.getString("preferred_first_name");
                    String first = (pref != null && !pref.isBlank()) ? pref : rs.getString("first_name");
                    return new Stu(rs.getLong("id"), rs.getString("sis_id"), first + " " + rs.getString("last_name"),
                            rs.getString("grade_level"), rs.getLong("school_id"),
                            rs.getString("school_name"), rs.getString("status"));
                })
                .optional();

        if (stuOpt.isEmpty()) {
            return Optional.empty();
        }
        Stu s = stuOpt.get();
        LocalDate today = LocalDate.now(clock.withZone(districtZone));
        List<ActiveAssignmentSummary> items = AssetInventoryService.loadActiveAssignmentsForStudent(jdbc, studentId, today);
        boolean anyAllowed = desk.allowsSchool(s.schoolId())
                || items.stream().anyMatch(i -> desk.allowsSchool(i.schoolId()));
        if (!anyAllowed) {
            throw new SecurityException("Not authorized to view clearance details for this student.");
        }
        List<ActiveAssignmentSummary> scoped = items.stream()
                .filter(i -> desk.allowsSchool(i.schoolId()))
                .toList();
        int totalRepl = scoped.stream().mapToInt(ActiveAssignmentSummary::replacementCostCents).sum();
        return Optional.of(new ClearanceStudentDetailView(
                s.id(), s.sisId(), s.name(), s.grade(), s.schoolName(), s.status(), scoped, totalRepl));
    }

    /** Marks a flagged withdrawal/transfer assignment as verified returned and cleared. */
    public void markCleared(DataSource ds, long actorUserId, long assignmentId, String conditionGrade, String note) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireWithdrawalClearance(ds, actorUserId);

        JdbcClient preJdbc = JdbcClient.create(ds);
        record Row(long assetId, Long studentId, long schoolId, String assetState) {}
        Row row = preJdbc.sql("""
                SELECT aa.asset_id, aa.student_id, aa.school_id, a.lifecycle_state
                FROM dbo.asset_assignments AS aa
                JOIN dbo.assets AS a ON a.id = aa.asset_id
                WHERE aa.id = ? AND aa.returned_at IS NULL
                """)
                .param(assignmentId)
                .query((rs, n) -> {
                    long stId = rs.getLong("student_id");
                    boolean stNull = rs.wasNull();
                    return new Row(rs.getLong("asset_id"), stNull ? null : stId,
                            rs.getLong("school_id"), rs.getString("lifecycle_state"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Open assignment not found."));

        if (!desk.allowsSchool(row.schoolId())) {
            throw new SecurityException("Not authorized to clear equipment for this school.");
        }
        String cond = conditionGrade == null ? "good" : conditionGrade.trim().toLowerCase(Locale.ROOT);
        if (!VALID_CONDITION_GRADES.contains(cond)) {
            cond = "good";
        }
        final String finalCond = cond;
        final String cleanNote = note == null || note.isBlank() ? null : note.trim();

        locks.withTransactionLock(ds, "asset:" + row.assetId(), LOCK_SECONDS, jdbc ->
                runAuditedOnJdbc(ds, actorUserId, () -> {
                    jdbc.sql("""
                            UPDATE dbo.asset_assignments
                            SET returned_at = SYSUTCDATETIME(),
                                returned_by_user_id = ?,
                                return_condition = ?,
                                charger_returned = charger_issued,
                                case_returned = case_issued,
                                clearance_status = N'cleared',
                                notes = COALESCE(?, notes),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(actorUserId, finalCond,
                                    cleanNote == null ? new SqlParameterValue(Types.NVARCHAR, null) : cleanNote,
                                    assignmentId)
                            .update();
                    jdbc.sql("""
                            UPDATE dbo.assets
                            SET lifecycle_state = N'in_stock', condition_grade = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(finalCond, row.assetId())
                            .update();
                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, assignment_id, student_id, school_id, event_type,
                                from_state, to_state, condition_grade, kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, ?, ?, N'returned', ?, N'in_stock', ?, 0, ?, ?)
                            """)
                            .params(row.assetId(), assignmentId,
                                    row.studentId() == null ? new SqlParameterValue(Types.BIGINT, null) : row.studentId(),
                                    row.schoolId(), row.assetState(), finalCond, actorUserId,
                                    "Verified returned via withdrawal clearance" + (cleanNote != null ? " · " + cleanNote : ""))
                            .update();
                    return null;
                }));
    }

    /** Marks an unreturned withdrawal assignment lost and creates a replacement assessment via {@link AssetFeeBridge}. */
    public long markLostAndAssess(
            DataSource ds, long actorUserId, long assignmentId, String policeReportNumber, String note) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.requireDamageAssess(ds, actorUserId);

        JdbcClient preJdbc = JdbcClient.create(ds);
        record Row(long assetId, long studentId, long schoolId, long schoolYearId, String assetState,
                   int replacementCents) {}
        Row row = preJdbc.sql("""
                SELECT aa.asset_id, aa.student_id, aa.school_id, aa.school_year_id,
                       a.lifecycle_state, am.default_replacement_cost_cents
                FROM dbo.asset_assignments AS aa
                JOIN dbo.assets AS a ON a.id = aa.asset_id
                JOIN dbo.asset_models AS am ON am.id = a.model_id
                WHERE aa.id = ? AND aa.returned_at IS NULL AND aa.student_id IS NOT NULL
                """)
                .param(assignmentId)
                .query((rs, n) -> new Row(
                        rs.getLong("asset_id"), rs.getLong("student_id"), rs.getLong("school_id"),
                        rs.getLong("school_year_id"), rs.getString("lifecycle_state"),
                        rs.getInt("default_replacement_cost_cents")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Open student assignment not found."));

        if (!desk.allowsSchool(row.schoolId())) {
            throw new SecurityException("Not authorized for this school.");
        }
        String cleanReport = policeReportNumber == null || policeReportNumber.isBlank() ? null : policeReportNumber.trim();
        String cleanNote = note == null || note.isBlank() ? null : note.trim();
        boolean waived = cleanReport != null;
        int assessed = Math.max(0, row.replacementCents());
        int waivedAmt = waived ? assessed : 0;
        int billable = assessed - waivedAmt;

        return locks.withTransactionLock(ds, "asset:" + row.assetId(), LOCK_SECONDS, jdbc ->
                runAuditedOnJdbc(ds, actorUserId, () -> {
                    jdbc.sql("""
                            UPDATE dbo.asset_assignments
                            SET returned_at = SYSUTCDATETIME(),
                                returned_by_user_id = ?,
                                clearance_status = N'cleared',
                                notes = COALESCE(?, notes),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(actorUserId,
                                    cleanNote == null ? new SqlParameterValue(Types.NVARCHAR, null) : cleanNote,
                                    assignmentId)
                            .update();
                    jdbc.sql("UPDATE dbo.assets SET lifecycle_state = N'lost', updated_at = SYSUTCDATETIME() WHERE id = ?")
                            .param(row.assetId())
                            .update();
                    jdbc.sql("""
                            INSERT INTO dbo.asset_custody_events (
                                asset_id, assignment_id, student_id, school_id, event_type,
                                from_state, to_state, kiosk_mode, actor_user_id, summary
                            ) VALUES (?, ?, ?, ?, N'marked_lost', ?, N'lost', 0, ?, ?)
                            """)
                            .params(row.assetId(), assignmentId, row.studentId(), row.schoolId(),
                                    row.assetState(), actorUserId,
                                    "Marked lost from withdrawal clearance queue")
                            .update();

                    String syncStatus = billable <= 0
                            ? "waived"
                            : (feeBridge.isFeesModuleActive(ds) ? "pending_bridge" : "fees_module_inactive");
                    long assessmentId = jdbc.sql("""
                            INSERT INTO dbo.asset_damage_assessments (
                                assignment_id, asset_id, student_id, school_id, school_year_id,
                                assessment_reason, coverage_type, police_report_number,
                                assessed_amount_cents, waived_amount_cents, billable_amount_cents,
                                fee_sync_status, notes, assessed_by_user_id, waived_by_user_id
                            ) VALUES (?, ?, ?, ?, ?, N'unreturned_withdrawal', ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                            """)
                            .params(assignmentId, row.assetId(), row.studentId(), row.schoolId(), row.schoolYearId(),
                                    waived ? "police_report_waived" : "billable_replacement",
                                    cleanReport == null ? new SqlParameterValue(Types.NVARCHAR, null) : cleanReport,
                                    assessed, waivedAmt, billable, syncStatus,
                                    cleanNote == null ? new SqlParameterValue(Types.NVARCHAR, null) : cleanNote,
                                    actorUserId,
                                    waived ? actorUserId : new SqlParameterValue(Types.BIGINT, null))
                            .query(Long.class)
                            .single();

                    if ("pending_bridge".equals(syncStatus)) {
                        Optional<PostedFeeCharge> posted = feeBridge.postCharge(ds, new FeeChargeRequest(
                                assessmentId, row.studentId(), row.schoolId(), row.schoolYearId(),
                                "unreturned_withdrawal", "Unreturned equipment replacement", billable, actorUserId));
                        if (posted.isPresent()) {
                            jdbc.sql("""
                                    UPDATE dbo.asset_damage_assessments
                                    SET fee_sync_status = N'posted_to_fees', external_fee_charge_id = ?,
                                        fee_synced_at = SYSUTCDATETIME(), updated_at = SYSUTCDATETIME()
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
                }));
    }

    /** Quiet-by-default header chip for {@code student_header.jte}: empty for students in normal standing. */
    public Optional<StudentHeaderAssetAlert> studentHeaderAlert(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            return Optional.empty();
        }
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.canViewStudent()) {
            return Optional.empty();
        }
        LocalDate today = LocalDate.now(clock.withZone(districtZone));
        List<ActiveAssignmentSummary> assigned =
                AssetInventoryService.loadActiveAssignmentsForStudent(JdbcClient.create(ds), studentId, today);
        return Optional.ofNullable(AssetInventoryService.computeHeaderAlert(assigned));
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
}
