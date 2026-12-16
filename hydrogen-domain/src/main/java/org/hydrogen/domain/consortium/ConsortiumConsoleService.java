package org.hydrogen.domain.consortium;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumAccessDeniedException;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumBlueprintView;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumConsoleSnapshot;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumSettingsView;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumValidationException;
import org.hydrogen.domain.consortium.ConsortiumModels.CreateBlueprintCommand;
import org.hydrogen.domain.consortium.ConsortiumModels.CreateProgramLinkCommand;
import org.hydrogen.domain.consortium.ConsortiumModels.DistrictLifecycleStatus;
import org.hydrogen.domain.consortium.ConsortiumModels.EntityKind;
import org.hydrogen.domain.consortium.ConsortiumModels.FleetSummary;
import org.hydrogen.domain.consortium.ConsortiumModels.HealthStatus;
import org.hydrogen.domain.consortium.ConsortiumModels.HostedDistrictView;
import org.hydrogen.domain.consortium.ConsortiumModels.ProgramKind;
import org.hydrogen.domain.consortium.ConsortiumModels.ProvisioningRunView;
import org.hydrogen.domain.consortium.ConsortiumModels.RegionalProgramLinkView;
import org.hydrogen.domain.consortium.ConsortiumModels.RegisterDistrictCommand;
import org.hydrogen.domain.consortium.ConsortiumModels.UpdateConsortiumSettingsCommand;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Regional Consortium Multi-District Provisioning Console service ({@code V050}).
 *
 * <p>Manages consortium-wide hosting settings, reusable district blueprints (terminology,
 * module toggles, and onboarding CSV column-mapping bundles), hosted LEA/PSA/ISD districts,
 * serialized dry-run and live provisioning workflows, live SQL Server fleet health probes,
 * shared regional CTE / Center-Based Special Ed program links, and self-hosted DBA/PowerShell
 * deployment script exports.
 *
 * <p>All audited mutations flow through {@link ActorContextConnection} so SQL Server's set-based
 * {@code dbo.record_changes} audit triggers capture {@code sis_actor_user_id}.
 */
@Service
public class ConsortiumConsoleService {

    public static final String PERM_CONSORTIUM_MANAGE = "consortium.manage";
    public static final String PERM_DISTRICT_SETTINGS = "district.settings";

    private static final Logger log = LoggerFactory.getLogger(ConsortiumConsoleService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final int PROVISION_LOCK_TIMEOUT_SECONDS = 30;
    private static final int PROBE_LOGIN_TIMEOUT_SECONDS = 3;
    private static final int RECENT_RUN_LIMIT = 25;

    private static final Set<String> VALID_SSO_PROVIDERS = Set.of(
            "oidc_entra", "oidc_google", "oidc_adfs", "passwordless_only");
    private static final Set<String> VALID_IMPORT_KINDS = Set.of(
            "oneroster_zip", "msds_xml", "csv_schools", "csv_staff",
            "csv_students", "csv_guardians", "csv_schedules");

    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$");
    private static final Pattern BLUEPRINT_KEY_PATTERN = Pattern.compile("^[a-z0-9_-]{1,64}$");
    private static final Pattern DB_NAME_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,127}$");
    private static final Pattern DB_PREFIX_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,39}$");
    private static final Pattern HOSTNAME_PATTERN = Pattern.compile("^[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$");
    private static final Pattern STATE_CODE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,16}$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern SQL_HOST_FORBIDDEN = Pattern.compile("[\\s;'\"]");
    private static final Pattern JDBC_DB_NAME = Pattern.compile("(?i)(?:^|;)databaseName=([^;]+)");
    private static final Pattern JDBC_PASSWORD = Pattern.compile("(?i)(password=)[^;]*");
    private static final Pattern JDBC_LOGIN_TIMEOUT = Pattern.compile("(?i)(?:^|;)loginTimeout=[^;]*");

    private static final String TARGET_UNREACHABLE_DBA_MESSAGE =
            "Target database not yet created or unreachable — download the DBA Provisioning SQL script to create it first.";

    private final AppLockService locks;
    private final TenantRegistry tenantRegistry;

    @Autowired
    public ConsortiumConsoleService(
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<TenantRegistry> tenantRegistryProvider) {
        this(
                locksProvider == null ? new AppLockService() : locksProvider.getIfAvailable(AppLockService::new),
                tenantRegistryProvider == null ? null : tenantRegistryProvider.getIfAvailable());
    }

    public ConsortiumConsoleService() {
        this(new AppLockService(), null);
    }

    public ConsortiumConsoleService(AppLockService locks, TenantRegistry tenantRegistry) {
        this.locks = locks != null ? locks : new AppLockService();
        this.tenantRegistry = tenantRegistry;
    }

    // ---- Access Control ---------------------------------------------------------------------------------

    /**
     * Returns {@code true} if {@code actorUserId} is an active user holding either
     * {@code consortium.manage} or {@code district.settings}.
     */
    public boolean hasAccess(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds).sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key IN (?, ?)
                        """)
                .params(actorUserId, PERM_CONSORTIUM_MANAGE, PERM_DISTRICT_SETTINGS)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    /** Throws {@link ConsortiumAccessDeniedException} if {@code actorUserId} lacks consortium access. */
    public void requireAccess(DataSource ds, long actorUserId) {
        if (!hasAccess(ds, actorUserId)) {
            throw new ConsortiumAccessDeniedException(
                    "Missing required permission: " + PERM_CONSORTIUM_MANAGE + " or " + PERM_DISTRICT_SETTINGS);
        }
    }

    // ---- Console Snapshot -------------------------------------------------------------------------------

    /**
     * Loads consortium settings, computed fleet KPIs, filtered hosted districts (ordered by status
     * priority then {@code display_name}), blueprints (with assigned district counts), regional
     * program links, and the 25 most recent provisioning runs.
     */
    public ConsortiumConsoleSnapshot loadConsole(
            DataSource ds, long actorUserId, String statusFilter, String searchQuery) {
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);

        ConsortiumSettingsView settings = loadSettings(db);
        List<HostedDistrictView> allDistricts = listAllDistricts(db);
        FleetSummary summary = computeFleetSummary(allDistricts);
        List<HostedDistrictView> filteredDistricts = filterDistricts(allDistricts, statusFilter, searchQuery);
        List<ConsortiumBlueprintView> blueprints = listBlueprints(db);
        List<RegionalProgramLinkView> programLinks = listProgramLinks(db);
        List<ProvisioningRunView> recentRuns = listRecentRuns(db, RECENT_RUN_LIMIT);

        return new ConsortiumConsoleSnapshot(
                settings,
                summary,
                filteredDistricts,
                blueprints,
                programLinks,
                recentRuns);
    }

    // ---- Settings ---------------------------------------------------------------------------------------

    /** Validates and updates the singleton {@code dbo.consortium_settings} record. */
    public ConsortiumSettingsView updateSettings(
            DataSource ds, long actorUserId, UpdateConsortiumSettingsCommand cmd) {
        requireAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");

        String consortiumName = requireText(cmd.consortiumName(), 160, "Consortium name");
        String isdCode = optionalCode(cmd.isdCode(), 16, "ISD code");
        String countyHubUrl = optionalHttpUrl(cmd.countyHubUrl(), 300, "County Hub URL");
        String baseDomain = requireHostname(cmd.baseDomain(), 160, "Base domain");
        String sqlServerHost = requireSqlServerHost(cmd.sqlServerHost());
        String dbNamePrefix = requireDbPrefix(cmd.dbNamePrefix());
        String ssoProvider = normalizeSsoProvider(cmd.defaultSsoProvider());
        String ssoIssuerUrl = optionalHttpUrl(cmd.defaultSsoIssuerUrl(), 300, "Default SSO issuer URL");
        boolean midatahubEnabled = cmd.defaultMidatahubEnabled();

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                ensureSingletonSettingsRow(conn);
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.consortium_settings
                           SET consortium_name = ?,
                               isd_code = ?,
                               county_hub_url = ?,
                               base_domain = ?,
                               sql_server_host = ?,
                               db_name_prefix = ?,
                               default_sso_provider = ?,
                               default_sso_issuer_url = ?,
                               default_midatahub_enabled = ?,
                               updated_by_user_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = 1
                        """)) {
                    ps.setString(1, consortiumName);
                    setNullableString(ps, 2, isdCode);
                    setNullableString(ps, 3, countyHubUrl);
                    ps.setString(4, baseDomain);
                    ps.setString(5, sqlServerHost);
                    ps.setString(6, dbNamePrefix);
                    ps.setString(7, ssoProvider);
                    setNullableString(ps, 8, ssoIssuerUrl);
                    ps.setBoolean(9, midatahubEnabled);
                    ps.setLong(10, actorUserId);
                    ps.executeUpdate();
                }
            });
            return loadSettings(JdbcClient.create(ds));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update consortium settings", e);
        }
    }

    // ---- Blueprints -------------------------------------------------------------------------------------

    /** Validates and creates a reusable regional blueprint in {@code dbo.consortium_blueprints}. */
    public ConsortiumBlueprintView createBlueprint(
            DataSource ds, long actorUserId, CreateBlueprintCommand cmd) {
        requireAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");

        String rawKey = trimToNull(cmd.blueprintKey());
        if (rawKey == null) {
            throw new ConsortiumValidationException("Blueprint key is required.");
        }
        String blueprintKey = rawKey.toLowerCase(Locale.ROOT);
        if (!BLUEPRINT_KEY_PATTERN.matcher(blueprintKey).matches()) {
            throw new ConsortiumValidationException(
                    "Blueprint key must use lowercase letters, digits, hyphens, or underscores (1–64 characters).");
        }
        String displayName = requireText(cmd.displayName(), 140, "Blueprint display name");
        String description = optionalText(cmd.description(), 400, "Blueprint description");
        EntityKind entityKind = cmd.entityKind() == null ? EntityKind.LEA : cmd.entityKind();
        String terminologyJson = normalizeJsonObject(cmd.terminologyJson(), "Terminology JSON");
        String modulesJson = normalizeJsonObject(cmd.modulesJson(), "Modules JSON");
        String mappingProfilesJson = normalizeJsonArray(cmd.mappingProfilesJson(), "Mapping profiles JSON");
        String ssoProvider = normalizeSsoProvider(cmd.ssoProvider());
        boolean midatahubEnabled = cmd.midatahubEnabled();

        JdbcClient db = JdbcClient.create(ds);
        long dupCount = queryLong(db, "SELECT COUNT(*) FROM dbo.consortium_blueprints WHERE blueprint_key = ?", blueprintKey);
        if (dupCount > 0L) {
            throw new ConsortiumValidationException("A blueprint with key '" + blueprintKey + "' already exists.");
        }

        try {
            long newId = new ActorContextConnection(ds).callAs(actorUserId, conn -> insertReturningId(conn, """
                    INSERT INTO dbo.consortium_blueprints (
                        blueprint_key, display_name, description, entity_kind,
                        terminology_json, modules_json, mapping_profiles_json,
                        sso_provider, midatahub_enabled, active, created_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                    """, ps -> {
                ps.setString(1, blueprintKey);
                ps.setString(2, displayName);
                setNullableString(ps, 3, description);
                ps.setString(4, entityKind.dbValue());
                ps.setString(5, terminologyJson);
                ps.setString(6, modulesJson);
                ps.setString(7, mappingProfilesJson);
                ps.setString(8, ssoProvider);
                ps.setBoolean(9, midatahubEnabled);
                ps.setLong(10, actorUserId);
            }));
            return findBlueprintById(db, newId)
                    .orElseThrow(() -> new IllegalStateException("Created blueprint missing: " + newId));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create consortium blueprint", e);
        }
    }

    // ---- District Registration --------------------------------------------------------------------------

    /**
     * Validates and registers a new hosted district in {@code dbo.consortium_districts} with initial
     * lifecycle status {@code planned}, auto-filling hostname, database name, and JDBC URL from
     * consortium defaults when omitted.
     */
    public HostedDistrictView registerDistrict(
            DataSource ds, long actorUserId, RegisterDistrictCommand cmd) {
        requireAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");

        JdbcClient db = JdbcClient.create(ds);
        ConsortiumSettingsView settings = loadSettings(db);

        String rawSlug = trimToNull(cmd.slug());
        if (rawSlug == null) {
            throw new ConsortiumValidationException("District slug is required.");
        }
        String slug = rawSlug.toLowerCase(Locale.ROOT);
        if (!SLUG_PATTERN.matcher(slug).matches()) {
            throw new ConsortiumValidationException(
                    "District slug must be 1–63 lowercase ASCII letters, digits, or internal hyphens without leading/trailing hyphens.");
        }
        String displayName = requireText(cmd.displayName(), 200, "District display name");
        String stateDistrictCode = optionalCode(cmd.stateDistrictCode(), 16, "State district code");

        ConsortiumBlueprintView blueprint = null;
        if (cmd.blueprintId() != null) {
            blueprint = findBlueprintById(db, cmd.blueprintId())
                    .orElseThrow(() -> new ConsortiumValidationException(
                            "Selected blueprint does not exist: " + cmd.blueprintId()));
        }
        EntityKind entityKind = cmd.entityKind() != null
                ? cmd.entityKind()
                : (blueprint != null ? blueprint.entityKind() : EntityKind.LEA);

        String hostnameRaw = trimToNull(cmd.hostname());
        String hostname = hostnameRaw == null
                ? (slug + "." + settings.baseDomain()).toLowerCase(Locale.ROOT)
                : hostnameRaw.toLowerCase(Locale.ROOT);
        if (hostname.length() > 253 || !HOSTNAME_PATTERN.matcher(hostname).matches()) {
            throw new ConsortiumValidationException(
                    "Hostname must be a valid DNS host name (up to 253 characters, letters/digits/dots/hyphens).");
        }

        String dbNameRaw = trimToNull(cmd.databaseName());
        String databaseName = dbNameRaw == null
                ? settings.dbNamePrefix() + slug.replace('-', '_')
                : dbNameRaw;
        if (databaseName.length() > 128 || !DB_NAME_PATTERN.matcher(databaseName).matches()) {
            throw new ConsortiumValidationException(
                    "Database name must start with a letter or underscore and contain only letters, digits, or underscores (max 128 characters).");
        }

        String jdbcUrlRaw = trimToNull(cmd.jdbcUrl());
        String jdbcUrl = jdbcUrlRaw == null
                ? buildDefaultJdbcUrl(settings.sqlServerHost(), databaseName)
                : jdbcUrlRaw;
        if (jdbcUrl.length() > 1000 || !jdbcUrl.toLowerCase(Locale.ROOT).startsWith("jdbc:sqlserver://")) {
            throw new ConsortiumValidationException(
                    "JDBC URL must start with jdbc:sqlserver:// and be 1000 characters or fewer.");
        }

        String adminEmail = optionalEmail(cmd.initialAdminEmail());
        String adminName = optionalText(cmd.initialAdminName(), 120, "Initial administrator name");

        if (queryLong(db, "SELECT COUNT(*) FROM dbo.consortium_districts WHERE slug = ?", slug) > 0L) {
            throw new ConsortiumValidationException("A hosted district with slug '" + slug + "' already exists.");
        }
        if (queryLong(db, "SELECT COUNT(*) FROM dbo.consortium_districts WHERE hostname = ?", hostname) > 0L) {
            throw new ConsortiumValidationException("A hosted district with hostname '" + hostname + "' already exists.");
        }
        if (queryLong(db, "SELECT COUNT(*) FROM dbo.consortium_districts WHERE database_name = ?", databaseName) > 0L) {
            throw new ConsortiumValidationException("A hosted district with database name '" + databaseName + "' already exists.");
        }

        Long blueprintId = blueprint == null ? null : blueprint.id();
        boolean countyHubConnected = cmd.countyHubConnected();
        boolean ssoConfigured = cmd.ssoConfigured();
        boolean midatahubConfigured = cmd.midatahubConfigured();

        try {
            long newId = new ActorContextConnection(ds).callAs(actorUserId, conn -> insertReturningId(conn, """
                    INSERT INTO dbo.consortium_districts (
                        slug, display_name, state_district_code, entity_kind,
                        hostname, database_name, jdbc_url, status, blueprint_id,
                        initial_admin_email, initial_admin_name,
                        county_hub_connected, sso_configured, midatahub_configured,
                        last_health_status, created_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, N'planned', ?, ?, ?, ?, ?, ?, N'not_provisioned', ?)
                    """, ps -> {
                ps.setString(1, slug);
                ps.setString(2, displayName);
                setNullableString(ps, 3, stateDistrictCode);
                ps.setString(4, entityKind.dbValue());
                ps.setString(5, hostname);
                ps.setString(6, databaseName);
                ps.setString(7, jdbcUrl);
                setNullableLong(ps, 8, blueprintId);
                setNullableString(ps, 9, adminEmail);
                setNullableString(ps, 10, adminName);
                ps.setBoolean(11, countyHubConnected);
                ps.setBoolean(12, ssoConfigured);
                ps.setBoolean(13, midatahubConfigured);
                ps.setLong(14, actorUserId);
            }));
            return findDistrictById(db, newId)
                    .orElseThrow(() -> new IllegalStateException("Registered district missing: " + newId));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to register hosted district", e);
        }
    }

    // ---- Provisioning Engine ----------------------------------------------------------------------------

    /**
     * Provisions a hosted district in either DBA Staging / Dry-Run mode ({@code liveApply == false})
     * or Live Provisioning / Migration mode ({@code liveApply == true}), serialized per district via
     * {@link AppLockService}.
     */
    public ProvisioningRunView provisionDistrict(
            DataSource ds, long actorUserId, long districtId, boolean liveApply) {
        requireAccess(ds, actorUserId);

        String lockKey = "consortium:provision:" + districtId;
        return locks.withTransactionLock(ds, lockKey, PROVISION_LOCK_TIMEOUT_SECONDS, lockedDb -> {
            HostedDistrictView district = requireDistrict(lockedDb, districtId);
            ConsortiumSettingsView settings = loadSettings(lockedDb);
            ConsortiumBlueprintView blueprint = district.blueprintId() == null
                    ? null
                    : findBlueprintById(lockedDb, district.blueprintId()).orElse(null);

            Instant startedAt = Instant.now();
            if (!liveApply) {
                return runDryRunProvision(ds, lockedDb, actorUserId, district, blueprint, settings, startedAt);
            }
            return runLiveProvision(ds, lockedDb, actorUserId, district, blueprint, startedAt);
        });
    }

    private ProvisioningRunView runDryRunProvision(
            DataSource ds,
            JdbcClient db,
            long actorUserId,
            HostedDistrictView district,
            ConsortiumBlueprintView blueprint,
            ConsortiumSettingsView settings,
            Instant startedAt) {
        String blueprintLabel = blueprint == null
                ? "None"
                : blueprint.displayName() + " (" + blueprint.blueprintKey() + ")";
        String summary = truncate(
                "Dry-run validated for " + district.displayName()
                        + " -> DB " + district.databaseName()
                        + " (" + district.hostname() + "); DBA deployment bundle ready.",
                400);
        String detail = new StringBuilder()
                .append("Mode: DBA Staging / Dry-Run\n")
                .append("Consortium: ").append(settings.consortiumName()).append('\n')
                .append("District: ").append(district.displayName()).append(" (slug=").append(district.slug()).append(")\n")
                .append("Target Hostname: ").append(district.hostname()).append('\n')
                .append("Target Database: ").append(district.databaseName()).append('\n')
                .append("Target JDBC URL: ").append(sanitizeJdbcUrl(district.jdbcUrl())).append('\n')
                .append("Assigned Blueprint: ").append(blueprintLabel).append('\n')
                .append("Initial Admin: ")
                .append(district.initialAdminEmail() == null ? "(not specified)" : district.initialAdminEmail())
                .append('\n')
                .append("Status Transition: ")
                .append(district.status() == DistrictLifecycleStatus.PLANNED ? "planned -> onboarding" : district.status().dbValue() + " (unchanged)")
                .append('\n')
                .append("Next Step: Download the DBA Provisioning SQL script and PowerShell bundle to create the SQL Server database and IIS host binding.")
                .toString();

        try {
            long runId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                if (district.status() == DistrictLifecycleStatus.PLANNED) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.consortium_districts
                               SET status = N'onboarding',
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ? AND status = N'planned'
                            """)) {
                        ps.setLong(1, district.id());
                        ps.executeUpdate();
                    }
                }
                return insertProvisioningRun(
                        conn, district.id(), "provision_db", "dry_run",
                        startedAt, district.schemaVersion(), summary, detail, actorUserId);
            });
            return requireRun(db, runId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record dry-run provisioning", e);
        }
    }

    private ProvisioningRunView runLiveProvision(
            DataSource ds,
            JdbcClient db,
            long actorUserId,
            HostedDistrictView district,
            ConsortiumBlueprintView blueprint,
            Instant startedAt) {
        TargetDbHandle target = resolveTargetHandle(ds, db, district);
        StringBuilder detailLog = new StringBuilder();
        detailLog.append("Mode: Live Provisioning / Migration\n")
                .append("District: ").append(district.displayName()).append(" (slug=").append(district.slug()).append(")\n")
                .append("Target Database: ").append(district.databaseName()).append('\n')
                .append("Target JDBC URL: ").append(sanitizeJdbcUrl(target.jdbcUrl())).append('\n');

        // 1. Verify target SQL Server DB is reachable within 3s.
        try {
            verifyTargetReachable(target);
        } catch (SQLException unreachable) {
            return recordUnreachableProvisionFailure(ds, db, actorUserId, district, startedAt, detailLog, unreachable);
        }

        // 2. Run Flyway migrations, seed district identity/blueprint/admin, and probe live telemetry.
        try {
            if (target.isCurrentDatabase()) {
                if (!tableExists(target.dataSource(), "flyway_schema_history")) {
                    migrateTargetWithMigrator(district, target);
                    detailLog.append("Flyway: migrated current database.\n");
                } else {
                    detailLog.append("Flyway: current database already migrated; verified schema history.\n");
                }
            } else {
                migrateTargetWithMigrator(district, target);
                detailLog.append("Flyway: HydrogenMigrator.migrateAllDistricts completed.\n");
            }

            DataSource targetDs = target.dataSource();
            seedTargetDistrictProfile(targetDs, district, blueprint, detailLog);
            if (blueprint != null) {
                applyBlueprintModules(targetDs, blueprint.modulesJson(), detailLog);
            }
            Long targetAdminId = ensureInitialAdminUser(targetDs, district, detailLog);
            if (blueprint != null) {
                applyBlueprintMappingProfiles(targetDs, blueprint.mappingProfilesJson(), targetAdminId, detailLog);
            }

            HealthProbeResult probe = probeReachableDatabase(targetDs, district.databaseName());
            String healthDetail = truncate(
                    "Provisioned and verified schema "
                            + (probe.schemaVersion() == null ? "unknown" : probe.schemaVersion())
                            + " (" + probe.studentCount() + " active students, " + probe.staffCount() + " active staff).",
                    400);
            detailLog.append("Health Probe: ").append(healthDetail).append('\n');

            String summary = truncate(
                    "Live provisioned " + district.displayName()
                            + " on " + district.databaseName()
                            + (probe.schemaVersion() != null ? " (schema " + probe.schemaVersion() + ")" : "")
                            + ".",
                    400);

            long runId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.consortium_districts
                           SET status = CASE WHEN status = N'live' THEN N'live' ELSE N'onboarding' END,
                               schema_version = ?,
                               student_count_snapshot = ?,
                               staff_count_snapshot = ?,
                               onboarding_pct = ?,
                               last_health_status = N'healthy',
                               last_health_check_at = SYSUTCDATETIME(),
                               last_health_detail = ?,
                               provisioned_at = SYSUTCDATETIME(),
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    setNullableString(ps, 1, probe.schemaVersion());
                    ps.setInt(2, probe.studentCount());
                    ps.setInt(3, probe.staffCount());
                    ps.setInt(4, clampPct(probe.onboardingPct()));
                    ps.setString(5, healthDetail);
                    ps.setLong(6, district.id());
                    ps.executeUpdate();
                }
                return insertProvisioningRun(
                        conn, district.id(), "provision_db", "succeeded",
                        startedAt, probe.schemaVersion(), summary, detailLog.toString(), actorUserId);
            });
            return requireRun(db, runId);
        } catch (SQLException e) {
            return recordUnreachableProvisionFailure(ds, db, actorUserId, district, startedAt, detailLog, e);
        } catch (RuntimeException e) {
            if (hasSqlCause(e)) {
                return recordUnreachableProvisionFailure(ds, db, actorUserId, district, startedAt, detailLog, e);
            }
            log.warn("Live provisioning failed for district {}: {}", district.slug(), e.getMessage());
            String reason = truncate("Provisioning failed: " + safeMessage(e), 400);
            detailLog.append("Error: ").append(safeMessage(e)).append('\n');
            return recordFailedProvisionRun(ds, db, actorUserId, district, startedAt, reason, detailLog.toString());
        }
    }

    private ProvisioningRunView recordUnreachableProvisionFailure(
            DataSource ds,
            JdbcClient db,
            long actorUserId,
            HostedDistrictView district,
            Instant startedAt,
            StringBuilder detailLog,
            Throwable cause) {
        log.info("Target database unreachable during live provision for {}: {}", district.slug(), safeMessage(cause));
        detailLog.append("Connectivity: ").append(TARGET_UNREACHABLE_DBA_MESSAGE).append('\n')
                .append("Diagnostic: ").append(safeMessage(cause)).append('\n');
        return recordFailedProvisionRun(
                ds, db, actorUserId, district, startedAt, TARGET_UNREACHABLE_DBA_MESSAGE, detailLog.toString());
    }

    private ProvisioningRunView recordFailedProvisionRun(
            DataSource ds,
            JdbcClient db,
            long actorUserId,
            HostedDistrictView district,
            Instant startedAt,
            String summary,
            String detailLog) {
        try {
            long runId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.consortium_districts
                           SET last_health_status = N'not_provisioned',
                               last_health_check_at = SYSUTCDATETIME(),
                               last_health_detail = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setString(1, truncate(summary, 400));
                    ps.setLong(2, district.id());
                    ps.executeUpdate();
                }
                return insertProvisioningRun(
                        conn, district.id(), "provision_db", "failed",
                        startedAt, district.schemaVersion(), truncate(summary, 400), detailLog, actorUserId);
            });
            return requireRun(db, runId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to log failed provisioning run", e);
        }
    }

    // ---- Blueprint Pusher -------------------------------------------------------------------------------

    /**
     * Assigns {@code blueprintId} to {@code districtId}, applies its terminology, module toggles,
     * and reusable onboarding mapping profiles when the target database is reachable, and logs a
     * {@code push_blueprint} provisioning run.
     */
    public ProvisioningRunView pushBlueprintToDistrict(
            DataSource ds, long actorUserId, long districtId, long blueprintId) {
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);

        HostedDistrictView district = requireDistrict(db, districtId);
        ConsortiumBlueprintView blueprint = findBlueprintById(db, blueprintId)
                .orElseThrow(() -> new ConsortiumValidationException("Blueprint not found: " + blueprintId));

        Instant startedAt = Instant.now();
        StringBuilder detailLog = new StringBuilder()
                .append("Blueprint: ").append(blueprint.displayName())
                .append(" (").append(blueprint.blueprintKey()).append(")\n")
                .append("District: ").append(district.displayName())
                .append(" (").append(district.databaseName()).append(")\n");

        boolean appliedLive = false;
        TargetDbHandle target = resolveTargetHandle(ds, db, district);
        try {
            verifyTargetReachable(target);
            DataSource targetDs = target.dataSource();
            if (hasNonEmptyJsonObject(blueprint.terminologyJson())
                    && columnExists(targetDs, "districts", "terminology_json")) {
                applyTerminologyToTarget(targetDs, blueprint.terminologyJson(), detailLog);
            }
            applyBlueprintModules(targetDs, blueprint.modulesJson(), detailLog);
            Long targetActorId = resolveTargetUserId(targetDs, actorUserId, district.initialAdminEmail());
            applyBlueprintMappingProfiles(targetDs, blueprint.mappingProfilesJson(), targetActorId, detailLog);
            appliedLive = true;
        } catch (SQLException unreachable) {
            detailLog.append("Live push deferred: target database is not yet reachable (")
                    .append(safeMessage(unreachable)).append("). Blueprint assignment saved for next provisioning.\n");
        }

        String runStatus = appliedLive ? "succeeded" : "dry_run";
        String summary = truncate(
                appliedLive
                        ? "Pushed blueprint '" + blueprint.displayName() + "' to " + district.displayName() + "."
                        : "Assigned blueprint '" + blueprint.displayName() + "' to " + district.displayName()
                                + " (staged; target DB unreachable).",
                400);

        try {
            long runId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.consortium_districts
                           SET blueprint_id = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setLong(1, blueprint.id());
                    ps.setLong(2, district.id());
                    ps.executeUpdate();
                }
                return insertProvisioningRun(
                        conn, district.id(), "push_blueprint", runStatus,
                        startedAt, district.schemaVersion(), summary, detailLog.toString(), actorUserId);
            });
            return requireRun(db, runId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to push blueprint to district", e);
        }
    }

    // ---- Fleet Health Engine ----------------------------------------------------------------------------

    /**
     * Probes live SQL Server database health for {@code districtId} (schema version, active student
     * and staff counts, onboarding progress), updates the snapshot columns on
     * {@code dbo.consortium_districts}, and logs a {@code health_check} run.
     */
    public ProvisioningRunView refreshDistrictHealth(
            DataSource ds, long actorUserId, long districtId) {
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);

        HostedDistrictView district = requireDistrict(db, districtId);
        Instant startedAt = Instant.now();
        TargetDbHandle target = resolveTargetHandle(ds, db, district);

        try {
            verifyTargetReachable(target);
            HealthProbeResult probe = probeReachableDatabase(target.dataSource(), district.databaseName());
            HealthStatus healthStatus = probe.schemaVersion() == null ? HealthStatus.DEGRADED : HealthStatus.HEALTHY;
            String healthDetail = truncate(
                    probe.schemaVersion() == null
                            ? "Connected to " + district.databaseName() + ", but Flyway schema history is empty."
                            : "Connected to " + district.databaseName() + "; schema " + probe.schemaVersion()
                                    + "; " + probe.studentCount() + " active students, "
                                    + probe.staffCount() + " active staff.",
                    400);
            String detailLog = "Health Check: " + healthStatus.displayLabel() + "\n"
                    + "Database: " + district.databaseName() + "\n"
                    + "Schema Version: " + (probe.schemaVersion() == null ? "(none)" : probe.schemaVersion()) + "\n"
                    + "Active Students: " + probe.studentCount() + "\n"
                    + "Active Staff: " + probe.staffCount() + "\n"
                    + "Onboarding Progress: " + probe.onboardingPct() + "%\n";

            long runId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.consortium_districts
                           SET schema_version = ?,
                               student_count_snapshot = ?,
                               staff_count_snapshot = ?,
                               onboarding_pct = ?,
                               last_health_status = ?,
                               last_health_check_at = SYSUTCDATETIME(),
                               last_health_detail = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    setNullableString(ps, 1, probe.schemaVersion());
                    ps.setInt(2, probe.studentCount());
                    ps.setInt(3, probe.staffCount());
                    ps.setInt(4, clampPct(probe.onboardingPct()));
                    ps.setString(5, healthStatus.dbValue());
                    ps.setString(6, healthDetail);
                    ps.setLong(7, district.id());
                    ps.executeUpdate();
                }
                return insertProvisioningRun(
                        conn, district.id(), "health_check", "succeeded",
                        startedAt, probe.schemaVersion(), healthDetail, detailLog, actorUserId);
            });
            return requireRun(db, runId);
        } catch (SQLException unreachable) {
            HealthStatus healthStatus = (district.provisionedAt() == null
                    && district.status() == DistrictLifecycleStatus.PLANNED)
                    ? HealthStatus.NOT_PROVISIONED
                    : HealthStatus.OFFLINE;
            String reason = truncate(
                    (healthStatus == HealthStatus.NOT_PROVISIONED
                            ? "Database not provisioned yet: "
                            : "Database unreachable: ") + safeMessage(unreachable),
                    400);
            String detailLog = "Health Check: " + healthStatus.displayLabel() + "\n"
                    + "Database: " + district.databaseName() + "\n"
                    + "Target JDBC URL: " + sanitizeJdbcUrl(target.jdbcUrl()) + "\n"
                    + "Reason: " + safeMessage(unreachable) + "\n";

            try {
                long runId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.consortium_districts
                               SET last_health_status = ?,
                                   last_health_check_at = SYSUTCDATETIME(),
                                   last_health_detail = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE id = ?
                            """)) {
                        ps.setString(1, healthStatus.dbValue());
                        ps.setString(2, reason);
                        ps.setLong(3, district.id());
                        ps.executeUpdate();
                    }
                    return insertProvisioningRun(
                            conn, district.id(), "health_check", "failed",
                            startedAt, district.schemaVersion(), reason, detailLog, actorUserId);
                });
                return requireRun(db, runId);
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to record offline health check", e);
            }
        }
    }

    // ---- Lifecycle Status -------------------------------------------------------------------------------

    /**
     * Transitions a hosted district's lifecycle status ({@code planned}, {@code onboarding},
     * {@code live}, or {@code suspended}) and logs a {@code suspend} or {@code resume} run when
     * entering or leaving {@code suspended}.
     */
    public HostedDistrictView updateDistrictStatus(
            DataSource ds, long actorUserId, long districtId, DistrictLifecycleStatus newStatus) {
        requireAccess(ds, actorUserId);
        if (newStatus == null || newStatus == DistrictLifecycleStatus.PROVISIONING) {
            throw new ConsortiumValidationException(
                    "Lifecycle status must be planned, onboarding, live, or suspended.");
        }

        JdbcClient db = JdbcClient.create(ds);
        HostedDistrictView existing = requireDistrict(db, districtId);
        Instant now = Instant.now();

        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.consortium_districts
                           SET status = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setString(1, newStatus.dbValue());
                    ps.setLong(2, districtId);
                    ps.executeUpdate();
                }

                if (newStatus == DistrictLifecycleStatus.SUSPENDED
                        && existing.status() != DistrictLifecycleStatus.SUSPENDED) {
                    String summary = truncate(
                            "Suspended hosted district " + existing.displayName()
                                    + " (previous status: " + existing.status().dbValue() + ").",
                            400);
                    insertProvisioningRun(
                            conn, districtId, "suspend", "succeeded",
                            now, existing.schemaVersion(), summary, summary, actorUserId);
                } else if (existing.status() == DistrictLifecycleStatus.SUSPENDED
                        && newStatus != DistrictLifecycleStatus.SUSPENDED) {
                    String summary = truncate(
                            "Resumed hosted district " + existing.displayName()
                                    + " to status " + newStatus.dbValue() + ".",
                            400);
                    insertProvisioningRun(
                            conn, districtId, "resume", "succeeded",
                            now, existing.schemaVersion(), summary, summary, actorUserId);
                }
            });
            return requireDistrict(db, districtId);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update hosted district lifecycle status", e);
        }
    }

    // ---- Shared Regional Program Links ------------------------------------------------------------------

    /** Creates a cross-district shared regional program link (CTE, Center-Based SpEd, etc.). */
    public RegionalProgramLinkView createProgramLink(
            DataSource ds, long actorUserId, CreateProgramLinkCommand cmd) {
        requireAccess(ds, actorUserId);
        Objects.requireNonNull(cmd, "cmd");

        if (cmd.sendingDistrictId() <= 0 || cmd.hostDistrictId() <= 0) {
            throw new ConsortiumValidationException("Select both a sending district and a host district.");
        }
        if (cmd.sendingDistrictId() == cmd.hostDistrictId()) {
            throw new ConsortiumValidationException("Sending district and host district must be different.");
        }
        ProgramKind programKind = cmd.programKind();
        if (programKind == null) {
            throw new ConsortiumValidationException("Program kind is required.");
        }
        String programName = requireText(cmd.programName(), 160, "Program name");
        String hostBuildingCode = optionalCode(cmd.hostBuildingCode(), 32, "Host building code");
        String notes = optionalText(cmd.notes(), 400, "Notes");

        JdbcClient db = JdbcClient.create(ds);
        requireDistrict(db, cmd.sendingDistrictId());
        requireDistrict(db, cmd.hostDistrictId());

        try {
            long newId = new ActorContextConnection(ds).callAs(actorUserId, conn -> insertReturningId(conn, """
                    INSERT INTO dbo.consortium_program_links (
                        sending_district_id, host_district_id, program_kind,
                        program_name, host_building_code, active, notes, created_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, 1, ?, ?)
                    """, ps -> {
                ps.setLong(1, cmd.sendingDistrictId());
                ps.setLong(2, cmd.hostDistrictId());
                ps.setString(3, programKind.dbValue());
                ps.setString(4, programName);
                setNullableString(ps, 5, hostBuildingCode);
                setNullableString(ps, 6, notes);
                ps.setLong(7, actorUserId);
            }));
            return findProgramLinkById(db, newId)
                    .orElseThrow(() -> new IllegalStateException("Created program link missing: " + newId));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create regional program link", e);
        }
    }

    /** Activates or deactivates an existing regional program link. */
    public void toggleProgramLink(DataSource ds, long actorUserId, long linkId, boolean active) {
        requireAccess(ds, actorUserId);
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.consortium_program_links
                           SET active = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = ?
                        """)) {
                    ps.setBoolean(1, active);
                    ps.setLong(2, linkId);
                    return ps.executeUpdate();
                }
            });
            if (updated == 0) {
                throw new ConsortiumValidationException("Regional program link not found: " + linkId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update regional program link", e);
        }
    }

    // ---- Deployment Script Exports ----------------------------------------------------------------------

    /** Generates the per-district DBA T-SQL provisioning script and logs an {@code export_scripts} run. */
    public String exportDistrictSqlScript(DataSource ds, long actorUserId, long districtId) {
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        ConsortiumSettingsView settings = loadSettings(db);
        HostedDistrictView district = requireDistrict(db, districtId);

        String script = ConsortiumScriptGenerator.generateDistrictProvisioningSql(settings, district);
        logScriptExport(
                ds, actorUserId, district.id(), district.schemaVersion(),
                "Exported DBA SQL provisioning script for " + district.displayName() + " (" + district.databaseName() + ").");
        return script;
    }

    /** Generates the per-district PowerShell provisioning bundle and logs an {@code export_scripts} run. */
    public String exportDistrictPowerShellScript(DataSource ds, long actorUserId, long districtId) {
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        ConsortiumSettingsView settings = loadSettings(db);
        HostedDistrictView district = requireDistrict(db, districtId);

        String script = ConsortiumScriptGenerator.generateDistrictPowerShellBundle(settings, district);
        logScriptExport(
                ds, actorUserId, district.id(), district.schemaVersion(),
                "Exported PowerShell host & migration bundle for " + district.displayName() + " (" + district.hostname() + ").");
        return script;
    }

    /** Generates the rolling fleet-wide Flyway upgrade PowerShell script and logs an {@code export_scripts} run. */
    public String exportFleetUpgradeScript(DataSource ds, long actorUserId) {
        requireAccess(ds, actorUserId);
        JdbcClient db = JdbcClient.create(ds);
        ConsortiumSettingsView settings = loadSettings(db);
        List<HostedDistrictView> districts = listAllDistricts(db);

        String script = ConsortiumScriptGenerator.generateFleetUpgradePowerShell(settings, districts);
        logScriptExport(
                ds, actorUserId, null, null,
                "Exported consortium rolling fleet upgrade PowerShell script covering " + districts.size() + " district(s).");
        return script;
    }

    // ---- Query Helpers ----------------------------------------------------------------------------------

    private ConsortiumSettingsView loadSettings(JdbcClient db) {
        return db.sql("""
                        SELECT consortium_name, isd_code, county_hub_url, base_domain,
                               sql_server_host, db_name_prefix, default_sso_provider,
                               default_sso_issuer_url, default_midatahub_enabled,
                               default_terminology_json, default_modules_json, updated_at
                        FROM dbo.consortium_settings
                        WHERE id = 1
                        """)
                .query((rs, rowNum) -> new ConsortiumSettingsView(
                        rs.getString("consortium_name"),
                        rs.getString("isd_code"),
                        rs.getString("county_hub_url"),
                        rs.getString("base_domain"),
                        rs.getString("sql_server_host"),
                        rs.getString("db_name_prefix"),
                        rs.getString("default_sso_provider"),
                        rs.getString("default_sso_issuer_url"),
                        rs.getBoolean("default_midatahub_enabled"),
                        rs.getString("default_terminology_json"),
                        rs.getString("default_modules_json"),
                        readUtcInstant(rs, "updated_at")))
                .optional()
                .orElseGet(() -> new ConsortiumSettingsView(
                        "Regional Education Service Consortium",
                        null,
                        null,
                        "sis.consortium.local",
                        "127.0.0.1:1433",
                        "hydrogen_lea_",
                        "oidc_entra",
                        null,
                        true,
                        "{}",
                        "{}",
                        Instant.now()));
    }

    private List<HostedDistrictView> listAllDistricts(JdbcClient db) {
        return db.sql("""
                        SELECT d.id, d.slug, d.display_name, d.state_district_code, d.entity_kind,
                               d.hostname, d.database_name, d.jdbc_url, d.status,
                               d.blueprint_id, b.display_name AS blueprint_name,
                               d.initial_admin_email, d.initial_admin_name,
                               d.county_hub_connected, d.sso_configured, d.midatahub_configured,
                               d.schema_version, d.student_count_snapshot, d.staff_count_snapshot,
                               d.onboarding_pct, d.last_health_check_at, d.last_health_status,
                               d.last_health_detail, d.provisioned_at
                        FROM dbo.consortium_districts AS d
                        LEFT JOIN dbo.consortium_blueprints AS b ON b.id = d.blueprint_id
                        ORDER BY
                            CASE d.status
                                WHEN N'live' THEN 1
                                WHEN N'onboarding' THEN 2
                                WHEN N'provisioning' THEN 3
                                WHEN N'planned' THEN 4
                                WHEN N'suspended' THEN 5
                                ELSE 6
                            END ASC,
                            d.display_name ASC,
                            d.id ASC
                        """)
                .query(ConsortiumConsoleService::mapDistrictRow)
                .list();
    }

    private Optional<HostedDistrictView> findDistrictById(JdbcClient db, long districtId) {
        return db.sql("""
                        SELECT d.id, d.slug, d.display_name, d.state_district_code, d.entity_kind,
                               d.hostname, d.database_name, d.jdbc_url, d.status,
                               d.blueprint_id, b.display_name AS blueprint_name,
                               d.initial_admin_email, d.initial_admin_name,
                               d.county_hub_connected, d.sso_configured, d.midatahub_configured,
                               d.schema_version, d.student_count_snapshot, d.staff_count_snapshot,
                               d.onboarding_pct, d.last_health_check_at, d.last_health_status,
                               d.last_health_detail, d.provisioned_at
                        FROM dbo.consortium_districts AS d
                        LEFT JOIN dbo.consortium_blueprints AS b ON b.id = d.blueprint_id
                        WHERE d.id = ?
                        """)
                .param(districtId)
                .query(ConsortiumConsoleService::mapDistrictRow)
                .optional();
    }

    private HostedDistrictView requireDistrict(JdbcClient db, long districtId) {
        return findDistrictById(db, districtId)
                .orElseThrow(() -> new ConsortiumValidationException("Hosted district not found: " + districtId));
    }

    private static HostedDistrictView mapDistrictRow(ResultSet rs, int rowNum) throws SQLException {
        long bpRaw = rs.getLong("blueprint_id");
        Long blueprintId = rs.wasNull() ? null : bpRaw;
        return new HostedDistrictView(
                rs.getLong("id"),
                rs.getString("slug"),
                rs.getString("display_name"),
                rs.getString("state_district_code"),
                EntityKind.fromDbValue(rs.getString("entity_kind")),
                rs.getString("hostname"),
                rs.getString("database_name"),
                rs.getString("jdbc_url"),
                DistrictLifecycleStatus.fromDbValue(rs.getString("status")),
                blueprintId,
                rs.getString("blueprint_name"),
                rs.getString("initial_admin_email"),
                rs.getString("initial_admin_name"),
                rs.getBoolean("county_hub_connected"),
                rs.getBoolean("sso_configured"),
                rs.getBoolean("midatahub_configured"),
                rs.getString("schema_version"),
                rs.getInt("student_count_snapshot"),
                rs.getInt("staff_count_snapshot"),
                rs.getInt("onboarding_pct"),
                readUtcInstant(rs, "last_health_check_at"),
                HealthStatus.fromDbValue(rs.getString("last_health_status")),
                rs.getString("last_health_detail"),
                readUtcInstant(rs, "provisioned_at"));
    }

    private List<ConsortiumBlueprintView> listBlueprints(JdbcClient db) {
        return db.sql("""
                        SELECT b.id, b.blueprint_key, b.display_name, b.description, b.entity_kind,
                               b.terminology_json, b.modules_json, b.mapping_profiles_json,
                               b.sso_provider, b.midatahub_enabled, b.active, b.updated_at,
                               (SELECT COUNT(*) FROM dbo.consortium_districts AS d WHERE d.blueprint_id = b.id) AS assigned_count
                        FROM dbo.consortium_blueprints AS b
                        ORDER BY b.active DESC, b.display_name ASC, b.id ASC
                        """)
                .query(ConsortiumConsoleService::mapBlueprintRow)
                .list();
    }

    private Optional<ConsortiumBlueprintView> findBlueprintById(JdbcClient db, long blueprintId) {
        return db.sql("""
                        SELECT b.id, b.blueprint_key, b.display_name, b.description, b.entity_kind,
                               b.terminology_json, b.modules_json, b.mapping_profiles_json,
                               b.sso_provider, b.midatahub_enabled, b.active, b.updated_at,
                               (SELECT COUNT(*) FROM dbo.consortium_districts AS d WHERE d.blueprint_id = b.id) AS assigned_count
                        FROM dbo.consortium_blueprints AS b
                        WHERE b.id = ?
                        """)
                .param(blueprintId)
                .query(ConsortiumConsoleService::mapBlueprintRow)
                .optional();
    }

    private static ConsortiumBlueprintView mapBlueprintRow(ResultSet rs, int rowNum) throws SQLException {
        return new ConsortiumBlueprintView(
                rs.getLong("id"),
                rs.getString("blueprint_key"),
                rs.getString("display_name"),
                rs.getString("description"),
                EntityKind.fromDbValue(rs.getString("entity_kind")),
                rs.getString("terminology_json"),
                rs.getString("modules_json"),
                rs.getString("mapping_profiles_json"),
                rs.getString("sso_provider"),
                rs.getBoolean("midatahub_enabled"),
                rs.getBoolean("active"),
                rs.getInt("assigned_count"),
                readUtcInstant(rs, "updated_at"));
    }

    private List<RegionalProgramLinkView> listProgramLinks(JdbcClient db) {
        return db.sql("""
                        SELECT l.id,
                               l.sending_district_id,
                               s.display_name AS sending_district_name,
                               l.host_district_id,
                               h.display_name AS host_district_name,
                               l.program_kind,
                               l.program_name,
                               l.host_building_code,
                               l.active,
                               l.notes
                        FROM dbo.consortium_program_links AS l
                        JOIN dbo.consortium_districts AS s ON s.id = l.sending_district_id
                        JOIN dbo.consortium_districts AS h ON h.id = l.host_district_id
                        ORDER BY l.active DESC, l.program_name ASC, l.id ASC
                        """)
                .query(ConsortiumConsoleService::mapProgramLinkRow)
                .list();
    }

    private Optional<RegionalProgramLinkView> findProgramLinkById(JdbcClient db, long linkId) {
        return db.sql("""
                        SELECT l.id,
                               l.sending_district_id,
                               s.display_name AS sending_district_name,
                               l.host_district_id,
                               h.display_name AS host_district_name,
                               l.program_kind,
                               l.program_name,
                               l.host_building_code,
                               l.active,
                               l.notes
                        FROM dbo.consortium_program_links AS l
                        JOIN dbo.consortium_districts AS s ON s.id = l.sending_district_id
                        JOIN dbo.consortium_districts AS h ON h.id = l.host_district_id
                        WHERE l.id = ?
                        """)
                .param(linkId)
                .query(ConsortiumConsoleService::mapProgramLinkRow)
                .optional();
    }

    private static RegionalProgramLinkView mapProgramLinkRow(ResultSet rs, int rowNum) throws SQLException {
        return new RegionalProgramLinkView(
                rs.getLong("id"),
                rs.getLong("sending_district_id"),
                rs.getString("sending_district_name"),
                rs.getLong("host_district_id"),
                rs.getString("host_district_name"),
                ProgramKind.fromDbValue(rs.getString("program_kind")),
                rs.getString("program_name"),
                rs.getString("host_building_code"),
                rs.getBoolean("active"),
                rs.getString("notes"));
    }

    private List<ProvisioningRunView> listRecentRuns(JdbcClient db, int limit) {
        return db.sql("""
                        SELECT TOP (?)
                               r.id,
                               r.consortium_district_id,
                               d.display_name AS district_name,
                               r.run_kind,
                               r.status,
                               r.started_at,
                               r.finished_at,
                               r.schema_version_after,
                               r.summary_text,
                               r.detail_log
                        FROM dbo.consortium_provisioning_runs AS r
                        LEFT JOIN dbo.consortium_districts AS d ON d.id = r.consortium_district_id
                        ORDER BY r.started_at DESC, r.id DESC
                        """)
                .param(limit)
                .query(ConsortiumConsoleService::mapRunRow)
                .list();
    }

    private ProvisioningRunView requireRun(JdbcClient db, long runId) {
        return db.sql("""
                        SELECT r.id,
                               r.consortium_district_id,
                               d.display_name AS district_name,
                               r.run_kind,
                               r.status,
                               r.started_at,
                               r.finished_at,
                               r.schema_version_after,
                               r.summary_text,
                               r.detail_log
                        FROM dbo.consortium_provisioning_runs AS r
                        LEFT JOIN dbo.consortium_districts AS d ON d.id = r.consortium_district_id
                        WHERE r.id = ?
                        """)
                .param(runId)
                .query(ConsortiumConsoleService::mapRunRow)
                .optional()
                .orElseThrow(() -> new IllegalStateException("Provisioning run missing: " + runId));
    }

    private static ProvisioningRunView mapRunRow(ResultSet rs, int rowNum) throws SQLException {
        long distRaw = rs.getLong("consortium_district_id");
        Long districtId = rs.wasNull() ? null : distRaw;
        return new ProvisioningRunView(
                rs.getLong("id"),
                districtId,
                rs.getString("district_name"),
                rs.getString("run_kind"),
                rs.getString("status"),
                readUtcInstant(rs, "started_at"),
                readUtcInstant(rs, "finished_at"),
                rs.getString("schema_version_after"),
                rs.getString("summary_text"),
                rs.getString("detail_log"));
    }

    private static FleetSummary computeFleetSummary(List<HostedDistrictView> districts) {
        int live = 0;
        int onboarding = 0;
        int planned = 0;
        int suspended = 0;
        int healthy = 0;
        int totalStudents = 0;
        int totalStaff = 0;
        for (HostedDistrictView d : districts) {
            if (d.status() == DistrictLifecycleStatus.LIVE) {
                live++;
            } else if (d.status() == DistrictLifecycleStatus.ONBOARDING
                    || d.status() == DistrictLifecycleStatus.PROVISIONING) {
                onboarding++;
            } else if (d.status() == DistrictLifecycleStatus.PLANNED) {
                planned++;
            } else if (d.status() == DistrictLifecycleStatus.SUSPENDED) {
                suspended++;
            }
            if (d.lastHealthStatus() == HealthStatus.HEALTHY) {
                healthy++;
            }
            totalStudents += Math.max(0, d.studentCountSnapshot());
            totalStaff += Math.max(0, d.staffCountSnapshot());
        }
        return new FleetSummary(
                districts.size(),
                live,
                onboarding,
                planned,
                suspended,
                healthy,
                totalStudents,
                totalStaff);
    }

    private static List<HostedDistrictView> filterDistricts(
            List<HostedDistrictView> all, String statusFilter, String searchQuery) {
        String normalizedStatus = trimToNull(statusFilter);
        if (normalizedStatus != null && normalizedStatus.equalsIgnoreCase("all")) {
            normalizedStatus = null;
        }
        String normalizedSearch = trimToNull(searchQuery);
        String needle = normalizedSearch == null ? null : normalizedSearch.toLowerCase(Locale.ROOT);

        if (normalizedStatus == null && needle == null) {
            return all;
        }

        List<HostedDistrictView> out = new ArrayList<>();
        for (HostedDistrictView d : all) {
            if (normalizedStatus != null && !d.status().dbValue().equalsIgnoreCase(normalizedStatus)) {
                continue;
            }
            if (needle != null && !matchesSearch(d, needle)) {
                continue;
            }
            out.add(d);
        }
        return List.copyOf(out);
    }

    private static boolean matchesSearch(HostedDistrictView d, String needle) {
        return containsIgnoreCase(d.displayName(), needle)
                || containsIgnoreCase(d.slug(), needle)
                || containsIgnoreCase(d.stateDistrictCode(), needle)
                || containsIgnoreCase(d.hostname(), needle)
                || containsIgnoreCase(d.databaseName(), needle);
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    // ---- Target DB Resolution, Provisioning & Health Probing --------------------------------------------

    private record TargetDbHandle(
            boolean isCurrentDatabase,
            String jdbcUrl,
            String username,
            String password,
            DataSource dataSource) {}

    private record HealthProbeResult(
            String schemaVersion,
            int studentCount,
            int staffCount,
            int onboardingPct) {}

    private TargetDbHandle resolveTargetHandle(DataSource currentDs, JdbcClient currentDb, HostedDistrictView district) {
        String currentDbName = currentDb.sql("SELECT DB_NAME()").query(String.class).optional().orElse("");
        String urlDbName = extractDatabaseName(district.jdbcUrl());
        boolean sameDb = !currentDbName.isBlank()
                && (currentDbName.equalsIgnoreCase(district.databaseName())
                        || (urlDbName != null && currentDbName.equalsIgnoreCase(urlDbName)));

        if (sameDb) {
            Credentials creds = extractCredentials(currentDs);
            return new TargetDbHandle(true, district.jdbcUrl(), creds.username(), creds.password(), currentDs);
        }

        String jdbcUrl = district.jdbcUrl();
        String username = null;
        String password = null;

        if (tenantRegistry != null) {
            Optional<TenantDescriptor> registered = tenantRegistry.findBySlug(district.slug());
            if (registered.isPresent()) {
                TenantDescriptor td = registered.get();
                if (td.jdbcUrl() != null && !td.jdbcUrl().isBlank()) {
                    jdbcUrl = td.jdbcUrl();
                }
                username = td.username();
                password = td.password();
            }
        }

        if (username == null) {
            Credentials creds = extractCredentials(currentDs);
            username = creds.username();
            password = creds.password();
        }
        if (username == null) {
            username = trimToNull(System.getenv("HYDROGEN_SQL_USER"));
            password = System.getenv("HYDROGEN_SQL_PASSWORD");
        }

        String timedUrl = withLoginTimeout(jdbcUrl, PROBE_LOGIN_TIMEOUT_SECONDS);
        DriverManagerDataSource targetDs = username != null
                ? new DriverManagerDataSource(timedUrl, username, password == null ? "" : password)
                : new DriverManagerDataSource(timedUrl);
        return new TargetDbHandle(false, timedUrl, username, password, targetDs);
    }

    private record Credentials(String username, String password) {}

    private static Credentials extractCredentials(DataSource ds) {
        if (ds instanceof DriverManagerDataSource dmds) {
            return new Credentials(dmds.getUsername(), dmds.getPassword());
        }
        try {
            if (ds.isWrapperFor(HikariDataSource.class)) {
                HikariDataSource hds = ds.unwrap(HikariDataSource.class);
                return new Credentials(hds.getUsername(), hds.getPassword());
            }
        } catch (SQLException ignored) {
            // Fall through when wrapper inspection is unsupported.
        }
        return new Credentials(null, null);
    }

    private static void verifyTargetReachable(TargetDbHandle target) throws SQLException {
        if (target.isCurrentDatabase()) {
            try (Connection conn = target.dataSource().getConnection();
                    Statement st = conn.createStatement();
                    ResultSet rs = st.executeQuery("SELECT 1")) {
                rs.next();
            }
            return;
        }
        Connection conn = target.username() != null
                ? DriverManager.getConnection(target.jdbcUrl(), target.username(), target.password() == null ? "" : target.password())
                : DriverManager.getConnection(target.jdbcUrl());
        try (Connection c = conn; Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT 1")) {
            rs.next();
        }
    }

    private static void migrateTargetWithMigrator(HostedDistrictView district, TargetDbHandle target) {
        TenantDescriptor td = new TenantDescriptor(
                district.slug(),
                district.displayName(),
                Set.of(district.hostname()),
                target.jdbcUrl(),
                null,
                target.username(),
                target.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(td), 1);
    }

    private static void seedTargetDistrictProfile(
            DataSource targetDs,
            HostedDistrictView district,
            ConsortiumBlueprintView blueprint,
            StringBuilder detailLog) throws SQLException {
        if (!tableExists(targetDs, "districts")) {
            return;
        }
        boolean hasStateCode = columnExists(targetDs, "districts", "state_district_code");
        boolean hasTerminology = columnExists(targetDs, "districts", "terminology_json");
        String terminologyJson = blueprint != null && hasNonEmptyJsonObject(blueprint.terminologyJson())
                ? blueprint.terminologyJson()
                : null;

        try (Connection conn = targetDs.getConnection()) {
            Long existingId = null;
            try (PreparedStatement ps = conn.prepareStatement("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC");
                    ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong(1);
                }
            }
            if (existingId == null) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO dbo.districts (slug, name) VALUES (?, ?)")) {
                    ps.setString(1, district.slug());
                    ps.setString(2, district.displayName());
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC");
                        ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        existingId = rs.getLong(1);
                    }
                }
                detailLog.append("District Profile: seeded dbo.districts row for ").append(district.displayName()).append(".\n");
            } else {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.districts SET name = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")) {
                    ps.setString(1, district.displayName());
                    ps.setLong(2, existingId);
                    ps.executeUpdate();
                }
                detailLog.append("District Profile: synchronized dbo.districts display name.\n");
            }

            if (existingId != null && hasStateCode && district.stateDistrictCode() != null) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.districts SET state_district_code = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")) {
                    ps.setString(1, district.stateDistrictCode());
                    ps.setLong(2, existingId);
                    ps.executeUpdate();
                }
            }
            if (existingId != null && hasTerminology && terminologyJson != null) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.districts SET terminology_json = ?, updated_at = SYSUTCDATETIME() WHERE id = ?")) {
                    ps.setString(1, terminologyJson);
                    ps.setLong(2, existingId);
                    ps.executeUpdate();
                }
                detailLog.append("Terminology: applied blueprint terminology_json.\n");
            }
        }
    }

    private static void applyTerminologyToTarget(
            DataSource targetDs, String terminologyJson, StringBuilder detailLog) throws SQLException {
        try (Connection conn = targetDs.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.districts
                           SET terminology_json = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE id = (SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC)
                        """)) {
            ps.setString(1, terminologyJson);
            int rows = ps.executeUpdate();
            if (rows > 0) {
                detailLog.append("Terminology: updated dbo.districts.terminology_json.\n");
            }
        }
    }

    private static void applyBlueprintModules(
            DataSource targetDs, String modulesJson, StringBuilder detailLog) throws SQLException {
        if (!hasNonEmptyJsonObject(modulesJson) || !tableExists(targetDs, "district_modules")) {
            return;
        }
        JsonNode root = JSON.readTree(modulesJson);
        int updatedCount = 0;
        try (Connection conn = targetDs.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.district_modules
                           SET enabled = ?,
                               updated_at = SYSUTCDATETIME()
                         WHERE module_key = ?
                        """)) {
            for (Map.Entry<String, JsonNode> entry : root.properties()) {
                String moduleKey = trimToNull(entry.getKey());
                JsonNode val = entry.getValue();
                if (moduleKey == null || val == null || !val.isBoolean()) {
                    continue;
                }
                ps.setBoolean(1, val.booleanValue());
                ps.setString(2, moduleKey.toLowerCase(Locale.ROOT));
                updatedCount += ps.executeUpdate();
            }
        }
        if (updatedCount > 0) {
            detailLog.append("Modules: applied ").append(updatedCount).append(" blueprint module switch(es).\n");
        }
    }

    private static Long ensureInitialAdminUser(
            DataSource targetDs, HostedDistrictView district, StringBuilder detailLog) throws SQLException {
        String email = trimToNull(district.initialAdminEmail());
        if (email == null || !tableExists(targetDs, "users")) {
            return null;
        }
        String normalizedEmail = email.toLowerCase(Locale.ROOT);
        String rawDisplayName = trimToNull(district.initialAdminName());
        int at = normalizedEmail.indexOf('@');
        String displayName = rawDisplayName != null
                ? rawDisplayName
                : (at > 0 ? normalizedEmail.substring(0, at) : normalizedEmail);

        try (Connection conn = targetDs.getConnection()) {
            Long userId = findUserIdByEmail(conn, normalizedEmail);
            if (userId == null) {
                userId = insertReturningId(conn, """
                        INSERT INTO dbo.users (email, display_name, status)
                        VALUES (?, ?, N'active')
                        """, ps -> {
                    ps.setString(1, normalizedEmail);
                    ps.setString(2, displayName);
                });
                detailLog.append("Initial Admin: created active user ").append(normalizedEmail).append(".\n");
            } else {
                detailLog.append("Initial Admin: verified existing user ").append(normalizedEmail).append(".\n");
            }

            if (tableExists(targetDs, "auth_identities")) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        IF NOT EXISTS (
                            SELECT 1 FROM dbo.auth_identities
                            WHERE user_id = ? AND provider = N'email_otp'
                        )
                        INSERT INTO dbo.auth_identities (user_id, provider, email)
                        VALUES (?, N'email_otp', ?)
                        """)) {
                    ps.setLong(1, userId);
                    ps.setLong(2, userId);
                    ps.setString(3, normalizedEmail);
                    ps.executeUpdate();
                }
            }

            if (tableExists(targetDs, "roles") && tableExists(targetDs, "user_role_assignments")) {
                Long adminRoleId = null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT TOP (1) id FROM dbo.roles WHERE role_key = N'district_admin'");
                        ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        adminRoleId = rs.getLong(1);
                    }
                }
                if (adminRoleId != null) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            IF NOT EXISTS (
                                SELECT 1 FROM dbo.user_role_assignments
                                WHERE user_id = ? AND role_id = ? AND school_id IS NULL AND active = 1
                            )
                            INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                            VALUES (?, ?, NULL, 1)
                            """)) {
                        ps.setLong(1, userId);
                        ps.setLong(2, adminRoleId);
                        ps.setLong(3, userId);
                        ps.setLong(4, adminRoleId);
                        ps.executeUpdate();
                    }
                    detailLog.append("Initial Admin: ensured district_admin role assignment.\n");
                }
            }
            return userId;
        }
    }

    private static void applyBlueprintMappingProfiles(
            DataSource targetDs,
            String mappingProfilesJson,
            Long createdByUserId,
            StringBuilder detailLog) throws SQLException {
        if (mappingProfilesJson == null || mappingProfilesJson.isBlank()
                || !tableExists(targetDs, "onboarding_mapping_profiles")) {
            return;
        }
        JsonNode root = JSON.readTree(mappingProfilesJson);
        if (root == null || !root.isArray() || root.isEmpty()) {
            return;
        }
        Long ownerUserId = createdByUserId != null ? createdByUserId : resolveAnyActiveUserId(targetDs);
        if (ownerUserId == null) {
            detailLog.append("Mapping Profiles: skipped (no active user exists in target database yet).\n");
            return;
        }

        int applied = 0;
        try (Connection conn = targetDs.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        IF EXISTS (
                            SELECT 1 FROM dbo.onboarding_mapping_profiles
                            WHERE import_kind = ? AND profile_name = ?
                        )
                            UPDATE dbo.onboarding_mapping_profiles
                               SET column_map_json = ?,
                                   updated_at = SYSUTCDATETIME()
                             WHERE import_kind = ? AND profile_name = ?
                        ELSE
                            INSERT INTO dbo.onboarding_mapping_profiles (
                                profile_name, import_kind, column_map_json, created_by_user_id
                            )
                            VALUES (?, ?, ?, ?)
                        """)) {
            Iterator<JsonNode> it = root.iterator();
            while (it.hasNext()) {
                JsonNode item = it.next();
                if (!item.isObject()) {
                    continue;
                }
                String profileName = trimToNull(textField(item, "profileName", "profile_name"));
                String importKind = trimToNull(textField(item, "importKind", "import_kind"));
                if (profileName == null || importKind == null) {
                    continue;
                }
                String normalizedKind = importKind.toLowerCase(Locale.ROOT);
                if (!VALID_IMPORT_KINDS.contains(normalizedKind)) {
                    continue;
                }
                if (profileName.length() > 120) {
                    profileName = profileName.substring(0, 120);
                }
                JsonNode mapNode = item.has("columnMap") ? item.get("columnMap")
                        : (item.has("column_map") ? item.get("column_map") : item.get("columnMapJson"));
                String mapJson = "{}";
                if (mapNode != null) {
                    if (mapNode.isObject()) {
                        mapJson = JSON.writeValueAsString(mapNode);
                    } else if (mapNode.isString() && hasNonEmptyJsonObject(mapNode.asString())) {
                        mapJson = mapNode.asString().trim();
                    }
                }
                ps.setString(1, normalizedKind);
                ps.setString(2, profileName);
                ps.setString(3, mapJson);
                ps.setString(4, normalizedKind);
                ps.setString(5, profileName);
                ps.setString(6, profileName);
                ps.setString(7, normalizedKind);
                ps.setString(8, mapJson);
                ps.setLong(9, ownerUserId);
                ps.executeUpdate();
                applied++;
            }
        }
        if (applied > 0) {
            detailLog.append("Mapping Profiles: synced ").append(applied).append(" onboarding column mapping profile(s).\n");
        }
    }

    private static HealthProbeResult probeReachableDatabase(DataSource targetDs, String expectedDbName) throws SQLException {
        String schemaVersion = null;
        int studentCount = 0;
        int staffCount = 0;
        int onboardingPct = 0;

        try (Connection conn = targetDs.getConnection()) {
            if (tableExists(conn, "flyway_schema_history")) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT TOP (1) version
                        FROM dbo.flyway_schema_history
                        WHERE success = 1 AND version IS NOT NULL
                        ORDER BY installed_rank DESC
                        """);
                        ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String raw = trimToNull(rs.getString(1));
                        if (raw != null) {
                            schemaVersion = raw.startsWith("V") || raw.startsWith("v")
                                    ? raw.toUpperCase(Locale.ROOT)
                                    : "V" + raw;
                        }
                    }
                }
            }
            if (tableExists(conn, "students")) {
                studentCount = querySingleInt(conn, "SELECT COUNT(*) FROM dbo.students WHERE status = N'active'");
            }
            if (tableExists(conn, "users")) {
                staffCount = querySingleInt(conn, "SELECT COUNT(*) FROM dbo.users WHERE status = N'active'");
            }
            onboardingPct = computeTargetOnboardingPct(conn, studentCount, staffCount);
        }
        return new HealthProbeResult(schemaVersion, studentCount, staffCount, clampPct(onboardingPct));
    }

    private static int computeTargetOnboardingPct(Connection conn, int activeStudents, int activeUsers) throws SQLException {
        if (tableExists(conn, "district_onboarding_state")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT TOP (1) status FROM dbo.district_onboarding_state WHERE id = 1");
                    ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String status = trimToNull(rs.getString(1));
                    if ("live".equalsIgnoreCase(status)) {
                        return 100;
                    }
                    if ("ready_for_launch".equalsIgnoreCase(status)) {
                        return 85;
                    }
                }
            }
        }
        int done = 0;
        int total = 7;
        if (tableExists(conn, "districts") && querySingleInt(conn, "SELECT COUNT(*) FROM dbo.districts") > 0) {
            done++;
        }
        if (tableExists(conn, "schools") && querySingleInt(conn, "SELECT COUNT(*) FROM dbo.schools WHERE active = 1") > 0) {
            done++;
        }
        if (tableExists(conn, "school_years") && querySingleInt(conn, "SELECT COUNT(*) FROM dbo.school_years WHERE is_current = 1") > 0) {
            done++;
        }
        if (tableExists(conn, "terms") && querySingleInt(conn, "SELECT COUNT(*) FROM dbo.terms") > 0) {
            done++;
        }
        if (activeUsers > 0) {
            done++;
        }
        if (activeStudents > 0) {
            done++;
        }
        if (tableExists(conn, "sections") && querySingleInt(conn, "SELECT COUNT(*) FROM dbo.sections WHERE active = 1") > 0) {
            done++;
        }
        return (int) Math.round((done * 100.0) / total);
    }

    private static Long resolveTargetUserId(DataSource targetDs, long preferredActorId, String preferredEmail) throws SQLException {
        if (!tableExists(targetDs, "users")) {
            return null;
        }
        try (Connection conn = targetDs.getConnection()) {
            if (preferredActorId > 0) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM dbo.users WHERE id = ? AND status = N'active'")) {
                    ps.setLong(1, preferredActorId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            return rs.getLong(1);
                        }
                    }
                }
            }
            if (preferredEmail != null && !preferredEmail.isBlank()) {
                Long byEmail = findUserIdByEmail(conn, preferredEmail.trim().toLowerCase(Locale.ROOT));
                if (byEmail != null) {
                    return byEmail;
                }
            }
        }
        return resolveAnyActiveUserId(targetDs);
    }

    private static Long resolveAnyActiveUserId(DataSource targetDs) throws SQLException {
        try (Connection conn = targetDs.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT TOP (1) id FROM dbo.users WHERE status = N'active' ORDER BY id ASC");
                ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return rs.getLong(1);
            }
        }
        return null;
    }

    private static Long findUserIdByEmail(Connection conn, String email) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT TOP (1) id FROM dbo.users WHERE email = ?")) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        return null;
    }

    // ---- Audit Run Logging ------------------------------------------------------------------------------

    private void logScriptExport(
            DataSource ds, long actorUserId, Long districtId, String schemaVersion, String summary) {
        Instant now = Instant.now();
        String safeSummary = truncate(summary, 400);
        try {
            new ActorContextConnection(ds).runAs(actorUserId, conn -> insertProvisioningRun(
                    conn, districtId, "export_scripts", "succeeded",
                    now, schemaVersion, safeSummary, safeSummary, actorUserId));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to log script export run", e);
        }
    }

    private static long insertProvisioningRun(
            Connection conn,
            Long consortiumDistrictId,
            String runKind,
            String status,
            Instant startedAt,
            String schemaVersionAfter,
            String summaryText,
            String detailLog,
            long executedByUserId) throws SQLException {
        LocalDateTime startedUtc = LocalDateTime.ofInstant(
                startedAt == null ? Instant.now() : startedAt, ZoneOffset.UTC);
        return insertReturningId(conn, """
                INSERT INTO dbo.consortium_provisioning_runs (
                    consortium_district_id, run_kind, status, started_at, finished_at,
                    schema_version_after, summary_text, detail_log, executed_by_user_id
                )
                VALUES (?, ?, ?, ?, SYSUTCDATETIME(), ?, ?, ?, ?)
                """, ps -> {
            setNullableLong(ps, 1, consortiumDistrictId);
            ps.setString(2, runKind);
            ps.setString(3, status);
            ps.setObject(4, startedUtc);
            setNullableString(ps, 5, schemaVersionAfter);
            ps.setString(6, truncate(summaryText, 400));
            setNullableString(ps, 7, detailLog);
            ps.setLong(8, executedByUserId);
        });
    }

    private static void ensureSingletonSettingsRow(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    IF NOT EXISTS (SELECT 1 FROM dbo.consortium_settings WHERE id = 1)
                        INSERT INTO dbo.consortium_settings (id) VALUES (1)
                    """);
        }
    }

    // ---- Validation & Low-Level JDBC Helpers ------------------------------------------------------------

    private static String requireText(String raw, int maxLen, String label) {
        String val = trimToNull(raw);
        if (val == null) {
            throw new ConsortiumValidationException(label + " is required.");
        }
        if (val.length() > maxLen) {
            throw new ConsortiumValidationException(label + " must be " + maxLen + " characters or fewer.");
        }
        return val;
    }

    private static String optionalText(String raw, int maxLen, String label) {
        String val = trimToNull(raw);
        if (val != null && val.length() > maxLen) {
            throw new ConsortiumValidationException(label + " must be " + maxLen + " characters or fewer.");
        }
        return val;
    }

    private static String optionalCode(String raw, int maxLen, String label) {
        String val = trimToNull(raw);
        if (val == null) {
            return null;
        }
        if (val.length() > maxLen || !STATE_CODE_PATTERN.matcher(val).matches()) {
            throw new ConsortiumValidationException(
                    label + " may use letters, digits, hyphens, or underscores (up to " + maxLen + " characters).");
        }
        return val;
    }

    private static String optionalHttpUrl(String raw, int maxLen, String label) {
        String val = trimToNull(raw);
        if (val == null) {
            return null;
        }
        if (val.length() > maxLen) {
            throw new ConsortiumValidationException(label + " must be " + maxLen + " characters or fewer.");
        }
        String lower = val.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            throw new ConsortiumValidationException(label + " must start with https:// or http://.");
        }
        return val;
    }

    private static String requireHostname(String raw, int maxLen, String label) {
        String val = trimToNull(raw);
        if (val == null) {
            throw new ConsortiumValidationException(label + " is required.");
        }
        String lower = val.toLowerCase(Locale.ROOT);
        if (lower.length() > maxLen || !HOSTNAME_PATTERN.matcher(lower).matches()) {
            throw new ConsortiumValidationException(
                    label + " must be a valid DNS domain name (letters, digits, dots, hyphens).");
        }
        return lower;
    }

    private static String requireSqlServerHost(String raw) {
        String val = trimToNull(raw);
        if (val == null) {
            throw new ConsortiumValidationException("SQL Server host is required.");
        }
        if (val.length() > 200 || SQL_HOST_FORBIDDEN.matcher(val).find()) {
            throw new ConsortiumValidationException(
                    "SQL Server host must be 200 characters or fewer and cannot contain whitespace or semicolons.");
        }
        return val;
    }

    private static String requireDbPrefix(String raw) {
        String val = trimToNull(raw);
        if (val == null) {
            throw new ConsortiumValidationException("Database name prefix is required.");
        }
        if (!DB_PREFIX_PATTERN.matcher(val).matches()) {
            throw new ConsortiumValidationException(
                    "Database name prefix must start with a letter or underscore and use letters, digits, or underscores (max 40 chars).");
        }
        return val;
    }

    private static String normalizeSsoProvider(String raw) {
        String val = trimToNull(raw);
        if (val == null) {
            return "oidc_entra";
        }
        String lower = val.toLowerCase(Locale.ROOT);
        if (!VALID_SSO_PROVIDERS.contains(lower)) {
            throw new ConsortiumValidationException("Unsupported SSO provider: " + raw);
        }
        return lower;
    }

    private static String optionalEmail(String raw) {
        String val = trimToNull(raw);
        if (val == null) {
            return null;
        }
        String lower = val.toLowerCase(Locale.ROOT);
        if (lower.length() > 320 || !EMAIL_PATTERN.matcher(lower).matches()) {
            throw new ConsortiumValidationException("Enter a valid initial administrator email address.");
        }
        return lower;
    }

    private static String normalizeJsonObject(String raw, String label) {
        String val = trimToNull(raw);
        if (val == null) {
            return "{}";
        }
        try {
            JsonNode node = JSON.readTree(val);
            if (node == null || !node.isObject()) {
                throw new ConsortiumValidationException(label + " must be a valid JSON object.");
            }
            return val;
        } catch (ConsortiumValidationException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ConsortiumValidationException(label + " is not valid JSON.");
        }
    }

    private static String normalizeJsonArray(String raw, String label) {
        String val = trimToNull(raw);
        if (val == null) {
            return "[]";
        }
        try {
            JsonNode node = JSON.readTree(val);
            if (node == null || !node.isArray()) {
                throw new ConsortiumValidationException(label + " must be a valid JSON array.");
            }
            return val;
        } catch (ConsortiumValidationException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ConsortiumValidationException(label + " is not valid JSON.");
        }
    }

    private static boolean hasNonEmptyJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            JsonNode node = JSON.readTree(raw);
            return node != null && node.isObject() && node.size() > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String textField(JsonNode obj, String primary, String fallback) {
        if (obj.has(primary) && obj.get(primary).isString()) {
            return obj.get(primary).asString();
        }
        if (obj.has(fallback) && obj.get(fallback).isString()) {
            return obj.get(fallback).asString();
        }
        return null;
    }

    private static String buildDefaultJdbcUrl(String sqlServerHost, String databaseName) {
        return "jdbc:sqlserver://" + sqlServerHost
                + ";databaseName=" + databaseName
                + ";encrypt=true;trustServerCertificate=true";
    }

    private static String extractDatabaseName(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return null;
        }
        Matcher m = JDBC_DB_NAME.matcher(jdbcUrl);
        return m.find() ? trimToNull(m.group(1)) : null;
    }

    private static String withLoginTimeout(String jdbcUrl, int seconds) {
        if (jdbcUrl == null) {
            return "";
        }
        if (JDBC_LOGIN_TIMEOUT.matcher(jdbcUrl).find()) {
            return JDBC_LOGIN_TIMEOUT.matcher(jdbcUrl).replaceAll(match -> {
                String matched = match.group();
                return matched.startsWith(";") ? ";loginTimeout=" + seconds : "loginTimeout=" + seconds;
            });
        }
        return jdbcUrl.endsWith(";")
                ? jdbcUrl + "loginTimeout=" + seconds
                : jdbcUrl + ";loginTimeout=" + seconds;
    }

    private static String sanitizeJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null) {
            return "";
        }
        return JDBC_PASSWORD.matcher(jdbcUrl).replaceAll("$1***");
    }

    private static boolean hasSqlCause(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String safeMessage(Throwable t) {
        Throwable cur = t;
        String msg = null;
        while (cur != null) {
            if (cur.getMessage() != null && !cur.getMessage().isBlank()) {
                msg = cur.getMessage();
            }
            cur = cur.getCause();
        }
        if (msg == null) {
            return t == null ? "Unknown error" : t.getClass().getSimpleName();
        }
        return sanitizeJdbcUrl(msg);
    }

    private static boolean tableExists(DataSource ds, String tableName) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            return tableExists(conn, tableName);
        }
    }

    private static boolean tableExists(Connection conn, String tableName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT OBJECT_ID(?, N'U')")) {
            ps.setString(1, "dbo." + tableName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getObject(1) != null;
            }
        }
    }

    private static boolean columnExists(DataSource ds, String tableName, String columnName) throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT COL_LENGTH(?, ?)")) {
            ps.setString(1, "dbo." + tableName);
            ps.setString(2, columnName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getObject(1) != null;
            }
        }
    }

    private static int querySingleInt(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static long queryLong(JdbcClient db, String sql, Object... params) {
        JdbcClient.StatementSpec spec = db.sql(sql);
        if (params != null && params.length > 0) {
            spec = spec.params(params);
        }
        Long val = spec.query(Long.class).single();
        return val == null ? 0L : val;
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        return ldt == null ? null : ldt.toInstant(ZoneOffset.UTC);
    }

    @FunctionalInterface
    private interface StatementBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private static long insertReturningId(Connection conn, String sql, StatementBinder binder) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            binder.bind(ps);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
        }
        throw new SQLException("Expected generated key from INSERT statement.");
    }

    private static int clampPct(int pct) {
        return Math.max(0, Math.min(100, pct));
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen - 3) + "...";
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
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
}
