package org.hydrogen.web.forms;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.forms.DigitalFormPdfService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.server.ResponseStatusException;

/**
 * Zero-egress PDF download controller for signed Digital Form certificates and batch assignment
 * signed-roster archives ({@code V090}).
 *
 * <p>Routes:
 * <ul>
 *   <li>{@code GET /portal/students/{studentId}/forms/submissions/{submissionId}/signed.pdf} — Portal
 *       family/student signed certificate (enforces portal access + student ownership match);</li>
 *   <li>{@code GET /forms/submissions/{submissionId}/signed.pdf} — Staff signed certificate (enforces
 *       {@code forms.track} + school/section reach);</li>
 *   <li>{@code GET /forms/assignments/{id}/archive.pdf} — Staff batch signed-roster PDF archive for
 *       chaperones and records retention (enforces {@code forms.track} + school/section reach).</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "digital_form_pdf")
public class DigitalFormPdfController {

    private final TenantPoolManager pools;
    private final DigitalFormPdfService pdfService;

    public DigitalFormPdfController(
            TenantPoolManager pools,
            DigitalFormPdfService pdfService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.pdfService = Objects.requireNonNull(pdfService, "pdfService");
    }

    @GetMapping(
            path = "/portal/students/{studentId}/forms/submissions/{submissionId}/signed.pdf",
            produces = MediaType.APPLICATION_PDF_VALUE)
    @AuditsStudentAccess(action = "downloaded_portal_signed_form_pdf")
    public ResponseEntity<byte[]> portalSignedCertificatePdf(
            @PathVariable("studentId") long studentId,
            @PathVariable("submissionId") long submissionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        byte[] pdf;
        try {
            pdf = pdfService.renderPortalSignedCertificatePdf(
                    dataSource, actor, tenant.displayName(), studentId, submissionId);
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (IllegalArgumentException notFound) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFound.getMessage(), notFound);
        }
        return pdfResponse(pdf, "signed-form-" + submissionId + ".pdf");
    }

    @GetMapping(
            path = "/forms/submissions/{submissionId}/signed.pdf",
            produces = MediaType.APPLICATION_PDF_VALUE)
    @AuditsStudentAccess(action = "downloaded_staff_signed_form_pdf")
    public ResponseEntity<byte[]> staffSignedCertificatePdf(
            @PathVariable("submissionId") long submissionId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        byte[] pdf;
        try {
            pdf = pdfService.renderStaffSignedCertificatePdf(
                    dataSource, actor, tenant.displayName(), submissionId);
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (IllegalArgumentException notFound) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFound.getMessage(), notFound);
        }
        return pdfResponse(pdf, "signed-form-" + submissionId + ".pdf");
    }

    @GetMapping(
            path = "/forms/assignments/{id}/archive.pdf",
            produces = MediaType.APPLICATION_PDF_VALUE)
    @AuditsStudentAccess(action = "downloaded_form_assignment_archive_pdf")
    public ResponseEntity<byte[]> assignmentArchivePdf(
            @PathVariable("id") long assignmentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        byte[] pdf;
        try {
            pdf = pdfService.renderAssignmentArchivePdf(
                    dataSource, actor, tenant.displayName(), assignmentId);
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (IllegalArgumentException notFound) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFound.getMessage(), notFound);
        }
        return pdfResponse(pdf, "form-assignment-" + assignmentId + "-archive.pdf");
    }

    private static ResponseEntity<byte[]> pdfResponse(byte[] pdf, String filename) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(filename, StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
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
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }
}
