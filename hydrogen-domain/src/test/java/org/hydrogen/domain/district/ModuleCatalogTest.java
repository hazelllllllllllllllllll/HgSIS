package org.hydrogen.domain.district;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class ModuleCatalogTest {

    @Test
    void longestPrefixMatchesMtssBeforeCounselingAndLeavesFoundationPathsOpen() {
        assertEquals(ModuleCatalog.MTSS, ModuleCatalog.requiredModuleForPath("/counseling/mtss"));
        assertEquals(ModuleCatalog.MTSS, ModuleCatalog.requiredModuleForPath("/counseling/mtss/groups"));
        assertEquals(ModuleCatalog.MTSS, ModuleCatalog.requiredModuleForPath("/counseling/ews"));
        assertEquals(ModuleCatalog.MTSS, ModuleCatalog.requiredModuleForPath("/mtss/sync"));
        assertEquals(ModuleCatalog.COUNSELING, ModuleCatalog.requiredModuleForPath("/counseling"));
        assertEquals(ModuleCatalog.COUNSELING, ModuleCatalog.requiredModuleForPath("/counseling/edp"));

        assertEquals(ModuleCatalog.BEHAVIOR, ModuleCatalog.requiredModuleForPath("/discipline/referrals"));
        assertEquals(ModuleCatalog.HALL_PASS, ModuleCatalog.requiredModuleForPath("/hall-pass/kiosk"));
        assertEquals(ModuleCatalog.TV_SIGNAGE, ModuleCatalog.requiredModuleForPath("/signage/decks/1"));
        assertEquals(ModuleCatalog.CORE_SIS, ModuleCatalog.requiredModuleForPath("/attendance/clerk"));
        assertEquals(ModuleCatalog.CORE_SIS, ModuleCatalog.requiredModuleForPath("/gradebook/sections/5"));
        assertEquals(ModuleCatalog.FORMS, ModuleCatalog.requiredModuleForPath("/register"));
        assertEquals(ModuleCatalog.CAFETERIA, ModuleCatalog.requiredModuleForPath("/cafeteria/pos"));

        assertNull(ModuleCatalog.requiredModuleForPath("/home"));
        assertNull(ModuleCatalog.requiredModuleForPath("/sign-in"));
        assertNull(ModuleCatalog.requiredModuleForPath("/choose-track"));
        assertNull(ModuleCatalog.requiredModuleForPath("/operator/licenses"));
        assertNull(ModuleCatalog.requiredModuleForPath("/district/settings/modules"));
        assertNull(ModuleCatalog.requiredModuleForPath("/branding/district/logo"));
        assertNull(ModuleCatalog.requiredModuleForPath("/students"));
        // Fingerprinted static assets under /assets/<12-hex>/(css|js|img|fonts)/ must never be gated by 1:1 Devices
        assertNull(ModuleCatalog.requiredModuleForPath("/assets/d8b03798e5fc/css/mtss_edition.css"));
        assertNull(ModuleCatalog.requiredModuleForPath("/assets/3fa072bc0fdc/css/b3c.css"));
        assertNull(ModuleCatalog.requiredModuleForPath("/assets/4a1c58f83d5e/css/fonts/l24-icons.woff2"));
        assertNull(ModuleCatalog.requiredModuleForPath("/assets/3fcd5a8d64fe/js/hydrogen_nav.js"));
        // Actual 1:1 Devices routes remain gated by the assets module
        assertEquals(ModuleCatalog.ASSETS, ModuleCatalog.requiredModuleForPath("/assets"));
        assertEquals(ModuleCatalog.ASSETS, ModuleCatalog.requiredModuleForPath("/assets/inventory"));
        assertEquals(ModuleCatalog.ASSETS, ModuleCatalog.requiredModuleForPath("/assets/scan"));
    }

    @Test
    void allBundleKeysReferenceValidCatalogModules() {
        assertEquals(21, ModuleCatalog.ALL_MODULE_KEYS.size());
        for (ModuleCatalog.LicenseBundle bundle : ModuleCatalog.BUNDLES) {
            assertNotNull(bundle.key());
            assertTrue(!bundle.moduleKeys().isEmpty());
            for (String key : bundle.moduleKeys()) {
                assertTrue(ModuleCatalog.isKnownModule(key), "Unknown key in bundle " + bundle.key() + ": " + key);
            }
        }
        assertEquals("mtss_starter", ModuleCatalog.inferBundleKey(Set.of(
                ModuleCatalog.MTSS, ModuleCatalog.OUTREACH, ModuleCatalog.INTEGRATIONS)));
        assertEquals("custom", ModuleCatalog.inferBundleKey(Set.of(ModuleCatalog.TV_SIGNAGE)));
    }
}
