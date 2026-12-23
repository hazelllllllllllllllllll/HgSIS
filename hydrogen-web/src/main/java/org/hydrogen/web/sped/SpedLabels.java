package org.hydrogen.web.sped;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.DisabilityCategorySpec;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack.LreSettingSpec;

/**
 * Centralized, null-safe human-readable label formatter for all Special Programs (IEP, Section 504,
 * Referrals/Evaluations, Service Delivery, Goal Progress, MDR/Behavior, EL/WIDA, and Multi-Program)
 * domain codes and enums.
 */
public final class SpedLabels {

    private SpedLabels() {}

    /** Concise K-12 quick-pick accommodation preset used in the IEP / 504 Writing Studio. */
    public record AccommodationPreset(String category, String scope, String description) {}

    private static final List<AccommodationPreset> ACCOMMODATION_PRESETS = List.of(
            new AccommodationPreset(
                    "testing", "all", "Extended time (1.5x) on classroom tests, quizzes, and state/district assessments"),
            new AccommodationPreset(
                    "testing", "all", "Small-group or separate quiet testing setting with minimal distractions"),
            new AccommodationPreset(
                    "testing", "all", "Read-aloud of test directions and non-reading assessment items"),
            new AccommodationPreset(
                    "instructional", "classroom", "Preferential seating near point of instruction and away from distractions"),
            new AccommodationPreset(
                    "instructional", "classroom", "Chunked multi-step assignments with frequent comprehension checks"),
            new AccommodationPreset(
                    "instructional", "classroom", "Guided notes, graphic organizers, and visual reference charts"),
            new AccommodationPreset(
                    "behavioral", "classroom", "Scheduled movement or sensory breaks (up to 5 minutes) with quiet pass"),
            new AccommodationPreset(
                    "behavioral", "classroom", "Private redirection cues and positive reinforcement check-ins"),
            new AccommodationPreset(
                    "assistive_tech", "all", "Speech-to-text dictation and word prediction for extended writing tasks"),
            new AccommodationPreset(
                    "assistive_tech", "all", "Text-to-speech audio support for grade-level informational text"),
            new AccommodationPreset(
                    "environmental", "classroom", "Noise-reducing headphones during independent work periods"),
            new AccommodationPreset(
                    "environmental", "classroom", "Visual daily schedule and advance warning prior to transitions"));

    private static final List<String> MAJOR_LIFE_ACTIVITY_OPTIONS = List.of(
            "Learning",
            "Reading",
            "Concentrating",
            "Thinking",
            "Communicating",
            "Writing",
            "Executive functioning",
            "Seeing",
            "Hearing",
            "Breathing",
            "Walking / mobility",
            "Caring for oneself");

    /** Quick-pick common accommodation presets for live meeting entry in the Studio. */
    public static List<AccommodationPreset> accommodationPresets() {
        return ACCOMMODATION_PRESETS;
    }

    /** Standard Section 504 major life activities (34 CFR 104.3(j)). */
    public static List<String> majorLifeActivityOptions() {
        return MAJOR_LIFE_ACTIVITY_OPTIONS;
    }

    public static String planType(String code) {
        if (code == null || code.isBlank()) {
            return "Support Plan";
        }
        return switch (norm(code)) {
            case "iep" -> "IEP";
            case "plan_504", "section_504", "504" -> "Section 504";
            case "el_plan" -> "English Learner Plan";
            case "gifted_alp" -> "Advanced Learning Plan";
            case "title_i" -> "Title I Plan";
            default -> humanizeFallback(code);
        };
    }

    public static String planStatus(String code) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        return switch (norm(code)) {
            case "draft" -> "Draft";
            case "active" -> "Active";
            case "expired" -> "Expired";
            case "exited" -> "Exited";
            case "transferred_in" -> "Transferred in";
            default -> humanizeFallback(code);
        };
    }

    public static String goalProgressStatus(String code) {
        if (code == null || code.isBlank()) {
            return "In progress";
        }
        return switch (norm(code)) {
            case "on_track" -> "On track";
            case "emerging" -> "Emerging";
            case "emerging_progress" -> "Emerging progress";
            case "sufficient_progress" -> "Sufficient progress";
            case "insufficient_progress" -> "Insufficient progress";
            case "mastered" -> "Mastered";
            case "met" -> "Met";
            case "regression" -> "Regression";
            case "not_started" -> "Not started";
            case "not_introduced" -> "Not yet introduced";
            case "in_progress" -> "In progress";
            case "discontinued" -> "Discontinued";
            default -> humanizeFallback(code);
        };
    }

    public static String benchmarkStatus(String code) {
        if (code == null || code.isBlank()) {
            return "In progress";
        }
        return switch (norm(code)) {
            case "not_started" -> "Not started";
            case "in_progress" -> "In progress";
            case "met" -> "Met";
            case "discontinued" -> "Discontinued";
            default -> humanizeFallback(code);
        };
    }

    public static String progressSchedule(String code) {
        if (code == null || code.isBlank()) {
            return "Each grading period";
        }
        return switch (norm(code)) {
            case "each_grading_period" -> "Each grading period";
            case "quarterly" -> "Quarterly";
            case "trimester" -> "Trimester";
            case "semester" -> "Semester";
            case "monthly" -> "Monthly";
            default -> humanizeFallback(code);
        };
    }

    public static String deadlineType(String code) {
        if (code == null || code.isBlank()) {
            return "Compliance deadline";
        }
        return switch (norm(code)) {
            case "annual_review" -> "Annual IEP / 504 review";
            case "triennial_reeval" -> "Triennial re-evaluation";
            case "referral_response" -> "Referral response";
            case "evaluation_due" -> "Evaluation due";
            case "mdr_hearing" -> "MDR hearing (10-day)";
            case "fape_notice" -> "FAPE offer notice (7-day)";
            case "parent_consent" -> "Parent consent (10-day)";
            case "iep_implementation" -> "IEP implementation (15-day)";
            default -> humanizeFallback(code);
        };
    }

    public static String deadlineStatus(String code) {
        if (code == null || code.isBlank()) {
            return "Open";
        }
        return switch (norm(code)) {
            case "overdue" -> "Overdue";
            case "due_30" -> "Due within 30 days";
            case "due_60" -> "Due within 60 days";
            case "on_track" -> "On track";
            case "active" -> "Active";
            case "open" -> "Open";
            case "scheduled" -> "Scheduled";
            case "completed" -> "Completed";
            case "closed" -> "Closed";
            case "received" -> "Received";
            case "reed_open" -> "REED open";
            case "reed_in_progress" -> "REED in progress";
            case "consent_requested" -> "Consent requested";
            case "awaiting_consent" -> "Awaiting consent";
            case "assessing" -> "Assessing";
            case "met_complete" -> "MET complete";
            default -> humanizeFallback(code);
        };
    }

    public static String referralTrack(String code) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        return switch (norm(code)) {
            case "idea_initial" -> "IDEA initial evaluation";
            case "idea_reeval" -> "IDEA re-evaluation";
            case "section_504" -> "Section 504";
            case "early_on_part_c" -> "Early On (Part C)";
            default -> humanizeFallback(code);
        };
    }

    public static String referralSource(String code) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        return switch (norm(code)) {
            case "counseling_mtss" -> "Counseling / MTSS";
            case "parent_request" -> "Parent / guardian request";
            case "teacher_staff" -> "Teacher / school staff";
            case "transfer_in" -> "Transfer-in student";
            case "outside_agency" -> "Outside agency";
            case "early_on" -> "Early On transition";
            default -> humanizeFallback(code);
        };
    }

    public static String referralStatus(String code) {
        if (code == null || code.isBlank()) {
            return "Open";
        }
        return switch (norm(code)) {
            case "received" -> "Received";
            case "reed_in_progress" -> "REED in progress";
            case "consent_requested" -> "Consent requested";
            case "evaluating" -> "Evaluating";
            case "declined_pwn_issued" -> "Declined (PWN issued)";
            case "completed" -> "Completed";
            case "withdrawn" -> "Withdrawn";
            default -> humanizeFallback(code);
        };
    }

    public static String evaluationType(String code) {
        if (code == null || code.isBlank()) {
            return "Evaluation";
        }
        return switch (norm(code)) {
            case "initial_iep" -> "Initial IEP evaluation";
            case "triennial_reeval" -> "Triennial re-evaluation";
            case "early_reeval" -> "Early re-evaluation";
            case "initial_504" -> "Initial Section 504 evaluation";
            case "reeval_504" -> "Section 504 re-evaluation";
            case "dismissal_eval" -> "Dismissal / exit evaluation";
            default -> humanizeFallback(code);
        };
    }

    public static String evaluationStatus(String code) {
        if (code == null || code.isBlank()) {
            return "Open";
        }
        return switch (norm(code)) {
            case "reed_open" -> "REED open";
            case "awaiting_consent" -> "Awaiting consent";
            case "assessing" -> "MET assessing";
            case "met_complete" -> "MET complete";
            case "eligibility_finalized" -> "Eligibility finalized";
            case "closed" -> "Closed";
            case "assigned" -> "Assigned";
            case "in_progress" -> "In progress";
            case "completed" -> "Completed";
            case "waived" -> "Waived";
            default -> humanizeFallback(code);
        };
    }

    public static String evaluationOutcome(String code) {
        if (code == null || code.isBlank()) {
            return "Pending";
        }
        return switch (norm(code)) {
            case "eligible_iep" -> "Eligible — IEP";
            case "eligible_504" -> "Eligible — Section 504";
            case "not_eligible" -> "Not eligible";
            case "continued_eligible" -> "Continued eligible";
            case "exited_no_longer_eligible" -> "Exited — no longer eligible";
            default -> humanizeFallback(code);
        };
    }

    public static String serviceSetting(String code) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        return switch (norm(code)) {
            case "small_group" -> "Small group";
            case "individual" -> "Individual";
            case "push_in" -> "Push-in (general ed)";
            case "pull_out" -> "Pull-out (separate room)";
            case "consult" -> "Consultation";
            case "teletherapy" -> "Teletherapy";
            case "general_ed", "general_education" -> "General education";
            case "resource_room" -> "Resource room";
            case "self_contained" -> "Self-contained classroom";
            case "separate_classroom" -> "Separate classroom";
            case "homebound" -> "Homebound / hospital";
            case "community" -> "Community-based";
            default -> humanizeFallback(code);
        };
    }

    public static String serviceFrequency(String code) {
        if (code == null || code.isBlank()) {
            return "";
        }
        return switch (norm(code)) {
            case "week", "weekly" -> "per week";
            case "month", "monthly" -> "per month";
            case "grading_period" -> "per grading period";
            case "day", "daily" -> "per day";
            case "year", "annual" -> "per year";
            default -> humanizeFallback(code);
        };
    }

    public static String deliveryStatus(String code) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        return switch (norm(code)) {
            case "delivered" -> "Delivered";
            case "partial" -> "Partial delivery";
            case "student_absent" -> "Student absent";
            case "provider_absent" -> "Provider absent";
            case "school_closed" -> "School closed";
            case "field_trip_testing" -> "Field trip / testing";
            case "refused" -> "Student refused";
            case "not_required" -> "Co-sign not required";
            case "pending_cosign" -> "Pending co-sign";
            case "cosigned" -> "Co-signed";
            case "returned_for_revision" -> "Returned for revision";
            default -> humanizeFallback(code);
        };
    }

    public static String accommodationCategory(String code) {
        if (code == null || code.isBlank()) {
            return "Instructional";
        }
        return switch (norm(code)) {
            case "instructional" -> "Instructional";
            case "testing" -> "Testing";
            case "behavioral" -> "Behavioral";
            case "assistive_tech" -> "Assistive Tech";
            case "environmental" -> "Environmental";
            default -> humanizeFallback(code);
        };
    }

    public static String accommodationScope(String code) {
        if (code == null || code.isBlank()) {
            return "Classroom";
        }
        return switch (norm(code)) {
            case "classroom" -> "Classroom";
            case "district_assessment" -> "District assessment";
            case "state_assessment" -> "State assessment";
            case "all" -> "All settings";
            default -> humanizeFallback(code);
        };
    }

    public static String pwnCategory(String code) {
        if (code == null || code.isBlank()) {
            return "Prior Written Notice";
        }
        return switch (norm(code)) {
            case "referral_refusal" -> "Referral refusal";
            case "initial_evaluation" -> "Initial evaluation";
            case "reevaluation" -> "Re-evaluation";
            case "initial_iep_offer" -> "Initial IEP offer (FAPE)";
            case "annual_iep_revision" -> "Annual IEP revision";
            case "placement_change" -> "Placement / LRE change";
            case "mdr_discipline" -> "MDR / discipline change";
            case "exit_graduation" -> "Exit / graduation";
            case "section_504_notice" -> "Section 504 notice";
            default -> humanizeFallback(code);
        };
    }

    public static String meetingType(String code) {
        if (code == null || code.isBlank()) {
            return "Compliance meeting";
        }
        return switch (norm(code)) {
            case "initial_iep" -> "Initial IEP meeting";
            case "annual_iep" -> "Annual IEP review";
            case "iep_amendment" -> "IEP amendment";
            case "reeval_reed" -> "REED / re-evaluation review";
            case "met_eligibility" -> "MET eligibility meeting";
            case "mdr" -> "Manifestation determination (MDR)";
            case "section_504_initial" -> "Initial Section 504 meeting";
            case "section_504_review" -> "Section 504 review";
            default -> humanizeFallback(code);
        };
    }

    public static String safeguardTrigger(String code) {
        if (code == null || code.isBlank()) {
            return "Procedural safeguards";
        }
        return switch (norm(code)) {
            case "annual_notice" -> "Annual notice";
            case "initial_referral" -> "Initial referral / evaluation";
            case "discipline_removal" -> "Discipline removal / MDR";
            case "parent_request" -> "Parent / guardian request";
            case "due_process_complaint" -> "Due process / state complaint";
            case "transfer_of_rights" -> "Transfer of rights (Age 17/18)";
            default -> humanizeFallback(code);
        };
    }

    public static String deliveryMethod(String code) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        return switch (norm(code)) {
            case "portal" -> "Family portal";
            case "in_person_meeting" -> "In-person meeting";
            case "postal_mail" -> "Postal mail";
            case "email" -> "Email";
            case "in_person_wet_ink_logged" -> "In-person wet-ink";
            case "postal_wet_ink_logged" -> "Postal wet-ink";
            case "portal_esign" -> "Portal e-signature";
            default -> humanizeFallback(code);
        };
    }

    public static String consentPurpose(String code) {
        if (code == null || code.isBlank()) {
            return "Consent";
        }
        return switch (norm(code)) {
            case "initial_evaluation" -> "Initial evaluation";
            case "reevaluation" -> "Re-evaluation";
            case "initial_iep_services" -> "Initial IEP services";
            case "annual_iep_ack" -> "Annual IEP acknowledgment";
            case "section_504_plan" -> "Section 504 plan";
            case "team_member_excusal" -> "Team member excusal";
            case "agency_transition_invite" -> "Transition agency invite";
            case "medicaid_sbs_billing" -> "Medicaid SBS billing";
            case "safeguards_receipt" -> "Procedural safeguards receipt";
            default -> humanizeFallback(code);
        };
    }

    public static String consentDecision(String code) {
        if (code == null || code.isBlank()) {
            return "Pending";
        }
        return switch (norm(code)) {
            case "consented" -> "Consented";
            case "partial_consent" -> "Partial consent";
            case "declined" -> "Declined";
            case "acknowledged" -> "Acknowledged";
            case "revoked" -> "Revoked";
            case "not_requested" -> "Not requested";
            case "pending" -> "Pending";
            case "waived_annual" -> "Waived (annual)";
            default -> humanizeFallback(code);
        };
    }

    public static String elStatus(String code) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        return switch (norm(code)) {
            case "initial_screening" -> "Initial screening";
            case "active_el", "identified_el" -> "Active English Learner";
            case "parent_refused" -> "Active EL (parent waived services)";
            case "flep_monitoring" -> "FLEP monitoring";
            case "flep_year_1" -> "FLEP monitoring (Year 1)";
            case "flep_year_2" -> "FLEP monitoring (Year 2)";
            case "flep_year_3" -> "FLEP monitoring (Year 3)";
            case "flep_year_4" -> "FLEP monitoring (Year 4)";
            case "exited_monitored", "reclassified_complete" -> "Reclassified / monitoring complete";
            case "never_el" -> "Never EL";
            default -> humanizeFallback(code);
        };
    }

    public static String programType(String code) {
        if (code == null || code.isBlank()) {
            return "Special program";
        }
        return switch (norm(code)) {
            case "gifted_alp" -> "Gifted & Talented (ALP)";
            case "title_i_targeted" -> "Title I Targeted Assistance";
            case "title_i_schoolwide" -> "Title I Schoolwide";
            case "migrant_ed" -> "Migrant Education";
            case "section_31a" -> "Section 31a At-Risk";
            case "mckinney_vento" -> "McKinney-Vento Homeless";
            case "foster_care" -> "Foster Care";
            case "iep" -> "IEP";
            case "plan_504" -> "Section 504";
            case "el_plan" -> "English Learner Plan";
            case "title_i" -> "Title I";
            default -> humanizeFallback(code);
        };
    }

    public static String stateAssessmentPathway(String code) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        return switch (norm(code)) {
            case "standard_without_accomm" -> "Standard without accommodations";
            case "standard_with_accomm" -> "Standard with accommodations";
            case "mi_access_functional" -> "MI-Access Functional Independence";
            case "mi_access_supported" -> "MI-Access Supported Independence";
            case "mi_access_participation" -> "MI-Access Participation";
            case "exempt_not_tested_grade" -> "Exempt (non-tested grade)";
            default -> humanizeFallback(code);
        };
    }

    public static String behaviorPlanKind(String code) {
        if (code == null || code.isBlank()) {
            return "Behavior plan";
        }
        return switch (norm(code)) {
            case "fba" -> "Functional Behavioral Assessment (FBA)";
            case "bip" -> "Behavior Intervention Plan (BIP)";
            case "fba_bip" -> "FBA & Behavior Intervention Plan (BIP)";
            default -> humanizeFallback(code);
        };
    }

    public static String languageLabel(String code) {
        if (code == null || code.isBlank()) {
            return "English";
        }
        return switch (norm(code)) {
            case "en" -> "English";
            case "es" -> "Spanish";
            case "ar" -> "Arabic";
            case "bn" -> "Bengali";
            default -> code.trim().toUpperCase(Locale.ROOT);
        };
    }

    public static String disabilityLabel(String code, Map<String, String> stateMap) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        String trimmed = code.trim();
        if (stateMap != null) {
            String mapped = stateMap.get(trimmed);
            if (mapped == null) {
                mapped = stateMap.get(trimmed.toUpperCase(Locale.ROOT));
            }
            if (mapped != null && !mapped.isBlank()) {
                return trimmed.toUpperCase(Locale.ROOT) + " — " + mapped;
            }
        }
        return trimmed;
    }

    public static String lreLabel(String code, Map<String, String> stateMap) {
        if (code == null || code.isBlank()) {
            return "Not specified";
        }
        String trimmed = code.trim();
        if (stateMap != null) {
            String mapped = stateMap.get(trimmed);
            if (mapped == null) {
                mapped = stateMap.get(trimmed.toUpperCase(Locale.ROOT));
            }
            if (mapped != null && !mapped.isBlank()) {
                return mapped;
            }
        }
        return humanizeFallback(trimmed);
    }

    /** Builds a lookup map of disability codes (plus MSDS codes) to official labels. */
    public static Map<String, String> disabilityLabelMap(List<DisabilityCategorySpec> specs) {
        if (specs == null || specs.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (DisabilityCategorySpec spec : specs) {
            if (spec == null || spec.code() == null) {
                continue;
            }
            out.put(spec.code().toUpperCase(Locale.ROOT), spec.label());
            if (spec.stateMsdsCode() != null && !spec.stateMsdsCode().isBlank()) {
                out.put(spec.stateMsdsCode().toUpperCase(Locale.ROOT), spec.label());
            }
        }
        return Map.copyOf(out);
    }

    /** Builds a lookup map of LRE setting codes (plus MSDS codes) to official labels. */
    public static Map<String, String> lreLabelMap(List<LreSettingSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (LreSettingSpec spec : specs) {
            if (spec == null || spec.code() == null) {
                continue;
            }
            out.put(spec.code().toUpperCase(Locale.ROOT), spec.label());
            if (spec.stateMsdsCode() != null && !spec.stateMsdsCode().isBlank()) {
                out.put(spec.stateMsdsCode().toUpperCase(Locale.ROOT), spec.label());
            }
        }
        return Map.copyOf(out);
    }

    /** Converts any unknown {@code snake_case} or {@code kebab-case} code into clean sentence case. */
    public static String humanizeFallback(String code) {
        if (code == null || code.isBlank()) {
            return "";
        }
        String cleaned = code.trim().replace('_', ' ').replace('-', ' ').replaceAll("\\s+", " ");
        if (cleaned.isEmpty()) {
            return "";
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        return Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }

    private static String norm(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT);
    }
}
