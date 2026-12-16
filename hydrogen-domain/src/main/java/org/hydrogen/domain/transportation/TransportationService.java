package org.hydrogen.domain.transportation;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.privacy.HouseholdAddressPolicy;
import org.hydrogen.domain.privacy.HouseholdAddressPolicy.SafeAddress;
import org.hydrogen.domain.transportation.TransportationAccessService.DeskAccess;
import org.hydrogen.domain.transportation.TransportationAccessService.StudentAccess;
import org.hydrogen.domain.transportation.TransportationModels.*;
import org.hydrogen.domain.transportation.TransportationVendorCodec.EncodedExport;
import org.hydrogen.domain.transportation.TransportationVendorCodec.ParsedVendorAssignment;
import org.hydrogen.spi.transportation.TransportationCompliancePack;
import org.hydrogen.spi.transportation.TransportationCompliancePack.CountWeekEvaluation;
import org.hydrogen.spi.transportation.TransportationCompliancePack.CountWeekLogInput;
import org.hydrogen.spi.transportation.TransportationCompliancePack.Se4094ReconciliationResult;
import org.hydrogen.spi.transportation.TransportationCompliancePack.Se4094StudentRecord;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Core operational service for Transportation &amp; Daily Dismissal Phase 1 ({@code V022}/{@code V023}):
 * routes/stops/driver assignments, effective-dated Mon-Fri AM/PM/shuttle student schedules, change requests,
 * vendor CSV export and dry-run/commit import with {@code manual_lock} protection, Michigan SE-4159/SE-4094
 * compliance, zero-egress Driver Route Safety Roster PDFs, route-scoped multilingual Bus Delay Outreach with
 * FERPA Age-18 gating, and route-scoped pre-trip Driver Rosters.
 */
public class TransportationService {

    public static final String STATUS_SUPPRESSED_FERPA_AGE_18 = "suppressed_ferpa_age_18";
    public static final Set<String> VALID_LEG_TYPES = Set.of("am", "pm", "midday_shuttle", "late_bus");
    public static final Set<String> VALID_VEHICLE_CATEGORIES = Set.of("regular_vocational", "specialized_se", "van_alternate");
    public static final Set<String> VALID_ELIGIBILITY_STATUSES = Set.of(
            "eligible", "walk_zone", "school_of_choice_ineligible",
            "parent_opt_out", "iep_mandated", "cte_shuttle", "pending_review");
    public static final Set<String> VALID_MODES = Set.of(
            "bus", "carline", "walker", "parent_pickup", "aftercare", "student_driver", "other");
    public static final Set<String> VALID_STAFF_ROLES = Set.of("driver", "aide", "sub_driver");
    public static final Set<String> VALID_CHANGE_TYPES = Set.of(
            "residency_changed", "enrollment_added", "enrollment_exited", "school_transfer",
            "iep_transport_changed", "cte_shuttle_needed", "portal_opt_in", "portal_opt_out",
            "portal_alternate_stop", "staff_request");
    public static final Set<String> VALID_CHANGE_SOURCES = Set.of("sis_event", "portal", "staff");
    public static final Set<String> VALID_CHANGE_STATUSES = Set.of("pending", "in_routing", "completed", "denied");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private final TransportationAccessService access;
    private final TransportationConfidentialService confidential;
    private final TransportationVendorCodec vendorCodec;
    private final TransportationCompliancePack compliancePack;
    private final PdfDocumentRenderer pdfRenderer;
    private final Clock clock;
    private final ZoneId districtZone;

    public TransportationService(
            TransportationAccessService access,
            TransportationConfidentialService confidential,
            TransportationVendorCodec vendorCodec,
            TransportationCompliancePack compliancePack,
            PdfDocumentRenderer pdfRenderer,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.confidential = Objects.requireNonNull(confidential, "confidential");
        this.vendorCodec = Objects.requireNonNull(vendorCodec, "vendorCodec");
        this.compliancePack = Objects.requireNonNull(compliancePack, "compliancePack");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    // ---- 1. Operations Desk Dashboard ------------------------------------------------------------------

    public DeskDashboardView loadDeskDashboard(
            DataSource ds,
            long userId,
            String districtSlug,
            Long schoolId,
            String legType,
            String vehicleCategory) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, userId);
        if (!desk.moduleEnabled() || !desk.canViewDesk()) {
            throw new SecurityException("Not authorized to open the Transportation desk.");
        }
        if (schoolId != null && schoolId > 0 && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to view transportation for school " + schoolId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearInfo year = currentSchoolYear(jdbc);
        List<RouteSummary> routes = listRoutesInternal(jdbc, desk, year.id(), schoolId, legType, vehicleCategory);
        List<ChangeRequestSummary> changes = loadChangeRequests(jdbc, desk, year.id(), schoolId);
        List<SyncProfileSummary> syncProfiles = desk.canSync() ? loadSyncProfiles(jdbc) : List.of();
        List<SyncBatchSummary> recentBatches = desk.canSync() ? loadRecentBatches(jdbc) : List.of();

        List<CountWeekLogEntry> countLogs = List.of();
        CountWeekEvaluation cwEval = null;
        Se4094ReconciliationResult se4094 = null;
        if (desk.canViewCompliance()) {
            countLogs = loadCountWeekLogs(jdbc, desk, year.id());
            cwEval = compliancePack.evaluateCountWeek(year.startYear(), toCountWeekInputs(countLogs));
            se4094 = reconcileSe4094Internal(jdbc, desk, year.id(), schoolId);
        }

        List<DecryptedConfidentialArrangement> confidentialList = desk.canAccessConfidential()
                ? confidential.listDecryptedForDesk(ds, districtSlug, userId, year.id())
                : List.of();

        return new DeskDashboardView(
                year.id(), year.name(), routes, changes, syncProfiles, recentBatches,
                countLogs, cwEval, se4094, confidentialList,
                desk.canManageRoutes(), desk.canAssignStudents(), desk.canSync(),
                desk.canDownloadRosterPdf(), desk.canSendDelayAlerts(),
                desk.canViewCompliance(), desk.canAccessConfidential());
    }

    // ---- 2. Routes, Stops & Driver Staff ---------------------------------------------------------------

    public long createRoute(DataSource ds, long actorUserId, CreateRouteRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageRoutes()) {
            throw new SecurityException("Not authorized to manage transportation routes.");
        }
        if (req.schoolId() != null && req.schoolId() > 0 && !desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to create a route for school " + req.schoolId());
        }
        String code = requireTrimmed(req.routeCode(), "Route code", 40);
        String name = requireTrimmed(req.routeName(), "Route name", 120);
        String leg = requireEnum(req.legType(), VALID_LEG_TYPES, "Leg type");
        String vcat = req.vehicleCategory() == null || req.vehicleCategory().isBlank()
                ? "regular_vocational"
                : requireEnum(req.vehicleCategory(), VALID_VEHICLE_CATEGORIES, "Vehicle category");
        if (req.capacity() != null && (req.capacity() < 1 || req.capacity() > 120)) {
            throw new IllegalArgumentException("Route capacity must be between 1 and 120.");
        }
        SchoolYearInfo year = currentSchoolYear(JdbcClient.create(ds));
        Long schoolId = (req.schoolId() != null && req.schoolId() > 0) ? req.schoolId() : null;
        Long driverId = (req.driverUserId() != null && req.driverUserId() > 0) ? req.driverUserId() : null;

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                long routeId;
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.transport_routes (
                            school_year_id, school_id, route_code, route_name, bus_number,
                            leg_type, vehicle_category, capacity, driver_user_id,
                            driver_display_name, contractor_name
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, year.id());
                    setNullableLong(ps, 2, schoolId);
                    ps.setString(3, code);
                    ps.setString(4, name);
                    setNullableString(ps, 5, trimToNull(req.busNumber(), 32));
                    ps.setString(6, leg);
                    ps.setString(7, vcat);
                    if (req.capacity() == null) ps.setNull(8, Types.SMALLINT);
                    else ps.setInt(8, req.capacity());
                    setNullableLong(ps, 9, driverId);
                    setNullableString(ps, 10, trimToNull(req.driverDisplayName(), 120));
                    setNullableString(ps, 11, trimToNull(req.contractorName(), 120));
                    routeId = readInsertedId(ps);
                }
                if (driverId != null) {
                    insertRouteStaffRow(conn, routeId, driverId, "driver", today(), null);
                }
                return routeId;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create transportation route", e);
        }
    }

    public long createStop(DataSource ds, long actorUserId, CreateStopRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageRoutes()) {
            throw new SecurityException("Not authorized to manage transportation stops.");
        }
        RouteHeader route = loadRouteHeader(JdbcClient.create(ds), req.routeId())
                .orElseThrow(() -> new IllegalArgumentException("Route not found: " + req.routeId()));
        if (!desk.allowsSchool(route.schoolId())) {
            throw new SecurityException("Not authorized to edit route " + req.routeId());
        }
        if (req.stopSequence() < 1) {
            throw new IllegalArgumentException("Stop sequence must be at least 1.");
        }
        String desc = requireTrimmed(req.description(), "Stop description", 200);
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.transport_stops (
                            route_id, stop_code, stop_sequence, description, street_address,
                            scheduled_time, is_curb_to_curb
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.routeId());
                    setNullableString(ps, 2, trimToNull(req.stopCode(), 40));
                    ps.setInt(3, req.stopSequence());
                    ps.setString(4, desc);
                    setNullableString(ps, 5, trimToNull(req.streetAddress(), 200));
                    if (req.scheduledTime() == null) ps.setNull(6, Types.TIME);
                    else ps.setTime(6, Time.valueOf(req.scheduledTime()));
                    ps.setBoolean(7, req.curbToCurb());
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create transportation stop", e);
        }
    }

    public long assignRouteStaff(
            DataSource ds,
            long actorUserId,
            long routeId,
            long staffUserId,
            String staffRole,
            LocalDate startsOn,
            LocalDate endsOn) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canManageRoutes()) {
            throw new SecurityException("Not authorized to assign driver or aide staff to routes.");
        }
        RouteHeader route = loadRouteHeader(JdbcClient.create(ds), routeId)
                .orElseThrow(() -> new IllegalArgumentException("Route not found: " + routeId));
        if (!desk.allowsSchool(route.schoolId())) {
            throw new SecurityException("Not authorized to edit route " + routeId);
        }
        String role = requireEnum(staffRole == null ? "driver" : staffRole, VALID_STAFF_ROLES, "Staff role");
        LocalDate effStart = startsOn != null ? startsOn : today();
        if (endsOn != null && endsOn.isBefore(effStart)) {
            throw new IllegalArgumentException("End date cannot precede start date.");
        }
        try {
            return new ActorContextConnection(ds).callAs(actorUserId,
                    conn -> insertRouteStaffRow(conn, routeId, staffUserId, role, effStart, endsOn));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to assign staff to route", e);
        }
    }

    // ---- 3. Student Profile & Effective-Dated Mon-Fri Assignments --------------------------------------

    public long upsertStudentProfile(DataSource ds, long actorUserId, UpsertProfileRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentAccess stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.canEditAssignments()) {
            throw new SecurityException("Not authorized to edit transportation profile for student " + req.studentId());
        }
        String eligibility = requireEnum(
                req.eligibilityStatus() == null ? "eligible" : req.eligibilityStatus(),
                VALID_ELIGIBILITY_STATUSES, "Eligibility status");
        String amMode = requireEnum(
                req.defaultAmMode() == null ? "bus" : req.defaultAmMode(), VALID_MODES, "Default AM mode");
        String pmMode = requireEnum(
                req.defaultPmMode() == null ? "bus" : req.defaultPmMode(), VALID_MODES, "Default PM mode");
        List<String> flags = req.accommodationFlags() == null ? List.of()
                : req.accommodationFlags().stream()
                        .filter(Objects::nonNull)
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .distinct()
                        .toList();
        String flagsJson = JSON.writeValueAsString(flags);

        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearInfo year = currentSchoolYear(jdbc);
        Optional<Long> existingId = jdbc.sql("""
                        SELECT id FROM dbo.student_transport_profiles
                        WHERE student_id = ? AND school_year_id = ?
                        """)
                .params(req.studentId(), year.id())
                .query(Long.class)
                .optional();

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                if (existingId.isPresent()) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.student_transport_profiles
                            SET eligibility_status = ?, default_am_mode = ?, default_pm_mode = ?,
                                carline_tag_code = ?, hand_to_hand_required = ?, accommodation_flags_json = ?,
                                manual_lock = ?, notes = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        ps.setString(1, eligibility);
                        ps.setString(2, amMode);
                        ps.setString(3, pmMode);
                        setNullableString(ps, 4, trimToNull(req.carlineTagCode(), 24));
                        ps.setBoolean(5, req.handToHandRequired());
                        ps.setString(6, flagsJson);
                        ps.setBoolean(7, req.manualLock());
                        setNullableString(ps, 8, trimToNull(req.notes(), 1000));
                        ps.setLong(9, existingId.get());
                        ps.executeUpdate();
                    }
                    return existingId.get();
                } else {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.student_transport_profiles (
                                student_id, school_year_id, eligibility_status, default_am_mode, default_pm_mode,
                                carline_tag_code, hand_to_hand_required, accommodation_flags_json, manual_lock, notes
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        ps.setLong(1, req.studentId());
                        ps.setLong(2, year.id());
                        ps.setString(3, eligibility);
                        ps.setString(4, amMode);
                        ps.setString(5, pmMode);
                        setNullableString(ps, 6, trimToNull(req.carlineTagCode(), 24));
                        ps.setBoolean(7, req.handToHandRequired());
                        ps.setString(8, flagsJson);
                        ps.setBoolean(9, req.manualLock());
                        setNullableString(ps, 10, trimToNull(req.notes(), 1000));
                        return readInsertedId(ps);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save student transportation profile", e);
        }
    }

    public long assignStudentToRoute(DataSource ds, long actorUserId, CreateAssignmentRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentAccess stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.canEditAssignments()) {
            throw new SecurityException("Not authorized to assign transportation for student " + req.studentId());
        }
        String leg = requireEnum(req.legType(), VALID_LEG_TYPES, "Leg type");
        if (req.daysMask() < 1 || req.daysMask() > 31) {
            throw new IllegalArgumentException("Days mask must select at least one weekday (1..31).");
        }
        LocalDate effFrom = req.effectiveFrom() != null ? req.effectiveFrom() : today();
        if (req.effectiveTo() != null && req.effectiveTo().isBefore(effFrom)) {
            throw new IllegalArgumentException("Effective end date cannot precede start date.");
        }
        String src = req.source() == null || req.source().isBlank() ? "manual" : req.source().trim().toLowerCase(Locale.ROOT);
        if (!Set.of("manual", "vendor_sync", "portal_approved").contains(src)) {
            throw new IllegalArgumentException("Unsupported assignment source: " + src);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearInfo year = currentSchoolYear(jdbc);
        loadRouteHeader(jdbc, req.routeId())
                .orElseThrow(() -> new IllegalArgumentException("Route not found: " + req.routeId()));

        // Enforce non-overlapping active assignments on the same leg and weekday(s).
        record ExistingWindow(long id, int daysMask, LocalDate from, LocalDate to) {}
        List<ExistingWindow> existing = jdbc.sql("""
                        SELECT id, days_mask, effective_from, effective_to
                        FROM dbo.student_transport_assignments
                        WHERE student_id = ? AND school_year_id = ? AND leg_type = ? AND active = 1
                        """)
                .params(req.studentId(), year.id(), leg)
                .query((rs, n) -> {
                    Date to = rs.getDate("effective_to");
                    return new ExistingWindow(
                            rs.getLong("id"), rs.getInt("days_mask"),
                            rs.getDate("effective_from").toLocalDate(),
                            to != null ? to.toLocalDate() : null);
                })
                .list();

        for (ExistingWindow ex : existing) {
            boolean daysOverlap = (ex.daysMask() & req.daysMask()) != 0;
            boolean datesOverlap = (ex.to() == null || !ex.to().isBefore(effFrom))
                    && (req.effectiveTo() == null || !req.effectiveTo().isBefore(ex.from()));
            if (daysOverlap && datesOverlap) {
                throw new IllegalArgumentException(
                        "Overlapping active " + leg.toUpperCase(Locale.ROOT)
                                + " assignment already exists for one or more selected weekdays ("
                                + TransportationModels.formatDaysMask(ex.daysMask() & req.daysMask()) + ").");
            }
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.student_transport_assignments (
                            student_id, school_year_id, leg_type, route_id, stop_id,
                            days_mask, effective_from, effective_to, source, manual_lock, active
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, year.id());
                    ps.setString(3, leg);
                    ps.setLong(4, req.routeId());
                    setNullableLong(ps, 5, req.stopId() != null && req.stopId() > 0 ? req.stopId() : null);
                    ps.setInt(6, req.daysMask());
                    ps.setDate(7, Date.valueOf(effFrom));
                    if (req.effectiveTo() == null) ps.setNull(8, Types.DATE);
                    else ps.setDate(8, Date.valueOf(req.effectiveTo()));
                    ps.setString(9, src);
                    ps.setBoolean(10, req.manualLock());
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to assign student to route", e);
        }
    }

    public Optional<StudentTransportationView> getStudentView(
            DataSource ds, long userId, String districtSlug, long studentId) {
        Objects.requireNonNull(ds, "ds");
        StudentAccess stuAccess = access.studentAccessFor(ds, userId, studentId);
        if (!stuAccess.canViewAny()) {
            throw new SecurityException("Not authorized to view transportation for student " + studentId);
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> schoolIdOpt = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId).query(Long.class).optional();
        if (schoolIdOpt.isEmpty()) {
            return Optional.empty();
        }
        SchoolYearInfo year = currentSchoolYear(jdbc);
        StudentTransportProfile profile = loadStudentProfile(jdbc, studentId, year.id()).orElse(null);
        boolean iepSpec = hasActiveIepSpecializedTransport(jdbc, studentId);
        List<StudentAssignment> assignments = loadStudentAssignments(jdbc, studentId, year.id());
        List<AuthorizedPickupContact> contacts = loadAuthorizedPickupContacts(jdbc, studentId);
        List<TransportHealthAlertChip> healthAlerts = access.isHealthModuleEnabled(ds)
                ? loadTransportHealthAlerts(jdbc, studentId)
                : List.of();
        DeskAccess desk = access.deskAccessFor(ds, userId);
        List<RouteSummary> availableRoutes = stuAccess.canEditAssignments()
                ? listRoutesInternal(jdbc, desk, year.id(), null, null, null)
                : List.of();
        List<DecryptedConfidentialArrangement> confidentialList = stuAccess.canAccessConfidential()
                ? confidential.listDecryptedForStudent(ds, districtSlug, userId, studentId)
                : List.of();

        return Optional.of(new StudentTransportationView(
                stuAccess, year.id(), year.name(), profile, iepSpec,
                assignments, contacts, healthAlerts, availableRoutes, confidentialList));
    }

    /**
     * Loads structured alternate AM/PM daycare &amp; split-custody addresses from
     * {@code dbo.student_transport_profiles} ({@code V052}). Degrades cleanly to
     * {@link AlternateAddressView#empty()} on pre-V052 schemas or when no profile exists yet.
     */
    public AlternateAddressView loadAlternateAddress(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return AlternateAddressView.empty();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasAltAddressColumns(jdbc)) {
            return AlternateAddressView.empty();
        }
        SchoolYearInfo year = currentSchoolYear(jdbc);
        return jdbc.sql("""
                        SELECT alt_am_address_line1, alt_am_city, alt_am_postal_code,
                               ISNULL(alt_am_days_mask, 0) AS alt_am_days_mask,
                               alt_pm_address_line1, alt_pm_city, alt_pm_postal_code,
                               ISNULL(alt_pm_days_mask, 0) AS alt_pm_days_mask,
                               alt_caregiver_name, alt_caregiver_phone
                        FROM dbo.student_transport_profiles
                        WHERE student_id = ? AND school_year_id = ?
                        """)
                .params(studentId, year.id())
                .query((rs, n) -> new AlternateAddressView(
                        safeStr(rs.getString("alt_am_address_line1")),
                        safeStr(rs.getString("alt_am_city")),
                        safeStr(rs.getString("alt_am_postal_code")),
                        rs.getInt("alt_am_days_mask"),
                        safeStr(rs.getString("alt_pm_address_line1")),
                        safeStr(rs.getString("alt_pm_city")),
                        safeStr(rs.getString("alt_pm_postal_code")),
                        rs.getInt("alt_pm_days_mask"),
                        safeStr(rs.getString("alt_caregiver_name")),
                        safeStr(rs.getString("alt_caregiver_phone"))))
                .optional()
                .orElseGet(AlternateAddressView::empty);
    }

    /**
     * Saves structured alternate AM/PM daycare &amp; split-custody addresses ({@code V052}).
     * Requires {@code transportation.assign_students} and writes through {@link ActorContextConnection}.
     */
    public AlternateAddressView saveAlternateAddress(
            DataSource ds, long actorUserId, long studentId, UpdateAlternateAddressRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentAccess stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.canEditAssignments()) {
            throw new SecurityException("Not authorized to edit alternate transportation addresses for student " + studentId);
        }
        if (req.altAmDaysMask() < 0 || req.altAmDaysMask() > 31) {
            throw new IllegalArgumentException("Alternate AM days mask must be between 0 and 31.");
        }
        if (req.altPmDaysMask() < 0 || req.altPmDaysMask() > 31) {
            throw new IllegalArgumentException("Alternate PM days mask must be between 0 and 31.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        if (!hasAltAddressColumns(jdbc)) {
            throw new IllegalStateException("Alternate transportation address columns require migration V052.");
        }
        SchoolYearInfo year = currentSchoolYear(jdbc);
        Optional<Long> existingId = jdbc.sql("""
                        SELECT id FROM dbo.student_transport_profiles
                        WHERE student_id = ? AND school_year_id = ?
                        """)
                .params(studentId, year.id())
                .query(Long.class)
                .optional();

        String amLine1 = trimToNull(req.altAmAddressLine1(), 200);
        String amCity = trimToNull(req.altAmCity(), 80);
        String amZip = trimToNull(req.altAmPostalCode(), 20);
        int amDays = amLine1 == null ? 0 : req.altAmDaysMask();
        String pmLine1 = trimToNull(req.altPmAddressLine1(), 200);
        String pmCity = trimToNull(req.altPmCity(), 80);
        String pmZip = trimToNull(req.altPmPostalCode(), 20);
        int pmDays = pmLine1 == null ? 0 : req.altPmDaysMask();
        String caregiverName = trimToNull(req.altCaregiverName(), 120);
        String caregiverPhone = trimToNull(req.altCaregiverPhone(), 32);

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                if (existingId.isPresent()) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.student_transport_profiles
                            SET alt_am_address_line1 = ?, alt_am_city = ?, alt_am_postal_code = ?,
                                alt_am_days_mask = ?, alt_pm_address_line1 = ?, alt_pm_city = ?,
                                alt_pm_postal_code = ?, alt_pm_days_mask = ?,
                                alt_caregiver_name = ?, alt_caregiver_phone = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        setNullableString(ps, 1, amLine1);
                        setNullableString(ps, 2, amCity);
                        setNullableString(ps, 3, amZip);
                        ps.setInt(4, amDays);
                        setNullableString(ps, 5, pmLine1);
                        setNullableString(ps, 6, pmCity);
                        setNullableString(ps, 7, pmZip);
                        ps.setInt(8, pmDays);
                        setNullableString(ps, 9, caregiverName);
                        setNullableString(ps, 10, caregiverPhone);
                        ps.setLong(11, existingId.get());
                        ps.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.student_transport_profiles (
                                student_id, school_year_id, eligibility_status, default_am_mode, default_pm_mode,
                                hand_to_hand_required, accommodation_flags_json, manual_lock,
                                alt_am_address_line1, alt_am_city, alt_am_postal_code, alt_am_days_mask,
                                alt_pm_address_line1, alt_pm_city, alt_pm_postal_code, alt_pm_days_mask,
                                alt_caregiver_name, alt_caregiver_phone
                            )
                            VALUES (?, ?, N'eligible', N'bus', N'bus', 0, N'[]', 0,
                                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)) {
                        ps.setLong(1, studentId);
                        ps.setLong(2, year.id());
                        setNullableString(ps, 3, amLine1);
                        setNullableString(ps, 4, amCity);
                        setNullableString(ps, 5, amZip);
                        ps.setInt(6, amDays);
                        setNullableString(ps, 7, pmLine1);
                        setNullableString(ps, 8, pmCity);
                        setNullableString(ps, 9, pmZip);
                        ps.setInt(10, pmDays);
                        setNullableString(ps, 11, caregiverName);
                        setNullableString(ps, 12, caregiverPhone);
                        ps.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save alternate transportation addresses", e);
        }

        return loadAlternateAddress(ds, studentId);
    }

    // ---- 4. Change Request Queue -----------------------------------------------------------------------

    public long createChangeRequest(DataSource ds, long actorUserId, CreateChangeRequestInput req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        StudentAccess stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.canViewAny()) {
            throw new SecurityException("Not authorized to create transportation change request for student " + req.studentId());
        }
        String type = requireEnum(req.requestType(), VALID_CHANGE_TYPES, "Request type");
        String source = requireEnum(req.source() == null ? "staff" : req.source(), VALID_CHANGE_SOURCES, "Request source");
        String payload = (req.payloadJson() == null || req.payloadJson().isBlank()) ? "{}" : req.payloadJson().trim();

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(req.studentId()).query(Long.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + req.studentId()));
        SchoolYearInfo year = currentSchoolYear(jdbc);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.transport_change_requests (
                            student_id, school_id, school_year_id, request_type, source,
                            status, payload_json, submitted_by_user_id
                        )
                        VALUES (?, ?, ?, ?, ?, N'pending', ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, schoolId);
                    ps.setLong(3, year.id());
                    ps.setString(4, type);
                    ps.setString(5, source);
                    ps.setString(6, payload);
                    ps.setLong(7, actorUserId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create transportation change request", e);
        }
    }

    public void updateChangeRequestStatus(
            DataSource ds, long actorUserId, long requestId, String status, String resolutionNote) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canAssignStudents()) {
            throw new SecurityException("Not authorized to review transportation change requests.");
        }
        String cleanStatus = requireEnum(status, VALID_CHANGE_STATUSES, "Change request status");
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.transport_change_requests
                        SET status = ?, reviewed_by_user_id = ?, reviewed_at = SYSUTCDATETIME(),
                            resolution_note = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)) {
                    ps.setString(1, cleanStatus);
                    ps.setLong(2, actorUserId);
                    setNullableString(ps, 3, trimToNull(resolutionNote, 500));
                    ps.setLong(4, requestId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update change request status", e);
        }
    }

    // ---- 5. Vendor CSV Export & Dry-Run / Commit Import ------------------------------------------------

    public VendorExportResult exportVendorFeed(DataSource ds, long actorUserId, String profileKey, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canSync()) {
            throw new SecurityException("Not authorized to export transportation vendor feeds.");
        }
        if (schoolId != null && schoolId > 0 && !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to export school " + schoolId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        SyncProfileRow profile = loadSyncProfileByKey(jdbc, profileKey)
                .orElseThrow(() -> new IllegalArgumentException("Unknown sync profile: " + profileKey));
        SchoolYearInfo year = currentSchoolYear(jdbc);
        boolean healthEnabled = access.isHealthModuleEnabled(ds);

        List<VendorExportRow> exportRows = loadVendorExportRows(
                jdbc, desk, year.id(), schoolId, healthEnabled, profile.ridersOnly());
        EncodedExport encoded = vendorCodec.exportCsv(profile.vendorType(), exportRows, false);
        String sha = sha256Hex(encoded.content());
        String summaryJson = JSON.writeValueAsString(Map.of(
                "vendorType", profile.vendorType(),
                "warningCount", encoded.warnings().size()));

        long batchId;
        try {
            batchId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.transport_sync_batches (
                            sync_profile_id, direction, status, file_name, sha256_hex,
                            row_count, summary_json, initiated_by_user_id, committed_at
                        )
                        VALUES (?, N'export', N'committed', ?, ?, ?, ?, ?, SYSUTCDATETIME());
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, profile.id());
                    ps.setString(2, encoded.fileName());
                    ps.setString(3, sha);
                    ps.setInt(4, exportRows.size());
                    ps.setString(5, summaryJson);
                    ps.setLong(6, actorUserId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record vendor export batch", e);
        }

        return new VendorExportResult(
                batchId, profile.profileKey(), profile.vendorType(),
                encoded.fileName(), "text/csv; charset=UTF-8", sha,
                exportRows.size(), encoded.content(), encoded.warnings());
    }

    /**
     * System-scoped vendor feed export for scheduled nightly SFTP worker runs (no interactive user session).
     */
    VendorExportResult exportVendorFeedForSystem(DataSource ds, String profileKey) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Transportation module is disabled.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        SyncProfileRow profile = loadSyncProfileByKey(jdbc, profileKey)
                .orElseThrow(() -> new IllegalArgumentException("Unknown sync profile: " + profileKey));
        SchoolYearInfo year = currentSchoolYear(jdbc);
        boolean healthEnabled = access.isHealthModuleEnabled(ds);
        DeskAccess systemDesk = new DeskAccess(
                true, true, true, true, true, false, false, false, false, false, false, false,
                false, true, Set.of(), Set.of());

        List<VendorExportRow> exportRows = loadVendorExportRows(
                jdbc, systemDesk, year.id(), null, healthEnabled, profile.ridersOnly());
        EncodedExport encoded = vendorCodec.exportCsv(profile.vendorType(), exportRows, false);
        String sha = sha256Hex(encoded.content());
        String summaryJson = JSON.writeValueAsString(Map.of(
                "vendorType", profile.vendorType(),
                "warningCount", encoded.warnings().size(),
                "scheduled", true));

        long batchId;
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.transport_sync_batches (
                            sync_profile_id, direction, status, file_name, sha256_hex,
                            row_count, summary_json, initiated_by_user_id, committed_at
                        )
                        VALUES (?, N'export', N'committed', ?, ?, ?, ?, NULL, SYSUTCDATETIME());
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
            ps.setLong(1, profile.id());
            ps.setString(2, encoded.fileName());
            ps.setString(3, sha);
            ps.setInt(4, exportRows.size());
            ps.setString(5, summaryJson);
            batchId = readInsertedId(ps);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record scheduled vendor export batch", e);
        }

        return new VendorExportResult(
                batchId, profile.profileKey(), profile.vendorType(),
                encoded.fileName(), "text/csv; charset=UTF-8", sha,
                exportRows.size(), encoded.content(), encoded.warnings());
    }

    /**
     * System-scoped vendor feed import for scheduled nightly SFTP worker runs (respects {@code manual_lock = 1}).
     */
    VendorImportResult importVendorFeedForSystem(
            DataSource ds, String profileKey, String fileName, byte[] csvBytes, boolean commit) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Transportation module is disabled.");
        }
        if (csvBytes == null || csvBytes.length == 0) {
            throw new IllegalArgumentException("Import CSV file is empty.");
        }
        DeskAccess systemDesk = new DeskAccess(
                true, true, true, true, true, false, false, false, false, false, false, false,
                false, true, Set.of(), Set.of());
        return executeImportVendorFeed(ds, null, systemDesk, profileKey, fileName, csvBytes, commit);
    }

    /**
     * Parses a vendor assignment CSV and either performs a non-mutating dry-run preview ({@code commit = false})
     * or atomically commits unlocked assignment updates ({@code commit = true}). Respects {@code manual_lock = 1}
     * on both student profiles and existing active assignments!
     */
    public VendorImportResult importVendorFeed(
            DataSource ds,
            long actorUserId,
            String profileKey,
            String fileName,
            byte[] csvBytes,
            boolean commit) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canSync()) {
            throw new SecurityException("Not authorized to import transportation vendor feeds.");
        }
        if (csvBytes == null || csvBytes.length == 0) {
            throw new IllegalArgumentException("Import CSV file is empty.");
        }
        return executeImportVendorFeed(ds, actorUserId, desk, profileKey, fileName, csvBytes, commit);
    }

    private VendorImportResult executeImportVendorFeed(
            DataSource ds,
            Long actorUserId,
            DeskAccess desk,
            String profileKey,
            String fileName,
            byte[] csvBytes,
            boolean commit) {
        JdbcClient jdbc = JdbcClient.create(ds);
        SyncProfileRow profile = loadSyncProfileByKey(jdbc, profileKey)
                .orElseThrow(() -> new IllegalArgumentException("Unknown sync profile: " + profileKey));
        SchoolYearInfo year = currentSchoolYear(jdbc);
        List<ParsedVendorAssignment> parsed = vendorCodec.parseImportCsv(profile.vendorType(), csvBytes);
        String sha = sha256Hex(csvBytes);
        String safeFileName = (fileName == null || fileName.isBlank()) ? "vendor-import.csv" : trimToNull(fileName, 260);
        LocalDate effFrom = today();

        List<VendorImportRowDiff> diffs = new ArrayList<>();
        int inserted = 0, updated = 0, unchanged = 0, skippedLocked = 0, unmatched = 0;

        try {
            long batchId;
            if (actorUserId != null && actorUserId > 0) {
                batchId = new ActorContextConnection(ds).callAs(actorUserId, conn ->
                        runImportTransaction(conn, actorUserId, desk, profile, year, parsed, sha, safeFileName, effFrom, commit, diffs));
            } else {
                try (Connection conn = ds.getConnection()) {
                    batchId = runImportTransaction(conn, null, desk, profile, year, parsed, sha, safeFileName, effFrom, commit, diffs);
                }
            }

            for (VendorImportRowDiff d : diffs) {
                switch (d.action()) {
                    case "insert" -> inserted++;
                    case "update" -> updated++;
                    case "unchanged" -> unchanged++;
                    case "skipped_locked" -> skippedLocked++;
                    case "unmatched" -> unmatched++;
                    default -> { /* ignore */ }
                }
            }

            return new VendorImportResult(
                    batchId, profile.profileKey(), commit ? "committed" : "preview", sha,
                    parsed.size(), inserted, updated, unchanged, skippedLocked, unmatched, diffs);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to process vendor CSV import", e);
        }
    }

    private long runImportTransaction(
            Connection conn,
            Long actorUserId,
            DeskAccess desk,
            SyncProfileRow profile,
            SchoolYearInfo year,
            List<ParsedVendorAssignment> parsed,
            String sha,
            String safeFileName,
            LocalDate effFrom,
            boolean commit,
            List<VendorImportRowDiff> diffs) throws SQLException {
        boolean prevAuto = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            long bId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.transport_sync_batches (
                        sync_profile_id, direction, status, file_name, sha256_hex,
                        row_count, initiated_by_user_id
                    )
                    VALUES (?, N'import', ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                    """)) {
                ps.setLong(1, profile.id());
                ps.setString(2, commit ? "committed" : "preview");
                ps.setString(3, safeFileName);
                ps.setString(4, sha);
                ps.setInt(5, parsed.size());
                setNullableLong(ps, 6, actorUserId);
                bId = readInsertedId(ps);
            }

            int ins = 0, upd = 0, unch = 0, skLock = 0, unm = 0;

            for (ParsedVendorAssignment item : parsed) {
                StudentImportLookup match = findStudentForImport(conn, year.id(), item.externalStudentId(), item.stateStudentId());
                if (match == null || !desk.allowsSchool(match.schoolId())) {
                    unm++;
                    VendorImportRowDiff d = new VendorImportRowDiff(
                            item.rowNumber(), null, item.externalStudentId(), item.legType(),
                            item.routeCode(), item.stopCode(), "unmatched",
                            "No in-scope student matched ID '" + item.externalStudentId() + "'.");
                    diffs.add(d);
                    insertSyncBatchRow(conn, bId, d);
                    continue;
                }

                ExistingImportAssign current = findActiveLegAssignment(conn, match.studentId(), year.id(), item.legType());
                if (match.profileLocked() || (current != null && current.manualLock())) {
                    skLock++;
                    VendorImportRowDiff d = new VendorImportRowDiff(
                            item.rowNumber(), match.studentId(), item.externalStudentId(), item.legType(),
                            item.routeCode(), item.stopCode(), "skipped_locked",
                            "Manual lock prevented vendor overwrite.");
                    diffs.add(d);
                    insertSyncBatchRow(conn, bId, d);
                    continue;
                }

                if (current != null
                        && item.routeCode().equalsIgnoreCase(current.routeCode())
                        && current.daysMask() == item.daysMask()
                        && (item.stopCode().isEmpty()
                                || item.stopCode().equalsIgnoreCase(current.stopCode() == null ? "" : current.stopCode()))) {
                    unch++;
                    VendorImportRowDiff d = new VendorImportRowDiff(
                            item.rowNumber(), match.studentId(), item.externalStudentId(), item.legType(),
                            item.routeCode(), item.stopCode(), "unchanged", "Assignment already matches.");
                    diffs.add(d);
                    insertSyncBatchRow(conn, bId, d);
                    continue;
                }

                String action = current == null ? "insert" : "update";
                if (commit) {
                    long routeId = findOrCreateRouteForImport(
                            conn, year.id(), match.schoolId(), item);
                    Long stopId = findOrCreateStopForImport(conn, routeId, item);
                    if (current != null) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                UPDATE dbo.student_transport_assignments
                                SET route_id = ?, stop_id = ?, days_mask = ?, source = N'vendor_sync',
                                    last_sync_batch_id = ?, updated_at = SYSUTCDATETIME()
                                WHERE id = ?
                                """)) {
                            ps.setLong(1, routeId);
                            setNullableLong(ps, 2, stopId);
                            ps.setInt(3, item.daysMask());
                            ps.setLong(4, bId);
                            ps.setLong(5, current.id());
                            ps.executeUpdate();
                        }
                        upd++;
                    } else {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.student_transport_assignments (
                                    student_id, school_year_id, leg_type, route_id, stop_id,
                                    days_mask, effective_from, source, manual_lock, active, last_sync_batch_id
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, N'vendor_sync', 0, 1, ?)
                                """)) {
                            ps.setLong(1, match.studentId());
                            ps.setLong(2, year.id());
                            ps.setString(3, item.legType());
                            ps.setLong(4, routeId);
                            setNullableLong(ps, 5, stopId);
                            ps.setInt(6, item.daysMask());
                            ps.setDate(7, Date.valueOf(effFrom));
                            ps.setLong(8, bId);
                            ps.executeUpdate();
                        }
                        ins++;
                    }
                } else {
                    if (current == null) ins++;
                    else upd++;
                }

                VendorImportRowDiff d = new VendorImportRowDiff(
                        item.rowNumber(), match.studentId(), item.externalStudentId(), item.legType(),
                        item.routeCode(), item.stopCode(), action,
                        commit ? "Applied route " + item.routeCode() : "Dry-run preview: would " + action + " route " + item.routeCode());
                diffs.add(d);
                insertSyncBatchRow(conn, bId, d);
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.transport_sync_batches
                    SET inserted_count = ?, updated_count = ?, skipped_locked_count = ?,
                        unmatched_count = ?, committed_at = CASE WHEN ? = 1 THEN SYSUTCDATETIME() ELSE NULL END
                    WHERE id = ?
                    """)) {
                ps.setInt(1, ins);
                ps.setInt(2, upd);
                ps.setInt(3, skLock);
                ps.setInt(4, unm);
                ps.setInt(5, commit ? 1 : 0);
                ps.setLong(6, bId);
                ps.executeUpdate();
            }

            conn.commit();
            return bId;
        } catch (SQLException | RuntimeException ex) {
            try {
                conn.rollback();
            } catch (SQLException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        } finally {
            conn.setAutoCommit(prevAuto);
        }
    }

    // ---- 6. Michigan SE-4159 Count Week & SE-4094 Reconciliation ---------------------------------------

    public long recordCountWeekLog(DataSource ds, long actorUserId, RecordCountWeekRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canViewCompliance()) {
            throw new SecurityException("Not authorized to record SE-4159 Count Week logs.");
        }
        RouteHeader route = loadRouteHeader(JdbcClient.create(ds), req.routeId())
                .orElseThrow(() -> new IllegalArgumentException("Route not found: " + req.routeId()));
        if (!desk.allowsSchool(route.schoolId())) {
            throw new SecurityException("Not authorized for route " + req.routeId());
        }
        if (req.logDate() == null) {
            throw new IllegalArgumentException("Log date is required.");
        }
        if (req.morningRiderCount() < 0 || req.specializedRiderCount() < 0
                || req.earlyChildhoodRiderCount() < 0 || req.nonpublicRiderCount() < 0 || req.socRiderCount() < 0) {
            throw new IllegalArgumentException("Rider counts must be non-negative.");
        }
        if (req.startOdometer() != null && req.endOdometer() != null
                && req.endOdometer().compareTo(req.startOdometer()) < 0) {
            throw new IllegalArgumentException("End odometer cannot be less than start odometer.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearInfo year = currentSchoolYear(jdbc);
        record ExistingLog(long id, String status) {}
        Optional<ExistingLog> existing = jdbc.sql("""
                        SELECT id, status FROM dbo.transport_count_week_logs
                        WHERE school_year_id = ? AND count_window = N'fall_october'
                          AND route_id = ? AND log_date = ?
                        """)
                .params(year.id(), req.routeId(), Date.valueOf(req.logDate()))
                .query((rs, n) -> new ExistingLog(rs.getLong("id"), rs.getString("status")))
                .optional();

        if (existing.isPresent() && "certified".equalsIgnoreCase(existing.get().status())) {
            throw new IllegalStateException("Certified SE-4159 Count Week log is locked for 3-year audit retention.");
        }

        LocalDate retainUntil = req.certify() ? compliancePack.retentionExpiryDate(today()) : null;
        String status = req.certify() ? "certified" : "draft";

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                if (existing.isPresent()) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.transport_count_week_logs
                            SET vehicle_category = ?, start_odometer = ?, end_odometer = ?,
                                morning_rider_count = ?, specialized_rider_count = ?,
                                early_childhood_rider_count = ?, nonpublic_rider_count = ?,
                                soc_rider_count = ?, driver_signature_name = ?,
                                status = ?, certified_by_user_id = ?, certified_at = CASE WHEN ? = 1 THEN SYSUTCDATETIME() ELSE NULL END,
                                retain_until_date = ?, updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        ps.setString(1, route.vehicleCategory());
                        setNullableDecimal(ps, 2, req.startOdometer());
                        setNullableDecimal(ps, 3, req.endOdometer());
                        ps.setInt(4, req.morningRiderCount());
                        ps.setInt(5, req.specializedRiderCount());
                        ps.setInt(6, req.earlyChildhoodRiderCount());
                        ps.setInt(7, req.nonpublicRiderCount());
                        ps.setInt(8, req.socRiderCount());
                        setNullableString(ps, 9, trimToNull(req.driverSignatureName(), 120));
                        ps.setString(10, status);
                        setNullableLong(ps, 11, req.certify() ? actorUserId : null);
                        ps.setInt(12, req.certify() ? 1 : 0);
                        if (retainUntil == null) ps.setNull(13, Types.DATE);
                        else ps.setDate(13, Date.valueOf(retainUntil));
                        ps.setLong(14, existing.get().id());
                        ps.executeUpdate();
                    }
                    return existing.get().id();
                } else {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.transport_count_week_logs (
                                school_year_id, count_window, route_id, log_date, vehicle_category,
                                start_odometer, end_odometer, morning_rider_count, specialized_rider_count,
                                early_childhood_rider_count, nonpublic_rider_count, soc_rider_count,
                                driver_signature_name, status, certified_by_user_id, certified_at, retain_until_date
                            )
                            VALUES (?, N'fall_october', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                                    CASE WHEN ? = 1 THEN SYSUTCDATETIME() ELSE NULL END, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        ps.setLong(1, year.id());
                        ps.setLong(2, req.routeId());
                        ps.setDate(3, Date.valueOf(req.logDate()));
                        ps.setString(4, route.vehicleCategory());
                        setNullableDecimal(ps, 5, req.startOdometer());
                        setNullableDecimal(ps, 6, req.endOdometer());
                        ps.setInt(7, req.morningRiderCount());
                        ps.setInt(8, req.specializedRiderCount());
                        ps.setInt(9, req.earlyChildhoodRiderCount());
                        ps.setInt(10, req.nonpublicRiderCount());
                        ps.setInt(11, req.socRiderCount());
                        setNullableString(ps, 12, trimToNull(req.driverSignatureName(), 120));
                        ps.setString(13, status);
                        setNullableLong(ps, 14, req.certify() ? actorUserId : null);
                        ps.setInt(15, req.certify() ? 1 : 0);
                        if (retainUntil == null) ps.setNull(16, Types.DATE);
                        else ps.setDate(16, Date.valueOf(retainUntil));
                        return readInsertedId(ps);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save SE-4159 Count Week log", e);
        }
    }

    public CountWeekEvaluation evaluateCountWeek(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canViewCompliance()) {
            throw new SecurityException("Not authorized to evaluate SE-4159 Count Week logs.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearInfo year = currentSchoolYear(jdbc);
        List<CountWeekLogEntry> logs = loadCountWeekLogs(jdbc, desk, year.id());
        return compliancePack.evaluateCountWeek(year.startYear(), toCountWeekInputs(logs));
    }

    public Se4094ReconciliationResult reconcileSe4094(DataSource ds, long actorUserId, Long schoolId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canViewCompliance()) {
            throw new SecurityException("Not authorized to inspect SE-4094 reconciliation.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolYearInfo year = currentSchoolYear(jdbc);
        return reconcileSe4094Internal(jdbc, desk, year.id(), schoolId);
    }

    // ---- 7. Zero-Egress Driver Route Safety Roster PDF -------------------------------------------------

    public byte[] renderDriverRosterPdf(DataSource ds, long actorUserId, String districtName, long routeId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDownloadRosterPdf()) {
            throw new SecurityException("Not authorized to generate Driver Route Safety Roster PDFs.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        RouteHeader route = loadRouteHeader(jdbc, routeId)
                .orElseThrow(() -> new IllegalArgumentException("Route not found: " + routeId));
        if (!desk.allowsSchool(route.schoolId())) {
            throw new SecurityException("Not authorized for route " + routeId);
        }

        boolean healthEnabled = access.isHealthModuleEnabled(ds);
        DriverRouteRosterView roster = buildRouteRosterView(jdbc, route, today(), healthEnabled);
        DistrictHeader header = loadDistrictHeader(jdbc, districtName, route.schoolId());

        List<List<String>> rows = new ArrayList<>();
        if (roster.riders().isEmpty()) {
            rows.add(List.of("-", "No active riders assigned", "-", "-", "-"));
        } else {
            for (DriverRiderRow r : roster.riders()) {
                String stopCol = (r.stopSequence() != null ? "#" + r.stopSequence() + " " : "")
                        + (r.scheduledTime() != null ? TIME_FMT.format(r.scheduledTime()) + " " : "")
                        + (r.stopDescription() == null ? "Assigned stop" : r.stopDescription());
                String studentCol = r.studentDisplayName() + " (Gr " + safeStr(r.gradeLevel()) + " - " + safeStr(r.schoolName()) + ")";

                List<String> safetyParts = new ArrayList<>();
                if (r.handToHandRequired()) {
                    safetyParts.add("HAND-TO-HAND");
                }
                for (String flag : r.accommodationFlags()) {
                    safetyParts.add(flag.toUpperCase(Locale.ROOT));
                }
                for (TransportHealthAlertChip ha : r.healthAlerts()) {
                    safetyParts.add(ha.chipLabel() + ": " + ha.actionSummary());
                }
                String safetyCol = safetyParts.isEmpty() ? "Standard" : String.join(" | ", safetyParts);

                String pickupCol;
                if (r.handToHandRequired()) {
                    List<String> names = r.authorizedPickups().stream()
                            .map(c -> c.custodyRestricted()
                                    ? "DO NOT RELEASE: " + c.name()
                                    : c.name() + (c.relationship() != null ? " (" + c.relationship() + ")" : ""))
                            .toList();
                    pickupCol = names.isEmpty() ? "Verify authorized contact at building desk" : String.join("; ", names);
                } else {
                    pickupCol = "-";
                }

                rows.add(List.of(stopCol, studentCol, r.daysLabel(), safetyCol, pickupCol));
            }
        }

        String subtitle = "Route " + route.routeCode() + " (" + route.routeName() + ")"
                + (route.busNumber() != null ? " | Bus #" + route.busNumber() : "")
                + " | Leg: " + route.legType().toUpperCase(Locale.ROOT)
                + " | CONFIDENTIAL FERPA SAFETY RECORD - DO NOT LEAVE UNATTENDED ON VEHICLE";

        TabularReportDocument doc = new TabularReportDocument(
                "Driver Route Safety Roster",
                subtitle,
                clock.instant(),
                header,
                List.of("Stop & Time", "Student & Grade", "Days", "Safety & Accommodations", "Authorized Stop Pickup"),
                rows);
        return pdfRenderer.renderTabularReport(doc);
    }

    // ---- 8. Route-Scoped Multilingual Bus Delay Outreach (FERPA Age-18 Gated) --------------------------

    public DelayAlertResult sendRouteDelayAlert(
            DataSource ds, long actorUserId, String districtName, DelayAlertRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canSendDelayAlerts()) {
            throw new SecurityException("Not authorized to send route Bus Delay alerts.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        RouteHeader route = loadRouteHeader(jdbc, req.routeId())
                .orElseThrow(() -> new IllegalArgumentException("Route not found: " + req.routeId()));
        if (!desk.allowsSchool(route.schoolId())) {
            throw new SecurityException("Not authorized to alert route " + req.routeId());
        }

        LocalDate today = today();
        String busLabel = (route.busNumber() != null && !route.busNumber().isBlank())
                ? route.busNumber() : route.routeCode();
        String preset = req.presetCode() == null ? "delay" : req.presetCode().trim().toLowerCase(Locale.ROOT);
        int minutes = req.delayMinutes() == null || req.delayMinutes() <= 0 ? 15 : req.delayMinutes();
        String altRoute = req.alternateRoute() == null ? "" : req.alternateRoute().trim();
        String customNote = req.customNote() == null ? "" : req.customNote().trim();

        record RiderTarget(long studentId, LocalDate birthDate, long schoolId) {}
        List<RiderTarget> allRiders = jdbc.sql("""
                        SELECT DISTINCT st.id, st.birth_date, st.school_id
                        FROM dbo.student_transport_assignments AS sta
                        JOIN dbo.students AS st ON st.id = sta.student_id
                        WHERE sta.route_id = ?
                          AND sta.active = 1
                          AND sta.effective_from <= ?
                          AND (sta.effective_to IS NULL OR sta.effective_to >= ?)
                        """)
                .params(req.routeId(), Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    return new RiderTarget(rs.getLong("id"), dob != null ? dob.toLocalDate() : null, rs.getLong("school_id"));
                })
                .list();

        boolean isPm = "pm".equalsIgnoreCase(route.legType());
        Set<Long> excludedIds = isPm ? loadExcludedPmStudentIds(jdbc, today) : Set.of();

        record PlannedDelivery(
                long studentId, Long guardianId, String channel, String destination,
                String status, String errorCode, String languageCode, String renderedBody) {}

        List<PlannedDelivery> planned = new ArrayList<>();
        Set<String> usedChannels = new LinkedHashSet<>();
        int targeted = 0, excluded = 0, queued = 0, ferpaSuppressed = 0, optOutSuppressed = 0, skippedNoDest = 0;

        for (RiderTarget rider : allRiders) {
            if (excludedIds.contains(rider.studentId())) {
                excluded++;
                continue;
            }
            targeted++;
            boolean adultStudent = PortalAccessService.isAdultStudent(rider.birthDate(), today);
            List<GuardianContactRow> guardians = loadActiveGuardians(jdbc, rider.studentId());

            for (GuardianContactRow g : guardians) {
                String lang = normalizeLanguageCode(g.preferredLanguage());
                String body = renderDelayMessage(lang, preset, busLabel, minutes, altRoute, customNote);
                Optional<String> phoneOpt = OutreachDestinationNormalizer.normalizePhone(g.preferredPhone());
                Optional<String> emailOpt = OutreachDestinationNormalizer.normalizeEmail(g.email());

                if (adultStudent && !hasActiveFerpaWaiver(jdbc, rider.studentId(), g.guardianId(), today)) {
                    String ch = phoneOpt.isPresent() ? OutreachChannel.SMS.dbValue() : OutreachChannel.EMAIL.dbValue();
                    String dest = phoneOpt.orElseGet(() -> emailOpt.orElse("ferpa-age-18-redacted"));
                    usedChannels.add(ch);
                    planned.add(new PlannedDelivery(
                            rider.studentId(), g.guardianId(), ch, dest,
                            STATUS_SUPPRESSED_FERPA_AGE_18, "ferpa_age_18_consent_required", lang, body));
                    ferpaSuppressed++;
                    continue;
                }

                if (OutreachComplianceGuard.hasMalformedFlags(g.flagsJson())
                        || OutreachComplianceGuard.hasCustodyRestriction(g.flagsJson())
                        || !OutreachComplianceGuard.receivesNotifications(g.flagsJson())) {
                    String ch = phoneOpt.isPresent() ? OutreachChannel.SMS.dbValue() : OutreachChannel.EMAIL.dbValue();
                    String dest = phoneOpt.orElseGet(() -> emailOpt.orElse("contact-restricted"));
                    usedChannels.add(ch);
                    planned.add(new PlannedDelivery(
                            rider.studentId(), g.guardianId(), ch, dest,
                            OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT,
                            OutreachComplianceGuard.CODE_CUSTODY_RESTRICTED, lang, body));
                    optOutSuppressed++;
                    continue;
                }

                if (phoneOpt.isEmpty() && emailOpt.isEmpty()) {
                    skippedNoDest++;
                    continue;
                }

                if (phoneOpt.isPresent()) {
                    String phone = phoneOpt.get();
                    usedChannels.add(OutreachChannel.SMS.dbValue());
                    boolean smsBlocked = g.smsOptedOutAt() != null
                            || isPhoneInSmsOptOutRegistry(jdbc, phone)
                            || OutreachComplianceGuard.hasLinkChannelOptOut(g.flagsJson(), OutreachChannel.SMS);
                    if (smsBlocked) {
                        planned.add(new PlannedDelivery(
                                rider.studentId(), g.guardianId(), OutreachChannel.SMS.dbValue(), phone,
                                OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT,
                                OutreachComplianceGuard.CODE_SUPPRESSED_OPT_OUT, lang, body));
                        optOutSuppressed++;
                    } else {
                        planned.add(new PlannedDelivery(
                                rider.studentId(), g.guardianId(), OutreachChannel.SMS.dbValue(), phone,
                                OutreachComplianceGuard.STATUS_QUEUED, null, lang, body));
                        queued++;
                    }
                }

                if (emailOpt.isPresent()) {
                    String email = emailOpt.get();
                    usedChannels.add(OutreachChannel.EMAIL.dbValue());
                    boolean emailBlocked = OutreachComplianceGuard.hasLinkChannelOptOut(g.flagsJson(), OutreachChannel.EMAIL);
                    if (emailBlocked) {
                        planned.add(new PlannedDelivery(
                                rider.studentId(), g.guardianId(), OutreachChannel.EMAIL.dbValue(), email,
                                OutreachComplianceGuard.STATUS_SUPPRESSED_OPT_OUT,
                                OutreachComplianceGuard.CODE_SUPPRESSED_OPT_OUT, lang, body));
                        optOutSuppressed++;
                    } else {
                        planned.add(new PlannedDelivery(
                                rider.studentId(), g.guardianId(), OutreachChannel.EMAIL.dbValue(), email,
                                OutreachComplianceGuard.STATUS_QUEUED, null, lang, body));
                        queued++;
                    }
                }
            }
        }

        if (usedChannels.isEmpty()) {
            usedChannels.add(OutreachChannel.SMS.dbValue());
        }
        String defaultEnglishBody = renderDelayMessage("en", preset, busLabel, minutes, altRoute, customNote);
        String channelsJson = JSON.writeValueAsString(List.copyOf(usedChannels));
        String audienceJson = JSON.writeValueAsString(Map.of(
                "source", "transportation_route_delay_alert",
                "routeId", route.id(),
                "routeCode", route.routeCode()));
        String priority = req.emergency() ? "emergency" : "routine";
        String title = truncate("Bus Alert: Route " + route.routeCode() + " (Bus " + busLabel + ")", 200);
        String status = queued > 0 ? "scheduled" : "completed";

        long broadcastId;
        try {
            broadcastId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long bId;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.outreach_broadcasts (
                                school_id, title, body_text, channels_json, priority,
                                audience_filter_json, status, created_by_user_id
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        setNullableLong(ps, 1, route.schoolId());
                        ps.setString(2, title);
                        ps.setString(3, defaultEnglishBody);
                        ps.setString(4, channelsJson);
                        ps.setString(5, priority);
                        ps.setString(6, audienceJson);
                        ps.setString(7, status);
                        ps.setLong(8, actorUserId);
                        bId = readInsertedId(ps);
                    }

                    for (PlannedDelivery item : planned) {
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.outreach_deliveries (
                                    broadcast_id, student_id, guardian_id, channel,
                                    destination_e164_or_email, status, error_code,
                                    language_code, rendered_body_text
                                )
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)) {
                            ps.setLong(1, bId);
                            ps.setLong(2, item.studentId());
                            setNullableLong(ps, 3, item.guardianId());
                            ps.setString(4, item.channel());
                            ps.setString(5, item.destination());
                            ps.setString(6, item.status());
                            setNullableString(ps, 7, item.errorCode());
                            ps.setString(8, item.languageCode());
                            ps.setString(9, item.renderedBody());
                            ps.executeUpdate();
                        }
                    }
                    conn.commit();
                    return bId;
                } catch (SQLException | RuntimeException ex) {
                    try {
                        conn.rollback();
                    } catch (SQLException suppressed) {
                        ex.addSuppressed(suppressed);
                    }
                    throw ex;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to queue Bus Delay Outreach alert", e);
        }

        return new DelayAlertResult(
                broadcastId, route.id(), route.routeCode(), targeted, excluded,
                queued, ferpaSuppressed, optOutSuppressed, skippedNoDest);
    }

    // ---- 9. Pre-Trip Route-Scoped Driver Portal View ---------------------------------------------------

    public DriverPortalView loadDriverPortal(DataSource ds, long driverUserId, Long requestedRouteId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, driverUserId);
        if (!desk.moduleEnabled() || !desk.canViewDriverRoster()) {
            throw new SecurityException("Not authorized to open the pre-trip Driver Route Roster.");
        }
        if (requestedRouteId != null && requestedRouteId > 0 && !desk.assignedRouteIds().contains(requestedRouteId)) {
            throw new SecurityException("Driver is not assigned to route " + requestedRouteId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = today();
        List<RouteSummary> assignedRoutes = new ArrayList<>();
        for (Long rId : desk.assignedRouteIds()) {
            loadRouteSummaryById(jdbc, rId).ifPresent(assignedRoutes::add);
        }

        DriverRouteRosterView activeRoster = null;
        if (!assignedRoutes.isEmpty()) {
            long targetRouteId = (requestedRouteId != null && requestedRouteId > 0)
                    ? requestedRouteId
                    : assignedRoutes.getFirst().id();
            RouteHeader header = loadRouteHeader(jdbc, targetRouteId)
                    .orElseThrow(() -> new IllegalArgumentException("Route not found: " + targetRouteId));
            activeRoster = buildRouteRosterView(jdbc, header, today, access.isHealthModuleEnabled(ds));
        }

        return new DriverPortalView(today, assignedRoutes, activeRoster);
    }

    // ---- Internal query helpers ------------------------------------------------------------------------

    private record SchoolYearInfo(long id, String name, int startYear) {}

    private record RouteHeader(
            long id, long schoolYearId, Long schoolId, String routeCode, String routeName,
            String busNumber, String legType, String vehicleCategory, Integer capacity,
            Long driverUserId, String driverDisplayName, String contractorName, boolean active) {}

    private record SyncProfileRow(
            long id, String profileKey, String displayName, String vendorType, String direction, boolean ridersOnly) {}

    private record GuardianContactRow(
            long guardianId, String firstName, String lastName, String email,
            String phoneMobile, String phoneHome, String phoneWork, String preferredPhoneKind,
            String preferredLanguage, Instant smsOptedOutAt, String flagsJson) {

        String preferredPhone() {
            return pickPhone(preferredPhoneKind, phoneMobile, phoneHome, phoneWork);
        }
    }

    private DriverRouteRosterView buildRouteRosterView(
            JdbcClient jdbc, RouteHeader route, LocalDate today, boolean healthEnabled) {
        List<StopSummary> stops = loadStopsForRoute(jdbc, route.id());
        String schoolName = route.schoolId() == null ? "District / Multi-School"
                : jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?").param(route.schoolId())
                        .query(String.class).optional().orElse("School");

        record RawRider(
                long studentId, String sisId, String lastName, String firstName, String gradeLevel,
                String schoolName, Long stopId, Integer stopSeq, String stopDesc, LocalTime stopTime,
                int daysMask, boolean handToHand, String accommJson) {}

        List<RawRider> raw = jdbc.sql("""
                        SELECT sta.student_id, st.sis_id, st.last_name, st.first_name, st.grade_level,
                               sc.name AS school_name, sta.stop_id, ts.stop_sequence, ts.description AS stop_desc,
                               ts.scheduled_time, sta.days_mask,
                               ISNULL(stp.hand_to_hand_required, CAST(0 AS BIT)) AS hand_to_hand_required,
                               ISNULL(stp.accommodation_flags_json, N'[]') AS accommodation_flags_json
                        FROM dbo.student_transport_assignments AS sta
                        JOIN dbo.students AS st ON st.id = sta.student_id
                        JOIN dbo.schools AS sc ON sc.id = st.school_id
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = sta.stop_id
                        LEFT JOIN dbo.student_transport_profiles AS stp
                            ON stp.student_id = sta.student_id AND stp.school_year_id = sta.school_year_id
                        WHERE sta.route_id = ?
                          AND sta.active = 1
                          AND sta.effective_from <= ?
                          AND (sta.effective_to IS NULL OR sta.effective_to >= ?)
                        ORDER BY ISNULL(ts.stop_sequence, 9999), st.last_name, st.first_name
                        """)
                .params(route.id(), Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> {
                    long sId = rs.getLong("stop_id");
                    Long stopId = rs.wasNull() ? null : sId;
                    int sSeq = rs.getInt("stop_sequence");
                    Integer stopSeq = rs.wasNull() ? null : sSeq;
                    Time t = rs.getTime("scheduled_time");
                    return new RawRider(
                            rs.getLong("student_id"), rs.getString("sis_id"),
                            rs.getString("last_name"), rs.getString("first_name"),
                            rs.getString("grade_level"), rs.getString("school_name"),
                            stopId, stopSeq, rs.getString("stop_desc"),
                            t != null ? t.toLocalTime() : null,
                            rs.getInt("days_mask"), rs.getBoolean("hand_to_hand_required"),
                            rs.getString("accommodation_flags_json"));
                })
                .list();

        Set<Long> excludedPm = "pm".equalsIgnoreCase(route.legType()) ? loadExcludedPmStudentIds(jdbc, today) : Set.of();
        List<DriverRiderRow> riders = new ArrayList<>();
        int excludedCount = 0;

        for (RawRider r : raw) {
            String badge = excludedPm.contains(r.studentId()) ? "Not Riding Today" : "Scheduled";
            if (excludedPm.contains(r.studentId())) {
                excludedCount++;
            }
            List<String> flags = parseStringList(r.accommJson());
            List<TransportHealthAlertChip> alerts = healthEnabled
                    ? loadTransportHealthAlerts(jdbc, r.studentId()) : List.of();
            List<AuthorizedPickupContact> pickups = r.handToHand()
                    ? loadAuthorizedPickupContacts(jdbc, r.studentId()) : List.of();

            riders.add(new DriverRiderRow(
                    r.studentId(), r.sisId(), r.lastName() + ", " + r.firstName(),
                    r.gradeLevel(), r.schoolName(), r.stopId(), r.stopSeq(),
                    r.stopDesc(), r.stopTime(), TransportationModels.formatDaysMask(r.daysMask()),
                    r.handToHand(), flags, alerts, pickups, badge));
        }

        RouteSummary routeSummary = new RouteSummary(
                route.id(), route.schoolYearId(), route.schoolId(), schoolName,
                route.routeCode(), route.routeName(), route.busNumber(), route.legType(),
                route.vehicleCategory(), route.capacity(), route.driverUserId(),
                route.driverDisplayName(), route.contractorName(), route.active(), riders.size(), stops);
        return new DriverRouteRosterView(routeSummary, today, riders, riders.size(), excludedCount);
    }

    private List<RouteSummary> listRoutesInternal(
            JdbcClient jdbc, DeskAccess desk, long schoolYearId, Long schoolId, String legType, String vehicleCategory) {
        List<RouteHeader> headers = jdbc.sql("""
                        SELECT id, school_year_id, school_id, route_code, route_name, bus_number,
                               leg_type, vehicle_category, capacity, driver_user_id,
                               driver_display_name, contractor_name, active
                        FROM dbo.transport_routes
                        WHERE school_year_id = ? AND active = 1
                        ORDER BY route_code, leg_type
                        """)
                .param(schoolYearId)
                .query(TransportationService::mapRouteHeader)
                .list();

        List<RouteSummary> out = new ArrayList<>();
        for (RouteHeader h : headers) {
            if (!desk.allowsSchool(h.schoolId())) continue;
            if (schoolId != null && schoolId > 0 && h.schoolId() != null && !schoolId.equals(h.schoolId())) continue;
            if (legType != null && !legType.isBlank() && !legType.equalsIgnoreCase(h.legType())) continue;
            if (vehicleCategory != null && !vehicleCategory.isBlank() && !vehicleCategory.equalsIgnoreCase(h.vehicleCategory())) continue;
            out.add(toRouteSummary(jdbc, h));
        }
        return out;
    }

    private Optional<RouteSummary> loadRouteSummaryById(JdbcClient jdbc, long routeId) {
        return loadRouteHeader(jdbc, routeId).map(h -> toRouteSummary(jdbc, h));
    }

    private RouteSummary toRouteSummary(JdbcClient jdbc, RouteHeader h) {
        String schoolName = h.schoolId() == null ? "District / Multi-School"
                : jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?").param(h.schoolId())
                        .query(String.class).optional().orElse("School");
        int count = jdbc.sql("""
                        SELECT COUNT(DISTINCT student_id)
                        FROM dbo.student_transport_assignments
                        WHERE route_id = ? AND active = 1
                          AND effective_from <= CAST(SYSUTCDATETIME() AS DATE)
                          AND (effective_to IS NULL OR effective_to >= CAST(SYSUTCDATETIME() AS DATE))
                        """)
                .param(h.id()).query(Integer.class).single();
        List<StopSummary> stops = loadStopsForRoute(jdbc, h.id());
        return new RouteSummary(
                h.id(), h.schoolYearId(), h.schoolId(), schoolName,
                h.routeCode(), h.routeName(), h.busNumber(), h.legType(),
                h.vehicleCategory(), h.capacity(), h.driverUserId(),
                h.driverDisplayName(), h.contractorName(), h.active(), count, stops);
    }

    private List<StopSummary> loadStopsForRoute(JdbcClient jdbc, long routeId) {
        return jdbc.sql("""
                        SELECT id, route_id, stop_code, stop_sequence, description, street_address,
                               scheduled_time, is_curb_to_curb, active
                        FROM dbo.transport_stops
                        WHERE route_id = ? AND active = 1
                        ORDER BY stop_sequence, id
                        """)
                .param(routeId)
                .query((rs, n) -> {
                    Time t = rs.getTime("scheduled_time");
                    return new StopSummary(
                            rs.getLong("id"), rs.getLong("route_id"), rs.getString("stop_code"),
                            rs.getInt("stop_sequence"), rs.getString("description"),
                            rs.getString("street_address"), t != null ? t.toLocalTime() : null,
                            rs.getBoolean("is_curb_to_curb"), rs.getBoolean("active"));
                })
                .list();
    }

    private Optional<StudentTransportProfile> loadStudentProfile(JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT id, student_id, school_year_id, eligibility_status, default_am_mode, default_pm_mode,
                               carline_tag_code, hand_to_hand_required, accommodation_flags_json, manual_lock, notes
                        FROM dbo.student_transport_profiles
                        WHERE student_id = ? AND school_year_id = ?
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> new StudentTransportProfile(
                        rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_year_id"),
                        rs.getString("eligibility_status"), rs.getString("default_am_mode"),
                        rs.getString("default_pm_mode"), rs.getString("carline_tag_code"),
                        rs.getBoolean("hand_to_hand_required"),
                        parseStringList(rs.getString("accommodation_flags_json")),
                        rs.getBoolean("manual_lock"), rs.getString("notes")))
                .optional();
    }

    private List<StudentAssignment> loadStudentAssignments(JdbcClient jdbc, long studentId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT sta.id, sta.student_id, sta.school_year_id, sta.leg_type,
                               sta.route_id, tr.route_code, tr.route_name, tr.bus_number, tr.vehicle_category,
                               sta.stop_id, ts.stop_code, ts.stop_sequence, ts.description AS stop_desc,
                               ts.scheduled_time, sta.days_mask, sta.effective_from, sta.effective_to,
                               sta.source, sta.manual_lock, sta.active
                        FROM dbo.student_transport_assignments AS sta
                        JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = sta.stop_id
                        WHERE sta.student_id = ? AND sta.school_year_id = ?
                        ORDER BY sta.active DESC, sta.leg_type, sta.effective_from DESC, sta.id DESC
                        """)
                .params(studentId, schoolYearId)
                .query((rs, n) -> {
                    long sId = rs.getLong("stop_id");
                    Long stopId = rs.wasNull() ? null : sId;
                    int sSeq = rs.getInt("stop_sequence");
                    Integer stopSeq = rs.wasNull() ? null : sSeq;
                    Time t = rs.getTime("scheduled_time");
                    Date effTo = rs.getDate("effective_to");
                    int mask = rs.getInt("days_mask");
                    return new StudentAssignment(
                            rs.getLong("id"), rs.getLong("student_id"), rs.getLong("school_year_id"),
                            rs.getString("leg_type"), rs.getLong("route_id"), rs.getString("route_code"),
                            rs.getString("route_name"), rs.getString("bus_number"), rs.getString("vehicle_category"),
                            stopId, rs.getString("stop_code"), stopSeq, rs.getString("stop_desc"),
                            t != null ? t.toLocalTime() : null, mask, TransportationModels.formatDaysMask(mask),
                            rs.getDate("effective_from").toLocalDate(), effTo != null ? effTo.toLocalDate() : null,
                            rs.getString("source"), rs.getBoolean("manual_lock"), rs.getBoolean("active"));
                })
                .list();
    }

    private List<AuthorizedPickupContact> loadAuthorizedPickupContacts(JdbcClient jdbc, long studentId) {
        List<AuthorizedPickupContact> out = new ArrayList<>();
        jdbc.sql("""
                        SELECT g.first_name, g.last_name, sg.relationship, sg.flags_json,
                               g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ? AND sg.ended_at IS NULL
                        ORDER BY ISNULL(sg.emergency_priority, 99), sg.id
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    String flagsJson = rs.getString("flags_json");
                    boolean restricted = OutreachComplianceGuard.hasMalformedFlags(flagsJson)
                            || OutreachComplianceGuard.hasCustodyRestriction(flagsJson);
                    String name = formatName(rs.getString("first_name"), rs.getString("last_name"));
                    String phone = pickPhone(
                            rs.getString("preferred_phone_kind"),
                            rs.getString("phone_mobile"), rs.getString("phone_home"), rs.getString("phone_work"));
                    out.add(new AuthorizedPickupContact(
                            name, rs.getString("relationship"), phone, restricted, "guardian"));
                    return null;
                })
                .list();

        jdbc.sql("""
                        SELECT first_name, last_name, relationship, phone_primary
                        FROM dbo.emergency_contacts
                        WHERE student_id = ? AND can_pick_up = 1
                        ORDER BY priority ASC, id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    out.add(new AuthorizedPickupContact(
                            formatName(rs.getString("first_name"), rs.getString("last_name")),
                            rs.getString("relationship"), rs.getString("phone_primary"), false, "emergency_contact"));
                    return null;
                })
                .list();
        return out;
    }

    private List<TransportHealthAlertChip> loadTransportHealthAlerts(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT id, alert_category, severity, chip_label, action_summary, rescue_med_location
                        FROM dbo.health_alerts
                        WHERE student_id = ? AND active = 1 AND applies_to_transportation = 1
                        ORDER BY CASE severity WHEN N'life_threatening' THEN 1 WHEN N'high' THEN 2 ELSE 3 END, id
                        """)
                .param(studentId)
                .query((rs, n) -> new TransportHealthAlertChip(
                        rs.getLong("id"), rs.getString("alert_category"), rs.getString("severity"),
                        rs.getString("chip_label"), rs.getString("action_summary"),
                        rs.getString("rescue_med_location")))
                .list();
    }

    private List<ChangeRequestSummary> loadChangeRequests(
            JdbcClient jdbc, DeskAccess desk, long schoolYearId, Long schoolId) {
        List<ChangeRequestSummary> all = jdbc.sql("""
                        SELECT cr.id, cr.student_id, st.sis_id, st.last_name, st.first_name,
                               cr.school_id, sc.name AS school_name, cr.request_type, cr.source,
                               cr.status, cr.payload_json, cr.resolution_note, cr.created_at
                        FROM dbo.transport_change_requests AS cr
                        JOIN dbo.students AS st ON st.id = cr.student_id
                        JOIN dbo.schools AS sc ON sc.id = cr.school_id
                        WHERE cr.school_year_id = ?
                        ORDER BY CASE cr.status WHEN N'pending' THEN 1 WHEN N'in_routing' THEN 2 ELSE 3 END,
                                 cr.created_at DESC
                        """)
                .param(schoolYearId)
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new ChangeRequestSummary(
                            rs.getLong("id"), rs.getLong("student_id"), rs.getString("sis_id"),
                            rs.getString("last_name") + ", " + rs.getString("first_name"),
                            rs.getLong("school_id"), rs.getString("school_name"),
                            rs.getString("request_type"), rs.getString("source"),
                            rs.getString("status"), rs.getString("payload_json"),
                            rs.getString("resolution_note"), ts != null ? ts.toInstant() : Instant.now());
                })
                .list();
        return all.stream()
                .filter(c -> desk.allowsSchool(c.schoolId()))
                .filter(c -> schoolId == null || schoolId <= 0 || schoolId.equals(c.schoolId()))
                .toList();
    }

    private List<SyncProfileSummary> loadSyncProfiles(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id, profile_key, display_name, vendor_type, direction, active
                        FROM dbo.transport_sync_profiles
                        WHERE active = 1
                        ORDER BY id
                        """)
                .query((rs, n) -> new SyncProfileSummary(
                        rs.getLong("id"), rs.getString("profile_key"), rs.getString("display_name"),
                        rs.getString("vendor_type"), rs.getString("direction"), rs.getBoolean("active")))
                .list();
    }

    private List<SyncBatchSummary> loadRecentBatches(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (20) b.id, b.sync_profile_id, p.profile_key, b.direction, b.status,
                               b.file_name, b.sha256_hex, b.row_count, b.inserted_count, b.updated_count,
                               b.skipped_locked_count, b.unmatched_count, b.deactivated_count,
                               b.created_at, b.committed_at
                        FROM dbo.transport_sync_batches AS b
                        JOIN dbo.transport_sync_profiles AS p ON p.id = b.sync_profile_id
                        ORDER BY b.created_at DESC, b.id DESC
                        """)
                .query((rs, n) -> {
                    Timestamp ct = rs.getTimestamp("created_at");
                    Timestamp cmt = rs.getTimestamp("committed_at");
                    return new SyncBatchSummary(
                            rs.getLong("id"), rs.getLong("sync_profile_id"), rs.getString("profile_key"),
                            rs.getString("direction"), rs.getString("status"), rs.getString("file_name"),
                            rs.getString("sha256_hex"), rs.getInt("row_count"), rs.getInt("inserted_count"),
                            rs.getInt("updated_count"), rs.getInt("skipped_locked_count"),
                            rs.getInt("unmatched_count"), rs.getInt("deactivated_count"),
                            ct != null ? ct.toInstant() : Instant.now(),
                            cmt != null ? cmt.toInstant() : null);
                })
                .list();
    }

    private List<CountWeekLogEntry> loadCountWeekLogs(JdbcClient jdbc, DeskAccess desk, long schoolYearId) {
        record RowWithSchool(Long schoolId, CountWeekLogEntry entry) {}
        List<RowWithSchool> all = jdbc.sql("""
                        SELECT l.id, l.route_id, tr.school_id, tr.route_code, tr.route_name, tr.bus_number,
                               l.vehicle_category, l.log_date, l.start_odometer, l.end_odometer,
                               l.morning_rider_count, l.specialized_rider_count,
                               l.early_childhood_rider_count, l.nonpublic_rider_count, l.soc_rider_count,
                               l.driver_signature_name, l.status, l.retain_until_date
                        FROM dbo.transport_count_week_logs AS l
                        JOIN dbo.transport_routes AS tr ON tr.id = l.route_id
                        WHERE l.school_year_id = ?
                        ORDER BY tr.route_code, l.log_date
                        """)
                .param(schoolYearId)
                .query((rs, n) -> {
                    long sId = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : sId;
                    Date ret = rs.getDate("retain_until_date");
                    return new RowWithSchool(schoolId, new CountWeekLogEntry(
                            rs.getLong("id"), rs.getLong("route_id"), rs.getString("route_code"),
                            rs.getString("route_name"), rs.getString("bus_number"), rs.getString("vehicle_category"),
                            rs.getDate("log_date").toLocalDate(), rs.getBigDecimal("start_odometer"),
                            rs.getBigDecimal("end_odometer"), rs.getInt("morning_rider_count"),
                            rs.getInt("specialized_rider_count"), rs.getInt("early_childhood_rider_count"),
                            rs.getInt("nonpublic_rider_count"), rs.getInt("soc_rider_count"),
                            rs.getString("driver_signature_name"), rs.getString("status"),
                            ret != null ? ret.toLocalDate() : null));
                })
                .list();
        return all.stream()
                .filter(r -> desk.allowsSchool(r.schoolId()))
                .map(RowWithSchool::entry)
                .toList();
    }

    private static List<CountWeekLogInput> toCountWeekInputs(List<CountWeekLogEntry> logs) {
        return logs.stream()
                .map(l -> new CountWeekLogInput(
                        l.routeId(), l.routeCode(), l.routeName(), l.busNumber(), "am",
                        l.vehicleCategory(), l.logDate(), l.startOdometer(), l.endOdometer(),
                        l.morningRiderCount(), l.specializedRiderCount(), l.earlyChildhoodRiderCount(),
                        l.nonpublicRiderCount(), l.socRiderCount(),
                        "certified".equalsIgnoreCase(l.status()), l.retainUntilDate()))
                .toList();
    }

    private Se4094ReconciliationResult reconcileSe4094Internal(
            JdbcClient jdbc, DeskAccess desk, long schoolYearId, Long schoolId) {
        List<Se4094StudentRecord> records = jdbc.sql("""
                        SELECT st.id, st.sis_id, st.last_name, st.first_name, st.grade_level, e.school_id,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.support_plans sp
                                   WHERE sp.student_id = st.id AND sp.plan_type = N'iep'
                                     AND sp.status = N'active' AND sp.specialized_transportation_required = 1
                               ) THEN 1 ELSE 0 END AS has_iep,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.student_transport_assignments sta
                                   JOIN dbo.transport_routes tr ON tr.id = sta.route_id AND tr.active = 1
                                   WHERE sta.student_id = st.id AND sta.school_year_id = ?
                                     AND sta.active = 1 AND tr.vehicle_category = N'specialized_se'
                               ) THEN 1 ELSE 0 END AS has_spec_route,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.student_transport_assignments sta
                                   JOIN dbo.transport_routes tr ON tr.id = sta.route_id AND tr.active = 1
                                   WHERE sta.student_id = st.id AND sta.school_year_id = ?
                                     AND sta.active = 1 AND tr.vehicle_category = N'van_alternate'
                               ) THEN 1 ELSE 0 END AS has_alt
                        FROM dbo.students AS st
                        JOIN dbo.enrollments AS e ON e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                        WHERE e.school_year_id = ?
                        ORDER BY st.last_name, st.first_name
                        """)
                .params(schoolYearId, schoolYearId, schoolYearId)
                .query((rs, n) -> new Se4094StudentRecord(
                        rs.getLong("id"), rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"), rs.getLong("school_id"),
                        rs.getInt("has_iep") == 1, rs.getInt("has_spec_route") == 1, rs.getInt("has_alt") == 1))
                .list()
                .stream()
                .filter(r -> desk.allowsSchool(r.schoolId()))
                .filter(r -> schoolId == null || schoolId <= 0 || schoolId.equals(r.schoolId()))
                .toList();
        return compliancePack.reconcileSpecializedRoutes(records);
    }

    private List<VendorExportRow> loadVendorExportRows(
            JdbcClient jdbc, DeskAccess desk, long schoolYearId, Long schoolId, boolean healthEnabled, boolean ridersOnly) {
        record BaseStudent(
                long id, String sisId, String stateStudentId, String lastName, String firstName,
                String middleName, long schoolId, String schoolCode, String gradeLevel, LocalDate birthDate,
                String street1, String street2, String city, String stateCode, String postalCode,
                String addressConfidentialityMode,
                boolean hasTransportProfile, String eligibility, String defaultAmMode, String defaultPmMode,
                boolean hasActiveAssignment, String accommJson, boolean iepSpec,
                String altAmLine1, String altAmCity, String altAmZip, int altAmDaysMask,
                String altPmLine1, String altPmCity, String altPmZip, int altPmDaysMask,
                String altCaregiverName, String altCaregiverPhone) {}

        boolean hasAltCols = hasAltAddressColumns(jdbc);
        boolean hasConfModeCol = hasHouseholdConfidentialityColumn(jdbc);
        String hhConfSelect = hasConfModeCol
                ? "h.address_confidentiality_mode"
                : "CAST(N'standard' AS NVARCHAR(24)) AS address_confidentiality_mode";
        String sql = hasAltCols
                ? """
                        SELECT st.id, st.sis_id, COALESCE(st.state_student_id, st.uic) AS state_id,
                               st.last_name, st.first_name, st.middle_name, e.school_id,
                               sc.state_school_code, st.grade_level, st.birth_date,
                               hh.street_line_1, hh.street_line_2, hh.city, hh.state_code, hh.postal_code,
                               hh.address_confidentiality_mode,
                               CASE WHEN stp.id IS NOT NULL THEN 1 ELSE 0 END AS has_stp,
                               ISNULL(stp.eligibility_status, N'eligible') AS eligibility_status,
                               ISNULL(stp.default_am_mode, N'carline') AS default_am_mode,
                               ISNULL(stp.default_pm_mode, N'carline') AS default_pm_mode,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.student_transport_assignments AS sta
                                   WHERE sta.student_id = st.id AND sta.school_year_id = ? AND sta.active = 1
                               ) THEN 1 ELSE 0 END AS has_active_assign,
                               ISNULL(stp.accommodation_flags_json, N'[]') AS accommodation_flags_json,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.support_plans sp
                                   WHERE sp.student_id = st.id AND sp.plan_type = N'iep'
                                     AND sp.status = N'active' AND sp.specialized_transportation_required = 1
                               ) THEN 1 ELSE 0 END AS iep_spec,
                               stp.alt_am_address_line1, stp.alt_am_city, stp.alt_am_postal_code,
                               ISNULL(stp.alt_am_days_mask, 0) AS alt_am_days_mask,
                               stp.alt_pm_address_line1, stp.alt_pm_city, stp.alt_pm_postal_code,
                               ISNULL(stp.alt_pm_days_mask, 0) AS alt_pm_days_mask,
                               stp.alt_caregiver_name, stp.alt_caregiver_phone
                        FROM dbo.students AS st
                        JOIN dbo.enrollments AS e ON e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                        JOIN dbo.schools AS sc ON sc.id = e.school_id
                        LEFT JOIN dbo.student_transport_profiles AS stp
                            ON stp.student_id = st.id AND stp.school_year_id = ?
                        OUTER APPLY (
                            SELECT TOP (1) h.street_line_1, h.street_line_2, h.city, h.state_code, h.postal_code,
                                   %s
                            FROM dbo.household_members AS hm
                            JOIN dbo.households AS h ON h.id = hm.household_id
                            WHERE hm.student_id = st.id
                            ORDER BY hm.id ASC
                        ) AS hh
                        WHERE e.school_year_id = ?
                        ORDER BY st.last_name, st.first_name, st.id
                        """.formatted(hhConfSelect)
                : """
                        SELECT st.id, st.sis_id, COALESCE(st.state_student_id, st.uic) AS state_id,
                               st.last_name, st.first_name, st.middle_name, e.school_id,
                               sc.state_school_code, st.grade_level, st.birth_date,
                               hh.street_line_1, hh.street_line_2, hh.city, hh.state_code, hh.postal_code,
                               hh.address_confidentiality_mode,
                               CASE WHEN stp.id IS NOT NULL THEN 1 ELSE 0 END AS has_stp,
                               ISNULL(stp.eligibility_status, N'eligible') AS eligibility_status,
                               ISNULL(stp.default_am_mode, N'carline') AS default_am_mode,
                               ISNULL(stp.default_pm_mode, N'carline') AS default_pm_mode,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.student_transport_assignments AS sta
                                   WHERE sta.student_id = st.id AND sta.school_year_id = ? AND sta.active = 1
                               ) THEN 1 ELSE 0 END AS has_active_assign,
                               ISNULL(stp.accommodation_flags_json, N'[]') AS accommodation_flags_json,
                               CASE WHEN EXISTS (
                                   SELECT 1 FROM dbo.support_plans sp
                                   WHERE sp.student_id = st.id AND sp.plan_type = N'iep'
                                     AND sp.status = N'active' AND sp.specialized_transportation_required = 1
                               ) THEN 1 ELSE 0 END AS iep_spec
                        FROM dbo.students AS st
                        JOIN dbo.enrollments AS e ON e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                        JOIN dbo.schools AS sc ON sc.id = e.school_id
                        LEFT JOIN dbo.student_transport_profiles AS stp
                            ON stp.student_id = st.id AND stp.school_year_id = ?
                        OUTER APPLY (
                            SELECT TOP (1) h.street_line_1, h.street_line_2, h.city, h.state_code, h.postal_code,
                                   %s
                            FROM dbo.household_members AS hm
                            JOIN dbo.households AS h ON h.id = hm.household_id
                            WHERE hm.student_id = st.id
                            ORDER BY hm.id ASC
                        ) AS hh
                        WHERE e.school_year_id = ?
                        ORDER BY st.last_name, st.first_name, st.id
                        """.formatted(hhConfSelect);

        List<BaseStudent> students = jdbc.sql(sql)
                .params(schoolYearId, schoolYearId, schoolYearId)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    return new BaseStudent(
                            rs.getLong("id"), rs.getString("sis_id"), rs.getString("state_id"),
                            rs.getString("last_name"), rs.getString("first_name"), rs.getString("middle_name"),
                            rs.getLong("school_id"), rs.getString("state_school_code"),
                            rs.getString("grade_level"), dob != null ? dob.toLocalDate() : null,
                            rs.getString("street_line_1"), rs.getString("street_line_2"),
                            rs.getString("city"), rs.getString("state_code"), rs.getString("postal_code"),
                            rs.getString("address_confidentiality_mode"),
                            rs.getInt("has_stp") == 1,
                            rs.getString("eligibility_status"),
                            rs.getString("default_am_mode"),
                            rs.getString("default_pm_mode"),
                            rs.getInt("has_active_assign") == 1,
                            rs.getString("accommodation_flags_json"),
                            rs.getInt("iep_spec") == 1,
                            hasAltCols ? safeStr(rs.getString("alt_am_address_line1")) : "",
                            hasAltCols ? safeStr(rs.getString("alt_am_city")) : "",
                            hasAltCols ? safeStr(rs.getString("alt_am_postal_code")) : "",
                            hasAltCols ? rs.getInt("alt_am_days_mask") : 0,
                            hasAltCols ? safeStr(rs.getString("alt_pm_address_line1")) : "",
                            hasAltCols ? safeStr(rs.getString("alt_pm_city")) : "",
                            hasAltCols ? safeStr(rs.getString("alt_pm_postal_code")) : "",
                            hasAltCols ? rs.getInt("alt_pm_days_mask") : 0,
                            hasAltCols ? safeStr(rs.getString("alt_caregiver_name")) : "",
                            hasAltCols ? safeStr(rs.getString("alt_caregiver_phone")) : "");
                })
                .list();

        List<VendorExportRow> out = new ArrayList<>();
        for (BaseStudent s : students) {
            if (!desk.allowsSchool(s.schoolId())) continue;
            if (schoolId != null && schoolId > 0 && !schoolId.equals(s.schoolId())) continue;

            boolean hasConf = confidential.hasActiveConfidentialArrangement(jdbc, s.id(), schoolYearId);
            if (ridersOnly) {
                boolean hasEligibleBusProfile = s.hasTransportProfile()
                        && ("eligible".equalsIgnoreCase(s.eligibility())
                                || "iep_mandated".equalsIgnoreCase(s.eligibility())
                                || "cte_shuttle".equalsIgnoreCase(s.eligibility()))
                        && ("bus".equalsIgnoreCase(s.defaultAmMode()) || "bus".equalsIgnoreCase(s.defaultPmMode()));
                boolean isRider = s.hasActiveAssignment() || hasConf || s.iepSpec() || hasEligibleBusProfile;
                if (!isRider) {
                    continue;
                }
            }

            List<GuardianContactRow> safeGuardians = loadActiveGuardians(jdbc, s.id()).stream()
                    .filter(g -> !OutreachComplianceGuard.hasMalformedFlags(g.flagsJson())
                            && !OutreachComplianceGuard.hasCustodyRestriction(g.flagsJson()))
                    .toList();
            String g1Name = safeGuardians.size() >= 1 ? formatName(safeGuardians.get(0).firstName(), safeGuardians.get(0).lastName()) : "";
            String g1Phone = safeGuardians.size() >= 1 ? safeStr(safeGuardians.get(0).preferredPhone()) : "";
            String g1Email = safeGuardians.size() >= 1 ? safeStr(safeGuardians.get(0).email()) : "";
            String g2Name = safeGuardians.size() >= 2 ? formatName(safeGuardians.get(1).firstName(), safeGuardians.get(1).lastName()) : "";
            String g2Phone = safeGuardians.size() >= 2 ? safeStr(safeGuardians.get(1).preferredPhone()) : "";
            String g2Email = safeGuardians.size() >= 2 ? safeStr(safeGuardians.get(1).email()) : "";

            List<String> flags = parseStringList(s.accommJson());
            boolean curbToCurb = flags.stream().anyMatch(f -> "curb_to_curb".equalsIgnoreCase(f));
            SafeAddress safeAddr = HouseholdAddressPolicy.resolveHouseholdAddress(
                    s.addressConfidentialityMode(),
                    s.street1(), s.street2(), s.city(), s.stateCode(), s.postalCode(),
                    hasConf);
            String effectiveEligibility = hasConf ? "eligible" : s.eligibility();
            List<String> healthCats = healthEnabled
                    ? loadTransportHealthAlerts(jdbc, s.id()).stream().map(TransportHealthAlertChip::category).toList()
                    : List.of();

            out.add(new VendorExportRow(
                    s.id(), s.sisId(), s.stateStudentId(), s.lastName(), s.firstName(), s.middleName(),
                    s.schoolCode(), s.gradeLevel(), s.birthDate(),
                    safeAddr.streetLine1(), safeAddr.streetLine2(), safeAddr.city(), safeAddr.stateCode(), safeAddr.postalCode(),
                    g1Name, g1Phone, g2Name, g2Phone,
                    effectiveEligibility, s.iepSpec(), curbToCurb, flags, healthCats,
                    g1Email, g2Email,
                    s.altAmLine1(), s.altAmCity(), s.altAmZip(), s.altAmDaysMask(),
                    s.altPmLine1(), s.altPmCity(), s.altPmZip(), s.altPmDaysMask(),
                    s.altCaregiverName(), s.altCaregiverPhone()));
        }
        return out;
    }

    private static boolean hasHouseholdConfidentialityColumn(JdbcClient jdbc) {
        Integer present = jdbc.sql("""
                        SELECT CASE
                            WHEN COL_LENGTH(N'dbo.households', N'address_confidentiality_mode') IS NOT NULL
                            THEN 1 ELSE 0
                        END
                        """)
                .query(Integer.class)
                .optional()
                .orElse(0);
        return present != null && present == 1;
    }

    private static boolean hasAltAddressColumns(JdbcClient jdbc) {
        Integer present = jdbc.sql("""
                        SELECT CASE
                            WHEN COL_LENGTH(N'dbo.student_transport_profiles', N'alt_am_address_line1') IS NOT NULL
                            THEN 1 ELSE 0
                        END
                        """)
                .query(Integer.class)
                .optional()
                .orElse(0);
        return present != null && present == 1;
    }

    private Set<Long> loadExcludedPmStudentIds(JdbcClient jdbc, LocalDate today) {
        Date d = Date.valueOf(today);
        Set<Long> excluded = new LinkedHashSet<>();
        excluded.addAll(jdbc.sql("""
                        SELECT sio.student_id
                        FROM dbo.student_sign_in_out_logs AS sio
                        WHERE sio.log_date = ? AND sio.direction = N'early_dismissal'
                          AND NOT EXISTS (
                              SELECT 1 FROM dbo.student_sign_in_out_logs AS ret
                              WHERE ret.student_id = sio.student_id
                                AND ret.log_date = sio.log_date
                                AND ret.direction = N'late_arrival'
                                AND ret.recorded_at > sio.recorded_at
                          )
                        """).param(d).query(Long.class).list());
        excluded.addAll(jdbc.sql("""
                        SELECT student_id FROM dbo.health_clinic_visits
                        WHERE visit_date = ? AND status IN (N'sent_home', N'ems_transport')
                        """).param(d).query(Long.class).list());
        excluded.addAll(jdbc.sql("""
                        SELECT student_id FROM dbo.daily_attendances
                        WHERE attendance_date = ? AND daily_status IN (N'absent_excused', N'absent_unexcused')
                        """).param(d).query(Long.class).list());
        excluded.addAll(jdbc.sql("""
                        SELECT student_id FROM dbo.transport_daily_dismissal_exceptions
                        WHERE exception_date = ? AND status = N'approved' AND target_mode <> N'bus'
                        """).param(d).query(Long.class).list());
        return excluded;
    }

    private static String renderDelayMessage(
            String lang, String preset, String busLabel, int minutes, String alternateRoute, String customNote) {
        String base = switch (lang) {
            case "es" -> switch (preset) {
                case "canceled" -> "El autobus " + busLabel + " fue cancelado hoy"
                        + (alternateRoute.isEmpty() ? "." : " — los estudiantes viajaran en " + alternateRoute + ".");
                case "detour" -> "El autobus " + busLabel + " tiene un desvio por clima o trafico.";
                default -> "El autobus " + busLabel + " lleva aproximadamente " + minutes + " minutos de retraso.";
            };
            case "ar" -> switch (preset) {
                case "canceled" -> "\u062a\u0645 \u0625\u0644\u063a\u0627\u0621 \u0627\u0644\u062d\u0627\u0641\u0644\u0629 " + busLabel + " \u0627\u0644\u064a\u0648\u0645"
                        + (alternateRoute.isEmpty() ? "." : " - " + alternateRoute);
                case "detour" -> "\u0627\u0644\u062d\u0627\u0641\u0644\u0629 " + busLabel + " \u062a\u0648\u0627\u062c\u0647 \u062a\u062d\u0648\u064a\u0644\u0629 \u0637\u0631\u064a\u0642.";
                default -> "\u0627\u0644\u062d\u0627\u0641\u0644\u0629 " + busLabel + " \u0645\u062a\u0623\u062e\u0631\u0629 \u062d\u0648\u0627\u0644\u064a " + minutes + " \u062f\u0642\u064a\u0642\u0629.";
            };
            case "bn" -> switch (preset) {
                case "canceled" -> "\u09ac\u09be\u09b8 " + busLabel + " \u0986\u099c \u09ac\u09be\u09a4\u09bf\u09b2 \u0995\u09b0\u09be \u09b9\u09df\u09c7\u099b\u09c7"
                        + (alternateRoute.isEmpty() ? "." : " - " + alternateRoute);
                case "detour" -> "\u09ac\u09be\u09b8 " + busLabel + " \u09ac\u09bf\u0995\u09b2\u09cd\u09aa \u09aa\u09a5\u09c7 \u099a\u09b2\u099b\u09c7\u0964";
                default -> "\u09ac\u09be\u09b8 " + busLabel + " \u09aa\u09cd\u09b0\u09be\u09df " + minutes + " \u09ae\u09bf\u09a8\u09bf\u099f \u09a6\u09c7\u09b0\u09bf\u09a4\u09c7 \u099a\u09b2\u099b\u09c7\u0964";
            };
            default -> switch (preset) {
                case "canceled" -> "Bus " + busLabel + " is canceled today"
                        + (alternateRoute.isEmpty() ? "." : " — riders combined with " + alternateRoute + ".");
                case "detour" -> "Bus " + busLabel + " is experiencing a weather or road detour.";
                default -> "Bus " + busLabel + " is running approximately " + minutes + " minutes late.";
            };
        };
        return customNote.isEmpty() ? base : base + " " + customNote;
    }

    private static String normalizeLanguageCode(String raw) {
        if (raw == null || raw.isBlank()) return "en";
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.equals("es") || clean.startsWith("es-") || clean.startsWith("es_") || clean.contains("spanish")) return "es";
        if (clean.equals("ar") || clean.startsWith("ar-") || clean.startsWith("ar_") || clean.contains("arab")) return "ar";
        if (clean.equals("bn") || clean.startsWith("bn-") || clean.startsWith("bn_") || clean.contains("bengali") || clean.contains("bangla")) return "bn";
        return "en";
    }

    private static List<GuardianContactRow> loadActiveGuardians(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT sg.guardian_id, g.first_name, g.last_name, g.email,
                               g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind,
                               g.preferred_language, g.sms_opted_out_at, sg.flags_json
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id = ? AND sg.ended_at IS NULL
                        ORDER BY ISNULL(sg.emergency_priority, 99), sg.id
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Timestamp opt = rs.getTimestamp("sms_opted_out_at");
                    return new GuardianContactRow(
                            rs.getLong("guardian_id"), rs.getString("first_name"), rs.getString("last_name"),
                            rs.getString("email"), rs.getString("phone_mobile"), rs.getString("phone_home"),
                            rs.getString("phone_work"), rs.getString("preferred_phone_kind"),
                            rs.getString("preferred_language"), opt != null ? opt.toInstant() : null,
                            rs.getString("flags_json"));
                })
                .list();
    }

    private static boolean hasActiveFerpaWaiver(JdbcClient jdbc, long studentId, long guardianId, LocalDate today) {
        Date d = Date.valueOf(today);
        Integer count = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.student_ferpa_waivers
                        WHERE student_id = ? AND guardian_id = ?
                          AND revoked_at IS NULL AND effective_on <= ?
                          AND (expires_on IS NULL OR expires_on >= ?)
                        """).params(studentId, guardianId, d, d).query(Integer.class).single();
        return count != null && count > 0;
    }

    private static boolean isPhoneInSmsOptOutRegistry(JdbcClient jdbc, String phoneE164) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.sms_opt_outs WHERE phone_e164 = ? AND opted_out = 1")
                .param(phoneE164).query(Integer.class).single();
        return count != null && count > 0;
    }

    private static boolean hasActiveIepSpecializedTransport(JdbcClient jdbc, long studentId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.support_plans
                        WHERE student_id = ? AND plan_type = N'iep'
                          AND status = N'active' AND specialized_transportation_required = 1
                        """).param(studentId).query(Integer.class).single();
        return count != null && count > 0;
    }

    private static Optional<RouteHeader> loadRouteHeader(JdbcClient jdbc, long routeId) {
        return jdbc.sql("""
                        SELECT id, school_year_id, school_id, route_code, route_name, bus_number,
                               leg_type, vehicle_category, capacity, driver_user_id,
                               driver_display_name, contractor_name, active
                        FROM dbo.transport_routes
                        WHERE id = ?
                        """)
                .param(routeId)
                .query(TransportationService::mapRouteHeader)
                .optional();
    }

    private static RouteHeader mapRouteHeader(ResultSet rs, int rowNum) throws SQLException {
        long sc = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : sc;
        int cap = rs.getInt("capacity");
        Integer capacity = rs.wasNull() ? null : cap;
        long drv = rs.getLong("driver_user_id");
        Long driverUserId = rs.wasNull() ? null : drv;
        return new RouteHeader(
                rs.getLong("id"), rs.getLong("school_year_id"), schoolId,
                rs.getString("route_code"), rs.getString("route_name"), rs.getString("bus_number"),
                rs.getString("leg_type"), rs.getString("vehicle_category"), capacity,
                driverUserId, rs.getString("driver_display_name"), rs.getString("contractor_name"),
                rs.getBoolean("active"));
    }

    private static Optional<SyncProfileRow> loadSyncProfileByKey(JdbcClient jdbc, String key) {
        if (key == null || key.isBlank()) return Optional.empty();
        String trimmed = key.trim();
        boolean hasRidersOnly = jdbc.sql(
                        "SELECT CASE WHEN COL_LENGTH(N'dbo.transport_sync_profiles', N'riders_only') IS NOT NULL THEN 1 ELSE 0 END")
                .query(Integer.class)
                .optional()
                .orElse(0) == 1;
        String ridersExpr = hasRidersOnly ? "riders_only" : "CAST(1 AS BIT) AS riders_only";
        return jdbc.sql("""
                        SELECT id, profile_key, display_name, vendor_type, direction, %s
                        FROM dbo.transport_sync_profiles
                        WHERE profile_key = ? OR vendor_type = ?
                        ORDER BY CASE WHEN profile_key = ? THEN 0 ELSE 1 END, id ASC
                        """.formatted(ridersExpr))
                .params(trimmed, TransportationVendorCodec.normalizeVendorType(trimmed), trimmed)
                .query((rs, n) -> new SyncProfileRow(
                        rs.getLong("id"), rs.getString("profile_key"), rs.getString("display_name"),
                        rs.getString("vendor_type"), rs.getString("direction"), rs.getBoolean("riders_only")))
                .list()
                .stream()
                .findFirst();
    }

    private static long insertRouteStaffRow(
            Connection conn, long routeId, long userId, String role, LocalDate startsOn, LocalDate endsOn)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.transport_route_staff (route_id, user_id, staff_role, starts_on, ends_on, active)
                VALUES (?, ?, ?, ?, ?, 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ps.setLong(1, routeId);
            ps.setLong(2, userId);
            ps.setString(3, role);
            ps.setDate(4, Date.valueOf(startsOn));
            if (endsOn == null) ps.setNull(5, Types.DATE);
            else ps.setDate(5, Date.valueOf(endsOn));
            return readInsertedId(ps);
        }
    }

    private record StudentImportLookup(long studentId, long schoolId, boolean profileLocked) {}

    private static StudentImportLookup findStudentForImport(
            Connection conn, long schoolYearId, String externalId, String stateId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) st.id, st.school_id, ISNULL(stp.manual_lock, CAST(0 AS BIT)) AS profile_locked
                FROM dbo.students AS st
                LEFT JOIN dbo.student_transport_profiles AS stp
                    ON stp.student_id = st.id AND stp.school_year_id = ?
                WHERE (? <> N'' AND st.sis_id = ?)
                   OR (? <> N'' AND (st.state_student_id = ? OR st.uic = ?))
                ORDER BY st.id
                """)) {
            String ext = externalId == null ? "" : externalId.trim();
            String sid = stateId == null ? "" : stateId.trim();
            ps.setLong(1, schoolYearId);
            ps.setString(2, ext);
            ps.setString(3, ext);
            ps.setString(4, sid);
            ps.setString(5, sid);
            ps.setString(6, sid);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new StudentImportLookup(rs.getLong(1), rs.getLong(2), rs.getBoolean(3));
                }
            }
        }
        return null;
    }

    private record ExistingImportAssign(
            long id, long routeId, String routeCode, Long stopId, String stopCode, int daysMask, boolean manualLock) {}

    private static ExistingImportAssign findActiveLegAssignment(
            Connection conn, long studentId, long schoolYearId, String legType) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) sta.id, sta.route_id, tr.route_code, sta.stop_id, ts.stop_code,
                       sta.days_mask, sta.manual_lock
                FROM dbo.student_transport_assignments AS sta
                JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id
                LEFT JOIN dbo.transport_stops AS ts ON ts.id = sta.stop_id
                WHERE sta.student_id = ? AND sta.school_year_id = ? AND sta.leg_type = ? AND sta.active = 1
                ORDER BY sta.manual_lock DESC, sta.id DESC
                """)) {
            ps.setLong(1, studentId);
            ps.setLong(2, schoolYearId);
            ps.setString(3, legType);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long sId = rs.getLong("stop_id");
                    Long stopId = rs.wasNull() ? null : sId;
                    return new ExistingImportAssign(
                            rs.getLong("id"), rs.getLong("route_id"), rs.getString("route_code"),
                            stopId, rs.getString("stop_code"), rs.getInt("days_mask"), rs.getBoolean("manual_lock"));
                }
            }
        }
        return null;
    }

    private static long findOrCreateRouteForImport(
            Connection conn, long schoolYearId, long schoolId, ParsedVendorAssignment item) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id FROM dbo.transport_routes
                WHERE school_year_id = ? AND route_code = ? AND leg_type = ?
                """)) {
            ps.setLong(1, schoolYearId);
            ps.setString(2, item.routeCode());
            ps.setString(3, item.legType());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getLong(1);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.transport_routes (
                    school_year_id, school_id, route_code, route_name, bus_number,
                    leg_type, vehicle_category, active
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ps.setLong(1, schoolYearId);
            ps.setLong(2, schoolId);
            ps.setString(3, item.routeCode());
            ps.setString(4, "Route " + item.routeCode());
            setNullableString(ps, 5, trimToNull(item.busNumber(), 32));
            ps.setString(6, item.legType());
            ps.setString(7, item.vehicleCategory());
            return readInsertedId(ps);
        }
    }

    private static Long findOrCreateStopForImport(
            Connection conn, long routeId, ParsedVendorAssignment item) throws SQLException {
        if ((item.stopCode() == null || item.stopCode().isBlank())
                && (item.stopDescription() == null || item.stopDescription().isBlank())) {
            return null;
        }
        if (item.stopCode() != null && !item.stopCode().isBlank()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT TOP (1) id FROM dbo.transport_stops
                    WHERE route_id = ? AND stop_code = ? AND active = 1
                    """)) {
                ps.setLong(1, routeId);
                ps.setString(2, item.stopCode());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getLong(1);
                }
            }
        }
        int nextSeq = 1;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT ISNULL(MAX(stop_sequence), 0) + 1 FROM dbo.transport_stops WHERE route_id = ?")) {
            ps.setLong(1, routeId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) nextSeq = rs.getInt(1);
            }
        }
        String desc = (item.stopDescription() == null || item.stopDescription().isBlank())
                ? "Stop " + item.stopCode() : trimToNull(item.stopDescription(), 200);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.transport_stops (route_id, stop_code, stop_sequence, description, scheduled_time, active)
                VALUES (?, ?, ?, ?, ?, 1);
                SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                """)) {
            ps.setLong(1, routeId);
            setNullableString(ps, 2, trimToNull(item.stopCode(), 40));
            ps.setInt(3, nextSeq);
            ps.setString(4, desc);
            if (item.scheduledTime() == null) ps.setNull(5, Types.TIME);
            else ps.setTime(5, Time.valueOf(item.scheduledTime()));
            return readInsertedId(ps);
        }
    }

    private static void insertSyncBatchRow(Connection conn, long batchId, VendorImportRowDiff diff) throws SQLException {
        String diffJson = JSON.writeValueAsString(Map.of(
                "legType", safeStr(diff.legType()),
                "routeCode", safeStr(diff.routeCode()),
                "stopCode", safeStr(diff.stopCode()),
                "detail", safeStr(diff.detail())));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.transport_sync_batch_rows (
                    batch_id, row_number, student_id, external_student_id, action, diff_json, error_message
                )
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setLong(1, batchId);
            ps.setInt(2, diff.rowNumber());
            setNullableLong(ps, 3, diff.studentId());
            setNullableString(ps, 4, trimToNull(diff.externalStudentId(), 64));
            ps.setString(5, diff.action());
            ps.setString(6, diffJson);
            setNullableString(ps, 7, "unmatched".equals(diff.action()) ? trimToNull(diff.detail(), 400) : null);
            ps.executeUpdate();
        }
    }

    private DistrictHeader loadDistrictHeader(JdbcClient jdbc, String districtName, Long schoolId) {
        String resolvedDistrict = (districtName != null && !districtName.isBlank())
                ? districtName.trim()
                : jdbc.sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC")
                        .query(String.class).optional().orElse("Hydrogen District");
        if (schoolId == null || schoolId <= 0) {
            return new DistrictHeader(resolvedDistrict, "", "District Transportation", "");
        }
        record SchoolMeta(String name, String code) {}
        SchoolMeta school = jdbc.sql("SELECT name, state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query((rs, n) -> new SchoolMeta(rs.getString("name"), rs.getString("state_school_code")))
                .optional()
                .orElse(new SchoolMeta("District Transportation", ""));
        return new DistrictHeader(resolvedDistrict, "", school.name(), school.code());
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(districtZone));
    }

    private static SchoolYearInfo currentSchoolYear(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (1) id, name, YEAR(starts_on) AS start_yr
                        FROM dbo.school_years
                        ORDER BY is_current DESC, ends_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearInfo(
                        rs.getLong("id"), rs.getString("name"), rs.getInt("start_yr")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<String> list = JSON.readValue(json, STRING_LIST);
            return list == null ? List.of() : List.copyOf(list);
        } catch (RuntimeException e) {
            return List.of();
        }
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
                    if (rs.next()) return rs.getLong(1);
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static String pickPhone(String preferredKind, String mobile, String home, String work) {
        String candidate = switch (preferredKind == null ? "mobile" : preferredKind) {
            case "home" -> home;
            case "work" -> work;
            default -> mobile;
        };
        if (candidate != null && !candidate.isBlank()) return candidate.trim();
        for (String p : new String[] {mobile, home, work}) {
            if (p != null && !p.isBlank()) return p.trim();
        }
        return null;
    }

    private static String formatName(String first, String last) {
        String combined = (safeStr(first) + " " + safeStr(last)).trim();
        return combined.isEmpty() ? "Contact" : combined;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String requireTrimmed(String s, String label, int max) {
        if (s == null || s.trim().isEmpty()) throw new IllegalArgumentException(label + " is required.");
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static String requireEnum(String raw, Set<String> allowed, String label) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException(label + " is required.");
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(clean)) {
            throw new IllegalArgumentException("Unsupported " + label + ": " + raw);
        }
        return clean;
    }

    private static String trimToNull(String s, int max) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long v) throws SQLException {
        if (v == null) ps.setNull(idx, Types.BIGINT);
        else ps.setLong(idx, v);
    }

    private static void setNullableString(PreparedStatement ps, int idx, String v) throws SQLException {
        if (v == null) ps.setNull(idx, Types.NVARCHAR);
        else ps.setString(idx, v);
    }

    private static void setNullableDecimal(PreparedStatement ps, int idx, BigDecimal v) throws SQLException {
        if (v == null) ps.setNull(idx, Types.DECIMAL);
        else ps.setBigDecimal(idx, v);
    }
}
