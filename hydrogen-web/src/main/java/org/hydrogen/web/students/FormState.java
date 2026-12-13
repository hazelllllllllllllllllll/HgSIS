package org.hydrogen.web.students;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.hydrogen.domain.enrollment.Problem;

/**
 * What a form shows: the values the person typed (so a refused form keeps them) and the problems found.
 * Templates read it with {@link #v}, {@link #error} and {@link #problems()}; a missing value reads as empty.
 */
public final class FormState {

    private final Map<String, String> values;
    private final List<Problem> problems;

    private FormState(Map<String, String> values, List<Problem> problems) {
        this.values = Map.copyOf(values);
        this.problems = List.copyOf(problems);
    }

    public static FormState empty() {
        return new FormState(Map.of(), List.of());
    }

    public static FormState of(Map<String, String> values, List<Problem> problems) {
        return new FormState(values, problems);
    }

    /** A form pre-filled with these values and no problems, such as the edit form of an existing record. */
    public static FormState filled(Map<String, String> values) {
        return new FormState(values, List.of());
    }

    /** The value typed for {@code name}, or empty. */
    public String v(String name) {
        String value = values.get(name);
        return value == null ? "" : value;
    }

    /** Whether the value for {@code name} is exactly {@code expected} (for choosing a selected option). */
    public boolean is(String name, String expected) {
        return v(name).equals(expected);
    }

    /** Whether a checkbox named {@code name} was ticked. */
    public boolean on(String name) {
        String value = v(name);
        return value.equals("on") || value.equals("true") || value.equals("yes") || value.equals("1");
    }

    /** What is wrong with {@code field}, in words, or null when nothing is. */
    public String error(String field) {
        List<String> messages = new ArrayList<>();
        for (Problem problem : problems) {
            if (problem.field().equals(field)) {
                messages.add(problem.message());
            }
        }
        return messages.isEmpty() ? null : String.join(" ", messages);
    }

    public List<Problem> problems() {
        return problems;
    }

    public boolean hasProblems() {
        return !problems.isEmpty();
    }
}
