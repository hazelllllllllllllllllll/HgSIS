package org.hydrogen.web.olr;

import static org.hydrogen.domain.olr.OlrModels.*;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.olr.OlrCustomFormService;
import org.hydrogen.domain.olr.PublicOlrService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unauthenticated mobile-first Public Online Registration (OLR) portal ({@code /register} and
 * {@code /register/resume}).
 *
 * <p>Protected by {@link OlrSecurityConfig}'s {@code @Order(4)} filter chain with CSRF validation,
 * strict zero-inline CSP, {@code Cache-Control: private, no-store}, and per-IP POST throttling.
 * Supports English, Spanish, Arabic (RTL), and Bengali, sibling pre-fill scoped to the same browser
 * session, and constant-time SHA-256 save-and-resume status checks with zero PII leakage on mismatch.
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class PublicOlrController {

    private static final String SIB_GROUP = "olr.sibling.group";
    private static final String SIB_SCHOOL_ID = "olr.sibling.schoolId";
    private static final String SIB_STREET_1 = "olr.sibling.street1";
    private static final String SIB_STREET_2 = "olr.sibling.street2";
    private static final String SIB_CITY = "olr.sibling.city";
    private static final String SIB_STATE = "olr.sibling.state";
    private static final String SIB_POSTAL = "olr.sibling.postal";
    private static final String SIB_HOME_LANG = "olr.sibling.homeLang";
    private static final String SIB_GUARDIAN_FIRST = "olr.sibling.gFirst";
    private static final String SIB_GUARDIAN_LAST = "olr.sibling.gLast";
    private static final String SIB_GUARDIAN_REL = "olr.sibling.gRel";
    private static final String SIB_GUARDIAN_EMAIL = "olr.sibling.gEmail";
    private static final String SIB_GUARDIAN_PHONE = "olr.sibling.gPhone";
    private static final String SIB_APPLICANT_EMAIL = "olr.sibling.appEmail";
    private static final String SIB_INTERPRETER = "olr.sibling.interp";

    public static final List<String> GRADE_OPTIONS = List.of(
            "PK", "KG", "01", "02", "03", "04", "05", "06", "07", "08", "09", "10", "11", "12");

    private final TenantPoolManager pools;
    private final PublicOlrService publicOlrService;
    private final OlrCustomFormService customFormService;

    @Autowired
    public PublicOlrController(
            TenantPoolManager pools,
            PublicOlrService publicOlrService,
            ObjectProvider<OlrCustomFormService> customFormServiceProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.publicOlrService = Objects.requireNonNull(publicOlrService, "publicOlrService");
        OlrCustomFormService resolved = customFormServiceProvider != null
                ? customFormServiceProvider.getIfAvailable()
                : null;
        this.customFormService = resolved != null ? resolved : new OlrCustomFormService();
    }

    public PublicOlrController(TenantPoolManager pools, PublicOlrService publicOlrService) {
        this(pools, publicOlrService, null);
    }

    @GetMapping("/register")
    @NonStudentEndpoint(reason = "Public Online Registration account chooser (new family vs existing Family Access); reads district campaign settings only and never exposes existing student records.")
    public String showRegistrationChooser(
            @RequestParam(name = "lang", required = false) String lang,
            @RequestParam(name = "siblingGroup", required = false) String siblingGroup,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        OlrCopy copy = copyFor(lang);
        OlrCampaignView campaign = publicOlrService.loadCurrentCampaign(ds);

        String cleanSiblingGroup = sanitizeShort(siblingGroup, 64);
        if (!campaign.publicOlrEnabled()) {
            populateRegisterModel(model, tenant, copy, campaign, List.of(), FormValues.defaults(""), null, null, false, List.of(), Map.of());
            return "olr/register";
        }
        if (!cleanSiblingGroup.isEmpty()) {
            List<PublicOlrSchoolOption> schools = publicOlrService.listEligibleSchools(ds);
            List<OlrCampaignFormView> customForms = customFormService.listCampaignForms(ds, campaign.id());
            SiblingPrefill prefill = loadSiblingPrefill(req.getSession(false), cleanSiblingGroup);
            populateRegisterModel(model, tenant, copy, campaign, schools, prefill.values(), null, null, prefill.applied(), customForms, Map.of());
            return "olr/register";
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("copy", copy);
        model.addAttribute("chooser", chooserCopyFor(copy.lang()));
        model.addAttribute("campaign", campaign);
        return "olr/choose";
    }

    @GetMapping("/register/new")
    @NonStudentEndpoint(reason = "Public Online Registration intake form (no account); reads district campaign settings only and never exposes existing student records.")
    public String showRegistrationForm(
            @RequestParam(name = "lang", required = false) String lang,
            @RequestParam(name = "siblingGroup", required = false) String siblingGroup,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        OlrCopy copy = copyFor(lang);
        OlrCampaignView campaign = publicOlrService.loadCurrentCampaign(ds);
        List<PublicOlrSchoolOption> schools = campaign.publicOlrEnabled()
                ? publicOlrService.listEligibleSchools(ds)
                : List.of();
        List<OlrCampaignFormView> customForms = campaign.publicOlrEnabled()
                ? customFormService.listCampaignForms(ds, campaign.id())
                : List.of();

        String cleanSiblingGroup = sanitizeShort(siblingGroup, 64);
        SiblingPrefill prefill = loadSiblingPrefill(req.getSession(false), cleanSiblingGroup);
        FormValues form = prefill.values();

        populateRegisterModel(model, tenant, copy, campaign, schools, form, null, null, prefill.applied(), customForms, Map.of());
        return "olr/register";
    }

    @PostMapping({"/register", "/register/new"})
    @NonStudentEndpoint(reason = "Public Online Registration submission creating a prospective pre-enrollment packet; never reads existing student records.")
    public String submitRegistration(
            @RequestParam(name = "lang", required = false) String lang,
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
            @RequestParam(name = "applicantEmail", required = false) String applicantEmail,
            @RequestParam(name = "guardianFirstName", required = false) String guardianFirstName,
            @RequestParam(name = "guardianLastName", required = false) String guardianLastName,
            @RequestParam(name = "guardianRelationship", required = false) String guardianRelationship,
            @RequestParam(name = "guardianEmail", required = false) String guardianEmail,
            @RequestParam(name = "guardianPhone", required = false) String guardianPhone,
            @RequestParam(name = "interpreterNeeded", defaultValue = "false") boolean interpreterNeeded,
            @RequestParam(name = "eSignedName", required = false) String eSignedName,
            @RequestParam(name = "siblingGroupKey", required = false) String siblingGroupKey,
            HttpServletRequest req,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        OlrCopy copy = copyFor(lang);
        OlrCampaignView campaign = publicOlrService.loadCurrentCampaign(ds);
        List<PublicOlrSchoolOption> schools = campaign.publicOlrEnabled()
                ? publicOlrService.listEligibleSchools(ds)
                : List.of();
        List<OlrCampaignFormView> customForms = campaign.publicOlrEnabled()
                ? customFormService.listCampaignForms(ds, campaign.id())
                : List.of();
        Map<String, String> cfParams = extractCustomFormParams(req);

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
                safeStr(applicantEmail),
                safeStr(guardianFirstName),
                safeStr(guardianLastName),
                safeStr(guardianRelationship).isEmpty() ? "Parent/Guardian" : safeStr(guardianRelationship),
                safeStr(guardianEmail),
                safeStr(guardianPhone),
                interpreterNeeded,
                safeStr(eSignedName),
                sanitizeShort(siblingGroupKey, 64));

        if (!campaign.publicOlrEnabled()) {
            res.setStatus(HttpStatus.FORBIDDEN.value());
            populateRegisterModel(model, tenant, copy, campaign, schools, form, null, copy.closedBody(), false, customForms, cfParams);
            return "olr/register";
        }

        Long parsedSchoolId = parsePositiveLong(schoolIdRaw);
        if (parsedSchoolId == null) {
            res.setStatus(HttpStatus.BAD_REQUEST.value());
            populateRegisterModel(model, tenant, copy, campaign, schools, form, null,
                    "Please choose the school where your student will enroll.", false, customForms, cfParams);
            return "olr/register";
        }

        LocalDate parsedBirthDate = parseDate(birthDateRaw);
        if (parsedBirthDate == null) {
            res.setStatus(HttpStatus.BAD_REQUEST.value());
            populateRegisterModel(model, tenant, copy, campaign, schools, form, null,
                    "Please enter a valid student birth date (YYYY-MM-DD).", false, customForms, cfParams);
            return "olr/register";
        }

        LocalDate parsedEntryDate = (requestedEntryDateRaw == null || requestedEntryDateRaw.isBlank())
                ? LocalDate.now()
                : parseDate(requestedEntryDateRaw);
        if (parsedEntryDate == null) {
            res.setStatus(HttpStatus.BAD_REQUEST.value());
            populateRegisterModel(model, tenant, copy, campaign, schools, form, null,
                    "Please enter a valid requested entry date (YYYY-MM-DD).", false, customForms, cfParams);
            return "olr/register";
        }

        try {
            List<OlrCustomFormService.PreparedFormResponse> preparedForms =
                    customFormService.validateSubmittedForms(customForms, gradeLevel, copy.lang(), eSignedName, cfParams);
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
                    copy.lang(),
                    applicantEmail,
                    guardianFirstName,
                    guardianLastName,
                    guardianRelationship,
                    guardianEmail,
                    guardianPhone,
                    interpreterNeeded,
                    eSignedName,
                    sanitizeShort(siblingGroupKey, 64));
            PublicOlrSubmittedResult result = publicOlrService.submitPublicPacket(ds, submission);
            customFormService.savePacketFormResponses(ds, result.packetId(), preparedForms);
            saveSiblingPrefill(req.getSession(true), result.siblingGroupKey(), form);
            populateRegisterModel(model, tenant, copy, campaign, schools, form, result, null, false, customForms, Map.of());
            return "olr/register";
        } catch (IllegalArgumentException | IllegalStateException ex) {
            res.setStatus(HttpStatus.BAD_REQUEST.value());
            populateRegisterModel(model, tenant, copy, campaign, schools, form, null, ex.getMessage(), false, customForms, cfParams);
            return "olr/register";
        }
    }

    @GetMapping("/register/resume")
    @NonStudentEndpoint(reason = "Public Online Registration save-and-resume status form; exposes no student data without token verification.")
    public String showResumeForm(
            @RequestParam(name = "lang", required = false) String lang,
            @RequestParam(name = "packetNumber", required = false) String packetNumber,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        OlrCopy copy = copyFor(lang);
        populateResumeModel(model, tenant, copy, sanitizeShort(packetNumber, 32), null, false);
        return "olr/resume";
    }

    @PostMapping("/register/resume")
    @NonStudentEndpoint(reason = "Public Online Registration save-and-resume status check gated by constant-time SHA-256 token verification.")
    public String lookupResumeStatus(
            @RequestParam(name = "lang", required = false) String lang,
            @RequestParam(name = "packetNumber", required = false) String packetNumber,
            @RequestParam(name = "resumeToken", required = false) String resumeToken,
            HttpServletResponse res,
            Model model) {
        noStore(res);
        TenantDescriptor tenant = requireTenant();
        DataSource ds = pools.primaryFor(tenant);
        OlrCopy copy = copyFor(lang);
        String cleanPacketNumber = sanitizeShort(packetNumber, 32);

        Optional<PublicOlrPacketStatusView> found =
                publicOlrService.lookupPacketStatus(ds, cleanPacketNumber, resumeToken);
        if (found.isPresent()) {
            populateResumeModel(model, tenant, copy, cleanPacketNumber, found.get(), false);
        } else {
            populateResumeModel(model, tenant, copy, cleanPacketNumber, null, true);
        }
        return "olr/resume";
    }

    // ---- Model & session helpers -----------------------------------------------------------------------

    private void populateRegisterModel(
            Model model,
            TenantDescriptor tenant,
            OlrCopy copy,
            OlrCampaignView campaign,
            List<PublicOlrSchoolOption> schools,
            FormValues form,
            PublicOlrSubmittedResult submitted,
            String error,
            boolean siblingPrefilled,
            List<OlrCampaignFormView> customForms,
            Map<String, String> submittedFormParams) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("copy", copy);
        model.addAttribute("chooser", chooserCopyFor(copy.lang()));
        model.addAttribute("campaign", campaign);
        model.addAttribute("schools", schools);
        model.addAttribute("grades", GRADE_OPTIONS);
        model.addAttribute("form", form);
        model.addAttribute("submitted", submitted);
        model.addAttribute("error", error);
        model.addAttribute("siblingPrefilled", siblingPrefilled);
        model.addAttribute("customForms", customForms == null ? List.of() : customForms);
        model.addAttribute("submittedFormParams", submittedFormParams == null ? Map.of() : submittedFormParams);
    }

    public static Map<String, String> extractCustomFormParams(HttpServletRequest req) {
        Map<String, String> out = new LinkedHashMap<>();
        if (req == null) {
            return out;
        }
        req.getParameterMap().forEach((k, vals) -> {
            if (k != null && k.startsWith("cf_") && vals != null && vals.length > 0 && vals[0] != null) {
                out.put(k, vals[0]);
            }
        });
        return out;
    }

    private void populateResumeModel(
            Model model,
            TenantDescriptor tenant,
            OlrCopy copy,
            String packetNumber,
            PublicOlrPacketStatusView statusView,
            boolean notFound) {
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("copy", copy);
        model.addAttribute("packetNumber", packetNumber == null ? "" : packetNumber);
        model.addAttribute("statusView", statusView);
        model.addAttribute("notFound", notFound);
    }

    private static SiblingPrefill loadSiblingPrefill(HttpSession session, String requestedGroup) {
        FormValues defaults = FormValues.defaults(requestedGroup);
        if (session == null || requestedGroup == null || requestedGroup.isBlank()) {
            return new SiblingPrefill(defaults, false);
        }
        String storedGroup = sessionString(session, SIB_GROUP);
        if (!requestedGroup.equals(storedGroup)) {
            return new SiblingPrefill(defaults, false);
        }
        FormValues prefilled = new FormValues(
                sessionString(session, SIB_SCHOOL_ID),
                "",
                "",
                "",
                "",
                "",
                "KG",
                nonEmptyOr(sessionString(session, SIB_HOME_LANG), "English"),
                "",
                sessionString(session, SIB_STREET_1),
                sessionString(session, SIB_STREET_2),
                sessionString(session, SIB_CITY),
                nonEmptyOr(sessionString(session, SIB_STATE), "MI"),
                sessionString(session, SIB_POSTAL),
                LocalDate.now().toString(),
                sessionString(session, SIB_APPLICANT_EMAIL),
                sessionString(session, SIB_GUARDIAN_FIRST),
                sessionString(session, SIB_GUARDIAN_LAST),
                nonEmptyOr(sessionString(session, SIB_GUARDIAN_REL), "Parent/Guardian"),
                sessionString(session, SIB_GUARDIAN_EMAIL),
                sessionString(session, SIB_GUARDIAN_PHONE),
                "true".equals(sessionString(session, SIB_INTERPRETER)),
                "",
                requestedGroup);
        return new SiblingPrefill(prefilled, true);
    }

    private static void saveSiblingPrefill(HttpSession session, String groupKey, FormValues form) {
        if (session == null || groupKey == null || groupKey.isBlank()) {
            return;
        }
        // Store plain String attributes only so Spring Session's JSON codec serializes cleanly.
        session.setAttribute(SIB_GROUP, groupKey);
        session.setAttribute(SIB_SCHOOL_ID, form.schoolId());
        session.setAttribute(SIB_STREET_1, form.streetLine1());
        session.setAttribute(SIB_STREET_2, form.streetLine2());
        session.setAttribute(SIB_CITY, form.city());
        session.setAttribute(SIB_STATE, form.stateCode());
        session.setAttribute(SIB_POSTAL, form.postalCode());
        session.setAttribute(SIB_HOME_LANG, form.homeLanguage());
        session.setAttribute(SIB_GUARDIAN_FIRST, form.guardianFirstName());
        session.setAttribute(SIB_GUARDIAN_LAST, form.guardianLastName());
        session.setAttribute(SIB_GUARDIAN_REL, form.guardianRelationship());
        session.setAttribute(SIB_GUARDIAN_EMAIL, form.guardianEmail());
        session.setAttribute(SIB_GUARDIAN_PHONE, form.guardianPhone());
        session.setAttribute(SIB_APPLICANT_EMAIL, form.applicantEmail());
        session.setAttribute(SIB_INTERPRETER, form.interpreterNeeded() ? "true" : "false");
    }

    private static String sessionString(HttpSession session, String attr) {
        Object v = session.getAttribute(attr);
        return v instanceof String s ? s : "";
    }

    private TenantDescriptor requireTenant() {
        return TenantContext.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No active district"));
    }

    private static void noStore(HttpServletResponse res) {
        res.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        res.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static Long parsePositiveLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            long v = Long.parseLong(raw.trim());
            return v > 0 ? v : null;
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

    private static String safeStr(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String nonEmptyOr(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static String sanitizeShort(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    // ---- View models & multilingual copy ---------------------------------------------------------------

    private record SiblingPrefill(FormValues values, boolean applied) {}

    /** Preserved form state across sibling pre-fill and validation re-renders. */
    public record FormValues(
            String schoolId,
            String studentFirstName,
            String studentMiddleName,
            String studentLastName,
            String birthDate,
            String gender,
            String gradeLevel,
            String homeLanguage,
            String priorSchoolName,
            String streetLine1,
            String streetLine2,
            String city,
            String stateCode,
            String postalCode,
            String requestedEntryDate,
            String applicantEmail,
            String guardianFirstName,
            String guardianLastName,
            String guardianRelationship,
            String guardianEmail,
            String guardianPhone,
            boolean interpreterNeeded,
            String eSignedName,
            String siblingGroupKey) {

        public static FormValues defaults(String siblingGroupKey) {
            return new FormValues(
                    "", "", "", "", "", "", "KG", "English", "",
                    "", "", "", "MI", "", LocalDate.now().toString(),
                    "", "", "", "Parent/Guardian", "", "", false, "",
                    siblingGroupKey == null ? "" : siblingGroupKey);
        }
    }

    /** Localized labels and warm family-facing copy for English, Spanish, Arabic (RTL), and Bengali. */
    public record OlrCopy(
            String lang,
            boolean rtl,
            String portalTitle,
            String checkStatusNav,
            String registerNav,
            String pageHeading,
            String introLead,
            String closedHeading,
            String closedBody,
            String siblingNotice,
            String step1Title,
            String step2Title,
            String step3Title,
            String step4Title,
            String schoolLabel,
            String gradeLabel,
            String studentFirstLabel,
            String studentMiddleLabel,
            String studentLastLabel,
            String birthDateLabel,
            String genderLabel,
            String entryDateLabel,
            String priorSchoolLabel,
            String street1Label,
            String street2Label,
            String cityLabel,
            String stateLabel,
            String postalLabel,
            String homeLanguageLabel,
            String guardianFirstLabel,
            String guardianLastLabel,
            String guardianRelationshipLabel,
            String guardianEmailLabel,
            String guardianPhoneLabel,
            String applicantEmailLabel,
            String interpreterLabel,
            String attestationText,
            String attestationCheckbox,
            String eSignLabel,
            String submitButton,
            String confirmationHeading,
            String confirmationLead,
            String packetNumberLabel,
            String resumeTokenLabel,
            String tokenWarning,
            String registerSiblingButton,
            String checkStatusButton,
            String resumeHeading,
            String resumeLead,
            String resumeSubmitButton,
            String resumeNotFound,
            String statusCardTitle,
            String missingChecklistHeading,
            String allChecklistDone,
            String backToRegisterLink) {}

    /** Localized copy for the {@code /register} account-chooser screen (new family vs existing Family Access). */
    public record ChooserCopy(
            String heading,
            String lead,
            String newTag,
            String newTitle,
            String newBody,
            String newBullet1,
            String newBullet2,
            String newButton,
            String existingTag,
            String existingTitle,
            String existingBody,
            String existingBullet1,
            String existingBullet2,
            String existingButton,
            String resumePrompt,
            String formBannerText,
            String formBannerLink,
            String backToOptionsLink) {}

    public static ChooserCopy chooserCopyFor(String rawLang) {
        String code = rawLang == null ? "en" : rawLang.trim().toLowerCase(Locale.ROOT);
        return switch (code) {
            case "es" -> CHOOSER_ES;
            case "ar" -> CHOOSER_AR;
            case "bn" -> CHOOSER_BN;
            default -> CHOOSER_EN;
        };
    }

    private static final ChooserCopy CHOOSER_EN = new ChooserCopy(
            "How would you like to register?",
            "Choose the option that fits your household so we can get your student enrolled quickly.",
            "New to the district",
            "Continue without an account",
            "Start here if this is your family's first student in the district or you do not have a Family Access account yet.",
            "No password or account needed to submit",
            "Receive a tracking code now and a Family Access invite once approved",
            "Start new registration",
            "Existing family",
            "Sign in with Family Access",
            "Already have a student enrolled here? Sign in to pre-fill your household address and guardian details.",
            "Auto-fills your verified address and contact info",
            "Links your new student to Family Access automatically upon approval",
            "Sign in to Family Access",
            "Already submitted a packet without an account?",
            "Already have a child in the district?",
            "Sign in to Family Access to pre-fill your household info",
            "All registration options");

    private static final ChooserCopy CHOOSER_ES = new ChooserCopy(
            "¿Cómo desea inscribirse?",
            "Elija la opción adecuada para su familia para completar la inscripción rápidamente.",
            "Nuevo en el distrito",
            "Continuar sin cuenta",
            "Comience aquí si es el primer estudiante de su familia en el distrito o aún no tiene una cuenta de Family Access.",
            "No necesita contraseña ni cuenta para enviar la solicitud",
            "Reciba un código de seguimiento ahora y una invitación a Family Access al aprobarse",
            "Iniciar nueva inscripción",
            "Familia existente",
            "Iniciar sesión con Family Access",
            "¿Ya tiene un estudiante inscrito aquí? Inicie sesión para completar automáticamente su dirección y datos del tutor.",
            "Completa automáticamente su dirección y contacto verificados",
            "Vincula automáticamente al nuevo estudiante a su cuenta al aprobarse",
            "Iniciar sesión en Family Access",
            "¿Ya envió un paquete sin cuenta?",
            "¿Ya tiene un hijo en el distrito?",
            "Inicie sesión en Family Access para completar los datos de su hogar",
            "Todas las opciones de inscripción");

    private static final ChooserCopy CHOOSER_AR = new ChooserCopy(
            "كيف ترغب في التسجيل؟",
            "اختر الخيار المناسب لأسرتك لإتمام تسجيل الطالب بسرعة وسهولة.",
            "جديد في المنطقة التعليمية",
            "المتابعة بدون حساب",
            "ابدأ من هنا إذا كان هذا أول طالب لأسرتك في المنطقة التعليمية أو لم يكن لديك حساب Family Access بعد.",
            "لا حاجة لكلمة مرور أو حساب لتقديم الطلب",
            "احصل على رمز متابعة فوراً ودعوة Family Access عند الموافقة",
            "بدء تسجيل جديد",
            "أسرة حالية",
            "تسجيل الدخول بحساب Family Access",
            "هل لديك طالب مسجل بالفعل؟ سجّل الدخول لتعبئة عنوان السكن وبيانات ولي الأمر تلقائياً.",
            "تعبئة تلقائية للعنوان ومعلومات التواصل الموثقة",
            "ربط الطالب الجديد بحساب Family Access تلقائياً فور الموافقة",
            "تسجيل الدخول إلى Family Access",
            "هل قدمت طلباً بالفعل بدون حساب؟",
            "هل لديك طفل مسجل في المنطقة بالفعل؟",
            "سجّل الدخول إلى Family Access لتعبئة بيانات أسرتك تلقائياً",
            "جميع خيارات التسجيل");

    private static final ChooserCopy CHOOSER_BN = new ChooserCopy(
            "আপনি কীভাবে নিবন্ধন করতে চান?",
            "দ্রুত ভর্তির জন্য আপনার পরিবারের সাথে মানানসই বিকল্পটি বেছে নিন।",
            "ডিস্ট্রিক্টে নতুন",
            "অ্যাকাউন্ট ছাড়াই এগিয়ে যান",
            "এটি যদি আপনার পরিবারের প্রথম শিক্ষার্থী হয় বা এখনো Family Access অ্যাকাউন্ট না থাকে তবে এখান থেকে শুরু করুন।",
            "আবেদন জমা দিতে কোনো অ্যাকাউন্ট বা পাসওয়ার্ড লাগবে না",
            "এখনই ট্র্যাকিং কোড পান এবং অনুমোদনের পর Family Access আমন্ত্রণ পান",
            "নতুন নিবন্ধন শুরু করুন",
            "বিদ্যমান পরিবার",
            "Family Access দিয়ে সাইন ইন করুন",
            "আগে থেকেই কোনো শিক্ষার্থী ভর্তি আছে? আপনার বাসার ঠিকানা ও অভিভাবকের তথ্য স্বয়ংক্রিয়ভাবে পূরণ করতে সাইন ইন করুন।",
            "আপনার যাচাইকৃত ঠিকানা ও যোগাযোগের তথ্য স্বয়ংক্রিয়ভাবে পূরণ হয়",
            "অনুমোদনের সাথে সাথেই নতুন শিক্ষার্থী Family Access-এ যুক্ত হয়ে যাবে",
            "Family Access-এ সাইন ইন করুন",
            "অ্যাকাউন্ট ছাড়া ইতিমধ্যে আবেদন জমা দিয়েছেন?",
            "আপনার কি ইতিমধ্যে একজন শিক্ষার্থী এখানে পড়ে?",
            "পরিবারের তথ্য আগে থেকে পূরণ করতে Family Access-এ সাইন ইন করুন",
            "সব নিবন্ধন বিকল্প");

    public static OlrCopy copyFor(String rawLang) {
        String code = rawLang == null ? "en" : rawLang.trim().toLowerCase(Locale.ROOT);
        return switch (code) {
            case "es" -> COPY_ES;
            case "ar" -> COPY_AR;
            case "bn" -> COPY_BN;
            default -> COPY_EN;
        };
    }

    private static final OlrCopy COPY_EN = new OlrCopy(
            "en", false,
            "Online Student Registration",
            "Check packet status",
            "New registration",
            "Register a new student",
            "Welcome! Complete the four steps below so our enrollment team can prepare your student's record and guide your family through document verification.",
            "Registration window is currently closed",
            "Our online registration window is not open right now. Please contact your local school front desk or check back when enrollment opens for the upcoming term.",
            "We pre-filled your household address and guardian contact information from the sibling packet you just submitted.",
            "School and student",
            "Home address and language",
            "Parent or guardian contact",
            "Review and e-sign",
            "Enrolling school",
            "Grade level",
            "Student legal first name",
            "Middle name (optional)",
            "Student legal last name",
            "Birth date",
            "Gender (optional)",
            "Requested start date",
            "Previous school (if transferring)",
            "Street address",
            "Apartment or unit (optional)",
            "City",
            "State (2 letters)",
            "ZIP / Postal code",
            "Primary language spoken at home",
            "Parent / guardian first name",
            "Parent / guardian last name",
            "Relationship to student",
            "Email address",
            "Mobile phone number",
            "Confirmation email (optional)",
            "We would like an interpreter for school enrollment meetings",
            "By typing my full legal name below, I confirm that the student, residency, and guardian details provided in this registration packet are accurate to the best of my knowledge.",
            "I confirm that the information above is accurate.",
            "Type your full legal name as your electronic signature",
            "Submit registration packet",
            "We received your registration packet",
            "Thank you for registering with us. Please save both your packet number and your one-time save/resume code below before leaving this page.",
            "Packet number",
            "One-time save/resume code",
            "Keep this code in a safe place. For your family's privacy, we only store a one-way cryptographic hash and cannot show this code again.",
            "Register another sibling",
            "Check packet status",
            "Check your registration packet status",
            "Enter the packet number and save/resume code we gave you when you submitted your student's registration.",
            "Look up registration status",
            "We couldn't find a matching registration packet. Please check your packet number and save/resume code and try again.",
            "Registration packet status",
            "Remaining enrollment checklist items",
            "We have received or verified all enrollment checklist items for this packet.",
            "Start a new registration");

    private static final OlrCopy COPY_ES = new OlrCopy(
            "es", false,
            "Inscripción estudiantil en línea",
            "Ver estado del paquete",
            "Nueva inscripción",
            "Inscribir a un nuevo estudiante",
            "¡Bienvenido! Complete los cuatro pasos siguientes para que nuestro equipo de inscripción prepare el expediente de su estudiante y ayude a su familia con los documentos.",
            "El periodo de inscripción está cerrado actualmente",
            "Nuestro periodo de inscripción en línea no está abierto en este momento. Comuníquese con la recepción de su escuela o vuelva cuando comience la inscripción.",
            "Completamos automáticamente la dirección del hogar y los datos del tutor con la información del hermano que acaba de inscribir.",
            "Escuela y estudiante",
            "Dirección e idioma del hogar",
            "Contacto del padre o tutor",
            "Revisar y firmar",
            "Escuela de inscripción",
            "Grado escolar",
            "Primer nombre legal del estudiante",
            "Segundo nombre (opcional)",
            "Apellido legal del estudiante",
            "Fecha de nacimiento",
            "Género (opcional)",
            "Fecha de inicio solicitada",
            "Escuela anterior (si se transfiere)",
            "Dirección postal",
            "Apartamento o unidad (opcional)",
            "Ciudad",
            "Estado (2 letras)",
            "Código postal",
            "Idioma principal hablado en el hogar",
            "Nombre del padre o tutor",
            "Apellido del padre o tutor",
            "Parentesco con el estudiante",
            "Correo electrónico",
            "Teléfono móvil",
            "Correo de confirmación (opcional)",
            "Necesitamos un intérprete para las reuniones de inscripción",
            "Al escribir mi nombre legal completo abajo, confirmo que la información del estudiante, del domicilio y del tutor proporcionada en este paquete es exacta.",
            "Confirmo que la información anterior es exacta.",
            "Escriba su nombre legal completo como firma electrónica",
            "Enviar paquete de inscripción",
            "Recibimos su paquete de inscripción",
            "Gracias por inscribirse con nosotros. Guarde su número de paquete y su código único de consulta antes de salir de esta página.",
            "Número de paquete",
            "Código único de consulta",
            "Guarde este código en un lugar seguro. Para proteger la privacidad de su familia, solo almacenamos un resumen cifrado y no podemos mostrar este código nuevamente.",
            "Inscribir a otro hermano",
            "Ver estado del paquete",
            "Consulte el estado de su inscripción",
            "Ingrese el número de paquete y el código de consulta que le entregamos al enviar la inscripción de su estudiante.",
            "Consultar estado",
            "No pudimos encontrar un paquete de inscripción que coincida. Verifique su número de paquete y su código de consulta e inténtelo de nuevo.",
            "Estado del paquete de inscripción",
            "Documentos pendientes de la lista de verificación",
            "Hemos recibido o verificado todos los elementos de la lista de verificación para este paquete.",
            "Iniciar una nueva inscripción");

    private static final OlrCopy COPY_AR = new OlrCopy(
            "ar", true,
            "التسجيل الإلكتروني للطلاب",
            "متابعة حالة الطلب",
            "تسجيل جديد",
            "تسجيل طالب جديد",
            "أهلاً بكم! أكملوا الخطوات الأربع التالية حتى يتمكن فريق التسجيل لدينا من تجهيز ملف الطالب ومساعدة أسرتكم في استكمال المستندات.",
            "فترة التسجيل مغلقة حالياً",
            "فترة التسجيل الإلكتروني غير مفتوحة في الوقت الحالي. يرجى التواصل مع مكتب الاستقبال في المدرسة أو العودة عند فتح التسجيل.",
            "لقد قمنا بتعبئة عنوان السكن وبيانات ولي الأمر تلقائياً من طلب الأخ أو الأخت الذي تم إرساله للتو.",
            "المدرسة والطالب",
            "عنوان السكن واللغة",
            "بيانات ولي الأمر",
            "المراجعة والتوقيع الإلكتروني",
            "المدرسة المطلوب التسجيل بها",
            "الصف الدراسي",
            "الاسم الأول القانوني للطالب",
            "الاسم الأوسط (اختياري)",
            "اسم العائلة القانوني للطالب",
            "تاريخ الميلاد",
            "الجنس (اختياري)",
            "تاريخ البدء المطلوب",
            "المدرسة السابقة (في حال الانتقال)",
            "عنوان الشارع",
            "رقم الشقة أو الوحدة (اختياري)",
            "المدينة",
            "الولاية (حرفان)",
            "الرمز البريدي",
            "اللغة الأساسية في المنزل",
            "الاسم الأول لولي الأمر",
            "اسم العائلة لولي الأمر",
            "صلة القرابة بالطالب",
            "البريد الإلكتروني",
            "رقم الهاتف المحمول",
            "بريد التأكيد الإلكتروني (اختياري)",
            "نحتاج إلى مترجم فوري لاجتماعات التسجيل في المدرسة",
            "بكتابة اسمي القانوني الكامل أدناه، أؤكد أن بيانات الطالب وعنوان السكن وولي الأمر المقدمة في هذا الطلب صحيحة ودقيقة.",
            "أؤكد أن المعلومات الواردة أعلاه صحيحة.",
            "اكتب اسمك القانوني الكامل كتوقيع إلكتروني",
            "إرسال طلب التسجيل",
            "تم استلام طلب التسجيل بنجاح",
            "شكراً لتسجيلكم معنا. يرجى حفظ رقم الطلب ورمز المتابعة الذي يظهر لمرة واحدة فقط قبل مغادرة هذه الصفحة.",
            "رقم الطلب",
            "رمز المتابعة لمرة واحدة",
            "احتفظ بهذا الرمز في مكان آمن. لحماية خصوصية أسرتكم، نحتفظ فقط ببصمة مشفرة ولا يمكننا عرض هذا الرمز مرة أخرى.",
            "تسجيل أخ أو أخت آخر",
            "متابعة حالة الطلب",
            "متابعة حالة طلب التسجيل",
            "أدخل رقم الطلب ورمز المتابعة الذي حصلت عليه عند إرسال تسجيل الطالب.",
            "عرض حالة الطلب",
            "لم نتمكن من العثور على طلب تسجيل مطابق. يرجى التحقق من رقم الطلب ورمز المتابعة والمحاولة مرة أخرى.",
            "حالة طلب التسجيل",
            "المستندات المتبقية في قائمة التحقق",
            "لقد استلمنا أو تحققنا من جميع عناصر قائمة التحقق لهذا الطلب.",
            "بدء تسجيل جديد");

    private static final OlrCopy COPY_BN = new OlrCopy(
            "bn", false,
            "অনলাইন শিক্ষার্থী নিবন্ধন",
            "আবেদনের অবস্থা দেখুন",
            "নতুন নিবন্ধন",
            "নতুন শিক্ষার্থী নিবন্ধন করুন",
            "স্বাগতম! নিচের চারটি ধাপ সম্পন্ন করুন যাতে আমাদের ভর্তি দল আপনার শিক্ষার্থীর তথ্য প্রস্তুত করতে এবং নথি যাচাইয়ে সাহায্য করতে পারে।",
            "নিবন্ধনের সময়সীমা বর্তমানে বন্ধ আছে",
            "আমাদের অনলাইন নিবন্ধন বর্তমানে খোলা নেই। অনুগ্রহ করে আপনার স্থানীয় স্কুলের অভ্যর্থনা ডেস্কে যোগাযোগ করুন অথবা নিবন্ধন চালু হলে আবার চেষ্টা করুন।",
            "আমরা সদ্য জমা দেওয়া ভাইবোনের আবেদন থেকে আপনার বাসার ঠিকানা এবং অভিভাবকের যোগাযোগের তথ্য পূরণ করে দিয়েছি।",
            "স্কুল ও শিক্ষার্থী",
            "বাসার ঠিকানা ও ভাষা",
            "অভিভাবকের যোগাযোগের তথ্য",
            "পর্যালোচনা ও ই-স্বাক্ষর",
            "ভর্তির স্কুল",
            "শ্রেণি",
            "শিক্ষার্থীর আইনি প্রথম নাম",
            "মধ্যম নাম (ঐচ্ছিক)",
            "শিক্ষার্থীর আইনি শেষ নাম",
            "জন্ম তারিখ",
            "লিঙ্গ (ঐচ্ছিক)",
            "ভর্তির কাঙ্ক্ষিত তারিখ",
            "পূর্ববর্তী স্কুল (স্থানান্তর হলে)",
            "সড়কের ঠিকানা",
            "অ্যাপার্টমেন্ট বা ইউনিট (ঐচ্ছিক)",
            "শহর",
            "অঙ্গরাজ্য (২ অক্ষর)",
            "পোস্টাল / জিপ কোড",
            "বাড়িতে ব্যবহৃত প্রধান ভাষা",
            "অভিভাবকের প্রথম নাম",
            "অভিভাবকের শেষ নাম",
            "শিক্ষার্থীর সাথে সম্পর্ক",
            "ইমেইল ঠিকানা",
            "মোবাইল ফোন নম্বর",
            "নিশ্চিতকরণ ইমেইল (ঐচ্ছিক)",
            "স্কুল ভর্তির আলোচনার জন্য আমাদের একজন দোভাষী প্রয়োজন",
            "নিচে আমার পূর্ণ আইনি নাম লিখে আমি নিশ্চিত করছি যে এই নিবন্ধন প্যাকেটে দেওয়া শিক্ষার্থী, ঠিকানা ও অভিভাবকের তথ্য আমার জানামতে সঠিক।",
            "আমি নিশ্চিত করছি যে উপরের তথ্যগুলো সঠিক।",
            "ইলেকট্রনিক স্বাক্ষর হিসেবে আপনার পূর্ণ আইনি নাম লিখুন",
            "নিবন্ধন প্যাকেট জমা দিন",
            "আমরা আপনার নিবন্ধন প্যাকেট পেয়েছি",
            "আমাদের সাথে নিবন্ধন করার জন্য ধন্যবাদ। এই পাতা ছাড়ার আগে অনুগ্রহ করে আপনার প্যাকেট নম্বর এবং এককালীন রিজিউম কোড সংরক্ষণ করুন।",
            "প্যাকেট নম্বর",
            "এককালীন সংরক্ষণ/রিজিউম কোড",
            "এই কোডটি নিরাপদ স্থানে রাখুন। আপনার পরিবারের গোপনীয়তার জন্য আমরা কেবল এনক্রিপ্ট করা হ্যাশ সংরক্ষণ করি এবং কোডটি আর দেখাতে পারব না।",
            "আরেকজন ভাইবোন নিবন্ধন করুন",
            "আবেদনের অবস্থা দেখুন",
            "আপনার নিবন্ধন প্যাকেটের অবস্থা দেখুন",
            "শিক্ষার্থীর নিবন্ধন জমা দেওয়ার সময় পাওয়া প্যাকেট নম্বর এবং রিজিউম কোড লিখুন।",
            "আবেদনের অবস্থা খুঁজুন",
            "আমরা কোনো মিলে যাওয়া নিবন্ধন প্যাকেট খুঁজে পাইনি। অনুগ্রহ করে প্যাকেট নম্বর ও রিজিউম কোড যাচাই করে আবার চেষ্টা করুন।",
            "নিবন্ধন প্যাকেটের অবস্থা",
            "বাকি থাকা ভর্তির চেকলিস্ট আইটেমসমূহ",
            "আমরা এই প্যাকেটের সব ভর্তির চেকলিস্ট আইটেম গ্রহণ বা যাচাই করেছি।",
            "নতুন নিবন্ধন শুরু করুন");
}
