package org.hydrogen.web.registrar;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService.LockNotAcquiredException;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.ferpa.FerpaComplianceModels;
import org.hydrogen.domain.grading.transcript.TranscriptAccessDeniedException;
import org.hydrogen.domain.grading.transcript.TranscriptNotFoundException;
import org.hydrogen.domain.grading.transcript.TranscriptValidationException;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptExportService;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportBundle;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportHistoryRow;
import org.hydrogen.domain.grading.transcript.pesc.PescTranscriptModels.PescExportRequest;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildTransferBlockedException;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * Registrar web controller for PESC High School Transcript XML v1.6.0 and Parchment-compatible ZIP
 * eTranscript exports ({@code V084}).
 *
 * <p>All endpoints enforce home-school {@code registrar.pesc_export} authorization, carry
 * {@link AuditsStudentAccess}, emit {@code Cache-Control: private, no-store}, {@code Vary: Cookie},
 * and {@code X-Content-Type-Options: nosniff}, and propagate {@code X-FERPA-Disclosure-Log-Id} on
 * download responses.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "registrar_pesc_etranscripts_view")
public class PescTranscriptExportController {

    public static final String HEADER_FERPA_DISCLOSURE_LOG_ID = "X-FERPA-Disclosure-Log-Id";
    public static final String HEADER_PESC_DOCUMENT_ID = "X-PESC-Document-Id";
    public static final String HEADER_PESC_XML_SHA256 = "X-PESC-XML-SHA256";

    private static final String EXTRA_CSS = "/css/registrar_etranscripts.css";
    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a z", Locale.US);
    private static final int RECENT_EXPORT_LIMIT = 50;
    private static final MediaType APPLICATION_XML_UTF8 =
            new MediaType("application", "xml", StandardCharsets.UTF_8);
    private static final MediaType APPLICATION_ZIP = MediaType.parseMediaType("application/zip");

    /** Scoped in-scope student row rendered in the eTranscript student selector. */
    public record StudentExportOption(
            long studentId,
            long schoolId,
            String schoolName,
            String displayName,
            String sisId,
            String gradeLevel,
            String status) {}

    /** Optional records transfer request linked to a student for eTranscript export correlation. */
    public record TransferRequestOption(
            long id,
            String direction,
            String partnerDistrictName,
            String status,
            LocalDate requestedDate) {}

    private final PescTranscriptExportService pescExportService;
    private final TenantPoolManager pools;
    private final StudentScopeService studentScopes;

    @Autowired
    public PescTranscriptExportController(
            PescTranscriptExportService pescExportService,
            TenantPoolManager pools,
            StudentScopeService studentScopes) {
        this.pescExportService = Objects.requireNonNull(pescExportService, "pescExportService");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.studentScopes = Objects.requireNonNull(studentScopes, "studentScopes");
    }

    // ---- Exception Handlers -----------------------------------------------------------------------------

    @ExceptionHandler(TranscriptAccessDeniedException.class)
    public ResponseEntity<Void> handleAccessDenied(
            TranscriptAccessDeniedException ex, HttpServletResponse response) {
        noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    @ExceptionHandler(MissingChildTransferBlockedException.class)
    public ResponseEntity<String> handleMissingChildBlocked(
            MissingChildTransferBlockedException ex, HttpServletResponse response) {
        noStore(response);
        String body = ex.getMessage() != null && !ex.getMessage().isBlank()
                ? ex.getMessage()
                : "Transcript export blocked under MCL 380.1134 / 380.1135(5): active missing-child hold.";
        return plainTextError(HttpStatus.CONFLICT, body);
    }

    @ExceptionHandler(TranscriptNotFoundException.class)
    public ResponseEntity<String> handleNotFound(
            TranscriptNotFoundException ex, HttpServletResponse response) {
        noStore(response);
        String body = ex.getMessage() != null && !ex.getMessage().isBlank()
                ? ex.getMessage()
                : "Student transcript record not found.";
        return plainTextError(HttpStatus.NOT_FOUND, body);
    }

    @ExceptionHandler({TranscriptValidationException.class, IllegalArgumentException.class})
    public ResponseEntity<String> handleValidationError(
            RuntimeException ex, HttpServletResponse response) {
        noStore(response);
        String body = ex.getMessage() != null && !ex.getMessage().isBlank()
                ? ex.getMessage()
                : "Invalid eTranscript export request.";
        return plainTextError(HttpStatus.BAD_REQUEST, body);
    }

    @ExceptionHandler(LockNotAcquiredException.class)
    public ResponseEntity<String> handleLockBusy(
            LockNotAcquiredException ex, HttpServletResponse response) {
        noStore(response);
        return plainTextError(
                HttpStatus.CONFLICT,
                "Another eTranscript export for this student is currently in progress. Try again in a moment.");
    }

    // ---- 1. Registrar PESC eTranscript Workspace --------------------------------------------------------

    @GetMapping("/registrar/etranscripts")
    @AuditsStudentAccess(action = "registrar_pesc_etranscripts_view")
    public String etranscriptsWorkspace(
            @RequestParam(name = "studentId", required = false) String studentIdRaw,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        Context ctx = resolveContext(request, response);
        if (!pescExportService.hasAnyPescExportAccess(ctx.ds(), ctx.actor())) {
            throw new TranscriptAccessDeniedException(
                    "You do not have permission to access PESC eTranscript exports.");
        }

        Long studentIdFilter = parsePositiveLongOrNull(studentIdRaw);
        if (studentIdFilter != null && !pescExportService.canExportPesc(ctx.ds(), ctx.actor(), studentIdFilter)) {
            throw new TranscriptAccessDeniedException(
                    "You do not have home-school PESC export access for this student.");
        }

        List<StudentExportOption> studentOptions = loadExportableStudents(ctx.ds(), ctx.actor());
        StudentExportOption selectedStudent = resolveSelectedStudent(ctx.ds(), studentOptions, studentIdFilter);
        List<TransferRequestOption> transferRequests = selectedStudent == null
                ? List.of()
                : loadTransferRequestsForStudent(ctx.ds(), selectedStudent.studentId());
        List<PescExportHistoryRow> recentExports = pescExportService.listRecentExports(
                ctx.ds(), ctx.actor(), studentIdFilter, RECENT_EXPORT_LIMIT);

        long parchmentCount = recentExports.stream()
                .filter(row -> PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP.equalsIgnoreCase(row.exportFormat()))
                .count();
        long xmlOnlyCount = recentExports.stream()
                .filter(row -> PescTranscriptModels.FORMAT_PESC_XML_1_6_0.equalsIgnoreCase(row.exportFormat()))
                .count();
        long ferpaLoggedCount = recentExports.stream()
                .filter(row -> row.ferpaDisclosureLogId() != null)
                .count();

        model.addAttribute("districtName", ctx.tenant().displayName());
        model.addAttribute("schoolName", "Registrar Operations");
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", "/registrar/etranscripts");
        model.addAttribute("extraCss", EXTRA_CSS);
        model.addAttribute("studentOptions", studentOptions);
        model.addAttribute("selectedStudent", selectedStudent);
        model.addAttribute("transferRequests", transferRequests);
        model.addAttribute("recentExports", recentExports);
        model.addAttribute("studentIdFilter", studentIdFilter);
        model.addAttribute("ferpaExceptionCodes", FerpaComplianceModels.EXCEPTION_CODES);
        model.addAttribute("defaultFerpaExceptionCode", PescTranscriptModels.DEFAULT_FERPA_EXCEPTION_CODE);
        model.addAttribute("totalExports", recentExports.size());
        model.addAttribute("parchmentCount", parchmentCount);
        model.addAttribute("xmlOnlyCount", xmlOnlyCount);
        model.addAttribute("ferpaLoggedCount", ferpaLoggedCount);
        model.addAttribute("notice", sanitizeBannerText(notice));
        model.addAttribute("error", sanitizeBannerText(error));
        return "registrar/etranscripts";
    }

    // ---- 2. PESC High School Transcript XML v1.6.0 Download ---------------------------------------------

    @PostMapping("/students/{studentId}/transcript/pesc.xml")
    @AuditsStudentAccess(action = "registrar_pesc_xml_export")
    public ResponseEntity<byte[]> exportPescXml(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "recipientName", required = false) String recipientName,
            @RequestParam(name = "recipientCeebCode", required = false) String recipientCeebCode,
            @RequestParam(name = "recipientOrganization", required = false) String recipientOrganization,
            @RequestParam(name = "ferpaExceptionCode", required = false) String ferpaExceptionCode,
            @RequestParam(name = "recordsTransferRequestId", required = false) String recordsTransferRequestIdRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        Long transferRequestId = parseOptionalId(recordsTransferRequestIdRaw, "Records transfer request ID");
        PescExportRequest exportReq = new PescExportRequest(
                studentId,
                PescTranscriptModels.FORMAT_PESC_XML_1_6_0,
                recipientName,
                clean(recipientCeebCode),
                clean(recipientOrganization),
                clean(ferpaExceptionCode),
                transferRequestId,
                false);
        PescExportBundle bundle = pescExportService.exportTranscript(
                ctx.ds(), ctx.tenant().slug(), ctx.actor(), exportReq);
        return buildDownloadResponse(bundle, APPLICATION_XML_UTF8);
    }

    // ---- 3. Parchment-Compatible ZIP Bundle Download ----------------------------------------------------

    @PostMapping("/students/{studentId}/transcript/parchment.zip")
    @AuditsStudentAccess(action = "registrar_parchment_zip_export")
    public ResponseEntity<byte[]> exportParchmentZip(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "recipientName", required = false) String recipientName,
            @RequestParam(name = "recipientCeebCode", required = false) String recipientCeebCode,
            @RequestParam(name = "recipientOrganization", required = false) String recipientOrganization,
            @RequestParam(name = "ferpaExceptionCode", required = false) String ferpaExceptionCode,
            @RequestParam(name = "recordsTransferRequestId", required = false) String recordsTransferRequestIdRaw,
            @RequestParam(name = "includeOfficialPdf", required = false) String includeOfficialPdfRaw,
            HttpServletRequest request,
            HttpServletResponse response) {
        Context ctx = resolveContext(request, response);
        Long transferRequestId = parseOptionalId(recordsTransferRequestIdRaw, "Records transfer request ID");
        boolean includeOfficialPdf = parseBooleanDefaultTrue(includeOfficialPdfRaw);
        PescExportRequest exportReq = new PescExportRequest(
                studentId,
                PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP,
                recipientName,
                clean(recipientCeebCode),
                clean(recipientOrganization),
                clean(ferpaExceptionCode),
                transferRequestId,
                includeOfficialPdf);
        PescExportBundle bundle = pescExportService.exportTranscript(
                ctx.ds(), ctx.tenant().slug(), ctx.actor(), exportReq);
        return buildDownloadResponse(bundle, APPLICATION_ZIP);
    }

    // ---- Template Formatting Helpers --------------------------------------------------------------------

    public static String formatTimestamp(Instant instant) {
        if (instant == null) {
            return "—";
        }
        return TS_FMT.format(instant.atZone(DISTRICT_ZONE));
    }

    public static String formatBytes(long bytes) {
        if (bytes < 0) {
            return "0 B";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    public static String formatLabel(String exportFormat) {
        if (exportFormat == null || exportFormat.isBlank()) {
            return "Unknown";
        }
        return switch (exportFormat.trim().toLowerCase(Locale.ROOT)) {
            case PescTranscriptModels.FORMAT_PESC_XML_1_6_0 -> "PESC XML v1.6.0";
            case PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP -> "Parchment ZIP";
            default -> exportFormat.trim();
        };
    }

    public static String formatChipClass(String exportFormat) {
        if (exportFormat == null || exportFormat.isBlank()) {
            return "";
        }
        return switch (exportFormat.trim().toLowerCase(Locale.ROOT)) {
            case PescTranscriptModels.FORMAT_PARCHMENT_BUNDLE_ZIP -> "b3c-chip--plan";
            case PescTranscriptModels.FORMAT_PESC_XML_1_6_0 -> "b3c-chip--info";
            default -> "";
        };
    }

    public static String statusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case PescTranscriptModels.STATUS_GENERATED -> "Generated";
            case PescTranscriptModels.STATUS_DOWNLOADED -> "Downloaded";
            case PescTranscriptModels.STATUS_DISPATCHED -> "Dispatched";
            case PescTranscriptModels.STATUS_FAILED -> "Failed";
            default -> status.trim();
        };
    }

    public static String statusChipClass(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case PescTranscriptModels.STATUS_GENERATED,
                 PescTranscriptModels.STATUS_DOWNLOADED,
                 PescTranscriptModels.STATUS_DISPATCHED -> "b3c-chip--ok";
            case PescTranscriptModels.STATUS_FAILED -> "b3c-chip--alert";
            default -> "";
        };
    }

    public static String ferpaExceptionLabel(String code) {
        if (code == null || code.isBlank()) {
            return "Unspecified";
        }
        return FerpaComplianceModels.EXCEPTION_CODES.getOrDefault(
                code.trim().toLowerCase(Locale.ROOT), code.trim());
    }

    public static String shortSha256(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            return "—";
        }
        String trimmed = sha256.trim();
        return trimmed.length() > 12 ? trimmed.substring(0, 12) + "…" : trimmed;
    }

    public static String studentStatusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "Unknown";
        }
        return switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "active" -> "Active";
            case "withdrawn" -> "Withdrawn";
            case "graduated" -> "Graduated";
            case "transferred" -> "Transferred";
            default -> status.trim();
        };
    }

    // ---- Internal Helpers -------------------------------------------------------------------------------

    private Context resolveContext(HttpServletRequest request, HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district."));
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (!(attr instanceof Number id) || id.longValue() <= 0) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED, "Sign in to access PESC eTranscript exports.");
        }
        DataSource ds = pools.primaryFor(tenant);
        return new Context(tenant, ds, id.longValue());
    }

    private ResponseEntity<byte[]> buildDownloadResponse(PescExportBundle bundle, MediaType mediaType) {
        byte[] payload = bundle.payloadBytes();
        PescExportHistoryRow row = bundle.record();
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(bundle.filename(), StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .contentType(mediaType)
                .contentLength(payload.length);

        if (row.ferpaDisclosureLogId() != null) {
            builder.header(HEADER_FERPA_DISCLOSURE_LOG_ID, Long.toString(row.ferpaDisclosureLogId()));
        }
        if (row.documentId() != null && !row.documentId().isBlank()) {
            builder.header(HEADER_PESC_DOCUMENT_ID, row.documentId());
        }
        if (row.pescXmlSha256() != null && !row.pescXmlSha256().isBlank()) {
            builder.header(HEADER_PESC_XML_SHA256, row.pescXmlSha256());
        }
        return builder.body(payload);
    }

    private List<StudentExportOption> loadExportableStudents(DataSource ds, long actorUserId) {
        ScopeFilter filter = studentScopes.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return List.of();
        }
        List<Object> params = new ArrayList<>();
        params.addAll(filter.params());
        params.add(actorUserId);
        params.add(PescTranscriptModels.PERM_PESC_EXPORT);

        String sql = "SELECT TOP (500) "
                + "s.id, s.school_id, sc.name AS school_name, s.sis_id, "
                + "s.first_name, s.last_name, s.preferred_first_name, s.grade_level, s.status "
                + "FROM dbo.students AS s "
                + "JOIN dbo.schools AS sc ON sc.id = s.school_id "
                + "WHERE " + filter.sql() + " "
                + "AND EXISTS ("
                + "    SELECT 1 "
                + "    FROM dbo.user_role_assignments AS ura "
                + "    JOIN dbo.roles AS r ON r.id = ura.role_id "
                + "    JOIN dbo.users AS u ON u.id = ura.user_id "
                + "    JOIN dbo.role_permissions AS rp ON rp.role_id = r.id "
                + "    WHERE ura.user_id = ? "
                + "      AND ura.active = 1 "
                + "      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME()) "
                + "      AND u.status COLLATE DATABASE_DEFAULT = N'active' "
                + "      AND r.reach COLLATE DATABASE_DEFAULT IN (N'open_enrollments', N'all_enrollments', N'caseload') "
                + "      AND rp.permission_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT "
                + "      AND ("
                + "          ura.school_id IS NULL "
                + "          OR EXISTS ("
                + "              SELECT 1 "
                + "              FROM dbo.enrollments AS e "
                + "              WHERE e.student_id = s.id "
                + "                AND e.school_id = ura.school_id "
                + "                AND e.is_primary = 1 "
                + "                AND e.enrollment_role COLLATE DATABASE_DEFAULT <> N'center_program' "
                + "                AND (r.reach COLLATE DATABASE_DEFAULT = N'all_enrollments' OR e.end_date IS NULL)"
                + "          ) "
                + "          OR ("
                + "              NOT EXISTS (SELECT 1 FROM dbo.enrollments AS ep WHERE ep.student_id = s.id AND ep.is_primary = 1) "
                + "              AND NOT EXISTS ("
                + "                  SELECT 1 FROM dbo.enrollments AS ec "
                + "                  WHERE ec.student_id = s.id "
                + "                    AND ec.school_id = ura.school_id "
                + "                    AND ec.enrollment_role COLLATE DATABASE_DEFAULT = N'center_program'"
                + "              ) "
                + "              AND s.school_id = ura.school_id"
                + "          )"
                + "      )"
                + ") "
                + "ORDER BY s.last_name ASC, s.first_name ASC, s.id ASC";

        return JdbcClient.create(ds)
                .sql(sql)
                .params(params)
                .query((rs, rowNum) -> mapStudentOption(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name"),
                        rs.getString("sis_id"),
                        rs.getString("grade_level"),
                        rs.getString("status")))
                .list();
    }

    private StudentExportOption resolveSelectedStudent(
            DataSource ds, List<StudentExportOption> options, Long studentIdFilter) {
        if (studentIdFilter == null) {
            return null;
        }
        for (StudentExportOption option : options) {
            if (option.studentId() == studentIdFilter.longValue()) {
                return option;
            }
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (1)
                               s.id, s.school_id, sc.name AS school_name, s.sis_id,
                               s.first_name, s.last_name, s.preferred_first_name, s.grade_level, s.status
                        FROM dbo.students AS s
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        WHERE s.id = ?
                        """)
                .param(studentIdFilter)
                .query((rs, rowNum) -> mapStudentOption(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getString("school_name"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name"),
                        rs.getString("sis_id"),
                        rs.getString("grade_level"),
                        rs.getString("status")))
                .optional()
                .orElse(null);
    }

    private List<TransferRequestOption> loadTransferRequestsForStudent(DataSource ds, long studentId) {
        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (25)
                               id, direction, partner_district_name, status, requested_date
                        FROM dbo.records_transfer_requests
                        WHERE student_id = ?
                        ORDER BY requested_date DESC, id DESC
                        """)
                .param(studentId)
                .query((rs, rowNum) -> {
                    java.sql.Date sqlDate = rs.getDate("requested_date");
                    return new TransferRequestOption(
                            rs.getLong("id"),
                            rs.getString("direction"),
                            rs.getString("partner_district_name"),
                            rs.getString("status"),
                            sqlDate != null ? sqlDate.toLocalDate() : null);
                })
                .list();
    }

    private static StudentExportOption mapStudentOption(
            long studentId,
            long schoolId,
            String schoolName,
            String first,
            String last,
            String preferred,
            String sisId,
            String gradeLevel,
            String status) {
        String effectiveFirst = (preferred != null && !preferred.isBlank())
                ? preferred.trim()
                : (first != null ? first.trim() : "");
        String display = (last != null ? last.trim() : "") + ", " + effectiveFirst;
        return new StudentExportOption(
                studentId,
                schoolId,
                schoolName != null ? schoolName.trim() : "",
                display,
                sisId != null ? sisId.trim() : "",
                gradeLevel != null ? gradeLevel.trim() : "",
                status != null ? status.trim() : "");
    }

    private static ResponseEntity<String> plainTextError(HttpStatus status, String body) {
        return ResponseEntity.status(status)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(body);
    }

    private static Long parseOptionalId(String raw, String label) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            long value = Long.parseLong(trimmed);
            if (value <= 0) {
                throw new IllegalArgumentException(label + " must be a positive identifier.");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " is invalid.");
        }
    }

    private static Long parsePositiveLongOrNull(String raw) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        try {
            long value = Long.parseLong(trimmed);
            return value > 0 ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static boolean parseBooleanDefaultTrue(String raw) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return true;
        }
        return !("false".equalsIgnoreCase(trimmed)
                || "0".equals(trimmed)
                || "no".equalsIgnoreCase(trimmed)
                || "off".equalsIgnoreCase(trimmed));
    }

    private static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sanitizeBannerText(String raw) {
        String trimmed = clean(raw);
        if (trimmed == null) {
            return null;
        }
        return trimmed.length() > 320 ? trimmed.substring(0, 320) : trimmed;
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private record Context(TenantDescriptor tenant, DataSource ds, long actor) {}
}
