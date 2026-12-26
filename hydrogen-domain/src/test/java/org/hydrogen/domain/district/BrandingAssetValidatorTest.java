package org.hydrogen.domain.district;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class BrandingAssetValidatorTest {

    @Test
    void acceptsGeneratedPngAndRejectsSvgOrOversized() {
        byte[] png = BrandingAssetValidator.generateFlatEmblemPng("#1B365D", "#0072C6", "AR", true);
        assertTrue(png.length > 100 && png.length < BrandingAssetValidator.MAX_LOGO_BYTES);

        var validated = BrandingAssetValidator.validateLogo(png);
        assertEquals("image/png", validated.contentType());
        assertNotNull(validated.etag());
        assertEquals(16, validated.etag().length());

        byte[] svg = "<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>"
                .getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> BrandingAssetValidator.validateLogo(svg));

        byte[] huge = new byte[BrandingAssetValidator.MAX_LOGO_BYTES + 1];
        huge[0] = (byte) 0x89;
        huge[1] = 0x50;
        huge[2] = 0x4E;
        huge[3] = 0x47;
        assertThrows(IllegalArgumentException.class, () -> BrandingAssetValidator.validateLogo(huge));
    }

    @Test
    void detectsJpegAndWebpMagicBytes() {
        byte[] jpeg = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0, 1};
        assertEquals("image/jpeg", BrandingAssetValidator.validateLogo(jpeg).contentType());

        byte[] webp = new byte[] {'R', 'I', 'F', 'F', 24, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '};
        assertEquals("image/webp", BrandingAssetValidator.validateLogo(webp).contentType());
    }
}
