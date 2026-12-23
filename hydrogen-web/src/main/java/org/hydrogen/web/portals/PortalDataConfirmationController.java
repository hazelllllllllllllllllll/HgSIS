package org.hydrogen.web.portals;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.olr.AnnualDataConfirmationService;
import org.hydrogen.domain.olr.OlrModels.AnnualConfirmationSubmitRequest;
import org.hydrogen.domain.olr.OlrModels.ConfirmationStudentDraft;
import org.hydrogen.domain.olr.OlrModels.OlrCampaignView;
import org.hydrogen.domain.olr.PublicOlrService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Returning-family Annual Data Confirmation routes inside the Family Portal ({@code /portal/confirm}).
 *
 * <ul>
 *   <li>{@code GET /portal/confirm}: renders per-child confirmation progress cards and the 4-step confirmation
 *       form (1. Student Info + Home Language, 2. Address + Guardian Contact, 3. Emergency Contact + Pickup,
 *       4. Directory Opt-Out + Handbook Acknowledgment + Typed E-Signature).</li>
 *   <li>{@code POST /portal/confirm/{studentId}}: validates handbook acknowledgment and typed e-signature,
 *       persists confirmation via {@link AnnualDataConfirmationService}, and redirects back to
 *       {@code /portal/confirm} with a status notice (noting residency proof review when the residential address
 *       changed).</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/portal/confirm")
@AuditsStudentAccess(action = "portal_annual_confirmation_view")
public class PortalDataConfirmationController {

    private final TenantPoolManager pools;
    private final PublicOlrService publicOlrService;
    private final AnnualDataConfirmationService annualDataConfirmationService;
    private final PortalChromeLoader portalChromeLoader;

    @Autowired
    public PortalDataConfirmationController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            PublicOlrService publicOlrService,
            AnnualDataConfirmationService annualDataConfirmationService,
            ObjectProvider<PortalChromeLoader> portalChromeLoader) {
        this.pools = pools;
        this.publicOlrService = publicOlrService;
        this.annualDataConfirmationService = annualDataConfirmationService;
        PortalChromeLoader resolvedChrome =
                portalChromeLoader != null ? portalChromeLoader.getIfAvailable() : null;
        this.portalChromeLoader =
                resolvedChrome != null ? resolvedChrome : new PortalChromeLoader(portalService);
    }

    @GetMapping
    @AuditsStudentAccess(action = "portal_annual_confirmation_view")
    public ModelAndView showConfirmation(
            @RequestParam(name = "studentId", required = false) Long selectedStudentId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        List<ConfirmationStudentDraft> students =
                annualDataConfirmationService.listGuardianStudentsForConfirmation(dataSource, actor);
        if (students.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Annual data confirmation is available to guardians with active linked students.");
        }

        ConfirmationStudentDraft selectedStudent = resolveSelectedStudent(students, selectedStudentId);
        OlrCampaignView campaign = publicOlrService.loadCurrentCampaign(dataSource);

        int confirmedCount = 0;
        int residencyReviewCount = 0;
        int pendingCount = 0;
        for (ConfirmationStudentDraft draft : students) {
            String status = draft.status() == null ? AnnualDataConfirmationService.STATUS_PENDING : draft.status();
            if (AnnualDataConfirmationService.STATUS_CONFIRMED.equalsIgnoreCase(status)) {
                confirmedCount++;
            } else if (AnnualDataConfirmationService.STATUS_RESIDENCY_REVIEW.equalsIgnoreCase(status)) {
                residencyReviewCount++;
            } else {
                pendingCount++;
            }
        }

        PortalChromeModel portalChrome = portalChromeLoader.load(
                dataSource, actor, null, PortalChromeModel.TAB_HOME, true, true, true, true, 0);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal/confirm");
        model.put("portalChrome", portalChrome);
        model.put("campaign", campaign);
        model.put("students", students);
        model.put("selectedStudent", selectedStudent);
        model.put("totalCount", students.size());
        model.put("completedCount", confirmedCount + residencyReviewCount);
        model.put("confirmedCount", confirmedCount);
        model.put("residencyReviewCount", residencyReviewCount);
        model.put("pendingCount", pendingCount);
        model.put("notice", sanitizeMessage(notice));
        model.put("error", sanitizeMessage(error));
        return new ModelAndView("portals/confirm", model);
    }

    @PostMapping("/{studentId}")
    @AuditsStudentAccess(action = "portal_annual_confirmation_submit")
    public ModelAndView submitConfirmation(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "preferredFirstName", required = false) String preferredFirstName,
            @RequestParam(name = "homeLanguage", required = false) String homeLanguage,
            @RequestParam(name = "streetLine1", required = false) String streetLine1,
            @RequestParam(name = "streetLine2", required = false) String streetLine2,
            @RequestParam(name = "city", required = false) String city,
            @RequestParam(name = "stateCode", required = false) String stateCode,
            @RequestParam(name = "postalCode", required = false) String postalCode,
            @RequestParam(name = "guardianPhoneMobile", required = false) String guardianPhoneMobile,
            @RequestParam(name = "guardianEmail", required = false) String guardianEmail,
            @RequestParam(name = "emergencyContactName", required = false) String emergencyContactName,
            @RequestParam(name = "emergencyContactPhone", required = false) String emergencyContactPhone,
            @RequestParam(name = "directoryOptOut", defaultValue = "false") boolean directoryOptOut,
            @RequestParam(name = "handbookAcknowledged", defaultValue = "false") boolean handbookAcknowledged,
            @RequestParam(name = "eSignedName", defaultValue = "") String eSignedName,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        List<ConfirmationStudentDraft> students =
                annualDataConfirmationService.listGuardianStudentsForConfirmation(dataSource, actor);
        boolean linked = students.stream().anyMatch(s -> s.studentId() == studentId);
        if (!linked) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You do not have permission to submit annual data confirmation for this student.");
        }

        if (!handbookAcknowledged) {
            return redirectWithError(
                    studentId,
                    "Please check the handbook acknowledgment box so we can save your annual confirmation.");
        }
        String trimmedSignature = eSignedName == null ? "" : eSignedName.trim();
        if (trimmedSignature.isEmpty()) {
            return redirectWithError(
                    studentId,
                    "Please type your full legal name as your electronic signature.");
        }

        AnnualConfirmationSubmitRequest submitRequest = new AnnualConfirmationSubmitRequest(
                studentId,
                blankToNull(preferredFirstName),
                blankToNull(homeLanguage),
                blankToNull(streetLine1),
                blankToNull(streetLine2),
                blankToNull(city),
                blankToNull(stateCode),
                blankToNull(postalCode),
                blankToNull(guardianPhoneMobile),
                blankToNull(guardianEmail),
                blankToNull(emergencyContactName),
                blankToNull(emergencyContactPhone),
                directoryOptOut,
                handbookAcknowledged,
                trimmedSignature);

        ConfirmationStudentDraft saved;
        try {
            saved = annualDataConfirmationService.submitConfirmation(dataSource, actor, submitRequest);
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            String message = ex.getMessage() == null || ex.getMessage().isBlank()
                    ? "We could not save your annual confirmation. Please check the fields and try again."
                    : ex.getMessage().trim();
            return redirectWithError(studentId, message);
        }

        boolean needsResidencyReview = saved.addressChanged()
                || AnnualDataConfirmationService.STATUS_RESIDENCY_REVIEW.equalsIgnoreCase(saved.status());
        String noticeMessage = needsResidencyReview
                ? "Thank you — we received your annual confirmation and queued your updated address for residency proof review. Your verified address stays on file until our registrar completes review."
                : "Thank you — we saved your annual data confirmation for this school year.";

        RedirectView redirect = new RedirectView(
                "/portal/confirm?notice=" + URLEncoder.encode(noticeMessage, StandardCharsets.UTF_8),
                true,
                false,
                false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private static ConfirmationStudentDraft resolveSelectedStudent(
            List<ConfirmationStudentDraft> students, Long selectedStudentId) {
        if (selectedStudentId != null) {
            for (ConfirmationStudentDraft draft : students) {
                if (draft.studentId() == selectedStudentId.longValue()) {
                    return draft;
                }
            }
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You do not have permission to view annual data confirmation for this student.");
        }
        for (ConfirmationStudentDraft draft : students) {
            if (draft.status() == null
                    || AnnualDataConfirmationService.STATUS_PENDING.equalsIgnoreCase(draft.status())) {
                return draft;
            }
        }
        return students.getFirst();
    }

    private static ModelAndView redirectWithError(long studentId, String message) {
        String safe = sanitizeMessage(message);
        RedirectView redirect = new RedirectView(
                "/portal/confirm?studentId="
                        + studentId
                        + "&error="
                        + URLEncoder.encode(safe == null ? "Unable to save confirmation." : safe, StandardCharsets.UTF_8),
                true,
                false,
                false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static long requireActor(HttpServletRequest request) {
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static String blankToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 260 ? trimmed.substring(0, 260) : trimmed;
    }
}
