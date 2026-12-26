package org.hydrogen.web.district;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.district.BrandingColorMath;
import org.hydrogen.domain.district.DistrictSettingsModels.LogoAsset;
import org.hydrogen.domain.district.DistrictSettingsModels.ThemePaletteSnapshot;
import org.hydrogen.domain.district.DistrictSettingsService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Public, tenant-scoped, session-free endpoints for uploaded district and school logos and the
 * dynamically derived WCAG 2.1 AA custom brand stylesheet ({@code /branding/theme.css}).
 */
@Controller
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("Public tenant district & school branding logos and derived theme stylesheet")
public class BrandingAssetController {

    private static final String CACHE_IMMUTABLE = "public, max-age=31536000, immutable";
    private static final String CACHE_LOGO_SHORT = "public, max-age=300";
    private static final String CACHE_THEME_SHORT = "public, max-age=60";
    private static final String THEME_CONTENT_TYPE = "text/css; charset=utf-8";

    private final DistrictSettingsService settingsService;
    private final TenantPoolManager pools;

    public BrandingAssetController(DistrictSettingsService settingsService, TenantPoolManager pools) {
        this.settingsService = settingsService;
        this.pools = pools;
    }

    @GetMapping("/branding/district/logo")
    public ResponseEntity<byte[]> districtLogo(
            @RequestParam(name = "v", required = false) String version,
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        DataSource ds = currentDataSource();
        if (ds == null) {
            return ResponseEntity.notFound().build();
        }
        Optional<LogoAsset> assetOpt = settingsService.loadDistrictLogo(ds);
        if (assetOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return logoResponse(assetOpt.get(), version, ifNoneMatch);
    }

    @GetMapping("/branding/schools/{schoolId}/logo")
    public ResponseEntity<byte[]> schoolLogo(
            @PathVariable("schoolId") long schoolId,
            @RequestParam(name = "v", required = false) String version,
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        if (schoolId <= 0) {
            return ResponseEntity.notFound().build();
        }
        DataSource ds = currentDataSource();
        if (ds == null) {
            return ResponseEntity.notFound().build();
        }
        Optional<LogoAsset> assetOpt = settingsService.loadSchoolLogo(ds, schoolId);
        if (assetOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return logoResponse(assetOpt.get(), version, ifNoneMatch);
    }

    @GetMapping("/branding/theme.css")
    public ResponseEntity<byte[]> themeCss(
            @RequestParam(name = "v", required = false) String version,
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        DataSource ds = currentDataSource();
        ThemePaletteSnapshot snap = ds != null
                ? settingsService.loadThemePaletteSnapshot(ds)
                : ThemePaletteSnapshot.EMPTY;

        String themeVersion = (snap.themeVersion() != null && !snap.themeVersion().isBlank())
                ? snap.themeVersion().trim()
                : null;
        String etagToken = themeVersion != null ? themeVersion : "empty";
        String quotedEtag = "\"" + etagToken + "\"";
        String cacheControl = (themeVersion != null && themeVersion.equals(version))
                ? CACHE_IMMUTABLE
                : CACHE_THEME_SHORT;

        if (etagMatches(ifNoneMatch, quotedEtag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.ETAG, quotedEtag)
                    .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                    .header("X-Content-Type-Options", "nosniff")
                    .build();
        }

        String css = BrandingColorMath.renderThemeCss(snap.districtCustomHex(), snap.schoolCustomHexes());
        byte[] body = css.getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, THEME_CONTENT_TYPE)
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.ETAG, quotedEtag)
                .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                .body(body);
    }

    private ResponseEntity<byte[]> logoResponse(LogoAsset asset, String version, String ifNoneMatch) {
        String etag = (asset.etag() != null && !asset.etag().isBlank()) ? asset.etag().trim() : null;
        String quotedEtag = etag != null ? "\"" + etag + "\"" : null;
        String cacheControl = (etag != null && etag.equals(version))
                ? CACHE_IMMUTABLE
                : CACHE_LOGO_SHORT;

        if (quotedEtag != null && etagMatches(ifNoneMatch, quotedEtag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.ETAG, quotedEtag)
                    .header(HttpHeaders.CACHE_CONTROL, cacheControl)
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                    .build();
        }

        MediaType contentType = safeImageMediaType(asset.contentType());
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .contentType(contentType)
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'; sandbox")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .header(HttpHeaders.CACHE_CONTROL, cacheControl);
        if (quotedEtag != null) {
            builder.header(HttpHeaders.ETAG, quotedEtag);
        }
        return builder.body(asset.bytes());
    }

    private DataSource currentDataSource() {
        if (pools == null) {
            return null;
        }
        Optional<TenantDescriptor> tenant = TenantContext.current();
        return tenant.map(pools::primaryFor).orElse(null);
    }

    private static MediaType safeImageMediaType(String raw) {
        if ("image/png".equals(raw)) {
            return MediaType.IMAGE_PNG;
        }
        if ("image/jpeg".equals(raw)) {
            return MediaType.IMAGE_JPEG;
        }
        if ("image/webp".equals(raw)) {
            return MediaType.parseMediaType("image/webp");
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    static boolean etagMatches(String ifNoneMatch, String quotedEtag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank() || quotedEtag == null) {
            return false;
        }
        for (String part : ifNoneMatch.split(",")) {
            String token = part.trim();
            if ("*".equals(token)) {
                return true;
            }
            if (token.startsWith("W/") || token.startsWith("w/")) {
                token = token.substring(2).trim();
            }
            if (quotedEtag.equals(token)) {
                return true;
            }
        }
        return false;
    }
}
