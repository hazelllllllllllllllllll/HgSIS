package org.hydrogen.domain.district;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneId;
import java.time.zone.ZoneRulesException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.district.DistrictSettingsModels.CampusSummary;
import org.hydrogen.domain.district.DistrictSettingsModels.DistrictProfile;
import org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology;
import org.hydrogen.domain.district.DistrictSettingsModels.LogoAsset;
import org.hydrogen.domain.district.DistrictSettingsModels.ModuleCatalogEntry;
import org.hydrogen.domain.district.DistrictSettingsModels.ModuleSwitchRow;
import org.hydrogen.domain.district.DistrictSettingsModels.SaveCampusCommand;
import org.hydrogen.domain.district.DistrictSettingsModels.SaveSchoolCommand;
import org.hydrogen.domain.district.DistrictSettingsModels.SchoolSummary;
import org.hydrogen.domain.district.DistrictSettingsModels.SettingsOverviewMetrics;
import org.hydrogen.domain.district.DistrictSettingsModels.ThemePaletteSnapshot;
import org.hydrogen.domain.district.DistrictSettingsModels.UpdateDistrictProfileCommand;
import org.hydrogen.domain.enrollment.Problem;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Domain service for District Profile &amp; Branding, Schools &amp; Campuses, and Module Switches ({@code V043}).
 *
 * <p>All reads and writes require the {@code district.settings} permission (default {@code district_admin}), and every
 * mutation flows through {@link ActorContextConnection} so SQL Server's set-based {@code dbo.record_changes} triggers
 * record {@code sis_actor_user_id}.
 */
public class DistrictSettingsService {

    private static final Pattern STATE_CODE_PATTERN = Pattern.compile("^[A-Z]{2}$");
    private static final Pattern ENTITY_CODE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,20}$");

    /** Returns {@code true} when {@code actorUserId} holds active {@code district.settings} permission. */
    public boolean hasSettingsAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds).sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments ura
                        JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                        JOIN dbo.users u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND u.status = N'active'
                          AND rp.permission_key = ?
                        """)
                .params(actorUserId, DistrictSettingsModels.PERM_DISTRICT_SETTINGS)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    public void requireSettingsAccess(DataSource ds, long actorUserId) {
        if (!hasSettingsAccess(ds, actorUserId)) {
            throw new SecurityException("Missing required permission: " + DistrictSettingsModels.PERM_DISTRICT_SETTINGS);
        }
    }

    // ---- Profile & Branding -----------------------------------------------------------------------------

    public DistrictProfile loadProfile(DataSource ds, long actorUserId) {
        requireSettingsAccess(ds, actorUserId);
        return queryDistrictProfile(JdbcClient.create(ds));
    }

    public SettingsOverviewMetrics loadOverviewMetrics(DataSource ds, long actorUserId) {
        requireSettingsAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        DistrictProfile profile = queryDistrictProfile(db);

        int activeSchools = intOrZero(db.sql("SELECT COUNT(*) FROM dbo.schools WHERE active = 1").query(Integer.class).single());
        int archivedSchools = intOrZero(db.sql("SELECT COUNT(*) FROM dbo.schools WHERE active = 0").query(Integer.class).single());
        int activeCampuses = intOrZero(db.sql("SELECT COUNT(*) FROM dbo.campuses").query(Integer.class).single());
        int activeStudents = intOrZero(db.sql("SELECT COUNT(*) FROM dbo.students WHERE status = N'active'").query(Integer.class).single());
        int enabledModules = intOrZero(db.sql("SELECT COUNT(*) FROM dbo.district_modules WHERE enabled = 1").query(Integer.class).single());
        int totalModules = intOrZero(db.sql("SELECT COUNT(*) FROM dbo.district_modules").query(Integer.class).single());
        String currentYear = db.sql("SELECT TOP (1) name FROM dbo.school_years WHERE is_current = 1 ORDER BY id DESC")
                .query(String.class).optional().orElse("Not set");

        return new SettingsOverviewMetrics(
                activeSchools,
                archivedSchools,
                activeCampuses,
                activeStudents,
                enabledModules,
                totalModules,
                currentYear,
                profile.accentLabel());
    }

    public ServiceResult<DistrictProfile> updateProfile(
            DataSource ds, long actorUserId, UpdateDistrictProfileCommand cmd) {
        requireSettingsAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");

        List<Problem> problems = new ArrayList<>();
        String name = trimToNull(cmd.name());
        String shortName = trimToNull(cmd.shortName());
        String stateDistrictCode = trimToNull(cmd.stateDistrictCode());
        String accentRaw = trimToNull(cmd.accentColor());
        String timeZone = trimToNull(cmd.timeZone());
        String streetLine1 = trimToNull(cmd.streetLine1());
        String city = trimToNull(cmd.city());
        String stateCode = trimToNull(cmd.stateCode());
        String postalCode = trimToNull(cmd.postalCode());
        String phone = trimToNull(cmd.phone());
        String websiteUrl = trimToNull(cmd.websiteUrl());
        String productEditionRaw = trimToNull(cmd.productEdition());
        String hostSisLabel = trimToNull(cmd.hostSisLabel());

        String productEdition = DistrictSettingsModels.EDITION_FULL_SIS;
        if (productEditionRaw != null) {
            String normalizedEdition = productEditionRaw.toLowerCase(Locale.ROOT);
            if (!DistrictSettingsModels.VALID_PRODUCT_EDITIONS.contains(normalizedEdition)) {
                problems.add(Problem.of("productEdition",
                        "Choose either Full SIS or MTSS Standalone."));
            } else {
                productEdition = normalizedEdition;
            }
        }
        if (hostSisLabel != null && hostSisLabel.length() > 80) {
            problems.add(Problem.of("hostSisLabel", "Host SIS label must be 80 characters or fewer."));
        }

        if (name == null) {
            problems.add(Problem.of("name", "Enter the district display name."));
        } else if (name.length() > 200) {
            problems.add(Problem.of("name", "District display name must be 200 characters or fewer."));
        }
        if (shortName != null && shortName.length() > 40) {
            problems.add(Problem.of("shortName", "Short header name must be 40 characters or fewer."));
        }
        if (stateDistrictCode != null && !ENTITY_CODE_PATTERN.matcher(stateDistrictCode).matches()) {
            problems.add(Problem.of("stateDistrictCode",
                    "State district code may use letters, digits, hyphens, or underscores (up to 20 characters)."));
        }

        String accent = accentRaw == null ? "blue" : accentRaw.toLowerCase(Locale.ROOT);
        if ("teal".equals(accent)) {
            problems.add(Problem.of("accentColor",
                    "Teal is reserved exclusively for Tier-3 confidential records. Choose another school accent color."));
        } else if (!DistrictSettingsModels.VALID_ACCENT_KEYS.contains(accent)) {
            problems.add(Problem.of("accentColor", "Choose one of the supported school accent colors."));
        }

        BrandingColorMath.HexValidationResult customHexCheck =
                BrandingColorMath.validateCustomHex(cmd.customAccentHex());
        if (!customHexCheck.valid()) {
            problems.add(Problem.of("customAccentHex", customHexCheck.errorMessage()));
        }
        String customAccentHex = customHexCheck.normalizedHex();

        if (timeZone == null) {
            timeZone = "America/Detroit";
        } else if (timeZone.length() > 64) {
            problems.add(Problem.of("timeZone", "Time zone identifier is too long."));
        } else {
            try {
                ZoneId.of(timeZone);
            } catch (ZoneRulesException e) {
                problems.add(Problem.of("timeZone", "Enter a valid IANA time zone such as America/Detroit."));
            }
        }

        if (streetLine1 != null && streetLine1.length() > 200) {
            problems.add(Problem.of("streetLine1", "Street address must be 200 characters or fewer."));
        }
        if (city != null && city.length() > 100) {
            problems.add(Problem.of("city", "City must be 100 characters or fewer."));
        }
        if (stateCode != null) {
            stateCode = stateCode.toUpperCase(Locale.ROOT);
            if (!STATE_CODE_PATTERN.matcher(stateCode).matches()) {
                problems.add(Problem.of("stateCode", "State code must be a two-letter USPS abbreviation (for example MI)."));
            }
        }
        if (postalCode != null && postalCode.length() > 20) {
            problems.add(Problem.of("postalCode", "Postal code must be 20 characters or fewer."));
        }
        if (phone != null && phone.length() > 30) {
            problems.add(Problem.of("phone", "Phone number must be 30 characters or fewer."));
        }
        if (websiteUrl != null) {
            if (websiteUrl.length() > 300) {
                problems.add(Problem.of("websiteUrl", "Website URL must be 300 characters or fewer."));
            } else {
                String lower = websiteUrl.toLowerCase(Locale.ROOT);
                if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
                    problems.add(Problem.of("websiteUrl", "Website URL must start with https:// or http://."));
                }
            }
        }

        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        final String fName = name;
        final String fShort = shortName;
        final String fStateDistCode = stateDistrictCode;
        final String fAccent = accent;
        final String fTz = timeZone;
        final String fStreet = streetLine1;
        final String fCity = city;
        final String fState = stateCode;
        final String fZip = postalCode;
        final String fPhone = phone;
        final String fWeb = websiteUrl;
        final String fProductEdition = productEdition;
        final String fHostSisLabel = hostSisLabel;
        final String fCustomHex = customAccentHex;

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                long districtId = requireDistrictId(conn);
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.districts
                           SET name = ?,
                               short_name = ?,
                               state_district_code = ?,
                               accent_color = ?,
                               custom_accent_hex = ?,
                               time_zone = ?,
                               street_line_1 = ?,
                               city = ?,
                               state_code = ?,
                               postal_code = ?,
                               phone = ?,
                               website_url = ?,
                               product_edition = ?,
                               host_sis_label = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setString(1, fName);
                    setNullableString(ps, 2, fShort);
                    setNullableString(ps, 3, fStateDistCode);
                    ps.setString(4, fAccent);
                    setNullableString(ps, 5, fCustomHex);
                    ps.setString(6, fTz);
                    setNullableString(ps, 7, fStreet);
                    setNullableString(ps, 8, fCity);
                    setNullableString(ps, 9, fState);
                    setNullableString(ps, 10, fZip);
                    setNullableString(ps, 11, fPhone);
                    setNullableString(ps, 12, fWeb);
                    ps.setString(13, fProductEdition);
                    setNullableString(ps, 14, fHostSisLabel);
                    ps.setLong(15, districtId);
                    ps.executeUpdate();
                } catch (SQLException e) {
                    if (!isInvalidColumnError(e)) {
                        throw e;
                    }
                    // Graceful fallback for pre-V102/pre-V097 test databases
                    try (PreparedStatement fallback = conn.prepareStatement("""
                            UPDATE dbo.districts
                               SET name = ?,
                                   short_name = ?,
                                   state_district_code = ?,
                                   accent_color = ?,
                                   time_zone = ?,
                                   street_line_1 = ?,
                                   city = ?,
                                   state_code = ?,
                                   postal_code = ?,
                                   phone = ?,
                                   website_url = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                            """)) {
                        fallback.setString(1, fName);
                        setNullableString(fallback, 2, fShort);
                        setNullableString(fallback, 3, fStateDistCode);
                        fallback.setString(4, fAccent);
                        fallback.setString(5, fTz);
                        setNullableString(fallback, 6, fStreet);
                        setNullableString(fallback, 7, fCity);
                        setNullableString(fallback, 8, fState);
                        setNullableString(fallback, 9, fZip);
                        setNullableString(fallback, 10, fPhone);
                        setNullableString(fallback, 11, fWeb);
                        fallback.setLong(12, districtId);
                        fallback.executeUpdate();
                    }
                }
            });
            return ServiceResult.ok(queryDistrictProfile(JdbcClient.create(ds)));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update district profile", e);
        }
    }

    // ---- District & School Logo Uploads + Public Branding Lookups (V102) -------------------------------

    public ServiceResult<String> saveDistrictLogo(DataSource ds, long actorUserId, byte[] rawBytes) {
        requireSettingsAccess(ds, actorUserId);
        BrandingAssetValidator.ValidatedLogo logo;
        try {
            logo = BrandingAssetValidator.validateLogo(rawBytes);
        } catch (IllegalArgumentException ex) {
            return ServiceResult.failed("logo", ex.getMessage());
        }
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                long districtId = requireDistrictId(conn);
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.districts
                           SET logo_bytes = ?,
                               logo_content_type = ?,
                               logo_etag = ?,
                               logo_updated_at = SYSUTCDATETIME(),
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setBytes(1, logo.bytes());
                    ps.setString(2, logo.contentType());
                    ps.setString(3, logo.etag());
                    ps.setLong(4, districtId);
                    ps.executeUpdate();
                }
            });
            return ServiceResult.ok(logo.etag());
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save district logo", e);
        }
    }

    public ServiceResult<Void> removeDistrictLogo(DataSource ds, long actorUserId) {
        requireSettingsAccess(ds, actorUserId);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                long districtId = requireDistrictId(conn);
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.districts
                           SET logo_bytes = NULL,
                               logo_content_type = NULL,
                               logo_etag = NULL,
                               logo_updated_at = NULL,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setLong(1, districtId);
                    ps.executeUpdate();
                }
            });
            return ServiceResult.ok(null);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to remove district logo", e);
        }
    }

    public ServiceResult<String> saveSchoolLogo(DataSource ds, long actorUserId, long schoolId, byte[] rawBytes) {
        requireSettingsAccess(ds, actorUserId);
        if (!schoolExists(ds, schoolId)) {
            return ServiceResult.failed("school", "School not found.");
        }
        BrandingAssetValidator.ValidatedLogo logo;
        try {
            logo = BrandingAssetValidator.validateLogo(rawBytes);
        } catch (IllegalArgumentException ex) {
            return ServiceResult.failed("logo", ex.getMessage());
        }
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.schools
                           SET logo_bytes = ?,
                               logo_content_type = ?,
                               logo_etag = ?,
                               logo_updated_at = SYSUTCDATETIME(),
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setBytes(1, logo.bytes());
                    ps.setString(2, logo.contentType());
                    ps.setString(3, logo.etag());
                    ps.setLong(4, schoolId);
                    ps.executeUpdate();
                }
            });
            return ServiceResult.ok(logo.etag());
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save school logo", e);
        }
    }

    public ServiceResult<Void> removeSchoolLogo(DataSource ds, long actorUserId, long schoolId) {
        requireSettingsAccess(ds, actorUserId);
        if (!schoolExists(ds, schoolId)) {
            return ServiceResult.failed("school", "School not found.");
        }
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.schools
                           SET logo_bytes = NULL,
                               logo_content_type = NULL,
                               logo_etag = NULL,
                               logo_updated_at = NULL,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setLong(1, schoolId);
                    ps.executeUpdate();
                }
            });
            return ServiceResult.ok(null);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to remove school logo", e);
        }
    }

    /** Public read-only loader for {@code GET /branding/district/logo}. */
    public Optional<LogoAsset> loadDistrictLogo(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        try {
            return JdbcClient.create(ds).sql("""
                            SELECT TOP (1) logo_bytes, logo_content_type, logo_etag, logo_updated_at
                            FROM dbo.districts
                            WHERE logo_bytes IS NOT NULL AND logo_content_type IS NOT NULL
                            ORDER BY id ASC
                            """)
                    .query((rs, rowNum) -> {
                        byte[] bytes = rs.getBytes("logo_bytes");
                        String ct = rs.getString("logo_content_type");
                        String etag = rs.getString("logo_etag");
                        Timestamp ts = rs.getTimestamp("logo_updated_at");
                        if (bytes == null || bytes.length == 0 || ct == null) {
                            return null;
                        }
                        return new LogoAsset(bytes, ct, etag, ts == null ? null : ts.toInstant());
                    })
                    .optional()
                    .filter(Objects::nonNull);
        } catch (RuntimeException ex) {
            if (isInvalidColumnError(ex)) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    /** Public read-only loader for {@code GET /branding/schools/{schoolId}/logo}. */
    public Optional<LogoAsset> loadSchoolLogo(DataSource ds, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId <= 0) {
            return Optional.empty();
        }
        try {
            return JdbcClient.create(ds).sql("""
                            SELECT logo_bytes, logo_content_type, logo_etag, logo_updated_at
                            FROM dbo.schools
                            WHERE id = ? AND logo_bytes IS NOT NULL AND logo_content_type IS NOT NULL
                            """)
                    .param(schoolId)
                    .query((rs, rowNum) -> {
                        byte[] bytes = rs.getBytes("logo_bytes");
                        String ct = rs.getString("logo_content_type");
                        String etag = rs.getString("logo_etag");
                        Timestamp ts = rs.getTimestamp("logo_updated_at");
                        if (bytes == null || bytes.length == 0 || ct == null) {
                            return null;
                        }
                        return new LogoAsset(bytes, ct, etag, ts == null ? null : ts.toInstant());
                    })
                    .optional()
                    .filter(Objects::nonNull);
        } catch (RuntimeException ex) {
            if (isInvalidColumnError(ex)) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    /** Public read-only loader for {@code GET /branding/theme.css}. */
    public ThemePaletteSnapshot loadThemePaletteSnapshot(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        try {
            JdbcClient db = JdbcClient.create(ds);
            String districtHex = db.sql("SELECT TOP (1) custom_accent_hex FROM dbo.districts ORDER BY id ASC")
                    .query(String.class)
                    .optional()
                    .map(DistrictSettingsService::trimToNull)
                    .orElse(null);

            Map<Long, String> schoolHexes = new LinkedHashMap<>();
            db.sql("""
                            SELECT id, custom_accent_hex
                            FROM dbo.schools
                            WHERE active = 1 AND custom_accent_hex IS NOT NULL
                            ORDER BY id ASC
                            """)
                    .query((rs, rowNum) -> {
                        String hex = trimToNull(rs.getString("custom_accent_hex"));
                        if (hex != null) {
                            schoolHexes.put(rs.getLong("id"), hex);
                        }
                        return null;
                    })
                    .list();

            String version = BrandingColorMath.computeThemeVersion(districtHex, schoolHexes);
            return new ThemePaletteSnapshot(districtHex, schoolHexes, version);
        } catch (RuntimeException ex) {
            if (isInvalidColumnError(ex)) {
                return ThemePaletteSnapshot.EMPTY;
            }
            throw ex;
        }
    }

    public DistrictTerminology loadTerminology(DataSource ds, long actorUserId) {
        requireSettingsAccess(ds, actorUserId);
        try {
            String raw = JdbcClient.create(ds)
                    .sql("SELECT TOP (1) terminology_json FROM dbo.districts ORDER BY id ASC")
                    .query(String.class)
                    .optional()
                    .orElse(null);
            return DistrictTerminology.fromJson(raw);
        } catch (Exception e) {
            return DistrictTerminology.DEFAULT;
        }
    }

    public ServiceResult<DistrictTerminology> updateTerminology(
            DataSource ds,
            long actorUserId,
            String buildingSingular,
            String markingPeriodSingular,
            String localIdLabel,
            String stateIdLabel,
            String guardianLabel,
            String homeroomLabel) {
        requireSettingsAccess(ds, actorUserId);
        List<Problem> problems = new ArrayList<>();
        String bSing = cleanTerm(buildingSingular, DistrictTerminology.DEFAULT.buildingSingular(), "buildingSingular", "Building / track label", problems);
        String mSing = cleanTerm(markingPeriodSingular, DistrictTerminology.DEFAULT.markingPeriodSingular(), "markingPeriodSingular", "Marking period label", problems);
        String lId = cleanTerm(localIdLabel, DistrictTerminology.DEFAULT.localIdLabel(), "localIdLabel", "Local ID label", problems);
        String sId = cleanTerm(stateIdLabel, DistrictTerminology.DEFAULT.stateIdLabel(), "stateIdLabel", "State ID label", problems);
        String guard = cleanTerm(guardianLabel, DistrictTerminology.DEFAULT.guardianLabel(), "guardianLabel", "Parent / guardian label", problems);
        String home = cleanTerm(homeroomLabel, DistrictTerminology.DEFAULT.homeroomLabel(), "homeroomLabel", "Homeroom label", problems);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }
        String bPlur = resolvePlural(bSing, DistrictSettingsModels.BUILDING_LABEL_PRESETS);
        String mPlur = resolvePlural(mSing, DistrictSettingsModels.MARKING_PERIOD_PRESETS);
        DistrictTerminology updated = new DistrictTerminology(bSing, bPlur, mSing, mPlur, lId, sId, guard, home);
        String json = updated.toJson();
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                long districtId = requireDistrictId(conn);
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.districts SET terminology_json = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")) {
                    ps.setString(1, json);
                    ps.setLong(2, districtId);
                    ps.executeUpdate();
                }
            });
            return ServiceResult.ok(updated);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update district terminology", e);
        }
    }

    private static String cleanTerm(String raw, String fallback, String field, String title, List<Problem> problems) {
        String val = trimToNull(raw);
        if (val == null) {
            return fallback;
        }
        if (val.length() > 32) {
            problems.add(Problem.of(field, title + " must be 32 characters or fewer."));
            return fallback;
        }
        return val;
    }

    private static String resolvePlural(String singular, List<DistrictSettingsModels.TerminologyOption> presets) {
        for (var opt : presets) {
            if (opt.value().equalsIgnoreCase(singular)) {
                return opt.plural();
            }
        }
        return singular.endsWith("s") ? singular + "es" : singular + "s";
    }

    // ---- Schools & Buildings ----------------------------------------------------------------------------

    public List<SchoolSummary> listSchools(DataSource ds, long actorUserId) {
        requireSettingsAccess(ds, actorUserId);
        try {
            return JdbcClient.create(ds).sql("""
                            SELECT s.id,
                                   s.name,
                                   s.entity_type,
                                   s.state_school_code,
                                   s.campus_id,
                                   c.name AS campus_name,
                                   s.active,
                                   s.lms_enabled,
                                   s.track_label,
                                   s.accent_color,
                                   s.custom_accent_hex,
                                   s.short_name,
                                   s.mascot_name,
                                   s.logo_etag,
                                   s.logo_updated_at,
                                   (SELECT COUNT(*)
                                    FROM dbo.enrollments e
                                    JOIN dbo.students st ON st.id = e.student_id
                                    WHERE e.school_id = s.id AND e.end_date IS NULL AND st.status = N'active') AS active_students,
                                   (SELECT COUNT(DISTINCT ura.user_id)
                                    FROM dbo.user_role_assignments ura
                                    WHERE ura.school_id = s.id AND ura.active = 1) AS assigned_staff
                            FROM dbo.schools s
                            LEFT JOIN dbo.campuses c ON c.id = s.campus_id
                            ORDER BY s.active DESC, s.name ASC, s.id ASC
                            """)
                    .query((rs, rowNum) -> {
                        long campusRaw = rs.getLong("campus_id");
                        Long campusId = rs.wasNull() ? null : campusRaw;
                        Timestamp logoTs = rs.getTimestamp("logo_updated_at");
                        return new SchoolSummary(
                                rs.getLong("id"),
                                rs.getString("name"),
                                rs.getString("entity_type"),
                                rs.getString("state_school_code"),
                                campusId,
                                rs.getString("campus_name"),
                                rs.getBoolean("active"),
                                rs.getInt("active_students"),
                                rs.getInt("assigned_staff"),
                                rs.getBoolean("lms_enabled"),
                                rs.getString("track_label"),
                                trimToNull(rs.getString("accent_color")),
                                trimToNull(rs.getString("custom_accent_hex")),
                                trimToNull(rs.getString("short_name")),
                                trimToNull(rs.getString("mascot_name")),
                                trimToNull(rs.getString("logo_etag")),
                                logoTs == null ? null : logoTs.toInstant());
                    })
                    .list();
        } catch (RuntimeException ex) {
            if (!isInvalidColumnError(ex)) {
                throw ex;
            }
            return JdbcClient.create(ds).sql("""
                            SELECT s.id,
                                   s.name,
                                   s.entity_type,
                                   s.state_school_code,
                                   s.campus_id,
                                   c.name AS campus_name,
                                   s.active,
                                   s.lms_enabled,
                                   s.track_label,
                                   (SELECT COUNT(*)
                                    FROM dbo.enrollments e
                                    JOIN dbo.students st ON st.id = e.student_id
                                    WHERE e.school_id = s.id AND e.end_date IS NULL AND st.status = N'active') AS active_students,
                                   (SELECT COUNT(DISTINCT ura.user_id)
                                    FROM dbo.user_role_assignments ura
                                    WHERE ura.school_id = s.id AND ura.active = 1) AS assigned_staff
                            FROM dbo.schools s
                            LEFT JOIN dbo.campuses c ON c.id = s.campus_id
                            ORDER BY s.active DESC, s.name ASC, s.id ASC
                            """)
                    .query((rs, rowNum) -> {
                        long campusRaw = rs.getLong("campus_id");
                        Long campusId = rs.wasNull() ? null : campusRaw;
                        return new SchoolSummary(
                                rs.getLong("id"),
                                rs.getString("name"),
                                rs.getString("entity_type"),
                                rs.getString("state_school_code"),
                                campusId,
                                rs.getString("campus_name"),
                                rs.getBoolean("active"),
                                rs.getInt("active_students"),
                                rs.getInt("assigned_staff"),
                                rs.getBoolean("lms_enabled"),
                                rs.getString("track_label"));
                    })
                    .list();
        }
    }

    public ServiceResult<Long> createSchool(DataSource ds, long actorUserId, SaveSchoolCommand cmd) {
        requireSettingsAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");
        List<Problem> problems = validateSchoolCommand(ds, null, cmd);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        String name = cmd.name().trim();
        String entityType = normalizeEntityType(cmd.entityType());
        String stateCode = trimToNull(cmd.stateSchoolCode());
        Long campusId = cmd.campusId();
        String accentColor = normalizeSchoolAccentOrNull(cmd.accentColor());
        String customAccentHex = BrandingColorMath.validateCustomHex(cmd.customAccentHex()).normalizedHex();
        String shortName = trimToNull(cmd.shortName());
        String mascotName = trimToNull(cmd.mascotName());

        try {
            long id = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                long districtId = requireDistrictId(conn);
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.schools (
                            district_id, name, entity_type, state_school_code, campus_id,
                            accent_color, custom_accent_hex, short_name, mascot_name, active
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, districtId);
                    ps.setString(2, name);
                    ps.setString(3, entityType);
                    setNullableString(ps, 4, stateCode);
                    setNullableLong(ps, 5, campusId);
                    setNullableString(ps, 6, accentColor);
                    setNullableString(ps, 7, customAccentHex);
                    setNullableString(ps, 8, shortName);
                    setNullableString(ps, 9, mascotName);
                    return readInsertedBigInt(ps);
                } catch (SQLException e) {
                    if (!isInvalidColumnError(e)) {
                        throw e;
                    }
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code, campus_id, active)
                            VALUES (?, ?, ?, ?, ?, 1)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setLong(1, districtId);
                        ps.setString(2, name);
                        ps.setString(3, entityType);
                        setNullableString(ps, 4, stateCode);
                        setNullableLong(ps, 5, campusId);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            if (keys.next()) {
                                return keys.getLong(1);
                            }
                        }
                    }
                    throw new IllegalStateException("School insert did not return a generated key");
                }
            });
            return ServiceResult.ok(id);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create school", e);
        }
    }

    public ServiceResult<Void> updateSchool(DataSource ds, long actorUserId, long schoolId, SaveSchoolCommand cmd) {
        requireSettingsAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");
        if (!schoolExists(ds, schoolId)) {
            return ServiceResult.failed("school", "School not found.");
        }
        List<Problem> problems = validateSchoolCommand(ds, schoolId, cmd);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        String name = cmd.name().trim();
        String entityType = normalizeEntityType(cmd.entityType());
        String stateCode = trimToNull(cmd.stateSchoolCode());
        Long campusId = cmd.campusId();
        String accentColor = normalizeSchoolAccentOrNull(cmd.accentColor());
        String customAccentHex = BrandingColorMath.validateCustomHex(cmd.customAccentHex()).normalizedHex();
        String shortName = trimToNull(cmd.shortName());
        String mascotName = trimToNull(cmd.mascotName());

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.schools
                           SET name = ?,
                               entity_type = ?,
                               state_school_code = ?,
                               campus_id = ?,
                               accent_color = ?,
                               custom_accent_hex = ?,
                               short_name = ?,
                               mascot_name = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setString(1, name);
                    ps.setString(2, entityType);
                    setNullableString(ps, 3, stateCode);
                    setNullableLong(ps, 4, campusId);
                    setNullableString(ps, 5, accentColor);
                    setNullableString(ps, 6, customAccentHex);
                    setNullableString(ps, 7, shortName);
                    setNullableString(ps, 8, mascotName);
                    ps.setLong(9, schoolId);
                    ps.executeUpdate();
                } catch (SQLException e) {
                    if (!isInvalidColumnError(e)) {
                        throw e;
                    }
                    try (PreparedStatement fallback = conn.prepareStatement("""
                            UPDATE dbo.schools
                               SET name = ?,
                                   entity_type = ?,
                                   state_school_code = ?,
                                   campus_id = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                            """)) {
                        fallback.setString(1, name);
                        fallback.setString(2, entityType);
                        setNullableString(fallback, 3, stateCode);
                        setNullableLong(fallback, 4, campusId);
                        fallback.setLong(5, schoolId);
                        fallback.executeUpdate();
                    }
                }
            });
            return ServiceResult.ok(null);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update school", e);
        }
    }

    public ServiceResult<Void> setSchoolActive(DataSource ds, long actorUserId, long schoolId, boolean active) {
        requireSettingsAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        Boolean current = db.sql("SELECT active FROM dbo.schools WHERE id = ?")
                .param(schoolId).query(Boolean.class).optional().orElse(null);
        if (current == null) {
            return ServiceResult.failed("school", "School not found.");
        }
        if (!active && Boolean.TRUE.equals(current)) {
            int activeCount = intOrZero(db.sql("SELECT COUNT(*) FROM dbo.schools WHERE active = 1")
                    .query(Integer.class).single());
            if (activeCount <= 1) {
                return ServiceResult.failed("school",
                        "Cannot archive the only active school in the district. Add or reactivate another school first.");
            }
        }
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.schools
                           SET active = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setBoolean(1, active);
                    ps.setLong(2, schoolId);
                    ps.executeUpdate();
                }
            });
            return ServiceResult.ok(null);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update school status", e);
        }
    }

    // ---- Campuses ---------------------------------------------------------------------------------------

    public List<CampusSummary> listCampuses(DataSource ds, long actorUserId) {
        requireSettingsAccess(ds, actorUserId);
        return JdbcClient.create(ds).sql("""
                        SELECT c.id,
                               c.name,
                               c.passing_minutes,
                               c.tsdl_reporting_mode,
                               (SELECT COUNT(*) FROM dbo.schools s WHERE s.campus_id = c.id) AS school_count
                        FROM dbo.campuses c
                        ORDER BY c.name ASC, c.id ASC
                        """)
                .query((rs, rowNum) -> {
                    int passingRaw = rs.getInt("passing_minutes");
                    Integer passing = rs.wasNull() ? null : passingRaw;
                    return new CampusSummary(
                            rs.getLong("id"),
                            rs.getString("name"),
                            passing,
                            rs.getString("tsdl_reporting_mode"),
                            rs.getInt("school_count"));
                })
                .list();
    }

    public ServiceResult<Long> createCampus(DataSource ds, long actorUserId, SaveCampusCommand cmd) {
        requireSettingsAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");
        List<Problem> problems = validateCampusCommand(cmd);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        String name = cmd.name().trim();
        Integer passing = cmd.passingMinutes();
        String tsdl = trimToNull(cmd.tsdlReportingMode());

        try {
            long id = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                long districtId = requireDistrictId(conn);
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.campuses (district_id, name, passing_minutes, tsdl_reporting_mode)
                        VALUES (?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, districtId);
                    ps.setString(2, name);
                    setNullableSmallInt(ps, 3, passing);
                    setNullableString(ps, 4, tsdl);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (keys.next()) {
                            return keys.getLong(1);
                        }
                    }
                }
                throw new IllegalStateException("Campus insert did not return a generated key");
            });
            return ServiceResult.ok(id);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create campus", e);
        }
    }

    public ServiceResult<Void> updateCampus(DataSource ds, long actorUserId, long campusId, SaveCampusCommand cmd) {
        requireSettingsAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");
        if (!campusExists(ds, campusId)) {
            return ServiceResult.failed("campus", "Campus not found.");
        }
        List<Problem> problems = validateCampusCommand(cmd);
        if (!problems.isEmpty()) {
            return ServiceResult.failed(problems);
        }

        String name = cmd.name().trim();
        Integer passing = cmd.passingMinutes();
        String tsdl = trimToNull(cmd.tsdlReportingMode());

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.campuses
                           SET name = ?,
                               passing_minutes = ?,
                               tsdl_reporting_mode = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setString(1, name);
                    setNullableSmallInt(ps, 2, passing);
                    setNullableString(ps, 3, tsdl);
                    ps.setLong(4, campusId);
                    ps.executeUpdate();
                }
            });
            return ServiceResult.ok(null);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update campus", e);
        }
    }

    // ---- Module Switches --------------------------------------------------------------------------------

    public List<ModuleSwitchRow> listModules(DataSource ds, long actorUserId) {
        requireSettingsAccess(ds, actorUserId);
        try {
            return JdbcClient.create(ds).sql("""
                            SELECT m.module_key,
                                   m.enabled,
                                   m.licensed,
                                   m.bundle_key,
                                   m.updated_at,
                                   u.display_name AS updated_by_name
                            FROM dbo.district_modules m
                            LEFT JOIN dbo.users u ON u.id = m.updated_by_user_id
                            ORDER BY m.module_key ASC
                            """)
                    .query((rs, rowNum) -> {
                        String key = rs.getString("module_key");
                        ModuleCatalogEntry meta = DistrictSettingsModels.describeModule(key);
                        Timestamp ts = rs.getTimestamp("updated_at");
                        return new ModuleSwitchRow(
                                key,
                                meta.label(),
                                meta.category(),
                                meta.description(),
                                rs.getBoolean("enabled"),
                                rs.getString("updated_by_name"),
                                ts == null ? null : ts.toInstant(),
                                rs.getBoolean("licensed"),
                                trimToNull(rs.getString("bundle_key")));
                    })
                    .list();
        } catch (RuntimeException ex) {
            if (!isInvalidColumnError(ex)) {
                throw ex;
            }
            return JdbcClient.create(ds).sql("""
                            SELECT m.module_key,
                                   m.enabled,
                                   m.updated_at,
                                   u.display_name AS updated_by_name
                            FROM dbo.district_modules m
                            LEFT JOIN dbo.users u ON u.id = m.updated_by_user_id
                            ORDER BY m.module_key ASC
                            """)
                    .query((rs, rowNum) -> {
                        String key = rs.getString("module_key");
                        ModuleCatalogEntry meta = DistrictSettingsModels.describeModule(key);
                        Timestamp ts = rs.getTimestamp("updated_at");
                        return new ModuleSwitchRow(
                                key,
                                meta.label(),
                                meta.category(),
                                meta.description(),
                                rs.getBoolean("enabled"),
                                rs.getString("updated_by_name"),
                                ts == null ? null : ts.toInstant());
                    })
                    .list();
        }
    }

    /** Returns only vendor-licensed modules for District Settings -> Enabled Features (zero leakage of unpaid modules). */
    public List<ModuleSwitchRow> listLicensedModules(DataSource ds, long actorUserId) {
        return listModules(ds, actorUserId).stream()
                .filter(ModuleSwitchRow::licensed)
                .toList();
    }

    public ServiceResult<Boolean> setModuleEnabled(
            DataSource ds, long actorUserId, String moduleKey, boolean enabled) {
        requireSettingsAccess(ds, actorUserId);
        String key = trimToNull(moduleKey);
        if (key == null) {
            return ServiceResult.failed("moduleKey", "Module key is required.");
        }
        String normalized = key.toLowerCase(Locale.ROOT);
        JdbcClient db = JdbcClient.create(ds);
        Boolean licensedFlag = null;
        try {
            licensedFlag = db.sql("SELECT licensed FROM dbo.district_modules WHERE module_key = ?")
                    .param(normalized)
                    .query(Boolean.class)
                    .optional()
                    .orElse(null);
        } catch (RuntimeException ex) {
            if (!isInvalidColumnError(ex)) {
                throw ex;
            }
            Long exists = db.sql("SELECT COUNT(*) FROM dbo.district_modules WHERE module_key = ?")
                    .param(normalized)
                    .query(Long.class)
                    .single();
            if (exists != null && exists > 0) {
                licensedFlag = Boolean.TRUE;
            }
        }
        if (licensedFlag == null) {
            return ServiceResult.failed("moduleKey", "Unknown module: " + normalized);
        }
        if (!licensedFlag) {
            return ServiceResult.failed("moduleKey",
                    "This module is not included in your district's active license package.");
        }
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                int rows;
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_modules
                           SET enabled = ?,
                               updated_by_user_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE module_key = ?
                           AND licensed = 1
                        """)) {
                    ps.setBoolean(1, enabled);
                    ps.setLong(2, actorUserId);
                    ps.setString(3, normalized);
                    rows = ps.executeUpdate();
                } catch (SQLException ex) {
                    if (!isInvalidColumnError(ex)) {
                        throw ex;
                    }
                    try (PreparedStatement fallback = conn.prepareStatement("""
                            UPDATE dbo.district_modules
                               SET enabled = ?,
                                   updated_by_user_id = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE module_key = ?
                            """)) {
                        fallback.setBoolean(1, enabled);
                        fallback.setLong(2, actorUserId);
                        fallback.setString(3, normalized);
                        rows = fallback.executeUpdate();
                    }
                }
                if (rows > 0) {
                    List<String> aliases = ModuleEntitlementService.LEGACY_KEY_ALIASES.get(normalized);
                    if (aliases != null) {
                        for (String alias : aliases) {
                            try (PreparedStatement aps = conn.prepareStatement("""
                                    UPDATE dbo.district_modules
                                       SET enabled = ?,
                                           updated_by_user_id = ?,
                                           updated_at = SYSUTCDATETIME()
                                     WHERE module_key = ?
                                    """)) {
                                aps.setBoolean(1, enabled);
                                aps.setLong(2, actorUserId);
                                aps.setString(3, alias);
                                aps.executeUpdate();
                            }
                        }
                    }
                }
                return rows;
            });
            if (updated == 0) {
                return ServiceResult.failed("moduleKey",
                        "This module is not included in your district's active license package.");
            }
            return ServiceResult.ok(enabled);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update district module switch", e);
        }
    }

    // ---- Internal Helpers -------------------------------------------------------------------------------

    private DistrictProfile queryDistrictProfile(JdbcClient db) {
        try {
            return db.sql("""
                            SELECT TOP (1)
                                   id, slug, name, short_name, state_district_code, accent_color,
                                   custom_accent_hex, logo_etag, logo_updated_at,
                                   time_zone, street_line_1, city, state_code, postal_code,
                                   phone, website_url, updated_at, product_edition, host_sis_label
                            FROM dbo.districts
                            ORDER BY id ASC
                            """)
                    .query((rs, rowNum) -> {
                        Timestamp ts = rs.getTimestamp("updated_at");
                        Timestamp logoTs = rs.getTimestamp("logo_updated_at");
                        String stateCode = rs.getString("state_code");
                        return new DistrictProfile(
                                rs.getLong("id"),
                                rs.getString("slug"),
                                rs.getString("name"),
                                rs.getString("short_name"),
                                rs.getString("state_district_code"),
                                DistrictSettingsModels.normalizeAccentColor(rs.getString("accent_color")),
                                rs.getString("time_zone"),
                                rs.getString("street_line_1"),
                                rs.getString("city"),
                                stateCode == null ? null : stateCode.trim(),
                                rs.getString("postal_code"),
                                rs.getString("phone"),
                                rs.getString("website_url"),
                                ts == null ? null : ts.toInstant(),
                                DistrictSettingsModels.normalizeProductEdition(rs.getString("product_edition")),
                                trimToNull(rs.getString("host_sis_label")),
                                trimToNull(rs.getString("custom_accent_hex")),
                                trimToNull(rs.getString("logo_etag")),
                                logoTs == null ? null : logoTs.toInstant());
                    })
                    .optional()
                    .orElseThrow(() -> new IllegalStateException("District row missing from dbo.districts"));
        } catch (RuntimeException ex) {
            if (!isInvalidColumnError(ex)) {
                throw ex;
            }
            // Graceful fallback for pre-V102/pre-V097 test databases
            return db.sql("""
                            SELECT TOP (1)
                                   id, slug, name, short_name, state_district_code, accent_color,
                                   time_zone, street_line_1, city, state_code, postal_code,
                                   phone, website_url, updated_at
                            FROM dbo.districts
                            ORDER BY id ASC
                            """)
                    .query((rs, rowNum) -> {
                        Timestamp ts = rs.getTimestamp("updated_at");
                        String stateCode = rs.getString("state_code");
                        return new DistrictProfile(
                                rs.getLong("id"),
                                rs.getString("slug"),
                                rs.getString("name"),
                                rs.getString("short_name"),
                                rs.getString("state_district_code"),
                                DistrictSettingsModels.normalizeAccentColor(rs.getString("accent_color")),
                                rs.getString("time_zone"),
                                rs.getString("street_line_1"),
                                rs.getString("city"),
                                stateCode == null ? null : stateCode.trim(),
                                rs.getString("postal_code"),
                                rs.getString("phone"),
                                rs.getString("website_url"),
                                ts == null ? null : ts.toInstant(),
                                DistrictSettingsModels.EDITION_FULL_SIS,
                                null);
                    })
                    .optional()
                    .orElseThrow(() -> new IllegalStateException("District row missing from dbo.districts"));
        }
    }

    private static boolean isInvalidColumnError(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == 207) {
                return true;
            }
        }
        return false;
    }

    private List<Problem> validateSchoolCommand(DataSource ds, Long editingSchoolId, SaveSchoolCommand cmd) {
        List<Problem> problems = new ArrayList<>();
        String name = trimToNull(cmd.name());
        String entityType = normalizeEntityType(cmd.entityType());
        String stateCode = trimToNull(cmd.stateSchoolCode());

        if (name == null) {
            problems.add(Problem.of("name", "Enter the school or building name."));
        } else if (name.length() > 200) {
            problems.add(Problem.of("name", "School name must be 200 characters or fewer."));
        }
        if (!DistrictSettingsModels.VALID_ENTITY_TYPES.contains(entityType)) {
            problems.add(Problem.of("entityType", "Choose a valid building entity type."));
        }
        if (stateCode != null) {
            if (!ENTITY_CODE_PATTERN.matcher(stateCode).matches()) {
                problems.add(Problem.of("stateSchoolCode",
                        "State building code may use letters, digits, hyphens, or underscores (up to 20 characters)."));
            } else {
                Long dup = editingSchoolId == null
                        ? JdbcClient.create(ds)
                                .sql("SELECT COUNT(*) FROM dbo.schools WHERE state_school_code = ?")
                                .param(stateCode).query(Long.class).single()
                        : JdbcClient.create(ds)
                                .sql("SELECT COUNT(*) FROM dbo.schools WHERE state_school_code = ? AND id <> ?")
                                .params(stateCode, editingSchoolId).query(Long.class).single();
                if (dup != null && dup > 0) {
                    problems.add(Problem.of("stateSchoolCode",
                            "Another building already uses state code " + stateCode + "."));
                }
            }
        }
        if (cmd.campusId() != null && !campusExists(ds, cmd.campusId())) {
            problems.add(Problem.of("campusId", "Selected campus does not exist."));
        }
        String accentRaw = trimToNull(cmd.accentColor());
        if (accentRaw != null && !"inherit".equalsIgnoreCase(accentRaw)) {
            String lower = accentRaw.toLowerCase(Locale.ROOT);
            if ("teal".equals(lower)) {
                problems.add(Problem.of("accentColor",
                        "Teal is reserved exclusively for Tier-3 confidential records. Choose another school color."));
            } else if (!DistrictSettingsModels.VALID_ACCENT_KEYS.contains(lower)) {
                problems.add(Problem.of("accentColor", "Choose one of the supported school accent colors or inherit district default."));
            }
        }
        BrandingColorMath.HexValidationResult customHexCheck =
                BrandingColorMath.validateCustomHex(cmd.customAccentHex());
        if (!customHexCheck.valid()) {
            problems.add(Problem.of("customAccentHex", customHexCheck.errorMessage()));
        }
        String shortName = trimToNull(cmd.shortName());
        if (shortName != null && shortName.length() > 40) {
            problems.add(Problem.of("shortName", "School short name must be 40 characters or fewer."));
        }
        String mascotName = trimToNull(cmd.mascotName());
        if (mascotName != null && mascotName.length() > 80) {
            problems.add(Problem.of("mascotName", "Mascot / tagline must be 80 characters or fewer."));
        }
        return problems;
    }

    private static String normalizeSchoolAccentOrNull(String raw) {
        String clean = trimToNull(raw);
        if (clean == null || "inherit".equalsIgnoreCase(clean)) {
            return null;
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        return DistrictSettingsModels.VALID_ACCENT_KEYS.contains(lower) ? lower : null;
    }

    private static long readInsertedBigInt(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) {
                        return rs.getLong(1);
                    }
                }
            } else if (ps.getUpdateCount() == -1) {
                break;
            }
            hasResult = ps.getMoreResults();
        }
        throw new IllegalStateException("Insert did not return a generated key");
    }

    private List<Problem> validateCampusCommand(SaveCampusCommand cmd) {
        List<Problem> problems = new ArrayList<>();
        String name = trimToNull(cmd.name());
        if (name == null) {
            problems.add(Problem.of("name", "Enter the campus name."));
        } else if (name.length() > 200) {
            problems.add(Problem.of("name", "Campus name must be 200 characters or fewer."));
        }
        if (cmd.passingMinutes() != null && (cmd.passingMinutes() < 0 || cmd.passingMinutes() > 120)) {
            problems.add(Problem.of("passingMinutes", "Passing time must be between 0 and 120 minutes."));
        }
        String tsdl = trimToNull(cmd.tsdlReportingMode());
        if (tsdl != null && !DistrictSettingsModels.VALID_TSDL_MODES.contains(tsdl)) {
            problems.add(Problem.of("tsdlReportingMode", "Choose a valid TSDL reporting mode."));
        }
        return problems;
    }

    private boolean schoolExists(DataSource ds, long schoolId) {
        Long count = JdbcClient.create(ds).sql("SELECT COUNT(*) FROM dbo.schools WHERE id = ?")
                .param(schoolId).query(Long.class).single();
        return count != null && count > 0;
    }

    private boolean campusExists(DataSource ds, long campusId) {
        Long count = JdbcClient.create(ds).sql("SELECT COUNT(*) FROM dbo.campuses WHERE id = ?")
                .param(campusId).query(Long.class).single();
        return count != null && count > 0;
    }

    private static long requireDistrictId(java.sql.Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC");
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return rs.getLong(1);
            }
            throw new IllegalStateException("District row missing from dbo.districts");
        }
    }

    private static String normalizeEntityType(String raw) {
        String clean = trimToNull(raw);
        return clean == null ? "lea_school" : clean.toLowerCase(Locale.ROOT);
    }

    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }

    private static int intOrZero(Integer value) {
        return value == null ? 0 : value;
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static void setNullableSmallInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.SMALLINT);
        } else {
            ps.setShort(index, value.shortValue());
        }
    }
}
