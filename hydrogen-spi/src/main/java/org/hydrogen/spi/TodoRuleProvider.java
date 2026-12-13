package org.hydrogen.spi;

import java.util.List;
import java.util.Objects;

/**
 * Declarative early-warning / compliance To-Do checks. A rule never runs code or opens a connection: it names a
 * {@code reporting.*} view and a predicate, which the host validates with its T-SQL validator and executes as the
 * district's {@code sis_query} user, scoped by {@code StudentScope}.
 */
public interface TodoRuleProvider extends SpiComponent {

    List<TodoRule> rules();

    enum Severity { INFO, WARNING, CRITICAL }

    /**
     * @param id           stable unique id, e.g. {@code mi.count-day.unmarked}
     * @param title        short label shown on the To-Do panel
     * @param description  what the check means and what to do about it
     * @param severity     urgency
     * @param reportingView the {@code reporting} view the check reads, e.g. {@code reporting.student_attendance}
     * @param whereClause   predicate selecting the students that need attention
     */
    record TodoRule(String id, String title, String description, Severity severity,
                    String reportingView, String whereClause) {
        public TodoRule {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(severity, "severity");
            Objects.requireNonNull(reportingView, "reportingView");
            Objects.requireNonNull(whereClause, "whereClause");
            description = description == null ? "" : description;
        }
    }
}
