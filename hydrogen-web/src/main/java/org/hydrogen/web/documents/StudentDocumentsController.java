package org.hydrogen.web.documents;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.documents.StudentDocumentAccessService;
import org.hydrogen.domain.documents.StudentDocumentModels;
import org.hydrogen.domain.documents.StudentDocumentModels.ConfidentialityTier;
import org.hydrogen.domain.documents.StudentDocumentModels.DecryptedDocumentPayload;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentAccessDecision;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentAccessDeniedException;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentCategory;
import org.hydrogen.domain.documents.StudentDocumentModels.DocumentSummary;
import org.hydrogen.domain.documents.StudentDocumentModels.UploadDocumentRequest;
import org.hydrogen.domain.documents.StudentDocumentService;
import org.hydrogen.domain.enrollment.Student;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.students.StudentFrame;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Student Profile Cumulative Folder Tab ({@code /students/{studentId}/documents}) and
 * sandboxed encrypted upload/preview/download/supersede/archive handlers ({@code T1-03}, {@code V082}).
 *
 * <p>Every handler enforces {@link AuditsStudentAccess}, {@code Cache-Control: private, no-store},
 * {@code Vary: Cookie}, 3-tier confidentiality checks via {@link StudentDocumentAccessService},
 * and zero student names in {@code <title>} or URLs. Preview and download responses additionally
 * enforce {@code X-Content-Type-Options: nosniff} and
 * {@code Content-Security-Policy: default-src 'none'; sandbox; frame-ancestors 'self'}.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/students/{studentId}/documents")
@AuditsStudentAccess(action = "student_documents")
public class StudentDocumentsController {

    public static final String SANDBOX_CSP = "default-src 'none'; sandbox; frame-ancestors 'self'";

    private static final Set<String> ALLOWED_RESPONSE_MIME_TYPES = Set.of(
            StudentDocumentModels.MIME_PDF,
            StudentDocumentModels.MIME_JPEG,
            StudentDocumentModels.MIME_PNG,
            StudentDocumentModels.MIME_WEBP);

    private final TenantPoolManager pools;
    private final StudentService students;
    private final StudentDocumentAccessService accessService;
    private final StudentDocumentService documentService;

    public StudentDocumentsController(
            TenantPoolManager pools,
            StudentService students,
            StudentDocumentAccessService accessService,
            StudentDocumentService documentService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.students = Objects.requireNonNull(students, "students");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.documentService = Objects.requireNonNull(documentService, "documentService");
    }

    // ---- Tab View --------------------------------------------------------------------------------------

    @GetMapping
    @AuditsStudentAccess(action = "student_documents_view")
    public String viewTab(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "category", required = false, defaultValue = "") String categoryRaw,
            @RequestParam(name = "includeSuperseded", defaultValue = "false") boolean includeSuperseded,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            @RequestParam(name = "prefillCategory", required = false) String prefillCategoryRaw,
            @RequestParam(name = "linkedEntityKind", required = false) String linkedEntityKindRaw,
            @RequestParam(name = "linkedEntityId", required = false) Long linkedEntityId,
            @RequestParam(name = "upload", defaultValue = "false") boolean openUpload,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        Student student = requireStudent(ds, studentId);
        DocumentAccessDecision decision = accessService.evaluateForStudent(ds, actor, studentId);
        if (!decision.canView()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view student documents.");
        }

        String selectedCategory = normalizeCategoryKeyOrEmpty(categoryRaw);
        String filterArg = selectedCategory.isEmpty() ? null : selectedCategory;
        List<DocumentSummary> docs = documentService.listForStudent(ds, actor, studentId, filterArg, includeSuperseded);

        String prefillCategory = normalizeCategoryKeyOrEmpty(prefillCategoryRaw);
        if (prefillCategory.isEmpty() && !selectedCategory.isEmpty()) {
            prefillCategory = selectedCategory;
        }
        String prefillLinkKind = normalizeLinkedEntityKindOrEmpty(linkedEntityKindRaw);
        Long prefillLinkId = (prefillLinkKind.isEmpty() || linkedEntityId == null || linkedEntityId <= 0)
                ? null
                : linkedEntityId;

        String cleanQ = q == null ? "" : q.trim();
        StudentFrame frame = new StudentFrame(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                student,
                "documents",
                cleanQ,
                StudentFrame.resolveNeighbors(studentId, cleanQ),
                null,
                decision.canManage());

        model.addAttribute("frame", frame);
        model.addAttribute("decision", decision);
        model.addAttribute("documents", docs);
        model.addAttribute("categories", Arrays.asList(DocumentCategory.values()));
        model.addAttribute("selectedCategory", selectedCategory);
        model.addAttribute("includeSuperseded", includeSuperseded);
        model.addAttribute("notice", blankToNull(notice));
        model.addAttribute("error", blankToNull(error));
        model.addAttribute("prefillCategory", prefillCategory);
        model.addAttribute("prefillLinkedEntityKind", prefillLinkKind);
        model.addAttribute("prefillLinkedEntityId", prefillLinkId);
        model.addAttribute("openUploadPanel", openUpload || !prefillLinkKind.isEmpty());
        return "documents/student_tab";
    }

    // ---- Upload ----------------------------------------------------------------------------------------

    @PostMapping
    @AuditsStudentAccess(action = "student_documents_upload")
    public RedirectView upload(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "file", required = false) MultipartFile file,
            @RequestParam(name = "categoryKey", required = false) String categoryKey,
            @RequestParam(name = "title", required = false) String title,
            @RequestParam(name = "documentDate", required = false) String documentDateRaw,
            @RequestParam(name = "expiresOn", required = false) String expiresOnRaw,
            @RequestParam(name = "linkedEntityKind", required = false) String linkedEntityKind,
            @RequestParam(name = "linkedEntityId", required = false) Long linkedEntityId,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "category", required = false) String filterCategory,
            @RequestParam(name = "includeSuperseded", defaultValue = "false") boolean includeSuperseded,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        Student student = requireStudent(ds, studentId);
        if (!accessService.canManageStudentDocuments(ds, actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to upload student documents.");
        }

        if (file == null || file.isEmpty()) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null, "Choose a file to upload.");
        }
        if (file.getSize() > StudentDocumentModels.MAX_DOCUMENT_BYTES) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null,
                    "File exceeds the 10 MB maximum size.");
        }

        try {
            byte[] rawBytes = file.getBytes();
            if (rawBytes.length == 0) {
                return redirectTab(studentId, q, filterCategory, includeSuperseded, null, "Choose a file to upload.");
            }
            if (rawBytes.length > StudentDocumentModels.MAX_DOCUMENT_BYTES) {
                return redirectTab(studentId, q, filterCategory, includeSuperseded, null,
                        "File exceeds the 10 MB maximum size.");
            }

            LocalDate docDate = parseOptionalDate(documentDateRaw, "Document date");
            LocalDate expiresOn = parseOptionalDate(expiresOnRaw, "Expiration date");
            String origName = file.getOriginalFilename();
            String effectiveTitle = blankToNull(title) != null ? title.trim() : blankToNull(origName);
            String cleanLinkKind = blankToNull(linkedEntityKind);
            Long cleanLinkId = cleanLinkKind == null ? null : linkedEntityId;

            UploadDocumentRequest uploadReq = new UploadDocumentRequest(
                    studentId,
                    null,
                    student.schoolId(),
                    categoryKey,
                    null,
                    effectiveTitle,
                    origName,
                    file.getContentType(),
                    rawBytes,
                    docDate,
                    expiresOn,
                    cleanLinkKind,
                    cleanLinkId);

            documentService.uploadDocument(ds, tenant.slug(), actor, uploadReq);
            return redirectTab(studentId, q, filterCategory, includeSuperseded,
                    "Document uploaded and encrypted.", null);
        } catch (DocumentAccessDeniedException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null, safeError(ex.getMessage()));
        } catch (IOException ex) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null,
                    "Could not read the uploaded file.");
        }
    }

    // ---- Sandboxed Preview & Download ------------------------------------------------------------------

    @GetMapping("/{docId}/preview")
    @AuditsStudentAccess(action = "student_documents_preview")
    public ResponseEntity<byte[]> preview(
            @PathVariable("studentId") long studentId,
            @PathVariable("docId") long docId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return serveDocument(studentId, docId, StudentDocumentModels.EVENT_PREVIEW, true, request, response);
    }

    @GetMapping("/{docId}/download")
    @AuditsStudentAccess(action = "student_documents_download")
    public ResponseEntity<byte[]> download(
            @PathVariable("studentId") long studentId,
            @PathVariable("docId") long docId,
            HttpServletRequest request,
            HttpServletResponse response) {
        return serveDocument(studentId, docId, StudentDocumentModels.EVENT_DOWNLOAD, false, request, response);
    }

    private ResponseEntity<byte[]> serveDocument(
            long studentId,
            long docId,
            String eventKind,
            boolean inline,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        requireStudent(ds, studentId);
        DocumentAccessDecision decision = accessService.evaluateForStudent(ds, actor, studentId);
        if (!decision.canView()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to view student documents.");
        }

        requireOwnedByStudent(ds, studentId, docId);

        DecryptedDocumentPayload payload;
        try {
            payload = documentService.loadDecrypted(ds, tenant.slug(), actor, docId, eventKind);
        } catch (DocumentAccessDeniedException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found.", ex);
        }

        DocumentSummary summary = payload.summary();
        if (!Long.valueOf(studentId).equals(summary.studentId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found.");
        }

        String contentType = summary.contentType() == null
                ? ""
                : summary.contentType().trim().toLowerCase(Locale.ROOT);
        MediaType mediaType = ALLOWED_RESPONSE_MIME_TYPES.contains(contentType)
                ? MediaType.parseMediaType(contentType)
                : MediaType.APPLICATION_OCTET_STREAM;

        String safeName = safeDownloadFilename(summary.originalFilename(), summary.id());
        ContentDisposition disposition = (inline ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(safeName, StandardCharsets.UTF_8)
                .build();

        // Set strict sandbox headers on both the servlet response and ResponseEntity so no filter overrides them.
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("Content-Security-Policy", SANDBOX_CSP);
        response.setHeader("X-Frame-Options", inline ? "SAMEORIGIN" : "DENY");

        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("Content-Security-Policy", SANDBOX_CSP)
                .header("X-Frame-Options", inline ? "SAMEORIGIN" : "DENY")
                .body(payload.plaintextBytes());
    }

    // ---- Supersede -------------------------------------------------------------------------------------

    @PostMapping("/{docId}/supersede")
    @AuditsStudentAccess(action = "student_documents_upload")
    public RedirectView supersede(
            @PathVariable("studentId") long studentId,
            @PathVariable("docId") long docId,
            @RequestParam(name = "file", required = false) MultipartFile file,
            @RequestParam(name = "categoryKey", required = false) String categoryKey,
            @RequestParam(name = "title", required = false) String title,
            @RequestParam(name = "documentDate", required = false) String documentDateRaw,
            @RequestParam(name = "expiresOn", required = false) String expiresOnRaw,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "category", required = false) String filterCategory,
            @RequestParam(name = "includeSuperseded", defaultValue = "false") boolean includeSuperseded,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        Student student = requireStudent(ds, studentId);
        if (!accessService.canManageStudentDocuments(ds, actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to supersede student documents.");
        }
        requireOwnedByStudent(ds, studentId, docId);

        if (file == null || file.isEmpty()) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null,
                    "Choose a replacement file to upload.");
        }
        if (file.getSize() > StudentDocumentModels.MAX_DOCUMENT_BYTES) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null,
                    "Replacement file exceeds the 10 MB maximum size.");
        }

        try {
            byte[] rawBytes = file.getBytes();
            if (rawBytes.length == 0) {
                return redirectTab(studentId, q, filterCategory, includeSuperseded, null,
                        "Choose a replacement file to upload.");
            }
            if (rawBytes.length > StudentDocumentModels.MAX_DOCUMENT_BYTES) {
                return redirectTab(studentId, q, filterCategory, includeSuperseded, null,
                        "Replacement file exceeds the 10 MB maximum size.");
            }

            LocalDate docDate = parseOptionalDate(documentDateRaw, "Document date");
            LocalDate expiresOn = parseOptionalDate(expiresOnRaw, "Expiration date");

            UploadDocumentRequest replacementReq = new UploadDocumentRequest(
                    studentId,
                    null,
                    student.schoolId(),
                    blankToNull(categoryKey),
                    null,
                    blankToNull(title),
                    file.getOriginalFilename(),
                    file.getContentType(),
                    rawBytes,
                    docDate,
                    expiresOn,
                    null,
                    null);

            documentService.supersedeDocument(ds, tenant.slug(), actor, docId, replacementReq);
            return redirectTab(studentId, q, filterCategory, includeSuperseded,
                    "Replacement document uploaded; prior version marked superseded.", null);
        } catch (DocumentAccessDeniedException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null, safeError(ex.getMessage()));
        } catch (IllegalStateException ex) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null, safeError(ex.getMessage()));
        } catch (IOException ex) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null,
                    "Could not read the replacement file.");
        }
    }

    // ---- Archive (Legal-Hold Enforced) -----------------------------------------------------------------

    @PostMapping("/{docId}/archive")
    @AuditsStudentAccess(action = "student_documents_archive")
    public RedirectView archive(
            @PathVariable("studentId") long studentId,
            @PathVariable("docId") long docId,
            @RequestParam(name = "reason", required = false) String reason,
            @RequestParam(name = "q", defaultValue = "") String q,
            @RequestParam(name = "category", required = false) String filterCategory,
            @RequestParam(name = "includeSuperseded", defaultValue = "false") boolean includeSuperseded,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        requireStudent(ds, studentId);
        if (!accessService.canManageStudentDocuments(ds, actor, studentId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to archive student documents.");
        }
        requireOwnedByStudent(ds, studentId, docId);

        try {
            documentService.archiveDocument(ds, actor, docId, blankToNull(reason));
            return redirectTab(studentId, q, filterCategory, includeSuperseded, "Document archived.", null);
        } catch (DocumentAccessDeniedException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (SecurityException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null, safeError(ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return redirectTab(studentId, q, filterCategory, includeSuperseded, null, safeError(ex.getMessage()));
        }
    }

    // ---- Template Formatting Helpers -------------------------------------------------------------------

    public static String tierLabel(String tierKey) {
        if (ConfidentialityTier.TIER3_CONFIDENTIAL.key().equals(tierKey)) {
            return "Tier 3 · Confidential";
        }
        if (ConfidentialityTier.TIER2_RESTRICTED.key().equals(tierKey)) {
            return "Tier 2 · Restricted";
        }
        return "Tier 1 · Standard";
    }

    public static String tierChipClass(String tierKey) {
        if (ConfidentialityTier.TIER3_CONFIDENTIAL.key().equals(tierKey)) {
            return "sdoc-tier-chip sdoc-tier-chip--t3";
        }
        if (ConfidentialityTier.TIER2_RESTRICTED.key().equals(tierKey)) {
            return "sdoc-tier-chip sdoc-tier-chip--t2";
        }
        return "sdoc-tier-chip sdoc-tier-chip--t1";
    }

    public static String mimeShortLabel(String contentType) {
        if (StudentDocumentModels.MIME_PDF.equalsIgnoreCase(contentType)) {
            return "PDF";
        }
        if (StudentDocumentModels.MIME_JPEG.equalsIgnoreCase(contentType)) {
            return "JPEG";
        }
        if (StudentDocumentModels.MIME_PNG.equalsIgnoreCase(contentType)) {
            return "PNG";
        }
        if (StudentDocumentModels.MIME_WEBP.equalsIgnoreCase(contentType)) {
            return "WebP";
        }
        return "File";
    }

    public static String formatBytes(int byteSize) {
        if (byteSize < 1024) {
            return byteSize + " B";
        }
        double kb = byteSize / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.US, "%.1f KB", kb);
        }
        return String.format(Locale.US, "%.2f MB", kb / 1024.0);
    }

    public static String linkedEntityLabel(String kind) {
        if (kind == null || kind.isBlank()) {
            return "";
        }
        return switch (kind) {
            case StudentDocumentModels.LINK_PRE_ENROLLMENT_CHECKLIST -> "Linked: Enrollment checklist";
            case StudentDocumentModels.LINK_HEALTH_IMMUNIZATION -> "Linked: Immunization";
            case StudentDocumentModels.LINK_HEALTH_WAIVER -> "Linked: Immunization waiver";
            case StudentDocumentModels.LINK_HEALTH_PHYSICAL -> "Linked: Sports physical";
            case StudentDocumentModels.LINK_SUPPORT_PLAN -> "Linked: Support plan";
            case StudentDocumentModels.LINK_STUDENT_GUARDIAN -> "Linked: Guardian record";
            default -> "Linked record";
        };
    }

    public static String filterHref(long studentId, String q, String categoryKey, boolean includeSuperseded) {
        StringBuilder sb = new StringBuilder("/students/").append(studentId).append("/documents");
        char sep = '?';
        if (categoryKey != null && !categoryKey.isBlank()) {
            sb.append(sep).append("category=").append(enc(categoryKey.trim()));
            sep = '&';
        }
        if (includeSuperseded) {
            sb.append(sep).append("includeSuperseded=true");
            sep = '&';
        }
        if (q != null && !q.isBlank()) {
            sb.append(sep).append("q=").append(enc(q.trim()));
        }
        return sb.toString();
    }

    // ---- Internal Helpers ------------------------------------------------------------------------------

    private Student requireStudent(DataSource ds, long studentId) {
        return students.find(ds, studentId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found."));
    }

    private static void requireOwnedByStudent(DataSource ds, long studentId, long docId) {
        if (docId <= 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found.");
        }
        Optional<Long> ownerOpt = JdbcClient.create(ds)
                .sql("SELECT student_id FROM dbo.student_documents WHERE id = ?")
                .param(docId)
                .query((rs, rowNum) -> {
                    long owner = rs.getLong(1);
                    return rs.wasNull() ? -1L : owner;
                })
                .optional();
        if (ownerOpt.isEmpty() || ownerOpt.get().longValue() != studentId) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found.");
        }
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null && user.userId() > 0) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required.");
    }

    private static String normalizeCategoryKeyOrEmpty(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return DocumentCategory.fromKey(raw).key();
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static String normalizeLinkedEntityKindOrEmpty(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return StudentDocumentModels.VALID_LINKED_ENTITY_KINDS.contains(normalized) ? normalized : "";
    }

    private static LocalDate parseOptionalDate(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(label + " must use YYYY-MM-DD format.");
        }
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String safeError(String message) {
        if (message == null || message.isBlank()) {
            return "Document request could not be completed.";
        }
        String clean = message.replace('\r', ' ').replace('\n', ' ').trim();
        return clean.length() > 280 ? clean.substring(0, 280) : clean;
    }

    private static String safeDownloadFilename(String originalFilename, long docId) {
        if (originalFilename == null || originalFilename.isBlank()) {
            return "document-" + docId;
        }
        String base = originalFilename.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        StringBuilder clean = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char ch = base.charAt(i);
            if (ch >= 0x20 && ch <= 0x7E && ch != '"' && ch != ';' && ch != '\\' && ch != '/') {
                clean.append(ch);
            } else if (ch == ' ') {
                clean.append(' ');
            }
        }
        String result = clean.toString().trim();
        return result.isEmpty() ? ("document-" + docId) : result;
    }

    private static RedirectView redirectTab(
            long studentId,
            String q,
            String filterCategory,
            boolean includeSuperseded,
            String notice,
            String error) {
        StringBuilder sb = new StringBuilder("/students/").append(studentId).append("/documents");
        char sep = '?';
        String cleanCat = normalizeCategoryKeyOrEmpty(filterCategory);
        if (!cleanCat.isEmpty()) {
            sb.append(sep).append("category=").append(enc(cleanCat));
            sep = '&';
        }
        if (includeSuperseded) {
            sb.append(sep).append("includeSuperseded=true");
            sep = '&';
        }
        if (q != null && !q.isBlank()) {
            sb.append(sep).append("q=").append(enc(q.trim()));
            sep = '&';
        }
        if (notice != null && !notice.isBlank()) {
            sb.append(sep).append("notice=").append(enc(notice));
            sep = '&';
        }
        if (error != null && !error.isBlank()) {
            sb.append(sep).append("error=").append(enc(error));
        }
        String target = sb.toString();
        // Guarantee strictly local redirect target.
        URI uri = URI.create(target);
        if (uri.isAbsolute() || !target.startsWith("/students/")) {
            target = "/students/" + studentId + "/documents";
        }
        RedirectView view = new RedirectView(target);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return view;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
