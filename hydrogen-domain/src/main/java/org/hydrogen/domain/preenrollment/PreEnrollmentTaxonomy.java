package org.hydrogen.domain.preenrollment;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Controlled vocabularies for Pre-Enrollment &amp; Online Registration packets and verification checklists.
 */
public final class PreEnrollmentTaxonomy {

    private PreEnrollmentTaxonomy() {}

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
                    "home_language_survey", "Home Language Survey",
                    "Required federal Title III screening for English Learner eligibility.", false),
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

    private static Map<String, String> ordered(String... pairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return java.util.Collections.unmodifiableMap(m);
    }
}
