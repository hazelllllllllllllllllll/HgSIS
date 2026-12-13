package org.hydrogen.domain.home;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.hydrogen.spi.SpiVersion;
import org.hydrogen.spi.TodoRuleProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * To-Do rules supplied by installed plugins ({@link TodoRuleProvider}, found with {@link ServiceLoader}).
 *
 * <p>A plugin rule is data, never code: a {@code reporting} view and a predicate. Before it runs, the rule's id and
 * view name are checked here and the whole {@code SELECT COUNT(*) ... WHERE ...} statement passes the T-SQL
 * allowlist validator; it then runs as the district's {@code sis_query} user with the signed-in person's id in the
 * session, so SQL Server itself limits it to the {@code reporting} views and to the students that person may see.
 * A rule that fails any step is skipped and named in {@link TodoResult#skippedRules()}; it never fails Home.
 *
 * <p>The second validation layer (SQL Server's own description of the query) is not applied: it needs a
 * parameter-binding executor over {@code SisQueryRunner}, which does not exist yet. The validator and
 * {@code sis_query}'s grants are layers one and three.
 */
final class SpiTodoRules {

    /** Item keys appear in URLs and in {@code todo_dismissals.todo_key}; ids must fit that. */
    static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,59}");
    private static final Pattern VIEW = Pattern.compile("reporting\\.[A-Za-z_][A-Za-z0-9_]{0,63}");
    /** How long one plugin rule may run as sis_query before it is skipped. */
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(2);
    private static final Logger log = LoggerFactory.getLogger(SpiTodoRules.class);

    record Counted(TodoRuleProvider.TodoRule rule, long count) {}

    private final List<TodoRuleProvider.TodoRule> rules;
    private final Duration timeout;
    private final SisQueryRunner runner = new SisQueryRunner();
    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();

    SpiTodoRules(ClassLoader loader, Duration timeout) {
        this.timeout = timeout;
        List<TodoRuleProvider.TodoRule> found = new ArrayList<>();
        java.util.Set<String> ids = new java.util.HashSet<>();
        BuiltInTodoRules.ALL.forEach(r -> ids.add(r.id()));
        ids.add(CountDayTodoRule.RULE.id());
        try {
            for (TodoRuleProvider provider : ServiceLoader.load(TodoRuleProvider.class, loader)) {
                if (provider.spiVersion() != SpiVersion.CURRENT) {
                    log.warn("To-Do provider {} was built for SPI version {}; skipped", provider.getClass().getName(),
                            provider.spiVersion());
                    continue;
                }
                for (TodoRuleProvider.TodoRule rule : provider.rules()) {
                    if (ID.matcher(rule.id()).matches() && ids.add(rule.id())) {
                        found.add(rule);
                    } else {
                        log.warn("To-Do rule id '{}' from {} is malformed or already taken; skipped", rule.id(),
                                provider.getClass().getName());
                    }
                }
            }
        } catch (java.util.ServiceConfigurationError | RuntimeException e) {
            log.error("A To-Do provider could not be loaded; plugin rules found before it are kept", e);
        }
        this.rules = List.copyOf(found);
    }

    List<TodoRuleProvider.TodoRule> rules() {
        return rules;
    }

    /** The rules that found something for this person; ids of rules that could not run go into {@code skipped}. */
    List<Counted> evaluate(TenantDescriptor tenant, long userId, List<String> skipped) {
        List<Counted> counted = new ArrayList<>();
        for (TodoRuleProvider.TodoRule rule : rules) {
            try {
                long count = count(tenant, userId, rule);
                if (count > 0) {
                    counted.add(new Counted(rule, count));
                }
            } catch (RuntimeException e) {
                log.warn("To-Do rule {} did not run: {}", rule.id(), e.getMessage());
                skipped.add(rule.id());
            }
        }
        return counted;
    }

    private long count(TenantDescriptor tenant, long userId, TodoRuleProvider.TodoRule rule) {
        if (!VIEW.matcher(rule.reportingView()).matches() || rule.whereClause().isBlank()) {
            throw new IllegalArgumentException("not a reporting view with a predicate");
        }
        String sql = "SELECT COUNT(*) AS n FROM " + rule.reportingView() + " WHERE (" + rule.whereClause() + ")";
        ValidationResult validated = validator.validate(sql, ValidationPolicy.DEFAULT);
        if (!validated.valid()) {
            throw new IllegalArgumentException("refused by the T-SQL validator: " + validated.errorCode());
        }
        var result = runner.queryAsUser(tenant, userId, validated.sql(), timeout);
        Object n = result.rows().isEmpty() ? 0 : result.rows().getFirst().get("n");
        return n instanceof Number number ? number.longValue() : 0;
    }
}
