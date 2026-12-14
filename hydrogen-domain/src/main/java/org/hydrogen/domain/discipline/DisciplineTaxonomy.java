package org.hydrogen.domain.discipline;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Canonical Michigan MSDS discipline, location, severity, action, and notification codes. */
public final class DisciplineTaxonomy {

    private DisciplineTaxonomy() {}

    public static final Map<String, String> BEHAVIORS = ordered(
            "physical_aggression", "Physical aggression",
            "fighting", "Fighting",
            "bullying_harassment", "Bullying / harassment",
            "disruption", "Classroom disruption",
            "insubordination", "Insubordination / defiance",
            "truancy_skipping", "Truancy / skipping class",
            "vandalism", "Property damage / vandalism",
            "theft", "Theft",
            "substance_alcohol", "Alcohol violation",
            "substance_tobacco_vape", "Tobacco / vaping violation",
            "substance_drugs", "Controlled substance violation",
            "weapon_non_firearm", "Weapon (non-firearm)",
            "weapon_firearm", "Firearm (mandatory report)",
            "technology_misuse", "Technology / network misuse",
            "other", "Other behavior incident");

    public static final Map<String, String> LOCATIONS = ordered(
            "classroom", "Classroom",
            "hallway", "Hallway / stairwell",
            "cafeteria", "Cafeteria",
            "bus", "School bus / transit",
            "playground", "Playground / athletic field",
            "gym", "Gymnasium",
            "off_campus", "Off-campus school event",
            "online", "Online / district device",
            "other", "Other location");

    public static final Map<String, String> SEVERITIES = ordered(
            "minor", "Minor",
            "major", "Major",
            "safety_critical", "Safety critical");

    public static final Map<String, String> STATUSES = ordered(
            "open", "Open",
            "under_review", "Under review",
            "resolved", "Resolved",
            "closed", "Closed");

    public static final Map<String, String> PARTICIPANT_ROLES = ordered(
            "offender", "Involved student",
            "victim", "Targeted student",
            "witness", "Witness",
            "reporter", "Student reporter");

    public static final Map<String, String> ACTION_TYPES = ordered(
            "restorative_conference", "Restorative conference",
            "counseling_referral", "Counseling / social work referral",
            "parent_conference", "Parent / guardian conference",
            "detention", "Detention",
            "loss_of_privileges", "Loss of privileges",
            "in_school_suspension", "In-school suspension (ISS)",
            "out_of_school_suspension", "Out-of-school suspension (OSS)",
            "expulsion_hearing", "Expulsion hearing / long-term removal",
            "law_enforcement_referral", "Law enforcement referral",
            "other", "Other administrative action");

    public static final Set<String> REMOVAL_ACTION_TYPES = Set.of(
            "in_school_suspension", "out_of_school_suspension", "expulsion_hearing");

    public static final Map<String, String> NOTIFICATION_METHODS = ordered(
            "phone", "Phone call",
            "email", "Email",
            "in_person", "In-person conference",
            "letter", "Written letter",
            "portal", "Family portal notice");

    public static String label(Map<String, String> map, String code) {
        if (code == null) {
            return "—";
        }
        return map.getOrDefault(code, code);
    }

    private static Map<String, String> ordered(String... pairs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return java.util.Collections.unmodifiableMap(m);
    }
}
