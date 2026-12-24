package org.hydrogen.web.ui.shell;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;

/**
 * JDBC persistence for district UI shell policy ({@code dbo.district_ui_settings}, singleton {@code id = 1}) and
 * per-user pinned chrome shortcuts ({@code dbo.user_favorites}).
 *
 * <p>All writes flow through {@link ActorContextConnection} so the SQL Server {@code dbo.record_changes} audit triggers
 * capture {@code sis_actor_user_id}, and timestamps are stored as UTC {@code DATETIME2(3)}. Reads degrade safely to
 * defaults if {@code V037} has not been applied in an isolated unit test database.
 */
@Repository
@ConditionalOnDataWorkspaceRole
public class UiShellRepository {

    private static final Logger log = LoggerFactory.getLogger(UiShellRepository.class);

    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final int MAX_LABEL_LENGTH = 120;
    private static final int MAX_HREF_LENGTH = 500;
    private static final int MAX_AREA_LENGTH = 80;

    private final UiShellCache cache;

    public UiShellRepository() {
        this((UiShellCache) null);
    }

    @Autowired
    public UiShellRepository(ObjectProvider<UiShellCache> cacheProvider) {
        this(cacheProvider != null ? cacheProvider.getIfAvailable() : null);
    }

    UiShellRepository(UiShellCache cache) {
        this.cache = cache;
    }

    /** Singleton district UI shell settings row ({@code dbo.district_ui_settings}). */
    public record DistrictUiSettings(
            String shellId,
            boolean allowUserOverride,
            Long updatedByUserId,
            LocalDateTime updatedAt) {

        public static final DistrictUiSettings DEFAULT =
                new DistrictUiSettings(UiShellRegistry.ORBIT_ID, true, null, null);
    }

    /**
     * Live district display name, non-teal school accent color ({@code V043}), terminology ({@code V047}),
     * and product edition ({@code V097}).
     */
    public record DistrictBranding(
            String displayName,
            String accentColor,
            org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology terminology,
            String productEdition,
            String hostSisLabel) {

        public DistrictBranding {
            productEdition = org.hydrogen.domain.district.DistrictSettingsModels.normalizeProductEdition(productEdition);
        }

        public DistrictBranding(String displayName, String accentColor) {
            this(displayName, accentColor,
                    org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology.DEFAULT,
                    org.hydrogen.domain.district.DistrictSettingsModels.EDITION_FULL_SIS,
                    null);
        }

        public DistrictBranding(
                String displayName,
                String accentColor,
                org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology terminology) {
            this(displayName, accentColor, terminology,
                    org.hydrogen.domain.district.DistrictSettingsModels.EDITION_FULL_SIS,
                    null);
        }

        public boolean isMtssStandalone() {
            return org.hydrogen.domain.district.DistrictSettingsModels.EDITION_MTSS_STANDALONE.equals(productEdition);
        }

        public static final DistrictBranding DEFAULT = new DistrictBranding(
                null, "blue",
                org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology.DEFAULT,
                org.hydrogen.domain.district.DistrictSettingsModels.EDITION_FULL_SIS,
                null);
    }

    /** One pinned chrome shortcut for a signed-in user ({@code dbo.user_favorites}). */
    public record UserFavorite(
            long id,
            long userId,
            String label,
            String href,
            String area,
            LocalDateTime createdAt) {}

    public DistrictUiSettings loadDistrictSettings(DataSource ds) {
        if (ds == null) {
            return DistrictUiSettings.DEFAULT;
        }
        String tenantSlug = UiShellCache.currentTenantKey();
        if (cache != null && tenantSlug != null) {
            return cache.getOrLoadDistrictSettings(tenantSlug, () -> queryDistrictSettings(ds));
        }
        return queryDistrictSettings(ds);
    }

    private DistrictUiSettings queryDistrictSettings(DataSource ds) {
        String sql = "SELECT shell_id, allow_user_override, updated_by_user_id, updated_at "
                + "FROM dbo.district_ui_settings WHERE id = 1";
        try (var conn = ds.getConnection();
                var stmt = conn.prepareStatement(sql);
                var rs = stmt.executeQuery()) {
            if (rs.next()) {
                String shellId = rs.getString("shell_id");
                boolean allowOverride = rs.getBoolean("allow_user_override");
                long updatedByRaw = rs.getLong("updated_by_user_id");
                Long updatedBy = rs.wasNull() ? null : updatedByRaw;
                Timestamp updatedTs = rs.getTimestamp("updated_at");
                LocalDateTime updatedAt = updatedTs != null ? updatedTs.toLocalDateTime() : null;
                return new DistrictUiSettings(
                        shellId == null || shellId.isBlank() ? UiShellRegistry.ORBIT_ID : shellId.trim().toLowerCase(Locale.ROOT),
                        allowOverride,
                        updatedBy,
                        updatedAt);
            }
            return DistrictUiSettings.DEFAULT;
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.debug("dbo.district_ui_settings not present; falling back to default UI shell settings");
                return DistrictUiSettings.DEFAULT;
            }
            log.warn("Unable to read dbo.district_ui_settings; falling back to defaults: {}", e.getMessage());
            return DistrictUiSettings.DEFAULT;
        }
    }

    public DistrictBranding loadDistrictBranding(DataSource ds) {
        if (ds == null) {
            return DistrictBranding.DEFAULT;
        }
        String tenantSlug = UiShellCache.currentTenantKey();
        if (cache != null && tenantSlug != null) {
            return cache.getOrLoadDistrictBranding(tenantSlug, () -> queryDistrictBranding(ds));
        }
        return queryDistrictBranding(ds);
    }

    private DistrictBranding queryDistrictBranding(DataSource ds) {
        String sql = "SELECT TOP (1) name, short_name, accent_color, terminology_json, product_edition, host_sis_label "
                + "FROM dbo.districts ORDER BY id ASC";
        try (var conn = ds.getConnection();
                var stmt = conn.prepareStatement(sql);
                var rs = stmt.executeQuery()) {
            if (rs.next()) {
                String name = rs.getString("name");
                String shortName = rs.getString("short_name");
                String effective = (shortName != null && !shortName.isBlank()) ? shortName.trim()
                        : (name != null && !name.isBlank() ? name.trim() : null);
                String accent = org.hydrogen.domain.district.DistrictSettingsModels
                        .normalizeAccentColor(rs.getString("accent_color"));
                var terms = org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology
                        .fromJson(rs.getString("terminology_json"));
                String productEdition = org.hydrogen.domain.district.DistrictSettingsModels
                        .normalizeProductEdition(rs.getString("product_edition"));
                String hostSisRaw = rs.getString("host_sis_label");
                String hostSisLabel = (hostSisRaw != null && !hostSisRaw.isBlank()) ? hostSisRaw.trim() : null;
                return new DistrictBranding(effective, accent, terms, productEdition, hostSisLabel);
            }
            return DistrictBranding.DEFAULT;
        } catch (SQLException e) {
            // Graceful fallback for pre-V097 / pre-V047 / pre-V043 test databases
            try (var conn = ds.getConnection();
                    var stmt = conn.prepareStatement("SELECT TOP (1) name, short_name, accent_color, terminology_json FROM dbo.districts ORDER BY id ASC");
                    var rs = stmt.executeQuery()) {
                if (rs.next()) {
                    String name = rs.getString("name");
                    String shortName = rs.getString("short_name");
                    String effective = (shortName != null && !shortName.isBlank()) ? shortName.trim()
                            : (name != null && !name.isBlank() ? name.trim() : null);
                    String accent = org.hydrogen.domain.district.DistrictSettingsModels
                            .normalizeAccentColor(rs.getString("accent_color"));
                    var terms = org.hydrogen.domain.district.DistrictSettingsModels.DistrictTerminology
                            .fromJson(rs.getString("terminology_json"));
                    return new DistrictBranding(effective, accent, terms);
                }
            } catch (SQLException ignoredPreV097) {
                try (var conn = ds.getConnection();
                        var stmt = conn.prepareStatement("SELECT TOP (1) name, short_name, accent_color FROM dbo.districts ORDER BY id ASC");
                        var rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        String name = rs.getString("name");
                        String shortName = rs.getString("short_name");
                        String effective = (shortName != null && !shortName.isBlank()) ? shortName.trim()
                                : (name != null && !name.isBlank() ? name.trim() : null);
                        String accent = org.hydrogen.domain.district.DistrictSettingsModels
                                .normalizeAccentColor(rs.getString("accent_color"));
                        return new DistrictBranding(effective, accent);
                    }
                } catch (SQLException ignored) {
                    try (var conn = ds.getConnection();
                            var stmt = conn.prepareStatement("SELECT TOP (1) name FROM dbo.districts ORDER BY id ASC");
                            var rs = stmt.executeQuery()) {
                        if (rs.next()) {
                            String name = rs.getString("name");
                            if (name != null && !name.isBlank()) {
                                return new DistrictBranding(name.trim(), "blue");
                            }
                        }
                    } catch (SQLException ignored2) {
                        log.debug("dbo.districts branding lookup fell back to defaults");
                    }
                }
            }
            return DistrictBranding.DEFAULT;
        }
    }

    public DistrictUiSettings saveDistrictSettings(
            DataSource ds, long actorUserId, String shellId, boolean allowUserOverride) {
        String normalizedShell = shellId == null ? UiShellRegistry.ORBIT_ID : shellId.trim().toLowerCase(Locale.ROOT);
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        Timestamp nowTs = Timestamp.valueOf(nowUtc);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                int updated;
                try (PreparedStatement update = conn.prepareStatement("""
                        UPDATE dbo.district_ui_settings
                           SET shell_id = ?,
                               allow_user_override = ?,
                               updated_by_user_id = ?,
                               updated_at = ?
                         WHERE id = 1
                        """)) {
                    update.setString(1, normalizedShell);
                    update.setBoolean(2, allowUserOverride);
                    update.setLong(3, actorUserId);
                    update.setTimestamp(4, nowTs);
                    updated = update.executeUpdate();
                }
                if (updated == 0) {
                    try (PreparedStatement insert = conn.prepareStatement("""
                            INSERT INTO dbo.district_ui_settings
                                (id, shell_id, allow_user_override, updated_by_user_id, updated_at)
                            VALUES (1, ?, ?, ?, ?)
                            """)) {
                        insert.setString(1, normalizedShell);
                        insert.setBoolean(2, allowUserOverride);
                        insert.setLong(3, actorUserId);
                        insert.setTimestamp(4, nowTs);
                        insert.executeUpdate();
                    }
                }
            });
            if (cache != null) {
                cache.evictDistrict(UiShellCache.currentTenantKey());
            }
            return new DistrictUiSettings(normalizedShell, allowUserOverride, actorUserId, nowUtc);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save district UI shell settings", e);
        }
    }

    public List<UserFavorite> listFavorites(DataSource ds, long userId) {
        if (ds == null || userId <= 0) {
            return List.of();
        }
        String tenantSlug = UiShellCache.currentTenantKey();
        if (cache != null && tenantSlug != null) {
            return cache.getOrLoadFavorites(tenantSlug, userId, () -> queryFavorites(ds, userId));
        }
        return queryFavorites(ds, userId);
    }

    private List<UserFavorite> queryFavorites(DataSource ds, long userId) {
        String sql = "SELECT id, user_id, label, href, area, created_at "
                + "FROM dbo.user_favorites WHERE user_id = ? ORDER BY created_at ASC, id ASC";
        try (var conn = ds.getConnection();
                var stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, userId);
            List<UserFavorite> favorites = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    Timestamp createdTs = rs.getTimestamp("created_at");
                    favorites.add(new UserFavorite(
                            rs.getLong("id"),
                            rs.getLong("user_id"),
                            rs.getString("label"),
                            rs.getString("href"),
                            rs.getString("area"),
                            createdTs != null ? createdTs.toLocalDateTime() : null));
                }
            }
            return List.copyOf(favorites);
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.debug("dbo.user_favorites not present; returning empty favorites list");
                return List.of();
            }
            log.warn("Unable to read dbo.user_favorites for user {}: {}", userId, e.getMessage());
            return List.of();
        }
    }

    /**
     * Toggles a favorite shortcut for {@code userId} and {@code href}.
     *
     * @return {@code true} if pinned after the call, {@code false} if unpinned
     */
    public boolean toggleFavorite(DataSource ds, long userId, String label, String href, String area) {
        String cleanHref = truncate(href == null ? "/" : href.trim(), MAX_HREF_LENGTH);
        String cleanLabel = truncate(label == null || label.isBlank() ? cleanHref : label.trim(), MAX_LABEL_LENGTH);
        String cleanArea = area == null || area.isBlank() ? null : truncate(area.trim(), MAX_AREA_LENGTH);
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC));
        try {
            boolean pinned = new ActorContextConnection(ds).callAs(userId, conn -> {
                int deleted;
                try (PreparedStatement delete = conn.prepareStatement(
                        "DELETE FROM dbo.user_favorites WHERE user_id = ? AND href = ?")) {
                    delete.setLong(1, userId);
                    delete.setString(2, cleanHref);
                    deleted = delete.executeUpdate();
                }
                if (deleted > 0) {
                    return false;
                }
                try (PreparedStatement insert = conn.prepareStatement("""
                        INSERT INTO dbo.user_favorites (user_id, label, href, area, created_at)
                        VALUES (?, ?, ?, ?, ?)
                        """)) {
                    insert.setLong(1, userId);
                    insert.setString(2, cleanLabel);
                    insert.setString(3, cleanHref);
                    if (cleanArea == null) {
                        insert.setNull(4, Types.NVARCHAR);
                    } else {
                        insert.setString(4, cleanArea);
                    }
                    insert.setTimestamp(5, nowTs);
                    insert.executeUpdate();
                }
                return true;
            });
            if (cache != null) {
                cache.evictUserFavorites(UiShellCache.currentTenantKey(), userId);
            }
            return pinned;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to toggle user favorite for " + cleanHref, e);
        }
    }

    private static boolean isMissingTable(SQLException e) {
        for (Throwable cur = e; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_OBJECT_NAME) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String value, int maxLen) {
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }
}
