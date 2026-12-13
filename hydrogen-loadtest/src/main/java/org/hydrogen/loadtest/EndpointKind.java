package org.hydrogen.loadtest;

/**
 * The request kinds in the 8 a.m. multi-district bell rush, with their default HTTP method, path
 * template and p95/p99 latency budgets in milliseconds.
 *
 * <p>Path templates may use {@code {sectionId}}, {@code {studentId}} and {@code {q}} placeholders.
 * The quick-jump, student record and smart-home defaults match routes {@code hydrogen-web} serves
 * today; the attendance submit route is the planned one and can be overridden with
 * {@code --path attendance_submit=/your/route/{sectionId}}.
 */
public enum EndpointKind {
    ATTENDANCE_SUBMIT("attendance_submit", "Attendance Submit", "POST",
            "/attendance/sections/{sectionId}/submit", 100.0, 250.0),
    QUICK_JUMP_SEARCH("quick_jump_search", "Quick-Jump Search", "GET",
            "/quick-jump?q={q}", 150.0, 300.0),
    STUDENT_RECORD("student_record", "Student Record", "GET",
            "/students/{studentId}/record", 200.0, 400.0),
    SMART_HOME("smart_home", "Smart Home", "GET",
            "/", 150.0, 300.0),
    /** Asks one district for a student who belongs to a sibling district; must answer 403/404. */
    CROSS_TENANT_PROBE("cross_tenant_probe", "Cross-District Probe", "GET",
            "/students/{studentId}/record", 200.0, 400.0);

    private final String key;
    private final String displayName;
    private final String method;
    private final String defaultPathTemplate;
    private final double defaultP95BudgetMs;
    private final double defaultP99BudgetMs;

    EndpointKind(
            String key,
            String displayName,
            String method,
            String defaultPathTemplate,
            double defaultP95BudgetMs,
            double defaultP99BudgetMs) {
        this.key = key;
        this.displayName = displayName;
        this.method = method;
        this.defaultPathTemplate = defaultPathTemplate;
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

    public String defaultPathTemplate() {
        return defaultPathTemplate;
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
