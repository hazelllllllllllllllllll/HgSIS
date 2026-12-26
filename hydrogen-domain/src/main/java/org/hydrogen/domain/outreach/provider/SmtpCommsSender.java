package org.hydrogen.domain.outreach.provider;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.auth.OtpDelivery;
import org.hydrogen.domain.outreach.EmailOutreachSender;
import org.hydrogen.domain.outreach.OutreachDestinationNormalizer;
import org.hydrogen.domain.outreach.OutreachSendRequest;
import org.hydrogen.domain.outreach.OutreachSendResult;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsDeliveryEventCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.SmtpRuntimeConfig;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TestDispatchResult;
import org.hydrogen.domain.outreach.provider.SmtpWireClient.SmtpMessage;
import org.hydrogen.domain.outreach.provider.SmtpWireClient.SmtpSendOutcome;
import org.hydrogen.domain.reports.CountOnlyReportEmail;
import org.hydrogen.domain.reports.ReportEmailSender;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Production SMTP sender backing {@link EmailOutreachSender}, {@link ReportEmailSender},
 * {@link OtpDelivery} (via {@link #asOtpDelivery()}), and admin test emails.
 *
 * <p>Every dispatch appends an anonymized event to {@code dbo.comms_delivery_events} storing ONLY
 * the SHA-256 hash of the destination address — never plaintext email addresses, OTP codes, or
 * passwords. Note: {@code asOtpDelivery()} is wired in {@code hydrogen-app} under
 * {@code @ConditionalOnMissingBean(OtpDelivery.class)} so {@code ConformanceOtpStore} always wins
 * under the {@code conformance} profile.
 */
public class SmtpCommsSender implements EmailOutreachSender, ReportEmailSender {

    private static final Logger log = LoggerFactory.getLogger(SmtpCommsSender.class);

    private final CommsAccessService accessService;
    private final CommsProviderConfigService configService;
    private final CommsDeliveryEventService eventService;
    private final SmtpWireClient wireClient;
    private final ObjectProvider<TenantPoolManager> poolsProvider;
    private final ObjectProvider<TenantRegistry> registryProvider;

    public SmtpCommsSender(
            CommsAccessService accessService,
            CommsProviderConfigService configService,
            CommsDeliveryEventService eventService,
            SmtpWireClient wireClient,
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<TenantRegistry> registryProvider) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.configService = Objects.requireNonNull(configService, "configService");
        this.eventService = Objects.requireNonNull(eventService, "eventService");
        this.wireClient = Objects.requireNonNull(wireClient, "wireClient");
        this.poolsProvider = poolsProvider;
        this.registryProvider = registryProvider;
    }

    /** Returns an {@link OtpDelivery} view backed by {@link #sendOtp(String, String, String)}. */
    public OtpDelivery asOtpDelivery() {
        return this::sendOtp;
    }

    @Override
    public boolean delivers() {
        Optional<TenantDescriptor> tenantOpt = TenantContext.current();
        if (tenantOpt.isPresent()) {
            TenantPoolManager pools = poolsProvider == null ? null : poolsProvider.getIfAvailable();
            if (pools != null) {
                TenantDescriptor tenant = tenantOpt.get();
                try {
                    return configService.resolveEffectiveSmtpConfig(pools.primaryFor(tenant), tenant.slug()).isPresent();
                } catch (EnvelopeCryptoException ex) {
                    log.warn("SMTP provider secret for district '{}' could not be decrypted; treating email delivery as unavailable",
                            tenant.slug(), ex);
                    return configService.hasEnvSmtpFallback();
                }
            }
        }
        return configService.hasEnvSmtpFallback();
    }

    @Override
    public OutreachSendResult sendEmail(OutreachSendRequest request) {
        Objects.requireNonNull(request, "request");
        ResolvedTenant resolved = resolveCurrentTenant(null);
        return sendEmail(resolved.ds(), resolved.slug(), request);
    }

    /** Direct overload for unit/integration tests supplying a district {@link DataSource} explicitly. */
    public OutreachSendResult sendEmail(DataSource ds, String districtSlug, OutreachSendRequest request) {
        Objects.requireNonNull(request, "request");
        Optional<SmtpRuntimeConfig> cfgOpt = configService.resolveEffectiveSmtpConfig(ds, districtSlug);
        if (cfgOpt.isEmpty()) {
            recordIfPossible(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    CommsProviderModels.STATUS_FAILED,
                    null,
                    request.destination(),
                    null,
                    "email_provider_unavailable",
                    "SMTP relay is not enabled for this district."));
            return OutreachSendResult.permanentFailure("email_provider_unavailable");
        }
        SmtpRuntimeConfig cfg = cfgOpt.get();
        String subject = (request.subject() == null || request.subject().isBlank())
                ? "District notification"
                : request.subject();
        SmtpSendOutcome outcome = dispatchSafely(cfg, new SmtpMessage(
                cfg.fromAddress(), cfg.fromName(), request.destination(), subject, request.body()));
        recordIfPossible(ds, new CommsDeliveryEventCommand(
                CommsProviderModels.CHANNEL_EMAIL_OUTREACH,
                cfg.providerSource(),
                outcome.ok() ? CommsProviderModels.STATUS_SENT : CommsProviderModels.STATUS_FAILED,
                outcome.messageId(),
                request.destination(),
                outcome.smtpCode() > 0 ? outcome.smtpCode() : null,
                outcome.errorCode(),
                outcome.errorSummary()));
        if (outcome.ok()) {
            return OutreachSendResult.success(outcome.messageId());
        }
        return outcome.retryable()
                ? OutreachSendResult.retryableFailure(outcome.errorCode())
                : OutreachSendResult.permanentFailure(outcome.errorCode());
    }

    @Override
    public void send(CountOnlyReportEmail email) {
        Objects.requireNonNull(email, "email");
        ResolvedTenant resolved = resolveCurrentTenant(email.districtSlug());
        sendReportEmail(resolved.ds(), resolved.displayName(), email);
    }

    /** Direct overload for sending a count-only scheduled report summary email. */
    public SmtpSendOutcome sendReportEmail(DataSource ds, CountOnlyReportEmail email) {
        Objects.requireNonNull(email, "email");
        return sendReportEmail(ds, resolveReportDistrictLabel(ds, email.districtSlug(), null), email);
    }

    /**
     * Direct overload for sending a count-only scheduled report summary email with an explicit
     * district display name included in the RFC 5322 subject and body, RFC 3834 loop-prevention
     * headers, and structured retryable vs. permanent error tracking in {@code dbo.comms_delivery_events}.
     */
    public SmtpSendOutcome sendReportEmail(
            DataSource ds, String districtDisplayName, CountOnlyReportEmail email) {
        Objects.requireNonNull(email, "email");
        Optional<SmtpRuntimeConfig> cfgOpt = configService.resolveEffectiveSmtpConfig(ds, email.districtSlug());
        if (cfgOpt.isEmpty()) {
            recordIfPossible(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_EMAIL_REPORT,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    CommsProviderModels.STATUS_FAILED,
                    null,
                    email.recipientEmail(),
                    null,
                    "email_provider_unavailable",
                    "SMTP relay is not enabled for scheduled report delivery [permanent]."));
            throw new IllegalStateException("SMTP relay is not configured for district " + email.districtSlug());
        }
        SmtpRuntimeConfig cfg = cfgOpt.get();
        String label = resolveReportDistrictLabel(ds, email.districtSlug(), districtDisplayName);
        String subject = label + " - Scheduled report summary: " + email.reportTitle();
        String body = formatCountOnlyReportBody(label, email);
        SmtpSendOutcome outcome = dispatchSafely(cfg, SmtpMessage.automatedReport(
                cfg.fromAddress(), cfg.fromName(), email.recipientEmail(), subject, body));
        String errorSummary = outcome.ok()
                ? outcome.errorSummary()
                : formatFailureSummary(outcome);
        recordIfPossible(ds, new CommsDeliveryEventCommand(
                CommsProviderModels.CHANNEL_EMAIL_REPORT,
                cfg.providerSource(),
                outcome.ok() ? CommsProviderModels.STATUS_SENT : CommsProviderModels.STATUS_FAILED,
                outcome.messageId(),
                email.recipientEmail(),
                outcome.smtpCode() > 0 ? outcome.smtpCode() : null,
                outcome.errorCode(),
                errorSummary));
        if (!outcome.ok()) {
            log.warn(
                    "Scheduled report SMTP dispatch failed: district={} scheduleId={} reportId={} errorCode={} retryable={}",
                    email.districtSlug(),
                    email.scheduleId(),
                    email.reportId(),
                    outcome.errorCode(),
                    outcome.retryable());
            throw new IllegalStateException(
                    "Scheduled report SMTP dispatch failed ("
                            + (outcome.retryable() ? "retryable" : "permanent")
                            + "): " + outcome.errorCode());
        }
        return outcome;
    }

    /** Sends an email sign-in OTP code (zero PII or OTP codes logged). */
    public void sendOtp(String districtSlug, String email, String code) {
        ResolvedTenant resolved = resolveCurrentTenant(districtSlug);
        sendOtp(resolved.ds(), resolved.slug(), resolved.displayName(), email, code);
    }

    /** Direct overload for OTP email dispatch tests. */
    public SmtpSendOutcome sendOtp(
            DataSource ds, String districtSlug, String districtDisplayName, String email, String code) {
        Optional<SmtpRuntimeConfig> cfgOpt = configService.resolveEffectiveSmtpConfig(ds, districtSlug);
        if (cfgOpt.isEmpty()) {
            log.warn("SMTP relay not enabled for district {}; email sign-in code was not sent", districtSlug);
            recordIfPossible(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_EMAIL_OTP,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    CommsProviderModels.STATUS_FAILED,
                    null,
                    email,
                    null,
                    "email_provider_unavailable",
                    "SMTP relay is not enabled for sign-in code delivery."));
            return SmtpSendOutcome.failure(0, "email_provider_unavailable", "SMTP relay not configured", false);
        }
        SmtpRuntimeConfig cfg = cfgOpt.get();
        String label = (districtDisplayName == null || districtDisplayName.isBlank())
                ? "District Portal"
                : districtDisplayName.trim();
        String subject = label + " sign-in verification code";
        String body = "Your " + label + " sign-in code is " + code + ".\n\n"
                + "This code expires in 10 minutes. If you did not request a sign-in code, you may ignore this message.";
        SmtpSendOutcome outcome = dispatchSafely(cfg, new SmtpMessage(
                cfg.fromAddress(), cfg.fromName(), email, subject, body));
        recordIfPossible(ds, new CommsDeliveryEventCommand(
                CommsProviderModels.CHANNEL_EMAIL_OTP,
                cfg.providerSource(),
                outcome.ok() ? CommsProviderModels.STATUS_SENT : CommsProviderModels.STATUS_FAILED,
                outcome.messageId(),
                email,
                outcome.smtpCode() > 0 ? outcome.smtpCode() : null,
                outcome.errorCode(),
                outcome.errorSummary()));
        if (!outcome.ok()) {
            log.warn("SMTP OTP dispatch failed for district {} with code {}", districtSlug, outcome.errorCode());
        }
        return outcome;
    }

    /** Sends a verification test email from the communications admin console. */
    public TestDispatchResult sendTestEmail(
            DataSource ds, String districtSlug, String districtDisplayName, long actorUserId, String recipientEmail) {
        Objects.requireNonNull(ds, "ds");
        accessService.requireTestSendAccess(ds, actorUserId);

        Optional<String> normalizedOpt = OutreachDestinationNormalizer.normalizeEmail(recipientEmail);
        if (normalizedOpt.isEmpty()) {
            return new TestDispatchResult(false, null, CommsProviderModels.STATUS_FAILED,
                    "Enter a valid test recipient email address.");
        }
        String toEmail = normalizedOpt.get();

        Optional<SmtpRuntimeConfig> cfgOpt = configService.resolveEffectiveSmtpConfig(ds, districtSlug);
        if (cfgOpt.isEmpty()) {
            String msg = "Enable and save SMTP relay settings before sending a test email.";
            eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_TEST,
                    CommsProviderModels.EVENT_PROVIDER_NONE,
                    CommsProviderModels.STATUS_FAILED,
                    null,
                    toEmail,
                    null,
                    "email_provider_unavailable",
                    msg));
            configService.recordTestOutcome(ds, actorUserId, CommsProviderModels.PROVIDER_SMTP, false, msg);
            return new TestDispatchResult(false, null, CommsProviderModels.STATUS_FAILED, msg);
        }

        SmtpRuntimeConfig cfg = cfgOpt.get();
        String label = (districtDisplayName == null || districtDisplayName.isBlank())
                ? "District Portal"
                : districtDisplayName.trim();
        SmtpSendOutcome outcome = dispatchSafely(cfg, new SmtpMessage(
                cfg.fromAddress(),
                cfg.fromName(),
                toEmail,
                label + " SMTP relay verification",
                "This test message confirms that " + label + " can deliver mail via the configured SMTP relay."));

        String summary = outcome.ok()
                ? "Test email accepted by relay (SMTP " + outcome.smtpCode() + ")."
                : outcome.errorSummary();

        eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                CommsProviderModels.CHANNEL_TEST,
                cfg.providerSource(),
                outcome.ok() ? CommsProviderModels.STATUS_SENT : CommsProviderModels.STATUS_FAILED,
                outcome.messageId(),
                toEmail,
                outcome.smtpCode() > 0 ? outcome.smtpCode() : null,
                outcome.errorCode(),
                summary));
        configService.recordTestOutcome(ds, actorUserId, CommsProviderModels.PROVIDER_SMTP, outcome.ok(), summary);

        return new TestDispatchResult(
                outcome.ok(),
                outcome.messageId(),
                outcome.ok() ? CommsProviderModels.STATUS_SENT : CommsProviderModels.STATUS_FAILED,
                summary);
    }

    private SmtpSendOutcome dispatchSafely(SmtpRuntimeConfig cfg, SmtpMessage msg) {
        try {
            return wireClient.send(cfg, msg);
        } catch (IllegalArgumentException invalidHeader) {
            return SmtpSendOutcome.failure(
                    0, "header_injection_rejected", "Email header contained forbidden control characters", false);
        }
    }

    private void recordIfPossible(DataSource ds, CommsDeliveryEventCommand cmd) {
        if (ds != null) {
            try {
                eventService.recordEvent(ds, cmd);
            } catch (RuntimeException ex) {
                log.warn("Unable to append comms delivery event (channel={} status={})", cmd.channel(), cmd.status(), ex);
            }
        }
    }

    private ResolvedTenant resolveCurrentTenant(String explicitSlug) {
        Optional<TenantDescriptor> bound = TenantContext.current();
        TenantPoolManager pools = poolsProvider == null ? null : poolsProvider.getIfAvailable();
        if (bound.isPresent()) {
            TenantDescriptor t = bound.get();
            if (explicitSlug == null || explicitSlug.isBlank() || t.slug().equalsIgnoreCase(explicitSlug)) {
                return new ResolvedTenant(t.slug(), t.displayName(), pools == null ? null : pools.primaryFor(t));
            }
        }
        if (explicitSlug != null && !explicitSlug.isBlank()) {
            TenantRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry != null) {
                Optional<TenantDescriptor> found = registry.findBySlug(explicitSlug);
                if (found.isPresent()) {
                    TenantDescriptor t = found.get();
                    return new ResolvedTenant(t.slug(), t.displayName(), pools == null ? null : pools.primaryFor(t));
                }
            }
            return new ResolvedTenant(explicitSlug, explicitSlug, null);
        }
        return new ResolvedTenant(null, null, null);
    }

    private String resolveReportDistrictLabel(DataSource ds, String districtSlug, String explicitDisplayName) {
        if (explicitDisplayName != null && !explicitDisplayName.isBlank()) {
            return explicitDisplayName.trim();
        }
        Optional<TenantDescriptor> bound = TenantContext.current();
        if (bound.isPresent()
                && (districtSlug == null || districtSlug.isBlank()
                        || bound.get().slug().equalsIgnoreCase(districtSlug))
                && bound.get().displayName() != null
                && !bound.get().displayName().isBlank()) {
            return bound.get().displayName().trim();
        }
        if (districtSlug != null && !districtSlug.isBlank()) {
            TenantRegistry registry = registryProvider == null ? null : registryProvider.getIfAvailable();
            if (registry != null) {
                Optional<String> fromRegistry = registry.findBySlug(districtSlug)
                        .map(TenantDescriptor::displayName)
                        .filter(name -> name != null && !name.isBlank());
                if (fromRegistry.isPresent()) {
                    return fromRegistry.get().trim();
                }
            }
            if (ds != null) {
                try {
                    Optional<String> fromDb = JdbcClient.create(ds)
                            .sql("SELECT TOP (1) name FROM dbo.districts WHERE slug = ?")
                            .param(districtSlug)
                            .query(String.class)
                            .optional();
                    if (fromDb.isPresent() && !fromDb.get().isBlank()) {
                        return fromDb.get().trim();
                    }
                } catch (RuntimeException ignored) {
                    // Fall back to district slug if lookup is unavailable
                }
            }
            return districtSlug.trim();
        }
        return "District Portal";
    }

    private static String formatFailureSummary(SmtpSendOutcome outcome) {
        String base = (outcome.errorSummary() == null || outcome.errorSummary().isBlank())
                ? "SMTP dispatch failed"
                : outcome.errorSummary().trim();
        String classification = outcome.retryable() ? "[retryable]" : "[permanent]";
        return base.contains(classification) ? base : (base + " " + classification);
    }

    private static String formatCountOnlyReportBody(String districtDisplayName, CountOnlyReportEmail email) {
        StringBuilder sb = new StringBuilder();
        if (districtDisplayName != null && !districtDisplayName.isBlank()) {
            sb.append(districtDisplayName.trim()).append('\n');
        }
        sb.append(email.reportTitle()).append('\n');
        sb.append("Generated (UTC): ").append(email.generatedAt()).append("\n\n");
        for (CountOnlyReportEmail.BlockSummary block : email.blockSummaries()) {
            sb.append(block.blockTitle()).append('\n');
            if (!block.columns().isEmpty()) {
                sb.append(String.join(" | ", block.columns())).append('\n');
            }
            for (Map<String, Object> row : block.rows()) {
                StringJoiner line = new StringJoiner(" | ");
                for (String col : block.columns()) {
                    Object val = row.get(col);
                    line.add(val == null ? "" : val.toString());
                }
                sb.append(line).append('\n');
            }
            if (block.truncated()) {
                sb.append("(Additional summary rows omitted from email digest.)\n");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private record ResolvedTenant(String slug, String displayName, DataSource ds) {}
}
