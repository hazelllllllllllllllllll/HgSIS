package org.hydrogen.cepi.mi;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Official 2025-2026 Michigan CEPI MSDS grade-level / setting codes:
 * {@code 30} (Early Childhood / Pre-K), {@code 00} (Kindergarten), {@code 01}-{@code 12},
 * {@code 14} (Special Education Transition), and {@code 20} (Adult Education).
 */
public final class CepiGradeCodes {

    private static final List<String> ORDERED = List.of(
            "30", "00",
            "01", "02", "03", "04", "05", "06",
            "07", "08", "09", "10", "11", "12",
            "14", "20");

    public static final Set<String> VALID_CODES = Set.copyOf(ORDERED);

    private static final Map<String, Integer> RANK;

    static {
        var map = new HashMap<String, Integer>();
        for (int i = 0; i < ORDERED.size(); i++) {
            map.put(ORDERED.get(i), i);
        }
        RANK = Map.copyOf(map);
    }

    private CepiGradeCodes() {}

    /**
     * Normalizes local SIS grade strings into official 2025-2026 Michigan CEPI grade codes:
     * <ul>
     *   <li>{@code K}, {@code KG}, {@code KINDERGARTEN}, {@code 0}, {@code 00} -&gt; {@code "00"}</li>
     *   <li>{@code PK}, {@code PREK}, {@code PRE-K}, {@code EC}, {@code ECSE}, {@code GSRP}, {@code 30} -&gt; {@code "30"}</li>
     *   <li>{@code 1}..{@code 9} -&gt; {@code "01"}..{@code "09"}</li>
     * </ul>
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.strip().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "K", "KG", "KINDERGARTEN", "0", "00", "DK", "Y5" -> "00";
            case "PK", "PREK", "PRE-K", "EC", "ECSE", "GSRP", "30" -> "30";
            case "1", "01" -> "01";
            case "2", "02" -> "02";
            case "3", "03" -> "03";
            case "4", "04" -> "04";
            case "5", "05" -> "05";
            case "6", "06" -> "06";
            case "7", "07" -> "07";
            case "8", "08" -> "08";
            case "9", "09" -> "09";
            default -> upper;
        };
    }

    public static boolean isValid(String gradeCode) {
        return gradeCode != null && VALID_CODES.contains(gradeCode.strip());
    }

    /**
     * Returns true when {@code gradeCode} is within {@code [lowestGrade, highestGrade]} inclusive.
     * Legacy tokens ({@code PK}, {@code KG}) are normalized before range comparison.
     * If any grade is null/blank or not a standard CEPI grade code, returns true (skipping range check).
     */
    public static boolean isWithinRange(String gradeCode, String lowestGrade, String highestGrade) {
        if (gradeCode == null || lowestGrade == null || highestGrade == null
                || lowestGrade.isBlank() || highestGrade.isBlank()) {
            return true;
        }
        Integer gradeRank = RANK.get(normalize(gradeCode));
        Integer lowRank = RANK.get(normalize(lowestGrade));
        Integer highRank = RANK.get(normalize(highestGrade));
        if (gradeRank == null || lowRank == null || highRank == null) {
            return true;
        }
        return gradeRank >= lowRank && gradeRank <= highRank;
    }
}
