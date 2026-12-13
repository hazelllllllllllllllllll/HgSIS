package org.hydrogen.cepi.mi;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Valid Michigan CEPI MSDS grade-level / setting codes ({@code PK}, {@code KG}, {@code 01}-{@code 12},
 * {@code 14} Special Education Transition, and {@code 20} Adult Education).
 */
public final class CepiGradeCodes {

    private static final List<String> ORDERED = List.of(
            "PK", "KG",
            "01", "02", "03", "04", "05", "06",
            "07", "08", "09", "10", "11", "12",
            "14", "20");

    public static final Set<String> VALID_CODES = Set.copyOf(ORDERED);

    private static final Map<String, Integer> RANK;

    static {
        var map = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < ORDERED.size(); i++) {
            map.put(ORDERED.get(i), i);
        }
        RANK = Map.copyOf(map);
    }

    private CepiGradeCodes() {}

    public static boolean isValid(String gradeCode) {
        return gradeCode != null && VALID_CODES.contains(gradeCode);
    }

    /**
     * Returns true when {@code gradeCode} is within {@code [lowestGrade, highestGrade]} inclusive.
     * If any grade is null/blank or not a standard CEPI grade code, returns true (skipping range check).
     */
    public static boolean isWithinRange(String gradeCode, String lowestGrade, String highestGrade) {
        if (gradeCode == null || lowestGrade == null || highestGrade == null
                || lowestGrade.isBlank() || highestGrade.isBlank()) {
            return true;
        }
        Integer gradeRank = RANK.get(gradeCode);
        Integer lowRank = RANK.get(lowestGrade);
        Integer highRank = RANK.get(highestGrade);
        if (gradeRank == null || lowRank == null || highRank == null) {
            return true;
        }
        return gradeRank >= lowRank && gradeRank <= highRank;
    }
}
