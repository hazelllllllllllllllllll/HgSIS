package org.hydrogen.migrate;

/** How an enrollment counts toward a student's FTE. */
public enum EnrollmentType {
    /** The student's main enrollment for the year; at most one may be open per school year. */
    PRIMARY,
    /** An additional enrollment (dual enrollment, second building) that still counts toward total FTE. */
    SECONDARY,
    /** Shared time for a nonpublic school student; capped separately by {@link FteRules#maxNonpublicShared()}. */
    NONPUBLIC_SHARED
}
