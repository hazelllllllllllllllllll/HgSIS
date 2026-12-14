package org.hydrogen.domain.integrations;

import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Authorization evaluator for the Central Integration Hub ({@code V034}/{@code V035}).
 *
 * <p>Checks {@code dbo.district_modules('integrations') = 1} fail-closed on every call. Supports
 * least-privilege {@code it_technician} ({@code reach = 'none'}) access for monitoring
 * ({@code integrations.hub}) and sync/retry operations ({@code integrations.sync_run}) while
 * withholding credential rotation ({@code integrations.credentials}) and configuration management
 * ({@code integrations.manage}) unless explicitly granted.
 */
public class IntegrationAccessService {

    public static final String MODULE_KEY = "integrations";
    public static final String PERM_HUB = "integrations.hub";
    public static final String PERM_MANAGE = "integrations.manage";
    public static final String PERM_CREDENTIALS = "integrations.credentials";
    public static final String PERM_SYNC_RUN = "integrations.sync_run";
    public static final String PERM_WEBHOOKS = "integrations.webhooks";
    public static final String PERM_OAUTH_APPS = "integrations.oauth_apps";

    public record IntegrationAccess(
            boolean moduleEnabled,
            boolean canHub,
            boolean canManage,
            boolean canCredentials,
            boolean canSyncRun,
            boolean canWebhooks,
            boolean canOAuthApps,
            boolean reachNoneOnly) {

        public static IntegrationAccess denied(boolean moduleEnabled) {
            return new IntegrationAccess(moduleEnabled, false, false, false, false, false, false, false);
        }

        public boolean hasHubAccess() {
            return moduleEnabled && canHub;
        }
    }

    public boolean isModuleEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'integrations'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    public IntegrationAccess accessFor(DataSource ds, long userId) {
        Objects.requireNonNull(ds, "ds");
        if (!isModuleEnabled(ds) || userId <= 0) {
            return IntegrationAccess.denied(false);
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record Row(String reach, String perm) {}
        List<Row> rows = jdbc.sql("""
                        SELECT r.reach, rp.permission_key
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id AND u.status = N'active'
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND rp.permission_key LIKE N'integrations.%'
                        """)
                .param(userId)
                .query((rs, n) -> new Row(rs.getString("reach"), rs.getString("permission_key")))
                .list();

        if (rows.isEmpty()) {
            return IntegrationAccess.denied(true);
        }

        boolean hub = false;
        boolean manage = false;
        boolean credentials = false;
        boolean syncRun = false;
        boolean webhooks = false;
        boolean oauthApps = false;
        boolean hasAnyNonNoneReach = false;

        for (Row row : rows) {
            switch (row.perm()) {
                case PERM_HUB -> hub = true;
                case PERM_MANAGE -> manage = true;
                case PERM_CREDENTIALS -> credentials = true;
                case PERM_SYNC_RUN -> syncRun = true;
                case PERM_WEBHOOKS -> webhooks = true;
                case PERM_OAUTH_APPS -> oauthApps = true;
                default -> { /* ignore */ }
            }
            if (!"none".equals(row.reach())) {
                hasAnyNonNoneReach = true;
            }
        }

        if (!hasAnyNonNoneReach) {
            Integer nonNone = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.user_role_assignments AS ura
                            JOIN dbo.roles AS r ON r.id = ura.role_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND r.reach <> N'none'
                            """)
                    .param(userId)
                    .query(Integer.class)
                    .optional()
                    .orElse(0);
            hasAnyNonNoneReach = nonNone > 0;
        }

        return new IntegrationAccess(
                true, hub, manage, credentials, syncRun, webhooks, oauthApps, !hasAnyNonNoneReach);
    }

    public IntegrationAccess requireHub(DataSource ds, long userId) {
        IntegrationAccess access = accessFor(ds, userId);
        if (!access.hasHubAccess()) {
            throw new SecurityException("Not authorized to open the Integration Hub.");
        }
        return access;
    }

    public IntegrationAccess requireManage(DataSource ds, long userId) {
        IntegrationAccess access = accessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canManage()) {
            throw new SecurityException("Not authorized to manage integration configurations.");
        }
        return access;
    }

    public IntegrationAccess requireCredentials(DataSource ds, long userId) {
        IntegrationAccess access = accessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canCredentials()) {
            throw new SecurityException("Not authorized to manage integration credentials.");
        }
        return access;
    }

    public IntegrationAccess requireSyncRun(DataSource ds, long userId) {
        IntegrationAccess access = accessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canSyncRun()) {
            throw new SecurityException("Not authorized to run integration health checks or syncs.");
        }
        return access;
    }

    public IntegrationAccess requireWebhooks(DataSource ds, long userId) {
        IntegrationAccess access = accessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canWebhooks()) {
            throw new SecurityException("Not authorized to manage outbound webhooks.");
        }
        return access;
    }

    public IntegrationAccess requireOAuthApps(DataSource ds, long userId) {
        IntegrationAccess access = accessFor(ds, userId);
        if (!access.moduleEnabled() || !access.canOAuthApps()) {
            throw new SecurityException("Not authorized to manage OAuth 2.0 applications.");
        }
        return access;
    }
}
