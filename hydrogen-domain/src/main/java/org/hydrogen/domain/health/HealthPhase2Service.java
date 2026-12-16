package org.hydrogen.domain.health;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.health.HealthAccessService.DeskAccess;
import org.hydrogen.domain.health.HealthPhase2Models.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * School Health &amp; Clinic Phase 2 service ({@code V017}), Tier 2B only:
 * <ul>
 *   <li>Daily Clinic Log ({@code health_clinic_visits}) and the attendance dismissal bridge, driven by
 *       {@code health_district_settings.attendance_dismissal_mode};</li>
 *   <li>medication orders with optional RN co-sign, medication inventory with an append-only transaction
 *       ledger, and the append-only Medication Administration Record (MAR) with controlled-substance
 *       second-staff witness enforcement.</li>
 * </ul>
 *
 * <p>Every entry point fails closed: the health module must be enabled and the actor must hold the specific
 * permission ({@code health.clinic_log}, {@code health.mar}, {@code health.manage_med_orders},
 * {@code health.rn_cosign}) plus reach to the student's building. Ledger tables are never updated or deleted;
 * corrections are new rows ({@code amendment_of_id}).
 */
public class HealthPhase2Service {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private static final String PERM_CLINIC_LOG = "health.clinic_log";
    private static final String PERM_MAR = "health.mar";
    private static final String PERM_MANAGE_ORDERS = "health.manage_med_orders";
    private static final String PERM_RN_COSIGN = "health.rn_cosign";
    private static final String PERM_ATTENDANCE_MARKS = "attendance.record_marks";
    private static final String PERM_EMERGENCY_STOCK = "health.emergency_stock_manage";
    private static final String PERM_TRAINED_STAFF = "health.trained_staff_manage";
    private static final String PERM_HEALTH_DESK = "health.desk";

    /** Neutral note written to attendance: never a diagnosis or complaint. */
    public static final String ATTENDANCE_NOTE = "School clinic dismissal";

    private static final Set<String> CHECKOUT_STATUSES =
            Set.of("returned_to_class", "sent_home", "ems_transport", "left_other");
    private static final Set<String> ROUTES = Set.of("oral", "inhaled", "injected_auto", "topical", "other");
    private static final Set<String> SCHEDULE_TYPES = Set.of("scheduled", "prn", "emergency_rescue");
    private static final Set<String> MAR_OUTCOMES = Set.of("given", "refused", "absent", "held");
    private static final Set<String> AMEND_OUTCOMES = Set.of("given", "refused", "absent", "held", "error_voided");
    private static final Set<String> EMERGENCY_AGENT_KINDS =
            Set.of("epinephrine_adult", "epinephrine_pediatric", "opioid_antagonist_naloxone");
    private static final Set<String> EMERGENCY_STOCK_STATUSES = Set.of("active", "used", "expired", "retired");
    private static final Set<String> TRAINING_KINDS = Set.of(
            "epinephrine_auto_injector", "opioid_antagonist_naloxone", "cpr_aed", "seizure_first_aid", "diabetes_care");
    private static final Set<String> TRAINING_STATUSES = Set.of("active", "expired", "revoked");
    private static final int MIN_STOCK_EPI_DOSES = 2;
    private static final int MIN_STOCK_EPI_TRAINED_STAFF = 2;

    private static final BigDecimal MAX_DECIMAL_9_2 = new BigDecimal("9999999.99");

    private final HealthAccessService access;

    public HealthPhase2Service(HealthAccessService access) {
        this.access = Objects.requireNonNull(access, "access");
    }

    // =====================================================================================================
    // Daily Clinic Log
    // =====================================================================================================

    public ClinicDashboardView loadClinicDashboard(
            DataSource ds, long userId, Long schoolIdFilter, LocalDate visitDate) {
        DeskAccess desk = requireClinicLog(ds, userId);
        requireSchoolFilterAllowed(desk, schoolIdFilter);
        LocalDate date = visitDate == null ? LocalDate.now() : visitDate;
        Settings settings = loadSettings(ds);

        List<ClinicVisitRow> inClinic = queryVisits(
                ds, desk, schoolIdFilter, "v.status = N'in_clinic'", List.of(),
                "v.checked_in_at ASC, v.id ASC");
        List<ClinicVisitRow> completed = queryVisits(
                ds, desk, schoolIdFilter, "v.visit_date = ? AND v.status <> N'in_clinic'",
                List.of(Date.valueOf(date)), "v.checked_out_at DESC, v.id DESC");
        List<ClinicVisitRow> pending = queryVisits(
                ds, desk, schoolIdFilter, "v.attendance_handoff_status = N'pending_clerk'", List.of(),
                "v.visit_date ASC, v.checked_in_at ASC, v.id ASC");

        int sentHome = (int) completed.stream()
                .filter(v -> "sent_home".equals(v.status()) || "ems_transport".equals(v.status()))
                .count();
        return new ClinicDashboardView(
                date, settings.attendanceMode(),
                new ClinicKpis(inClinic.size(), completed.size(), sentHome, pending.size()),
                List.copyOf(inClinic), List.copyOf(completed), List.copyOf(pending));
    }

    /** Resolves a SIS id to a student id the actor may work with in the clinic; empty when not found or out of reach. */
    public Optional<Long> findStudentIdBySisId(DataSource ds, long userId, String sisId) {
        DeskAccess desk = access.deskAccessFor(ds, userId);
        if (!desk.moduleEnabled() || !desk.canViewClinicOps()) {
            throw new SecurityException("Not authorized to use the School Health clinic");
        }
        String clean = trimToNull(sisId, 64);
        if (clean == null) {
            return Optional.empty();
        }
        record Hit(long id, long schoolId) {}
        Optional<Hit> hit = JdbcClient.create(ds)
                .sql("SELECT TOP (1) id, school_id FROM dbo.students WHERE sis_id = ? AND status = N'active'")
                .param(clean)
                .query((rs, n) -> new Hit(rs.getLong("id"), rs.getLong("school_id")))
                .optional();
        if (hit.isEmpty() || !desk.allowsSchool(hit.get().schoolId())
                || !access.studentAccessFor(ds, userId, hit.get().id()).canViewTier2B()) {
            return Optional.empty();
        }
        return Optional.of(hit.get().id());
    }

    public long checkInVisit(DataSource ds, long userId, CheckInRequest req) {
        Objects.requireNonNull(req, "req");
        DeskAccess desk = requireClinicLog(ds, userId);
        long schoolId = requireStudentClinicAccess(ds, userId, req.studentId(), desk);
        String complaint = requireTrim(req.chiefComplaintCode(), "Reason for visit", 32)
                .toLowerCase(Locale.ROOT).replaceAll("\\s+", "_");
        String assessment = trimToNull(req.assessmentSummary(), 1000);
        BigDecimal temp = req.temperatureF() == null ? null : req.temperatureF().setScale(2, RoundingMode.HALF_UP);
        if (temp != null && (temp.compareTo(new BigDecimal("80")) < 0 || temp.compareTo(new BigDecimal("115")) > 0)) {
            throw new IllegalArgumentException("Temperature must be between 80 and 115 F.");
        }
        if (req.pulseBpm() != null && (req.pulseBpm() < 20 || req.pulseBpm() > 250)) {
            throw new IllegalArgumentException("Pulse must be between 20 and 250 bpm.");
        }
        if (req.spo2Pct() != null && (req.spo2Pct() < 0 || req.spo2Pct() > 100)) {
            throw new IllegalArgumentException("SpO2 must be between 0 and 100 percent.");
        }
        int open = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.health_clinic_visits WHERE student_id = ? AND status = N'in_clinic'")
                .param(req.studentId())
                .query(Integer.class)
                .single();
        if (open > 0) {
            throw new IllegalArgumentException("This student is already checked in to the clinic.");
        }
        return runWrite(ds, userId, "Failed to check student in to the clinic", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_clinic_visits (
                        student_id, school_id, visit_date, checked_in_at, status, chief_complaint_code,
                        assessment_summary, temperature_f, pulse_bpm, spo2_pct, recorded_by_user_id
                    )
                    VALUES (?, ?, ?, SYSUTCDATETIME(), N'in_clinic', ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, req.studentId());
                ps.setLong(2, schoolId);
                ps.setDate(3, Date.valueOf(LocalDate.now()));
                ps.setString(4, complaint);
                setNullableString(ps, 5, assessment);
                if (temp == null) ps.setNull(6, Types.DECIMAL);
                else ps.setBigDecimal(6, temp);
                if (req.pulseBpm() == null) ps.setNull(7, Types.SMALLINT);
                else ps.setInt(7, req.pulseBpm());
                if (req.spo2Pct() == null) ps.setNull(8, Types.TINYINT);
                else ps.setInt(8, req.spo2Pct());
                ps.setLong(9, userId);
                return readInsertedId(ps);
            }
        });
    }

    public CheckOutResult checkOutVisit(DataSource ds, long userId, CheckOutRequest req) {
        Objects.requireNonNull(req, "req");
        DeskAccess desk = requireClinicLog(ds, userId);
        VisitInfo visit = loadVisit(ds, req.visitId());
        requireStudentClinicAccess(ds, userId, visit.studentId(), desk);
        if (!"in_clinic".equals(visit.status())) {
            throw new IllegalArgumentException("This visit is already checked out.");
        }
        String status = requireIn(req.status(), CHECKOUT_STATUSES, "Disposition");
        String action = trimToNull(req.actionTaken(), 1000);
        String pickupName = trimToNull(req.pickupPersonName(), 200);
        Long guardianId = req.pickupGuardianId() != null && req.pickupGuardianId() > 0 ? req.pickupGuardianId() : null;
        boolean leaving = "sent_home".equals(status) || "ems_transport".equals(status);

        if (guardianId != null) {
            PickupContact pick = listPickupContacts(ds, visit.studentId()).stream()
                    .filter(c -> c.isGuardian() && c.id() == guardianId)
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Selected guardian is not on file for this student."));
            if (pick.noContact()) {
                throw new IllegalArgumentException("Selected guardian is flagged no-contact and cannot pick up this student.");
            }
        }
        if ("sent_home".equals(status) && guardianId == null && pickupName == null) {
            throw new IllegalArgumentException("Choose the guardian or enter the person picking up the student.");
        }
        Settings settings = loadSettings(ds);
        boolean direct = leaving && settings.directPost();

        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                conn.setAutoCommit(false);
                int posted = 0;
                String handoff = leaving ? "pending_clerk" : "none";
                if (direct) {
                    posted = postExcusedAbsence(conn, visit.studentId(), visit.visitDate(), "health", userId, false);
                    // Nothing could be written (no schedule, or every mark clerk-locked / already present):
                    // leave it for a clerk instead of silently claiming the absence was posted.
                    handoff = posted > 0 ? "posted_direct" : "pending_clerk";
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.health_clinic_visits
                           SET checked_out_at = SYSUTCDATETIME(), status = ?, action_taken = ?,
                               pickup_guardian_id = ?, pickup_person_name = ?, pickup_id_verified = ?,
                               attendance_handoff_status = ?,
                               attendance_posted_at = CASE WHEN ? = N'posted_direct' THEN SYSUTCDATETIME() ELSE NULL END,
                               attendance_posted_by_user_id = CASE WHEN ? = N'posted_direct' THEN ? ELSE NULL END,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ? AND status = N'in_clinic'
                        """)) {
                    ps.setString(1, status);
                    setNullableString(ps, 2, action);
                    setNullableLong(ps, 3, guardianId);
                    setNullableString(ps, 4, pickupName);
                    ps.setBoolean(5, req.pickupIdVerified());
                    ps.setString(6, handoff);
                    ps.setString(7, handoff);
                    ps.setString(8, handoff);
                    ps.setLong(9, userId);
                    ps.setLong(10, req.visitId());
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalArgumentException("This visit is already checked out.");
                    }
                }
                conn.commit();
                conn.setAutoCommit(true);
                return new CheckOutResult(req.visitId(), status, handoff, posted);
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to check student out of the clinic", e);
        }
    }

    /**
     * Lets the clinic or an attendance clerk finish a pending dismissal: post the excused absence or dismiss the
     * handoff. Returns the number of attendance rows written (0 for a dismissal).
     */
    public int resolveAttendanceHandoff(DataSource ds, long userId, long visitId, boolean postAttendance) {
        VisitInfo visit = loadVisit(ds, visitId);
        DeskAccess desk = access.deskAccessFor(ds, userId);
        boolean clinicStaff = desk.moduleEnabled() && desk.canViewClinicOps()
                && holds(ds, userId, PERM_CLINIC_LOG, null) && desk.allowsSchool(visit.schoolId());
        boolean clerk = !clinicStaff && access.isModuleEnabled(ds)
                && holds(ds, userId, PERM_ATTENDANCE_MARKS, visit.schoolId());
        if (!clinicStaff && !clerk) {
            throw new SecurityException("Not authorized to resolve attendance dismissals for school " + visit.schoolId());
        }
        if (!"pending_clerk".equals(visit.handoffStatus())) {
            throw new IllegalArgumentException("This dismissal is not waiting on the attendance clerk.");
        }
        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                conn.setAutoCommit(false);
                int posted = 0;
                String next = "dismissed";
                if (postAttendance) {
                    posted = postExcusedAbsence(conn, visit.studentId(), visit.visitDate(), "clerk", userId, true);
                    next = "posted_clerk";
                }
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.health_clinic_visits
                           SET attendance_handoff_status = ?, attendance_posted_at = SYSUTCDATETIME(),
                               attendance_posted_by_user_id = ?, updated_at = SYSUTCDATETIME()
                         WHERE id = ? AND attendance_handoff_status = N'pending_clerk'
                        """)) {
                    ps.setString(1, next);
                    ps.setLong(2, userId);
                    ps.setLong(3, visitId);
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalArgumentException("This dismissal was already resolved.");
                    }
                }
                conn.commit();
                conn.setAutoCommit(true);
                return posted;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to resolve attendance dismissal", e);
        }
    }

    /** Live guardians (with no-contact / pickup flags) and emergency contacts, lowest priority number first. */
    public List<PickupContact> listStudentPickupContacts(DataSource ds, long userId, long studentId) {
        DeskAccess desk = requireClinicLog(ds, userId);
        requireStudentClinicAccess(ds, userId, studentId, desk);
        return listPickupContacts(ds, studentId);
    }

    /** Neutral Tier-1 presence: student id and check-in time only. Never a complaint or a vital sign. */
    public List<ClinicPresence> listActiveClinicPresence(DataSource ds, long userId, Long schoolId) {
        DeskAccess desk = access.deskAccessFor(ds, userId);
        if (!desk.moduleEnabled() || !(desk.canViewClinicOps() || desk.canViewSafetyAlerts())) {
            throw new SecurityException("Not authorized to view clinic presence");
        }
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(
                "SELECT v.student_id, v.checked_in_at FROM dbo.health_clinic_visits AS v WHERE v.status = N'in_clinic'");
        if (schoolId != null && schoolId > 0) {
            sql.append(" AND v.school_id = ?");
            params.add(schoolId);
        }
        sql.append(" ORDER BY v.checked_in_at ASC, v.id ASC");
        List<ClinicPresence> all = JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> new ClinicPresence(rs.getLong("student_id"), toLdt(rs.getTimestamp("checked_in_at"))))
                .list();
        // Clinic staff see their reachable buildings; everyone else only the students they already have Tier-1 reach to.
        return all.stream()
                .filter(p -> desk.canViewClinicOps()
                        ? desk.allowsSchool(studentSchool(ds, p.studentId()))
                        : access.studentAccessFor(ds, userId, p.studentId()).canViewTier1())
                .toList();
    }

    // =====================================================================================================
    // Medication orders, inventory & MAR
    // =====================================================================================================

    public MedicationsDashboardView loadMedicationsDashboard(DataSource ds, long userId, Long schoolIdFilter) {
        DeskAccess desk = access.deskAccessFor(ds, userId);
        boolean mar = desk.moduleEnabled() && holds(ds, userId, PERM_MAR, null);
        boolean manage = desk.moduleEnabled() && holds(ds, userId, PERM_MANAGE_ORDERS, null);
        boolean cosign = desk.moduleEnabled() && holds(ds, userId, PERM_RN_COSIGN, null);
        if (!desk.moduleEnabled() || !desk.canViewClinicOps() || !(mar || manage || cosign)) {
            throw new SecurityException("Not authorized to view medication orders and the MAR");
        }
        requireSchoolFilterAllowed(desk, schoolIdFilter);
        Settings settings = loadSettings(ds);

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT o.id, o.student_id, st.sis_id, st.first_name, st.last_name, o.school_id, sc.name AS school_name,
                       o.medication_name, o.dosage_text, o.route, o.schedule_type, o.prn_indication, o.is_controlled,
                       o.status, o.starts_on, o.expires_on, o.prescriber_name
                FROM dbo.health_medication_orders AS o
                JOIN dbo.students AS st ON st.id = o.student_id
                JOIN dbo.schools AS sc ON sc.id = o.school_id
                WHERE o.status IN (N'active', N'pending_rn_cosign')
                """);
        sql.append(schoolScopeClause("o.school_id", desk, params));
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND o.school_id = ?");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY st.last_name, st.first_name, o.id");
        List<MedicationOrderRow> orders = JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query(HealthPhase2Service::mapOrder).list();
        List<MedicationOrderRow> active = orders.stream().filter(o -> "active".equals(o.status())).toList();
        List<MedicationOrderRow> pending = orders.stream().filter(MedicationOrderRow::pendingCosign).toList();

        params = new ArrayList<>();
        sql = new StringBuilder("""
                SELECT i.id, i.school_id, sc.name AS school_name, i.student_id, i.medication_order_id, i.medication_name,
                       i.is_controlled, i.lot_number, i.expires_on, i.storage_location, i.unit_label,
                       i.quantity_on_hand, i.low_stock_threshold
                FROM dbo.health_medication_inventory AS i
                JOIN dbo.schools AS sc ON sc.id = i.school_id
                WHERE i.active = 1
                """);
        sql.append(schoolScopeClause("i.school_id", desk, params));
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND i.school_id = ?");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY i.medication_name, i.expires_on, i.id");
        LocalDate soon = LocalDate.now().plusDays(30);
        List<InventoryLotRow> inventory = JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    long invId = rs.getLong("id");
                    long sid = rs.getLong("student_id");
                    Long studentId = rs.wasNull() ? null : sid;
                    long oid = rs.getLong("medication_order_id");
                    Long orderId = rs.wasNull() ? null : oid;
                    BigDecimal qty = rs.getBigDecimal("quantity_on_hand");
                    BigDecimal low = rs.getBigDecimal("low_stock_threshold");
                    LocalDate exp = rs.getDate("expires_on").toLocalDate();
                    return new InventoryLotRow(
                            invId, rs.getLong("school_id"), rs.getString("school_name"), studentId, orderId,
                            rs.getString("medication_name"), rs.getBoolean("is_controlled"), rs.getString("lot_number"),
                            exp, rs.getString("storage_location"), rs.getString("unit_label"), qty, low,
                            low != null && qty.compareTo(low) <= 0, !exp.isAfter(soon));
                }).list();
        List<InventoryLotRow> alerts = inventory.stream().filter(l -> l.lowStock() || l.expiringSoon()).toList();

        params = new ArrayList<>();
        sql = new StringBuilder("""
                SELECT TOP (25) m.id, m.student_id, st.sis_id, st.first_name, st.last_name, o.medication_name,
                       o.is_controlled, m.administered_at, m.outcome, m.dose_quantity, m.notes,
                       u.display_name AS admin_name, m.witness_user_id, m.amendment_of_id,
                       CASE WHEN EXISTS (SELECT 1 FROM dbo.health_mar_administrations AS a WHERE a.amendment_of_id = m.id)
                            THEN 1 ELSE 0 END AS amended
                FROM dbo.health_mar_administrations AS m
                JOIN dbo.students AS st ON st.id = m.student_id
                JOIN dbo.health_medication_orders AS o ON o.id = m.medication_order_id
                JOIN dbo.users AS u ON u.id = m.administered_by_user_id
                WHERE 1 = 1
                """);
        sql.append(schoolScopeClause("m.school_id", desk, params));
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND m.school_id = ?");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY m.created_at DESC, m.id DESC");
        List<MarRow> marRows = JdbcClient.create(ds).sql(sql.toString()).params(params)
                .query((rs, n) -> {
                    long wid = rs.getLong("witness_user_id");
                    Long witness = rs.wasNull() ? null : wid;
                    long aid = rs.getLong("amendment_of_id");
                    Long amendOf = rs.wasNull() ? null : aid;
                    return new MarRow(
                            rs.getLong("id"), rs.getLong("student_id"), rs.getString("sis_id"),
                            rs.getString("first_name"), rs.getString("last_name"), rs.getString("medication_name"),
                            rs.getBoolean("is_controlled"), toLdt(rs.getTimestamp("administered_at")),
                            rs.getString("outcome"), rs.getBigDecimal("dose_quantity"), rs.getString("notes"),
                            rs.getString("admin_name"), witness, amendOf, rs.getInt("amended") == 1);
                }).list();

        LocalDate today = LocalDate.now();
        int marToday = (int) marRows.stream()
                .filter(m -> m.administeredAt() != null && m.administeredAt().toLocalDate().equals(today))
                .count();
        MedicationsKpis kpis = new MedicationsKpis(
                active.size(), pending.size(),
                (int) inventory.stream().filter(InventoryLotRow::lowStock).count(),
                (int) inventory.stream().filter(InventoryLotRow::expiringSoon).count(),
                marToday);
        return new MedicationsDashboardView(
                kpis, settings.requireRnCosign(), settings.witnessRequired(), manage, cosign, mar,
                active, pending, inventory, alerts, marRows);
    }

    public long createMedicationOrder(DataSource ds, long userId, CreateMedOrderRequest req) {
        Objects.requireNonNull(req, "req");
        DeskAccess desk = requirePermission(ds, userId, PERM_MANAGE_ORDERS);
        long schoolId = requireStudentClinicAccess(ds, userId, req.studentId(), desk);
        String name = requireTrim(req.medicationName(), "Medication name", 200);
        String dosage = requireTrim(req.dosageText(), "Dosage", 100);
        String route = requireIn(req.route(), ROUTES, "Route");
        String schedule = requireIn(req.scheduleType(), SCHEDULE_TYPES, "Schedule type");
        String prn = trimToNull(req.prnIndication(), 300);
        if ("prn".equals(schedule) && prn == null) {
            throw new IllegalArgumentException("PRN orders require an indication.");
        }
        String prescriber = trimToNull(req.prescriberName(), 200);
        // MCL 380.1178: written parent permission is always required; prescriber instructions are required
        // unless explicitly marked as an OTC medication covered by district standing order.
        if (req.parentConsentOn() == null) {
            throw new IllegalArgumentException("Written parent consent date is required for medication orders (MCL 380.1178).");
        }
        if (!req.otcStandingOrder() && prescriber == null) {
            throw new IllegalArgumentException("Prescriber name is required for medication orders unless marked OTC with district standing order (MCL 380.1178).");
        }
        // MCL 380.1179: self-carry requires prescriber instructions, written parent consent, and physician ECP.
        if (req.selfCarryAuthorized()) {
            if (prescriber == null) {
                throw new IllegalArgumentException("Self-carry medication authorization requires prescriber instructions (MCL 380.1179).");
            }
            boolean hasEcp = req.physicianEcpOnFile() || hasActiveEmergencyActionPlan(ds, req.studentId());
            if (!hasEcp) {
                throw new IllegalArgumentException("Self-carry medication authorization requires a physician Emergency Care Plan on file (MCL 380.1179).");
            }
        }
        String timesJson = toTimesJson(req.scheduleTimes());
        LocalDate starts = req.startsOn() == null ? LocalDate.now() : req.startsOn();
        if (req.expiresOn() != null && req.expiresOn().isBefore(starts)) {
            throw new IllegalArgumentException("Order expiration cannot be before its start date.");
        }
        Settings settings = loadSettings(ds);
        boolean isRn = holds(ds, userId, PERM_RN_COSIGN, null);
        boolean needsCosign = settings.requireRnCosign() && !isRn;
        String status = needsCosign ? "pending_rn_cosign" : "active";
        Long cosigner = settings.requireRnCosign() && isRn ? userId : null;
        long yearId = currentSchoolYearId(ds);

        String cosignCols = cosigner == null ? "NULL, NULL" : "?, SYSUTCDATETIME()";
        return runWrite(ds, userId, "Failed to create medication order", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_medication_orders (
                        student_id, school_id, school_year_id, medication_name, dosage_text, route, schedule_type,
                        schedule_times_json, prn_indication, is_controlled, self_carry_authorized,
                        emergency_override_allowed, status, prescriber_name, parent_consent_on, starts_on, expires_on,
                        created_by_user_id, rn_cosigned_by_user_id, rn_cosigned_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, \
                    """ + cosignCols + """
                    );
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                int i = 1;
                ps.setLong(i++, req.studentId());
                ps.setLong(i++, schoolId);
                ps.setLong(i++, yearId);
                ps.setString(i++, name);
                ps.setString(i++, dosage);
                ps.setString(i++, route);
                ps.setString(i++, schedule);
                setNullableString(ps, i++, timesJson);
                setNullableString(ps, i++, prn);
                ps.setBoolean(i++, req.controlled());
                ps.setBoolean(i++, req.selfCarryAuthorized());
                ps.setBoolean(i++, req.emergencyOverrideAllowed());
                ps.setString(i++, status);
                setNullableString(ps, i++, prescriber);
                setNullableDate(ps, i++, req.parentConsentOn());
                ps.setDate(i++, Date.valueOf(starts));
                setNullableDate(ps, i++, req.expiresOn());
                ps.setLong(i++, userId);
                if (cosigner != null) {
                    ps.setLong(i++, cosigner);
                }
                return readInsertedId(ps);
            }
        });
    }

    public void cosignMedicationOrder(DataSource ds, long userId, long orderId) {
        DeskAccess desk = requirePermission(ds, userId, PERM_RN_COSIGN);
        OrderInfo order = loadOrder(ds, orderId);
        requireStudentClinicAccess(ds, userId, order.studentId(), desk);
        if (!"pending_rn_cosign".equals(order.status())) {
            throw new IllegalArgumentException("This medication order is not waiting for RN co-sign.");
        }
        runWrite(ds, userId, "Failed to co-sign medication order", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.health_medication_orders
                       SET status = N'active', rn_cosigned_by_user_id = ?, rn_cosigned_at = SYSUTCDATETIME(),
                           updated_at = SYSUTCDATETIME()
                     WHERE id = ? AND status = N'pending_rn_cosign'
                    """)) {
                ps.setLong(1, userId);
                ps.setLong(2, orderId);
                if (ps.executeUpdate() != 1) {
                    throw new IllegalArgumentException("This medication order was already co-signed.");
                }
            }
            return orderId;
        });
    }

    /** Creates a new lot (or tops up {@code existingInventoryId}) and appends a {@code received} ledger row atomically. */
    public long receiveInventory(DataSource ds, long userId, ReceiveInventoryRequest req) {
        Objects.requireNonNull(req, "req");
        DeskAccess desk = requirePermission(ds, userId, PERM_MAR);
        if (!desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to manage medication inventory for school " + req.schoolId());
        }
        BigDecimal qty = requirePositiveDecimal(req.quantity(), "Quantity received");
        BigDecimal low = req.lowStockThreshold() == null ? null : requireNonNegativeDecimal(req.lowStockThreshold(), "Low-stock threshold");
        JdbcClient jdbc = JdbcClient.create(ds);

        String name = null;
        if (req.existingInventoryId() == null) {
            name = requireTrim(req.medicationName(), "Medication name", 200);
            if (req.expiresOn() == null) {
                throw new IllegalArgumentException("Lot expiration date is required.");
            }
        } else {
            int found = jdbc.sql("SELECT COUNT(*) FROM dbo.health_medication_inventory WHERE id = ? AND school_id = ? AND active = 1")
                    .params(req.existingInventoryId(), req.schoolId()).query(Integer.class).single();
            if (found == 0) {
                throw new IllegalArgumentException("Inventory lot not found for this school.");
            }
        }
        String storage = req.existingInventoryId() == null ? requireTrim(req.storageLocation(), "Storage location", 120) : null;
        String unit = req.existingInventoryId() == null ? requireTrim(req.unitLabel(), "Unit", 32) : null;
        if (req.medicationOrderId() != null) {
            OrderInfo order = loadOrder(ds, req.medicationOrderId());
            if (order.schoolId() != req.schoolId()) {
                throw new IllegalArgumentException("Medication order belongs to a different school.");
            }
        }
        final String finalName = name;

        return runWrite(ds, userId, "Failed to receive medication inventory", conn -> {
            long invId;
            BigDecimal balance;
            if (req.existingInventoryId() != null) {
                invId = req.existingInventoryId();
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.health_medication_inventory
                           SET quantity_on_hand = quantity_on_hand + ?, updated_at = SYSUTCDATETIME()
                         WHERE id = ? AND school_id = ? AND active = 1
                        """)) {
                    ps.setBigDecimal(1, qty);
                    ps.setLong(2, invId);
                    ps.setLong(3, req.schoolId());
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalArgumentException("Inventory lot not found for this school.");
                    }
                }
                balance = readBalance(conn, invId);
            } else {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.health_medication_inventory (
                            school_id, student_id, medication_order_id, medication_name, is_controlled, lot_number,
                            expires_on, storage_location, unit_label, quantity_on_hand, low_stock_threshold
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.schoolId());
                    setNullableLong(ps, 2, req.studentId());
                    setNullableLong(ps, 3, req.medicationOrderId());
                    ps.setString(4, finalName);
                    ps.setBoolean(5, req.controlled());
                    setNullableString(ps, 6, trimToNull(req.lotNumber(), 64));
                    ps.setDate(7, Date.valueOf(req.expiresOn()));
                    ps.setString(8, storage);
                    ps.setString(9, unit);
                    ps.setBigDecimal(10, qty);
                    setNullableDecimal(ps, 11, low);
                    invId = readInsertedId(ps);
                }
                balance = qty;
            }
            insertInventoryTxn(conn, invId, "received", qty, balance, "Inventory received", userId, null);
            return invId;
        });
    }

    /**
     * Records one MAR row. An active order is required; a controlled dose needs a counted lot and, when the district
     * requires it, a distinct second MAR-authorized witness. Stock decrements, the ledger row and the MAR row commit
     * together or not at all.
     */
    public long recordMarAdministration(DataSource ds, long userId, RecordMarRequest req) {
        Objects.requireNonNull(req, "req");
        DeskAccess desk = requirePermission(ds, userId, PERM_MAR);
        OrderInfo order = loadOrder(ds, req.medicationOrderId());
        requireStudentClinicAccess(ds, userId, order.studentId(), desk);
        if (!"active".equals(order.status())) {
            throw new IllegalArgumentException(
                    "Medication order is " + order.status().replace('_', ' ') + "; only active orders can be administered.");
        }
        if (order.expiresOn() != null && order.expiresOn().isBefore(LocalDate.now())) {
            throw new IllegalArgumentException("Medication order expired on " + order.expiresOn() + ".");
        }
        String outcome = requireIn(req.outcome(), MAR_OUTCOMES, "Outcome");
        boolean given = "given".equals(outcome);
        Settings settings = loadSettings(ds);
        boolean isRn = holds(ds, userId, PERM_RN_COSIGN, null);

        Long witness = null;
        if (given) {
            if (order.controlled() && settings.witnessRequired()) {
                witness = requireValidWitness(ds, userId, req.witnessUserId(), true);
            } else if (!isRn && !req.emergencyOverride()) {
                // MCL 380.1178(1): non-RN administration of a non-emergency medication requires a second adult witness.
                witness = requireValidAdultWitness(ds, userId, req.witnessUserId());
            } else if (req.witnessUserId() != null) {
                witness = requireValidWitness(ds, userId, req.witnessUserId(), order.controlled());
            }
        }

        BigDecimal dose = req.doseQuantity() == null ? null : req.doseQuantity().setScale(2, RoundingMode.HALF_UP);
        Long invId = given ? req.inventoryId() : null;
        if (given && order.controlled() && invId == null) {
            throw new IllegalArgumentException("Controlled medications must be dispensed from a counted inventory lot.");
        }
        if (invId != null) {
            if (dose == null || dose.signum() <= 0 || dose.compareTo(MAX_DECIMAL_9_2) > 0) {
                throw new IllegalArgumentException("A positive dose quantity is required to decrement inventory.");
            }
            validateLotForOrder(ds, invId, order);
        } else if (dose != null && (dose.signum() < 0 || dose.compareTo(MAX_DECIMAL_9_2) > 0)) {
            throw new IllegalArgumentException("Dose quantity is out of range.");
        }
        Long visitId = req.clinicVisitId() != null && req.clinicVisitId() > 0 ? req.clinicVisitId() : null;
        if (visitId != null) {
            int ok = JdbcClient.create(ds)
                    .sql("SELECT COUNT(*) FROM dbo.health_clinic_visits WHERE id = ? AND student_id = ?")
                    .params(visitId, order.studentId()).query(Integer.class).single();
            if (ok == 0) {
                throw new IllegalArgumentException("Clinic visit does not belong to this student.");
            }
        }
        String notes = trimToNull(req.notes(), 500);
        final Long finalWitness = witness;
        final Long finalInv = invId;
        final BigDecimal finalDose = dose;

        return runWrite(ds, userId, "Failed to record medication administration", conn -> {
            if (finalInv != null) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.health_medication_inventory
                           SET quantity_on_hand = quantity_on_hand - ?, updated_at = SYSUTCDATETIME()
                         WHERE id = ? AND active = 1 AND quantity_on_hand >= ?
                        """)) {
                    ps.setBigDecimal(1, finalDose);
                    ps.setLong(2, finalInv);
                    ps.setBigDecimal(3, finalDose);
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalArgumentException("Insufficient inventory on hand for this dose.");
                    }
                }
                BigDecimal balance = readBalance(conn, finalInv);
                insertInventoryTxn(conn, finalInv, "dispensed", finalDose.negate(), balance,
                        "MAR administration, order #" + order.id(), userId, finalWitness);
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_mar_administrations (
                        student_id, school_id, medication_order_id, inventory_id, clinic_visit_id, scheduled_for,
                        administered_at, outcome, dose_quantity, notes, administered_by_user_id, witness_user_id,
                        amendment_of_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, SYSUTCDATETIME(), ?, ?, ?, ?, ?, NULL);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, order.studentId());
                ps.setLong(2, order.schoolId());
                ps.setLong(3, order.id());
                setNullableLong(ps, 4, finalInv);
                setNullableLong(ps, 5, visitId);
                if (req.scheduledFor() == null) ps.setNull(6, Types.TIMESTAMP);
                else ps.setTimestamp(6, Timestamp.valueOf(req.scheduledFor()));
                ps.setString(7, outcome);
                setNullableDecimal(ps, 8, finalDose);
                setNullableString(ps, 9, notes);
                ps.setLong(10, userId);
                setNullableLong(ps, 11, finalWitness);
                return readInsertedId(ps);
            }
        });
    }

    /**
     * Appends an amendment row ({@code amendment_of_id = originalMarId}). The original row is never touched, and a
     * written reason is required.
     */
    public long amendMarAdministration(
            DataSource ds, long userId, long originalMarId, String outcome, String notes) {
        DeskAccess desk = requirePermission(ds, userId, PERM_MAR);
        String newOutcome = requireIn(outcome, AMEND_OUTCOMES, "Outcome");
        String reason = requireTrim(notes, "Amendment reason", 500);

        record Original(long studentId, long schoolId, long orderId, Long inventoryId, Long visitId,
                        LocalDateTime scheduledFor, LocalDateTime administeredAt, BigDecimal dose) {}
        Original original = JdbcClient.create(ds)
                .sql("""
                        SELECT student_id, school_id, medication_order_id, inventory_id, clinic_visit_id, scheduled_for,
                               administered_at, dose_quantity
                        FROM dbo.health_mar_administrations WHERE id = ?
                        """)
                .param(originalMarId)
                .query((rs, n) -> {
                    long inv = rs.getLong("inventory_id");
                    Long invId = rs.wasNull() ? null : inv;
                    long vis = rs.getLong("clinic_visit_id");
                    Long visId = rs.wasNull() ? null : vis;
                    return new Original(rs.getLong("student_id"), rs.getLong("school_id"),
                            rs.getLong("medication_order_id"), invId, visId,
                            toLdt(rs.getTimestamp("scheduled_for")), toLdt(rs.getTimestamp("administered_at")),
                            rs.getBigDecimal("dose_quantity"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("MAR entry not found: " + originalMarId));
        requireStudentClinicAccess(ds, userId, original.studentId(), desk);

        return runWrite(ds, userId, "Failed to amend MAR entry", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_mar_administrations (
                        student_id, school_id, medication_order_id, inventory_id, clinic_visit_id, scheduled_for,
                        administered_at, outcome, dose_quantity, notes, administered_by_user_id, witness_user_id,
                        amendment_of_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, original.studentId());
                ps.setLong(2, original.schoolId());
                ps.setLong(3, original.orderId());
                setNullableLong(ps, 4, original.inventoryId());
                setNullableLong(ps, 5, original.visitId());
                if (original.scheduledFor() == null) ps.setNull(6, Types.TIMESTAMP);
                else ps.setTimestamp(6, Timestamp.valueOf(original.scheduledFor()));
                ps.setTimestamp(7, Timestamp.valueOf(original.administeredAt()));
                ps.setString(8, newOutcome);
                setNullableDecimal(ps, 9, original.dose());
                ps.setString(10, reason);
                ps.setLong(11, userId);
                ps.setLong(12, originalMarId);
                return readInsertedId(ps);
            }
        });
    }

    // =====================================================================================================
    // MCL 380.1179a Stock Epinephrine & MCL 15.671 Opioid Antagonist (Naloxone)
    // =====================================================================================================

    /** Records an emergency stock epinephrine or naloxone inventory lot for a school (MCL 380.1179a / MCL 15.671). */
    public long recordStockInventory(DataSource ds, long userId, RecordStockInventoryRequest req) {
        Objects.requireNonNull(req, "req");
        if (req.schoolId() <= 0) {
            throw new IllegalArgumentException("School ID is required.");
        }
        requireSchoolPermission(ds, userId, PERM_EMERGENCY_STOCK, req.schoolId());
        String agentKind = requireIn(req.agentKind(), EMERGENCY_AGENT_KINDS, "Agent kind");
        String lotNumber = requireTrim(req.lotNumber(), "Lot number", 64);
        if (req.expiresOn() == null) {
            throw new IllegalArgumentException("Expiration date is required.");
        }
        String locationLabel = requireTrim(req.locationLabel(), "Location label", 160);
        if (req.quantityOnHand() < 0) {
            throw new IllegalArgumentException("Quantity on hand cannot be negative.");
        }
        String status = req.status() == null || req.status().isBlank()
                ? "active"
                : requireIn(req.status(), EMERGENCY_STOCK_STATUSES, "Stock status");

        return runWrite(ds, userId, "Failed to record emergency stock inventory", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_emergency_stock_inventory (
                        school_id, agent_kind, lot_number, expires_on, location_label,
                        quantity_on_hand, status, recorded_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, req.schoolId());
                ps.setString(2, agentKind);
                ps.setString(3, lotNumber);
                ps.setDate(4, Date.valueOf(req.expiresOn()));
                ps.setString(5, locationLabel);
                ps.setInt(6, req.quantityOnHand());
                ps.setString(7, status);
                ps.setLong(8, userId);
                return readInsertedId(ps);
            }
        });
    }

    /** Records an active staff emergency health training certification for a school (MCL 380.1179a / MCL 15.671). */
    public long recordTrainedStaff(DataSource ds, long userId, RecordTrainedStaffRequest req) {
        Objects.requireNonNull(req, "req");
        if (req.schoolId() <= 0) {
            throw new IllegalArgumentException("School ID is required.");
        }
        requireSchoolPermission(ds, userId, PERM_TRAINED_STAFF, req.schoolId());
        if (req.staffUserId() <= 0 || !isActiveUser(ds, req.staffUserId())) {
            throw new IllegalArgumentException("Trained staff member must be an active user.");
        }
        String trainingKind = requireIn(req.trainingKind(), TRAINING_KINDS, "Training kind");
        if (req.certifiedOn() == null || req.expiresOn() == null) {
            throw new IllegalArgumentException("Certification and expiration dates are required.");
        }
        if (req.expiresOn().isBefore(req.certifiedOn())) {
            throw new IllegalArgumentException("Training expiration date cannot be before certification date.");
        }
        String instructor = trimToNull(req.instructorOrOrg(), 160);
        String status = req.status() == null || req.status().isBlank()
                ? "active"
                : requireIn(req.status(), TRAINING_STATUSES, "Training status");

        return runWrite(ds, userId, "Failed to record emergency trained staff certification", conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_trained_staff (
                        school_id, user_id, training_kind, certified_on, expires_on, instructor_or_org, status
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, req.schoolId());
                ps.setLong(2, req.staffUserId());
                ps.setString(3, trainingKind);
                ps.setDate(4, Date.valueOf(req.certifiedOn()));
                ps.setDate(5, Date.valueOf(req.expiresOn()));
                setNullableString(ps, 6, instructor);
                ps.setString(7, status);
                return readInsertedId(ps);
            }
        });
    }

    /**
     * Appends an emergency stock epinephrine or naloxone administration record. {@code req.studentId()} may be
     * {@code null} when administered to an unknown student or campus visitor per MCL 380.1179a.
     */
    public long recordEmergencyStockAdministration(
            DataSource ds, long userId, RecordEmergencyStockAdminRequest req) {
        Objects.requireNonNull(req, "req");
        if (req.schoolId() <= 0) {
            throw new IllegalArgumentException("School ID is required.");
        }
        if (!access.isModuleEnabled(ds)
                || !(holds(ds, userId, PERM_EMERGENCY_STOCK, req.schoolId())
                        || holds(ds, userId, PERM_MAR, req.schoolId())
                        || holds(ds, userId, PERM_CLINIC_LOG, req.schoolId()))) {
            throw new SecurityException("Not authorized to record emergency stock administrations for school " + req.schoolId());
        }
        String agentKind = requireIn(req.agentKind(), EMERGENCY_AGENT_KINDS, "Agent kind");
        int doseCount = req.doseCount() <= 0 ? 1 : req.doseCount();
        if (doseCount > 255) {
            throw new IllegalArgumentException("Dose count is out of range.");
        }
        Long studentId = req.studentId() != null && req.studentId() > 0 ? req.studentId() : null;
        if (studentId != null) {
            int exists = JdbcClient.create(ds)
                    .sql("SELECT COUNT(*) FROM dbo.students WHERE id = ?")
                    .param(studentId).query(Integer.class).single();
            if (exists == 0) {
                throw new IllegalArgumentException("Student not found: " + studentId);
            }
        }
        Long stockInvId = req.stockInventoryId() != null && req.stockInventoryId() > 0 ? req.stockInventoryId() : null;
        if (stockInvId != null) {
            Integer found = JdbcClient.create(ds)
                    .sql("SELECT COUNT(*) FROM dbo.health_emergency_stock_inventory WHERE id = ? AND school_id = ?")
                    .params(stockInvId, req.schoolId()).query(Integer.class).single();
            if (found == null || found == 0) {
                throw new IllegalArgumentException("Emergency stock inventory lot not found for school " + req.schoolId());
            }
        }
        LocalDateTime adminAt = req.administeredAt() != null ? req.administeredAt() : LocalDateTime.now();
        String outcomeNotes = trimToNull(req.outcomeNotes(), 1000);

        return runWrite(ds, userId, "Failed to record emergency stock administration", conn -> {
            if (stockInvId != null && req.usedSchoolStock()) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.health_emergency_stock_inventory
                           SET quantity_on_hand = quantity_on_hand - ?,
                               status = CASE WHEN quantity_on_hand - ? <= 0 THEN N'used' ELSE status END,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ? AND school_id = ? AND status = N'active' AND quantity_on_hand >= ?
                        """)) {
                    ps.setInt(1, doseCount);
                    ps.setInt(2, doseCount);
                    ps.setLong(3, stockInvId);
                    ps.setLong(4, req.schoolId());
                    ps.setInt(5, doseCount);
                    if (ps.executeUpdate() != 1) {
                        throw new IllegalArgumentException("Insufficient active emergency stock inventory for this administration.");
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.health_emergency_stock_administrations (
                        school_id, student_id, stock_inventory_id, agent_kind, administered_at,
                        administered_by_user_id, known_prior_allergy, used_school_stock, dose_count,
                        ems_called_at, parent_notified_at, outcome_notes
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, req.schoolId());
                setNullableLong(ps, 2, studentId);
                setNullableLong(ps, 3, stockInvId);
                ps.setString(4, agentKind);
                ps.setTimestamp(5, Timestamp.valueOf(adminAt));
                ps.setLong(6, userId);
                ps.setBoolean(7, req.knownPriorAllergy());
                ps.setBoolean(8, req.usedSchoolStock());
                ps.setInt(9, doseCount);
                if (req.emsCalledAt() == null) ps.setNull(10, Types.TIMESTAMP);
                else ps.setTimestamp(10, Timestamp.valueOf(req.emsCalledAt()));
                if (req.parentNotifiedAt() == null) ps.setNull(11, Types.TIMESTAMP);
                else ps.setTimestamp(11, Timestamp.valueOf(req.parentNotifiedAt()));
                setNullableString(ps, 12, outcomeNotes);
                return readInsertedId(ps);
            }
        });
    }

    /** Records the MDE annual report filing date on an emergency stock administration row (sole mutable field). */
    public void markEmergencyStockAdminReportedToMde(
            DataSource ds, long userId, long administrationId, LocalDate reportedOn) {
        Objects.requireNonNull(reportedOn, "reportedOn");
        Long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.health_emergency_stock_administrations WHERE id = ?")
                .param(administrationId).query(Long.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("Emergency stock administration not found: " + administrationId));
        requireSchoolPermission(ds, userId, PERM_EMERGENCY_STOCK, schoolId);
        runWrite(ds, userId, "Failed to update MDE reporting date", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE dbo.health_emergency_stock_administrations SET reported_to_mde_on = ? WHERE id = ?")) {
                ps.setDate(1, Date.valueOf(reportedOn));
                ps.setLong(2, administrationId);
                ps.executeUpdate();
            }
            return administrationId;
        });
    }

    /** Evaluates MCL 380.1179a building readiness (>=2 unexpired stock epinephrine doses and >=2 active trained staff). */
    public StockEpiReadinessResult checkBuildingStockEpiReadiness(DataSource ds, long userId, long schoolId) {
        return checkBuildingStockEpiReadiness(ds, userId, schoolId, LocalDate.now());
    }

    /** Evaluates MCL 380.1179a building readiness as of {@code asOfDate}. */
    public StockEpiReadinessResult checkBuildingStockEpiReadiness(
            DataSource ds, long userId, long schoolId, LocalDate asOfDate) {
        if (schoolId <= 0) {
            throw new IllegalArgumentException("School ID is required.");
        }
        if (!access.isModuleEnabled(ds)
                || !(holds(ds, userId, PERM_EMERGENCY_STOCK, schoolId)
                        || holds(ds, userId, PERM_TRAINED_STAFF, schoolId)
                        || holds(ds, userId, PERM_MAR, schoolId)
                        || holds(ds, userId, PERM_HEALTH_DESK, schoolId))) {
            throw new SecurityException("Not authorized to check emergency stock readiness for school " + schoolId);
        }
        LocalDate date = asOfDate != null ? asOfDate : LocalDate.now();
        JdbcClient jdbc = JdbcClient.create(ds);

        Integer epiDoses = jdbc.sql("""
                        SELECT COALESCE(SUM(quantity_on_hand), 0)
                        FROM dbo.health_emergency_stock_inventory
                        WHERE school_id = ?
                          AND status = N'active'
                          AND agent_kind IN (N'epinephrine_adult', N'epinephrine_pediatric')
                          AND expires_on >= ?
                        """)
                .params(schoolId, Date.valueOf(date))
                .query(Integer.class)
                .single();
        Integer naloxoneDoses = jdbc.sql("""
                        SELECT COALESCE(SUM(quantity_on_hand), 0)
                        FROM dbo.health_emergency_stock_inventory
                        WHERE school_id = ?
                          AND status = N'active'
                          AND agent_kind = N'opioid_antagonist_naloxone'
                          AND expires_on >= ?
                        """)
                .params(schoolId, Date.valueOf(date))
                .query(Integer.class)
                .single();
        Integer epiStaff = jdbc.sql("""
                        SELECT COUNT(DISTINCT ts.user_id)
                        FROM dbo.health_trained_staff AS ts
                        JOIN dbo.users AS u ON u.id = ts.user_id AND u.status = N'active'
                        WHERE ts.school_id = ?
                          AND ts.training_kind = N'epinephrine_auto_injector'
                          AND ts.status = N'active'
                          AND ts.expires_on >= ?
                        """)
                .params(schoolId, Date.valueOf(date))
                .query(Integer.class)
                .single();
        Integer naloxoneStaff = jdbc.sql("""
                        SELECT COUNT(DISTINCT ts.user_id)
                        FROM dbo.health_trained_staff AS ts
                        JOIN dbo.users AS u ON u.id = ts.user_id AND u.status = N'active'
                        WHERE ts.school_id = ?
                          AND ts.training_kind = N'opioid_antagonist_naloxone'
                          AND ts.status = N'active'
                          AND ts.expires_on >= ?
                        """)
                .params(schoolId, Date.valueOf(date))
                .query(Integer.class)
                .single();

        int eDoses = epiDoses == null ? 0 : epiDoses;
        int eStaff = epiStaff == null ? 0 : epiStaff;
        int nDoses = naloxoneDoses == null ? 0 : naloxoneDoses;
        int nStaff = naloxoneStaff == null ? 0 : naloxoneStaff;
        boolean dosesOk = eDoses >= MIN_STOCK_EPI_DOSES;
        boolean staffOk = eStaff >= MIN_STOCK_EPI_TRAINED_STAFF;
        return new StockEpiReadinessResult(
                schoolId, eDoses, eStaff, nDoses, nStaff, dosesOk, staffOk, dosesOk && staffOk);
    }

    /**
     * Exports the annual MDE emergency stock epinephrine / opioid antagonist administration report as CSV
     * (MCL 380.1179a(5)). Rows with {@code student_id IS NULL} are labeled {@code unknown_or_visitor}.
     */
    public String exportAnnualMdeStockEpiCsv(
            DataSource ds, long userId, Long schoolIdFilter, LocalDate fromDate, LocalDate toDate) {
        if (!access.isModuleEnabled(ds) || !holds(ds, userId, PERM_EMERGENCY_STOCK, schoolIdFilter)) {
            throw new SecurityException("Not authorized to export MDE emergency stock administration reports");
        }
        DeskAccess desk = access.deskAccessFor(ds, userId);
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT a.id, sc.name AS school_name, sc.state_school_code, a.administered_at, a.agent_kind,
                       a.student_id, st.grade_level, a.known_prior_allergy, a.used_school_stock, a.dose_count,
                       a.ems_called_at, a.parent_notified_at, a.reported_to_mde_on, a.outcome_notes
                FROM dbo.health_emergency_stock_administrations AS a
                JOIN dbo.schools AS sc ON sc.id = a.school_id
                LEFT JOIN dbo.students AS st ON st.id = a.student_id
                WHERE 1 = 1
                """);
        if (!holds(ds, userId, PERM_EMERGENCY_STOCK, null) || !desk.districtWide()) {
            sql.append(schoolScopeClause("a.school_id", desk, params));
        }
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND a.school_id = ?");
            params.add(schoolIdFilter);
        }
        if (fromDate != null) {
            sql.append(" AND a.administered_at >= ?");
            params.add(Timestamp.valueOf(fromDate.atStartOfDay()));
        }
        if (toDate != null) {
            sql.append(" AND a.administered_at < ?");
            params.add(Timestamp.valueOf(toDate.plusDays(1).atStartOfDay()));
        }
        sql.append(" ORDER BY a.administered_at ASC, a.id ASC");

        StringBuilder csv = new StringBuilder();
        csv.append("administration_id,school_name,state_school_code,administered_at,agent_kind,recipient_type,grade_level,known_prior_allergy,used_school_stock,dose_count,ems_called_at,parent_notified_at,reported_to_mde_on,outcome_notes\r\n");

        JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> {
            long stuId = rs.getLong("student_id");
            boolean hasStudent = !rs.wasNull();
            String recipientType = hasStudent ? "student" : "unknown_or_visitor";
            Date mdeDate = rs.getDate("reported_to_mde_on");
            csv.append(rs.getLong("id")).append(',')
                    .append(csvCell(rs.getString("school_name"))).append(',')
                    .append(csvCell(rs.getString("state_school_code"))).append(',')
                    .append(csvCell(toIso(rs.getTimestamp("administered_at")))).append(',')
                    .append(csvCell(rs.getString("agent_kind"))).append(',')
                    .append(csvCell(recipientType)).append(',')
                    .append(csvCell(hasStudent ? rs.getString("grade_level") : "")).append(',')
                    .append(rs.getBoolean("known_prior_allergy") ? "true" : "false").append(',')
                    .append(rs.getBoolean("used_school_stock") ? "true" : "false").append(',')
                    .append(rs.getInt("dose_count")).append(',')
                    .append(csvCell(toIso(rs.getTimestamp("ems_called_at")))).append(',')
                    .append(csvCell(toIso(rs.getTimestamp("parent_notified_at")))).append(',')
                    .append(csvCell(mdeDate != null ? mdeDate.toLocalDate().toString() : "")).append(',')
                    .append(csvCell(rs.getString("outcome_notes")))
                    .append("\r\n");
            return null;
        }).list();

        return csv.toString();
    }

    // =====================================================================================================
    // Access helpers
    // =====================================================================================================

    private DeskAccess requireClinicLog(DataSource ds, long userId) {
        return requirePermission(ds, userId, PERM_CLINIC_LOG);
    }

    private DeskAccess requirePermission(DataSource ds, long userId, String permissionKey) {
        DeskAccess desk = access.deskAccessFor(ds, userId);
        if (!desk.moduleEnabled() || !desk.canViewClinicOps() || !holds(ds, userId, permissionKey, null)) {
            throw new SecurityException("Not authorized: " + permissionKey + " is required");
        }
        return desk;
    }

    private static void requireSchoolFilterAllowed(DeskAccess desk, Long schoolIdFilter) {
        if (schoolIdFilter != null && schoolIdFilter > 0 && !desk.allowsSchool(schoolIdFilter)) {
            throw new SecurityException("Not authorized for school " + schoolIdFilter);
        }
    }

    /** Verifies reach to the student's building and Tier-2B student access; returns the student's school id. */
    private long requireStudentClinicAccess(DataSource ds, long userId, long studentId, DeskAccess desk) {
        long schoolId = studentSchool(ds, studentId);
        if (!desk.allowsSchool(schoolId) || !access.studentAccessFor(ds, userId, studentId).canViewTier2B()) {
            throw new SecurityException("Not authorized to use clinic records for student " + studentId);
        }
        return schoolId;
    }

    /** True when an active assignment of an active user grants {@code permissionKey} (optionally at {@code schoolId}). */
    private boolean holds(DataSource ds, long userId, String permissionKey, Long schoolId) {
        if (userId <= 0) {
            return false;
        }
        List<Object> params = new ArrayList<>();
        params.add(userId);
        params.add(permissionKey);
        String scope = "";
        if (schoolId != null) {
            scope = " AND (ura.school_id IS NULL OR ura.school_id = ?)";
            params.add(schoolId);
        }
        Integer n = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND rp.permission_key = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                        """ + scope)
                .params(params)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
    }

    private Long requireValidWitness(DataSource ds, long actorUserId, Long witnessUserId, boolean requireMarPermission) {
        if (witnessUserId == null || witnessUserId <= 0) {
            throw new IllegalArgumentException(
                    "A second MAR-authorized staff witness is required to administer a controlled medication.");
        }
        if (witnessUserId == actorUserId) {
            throw new IllegalArgumentException("The witness must be a different staff member than the administering user.");
        }
        if (requireMarPermission) {
            if (!access.isModuleEnabled(ds) || !holds(ds, witnessUserId, PERM_MAR, null)) {
                throw new IllegalArgumentException("The witness must be an active staff member with MAR authorization.");
            }
        } else if (!isActiveUser(ds, witnessUserId)) {
            throw new IllegalArgumentException("The witness must be an active adult staff member.");
        }
        return witnessUserId;
    }

    private Long requireValidAdultWitness(DataSource ds, long actorUserId, Long witnessUserId) {
        if (witnessUserId == null || witnessUserId <= 0) {
            throw new IllegalArgumentException(
                    "A second adult staff witness is required when a non-RN administers a non-emergency medication (MCL 380.1178(1)).");
        }
        if (witnessUserId == actorUserId) {
            throw new IllegalArgumentException("The witness must be a different staff member than the administering user.");
        }
        if (!isActiveUser(ds, witnessUserId)) {
            throw new IllegalArgumentException("The witness must be an active adult staff member.");
        }
        return witnessUserId;
    }

    private void requireSchoolPermission(DataSource ds, long userId, String permissionKey, long schoolId) {
        if (!access.isModuleEnabled(ds) || !holds(ds, userId, permissionKey, schoolId)) {
            throw new SecurityException("Not authorized: " + permissionKey + " is required for school " + schoolId);
        }
    }

    private static boolean isActiveUser(DataSource ds, long userId) {
        Integer n = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(userId)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
    }

    private static boolean hasActiveEmergencyActionPlan(DataSource ds, long studentId) {
        Integer n = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.health_alerts WHERE student_id = ? AND active = 1")
                .param(studentId)
                .query(Integer.class)
                .single();
        return n != null && n > 0;
    }

    private static String toIso(Timestamp ts) {
        return ts == null ? "" : ts.toLocalDateTime().toString();
    }

    private static String csvCell(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String s = raw.replace("\r", " ").replace("\n", " ");
        char first = s.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@') {
            s = "'" + s;
        }
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    // =====================================================================================================
    // Internals
    // =====================================================================================================

    private interface Work<T> {
        T run(Connection conn) throws SQLException;
    }

    /** Runs {@code work} as the audit actor inside one transaction; any exception rolls everything back. */
    private <T> T runWrite(DataSource ds, long userId, String failureMessage, Work<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(userId, conn -> {
                conn.setAutoCommit(false);
                T result = work.run(conn);
                conn.commit();
                conn.setAutoCommit(true);
                return result;
            });
        } catch (SQLException e) {
            throw new IllegalStateException(failureMessage, e);
        }
    }

    private record Settings(boolean requireRnCosign, String attendanceMode, boolean witnessRequired) {
        boolean directPost() {
            return "direct_excused".equals(attendanceMode) || "direct_post".equals(attendanceMode);
        }
    }

    private static Settings loadSettings(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT require_rn_cosign_med_orders, attendance_dismissal_mode, controlled_med_witness_required
                        FROM dbo.health_district_settings WHERE id = 1
                        """)
                .query((rs, n) -> new Settings(rs.getBoolean(1), rs.getString(2), rs.getBoolean(3)))
                .optional()
                .orElse(new Settings(false, "clerk_handoff", true));
    }

    private record VisitInfo(long id, long studentId, long schoolId, LocalDate visitDate, String status, String handoffStatus) {}

    private static VisitInfo loadVisit(DataSource ds, long visitId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, school_id, visit_date, status, attendance_handoff_status
                        FROM dbo.health_clinic_visits WHERE id = ?
                        """)
                .param(visitId)
                .query((rs, n) -> new VisitInfo(rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_id"),
                        rs.getDate("visit_date").toLocalDate(), rs.getString("status"),
                        rs.getString("attendance_handoff_status")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Clinic visit not found: " + visitId));
    }

    private record OrderInfo(long id, long studentId, long schoolId, String status, boolean controlled, LocalDate expiresOn) {}

    private static OrderInfo loadOrder(DataSource ds, long orderId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, student_id, school_id, status, is_controlled, expires_on
                        FROM dbo.health_medication_orders WHERE id = ?
                        """)
                .param(orderId)
                .query((rs, n) -> {
                    Date exp = rs.getDate("expires_on");
                    return new OrderInfo(rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_id"),
                            rs.getString("status"), rs.getBoolean("is_controlled"),
                            exp != null ? exp.toLocalDate() : null);
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Medication order not found: " + orderId));
    }

    private static void validateLotForOrder(DataSource ds, long inventoryId, OrderInfo order) {
        record Lot(long schoolId, Long studentId, Long orderId, boolean active) {}
        Lot lot = JdbcClient.create(ds)
                .sql("SELECT school_id, student_id, medication_order_id, active FROM dbo.health_medication_inventory WHERE id = ?")
                .param(inventoryId)
                .query((rs, n) -> {
                    long s = rs.getLong("student_id");
                    Long studentId = rs.wasNull() ? null : s;
                    long o = rs.getLong("medication_order_id");
                    Long orderId = rs.wasNull() ? null : o;
                    return new Lot(rs.getLong("school_id"), studentId, orderId, rs.getBoolean("active"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Inventory lot not found: " + inventoryId));
        if (!lot.active() || lot.schoolId() != order.schoolId()) {
            throw new IllegalArgumentException("Inventory lot is not available at this student's school.");
        }
        if ((lot.studentId() != null && lot.studentId() != order.studentId())
                || (lot.orderId() != null && lot.orderId() != order.id())) {
            throw new IllegalArgumentException("Inventory lot is reserved for a different student or order.");
        }
    }

    private static BigDecimal readBalance(Connection conn, long inventoryId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT quantity_on_hand FROM dbo.health_medication_inventory WHERE id = ?")) {
            ps.setLong(1, inventoryId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("Inventory lot disappeared: " + inventoryId);
                }
                return rs.getBigDecimal(1);
            }
        }
    }

    private static void insertInventoryTxn(
            Connection conn, long inventoryId, String type, BigDecimal delta, BigDecimal balanceAfter,
            String reason, long actor, Long witness) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.health_medication_inventory_txns (
                    inventory_id, txn_type, quantity_delta, balance_after, reason, actor_user_id, witness_user_id
                )
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, inventoryId);
            ps.setString(2, type);
            ps.setBigDecimal(3, delta);
            ps.setBigDecimal(4, balanceAfter);
            setNullableString(ps, 5, reason);
            ps.setLong(6, actor);
            setNullableLong(ps, 7, witness);
            ps.executeUpdate();
        }
    }

    /**
     * Posts an excused absence for every attendance-taking section the student is scheduled in on {@code date}.
     * A clerk-locked mark is never touched, and a period the student already attended keeps its mark.
     * Returns the number of marks written.
     */
    private static int postExcusedAbsence(
            Connection conn, long studentId, LocalDate date, String source, long userId, boolean lock)
            throws SQLException {
        long codeId;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id FROM dbo.attendance_codes
                WHERE active = 1 AND category = N'absent_excused'
                ORDER BY CASE WHEN code = N'E' THEN 0 ELSE 1 END, sort_order, id
                """);
                ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new IllegalArgumentException("No active excused-absence attendance code is configured.");
            }
            codeId = rs.getLong(1);
        }
        String lockSet = lock
                ? "clerk_locked = 1, locked_by_user_id = " + userId + ", locked_at = SYSUTCDATETIME(),"
                : "clerk_locked = 0, locked_by_user_id = NULL, locked_at = NULL,";
        String lockInsert = lock ? "1, " + userId + ", SYSUTCDATETIME()" : "0, NULL, NULL";
        String sql = """
                MERGE dbo.attendance_records WITH (HOLDLOCK) AS tgt
                USING (
                    SELECT ss.student_id AS student_id, s.id AS section_id,
                           COALESCE(s.host_school_id, s.school_id) AS school_id
                    FROM dbo.student_schedules AS ss
                    JOIN dbo.sections AS s ON s.id = ss.section_id
                    LEFT JOIN dbo.terms AS t ON t.id = s.term_id
                    WHERE ss.student_id = ?
                      AND ss.status = N'active'
                      AND ss.start_date <= ?
                      AND (ss.end_date IS NULL OR ss.end_date >= ?)
                      AND s.active = 1
                      AND s.takes_attendance = 1
                      AND (s.term_id IS NULL OR (t.starts_on <= ? AND t.ends_on >= ?))
                ) AS src
                   ON tgt.student_id = src.student_id
                  AND tgt.section_id = src.section_id
                  AND tgt.attendance_date = ?
                WHEN MATCHED AND tgt.clerk_locked = 0
                             AND tgt.attendance_code_id <> ?
                             AND NOT EXISTS (
                                 SELECT 1 FROM dbo.attendance_codes AS pc
                                 WHERE pc.id = tgt.attendance_code_id AND pc.counts_as_present = 1) THEN
                    UPDATE SET attendance_code_id = ?, comment = ?, source = ?, recorded_by_user_id = ?,
                               recorded_at = SYSUTCDATETIME(), \
                """ + lockSet + """
                               updated_at = SYSUTCDATETIME()
                WHEN NOT MATCHED THEN
                    INSERT (student_id, section_id, school_id, attendance_date, attendance_code_id, comment, source,
                            recorded_by_user_id, recorded_at, clerk_locked, locked_by_user_id, locked_at,
                            created_at, updated_at)
                    VALUES (src.student_id, src.section_id, src.school_id, ?, ?, ?, ?, ?, SYSUTCDATETIME(), \
                """ + lockInsert + """
                            , SYSUTCDATETIME(), SYSUTCDATETIME());
                """;
        Date d = Date.valueOf(date);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            ps.setLong(i++, studentId);
            ps.setDate(i++, d);
            ps.setDate(i++, d);
            ps.setDate(i++, d);
            ps.setDate(i++, d);
            ps.setDate(i++, d);
            ps.setLong(i++, codeId);
            ps.setLong(i++, codeId);
            ps.setString(i++, ATTENDANCE_NOTE);
            ps.setString(i++, source);
            ps.setLong(i++, userId);
            ps.setDate(i++, d);
            ps.setLong(i++, codeId);
            ps.setString(i++, ATTENDANCE_NOTE);
            ps.setString(i++, source);
            ps.setLong(i++, userId);
            return ps.executeUpdate();
        }
    }

    private List<PickupContact> listPickupContacts(DataSource ds, long studentId) {
        JdbcClient jdbc = JdbcClient.create(ds);
        List<PickupContact> out = new ArrayList<>();
        out.addAll(jdbc.sql("""
                        SELECT sg.guardian_id, g.first_name, g.last_name, sg.relationship,
                               COALESCE(g.phone_mobile, g.phone_home, g.phone_work) AS phone,
                               sg.emergency_priority, sg.flags_json
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ? AND sg.ended_at IS NULL
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    List<String> flags = parseFlags(rs.getString("flags_json"));
                    boolean noContact = flags.contains("no_contact");
                    int prio = rs.getInt("emergency_priority");
                    if (rs.wasNull()) prio = 99;
                    return new PickupContact(
                            "guardian", rs.getLong("guardian_id"), rs.getString("first_name"),
                            rs.getString("last_name"), rs.getString("relationship"),
                            noContact ? null : rs.getString("phone"), prio, noContact,
                            flags.contains("pickup_allowed"));
                }).list());
        out.addAll(jdbc.sql("""
                        SELECT id, first_name, last_name, relationship, phone_primary, priority, can_pick_up
                        FROM dbo.emergency_contacts WHERE student_id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new PickupContact(
                        "emergency", rs.getLong("id"), rs.getString("first_name"), rs.getString("last_name"),
                        rs.getString("relationship"), rs.getString("phone_primary"), rs.getInt("priority"),
                        false, rs.getBoolean("can_pick_up")))
                .list());
        out.sort(Comparator.comparingInt(PickupContact::priority)
                .thenComparing(c -> c.isGuardian() ? 0 : 1)
                .thenComparing(c -> c.lastName() == null ? "" : c.lastName()));
        return List.copyOf(out);
    }

    private static List<String> parseFlags(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> flags = JSON.readValue(json, STRING_LIST);
            return flags == null ? List.of() : flags;
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private List<ClinicVisitRow> queryVisits(
            DataSource ds, DeskAccess desk, Long schoolIdFilter, String condition, List<Object> condParams, String order) {
        List<Object> params = new ArrayList<>(condParams);
        StringBuilder sql = new StringBuilder("""
                SELECT v.id, v.student_id, st.sis_id, st.first_name, st.last_name, st.grade_level, v.school_id,
                       sc.name AS school_name, v.visit_date, v.checked_in_at, v.checked_out_at, v.status,
                       v.chief_complaint_code, v.assessment_summary, v.action_taken, v.temperature_f, v.pulse_bpm,
                       v.spo2_pct, v.pickup_person_name, v.pickup_id_verified, v.attendance_handoff_status
                FROM dbo.health_clinic_visits AS v
                JOIN dbo.students AS st ON st.id = v.student_id
                JOIN dbo.schools AS sc ON sc.id = v.school_id
                WHERE \
                """).append(condition);
        sql.append(schoolScopeClause("v.school_id", desk, params));
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND v.school_id = ?");
            params.add(schoolIdFilter);
        }
        sql.append(" ORDER BY ").append(order);
        return JdbcClient.create(ds).sql(sql.toString()).params(params).query(HealthPhase2Service::mapVisit).list();
    }

    private static ClinicVisitRow mapVisit(ResultSet rs, int rowNum) throws SQLException {
        int pulse = rs.getInt("pulse_bpm");
        Integer pulseBpm = rs.wasNull() ? null : pulse;
        int spo2 = rs.getInt("spo2_pct");
        Integer spo2Pct = rs.wasNull() ? null : spo2;
        return new ClinicVisitRow(
                rs.getLong("id"), rs.getLong("student_id"), rs.getString("sis_id"), rs.getString("first_name"),
                rs.getString("last_name"), rs.getString("grade_level"), rs.getLong("school_id"),
                rs.getString("school_name"), rs.getDate("visit_date").toLocalDate(),
                toLdt(rs.getTimestamp("checked_in_at")), toLdt(rs.getTimestamp("checked_out_at")),
                rs.getString("status"), rs.getString("chief_complaint_code"), rs.getString("assessment_summary"),
                rs.getString("action_taken"), rs.getBigDecimal("temperature_f"), pulseBpm, spo2Pct,
                rs.getString("pickup_person_name"), rs.getBoolean("pickup_id_verified"),
                rs.getString("attendance_handoff_status"));
    }

    private static MedicationOrderRow mapOrder(ResultSet rs, int rowNum) throws SQLException {
        Date starts = rs.getDate("starts_on");
        Date exp = rs.getDate("expires_on");
        return new MedicationOrderRow(
                rs.getLong("id"), rs.getLong("student_id"), rs.getString("sis_id"), rs.getString("first_name"),
                rs.getString("last_name"), rs.getLong("school_id"), rs.getString("school_name"),
                rs.getString("medication_name"), rs.getString("dosage_text"), rs.getString("route"),
                rs.getString("schedule_type"), rs.getString("prn_indication"), rs.getBoolean("is_controlled"),
                rs.getString("status"), starts != null ? starts.toLocalDate() : null,
                exp != null ? exp.toLocalDate() : null, rs.getString("prescriber_name"));
    }

    private static String toTimesJson(String raw) {
        String clean = trimToNull(raw, 500);
        if (clean == null) {
            return null;
        }
        List<String> times = new ArrayList<>();
        for (String part : clean.split("[,;\\s]+")) {
            if (!part.isBlank()) {
                times.add(part.trim());
            }
        }
        return times.isEmpty() ? null : JSON.writeValueAsString(times);
    }

    private static long currentSchoolYearId(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, ends_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
    }

    private static long studentSchool(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
    }

    private static String schoolScopeClause(String col, DeskAccess desk, List<Object> params) {
        if (desk.districtWide()) return "";
        if (desk.schoolIds().isEmpty()) return " AND 1 = 0";
        StringBuilder sb = new StringBuilder(" AND ").append(col).append(" IN (");
        int i = 0;
        for (Long sid : desk.schoolIds()) {
            if (i++ > 0) sb.append(", ");
            sb.append('?');
            params.add(sid);
        }
        sb.append(')');
        return sb.toString();
    }

    private static LocalDateTime toLdt(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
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

    private static BigDecimal requirePositiveDecimal(BigDecimal v, String field) {
        if (v == null || v.signum() <= 0) {
            throw new IllegalArgumentException(field + " must be greater than zero.");
        }
        BigDecimal scaled = v.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(MAX_DECIMAL_9_2) > 0) {
            throw new IllegalArgumentException(field + " is too large.");
        }
        return scaled;
    }

    private static BigDecimal requireNonNegativeDecimal(BigDecimal v, String field) {
        if (v.signum() < 0) {
            throw new IllegalArgumentException(field + " cannot be negative.");
        }
        BigDecimal scaled = v.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(MAX_DECIMAL_9_2) > 0) {
            throw new IllegalArgumentException(field + " is too large.");
        }
        return scaled;
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) ps.setNull(idx, Types.NVARCHAR);
        else ps.setString(idx, value);
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long value) throws SQLException {
        if (value == null) ps.setNull(idx, Types.BIGINT);
        else ps.setLong(idx, value);
    }

    private static void setNullableDate(PreparedStatement ps, int idx, LocalDate value) throws SQLException {
        if (value == null) ps.setNull(idx, Types.DATE);
        else ps.setDate(idx, Date.valueOf(value));
    }

    private static void setNullableDecimal(PreparedStatement ps, int idx, BigDecimal value) throws SQLException {
        if (value == null) ps.setNull(idx, Types.DECIMAL);
        else ps.setBigDecimal(idx, value);
    }

    private static String requireIn(String val, Set<String> allowed, String field) {
        String clean = val == null ? "" : val.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(clean)) {
            throw new IllegalArgumentException(field + " is invalid: " + val);
        }
        return clean;
    }

    private static String requireTrim(String raw, String field, int max) {
        String s = trimToNull(raw, max);
        if (s == null) throw new IllegalArgumentException(field + " is required.");
        return s;
    }

    private static String trimToNull(String raw, int max) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        return t.length() > max ? t.substring(0, max) : t;
    }
}
