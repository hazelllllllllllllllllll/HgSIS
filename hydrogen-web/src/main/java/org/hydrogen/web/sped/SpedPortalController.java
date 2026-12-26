package org.hydrogen.web.sped;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.PortalAccessService.LinkedStudentCard;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.domain.sped.SpecialProgramsModels.PortalSpecialProgramsSummary;
import org.hydrogen.domain.sped.SpecialProgramsModels.PwnPrintView;
import org.hydrogen.domain.sped.SpecialProgramsModels.SubmitPortalConsentCommand;
import org.hydrogen.domain.sped.SpecialProgramsPhase2Models.PublishedProgressReportSummary;
import org.hydrogen.domain.sped.SpedAccessDeniedException;
import org.hydrogen.domain.sped.SpedCustomFormService;
import org.hydrogen.domain.sped.SpedCustomFormService.SpedPlanFormView;
import org.hydrogen.domain.sped.SpedNotFoundException;
import org.hydrogen.domain.sped.SpedPortalService;
import org.hydrogen.domain.sped.SpedValidationException;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.ModelAndView;

/**
 * Parent (Family) and Adult-Student Portal controller for Special Programs views, finalized Prior Written Notices,
 * and electronic consent signatures gated by FERPA custody, {@code no_contact}, and IDEA Age-18 Transfer of Rights.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@AuditsStudentAccess(action = "portal_sped")
public class SpedPortalController {

    private final SpedWeb web;
    private final SpedPortalService spedPortalService;
    private final PortalAccessService portalAccessService;
    private final PortalChromeLoader portalChromeLoader;
    private volatile SpedCustomFormService customFormService;

    @Autowired(required = false)
    public void setCustomFormService(SpedCustomFormService customFormService) {
        this.customFormService = customFormService;
    }

    @Autowired
    public SpedPortalController(
            SpedWeb web,
            SpedPortalService spedPortalService,
            ObjectProvider<PortalAccessService> portalAccessServiceProvider,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider) {
        this.web = Objects.requireNonNull(web, "web");
        this.spedPortalService = Objects.requireNonNull(spedPortalService, "spedPortalService");
        this.portalAccessService = portalAccessServiceProvider != null
                ? portalAccessServiceProvider.getIfAvailable(PortalAccessService::new)
                : new PortalAccessService();
        PortalChromeLoader resolved = portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
        this.portalChromeLoader = resolved != null ? resolved : new PortalChromeLoader(this.portalAccessService);
    }

    public SpedPortalController(
            SpedWeb web,
            SpedPortalService spedPortalService,
            ObjectProvider<PortalAccessService> portalAccessServiceProvider) {
        this(web, spedPortalService, portalAccessServiceProvider, null);
    }

    @ExceptionHandler(SpedAccessDeniedException.class)
    public ResponseEntity<Void> handleDenied(SpedAccessDeniedException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @ExceptionHandler(SpedNotFoundException.class)
    public ResponseEntity<Void> handleNotFound(SpedNotFoundException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    @ExceptionHandler(SpedValidationException.class)
    public ResponseEntity<Void> handleValidation(SpedValidationException ex, HttpServletResponse response) {
        web.noStore(response);
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).build();
    }

    @GetMapping("/portal/students/{studentId}/special-programs")
    @AuditsStudentAccess(action = "viewed_portal_sped")
    public ModelAndView viewSpecialPrograms(
            @PathVariable("studentId") long studentId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        DataSource ds = web.ds();

        AccessDecision decision = portalAccessService.authorizeStudentAccess(ds, actor, studentId);
        if (!decision.allowed()) {
            if (decision.status() == AccessStatus.AGE_18_CONSENT_REQUIRED) {
                Map<String, Object> blocked = SpedWeb.model();
                blocked.put("districtName", web.tenant().displayName());
                blocked.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
                blocked.put("currentPath", "/portal/students/" + studentId + "/special-programs");
                return new ModelAndView("portals/age_18_blocked", blocked, HttpStatus.FORBIDDEN);
            }
            throw new SpedAccessDeniedException("Portal access denied for student " + studentId);
        }

        PortalSpecialProgramsSummary summary = spedPortalService.loadSpecialProgramsSummary(ds, actor, studentId);
        List<PublishedProgressReportSummary> publishedProgressReports =
                spedPortalService.listPublishedProgressReports(ds, actor, studentId);
        List<SpedPlanFormView> customForms = List.of();
        SpedCustomFormService formSvc = this.customFormService;
        if (formSvc != null) {
            try {
                customForms = formSvc.listPortalFormsForStudent(ds, actor, studentId);
            } catch (SpedAccessDeniedException ignored) {
                customForms = List.of();
            }
        }
        PortalChromeModel portalChrome = portalChromeLoader.load(ds, actor, studentId, PortalChromeModel.TAB_SUPPORT);
        LinkedStudentCard activeCard = portalChrome.linkedStudents().stream()
                .filter(st -> st.studentId() == studentId && st.allowed())
                .findFirst()
                .orElse(null);

        Map<String, Object> model = SpedWeb.model();
        model.put("districtName", web.tenant().displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal/students/" + studentId + "/special-programs");
        model.put("summary", summary);
        model.put("publishedProgressReports", publishedProgressReports);
        model.put("customForms", customForms);
        model.put("isStudentViewer", decision.viewerRole() == ViewerRole.STUDENT);
        model.put("notice", SpedWeb.takeNotice(request, SpedWeb.NoticePage.PORTAL));
        model.put("portalChrome", portalChrome);
        if (activeCard != null) {
            model.put("gradeLevel", activeCard.gradeLevel());
            model.put("schoolName", activeCard.schoolName());
            model.put("sisId", activeCard.sisId());
        }
        return web.page("portals/special_programs", model);
    }

    @GetMapping("/portal/students/{studentId}/special-programs/pwn/{pwnId}/print")
    @AuditsStudentAccess(action = "viewed_portal_pwn")
    public ModelAndView printPortalPwn(
            @PathVariable("studentId") long studentId,
            @PathVariable("pwnId") long pwnId,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        PwnPrintView view = spedPortalService.getPortalPwnPrintView(
                web.ds(), web.tenant().displayName(), actor, studentId, pwnId);

        Map<String, Object> model = SpedWeb.model();
        model.put("view", view);
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("backHref", "/portal/students/" + studentId + "/special-programs");
        model.put("pdfHref", null);
        return web.page("sped/pwn_print", model);
    }

    @GetMapping("/portal/students/{studentId}/special-programs/progress/{reportId}/pdf")
    @AuditsStudentAccess(action = "downloaded_portal_progress_pdf")
    public ResponseEntity<byte[]> downloadPortalProgressPdf(
            @PathVariable("studentId") long studentId,
            @PathVariable("reportId") long reportId,
            @RequestParam(name = "lang", required = false, defaultValue = "en") String languageCode,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        String lang = (languageCode == null || languageCode.isBlank())
                ? "en"
                : languageCode.trim().toLowerCase(Locale.ROOT);
        byte[] pdfBytes = spedPortalService.downloadPublishedProgressReportPdf(
                web.ds(), web.tenant().displayName(), actor, studentId, reportId, lang);
        return SpedWeb.pdfResponse("goal-progress-" + reportId + "-" + lang + ".pdf", pdfBytes);
    }

    @PostMapping("/portal/students/{studentId}/special-programs/consents/sign")
    @AuditsStudentAccess(action = "signed_portal_sped_consent")
    public ModelAndView signConsent(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "consentPurpose") String consentPurpose,
            @RequestParam(name = "supportPlanId", required = false) String supportPlanId,
            @RequestParam(name = "evaluationId", required = false) String evaluationId,
            @RequestParam(name = "pwnId", required = false) String pwnId,
            @RequestParam(name = "meetingId", required = false) String meetingId,
            @RequestParam(name = "decision") String decision,
            @RequestParam(name = "typedSignatureName") String typedSignatureName,
            @RequestParam(name = "languageCode", required = false, defaultValue = "en") String languageCode,
            @RequestParam(name = "documentText") String documentText,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        long actor = SpedWeb.actor(request);
        spedPortalService.submitConsentSignature(
                web.ds(),
                actor,
                new SubmitPortalConsentCommand(
                        studentId,
                        consentPurpose,
                        SpedWeb.parseLongOrNull(supportPlanId),
                        SpedWeb.parseLongOrNull(evaluationId),
                        SpedWeb.parseLongOrNull(pwnId),
                        SpedWeb.parseLongOrNull(meetingId),
                        decision,
                        typedSignatureName,
                        languageCode,
                        documentText,
                        SpedWeb.clientIp(request),
                        SpedWeb.sessionIdHash(request)));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.PORTAL, "Electronic consent signature recorded.");
        return web.redirect("/portal/students/" + studentId + "/special-programs");
    }

    @PostMapping("/portal/students/{studentId}/special-programs/forms/{formId}/sign")
    @AuditsStudentAccess(action = "signed_portal_sped_custom_form")
    public ModelAndView signCustomForm(
            @PathVariable("studentId") long studentId,
            @PathVariable("formId") long formId,
            @RequestParam(name = "typedSignatureName") String typedSignatureName,
            @RequestParam Map<String, String> allParams,
            HttpServletRequest request,
            HttpServletResponse response) {
        web.noStore(response);
        SpedCustomFormService formSvc = this.customFormService;
        if (formSvc == null) {
            throw new SpedNotFoundException("Custom form signing is not available.");
        }
        long actor = SpedWeb.actor(request);
        formSvc.signPortalForm(
                web.ds(),
                actor,
                new SpedCustomFormService.SignSpedPortalFormCommand(
                        studentId, formId, typedSignatureName, allParams));
        SpedWeb.flashNotice(request, SpedWeb.NoticePage.PORTAL, "Custom IEP / 504 form signed and recorded.");
        return web.redirect("/portal/students/" + studentId + "/special-programs");
    }
}
