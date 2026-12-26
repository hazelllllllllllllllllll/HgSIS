package org.hydrogen.domain.district;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.district.DistrictSettingsModels.DistrictProfile;
import org.hydrogen.domain.district.DistrictSettingsModels.LogoAsset;
import org.hydrogen.domain.district.DistrictSettingsModels.SaveSchoolCommand;
import org.hydrogen.domain.district.DistrictSettingsModels.SchoolSummary;
import org.hydrogen.domain.district.DistrictSettingsModels.ThemePaletteSnapshot;
import org.hydrogen.domain.district.DistrictSettingsModels.UpdateDistrictProfileCommand;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for the District &amp; School Branding Kit ({@code V102}):
 * <ul>
 *   <li>district custom hex validation (accepts valid hex, rejects Tier-3 teal);</li>
 *   <li>district logo upload (PNG), retrieval, SVG rejection, and removal;</li>
 *   <li>per-school branding (accent, custom hex, short name, mascot), school logo upload/removal,
 *       and {@link DistrictSettingsService#loadThemePaletteSnapshot(DataSource)};</li>
 *   <li>{@code dbo.record_changes} audit trigger metadata logging without persisting raw {@code logo_bytes}.</li>
 * </ul>
 */
class DistrictAndSchoolBrandingLiveSqlTest {

    private static String dbName;
    private static DataSource ds;
    private static JdbcClient db;
    private static DistrictSettingsService service;

    private static long districtId;
    private static long schoolId;
    private static long adminId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("district_school_branding");
        TenantDescriptor tenant = new TenantDescriptor(
                "brand-test",
                "Fairview Public Schools",
                Set.of("brand-test.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        db = JdbcClient.create(ds);
        service = new DistrictSettingsService();

        db.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'brand-test', N'Fairview Public Schools')").update();
        districtId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();

        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Alder Ridge High School', N'05101')")
                .param(districtId)
                .update();
        schoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();

        db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (N'admin@brand-test.test', N'Dana Admin', N'active')")
                .update();
        adminId = db.sql("SELECT id FROM dbo.users WHERE email = N'admin@brand-test.test'").query(Long.class).single();

        long adminRoleId = db.sql("SELECT id FROM dbo.roles WHERE role_key = N'district_admin'").query(Long.class).single();
        db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                .params(adminId, adminRoleId)
                .update();
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void districtCustomHexValidatesPersistsAndBlocksTeal() {
        ServiceResult<DistrictProfile> tealRejected = service.updateProfile(
                ds,
                adminId,
                new UpdateDistrictProfileCommand(
                        "Fairview Public Schools", "Fairview", "82020", "blue", "America/Detroit",
                        "100 District Plaza", "Ann Arbor", "MI", "48104", "734-555-0100",
                        "https://fairview.example", "full_sis", null, "#077568"));
        assertThat(tealRejected.ok()).isFalse();
        assertThat(tealRejected.problems()).anyMatch(p -> "customAccentHex".equals(p.field()));

        ServiceResult<DistrictProfile> saved = service.updateProfile(
                ds,
                adminId,
                new UpdateDistrictProfileCommand(
                        "Fairview Public Schools", "Fairview", "82020", "indigo", "America/Detroit",
                        "100 District Plaza", "Ann Arbor", "MI", "48104", "734-555-0100",
                        "https://fairview.example", "full_sis", null, "#7a1c24"));
        assertThat(saved.ok()).isTrue();
        assertThat(saved.value().customAccentHex()).isEqualTo("#7A1C24");
        assertThat(saved.value().accentLabel()).isEqualTo("Custom (#7A1C24)");

        // Clear custom hex cleanly back to preset
        ServiceResult<DistrictProfile> cleared = service.updateProfile(
                ds,
                adminId,
                new UpdateDistrictProfileCommand(
                        "Fairview Public Schools", "Fairview", "82020", "indigo", "America/Detroit",
                        "100 District Plaza", "Ann Arbor", "MI", "48104", "734-555-0100",
                        "https://fairview.example", "full_sis", null, ""));
        assertThat(cleared.ok()).isTrue();
        assertThat(cleared.value().customAccentHex()).isNull();
        assertThat(cleared.value().accentColor()).isEqualTo("indigo");
    }

    @Test
    void districtLogoUploadRejectsSvgPersistsPngAndRemovesCleanly() {
        byte[] svgBytes = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>"
                .getBytes(StandardCharsets.UTF_8);
        ServiceResult<String> svgRejected = service.saveDistrictLogo(ds, adminId, svgBytes);
        assertThat(svgRejected.ok()).isFalse();
        assertThat(svgRejected.problems()).anyMatch(p -> "logo".equals(p.field()));

        byte[] pngBytes = BrandingAssetValidator.generateFlatEmblemPng("#1B365D", "#0072C6", "FPS", true);
        ServiceResult<String> uploaded = service.saveDistrictLogo(ds, adminId, pngBytes);
        assertThat(uploaded.ok()).isTrue();
        String etag = uploaded.value();
        assertThat(etag).matches("^[0-9a-f]{16}$");

        DistrictProfile profile = service.loadProfile(ds, adminId);
        assertThat(profile.hasLogo()).isTrue();
        assertThat(profile.logoEtag()).isEqualTo(etag);
        assertThat(profile.logoUrl()).isEqualTo("/branding/district/logo?v=" + etag);
        assertThat(profile.logoUpdatedAt()).isNotNull();

        Optional<LogoAsset> loaded = service.loadDistrictLogo(ds);
        assertThat(loaded).isPresent();
        assertThat(loaded.get().contentType()).isEqualTo("image/png");
        assertThat(loaded.get().etag()).isEqualTo(etag);
        assertThat(loaded.get().bytes()).isEqualTo(pngBytes);
        assertThat(loaded.get().updatedAt()).isNotNull();

        // SVG upload after valid PNG must not overwrite existing logo
        assertThat(service.saveDistrictLogo(ds, adminId, svgBytes).ok()).isFalse();
        assertThat(service.loadDistrictLogo(ds)).isPresent();

        ServiceResult<Void> removed = service.removeDistrictLogo(ds, adminId);
        assertThat(removed.ok()).isTrue();
        assertThat(service.loadDistrictLogo(ds)).isEmpty();
        DistrictProfile afterRemove = service.loadProfile(ds, adminId);
        assertThat(afterRemove.hasLogo()).isFalse();
        assertThat(afterRemove.logoEtag()).isNull();
        assertThat(afterRemove.logoUrl()).isNull();
    }

    @Test
    void schoolBrandingLogoAndThemePaletteSnapshotWorkEndToEndWithAuditTriggers() {
        // Set district custom hex so theme snapshot contains both district & school hexes
        ServiceResult<DistrictProfile> distUpdated = service.updateProfile(
                ds,
                adminId,
                new UpdateDistrictProfileCommand(
                        "Fairview Public Schools", "Fairview", "82020", "blue", "America/Detroit",
                        "100 District Plaza", "Ann Arbor", "MI", "48104", "734-555-0100",
                        "https://fairview.example", "full_sis", null, "#1B365D"));
        assertThat(distUpdated.ok()).isTrue();

        // Reject teal on school
        ServiceResult<Void> schoolTealReject = service.updateSchool(
                ds,
                adminId,
                schoolId,
                new SaveSchoolCommand(
                        "Alder Ridge High School", "lea_school", "05101", null,
                        "red", "#077568", "Alder Ridge HS", "Wolves"));
        assertThat(schoolTealReject.ok()).isFalse();
        assertThat(schoolTealReject.problems()).anyMatch(p -> "customAccentHex".equals(p.field()));

        // Save valid school branding
        ServiceResult<Void> schoolUpdated = service.updateSchool(
                ds,
                adminId,
                schoolId,
                new SaveSchoolCommand(
                        "Alder Ridge High School", "lea_school", "05101", null,
                        "red", "#7A1C24", "Alder Ridge HS", "Wolves"));
        assertThat(schoolUpdated.ok()).isTrue();

        // Upload valid school PNG logo
        byte[] schoolPng = BrandingAssetValidator.generateFlatEmblemPng("#7A1C24", "#D4A017", "AR", true);
        ServiceResult<String> schoolLogoRes = service.saveSchoolLogo(ds, adminId, schoolId, schoolPng);
        assertThat(schoolLogoRes.ok()).isTrue();
        String schoolEtag = schoolLogoRes.value();
        assertThat(schoolEtag).matches("^[0-9a-f]{16}$");

        Optional<LogoAsset> loadedSchoolLogo = service.loadSchoolLogo(ds, schoolId);
        assertThat(loadedSchoolLogo).isPresent();
        assertThat(loadedSchoolLogo.get().contentType()).isEqualTo("image/png");
        assertThat(loadedSchoolLogo.get().etag()).isEqualTo(schoolEtag);
        assertThat(loadedSchoolLogo.get().bytes()).isEqualTo(schoolPng);

        SchoolSummary summary = service.listSchools(ds, adminId).stream()
                .filter(s -> s.id() == schoolId)
                .findFirst()
                .orElseThrow();
        assertThat(summary.accentColor()).isEqualTo("red");
        assertThat(summary.customAccentHex()).isEqualTo("#7A1C24");
        assertThat(summary.shortName()).isEqualTo("Alder Ridge HS");
        assertThat(summary.mascotName()).isEqualTo("Wolves");
        assertThat(summary.hasLogo()).isTrue();
        assertThat(summary.logoEtag()).isEqualTo(schoolEtag);
        assertThat(summary.logoUrl()).isEqualTo("/branding/schools/" + schoolId + "/logo?v=" + schoolEtag);
        assertThat(summary.brandingColorClass()).isEqualTo("school-color--school-" + schoolId);
        assertThat(summary.brandingColorLabel()).isEqualTo("Custom (#7A1C24)");

        // Verify loadThemePaletteSnapshot returns both district and school custom hexes with stable themeVersion
        ThemePaletteSnapshot snap1 = service.loadThemePaletteSnapshot(ds);
        ThemePaletteSnapshot snap2 = service.loadThemePaletteSnapshot(ds);
        assertThat(snap1.districtCustomHex()).isEqualTo("#1B365D");
        assertThat(snap1.schoolCustomHexes()).containsEntry(schoolId, "#7A1C24");
        assertThat(snap1.themeVersion()).isNotBlank();
        assertThat(snap1.themeVersion()).isEqualTo(snap2.themeVersion());
        assertThat(snap1.themeVersion())
                .isEqualTo(BrandingColorMath.computeThemeVersion("#1B365D", Map.of(schoolId, "#7A1C24")));

        // Verify audit triggers captured branding metadata in dbo.record_changes and never logged logo_bytes
        Integer districtHexAudits = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'districts'
                          AND record_id = ?
                          AND column_name = N'custom_accent_hex'
                          AND new_value = N'#1B365D'
                          AND actor_user_id = ?
                        """)
                .params(districtId, adminId)
                .query(Integer.class)
                .single();
        assertThat(districtHexAudits).isGreaterThanOrEqualTo(1);

        Integer schoolHexAudits = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'schools'
                          AND record_id = ?
                          AND column_name = N'custom_accent_hex'
                          AND new_value = N'#7A1C24'
                          AND actor_user_id = ?
                        """)
                .params(schoolId, adminId)
                .query(Integer.class)
                .single();
        assertThat(schoolHexAudits).isGreaterThanOrEqualTo(1);

        Integer schoolLogoEtagAudits = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'schools'
                          AND record_id = ?
                          AND column_name = N'logo_etag'
                          AND new_value = ?
                          AND actor_user_id = ?
                        """)
                .params(schoolId, schoolEtag, adminId)
                .query(Integer.class)
                .single();
        assertThat(schoolLogoEtagAudits).isGreaterThanOrEqualTo(1);

        // Also upload a district logo to ensure districts logo_etag audit trigger fires and never logs logo_bytes
        byte[] districtPng = BrandingAssetValidator.generateFlatEmblemPng("#1B365D", "#0072C6", "FSD", true);
        ServiceResult<String> districtLogoRes = service.saveDistrictLogo(ds, adminId, districtPng);
        assertThat(districtLogoRes.ok()).isTrue();

        Integer districtLogoEtagAudits = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'districts'
                          AND record_id = ?
                          AND column_name = N'logo_etag'
                          AND new_value = ?
                          AND actor_user_id = ?
                        """)
                .params(districtId, districtLogoRes.value(), adminId)
                .query(Integer.class)
                .single();
        assertThat(districtLogoEtagAudits).isGreaterThanOrEqualTo(1);

        Integer rawLogoBytesAudits = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE column_name = N'logo_bytes'
                        """)
                .query(Integer.class)
                .single();
        assertThat(rawLogoBytesAudits).isZero();

        // Remove school logo cleanly
        assertThat(service.removeSchoolLogo(ds, adminId, schoolId).ok()).isTrue();
        assertThat(service.loadSchoolLogo(ds, schoolId)).isEmpty();
        SchoolSummary afterLogoRemoval = service.listSchools(ds, adminId).stream()
                .filter(s -> s.id() == schoolId)
                .findFirst()
                .orElseThrow();
        assertThat(afterLogoRemoval.hasLogo()).isFalse();
        assertThat(afterLogoRemoval.logoUrl()).isNull();
    }
}
