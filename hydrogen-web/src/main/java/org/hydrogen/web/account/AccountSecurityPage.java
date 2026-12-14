package org.hydrogen.web.account;

import java.util.List;
import org.hydrogen.web.security.TemplateSecurity;

/** View model for {@code account/security.jte} ({@code GET /account/security}). */
public record AccountSecurityPage(
        String districtName,
        String accountScopeLabel,
        boolean privacyBlurred,
        String userEmail,
        String currentAuthMethodLabel,
        boolean secondFactorActive,
        boolean phishingResistant,
        boolean totpConfirmed,
        int unusedRecoveryCodes,
        String rpId,
        int activePasskeyCount,
        int maxPasskeysPerUser,
        boolean passkeysAllowedForUser,
        boolean hardwareKeyRequiredForUser,
        boolean canManageDistrictPasskeys,
        String notice,
        String noticeTone,
        TemplateSecurity.Csrf csrf,
        List<PasskeyItem> passkeys,
        List<SecurityEventItem> recentEvents) {

    public AccountSecurityPage {
        passkeys = passkeys == null ? List.of() : List.copyOf(passkeys);
        recentEvents = recentEvents == null ? List.of() : List.copyOf(recentEvents);
    }

    public record PasskeyItem(
            long id,
            String label,
            String typeSummary,
            boolean uvCapable,
            String createdAtDisplay,
            String lastUsedAtDisplay,
            boolean cloneSuspected,
            boolean revoked,
            String revokedByLabel,
            String rowVersionBase64) {}

    public record SecurityEventItem(
            String createdAtDisplay,
            String eventLabel,
            String outcomeLabel,
            String chipClass,
            String detailSummary) {}

    public boolean canRegisterMore() {
        return passkeysAllowedForUser && activePasskeyCount < maxPasskeysPerUser;
    }

    public List<PasskeyItem> activePasskeys() {
        return passkeys.stream().filter(k -> !k.revoked()).toList();
    }

    public String protectionHeadline() {
        if (phishingResistant) {
            return "Phishing-resistant";
        }
        return secondFactorActive ? "Two-step active" : "Single-step";
    }

    public String mfaSummaryLabel() {
        if (phishingResistant) {
            return "Passkey verified";
        }
        return secondFactorActive ? "2FA verified" : "Single-step session";
    }
}
