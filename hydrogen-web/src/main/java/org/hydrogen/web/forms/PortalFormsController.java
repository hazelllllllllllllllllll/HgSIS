package org.hydrogen.web.forms;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.fees.FeeModels;
import org.hydrogen.domain.forms.DigitalFormAssignmentService;
import org.hydrogen.domain.forms.DigitalFormModels;
import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment;
import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition;
import org.hydrogen.domain.forms.DigitalFormModels.FormSubmission;
import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.hydrogen.domain.forms.DigitalFormModels.PortalFormSummary;
import org.hydrogen.domain.forms.DigitalFormModels.PortalSigningContext;
import org.hydrogen.domain.forms.DigitalFormModels.SubmitSignatureRequest;
import org.hydrogen.domain.forms.DigitalFormSubmissionService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView;
import org.hydrogen.domain.portals.PortalAccessService.ViewerRole;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
import org.hydrogen.web.security.ClientAddress;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.tenancy.TrustedProxyMatcher;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Family &amp; Student Portal Digital Forms and E-Signature controller ({@code /portal/students/{studentId}/forms/**}).
 *
 * <p>Security &amp; FERPA invariants:
 * <ul>
 *   <li>Annotated with {@code @AuditsStudentAccess} on the controller and every handler.</li>
 *   <li>Emits {@code Cache-Control: private, no-store}, {@code Vary: Cookie}, and
 *       {@code X-Content-Type-Options: nosniff} on every response.</li>
 *   <li>Enforces {@link PortalAccessService} custody/{@code no_contact} and FERPA Age-18 transfer-of-rights
 *       gating fail-closed on every read and signature submission.</li>
 *   <li>Supports multilingual {@code en}/{@code es}/{@code ar} (RTL)/{@code bn} rendering with zero inline
 *       scripts, styles, or event handlers.</li>
 * </ul>
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@RequestMapping("/portal/students/{studentId}/forms")
@AuditsStudentAccess(action = "portal_forms")
public class PortalFormsController {

    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.US).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_FMT =
            DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);

    private static final List<String> SUPPORTED_LANGS = List.of("en", "es", "ar", "bn");

    /** Immutable language-switcher option for GET-driven multilingual rendering. */
    public record LanguageOption(
            String code,
            String label,
            boolean rtl,
            boolean selected,
            boolean translated,
            String href) {}

    /** Immutable list-row view model for {@code portals/forms_list.jte}. */
    public record PortalFormRowView(
            long assignmentId,
            String title,
            String categoryLabel,
            String dueOnLabel,
            String statusCode,
            String statusLabel,
            String statusPillClass,
            boolean canSign,
            boolean alreadySigned,
            Long submissionId,
            String signedAtLabel,
            String signedName,
            boolean feeAttached,
            String feeTitle,
            String feeAmountLabel,
            String feeStatusLabel,
            String feePillClass,
            String openHref,
            String pdfHref) {}

    /** Immutable field view model for {@code portals/forms_sign.jte}. */
    public record FormFieldView(
            String key,
            String type,
            boolean required,
            String label,
            List<String> options,
            String defaultValue,
            String inputName,
            String inputId) {

        public FormFieldView {
            options = options == null ? List.of() : List.copyOf(options);
        }
    }

    /** Immutable recorded-answer view model shown after signing. */
    public record SubmittedAnswerView(String label, String value) {}

    /** Immutable summary of an archived e-signature shown on {@code portals/forms_sign.jte}. */
    public record SignedSummaryView(
            long submissionId,
            String signedName,
            String signerRoleLabel,
            String signedLanguageLabel,
            String signedAtUtcLabel,
            String signerIp,
            String contentSha256,
            String pdfHref,
            List<SubmittedAnswerView> answers) {

        public SignedSummaryView {
            answers = answers == null ? List.of() : List.copyOf(answers);
        }
    }

    /** Localized signing chrome copy for {@code en}, {@code es}, {@code ar}, and {@code bn}. */
    public record LocalizedUiStrings(
            String formsHeading,
            String backToFormsLabel,
            String fieldsHeading,
            String signatureHeading,
            String attestationText,
            String typedSignatureLabel,
            String typedSignaturePlaceholder,
            String submitButtonLabel,
            String signedBannerTitle,
            String downloadPdfLabel,
            String feeSectionHeading,
            String feeCtaLabel,
            String yesLabel,
            String noLabel,
            String selectPrompt) {}

    private final TenantPoolManager pools;
    private final PortalAccessService portalService;
    private final DigitalFormAssignmentService assignmentService;
    private final DigitalFormSubmissionService submissionService;
    private final PortalChromeLoader portalChromeLoader;
    private final TrustedProxyMatcher trustedProxyMatcher;

    @Autowired
    public PortalFormsController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            DigitalFormAssignmentService assignmentService,
            DigitalFormSubmissionService submissionService,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider,
            ObjectProvider<TrustedProxyMatcher> trustedProxyMatcherProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.portalService = Objects.requireNonNull(portalService, "portalService");
        this.assignmentService = Objects.requireNonNull(assignmentService, "assignmentService");
        this.submissionService = Objects.requireNonNull(submissionService, "submissionService");
        PortalChromeLoader resolvedChrome =
                portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
        this.portalChromeLoader = resolvedChrome != null ? resolvedChrome : new PortalChromeLoader(this.portalService);
        this.trustedProxyMatcher =
                trustedProxyMatcherProvider != null ? trustedProxyMatcherProvider.getIfAvailable() : null;
    }

    public PortalFormsController(
            TenantPoolManager pools,
            PortalAccessService portalService,
            DigitalFormAssignmentService assignmentService,
            DigitalFormSubmissionService submissionService) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.portalService = Objects.requireNonNull(portalService, "portalService");
        this.assignmentService = Objects.requireNonNull(assignmentService, "assignmentService");
        this.submissionService = Objects.requireNonNull(submissionService, "submissionService");
        this.portalChromeLoader = new PortalChromeLoader(this.portalService);
        this.trustedProxyMatcher = null;
    }

    // ---- GET /portal/students/{studentId}/forms --------------------------------------------------------

    @GetMapping
    @AuditsStudentAccess(action = "viewed_portal_forms")
    public ModelAndView listForms(
            @PathVariable("studentId") long studentId,
            @RequestParam(name = "lang", required = false) String lang,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        AccessDecision decision = portalService.authorizeStudentAccess(dataSource, actor, studentId);
        if (!decision.allowed()) {
            return handleDeniedAccess(request, tenant, studentId, decision);
        }

        StudentPortalView view = portalService
                .loadStudentPortalView(dataSource, actor, studentId, null, Map.of())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        String activeLang = DigitalFormModels.normalizeLanguage(lang);
        boolean isRtl = DigitalFormModels.isRtlLanguage(activeLang);

        List<PortalFormSummary> summaries;
        try {
            summaries = assignmentService.listPortalFormsForStudent(dataSource, actor, studentId, activeLang);
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }

        List<PortalFormRowView> formRows = new ArrayList<>(summaries.size());
        int pendingCount = 0;
        int overdueCount = 0;
        int signedCount = 0;
        for (PortalFormSummary s : summaries) {
            if (s.viewerAlreadySigned()) {
                signedCount++;
            } else if (s.overdue()) {
                overdueCount++;
            } else {
                pendingCount++;
            }
            formRows.add(toFormRowView(studentId, activeLang, s));
        }

        List<LanguageOption> languageOptions = buildLanguageOptions(
                "/portal/students/" + studentId + "/forms", activeLang, null);

        PortalChromeModel portalChrome = portalChromeLoader.load(
                dataSource, actor, studentId, PortalChromeModel.TAB_OVERVIEW);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal/students/" + studentId + "/forms");
        model.put("view", view);
        model.put("portalChrome", portalChrome);
        model.put("activeLang", activeLang);
        model.put("isRtl", isRtl);
        model.put("languageOptions", languageOptions);
        model.put("ui", uiStringsFor(activeLang));
        model.put("forms", formRows);
        model.put("pendingCount", pendingCount);
        model.put("overdueCount", overdueCount);
        model.put("signedCount", signedCount);
        model.put("totalCount", formRows.size());
        model.put("householdHref", "/portal/students/" + studentId + "/household");
        model.put("notice", sanitizeMessage(notice));
        model.put("error", sanitizeMessage(error));
        return new ModelAndView("portals/forms_list", model);
    }

    // ---- GET /portal/students/{studentId}/forms/{assignmentId} -----------------------------------------

    @GetMapping("/{assignmentId}")
    @AuditsStudentAccess(action = "viewed_portal_form_sign")
    public ModelAndView showSignForm(
            @PathVariable("studentId") long studentId,
            @PathVariable("assignmentId") long assignmentId,
            @RequestParam(name = "lang", required = false) String lang,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        AccessDecision decision = portalService.authorizeStudentAccess(dataSource, actor, studentId);
        if (!decision.allowed()) {
            return handleDeniedAccess(request, tenant, studentId, decision);
        }

        PortalSigningContext ctx;
        try {
            ctx = submissionService.loadPortalSigningContext(dataSource, actor, studentId, assignmentId, lang);
        } catch (IllegalArgumentException notFound) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFound.getMessage(), notFound);
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }

        StudentPortalView view = portalService
                .loadStudentPortalView(dataSource, actor, studentId, null, Map.of())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));

        String activeLang = DigitalFormModels.normalizeLanguage(
                (lang != null && !lang.isBlank()) ? lang : ctx.preferredLanguage());
        boolean isRtl = DigitalFormModels.isRtlLanguage(activeLang);

        FormAssignment assignment = ctx.assignment();
        FormTemplate template = ctx.template();
        LocalizedFormCopy localizedCopy = template.localizedCopy(activeLang);

        String displayTitle = (localizedCopy.title() != null && !localizedCopy.title().isBlank())
                ? localizedCopy.title()
                : assignment.title();
        List<String> bodyParagraphs = splitParagraphs(localizedCopy.body());

        List<FormFieldView> fieldViews = buildFieldViews(template, localizedCopy);
        SignedSummaryView signedSummary = ctx.existingSubmission() != null
                ? toSignedSummaryView(studentId, template, localizedCopy, ctx.existingSubmission())
                : null;

        List<LanguageOption> languageOptions = buildLanguageOptions(
                "/portal/students/" + studentId + "/forms/" + assignmentId, activeLang, template);

        boolean feeAttached = assignment.feeCatalogId() != null;
        String feeAmountLabel = assignment.feeAmount() != null ? FeeModels.formatUsd(assignment.feeAmount()) : "";
        String feeStatusLabel = feeStatusLabel(ctx.feeStatus());
        String feePillClass = feePillClass(ctx.feeStatus());

        PortalChromeModel portalChrome = portalChromeLoader.load(
                dataSource, actor, studentId, PortalChromeModel.TAB_OVERVIEW);

        Map<String, Object> model = new LinkedHashMap<>();
        model.put("districtName", tenant.displayName());
        model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.put("currentPath", "/portal/students/" + studentId + "/forms/" + assignmentId);
        model.put("view", view);
        model.put("portalChrome", portalChrome);
        model.put("ctx", ctx);
        model.put("assignment", assignment);
        model.put("template", template);
        model.put("activeLang", activeLang);
        model.put("isRtl", isRtl);
        model.put("languageOptions", languageOptions);
        model.put("ui", uiStringsFor(activeLang));
        model.put("displayTitle", displayTitle);
        model.put("categoryLabel", formatCategory(assignment.category()));
        model.put("dueOnLabel", assignment.dueOn() != null ? DATE_FMT.format(assignment.dueOn()) : "No due date");
        model.put("bodyParagraphs", bodyParagraphs);
        model.put("fields", fieldViews);
        model.put("signedSummary", signedSummary);
        model.put("feeAttached", feeAttached);
        model.put("feeTitle", assignment.feeTitle() != null ? assignment.feeTitle() : "Linked school fee");
        model.put("feeAmountLabel", feeAmountLabel);
        model.put("feeStatusLabel", feeStatusLabel);
        model.put("feePillClass", feePillClass);
        model.put("signAction", "/portal/students/" + studentId + "/forms/" + assignmentId + "/sign");
        model.put("listHref", "/portal/students/" + studentId + "/forms?lang=" + activeLang);
        model.put("householdHref", "/portal/students/" + studentId + "/household");
        model.put("notice", sanitizeMessage(notice));
        model.put("error", sanitizeMessage(error));
        return new ModelAndView("portals/forms_sign", model);
    }

    // ---- POST /portal/students/{studentId}/forms/{assignmentId}/sign -----------------------------------

    @PostMapping("/{assignmentId}/sign")
    @AuditsStudentAccess(action = "signed_portal_form")
    public ModelAndView submitSignature(
            @PathVariable("studentId") long studentId,
            @PathVariable("assignmentId") long assignmentId,
            @RequestParam MultiValueMap<String, String> params,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource dataSource = pools.primaryFor(tenant);

        AccessDecision decision = portalService.authorizeStudentAccess(dataSource, actor, studentId);
        if (!decision.allowed()) {
            return handleDeniedAccess(request, tenant, studentId, decision);
        }

        String signedLanguage = DigitalFormModels.normalizeLanguage(params.getFirst("signedLanguage"));

        // Enforce explicit electronic-signature attestation when submitted from the signing form.
        String attestationPresent = params.getFirst("legalAttestationPresent");
        String attestationValue = params.getFirst("legalAttestation");
        if ("1".equals(attestationPresent) && !isTruthy(attestationValue)) {
            return redirectToSignPage(
                    studentId,
                    assignmentId,
                    signedLanguage,
                    "error",
                    "Please check the electronic signature attestation box before submitting.");
        }
        if (attestationValue != null && "false".equalsIgnoreCase(attestationValue.trim())) {
            return redirectToSignPage(
                    studentId,
                    assignmentId,
                    signedLanguage,
                    "error",
                    "Please check the electronic signature attestation box before submitting.");
        }

        PortalSigningContext ctx;
        try {
            ctx = submissionService.loadPortalSigningContext(
                    dataSource, actor, studentId, assignmentId, signedLanguage);
        } catch (IllegalArgumentException notFound) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, notFound.getMessage(), notFound);
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        }

        Map<String, Object> responses = extractFieldResponses(ctx.template().fields(), params);
        String signedName = params.getFirst("signedName");
        String clientIp = resolveClientIp(request);
        String userAgent = request.getHeader(HttpHeaders.USER_AGENT);

        FormSubmission submission;
        try {
            submission = submissionService.submitSignature(
                    dataSource,
                    actor,
                    new SubmitSignatureRequest(
                            assignmentId,
                            studentId,
                            signedName,
                            signedLanguage,
                            responses,
                            clientIp,
                            userAgent));
        } catch (SecurityException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage(), denied);
        } catch (IllegalArgumentException | IllegalStateException validation) {
            String msg = sanitizeMessage(validation.getMessage());
            return redirectToSignPage(
                    studentId,
                    assignmentId,
                    signedLanguage,
                    "error",
                    msg == null ? "Please review the required fields and typed signature, then try again." : msg);
        }

        String noticeMsg = DigitalFormModels.FEE_SYNC_POSTED.equals(submission.feeSyncStatus())
                ? "Your electronic signature has been recorded and the linked fee was added to your household account."
                : "Your electronic signature has been recorded. You can download your signed PDF certificate below.";
        return redirectToSignPage(studentId, assignmentId, signedLanguage, "notice", noticeMsg);
    }

    // ---- View Model & Helper Methods -------------------------------------------------------------------

    private static Map<String, Object> extractFieldResponses(
            List<FormFieldDefinition> fields, MultiValueMap<String, String> params) {
        Map<String, Object> responses = new LinkedHashMap<>();
        for (FormFieldDefinition field : fields) {
            String prefixedKey = "field_" + field.key();
            String raw = params.containsKey(prefixedKey)
                    ? params.getFirst(prefixedKey)
                    : params.getFirst(field.key());
            if ("checkbox".equals(field.type()) || "attestation".equals(field.type())) {
                responses.put(field.key(), isTruthy(raw));
            } else if (raw != null) {
                responses.put(field.key(), raw.trim());
            }
        }
        return responses;
    }

    private static List<FormFieldView> buildFieldViews(FormTemplate template, LocalizedFormCopy copy) {
        List<FormFieldView> out = new ArrayList<>(template.fields().size());
        int idx = 0;
        for (FormFieldDefinition f : template.fields()) {
            String label = copy.fieldLabels().getOrDefault(f.key(), humanizeKey(f.key()));
            out.add(new FormFieldView(
                    f.key(),
                    f.type(),
                    f.required(),
                    label,
                    f.options(),
                    f.defaultValue() == null ? "" : f.defaultValue(),
                    "field_" + f.key(),
                    "df-field-" + idx + "-" + sanitizeHtmlId(f.key())));
            idx++;
        }
        return List.copyOf(out);
    }

    private static SignedSummaryView toSignedSummaryView(
            long studentId, FormTemplate template, LocalizedFormCopy copy, FormSubmission sub) {
        List<SubmittedAnswerView> answers = new ArrayList<>();
        for (FormFieldDefinition f : template.fields()) {
            String label = copy.fieldLabels().getOrDefault(f.key(), humanizeKey(f.key()));
            Object val = sub.responses().get(f.key());
            answers.add(new SubmittedAnswerView(label, formatAnswer(f.type(), val)));
        }
        String roleLabel = "student".equalsIgnoreCase(sub.signerRole())
                ? "Student"
                : "Parent / Guardian";
        String signedAtLabel = sub.signedAt() != null ? UTC_FMT.format(sub.signedAt()) : "—";
        return new SignedSummaryView(
                sub.id(),
                sub.signedName(),
                roleLabel,
                formatLanguageLabel(sub.signedLanguage()),
                signedAtLabel,
                sub.signerIp() != null && !sub.signerIp().isBlank() ? sub.signerIp() : "Not recorded",
                sub.contentSha256(),
                "/portal/students/" + studentId + "/forms/submissions/" + sub.id() + "/signed.pdf",
                answers);
    }

    private static PortalFormRowView toFormRowView(long studentId, String activeLang, PortalFormSummary s) {
        String statusCode;
        String statusLabel;
        String statusPill;
        if (s.viewerAlreadySigned()) {
            statusCode = DigitalFormModels.COMPLETION_SIGNED;
            statusLabel = "Signed";
            statusPill = "df-pill df-pill--ok";
        } else if (s.overdue()) {
            statusCode = DigitalFormModels.COMPLETION_OVERDUE;
            statusLabel = "Overdue";
            statusPill = "df-pill df-pill--danger";
        } else {
            statusCode = DigitalFormModels.COMPLETION_PENDING;
            statusLabel = "Action needed";
            statusPill = "df-pill df-pill--warn";
        }

        String displayTitle = (s.localizedTitle() != null && !s.localizedTitle().isBlank())
                ? s.localizedTitle()
                : s.title();
        String dueLabel = s.dueOn() != null ? DATE_FMT.format(s.dueOn()) : "No due date";
        String signedAtLabel = s.signedAt() != null ? UTC_FMT.format(s.signedAt()) : "";
        String feeAmountLabel = s.feeAmount() != null ? FeeModels.formatUsd(s.feeAmount()) : "";
        String pdfHref = s.submissionId() != null
                ? "/portal/students/" + studentId + "/forms/submissions/" + s.submissionId() + "/signed.pdf"
                : null;

        return new PortalFormRowView(
                s.assignmentId(),
                displayTitle,
                formatCategory(s.category()),
                dueLabel,
                statusCode,
                statusLabel,
                statusPill,
                s.viewerCanSign(),
                s.viewerAlreadySigned(),
                s.submissionId(),
                signedAtLabel,
                s.signedName() == null ? "" : s.signedName(),
                s.feeAttached(),
                s.feeTitle() == null ? "" : s.feeTitle(),
                feeAmountLabel,
                feeStatusLabel(s.feeStatus()),
                feePillClass(s.feeStatus()),
                "/portal/students/" + studentId + "/forms/" + s.assignmentId() + "?lang=" + activeLang,
                pdfHref);
    }

    private static List<LanguageOption> buildLanguageOptions(
            String basePath, String activeLang, FormTemplate template) {
        List<LanguageOption> options = new ArrayList<>(SUPPORTED_LANGS.size());
        for (String code : SUPPORTED_LANGS) {
            boolean translated = true;
            if (template != null && !"en".equals(code)) {
                LocalizedFormCopy copy = template.labelsByLanguage().get(code);
                translated = copy != null && copy.title() != null && !copy.title().isBlank();
            }
            options.add(new LanguageOption(
                    code,
                    languageNativeLabel(code),
                    DigitalFormModels.isRtlLanguage(code),
                    code.equals(activeLang),
                    translated,
                    basePath + "?lang=" + code));
        }
        return List.copyOf(options);
    }

    private static LocalizedUiStrings uiStringsFor(String lang) {
        return switch (DigitalFormModels.normalizeLanguage(lang)) {
            case "es" -> new LocalizedUiStrings(
                    "Formularios digitales y permisos",
                    "Volver a los formularios",
                    "Preguntas del formulario",
                    "Firma electrónica",
                    "Confirmo que he leído este documento y acepto que escribir mi nombre legal completo a continuación constituye mi firma electrónica legalmente vinculante.",
                    "Escriba su nombre legal completo",
                    "Nombre y apellido legal",
                    "Firmar y enviar formulario",
                    "Formulario firmado y archivado",
                    "Descargar certificado PDF firmado",
                    "Cuota escolar vinculada",
                    "Ver cuenta y cuotas del hogar",
                    "Sí",
                    "No",
                    "Seleccione una opción");
            case "ar" -> new LocalizedUiStrings(
                    "النماذج الرقمية وموافقات الرحلات",
                    "العودة إلى النماذج",
                    "حقول النموذج",
                    "التوقيع الإلكتروني",
                    "أقر بأنني قرأت هذا المستند وأوافق على أن كتابة اسمي القانوني الكامل أدناه تمثل توقيعي الإلكتروني الملزم قانوناً.",
                    "اكتب اسمك القانوني الكامل",
                    "الاسم القانوني الكامل",
                    "توقيع وإرسال النموذج",
                    "تم توقيع النموذج وأرشفته",
                    "تنزيل شهادة PDF الموقعة",
                    "الرسوم المدرسية المرتبطة",
                    "عرض حساب الرسوم المنزلية",
                    "نعم",
                    "لا",
                    "اختر خياراً");
            case "bn" -> new LocalizedUiStrings(
                    "ডিজিটাল ফর্ম ও অনুমতিপত্র",
                    "ফর্মের তালিকায় ফিরে যান",
                    "ফর্মের তথ্য",
                    "ইলেকট্রনিক স্বাক্ষর",
                    "আমি নিশ্চিত করছি যে আমি এই নথিটি পড়েছি এবং সম্মত আছি যে নিচে আমার পূর্ণ আইনি নাম টাইপ করা আমার আইনগতভাবে বাধ্যতামূলক ইলেকট্রনিক স্বাক্ষর হিসেবে গণ্য হবে।",
                    "আপনার পূর্ণ আইনি নাম লিখুন",
                    "পূর্ণ আইনি নাম",
                    "স্বাক্ষর করুন ও জমা দিন",
                    "ফর্ম স্বাক্ষরিত ও সংরক্ষিত হয়েছে",
                    "স্বাক্ষরিত PDF সার্টিফিকেট ডাউনলোড করুন",
                    "সংযুক্ত বিদ্যালয়ের ফি",
                    "পারিবারিক ফি অ্যাকাউন্ট দেখুন",
                    "হ্যাঁ",
                    "না",
                    "একটি বিকল্প নির্বাচন করুন");
            default -> new LocalizedUiStrings(
                    "Digital Forms & Permission Slips",
                    "Back to forms",
                    "Form details",
                    "Electronic signature",
                    "I confirm that I have read this form and agree that typing my full legal name below constitutes my legally binding electronic signature, recorded with a UTC timestamp and IP address.",
                    "Type your full legal name",
                    "Full legal name",
                    "Sign & submit form",
                    "Form signed and archived",
                    "Download signed PDF certificate",
                    "Linked school fee",
                    "Open household fees & payments",
                    "Yes",
                    "No",
                    "Choose an option");
        };
    }

    private ModelAndView handleDeniedAccess(
            HttpServletRequest request,
            TenantDescriptor tenant,
            long studentId,
            AccessDecision decision) {
        if (decision.status() == AccessStatus.AGE_18_CONSENT_REQUIRED) {
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("districtName", tenant.displayName());
            model.put("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
            model.put("currentPath", "/portal/students/" + studentId + "/forms");
            return new ModelAndView("portals/age_18_blocked", model, HttpStatus.FORBIDDEN);
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private static ModelAndView redirectToSignPage(
            long studentId, long assignmentId, String lang, String paramName, String message) {
        String safe = sanitizeMessage(message);
        String url = "/portal/students/" + studentId + "/forms/" + assignmentId
                + "?lang=" + DigitalFormModels.normalizeLanguage(lang)
                + "&" + paramName + "="
                + URLEncoder.encode(safe == null ? "Updated." : safe, StandardCharsets.UTF_8);
        RedirectView redirect = new RedirectView(url, true, false, false);
        redirect.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(redirect);
    }

    private String resolveClientIp(HttpServletRequest request) {
        if (trustedProxyMatcher != null) {
            return ClientAddress.of(request, trustedProxyMatcher);
        }
        return request.getRemoteAddr();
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

    private static List<String> splitParagraphs(String body) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String line : body.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return List.copyOf(out);
    }

    private static String formatAnswer(String type, Object value) {
        if (value == null) {
            return "—";
        }
        if (value instanceof Boolean b) {
            return b ? "Checked / Agreed" : "Not checked";
        }
        String s = value.toString().trim();
        if (s.isEmpty()) {
            return "—";
        }
        if ("checkbox".equalsIgnoreCase(type) || "attestation".equalsIgnoreCase(type)) {
            return isTruthy(s) ? "Checked / Agreed" : "Not checked";
        }
        if ("yes_no".equalsIgnoreCase(type)) {
            if ("yes".equalsIgnoreCase(s)) return "Yes";
            if ("no".equalsIgnoreCase(s)) return "No";
        }
        return s;
    }

    private static boolean isTruthy(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return "true".equals(lower) || "1".equals(lower) || "yes".equals(lower) || "on".equals(lower);
    }

    private static String formatCategory(String category) {
        if (category == null || category.isBlank()) {
            return "General";
        }
        return switch (category.toLowerCase(Locale.ROOT)) {
            case "handbook" -> "Handbook";
            case "aup" -> "Acceptable Use Policy";
            case "photo_release" -> "Photo Release";
            case "field_trip" -> "Field Trip";
            case "athletic" -> "Athletics";
            default -> "General";
        };
    }

    private static String feeStatusLabel(String feeStatus) {
        if (feeStatus == null) {
            return "";
        }
        return switch (feeStatus) {
            case DigitalFormModels.FEE_STATUS_PAID -> "Fee Paid";
            case DigitalFormModels.FEE_STATUS_OPEN -> "Fee Open";
            default -> "";
        };
    }

    private static String feePillClass(String feeStatus) {
        if (DigitalFormModels.FEE_STATUS_PAID.equals(feeStatus)) {
            return "df-pill df-pill--ok";
        }
        if (DigitalFormModels.FEE_STATUS_OPEN.equals(feeStatus)) {
            return "df-pill df-pill--warn";
        }
        return "df-pill df-pill--neutral";
    }

    private static String languageNativeLabel(String code) {
        return switch (code) {
            case "es" -> "Español";
            case "ar" -> "العربية";
            case "bn" -> "বাংলা";
            default -> "English";
        };
    }

    private static String formatLanguageLabel(String code) {
        return switch (DigitalFormModels.normalizeLanguage(code)) {
            case "es" -> "Español (es)";
            case "ar" -> "العربية (ar)";
            case "bn" -> "বাংলা (bn)";
            default -> "English (en)";
        };
    }

    private static String humanizeKey(String key) {
        if (key == null || key.isBlank()) {
            return "Field";
        }
        String spaced = key.replace('_', ' ').replace('-', ' ').trim();
        if (spaced.isEmpty()) {
            return "Field";
        }
        return Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }

    private static String sanitizeHtmlId(String raw) {
        return raw == null ? "f" : raw.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    private static String sanitizeMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.replace('\r', ' ').replace('\n', ' ').trim();
        return trimmed.length() > 240 ? trimmed.substring(0, 240) : trimmed;
    }
}
