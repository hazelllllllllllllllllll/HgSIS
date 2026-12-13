package org.hydrogen.domain.enrollment;

import java.util.Objects;

/**
 * One thing wrong with what a person asked for, in words they can act on.
 *
 * @param field the input it is about, such as {@code fte} or {@code stateStudentId}; empty when it is about
 *     the request as a whole
 */
public record Problem(String field, String message) {

    public Problem {
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(message, "message");
    }

    public static Problem of(String field, String message) {
        return new Problem(field, message);
    }
}
