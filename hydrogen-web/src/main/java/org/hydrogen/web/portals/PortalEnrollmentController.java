package org.hydrogen.web.portals;

import static org.hydrogen.domain.olr.OlrModels.*;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.olr.OlrCustomFormService;
import org.hydrogen.domain.olr.PublicOlrService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.olr.PublicOlrController;
import org.hydrogen.web.olr.PublicOlrController.FormValues;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;

/**
 * Authenticated Family Access new-student enrollment flow ({@code /portal/enroll}).
 *
 * <p>Pre-fills household address and guardian details from the signed-in guardian's verified
 * Family Access record, tracks submitted applications in-portal without needing a resume token,
 * and tags each packet with {@code created_by_user_id} so approval links the newly enrolled
 * student directly to the parent's existing Family Access account.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/portal/enroll")
@AuditsStudentAccess(action = "portal_enroll_new_student")
public class PortalEnrollmentController {

    private final TenantPoolManager pools;
    private final PortalAccessService portalService;
    private final PublicOlrService publicOlrService;
    private final OlrCustomFormService customFormService;
    private final PortalChromeLoader portalChromeLoader;

    @Autowired
    public PortalEnrollmentController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            PublicOlrService publicOlrService,
            ObjectProvider<OlrCustomFormService> customFormServiceProvider,
            ObjectProvider<PortalChromeLoader> portalChromeLoader) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.portalService = Objects.requireNonNull(portalService, "portalService");
        this.publicOlrService = Objects.requireNonNull(publicOlrService, "publicOlrService");
        OlrCustomFormService resolvedCf =
                customFormServiceProvider != null ? customFormServiceProvider.getIfAvailable() : null;
        this.customFormService = resolvedCf != null ? resolvedCf : new OlrCustomFormService();
        PortalChromeLoader resolved = portalChromeLoader != null ? portalChromeLoader.getIfAvailable() : null;
        this.portalChromeLoader = resolved != null ? resolved : new PortalChromeLoader(portalService);
    }

    @GetMapping
    @AuditsStudentAccess(action = "portal_enroll_view")
    public ModelAndView showEnrollPage(
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        PortalHomeView home = requireGuardianHome(ds, actor);
        OlrCampaignView campaign = publicOlrService.loadCurrentCampaign(ds);
        List<PublicOlrSchoolOption> schools = campaign.publicOlrEnabled()
                ? publicOlrService.listEligibleSchools(ds)
                : List.of();
        List<OlrCampaignFormView> customForms = campaign.publicOlrEnabled()
                ? customFormService.listCampaignForms(ds, campaign.id())
                : List.of();
        GuardianHouseholdPrefill prefill = publicOlrService.loadGuardianHouseholdPrefill(ds, actor).orElse(null);
        List<GuardianSubmittedPacketSummary> packets = publicOlrService.listGuardianSubmittedPackets(ds, actor);
        FormValues form = formFromPrefill(prefill);

        return renderEnrollModel(tenant, request, home, campaign, schools, prefill != null, form, packets, customForms, Map.of(), notice, error);
    }

    @PostMapping
    @AuditsStudentAccess(action = "portal_enroll_submit")
    public Object submitEnrollForm(
            @RequestParam(name = "schoolId", required = false) String schoolIdRaw,
            @RequestParam(name = "studentFirstName", required = false) String studentFirstName,
            @RequestParam(name = "studentMiddleName", required = false) String studentMiddleName,
            @RequestParam(name = "studentLastName", required = false) String studentLastName,
            @RequestParam(name = "birthDate", required = false) String birthDateRaw,
            @RequestParam(name = "gender", required = false) String gender,
            @RequestParam(name = "gradeLevel", required = false) String gradeLevel,
            @RequestParam(name = "homeLanguage", required = false) String homeLanguage,
            @RequestParam(name = "priorSchoolName", required = false) String priorSchoolName,
            @RequestParam(name = "streetLine1", required = false) String streetLine1,
            @RequestParam(name = "streetLine2", required = false) String streetLine2,
            @RequestParam(name = "city", required = false) String city,
            @RequestParam(name = "stateCode", required = false) String stateCode,
            @RequestParam(name = "postalCode", required = false) String postalCode,
            @RequestParam(name = "requestedEntryDate", required = false) String requestedEntryDateRaw,
            @RequestParam(name = "guardianFirstName", required = false) String guardianFirstName,
            @RequestParam(name = "guardianLastName", required = false) String guardianLastName,
            @RequestParam(name = "guardianRelationship", required = false) String guardianRelationship,
            @RequestParam(name = "guardianEmail", required = false) String guardianEmail,
            @RequestParam(name = "guardianPhone", required = false) String guardianPhone,
            @RequestParam(name = "interpreterNeeded", defaultValue = "false") boolean interpreterNeeded,
            @RequestParam(name = "eSignedName", required = false) String eSignedName,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);

        PortalHomeView home = requireGuardianHome(ds, actor);
        OlrCampaignView campaign = publicOlrService.loadCurrentCampaign(ds);
        List<PublicOlrSchoolOption> schools = campaign.publicOlrEnabled()
                ? publicOlrService.listEligibleSchools(ds)
                : List.of();
        List<OlrCampaignFormView> customForms = campaign.publicOlrEnabled()
                ? customFormService.listCampaignForms(ds, campaign.id())
                : List.of();
        Map<String, String> cfParams = PublicOlrController.extractCustomFormParams(request);
        List<GuardianSubmittedPacketSummary> packets = publicOlrService.listGuardianSubmittedPackets(ds, actor);

        FormValues form = new FormValues(
                safeStr(schoolIdRaw),
                safeStr(studentFirstName),
                safeStr(studentMiddleName),
                safeStr(studentLastName),
                safeStr(birthDateRaw),
                safeStr(gender),
                safeStr(gradeLevel).isEmpty() ? "KG" : safeStr(gradeLevel),
                safeStr(homeLanguage).isEmpty() ? "English" : safeStr(homeLanguage),
                safeStr(priorSchoolName),
                safeStr(streetLine1),
                safeStr(streetLine2),
                safeStr(city),
                safeStr(stateCode).isEmpty() ? "MI" : safeStr(stateCode),
                safeStr(postalCode),
                safeStr(requestedEntryDateRaw).isEmpty() ? LocalDate.now().toString() : safeStr(requestedEntryDateRaw),
                safeStr(guardianEmail),
                safeStr(guardianFirstName),
                safeStr(guardianLastName),
                safeStr(guardianRelationship).isEmpty() ? "Parent/Guardian" : safeStr(guardianRelationship),
                safeStr(guardianEmail),
                safeStr(guardianPhone),
                interpreterNeeded,
                safeStr(eSignedName),
                "");

        if (!campaign.publicOlrEnabled()) {
            response.setStatus(HttpStatus.FORBIDDEN.value());
            return renderEnrollModel(
                    tenant, request, home, campaign, schools, false, form, packets, customForms, cfParams, null,
                    "Online registration is currently closed.");
        }

        Long parsedSchoolId = parsePositiveLong(schoolIdRaw);
        if (parsedSchoolId == null) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            return renderEnrollModel(
                    tenant, request, home, campaign, schools, false, form, packets, customForms, cfParams, null,
                    "Choose the school where your student will enroll.");
        }
        LocalDate parsedBirthDate = parseDate(birthDateRaw);
        if (parsedBirthDate == null) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            return renderEnrollModel(
                    tenant, request, home, campaign, schools, false, form, packets, customForms, cfParams, null,
                    "Enter a valid student birth date.");
        }
        LocalDate parsedEntryDate = (requestedEntryDateRaw == null || requestedEntryDateRaw.isBlank())
                ? LocalDate.now()
                : parseDate(requestedEntryDateRaw);
        if (parsedEntryDate == null) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            return renderEnrollModel(
                    tenant, request, home, campaign, schools, false, form, packets, customForms, cfParams, null,
                    "Enter a valid requested start date.");
        }

        try {
            List<OlrCustomFormService.PreparedFormResponse> preparedForms =
                    customFormService.validateSubmittedForms(customForms, gradeLevel, "en", eSignedName, cfParams);
            PublicOlrSubmissionRequest submission = new PublicOlrSubmissionRequest(
                    parsedSchoolId,
                    studentFirstName,
                    studentMiddleName,
                    studentLastName,
                    parsedBirthDate,
                    gender,
                    gradeLevel,
                    homeLanguage,
                    priorSchoolName,
                    streetLine1,
                    streetLine2,
                    city,
                    stateCode,
                    postalCode,
                    parsedEntryDate,
                    "en",
                    guardianEmail,
                    guardianFirstName,
                    guardianLastName,
                    guardianRelationship,
                    guardianEmail,
                    guardianPhone,
                    interpreterNeeded,
                    eSignedName,
                    null);
            PublicOlrSubmittedResult result = publicOlrService.submitGuardianPortalPacket(ds, actor, submission);
            customFormService.savePacketFormResponses(ds, result.packetId(), preparedForms);
            return "redirect:/portal/enroll?notice=" + enc(
                    "We received your enrollment packet (" + result.packetNumber()
                            + "). Once our registrar approves it, this student will link to your Family Access account automatically.");
        } catch (IllegalArgumentException | IllegalStateException ex) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            return renderEnrollModel(
                    tenant, request, home, campaign, schools, false, form, packets, customForms, cfParams, null, ex.getMessage());
        }
    }

    private PortalHomeView requireGuardianHome(DataSource ds, long actor) {
        PortalHomeView home = portalService.resolvePortalHome(ds, actor);
        if (!home.hasAccess() || home.primaryRole() == ViewerRole.STUDENT) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Enrolling a new student is available to Family Access guardian accounts.");
        }
        return home;
    }

    private ModelAndView renderEnrollModel(
            TenantDescriptor tenant,
            HttpServletRequest request,
            PortalHomeView home,
            OlrCampaignView campaign,
            List<PublicOlrSchoolOption> schools,
            boolean householdPrefilled,
            FormValues form,
            List<GuardianSubmittedPacketSummary> packets,
            List<OlrCampaignFormView> customForms,
            Map<String, String> submittedFormParams,
            String notice,
            String error) {
        PortalChromeModel portalChrome = portalChromeLoader.fromHome(
                home, null, PortalChromeModel.TAB_HOME, true, true, true, true, 0);
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal/enroll");
        model.put("portalChrome", portalChrome);
        model.put("campaign", campaign);
        model.put("schools", schools);
        model.put("grades", PublicOlrController.GRADE_OPTIONS);
        model.put("householdPrefilled", householdPrefilled);
        model.put("form", form);
        model.put("packets", packets);
        model.put("customForms", customForms == null ? List.of() : customForms);
        model.put("submittedFormParams", submittedFormParams == null ? Map.of() : submittedFormParams);
        model.put("notice", notice);
        model.put("error", error);
        return new ModelAndView("portals/enroll", model);
    }

    private static FormValues formFromPrefill(GuardianHouseholdPrefill p) {
        if (p == null) {
            return FormValues.defaults("");
        }
        String lang = (p.preferredLanguage() == null || p.preferredLanguage().isBlank())
                ? "English"
                : p.preferredLanguage();
        String state = (p.stateCode() == null || p.stateCode().isBlank()) ? "MI" : p.stateCode();
        return new FormValues(
                "",
                "",
                "",
                "",
                "",
                "",
                "KG",
                lang,
                "",
                safeStr(p.streetLine1()),
                safeStr(p.streetLine2()),
                safeStr(p.city()),
                state,
                safeStr(p.postalCode()),
                LocalDate.now().toString(),
                safeStr(p.email()),
                safeStr(p.firstName()),
                safeStr(p.lastName()),
                "Parent/Guardian",
                safeStr(p.email()),
                safeStr(p.phone()),
                p.interpreterNeeded(),
                "",
                "");
    }

    private static long requireActor(HttpServletRequest request) {
        var current = TemplateSecurity.currentUser();
        if (current != null && current.userId() > 0) {
            return current.userId();
        }
        Object attr = request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE);
        if (attr instanceof Number num && num.longValue() > 0) {
            return num.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in required.");
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static Long parsePositiveLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long val = Long.parseLong(raw.trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
