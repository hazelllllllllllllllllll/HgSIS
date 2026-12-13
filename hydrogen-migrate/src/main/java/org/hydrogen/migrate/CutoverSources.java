package org.hydrogen.migrate;

import java.io.InputStream;
import java.util.Objects;

/**
 * The raw legacy CSV streams for one cutover (UTF-8, header row). Students and enrollments are required;
 * guardians and historical transcripts may be {@code null}. The planner closes every stream it is given.
 */
public record CutoverSources(InputStream students, InputStream enrollments, InputStream guardians,
        InputStream transcripts) {

    public CutoverSources {
        Objects.requireNonNull(students, "students");
        Objects.requireNonNull(enrollments, "enrollments");
    }

    InputStream stream(CutoverEntity entity) {
        return switch (entity) {
            case STUDENT -> students;
            case ENROLLMENT -> enrollments;
            case GUARDIAN -> guardians;
            case TRANSCRIPT -> transcripts;
        };
    }
}
