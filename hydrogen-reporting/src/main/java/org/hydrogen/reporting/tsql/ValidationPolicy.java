package org.hydrogen.reporting.tsql;

/**
 * What the caller may read, beyond the {@code reporting} and {@code reporting_plans} views everyone may.
 *
 * @param allowRestricted whether {@code restricted.*} views (special education records) may be named;
 *     only for callers whose scope permits them. {@code sis_query}'s grants still apply either way.
 */
public record ValidationPolicy(boolean allowRestricted) {

    /** {@code reporting.*} and {@code reporting_plans.*} only. */
    public static final ValidationPolicy DEFAULT = new ValidationPolicy(false);

    /** Also {@code restricted.*}. */
    public static ValidationPolicy allowingRestricted() {
        return new ValidationPolicy(true);
    }
}
