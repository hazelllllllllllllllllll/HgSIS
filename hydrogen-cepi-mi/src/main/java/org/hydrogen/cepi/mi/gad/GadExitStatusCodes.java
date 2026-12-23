package org.hydrogen.cepi.mi.gad;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Official Michigan CEPI Graduation and Dropout (GAD) exit status codes, cohort outcomes,
 * and audit verification helpers for SY 2026-2027.
 */
public final class GadExitStatusCodes {

    public static final String GRADUATED_DIPLOMA = "01";
    public static final String GRADUATED_COLLEGE_BOUND = "02";
    public static final String GRADUATED_ALTERNATIVE = "03";
    public static final String GRADUATED_POSTSECONDARY_NON_DEGREE = "04";
    public static final String COMPLETED_EQUIVALENCY_OTHER = "05";
    public static final String COMPLETED_GED = "06";
    public static final String DROPOUT = "07";
    public static final String TRANSFER_PUBLIC_IN_STATE = "08";
    public static final String TRANSFER_OUT_OF_STATE = "09";
    public static final String EXPELLED = "10";
    public static final String MILITARY_OR_JOB_CORPS = "11";
    public static final String DECEASED = "12";
    public static final String INCARCERATED = "13";
    public static final String TRANSFER_HOMESCHOOL = "14";
    public static final String TRANSFER_NONPUBLIC = "15";
    public static final String UNKNOWN = "16";
    public static final String RECOVERY_PROGRAM = "17";
    public static final String LEFT_ADULT_ED = "18";
    public static final String CONTINUING_SAME_DISTRICT = "19";
    public static final String SPED_CERTIFICATE_OF_COMPLETION = "20";
    public static final String SPED_REACHED_MAX_AGE = "21";
    public static final String GRADUATED_EMC_WITH_CREDENTIAL = "40";
    public static final String GRADUATED_EMC_DIPLOMA_ONLY = "41";
    public static final String GRADUATED_OTHER_DISTRICT = "42";

    public static final String OUTCOME_ON_TRACK = "on_track";
    public static final String OUTCOME_GRADUATED = "graduated";
    public static final String OUTCOME_GED_OR_OTHER = "ged_or_other";
    public static final String OUTCOME_DROPOUT = "dropout";
    public static final String OUTCOME_TRANSFER_VERIFIED = "transfer_verified";
    public static final String OUTCOME_EXEMPT = "exempt";

    public static final Set<String> VALID_OUTCOMES = Set.of(
            OUTCOME_ON_TRACK,
            OUTCOME_GRADUATED,
            OUTCOME_GED_OR_OTHER,
            OUTCOME_DROPOUT,
            OUTCOME_TRANSFER_VERIFIED,
            OUTCOME_EXEMPT);

    private static final Map<String, String> DESCRIPTIONS;

    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(GRADUATED_DIPLOMA, "Graduated from general education with a high school diploma");
        m.put(GRADUATED_COLLEGE_BOUND, "Graduated with a high school diploma (degree-granting postsecondary)");
        m.put(GRADUATED_ALTERNATIVE, "Graduated from an alternative education program with a high school diploma");
        m.put(GRADUATED_POSTSECONDARY_NON_DEGREE, "Graduated with a high school diploma (non-degree postsecondary)");
        m.put(COMPLETED_EQUIVALENCY_OTHER, "Completed with an other high school equivalency certificate");
        m.put(COMPLETED_GED, "Completed general education with a GED certificate");
        m.put(DROPOUT, "Dropped out of school");
        m.put(TRANSFER_PUBLIC_IN_STATE, "Enrolled in another public school district in Michigan");
        m.put(TRANSFER_OUT_OF_STATE, "Moved out of state");
        m.put(EXPELLED, "Expelled from the school district");
        m.put(MILITARY_OR_JOB_CORPS, "Enlisted in military or Job Corps prior to graduation");
        m.put(DECEASED, "Deceased");
        m.put(INCARCERATED, "Incarcerated");
        m.put(TRANSFER_HOMESCHOOL, "Enrolled in home school");
        m.put(TRANSFER_NONPUBLIC, "Enrolled in non-public school");
        m.put(UNKNOWN, "Unknown");
        m.put(RECOVERY_PROGRAM, "Placed in a recovery or rehabilitative program");
        m.put(LEFT_ADULT_ED, "Left adult education");
        m.put(CONTINUING_SAME_DISTRICT, "Expected to continue in the same school district");
        m.put(SPED_CERTIFICATE_OF_COMPLETION, "Received special education certificate of completion");
        m.put(SPED_REACHED_MAX_AGE, "Special education student reached maximum age");
        m.put(GRADUATED_EMC_WITH_CREDENTIAL, "Graduated from Early/Middle College with diploma and credential");
        m.put(GRADUATED_EMC_DIPLOMA_ONLY, "Graduated from Early/Middle College with high school diploma only");
        m.put(GRADUATED_OTHER_DISTRICT, "Graduated from another district");
        DESCRIPTIONS = Collections.unmodifiableMap(m);
    }

    public static final Set<String> VALID_CODES = DESCRIPTIONS.keySet();

    private static final Set<String> TRANSFER_OR_EXEMPT_CODES = Set.of(
            TRANSFER_PUBLIC_IN_STATE,
            TRANSFER_OUT_OF_STATE,
            TRANSFER_HOMESCHOOL,
            TRANSFER_NONPUBLIC,
            DECEASED);

    private GadExitStatusCodes() {}

    public static boolean isValid(String code) {
        return code != null && VALID_CODES.contains(code.strip());
    }

    public static boolean isValidCode(String code) {
        return isValid(code);
    }

    public static boolean isValidOutcome(String outcome) {
        return outcome != null && VALID_OUTCOMES.contains(outcome.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Maps an official Michigan CEPI GAD exit status code to its standard cohort outcome bucket.
     * Returns {@code null} for unknown or null codes.
     */
    public static String defaultOutcomeFor(String exitStatusCode) {
        if (exitStatusCode == null || exitStatusCode.isBlank()) {
            return null;
        }
        return switch (exitStatusCode.strip()) {
            case GRADUATED_DIPLOMA,
                    GRADUATED_COLLEGE_BOUND,
                    GRADUATED_ALTERNATIVE,
                    GRADUATED_POSTSECONDARY_NON_DEGREE,
                    GRADUATED_EMC_WITH_CREDENTIAL,
                    GRADUATED_EMC_DIPLOMA_ONLY,
                    GRADUATED_OTHER_DISTRICT -> OUTCOME_GRADUATED;
            case COMPLETED_EQUIVALENCY_OTHER,
                    COMPLETED_GED,
                    SPED_CERTIFICATE_OF_COMPLETION,
                    SPED_REACHED_MAX_AGE -> OUTCOME_GED_OR_OTHER;
            case TRANSFER_PUBLIC_IN_STATE,
                    TRANSFER_OUT_OF_STATE,
                    TRANSFER_HOMESCHOOL,
                    TRANSFER_NONPUBLIC -> OUTCOME_TRANSFER_VERIFIED;
            case DECEASED -> OUTCOME_EXEMPT;
            case CONTINUING_SAME_DISTRICT -> OUTCOME_ON_TRACK;
            case DROPOUT,
                    EXPELLED,
                    MILITARY_OR_JOB_CORPS,
                    INCARCERATED,
                    UNKNOWN,
                    RECOVERY_PROGRAM,
                    LEFT_ADULT_ED -> OUTCOME_DROPOUT;
            default -> null;
        };
    }

    /**
     * Returns true when CEPI GAD audit rules require written transfer or exemption documentation
     * to remove the student from the cohort denominator.
     */
    public static boolean requiresTransferDocumentation(String exitStatusCode) {
        return exitStatusCode != null && TRANSFER_OR_EXEMPT_CODES.contains(exitStatusCode.strip());
    }

    public static String description(String exitStatusCode) {
        if (exitStatusCode == null) {
            return null;
        }
        return DESCRIPTIONS.get(exitStatusCode.strip());
    }
}
