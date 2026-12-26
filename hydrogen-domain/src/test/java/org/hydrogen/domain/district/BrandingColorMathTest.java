package org.hydrogen.domain.district;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class BrandingColorMathTest {

    @Test
    void rejectsTealHuesForTier3Lock() {
        assertFalse(BrandingColorMath.validateCustomHex("#008080").valid());
        assertFalse(BrandingColorMath.validateCustomHex("#077568").valid());
        assertFalse(BrandingColorMath.validateCustomHex("#14B8A6").valid());
        assertTrue(BrandingColorMath.validateCustomHex("#7A1C24").valid());
        assertTrue(BrandingColorMath.validateCustomHex("#1B365D").valid());
        assertTrue(BrandingColorMath.validateCustomHex("#217346").valid());
        assertTrue(BrandingColorMath.validateCustomHex("#555555").valid());
    }

    @Test
    void clampsBrightYellowToWcagAaContrastAgainstWhite() {
        var palette = BrandingColorMath.derivePalette("#FFD700");
        int[] accentRgb = BrandingColorMath.parseRgb(palette.accent());
        int[] lightRgb = BrandingColorMath.parseRgb(palette.accentLight());
        assertTrue(BrandingColorMath.contrastWithWhite(accentRgb[0], accentRgb[1], accentRgb[2]) >= 4.5,
                "Expected >= 4.5:1 against white, got " + palette.accent());
        assertTrue(BrandingColorMath.contrastWithDarkSurface(lightRgb[0], lightRgb[1], lightRgb[2]) >= 4.5,
                "Expected >= 4.5:1 against #2B2B2B, got " + palette.accentLight());
    }

    @Test
    void rendersDeterministicThemeCssAndVersionHash() {
        String css = BrandingColorMath.renderThemeCss("#7A1C24", Map.of(42L, "#1B365D"));
        assertTrue(css.contains(".school-color--custom-district {"));
        assertTrue(css.contains(".school-color--school-42 {"));
        assertTrue(css.contains("--accent:"));
        assertTrue(css.contains("--accent-dark:"));
        assertTrue(css.contains("--accent-light:"));
        assertTrue(css.contains("--accent-tint:"));

        String v1 = BrandingColorMath.computeThemeVersion("#7A1C24", Map.of(42L, "#1B365D"));
        String v2 = BrandingColorMath.computeThemeVersion("#7a1c24", Map.of(42L, "#1b365d"));
        assertNotNull(v1);
        assertEquals(v1, v2);
        assertNull(BrandingColorMath.computeThemeVersion(null, Map.of()));
    }
}
