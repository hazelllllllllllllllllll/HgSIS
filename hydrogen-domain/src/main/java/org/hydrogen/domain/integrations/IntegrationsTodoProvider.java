package org.hydrogen.domain.integrations;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoSeverity;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Evaluates the Smart Home To-Do rule {@code todos.integrations_attention} ({@code V034}), gated
 * fail-closed on {@code dbo.district_modules('integrations') = 1} and evaluated via
 * {@link HomeReach#permissionScope(String)} ({@code anyPermissions}) so both {@code district_admin}
 * and {@code reach = 'none'} {@code it_technician} users receive integration failure alerts without
 * exposing any student records.
 */
public final class IntegrationsTodoProvider {

    public static final String PERM_INTEGRATIONS_ATTENTION = "todos.integrations_attention";
    public static final String RULE_INTEGRATIONS_ATTENTION = "integrations_attention";

    public static boolean hasRule(String ruleId) {
        return RULE_INTEGRATIONS_ATTENTION.equals(ruleId);
    }

    /** True when the signed-in user holds {@code todos.integrations_attention} (including {@code reach = 'none'} roles). */
    public boolean hasPermission(HomeReach reach) {
        return reach != null && reach.hasPermission(PERM_INTEGRATIONS_ATTENTION);
    }

    /** Evaluates open integration attention items for {@code reach}. Returns counts and links only, never PII. */
    public List<TodoItem> evaluate(DataSource ds, HomeReach reach, LocalDate today) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(reach, "reach");
        Objects.requireNonNull(today, "today");
        if (!hasPermission(reach) || !isModuleEnabled(ds)) {
            return List.of();
        }
        PermissionScope scope = reach.permissionScope(PERM_INTEGRATIONS_ATTENTION);
        if (scope.isEmpty()) {
            return List.of();
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        record Summary(long openCount, long criticalCount) {}
        Summary summary = jdbc.sql("""
                        SELECT COUNT(*) AS open_n,
                               SUM(CASE WHEN ai.severity = N'critical' THEN 1 ELSE 0 END) AS crit_n
                        FROM dbo.integration_attention_items AS ai
                        JOIN dbo.integration_connections AS c ON c.id = ai.connection_id
                        WHERE ai.resolved_at IS NULL
                          AND c.status <> N'disabled'
                        """)
                .query((rs, n) -> {
                    long open = rs.getLong("open_n");
                    long crit = rs.getLong("crit_n");
                    return new Summary(open, rs.wasNull() ? 0L : crit);
                })
                .single();

        if (summary.openCount() <= 0) {
            return List.of();
        }

        TodoSeverity severity = summary.criticalCount() > 0 ? TodoSeverity.CRITICAL : TodoSeverity.WARNING;
        String key = RULE_INTEGRATIONS_ATTENTION + ":district";
        return List.of(new TodoItem(
                key,
                RULE_INTEGRATIONS_ATTENTION,
                "Integrations need attention",
                "Connected external services have failed sync batches, expiring credentials, or degraded health.",
                severity,
                summary.openCount(),
                "/integrations?tab=attention",
                null,
                "District",
                false,
                null,
                false,
                true));
    }

    /** Evaluates only {@code ruleId} (for TodoEngine dismiss validation). */
    public List<TodoItem> evaluateRule(DataSource ds, HomeReach reach, LocalDate today, String ruleId) {
        if (!hasRule(ruleId)) {
            return List.of();
        }
        return evaluate(ds, reach, today);
    }

    private static boolean isModuleEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'integrations'")
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }
}
