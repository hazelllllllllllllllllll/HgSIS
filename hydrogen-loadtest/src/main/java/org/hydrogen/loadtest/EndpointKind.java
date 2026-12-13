package org.hydrogen.loadtest;

import java.util.Set;

/**
 * The request kinds in the 8 a.m. multi-district bell rush, with their default HTTP method, path
 * template, expected outcome and p95/p99 latency budgets in milliseconds.
 *
 * <p>Path templates may use {@code {sectionId}}, {@code {studentId}} and {@code {q}} placeholders.
 * The defaults follow what {@code hydrogen-web} on {@code main} serves:
 * <ul>
 *   <li>{@code GET /quick-jump?q=} always answers {@code 303 See Other}, to
 *       {@code /students/{id}/record} when one student matches and to {@code /students?q=...}
 *       otherwise, so quick-jump expects 303 with a same-host {@code Location} under
 *       {@code /students}.</li>
 *   <li>{@code GET /students/{id}/record} is the student record page and expects 200.</li>
 *   <li>Smart home: {@code GET /} on {@code main} only redirects, to {@code /students} when signed
 *       in and to {@code /sign-in} otherwise, so timing it would time a redirect. The default is
 *       therefore {@code GET /students}, the page a signed-in teacher lands on, expecting 200. When a
 *       Smart Home page ships (for example {@code /home}), use {@code --path smart_home=/home}.</li>
 *   <li>Attendance submit has no route on {@code main} yet; the default is the planned one and can be
 *       changed with {@code --path attendance_submit=/your/route/{sectionId}} and
 *       {@code --expect attendance_submit=...}. It is a POST, so it needs a CSRF token.</li>
 * </ul>
 * The cross-district probe always uses the student record route, so a {@code --path student_record}
 * override moves it too.
 */
public enum EndpointKind {
    ATTENDANCE_SUBMIT("attendance_submit", "Attendance Submit", "POST",
            "/attendance/sections/{sectionId}/submit", Set.of(200, 201, 204), null, 100.0, 250.0),
    QUICK_JUMP_SEARCH("quick_jump_search", "Quick-Jump Search", "GET",
            "/quick-jump?q={q}", Set.of(303), "/students", 150.0, 300.0),
    STUDENT_RECORD("student_record", "Student Record", "GET",
            "/students/{studentId}/record", Set.of(200), null, 200.0, 400.0),
    SMART_HOME("smart_home", "Smart Home", "GET",
            "/students", Set.of(200), null, 150.0, 300.0),
    /**
     * Asks one district for a student who belongs to a sibling district; must answer 403/404. It has no
     * path of its own: it always uses the {@link #STUDENT_RECORD} path, so {@link #defaultPathTemplate()}
     * is {@code null}.
     */
    CROSS_TENANT_PROBE("cross_tenant_probe", "Cross-District Probe", "GET",
            null, Set.of(403, 404), null, 200.0, 400.0);

    private final String key;
    private final String displayName;
    private final String method;
    private final String defaultPathTemplate;
    private final Set<Integer> defaultExpectedStatuses;
    private final String defaultLocationPrefix;
    private final double defaultP95BudgetMs;
    private final double defaultP99BudgetMs;

    EndpointKind(
            String key,
            String displayName,
            String method,
            String defaultPathTemplate,
            Set<Integer> defaultExpectedStatuses,
            String defaultLocationPrefix,
            double defaultP95BudgetMs,
            double defaultP99BudgetMs) {
        this.key = key;
        this.displayName = displayName;
        this.method = method;
        this.defaultPathTemplate = defaultPathTemplate;
        this.defaultExpectedStatuses = Set.copyOf(defaultExpectedStatuses);
        this.defaultLocationPrefix = defaultLocationPrefix;
        this.defaultP95BudgetMs = defaultP95BudgetMs;
        this.defaultP99BudgetMs = defaultP99BudgetMs;
    }

    public String key() {
        return key;
    }

    public String displayName() {
        return displayName;
    }

    public String method() {
        return method;
    }

    /** The default path template, or {@code null} for the probe, which follows {@link #STUDENT_RECORD}. */
    public String defaultPathTemplate() {
        return defaultPathTemplate;
    }

    /** Statuses that count as success; anything else is an error (a 2xx probe is a leak). */
    public Set<Integer> defaultExpectedStatuses() {
        return defaultExpectedStatuses;
    }

    /** Path a redirect must stay under, or {@code null} for any same-host path. */
    public String defaultLocationPrefix() {
        return defaultLocationPrefix;
    }

    public double defaultP95BudgetMs() {
        return defaultP95BudgetMs;
    }

    public double defaultP99BudgetMs() {
        return defaultP99BudgetMs;
    }

    /** Looks up a kind by its {@link #key()} (case-insensitive), or returns {@code null}. */
    public static EndpointKind fromKey(String key) {
        if (key == null) {
            return null;
        }
        for (EndpointKind kind : values()) {
            if (kind.key.equalsIgnoreCase(key.strip())) {
                return kind;
            }
        }
        return null;
    }
}
