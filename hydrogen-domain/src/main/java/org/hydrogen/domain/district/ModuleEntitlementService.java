package org.hydrogen.domain.district;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authoritative vendor entitlement &amp; district module resolution service ({@code control/V002} +
 * {@code district/V103}).
 *
 * <p>Effective module state is always {@code licensed && enabled}:
 * <ul>
 *   <li>Only the platform vendor (via {@link #applyVendorEntitlements}) can grant or revoke
 *       {@code licensed} on a district's modules.</li>
 *   <li>District admins can toggle {@code enabled} only for modules with {@code licensed = 1}.</li>
 *   <li>Pre-V103 unit test databases degrade gracefully by treating every module as licensed.</li>
 * </ul>
 */
public class ModuleEntitlementService {

    /** Legacy module_key aliases still queried by older domain services & reporting views. */
    public static final Map<String, List<String>> LEGACY_KEY_ALIASES = Map.of(
            ModuleCatalog.SUBSTITUTE, List.of("substitutes"),
            ModuleCatalog.STANDARDS, List.of("standards_grading"),
            ModuleCatalog.BEHAVIOR, List.of("discipline"),
            ModuleCatalog.OUTREACH, List.of("conferences"));

    private static final Set<String> MTSS_STANDALONE_ALLOWED = Set.of(
            ModuleCatalog.MTSS, ModuleCatalog.OUTREACH, ModuleCatalog.INTEGRATIONS);
    /** Lightweight cached snapshot of a district's licensed &amp; active modules. */
    public record ModuleSnapshot(
            Set<String> licensedModules,
            Set<String> activeModules,
            String bundleKey) {

        public ModuleSnapshot {
            licensedModules = licensedModules == null ? Set.of() : Set.copyOf(licensedModules);
            activeModules = activeModules == null ? Set.of() : Set.copyOf(activeModules);
            bundleKey = (bundleKey == null || bundleKey.isBlank()) ? "full_sis" : bundleKey.trim();
        }

        public static final ModuleSnapshot ALL_ACTIVE =
                new ModuleSnapshot(ModuleCatalog.ALL_MODULE_KEYS, ModuleCatalog.ALL_MODULE_KEYS, "full_sis");

        public boolean isLicensed(String moduleKey) {
            return moduleKey != null && licensedModules.contains(moduleKey.trim().toLowerCase(Locale.ROOT));
        }

        public boolean isActive(String moduleKey) {
            return moduleKey != null && activeModules.contains(moduleKey.trim().toLowerCase(Locale.ROOT));
        }

        public boolean isCoreSisActive() {
            return isActive(ModuleCatalog.CORE_SIS);
        }

        public boolean isCrossoverMode() {
            return !isCoreSisActive();
        }

        public String bundleLabel() {
            return ModuleCatalog.bundleLabel(bundleKey);
        }
    }

    /** Summary row rendered in the Global Vendor Operator Licensing Console. */
    public record DistrictLicenseOverview(
            Long controlDistrictId,
            String slug,
            String displayName,
            String status,
            String bundleKey,
            String notes,
            Set<String> licensedModules,
            Set<String> activeModules,
            Instant updatedAt) {

        public DistrictLicenseOverview {
            licensedModules = licensedModules == null ? Set.of() : Set.copyOf(licensedModules);
            activeModules = activeModules == null ? Set.of() : Set.copyOf(activeModules);
        }

        public boolean isCrossoverMode() {
            return !licensedModules.contains(ModuleCatalog.CORE_SIS);
        }

        public String bundleLabel() {
            return ModuleCatalog.bundleLabel(bundleKey);
        }
    }

    /**
     * Loads the district's licensed and active module sets from {@code dbo.district_modules}.
     * Falls back cleanly to {@link ModuleSnapshot#ALL_ACTIVE} when V103 or {@code dbo.district_modules}
     * is absent in minimal test schemas.
     */
    public ModuleSnapshot loadModuleSnapshot(DataSource districtDs) {
        if (districtDs == null) {
            return ModuleSnapshot.ALL_ACTIVE;
        }
        try {
            record Row(String key, boolean enabled, boolean licensed, String bundleKey) {}
            List<Row> rows = JdbcClient.create(districtDs).sql("""
                            SELECT module_key, enabled, licensed, bundle_key
                            FROM dbo.district_modules
                            ORDER BY module_key ASC
                            """)
                    .query((rs, n) -> new Row(
                            rs.getString("module_key"),
                            rs.getBoolean("enabled"),
                            rs.getBoolean("licensed"),
                            rs.getString("bundle_key")))
                    .list();
            if (rows.isEmpty()) {
                return ModuleSnapshot.ALL_ACTIVE;
            }
            Set<String> licensed = new LinkedHashSet<>();
            Set<String> active = new LinkedHashSet<>();
            String bundleKey = null;
            for (Row r : rows) {
                if (r.key() == null || r.key().isBlank()) {
                    continue;
                }
                String k = r.key().trim().toLowerCase(Locale.ROOT);
                if (r.licensed()) {
                    licensed.add(k);
                    if (r.enabled()) {
                        active.add(k);
                    }
                }
                if (bundleKey == null && r.bundleKey() != null && !r.bundleKey().isBlank()) {
                    bundleKey = r.bundleKey().trim();
                }
            }
            if (bundleKey == null) {
                bundleKey = ModuleCatalog.inferBundleKey(licensed);
            }
            return new ModuleSnapshot(licensed, active, bundleKey);
        } catch (RuntimeException ex) {
            if (isMissingTableOrColumn(ex)) {
                return loadPreV103Snapshot(districtDs);
            }
            throw ex;
        }
    }

    private ModuleSnapshot loadPreV103Snapshot(DataSource districtDs) {
        try {
            record Row(String key, boolean enabled) {}
            List<Row> rows = JdbcClient.create(districtDs).sql("""
                            SELECT module_key, enabled
                            FROM dbo.district_modules
                            """)
                    .query((rs, n) -> new Row(rs.getString("module_key"), rs.getBoolean("enabled")))
                    .list();
            if (rows.isEmpty()) {
                return ModuleSnapshot.ALL_ACTIVE;
            }
            // Pre-V103: every catalog module is licensed; rows present with enabled=0 are inactive
            Set<String> active = new LinkedHashSet<>(ModuleCatalog.ALL_MODULE_KEYS);
            for (Row r : rows) {
                if (r.key() != null && !r.enabled()) {
                    active.remove(r.key().trim().toLowerCase(Locale.ROOT));
                }
            }
            return new ModuleSnapshot(ModuleCatalog.ALL_MODULE_KEYS, active, "full_sis");
        } catch (RuntimeException ex) {
            if (isMissingTableOrColumn(ex)) {
                return ModuleSnapshot.ALL_ACTIVE;
            }
            throw ex;
        }
    }

    /**
     * Atomically updates vendor module entitlements for a district:
     * <ol>
     *   <li>Upserts authoritative rows into {@code control.dbo.district_module_entitlements} when a
     *       control database and {@code controlDistrictId} are supplied.</li>
     *   <li>Mirrors {@code licensed}, {@code bundle_key}, and {@code enabled} onto the district's
     *       {@code dbo.district_modules} (newly licensed modules become enabled; revoked modules are
     *       disabled; already-licensed modules keep the district admin's existing {@code enabled} toggle).</li>
     * </ol>
     */
    public ModuleSnapshot applyVendorEntitlements(
            DataSource controlDs,
            Long controlDistrictId,
            DataSource districtDs,
            Set<String> rawLicensedKeys,
            String rawBundleKey,
            String rawNotes,
            String operatorName) {
        Objects.requireNonNull(districtDs, "districtDs");
        Set<String> licensedKeys = ModuleCatalog.normalizeModuleKeys(rawLicensedKeys);
        String bundleKey = (rawBundleKey != null && !rawBundleKey.isBlank())
                ? rawBundleKey.trim().toLowerCase(Locale.ROOT)
                : ModuleCatalog.inferBundleKey(licensedKeys);
        String notes = trimToNull(rawNotes, 300);
        String updatedBy = trimToNull(operatorName, 120);
        if (updatedBy == null) {
            updatedBy = "platform_operator";
        }

        // 1. Persist authoritative control-plane entitlement rows when multi-tenant control DB is active
        if (controlDs != null && controlDistrictId != null && controlDistrictId > 0) {
            persistControlEntitlements(controlDs, controlDistrictId, licensedKeys, bundleKey, notes, updatedBy);
        }

        // 2. Mirror onto target district's dbo.district_modules atomically
        try (var conn = districtDs.getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Map<String, Boolean> existingLicensed = new LinkedHashMap<>();
                try (PreparedStatement read = conn.prepareStatement(
                        "SELECT module_key, licensed FROM dbo.district_modules");
                        var rs = read.executeQuery()) {
                    while (rs.next()) {
                        String k = rs.getString("module_key");
                        if (k != null) {
                            existingLicensed.put(k.trim().toLowerCase(Locale.ROOT), rs.getBoolean("licensed"));
                        }
                    }
                }

                for (ModuleCatalog.ModuleDefinition def : ModuleCatalog.MODULES) {
                    String key = def.key();
                    boolean nowLicensed = licensedKeys.contains(key);
                    Boolean wasLicensed = existingLicensed.get(key);
                    if (wasLicensed == null) {
                        try (PreparedStatement ins = conn.prepareStatement("""
                                INSERT INTO dbo.district_modules
                                    (module_key, enabled, licensed, bundle_key, updated_at)
                                VALUES (?, ?, ?, ?, SYSUTCDATETIME())
                                """)) {
                            ins.setString(1, key);
                            ins.setBoolean(2, nowLicensed);
                            ins.setBoolean(3, nowLicensed);
                            setNullableString(ins, 4, bundleKey);
                            ins.executeUpdate();
                        }
                    } else if (!nowLicensed) {
                        // Revoking license forces enabled = 0 so zero data leaks
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE dbo.district_modules
                                   SET licensed = 0,
                                       enabled = 0,
                                       bundle_key = ?,
                                       updated_at = SYSUTCDATETIME()
                                 WHERE module_key = ?
                                """)) {
                            setNullableString(upd, 1, bundleKey);
                            upd.setString(2, key);
                            upd.executeUpdate();
                        }
                    } else if (!wasLicensed) {
                        // Newly granted license automatically enables the module for immediate use
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE dbo.district_modules
                                   SET licensed = 1,
                                       enabled = 1,
                                       bundle_key = ?,
                                       updated_at = SYSUTCDATETIME()
                                 WHERE module_key = ?
                                """)) {
                            setNullableString(upd, 1, bundleKey);
                            upd.setString(2, key);
                            upd.executeUpdate();
                        }
                    } else {
                        // Already licensed: keep district admin's existing enabled preference, update bundle_key
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE dbo.district_modules
                                   SET bundle_key = ?,
                                       updated_at = SYSUTCDATETIME()
                                 WHERE module_key = ?
                                """)) {
                            setNullableString(upd, 1, bundleKey);
                            upd.setString(2, key);
                            upd.executeUpdate();
                        }
                    }
                }

                // Sync legacy module_key aliases (substitutes, standards_grading, discipline, conferences)
                // so domain services & SQL reporting views stay locked in step with canonical entitlements.
                for (var aliasEntry : LEGACY_KEY_ALIASES.entrySet()) {
                    boolean canonicalLicensed = licensedKeys.contains(aliasEntry.getKey());
                    Boolean wasCanonicalLicensed = existingLicensed.get(aliasEntry.getKey());
                    for (String aliasKey : aliasEntry.getValue()) {
                        if (!existingLicensed.containsKey(aliasKey)) {
                            continue;
                        }
                        if (!canonicalLicensed) {
                            try (PreparedStatement upd = conn.prepareStatement("""
                                    UPDATE dbo.district_modules
                                       SET licensed = 0, enabled = 0, bundle_key = ?, updated_at = SYSUTCDATETIME()
                                     WHERE module_key = ?
                                    """)) {
                                setNullableString(upd, 1, bundleKey);
                                upd.setString(2, aliasKey);
                                upd.executeUpdate();
                            }
                        } else if (wasCanonicalLicensed == null || !wasCanonicalLicensed) {
                            try (PreparedStatement upd = conn.prepareStatement("""
                                    UPDATE dbo.district_modules
                                       SET licensed = 1, enabled = 1, bundle_key = ?, updated_at = SYSUTCDATETIME()
                                     WHERE module_key = ?
                                    """)) {
                                setNullableString(upd, 1, bundleKey);
                                upd.setString(2, aliasKey);
                                upd.executeUpdate();
                            }
                        } else {
                            try (PreparedStatement upd = conn.prepareStatement("""
                                    UPDATE dbo.district_modules
                                       SET licensed = 1, bundle_key = ?, updated_at = SYSUTCDATETIME()
                                     WHERE module_key = ?
                                    """)) {
                                setNullableString(upd, 1, bundleKey);
                                upd.setString(2, aliasKey);
                                upd.executeUpdate();
                            }
                        }
                    }
                }

                // Sync legacy product_edition only when the bundle is strictly MTSS-only
                boolean mtssOnly = !licensedKeys.contains(ModuleCatalog.CORE_SIS)
                        && licensedKeys.contains(ModuleCatalog.MTSS)
                        && MTSS_STANDALONE_ALLOWED.containsAll(licensedKeys);
                try (PreparedStatement edUpd = conn.prepareStatement("""
                        UPDATE dbo.districts
                           SET product_edition = ?,
                               updated_at = SYSUTCDATETIME()
                        """)) {
                    edUpd.setString(1, mtssOnly
                            ? DistrictSettingsModels.EDITION_MTSS_STANDALONE
                            : DistrictSettingsModels.EDITION_FULL_SIS);
                    edUpd.executeUpdate();
                } catch (SQLException ignorePreV097) {
                    if (!isMissingTableOrColumn(ignorePreV097)) {
                        throw ignorePreV097;
                    }
                }
                conn.commit();
            } catch (SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                throw ex;
            } finally {
                try {
                    conn.setAutoCommit(previousAutoCommit);
                } catch (SQLException ignore) {
                    // Closing connection anyway
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to mirror vendor entitlements to district database", ex);
        }

        return loadModuleSnapshot(districtDs);
    }

    /** Convenience helper to apply a named starter bundle from {@link ModuleCatalog#BUNDLES}. */
    public ModuleSnapshot applyBundle(
            DataSource controlDs,
            Long controlDistrictId,
            DataSource districtDs,
            String bundleKey,
            String notes,
            String operatorName) {
        ModuleCatalog.LicenseBundle bundle = ModuleCatalog.findBundle(bundleKey);
        if (bundle == null) {
            throw new IllegalArgumentException("Unknown license bundle: " + bundleKey);
        }
        return applyVendorEntitlements(
                controlDs, controlDistrictId, districtDs, bundle.moduleKeys(), bundle.key(), notes, operatorName);
    }

    /** Reads control-plane notes &amp; updatedAt metadata for one district (returns null when control DB unavailable). */
    public ControlMeta loadControlMeta(DataSource controlDs, Long controlDistrictId) {
        if (controlDs == null || controlDistrictId == null || controlDistrictId <= 0) {
            return new ControlMeta(null, null);
        }
        try {
            return JdbcClient.create(controlDs).sql("""
                            SELECT TOP (1) notes, updated_at
                            FROM dbo.district_module_entitlements
                            WHERE district_id = ?
                            ORDER BY updated_at DESC
                            """)
                    .param(controlDistrictId)
                    .query((rs, n) -> {
                        var ts = rs.getTimestamp("updated_at");
                        return new ControlMeta(rs.getString("notes"), ts == null ? null : ts.toInstant());
                    })
                    .optional()
                    .orElse(new ControlMeta(null, null));
        } catch (RuntimeException ex) {
            return new ControlMeta(null, null);
        }
    }

    public record ControlMeta(String notes, Instant updatedAt) {}

    /** Lists all districts registered in the control DB for the global vendor console. */
    public List<ControlDistrictRow> listControlDistricts(DataSource controlDs) {
        if (controlDs == null) {
            return List.of();
        }
        try {
            return JdbcClient.create(controlDs).sql("""
                            SELECT id, slug, display_name, status
                            FROM dbo.districts
                            ORDER BY display_name ASC, id ASC
                            """)
                    .query((rs, n) -> new ControlDistrictRow(
                            rs.getLong("id"),
                            rs.getString("slug"),
                            rs.getString("display_name"),
                            rs.getString("status")))
                    .list();
        } catch (RuntimeException ex) {
            return new ArrayList<>();
        }
    }

    public record ControlDistrictRow(long id, String slug, String displayName, String status) {}

    private void persistControlEntitlements(
            DataSource controlDs,
            long districtId,
            Set<String> licensedKeys,
            String bundleKey,
            String notes,
            String updatedBy) {
        try (var conn = controlDs.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                for (ModuleCatalog.ModuleDefinition def : ModuleCatalog.MODULES) {
                    boolean isLic = licensedKeys.contains(def.key());
                    try (PreparedStatement ps = conn.prepareStatement("""
                            MERGE dbo.district_module_entitlements WITH (HOLDLOCK) AS target
                            USING (SELECT ? AS district_id, ? AS module_key) AS src
                               ON target.district_id = src.district_id
                              AND target.module_key = src.module_key
                            WHEN MATCHED THEN
                                UPDATE SET licensed = ?, bundle_key = ?, notes = ?, updated_by = ?, updated_at = SYSUTCDATETIME()
                            WHEN NOT MATCHED THEN
                                INSERT (district_id, module_key, licensed, bundle_key, notes, updated_by, updated_at)
                                VALUES (?, ?, ?, ?, ?, ?, SYSUTCDATETIME());
                            """)) {
                        ps.setLong(1, districtId);
                        ps.setString(2, def.key());
                        ps.setBoolean(3, isLic);
                        setNullableString(ps, 4, bundleKey);
                        setNullableString(ps, 5, notes);
                        setNullableString(ps, 6, updatedBy);
                        ps.setLong(7, districtId);
                        ps.setString(8, def.key());
                        ps.setBoolean(9, isLic);
                        setNullableString(ps, 10, bundleKey);
                        setNullableString(ps, 11, notes);
                        setNullableString(ps, 12, updatedBy);
                        ps.executeUpdate();
                    }
                }
                conn.commit();
            } catch (SQLException ex) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                throw ex;
            } finally {
                try {
                    conn.setAutoCommit(prevAuto);
                } catch (SQLException ignore) {
                    // Closing connection
                }
            }
        } catch (SQLException ex) {
            if (!isMissingTableOrColumn(ex)) {
                throw new IllegalStateException("Failed to persist control-plane entitlements", ex);
            }
        }
    }

    private static boolean isMissingTableOrColumn(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx) {
                int code = sqlEx.getErrorCode();
                if (code == 207 || code == 208) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }
}
