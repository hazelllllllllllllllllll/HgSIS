package org.hydrogen.domain.preenrollment;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Controlled vocabularies for Pre-Enrollment &amp; Online Registration packets, Michigan's 2-question
 * Home Language Survey (HLS), immediate-enrollment bypass rules, and verification checklists.
 */
public final class PreEnrollmentTaxonomy {

    private PreEnrollmentTaxonomy() {}

    public static final String HLS_PRIMARY_LANGUAGE_KEY = "hls_primary_language";
    public static final String HLS_HOME_LANGUAGE_KEY = "hls_home_language";
    public static final String HLS_QUESTION_1_PROMPT =
            "What is the student's native/first language?";
    public static final String HLS_QUESTION_2_PROMPT =
            "What is the primary language spoken in the student's home?";

    private static final Set<String> ENGLISH_TOKENS = Set.of(
            "en", "eng", "english", "en-us", "en_us");

    private static final Map<String, String> LANGUAGE_NAME_TO_CODE = Map.ofEntries(
            Map.entry("english", "en"),
            Map.entry("spanish", "es"),
            Map.entry("espanol", "es"),
            Map.entry("arabic", "ar"),
            Map.entry("bengali", "bn"),
            Map.entry("bangla", "bn"),
            Map.entry("french", "fr"),
            Map.entry("chaldean", "cld"),
            Map.entry("albanian", "sq"),
            Map.entry("chinese", "zh"),
            Map.entry("mandarin", "zh"),
            Map.entry("vietnamese", "vi"),
            Map.entry("urdu", "ur"),
            Map.entry("russian", "ru"),
            Map.entry("korean", "ko"),
            Map.entry("japanese", "ja"),
            Map.entry("hindi", "hi"),
            Map.entry("somali", "so"),
            Map.entry("ukrainian", "uk"));

    public record ChecklistDefinition(String key, String label, String description, boolean requiredForEnrollment) {}

    public static final List<ChecklistDefinition> CHECKLIST_DEFINITIONS = List.of(
            new ChecklistDefinition(
                    "residency_proof", "Proof of Residency",
                    "Lease, mortgage statement, or current utility bill within district boundaries.", true),
            new ChecklistDefinition(
                    "birth_certificate", "Birth Certificate / Proof of Age",
                    "Certified birth certificate or affidavit of identity and age (MCL 380.1135).", true),
            new ChecklistDefinition(
                    "immunization_mcir", "Immunization Record (MCIR) or Waiver",
                    "Verified state immunization record or certified health department waiver.", true),
            new ChecklistDefinition(
                    "home_language_survey", "Home Language Survey (2-Question Michigan HLS)",
                    "Required federal Title III 2-question screening (student native language & primary home language) for English Learner eligibility.", false),
            new ChecklistDefinition(
                    "emergency_contacts", "Emergency Contacts & Pickup Authorization",
                    "At least one parent/guardian and emergency phone number on file.", false),
            new ChecklistDefinition(
                    "prior_school_records", "Prior School Records / Transcript Request",
                    "Previous school transfer form, report card, or IEP/504 transfer flag.", false));

    public static final Set<String> REQUIRED_FOR_ENROLLMENT = Set.of(
            "residency_proof", "birth_certificate", "immunization_mcir");

    public static final Map<String, ChecklistDefinition> CHECKLIST_BY_KEY;
    public static final Map<String, String> PACKET_STATUSES = ordered(
            "draft", "Draft",
            "submitted", "Submitted",
            "info_requested", "Info requested",
            "enrolled", "Enrolled",
            "denied", "Denied",
            "withdrawn", "Withdrawn");

    public static final Map<String, String> CHECKLIST_STATUSES = ordered(
            "missing", "Missing",
            "received", "Received",
            "verified", "Verified",
            "waived", "Waived");

    static {
        Map<String, ChecklistDefinition> byKey = new LinkedHashMap<>();
        for (ChecklistDefinition d : CHECKLIST_DEFINITIONS) {
            byKey.put(d.key(), d);
        }
        CHECKLIST_BY_KEY = Map.copyOf(byKey);
    }

    public static String packetStatusLabel(String status) {
        return PACKET_STATUSES.getOrDefault(status, status);
    }

    public static String checklistStatusLabel(String status) {
        return CHECKLIST_STATUSES.getOrDefault(status, status);
    }

    public static String checklistLabel(String itemKey) {
        ChecklistDefinition def = CHECKLIST_BY_KEY.get(itemKey);
        return def != null ? def.label() : itemKey;
    }

    public static boolean isRequiredForEnrollment(String itemKey) {
        return REQUIRED_FOR_ENROLLMENT.contains(itemKey);
    }

    /**
     * Under McKinney-Vento ({@code 42 U.S.C. 11432(g)(3)(C)}) and ESSA Foster Care
     * ({@code 20 U.S.C. 6311(g)(1)(E)}), immediate-enrollment packets bypass document hard-blocks.
     */
    public static boolean isRequiredForEnrollment(String itemKey, boolean immediateEnrollmentPathway) {
        return !immediateEnrollmentPathway && REQUIRED_FOR_ENROLLMENT.contains(itemKey);
    }

    /** Returns {@code true} when a Home Language Survey answer is non-blank and indicates a language other than English. */
    public static boolean isNonEnglishLanguage(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        return !ENGLISH_TOKENS.contains(norm);
    }

    /**
     * Michigan MDE EL Entrance Protocol: if ANY of the 2 Home Language Survey answers (or legacy
     * {@code home_language}) indicates a language other than English, the student requires WIDA screening.
     */
    public static boolean requiresElInitialScreening(
            String hlsPrimaryLanguage, String hlsHomeLanguage, String legacyHomeLanguage) {
        return isNonEnglishLanguage(hlsPrimaryLanguage)
                || isNonEnglishLanguage(hlsHomeLanguage)
                || isNonEnglishLanguage(legacyHomeLanguage);
    }

    /** Normalizes a Home Language Survey language name or ISO tag into a compact code (max 16 chars). */
    public static String normalizeLanguageCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "en";
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (ENGLISH_TOKENS.contains(norm)) {
            return "en";
        }
        String mapped = LANGUAGE_NAME_TO_CODE.get(norm);
        if (mapped != null) {
            return mapped;
        }
        String compact = norm.replaceAll("[^a-z0-9_-]", "");
        if (compact.isEmpty()) {
            return "und";
        }
        return compact.length() > 16 ? compact.substring(0, 16) : compact;
    }

    private static Map<String, String> ordered(String... pairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return java.util.Collections.unmodifiableMap(m);
    }
}
