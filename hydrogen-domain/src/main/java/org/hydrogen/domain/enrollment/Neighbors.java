package org.hydrogen.domain.enrollment;

/**
 * A student's place in a search: which one of how many, and who is before and after. {@code position} is
 * 0 when the student is not in the search.
 */
public record Neighbors(long position, long total, Long previousId, Long nextId) {

    public static Neighbors none() {
        return new Neighbors(0, 0, null, null);
    }
}
