package org.hydrogen.web.outreach;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.outreach.provider.CommsAccessService;
import org.hydrogen.domain.outreach.provider.CommsDeliveryEventService;
import org.hydrogen.domain.outreach.provider.CommsProviderConfigService;
import org.hydrogen.domain.outreach.provider.CommsProviderModels;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsAccessDeniedException;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsDeliveryEventView;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsHealthSummary;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveSmtpConfigCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SaveTwilioConfigCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SmtpConfigView;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TestDispatchResult;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioConfigView;
import org.hydrogen.domain.outreach.provider.SmtpCommsSender;
import org.hydrogen.domain.outreach.provider.TwilioCommsSender;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.ui.PrivacyBlurFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.view.RedirectView;

/**
 * District administration console for SMTP email relay, Twilio SMS/voice configuration,
 * compliance-checked test sends, and anonymized delivery health monitoring ({@code /district/communications}).
 *
 * <p>Strict write-only secret hygiene: plaintext SMTP passwords and Twilio auth tokens are NEVER
 * returned in view models or rendered HTML. Delivery event rows display 12-character SHA-256
 * recipient hash prefixes only (zero plaintext email or phone PII).
 */
@Controller
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
@NonStudentEndpoint("District communications provider configuration and anonymized delivery health")
public class CommsAdminController {

    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).withZone(ZoneOffset.UTC);

    private static final Map<String, String> NOTICE_MESSAGES = Map.of(
            "smtp_saved", "SMTP email relay configuration saved.",
            "twilio_saved", "Twilio SMS and voice configuration saved.",
            "test_email_ok", "Test email accepted by the configured SMTP relay.",
            "test_sms_ok", "Test SMS accepted by Twilio.");

    private final TenantPoolManager pools;
    private final CommsAccessService accessService;
    private final CommsProviderConfigService configService;
    private final CommsDeliveryEventService eventService;
    private final SmtpCommsSender smtpSender;
    private final TwilioCommsSender twilioSender;

    public CommsAdminController(
            TenantPoolManager pools,
            CommsAccessService accessService,
            CommsProviderConfigService configService,
            CommsDeliveryEventService eventService,
            SmtpCommsSender smtpSender,
            TwilioCommsSender twilioSender) {
        this.pools = pools;
        this.accessService = accessService;
        this.configService = configService;
        this.eventService = eventService;
        this.smtpSender = smtpSender;
        this.twilioSender = twilioSender;
    }

    @GetMapping("/district/communications")
    @NonStudentEndpoint("District communications provider configuration and anonymized delivery health")
    public ModelAndView index(
            @RequestParam(name = "channel", required = false) String channel,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "notice", required = false) String noticeCode,
            @RequestParam(name = "error", required = false) String errorCode,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        try {
            CommsPageModel page = buildPageModel(
                    request, tenant, ds, actor, channel, status,
                    noticeCode == null ? null : NOTICE_MESSAGES.get(noticeCode),
                    mapErrorNotice(errorCode), List.of());
            return new ModelAndView("outreach/communications", Map.of("page", page));
        } catch (CommsAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/district/communications/smtp")
    @NonStudentEndpoint("Save district SMTP email relay configuration")
    public ModelAndView saveSmtp(
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            @RequestParam(name = "host", required = false) String host,
            @RequestParam(name = "port", required = false) String portRaw,
            @RequestParam(name = "tlsMode", required = false) String tlsMode,
            @RequestParam(name = "username", required = false) String username,
            @RequestParam(name = "fromAddress", required = false) String fromAddress,
            @RequestParam(name = "fromName", required = false) String fromName,
            @RequestParam(name = "password", required = false) String password,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        try {
            Integer port = parsePort(portRaw);
            if (portRaw != null && !portRaw.isBlank() && port == null) {
                CommsPageModel page = buildPageModel(
                        request, tenant, ds, actor, null, null, null,
                        "SMTP settings could not be saved.",
                        List.of(Problem.of("port", "Enter a valid TCP port between 1 and 65535.")));
                return new ModelAndView("outreach/communications", Map.of("page", page), HttpStatus.UNPROCESSABLE_CONTENT);
            }
            ServiceResult<SmtpConfigView> result = configService.saveSmtpConfig(
                    ds, tenant.slug(), actor,
                    new SaveSmtpConfigCommand(enabled, host, port, tlsMode, username, fromAddress, fromName, password));
            if (!result.ok()) {
                CommsPageModel page = buildPageModel(
                        request, tenant, ds, actor, null, null, null,
                        "SMTP settings could not be saved.", result.problems());
                return new ModelAndView("outreach/communications", Map.of("page", page), HttpStatus.UNPROCESSABLE_CONTENT);
            }
            return redirect("/district/communications?notice=smtp_saved");
        } catch (CommsAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/district/communications/twilio")
    @NonStudentEndpoint("Save district Twilio SMS and voice configuration")
    public ModelAndView saveTwilio(
            @RequestParam(name = "enabled", defaultValue = "false") boolean enabled,
            @RequestParam(name = "accountSid", required = false) String accountSid,
            @RequestParam(name = "fromPhoneE164", required = false) String fromPhoneE164,
            @RequestParam(name = "webhookBaseUrl", required = false) String webhookBaseUrl,
            @RequestParam(name = "authToken", required = false) String authToken,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        try {
            ServiceResult<TwilioConfigView> result = configService.saveTwilioConfig(
                    ds, tenant.slug(), actor,
                    new SaveTwilioConfigCommand(enabled, accountSid, fromPhoneE164, webhookBaseUrl, authToken));
            if (!result.ok()) {
                CommsPageModel page = buildPageModel(
                        request, tenant, ds, actor, null, null, null,
                        "Twilio settings could not be saved.", result.problems());
                return new ModelAndView("outreach/communications", Map.of("page", page), HttpStatus.UNPROCESSABLE_CONTENT);
            }
            return redirect("/district/communications?notice=twilio_saved");
        } catch (CommsAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/district/communications/test-email")
    @NonStudentEndpoint("Dispatch verification test email via configured SMTP relay")
    public ModelAndView sendTestEmail(
            @RequestParam(name = "recipientEmail", required = false) String recipientEmail,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        try {
            TestDispatchResult result = smtpSender.sendTestEmail(
                    ds, tenant.slug(), tenant.displayName(), actor, recipientEmail);
            if (result.ok()) {
                return redirect("/district/communications?notice=test_email_ok");
            }
            CommsPageModel page = buildPageModel(
                    request, tenant, ds, actor, null, null, null, result.summary(), List.of());
            return new ModelAndView("outreach/communications", Map.of("page", page), HttpStatus.UNPROCESSABLE_CONTENT);
        } catch (CommsAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    @PostMapping("/district/communications/test-sms")
    @NonStudentEndpoint("Dispatch compliance-checked verification test SMS via configured Twilio provider")
    public ModelAndView sendTestSms(
            @RequestParam(name = "recipientPhone", required = false) String recipientPhone,
            HttpServletRequest request,
            HttpServletResponse response) {
        applySecurityHeaders(response);
        long actor = requireActor(request);
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        try {
            TestDispatchResult result = twilioSender.sendTestSms(
                    ds, tenant.slug(), tenant.displayName(), actor, recipientPhone);
            if (result.ok()) {
                return redirect("/district/communications?notice=test_sms_ok");
            }
            CommsPageModel page = buildPageModel(
                    request, tenant, ds, actor, null, null, null, result.summary(), List.of());
            return new ModelAndView("outreach/communications", Map.of("page", page), HttpStatus.UNPROCESSABLE_CONTENT);
        } catch (CommsAccessDeniedException denied) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied.getMessage());
        }
    }

    private CommsPageModel buildPageModel(
            HttpServletRequest request,
            TenantDescriptor tenant,
            DataSource ds,
            long actor,
            String channelFilter,
            String statusFilter,
            String successBanner,
            String errorBanner,
            List<Problem> problems) {
        accessService.requireViewAccess(ds, actor);
        boolean canManage = accessService.hasManageAccess(ds, actor);
        boolean canTestSend = accessService.hasTestSendAccess(ds, actor);

        SmtpConfigView smtp = configService.getSmtpConfigView(ds, actor);
        TwilioConfigView twilio = configService.getTwilioConfigView(ds, actor);
        CommsHealthSummary health = eventService.loadHealthSummary(ds, actor, channelFilter, statusFilter);

        String districtHost = resolveDistrictHost(request, tenant);
        String webhookOrigin = (twilio.webhookBaseUrl() != null && !twilio.webhookBaseUrl().isBlank())
                ? twilio.webhookBaseUrl()
                : "https://" + districtHost;
        String inboundWebhookUrl = webhookOrigin + "/webhooks/twilio/sms-inbound";
        String statusWebhookUrl = webhookOrigin + "/webhooks/twilio/status";

        List<EventRow> eventRows = health.recentEvents().stream()
                .map(CommsAdminController::toEventRow)
                .toList();

        Map<String, String> fieldProblems = new LinkedHashMap<>();
        for (Problem p : problems) {
            fieldProblems.putIfAbsent(p.field(), p.message());
        }

        String smtpStatusLabel = smtp.isLiveReady()
                ? (smtp.enabled() ? "Enabled" : "Environment relay")
                : (CommsProviderModels.TEST_FAILED.equals(smtp.lastTestStatus()) ? "Relay error" : "Preview only");
        String twilioStatusLabel = twilio.isLiveReady()
                ? (twilio.enabled() ? "Enabled" : "Environment relay")
                : (CommsProviderModels.TEST_FAILED.equals(twilio.lastTestStatus()) ? "Provider error" : "Preview only");

        return new CommsPageModel(
                tenant.displayName(),
                PrivacyBlurFilter.isBlurred(request),
                "/district/communications",
                districtHost,
                inboundWebhookUrl,
                statusWebhookUrl,
                canManage,
                canTestSend,
                smtpStatusLabel,
                twilioStatusLabel,
                !smtp.isLiveReady() && !twilio.isLiveReady(),
                successBanner,
                errorBanner,
                fieldProblems,
                smtp.enabled(),
                smtp.host(),
                smtp.port() == null ? "587" : Integer.toString(smtp.port()),
                smtp.tlsMode() == null ? CommsProviderModels.TLS_STARTTLS : smtp.tlsMode(),
                smtp.username(),
                smtp.fromAddress(),
                smtp.fromName(),
                smtp.hasPassword(),
                smtp.isLiveReady(),
                smtp.lastTestStatus(),
                smtp.lastTestMessage(),
                formatUtc(smtp.lastTestedAt()),
                twilio.enabled(),
                twilio.accountSid(),
                twilio.fromPhoneE164(),
                twilio.webhookBaseUrl(),
                twilio.hasAuthToken(),
                twilio.isLiveReady(),
                twilio.lastTestStatus(),
                twilio.lastTestMessage(),
                formatUtc(twilio.lastTestedAt()),
                Long.toString(health.emailsDelivered7d()),
                health.emailsDelivered7d() > 0,
                Long.toString(health.smsVoiceDelivered7d()),
                health.smsVoiceDelivered7d() > 0,
                Long.toString(health.failedOrBounced7d()),
                health.failedOrBounced7d() > 0,
                Long.toString(health.suppressed7d()),
                health.suppressed7d() > 0,
                channelFilter == null ? "" : channelFilter.trim().toLowerCase(Locale.ROOT),
                statusFilter == null ? "" : statusFilter.trim().toLowerCase(Locale.ROOT),
                eventRows);
    }

    private static EventRow toEventRow(CommsDeliveryEventView ev) {
        String channelLabel;
        String channelIcon;
        switch (ev.channel()) {
            case CommsProviderModels.CHANNEL_EMAIL_OTP -> {
                channelLabel = "Email OTP";
                channelIcon = "mail";
            }
            case CommsProviderModels.CHANNEL_EMAIL_OUTREACH -> {
                channelLabel = "Email outreach";
                channelIcon = "mail";
            }
            case CommsProviderModels.CHANNEL_EMAIL_REPORT -> {
                channelLabel = "Email report";
                channelIcon = "mail";
            }
            case CommsProviderModels.CHANNEL_SMS -> {
                channelLabel = "SMS";
                channelIcon = "forum";
            }
            case CommsProviderModels.CHANNEL_VOICE -> {
                channelLabel = "Voice";
                channelIcon = "record_voice_over";
            }
            default -> {
                channelLabel = "Test";
                channelIcon = "send";
            }
        }

        String providerLabel = switch (ev.providerType()) {
            case CommsProviderModels.EVENT_PROVIDER_SMTP, CommsProviderModels.EVENT_PROVIDER_ENV_SMTP -> "SMTP";
            case CommsProviderModels.EVENT_PROVIDER_TWILIO, CommsProviderModels.EVENT_PROVIDER_ENV_TWILIO -> "Twilio";
            default -> "Preview";
        };

        String statusLabel;
        String statusChipClass;
        String statusIcon;
        switch (ev.status()) {
            case CommsProviderModels.STATUS_SENT -> {
                statusLabel = "Sent";
                statusChipClass = "b3c-chip b3c-chip--ok";
                statusIcon = "check";
            }
            case CommsProviderModels.STATUS_DELIVERED -> {
                statusLabel = "Delivered";
                statusChipClass = "b3c-chip b3c-chip--ok";
                statusIcon = "check";
            }
            case CommsProviderModels.STATUS_BOUNCED -> {
                statusLabel = "Bounced";
                statusChipClass = "b3c-chip b3c-chip--alert";
                statusIcon = "error";
            }
            case CommsProviderModels.STATUS_SUPPRESSED_OPT_OUT -> {
                statusLabel = "Opt-Out";
                statusChipClass = "b3c-chip b3c-chip--warn";
                statusIcon = "block";
            }
            case CommsProviderModels.STATUS_SUPPRESSED_QUIET_HOURS -> {
                statusLabel = "Quiet Hours";
                statusChipClass = "b3c-chip b3c-chip--info";
                statusIcon = "bedtime";
            }
            case CommsProviderModels.STATUS_INBOUND_STOP -> {
                statusLabel = "Inbound STOP";
                statusChipClass = "b3c-chip b3c-chip--warn";
                statusIcon = "stop";
            }
            case CommsProviderModels.STATUS_INBOUND_START -> {
                statusLabel = "Inbound START";
                statusChipClass = "b3c-chip b3c-chip--ok";
                statusIcon = "check";
            }
            case CommsProviderModels.STATUS_INBOUND_HELP -> {
                statusLabel = "Inbound HELP";
                statusChipClass = "b3c-chip b3c-chip--info";
                statusIcon = "info";
            }
            default -> {
                statusLabel = "Failed";
                statusChipClass = "b3c-chip b3c-chip--alert";
                statusIcon = "error";
            }
        }

        String httpOrDash = ev.httpStatus() == null ? "—" : Integer.toString(ev.httpStatus());
        String summary = (ev.errorSummary() != null && !ev.errorSummary().isBlank())
                ? ev.errorSummary()
                : (ev.errorCode() != null && !ev.errorCode().isBlank() ? ev.errorCode() : "Accepted");

        return new EventRow(
                channelLabel,
                channelIcon,
                providerLabel,
                statusLabel,
                statusChipClass,
                statusIcon,
                ev.recipientHashPrefix(),
                httpOrDash,
                summary,
                formatUtc(ev.createdAt()));
    }

    private static String resolveDistrictHost(HttpServletRequest request, TenantDescriptor tenant) {
        if (tenant.hostnames() != null && !tenant.hostnames().isEmpty()) {
            return tenant.hostnames().iterator().next();
        }
        String serverName = request.getServerName();
        return (serverName == null || serverName.isBlank()) ? "district.local" : serverName;
    }

    private static String formatUtc(Instant instant) {
        return instant == null ? "" : UTC_FMT.format(instant);
    }

    private static Integer parsePort(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String mapErrorNotice(String errorCode) {
        if (errorCode == null || errorCode.isBlank()) {
            return null;
        }
        return "The requested communications action could not be completed.";
    }

    private static long requireActor(HttpServletRequest request) {
        if (request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id && id.longValue() > 0) {
            return id.longValue();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
    }

    private static void applySecurityHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader(HttpHeaders.VARY, "Cookie");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private static ModelAndView redirect(String path) {
        RedirectView view = new RedirectView(URI.create(path).toString(), true, false, false);
        view.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(view);
    }

    /** Pre-formatted JTE view model for {@code outreach/communications.jte} (zero raw secrets or raw dates). */
    public record CommsPageModel(
            String districtName,
            boolean privacyBlurred,
            String currentPath,
            String districtHost,
            String inboundWebhookUrl,
            String statusWebhookUrl,
            boolean canManage,
            boolean canTestSend,
            String smtpStatusLabel,
            String twilioStatusLabel,
            boolean previewOnlyMode,
            String successBanner,
            String errorBanner,
            Map<String, String> fieldProblems,
            boolean smtpEnabled,
            String smtpHost,
            String smtpPort,
            String smtpTlsMode,
            String smtpUsername,
            String smtpFromAddress,
            String smtpFromName,
            boolean smtpHasPassword,
            boolean smtpLiveReady,
            String smtpLastTestStatus,
            String smtpLastTestMessage,
            String smtpLastTestedUtc,
            boolean twilioEnabled,
            String twilioAccountSid,
            String twilioFromPhoneE164,
            String twilioWebhookBaseUrl,
            boolean twilioHasAuthToken,
            boolean twilioLiveReady,
            String twilioLastTestStatus,
            String twilioLastTestMessage,
            String twilioLastTestedUtc,
            String emailsDelivered7d,
            boolean emailsDeliveredPositive,
            String smsVoiceDelivered7d,
            boolean smsVoiceDeliveredPositive,
            String failedOrBounced7d,
            boolean failedOrBouncedPositive,
            String suppressed7d,
            boolean suppressedPositive,
            String filterChannel,
            String filterStatus,
            List<EventRow> events) {}

    /** Pre-formatted anonymized delivery event row (12-char SHA-256 prefix only; zero PII). */
    public record EventRow(
            String channelLabel,
            String channelIcon,
            String providerLabel,
            String statusLabel,
            String statusChipClass,
            String statusIcon,
            String recipientHashPrefix,
            String httpStatusOrDash,
            String errorSummaryOrAccepted,
            String occurredAtUtc) {}
}
