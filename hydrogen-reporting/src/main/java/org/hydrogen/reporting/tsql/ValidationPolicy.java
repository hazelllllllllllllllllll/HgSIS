package org.hydrogen.reporting.tsql;

/**
 * What the caller may read beyond the core {@code reporting.*} views.
 *
 * @param allowRestricted whether {@code restricted.*} views (special education / sealed records) may be named;
 *     only for callers whose scope permits them. {@code sis_query}'s grants still apply either way.
 * @param reportingSchemaOnly when {@code true}, only {@code reporting.*} views may be named — denying
 *     {@code reporting_health.*}, {@code reporting_plans.*}, {@code reporting_counseling.*},
 *     {@code restricted.*}, and all other specialized reporting schemas (used by Ask AI).
 */
public record ValidationPolicy(boolean allowRestricted, boolean reportingSchemaOnly) {

    public ValidationPolicy {
        if (reportingSchemaOnly && allowRestricted) {
            throw new IllegalArgumentException("reportingSchemaOnly cannot be combined with allowRestricted");
        }
    }

    /** Standard non-restricted reporting schemas. */
    public static final ValidationPolicy DEFAULT = new ValidationPolicy(false, false);

    /** Strict Ask AI policy: {@code reporting.*} views only (denies health, plans, counseling, restricted, etc.). */
    public static final ValidationPolicy AI_ASSISTANT = new ValidationPolicy(false, true);

    /** Backward-compatible single-argument constructor. */
    public ValidationPolicy(boolean allowRestricted) {
        this(allowRestricted, false);
    }

    /** Also {@code restricted.*}. */
    public static ValidationPolicy allowingRestricted() {
        return new ValidationPolicy(true, false);
    }
}
