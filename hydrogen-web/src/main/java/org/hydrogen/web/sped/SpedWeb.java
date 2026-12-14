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
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.View;

/** Shared tenant, cache-control, flash-notice, pivot-flag, and parameter helpers for Special Education web controllers. */
@Component
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class SpedWeb {

    private static final String NOTICE_PREFIX = "hydrogen.sped.notice.";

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
        MEDICAID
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
            boolean canManageSettings) {}

    private final TenantPoolManager pools;

    public SpedWeb(TenantPoolManager pools) {
        this.pools = pools;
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
        return new PivotFlags(desk, desk, referrals, mdr, services, progress, medicaid, settings);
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
