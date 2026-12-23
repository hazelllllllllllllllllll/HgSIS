package org.hydrogen.domain.lockers;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.lockers.LockerParkingModels.*;
import org.hydrogen.domain.lockers.ParkingFeeBridge.ParkingFeeChargeRequest;
import org.hydrogen.domain.lockers.ParkingFeeBridge.PostedParkingFee;
import org.hydrogen.domain.portals.PortalAccessService;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Core domain service for school parking lots, {@link AppLockService}-serialized permit issuance
 * strictly enforcing {@code active_count < capacity}, optional idempotent {@code fee_category = 'parking'}
 * charge posting via {@link ParkingFeeBridge}, permit revocation with optional unpaid fee voiding,
 * license plate/permit/student lookup, and read-only Student Profile &amp; Portal summaries ({@code V087}).
 */
public class ParkingPermitService {

    private static final int LOCK_SECONDS = 10;

    private final LockerParkingAccessService access;
    private final AppLockService locks;
    private final ParkingFeeBridge feeBridge;
    private final PortalAccessService portalAccess;

    public ParkingPermitService(
            LockerParkingAccessService access,
            AppLockService locks,
            ParkingFeeBridge feeBridge,
            PortalAccessService portalAccess) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = locks != null ? locks : new AppLockService();
        this.feeBridge = feeBridge != null ? feeBridge : new NoOpParkingFeeBridge();
        this.portalAccess = portalAccess != null ? portalAccess : new PortalAccessService();
    }

    public boolean isFeesModuleActive(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return feeBridge.isFeesModuleActive(ds);
    }

    // ---- Parking Lots CRUD ---------------------------------------------------------------------------------

    public List<ParkingLotView> listLots(
            DataSource ds, long actorUserId, long schoolId, boolean activeOnly) {
        Objects.requireNonNull(ds, "ds");
        access.requireParkingView(ds, actorUserId, schoolId);

        StringBuilder sql = new StringBuilder(LOT_VIEW_SELECT);
        sql.append(" WHERE lot.school_id = ? ");
        if (activeOnly) {
            sql.append(" AND lot.active = 1 ");
        }
        sql.append(" ORDER BY lot.active DESC, lot.lot_code ASC, lot.id ASC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .param(schoolId)
                .query(ParkingPermitService::mapLotView)
                .list();
    }

    public Optional<ParkingLotView> getLot(DataSource ds, long actorUserId, long lotId) {
        Objects.requireNonNull(ds, "ds");
        if (lotId <= 0) {
            return Optional.empty();
        }
        Optional<ParkingLotView> found = loadLotViewById(JdbcClient.create(ds), lotId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        access.requireParkingView(ds, actorUserId, found.get().schoolId());
        return found;
    }

    public ParkingLotView createLot(DataSource ds, long actorUserId, SaveParkingLotRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        access.requireParkingManage(ds, actorUserId, req.schoolId());

        String lotCode = requireNonBlank(req.lotCode(), "Lot code", 32).toUpperCase(Locale.ROOT);
        String name = requireNonBlank(req.name(), "Lot name", 120);
        if (req.capacity() < 0) {
            throw new IllegalArgumentException("Parking lot capacity cannot be negative.");
        }
        Long feeCatalogId = normalizePositiveId(req.defaultFeeCatalogId());
        validateOptionalParkingFeeCatalog(JdbcClient.create(ds), feeCatalogId);

        long id = locks.withTransactionLock(ds, "parking:school:" + req.schoolId(), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.parking_lots (
                            school_id, lot_code, name, capacity, default_fee_catalog_id, active
                        ) VALUES (?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                        .params(req.schoolId(), lotCode, name, req.capacity(),
                                nullableLong(feeCatalogId), req.active())
                        .query(Long.class)
                        .single()));

        return loadLotViewById(JdbcClient.create(ds), id).orElseThrow();
    }

    public ParkingLotView updateLot(DataSource ds, long actorUserId, long lotId, SaveParkingLotRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (lotId <= 0) {
            throw new IllegalArgumentException("lotId must be positive.");
        }
        ParkingLotView existing = loadLotViewById(JdbcClient.create(ds), lotId)
                .orElseThrow(() -> new IllegalArgumentException("Parking lot not found: " + lotId));
        if (req.schoolId() > 0 && req.schoolId() != existing.schoolId()) {
            throw new IllegalArgumentException("Cannot move a parking lot to a different school.");
        }
        access.requireParkingManage(ds, actorUserId, existing.schoolId());

        String lotCode = requireNonBlank(req.lotCode(), "Lot code", 32).toUpperCase(Locale.ROOT);
        String name = requireNonBlank(req.name(), "Lot name", 120);
        if (req.capacity() < 0) {
            throw new IllegalArgumentException("Parking lot capacity cannot be negative.");
        }
        Long feeCatalogId = normalizePositiveId(req.defaultFeeCatalogId());
        validateOptionalParkingFeeCatalog(JdbcClient.create(ds), feeCatalogId);

        locks.withTransactionLock(ds, lotLockKey(lotId), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    Integer activeCount = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.student_parking_permits
                                    WHERE lot_id = ?
                                      AND status COLLATE DATABASE_DEFAULT = N'active'
                                    """)
                            .param(lotId)
                            .query(Integer.class)
                            .single();
                    int activePermits = activeCount == null ? 0 : activeCount;
                    if (req.capacity() < activePermits) {
                        throw new IllegalStateException(
                                "Cannot reduce lot capacity to " + req.capacity()
                                        + " while " + activePermits + " active permits are issued.");
                    }

                    jdbc.sql("""
                            UPDATE dbo.parking_lots
                            SET lot_code = ?,
                                name = ?,
                                capacity = ?,
                                default_fee_catalog_id = ?,
                                active = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(lotCode, name, req.capacity(), nullableLong(feeCatalogId), req.active(), lotId)
                            .update();
                    return null;
                }));

        return loadLotViewById(JdbcClient.create(ds), lotId).orElseThrow();
    }

    public List<ParkingFeeCatalogOption> listParkingFeeCatalogItems(
            DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        access.requireParkingView(ds, actorUserId, schoolId);
        if (!feeBridge.isFeesModuleActive(ds)) {
            return List.of();
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_id, item_code, title, default_amount
                        FROM dbo.fee_catalog_items
                        WHERE active = 1
                          AND fee_category COLLATE DATABASE_DEFAULT = N'parking'
                          AND (school_id IS NULL OR school_id = ?)
                        ORDER BY CASE WHEN school_id = ? THEN 0 ELSE 1 END, title ASC, id ASC
                        """)
                .params(schoolId, schoolId)
                .query((rs, n) -> {
                    long sId = rs.getLong("school_id");
                    boolean sNull = rs.wasNull();
                    return new ParkingFeeCatalogOption(
                            rs.getLong("id"),
                            sNull ? null : sId,
                            rs.getString("item_code"),
                            rs.getString("title"),
                            rs.getBigDecimal("default_amount"));
                })
                .list();
    }

    // ---- Permit Issuance, Revocation & Lookup --------------------------------------------------------------

    public ParkingPermitView issuePermit(DataSource ds, long actorUserId, IssueParkingPermitRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (req.lotId() <= 0 || req.studentId() <= 0) {
            throw new IllegalArgumentException("lotId and studentId must be positive.");
        }
        access.requireParkingManage(ds, actorUserId, req.schoolId());

        String permitNumber = requireNonBlank(req.permitNumber(), "Permit number", 32).toUpperCase(Locale.ROOT);
        String licensePlate = requireNonBlank(req.licensePlate(), "License plate", 24).toUpperCase(Locale.ROOT);
        String vehicleMake = trimToNull(req.vehicleMake(), 60);
        String vehicleModel = trimToNull(req.vehicleModel(), 60);
        String vehicleColor = trimToNull(req.vehicleColor(), 40);
        Integer vehicleYear = req.vehicleYear();
        if (vehicleYear != null && (vehicleYear < 1950 || vehicleYear > 2100)) {
            throw new IllegalArgumentException("Vehicle year must be between 1950 and 2100.");
        }
        if (req.feeAmountOverride() != null && req.feeAmountOverride().signum() < 0) {
            throw new IllegalArgumentException("Parking fee amount cannot be negative.");
        }

        long permitId = locks.withTransactionLock(ds, lotLockKey(req.lotId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    record LotRow(long schoolId, String lotCode, String name, int capacity,
                                  Long defaultFeeCatalogId, boolean active) {}
                    LotRow lot = jdbc.sql("""
                                    SELECT school_id, lot_code, name, capacity, default_fee_catalog_id, active
                                    FROM dbo.parking_lots
                                    WHERE id = ?
                                    """)
                            .param(req.lotId())
                            .query((rs, n) -> {
                                long fId = rs.getLong("default_fee_catalog_id");
                                boolean fNull = rs.wasNull();
                                return new LotRow(
                                        rs.getLong("school_id"),
                                        rs.getString("lot_code"),
                                        rs.getString("name"),
                                        rs.getInt("capacity"),
                                        fNull ? null : fId,
                                        rs.getBoolean("active"));
                            })
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException("Parking lot not found: " + req.lotId()));
                    if (lot.schoolId() != req.schoolId()) {
                        throw new IllegalArgumentException("Parking lot does not belong to school " + req.schoolId());
                    }
                    if (!lot.active()) {
                        throw new IllegalStateException("Parking lot '" + lot.lotCode() + "' is inactive.");
                    }

                    LockerService.requireActiveStudentAtSchool(jdbc, req.studentId(), req.schoolId());
                    long syId = LockerService.resolveSchoolYearId(jdbc, req.schoolYearId());

                    Integer activeInLot = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.student_parking_permits
                                    WHERE lot_id = ?
                                      AND status COLLATE DATABASE_DEFAULT = N'active'
                                    """)
                            .param(req.lotId())
                            .query(Integer.class)
                            .single();
                    int currentActive = activeInLot == null ? 0 : activeInLot;
                    if (currentActive >= lot.capacity()) {
                        throw new IllegalStateException(
                                "Parking lot '" + lot.lotCode() + "' is at capacity ("
                                        + currentActive + "/" + lot.capacity() + ").");
                    }

                    Integer studentActive = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.student_parking_permits
                                    WHERE student_id = ?
                                      AND school_year_id = ?
                                      AND status COLLATE DATABASE_DEFAULT = N'active'
                                    """)
                            .params(req.studentId(), syId)
                            .query(Integer.class)
                            .single();
                    if (studentActive != null && studentActive > 0) {
                        throw new IllegalStateException(
                                "Student already holds an active parking permit for this school year.");
                    }

                    Integer duplicateNumber = jdbc.sql("""
                                    SELECT COUNT(*)
                                    FROM dbo.student_parking_permits
                                    WHERE school_id = ?
                                      AND school_year_id = ?
                                      AND permit_number COLLATE DATABASE_DEFAULT = ?
                                      AND status COLLATE DATABASE_DEFAULT = N'active'
                                    """)
                            .params(req.schoolId(), syId, permitNumber)
                            .query(Integer.class)
                            .single();
                    if (duplicateNumber != null && duplicateNumber > 0) {
                        throw new IllegalStateException(
                                "Permit number '" + permitNumber + "' is already active for this school year.");
                    }

                    boolean feesActive = req.assessFee() && feeBridge.isFeesModuleActive(ds);
                    String initialFeeSync = !req.assessFee()
                            ? "not_billed"
                            : (feesActive ? "not_billed" : "fees_module_inactive");

                    long insertedId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.student_parking_permits (
                                school_id, school_year_id, lot_id, student_id,
                                permit_number, license_plate,
                                vehicle_make, vehicle_model, vehicle_color, vehicle_year,
                                fee_obligation_id, fee_sync_status, status,
                                issued_at, issued_by_user_id
                            ) VALUES (
                                ?, ?, ?, ?,
                                ?, ?,
                                ?, ?, ?, ?,
                                NULL, ?, N'active',
                                SYSUTCDATETIME(), ?
                            );
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                            .params(
                                    req.schoolId(), syId, req.lotId(), req.studentId(),
                                    permitNumber, licensePlate,
                                    nullableText(vehicleMake), nullableText(vehicleModel),
                                    nullableText(vehicleColor), nullableSmallInt(vehicleYear),
                                    initialFeeSync, actorUserId)
                            .query(Long.class)
                            .single();

                    if (req.assessFee() && feesActive) {
                        Long catalogId = normalizePositiveId(req.feeCatalogId());
                        if (catalogId == null) {
                            catalogId = lot.defaultFeeCatalogId();
                        }
                        String desc = "Parking Permit " + permitNumber + " (" + lot.lotCode() + ")";
                        Optional<PostedParkingFee> posted = feeBridge.postParkingCharge(ds, new ParkingFeeChargeRequest(
                                insertedId,
                                req.studentId(),
                                req.schoolId(),
                                syId,
                                catalogId,
                                req.feeAmountOverride(),
                                permitNumber,
                                desc,
                                actorUserId));
                        if (posted.isPresent()) {
                            jdbc.sql("""
                                    UPDATE dbo.student_parking_permits
                                    SET fee_obligation_id = ?,
                                        fee_sync_status = N'posted',
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .params(posted.get().obligationId(), insertedId)
                                    .update();
                        } else if (!feeBridge.isFeesModuleActive(ds)) {
                            jdbc.sql("""
                                    UPDATE dbo.student_parking_permits
                                    SET fee_sync_status = N'fees_module_inactive',
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .param(insertedId)
                                    .update();
                        }
                    }

                    return insertedId;
                }));

        return loadPermitViewById(JdbcClient.create(ds), permitId).orElseThrow();
    }

    public ParkingPermitView revokePermit(
            DataSource ds, long actorUserId, long permitId, RevokeParkingPermitRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (permitId <= 0) {
            throw new IllegalArgumentException("permitId must be positive.");
        }
        String reason = requireNonBlank(req.reason(), "Revocation reason", 300);

        ParkingPermitView existing = loadPermitViewById(JdbcClient.create(ds), permitId)
                .orElseThrow(() -> new IllegalArgumentException("Parking permit not found: " + permitId));
        access.requireParkingManage(ds, actorUserId, existing.schoolId());

        locks.withTransactionLock(ds, lotLockKey(existing.lotId()), LOCK_SECONDS, jdbc ->
                runAudited(ds, actorUserId, () -> {
                    record PermitState(String status, Long feeObligationId, String feeSyncStatus) {}
                    PermitState state = jdbc.sql("""
                                    SELECT status, fee_obligation_id, fee_sync_status
                                    FROM dbo.student_parking_permits
                                    WHERE id = ?
                                    """)
                            .param(permitId)
                            .query((rs, n) -> {
                                long obId = rs.getLong("fee_obligation_id");
                                boolean obNull = rs.wasNull();
                                return new PermitState(
                                        rs.getString("status"),
                                        obNull ? null : obId,
                                        rs.getString("fee_sync_status"));
                            })
                            .optional()
                            .orElseThrow(() -> new IllegalArgumentException("Parking permit not found: " + permitId));
                    if (!"active".equalsIgnoreCase(state.status())) {
                        throw new IllegalStateException(
                                "Only active parking permits can be revoked (current status: " + state.status() + ").");
                    }

                    jdbc.sql("""
                            UPDATE dbo.student_parking_permits
                            SET status = N'revoked',
                                revoked_at = SYSUTCDATETIME(),
                                revoked_by_user_id = ?,
                                revoked_reason = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)
                            .params(actorUserId, reason, permitId)
                            .update();

                    if (req.voidUnpaidFee()
                            && state.feeObligationId() != null
                            && "posted".equalsIgnoreCase(state.feeSyncStatus())) {
                        boolean voided = feeBridge.voidUnpaidCharge(
                                ds, state.feeObligationId(), reason, actorUserId);
                        if (voided) {
                            jdbc.sql("""
                                    UPDATE dbo.student_parking_permits
                                    SET fee_sync_status = N'voided',
                                        updated_at = SYSUTCDATETIME()
                                    WHERE id = ?
                                    """)
                                    .param(permitId)
                                    .update();
                        }
                    }
                    return null;
                }));

        return loadPermitViewById(JdbcClient.create(ds), permitId).orElseThrow();
    }

    public Optional<ParkingPermitView> getPermit(DataSource ds, long actorUserId, long permitId) {
        Objects.requireNonNull(ds, "ds");
        if (permitId <= 0) {
            return Optional.empty();
        }
        Optional<ParkingPermitView> found = loadPermitViewById(JdbcClient.create(ds), permitId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        access.requireParkingView(ds, actorUserId, found.get().schoolId());
        return found;
    }

    public List<ParkingPermitView> listPermits(
            DataSource ds,
            long actorUserId,
            long schoolId,
            Long schoolYearId,
            Long lotId,
            String statusFilter,
            String query) {
        Objects.requireNonNull(ds, "ds");
        access.requireParkingView(ds, actorUserId, schoolId);

        JdbcClient jdbc = JdbcClient.create(ds);
        long resolvedSy = LockerService.resolveSchoolYearId(jdbc, schoolYearId);

        StringBuilder sql = new StringBuilder(PERMIT_VIEW_SELECT);
        sql.append(" WHERE p.school_id = ? AND p.school_year_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(schoolId);
        params.add(resolvedSy);

        if (lotId != null && lotId > 0) {
            sql.append(" AND p.lot_id = ? ");
            params.add(lotId);
        }
        String cleanStatus = trimToNull(statusFilter, 16);
        if (cleanStatus != null && !"all".equalsIgnoreCase(cleanStatus)) {
            sql.append(" AND p.status COLLATE DATABASE_DEFAULT = ? ");
            params.add(cleanStatus.toLowerCase(Locale.ROOT));
        }
        String cleanQuery = trimToNull(query, 120);
        if (cleanQuery != null) {
            appendPermitSearchClause(sql, params, cleanQuery);
        }
        sql.append(" ORDER BY CASE WHEN p.status COLLATE DATABASE_DEFAULT = N'active' THEN 0 ELSE 1 END, p.issued_at DESC, p.id DESC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query(ParkingPermitService::mapPermitView)
                .list();
    }

    public List<ParkingPermitView> lookupPermits(
            DataSource ds, long actorUserId, long schoolId, String query, int limit) {
        Objects.requireNonNull(ds, "ds");
        access.requireParkingView(ds, actorUserId, schoolId);

        int clampedLimit = limit <= 0 ? 50 : Math.min(limit, 200);
        String cleanQuery = trimToNull(query, 120);

        StringBuilder sql = new StringBuilder("SELECT TOP (?) ");
        sql.append(PERMIT_VIEW_COLUMNS);
        sql.append(" ");
        sql.append(PERMIT_VIEW_FROM);
        sql.append(" WHERE p.school_id = ? ");
        List<Object> params = new ArrayList<>();
        params.add(clampedLimit);
        params.add(schoolId);

        if (cleanQuery != null) {
            appendPermitSearchClause(sql, params, cleanQuery);
        }
        sql.append(" ORDER BY CASE WHEN p.status COLLATE DATABASE_DEFAULT = N'active' THEN 0 ELSE 1 END, p.issued_at DESC, p.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(ParkingPermitService::mapPermitView)
                .list();
    }

    // ---- Read-Only Student Profile & Portal Summaries ------------------------------------------------------

    public StudentProfileLockerParkingSummary loadStudentProfileSummary(
            DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return LockerService.loadStudentProfileSummaryInternal(ds, access, actorUserId, studentId);
    }

    public PortalLockerParkingSummary loadPortalSummary(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return LockerService.loadPortalSummaryUnchecked(ds, studentId);
    }

    public PortalLockerParkingSummary loadPortalSummary(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        return LockerService.loadPortalSummaryAuthorized(ds, portalAccess, actorUserId, studentId);
    }

    // ---- Internal Query & Mapping Helpers ------------------------------------------------------------------

    private static final String LOT_VIEW_SELECT = """
            SELECT lot.id,
                   lot.school_id,
                   sc.name AS school_name,
                   lot.lot_code,
                   lot.name,
                   lot.capacity,
                   (
                       SELECT COUNT(*)
                       FROM dbo.student_parking_permits AS p
                       WHERE p.lot_id = lot.id
                         AND p.status COLLATE DATABASE_DEFAULT = N'active'
                   ) AS active_permit_count,
                   lot.default_fee_catalog_id,
                   cat.title AS default_fee_catalog_title,
                   cat.default_amount AS default_fee_amount,
                   lot.active
            FROM dbo.parking_lots AS lot
            JOIN dbo.schools AS sc ON sc.id = lot.school_id
            LEFT JOIN dbo.fee_catalog_items AS cat ON cat.id = lot.default_fee_catalog_id
            """;

    private static final String PERMIT_VIEW_COLUMNS = """
            p.id,
            p.school_id,
            sc.name AS school_name,
            p.school_year_id,
            p.lot_id,
            lot.lot_code,
            lot.name AS lot_name,
            p.student_id,
            st.first_name,
            st.last_name,
            st.preferred_first_name,
            st.sis_id,
            st.grade_level,
            p.permit_number,
            p.license_plate,
            p.vehicle_make,
            p.vehicle_model,
            p.vehicle_color,
            p.vehicle_year,
            p.fee_obligation_id,
            p.fee_sync_status,
            p.status,
            p.issued_at,
            p.issued_by_user_id,
            p.revoked_at,
            p.revoked_by_user_id,
            p.revoked_reason
            """;

    private static final String PERMIT_VIEW_FROM = """
             FROM dbo.student_parking_permits AS p
            JOIN dbo.schools AS sc ON sc.id = p.school_id
            JOIN dbo.parking_lots AS lot ON lot.id = p.lot_id
            JOIN dbo.students AS st ON st.id = p.student_id
            """;

    private static final String PERMIT_VIEW_SELECT = "SELECT " + PERMIT_VIEW_COLUMNS + " " + PERMIT_VIEW_FROM;

    private static Optional<ParkingLotView> loadLotViewById(JdbcClient jdbc, long lotId) {
        return jdbc.sql(LOT_VIEW_SELECT + " WHERE lot.id = ?")
                .param(lotId)
                .query(ParkingPermitService::mapLotView)
                .optional();
    }

    private static ParkingLotView mapLotView(ResultSet rs, int rowNum) throws SQLException {
        int capacity = rs.getInt("capacity");
        int activeCount = rs.getInt("active_permit_count");
        long feeCatId = rs.getLong("default_fee_catalog_id");
        boolean feeCatNull = rs.wasNull();
        return new ParkingLotView(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("lot_code"),
                rs.getString("name"),
                capacity,
                activeCount,
                Math.max(0, capacity - activeCount),
                feeCatNull ? null : feeCatId,
                feeCatNull ? null : rs.getString("default_fee_catalog_title"),
                feeCatNull ? null : rs.getBigDecimal("default_fee_amount"),
                rs.getBoolean("active"));
    }

    private static Optional<ParkingPermitView> loadPermitViewById(JdbcClient jdbc, long permitId) {
        return jdbc.sql(PERMIT_VIEW_SELECT + " WHERE p.id = ?")
                .param(permitId)
                .query(ParkingPermitService::mapPermitView)
                .optional();
    }

    private static ParkingPermitView mapPermitView(ResultSet rs, int rowNum) throws SQLException {
        int yearVal = rs.getInt("vehicle_year");
        Integer vehicleYear = rs.wasNull() ? null : yearVal;
        long obId = rs.getLong("fee_obligation_id");
        boolean obNull = rs.wasNull();
        long issuedBy = rs.getLong("issued_by_user_id");
        boolean issuedByNull = rs.wasNull();
        long revokedBy = rs.getLong("revoked_by_user_id");
        boolean revokedByNull = rs.wasNull();
        return new ParkingPermitView(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getLong("lot_id"),
                rs.getString("lot_code"),
                rs.getString("lot_name"),
                rs.getLong("student_id"),
                LockerParkingModels.formatStudentName(
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name")),
                rs.getString("sis_id"),
                rs.getString("grade_level"),
                rs.getString("permit_number"),
                rs.getString("license_plate"),
                rs.getString("vehicle_make"),
                rs.getString("vehicle_model"),
                rs.getString("vehicle_color"),
                vehicleYear,
                obNull ? null : obId,
                rs.getString("fee_sync_status"),
                rs.getString("status"),
                LockerParkingModels.toUtcInstant(rs.getTimestamp("issued_at")),
                issuedByNull ? null : issuedBy,
                LockerParkingModels.toUtcInstant(rs.getTimestamp("revoked_at")),
                revokedByNull ? null : revokedBy,
                rs.getString("revoked_reason"));
    }

    private static void appendPermitSearchClause(StringBuilder sql, List<Object> params, String query) {
        String like = "%" + LockerParkingModels.escapeLike(query) + "%";
        sql.append("""
                 AND (
                     p.license_plate COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     OR p.permit_number COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     OR lot.lot_code COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     OR lot.name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     OR st.sis_id COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     OR st.first_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     OR st.last_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     OR st.preferred_first_name COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     OR (st.first_name + N' ' + st.last_name) COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                     OR (st.last_name + N', ' + st.first_name) COLLATE DATABASE_DEFAULT LIKE ? ESCAPE N'!'
                 )
                """);
        for (int i = 0; i < 10; i++) {
            params.add(like);
        }
    }

    private static void validateOptionalParkingFeeCatalog(JdbcClient jdbc, Long feeCatalogId) {
        if (feeCatalogId == null) {
            return;
        }
        String category = jdbc.sql("""
                        SELECT fee_category
                        FROM dbo.fee_catalog_items
                        WHERE id = ?
                        """)
                .param(feeCatalogId)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Default fee catalog item not found: " + feeCatalogId));
        if (!"parking".equalsIgnoreCase(category)) {
            throw new IllegalArgumentException(
                    "Parking lot default fee catalog item must have fee_category = 'parking'.");
        }
    }

    private static String lotLockKey(long lotId) {
        return "parking:lot:" + lotId;
    }

    private static Long normalizePositiveId(Long id) {
        return (id == null || id <= 0) ? null : id;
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

    private static Object nullableSmallInt(Integer value) {
        return value == null ? new SqlParameterValue(Types.SMALLINT, null) : value.shortValue();
    }

    private static <T> T runAudited(DataSource ds, long actorUserId, Supplier<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.get());
        } catch (SQLException e) {
            throw new IllegalStateException("Audited parking transaction failed.", e);
        }
    }
}
