package org.hydrogen.domain.home;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.tsql.ValidationResult;
import org.hydrogen.reporting.tsql.grammar.TsqlSelectLexer;
import org.hydrogen.spi.SpiVersion;
import org.hydrogen.spi.TodoRuleProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * To-Do rules supplied by installed plugins ({@link TodoRuleProvider}, found with {@link ServiceLoader}).
 *
 * <p>A plugin rule is data, never code: a {@code reporting} view and a predicate. Before it runs, the rule's id and
 * view name are checked here, {@code whereClause} is lexed with {@link TsqlSelectLexer} to forbid unbalanced
 * parentheses or top-level clause/set/statement smuggling, and the whole {@code SELECT COUNT(*) AS n ... WHERE (...)}
 * statement passes {@link TsqlAllowlistValidator}. It then runs as the district's {@code sis_query} user with the
 * signed-in person's id in the session, under a bounded total wall-clock budget (400 ms by default across all plugins
 * on virtual threads), and results are cached for 60 seconds per {@code (districtSlug, userId, today)}.
 *
 * <p>Any rule that fails validation, returns an unexpected shape (more than 1 row, or anything other than a single
 * numeric column named {@code n}), throws a {@link RuntimeException}, {@link LinkageError}, or
 * {@link ServiceConfigurationError}, or exceeds the wall-clock budget is skipped and named in
 * {@link TodoResult#skippedRules()}; it never fails Home. {@link VirtualMachineError}s are never swallowed.
 */
final class SpiTodoRules {

    /** Item keys appear in URLs and in {@code todo_dismissals.todo_key}; ids must fit that. */
    static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,59}");
    private static final Pattern VIEW = Pattern.compile("reporting\\.[A-Za-z_][A-Za-z0-9_]{0,63}");

    /** Total wall-clock budget across all installed plugin rules for one Home request. */
    static final Duration DEFAULT_BUDGET = Duration.ofMillis(400);
    /** Backward-compatible alias for the default plugin time budget. */
    static final Duration DEFAULT_TIMEOUT = DEFAULT_BUDGET;

    static final Duration CACHE_TTL = Duration.ofSeconds(60);
    static final int CACHE_MAX_ENTRIES = 512;

    private static final Set<Integer> FORBIDDEN_TOP_LEVEL = Set.of(
            TsqlSelectLexer.SELECT,
            TsqlSelectLexer.WITH,
            TsqlSelectLexer.UNION,
            TsqlSelectLexer.EXCEPT,
            TsqlSelectLexer.INTERSECT,
            TsqlSelectLexer.GROUP,
            TsqlSelectLexer.HAVING,
            TsqlSelectLexer.ORDER,
            TsqlSelectLexer.OPTION,
            TsqlSelectLexer.INTO,
            TsqlSelectLexer.FOR,
            TsqlSelectLexer.FETCH,
            TsqlSelectLexer.OFFSET,
            TsqlSelectLexer.SEMI);

    private static final Logger log = LoggerFactory.getLogger(SpiTodoRules.class);

    @FunctionalInterface
    interface QueryExecutor {
        SisQueryResult execute(TenantDescriptor tenant, long userId, String sql, Duration timeout);
    }

    record Counted(TodoRuleProvider.TodoRule rule, long count) {}

    private final List<TodoRuleProvider.TodoRule> rules;
    private final Map<String, TodoRuleProvider.TodoRule> byId;
    private final Duration budget;
    private final QueryExecutor executor;
    private final TsqlAllowlistValidator validator = new TsqlAllowlistValidator();
    private final Map<CacheKey, CacheEntry> cache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<CacheKey, CacheEntry> eldest) {
                    return size() > CACHE_MAX_ENTRIES;
                }
            });

    SpiTodoRules(ClassLoader loader, Duration budget) {
        this(loader, budget, new SisQueryRunner()::queryAsUser);
    }

    SpiTodoRules(ClassLoader loader, Duration budget, QueryExecutor executor) {
        this.budget = Objects.requireNonNull(budget, "budget");
        this.executor = Objects.requireNonNull(executor, "executor");
        List<TodoRuleProvider.TodoRule> found = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        BuiltInTodoRules.ALL.forEach(r -> ids.add(r.id()));
        ids.add(CountDayTodoRule.RULE.id());

        Iterator<ServiceLoader.Provider<TodoRuleProvider>> it =
                ServiceLoader.load(TodoRuleProvider.class, loader).stream().iterator();
        while (true) {
            ServiceLoader.Provider<TodoRuleProvider> entry;
            try {
                if (!it.hasNext()) {
                    break;
                }
                entry = it.next();
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                log.error("A To-Do provider entry could not be read; plugin rules found before it are kept", e);
                break;
            }
            try {
                TodoRuleProvider provider = entry.get();
                if (provider.spiVersion() != SpiVersion.CURRENT) {
                    log.warn("To-Do provider {} was built for SPI version {}; skipped", provider.getClass().getName(),
                            provider.spiVersion());
                    continue;
                }
                List<TodoRuleProvider.TodoRule> providerRules = provider.rules();
                if (providerRules == null) {
                    continue;
                }
                for (TodoRuleProvider.TodoRule rule : providerRules) {
                    if (rule != null && ID.matcher(rule.id()).matches() && ids.add(rule.id())) {
                        found.add(rule);
                    } else {
                        log.warn("To-Do rule id '{}' from {} is malformed or already taken; skipped",
                                rule == null ? "null" : rule.id(), provider.getClass().getName());
                    }
                }
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                log.error("To-Do provider {} failed during load/rules(); skipped", entry.type().getName(), e);
            }
        }
        this.rules = List.copyOf(found);
        Map<String, TodoRuleProvider.TodoRule> map = new LinkedHashMap<>();
        for (TodoRuleProvider.TodoRule r : this.rules) {
            map.put(r.id(), r);
        }
        this.byId = Map.copyOf(map);
    }

    List<TodoRuleProvider.TodoRule> rules() {
        return rules;
    }

    Optional<TodoRuleProvider.TodoRule> findRule(String ruleId) {
        return Optional.ofNullable(byId.get(ruleId));
    }

    void clearCache() {
        cache.clear();
    }

    /** The rules that found something for this person; ids of rules that could not run go into {@code skipped}. */
    List<Counted> evaluate(TenantDescriptor tenant, long userId, LocalDate today, Clock clock, List<String> skipped) {
        if (rules.isEmpty()) {
            return List.of();
        }
        CacheKey key = new CacheKey(tenant.slug(), userId, today);
        Instant now = clock.instant();
        CacheEntry cached = cached(key, now);
        if (cached != null) {
            skipped.addAll(cached.skipped());
            return cached.counted();
        }
        List<String> localSkipped = new ArrayList<>();
        List<Counted> counted = runUnderBudget(tenant, userId, rules, localSkipped);
        cache.put(key, new CacheEntry(List.copyOf(counted), List.copyOf(localSkipped), now.plus(CACHE_TTL)));
        skipped.addAll(localSkipped);
        return counted;
    }

    /** Evaluates only one plugin rule (for single-rule dismissal validation), reusing the 60s cache when warm. */
    Optional<Counted> evaluateSingle(TenantDescriptor tenant, long userId, LocalDate today, Clock clock, String ruleId) {
        TodoRuleProvider.TodoRule rule = byId.get(ruleId);
        if (rule == null) {
            return Optional.empty();
        }
        CacheKey key = new CacheKey(tenant.slug(), userId, today);
        CacheEntry cached = cached(key, clock.instant());
        if (cached != null) {
            return cached.counted().stream().filter(c -> c.rule().id().equals(ruleId)).findFirst();
        }
        List<Counted> single = runUnderBudget(tenant, userId, List.of(rule), new ArrayList<>());
        return single.isEmpty() ? Optional.empty() : Optional.of(single.getFirst());
    }

    private List<Counted> runUnderBudget(TenantDescriptor tenant, long userId,
            List<TodoRuleProvider.TodoRule> targetRules, List<String> skipped) {
        List<Counted> counted = new ArrayList<>();
        long deadlineNanos = System.nanoTime() + budget.toNanos();
        // Do NOT use try-with-resources: ExecutorService.close() waits for hung tasks to terminate, which would
        // defeat the wall-clock budget. shutdownNow() interrupts remaining virtual threads and returns immediately.
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        List<Pending> pending = new ArrayList<>(targetRules.size());
        try {
            for (TodoRuleProvider.TodoRule rule : targetRules) {
                String validatedSql;
                try {
                    validatedSql = validateAndBuildSql(rule);
                } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                    log.warn("To-Do rule {} failed validation: {}", rule.id(), e.getMessage());
                    skipped.add(rule.id());
                    continue;
                }
                Future<Long> future = exec.submit(() -> {
                    long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                    Duration queryTimeout = Duration.ofMillis(Math.min(remMs, Math.max(1L, budget.toMillis())));
                    SisQueryResult result = executor.execute(tenant, userId, validatedSql, queryTimeout);
                    return extractCount(result);
                });
                pending.add(new Pending(rule, future));
            }
            for (Pending item : pending) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    item.future().cancel(true);
                    log.warn("To-Do rule {} exceeded total plugin budget ({} ms); skipped",
                            item.rule().id(), budget.toMillis());
                    skipped.add(item.rule().id());
                    continue;
                }
                try {
                    long count = item.future().get(remainingNanos, TimeUnit.NANOSECONDS);
                    if (count > 0) {
                        counted.add(new Counted(item.rule(), count));
                    }
                } catch (TimeoutException e) {
                    item.future().cancel(true);
                    log.warn("To-Do rule {} timed out after {} ms; skipped", item.rule().id(), budget.toMillis());
                    skipped.add(item.rule().id());
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof VirtualMachineError vme) {
                        throw vme;
                    }
                    if (cause instanceof LinkageError || cause instanceof ServiceConfigurationError
                            || cause instanceof RuntimeException) {
                        log.warn("To-Do rule {} did not run: {}", item.rule().id(), cause.getMessage());
                        skipped.add(item.rule().id());
                    } else if (cause instanceof Error err) {
                        throw err;
                    } else {
                        log.warn("To-Do rule {} did not run: {}", item.rule().id(),
                                cause == null ? e.getMessage() : cause.getMessage());
                        skipped.add(item.rule().id());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    item.future().cancel(true);
                    skipped.add(item.rule().id());
                }
            }
        } finally {
            for (Pending item : pending) {
                if (!item.future().isDone()) {
                    item.future().cancel(true);
                }
            }
            exec.shutdownNow();
        }
        return counted;
    }

    String validateAndBuildSql(TodoRuleProvider.TodoRule rule) {
        if (!VIEW.matcher(rule.reportingView()).matches() || rule.whereClause().isBlank()) {
            throw new IllegalArgumentException("not a reporting view with a predicate");
        }
        validateWhereClause(rule.whereClause());
        String sql = "SELECT COUNT(*) AS n FROM " + rule.reportingView() + " WHERE (" + rule.whereClause() + "\n)";
        ValidationResult validated = validator.validate(sql, ValidationPolicy.DEFAULT);
        if (!validated.valid()) {
            throw new IllegalArgumentException("refused by the T-SQL validator: " + validated.errorCode());
        }
        return validated.sql();
    }

    /**
     * Fail-closed lexical guard on plugin {@code whereClause} before pasting into {@code WHERE (<whereClause>)}.
     * Rejects unbalanced parentheses, unterminated block comments, lex errors, empty predicates, and any top-level
     * (depth 0) clause, set-operator, or statement keyword.
     */
    static void validateWhereClause(String whereClause) {
        if (whereClause == null || whereClause.isBlank()) {
            throw new IllegalArgumentException("whereClause is blank");
        }
        if (whereClause.length() > TsqlAllowlistValidator.MAX_SQL_LENGTH) {
            throw new IllegalArgumentException("whereClause exceeds maximum length");
        }
        checkBlockComments(whereClause);
        TsqlSelectLexer lexer = new TsqlSelectLexer(CharStreams.fromString(whereClause));
        lexer.removeErrorListeners();
        lexer.addErrorListener(ThrowingLexerErrorListener.INSTANCE);
        CommonTokenStream stream = new CommonTokenStream(lexer);
        stream.fill();

        int depth = 0;
        int codeTokens = 0;
        for (Token token : stream.getTokens()) {
            if (token.getChannel() != Token.DEFAULT_CHANNEL || token.getType() == Token.EOF) {
                continue;
            }
            codeTokens++;
            if (codeTokens > TsqlAllowlistValidator.MAX_TOKENS) {
                throw new IllegalArgumentException("whereClause has too many tokens");
            }
            int type = token.getType();
            if (type == TsqlSelectLexer.LPAREN) {
                if (++depth > TsqlAllowlistValidator.MAX_NESTING) {
                    throw new IllegalArgumentException("whereClause nests parentheses too deeply");
                }
            } else if (type == TsqlSelectLexer.RPAREN) {
                if (--depth < 0) {
                    throw new IllegalArgumentException("unbalanced ')' in whereClause");
                }
            } else if (depth == 0 && FORBIDDEN_TOP_LEVEL.contains(type)) {
                throw new IllegalArgumentException("forbidden top-level keyword in whereClause: " + token.getText());
            }
        }
        if (codeTokens == 0) {
            throw new IllegalArgumentException("whereClause contains no SQL tokens");
        }
        if (depth != 0) {
            throw new IllegalArgumentException("unbalanced '(' in whereClause");
        }
    }

    /**
     * Strictly requires at most 1 row and exactly 1 numeric column named {@code n} (case-insensitive).
     */
    static long extractCount(SisQueryResult result) {
        if (result == null || result.columns().size() != 1
                || !"n".equalsIgnoreCase(result.columns().getFirst())) {
            throw new IllegalArgumentException("plugin rule must return exactly one column named 'n'");
        }
        if (result.rows().size() > 1) {
            throw new IllegalArgumentException("plugin rule returned " + result.rows().size() + " rows (max 1)");
        }
        if (result.rows().isEmpty()) {
            return 0L;
        }
        Object value = result.rows().getFirst().get(result.columns().getFirst());
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException("plugin rule column 'n' must be numeric");
        }
        return number.longValue();
    }

    private static void checkBlockComments(String sql) {
        int len = sql.length();
        int i = 0;
        int commentDepth = 0;
        while (i < len) {
            char c = sql.charAt(i);
            if (commentDepth > 0) {
                if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                    if (++commentDepth > TsqlAllowlistValidator.MAX_COMMENT_NESTING) {
                        throw new IllegalArgumentException("block comments nested too deeply");
                    }
                    i += 2;
                } else if (c == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
                    commentDepth--;
                    i += 2;
                } else {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                commentDepth = 1;
                i += 2;
            } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
            } else if (c == '\'' || c == '[' || c == '"') {
                char close = c == '[' ? ']' : c;
                i++;
                while (i < len) {
                    if (sql.charAt(i) == close) {
                        if (i + 1 < len && sql.charAt(i + 1) == close) {
                            i += 2;
                        } else {
                            i++;
                            break;
                        }
                    } else {
                        i++;
                    }
                }
            } else {
                i++;
            }
        }
        if (commentDepth > 0) {
            throw new IllegalArgumentException("unterminated block comment in whereClause");
        }
    }

    private CacheEntry cached(CacheKey key, Instant now) {
        CacheEntry entry = cache.get(key);
        if (entry == null) {
            return null;
        }
        if (!now.isBefore(entry.expiresAt())) {
            cache.remove(key, entry);
            return null;
        }
        return entry;
    }

    private record Pending(TodoRuleProvider.TodoRule rule, Future<Long> future) {}

    private record CacheKey(String districtSlug, long userId, LocalDate today) {}

    private record CacheEntry(List<Counted> counted, List<String> skipped, Instant expiresAt) {}

    private static final class ThrowingLexerErrorListener extends BaseErrorListener {
        static final ThrowingLexerErrorListener INSTANCE = new ThrowingLexerErrorListener();

        @Override
        public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int position,
                String message, RecognitionException e) {
            throw new IllegalArgumentException("Invalid SQL token in whereClause at line " + line + ", column "
                    + (position + 1) + ": " + message);
        }
    }
}
