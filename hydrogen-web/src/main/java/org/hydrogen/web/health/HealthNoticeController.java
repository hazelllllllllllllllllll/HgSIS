package org.hydrogen.web.health;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.health.HealthNoticeService;
import org.hydrogen.domain.health.HealthNoticeService.ComplianceNoticeDocument;
import org.hydrogen.domain.health.HealthNoticeService.QueuedOutreachResult;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Web controller for School Health Emergency Action Plan PDFs, multilingual MCIR/screening compliance
 * notices (PDF for Latin scripts {@code en}/{@code es}, UTF-8 print view for {@code ar}/{@code bn}),
 * and FERPA-gated family outreach dispatch.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "health_notices")
public class HealthNoticeController {

    private final TenantPoolManager pools;
    private final HealthNoticeService notices;

    public HealthNoticeController(TenantPoolManager pools, HealthNoticeService notices) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.notices = Objects.requireNonNull(notices, "notices");
    }

    @GetMapping("/students/{studentId}/health/action-plan.pdf")
    @AuditsStudentAccess(action = "printed_health_action_plan")
    public ResponseEntity<byte[]> actionPlanPdf(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request) {
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = notices.renderActionPlanPdf(ds, actor, tenant.displayName(), studentId);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"action-plan.pdf\"")
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    @GetMapping("/students/{studentId}/health/compliance-notice.pdf")
    @AuditsStudentAccess(action = "printed_health_compliance_notice_pdf")
    public ResponseEntity<byte[]> complianceNoticePdf(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "type", required = false, defaultValue = "mcir") String noticeType,
            @RequestParam(name = "lang", required = false) String lang,
            HttpServletRequest request) {
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        ComplianceNoticeDocument doc;
        try {
            doc = notices.buildComplianceNotice(ds, actor, tenant.displayName(), studentId, noticeType, lang);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }

        // Option A: redirect Arabic/Bengali to the full UTF-8 HTML print view.
        if (!doc.pdfSupported()) {
            URI location = UriComponentsBuilder.fromPath("/students/{studentId}/health/compliance-notice")
                    .queryParam("type", doc.noticeType())
                    .queryParam("lang", doc.languageCode())
                    .buildAndExpand(studentId)
                    .toUri();
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .location(location)
                    .build();
        }

        byte[] pdf;
        try {
            pdf = notices.renderComplianceLetterPdf(
                    ds, actor, tenant.displayName(), studentId, doc.noticeType(), doc.languageCode());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        String fileName = "compliance-notice-" + doc.languageCode() + ".pdf";
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + fileName + "\"")
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    @GetMapping("/students/{studentId}/health/compliance-notice")
    @AuditsStudentAccess(action = "viewed_health_compliance_notice")
    public String complianceNoticePrint(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "type", required = false, defaultValue = "mcir") String noticeType,
            @RequestParam(name = "lang", required = false) String lang,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        ComplianceNoticeDocument doc;
        try {
            doc = notices.buildComplianceNotice(ds, actor, tenant.displayName(), studentId, noticeType, lang);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }

        model.addAttribute("studentId", studentId);
        model.addAttribute("notice", doc);
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("cspNonce", TemplateSecurity.cspNonce());
        return "health/compliance_notice_print";
    }

    @PostMapping("/students/{studentId}/health/send-notice")
    @AuditsStudentAccess(action = "queued_health_compliance_notice")
    public String sendOutreachNotice(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "noticeType", required = false, defaultValue = "mcir") String noticeType,
            @RequestParam(name = "lang", required = false) String lang,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        try {
            QueuedOutreachResult result = notices.queueOutreachNotice(
                    ds, actor, tenant.displayName(), studentId, noticeType, lang);
            StringBuilder msg = new StringBuilder("Compliance notice (")
                    .append(result.languageCode())
                    .append("): ")
                    .append(result.queuedCount())
                    .append(" queued");
            if (result.suppressedFerpaAge18Count() > 0) {
                msg.append(", ").append(result.suppressedFerpaAge18Count()).append(" suppressed (FERPA Age-18)");
            }
            if (result.suppressedOptOutCount() > 0) {
                msg.append(", ").append(result.suppressedOptOutCount()).append(" suppressed (opt-out/no-contact)");
            }
            if (result.skippedNoDestinationCount() > 0) {
                msg.append(", ").append(result.skippedNoDestinationCount()).append(" skipped (no contact info)");
            }
            msg.append('.');
            redirect.addAttribute("notice", msg.toString());
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/students/" + studentId + "/health";
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        var user = TemplateSecurity.currentUser();
        if (user != null) {
            return user.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in required");
    }
}
