package org.hydrogen.web.fees;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
import org.hydrogen.domain.enrollment.SchoolDirectory;
import org.hydrogen.domain.enrollment.SchoolOption;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeAccessService.DeskAccess;
import org.hydrogen.domain.fees.FeeGatewayConfigService;
import org.hydrogen.domain.fees.FeeModels;
import org.hydrogen.domain.fees.FeeModels.ObligationPaymentLine;
import org.hydrogen.domain.fees.FeeNoticeService;
import org.hydrogen.domain.fees.FeeOnlineCheckoutService;
import org.hydrogen.domain.fees.FeePdfService;
import org.hydrogen.domain.fees.FeePhase2Models.*;
import org.hydrogen.domain.fees.FeeWaiverCipherService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.spi.payments.PaymentGatewayProvider.ConnectionCheckResult;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.AuditsStudentAccess;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.portals.PortalChromeLoader;
import org.hydrogen.web.portals.PortalChromeModel;
import org.hydrogen.web.security.TemplateSecurity;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Web controller for Fees &amp; Student Accounts Phase 2:
 * online payment gateway settings &amp; settlement CSV import ({@code /fees/settings/gateways/**}),
 * multilingual balance reminders ({@code /fees/accounts/reminders/**}),
 * FERPA Age-18-gated Parent/Student Portal multi-child online checkout &amp; confidential waiver
 * requests ({@code /portal/fees/**}), and stateless HMAC-verified payment webhooks
 * ({@code /api/webhooks/fees/{providerKey}}).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class FeePhase2Controller {

    private final TenantPoolManager pools;
    private final FeeAccessService access;
    private final FeeGatewayConfigService gatewayConfig;
    private final FeeOnlineCheckoutService checkoutService;
    private final FeeNoticeService noticeService;
    private final FeeWaiverCipherService waiverCipher;
    private final FeePdfService pdfService;
    private final PortalAccessService portalAccess;
    private final SchoolDirectory schools;
    private final PortalChromeLoader portalChromeLoader;

    @Autowired
    public FeePhase2Controller(
            TenantPoolManager pools,
            FeeAccessService access,
            FeeGatewayConfigService gatewayConfig,
            FeeOnlineCheckoutService checkoutService,
            FeeNoticeService noticeService,
            FeeWaiverCipherService waiverCipher,
            FeePdfService pdfService,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            SchoolDirectory schools,
            ObjectProvider<PortalChromeLoader> portalChromeLoaderProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.access = Objects.requireNonNull(access, "access");
        this.gatewayConfig = Objects.requireNonNull(gatewayConfig, "gatewayConfig");
        this.checkoutService = Objects.requireNonNull(checkoutService, "checkoutService");
        this.noticeService = Objects.requireNonNull(noticeService, "noticeService");
        this.waiverCipher = Objects.requireNonNull(waiverCipher, "waiverCipher");
        this.pdfService = Objects.requireNonNull(pdfService, "pdfService");
        this.portalAccess = portalAccessProvider.getIfAvailable(PortalAccessService::new);
        this.schools = Objects.requireNonNull(schools, "schools");
        this.portalChromeLoader = portalChromeLoaderProvider != null ? portalChromeLoaderProvider.getIfAvailable() : null;
    }

    public FeePhase2Controller(
            TenantPoolManager pools,
            FeeAccessService access,
            FeeGatewayConfigService gatewayConfig,
            FeeOnlineCheckoutService checkoutService,
            FeeNoticeService noticeService,
            FeeWaiverCipherService waiverCipher,
            FeePdfService pdfService,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            SchoolDirectory schools) {
        this(pools, access, gatewayConfig, checkoutService, noticeService, waiverCipher, pdfService,
                portalAccessProvider, schools, null);
    }

    // ---- 1. Payment Gateway Configuration & Settlement Reconciliation (/fees/settings/gateways) --------

    @GetMapping("/fees/settings/gateways")
    @NonStudentEndpoint("Online payment gateway settings and settlement CSV reconciliation (no student PII)")
    public String gatewaysView(
            @RequestParam(name = "edit", required = false) Long editId,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canManageGateways);

        List<GatewayProfileView> gateways = gatewayConfig.listGateways(ds, actor);
        GatewayDashboardMetrics metrics = gatewayConfig.loadDashboardMetrics(ds, actor);
        GatewayProfileView editing = (editId != null && editId > 0)
                ? gatewayConfig.findGateway(ds, actor, editId).orElse(null) : null;

        populateStaffModel(model, request, tenant, ds, desk, null, "settings", notice, error);
        model.addAttribute("gateways", gateways);
        model.addAttribute("metrics", metrics);
        model.addAttribute("editingGateway", editing);
        model.addAttribute("settlementPreview", null);
        model.addAttribute("settlementCsv", "");
        model.addAttribute("selectedSettlementGatewayId", gateways.isEmpty() ? null : gateways.getFirst().id());
        model.addAttribute("webhookBaseUrl", originOf(request) + "/api/webhooks/fees/");
        return "fees/gateways";
    }

    @PostMapping("/fees/settings/gateways")
    @NonStudentEndpoint("Create or update online payment gateway profile with write-only encrypted credentials")
    public String saveGateway(
            @RequestParam(name = "id", required = false) Long id,
            @RequestParam("providerKey") String providerKey,
            @RequestParam("displayName") String displayName,
            @RequestParam(name = "fundScope", defaultValue = "all") String fundScope,
            @RequestParam(name = "mode", defaultValue = "sandbox") String mode,
            @RequestParam(name = "merchantId", required = false) String merchantId,
            @RequestParam(name = "apiKey", required = false) String apiKey,
            @RequestParam(name = "webhookSecret", required = false) String webhookSecret,
            @RequestParam(name = "checkoutBaseUrl", required = false) String checkoutBaseUrl,
            @RequestParam(name = "convenienceFeeFlat", defaultValue = "0.00") String flatRaw,
            @RequestParam(name = "convenienceFeeBps", defaultValue = "0") int bps,
            @RequestParam(name = "feePaidBy", defaultValue = "district") String feePaidBy,
            @RequestParam(name = "minPaymentAmount", defaultValue = "1.00") String minRaw,
            @RequestParam(name = "active", defaultValue = "false") boolean active,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            Map<String, String> creds = new LinkedHashMap<>();
            putIfNotBlank(creds, "merchantId", merchantId);
            putIfNotBlank(creds, "apiKey", apiKey);
            putIfNotBlank(creds, "webhookSecret", webhookSecret);
            putIfNotBlank(creds, "checkoutBaseUrl", checkoutBaseUrl);

            GatewayProfileView saved = gatewayConfig.saveGateway(ds, tenant.slug(), actor,
                    new SaveGatewayProfileRequest(
                            id, providerKey, displayName, fundScope, mode, creds,
                            parseRequiredDecimal(flatRaw, "Flat convenience fee"),
                            bps, feePaidBy,
                            parseRequiredDecimal(minRaw, "Minimum payment amount"),
                            active));
            redirect.addAttribute("notice", "Saved payment gateway " + saved.displayName() + ".");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/settings/gateways";
    }

    @PostMapping("/fees/settings/gateways/{id}/test")
    @NonStudentEndpoint("Run non-mutating payment gateway connectivity test")
    public String testGateway(
            @PathVariable("id") long gatewayId,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            ConnectionCheckResult res = gatewayConfig.testGatewayConnection(ds, tenant.slug(), actor, gatewayId);
            if (res.ok()) {
                redirect.addAttribute("notice", res.message());
            } else {
                redirect.addAttribute("error", res.message());
            }
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/settings/gateways";
    }

    @PostMapping("/fees/settings/gateways/settlement-preview")
    @NonStudentEndpoint("Dry-run preview of payment gateway settlement reconciliation CSV")
    public String settlementPreview(
            @RequestParam("gatewayId") long gatewayId,
            @RequestParam(name = "csvFile", required = false) MultipartFile csvFile,
            @RequestParam(name = "csvContent", required = false) String csvContent,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canManageGateways);

        String resolvedCsv = resolveCsvInput(csvFile, csvContent);
        SettlementImportPreview preview = null;
        String error = null;
        try {
            preview = gatewayConfig.previewSettlementCsv(ds, actor, gatewayId, resolvedCsv);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            error = e.getMessage();
        }

        List<GatewayProfileView> gateways = gatewayConfig.listGateways(ds, actor);
        GatewayDashboardMetrics metrics = gatewayConfig.loadDashboardMetrics(ds, actor);

        populateStaffModel(model, request, tenant, ds, desk, null, "settings", null, error);
        model.addAttribute("gateways", gateways);
        model.addAttribute("metrics", metrics);
        model.addAttribute("editingGateway", null);
        model.addAttribute("settlementPreview", preview);
        model.addAttribute("settlementCsv", resolvedCsv == null ? "" : resolvedCsv);
        model.addAttribute("selectedSettlementGatewayId", gatewayId);
        model.addAttribute("webhookBaseUrl", originOf(request) + "/api/webhooks/fees/");
        return "fees/gateways";
    }

    @PostMapping("/fees/settings/gateways/settlement-commit")
    @NonStudentEndpoint("Idempotent commit of payment gateway settlement reconciliation CSV")
    public String settlementCommit(
            @RequestParam("gatewayId") long gatewayId,
            @RequestParam(name = "csvFile", required = false) MultipartFile csvFile,
            @RequestParam(name = "csvContent", required = false) String csvContent,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        DataSource ds = pools.primaryFor(TenantContext.requireCurrent());
        long actor = requireActor(request);
        try {
            String resolvedCsv = resolveCsvInput(csvFile, csvContent);
            SettlementImportResult res = gatewayConfig.commitSettlementCsv(ds, actor, gatewayId, resolvedCsv);
            redirect.addAttribute("notice", "Settlement batch committed · " + res.settledCount()
                    + " payment(s) posted (" + FeeModels.formatUsd(res.totalSettledAmount())
                    + "), " + res.skippedAlreadySettledCount() + " already settled skipped.");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        return "redirect:/fees/settings/gateways";
    }

    // ---- 2. Multilingual Balance Reminders (/fees/accounts/reminders) ----------------------------------

    @GetMapping("/fees/accounts/reminders")
    @AuditsStudentAccess(action = "viewed_student_fees")
    public String remindersView(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "minBalance", defaultValue = "0.01") String minBalanceRaw,
            @RequestParam(name = "minDaysOverdue", defaultValue = "0") int minDaysOverdue,
            @RequestParam(name = "channelMode", defaultValue = "both") String channelMode,
            @RequestParam(name = "includeAdultStudentEmail", defaultValue = "false") boolean includeAdultStudentEmail,
            @RequestParam(name = "previewLang", defaultValue = "en") String previewLang,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        DeskAccess desk = requireDesk(ds, actor, DeskAccess::canSendReminders);

        BigDecimal minBal = parseOptionalDecimal(minBalanceRaw, "Minimum balance");
        if (minBal == null || minBal.signum() <= 0) {
            minBal = new BigDecimal("0.01");
        }
        ReminderFilter filter = new ReminderFilter(schoolId, minBal, minDaysOverdue, channelMode, includeAdultStudentEmail);
        String activeLang = FeeNoticeService.normalizeLanguageCode(previewLang);

        populateStaffModel(model, request, tenant, ds, desk, schoolId, "accounts", notice, error);
        String schoolLabel = Objects.toString(model.getAttribute("schoolName"), tenant.displayName());
        BalanceReminderPreview preview = noticeService.previewReminders(ds, actor, schoolLabel, filter);

        model.addAttribute("filter", filter);
        model.addAttribute("preview", preview);
        model.addAttribute("previewLang", activeLang);
        model.addAttribute("previewText", preview.samplePreviewsByLanguage().getOrDefault(activeLang, ""));
        return "fees/reminders";
    }

    @PostMapping("/fees/accounts/reminders/send")
    @AuditsStudentAccess(action = "queued_fee_reminder")
    public String sendReminders(
            @RequestParam(name = "schoolId", required = false) Long schoolId,
            @RequestParam(name = "minBalance", defaultValue = "0.01") String minBalanceRaw,
            @RequestParam(name = "minDaysOverdue", defaultValue = "0") int minDaysOverdue,
            @RequestParam(name = "channelMode", defaultValue = "both") String channelMode,
            @RequestParam(name = "includeAdultStudentEmail", defaultValue = "false") boolean includeAdultStudentEmail,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirect) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            BigDecimal minBal = parseOptionalDecimal(minBalanceRaw, "Minimum balance");
            if (minBal == null || minBal.signum() <= 0) {
                minBal = new BigDecimal("0.01");
            }
            ReminderFilter filter = new ReminderFilter(schoolId, minBal, minDaysOverdue, channelMode, includeAdultStudentEmail);
            ReminderBatchResult result = noticeService.queueReminders(ds, actor, tenant.displayName(), filter);
            redirect.addAttribute("notice", "Queued " + result.queuedCount()
                    + " reminder delivery(ies) (broadcast #" + result.broadcastId()
                    + "; suppressed " + result.suppressedFerpaAge18Count() + " FERPA age 18, "
                    + result.suppressedOptOutCount() + " no-contact or opt-out).");
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            redirect.addAttribute("error", e.getMessage());
        }
        if (schoolId != null) {
            redirect.addAttribute("schoolId", schoolId);
        }
        return "redirect:/fees/accounts/reminders";
    }

    // ---- 3. Parent & Student Portal Multi-Child Checkout (/portal/fees) --------------------------------

    @GetMapping("/portal/fees")
    @AuditsStudentAccess(action = "viewed_student_fees")
    public String portalFeesView(
            @RequestParam(name = "payment", required = false) String paymentStatus,
            @RequestParam(name = "notice", required = false) String notice,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        PortalFeesWorkspace workspace = checkoutService.loadPortalWorkspace(ds, actor);
        if (!workspace.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Fees portal is not enabled.");
        }
        if (!workspace.hasPortalAccess()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No active family or student portal access.");
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("workspace", workspace);
        model.addAttribute("paymentStatus", paymentStatus);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
        model.addAttribute("portalChrome", loadPortalChrome(ds, actor, null));
        return "fees/portal_fees";
    }

    @PostMapping("/portal/fees/checkout")
    @AuditsStudentAccess(action = "collected_fee_payment")
    public ResponseEntity<Void> startOnlineCheckout(
            @RequestParam("gatewayId") long gatewayId,
            @RequestParam(name = "ob", required = false) List<Long> selectedObligationIds,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        try {
            if (selectedObligationIds == null || selectedObligationIds.isEmpty()) {
                throw new IllegalArgumentException("Select at least one open fee item to pay.");
            }
            List<ObligationPaymentLine> allocs = new ArrayList<>();
            for (Long obId : selectedObligationIds) {
                if (obId == null) continue;
                String rawAmt = request.getParameter("amt-" + obId);
                BigDecimal amt = parseRequiredDecimal(rawAmt, "Amount to pay");
                allocs.add(new ObligationPaymentLine(obId, amt));
            }
            OnlineCheckoutSessionResult session = checkoutService.createCheckoutSession(
                    ds, tenant.slug(), actor, new OnlineCheckoutRequest(gatewayId, allocs, originOf(request)));
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .location(URI.create(session.redirectUrl()))
                    .build();
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            String encoded = java.net.URLEncoder.encode(e.getMessage(), StandardCharsets.UTF_8);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .location(URI.create("/portal/fees?error=" + encoded))
                    .build();
        }
    }

    @GetMapping("/portal/fees/checkout/simulator/{sessionToken}")
    @AuditsStudentAccess(action = "viewed_student_fees")
    public String simulatorCheckoutView(
            @PathVariable("sessionToken") String sessionToken,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        SimulatorCheckoutView sim;
        try {
            sim = checkoutService.loadSimulatorCheckout(ds, actor, sessionToken);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("sim", sim);
        model.addAttribute("portalChrome", loadPortalChrome(ds, actor, null));
        return "fees/portal_checkout_simulator";
    }

    @PostMapping("/portal/fees/checkout/simulator/{sessionToken}/complete")
    @AuditsStudentAccess(action = "collected_fee_payment")
    public ResponseEntity<Void> completeSimulatorCheckout(
            @PathVariable("sessionToken") String sessionToken,
            @RequestParam(name = "outcome", defaultValue = "succeed") String outcome,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            WebhookSettlementResult result = checkoutService.completeSimulatorCheckout(
                    ds, tenant.slug(), actor, sessionToken, outcome);
            String target = "cancel".equalsIgnoreCase(outcome) || "cancelled".equalsIgnoreCase(outcome)
                    ? "/portal/fees?payment=cancelled"
                    : "/portal/fees?payment=settled&notice="
                            + java.net.URLEncoder.encode(result.message(), StandardCharsets.UTF_8);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .location(URI.create(target))
                    .build();
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
    }

    @GetMapping("/portal/fees/receipts/{id}/pdf")
    @AuditsStudentAccess(action = "downloaded_fee_receipt_pdf")
    public ResponseEntity<byte[]> portalReceiptPdf(
            @PathVariable("id") long receiptId,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        byte[] pdf;
        try {
            pdf = pdfService.renderReceiptPdf(ds, actor, tenant.displayName(), receiptId, true);
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.VARY, "Cookie")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename("fee-receipt-" + receiptId + ".pdf", StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(pdf);
    }

    // ---- 4. Parent & Student Portal Tier-3 Confidential Waiver Request (/portal/fees/waiver-request) ---

    @GetMapping("/portal/fees/waiver-request")
    @AuditsStudentAccess(action = "viewed_student_fees")
    public String portalWaiverRequestForm(
            @RequestParam(name = "studentId", required = false) Long studentId,
            @RequestParam(name = "lang", defaultValue = "en") String lang,
            @RequestParam(name = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response,
            Model model) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);

        PortalFeesWorkspace workspace = checkoutService.loadPortalWorkspace(ds, actor);
        if (!workspace.moduleEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Fees portal is not enabled.");
        }
        if (!workspace.hasPortalAccess()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No active family or student portal access.");
        }

        PortalChildBalance selectedChild = null;
        if (!workspace.children().isEmpty()) {
            if (studentId != null) {
                selectedChild = workspace.children().stream()
                        .filter(c -> c.studentId() == studentId)
                        .findFirst()
                        .orElse(workspace.children().getFirst());
            } else {
                selectedChild = workspace.children().getFirst();
            }
        }

        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("workspace", workspace);
        model.addAttribute("selectedChild", selectedChild);
        model.addAttribute("lang", FeeNoticeService.normalizeLanguageCode(lang));
        model.addAttribute("error", error);
        model.addAttribute("portalChrome", loadPortalChrome(ds, actor, selectedChild != null ? selectedChild.studentId() : null));
        return "fees/portal_waiver_request";
    }

    @PostMapping("/portal/fees/waiver-request")
    @AuditsStudentAccess(action = "submitted_fee_waiver")
    public ResponseEntity<Void> submitPortalWaiverRequest(
            @RequestParam("studentId") long studentId,
            @RequestParam(name = "obligationId", required = false) List<Long> obligationIds,
            @RequestParam("evidencePlaintext") String evidencePlaintext,
            HttpServletRequest request,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        long actor = requireActor(request);
        try {
            waiverCipher.submitPortalWaiverRequest(
                    ds, tenant.slug(), portalAccess, actor, studentId, obligationIds, evidencePlaintext);
            String msg = java.net.URLEncoder.encode(
                    "Your confidential fee adjustment request has been encrypted and submitted for review.",
                    StandardCharsets.UTF_8);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .location(URI.create("/portal/fees?notice=" + msg))
                    .build();
        } catch (SecurityException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            String encoded = java.net.URLEncoder.encode(e.getMessage(), StandardCharsets.UTF_8);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .header(HttpHeaders.VARY, "Cookie")
                    .location(URI.create("/portal/fees/waiver-request?studentId=" + studentId + "&error=" + encoded))
                    .build();
        }
    }

    // ---- 5. Stateless HMAC-Verified Inbound Payment Webhook (/api/webhooks/fees/{providerKey}) ---------

    @PostMapping(value = "/api/webhooks/fees/{providerKey}", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    @NonStudentEndpoint("Stateless HMAC-verified online payment gateway webhook settlement callback")
    public ResponseEntity<Map<String, Object>> receivePaymentWebhook(
            @PathVariable("providerKey") String providerKey,
            @RequestHeader Map<String, String> headers,
            @RequestBody(required = false) byte[] rawBody,
            HttpServletResponse response) {
        noStore(response);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        try {
            WebhookSettlementResult res = checkoutService.handleWebhook(
                    ds, tenant.slug(), providerKey, headers, rawBody);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("accepted", res.accepted());
            body.put("duplicateIgnored", res.duplicateIgnored());
            body.put("providerKey", res.providerKey());
            body.put("providerEventId", res.providerEventId());
            body.put("eventType", res.eventType());
            body.put("intentUuid", res.intentUuid());
            body.put("receiptId", res.receiptId());
            body.put("receiptNumber", res.receiptNumber());
            body.put("settledAmount", res.settledAmount().toPlainString());
            body.put("message", res.message());
            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("accepted", false, "error", "unauthorized", "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("accepted", false, "error", "bad_request", "message", e.getMessage()));
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private PortalChromeModel loadPortalChrome(DataSource ds, long actor, Long activeStudentId) {
        return portalChromeLoader != null
                ? portalChromeLoader.load(ds, actor, activeStudentId, PortalChromeModel.TAB_HOUSEHOLD)
                : null;
    }

    private DeskAccess requireDesk(DataSource ds, long actor, java.util.function.Predicate<DeskAccess> check) {
        DeskAccess desk = access.deskAccessFor(ds, actor);
        if (!desk.moduleEnabled() || !check.test(desk)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this Fees screen.");
        }
        return desk;
    }

    private void populateStaffModel(
            Model model, HttpServletRequest request, TenantDescriptor tenant, DataSource ds,
            DeskAccess desk, Long selectedSchoolId, String activePivot, String notice, String error) {
        List<SchoolOption> visible = schools.active(ds).stream()
                .filter(sc -> desk.allowsSchool(sc.id()))
                .toList();
        model.addAttribute("districtName", tenant.displayName());
        model.addAttribute("schoolName", schoolHeaderName(visible, selectedSchoolId, desk.districtWide()));
        model.addAttribute("privacyBlurred", PrivacyBlurFilter.isBlurred(request));
        model.addAttribute("currentPath", requestPath(request));
        model.addAttribute("desk", desk);
        model.addAttribute("schools", visible);
        model.addAttribute("selectedSchoolId", selectedSchoolId);
        model.addAttribute("activePivot", activePivot);
        model.addAttribute("notice", notice);
        model.addAttribute("error", error);
    }

    private static String schoolHeaderName(List<SchoolOption> visible, Long selectedSchoolId, boolean districtWide) {
        if (selectedSchoolId != null && selectedSchoolId > 0) {
            return visible.stream()
                    .filter(s -> s.id() == selectedSchoolId)
                    .map(SchoolOption::name)
                    .findFirst()
                    .orElse("Selected school");
        }
        return districtWide ? "All schools" : (visible.size() == 1 ? visible.getFirst().name() : "Assigned schools");
    }

    private static String resolveCsvInput(MultipartFile file, String text) {
        if (file != null && !file.isEmpty()) {
            try {
                return new String(file.getBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalArgumentException("Could not read uploaded settlement CSV file.", e);
            }
        }
        return text == null ? "" : text;
    }

    private static void putIfNotBlank(Map<String, String> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value.trim());
        }
    }

    private static String originOf(HttpServletRequest request) {
        String proto = Optional.ofNullable(request.getHeader("X-Forwarded-Proto")).filter(s -> !s.isBlank())
                .orElse(request.getScheme());
        String host = Optional.ofNullable(request.getHeader("X-Forwarded-Host")).filter(s -> !s.isBlank())
                .orElse(request.getServerName() + ((request.getServerPort() == 80 || request.getServerPort() == 443)
                        ? "" : ":" + request.getServerPort()));
        return proto + "://" + host;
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

    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String qs = request.getQueryString();
        return (qs == null || qs.isBlank()) ? uri : uri + "?" + qs;
    }

    private static BigDecimal parseRequiredDecimal(String raw, String label) {
        BigDecimal d = parseOptionalDecimal(raw, label);
        if (d == null) throw new IllegalArgumentException(label + " is required.");
        return d;
    }

    private static BigDecimal parseOptionalDecimal(String raw, String label) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a valid decimal amount.");
        }
    }
}
