package org.hydrogen.domain.roles;

import java.util.Locale;

/** Where a role may be assigned: at a school, district-wide, or either. */
public enum ScopeRule {
    EITHER("either", "School or district-wide"),
    SCHOOL_ONLY("school_only", "At a school only"),
    DISTRICT_ONLY("district_only", "District-wide only");

    private final String dbValue;
    private final String label;

    ScopeRule(String dbValue, String label) {
        this.dbValue = dbValue;
        this.label = label;
    }

    public String dbValue() {
        return dbValue;
    }

    public String label() {
        return label;
    }

    /** True when an assignment at {@code schoolId} (null = district-wide) is allowed. */
    public boolean allows(Long schoolId) {
        return switch (this) {
            case EITHER -> true;
            case SCHOOL_ONLY -> schoolId != null;
            case DISTRICT_ONLY -> schoolId == null;
        };
    }

    public static ScopeRule fromDb(String value) {
        String wanted = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        for (ScopeRule rule : values()) {
            if (rule.dbValue.equals(wanted)) {
                return rule;
            }
        }
        throw new IllegalArgumentException("Unknown scope rule '" + value + "'");
    }
}
