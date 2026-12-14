package org.hydrogen.spi.integrations;

import java.util.List;
import java.util.Objects;

/**
 * Pure-SPI metadata describing an external service shown in the Central Integration Hub and its
 * standardized 5-pivot service page.
 *
 * <p>Built-in adapters and signed SPI plugins supply an {@code IntegrationDescriptor} declaring their
 * curated brand color palette, local logo key (never an external image URL), and explicit FERPA data
 * boundaries (what leaves Hydrogen SIS and what is strictly withheld).
 */
public record IntegrationDescriptor(
        String serviceKey,
        String displayName,
        String vendorName,
        IntegrationCategory category,
        String directionLabel,
        String logoKey,
        String brandColorHex,
        String bannerColorHex,
        String summary,
        String spiModuleName,
        String domainConsoleHref,
        String domainConsoleLabel,
        List<String> sharedDataCategories,
        List<String> withheldDataCategories,
        List<String> grantedScopes,
        boolean requiresPluginJar,
        String expectedPluginJarName) {

    public IntegrationDescriptor {
        Objects.requireNonNull(serviceKey, "serviceKey");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(vendorName, "vendorName");
        Objects.requireNonNull(category, "category");
        if (serviceKey.isBlank()) {
            throw new IllegalArgumentException("serviceKey must not be blank");
        }
        directionLabel = directionLabel == null || directionLabel.isBlank() ? "Bidirectional" : directionLabel;
        logoKey = logoKey == null || logoKey.isBlank() ? "monogram" : logoKey;
        brandColorHex = brandColorHex == null ? "" : brandColorHex.trim();
        bannerColorHex = bannerColorHex == null ? "" : bannerColorHex.trim();
        summary = summary == null ? "" : summary;
        spiModuleName = spiModuleName == null || spiModuleName.isBlank() ? "hydrogen-spi" : spiModuleName;
        domainConsoleHref = domainConsoleHref != null && domainConsoleHref.isBlank() ? null : domainConsoleHref;
        domainConsoleLabel = domainConsoleLabel != null && domainConsoleLabel.isBlank() ? null : domainConsoleLabel;
        sharedDataCategories = sharedDataCategories == null ? List.of() : List.copyOf(sharedDataCategories);
        withheldDataCategories = withheldDataCategories == null ? List.of() : List.copyOf(withheldDataCategories);
        grantedScopes = grantedScopes == null ? List.of() : List.copyOf(grantedScopes);
        expectedPluginJarName = expectedPluginJarName != null && expectedPluginJarName.isBlank()
                ? null : expectedPluginJarName;
    }

    /** Convenience constructor for third-party SPI plugins declaring the core descriptor fields. */
    public IntegrationDescriptor(
            String serviceKey,
            String displayName,
            String vendorName,
            IntegrationCategory category,
            String directionLabel,
            String logoKey,
            String brandColorHex,
            String bannerColorHex,
            List<String> sharedDataCategories,
            List<String> withheldDataCategories) {
        this(
                serviceKey,
                displayName,
                vendorName,
                category,
                directionLabel,
                logoKey,
                brandColorHex,
                bannerColorHex,
                "",
                "hydrogen-spi",
                null,
                null,
                sharedDataCategories,
                withheldDataCategories,
                List.of(),
                true,
                null);
    }
}
