package org.hydrogen.web.conferences;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.URISyntaxException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.shell.UiShellContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

/**
 * Shared web-layer helpers, permission evaluators, view projections, parsers, and JTE formatting utilities
 * for the Parent-Teacher Conference staff &amp; interpreter scheduling workspace ({@code /conferences/**}).
 */
public final class ConferenceWebSupport {

    public static final String PERM_VIEW = "conferences.view";
    public static final String PERM_MANAGE = "conferences.manage";
    public static final String PERM_INTERPRETER_QUEUE = "conferences.interpreter_queue";

    public static final Set<String> EVENT_STATUSES = Set.of("draft", "open", "closed", "cancelled");
    public static final Set<String> MEETING_MODES = Set.of("in_person", "virtual", "hybrid");
    public static final Set<String> CHECKIN_STATUSES = Set.of("pending", "checked_in", "completed", "no_show");
    public static final Set<String> INTERPRETER_STATUSES = Set.of("requested", "assigned", "confirmed");

    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);
    private static final DateTimeFormatter SHORT_DATE_FMT =
            DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US);
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final DateTimeFormatter DATETIME_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a", Locale.US);

    /** Evaluated per-school conference permissions for an authenticated staff user. */
    public record ConferenceAccess(boolean canView, boolean canManage, boolean canInterpreterQueue) {

        public static ConferenceAccess none() {
            return new ConferenceAccess(false, false, false);
        }

        public boolean hasAnyAccess() {
            return canView || canManage || canInterpreterQueue;
        }

        public boolean canOpenEvents() {
            return canView || canManage;
        }

        public boolean canOpenInterpreterQueue() {
            return canInterpreterQueue || canManage;
        }
    }

    /** Selectable school year option for creating conference events. */
    public record SchoolYearOption(long id, String name, boolean current) {}

    /** Selectable term option for creating conference events. */
    public record TermOption(long id, long schoolYearId, String name) {}

    /** Selectable building teacher/staff option for the bulk slot builder. */
    public record TeacherOption(long userId, String displayName, String email, String defaultRoom) {}

    /** School-scoped conference event summary with live slot and booking counts. */
    public record EventSummaryRow(
            long id,
            long schoolId,
            long schoolYearId,
            String schoolYearName,
            Long termId,
            String termName,
            String title,
            String description,
            LocalDate startsOn,
            LocalDate endsOn,
            Instant bookingOpensAt,
            Instant bookingClosesAt,
            int defaultSlotMinutes,
            int minSiblingBufferMinutes,
            boolean allowVirtual,
            int reminderHoursBefore,
            String status,
            int totalSlots,
            int openSlots,
            int bookedSlots,
            int blockedSlots,
            int interpreterRequests) {}

    /** Live slot roster row paired with its active confirmed family booking, if any. */
    public record SlotRosterRow(
            long slotId,
            long eventId,
            long schoolId,
            long teacherUserId,
            String teacherName,
            LocalDate slotDate,
            Instant startsAt,
            Instant endsAt,
            String locationLabel,
            String meetingMode,
            String virtualMeetingUrl,
            String slotStatus,
            Long bookingId,
            Long studentId,
            String studentName,
            String studentSisId,
            String studentGrade,
            Long guardianId,
            String guardianName,
            String bookingMode,
            String bookingVirtualUrl,
            boolean interpreterNeeded,
            String interpreterLanguage,
            String interpreterStatus,
            String interpreterAssignedTo,
            String checkinStatus,
            Instant checkedInAt,
            String guardianNotes) {

        public boolean isBooked() {
            return bookingId != null && bookingId > 0;
        }
    }

    /** Time-ordered school EL interpreter queue entry for a confirmed conference booking. */
    public record InterpreterQueueRow(
            long bookingId,
            long eventId,
            String eventTitle,
            long slotId,
            LocalDate slotDate,
            Instant startsAt,
            Instant endsAt,
            long schoolId,
            long teacherUserId,
            String teacherName,
            String locationLabel,
            String meetingMode,
            String virtualMeetingUrl,
            long studentId,
            String studentName,
            String studentSisId,
            long guardianId,
            String guardianName,
            String interpreterLanguage,
            String interpreterStatus,
            String interpreterAssignedTo,
            String checkinStatus,
            String guardianNotes) {}

    private ConferenceWebSupport() {}

    // ---- HTTP, Auth & School Scope Helpers -----------------------------------------------------------------

    public static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    public static long requireActor(HttpServletRequest request) {
        var auth = TemplateSecurity.currentUser();
        if (auth != null && auth.userId() > 0) {
            return auth.userId();
        }
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id
                && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    public static String requestPath(HttpServletRequest request) {
        String q = request.getQueryString();
        return q == null || q.isEmpty() ? request.getRequestURI() : request.getRequestURI() + "?" + q;
    }

    public static boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key COLLATE DATABASE_DEFAULT = N'conferences'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    public static ConferenceAccess accessForSchool(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || schoolId <= 0 || !isModuleEnabled(ds)) {
            return ConferenceAccess.none();
        }
        List<String> perms = JdbcClient.create(ds)
                .sql("""
                        SELECT DISTINCT rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND (ura.school_id IS NULL OR ura.school_id = ?)
                          AND rp.permission_key LIKE N'conferences.%'
                        """)
                .params(actorUserId, schoolId)
                .query(String.class)
                .list();

        boolean canView = false;
        boolean canManage = false;
        boolean canInterpreterQueue = false;
        for (String perm : perms) {
            switch (perm) {
                case PERM_VIEW -> canView = true;
                case PERM_MANAGE -> canManage = true;
                case PERM_INTERPRETER_QUEUE -> canInterpreterQueue = true;
                default -> { /* ignore unknown conferences.* keys */ }
            }
        }
        return new ConferenceAccess(canView, canManage, canInterpreterQueue);
    }

    public static List<Long> accessibleSchoolIds(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || !isModuleEnabled(ds)) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        record ScopeRow(Long schoolId) {}
        List<ScopeRow> assignments = jdbc.sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key LIKE N'conferences.%'
                        """)
                .param(actorUserId)
                .query((rs, n) -> {
                    long s = rs.getLong("school_id");
                    return new ScopeRow(rs.wasNull() ? null : s);
                })
                .list();

        if (assignments.isEmpty()) {
            return List.of();
        }

        boolean districtWide = false;
        Set<Long> scoped = new LinkedHashSet<>();
        for (ScopeRow row : assignments) {
            if (row.schoolId() == null) {
                districtWide = true;
                break;
            }
            scoped.add(row.schoolId());
        }

        if (districtWide) {
            return jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1 ORDER BY name ASC, id ASC")
                    .query(Long.class)
                    .list();
        }

        String placeholders = String.join(", ", scoped.stream().map(id -> "?").toList());
        return jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1 AND id IN (" + placeholders
                        + ") ORDER BY name ASC, id ASC")
                .params(List.copyOf(scoped))
                .query(Long.class)
                .list();
    }

    public static long resolveSchoolId(List<Long> accessibleIds, Long requestedSchoolId) {
        if (accessibleIds == null || accessibleIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to access conferences.");
        }
        if (requestedSchoolId != null) {
            if (!accessibleIds.contains(requestedSchoolId)) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN, "Not authorized for the requested building.");
            }
            return requestedSchoolId;
        }
        Long shellSchoolId = UiShellContext.activeSchoolId();
        if (shellSchoolId != null && accessibleIds.contains(shellSchoolId)) {
            return shellSchoolId;
        }
        return accessibleIds.getFirst();
    }

    public static List<SchoolOption> loadVisibleSchools(DataSource ds, List<Long> accessibleIds) {
        Objects.requireNonNull(ds, "ds");
        if (accessibleIds == null || accessibleIds.isEmpty()) {
            return List.of();
        }
        return JdbcClient.create(ds)
                .sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name ASC, id ASC")
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                .list()
                .stream()
                .filter(sc -> accessibleIds.contains(sc.id()))
                .toList();
    }

    public static String schoolNameFor(List<SchoolOption> schools, long selectedSchoolId) {
        if (schools != null) {
            for (SchoolOption sc : schools) {
                if (sc.id() == selectedSchoolId) {
                    return sc.name();
                }
            }
        }
        return "Assigned building";
    }

    // ---- School Year, Term & Teacher Directory Loaders -----------------------------------------------------

    public static List<SchoolYearOption> loadSchoolYears(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, name, is_current
                        FROM dbo.school_years
                        ORDER BY is_current DESC, starts_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getBoolean("is_current")))
                .list();
    }

    public static List<TermOption> loadTermsForSchool(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, school_year_id, name
                        FROM dbo.terms
                        WHERE school_id IS NULL OR school_id = ?
                        ORDER BY starts_on DESC, id DESC
                        """)
                .param(schoolId)
                .query((rs, n) -> new TermOption(
                        rs.getLong("id"),
                        rs.getLong("school_year_id"),
                        rs.getString("name")))
                .list();
    }

    public static List<TeacherOption> loadTeachersForSchool(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT u.id AS user_id,
                               u.display_name,
                               u.email,
                               COALESCE(
                                   (SELECT TOP (1) sec.room
                                    FROM dbo.section_teachers AS st2
                                    JOIN dbo.sections AS sec ON sec.id = st2.section_id
                                    WHERE st2.user_id = u.id
                                      AND st2.active = 1
                                      AND sec.active = 1
                                      AND (sec.school_id = ? OR sec.host_school_id = ?)
                                      AND sec.room IS NOT NULL
                                      AND LTRIM(RTRIM(sec.room)) <> N''
                                    ORDER BY sec.id ASC),
                                   N''
                               ) AS default_room
                        FROM dbo.users AS u
                        WHERE u.status = N'active'
                          AND (
                              EXISTS (
                                  SELECT 1
                                  FROM dbo.section_teachers AS st
                                  JOIN dbo.sections AS sec ON sec.id = st.section_id
                                  WHERE st.user_id = u.id
                                    AND st.active = 1
                                    AND sec.active = 1
                                    AND (sec.school_id = ? OR sec.host_school_id = ?)
                              )
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.user_role_assignments AS ura
                                  JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                                  WHERE ura.user_id = u.id
                                    AND ura.active = 1
                                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                    AND (ura.school_id IS NULL OR ura.school_id = ?)
                                    AND rp.permission_key IN (N'conferences.view', N'conferences.manage')
                              )
                          )
                        ORDER BY u.display_name ASC, u.id ASC
                        """)
                .params(schoolId, schoolId, schoolId, schoolId, schoolId)
                .query((rs, n) -> new TeacherOption(
                        rs.getLong("user_id"),
                        rs.getString("display_name"),
                        rs.getString("email"),
                        rs.getString("default_room") == null ? "" : rs.getString("default_room")))
                .list();
    }

    // ---- UTC Timestamp & Input Parsers ---------------------------------------------------------------------

    public static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    public static Timestamp toUtcTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.valueOf(LocalDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    public static LocalDate parseRequiredDate(String raw, String label) {
        LocalDate parsed = parseOptionalDate(raw, label);
        if (parsed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return parsed;
    }

    public static LocalDate parseOptionalDate(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + " must be a valid YYYY-MM-DD date.");
        }
    }

    public static LocalTime parseRequiredTime(String raw, String label) {
        LocalTime parsed = parseOptionalTime(raw, label);
        if (parsed == null) {
            throw new IllegalArgumentException(label + " is required.");
        }
        return parsed;
    }

    public static LocalTime parseOptionalTime(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + " must be a valid HH:mm time.");
        }
    }

    public static Instant parseOptionalDateTime(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            if (trimmed.endsWith("Z") || trimmed.contains("+")) {
                return Instant.parse(trimmed);
            }
            LocalDateTime ldt = LocalDateTime.parse(trimmed);
            return ldt.atZone(SchedulingClock.districtZone()).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(label + " must be a valid date and time.");
        }
    }

    public static String normalizeOptionalVirtualUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 512) {
            throw new IllegalArgumentException("Virtual meeting link must be 512 characters or fewer.");
        }
        try {
            URI uri = new URI(trimmed);
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getHost().isBlank()) {
                throw new IllegalArgumentException(
                        "Virtual meeting link must use a secure https:// address with a host.");
            }
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Virtual meeting link is not a valid secure URL.");
        }
        return trimmed;
    }

    public static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLen) {
            return trimmed.substring(0, maxLen);
        }
        return trimmed;
    }

    // ---- JTE Formatting & Label Helpers --------------------------------------------------------------------

    public static String formatDate(LocalDate date) {
        return date == null ? "—" : DATE_FMT.format(date);
    }

    public static String formatShortDate(LocalDate date) {
        return date == null ? "—" : SHORT_DATE_FMT.format(date);
    }

    public static String formatDateRange(LocalDate startsOn, LocalDate endsOn) {
        if (startsOn == null && endsOn == null) {
            return "—";
        }
        if (startsOn == null) {
            return DATE_FMT.format(endsOn);
        }
        if (endsOn == null || startsOn.equals(endsOn)) {
            return DATE_FMT.format(startsOn);
        }
        return DATE_FMT.format(startsOn) + " – " + DATE_FMT.format(endsOn);
    }

    public static String formatTime(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TIME_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    public static String formatTimeRange(Instant startsAt, Instant endsAt) {
        if (startsAt == null) {
            return "—";
        }
        String start = TIME_FMT.format(startsAt.atZone(SchedulingClock.districtZone()));
        if (endsAt == null) {
            return start;
        }
        String end = TIME_FMT.format(endsAt.atZone(SchedulingClock.districtZone()));
        return start + " – " + end;
    }

    public static String formatDateTime(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return DATETIME_FMT.format(instant.atZone(SchedulingClock.districtZone()));
    }

    public static String formatSlotDay(Instant startsAt) {
        if (startsAt == null) {
            return "—";
        }
        return SHORT_DATE_FMT.format(startsAt.atZone(SchedulingClock.districtZone()).toLocalDate());
    }

    public static String eventStatusLabel(String status) {
        if (status == null) {
            return "Draft";
        }
        return switch (status) {
            case "draft" -> "Draft";
            case "open" -> "Open for booking";
            case "closed" -> "Closed";
            case "cancelled" -> "Cancelled";
            default -> status;
        };
    }

    public static String eventStatusTagClass(String status) {
        if (status == null) {
            return "cf-tag cf-tag--draft";
        }
        return switch (status) {
            case "open" -> "cf-tag cf-tag--open";
            case "closed" -> "cf-tag cf-tag--closed";
            case "cancelled" -> "cf-tag cf-tag--cancelled";
            default -> "cf-tag cf-tag--draft";
        };
    }

    public static String meetingModeLabel(String mode) {
        if (mode == null) {
            return "In person";
        }
        return switch (mode) {
            case "in_person" -> "In person";
            case "virtual" -> "Virtual";
            case "hybrid" -> "In person or virtual";
            default -> mode;
        };
    }

    public static String slotStatusLabel(String slotStatus, boolean booked) {
        if (booked) {
            return "Booked";
        }
        if (slotStatus == null) {
            return "Open";
        }
        return switch (slotStatus) {
            case "open" -> "Open";
            case "blocked" -> "Blocked";
            case "cancelled" -> "Cancelled";
            default -> slotStatus;
        };
    }

    public static String slotStatusTagClass(String slotStatus, boolean booked) {
        if (booked) {
            return "cf-tag cf-tag--booked";
        }
        if (slotStatus == null) {
            return "cf-tag cf-tag--open";
        }
        return switch (slotStatus) {
            case "open" -> "cf-tag cf-tag--open";
            case "blocked" -> "cf-tag cf-tag--blocked";
            case "cancelled" -> "cf-tag cf-tag--cancelled";
            default -> "cf-tag";
        };
    }

    public static String checkinStatusLabel(String status) {
        if (status == null) {
            return "Waiting";
        }
        return switch (status) {
            case "pending" -> "Waiting";
            case "checked_in" -> "Checked in";
            case "completed" -> "Completed";
            case "no_show" -> "No show";
            default -> status;
        };
    }

    public static String checkinStatusTagClass(String status) {
        if (status == null) {
            return "cf-tag";
        }
        return switch (status) {
            case "checked_in" -> "cf-tag cf-tag--checkin-checked-in";
            case "completed" -> "cf-tag cf-tag--checkin-completed";
            case "no_show" -> "cf-tag cf-tag--checkin-no-show";
            default -> "cf-tag";
        };
    }

    public static String interpreterStatusLabel(String status) {
        if (status == null) {
            return "Not needed";
        }
        return switch (status) {
            case "not_needed" -> "Not needed";
            case "requested" -> "Requested";
            case "assigned" -> "Assigned";
            case "confirmed" -> "Confirmed";
            default -> status;
        };
    }

    public static String interpreterStatusTagClass(String status) {
        if (status == null) {
            return "cf-tag";
        }
        return switch (status) {
            case "requested" -> "cf-tag cf-tag--interpreter-requested";
            case "assigned" -> "cf-tag cf-tag--interpreter-assigned";
            case "confirmed" -> "cf-tag cf-tag--interpreter-confirmed";
            default -> "cf-tag";
        };
    }

    public static String slotRowClass(String slotStatus, boolean booked, String checkinStatus) {
        if ("blocked".equals(slotStatus) || "cancelled".equals(slotStatus)) {
            return "cf-row--blocked";
        }
        if (booked) {
            if ("no_show".equals(checkinStatus)) {
                return "cf-row--no-show";
            }
            if ("checked_in".equals(checkinStatus) || "completed".equals(checkinStatus)) {
                return "cf-row--checked-in";
            }
            return "cf-row--booked";
        }
        return "";
    }
}
