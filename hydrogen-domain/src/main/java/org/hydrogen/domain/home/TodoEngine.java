package org.hydrogen.domain.home;

import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.domain.assets.AssetsTodoProvider;
import org.hydrogen.domain.cafeteria.CafeteriaTodoProvider;
import org.hydrogen.domain.counseling.CounselingAccessService;
import org.hydrogen.domain.counseling.CounselingTodoProvider;
import org.hydrogen.domain.fees.FeesTodoProvider;
import org.hydrogen.domain.home.BuiltInTodoRules.Finding;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.integrations.IntegrationsTodoProvider;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.sped.SpecialProgramsTodoProvider;
import org.hydrogen.domain.sped.SpedAccessService;
import org.hydrogen.domain.sped.SpedDistrictSettingsService;
import org.hydrogen.domain.staff.StaffCredentialTodoProvider;
import org.hydrogen.domain.substitute.SubstituteTodoProvider;
import org.hydrogen.domain.transportation.TransportationTodoProvider;
import org.hydrogen.spi.PackKey;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;
import org.hydrogen.state.mi.StateCompliancePackRegistry;
import org.hydrogen.state.mi.counseling.MichiganCounselingPack;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Works out the To-Do panel for one signed-in person: the built-in rules (gated by {@code dbo.role_permissions} with
 * per-assignment school scope) plus any rules plugins supply through {@code TodoRuleProvider}, then the person's own
 * dismissals and snoozes.
 *
 * <p>Nothing is stored except the dismissals. Counts are computed from indexed lookups (with a bounded 5-minute cache
 * for Count Day and a 60-second cache + 400 ms wall-clock budget for plugins), so a fixed record disappears promptly
 * and there is no stale list to reconcile.
 */
@Component
public class TodoEngine {

    /** What a dismissed item's key must look like: it is a URL segment and a {@code todo_dismissals.todo_key}. */
    public static final Pattern KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,119}");
    public static final Duration SNOOZE = Duration.ofHours(24);

    private static final Logger log = LoggerFactory.getLogger(TodoEngine.class);

    private final HomeReachService reaches;
    private final CountDayTodoRule countDay;
    private final HealthTodoProvider healthTodos;
    private final FeesTodoProvider feesTodos;
    private final CounselingTodoProvider counselingTodos;
    private final AssetsTodoProvider assetsTodos;
    private final CafeteriaTodoProvider cafeteriaTodos;
    private final TransportationTodoProvider transportationTodos;
    private final SubstituteTodoProvider substituteTodos;
    private final IntegrationsTodoProvider integrationsTodos;
    private final SpecialProgramsTodoProvider specialProgramsTodos;
    private final StaffCredentialTodoProvider staffCredentialTodos;
    private final SpiTodoRules spi;
    private final Clock clock;

    @Autowired
    public TodoEngine(
            HomeReachService reaches,
            @Value("${hydrogen.state-code:MI}") String stateCode,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        this(reaches, stateCode, Clock.system(ZoneId.of(timeZone)), TodoEngine.class.getClassLoader());
    }

    /** @param loader where plugin To-Do rules (and the state packs) are looked up with {@code ServiceLoader} */
    public TodoEngine(HomeReachService reaches, String stateCode, Clock clock, ClassLoader loader) {
        this(reaches, stateCode, clock, loader, SpiTodoRules.DEFAULT_BUDGET);
    }

    /** @param pluginRuleBudget total wall-clock budget across all plugin rules (400 ms by default) */
    public TodoEngine(HomeReachService reaches, String stateCode, Clock clock, ClassLoader loader,
            Duration pluginRuleBudget) {
        this(reaches, stateCode, clock, loader, pluginRuleBudget, null);
    }

    TodoEngine(HomeReachService reaches, String stateCode, Clock clock, ClassLoader loader,
            Duration pluginRuleBudget, SpiTodoRules.QueryExecutor pluginExecutor) {
        this.reaches = Objects.requireNonNull(reaches, "reaches");
        this.clock = Objects.requireNonNull(clock, "clock");
        StateCompliancePackRegistry registry = null;
        try {
            registry = StateCompliancePackRegistry.fromServiceLoader(loader);
        } catch (RuntimeException | ServiceConfigurationError | LinkageError e) {
            log.error("State compliance packs could not be loaded; the Count Day To-Do is off", e);
        }
        this.countDay = new CountDayTodoRule(registry, stateCode);
        this.healthTodos = new HealthTodoProvider(stateCode, clock.getZone().getId());
        this.feesTodos = new FeesTodoProvider(clock, clock.getZone());
        this.counselingTodos = new CounselingTodoProvider(
                new CounselingAccessService(new StudentScopeService()), new MichiganCounselingPack());
        this.assetsTodos = new AssetsTodoProvider(clock.getZone());
        this.cafeteriaTodos = new CafeteriaTodoProvider(clock, clock.getZone());
        this.transportationTodos = new TransportationTodoProvider(clock, clock.getZone());
        this.substituteTodos = new SubstituteTodoProvider(clock, clock.getZone());
        this.integrationsTodos = new IntegrationsTodoProvider();
        SpedAccessService spedAccess = new SpedAccessService();
        this.specialProgramsTodos = new SpecialProgramsTodoProvider(
                spedAccess,
                new SpedDistrictSettingsService(spedAccess, resolveSpecialProgramsPack(registry, stateCode)));
        this.staffCredentialTodos = new StaffCredentialTodoProvider();
        Duration budget = Objects.requireNonNull(pluginRuleBudget, "pluginRuleBudget");
        this.spi = pluginExecutor == null
                ? new SpiTodoRules(loader, budget)
                : new SpiTodoRules(loader, budget, pluginExecutor);
    }

    /** District time zone used by this engine (for rendering snooze deadlines in local time). */
    public ZoneId zone() {
        return clock.getZone();
    }

    /** Ids of the plugin rules this engine found, for diagnostics and tests. */
    public List<String> pluginRuleIds() {
        return spi.rules().stream().map(r -> r.id()).toList();
    }

    void clearCaches() {
        countDay.clearCache();
        spi.clearCache();
    }

    /**
     * @param showDismissed also list the items the person has dismissed or snoozed, marked {@code dismissed}
     */
    public TodoResult compute(DataSource ds, TenantDescriptor tenant, long userId, boolean showDismissed) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(tenant, "tenant");
        return compute(ds, tenant, reaches.reachOf(ds, userId), showDismissed);
    }

    /** Computes To-Dos using a precomputed {@link HomeReach}, avoiding redundant role/permission queries. */
    public TodoResult compute(DataSource ds, TenantDescriptor tenant, HomeReach reach, boolean showDismissed) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(reach, "reach");
        LocalDate today = LocalDate.now(clock);
        LocalTime now = LocalTime.now(clock);
        long schoolYear = HomeSql.currentSchoolYear(ds);
        JdbcClient jdbc = JdbcClient.create(ds);
        Map<Long, String> schoolNames = loadSchoolNames(jdbc);

        List<TodoItem> items = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        boolean hasReach = reach.hasOffice() || reach.hasTeaching();
        if (schoolYear > 0 && hasReach) {
            List<Finding> findings = new ArrayList<>(new BuiltInTodoRules(ds, reach, schoolYear, today, now).evaluate());
            PermissionScope countDayScope = reach.officeScope(BuiltInTodoRules.PERM_COUNT_DAY_WINDOW_RISK);
            if (!countDayScope.isEmpty()) {
                List<Long> schools = countDayScope.districtWide()
                        ? jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1").query(Long.class).list()
                        : List.copyOf(countDayScope.schoolIds());
                try {
                    findings.addAll(countDay.evaluate(ds, tenant.slug(), reach, countDayScope, schoolYear, today,
                            schools, clock));
                } catch (RuntimeException | LinkageError | ServiceConfigurationError e) {
                    log.error("The Count Day To-Do could not run", e);
                    skipped.add(CountDayTodoRule.RULE.id());
                }
            }
            for (Finding f : findings) {
                items.add(toItem(f, schoolNames));
            }
            items.addAll(healthTodos.evaluate(ds, reach, schoolYear, today, schoolNames));
            items.addAll(feesTodos.evaluate(ds, reach, schoolYear, today, schoolNames));
        }
        if (schoolYear > 0 && (hasReach || !reach.studentFilter().isNone()
                || reach.hasPermission(CounselingTodoProvider.PERM_EDP_MISSING)
                || reach.hasPermission(CounselingTodoProvider.PERM_CREDIT_RECOVERY_RISK)
                || reach.hasPermission(CounselingTodoProvider.PERM_EWS_HIGH_RISK)
                || reach.hasPermission(CounselingTodoProvider.PERM_MTSS_OVERDUE))) {
            items.addAll(counselingTodos.evaluate(ds, reach, schoolYear, today, schoolNames));
        }
        if (schoolYear > 0 && assetsTodos.hasAnyPermission(reach)) {
            items.addAll(assetsTodos.evaluate(ds, reach, schoolYear, today, schoolNames));
        }
        if (schoolYear > 0 && cafeteriaTodos.hasAnyPermission(reach)) {
            items.addAll(cafeteriaTodos.evaluate(ds, reach, schoolYear, today, schoolNames));
        }
        if (schoolYear > 0 && transportationTodos.hasAnyPermission(reach)) {
            items.addAll(transportationTodos.evaluate(ds, reach, schoolYear, today, schoolNames));
        }
        if (substituteTodos.hasAnyPermission(reach)) {
            items.addAll(substituteTodos.evaluate(ds, reach, schoolYear, today, schoolNames));
        }
        if (integrationsTodos.hasPermission(reach)) {
            items.addAll(integrationsTodos.evaluate(ds, reach, today));
        }
        if (schoolYear > 0 && specialProgramsTodos.hasAnyPermission(reach)) {
            items.addAll(specialProgramsTodos.evaluate(ds, reach, schoolYear, today, schoolNames));
        }
        if (staffCredentialTodos.hasAnyPermission(reach)) {
            items.addAll(staffCredentialTodos.evaluate(ds, reach, schoolYear, today, schoolNames));
        }
        if (hasReach) {
            for (SpiTodoRules.Counted c : spi.evaluate(tenant, reach.userId(), today, clock, skipped)) {
                items.add(toPluginItem(c, schoolYear));
            }
        }

        Map<String, Instant> active = activeDismissals(jdbc, reach.userId());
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
     * Hides or snoozes one of {@code userId}'s current items. Evaluates ONLY the single rule matching {@code todoKey}
     * (never all rules and plugins). A made-up key, or one for another person's or another school's item, is refused,
     * and the school recorded is the item's own, never one sent by the browser.
     *
     * @param snooze true to hide it for 24 hours; false to hide it until restored
     * @throws NoSuchElementException when the person has no such item
     */
    public void dismiss(DataSource ds, TenantDescriptor tenant, long userId, String todoKey, boolean snooze) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(tenant, "tenant");
        requireKey(todoKey);
        int colon = todoKey.indexOf(':');
        if (colon <= 0) {
            throw new NoSuchElementException("No such To-Do for this person");
        }
        String ruleId = todoKey.substring(0, colon);
        HomeReach reach = reaches.reachOf(ds, userId);
        boolean hasReach = reach.hasOffice() || reach.hasTeaching()
                || !reach.studentFilter().isNone()
                || assetsTodos.hasAnyPermission(reach)
                || cafeteriaTodos.hasAnyPermission(reach)
                || transportationTodos.hasAnyPermission(reach)
                || substituteTodos.hasAnyPermission(reach)
                || integrationsTodos.hasPermission(reach)
                || specialProgramsTodos.hasAnyPermission(reach)
                || staffCredentialTodos.hasAnyPermission(reach)
                || reach.hasPermission(CounselingTodoProvider.PERM_EDP_MISSING)
                || reach.hasPermission(CounselingTodoProvider.PERM_CREDIT_RECOVERY_RISK)
                || reach.hasPermission(CounselingTodoProvider.PERM_EWS_HIGH_RISK)
                || reach.hasPermission(CounselingTodoProvider.PERM_MTSS_OVERDUE);
        if (!hasReach) {
            throw new NoSuchElementException("No such To-Do for this person");
        }

        LocalDate today = LocalDate.now(clock);
        LocalTime now = LocalTime.now(clock);
        long schoolYear = HomeSql.currentSchoolYear(ds);
        JdbcClient jdbc = JdbcClient.create(ds);

        List<TodoItem> candidates = new ArrayList<>();
        if (BuiltInTodoRules.hasRule(ruleId)) {
            if (schoolYear > 0) {
                Map<Long, String> schoolNames = loadSchoolNames(jdbc);
                for (Finding f : new BuiltInTodoRules(ds, reach, schoolYear, today, now).evaluateRule(ruleId)) {
                    candidates.add(toItem(f, schoolNames));
                }
            }
        } else if (CountDayTodoRule.RULE.id().equals(ruleId)) {
            PermissionScope countDayScope = reach.officeScope(BuiltInTodoRules.PERM_COUNT_DAY_WINDOW_RISK);
            if (schoolYear > 0 && !countDayScope.isEmpty()) {
                List<Long> schools = countDayScope.districtWide()
                        ? jdbc.sql("SELECT id FROM dbo.schools WHERE active = 1").query(Long.class).list()
                        : List.copyOf(countDayScope.schoolIds());
                Map<Long, String> schoolNames = loadSchoolNames(jdbc);
                try {
                    for (Finding f : countDay.evaluate(ds, tenant.slug(), reach, countDayScope, schoolYear, today,
                            schools, clock)) {
                        candidates.add(toItem(f, schoolNames));
                    }
                } catch (RuntimeException | LinkageError | ServiceConfigurationError e) {
                    log.error("The Count Day To-Do could not run during dismiss validation", e);
                }
            }
        } else if (HealthTodoProvider.hasRule(ruleId)) {
            if (schoolYear > 0) {
                candidates.addAll(healthTodos.evaluateRule(
                        ds, reach, schoolYear, today, loadSchoolNames(jdbc), ruleId));
            }
        } else if (FeesTodoProvider.hasRule(ruleId)) {
            if (schoolYear > 0) {
                candidates.addAll(feesTodos.evaluateRule(
                        ds, reach, schoolYear, today, loadSchoolNames(jdbc), ruleId));
            }
        } else if (CounselingTodoProvider.hasRule(ruleId)) {
            if (schoolYear > 0) {
                candidates.addAll(counselingTodos.evaluateRule(
                        ds, reach, schoolYear, today, loadSchoolNames(jdbc), ruleId));
            }
        } else if (AssetsTodoProvider.hasRule(ruleId)) {
            if (schoolYear > 0) {
                candidates.addAll(assetsTodos.evaluateRule(
                        ds, reach, schoolYear, today, loadSchoolNames(jdbc), ruleId));
            }
        } else if (CafeteriaTodoProvider.hasRule(ruleId)) {
            if (schoolYear > 0) {
                candidates.addAll(cafeteriaTodos.evaluateRule(
                        ds, reach, schoolYear, today, loadSchoolNames(jdbc), ruleId));
            }
        } else if (TransportationTodoProvider.hasRule(ruleId)) {
            if (schoolYear > 0) {
                candidates.addAll(transportationTodos.evaluateRule(
                        ds, reach, schoolYear, today, loadSchoolNames(jdbc), ruleId));
            }
        } else if (SubstituteTodoProvider.hasRule(ruleId)) {
            candidates.addAll(substituteTodos.evaluateRule(
                    ds, reach, schoolYear, today, loadSchoolNames(jdbc), ruleId));
        } else if (IntegrationsTodoProvider.hasRule(ruleId)) {
            candidates.addAll(integrationsTodos.evaluateRule(ds, reach, today, ruleId));
        } else if (SpecialProgramsTodoProvider.hasRule(ruleId)) {
            if (schoolYear > 0) {
                candidates.addAll(specialProgramsTodos.evaluateRule(
                        ds, reach, schoolYear, today, loadSchoolNames(jdbc), ruleId));
            }
        } else if (StaffCredentialTodoProvider.hasRule(ruleId)) {
            candidates.addAll(staffCredentialTodos.evaluateRule(
                    ds, reach, schoolYear, today, loadSchoolNames(jdbc), ruleId));
        } else if (spi.findRule(ruleId).isPresent()) {
            spi.evaluateSingle(tenant, userId, today, clock, ruleId)
                    .ifPresent(c -> candidates.add(toPluginItem(c, schoolYear)));
        } else {
            throw new NoSuchElementException("No such To-Do for this person");
        }

        TodoItem item = candidates.stream()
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

    private static Map<Long, String> loadSchoolNames(JdbcClient jdbc) {
        Map<Long, String> schoolNames = new HashMap<>();
        jdbc.sql("SELECT id, name FROM dbo.schools").query((rs, n) -> {
            schoolNames.put(rs.getLong("id"), rs.getString("name"));
            return null;
        }).list();
        return schoolNames;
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
                : ("own".equals(f.scope()) || f.scope().endsWith(":own")) ? "My classes" : "All schools";
        String description = f.detail().isEmpty() ? f.rule().description() : f.rule().description() + " " + f.detail() + ".";
        return new TodoItem(f.rule().id() + ":" + f.scope() + f.keySuffix(), f.rule().id(), f.rule().title(), description,
                f.severity(), f.count(), f.href(), f.schoolId(), where, false, null, false, f.canSnooze());
    }

    private static TodoItem toPluginItem(SpiTodoRules.Counted c, long schoolYear) {
        var rule = c.rule();
        String key = schoolYear > 0
                ? rule.id() + ":y" + schoolYear + ":all:c" + c.count()
                : rule.id() + ":all:c" + c.count();
        return new TodoItem(key, rule.id(), rule.title(), rule.description(),
                severity(rule.severity()), c.count(), null, null, "", false, null, true, true);
    }

    private static SpecialProgramsCompliancePack resolveSpecialProgramsPack(
            StateCompliancePackRegistry registry, String stateCode) {
        if (registry != null) {
            String wanted = stateCode == null ? "MI" : stateCode.trim().toUpperCase(Locale.ROOT);
            Optional<SpecialProgramsCompliancePack> found = registry.keys().stream()
                    .filter(k -> k.stateCode().equalsIgnoreCase(wanted))
                    .max(Comparator.comparingInt(PackKey::schoolYearStart))
                    .flatMap(k -> registry.find(k.stateCode(), k.schoolYearStart()))
                    .flatMap(StateCompliancePack::specialProgramsPack);
            if (found.isPresent()) {
                return found.get();
            }
        }
        return MichiganSpecialProgramsPack.INSTANCE;
    }

    private static TodoSeverity severity(org.hydrogen.spi.TodoRuleProvider.Severity severity) {
        return switch (severity) {
            case CRITICAL -> TodoSeverity.CRITICAL;
            case WARNING -> TodoSeverity.WARNING;
            case INFO -> TodoSeverity.INFO;
        };
    }
}
