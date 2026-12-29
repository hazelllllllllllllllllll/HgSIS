package org.hydrogen.domain.security;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Immutable domain models and permission constants for Zero-Trust Security ({@code V105}):
 * Step-Up Re-Authentication, Active Session Registry &amp; Compromise Kill-Switch,
 * Account Freezes, and Real-Time FERPA Anomaly Alerts.
 */
public final class ZeroTrustModels {

    private ZeroTrustModels() {}

    public static final String PERM_ZERO_TRUST_VIEW = "security.zero_trust_view";
    public static final String PERM_ZERO_TRUST_MANAGE = "security.zero_trust_manage";

    /** District-wide Zero-Trust policy configuration ({@code dbo.zero_trust_policies}). */
    public record ZeroTrustPolicy(
            boolean stepUpEnabled,
            int stepUpWindowMinutes,
            boolean requireStepUpExports,
            boolean requireStepUpRoles,
            boolean requireStepUpImpersonation,
            boolean requireStepUpSealed,
            boolean autoFreezeCriticalAnomaly,
            int studentSweepThreshold,
            int operatingStartHour,
            int operatingEndHour,
            List<String> egressAllowlist,
            Instant updatedAt) {

        public ZeroTrustPolicy {
            egressAllowlist = egressAllowlist == null ? List.of() : List.copyOf(egressAllowlist);
        }

        public static final ZeroTrustPolicy DEFAULT = new ZeroTrustPolicy(
                true,
                10,
                true,
                true,
                true,
                true,
                false,
                50,
                6,
                20,
                List.of("api.twilio.com", "api.stripe.com", "api.midatahub.org"),
                null);
    }

    /** Command to update district Zero-Trust policy settings. */
    public record SaveZeroTrustPolicyCommand(
            boolean stepUpEnabled,
            int stepUpWindowMinutes,
            boolean requireStepUpExports,
            boolean requireStepUpRoles,
            boolean requireStepUpImpersonation,
            boolean requireStepUpSealed,
            boolean autoFreezeCriticalAnomaly,
            int studentSweepThreshold,
            int operatingStartHour,
            int operatingEndHour,
            List<String> egressAllowlist) {}

    /** Active or recently revoked web session record ({@code dbo.user_session_registry}). */
    public record UserSessionView(
            long id,
            long userId,
            String userDisplayName,
            String userEmail,
            String deviceLabel,
            String ipPrefix,
            String authMethod,
            Instant createdAt,
            Instant lastSeenAt,
            Instant stepUpVerifiedAt,
            Instant revokedAt,
            String revokedReason,
            boolean currentSession) {

        public boolean isActive() {
            return revokedAt == null;
        }

        public String authMethodLabel() {
            return switch (authMethod == null ? "session" : authMethod.toLowerCase(Locale.ROOT)) {
                case "passkey" -> "Passkey";
                case "oidc", "sso" -> "District SSO";
                case "saml" -> "SAML 2.0";
                case "email_otp", "otp" -> "Email code";
                case "totp" -> "Authenticator 2FA";
                case "break_glass" -> "Break-glass";
                default -> "Session";
            };
        }
    }

    /** Frozen user account row ({@code dbo.user_account_freezes}). */
    public record FrozenAccountView(
            long userId,
            String userDisplayName,
            String userEmail,
            String reason,
            String frozenByName,
            Instant frozenAt) {}

    /** Real-time FERPA or session anomaly alert ({@code dbo.security_anomaly_alerts}). */
    public record SecurityAnomalyView(
            long id,
            Long userId,
            String userDisplayName,
            String userEmail,
            String alertType,
            String severity,
            String summary,
            String detailsJson,
            String status,
            Instant detectedAt,
            String resolvedByName,
            Instant resolvedAt,
            String resolutionNote) {

        public String alertTypeLabel() {
            return switch (alertType == null ? "" : alertType.toLowerCase(Locale.ROOT)) {
                case "rapid_student_sweep" -> "Rapid student record sweep";
                case "off_hours_export" -> "Off-hours bulk export";
                case "session_drift" -> "Mid-session network & device drift";
                case "auth_probing" -> "Repeated access probing";
                case "operator_auth_burst" -> "Operator authentication burst";
                default -> "Security anomaly";
            };
        }

        public boolean isOpen() {
            return "open".equalsIgnoreCase(status);
        }
    }

    /** Outcome of checking a session on every authenticated request. */
    public record SessionCheckResult(
            boolean allowed,
            String denyReason,
            boolean driftDetected,
            Instant stepUpVerifiedAt) {

        public static SessionCheckResult ok(boolean driftDetected, Instant stepUpVerifiedAt) {
            return new SessionCheckResult(true, null, driftDetected, stepUpVerifiedAt);
        }

        public static SessionCheckResult denied(String reason) {
            return new SessionCheckResult(false, reason, false, null);
        }
    }

    /** Outcome of executing the 1-click Compromise Kill-Switch on a user. */
    public record KillSwitchResult(
            long targetUserId,
            int webSessionsRevoked,
            int oauthTokensRevoked,
            boolean accountFrozen) {}

    /** Outcome of running the real-time FERPA anomaly detector. */
    public record AnomalyScanResult(
            int newAlertsRaised,
            int criticalAlertsRaised,
            int accountsAutoFrozen) {}
}
