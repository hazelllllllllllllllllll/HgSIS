package org.hydrogen.domain.auth.webauthn;

import java.util.Locale;
import java.util.Map;

/**
 * Zero-egress static AAGUID catalog providing clean, copy-hygiene-compliant default labels for common
 * FIDO2 hardware security keys and platform passkey providers.
 *
 * <p>No external metadata service (MDS) is ever contacted at runtime.
 */
public final class AaguidCatalog {

    private static final Map<String, String> LABELS = Map.ofEntries(
            // YubiKey 5 Series / Security Key Series / Bio Series
            Map.entry("cb69481e-8ff7-4039-93ec-0a2729a154a8", "YubiKey 5 Series"),
            Map.entry("ee882879-721c-4913-9775-3dfcce97072a", "YubiKey 5 Series"),
            Map.entry("fa2b99dc-9e39-4257-8f92-4a30d23c4118", "YubiKey 5 NFC"),
            Map.entry("2fc0579f-8113-47ea-b116-bb5a8db9202a", "YubiKey 5C NFC"),
            Map.entry("c5ef55ff-ad9a-4b9f-b580-adebafe026d0", "YubiKey 5Ci"),
            Map.entry("73bb0cd4-e502-49b8-9c6f-b59445bf720b", "YubiKey 5 FIPS"),
            Map.entry("a4e9fc6d-4cbe-4758-b8ba-37598bb5bbaa", "Security Key NFC"),
            Map.entry("d8522d9f-575b-4866-88a9-ba99fa02f35b", "YubiKey Bio"),
            Map.entry("149a2021-8ef6-4133-96b8-81f8d5b7f1f5", "Security Key Series"),
            // Apple / iCloud Keychain / Touch ID
            Map.entry("fbfc3007-154e-4ecc-8c0b-6e020557d7bd", "Apple Passkey"),
            Map.entry("dd4ec289-e01d-41c9-bb89-70fa845d4bf2", "Apple Passkey"),
            Map.entry("adce0002-35bc-c60a-648b-0b25f1f05503", "Touch ID platform passkey"),
            // Google Password Manager / Android / Titan
            Map.entry("ea9b8d66-4d01-1d21-3ce4-b6b48cb575d4", "Google Password Manager"),
            Map.entry("b93fd961-f2e6-462f-b122-82002247de78", "Android platform passkey"),
            Map.entry("42b4fb4a-2866-43b2-9bf7-6c6669c2e5d3", "Titan Security Key"),
            // Desktop TPM platform authenticators
            Map.entry("08987058-cadc-4b81-b6e1-30de50dcbe96", "Platform passkey"),
            Map.entry("9ddd1817-af5a-4672-a2b9-3e3dd95000a9", "Platform passkey"),
            Map.entry("6028b017-b1d4-4c02-b4b3-afcdafc96bb2", "Platform passkey"),
            // Password managers & other FIDO2 hardware keys
            Map.entry("bada5566-a7aa-401f-bd96-45619a55120d", "1Password Passkey"),
            Map.entry("d548826e-79b4-db40-a3d8-11116f7e8349", "Bitwarden Passkey"),
            Map.entry("531126d6-e717-415c-9320-3d9aa6981239", "Dashlane Passkey"),
            Map.entry("a18732a4-7b8e-4820-90b5-204628455078", "Proton Passkey"),
            Map.entry("8876631b-d4a0-427f-5773-0ec71c9e0279", "SoloKey Security Key"),
            Map.entry("77010bd7-212a-4fc9-b236-d2ca5e9d4084", "Feitian Security Key"),
            Map.entry("f8a011f3-8c0a-4d15-8006-17111f9edc7d", "Nitrokey Security Key")
    );

    private AaguidCatalog() {}

    /** Returns a friendly default label when the user did not supply a custom key name. */
    public static String defaultLabel(String aaguid, boolean backupEligible) {
        if (aaguid != null && !aaguid.isBlank()) {
            String known = LABELS.get(aaguid.trim().toLowerCase(Locale.ROOT));
            if (known != null) {
                return known;
            }
        }
        return backupEligible ? "Platform passkey" : "Hardware security key";
    }
}
