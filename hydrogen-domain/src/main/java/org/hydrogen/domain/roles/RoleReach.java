package org.hydrogen.domain.roles;

import java.util.Locale;

/**
 * Which students a role reaches, at the schools of one assignment (or district-wide when the assignment
 * has no school). The database value is the column's text; l24-sis's {@code plan_caseload} is
 * {@link #IEP_CASELOAD} here.
 *
 * <p>Reach is a partial order, not a ladder: {@link #ALL_ENROLLMENTS} covers everything, and
 * {@link #OPEN_ENROLLMENTS} covers the three narrow reaches, but the narrow reaches do not cover each other.
 */
public enum RoleReach {
    OWN_CLASSES("own_classes", "Own classes"),
    CASELOAD("caseload", "Caseload"),
    IEP_CASELOAD("iep_caseload", "IEP caseload"),
    OPEN_ENROLLMENTS("open_enrollments", "Open enrollments"),
    ALL_ENROLLMENTS("all_enrollments", "All enrollments"),
    NONE("none", "No student records");

    private final String dbValue;
    private final String label;

    RoleReach(String dbValue, String label) {
        this.dbValue = dbValue;
        this.label = label;
    }

    public String dbValue() {
        return dbValue;
    }

    /** Plain words for screens. */
    public String label() {
        return label;
    }

    public static RoleReach fromDb(String value) {
        String wanted = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        for (RoleReach reach : values()) {
            if (reach.dbValue.equals(wanted)) {
                return reach;
            }
        }
        throw new IllegalArgumentException("Unknown reach '" + value + "'");
    }

    /**
     * True when someone with this reach already reaches every student that {@code other} reaches, so giving
     * {@code other} to someone else hands over nothing new. Every reach covers {@link #NONE} and itself.
     */
    public boolean covers(RoleReach other) {
        if (other == NONE || other == this) {
            return true;
        }
        return switch (this) {
            case ALL_ENROLLMENTS -> true;
            case OPEN_ENROLLMENTS -> other == OWN_CLASSES || other == CASELOAD || other == IEP_CASELOAD;
            default -> false;
        };
    }
}
