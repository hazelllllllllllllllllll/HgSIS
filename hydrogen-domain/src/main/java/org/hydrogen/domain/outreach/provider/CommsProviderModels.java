package org.hydrogen.domain.outreach.provider;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable domain models, constants, and commands for production communications providers
 * (SMTP email relay + Twilio SMS/voice) and append-only delivery health monitoring ({@code V042}).
 *
 * <p>Public configuration views ({@link SmtpConfigView}, {@link TwilioConfigView}) follow a strict
 * write-only secret model and NEVER carry plaintext passwords or auth tokens. Runtime config records
 * override {@link #toString()} to redact secret fields so credentials can never leak into logs.
 */
public final class CommsProviderModels {

    private CommsProviderModels() {}

    public static final String PROVIDER_SMTP = "smtp";
    public static final String PROVIDER_TWILIO = "twilio";

    public static final String TLS_STARTTLS = "starttls";
    public static final String TLS_SMTPS = "smtps";

    public static final String CHANNEL_EMAIL_OTP = "email_otp";
    public static final String CHANNEL_EMAIL_OUTREACH = "email_outreach";
    public static final String CHANNEL_EMAIL_REPORT = "email_report";
    public static final String CHANNEL_SMS = "sms";
    public static final String CHANNEL_VOICE = "voice";
    public static final String CHANNEL_TEST = "test";

    public static final String EVENT_PROVIDER_SMTP = "smtp";
    public static final String EVENT_PROVIDER_TWILIO = "twilio";
    public static final String EVENT_PROVIDER_ENV_SMTP = "env_smtp";
    public static final String EVENT_PROVIDER_ENV_TWILIO = "env_twilio";
    public static final String EVENT_PROVIDER_NONE = "none";

    public static final String STATUS_SENT = "sent";
    public static final String STATUS_DELIVERED = "delivered";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_BOUNCED = "bounced";
    public static final String STATUS_SUPPRESSED_OPT_OUT = "suppressed_opt_out";
    public static final String STATUS_SUPPRESSED_QUIET_HOURS = "suppressed_quiet_hours";
    public static final String STATUS_INBOUND_STOP = "inbound_stop";
    public static final String STATUS_INBOUND_START = "inbound_start";
    public static final String STATUS_INBOUND_HELP = "inbound_help";

    public static final String TEST_SUCCEEDED = "succeeded";
    public static final String TEST_FAILED = "failed";

    public static final String PERM_COMMS_VIEW = "comms.view";
    public static final String PERM_COMMS_MANAGE = "comms.manage";
    public static final String PERM_COMMS_TEST_SEND = "comms.test_send";

    public enum TlsMode {
        STARTTLS("starttls", 587),
        SMTPS("smtps", 465);

        private final String dbValue;
        private final int defaultPort;

        TlsMode(String dbValue, int defaultPort) {
            this.dbValue = dbValue;
            this.defaultPort = defaultPort;
        }

        public String dbValue() {
            return dbValue;
        }

        public int defaultPort() {
            return defaultPort;
        }

        public static TlsMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            for (TlsMode mode : values()) {
                if (mode.dbValue.equals(norm)) {
                    return mode;
                }
            }
            return null;
        }
    }

    /** Write-only public view of a district's SMTP configuration — never contains plaintext password. */
    public record SmtpConfigView(
            boolean enabled,
            String host,
            Integer port,
            String tlsMode,
            String username,
            String fromAddress,
            String fromName,
            boolean hasPassword,
            Instant lastTestedAt,
            String lastTestStatus,
            String lastTestMessage,
            Instant updatedAt,
            boolean envFallbackActive) {

        public static SmtpConfigView unconfigured(boolean envFallbackActive) {
            return new SmtpConfigView(
                    false, "", 587, TLS_STARTTLS, "", "", "", false,
                    null, null, null, null, envFallbackActive);
        }

        public boolean isLiveReady() {
            return (enabled && host != null && !host.isBlank() && fromAddress != null && !fromAddress.isBlank())
                    || envFallbackActive;
        }
    }

    /** Write-only public view of a district's Twilio configuration — never contains plaintext auth token. */
    public record TwilioConfigView(
            boolean enabled,
            String accountSid,
            String fromPhoneE164,
            String webhookBaseUrl,
            boolean hasAuthToken,
            Instant lastTestedAt,
            String lastTestStatus,
            String lastTestMessage,
            Instant updatedAt,
            boolean envFallbackActive) {

        public static TwilioConfigView unconfigured(boolean envFallbackActive) {
            return new TwilioConfigView(
                    false, "", "", "", false,
                    null, null, null, null, envFallbackActive);
        }

        public boolean isLiveReady() {
            return (enabled && accountSid != null && !accountSid.isBlank()
                    && fromPhoneE164 != null && !fromPhoneE164.isBlank() && hasAuthToken)
                    || envFallbackActive;
        }
    }

    /** Admin write command for district SMTP configuration. Blank password preserves existing ciphertext. */
    public record SaveSmtpConfigCommand(
            boolean enabled,
            String host,
            Integer port,
            String tlsMode,
            String username,
            String fromAddress,
            String fromName,
            String writeOnlyPassword) {

        @Override
        public String toString() {
            return "SaveSmtpConfigCommand[enabled=" + enabled + ", host=" + host + ", port=" + port
                    + ", tlsMode=" + tlsMode + ", username=" + username + ", fromAddress=" + fromAddress
                    + ", hasPassword=" + (writeOnlyPassword != null && !writeOnlyPassword.isBlank()) + "]";
        }
    }

    /** Admin write command for district Twilio configuration. Blank authToken preserves existing ciphertext. */
    public record SaveTwilioConfigCommand(
            boolean enabled,
            String accountSid,
            String fromPhoneE164,
            String webhookBaseUrl,
            String writeOnlyAuthToken) {

        @Override
        public String toString() {
            return "SaveTwilioConfigCommand[enabled=" + enabled + ", accountSid=" + accountSid
                    + ", fromPhoneE164=" + fromPhoneE164 + ", webhookBaseUrl=" + webhookBaseUrl
                    + ", hasAuthToken=" + (writeOnlyAuthToken != null && !writeOnlyAuthToken.isBlank()) + "]";
        }
    }

    /** Internal decrypted SMTP configuration for runtime dispatch only — never exposed to web views. */
    public record SmtpRuntimeConfig(
            String providerSource,
            String host,
            int port,
            TlsMode tlsMode,
            String username,
            String password,
            String fromAddress,
            String fromName) {

        public SmtpRuntimeConfig {
            Objects.requireNonNull(providerSource, "providerSource");
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(tlsMode, "tlsMode");
            Objects.requireNonNull(fromAddress, "fromAddress");
        }

        @Override
        public String toString() {
            return "SmtpRuntimeConfig[source=" + providerSource + ", host=" + host + ", port=" + port
                    + ", tlsMode=" + tlsMode + ", fromAddress=" + fromAddress + ", password=[REDACTED]]";
        }
    }

    /** Internal decrypted Twilio configuration for runtime dispatch & webhook verification only. */
    public record TwilioRuntimeConfig(
            String providerSource,
            String accountSid,
            String authToken,
            String fromPhoneE164,
            String webhookBaseUrl,
            String apiBaseUrl) {

        public TwilioRuntimeConfig {
            Objects.requireNonNull(providerSource, "providerSource");
            Objects.requireNonNull(accountSid, "accountSid");
            Objects.requireNonNull(authToken, "authToken");
            Objects.requireNonNull(fromPhoneE164, "fromPhoneE164");
        }

        @Override
        public String toString() {
            return "TwilioRuntimeConfig[source=" + providerSource + ", accountSid=" + accountSid
                    + ", fromPhoneE164=" + fromPhoneE164 + ", webhookBaseUrl=" + webhookBaseUrl
                    + ", authToken=[REDACTED]]";
        }
    }

    /** Command to append an anonymized delivery event row (rawRecipient is hashed to SHA-256 and never stored). */
    public record CommsDeliveryEventCommand(
            String channel,
            String providerType,
            String status,
            String externalMessageId,
            String rawRecipient,
            Integer httpStatus,
            String errorCode,
            String errorSummary) {}

    /** Anonymized delivery event view for the monitoring dashboard (12-char SHA-256 prefix only; zero PII). */
    public record CommsDeliveryEventView(
            long id,
            String channel,
            String providerType,
            String status,
            String externalMessageId,
            String recipientHashPrefix,
            Integer httpStatus,
            String errorCode,
            String errorSummary,
            Instant createdAt) {}

    public record ChannelStatusCount(String channel, String status, long count) {}

    public record CommsHealthSummary(
            long emailsDelivered7d,
            long smsVoiceDelivered7d,
            long failedOrBounced7d,
            long suppressed7d,
            long emailsDelivered24h,
            long smsVoiceDelivered24h,
            long failedOrBounced24h,
            long suppressed24h,
            List<ChannelStatusCount> breakdown7d,
            List<CommsDeliveryEventView> recentEvents) {

        public CommsHealthSummary {
            breakdown7d = breakdown7d == null ? List.of() : List.copyOf(breakdown7d);
            recentEvents = recentEvents == null ? List.of() : List.copyOf(recentEvents);
        }
    }

    public record TwilioSendOutcome(
            boolean ok,
            String providerSid,
            Integer httpStatus,
            String errorCode,
            String errorSummary,
            boolean retryable) {

        public static TwilioSendOutcome success(String providerSid, int httpStatus) {
            return new TwilioSendOutcome(true, providerSid, httpStatus, null, null, false);
        }

        public static TwilioSendOutcome failure(
                Integer httpStatus, String errorCode, String errorSummary, boolean retryable) {
            return new TwilioSendOutcome(false, null, httpStatus, errorCode, errorSummary, retryable);
        }
    }

    public record TestDispatchResult(
            boolean ok,
            String externalMessageId,
            String status,
            String summary) {}

    public record InboundSmsOutcome(
            boolean signatureValid,
            String keywordAction,
            String twimlXml) {

        public static InboundSmsOutcome rejected() {
            return new InboundSmsOutcome(false, null, null);
        }
    }

    public record StatusCallbackOutcome(
            boolean signatureValid,
            boolean matchedDelivery,
            String mappedStatus) {

        public static StatusCallbackOutcome rejected() {
            return new StatusCallbackOutcome(false, false, null);
        }
    }

    public static final class CommsAccessDeniedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public CommsAccessDeniedException(String message) {
            super(message);
        }
    }
}
