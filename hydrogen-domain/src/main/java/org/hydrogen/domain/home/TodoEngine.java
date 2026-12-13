package org.hydrogen.domain.home;

import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.domain.home.BuiltInTodoRules.Finding;
import org.hydrogen.state.mi.StateCompliancePackRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Works out the To-Do panel for one signed-in person: the nine built-in rules plus any rules plugins supply through
 * {@code TodoRuleProvider}, each limited to the person's reach, then the person's own dismissals and snoozes.
 *
 * <p>Nothing is stored except the dismissals. Counts are computed on each request from indexed lookups (the built-in
 * rules are eight grouped queries and, only while Count Day is in its window, the state audit), so a fixed record
 * disappears from the panel the moment it is fixed and there is no stale list to reconcile.
 */
@Component
public class TodoEngine {

    /** What a dismissed item's key must look like: it is a URL segment and a {@code todo_dismissals.todo_key}. */
    public static final Pattern KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,119}");
    public static final Duration SNOOZE = Duration.ofHours(24);

    private static final Logger log = LoggerFactory.getLogger(TodoEngine.class);

    private final HomeReachService reaches;
    private final CountDayTodoRule countDay;
    private final SpiTodoRules spi;
    private final Clock clock;

    @Autowired
    public TodoEngine(HomeReachService reaches, @Value("${hydrogen.state-code:MI}") String stateCode) {
        this(reaches, stateCode, Clock.systemDefaultZone(), TodoEngine.class.getClassLoader());
    }

    /** @param loader where plugin To-Do rules (and the state packs) are looked up with {@code ServiceLoader} */
    public TodoEngine(HomeReachService reaches, String stateCode, Clock clock, ClassLoader loader) {
        this(reaches, stateCode, clock, loader, SpiTodoRules.DEFAULT_TIMEOUT);
    }

    /** @param pluginRuleTimeout how long one plugin rule may run before it is skipped (2 seconds by default) */
    public TodoEngine(HomeReachService reaches, String stateCode, Clock clock, ClassLoader loader,
            Duration pluginRuleTimeout) {
        this.reaches = Objects.requireNonNull(reaches, "reaches");
        this.clock = Objects.requireNonNull(clock, "clock");
        StateCompliancePackRegistry registry = null;
        try {
            registry = StateCompliancePackRegistry.fromServiceLoader(loader);
        } catch (RuntimeException | java.util.ServiceConfigurationError e) {
            log.error("State compliance packs could not be loaded; the Count Day To-Do is off", e);
        }
        this.countDay = new CountDayTodoRule(registry, stateCode);
        this.spi = new SpiTodoRules(loader, Objects.requireNonNull(pluginRuleTimeout, "pluginRuleTimeout"));
    }

    /** Ids of the plugin rules this engine found, for diagnostics and tests. */
    public List<String> pluginRuleIds() {
        return spi.rules().stream().map(r -> r.id()).toList();
    }

    /**
     * @param showDismissed also list the items the person has dismissed or snoozed, marked {@code dismissed}
     */
    public TodoResult compute(DataSource ds, TenantDescriptor tenant, long userId, boolean showDismissed) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(tenant, "tenant");
        HomeReach reach = reaches.reachOf(ds, userId);
        LocalDate today = LocalDate.now(clock);
        LocalTime now = LocalTime.now(clock);
        long schoolYear = HomeSql.currentSchoolYear(ds);
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, String> schoolNames = new HashMap<>();
        jdbc.sql("SELECT id, name FROM dbo.schools").query((rs, n) -> {
            schoolNames.put(rs.getLong("id"), rs.getString("name"));
            return null;
        }).list();

        List<TodoItem> items = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        boolean hasReach = reach.hasOffice() || reach.hasTeaching();
        if (schoolYear > 0 && hasReach) {
            List<Finding> findings = new ArrayList<>(new BuiltInTodoRules(ds, reach, schoolYear, today, now).evaluate());
            if (reach.hasOffice()) {
                List<Long> schools = reach.officeDistrictWide()
                        ? jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1").query(Long.class).list()
                        : List.copyOf(reach.officeSchoolIds());
                try {
                    findings.addAll(countDay.evaluate(ds, reach, schoolYear, today, schools));
                } catch (RuntimeException e) {
                    log.error("The Count Day To-Do could not run", e);
                    skipped.add(CountDayTodoRule.RULE.id());
                }
            }
            for (Finding f : findings) {
                items.add(toItem(f, schoolNames));
            }
        }
        if (hasReach) {
            for (SpiTodoRules.Counted c : spi.evaluate(tenant, userId, skipped)) {
                var rule = c.rule();
                items.add(new TodoItem(rule.id() + ":all", rule.id(), rule.title(), rule.description(),
                        severity(rule.severity()), c.count(), null, null, "", false, null, true));
            }
        }

        Map<String, Instant> active = activeDismissals(jdbc, userId);
        List<TodoItem> visible = new ArrayList<>();
        int dismissed = 0;
        for (TodoItem item : items) {
            if (active.containsKey(item.key())) {
                dismissed++;
                if (showDismissed) {
                    visible.add(item.withDismissal(active.get(item.key())));
                }
            } else {
                visible.add(item);
            }
        }
        visible.sort(Comparator.comparing((TodoItem i) -> i.dismissed() ? 1 : 0)
                .thenComparing(i -> i.severity().ordinal())
                .thenComparing(Comparator.comparingLong(TodoItem::count).reversed())
                .thenComparing(TodoItem::title).thenComparing(TodoItem::key));
        return new TodoResult(visible, dismissed, skipped);
    }

    // ---- dismissals ------------------------------------------------------------------------------------------

    /**
     * Hides or snoozes one of {@code userId}'s current items. The key must name an item the person has right now:
     * a made-up key, or one for another person's or another school's item, is refused, and the school recorded is the
     * item's own, never one sent by the browser.
     *
     * @param snooze true to hide it for 24 hours; false to hide it until restored
     * @throws NoSuchElementException when the person has no such item
     */
    public void dismiss(DataSource ds, TenantDescriptor tenant, long userId, String todoKey, boolean snooze) {
        TodoItem item = compute(ds, tenant, userId, true).items().stream()
                .filter(i -> i.key().equals(todoKey)).findFirst()
                .orElseThrow(() -> new NoSuchElementException("No such To-Do for this person"));
        dismissTodo(ds, userId, item.schoolId(), todoKey, snooze ? clock.instant().plus(SNOOZE) : null);
    }

    /**
     * Records a dismissal (updating the person's earlier one for the same key, so dismissing twice is harmless).
     *
     * @param snoozedUntil when it comes back, or null to stay hidden until restored
     */
    public void dismissTodo(DataSource ds, long userId, Long schoolId, String todoKey, Instant snoozedUntil) {
        requireKey(todoKey);
        Object until = snoozedUntil == null ? new SqlParameterValue(Types.TIMESTAMP, null)
                : LocalDateTime.ofInstant(snoozedUntil, ZoneOffset.UTC);
        Object school = schoolId == null ? new SqlParameterValue(Types.BIGINT, null) : schoolId;
        JdbcClient.create(ds).sql("""
                        MERGE dbo.todo_dismissals WITH (HOLDLOCK) AS t
                        USING (SELECT :user AS user_id, :key AS todo_key) AS src
                           ON t.user_id = src.user_id AND t.todo_key = src.todo_key
                        WHEN MATCHED THEN UPDATE SET school_id = :school, snoozed_until = :until,
                                                     dismissed_at = SYSUTCDATETIME()
                        WHEN NOT MATCHED THEN INSERT (user_id, school_id, todo_key, snoozed_until)
                                              VALUES (:user, :school, :key, :until);""")
                .param("user", userId).param("key", todoKey).param("school", school).param("until", until)
                .update();
    }

    /** Brings back an item the person dismissed or snoozed; false when there was nothing to restore. */
    public boolean restoreTodo(DataSource ds, long userId, String todoKey) {
        requireKey(todoKey);
        return JdbcClient.create(ds).sql("DELETE FROM dbo.todo_dismissals WHERE user_id = ? AND todo_key = ?")
                .params(userId, todoKey).update() > 0;
    }

    private static void requireKey(String todoKey) {
        if (todoKey == null || !KEY.matcher(todoKey).matches()) {
            throw new IllegalArgumentException("Not a To-Do key");
        }
    }

    private static Map<String, Instant> activeDismissals(JdbcClient jdbc, long userId) {
        Map<String, Instant> active = new HashMap<>();
        jdbc.sql("""
                        SELECT todo_key, snoozed_until FROM dbo.todo_dismissals
                        WHERE user_id = ? AND (snoozed_until IS NULL OR snoozed_until > SYSUTCDATETIME())""")
                .param(userId)
                .query((rs, n) -> {
                    LocalDateTime until = rs.getObject("snoozed_until", LocalDateTime.class);
                    active.put(rs.getString("todo_key"), until == null ? null : until.toInstant(ZoneOffset.UTC));
                    return null;
                }).list();
        return active;
    }

    private static TodoItem toItem(Finding f, Map<Long, String> schoolNames) {
        String where = f.schoolId() != null ? schoolNames.getOrDefault(f.schoolId(), "School")
                : "own".equals(f.scope()) ? "My classes" : "All schools";
        String description = f.detail().isEmpty() ? f.rule().description() : f.rule().description() + " " + f.detail() + ".";
        return new TodoItem(f.rule().id() + ":" + f.scope() + f.keySuffix(), f.rule().id(), f.rule().title(), description,
                f.severity(), f.count(), f.href(), f.schoolId(), where, false, null, false);
    }

    private static TodoSeverity severity(org.hydrogen.spi.TodoRuleProvider.Severity severity) {
        return switch (severity) {
            case CRITICAL -> TodoSeverity.CRITICAL;
            case WARNING -> TodoSeverity.WARNING;
            case INFO -> TodoSeverity.INFO;
        };
    }
}
