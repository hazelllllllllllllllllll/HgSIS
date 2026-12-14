package org.hydrogen.domain.transportation;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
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
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.transportation.DailyDismissalModels.*;
import static org.hydrogen.domain.transportation.DailyDismissalModels.*;
import org.hydrogen.domain.transportation.TransportationAccessService.DeskAccess;
import org.hydrogen.domain.transportation.TransportationModels.AuthorizedPickupContact;
import org.hydrogen.domain.transportation.TransportationModels.RouteSummary;
import org.hydrogen.domain.transportation.TransportationModels.StopSummary;
import org.hydrogen.domain.transportation.TransportationModels.TransportHealthAlertChip;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Transportation &amp; Daily Dismissal Phase 2 service:
 * <ul>
 *   <li>Deterministic 6-tier daily PM dismissal resolution (with live Front Desk, neutral Health Clinic, and
 *       Full-Day Absent reconciliation);</li>
 *   <li>Live Tablet Dismissal Board, Car-Rider Line &amp; Bus-Loading Queue one-tap {@code Release} / {@code Boarded}
 *       / {@code Undo} transitions with actor audit and strict {@code no_contact}/{@code do_not_release} blocking;</li>
 *   <li>Cutoff enforcement in district timezone ({@code America/Detroit}), Front Desk after-cutoff override,
 *       Single-Day Bus Pass issuance ({@code BUS-YYYYMMDD-NNN}) and zero-egress Bus Pass PDF rendering;</li>
 *   <li>Homeroom teacher dismissal sheet with deterministic homeroom/latest-period selection;</li>
 *   <li>Parent Portal cutoff-enforced dismissal change requests gated by {@link PortalAccessService} (FERPA Age-18);</li>
 *   <li>Pre-trip / depot {@code bus_driver} route-only view with pinned added/removed deltas and zero Tier-3 data.</li>
 * </ul>
 */
public class DailyDismissalService {

    public static final String EVENT_TABLE = "transport_dismissal_events";
    public static final Set<String> VALID_EXCEPTION_MODES = Set.of(
            "bus", "carline", "walker", "aftercare", "parent_pickup", "other");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US);
    private static final DateTimeFormatter PASS_DATE_FMT = DateTimeFormatter.BASIC_ISO_DATE;

    private final TransportationAccessService access;
    private final PortalAccessService portalAccess;
    private final PdfDocumentRenderer pdfRenderer;
    private final Clock clock;
    private final ZoneId districtZone;

    public DailyDismissalService(
            TransportationAccessService access,
            PortalAccessService portalAccess,
            PdfDocumentRenderer pdfRenderer,
            Clock clock,
            ZoneId districtZone) {
        this.access = Objects.requireNonNull(access, "access");
        this.portalAccess = Objects.requireNonNull(portalAccess, "portalAccess");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(districtZone));
    }

    public LocalTime nowLocalTime() {
        return LocalTime.now(clock.withZone(districtZone));
    }

    // ---- 1. School Dismissal Settings & Cutoff State ----------------------------------------------------

    public SchoolDismissalSettings loadSchoolSettings(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        record DistrictDefaults(LocalTime cutoff, boolean allowPortal, boolean autoApprove) {}
        DistrictDefaults defaults = jdbc.sql("""
                        SELECT default_dismissal_cutoff_time, allow_portal_dismissal_changes,
                               auto_approve_non_bus_portal_changes
                        FROM dbo.transport_district_settings WHERE id = 1
                        """)
                .query((rs, n) -> {
                    Time t = rs.getTime("default_dismissal_cutoff_time");
                    return new DistrictDefaults(
                            t != null ? t.toLocalTime() : LocalTime.of(13, 30),
                            rs.getBoolean("allow_portal_dismissal_changes"),
                            rs.getBoolean("auto_approve_non_bus_portal_changes"));
                })
                .optional()
                .orElse(new DistrictDefaults(LocalTime.of(13, 30), true, false));

        String schoolName = jdbc.sql("SELECT name FROM dbo.schools WHERE id = ?")
                .param(schoolId).query(String.class).optional().orElse("School");

        return jdbc.sql("""
                        SELECT dismissal_cutoff_time, allow_portal_dismissal_changes,
                               auto_approve_non_bus_portal_changes, release_bell_time,
                               carline_tags_enabled, aftercare_label, desk_phone_override
                        FROM dbo.transport_school_settings
                        WHERE school_id = ?
                        """)
                .param(schoolId)
                .query((rs, n) -> {
                    Time ct = rs.getTime("dismissal_cutoff_time");
                    Time rb = rs.getTime("release_bell_time");
                    Boolean ap = (Boolean) rs.getObject("allow_portal_dismissal_changes");
                    Boolean aa = (Boolean) rs.getObject("auto_approve_non_bus_portal_changes");
                    String acLabel = rs.getString("aftercare_label");
                    return new SchoolDismissalSettings(
                            schoolId,
                            schoolName,
                            ct != null ? ct.toLocalTime() : defaults.cutoff(),
                            ap != null ? ap : defaults.allowPortal(),
                            aa != null ? aa : defaults.autoApprove(),
                            rb != null ? rb.toLocalTime() : LocalTime.of(15, 15),
                            rs.getBoolean("carline_tags_enabled"),
                            (acLabel == null || acLabel.isBlank()) ? "Aftercare" : acLabel,
                            rs.getString("desk_phone_override"));
                })
                .optional()
                .orElse(new SchoolDismissalSettings(
                        schoolId, schoolName, defaults.cutoff(), defaults.allowPortal(),
                        defaults.autoApprove(), LocalTime.of(15, 15), true, "Aftercare", null));
    }

    public void saveSchoolSettings(DataSource ds, long actorUserId, UpdateSchoolDismissalSettingsRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !(desk.canManageRoutes() || desk.canDismissalDesk())
                || !desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to update dismissal settings for school " + req.schoolId());
        }
        String aftercare = (req.aftercareLabel() == null || req.aftercareLabel().isBlank())
                ? "Aftercare" : truncate(req.aftercareLabel().trim(), 80);
        String phone = trimToNull(req.deskPhone(), 30);
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean exists;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*) FROM dbo.transport_school_settings WHERE school_id = ?")) {
                    ps.setLong(1, req.schoolId());
                    try (ResultSet rs = ps.executeQuery()) {
                        exists = rs.next() && rs.getInt(1) > 0;
                    }
                }
                if (exists) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.transport_school_settings
                            SET dismissal_cutoff_time = ?, allow_portal_dismissal_changes = ?,
                                auto_approve_non_bus_portal_changes = ?, release_bell_time = ?,
                                carline_tags_enabled = ?, aftercare_label = ?, desk_phone_override = ?,
                                updated_by_user_id = ?, updated_at = SYSUTCDATETIME()
                            WHERE school_id = ?
                            """)) {
                        setNullableTime(ps, 1, req.cutoffTime());
                        ps.setBoolean(2, req.allowPortalChanges());
                        ps.setBoolean(3, req.autoApproveNonBusPortalChanges());
                        setNullableTime(ps, 4, req.releaseBellTime());
                        ps.setBoolean(5, req.carlineTagsEnabled());
                        ps.setString(6, aftercare);
                        setNullableString(ps, 7, phone);
                        ps.setLong(8, actorUserId);
                        ps.setLong(9, req.schoolId());
                        ps.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.transport_school_settings (
                                school_id, dismissal_cutoff_time, allow_portal_dismissal_changes,
                                auto_approve_non_bus_portal_changes, release_bell_time,
                                carline_tags_enabled, aftercare_label, desk_phone_override, updated_by_user_id
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """)) {
                        ps.setLong(1, req.schoolId());
                        setNullableTime(ps, 2, req.cutoffTime());
                        ps.setBoolean(3, req.allowPortalChanges());
                        ps.setBoolean(4, req.autoApproveNonBusPortalChanges());
                        setNullableTime(ps, 5, req.releaseBellTime());
                        ps.setBoolean(6, req.carlineTagsEnabled());
                        ps.setString(7, aftercare);
                        setNullableString(ps, 8, phone);
                        ps.setLong(9, actorUserId);
                        ps.executeUpdate();
                    }
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save school dismissal settings", e);
        }
    }

    public CutoffState evaluateCutoff(SchoolDismissalSettings settings, LocalDate targetDate) {
        LocalDate today = today();
        LocalTime now = nowLocalTime();
        LocalTime cutoff = settings.cutoffTime() != null ? settings.cutoffTime() : LocalTime.of(13, 30);
        boolean past;
        long minutesRemaining;
        if (targetDate.isBefore(today)) {
            past = true;
            minutesRemaining = 0;
        } else if (targetDate.isAfter(today)) {
            past = false;
            minutesRemaining = 24L * 60L;
        } else {
            past = !now.isBefore(cutoff);
            minutesRemaining = past ? 0 : Math.max(0, Duration.between(now, cutoff).toMinutes());
        }
        boolean approaching = !past && minutesRemaining <= 30;
        return new CutoffState(
                cutoff,
                TIME_FMT.format(cutoff),
                past,
                minutesRemaining,
                approaching,
                settings.allowPortalChanges(),
                settings.autoApproveNonBusPortalChanges(),
                settings.deskPhone());
    }

    // ---- 2. Deterministic 6-Tier Daily Dismissal Resolution --------------------------------------------

    /**
     * Resolves a single student's deterministic daily PM dismissal plan for {@code date}.
     *
     * <p>Reconciles live early departures ({@code V019} Front Desk, {@code V017} neutral Health Clinic sent-home,
     * {@code V007} full-day absent) first (Tier 0), then applies strict 6-tier precedence:
     * <ol>
     *   <li>Approved Front Desk after-cutoff override ({@code source='staff', after_cutoff_override=1});</li>
     *   <li>Approved same-day change before cutoff ({@code source='portal'} or pre-cutoff {@code staff});</li>
     *   <li>Dated calendar exception ({@code student_transport_assignments} with bounded {@code effective_to});</li>
     *   <li>Day-of-week {@code days_mask} standing plan ({@code days_mask < 31} matching weekday);</li>
     *   <li>Active PM bus route assignment ({@code days_mask = 31});</li>
     *   <li>School/profile default dismissal mode ({@code default_pm_mode}).</li>
     * </ol>
     */
    public ResolvedDismissalPlan resolveStudentPlan(DataSource ds, long studentId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = date != null ? date : today();
        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolId = jdbc.sql("""
                        SELECT COALESCE(
                            (SELECT TOP (1) e.school_id FROM dbo.enrollments e
                             WHERE e.student_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                             ORDER BY e.start_date DESC, e.id DESC),
                            (SELECT school_id FROM dbo.students WHERE id = ?)
                        )
                        """)
                .params(studentId, studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));
        SchoolDismissalSettings settings = loadSchoolSettings(ds, schoolId);
        List<ResolvedDismissalPlan> plans = resolvePlansForStudents(jdbc, schoolId, effectiveDate, settings, List.of(studentId));
        if (plans.isEmpty()) {
            throw new IllegalArgumentException("Student not found: " + studentId);
        }
        return plans.getFirst();
    }

    // ---- 3. Live Dismissal Tablet Board ----------------------------------------------------------------

    public LiveDismissalBoardView loadLiveBoard(
            DataSource ds,
            long actorUserId,
            long schoolId,
            LocalDate date,
            String modeFilter,
            Long homeroomSectionId,
            boolean changedOnly,
            Long selectedBusRouteId,
            String searchQuery,
            boolean waitingOnly) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk()) {
            throw new SecurityException("Not authorized to open the Daily Dismissal board.");
        }
        if (!desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to view Daily Dismissal for school " + schoolId);
        }
        LocalDate effectiveDate = date != null ? date : today();
        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolDismissalSettings settings = loadSchoolSettings(ds, schoolId);
        CutoffState cutoff = evaluateCutoff(settings, effectiveDate);

        List<Long> schoolStudentIds = jdbc.sql("""
                        SELECT st.id
                        FROM dbo.students AS st
                        JOIN dbo.enrollments AS e ON e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                        WHERE e.school_id = ? AND st.status = N'active'
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .param(schoolId)
                .query(Long.class)
                .list();

        List<ResolvedDismissalPlan> allPlans = resolvePlansForStudents(
                jdbc, schoolId, effectiveDate, settings, schoolStudentIds);

        List<DismissalExceptionSummary> pendingExceptions = loadExceptionsForSchool(
                jdbc, schoolId, effectiveDate, "pending", settings.aftercareLabel());
        List<DismissalExceptionSummary> busPassesToday = loadApprovedBusPassesForSchool(
                jdbc, schoolId, effectiveDate, settings.aftercareLabel());
        List<HomeroomOption> homerooms = loadSchoolHomerooms(jdbc, schoolId);

        int changedTodayCount = 0;
        int carRemaining = 0;
        int carTotal = 0;
        int busBoarded = 0;
        int busTotal = 0;
        int leftEarlyOrAbsent = 0;

        for (ResolvedDismissalPlan p : allPlans) {
            if (p.changedToday()) {
                changedTodayCount++;
            }
            if (p.departedEarlyOrAbsent()) {
                leftEarlyOrAbsent++;
            } else if (p.isCarRider()) {
                carTotal++;
                if (!STATE_RELEASED.equals(p.liveState())) {
                    carRemaining++;
                }
            } else if (p.isBusRider()) {
                busTotal++;
                if (STATE_BOARDED.equals(p.liveState())) {
                    busBoarded++;
                }
            }
        }

        // Filtered live board rows.
        List<ResolvedDismissalPlan> filteredBoard = allPlans.stream()
                .filter(p -> modeFilter == null || modeFilter.isBlank() || modeFilter.equalsIgnoreCase(p.resolvedMode()))
                .filter(p -> homeroomSectionId == null || homeroomSectionId <= 0
                        || (p.homeroomSectionId() != null && p.homeroomSectionId().equals(homeroomSectionId)))
                .filter(p -> !changedOnly || p.changedToday() || p.departedEarlyOrAbsent())
                .toList();

        // Car-rider queue grouped by hangtag (sibling grouping).
        List<CarRiderQueueGroup> carGroups = buildCarRiderGroups(allPlans, searchQuery, waitingOnly);

        // Bus-loading queues for active PM routes at this school (or district routes carrying this school's riders).
        List<BusRouteQueueSummary> busRoutes = buildBusRouteSummaries(jdbc, schoolId, effectiveDate, allPlans);
        BusLoadingQueueView activeBusQueue = null;
        if (!busRoutes.isEmpty()) {
            long targetRouteId = (selectedBusRouteId != null && selectedBusRouteId > 0
                    && busRoutes.stream().anyMatch(r -> r.routeId() == selectedBusRouteId))
                    ? selectedBusRouteId
                    : busRoutes.getFirst().routeId();
            activeBusQueue = buildBusLoadingQueue(jdbc, schoolId, effectiveDate, targetRouteId, busRoutes, allPlans);
        }

        return new LiveDismissalBoardView(
                schoolId,
                settings.schoolName(),
                effectiveDate,
                DAY_FMT.format(effectiveDate),
                cutoff,
                settings,
                changedTodayCount,
                pendingExceptions.size(),
                carRemaining,
                carTotal,
                busBoarded,
                busTotal,
                leftEarlyOrAbsent,
                busPassesToday.size(),
                filteredBoard,
                carGroups,
                busRoutes,
                activeBusQueue,
                pendingExceptions,
                busPassesToday,
                homerooms,
                desk.canOverrideCutoff(),
                desk.canManageRoutes() || desk.canDismissalDesk(),
                desk.canViewDesk(),
                desk.canSync(),
                desk.canViewCompliance() || desk.canAccessConfidential());
    }

    // ---- 4. One-Tap Release / Boarded / Undo Transitions with Actor Audit & Safety Guard ---------------

    /**
     * Releases a car-rider or parent-pickup student. Rejects any guardian marked {@code no_contact},
     * {@code do_not_release}, or custody-restricted with {@link SecurityException} (fail-closed!).
     */
    public TransitionResult releaseCarRider(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long studentId,
            LocalDate date,
            Long pickupGuardianId,
            String pickupPersonName) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk() || !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to release students at school " + schoolId);
        }
        LocalDate effectiveDate = date != null ? date : today();
        JdbcClient jdbc = JdbcClient.create(ds);
        verifyStudentAtSchool(jdbc, studentId, schoolId);

        // Enforce strict custody / no_contact / do_not_release safety gate!
        if (pickupGuardianId != null && pickupGuardianId > 0) {
            assertGuardianMayPickUp(jdbc, studentId, pickupGuardianId);
        }
        if (pickupPersonName != null && !pickupPersonName.isBlank()) {
            assertPickupNameNotRestricted(jdbc, studentId, pickupPersonName.trim());
        }

        return recordLiveTransition(
                ds, actorUserId, studentId, effectiveDate, STATE_RELEASED,
                MODE_CARLINE, null, pickupGuardianId, trimToNull(pickupPersonName, 200));
    }

    /** Marks a student as boarded onto their PM bus route. */
    public TransitionResult markBusBoarded(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long studentId,
            Long routeId,
            LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk() || !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to board students at school " + schoolId);
        }
        LocalDate effectiveDate = date != null ? date : today();
        JdbcClient jdbc = JdbcClient.create(ds);
        verifyStudentAtSchool(jdbc, studentId, schoolId);

        return recordLiveTransition(
                ds, actorUserId, studentId, effectiveDate, STATE_BOARDED,
                MODE_BUS, routeId, null, null);
    }

    /** Reverts a student's live Release or Boarded state back to waiting, preserving full audit history. */
    public TransitionResult undoTransition(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long studentId,
            LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk() || !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to undo dismissal transitions at school " + schoolId);
        }
        LocalDate effectiveDate = date != null ? date : today();
        JdbcClient jdbc = JdbcClient.create(ds);
        verifyStudentAtSchool(jdbc, studentId, schoolId);

        return recordLiveTransition(
                ds, actorUserId, studentId, effectiveDate, STATE_WAITING,
                null, null, null, null);
    }

    // ---- 5. Front Desk Override, Exception Review & Single-Day Bus Pass PDF ----------------------------

    public OverrideFormView loadOverrideForm(DataSource ds, long actorUserId, long schoolId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk() || !desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized to open dismissal override form for school " + schoolId);
        }
        LocalDate effectiveDate = date != null ? date : today();
        JdbcClient jdbc = JdbcClient.create(ds);
        SchoolDismissalSettings settings = loadSchoolSettings(ds, schoolId);
        CutoffState cutoff = evaluateCutoff(settings, effectiveDate);

        List<StudentPickerOption> students = jdbc.sql("""
                        SELECT st.id, st.sis_id, st.last_name, st.first_name, st.grade_level,
                               ISNULL(stp.carline_tag_code, N'') AS carline_tag_code
                        FROM dbo.students AS st
                        JOIN dbo.enrollments AS e ON e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                        LEFT JOIN dbo.student_transport_profiles AS stp
                            ON stp.student_id = st.id AND stp.school_year_id = e.school_year_id
                        WHERE e.school_id = ? AND st.status = N'active'
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .param(schoolId)
                .query((rs, n) -> new StudentPickerOption(
                        rs.getLong("id"), rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"), rs.getString("carline_tag_code")))
                .list();

        List<RouteSummary> pmRoutes = loadSchoolPmRoutes(jdbc, schoolId);
        List<StopSummary> stops = pmRoutes.stream().flatMap(r -> r.stops().stream()).toList();
        return new OverrideFormView(
                schoolId, settings.schoolName(), effectiveDate, cutoff, desk.canOverrideCutoff(),
                students, pmRoutes, stops);
    }

    /**
     * Enters and immediately approves a Front Desk dismissal change. When submitted after the school's
     * cutoff time in district timezone, requires {@code transportation.dismissal_override_cutoff} and a reason note.
     * Issues a unique {@code BUS-YYYYMMDD-NNN} code whenever {@code targetMode = 'bus'}.
     */
    public DismissalExceptionSummary createFrontDeskOverride(
            DataSource ds, long actorUserId, FrontDeskOverrideRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk() || !desk.allowsSchool(req.schoolId())) {
            throw new SecurityException("Not authorized to log Front Desk dismissal changes for school " + req.schoolId());
        }
        String mode = requireMode(req.targetMode());
        LocalDate effectiveDate = req.exceptionDate() != null ? req.exceptionDate() : today();
        SchoolDismissalSettings settings = loadSchoolSettings(ds, req.schoolId());
        CutoffState cutoff = evaluateCutoff(settings, effectiveDate);

        boolean isAfterCutoff = cutoff.pastCutoff();
        if (isAfterCutoff && !desk.canOverrideCutoff()) {
            throw new SecurityException("After-cutoff dismissal overrides require transportation.dismissal_override_cutoff.");
        }
        String reason = trimToNull(req.reasonNote(), 500);
        if (isAfterCutoff && reason == null) {
            throw new IllegalArgumentException("An override reason is required after the dismissal cutoff.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        verifyStudentAtSchool(jdbc, req.studentId(), req.schoolId());

        if (MODE_BUS.equals(mode) && (req.routeId() == null || req.routeId() <= 0)) {
            throw new IllegalArgumentException("Choose a PM bus route for a single-day bus pass.");
        }
        if (req.pickupGuardianId() != null && req.pickupGuardianId() > 0) {
            assertGuardianMayPickUp(jdbc, req.studentId(), req.pickupGuardianId());
        }
        if (req.pickupPersonName() != null && !req.pickupPersonName().isBlank()) {
            assertPickupNameNotRestricted(jdbc, req.studentId(), req.pickupPersonName().trim());
        }

        Instant now = clock.instant();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        long createdId;
        try {
            createdId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    String passCode = MODE_BUS.equals(mode) ? generateNextBusPassCode(conn, effectiveDate) : null;
                    long id;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.transport_daily_dismissal_exceptions (
                                school_id, student_id, exception_date, target_mode, route_id, stop_id,
                                bus_pass_code, pickup_guardian_id, pickup_person_name, source, status,
                                submitted_by_user_id, submitted_at, reviewed_by_user_id, reviewed_at,
                                after_cutoff_override, reason_note
                            )
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, N'staff', N'approved', ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)) {
                        ps.setLong(1, req.schoolId());
                        ps.setLong(2, req.studentId());
                        ps.setDate(3, Date.valueOf(effectiveDate));
                        ps.setString(4, mode);
                        setNullableLong(ps, 5, MODE_BUS.equals(mode) ? req.routeId() : null);
                        setNullableLong(ps, 6, MODE_BUS.equals(mode) && req.stopId() != null && req.stopId() > 0 ? req.stopId() : null);
                        setNullableString(ps, 7, passCode);
                        setNullableLong(ps, 8, req.pickupGuardianId() != null && req.pickupGuardianId() > 0 ? req.pickupGuardianId() : null);
                        setNullableString(ps, 9, trimToNull(req.pickupPersonName(), 200));
                        ps.setLong(10, actorUserId);
                        ps.setTimestamp(11, Timestamp.valueOf(nowUtc));
                        ps.setLong(12, actorUserId);
                        ps.setTimestamp(13, Timestamp.valueOf(nowUtc));
                        ps.setBoolean(14, isAfterCutoff);
                        setNullableString(ps, 15, reason);
                        id = readInsertedId(ps);
                    }
                    conn.commit();
                    return id;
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
            throw new IllegalStateException("Failed to create dismissal override", e);
        }

        return loadExceptionById(jdbc, createdId, settings.aftercareLabel())
                .orElseThrow(() -> new IllegalStateException("Created exception missing: " + createdId));
    }

    /** Approves or denies a pending dismissal exception; generates a Single-Day Bus Pass code on bus approval. */
    public DismissalExceptionSummary reviewException(
            DataSource ds, long actorUserId, long exceptionId, boolean approve, String reviewNote) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk()) {
            throw new SecurityException("Not authorized to review dismissal requests.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record ExistingEx(long id, long schoolId, long studentId, LocalDate date, String mode,
                          String status, Long pickupGuardianId, String pickupName) {}
        ExistingEx ex = jdbc.sql("""
                        SELECT id, school_id, student_id, exception_date, target_mode, status,
                               pickup_guardian_id, pickup_person_name
                        FROM dbo.transport_daily_dismissal_exceptions
                        WHERE id = ?
                        """)
                .param(exceptionId)
                .query((rs, n) -> {
                    long g = rs.getLong("pickup_guardian_id");
                    boolean gNull = rs.wasNull();
                    return new ExistingEx(
                            rs.getLong("id"), rs.getLong("school_id"), rs.getLong("student_id"),
                            rs.getDate("exception_date").toLocalDate(), rs.getString("target_mode"),
                            rs.getString("status"), gNull ? null : g, rs.getString("pickup_person_name"));
                })
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Dismissal request not found: " + exceptionId));

        if (!desk.allowsSchool(ex.schoolId())) {
            throw new SecurityException("Not authorized to review requests for school " + ex.schoolId());
        }
        if (!"pending".equalsIgnoreCase(ex.status())) {
            throw new IllegalStateException("Dismissal request has already been processed (" + ex.status() + ").");
        }

        SchoolDismissalSettings settings = loadSchoolSettings(ds, ex.schoolId());
        CutoffState cutoff = evaluateCutoff(settings, ex.date());
        if (approve && cutoff.pastCutoff() && !desk.canOverrideCutoff()) {
            throw new SecurityException("Approving requests after cutoff requires transportation.dismissal_override_cutoff.");
        }
        if (approve && ex.pickupGuardianId() != null) {
            assertGuardianMayPickUp(jdbc, ex.studentId(), ex.pickupGuardianId());
        }
        if (approve && ex.pickupName() != null && !ex.pickupName().isBlank()) {
            assertPickupNameNotRestricted(jdbc, ex.studentId(), ex.pickupName());
        }

        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        String newStatus = approve ? "approved" : "denied";
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    String passCode = (approve && MODE_BUS.equals(ex.mode()))
                            ? generateNextBusPassCode(conn, ex.date()) : null;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.transport_daily_dismissal_exceptions
                            SET status = ?, bus_pass_code = COALESCE(?, bus_pass_code),
                                reviewed_by_user_id = ?, reviewed_at = ?,
                                after_cutoff_override = CASE WHEN ? = 1 AND ? = 1 THEN 1 ELSE after_cutoff_override END,
                                reason_note = COALESCE(?, reason_note),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND status = N'pending'
                            """)) {
                        ps.setString(1, newStatus);
                        setNullableString(ps, 2, passCode);
                        ps.setLong(3, actorUserId);
                        ps.setTimestamp(4, Timestamp.valueOf(nowUtc));
                        ps.setInt(5, approve ? 1 : 0);
                        ps.setInt(6, cutoff.pastCutoff() ? 1 : 0);
                        setNullableString(ps, 7, trimToNull(reviewNote, 500));
                        ps.setLong(8, exceptionId);
                        int updated = ps.executeUpdate();
                        if (updated == 0) {
                            throw new IllegalStateException("Dismissal request was modified concurrently.");
                        }
                    }
                    conn.commit();
                    return null;
                } catch (SQLException | RuntimeException e2) {
                    try {
                        conn.rollback();
                    } catch (SQLException suppressed) {
                        e2.addSuppressed(suppressed);
                    }
                    throw e2;
                } finally {
                    conn.setAutoCommit(prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to review dismissal exception", e);
        }

        return loadExceptionById(jdbc, exceptionId, settings.aftercareLabel())
                .orElseThrow(() -> new IllegalStateException("Exception missing after review: " + exceptionId));
    }

    /** Cancels / reverts an approved or pending same-day dismissal exception. */
    public void cancelException(DataSource ds, long actorUserId, long exceptionId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk()) {
            throw new SecurityException("Not authorized to revert dismissal exceptions.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Long schoolId = jdbc.sql("SELECT school_id FROM dbo.transport_daily_dismissal_exceptions WHERE id = ?")
                .param(exceptionId).query(Long.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("Dismissal exception not found: " + exceptionId));
        if (!desk.allowsSchool(schoolId)) {
            throw new SecurityException("Not authorized for school " + schoolId);
        }
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.transport_daily_dismissal_exceptions
                        SET status = N'cancelled', reviewed_by_user_id = ?, reviewed_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND status IN (N'pending', N'approved')
                        """)) {
                    ps.setLong(1, actorUserId);
                    ps.setLong(2, exceptionId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to cancel dismissal exception", e);
        }
    }

    /** Renders a zero-egress Single-Day Bus Pass PDF via {@link PdfDocumentRenderer}. */
    public byte[] renderBusPassPdf(DataSource ds, long actorUserId, String districtName, long exceptionId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canDismissalDesk()) {
            throw new SecurityException("Not authorized to print Single-Day Bus Passes.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        DismissalExceptionSummary ex = loadExceptionById(jdbc, exceptionId, "Aftercare")
                .orElseThrow(() -> new IllegalArgumentException("Bus pass not found: " + exceptionId));
        if (!desk.allowsSchool(ex.schoolId())) {
            throw new SecurityException("Not authorized to print bus pass for school " + ex.schoolId());
        }
        if (!"approved".equalsIgnoreCase(ex.status()) || ex.busPassCode() == null || ex.busPassCode().isBlank()) {
            throw new IllegalStateException("Bus pass PDF is available only for approved single-day bus passes.");
        }

        DistrictHeader header = loadDistrictHeader(jdbc, districtName, ex.schoolId());
        String routeLabel = (ex.routeCode() != null ? ex.routeCode() : "Assigned Route")
                + (ex.busNumber() != null ? " (Bus " + ex.busNumber() + ")" : "");
        String stopLabel = ex.stopDescription() != null ? ex.stopDescription() : "Regular route stop";
        String issuedBy = ex.reviewedByName() != null ? ex.reviewedByName() : "Front Desk";

        List<List<String>> rows = List.of(
                List.of("Pass Code", ex.busPassCode()),
                List.of("Valid Date (Single Day Only)", ex.exceptionDate().toString()),
                List.of("Student", ex.studentDisplayName() + " (ID " + ex.sisId() + ", Grade " + safeStr(ex.gradeLevel()) + ")"),
                List.of("Approved Route", routeLabel),
                List.of("Approved Stop", stopLabel),
                List.of("Issued By", issuedBy),
                List.of("Instructions", "Present to bus driver upon boarding. Valid for date shown only."));

        TabularReportDocument doc = new TabularReportDocument(
                "Single-Day Bus Pass",
                ex.busPassCode() + " | Valid " + ex.exceptionDate() + " ONLY | Present to bus driver upon boarding",
                clock.instant(),
                header,
                List.of("Field", "Details"),
                rows);
        return pdfRenderer.renderTabularReport(doc);
    }

    // ---- 6. Homeroom Teacher Dismissal Sheet -----------------------------------------------------------

    public HomeroomDismissalView loadHomeroomDismissal(
            DataSource ds, long actorUserId, Long requestedSectionId, LocalDate date) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Transportation module is disabled.");
        }
        DeskAccess desk = access.deskAccessFor(ds, actorUserId);
        if (desk.busDriverOnly()) {
            throw new SecurityException("Bus drivers cannot open homeroom dismissal lists.");
        }

        LocalDate effectiveDate = date != null ? date : today();
        JdbcClient jdbc = JdbcClient.create(ds);

        // Deterministic teacher section discovery:
        // 1. Active section_teachers where bell_periods.is_homeroom = 1 (lowest section_id)
        // 2. Else active section with latest bell_periods.ends_at (lowest section_id)
        // 3. Plus all active sections for the section picker.
        record TeacherSecRow(long sectionId, long schoolId, String label, String teacherName,
                             boolean isHomeroom, LocalTime endsAt) {}
        List<TeacherSecRow> teacherSections = jdbc.sql("""
                        SELECT s.id AS section_id, COALESCE(s.host_school_id, s.school_id) AS school_id,
                               (c.title COLLATE DATABASE_DEFAULT) + N' ' + (s.section_number COLLATE DATABASE_DEFAULT)
                               + COALESCE(N' (' + (bp.name COLLATE DATABASE_DEFAULT) + N')', N'') AS label,
                               u.display_name AS teacher_name,
                               ISNULL(bp.is_homeroom, CAST(0 AS BIT)) AS is_homeroom,
                               bp.ends_at
                        FROM dbo.section_teachers AS st
                        JOIN dbo.sections AS s ON s.id = st.section_id AND s.active = 1
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        JOIN dbo.users AS u ON u.id = st.user_id
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        WHERE st.user_id = ?
                          AND st.active = 1
                          AND (st.ends_on IS NULL OR st.ends_on >= ?)
                        ORDER BY ISNULL(bp.is_homeroom, CAST(0 AS BIT)) DESC,
                                 bp.ends_at DESC,
                                 s.id ASC
                        """)
                .params(actorUserId, Date.valueOf(effectiveDate))
                .query((rs, n) -> {
                    Time ends = rs.getTime("ends_at");
                    return new TeacherSecRow(
                            rs.getLong("section_id"), rs.getLong("school_id"),
                            rs.getString("label"), rs.getString("teacher_name"),
                            rs.getBoolean("is_homeroom"), ends != null ? ends.toLocalTime() : null);
                })
                .list();

        List<HomeroomOption> pickerOptions;
        Long selectedId;
        Long sectionSchoolId;
        if (!teacherSections.isEmpty()) {
            pickerOptions = teacherSections.stream()
                    .map(ts -> new HomeroomOption(ts.sectionId(), ts.label(), ts.teacherName()))
                    .toList();
            TeacherSecRow chosen = (requestedSectionId != null && requestedSectionId > 0)
                    ? teacherSections.stream().filter(s -> s.sectionId() == requestedSectionId).findFirst()
                            .orElseThrow(() -> new SecurityException("Not authorized to view section " + requestedSectionId))
                    : teacherSections.getFirst();
            selectedId = chosen.sectionId();
            sectionSchoolId = chosen.schoolId();
        } else if (desk.canDismissalDesk()) {
            // Building dismissal desk staff without teaching sections can inspect any in-scope homeroom.
            List<TeacherSecRow> staffSections = jdbc.sql("""
                            SELECT TOP (50) s.id AS section_id, COALESCE(s.host_school_id, s.school_id) AS school_id,
                                   (c.title COLLATE DATABASE_DEFAULT) + N' ' + (s.section_number COLLATE DATABASE_DEFAULT)
                                   + COALESCE(N' (' + (bp.name COLLATE DATABASE_DEFAULT) + N')', N'') AS label,
                                   COALESCE(u.display_name, N'Unassigned') AS teacher_name,
                                   ISNULL(bp.is_homeroom, CAST(0 AS BIT)) AS is_homeroom,
                                   bp.ends_at
                            FROM dbo.sections AS s
                            JOIN dbo.courses AS c ON c.id = s.course_id
                            LEFT JOIN dbo.section_teachers AS st
                                ON st.section_id = s.id AND st.active = 1 AND st.teacher_role = N'primary'
                            LEFT JOIN dbo.users AS u ON u.id = st.user_id
                            LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                            WHERE s.active = 1
                            ORDER BY ISNULL(bp.is_homeroom, CAST(0 AS BIT)) DESC, s.id ASC
                            """)
                    .query((rs, n) -> {
                        Time ends = rs.getTime("ends_at");
                        return new TeacherSecRow(
                                rs.getLong("section_id"), rs.getLong("school_id"),
                                rs.getString("label"), rs.getString("teacher_name"),
                                rs.getBoolean("is_homeroom"), ends != null ? ends.toLocalTime() : null);
                    })
                    .list()
                    .stream()
                    .filter(s -> desk.allowsSchool(s.schoolId()))
                    .toList();
            if (staffSections.isEmpty()) {
                return new HomeroomDismissalView(
                        effectiveDate, DAY_FMT.format(effectiveDate), List.of(), null, List.of(), List.of(), 0);
            }
            pickerOptions = staffSections.stream()
                    .map(ts -> new HomeroomOption(ts.sectionId(), ts.label(), ts.teacherName()))
                    .toList();
            TeacherSecRow chosen = (requestedSectionId != null && requestedSectionId > 0)
                    ? staffSections.stream().filter(s -> s.sectionId() == requestedSectionId).findFirst()
                            .orElse(staffSections.getFirst())
                    : staffSections.getFirst();
            selectedId = chosen.sectionId();
            sectionSchoolId = chosen.schoolId();
        } else {
            throw new SecurityException("No active teaching sections or dismissal desk access.");
        }

        HomeroomOption selectedOpt = pickerOptions.stream()
                .filter(o -> o.sectionId() == selectedId)
                .findFirst().orElse(pickerOptions.getFirst());

        List<Long> rosterStudentIds = jdbc.sql("""
                        SELECT ss.student_id
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.students AS st ON st.id = ss.student_id AND st.status = N'active'
                        WHERE ss.section_id = ?
                          AND ss.status = N'active'
                          AND ss.start_date <= ?
                          AND (ss.end_date IS NULL OR ss.end_date >= ?)
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .params(selectedId, Date.valueOf(effectiveDate), Date.valueOf(effectiveDate))
                .query(Long.class)
                .list();

        SchoolDismissalSettings settings = loadSchoolSettings(ds, sectionSchoolId);
        List<ResolvedDismissalPlan> plans = resolvePlansForStudents(
                jdbc, sectionSchoolId, effectiveDate, settings, rosterStudentIds);

        List<ResolvedDismissalPlan> changedAndEarly = plans.stream()
                .filter(p -> p.changedToday() || p.departedEarlyOrAbsent())
                .toList();

        Map<String, List<ResolvedDismissalPlan>> grouped = new LinkedHashMap<>();
        Map<String, String> headings = new LinkedHashMap<>();
        for (ResolvedDismissalPlan p : plans) {
            if (p.departedEarlyOrAbsent()) {
                continue;
            }
            String key;
            String heading;
            if (p.isBusRider() && p.routeCode() != null) {
                key = "bus:" + p.routeCode();
                heading = "Bus " + (p.busNumber() != null ? p.busNumber() : p.routeCode())
                        + " · " + p.routeCode();
            } else {
                key = p.resolvedMode();
                heading = p.resolvedModeLabel();
            }
            headings.putIfAbsent(key, heading);
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(p);
        }

        List<HomeroomModeGroup> groups = new ArrayList<>();
        for (var entry : grouped.entrySet()) {
            groups.add(new HomeroomModeGroup(entry.getKey(), headings.get(entry.getKey()), entry.getValue()));
        }

        return new HomeroomDismissalView(
                effectiveDate,
                DAY_FMT.format(effectiveDate),
                pickerOptions,
                selectedOpt,
                changedAndEarly,
                groups,
                plans.size());
    }

    // ---- 7. Parent Portal Cutoff-Enforced Dismissal Self-Service (FERPA Age-18 Gated!) -----------------

    public PortalDismissalView loadPortalDismissal(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Transportation module is disabled.");
        }
        AccessDecision decision = authorizePortalDismissalActor(ds, actorUserId, studentId);
        LocalDate effectiveDate = today();
        JdbcClient jdbc = JdbcClient.create(ds);

        record StudentMeta(long id, String sisId, String name, String grade, long schoolId) {}
        StudentMeta st = jdbc.sql("""
                        SELECT st.id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                               COALESCE(e.school_id, st.school_id) AS school_id
                        FROM dbo.students AS st
                        LEFT JOIN dbo.enrollments AS e
                            ON e.student_id = st.id AND e.is_primary = 1 AND e.end_date IS NULL
                        WHERE st.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new StudentMeta(
                        rs.getLong("id"), rs.getString("sis_id"),
                        rs.getString("first_name") + " " + rs.getString("last_name"),
                        rs.getString("grade_level"), rs.getLong("school_id")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        SchoolDismissalSettings settings = loadSchoolSettings(ds, st.schoolId());
        CutoffState cutoff = evaluateCutoff(settings, effectiveDate);
        ResolvedDismissalPlan plan = resolvePlansForStudents(
                jdbc, st.schoolId(), effectiveDate, settings, List.of(studentId)).getFirst();

        List<DismissalExceptionSummary> todayRequests = loadExceptionsForStudent(
                jdbc, studentId, effectiveDate, settings.aftercareLabel());
        List<AuthorizedPickupContact> pickups = loadAuthorizedPickupContacts(jdbc, studentId).stream()
                .filter(c -> !c.custodyRestricted())
                .toList();
        List<RouteSummary> pmRoutes = loadSchoolPmRoutes(jdbc, st.schoolId());

        boolean canSubmit = settings.allowPortalChanges()
                && !cutoff.pastCutoff()
                && !plan.departedEarlyOrAbsent()
                && decision.allowed();

        return new PortalDismissalView(
                st.id(), st.sisId(), st.name(), st.grade(),
                st.schoolId(), settings.schoolName(),
                effectiveDate, DAY_FMT.format(effectiveDate),
                cutoff, plan, todayRequests, pickups, pmRoutes, canSubmit);
    }

    /**
     * Submits a Parent/Student Portal same-day dismissal change request.
     *
     * <p>Enforces:
     * <ul>
     *   <li>{@link PortalAccessService} FERPA Age-18 transfer-of-rights gate (blocks unwaived guardians of 18+ students);</li>
     *   <li>{@code no_contact} / custody-restricted guardian exclusion;</li>
     *   <li>Server-side cutoff enforcement in district timezone ({@code America/Detroit});</li>
     *   <li>Single-Day Bus Passes ({@code targetMode = 'bus'}) NEVER auto-approve (always {@code pending}).</li>
     * </ul>
     */
    public DismissalExceptionSummary submitPortalDismissalChange(
            DataSource ds, long actorUserId, PortalDismissalRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (!access.isModuleEnabled(ds)) {
            throw new SecurityException("Transportation module is disabled.");
        }
        authorizePortalDismissalActor(ds, actorUserId, req.studentId());

        String mode = requireMode(req.targetMode());
        LocalDate effectiveDate = today();
        JdbcClient jdbc = JdbcClient.create(ds);

        long schoolId = jdbc.sql("""
                        SELECT COALESCE(
                            (SELECT TOP (1) e.school_id FROM dbo.enrollments e
                             WHERE e.student_id = ? AND e.is_primary = 1 AND e.end_date IS NULL
                             ORDER BY e.start_date DESC, e.id DESC),
                            (SELECT school_id FROM dbo.students WHERE id = ?)
                        )
                        """)
                .params(req.studentId(), req.studentId())
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + req.studentId()));

        SchoolDismissalSettings settings = loadSchoolSettings(ds, schoolId);
        if (!settings.allowPortalChanges()) {
            throw new IllegalStateException("Online dismissal changes are not enabled for this school.");
        }
        CutoffState cutoff = evaluateCutoff(settings, effectiveDate);
        if (cutoff.pastCutoff()) {
            String phone = settings.deskPhone() != null && !settings.deskPhone().isBlank()
                    ? " Call the Front Desk at " + settings.deskPhone() + "." : " Contact the school Front Desk.";
            throw new IllegalStateException(
                    "Same-day dismissal changes closed at " + cutoff.cutoffTimeLabel() + "." + phone);
        }

        if (MODE_BUS.equals(mode) && (req.routeId() == null || req.routeId() <= 0)) {
            throw new IllegalArgumentException("Select a requested bus route for a single-day bus pass.");
        }
        if (req.pickupGuardianId() != null && req.pickupGuardianId() > 0) {
            assertGuardianMayPickUp(jdbc, req.studentId(), req.pickupGuardianId());
        }
        if (req.pickupPersonName() != null && !req.pickupPersonName().isBlank()) {
            assertPickupNameNotRestricted(jdbc, req.studentId(), req.pickupPersonName().trim());
        }

        // Single-Day Bus Passes NEVER auto-approve!
        boolean autoApprove = !MODE_BUS.equals(mode) && settings.autoApproveNonBusPortalChanges();
        String status = autoApprove ? "approved" : "pending";
        LocalDateTime nowUtc = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);

        long createdId;
        try {
            createdId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.transport_daily_dismissal_exceptions (
                            school_id, student_id, exception_date, target_mode, route_id, stop_id,
                            pickup_guardian_id, pickup_person_name, source, status,
                            submitted_by_user_id, submitted_at, reviewed_by_user_id, reviewed_at,
                            after_cutoff_override, reason_note
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, N'portal', ?, ?, ?, ?, ?, 0, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, schoolId);
                    ps.setLong(2, req.studentId());
                    ps.setDate(3, Date.valueOf(effectiveDate));
                    ps.setString(4, mode);
                    setNullableLong(ps, 5, MODE_BUS.equals(mode) ? req.routeId() : null);
                    setNullableLong(ps, 6, MODE_BUS.equals(mode) && req.stopId() != null && req.stopId() > 0 ? req.stopId() : null);
                    setNullableLong(ps, 7, req.pickupGuardianId() != null && req.pickupGuardianId() > 0 ? req.pickupGuardianId() : null);
                    setNullableString(ps, 8, trimToNull(req.pickupPersonName(), 200));
                    ps.setString(9, status);
                    ps.setLong(10, actorUserId);
                    ps.setTimestamp(11, Timestamp.valueOf(nowUtc));
                    setNullableLong(ps, 12, autoApprove ? actorUserId : null);
                    if (autoApprove) {
                        ps.setTimestamp(13, Timestamp.valueOf(nowUtc));
                    } else {
                        ps.setNull(13, Types.TIMESTAMP);
                    }
                    setNullableString(ps, 14, trimToNull(req.reasonNote(), 500));
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to submit portal dismissal change", e);
        }

        return loadExceptionById(jdbc, createdId, settings.aftercareLabel())
                .orElseThrow(() -> new IllegalStateException("Portal dismissal exception missing: " + createdId));
    }

    // ---- 8. Pre-Trip / Depot bus_driver Route-Only View (Zero Tier-3 Data!) ----------------------------

    public DriverDepotView loadDriverDepotView(DataSource ds, long driverUserId, Long requestedRouteId) {
        Objects.requireNonNull(ds, "ds");
        DeskAccess desk = access.deskAccessFor(ds, driverUserId);
        if (!desk.moduleEnabled() || !desk.canViewDriverRoster()) {
            throw new SecurityException("Not authorized to open the pre-trip Driver Route Roster.");
        }
        if (requestedRouteId != null && requestedRouteId > 0 && !desk.assignedRouteIds().contains(requestedRouteId)) {
            throw new SecurityException("Driver is not assigned to route " + requestedRouteId);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate effectiveDate = today();
        boolean healthEnabled = access.isHealthModuleEnabled(ds);
        boolean disciplineEnabled = Boolean.TRUE.equals(jdbc.sql(
                        "SELECT enabled FROM dbo.district_modules WHERE module_key = N'discipline'")
                .query(Boolean.class).optional().orElse(false));

        List<RouteSummary> assignedRoutes = new ArrayList<>();
        for (Long routeId : desk.assignedRouteIds()) {
            loadRouteSummary(jdbc, routeId).ifPresent(assignedRoutes::add);
        }

        DriverDepotRosterView activeRoster = null;
        if (!assignedRoutes.isEmpty()) {
            long targetRouteId = (requestedRouteId != null && requestedRouteId > 0)
                    ? requestedRouteId
                    : assignedRoutes.getFirst().id();
            RouteSummary targetRoute = assignedRoutes.stream()
                    .filter(r -> r.id() == targetRouteId)
                    .findFirst()
                    .orElse(assignedRoutes.getFirst());
            activeRoster = buildDriverDepotRoster(jdbc, targetRoute, effectiveDate, healthEnabled);
        }

        return new DriverDepotView(effectiveDate, disciplineEnabled, assignedRoutes, activeRoster);
    }

    // ---- Internal Core Resolution Engine ---------------------------------------------------------------

    private List<ResolvedDismissalPlan> resolvePlansForStudents(
            JdbcClient jdbc,
            long schoolId,
            LocalDate date,
            SchoolDismissalSettings settings,
            List<Long> studentIds) {
        if (studentIds == null || studentIds.isEmpty()) {
            return List.of();
        }
        int weekdayBit = TransportationModels.dayBitFor(date.getDayOfWeek());
        long schoolYearId = currentSchoolYearId(jdbc);

        // 1. Base student info & profile defaults
        record BaseStudent(
                long id, String sisId, String lastName, String firstName, String gradeLevel,
                String defaultPmMode, String carlineTag, boolean handToHand, String accommJson) {}
        Map<Long, BaseStudent> studentMap = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT st.id, st.sis_id, st.last_name, st.first_name, st.grade_level,
                               ISNULL(stp.default_pm_mode, N'carline') AS default_pm_mode,
                               ISNULL(stp.carline_tag_code, N'') AS carline_tag_code,
                               ISNULL(stp.hand_to_hand_required, CAST(0 AS BIT)) AS hand_to_hand_required,
                               ISNULL(stp.accommodation_flags_json, N'[]') AS accommodation_flags_json
                        FROM dbo.students AS st
                        LEFT JOIN dbo.student_transport_profiles AS stp
                            ON stp.student_id = st.id AND stp.school_year_id = :yr
                        WHERE st.id IN (:ids)
                        ORDER BY st.last_name, st.first_name, st.id
                        """)
                .param("yr", schoolYearId)
                .param("ids", studentIds)
                .query((rs, n) -> {
                    BaseStudent b = new BaseStudent(
                            rs.getLong("id"), rs.getString("sis_id"), rs.getString("last_name"),
                            rs.getString("first_name"), rs.getString("grade_level"),
                            rs.getString("default_pm_mode"), rs.getString("carline_tag_code"),
                            rs.getBoolean("hand_to_hand_required"), rs.getString("accommodation_flags_json"));
                    studentMap.put(b.id(), b);
                    return null;
                })
                .list();

        if (studentMap.isEmpty()) {
            return List.of();
        }

        // 2. Homeroom label per student
        record HrInfo(Long sectionId, String label) {}
        Map<Long, HrInfo> homeroomByStudent = new HashMap<>();
        jdbc.sql("""
                        SELECT ss.student_id, s.id AS section_id,
                               COALESCE(u.display_name, (c.title COLLATE DATABASE_DEFAULT) + N' ' + (s.section_number COLLATE DATABASE_DEFAULT)) AS hr_label,
                               ISNULL(bp.is_homeroom, CAST(0 AS BIT)) AS is_hr,
                               bp.ends_at
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.sections AS s ON s.id = ss.section_id AND s.active = 1
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        LEFT JOIN dbo.section_teachers AS st
                            ON st.section_id = s.id AND st.active = 1 AND st.teacher_role = N'primary'
                        LEFT JOIN dbo.users AS u ON u.id = st.user_id
                        WHERE ss.student_id IN (:ids)
                          AND ss.status = N'active'
                          AND ss.start_date <= :day
                          AND (ss.end_date IS NULL OR ss.end_date >= :day)
                        ORDER BY ISNULL(bp.is_homeroom, CAST(0 AS BIT)) DESC, bp.ends_at DESC, s.id ASC
                        """)
                .param("ids", studentIds)
                .param("day", Date.valueOf(date))
                .query((rs, n) -> {
                    homeroomByStudent.putIfAbsent(
                            rs.getLong("student_id"),
                            new HrInfo(rs.getLong("section_id"), rs.getString("hr_label")));
                    return null;
                })
                .list();

        // 3. Reconciled early departures & absences (V019, V017 neutral label, V007)
        Set<Long> frontDeskEarly = new LinkedHashSet<>(jdbc.sql("""
                        SELECT sio.student_id
                        FROM dbo.student_sign_in_out_logs AS sio
                        WHERE sio.student_id IN (:ids)
                          AND sio.log_date = :day
                          AND sio.direction = N'early_dismissal'
                          AND NOT EXISTS (
                              SELECT 1 FROM dbo.student_sign_in_out_logs AS ret
                              WHERE ret.student_id = sio.student_id
                                AND ret.log_date = sio.log_date
                                AND ret.direction = N'late_arrival'
                                AND ret.recorded_at > sio.recorded_at
                          )
                        """)
                .param("ids", studentIds).param("day", Date.valueOf(date)).query(Long.class).list());

        Set<Long> healthSentHome = new LinkedHashSet<>(jdbc.sql("""
                        SELECT student_id FROM dbo.health_clinic_visits
                        WHERE student_id IN (:ids)
                          AND visit_date = :day
                          AND status IN (N'sent_home', N'ems_transport')
                        """)
                .param("ids", studentIds).param("day", Date.valueOf(date)).query(Long.class).list());

        Set<Long> absentToday = new LinkedHashSet<>(jdbc.sql("""
                        SELECT student_id FROM dbo.daily_attendances
                        WHERE student_id IN (:ids)
                          AND attendance_date = :day
                          AND daily_status IN (N'absent_excused', N'absent_unexcused')
                        """)
                .param("ids", studentIds).param("day", Date.valueOf(date)).query(Long.class).list());

        // 4. Approved same-day exceptions (Tier 1 after-cutoff override vs Tier 2 before-cutoff portal/staff)
        record ApprovedEx(
                long id, long studentId, String targetMode, Long routeId, String routeCode, String busNumber,
                Long stopId, String stopDesc, LocalTime stopTime, String busPassCode,
                Long pickupGuardianId, String pickupName, String source, boolean afterCutoffOverride) {}
        Map<Long, ApprovedEx> tier1OverrideByStudent = new HashMap<>();
        Map<Long, ApprovedEx> tier2ChangeByStudent = new HashMap<>();
        jdbc.sql("""
                        SELECT ex.id, ex.student_id, ex.target_mode, ex.route_id, tr.route_code, tr.bus_number,
                               ex.stop_id, ts.description AS stop_desc, ts.scheduled_time, ex.bus_pass_code,
                               ex.pickup_guardian_id,
                               COALESCE(ex.pickup_person_name,
                                        NULLIF(LTRIM(RTRIM(COALESCE(g.first_name, N'') + N' ' + COALESCE(g.last_name, N''))), N'')) AS pickup_name,
                               ex.source, ex.after_cutoff_override
                        FROM dbo.transport_daily_dismissal_exceptions AS ex
                        LEFT JOIN dbo.transport_routes AS tr ON tr.id = ex.route_id
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = ex.stop_id
                        LEFT JOIN dbo.guardians AS g ON g.id = ex.pickup_guardian_id
                        WHERE ex.student_id IN (:ids)
                          AND ex.exception_date = :day
                          AND ex.status = N'approved'
                        ORDER BY ex.after_cutoff_override DESC, ex.reviewed_at DESC, ex.id DESC
                        """)
                .param("ids", studentIds)
                .param("day", Date.valueOf(date))
                .query((rs, n) -> {
                    long rId = rs.getLong("route_id");
                    Long routeId = rs.wasNull() ? null : rId;
                    long sId = rs.getLong("stop_id");
                    Long stopId = rs.wasNull() ? null : sId;
                    long gId = rs.getLong("pickup_guardian_id");
                    Long guardianId = rs.wasNull() ? null : gId;
                    Time t = rs.getTime("scheduled_time");
                    ApprovedEx ex = new ApprovedEx(
                            rs.getLong("id"), rs.getLong("student_id"), rs.getString("target_mode"),
                            routeId, rs.getString("route_code"), rs.getString("bus_number"),
                            stopId, rs.getString("stop_desc"), t != null ? t.toLocalTime() : null,
                            rs.getString("bus_pass_code"), guardianId, rs.getString("pickup_name"),
                            rs.getString("source"), rs.getBoolean("after_cutoff_override"));
                    if (ex.afterCutoffOverride() && "staff".equalsIgnoreCase(ex.source())) {
                        tier1OverrideByStudent.putIfAbsent(ex.studentId(), ex);
                    } else {
                        tier2ChangeByStudent.putIfAbsent(ex.studentId(), ex);
                    }
                    return null;
                })
                .list();

        // 5. Active PM bus assignments (Tier 3 dated calendar exception, Tier 4 weekday standing plan, Tier 5 full-week PM route)
        record PmAssign(
                long studentId, long routeId, String routeCode, String busNumber,
                Long stopId, String stopDesc, LocalTime stopTime, int daysMask,
                LocalDate effectiveFrom, LocalDate effectiveTo) {}
        Map<Long, List<PmAssign>> pmAssignsByStudent = new HashMap<>();
        jdbc.sql("""
                        SELECT sta.student_id, sta.route_id, tr.route_code, tr.bus_number,
                               sta.stop_id, ts.description AS stop_desc, ts.scheduled_time,
                               sta.days_mask, sta.effective_from, sta.effective_to
                        FROM dbo.student_transport_assignments AS sta
                        JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id AND tr.active = 1
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = sta.stop_id
                        WHERE sta.student_id IN (:ids)
                          AND sta.school_year_id = :yr
                          AND sta.leg_type = N'pm'
                          AND sta.active = 1
                          AND sta.effective_from <= :day
                          AND (sta.effective_to IS NULL OR sta.effective_to >= :day)
                        ORDER BY sta.effective_from DESC, sta.id DESC
                        """)
                .param("ids", studentIds)
                .param("yr", schoolYearId)
                .param("day", Date.valueOf(date))
                .query((rs, n) -> {
                    long sId = rs.getLong("stop_id");
                    Long stopId = rs.wasNull() ? null : sId;
                    Time t = rs.getTime("scheduled_time");
                    Date effTo = rs.getDate("effective_to");
                    PmAssign a = new PmAssign(
                            rs.getLong("student_id"), rs.getLong("route_id"),
                            rs.getString("route_code"), rs.getString("bus_number"),
                            stopId, rs.getString("stop_desc"), t != null ? t.toLocalTime() : null,
                            rs.getInt("days_mask"),
                            rs.getDate("effective_from").toLocalDate(),
                            effTo != null ? effTo.toLocalDate() : null);
                    pmAssignsByStudent.computeIfAbsent(a.studentId(), k -> new ArrayList<>()).add(a);
                    return null;
                })
                .list();

        // 6. Live Release / Boarded / Undo state from dbo.record_changes
        Map<Long, LiveEventRow> liveEventByStudent = loadLiveEventsForDate(jdbc, studentIds, date);

        // 7. Authorized pickup contacts & custody / do-not-release flags
        Map<Long, List<AuthorizedPickupContact>> pickupsByStudent = loadAuthorizedPickupsBatch(jdbc, studentIds);

        List<ResolvedDismissalPlan> out = new ArrayList<>(studentMap.size());
        for (BaseStudent st : studentMap.values()) {
            List<PmAssign> studentPm = pmAssignsByStudent.getOrDefault(st.id(), List.of());
            PmAssign tier3Dated = null;
            PmAssign tier4Standing = null;
            PmAssign tier5FullPm = null;
            for (PmAssign a : studentPm) {
                boolean matchesDay = weekdayBit == 0 || (a.daysMask() & weekdayBit) != 0;
                if (!matchesDay) {
                    continue;
                }
                if (a.effectiveTo() != null && tier3Dated == null) {
                    tier3Dated = a;
                } else if (a.effectiveTo() == null && a.daysMask() < TransportationModels.DAYS_ALL && tier4Standing == null) {
                    tier4Standing = a;
                } else if (a.effectiveTo() == null && tier5FullPm == null) {
                    tier5FullPm = a;
                }
            }

            // Baseline label (what the student normally does without today's exception/early departure)
            PmAssign baselinePm = tier3Dated != null ? tier3Dated : (tier4Standing != null ? tier4Standing : tier5FullPm);
            String baselineLabel = baselinePm != null
                    ? "PM Bus " + (baselinePm.busNumber() != null ? baselinePm.busNumber() : baselinePm.routeCode())
                    : DailyDismissalModels.labelForMode(st.defaultPmMode(), settings.aftercareLabel());

            int tier;
            String mode;
            Long routeId = null;
            String routeCode = null;
            String busNumber = null;
            Long stopId = null;
            String stopDesc = null;
            LocalTime stopTime = null;
            Long exceptionId = null;
            String exceptionSource = null;
            boolean afterCutoff = false;
            String busPassCode = null;
            Long pickupGuardianId = null;
            String pickupName = null;
            boolean changedToday = false;
            boolean departed = false;
            String departureBadge = null;

            ApprovedEx tier1 = tier1OverrideByStudent.get(st.id());
            ApprovedEx tier2 = tier2ChangeByStudent.get(st.id());

            if (frontDeskEarly.contains(st.id())) {
                tier = TIER_RECONCILED_DEPARTURE;
                mode = MODE_LEFT_EARLY_FRONT_DESK;
                departed = true;
                departureBadge = "Left early · Front Desk";
            } else if (healthSentHome.contains(st.id())) {
                tier = TIER_RECONCILED_DEPARTURE;
                mode = MODE_SENT_HOME_HEALTH;
                departed = true;
                departureBadge = "Sent home · Health";
            } else if (absentToday.contains(st.id())) {
                tier = TIER_RECONCILED_DEPARTURE;
                mode = MODE_ABSENT_TODAY;
                departed = true;
                departureBadge = "Absent today";
            } else if (tier1 != null) {
                tier = TIER_FRONT_DESK_AFTER_CUTOFF_OVERRIDE;
                mode = tier1.targetMode();
                routeId = tier1.routeId();
                routeCode = tier1.routeCode();
                busNumber = tier1.busNumber();
                stopId = tier1.stopId();
                stopDesc = tier1.stopDesc();
                stopTime = tier1.stopTime();
                exceptionId = tier1.id();
                exceptionSource = tier1.source();
                afterCutoff = true;
                busPassCode = tier1.busPassCode();
                pickupGuardianId = tier1.pickupGuardianId();
                pickupName = tier1.pickupName();
                changedToday = true;
            } else if (tier2 != null) {
                tier = TIER_PORTAL_SAME_DAY_CHANGE;
                mode = tier2.targetMode();
                routeId = tier2.routeId();
                routeCode = tier2.routeCode();
                busNumber = tier2.busNumber();
                stopId = tier2.stopId();
                stopDesc = tier2.stopDesc();
                stopTime = tier2.stopTime();
                exceptionId = tier2.id();
                exceptionSource = tier2.source();
                afterCutoff = false;
                busPassCode = tier2.busPassCode();
                pickupGuardianId = tier2.pickupGuardianId();
                pickupName = tier2.pickupName();
                changedToday = true;
            } else if (tier3Dated != null) {
                tier = TIER_DATED_CALENDAR_EXCEPTION;
                mode = MODE_BUS;
                routeId = tier3Dated.routeId();
                routeCode = tier3Dated.routeCode();
                busNumber = tier3Dated.busNumber();
                stopId = tier3Dated.stopId();
                stopDesc = tier3Dated.stopDesc();
                stopTime = tier3Dated.stopTime();
            } else if (tier4Standing != null) {
                tier = TIER_WEEKDAY_STANDING_PLAN;
                mode = MODE_BUS;
                routeId = tier4Standing.routeId();
                routeCode = tier4Standing.routeCode();
                busNumber = tier4Standing.busNumber();
                stopId = tier4Standing.stopId();
                stopDesc = tier4Standing.stopDesc();
                stopTime = tier4Standing.stopTime();
            } else if (tier5FullPm != null) {
                tier = TIER_ACTIVE_PM_BUS_ROUTE;
                mode = MODE_BUS;
                routeId = tier5FullPm.routeId();
                routeCode = tier5FullPm.routeCode();
                busNumber = tier5FullPm.busNumber();
                stopId = tier5FullPm.stopId();
                stopDesc = tier5FullPm.stopDesc();
                stopTime = tier5FullPm.stopTime();
            } else {
                tier = TIER_SCHOOL_DEFAULT_MODE;
                mode = (st.defaultPmMode() == null || st.defaultPmMode().isBlank())
                        ? MODE_CARLINE : st.defaultPmMode();
            }

            List<AuthorizedPickupContact> pickups = pickupsByStudent.getOrDefault(st.id(), List.of());
            boolean hasDoNotRelease = pickups.stream().anyMatch(AuthorizedPickupContact::custodyRestricted);
            if (pickupName == null || pickupName.isBlank()) {
                pickupName = pickups.stream()
                        .filter(c -> !c.custodyRestricted())
                        .map(AuthorizedPickupContact::name)
                        .findFirst()
                        .orElse(null);
            }

            HrInfo hr = homeroomByStudent.get(st.id());
            LiveEventRow ev = liveEventByStudent.get(st.id());
            String liveState = ev != null ? ev.status() : STATE_WAITING;

            out.add(new ResolvedDismissalPlan(
                    st.id(),
                    st.sisId(),
                    st.lastName() + ", " + st.firstName(),
                    st.gradeLevel(),
                    schoolId,
                    hr != null ? hr.sectionId() : null,
                    hr != null ? hr.label() : "Unassigned",
                    date,
                    tier,
                    DailyDismissalModels.labelForTier(tier),
                    mode,
                    DailyDismissalModels.labelForMode(mode, settings.aftercareLabel()),
                    routeId,
                    routeCode,
                    busNumber,
                    stopId,
                    stopDesc,
                    stopTime,
                    st.carlineTag(),
                    st.handToHand(),
                    parseStringList(st.accommJson()),
                    exceptionId,
                    exceptionSource,
                    afterCutoff,
                    busPassCode,
                    pickupGuardianId,
                    pickupName,
                    baselineLabel,
                    changedToday,
                    departed,
                    departureBadge,
                    liveState,
                    ev != null ? ev.timeLabel() : null,
                    ev != null ? ev.actorName() : null,
                    hasDoNotRelease,
                    pickups));
        }

        return out;
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private List<CarRiderQueueGroup> buildCarRiderGroups(
            List<ResolvedDismissalPlan> allPlans, String searchQuery, boolean waitingOnly) {
        String q = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);
        Map<String, List<ResolvedDismissalPlan>> byKey = new LinkedHashMap<>();

        for (ResolvedDismissalPlan p : allPlans) {
            if (!p.isCarRider()) {
                continue;
            }
            if (waitingOnly && STATE_RELEASED.equals(p.liveState())) {
                continue;
            }
            if (!q.isEmpty()) {
                boolean matchesTag = p.carlineTagCode() != null && p.carlineTagCode().toLowerCase(Locale.ROOT).contains(q);
                boolean matchesName = p.studentDisplayName().toLowerCase(Locale.ROOT).contains(q);
                boolean matchesSis = p.sisId() != null && p.sisId().toLowerCase(Locale.ROOT).contains(q);
                if (!matchesTag && !matchesName && !matchesSis) {
                    continue;
                }
            }
            String key = (p.carlineTagCode() != null && !p.carlineTagCode().isBlank())
                    ? "TAG:" + p.carlineTagCode().trim().toUpperCase(Locale.ROOT)
                    : "STU:" + p.studentId();
            byKey.computeIfAbsent(key, k -> new ArrayList<>()).add(p);
        }

        List<CarRiderQueueGroup> groups = new ArrayList<>();
        for (var entry : byKey.entrySet()) {
            List<ResolvedDismissalPlan> list = entry.getValue();
            boolean hasTag = entry.getKey().startsWith("TAG:");
            String tagCode = hasTag ? entry.getKey().substring(4) : "";
            boolean allRel = list.stream().allMatch(s -> STATE_RELEASED.equals(s.liveState()));
            boolean anyChanged = list.stream().anyMatch(ResolvedDismissalPlan::changedToday);
            boolean anyH2h = list.stream().anyMatch(ResolvedDismissalPlan::handToHandRequired);
            boolean anyDnr = list.stream().anyMatch(ResolvedDismissalPlan::hasDoNotReleaseContact);
            groups.add(new CarRiderQueueGroup(tagCode, hasTag, list, allRel, anyChanged, anyH2h, anyDnr));
        }
        groups.sort(Comparator.comparing(CarRiderQueueGroup::allReleased)
                .thenComparing(g -> g.hasHangtag() ? 0 : 1)
                .thenComparing(CarRiderQueueGroup::hangtagCode));
        return groups;
    }

    private List<BusRouteQueueSummary> buildBusRouteSummaries(
            JdbcClient jdbc, long schoolId, LocalDate date, List<ResolvedDismissalPlan> allPlans) {
        List<RouteSummary> pmRoutes = loadSchoolPmRoutes(jdbc, schoolId);
        Map<Long, Set<Long>> baselineRidersByRoute = loadBaselinePmRidersByRoute(jdbc, schoolId, date);

        List<BusRouteQueueSummary> summaries = new ArrayList<>();
        for (RouteSummary route : pmRoutes) {
            int activeCount = 0;
            int boardedCount = 0;
            int busPassCount = 0;
            Set<Long> activeIds = new LinkedHashSet<>();

            for (ResolvedDismissalPlan p : allPlans) {
                if (p.isBusRider() && p.routeId() != null && p.routeId().equals(route.id())) {
                    activeCount++;
                    activeIds.add(p.studentId());
                    if (STATE_BOARDED.equals(p.liveState())) {
                        boardedCount++;
                    }
                    if (p.busPassCode() != null && !p.busPassCode().isBlank()) {
                        busPassCount++;
                    }
                }
            }
            Set<Long> baselineIds = baselineRidersByRoute.getOrDefault(route.id(), Set.of());
            int removedCount = 0;
            for (Long bId : baselineIds) {
                if (!activeIds.contains(bId)) {
                    removedCount++;
                }
            }
            summaries.add(new BusRouteQueueSummary(
                    route.id(), route.routeCode(), route.routeName(), route.busNumber(),
                    activeCount, boardedCount, busPassCount, removedCount));
        }
        return summaries;
    }

    private BusLoadingQueueView buildBusLoadingQueue(
            JdbcClient jdbc,
            long schoolId,
            LocalDate date,
            long routeId,
            List<BusRouteQueueSummary> summaries,
            List<ResolvedDismissalPlan> allPlans) {
        BusRouteQueueSummary summary = summaries.stream()
                .filter(s -> s.routeId() == routeId)
                .findFirst().orElse(summaries.getFirst());

        List<ResolvedDismissalPlan> addedViaBusPass = new ArrayList<>();
        List<ResolvedDismissalPlan> scheduledRiders = new ArrayList<>();
        Set<Long> activeIds = new LinkedHashSet<>();
        Map<Long, ResolvedDismissalPlan> planByStudent = new HashMap<>();

        for (ResolvedDismissalPlan p : allPlans) {
            planByStudent.put(p.studentId(), p);
            if (p.isBusRider() && p.routeId() != null && p.routeId().equals(routeId)) {
                activeIds.add(p.studentId());
                if (p.busPassCode() != null && !p.busPassCode().isBlank()) {
                    addedViaBusPass.add(p);
                } else {
                    scheduledRiders.add(p);
                }
            }
        }

        Set<Long> baselineIds = loadBaselinePmRidersByRoute(jdbc, schoolId, date).getOrDefault(routeId, Set.of());
        List<ResolvedDismissalPlan> removedToday = new ArrayList<>();
        for (Long bId : baselineIds) {
            if (!activeIds.contains(bId) && planByStudent.containsKey(bId)) {
                removedToday.add(planByStudent.get(bId));
            }
        }

        scheduledRiders.sort(Comparator.comparing(ResolvedDismissalPlan::isCompleted)
                .thenComparing(ResolvedDismissalPlan::studentDisplayName));
        addedViaBusPass.sort(Comparator.comparing(ResolvedDismissalPlan::isCompleted)
                .thenComparing(ResolvedDismissalPlan::studentDisplayName));

        return new BusLoadingQueueView(summary, addedViaBusPass, scheduledRiders, removedToday);
    }

    private DriverDepotRosterView buildDriverDepotRoster(
            JdbcClient jdbc, RouteSummary route, LocalDate date, boolean healthEnabled) {
        int weekdayBit = TransportationModels.dayBitFor(date.getDayOfWeek());
        record RawRider(
                long studentId, String sisId, String lastName, String firstName, String gradeLevel,
                String schoolName, Long stopId, Integer stopSeq, String stopDesc, LocalTime stopTime,
                int daysMask, boolean handToHand, String accommJson, boolean busPass, String busPassCode) {}

        List<RawRider> scheduled = jdbc.sql("""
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
                .params(route.id(), Date.valueOf(date), Date.valueOf(date))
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
                            rs.getString("accommodation_flags_json"), false, null);
                })
                .list();

        List<RawRider> passRiders = "pm".equalsIgnoreCase(route.legType()) ? jdbc.sql("""
                        SELECT ex.student_id, st.sis_id, st.last_name, st.first_name, st.grade_level,
                               sc.name AS school_name, ex.stop_id, ts.stop_sequence, ts.description AS stop_desc,
                               ts.scheduled_time,
                               ISNULL(stp.hand_to_hand_required, CAST(0 AS BIT)) AS hand_to_hand_required,
                               ISNULL(stp.accommodation_flags_json, N'[]') AS accommodation_flags_json,
                               ex.bus_pass_code
                        FROM dbo.transport_daily_dismissal_exceptions AS ex
                        JOIN dbo.students AS st ON st.id = ex.student_id
                        JOIN dbo.schools AS sc ON sc.id = st.school_id
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = ex.stop_id
                        LEFT JOIN dbo.student_transport_profiles AS stp
                            ON stp.student_id = ex.student_id AND stp.school_year_id = ?
                        WHERE ex.route_id = ?
                          AND ex.exception_date = ?
                          AND ex.status = N'approved'
                          AND ex.target_mode = N'bus'
                        ORDER BY ISNULL(ts.stop_sequence, 9999), st.last_name, st.first_name
                        """)
                .params(route.schoolYearId(), route.id(), Date.valueOf(date))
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
                            weekdayBit == 0 ? 31 : weekdayBit, rs.getBoolean("hand_to_hand_required"),
                            rs.getString("accommodation_flags_json"), true, rs.getString("bus_pass_code"));
                })
                .list() : List.of();

        Set<Long> excludedPm = "pm".equalsIgnoreCase(route.legType()) ? loadExcludedPmStudentIds(jdbc, date) : Set.of();

        List<DriverDepotRiderRow> addedToday = new ArrayList<>();
        List<DriverDepotRiderRow> removedToday = new ArrayList<>();
        List<DriverDepotRiderRow> allRiders = new ArrayList<>();
        Set<Long> seenIds = new LinkedHashSet<>();

        for (RawRider r : passRiders) {
            if (excludedPm.contains(r.studentId())) {
                continue;
            }
            seenIds.add(r.studentId());
            DriverDepotRiderRow row = buildDriverDepotRow(
                    jdbc, r.studentId(), r.sisId(), r.lastName(), r.firstName(), r.gradeLevel(), r.schoolName(),
                    r.stopId(), r.stopSeq(), r.stopDesc(), r.stopTime(), r.daysMask(), r.handToHand(),
                    r.accommJson(), true, r.busPassCode(), false, healthEnabled);
            addedToday.add(row);
            allRiders.add(row);
        }

        for (RawRider r : scheduled) {
            if (seenIds.contains(r.studentId())) {
                continue;
            }
            boolean removed = excludedPm.contains(r.studentId());
            DriverDepotRiderRow row = buildDriverDepotRow(
                    jdbc, r.studentId(), r.sisId(), r.lastName(), r.firstName(), r.gradeLevel(), r.schoolName(),
                    r.stopId(), r.stopSeq(), r.stopDesc(), r.stopTime(), r.daysMask(), r.handToHand(),
                    r.accommJson(), false, null, removed, healthEnabled);
            if (removed) {
                removedToday.add(row);
            }
            allRiders.add(row);
        }

        int activeCount = (int) allRiders.stream().filter(r -> !r.removedToday()).count();
        return new DriverDepotRosterView(
                route, date, addedToday, removedToday, allRiders, activeCount, removedToday.size());
    }

    private DriverDepotRiderRow buildDriverDepotRow(
            JdbcClient jdbc,
            long studentId,
            String sisId,
            String lastName,
            String firstName,
            String gradeLevel,
            String schoolName,
            Long stopId,
            Integer stopSeq,
            String stopDesc,
            LocalTime stopTime,
            int daysMask,
            boolean handToHand,
            String accommJson,
            boolean busPass,
            String busPassCode,
            boolean removedToday,
            boolean healthEnabled) {
        List<String> flags = parseStringList(accommJson);
        List<TransportHealthAlertChip> alerts = healthEnabled
                ? loadTransportHealthAlerts(jdbc, studentId) : List.of();
        List<AuthorizedPickupContact> pickups = handToHand
                ? loadAuthorizedPickupContacts(jdbc, studentId) : List.of();
        String badge = removedToday ? "Not riding today"
                : (busPass ? "Bus pass " + safeStr(busPassCode) : "Scheduled");
        return new DriverDepotRiderRow(
                studentId, sisId, lastName + ", " + firstName, gradeLevel, schoolName,
                stopId, stopSeq, stopDesc, stopTime, TransportationModels.formatDaysMask(daysMask),
                handToHand, busPass, busPassCode, removedToday, badge, flags, alerts, pickups);
    }

    private AccessDecision authorizePortalDismissalActor(DataSource ds, long actorUserId, long studentId) {
        AccessDecision decision = portalAccess.authorizeStudentAccess(ds, actorUserId, studentId);
        if (!decision.allowed()) {
            throw new SecurityException("Not authorized to access portal dismissal for student " + studentId
                    + " (" + decision.status() + ").");
        }
        if (decision.viewerRole() == ViewerRole.GUARDIAN) {
            if (decision.custodyRestricted()) {
                throw new SecurityException("Guardian contact restrictions prohibit portal dismissal changes.");
            }
            if (decision.guardianId() != null) {
                assertGuardianMayPickUp(JdbcClient.create(ds), studentId, decision.guardianId());
            }
        }
        return decision;
    }

    private void assertGuardianMayPickUp(JdbcClient jdbc, long studentId, long guardianId) {
        Optional<String> flagsOpt = jdbc.sql("""
                        SELECT sg.flags_json
                        FROM dbo.student_guardians AS sg
                        WHERE sg.student_id = ? AND sg.guardian_id = ? AND sg.ended_at IS NULL
                        """)
                .params(studentId, guardianId)
                .query(String.class)
                .optional();
        if (flagsOpt.isEmpty()) {
            throw new SecurityException("Guardian is not actively linked to student " + studentId);
        }
        String flagsJson = flagsOpt.get();
        if (isGuardianPickupBlocked(flagsJson)) {
            throw new SecurityException(
                    "Release blocked: guardian is marked no_contact or do_not_release for student " + studentId);
        }
    }

    private void assertPickupNameNotRestricted(JdbcClient jdbc, long studentId, String pickupPersonName) {
        String normalized = pickupPersonName.trim().toLowerCase(Locale.ROOT);
        List<AuthorizedPickupContact> contacts = loadAuthorizedPickupContacts(jdbc, studentId);
        for (AuthorizedPickupContact c : contacts) {
            if (c.custodyRestricted() && c.name() != null
                    && c.name().trim().toLowerCase(Locale.ROOT).equals(normalized)) {
                throw new SecurityException(
                        "Release blocked: pickup person matches a no_contact or do_not_release guardian.");
            }
        }
    }

    static boolean isGuardianPickupBlocked(String flagsJson) {
        if (OutreachComplianceGuard.hasMalformedFlags(flagsJson)
                || OutreachComplianceGuard.hasCustodyRestriction(flagsJson)) {
            return true;
        }
        if (flagsJson == null || flagsJson.isBlank()) {
            return false;
        }
        String lower = flagsJson.toLowerCase(Locale.ROOT);
        return lower.contains("no_contact")
                || lower.contains("do_not_release")
                || lower.contains("custody_restriction");
    }

    private TransitionResult recordLiveTransition(
            DataSource ds,
            long actorUserId,
            long studentId,
            LocalDate date,
            String newState,
            String mode,
            Long routeId,
            Long pickupGuardianId,
            String pickupPersonName) {
        String colName = "dismissal:" + date;
        JdbcClient jdbc = JdbcClient.create(ds);
        String prevState = jdbc.sql("""
                        SELECT TOP (1) new_value FROM dbo.record_changes
                        WHERE table_name = ? AND record_id = ? AND column_name = ?
                        ORDER BY id DESC
                        """)
                .params(EVENT_TABLE, studentId, colName)
                .query(String.class)
                .optional()
                .map(DailyDismissalService::extractStatusFromEventJson)
                .orElse(STATE_WAITING);

        Instant now = clock.instant();
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        String timeLabel = TIME_FMT.format(ZonedDateTime.ofInstant(now, districtZone));
        String actorName = jdbc.sql("SELECT display_name FROM dbo.users WHERE id = ?")
                .param(actorUserId).query(String.class).optional().orElse("Staff");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", newState);
        if (mode != null) payload.put("mode", mode);
        if (routeId != null && routeId > 0) payload.put("routeId", routeId);
        if (pickupGuardianId != null && pickupGuardianId > 0) payload.put("pickupGuardianId", pickupGuardianId);
        if (pickupPersonName != null) payload.put("pickupPersonName", pickupPersonName);
        payload.put("actor", actorName);
        payload.put("at", now.toString());
        String newValueJson = JSON.writeValueAsString(payload);
        String op = STATE_WAITING.equals(newState) ? "UPDATE" : "INSERT";

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.record_changes (
                            table_name, record_id, operation, column_name, old_value, new_value, actor_user_id, changed_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    ps.setString(1, EVENT_TABLE);
                    ps.setLong(2, studentId);
                    ps.setString(3, op);
                    ps.setString(4, colName);
                    ps.setString(5, prevState);
                    ps.setString(6, newValueJson);
                    ps.setLong(7, actorUserId);
                    ps.setTimestamp(8, Timestamp.valueOf(nowUtc));
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record dismissal transition", e);
        }

        return new TransitionResult(studentId, date, newState, timeLabel, actorName);
    }

    private record LiveEventRow(String status, String timeLabel, String actorName) {}

    private Map<Long, LiveEventRow> loadLiveEventsForDate(
            JdbcClient jdbc, List<Long> studentIds, LocalDate date) {
        String colName = "dismissal:" + date;
        Map<Long, LiveEventRow> out = new HashMap<>();
        jdbc.sql("""
                        SELECT rc.record_id, rc.new_value, rc.changed_at, u.display_name AS actor_name
                        FROM dbo.record_changes AS rc
                        LEFT JOIN dbo.users AS u ON u.id = rc.actor_user_id
                        WHERE rc.table_name = :tbl
                          AND rc.column_name = :col
                          AND rc.record_id IN (:ids)
                        ORDER BY rc.id DESC
                        """)
                .param("tbl", EVENT_TABLE)
                .param("col", colName)
                .param("ids", studentIds)
                .query((rs, n) -> {
                    long sid = rs.getLong("record_id");
                    if (!out.containsKey(sid)) {
                        String raw = rs.getString("new_value");
                        String status = extractStatusFromEventJson(raw);
                        LocalDateTime dt = rs.getObject("changed_at", LocalDateTime.class);
                        String timeLbl = dt == null ? null
                                : TIME_FMT.format(ZonedDateTime.ofInstant(dt.toInstant(ZoneOffset.UTC), districtZone));
                        out.put(sid, new LiveEventRow(status, timeLbl, rs.getString("actor_name")));
                    }
                    return null;
                })
                .list();
        return out;
    }

    private static String extractStatusFromEventJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return STATE_WAITING;
        }
        try {
            Map<String, Object> m = JSON.readValue(raw, MAP_TYPE);
            Object s = m.get("status");
            return s != null ? s.toString() : STATE_WAITING;
        } catch (RuntimeException e) {
            return raw.trim();
        }
    }

    private String generateNextBusPassCode(Connection conn, LocalDate date) throws SQLException {
        String prefix = "BUS-" + PASS_DATE_FMT.format(date) + "-";
        int seq = 1;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*) FROM dbo.transport_daily_dismissal_exceptions
                WHERE exception_date = ? AND bus_pass_code IS NOT NULL
                """)) {
            ps.setDate(1, Date.valueOf(date));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    seq = rs.getInt(1) + 1;
                }
            }
        }
        for (int attempt = 0; attempt < 50; attempt++) {
            String candidate = prefix + String.format(Locale.US, "%03d", seq + attempt);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM dbo.transport_daily_dismissal_exceptions WHERE bus_pass_code = ?")) {
                ps.setString(1, candidate);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 0) {
                        return candidate;
                    }
                }
            }
        }
        return prefix + System.currentTimeMillis() % 100000;
    }

    private void verifyStudentAtSchool(JdbcClient jdbc, long studentId, long schoolId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.students AS st
                        WHERE st.id = ?
                          AND (st.school_id = ?
                               OR EXISTS (SELECT 1 FROM dbo.enrollments e
                                          WHERE e.student_id = st.id AND e.school_id = ? AND e.end_date IS NULL))
                        """)
                .params(studentId, schoolId, schoolId)
                .query(Integer.class)
                .single();
        if (count == null || count == 0) {
            throw new IllegalArgumentException("Student " + studentId + " is not enrolled at school " + schoolId);
        }
    }

    private List<DismissalExceptionSummary> loadExceptionsForSchool(
            JdbcClient jdbc, long schoolId, LocalDate date, String status, String aftercareLabel) {
        return jdbc.sql("""
                        SELECT ex.id, ex.school_id, ex.student_id, st.sis_id, st.last_name, st.first_name, st.grade_level,
                               ex.exception_date, ex.target_mode, ex.route_id, tr.route_code, tr.bus_number,
                               ex.stop_id, ts.description AS stop_desc, ex.bus_pass_code, ex.pickup_guardian_id,
                               COALESCE(ex.pickup_person_name,
                                        NULLIF(LTRIM(RTRIM(COALESCE(g.first_name, N'') + N' ' + COALESCE(g.last_name, N''))), N'')) AS pickup_name,
                               ex.source, ex.status, ex.after_cutoff_override, ex.reason_note,
                               ex.submitted_at, ex.reviewed_at, rev.display_name AS reviewer_name
                        FROM dbo.transport_daily_dismissal_exceptions AS ex
                        JOIN dbo.students AS st ON st.id = ex.student_id
                        LEFT JOIN dbo.transport_routes AS tr ON tr.id = ex.route_id
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = ex.stop_id
                        LEFT JOIN dbo.guardians AS g ON g.id = ex.pickup_guardian_id
                        LEFT JOIN dbo.users AS rev ON rev.id = ex.reviewed_by_user_id
                        WHERE ex.school_id = ? AND ex.exception_date = ? AND ex.status = ?
                        ORDER BY ex.submitted_at ASC, ex.id ASC
                        """)
                .params(schoolId, Date.valueOf(date), status)
                .query((rs, n) -> mapExceptionRow(rs, aftercareLabel))
                .list();
    }

    private List<DismissalExceptionSummary> loadApprovedBusPassesForSchool(
            JdbcClient jdbc, long schoolId, LocalDate date, String aftercareLabel) {
        return jdbc.sql("""
                        SELECT ex.id, ex.school_id, ex.student_id, st.sis_id, st.last_name, st.first_name, st.grade_level,
                               ex.exception_date, ex.target_mode, ex.route_id, tr.route_code, tr.bus_number,
                               ex.stop_id, ts.description AS stop_desc, ex.bus_pass_code, ex.pickup_guardian_id,
                               ex.pickup_person_name AS pickup_name,
                               ex.source, ex.status, ex.after_cutoff_override, ex.reason_note,
                               ex.submitted_at, ex.reviewed_at, rev.display_name AS reviewer_name
                        FROM dbo.transport_daily_dismissal_exceptions AS ex
                        JOIN dbo.students AS st ON st.id = ex.student_id
                        LEFT JOIN dbo.transport_routes AS tr ON tr.id = ex.route_id
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = ex.stop_id
                        LEFT JOIN dbo.users AS rev ON rev.id = ex.reviewed_by_user_id
                        WHERE ex.school_id = ? AND ex.exception_date = ?
                          AND ex.status = N'approved' AND ex.bus_pass_code IS NOT NULL
                        ORDER BY ex.bus_pass_code ASC
                        """)
                .params(schoolId, Date.valueOf(date))
                .query((rs, n) -> mapExceptionRow(rs, aftercareLabel))
                .list();
    }

    private List<DismissalExceptionSummary> loadExceptionsForStudent(
            JdbcClient jdbc, long studentId, LocalDate date, String aftercareLabel) {
        return jdbc.sql("""
                        SELECT ex.id, ex.school_id, ex.student_id, st.sis_id, st.last_name, st.first_name, st.grade_level,
                               ex.exception_date, ex.target_mode, ex.route_id, tr.route_code, tr.bus_number,
                               ex.stop_id, ts.description AS stop_desc, ex.bus_pass_code, ex.pickup_guardian_id,
                               COALESCE(ex.pickup_person_name,
                                        NULLIF(LTRIM(RTRIM(COALESCE(g.first_name, N'') + N' ' + COALESCE(g.last_name, N''))), N'')) AS pickup_name,
                               ex.source, ex.status, ex.after_cutoff_override, ex.reason_note,
                               ex.submitted_at, ex.reviewed_at, rev.display_name AS reviewer_name
                        FROM dbo.transport_daily_dismissal_exceptions AS ex
                        JOIN dbo.students AS st ON st.id = ex.student_id
                        LEFT JOIN dbo.transport_routes AS tr ON tr.id = ex.route_id
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = ex.stop_id
                        LEFT JOIN dbo.guardians AS g ON g.id = ex.pickup_guardian_id
                        LEFT JOIN dbo.users AS rev ON rev.id = ex.reviewed_by_user_id
                        WHERE ex.student_id = ? AND ex.exception_date = ?
                        ORDER BY ex.submitted_at DESC, ex.id DESC
                        """)
                .params(studentId, Date.valueOf(date))
                .query((rs, n) -> mapExceptionRow(rs, aftercareLabel))
                .list();
    }

    private Optional<DismissalExceptionSummary> loadExceptionById(
            JdbcClient jdbc, long exceptionId, String aftercareLabel) {
        return jdbc.sql("""
                        SELECT ex.id, ex.school_id, ex.student_id, st.sis_id, st.last_name, st.first_name, st.grade_level,
                               ex.exception_date, ex.target_mode, ex.route_id, tr.route_code, tr.bus_number,
                               ex.stop_id, ts.description AS stop_desc, ex.bus_pass_code, ex.pickup_guardian_id,
                               COALESCE(ex.pickup_person_name,
                                        NULLIF(LTRIM(RTRIM(COALESCE(g.first_name, N'') + N' ' + COALESCE(g.last_name, N''))), N'')) AS pickup_name,
                               ex.source, ex.status, ex.after_cutoff_override, ex.reason_note,
                               ex.submitted_at, ex.reviewed_at, rev.display_name AS reviewer_name
                        FROM dbo.transport_daily_dismissal_exceptions AS ex
                        JOIN dbo.students AS st ON st.id = ex.student_id
                        LEFT JOIN dbo.transport_routes AS tr ON tr.id = ex.route_id
                        LEFT JOIN dbo.transport_stops AS ts ON ts.id = ex.stop_id
                        LEFT JOIN dbo.guardians AS g ON g.id = ex.pickup_guardian_id
                        LEFT JOIN dbo.users AS rev ON rev.id = ex.reviewed_by_user_id
                        WHERE ex.id = ?
                        """)
                .param(exceptionId)
                .query((rs, n) -> mapExceptionRow(rs, aftercareLabel))
                .optional();
    }

    private DismissalExceptionSummary mapExceptionRow(ResultSet rs, String aftercareLabel) throws SQLException {
        long rId = rs.getLong("route_id");
        Long routeId = rs.wasNull() ? null : rId;
        long sId = rs.getLong("stop_id");
        Long stopId = rs.wasNull() ? null : sId;
        long gId = rs.getLong("pickup_guardian_id");
        Long guardianId = rs.wasNull() ? null : gId;
        LocalDateTime subDt = rs.getObject("submitted_at", LocalDateTime.class);
        LocalDateTime revDt = rs.getObject("reviewed_at", LocalDateTime.class);
        Instant subInstant = subDt != null ? subDt.toInstant(ZoneOffset.UTC) : clock.instant();
        Instant revInstant = revDt != null ? revDt.toInstant(ZoneOffset.UTC) : null;
        String mode = rs.getString("target_mode");
        return new DismissalExceptionSummary(
                rs.getLong("id"), rs.getLong("school_id"), rs.getLong("student_id"),
                rs.getString("sis_id"), rs.getString("last_name") + ", " + rs.getString("first_name"),
                rs.getString("grade_level"), rs.getDate("exception_date").toLocalDate(),
                mode, DailyDismissalModels.labelForMode(mode, aftercareLabel),
                routeId, rs.getString("route_code"), rs.getString("bus_number"),
                stopId, rs.getString("stop_desc"), rs.getString("bus_pass_code"),
                guardianId, rs.getString("pickup_name"), rs.getString("source"),
                rs.getString("status"), rs.getBoolean("after_cutoff_override"),
                rs.getString("reason_note"), subInstant,
                TIME_FMT.format(ZonedDateTime.ofInstant(subInstant, districtZone)),
                revInstant, rs.getString("reviewer_name"));
    }

    private List<HomeroomOption> loadSchoolHomerooms(JdbcClient jdbc, long schoolId) {
        return jdbc.sql("""
                        SELECT DISTINCT s.id AS section_id,
                               (c.title COLLATE DATABASE_DEFAULT) + N' ' + (s.section_number COLLATE DATABASE_DEFAULT)
                               + COALESCE(N' (' + (bp.name COLLATE DATABASE_DEFAULT) + N')', N'') AS label,
                               COALESCE(u.display_name, N'Unassigned') AS teacher_name
                        FROM dbo.sections AS s
                        JOIN dbo.courses AS c ON c.id = s.course_id
                        LEFT JOIN dbo.bell_periods AS bp ON bp.id = s.bell_period_id
                        LEFT JOIN dbo.section_teachers AS st
                            ON st.section_id = s.id AND st.active = 1 AND st.teacher_role = N'primary'
                        LEFT JOIN dbo.users AS u ON u.id = st.user_id
                        WHERE s.active = 1 AND COALESCE(s.host_school_id, s.school_id) = ?
                        ORDER BY teacher_name, label
                        """)
                .param(schoolId)
                .query((rs, n) -> new HomeroomOption(
                        rs.getLong("section_id"), rs.getString("label"), rs.getString("teacher_name")))
                .list();
    }

    private List<RouteSummary> loadSchoolPmRoutes(JdbcClient jdbc, long schoolId) {
        long yr = currentSchoolYearId(jdbc);
        List<Long> routeIds = jdbc.sql("""
                        SELECT id FROM dbo.transport_routes
                        WHERE school_year_id = ? AND active = 1 AND leg_type = N'pm'
                          AND (school_id IS NULL OR school_id = ?)
                        ORDER BY route_code
                        """)
                .params(yr, schoolId)
                .query(Long.class)
                .list();
        List<RouteSummary> out = new ArrayList<>();
        for (Long id : routeIds) {
            loadRouteSummary(jdbc, id).ifPresent(out::add);
        }
        return out;
    }

    private Optional<RouteSummary> loadRouteSummary(JdbcClient jdbc, long routeId) {
        return jdbc.sql("""
                        SELECT tr.id, tr.school_year_id, tr.school_id,
                               COALESCE(sc.name, N'District / Multi-School') AS school_name,
                               tr.route_code, tr.route_name, tr.bus_number, tr.leg_type,
                               tr.vehicle_category, tr.capacity, tr.driver_user_id,
                               tr.driver_display_name, tr.contractor_name, tr.active
                        FROM dbo.transport_routes AS tr
                        LEFT JOIN dbo.schools AS sc ON sc.id = tr.school_id
                        WHERE tr.id = ?
                        """)
                .param(routeId)
                .query((rs, n) -> {
                    long scId = rs.getLong("school_id");
                    Long schoolId = rs.wasNull() ? null : scId;
                    int cap = rs.getInt("capacity");
                    Integer capacity = rs.wasNull() ? null : cap;
                    long drv = rs.getLong("driver_user_id");
                    Long driverId = rs.wasNull() ? null : drv;
                    List<StopSummary> stops = loadStops(jdbc, routeId);
                    int riders = jdbc.sql("""
                                    SELECT COUNT(DISTINCT student_id) FROM dbo.student_transport_assignments
                                    WHERE route_id = ? AND active = 1
                                      AND effective_from <= CAST(SYSUTCDATETIME() AS DATE)
                                      AND (effective_to IS NULL OR effective_to >= CAST(SYSUTCDATETIME() AS DATE))
                                    """).param(routeId).query(Integer.class).single();
                    return new RouteSummary(
                            rs.getLong("id"), rs.getLong("school_year_id"), schoolId, rs.getString("school_name"),
                            rs.getString("route_code"), rs.getString("route_name"), rs.getString("bus_number"),
                            rs.getString("leg_type"), rs.getString("vehicle_category"), capacity,
                            driverId, rs.getString("driver_display_name"), rs.getString("contractor_name"),
                            rs.getBoolean("active"), riders, stops);
                })
                .optional();
    }

    private List<StopSummary> loadStops(JdbcClient jdbc, long routeId) {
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

    private Map<Long, Set<Long>> loadBaselinePmRidersByRoute(JdbcClient jdbc, long schoolId, LocalDate date) {
        int weekdayBit = TransportationModels.dayBitFor(date.getDayOfWeek());
        long yr = currentSchoolYearId(jdbc);
        Map<Long, Set<Long>> byRoute = new HashMap<>();
        jdbc.sql("""
                        SELECT sta.route_id, sta.student_id, sta.days_mask
                        FROM dbo.student_transport_assignments AS sta
                        JOIN dbo.enrollments AS e ON e.student_id = sta.student_id AND e.is_primary = 1 AND e.end_date IS NULL
                        WHERE e.school_id = ?
                          AND sta.school_year_id = ?
                          AND sta.leg_type = N'pm'
                          AND sta.active = 1
                          AND sta.effective_from <= ?
                          AND (sta.effective_to IS NULL OR sta.effective_to >= ?)
                        """)
                .params(schoolId, yr, Date.valueOf(date), Date.valueOf(date))
                .query((rs, n) -> {
                    int mask = rs.getInt("days_mask");
                    if (weekdayBit == 0 || (mask & weekdayBit) != 0) {
                        byRoute.computeIfAbsent(rs.getLong("route_id"), k -> new LinkedHashSet<>())
                                .add(rs.getLong("student_id"));
                    }
                    return null;
                })
                .list();
        return byRoute;
    }

    private Set<Long> loadExcludedPmStudentIds(JdbcClient jdbc, LocalDate date) {
        Date d = Date.valueOf(date);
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

    private Map<Long, List<AuthorizedPickupContact>> loadAuthorizedPickupsBatch(JdbcClient jdbc, List<Long> studentIds) {
        Map<Long, List<AuthorizedPickupContact>> map = new HashMap<>();
        jdbc.sql("""
                        SELECT sg.student_id, g.first_name, g.last_name, sg.relationship, sg.flags_json,
                               g.phone_mobile, g.phone_home, g.phone_work, g.preferred_phone_kind
                        FROM dbo.student_guardians AS sg
                        JOIN dbo.guardians AS g ON g.id = sg.guardian_id
                        WHERE sg.student_id IN (:ids) AND sg.ended_at IS NULL
                        ORDER BY ISNULL(sg.emergency_priority, 99), sg.id
                        """)
                .param("ids", studentIds)
                .query((rs, n) -> {
                    String flagsJson = rs.getString("flags_json");
                    boolean restricted = isGuardianPickupBlocked(flagsJson);
                    String name = (safeStr(rs.getString("first_name")) + " " + safeStr(rs.getString("last_name"))).trim();
                    String phone = pickPhone(rs.getString("preferred_phone_kind"),
                            rs.getString("phone_mobile"), rs.getString("phone_home"), rs.getString("phone_work"));
                    map.computeIfAbsent(rs.getLong("student_id"), k -> new ArrayList<>())
                            .add(new AuthorizedPickupContact(name, rs.getString("relationship"), phone, restricted, "guardian"));
                    return null;
                })
                .list();

        jdbc.sql("""
                        SELECT student_id, first_name, last_name, relationship, phone_primary
                        FROM dbo.emergency_contacts
                        WHERE student_id IN (:ids) AND can_pick_up = 1
                        ORDER BY priority ASC, id ASC
                        """)
                .param("ids", studentIds)
                .query((rs, n) -> {
                    String name = (safeStr(rs.getString("first_name")) + " " + safeStr(rs.getString("last_name"))).trim();
                    map.computeIfAbsent(rs.getLong("student_id"), k -> new ArrayList<>())
                            .add(new AuthorizedPickupContact(
                                    name, rs.getString("relationship"), rs.getString("phone_primary"), false, "emergency_contact"));
                    return null;
                })
                .list();
        return map;
    }

    private List<AuthorizedPickupContact> loadAuthorizedPickupContacts(JdbcClient jdbc, long studentId) {
        return loadAuthorizedPickupsBatch(jdbc, List.of(studentId)).getOrDefault(studentId, List.of());
    }

    private List<TransportHealthAlertChip> loadTransportHealthAlerts(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                        SELECT id, alert_category, severity, chip_label, action_summary, rescue_med_location
                        FROM dbo.health_alerts
                        WHERE student_id = ? AND active = 1 AND applies_to_transportation = 1
                        ORDER BY CASE severity WHEN N'life_threatening' THEN 0 WHEN N'high' THEN 1 ELSE 2 END, id
                        """)
                .param(studentId)
                .query((rs, n) -> new TransportHealthAlertChip(
                        rs.getLong("id"), rs.getString("alert_category"), rs.getString("severity"),
                        rs.getString("chip_label"), rs.getString("action_summary"), rs.getString("rescue_med_location")))
                .list();
    }

    private DistrictHeader loadDistrictHeader(JdbcClient jdbc, String districtName, Long schoolId) {
        String resolvedDistrict = (districtName != null && !districtName.isBlank())
                ? districtName.trim()
                : jdbc.sql("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC")
                        .query(String.class).optional().orElse("Hydrogen District");
        if (schoolId == null || schoolId <= 0) {
            return new DistrictHeader(resolvedDistrict, "", "Daily Dismissal", "");
        }
        record SchoolMeta(String name, String code) {}
        SchoolMeta school = jdbc.sql("SELECT name, state_school_code FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query((rs, n) -> new SchoolMeta(rs.getString("name"), rs.getString("state_school_code")))
                .optional()
                .orElse(new SchoolMeta("Daily Dismissal", ""));
        return new DistrictHeader(resolvedDistrict, "", school.name(), school.code());
    }

    private static long currentSchoolYearId(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP (1) id FROM dbo.school_years ORDER BY is_current DESC, ends_on DESC, id DESC")
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
    }

    private static String requireMode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Dismissal mode is required.");
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_EXCEPTION_MODES.contains(clean)) {
            throw new IllegalArgumentException("Unsupported dismissal mode: " + raw);
        }
        return clean;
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

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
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

    private static void setNullableTime(PreparedStatement ps, int idx, LocalTime v) throws SQLException {
        if (v == null) ps.setNull(idx, Types.TIME);
        else ps.setTime(idx, Time.valueOf(v));
    }
}
