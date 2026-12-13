package org.hydrogen.domain.roles;

import java.util.Locale;

/** Who may assign a role other than a district admin: school admins at their own schools, or district admins only. */
public enum AssignableBy {
    SCHOOL_ADMINS("school_admins", "School admins and district admins"),
    DISTRICT_ADMINS("district_admins", "District admins only");

    private final String dbValue;
    private final String label;

    AssignableBy(String dbValue, String label) {
        this.dbValue = dbValue;
        this.label = label;
    }

    public String dbValue() {
        return dbValue;
    }

    public String label() {
        return label;
    }

    public static AssignableBy fromDb(String value) {
        String wanted = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        for (AssignableBy by : values()) {
            if (by.dbValue.equals(wanted)) {
                return by;
            }
        }
        throw new IllegalArgumentException("Unknown assignable-by '" + value + "'");
    }
}
