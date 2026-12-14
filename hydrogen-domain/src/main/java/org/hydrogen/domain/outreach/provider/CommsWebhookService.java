package org.hydrogen.domain.outreach.provider;

import java.sql.Types;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsDeliveryEventCommand;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.InboundSmsOutcome;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.StatusCallbackOutcome;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.TwilioRuntimeConfig;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Handles signed Twilio inbound SMS ({@code STOP} / {@code START} / {@code HELP}) and delivery status
 * callback webhooks.
 *
 * <p>Security invariant: EVERY request MUST pass constant-time HMAC-SHA1 verification of
 * {@code X-Twilio-Signature} against the district's decrypted Twilio Auth Token BEFORE any database
 * write occurs. Missing, disabled, or invalid signatures fail closed with zero DB side effects.
 */
public class CommsWebhookService {

    private static final Set<String> STOP_KEYWORDS =
            Set.of("STOP", "STOPALL", "UNSUBSCRIBE", "CANCEL", "END", "QUIT");
    private static final Set<String> START_KEYWORDS =
            Set.of("START", "YES", "UNSTOP");
    private static final Set<String> HELP_KEYWORDS =
            Set.of("HELP", "INFO");

    private final CommsProviderConfigService configService;
    private final CommsDeliveryEventService eventService;
    private final ContactOptOutService optOutService;
    private final TwilioWebhookSignatureVerifier signatureVerifier;

    public CommsWebhookService(
            CommsProviderConfigService configService,
            CommsDeliveryEventService eventService,
            ContactOptOutService optOutService,
            TwilioWebhookSignatureVerifier signatureVerifier) {
        this.configService = Objects.requireNonNull(configService, "configService");
        this.eventService = Objects.requireNonNull(eventService, "eventService");
        this.optOutService = Objects.requireNonNull(optOutService, "optOutService");
        this.signatureVerifier = Objects.requireNonNull(signatureVerifier, "signatureVerifier");
    }

    /**
     * Verifies {@code X-Twilio-Signature} fail-closed, processes CTIA keywords ({@code STOP}/{@code START}/{@code HELP})
     * via {@link ContactOptOutService#processInboundSmsKeyword(DataSource, String, String)}, appends an
     * anonymized event to {@code dbo.comms_delivery_events}, and returns XML-escaped TwiML.
     */
    public InboundSmsOutcome handleInboundSms(
            DataSource ds,
            String districtSlug,
            String districtDisplayName,
            String requestPath,
            String requestOrigin,
            String queryString,
            Map<String, String> formParams,
            String signatureHeader) {
        Objects.requireNonNull(ds, "ds");
        Optional<TwilioRuntimeConfig> cfgOpt = configService.resolveEffectiveTwilioConfig(ds, districtSlug);
        if (cfgOpt.isEmpty()) {
            return InboundSmsOutcome.rejected();
        }
        TwilioRuntimeConfig cfg = cfgOpt.get();
        String expectedUrl = buildVerificationUrl(cfg.webhookBaseUrl(), requestOrigin, requestPath, queryString);
        if (!signatureVerifier.verify(expectedUrl, formParams, signatureHeader, cfg.authToken())) {
            return InboundSmsOutcome.rejected();
        }

        String from = param(formParams, "From");
        String body = param(formParams, "Body");
        String messageSid = param(formParams, "MessageSid");
        String keyword = extractKeyword(body);
        String label = (districtDisplayName == null || districtDisplayName.isBlank())
                ? "District"
                : districtDisplayName.trim();

        if (STOP_KEYWORDS.contains(keyword)) {
            optOutService.processInboundSmsKeyword(ds, from, keyword);
            eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_SMS,
                    cfg.providerSource(),
                    CommsProviderModels.STATUS_INBOUND_STOP,
                    messageSid,
                    from,
                    200,
                    null,
                    "Inbound CTIA STOP keyword processed."));
            String twiml = twimlMessage(
                    "You have been unsubscribed from " + label
                            + " SMS alerts. Reply START to resubscribe or HELP for help.");
            return new InboundSmsOutcome(true, "stop", twiml);
        }

        if (START_KEYWORDS.contains(keyword)) {
            optOutService.processInboundSmsKeyword(ds, from, keyword);
            eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_SMS,
                    cfg.providerSource(),
                    CommsProviderModels.STATUS_INBOUND_START,
                    messageSid,
                    from,
                    200,
                    null,
                    "Inbound CTIA START keyword processed."));
            String twiml = twimlMessage(
                    "You have been resubscribed to " + label
                            + " SMS alerts. Reply STOP at any time to opt out.");
            return new InboundSmsOutcome(true, "start", twiml);
        }

        if (HELP_KEYWORDS.contains(keyword)) {
            eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_SMS,
                    cfg.providerSource(),
                    CommsProviderModels.STATUS_INBOUND_HELP,
                    messageSid,
                    from,
                    200,
                    null,
                    "Inbound CTIA HELP keyword processed."));
            String twiml = twimlMessage(
                    label + " family alerts: Reply STOP to opt out or START to resubscribe. "
                            + "Contact your student's school front desk for assistance.");
            return new InboundSmsOutcome(true, "help", twiml);
        }

        return new InboundSmsOutcome(true, "ignored", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Response/>");
    }

    /**
     * Verifies {@code X-Twilio-Signature} fail-closed, reconciles {@code dbo.outreach_deliveries} by
     * {@code provider_message_id}, and appends an anonymized status event to {@code dbo.comms_delivery_events}.
     */
    public StatusCallbackOutcome handleStatusCallback(
            DataSource ds,
            String districtSlug,
            String requestPath,
            String requestOrigin,
            String queryString,
            Map<String, String> formParams,
            String signatureHeader) {
        Objects.requireNonNull(ds, "ds");
        Optional<TwilioRuntimeConfig> cfgOpt = configService.resolveEffectiveTwilioConfig(ds, districtSlug);
        if (cfgOpt.isEmpty()) {
            return StatusCallbackOutcome.rejected();
        }
        TwilioRuntimeConfig cfg = cfgOpt.get();
        String expectedUrl = buildVerificationUrl(cfg.webhookBaseUrl(), requestOrigin, requestPath, queryString);
        if (!signatureVerifier.verify(expectedUrl, formParams, signatureHeader, cfg.authToken())) {
            return StatusCallbackOutcome.rejected();
        }

        String messageSid = param(formParams, "MessageSid");
        String callSid = param(formParams, "CallSid");
        boolean isVoice = (messageSid == null || messageSid.isBlank()) && (callSid != null && !callSid.isBlank());
        String externalId = isVoice ? callSid : messageSid;

        String rawStatus = isVoice ? param(formParams, "CallStatus") : param(formParams, "MessageStatus");
        if (rawStatus == null || rawStatus.isBlank()) {
            rawStatus = param(formParams, "SmsStatus");
        }
        String normStatus = rawStatus == null ? "" : rawStatus.trim().toLowerCase(Locale.ROOT);
        String answeredBy = param(formParams, "AnsweredBy");
        String to = param(formParams, "To");
        String errorCode = param(formParams, "ErrorCode");

        String eventStatus = mapEventStatus(normStatus);
        String deliveryStatus = mapDeliveryStatus(normStatus, isVoice, answeredBy);

        boolean matched = false;
        if (externalId != null && !externalId.isBlank() && deliveryStatus != null) {
            int updated = JdbcClient.create(ds)
                    .sql("""
                            UPDATE dbo.outreach_deliveries
                            SET status = ?,
                                error_code = COALESCE(?, error_code),
                                updated_at = SYSUTCDATETIME()
                            WHERE provider_message_id = ?
                            """)
                    .params(
                            deliveryStatus,
                            errorCode == null || errorCode.isBlank()
                                    ? new SqlParameterValue(Types.NVARCHAR, null)
                                    : errorCode.trim(),
                            externalId.trim())
                    .update();
            matched = updated > 0;
        }

        eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                isVoice ? CommsProviderModels.CHANNEL_VOICE : CommsProviderModels.CHANNEL_SMS,
                cfg.providerSource(),
                eventStatus,
                externalId,
                to,
                200,
                errorCode,
                "Twilio status callback: " + (normStatus.isEmpty() ? "unknown" : normStatus)));

        return new StatusCallbackOutcome(true, matched, eventStatus);
    }

    /** Computes the exact public URL Twilio signed against. */
    public static String buildVerificationUrl(
            String configuredWebhookBaseUrl, String requestOrigin, String requestPath, String queryString) {
        String base;
        if (configuredWebhookBaseUrl != null && !configuredWebhookBaseUrl.isBlank()) {
            base = configuredWebhookBaseUrl.trim().replaceAll("/+$", "");
        } else {
            base = requestOrigin == null ? "" : requestOrigin.trim().replaceAll("/+$", "");
        }
        String path = (requestPath == null || requestPath.isBlank()) ? "/" : requestPath;
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (queryString != null && !queryString.isBlank()) {
            return base + path + "?" + queryString;
        }
        return base + path;
    }

    private static String mapEventStatus(String twilioStatus) {
        return switch (twilioStatus) {
            case "delivered", "completed", "read" -> CommsProviderModels.STATUS_DELIVERED;
            case "undelivered", "failed", "canceled", "busy", "no-answer" -> CommsProviderModels.STATUS_FAILED;
            default -> CommsProviderModels.STATUS_SENT;
        };
    }

    private static String mapDeliveryStatus(String twilioStatus, boolean isVoice, String answeredBy) {
        return switch (twilioStatus) {
            case "delivered", "read" -> "delivered";
            case "completed" -> {
                if (!isVoice) {
                    yield "delivered";
                }
                if (answeredBy != null && answeredBy.trim().toLowerCase(Locale.ROOT).startsWith("machine")) {
                    yield "voicemail";
                }
                yield "answered";
            }
            case "in-progress" -> isVoice ? "answered" : "sent";
            case "sent", "queued", "sending", "ringing", "accepted" -> "sent";
            case "undelivered", "failed", "canceled", "busy", "no-answer" -> "failed";
            default -> null;
        };
    }

    private static String extractKeyword(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return "";
        }
        String trimmed = rawBody.trim().toUpperCase(Locale.ROOT);
        int space = trimmed.indexOf(' ');
        String first = space > 0 ? trimmed.substring(0, space) : trimmed;
        return first.replaceAll("[^A-Z]", "");
    }

    private static String param(Map<String, String> params, String key) {
        if (params == null) {
            return null;
        }
        String value = params.get(key);
        return value == null ? null : value.trim();
    }

    private static String twimlMessage(String text) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Response><Message>"
                + escapeXml(text)
                + "</Message></Response>";
    }

    private static String escapeXml(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}
