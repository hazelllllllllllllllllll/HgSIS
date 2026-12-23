package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.sped.SpecialProgramsMultiService;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.sped.StabilityAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.View;

/** Shared tenant, cache-control, flash-notice, pivot-flag, and parameter helpers for Special Education web controllers. */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class SpedWeb {

    private static final String NOTICE_PREFIX = "hydrogen.sped.notice.";
    private static final DateTimeFormatter UTC_DISPLAY_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    enum NoticePage {
        INDEX,
        STUDENT,
        CLINICAL,
        DEADLINES,
        REFERRALS,
        EVALUATION,
        MDR,
        SETTINGS,
        PORTAL,
        SERVICES,
        COSIGN,
        PROGRESS,
        RECEIPTS,
        MEDICAID,
        EL,
        PROGRAMS,
        STABILITY
    }

    /** Permission-gated Special Programs module pivot flags passed to {@code sped/pivots.jte}. */
    public record PivotFlags(
            boolean canViewCaseload,
            boolean canViewCompliance,
            boolean canViewReferrals,
            boolean canViewMdr,
            boolean canViewServices,
            boolean canViewProgress,
            boolean canViewMedicaid,
            boolean canManageSettings,
            boolean canViewEl,
            boolean canViewPrograms,
            boolean canViewStability,
            boolean canViewMyReceipts,
            boolean canViewReceiptAudit) {

        public PivotFlags(
                boolean canViewCaseload,
                boolean canViewCompliance,
                boolean canViewReferrals,
                boolean canViewMdr,
                boolean canViewServices,
                boolean canViewProgress,
                boolean canViewMedicaid,
                boolean canManageSettings,
                boolean canViewEl,
                boolean canViewPrograms,
                boolean canViewStability) {
            this(
                    canViewCaseload,
                    canViewCompliance,
                    canViewReferrals,
                    canViewMdr,
                    canViewServices,
                    canViewProgress,
                    canViewMedicaid,
                    canManageSettings,
                    canViewEl,
                    canViewPrograms,
                    canViewStability,
                    false,
                    false);
        }

        public PivotFlags(
                boolean canViewCaseload,
                boolean canViewCompliance,
                boolean canViewReferrals,
                boolean canViewMdr,
                boolean canViewServices,
                boolean canViewProgress,
                boolean canViewMedicaid,
                boolean canManageSettings) {
            this(
                    canViewCaseload,
                    canViewCompliance,
                    canViewReferrals,
                    canViewMdr,
                    canViewServices,
                    canViewProgress,
                    canViewMedicaid,
                    canManageSettings,
                    false,
                    false,
                    false,
                    false,
                    false);
        }
    }

    public record SchoolOption(long id, String name) {}

    public record SchoolYearOption(long id, String name, boolean current) {}

    public record StudentOption(
            long id, String sisId, String displayName, String gradeLevel, long schoolId, String schoolName) {}

    public record StaffOption(long id, String displayName, String email) {}

    public record PermissionSchoolScope(boolean districtWide, Set<Long> schoolIds) {
        public static final PermissionSchoolScope NONE = new PermissionSchoolScope(false, Set.of());

        public boolean hasAccess() {
            return districtWide || !schoolIds.isEmpty();
        }
    }

    private final TenantPoolManager pools;
    private final StabilityAccessService stabilityAccessService;
    private final SpedDistrictSettingsService settingsService;

    public SpedWeb(TenantPoolManager pools) {
        this(pools, null, null);
    }

    @Autowired
    public SpedWeb(
            TenantPoolManager pools,
            ObjectProvider<StabilityAccessService> stabilityAccessProvider,
            ObjectProvider<SpedDistrictSettingsService> settingsProvider) {
        this.pools = pools;
        this.stabilityAccessService =
                stabilityAccessProvider != null ? stabilityAccessProvider.getIfAvailable() : null;
        this.settingsService = settingsProvider != null ? settingsProvider.getIfAvailable() : null;
    }

    TenantDescriptor tenant() {
        return TenantContext.requireCurrent();
    }

    DataSource ds() {
        return pools.primaryFor(tenant());
    }

    void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    PivotFlags pivotFlags(SpedAccessService accessService, long actorUserId) {
        return pivotFlags(accessService, stabilityAccessService, settingsService, actorUserId);
    }

    PivotFlags pivotFlags(
            SpedAccessService accessService,
            StabilityAccessService stabilityAccess,
            SpedDistrictSettingsService districtSettings,
            long actorUserId) {
        DataSource dataSource = ds();
        boolean desk = accessService.canViewSpedDesk(dataSource, actorUserId);
        boolean referrals = accessService.canManageReferrals(dataSource, actorUserId)
                || accessService.canManageEvaluations(dataSource, actorUserId);
        boolean mdr = accessService.canManageMdr(dataSource, actorUserId);
        boolean services = accessService.canLogServiceDelivery(dataSource, actorUserId)
                || accessService.canCosignServices(dataSource, actorUserId);
        boolean progress = accessService.canManageProgress(dataSource, actorUserId)
                || accessService.canPublishProgress(dataSource, actorUserId);
        boolean medicaid = accessService.canManageMedicaid(dataSource, actorUserId);
        boolean settings = accessService.canManageSettings(dataSource, actorUserId);

        boolean moduleEnabled = accessService.isModuleEnabled(dataSource);
        boolean elEnabled = moduleEnabled
                && (districtSettings == null || districtSettings.getSettings(dataSource).elProgramEnabled());
        boolean giftedEnabled = moduleEnabled
                && (districtSettings == null || districtSettings.getSettings(dataSource).giftedTitleIEnabled());
        boolean hasElPerm = hasActiveRolePermission(
                dataSource, actorUserId, SpecialProgramsMultiService.PERM_EL_MANAGE);
        boolean hasProgramsPerm = hasActiveRolePermission(
                dataSource, actorUserId, SpecialProgramsMultiService.PERM_GIFTED_TITLE_I);
        boolean canViewEl = elEnabled && hasElPerm;
        boolean canViewPrograms = giftedEnabled && (hasProgramsPerm || hasElPerm);
        boolean canViewStability = stabilityAccess != null
                && stabilityAccess.canViewStabilityDesk(dataSource, actorUserId);
        boolean canViewMyReceipts = accessService.canAcknowledgeAccommodations(dataSource, actorUserId);
        boolean canViewReceiptAudit = accessService.hasPermission(dataSource, actorUserId, SpedAccessService.PERM_VIEW_PLANS)
                || accessService.hasPermission(dataSource, actorUserId, SpedAccessService.PERM_MANAGE_IEP)
                || accessService.hasPermission(dataSource, actorUserId, SpedAccessService.PERM_MANAGE_504);

        return new PivotFlags(
                desk,
                desk,
                referrals,
                mdr,
                services,
                progress,
                medicaid,
                settings,
                canViewEl,
                canViewPrograms,
                canViewStability,
                canViewMyReceipts,
                canViewReceiptAudit);
    }

    static void putPivotFlags(Map<String, Object> model, PivotFlags flags) {
        model.put("pivotFlags", flags);
        model.put("canViewCaseload", flags.canViewCaseload());
        model.put("canViewCompliance", flags.canViewCompliance());
        model.put("canViewReferrals", flags.canViewReferrals());
        model.put("canViewMdr", flags.canViewMdr());
        model.put("canViewServices", flags.canViewServices());
        model.put("canViewProgress", flags.canViewProgress());
        model.put("canViewMedicaid", flags.canViewMedicaid());
        model.put("canManageSettings", flags.canManageSettings());
        model.put("canViewEl", flags.canViewEl());
        model.put("canViewPrograms", flags.canViewPrograms());
        model.put("canViewStability", flags.canViewStability());
        model.put("canViewMyReceipts", flags.canViewMyReceipts());
        model.put("canViewReceiptAudit", flags.canViewReceiptAudit());
    }

    static boolean hasActiveRolePermission(DataSource ds, long userId, String permissionKey) {
        return resolvePermissionSchoolScope(ds, userId, List.of(permissionKey)).hasAccess();
    }

    static PermissionSchoolScope resolvePermissionSchoolScope(
            DataSource ds, long userId, List<String> permissionKeys) {
        if (ds == null || userId <= 0 || permissionKeys == null || permissionKeys.isEmpty()) {
            return PermissionSchoolScope.NONE;
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        Integer active = jdbc.sql("SELECT COUNT(*) FROM dbo.users WHERE id = ? AND status = N'active'")
                .param(userId)
                .query(Integer.class)
                .single();
        if (active == null || active == 0) {
            return PermissionSchoolScope.NONE;
        }
        StringBuilder sql = new StringBuilder("""
                SELECT ura.school_id
                FROM dbo.user_role_assignments ura
                JOIN dbo.roles r ON r.id = ura.role_id
                JOIN dbo.role_permissions rp ON rp.role_id = r.id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND rp.permission_key IN (
                """);
        List<Object> params = new ArrayList<>();
        params.add(userId);
        for (int i = 0; i < permissionKeys.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
            params.add(permissionKeys.get(i));
        }
        sql.append(")");

        record ScopeRow(Long schoolId) {}
        List<ScopeRow> rows = jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    long raw = rs.getLong("school_id");
                    return new ScopeRow(rs.wasNull() ? null : raw);
                })
                .list();
        if (rows.isEmpty()) {
            return PermissionSchoolScope.NONE;
        }
        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        for (ScopeRow row : rows) {
            if (row.schoolId() == null) {
                districtWide = true;
            } else {
                schools.add(row.schoolId());
            }
        }
        return new PermissionSchoolScope(districtWide, Set.copyOf(schools));
    }

    static List<SchoolOption> listSchools(DataSource ds, PermissionSchoolScope scope) {
        if (scope != null && !scope.hasAccess()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (scope == null || scope.districtWide()) {
            return jdbc.sql("SELECT id, name FROM dbo.schools ORDER BY name ASC, id ASC")
                    .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                    .list();
        }
        StringBuilder sql = new StringBuilder("SELECT id, name FROM dbo.schools WHERE id IN (");
        List<Object> params = new ArrayList<>();
        int idx = 0;
        for (Long sid : scope.schoolIds()) {
            if (idx++ > 0) {
                sql.append(',');
            }
            sql.append('?');
            params.add(sid);
        }
        sql.append(") ORDER BY name ASC, id ASC");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    static List<SchoolYearOption> listSchoolYears(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT id, name, is_current FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC, id DESC")
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"), rs.getString("name"), rs.getBoolean("is_current")))
                .list();
    }

    static List<StudentOption> listActiveStudents(DataSource ds, PermissionSchoolScope scope) {
        if (scope != null && !scope.hasAccess()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        StringBuilder sql = new StringBuilder("""
                SELECT st.id, st.sis_id, st.first_name, st.last_name, st.grade_level,
                       st.school_id, sc.name AS school_name
                FROM dbo.students st
                JOIN dbo.schools sc ON sc.id = st.school_id
                WHERE st.status = N'active'
                """);
        List<Object> params = new ArrayList<>();
        if (scope != null && !scope.districtWide()) {
            sql.append(" AND st.school_id IN (");
            int idx = 0;
            for (Long sid : scope.schoolIds()) {
                if (idx++ > 0) {
                    sql.append(',');
                }
                sql.append('?');
                params.add(sid);
            }
            sql.append(")");
        }
        sql.append(" ORDER BY st.last_name ASC, st.first_name ASC, st.id ASC");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new StudentOption(
                        rs.getLong("id"),
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"),
                        rs.getLong("school_id"),
                        rs.getString("school_name")))
                .list();
    }

    static List<StaffOption> listActiveStaff(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT id, display_name, email
                        FROM dbo.users
                        WHERE status = N'active'
                        ORDER BY display_name ASC, id ASC
                        """)
                .query((rs, n) -> new StaffOption(
                        rs.getLong("id"), rs.getString("display_name"), rs.getString("email")))
                .list();
    }

    public static String formatUtcTimestamp(Instant instant) {
        return instant == null ? "" : UTC_DISPLAY_FMT.format(instant);
    }

    static long actor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    static void flashNotice(HttpServletRequest request, NoticePage page, String notice) {
        if (notice != null && !notice.isBlank()) {
            request.getSession(true).setAttribute(NOTICE_PREFIX + page.name().toLowerCase(Locale.ROOT), notice);
        }
    }

    static String takeNotice(HttpServletRequest request, NoticePage page) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        String key = NOTICE_PREFIX + page.name().toLowerCase(Locale.ROOT);
        Object val = session.getAttribute(key);
        if (val != null) {
            session.removeAttribute(key);
        }
        return val instanceof String s ? s : null;
    }

    static Map<String, Object> model() {
        return new LinkedHashMap<>();
    }

    ModelAndView page(String view, Map<String, Object> model) {
        return new ModelAndView(view, model);
    }

    ModelAndView redirect(String path) {
        String target = URI.create(path).toString();
        if (!target.startsWith("/") || target.startsWith("//")) {
            throw new IllegalArgumentException("Special Ed redirects must stay on this origin: " + path);
        }
        View view = (model, request, response) -> {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
            response.setHeader(HttpHeaders.VARY, "Cookie");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setStatus(HttpStatus.SEE_OTHER.value());
            response.setHeader(HttpHeaders.LOCATION, request.getContextPath() + target);
        };
        return new ModelAndView(view);
    }

    static ResponseEntity<byte[]> pdfResponse(String filename, byte[] pdfBytes) {
        ContentDisposition disposition = ContentDisposition.inline().filename(filename).build();
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .body(pdfBytes);
    }

    static ResponseEntity<byte[]> attachmentResponse(
            String filename, String contentType, byte[] bytes, String sha256Hex) {
        ContentDisposition disposition = ContentDisposition.attachment().filename(filename).build();
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(contentType))
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString());
        if (sha256Hex != null && !sha256Hex.isBlank()) {
            builder.header("X-Content-SHA256", sha256Hex);
        }
        return builder.body(bytes);
    }

    static LocalDate parseDateOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static LocalTime parseTimeOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static Instant parseInstantOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            // Try HTML datetime-local (yyyy-MM-ddTHH:mm[:ss]) then date-only.
        }
        try {
            return LocalDateTime.parse(trimmed).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // Try date-only fallback.
        }
        try {
            return LocalDate.parse(trimmed).atTime(9, 0).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    static Long parseLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(raw.trim());
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static Integer parseIntegerOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static int parseIntOrDefault(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static BigDecimal parseBigDecimalOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static boolean ticked(String raw) {
        if (raw == null) {
            return false;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return v.equals("on") || v.equals("true") || v.equals("yes") || v.equals("1");
    }

    static Boolean parseOptionalBoolean(String raw, String presentMarker) {
        if (raw != null && !raw.isBlank()) {
            return ticked(raw);
        }
        if (presentMarker != null && !presentMarker.isBlank()) {
            return Boolean.FALSE;
        }
        return null;
    }

    static List<String> parseCsvList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return List.copyOf(out);
    }

    static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static final Set<String> STUDIO_SECTIONS = Set.of(
            "eligibility",
            "plaafp",
            "factors",
            "goals",
            "accommodations",
            "services",
            "transition",
            "wrapup");

    /**
     * Resolves a safe same-origin redirect target for support-plan POST actions, supporting optional
     * {@code returnTo=studio} redirects with allowlisted {@code section} and {@code mode=meeting} parameters.
     */
    static String planRedirectTarget(
            long studentId, Long planId, String returnTo, String section, String mode) {
        String cleanReturn = clean(returnTo);
        if ("studio".equalsIgnoreCase(cleanReturn) && planId != null && planId > 0) {
            StringBuilder target = new StringBuilder("/students/")
                    .append(studentId)
                    .append("/sped/plans/")
                    .append(planId)
                    .append("/write");
            List<String> query = new ArrayList<>();
            String cleanSection = clean(section);
            if (cleanSection != null) {
                String normalized = cleanSection.toLowerCase(Locale.ROOT);
                if (STUDIO_SECTIONS.contains(normalized)) {
                    query.add("section=" + normalized);
                }
            }
            if ("meeting".equalsIgnoreCase(clean(mode))) {
                query.add("mode=meeting");
            }
            if (!query.isEmpty()) {
                target.append('?').append(String.join("&", query));
            }
            return target.toString();
        }
        return planId == null
                ? "/students/" + studentId + "/sped"
                : "/students/" + studentId + "/sped?planId=" + planId;
    }

    /**
     * Formats stored {@code special_factors_json} into a concise human-readable summary without exposing
     * raw JSON braces ({@code {}}) in overview panels.
     */
    public static String formatSpecialFactorsSummary(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return "None noted";
        }
        String trimmed = rawJson.trim();
        if ("{}".equals(trimmed) || "[]".equals(trimmed) || "null".equalsIgnoreCase(trimmed)) {
            return "None noted";
        }
        if (!trimmed.startsWith("{")) {
            return trimmed;
        }
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("behavior", "Behavior impedes learning");
        labels.put("behaviorImpedesLearning", "Behavior impedes learning");
        labels.put("limitedEnglish", "Limited English proficiency");
        labels.put("limitedEnglishProficiency", "Limited English proficiency");
        labels.put("lep", "Limited English proficiency");
        labels.put("blindVisual", "Blind / visual impairment");
        labels.put("visualImpairment", "Blind / visual impairment");
        labels.put("communication", "Communication needs");
        labels.put("communicationNeeds", "Communication needs");
        labels.put("deafHardOfHearing", "Deaf / hard of hearing");
        labels.put("assistiveTech", "Assistive technology");
        labels.put("assistiveTechnology", "Assistive technology");

        List<String> active = new ArrayList<>();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            String keyToken = "\"" + entry.getKey().toLowerCase(Locale.ROOT) + "\"";
            int idx = lower.indexOf(keyToken);
            if (idx < 0) {
                continue;
            }
            int colon = lower.indexOf(':', idx + keyToken.length());
            if (colon < 0) {
                continue;
            }
            String tail = lower.substring(colon + 1).trim();
            if (tail.startsWith("true") || tail.startsWith("{\"checked\":true") || tail.startsWith("{\"enabled\":true")) {
                if (!active.contains(entry.getValue())) {
                    active.add(entry.getValue());
                }
            }
        }
        if (!active.isEmpty()) {
            return String.join(" · ", active);
        }
        // Check if JSON contains only false/empty fields
        if (!lower.contains("true")) {
            return "None noted";
        }
        return "Special factors documented";
    }

    static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            String first = (comma >= 0 ? forwarded.substring(0, comma) : forwarded).trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        return request.getRemoteAddr();
    }

    static String sessionIdHash(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null || session.getId() == null || session.getId().isBlank()) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(session.getId().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }
}
