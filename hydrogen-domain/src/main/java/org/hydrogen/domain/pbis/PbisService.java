package org.hydrogen.domain.pbis;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.sql.DataSource;
import static org.hydrogen.domain.pbis.PbisModels.*;

import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.pbis.PbisModels.*;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Core PBIS Points &amp; School Store domain service ({@code V091}):
 * <ul>
 *   <li>School-wide PBIS expectations CRUD ({@code dbo.pbis_expectations});</li>
 *   <li>School PBIS store inventory CRUD ({@code dbo.pbis_store_items});</li>
 *   <li>1-tap single-student and batch class-roster point awards ({@code earn} rows in the append-only
 *       {@code dbo.pbis_point_ledger});</li>
 *   <li>{@link AppLockService}-protected atomic school store redemptions verifying
 *       {@code SUM(points_delta) >= point_cost} and decrementing non-null {@code stock_qty} before
 *       appending a {@code spend} row;</li>
 *   <li>Append-only point reversals via offsetting {@code adjustment} rows (never mutating or deleting
 *       ledger rows).</li>
 * </ul>
 */
public class PbisService {

    private static final int LOCK_SECONDS = 10;
    private static final int MAX_BATCH_STUDENTS = 200;
    private static final int MAX_LIST_LIMIT = 500;

    private final PbisAccessService access;
    private final AppLockService locks;
    private final Clock clock;

    public PbisService(PbisAccessService access, AppLockService locks, Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = locks != null ? locks : new AppLockService();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    // ---- School Expectations CRUD --------------------------------------------------------------------------

    public List<ExpectationRow> listExpectations(
            DataSource ds, long actorUserId, long schoolId, boolean activeOnly) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);

        StringBuilder sql = new StringBuilder("""
                SELECT id, school_id, code, label, description,
                       default_points, badge_color, sort_order, active, created_at, updated_at
                FROM dbo.pbis_expectations
                WHERE school_id = ? """);
        if (activeOnly) {
            sql.append(" AND active = 1 ");
        }
        sql.append(" ORDER BY sort_order ASC, label ASC, id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .param(schoolId)
                .query(PbisService::mapExpectation)
                .list();
    }

    public ExpectationRow createExpectation(
            DataSource ds, long actorUserId, SaveExpectationRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireManage(ds, actorUserId, req.schoolId());

        String code = normalizeCode(req.code(), "Expectation code", 40);
        String label = requireNonBlank(req.label(), "Expectation label", 120);
        String description = trimToNull(req.description(), 500);
        int defaultPoints = validatePositivePoints(req.defaultPoints(), "Default points", 1000);
        String badgeColor = normalizeBadgeColor(req.badgeColor());

        long id = locks.withTransactionLock(ds, schoolConfigLockKey(req.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    Integer dup = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.pbis_expectations
                                    WHERE school_id = ?
                                      AND code COLLATE DATABASE_DEFAULT = ?
                                    """)
                            .params(req.schoolId(), code)
                            .query(Integer.class)
                            .single();
                    if (dup != null && dup > 0) {
                        throw new IllegalArgumentException(
                                "PBIS expectation code '" + code + "' already exists at this school.");
                    }

                    return jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.pbis_expectations (
                                        school_id, code, label, description, default_points,
                                        badge_color, sort_order, active
                                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                            .params(req.schoolId(), code, label, nullableText(description),
                                    defaultPoints, badgeColor, req.sortOrder(), req.active())
                            .query(Long.class)
                            .single();
                }));

        return loadExpectationById(JdbcClient.create(ds), id).orElseThrow();
    }

    public ExpectationRow updateExpectation(
            DataSource ds, long actorUserId, long expectationId, SaveExpectationRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (expectationId <= 0) {
            throw new IllegalArgumentException("expectationId must be positive.");
        }

        ExpectationRow existing = loadExpectationById(JdbcClient.create(ds), expectationId)
                .orElseThrow(() -> new IllegalArgumentException("PBIS expectation not found: " + expectationId));
        if (req.schoolId() > 0 && req.schoolId() != existing.schoolId()) {
            throw new IllegalArgumentException("Cannot move a PBIS expectation to another school.");
        }
        access.requireManage(ds, actorUserId, existing.schoolId());

        String code = normalizeCode(req.code(), "Expectation code", 40);
        String label = requireNonBlank(req.label(), "Expectation label", 120);
        String description = trimToNull(req.description(), 500);
        int defaultPoints = validatePositivePoints(req.defaultPoints(), "Default points", 1000);
        String badgeColor = normalizeBadgeColor(req.badgeColor());

        locks.withTransactionLock(ds, schoolConfigLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    Integer dup = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.pbis_expectations
                                    WHERE school_id = ?
                                      AND code COLLATE DATABASE_DEFAULT = ?
                                      AND id <> ?
                                    """)
                            .params(existing.schoolId(), code, expectationId)
                            .query(Integer.class)
                            .single();
                    if (dup != null && dup > 0) {
                        throw new IllegalArgumentException(
                                "PBIS expectation code '" + code + "' already exists at this school.");
                    }

                    jdbc.sql("""
                                    UPDATE dbo.pbis_expectations
                                    SET code = ?,
                                        label = ?,
                                        description = ?,
                                        default_points = ?,
                                        badge_color = ?,
                                        sort_order = ?,
                                        active = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ? AND school_id = ?
                                    """)
                            .params(code, label, nullableText(description), defaultPoints,
                                    badgeColor, req.sortOrder(), req.active(), expectationId, existing.schoolId())
                            .update();
                    return null;
                }));

        return loadExpectationById(JdbcClient.create(ds), expectationId).orElseThrow();
    }

    public ExpectationRow setExpectationActive(
            DataSource ds, long actorUserId, long expectationId, boolean active) {
        Objects.requireNonNull(ds, "ds");
        if (expectationId <= 0) {
            throw new IllegalArgumentException("expectationId must be positive.");
        }
        ExpectationRow existing = loadExpectationById(JdbcClient.create(ds), expectationId)
                .orElseThrow(() -> new IllegalArgumentException("PBIS expectation not found: " + expectationId));
        access.requireManage(ds, actorUserId, existing.schoolId());

        locks.withTransactionLock(ds, schoolConfigLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    jdbc.sql("""
                                    UPDATE dbo.pbis_expectations
                                    SET active = ?, updated_at = SYSUTCDATETIME()
                                    WHERE id = ? AND school_id = ?
                                    """)
                            .params(active, expectationId, existing.schoolId())
                            .update();
                    return null;
                }));

        return loadExpectationById(JdbcClient.create(ds), expectationId).orElseThrow();
    }

    // ---- School Store Inventory CRUD -----------------------------------------------------------------------

    public List<StoreItemRow> listStoreItems(
            DataSource ds, long actorUserId, long schoolId, boolean activeOnly) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);

        StringBuilder sql = new StringBuilder("""
                SELECT id, school_id, title, category, description,
                       point_cost, stock_qty, active, created_at, updated_at
                FROM dbo.pbis_store_items
                WHERE school_id = ? """);
        if (activeOnly) {
            sql.append(" AND active = 1 ");
        }
        sql.append(" ORDER BY active DESC, point_cost ASC, title ASC, id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .param(schoolId)
                .query(PbisService::mapStoreItem)
                .list();
    }

    public StoreItemRow createStoreItem(
            DataSource ds, long actorUserId, SaveStoreItemRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireManage(ds, actorUserId, req.schoolId());

        String title = requireNonBlank(req.title(), "Store item title", 160);
        String category = normalizeStoreCategory(req.category());
        String description = trimToNull(req.description(), 500);
        int pointCost = validatePositivePoints(req.pointCost(), "Point cost", 100000);
        Integer stockQty = validateStockQty(req.stockQty());

        long id = locks.withTransactionLock(ds, storeLockKey(req.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> jdbc.sql("""
                                SET NOCOUNT ON;
                                INSERT INTO dbo.pbis_store_items (
                                    school_id, title, category, description,
                                    point_cost, stock_qty, active
                                ) VALUES (?, ?, ?, ?, ?, ?, ?);
                                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                """)
                        .params(req.schoolId(), title, category, nullableText(description),
                                pointCost, nullableInt(stockQty), req.active())
                        .query(Long.class)
                        .single()));

        return loadStoreItemById(JdbcClient.create(ds), id).orElseThrow();
    }

    public StoreItemRow updateStoreItem(
            DataSource ds, long actorUserId, long storeItemId, SaveStoreItemRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (storeItemId <= 0) {
            throw new IllegalArgumentException("storeItemId must be positive.");
        }

        StoreItemRow existing = loadStoreItemById(JdbcClient.create(ds), storeItemId)
                .orElseThrow(() -> new IllegalArgumentException("PBIS store item not found: " + storeItemId));
        if (req.schoolId() > 0 && req.schoolId() != existing.schoolId()) {
            throw new IllegalArgumentException("Cannot move a store item to another school.");
        }
        access.requireManage(ds, actorUserId, existing.schoolId());

        String title = requireNonBlank(req.title(), "Store item title", 160);
        String category = normalizeStoreCategory(req.category());
        String description = trimToNull(req.description(), 500);
        int pointCost = validatePositivePoints(req.pointCost(), "Point cost", 100000);
        Integer stockQty = validateStockQty(req.stockQty());

        locks.withTransactionLock(ds, storeLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    jdbc.sql("""
                                    UPDATE dbo.pbis_store_items
                                    SET title = ?,
                                        category = ?,
                                        description = ?,
                                        point_cost = ?,
                                        stock_qty = ?,
                                        active = ?,
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ? AND school_id = ?
                                    """)
                            .params(title, category, nullableText(description), pointCost,
                                    nullableInt(stockQty), req.active(), storeItemId, existing.schoolId())
                            .update();
                    return null;
                }));

        return loadStoreItemById(JdbcClient.create(ds), storeItemId).orElseThrow();
    }

    public StoreItemRow setStoreItemActive(
            DataSource ds, long actorUserId, long storeItemId, boolean active) {
        Objects.requireNonNull(ds, "ds");
        if (storeItemId <= 0) {
            throw new IllegalArgumentException("storeItemId must be positive.");
        }
        StoreItemRow existing = loadStoreItemById(JdbcClient.create(ds), storeItemId)
                .orElseThrow(() -> new IllegalArgumentException("PBIS store item not found: " + storeItemId));
        access.requireManage(ds, actorUserId, existing.schoolId());

        locks.withTransactionLock(ds, storeLockKey(existing.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    jdbc.sql("""
                                    UPDATE dbo.pbis_store_items
                                    SET active = ?, updated_at = SYSUTCDATETIME()
                                    WHERE id = ? AND school_id = ?
                                    """)
                            .params(active, storeItemId, existing.schoolId())
                            .update();
                    return null;
                }));

        return loadStoreItemById(JdbcClient.create(ds), storeItemId).orElseThrow();
    }

    // ---- 1-Tap Single & Batch Point Awards (Append-Only earn Rows) -----------------------------------------

    public PointLedgerEntry awardPoints(
            DataSource ds, long actorUserId, AwardPointsRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireAward(ds, actorUserId, req.schoolId());
        if (req.schoolYearId() <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }
        if (req.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }

        String locationCode = normalizeOptionalLocation(req.locationCode());
        String note = trimToNull(req.note(), 500);

        long ledgerId = locks.withTransactionLock(ds, storeLockKey(req.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    requireStudentAtSchool(jdbc, req.studentId(), req.schoolId(), req.schoolYearId());
                    int resolvedPoints = resolveAwardPoints(jdbc, req.schoolId(), req.expectationId(), req.points());

                    return jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.pbis_point_ledger (
                                        student_id, school_id, school_year_id, entry_type,
                                        points_delta, expectation_id, store_item_id,
                                        location_code, note, awarded_by_user_id, reversed_ledger_id
                                    ) VALUES (?, ?, ?, N'earn', ?, ?, NULL, ?, ?, ?, NULL);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                            .params(req.studentId(), req.schoolId(), req.schoolYearId(),
                                    resolvedPoints, nullableLong(req.expectationId()),
                                    nullableText(locationCode), nullableText(note), actorUserId)
                            .query(Long.class)
                            .single();
                }));

        return loadLedgerEntryById(JdbcClient.create(ds), ledgerId).orElseThrow();
    }

    public BatchAwardResult awardBatchPoints(
            DataSource ds, long actorUserId, BatchAwardRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireAward(ds, actorUserId, req.schoolId());
        if (req.schoolYearId() <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }

        Set<Long> uniqueStudents = new LinkedHashSet<>();
        for (Long sid : req.studentIds()) {
            if (sid != null && sid > 0) {
                uniqueStudents.add(sid);
            }
        }
        if (uniqueStudents.isEmpty()) {
            throw new IllegalArgumentException("At least one valid studentId is required for batch award.");
        }
        if (uniqueStudents.size() > MAX_BATCH_STUDENTS) {
            throw new IllegalArgumentException(
                    "Batch award cannot exceed " + MAX_BATCH_STUDENTS + " students at once.");
        }

        String locationCode = normalizeOptionalLocation(req.locationCode());
        String note = trimToNull(req.note(), 500);

        List<Long> createdIds = locks.withTransactionLock(ds, storeLockKey(req.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    int resolvedPoints = resolveAwardPoints(jdbc, req.schoolId(), req.expectationId(), req.points());
                    List<Long> ids = new ArrayList<>(uniqueStudents.size());
                    for (Long studentId : uniqueStudents) {
                        requireStudentAtSchool(jdbc, studentId, req.schoolId(), req.schoolYearId());
                        long ledgerId = jdbc.sql("""
                                        SET NOCOUNT ON;
                                        INSERT INTO dbo.pbis_point_ledger (
                                            student_id, school_id, school_year_id, entry_type,
                                            points_delta, expectation_id, store_item_id,
                                            location_code, note, awarded_by_user_id, reversed_ledger_id
                                        ) VALUES (?, ?, ?, N'earn', ?, ?, NULL, ?, ?, ?, NULL);
                                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                        """)
                                .params(studentId, req.schoolId(), req.schoolYearId(),
                                        resolvedPoints, nullableLong(req.expectationId()),
                                        nullableText(locationCode), nullableText(note), actorUserId)
                                .query(Long.class)
                                .single();
                        ids.add(ledgerId);
                    }
                    return ids;
                }));

        JdbcClient readJdbc = JdbcClient.create(ds);
        List<PointLedgerEntry> entries = new ArrayList<>(createdIds.size());
        int totalPoints = 0;
        for (Long id : createdIds) {
            PointLedgerEntry entry = loadLedgerEntryById(readJdbc, id).orElseThrow();
            entries.add(entry);
            totalPoints += entry.pointsDelta();
        }
        return new BatchAwardResult(entries.size(), totalPoints, entries);
    }

    public BatchAwardResult awardSectionRoster(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long schoolYearId,
            long sectionId,
            Long expectationId,
            Integer points,
            String locationCode,
            String note) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        if (sectionId <= 0) {
            throw new IllegalArgumentException("sectionId must be positive.");
        }

        List<Long> studentIds = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT ss.student_id
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        WHERE ss.section_id = ?
                          AND sec.school_id = ?
                          AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ss.end_date IS NULL
                        ORDER BY ss.student_id ASC
                        """)
                .params(sectionId, schoolId)
                .query(Long.class)
                .list();
        if (studentIds.isEmpty()) {
            throw new IllegalArgumentException("No active students found in section " + sectionId + ".");
        }

        return awardBatchPoints(
                ds,
                actorUserId,
                new BatchAwardRequest(schoolId, schoolYearId, studentIds, expectationId, points, locationCode, note));
    }

    // ---- Atomic School Store Redemption (AppLockService Protected) -----------------------------------------

    public RedemptionResult redeemStoreItem(
            DataSource ds, long actorUserId, RedeemStoreItemRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireAward(ds, actorUserId, req.schoolId());
        if (req.schoolYearId() <= 0) {
            throw new IllegalArgumentException("schoolYearId must be positive.");
        }
        if (req.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        if (req.storeItemId() <= 0) {
            throw new IllegalArgumentException("storeItemId must be positive.");
        }

        String note = trimToNull(req.note(), 500);

        record AtomicOutcome(long ledgerId, int remainingBalance, Integer remainingStockQty) {}

        AtomicOutcome outcome = locks.withTransactionLock(ds, storeLockKey(req.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    requireStudentAtSchool(jdbc, req.studentId(), req.schoolId(), req.schoolYearId());

                    record ItemLock(long id, int pointCost, Integer stockQty, boolean active) {}
                    ItemLock item = jdbc.sql("""
                                    SELECT id, point_cost, stock_qty, active
                                    FROM dbo.pbis_store_items WITH (UPDLOCK, HOLDLOCK)
                                    WHERE id = ? AND school_id = ?
                                    """)
                            .params(req.storeItemId(), req.schoolId())
                            .query((rs, n) -> {
                                long itemId = rs.getLong("id");
                                int cost = rs.getInt("point_cost");
                                Integer stock = readNullableInt(rs, "stock_qty");
                                boolean active = rs.getBoolean("active");
                                return new ItemLock(itemId, cost, stock, active);
                            })
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "PBIS store item not found for this school: " + req.storeItemId()));

                    if (!item.active()) {
                        throw new IllegalStateException("Store item is inactive and cannot be redeemed.");
                    }
                    if (item.stockQty() != null && item.stockQty() <= 0) {
                        throw new IllegalStateException("Store item is out of stock.");
                    }

                    Integer balanceVal = jdbc.sql("""
                                    SELECT COALESCE(SUM(points_delta), 0)
                                    FROM dbo.pbis_point_ledger WITH (READCOMMITTEDLOCK)
                                    WHERE student_id = ?
                                      AND school_year_id = ?
                                    """)
                            .params(req.studentId(), req.schoolYearId())
                            .query(Integer.class)
                            .single();
                    int currentBalance = balanceVal == null ? 0 : balanceVal;
                    if (currentBalance < item.pointCost()) {
                        throw new IllegalStateException(
                                "Insufficient PBIS point balance: student has " + currentBalance
                                        + " points but item costs " + item.pointCost() + ".");
                    }

                    Integer nextStock = item.stockQty();
                    if (item.stockQty() != null) {
                        int updated = jdbc.sql("""
                                        UPDATE dbo.pbis_store_items
                                        SET stock_qty = stock_qty - 1,
                                            updated_at = SYSUTCDATETIME()
                                        WHERE id = ?
                                          AND school_id = ?
                                          AND stock_qty > 0
                                        """)
                                .params(item.id(), req.schoolId())
                                .update();
                        if (updated != 1) {
                            throw new IllegalStateException("Store item is out of stock.");
                        }
                        nextStock = item.stockQty() - 1;
                    }

                    long ledgerId = jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.pbis_point_ledger (
                                        student_id, school_id, school_year_id, entry_type,
                                        points_delta, expectation_id, store_item_id,
                                        location_code, note, awarded_by_user_id, reversed_ledger_id
                                    ) VALUES (?, ?, ?, N'spend', ?, NULL, ?, NULL, ?, ?, NULL);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                            .params(req.studentId(), req.schoolId(), req.schoolYearId(),
                                    -item.pointCost(), item.id(), nullableText(note), actorUserId)
                            .query(Long.class)
                            .single();

                    return new AtomicOutcome(ledgerId, currentBalance - item.pointCost(), nextStock);
                }));

        PointLedgerEntry entry = loadLedgerEntryById(JdbcClient.create(ds), outcome.ledgerId()).orElseThrow();
        return new RedemptionResult(entry, outcome.remainingBalance(), outcome.remainingStockQty());
    }

    // ---- Append-Only Ledger Reversal (Offsetting adjustment Row) -------------------------------------------

    public PointLedgerEntry reverseLedgerEntry(
            DataSource ds, long actorUserId, long ledgerEntryId, String reason) {
        Objects.requireNonNull(ds, "ds");
        if (ledgerEntryId <= 0) {
            throw new IllegalArgumentException("ledgerEntryId must be positive.");
        }

        PointLedgerEntry original = loadLedgerEntryById(JdbcClient.create(ds), ledgerEntryId)
                .orElseThrow(() -> new IllegalArgumentException("PBIS ledger entry not found: " + ledgerEntryId));

        SchoolAccess perms = access.accessForSchool(ds, actorUserId, original.schoolId());
        boolean allowed = perms.canManage()
                || (perms.canAward() && original.awardedByUserId() == actorUserId);
        if (!allowed) {
            throw new SecurityException("Not authorized to reverse PBIS ledger entry " + ledgerEntryId);
        }

        String cleanReason = requireNonBlank(reason, "Reversal reason", 500);

        long reversalId = locks.withTransactionLock(ds, storeLockKey(original.schoolId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    if (original.reversedLedgerId() != null) {
                        throw new IllegalStateException("Cannot reverse a reversal adjustment entry.");
                    }
                    Integer alreadyReversed = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.pbis_point_ledger WITH (READCOMMITTEDLOCK)
                                    WHERE reversed_ledger_id = ?
                                    """)
                            .param(ledgerEntryId)
                            .query(Integer.class)
                            .single();
                    if (alreadyReversed != null && alreadyReversed > 0) {
                        throw new IllegalStateException("Ledger entry " + ledgerEntryId + " has already been reversed.");
                    }

                    if (ENTRY_TYPE_SPEND.equals(original.entryType()) && original.storeItemId() != null) {
                        jdbc.sql("""
                                        UPDATE dbo.pbis_store_items
                                        SET stock_qty = stock_qty + 1,
                                            updated_at = SYSUTCDATETIME()
                                        WHERE id = ?
                                          AND school_id = ?
                                          AND stock_qty IS NOT NULL
                                        """)
                                .params(original.storeItemId(), original.schoolId())
                                .update();
                    }

                    return jdbc.sql("""
                                    SET NOCOUNT ON;
                                    INSERT INTO dbo.pbis_point_ledger (
                                        student_id, school_id, school_year_id, entry_type,
                                        points_delta, expectation_id, store_item_id,
                                        location_code, note, awarded_by_user_id, reversed_ledger_id
                                    ) VALUES (?, ?, ?, N'adjustment', ?, ?, ?, ?, ?, ?, ?);
                                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                                    """)
                            .params(original.studentId(), original.schoolId(), original.schoolYearId(),
                                    -original.pointsDelta(), nullableLong(original.expectationId()),
                                    nullableLong(original.storeItemId()), nullableText(original.locationCode()),
                                    cleanReason, actorUserId, original.id())
                            .query(Long.class)
                            .single();
                }));

        return loadLedgerEntryById(JdbcClient.create(ds), reversalId).orElseThrow();
    }

    // ---- Balance, Ledger & Tap Roster Queries --------------------------------------------------------------

    public int getStudentBalance(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        Integer sum = JdbcClient.create(ds)
                .sql("""
                        SELECT COALESCE(SUM(points_delta), 0)
                        FROM dbo.pbis_point_ledger
                        WHERE student_id = ?
                          AND school_year_id = ?
                        """)
                .params(studentId, schoolYearId)
                .query(Integer.class)
                .single();
        return sum == null ? 0 : sum;
    }

    public StudentBalanceSummary getStudentBalanceSummary(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);

        return JdbcClient.create(ds)
                .sql("""
                        SELECT
                            s.id AS student_id,
                            s.last_name COLLATE DATABASE_DEFAULT + N', '
                                + COALESCE(
                                    NULLIF(LTRIM(RTRIM(s.preferred_first_name)) COLLATE DATABASE_DEFAULT, N''),
                                    s.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                            s.sis_id,
                            s.grade_level,
                            COALESCE(SUM(l.points_delta), 0) AS current_balance,
                            COALESCE(SUM(CASE WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'earn' THEN l.points_delta ELSE 0 END), 0) AS total_earned,
                            COALESCE(SUM(CASE WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'spend' THEN -l.points_delta ELSE 0 END), 0) AS total_spent,
                            COALESCE(SUM(CASE WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'adjustment' THEN l.points_delta ELSE 0 END), 0) AS total_adjustments,
                            COALESCE(SUM(CASE WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'earn' THEN 1 ELSE 0 END), 0) AS earn_count,
                            MAX(CASE WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'earn' THEN l.created_at END) AS last_awarded_at
                        FROM dbo.students AS s
                        LEFT JOIN dbo.pbis_point_ledger AS l
                          ON l.student_id = s.id
                         AND l.school_year_id = ?
                        WHERE s.id = ?
                        GROUP BY s.id, s.last_name, s.preferred_first_name, s.first_name, s.sis_id, s.grade_level
                        """)
                .params(schoolYearId, studentId)
                .query((rs, n) -> new StudentBalanceSummary(
                        rs.getLong("student_id"),
                        rs.getString("student_name"),
                        rs.getString("sis_id"),
                        rs.getString("grade_level"),
                        schoolId,
                        schoolYearId,
                        rs.getInt("current_balance"),
                        rs.getInt("total_earned"),
                        rs.getInt("total_spent"),
                        rs.getInt("total_adjustments"),
                        rs.getInt("earn_count"),
                        fromUtcTimestamp(rs.getTimestamp("last_awarded_at"))))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    public List<PointLedgerEntry> listStudentLedger(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId, long studentId, int limit) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        int capped = clampLimit(limit, 100);

        return JdbcClient.create(ds)
                .sql("SELECT TOP (?) " + LEDGER_COLUMNS + LEDGER_FROM + """
                        WHERE l.student_id = ?
                          AND l.school_year_id = ?
                        ORDER BY l.created_at DESC, l.id DESC
                        """)
                .params(capped, studentId, schoolYearId)
                .query(PbisService::mapLedgerEntry)
                .list();
    }

    public List<PointLedgerEntry> listRecentSchoolLedger(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId, int limit) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        int capped = clampLimit(limit, 50);

        return JdbcClient.create(ds)
                .sql("SELECT TOP (?) " + LEDGER_COLUMNS + LEDGER_FROM + """
                        WHERE l.school_id = ?
                          AND l.school_year_id = ?
                        ORDER BY l.created_at DESC, l.id DESC
                        """)
                .params(capped, schoolId, schoolYearId)
                .query(PbisService::mapLedgerEntry)
                .list();
    }

    public SchoolPbisSummary getSchoolSummary(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);

        JdbcClient jdbc = JdbcClient.create(ds);
        record LedgerStats(int earned, int spent, int earnEvents, int uniqueStudents) {}
        LedgerStats stats = jdbc.sql("""
                        SELECT
                            COALESCE(SUM(CASE WHEN entry_type COLLATE DATABASE_DEFAULT = N'earn' THEN points_delta ELSE 0 END), 0) AS total_earned,
                            COALESCE(SUM(CASE WHEN entry_type COLLATE DATABASE_DEFAULT = N'spend' THEN -points_delta ELSE 0 END), 0) AS total_spent,
                            COALESCE(SUM(CASE WHEN entry_type COLLATE DATABASE_DEFAULT = N'earn' THEN 1 ELSE 0 END), 0) AS earn_events,
                            COUNT(DISTINCT CASE WHEN entry_type COLLATE DATABASE_DEFAULT = N'earn' THEN student_id END) AS unique_students
                        FROM dbo.pbis_point_ledger
                        WHERE school_id = ?
                          AND school_year_id = ?
                        """)
                .params(schoolId, schoolYearId)
                .query((rs, n) -> new LedgerStats(
                        rs.getInt("total_earned"),
                        rs.getInt("total_spent"),
                        rs.getInt("earn_events"),
                        rs.getInt("unique_students")))
                .single();

        Integer activeExpectations = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.pbis_expectations
                        WHERE school_id = ? AND active = 1
                        """)
                .param(schoolId)
                .query(Integer.class)
                .single();

        Integer activeStoreItems = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.pbis_store_items
                        WHERE school_id = ? AND active = 1
                        """)
                .param(schoolId)
                .query(Integer.class)
                .single();

        return new SchoolPbisSummary(
                schoolId,
                schoolYearId,
                stats.earned(),
                stats.spent(),
                stats.earnEvents(),
                stats.uniqueStudents(),
                activeExpectations == null ? 0 : activeExpectations,
                activeStoreItems == null ? 0 : activeStoreItems);
    }

    public List<RosterStudentTile> listSectionRosterForTap(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);

        Timestamp startOfTodayUtc = toUtcTimestamp(
                LocalDate.now(clock).atStartOfDay(clock.getZone()).toInstant());
        return JdbcClient.create(ds)
                .sql("""
                        SELECT
                            s.id AS student_id,
                            s.sis_id,
                            s.last_name COLLATE DATABASE_DEFAULT + N', '
                                + COALESCE(
                                    NULLIF(LTRIM(RTRIM(s.preferred_first_name)) COLLATE DATABASE_DEFAULT, N''),
                                    s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                            s.grade_level,
                            COALESCE(SUM(l.points_delta), 0) AS current_balance,
                            COALESCE(SUM(CASE
                                WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'earn' AND l.created_at >= ?
                                THEN l.points_delta ELSE 0 END), 0) AS earned_today
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        JOIN dbo.students AS s ON s.id = ss.student_id
                        LEFT JOIN dbo.pbis_point_ledger AS l
                          ON l.student_id = s.id
                         AND l.school_year_id = ?
                        WHERE ss.section_id = ?
                          AND sec.school_id = ?
                          AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ss.end_date IS NULL
                        GROUP BY s.id, s.sis_id, s.last_name, s.preferred_first_name, s.first_name, s.grade_level
                        ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC
                        """)
                .params(startOfTodayUtc, schoolYearId, sectionId, schoolId)
                .query((rs, n) -> new RosterStudentTile(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        rs.getInt("current_balance"),
                        rs.getInt("earned_today")))
                .list();
    }

    public List<RosterStudentTile> listSchoolStudentsForTap(
            DataSource ds, long actorUserId, long schoolId, long schoolYearId, String searchQuery, int limit) {
        Objects.requireNonNull(ds, "ds");
        access.requireAward(ds, actorUserId, schoolId);
        int capped = clampLimit(limit, 100);
        Timestamp startOfTodayUtc = toUtcTimestamp(
                LocalDate.now(clock).atStartOfDay(clock.getZone()).toInstant());

        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?)
                    s.id AS student_id,
                    s.sis_id,
                    s.last_name COLLATE DATABASE_DEFAULT + N', '
                        + COALESCE(
                            NULLIF(LTRIM(RTRIM(s.preferred_first_name)) COLLATE DATABASE_DEFAULT, N''),
                            s.first_name COLLATE DATABASE_DEFAULT) AS display_name,
                    s.grade_level,
                    COALESCE(SUM(l.points_delta), 0) AS current_balance,
                    COALESCE(SUM(CASE
                        WHEN l.entry_type COLLATE DATABASE_DEFAULT = N'earn' AND l.created_at >= ?
                        THEN l.points_delta ELSE 0 END), 0) AS earned_today
                FROM dbo.students AS s
                LEFT JOIN dbo.pbis_point_ledger AS l
                  ON l.student_id = s.id
                 AND l.school_year_id = ?
                WHERE (s.school_id = ? OR EXISTS (
                    SELECT 1 FROM dbo.enrollments AS e
                    WHERE e.student_id = s.id AND e.school_id = ? AND e.end_date IS NULL
                ))
                  AND s.status COLLATE DATABASE_DEFAULT = N'active' """);

        List<Object> params = new ArrayList<>();
        params.add(capped);
        params.add(startOfTodayUtc);
        params.add(schoolYearId);
        params.add(schoolId);
        params.add(schoolId);

        if (searchQuery != null && !searchQuery.isBlank()) {
            String like = "%" + searchQuery.trim() + "%";
            sql.append("""
                     AND (s.first_name COLLATE DATABASE_DEFAULT LIKE ?
                          OR s.last_name COLLATE DATABASE_DEFAULT LIKE ?
                          OR s.sis_id COLLATE DATABASE_DEFAULT LIKE ?) """);
            params.add(like);
            params.add(like);
            params.add(like);
        }

        sql.append(" GROUP BY s.id, s.sis_id, s.last_name, s.preferred_first_name, s.first_name, s.grade_level "
                + "ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query((rs, n) -> new RosterStudentTile(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("display_name"),
                        rs.getString("grade_level"),
                        rs.getInt("current_balance"),
                        rs.getInt("earned_today")))
                .list();
    }

    public long resolveCurrentSchoolYearId(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured in dbo.school_years."));
    }

    // ---- Internal Helpers ----------------------------------------------------------------------------------

    private static final String LEDGER_COLUMNS = """
            l.id,
            l.student_id,
            s.last_name COLLATE DATABASE_DEFAULT + N', '
                + COALESCE(
                    NULLIF(LTRIM(RTRIM(s.preferred_first_name)) COLLATE DATABASE_DEFAULT, N''),
                    s.first_name COLLATE DATABASE_DEFAULT) AS student_name,
            s.sis_id AS student_sis_id,
            l.school_id,
            l.school_year_id,
            l.entry_type,
            l.points_delta,
            l.expectation_id,
            ex.code AS expectation_code,
            ex.label AS expectation_label,
            l.store_item_id,
            si.title AS store_item_title,
            l.location_code,
            l.note,
            l.awarded_by_user_id,
            u.display_name AS awarded_by_name,
            l.reversed_ledger_id,
            CASE WHEN EXISTS (
                SELECT 1 FROM dbo.pbis_point_ledger AS rev WHERE rev.reversed_ledger_id = l.id
            ) THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_reversed,
            l.created_at
            """;

    private static final String LEDGER_FROM = """
            FROM dbo.pbis_point_ledger AS l
            JOIN dbo.students AS s ON s.id = l.student_id
            JOIN dbo.users AS u ON u.id = l.awarded_by_user_id
            LEFT JOIN dbo.pbis_expectations AS ex ON ex.id = l.expectation_id
            LEFT JOIN dbo.pbis_store_items AS si ON si.id = l.store_item_id
            """;

    private static Optional<ExpectationRow> loadExpectationById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT id, school_id, code, label, description,
                               default_points, badge_color, sort_order, active, created_at, updated_at
                        FROM dbo.pbis_expectations
                        WHERE id = ?
                        """)
                .param(id)
                .query(PbisService::mapExpectation)
                .optional();
    }

    private static Optional<StoreItemRow> loadStoreItemById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT id, school_id, title, category, description,
                               point_cost, stock_qty, active, created_at, updated_at
                        FROM dbo.pbis_store_items
                        WHERE id = ?
                        """)
                .param(id)
                .query(PbisService::mapStoreItem)
                .optional();
    }

    private static Optional<PointLedgerEntry> loadLedgerEntryById(JdbcClient jdbc, long id) {
        return jdbc.sql("SELECT " + LEDGER_COLUMNS + LEDGER_FROM + " WHERE l.id = ?")
                .param(id)
                .query(PbisService::mapLedgerEntry)
                .optional();
    }

    private static ExpectationRow mapExpectation(ResultSet rs, int rowNum) throws SQLException {
        return new ExpectationRow(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("code"),
                rs.getString("label"),
                rs.getString("description"),
                rs.getInt("default_points"),
                rs.getString("badge_color"),
                rs.getInt("sort_order"),
                rs.getBoolean("active"),
                fromUtcTimestamp(rs.getTimestamp("created_at")),
                fromUtcTimestamp(rs.getTimestamp("updated_at")));
    }

    private static StoreItemRow mapStoreItem(ResultSet rs, int rowNum) throws SQLException {
        long id = rs.getLong("id");
        long schoolId = rs.getLong("school_id");
        String title = rs.getString("title");
        String category = rs.getString("category");
        String description = rs.getString("description");
        int pointCost = rs.getInt("point_cost");
        Integer stockQty = readNullableInt(rs, "stock_qty");
        boolean active = rs.getBoolean("active");
        Instant createdAt = fromUtcTimestamp(rs.getTimestamp("created_at"));
        Instant updatedAt = fromUtcTimestamp(rs.getTimestamp("updated_at"));
        return new StoreItemRow(
                id, schoolId, title, category, description, pointCost, stockQty, active, createdAt, updatedAt);
    }

    private static PointLedgerEntry mapLedgerEntry(ResultSet rs, int rowNum) throws SQLException {
        long id = rs.getLong("id");
        long studentId = rs.getLong("student_id");
        String studentName = rs.getString("student_name");
        String studentSisId = rs.getString("student_sis_id");
        long schoolId = rs.getLong("school_id");
        long schoolYearId = rs.getLong("school_year_id");
        String entryType = rs.getString("entry_type");
        int pointsDelta = rs.getInt("points_delta");
        Long expectationId = readNullableLong(rs, "expectation_id");
        String expectationCode = rs.getString("expectation_code");
        String expectationLabel = rs.getString("expectation_label");
        Long storeItemId = readNullableLong(rs, "store_item_id");
        String storeItemTitle = rs.getString("store_item_title");
        String locationCode = rs.getString("location_code");
        String note = rs.getString("note");
        long awardedByUserId = rs.getLong("awarded_by_user_id");
        String awardedByName = rs.getString("awarded_by_name");
        Long reversedLedgerId = readNullableLong(rs, "reversed_ledger_id");
        boolean reversed = rs.getBoolean("is_reversed");
        Instant createdAt = fromUtcTimestamp(rs.getTimestamp("created_at"));
        return new PointLedgerEntry(
                id, studentId, studentName, studentSisId, schoolId, schoolYearId,
                entryType, pointsDelta, expectationId, expectationCode, expectationLabel,
                storeItemId, storeItemTitle, locationCode, note,
                awardedByUserId, awardedByName, reversedLedgerId, reversed, createdAt);
    }

    private static int resolveAwardPoints(
            JdbcClient jdbc, long schoolId, Long expectationId, Integer requestedPoints) {
        Integer defaultPts = null;
        if (expectationId != null) {
            record ExpCheck(int defaultPoints, boolean active) {}
            ExpCheck exp = jdbc.sql("""
                            SELECT default_points, active
                            FROM dbo.pbis_expectations
                            WHERE id = ? AND school_id = ?
                            """)
                    .params(expectationId, schoolId)
                    .query((rs, n) -> new ExpCheck(rs.getInt("default_points"), rs.getBoolean("active")))
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "PBIS expectation not found for this school: " + expectationId));
            if (!exp.active()) {
                throw new IllegalStateException("PBIS expectation is inactive and cannot be awarded.");
            }
            defaultPts = exp.defaultPoints();
        }
        int points = requestedPoints != null ? requestedPoints : (defaultPts != null ? defaultPts : 1);
        return validatePositivePoints(points, "Award points", 1000);
    }

    private static void requireStudentAtSchool(
            JdbcClient jdbc, long studentId, long schoolId, long schoolYearId) {
        Integer found = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.students AS s
                        WHERE s.id = ?
                          AND (
                              s.school_id = ?
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.enrollments AS e
                                  WHERE e.student_id = s.id
                                    AND e.school_id = ?
                                    AND (e.school_year_id = ? OR e.end_date IS NULL)
                              )
                          )
                        """)
                .params(studentId, schoolId, schoolId, schoolYearId)
                .query(Integer.class)
                .single();
        if (found == null || found == 0) {
            throw new IllegalArgumentException(
                    "Student " + studentId + " is not enrolled at school " + schoolId + ".");
        }
    }

    private static Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static Integer readNullableInt(ResultSet rs, String column) throws SQLException {
        int v = rs.getInt(column);
        return rs.wasNull() ? null : v;
    }

    private static String schoolConfigLockKey(long schoolId) {
        return "pbis:config:" + schoolId;
    }

    private static String storeLockKey(long schoolId) {
        return "pbis:store:" + schoolId;
    }

    private static int clampLimit(int limit, int defaultVal) {
        if (limit <= 0) {
            return defaultVal;
        }
        return Math.min(limit, MAX_LIST_LIMIT);
    }

    private static int validatePositivePoints(int points, String label, int max) {
        if (points <= 0 || points > max) {
            throw new IllegalArgumentException(label + " must be between 1 and " + max + ".");
        }
        return points;
    }

    private static Integer validateStockQty(Integer stockQty) {
        if (stockQty != null && stockQty < 0) {
            throw new IllegalArgumentException("Stock quantity cannot be negative.");
        }
        return stockQty;
    }

    private static String normalizeCode(String value, String label, int maxLen) {
        String trimmed = requireNonBlank(value, label, maxLen);
        return trimmed.toLowerCase(Locale.ROOT).replaceAll("\\s+", "_");
    }

    private static String normalizeBadgeColor(String color) {
        if (color == null || color.isBlank()) {
            return "teal";
        }
        String clean = color.trim().toLowerCase(Locale.ROOT);
        if (!BADGE_COLORS.contains(clean)) {
            throw new IllegalArgumentException("Unsupported PBIS badge color: " + color);
        }
        return clean;
    }

    private static String normalizeStoreCategory(String category) {
        if (category == null || category.isBlank()) {
            return "privilege";
        }
        String clean = category.trim().toLowerCase(Locale.ROOT);
        if (!STORE_CATEGORIES.contains(clean)) {
            throw new IllegalArgumentException("Unsupported PBIS store category: " + category);
        }
        return clean;
    }

    private static String normalizeOptionalLocation(String locationCode) {
        String trimmed = trimToNull(locationCode, 40);
        if (trimmed == null) {
            return null;
        }
        String normalized = trimmed.toLowerCase(Locale.ROOT);
        if (!LOCATION_CODES.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported PBIS location code: " + locationCode);
        }
        return normalized;
    }

    private static String requireNonBlank(String value, String label, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " is required.");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLen) {
            throw new IllegalArgumentException(label + " cannot exceed " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static String trimToNull(String value, int maxLen) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableLong(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableInt(Integer value) {
        return value == null ? new SqlParameterValue(Types.INTEGER, null) : value;
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited PBIS transaction failed.", e);
        }
    }
}
