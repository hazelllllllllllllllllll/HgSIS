package org.hydrogen.domain.enrollment;

import java.util.List;
import java.util.Objects;

/**
 * What a service call did: its value, or the problems that stopped it. A request that breaks a rule is a
 * result with problems, never an exception, so a screen can show every problem next to its field.
 *
 * <p>When there are problems nothing was written.
 */
public record ServiceResult<T>(T value, List<Problem> problems) {

    public ServiceResult {
        problems = List.copyOf(Objects.requireNonNull(problems, "problems"));
    }

    public static <T> ServiceResult<T> ok(T value) {
        return new ServiceResult<>(value, List.of());
    }

    public static <T> ServiceResult<T> failed(List<Problem> problems) {
        if (problems.isEmpty()) {
            throw new IllegalArgumentException("a failed result needs a problem");
        }
        return new ServiceResult<>(null, problems);
    }

    public static <T> ServiceResult<T> failed(String field, String message) {
        return new ServiceResult<>(null, List.of(Problem.of(field, message)));
    }

    public boolean ok() {
        return problems.isEmpty();
    }
}
