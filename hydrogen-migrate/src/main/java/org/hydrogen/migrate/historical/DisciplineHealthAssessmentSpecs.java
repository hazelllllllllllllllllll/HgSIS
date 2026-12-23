package org.hydrogen.migrate.historical;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Pure-JVM {@link HistoricalRowSpec} definitions for historical Discipline ({@code V014}/{@code V068}),
 * Health Immunizations &amp; Waivers ({@code V017}/{@code V070}), Tier-1 Life-Safety Health Alerts
 * ({@code V017}/{@code V022}/{@code V026}), and Longitudinal Assessments ({@code V058}/{@code V069}/{@code V073}).
 *
 * <p>All numeric validation uses {@link BigDecimal} exclusively (zero binary floating point), all findings are
 * strictly PII-free, and both health specifications hard-refuse any Tier-3 clinical note, diagnosis, or chart
 * column before a single row is read.
 */
public final class DisciplineHealthAssessmentSpecs {

    // ---- Shared Health Tier-3 Clinical Note Column Refusal Set -----------------------------------------

    /**
     * Normalized lower-case column names hard-refused on health CSV imports to guarantee zero Tier-3
     * clinical-note, diagnosis, or chart leakage into {@code dbo.health_clinical_notes}.
     */
    public static final Set<String> HEALTH_BANNED_CLINICAL_COLUMNS = Set.of(
            "clinical_note",
            "clinical_notes",
            "health_clinical_notes",
            "plan_clinical_notes",
            "diagnosis",
            "diagnoses",
            "diagnosis_code",
            "diagnosis_codes",
            "diagnosis_notes",
            "medical_diagnosis",
            "icd10",
            "icd_10",
            "icd10_code",
            "chart_note",
            "chart_notes",
            "chart_entry",
            "nurse_note",
            "nurse_notes",
            "nurse_clinical_notes",
            "physician_note",
            "physician_notes",
            "clinic_note",
            "clinic_notes",
            "clinical_narrative",
            "clinical_assessment",
            "therapy_notes",
            "psych_eval_notes",
            "mental_health_notes",
            "counseling_notes",
            "confidential_notes",
            "sensitive_health_notes",
            "soap_note",
            "soap_notes",
            "body_ciphertext");

    // ---- Discipline Vocabularies (V014 & V068 CHECK Constraints) ---------------------------------------

    public static final Set<String> DISCIPLINE_LOCATIONS = Set.of(
            "classroom", "hallway", "cafeteria", "bus", "playground", "gym", "off_campus", "online", "other");

    public static final Set<String> DISCIPLINE_BEHAVIORS = Set.of(
            "physical_aggression", "fighting", "bullying_harassment", "disruption", "insubordination",
            "truancy_skipping", "vandalism", "theft", "substance_alcohol", "substance_tobacco_vape",
            "substance_drugs", "weapon_non_firearm", "weapon_firearm", "technology_misuse", "other");

    public static final Set<String> DISCIPLINE_SEVERITIES = Set.of(
            "minor", "major", "safety_critical");

    public static final Set<String> DISCIPLINE_STATUSES = Set.of(
            "open", "under_review", "resolved", "closed");

    public static final Set<String> PARTICIPANT_ROLES = Set.of(
            "offender", "victim", "witness", "reporter");

    public static final Set<String> NOTIFICATION_METHODS = Set.of(
            "phone", "email", "in_person", "letter", "portal");

    public static final Set<String> DISCIPLINE_ACTION_TYPES = Set.of(
            "restorative_conference", "counseling_referral", "parent_conference", "detention",
            "loss_of_privileges", "in_school_suspension", "out_of_school_suspension",
            "expulsion_hearing", "law_enforcement_referral", "other");

    public static final Set<String> DISCIPLINE_ACTION_STATUSES = Set.of(
            "executed", "pending_mdr_hold", "reversed_manifestation", "iaes_45d");

    // ---- Health Immunization & Alert Vocabularies (V017 & V070 CHECK Constraints) ----------------------

    public static final Set<String> IMMUNIZATION_RECORD_TYPES = Set.of("dose", "waiver");

    public static final Set<String> VACCINE_GROUPS = Set.of(
            "DTAP_TDAP", "POLIO", "MMR", "HEPB", "VARICELLA", "MCV4",
            "HIB", "PCV", "HEPA", "FLU", "COVID19", "OTHER");

    public static final Set<String> IMMUNIZATION_SOURCES = Set.of(
            "mcir_import", "parent_record", "provider_record", "transfer_record");

    public static final Set<String> WAIVER_TYPES = Set.of(
            "medical", "nonmedical_religious", "nonmedical_philosophical");

    public static final Set<String> COHORT_MILESTONES = Set.of(
            "kindergarten", "grade_7", "new_entrant", "other");

    public static final Set<String> HEALTH_ALERT_CATEGORIES = Set.of(
            "severe_allergy", "asthma", "diabetes", "seizure", "cardiac",
            "bleeding_disorder", "mobility_safety", "other_safety");

    public static final Set<String> HEALTH_ALERT_SEVERITIES = Set.of(
            "life_threatening", "high", "standard");

    // ---- Longitudinal Assessment Vocabularies (V058 & V069 CHECK Constraints) --------------------------

    public static final Set<String> ASSESSMENT_FAMILIES = Set.of(
            "m_step", "psat_sat", "mi_access", "wida_access", "wida_screener", "wida_alt_access",
            "nwea_map", "i_ready", "dibels", "local_benchmark");

    public static final Set<String> ADMINISTRATION_TERMS = Set.of(
            "fall", "winter", "spring", "summative");

    public static final Set<String> PROFICIENCY_LEVELS = Set.of(
            "advanced", "proficient", "partially_proficient", "not_proficient");

    // ---- Numeric Bounds --------------------------------------------------------------------------------

    private static final BigDecimal MAX_REMOVAL_DAYS = new BigDecimal("365.00");
    private static final BigDecimal MDR_WARNING_THRESHOLD = new BigDecimal("10.00");
    private static final BigDecimal MAX_SCALE_SCORE = new BigDecimal("9999999.99");
    private static final BigDecimal MIN_SCALE_SCORE = new BigDecimal("-9999999.99");
    private static final int MIN_PERCENTILE = 1;
    private static final int MAX_PERCENTILE = 99;
    private static final int MIN_LEXILE = -500;
    private static final int MAX_LEXILE = 3000;

    private static final HistoricalRowSpec DISCIPLINE_SPEC = new DisciplineSpec();
    private static final HistoricalRowSpec HEALTH_IMMUNIZATION_SPEC = new HealthImmunizationSpec();
    private static final HistoricalRowSpec HEALTH_ALERT_SPEC = new HealthAlertSpec();
    private static final HistoricalRowSpec ASSESSMENT_SPEC = new AssessmentSpec();

    private DisciplineHealthAssessmentSpecs() {}

    /** Pure-JVM specification for {@link HistoricalDomain#DISCIPLINE}. */
    public static HistoricalRowSpec disciplineSpec() {
        return DISCIPLINE_SPEC;
    }

    /** Pure-JVM specification for {@link HistoricalDomain#HEALTH_IMMUNIZATION}. */
    public static HistoricalRowSpec healthImmunizationSpec() {
        return HEALTH_IMMUNIZATION_SPEC;
    }

    /** Pure-JVM specification for {@link HistoricalDomain#HEALTH_ALERT}. */
    public static HistoricalRowSpec healthAlertSpec() {
        return HEALTH_ALERT_SPEC;
    }

    /** Pure-JVM specification for {@link HistoricalDomain#ASSESSMENT}. */
    public static HistoricalRowSpec assessmentSpec() {
        return ASSESSMENT_SPEC;
    }

    /** All four pure-JVM specifications provided by this class in canonical order. */
    public static List<HistoricalRowSpec> allSpecs() {
        return List.of(
                DISCIPLINE_SPEC,
                HEALTH_IMMUNIZATION_SPEC,
                HEALTH_ALERT_SPEC,
                ASSESSMENT_SPEC);
    }

    // ---- 1. Discipline Specification (V014 / V068) -----------------------------------------------------

    private static final class DisciplineSpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED_HEADERS = List.of(
                "incident_number",
                "student_sis_id",
                "school_year",
                "occurred_on",
                "location_code",
                "behavior_code",
                "severity",
                "participant_role");

        private static final List<String> OPTIONAL_HEADERS = List.of(
                "school_code",
                "occurred_time",
                "seclusion_used",
                "restraint_used",
                "status",
                "summary",
                "parent_notified",
                "parent_notification_method",
                "participant_notes",
                "action_type",
                "removal_days",
                "action_starts_on",
                "action_ends_on",
                "restorative_plan",
                "idea_mdr_required",
                "idea_mdr_completed_on",
                "action_status");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.DISCIPLINE;
        }

        @Override
        public List<String> requiredHeaders() {
            return REQUIRED_HEADERS;
        }

        @Override
        public List<String> optionalHeaders() {
            return OPTIONAL_HEADERS;
        }

        @Override
        public String naturalKey(Map<String, String> row) {
            String incidentNumber = HistoricalRowSpec.field(row, "incident_number");
            String studentSisId = HistoricalRowSpec.field(row, "student_sis_id");
            if (incidentNumber.isEmpty() || studentSisId.isEmpty()) {
                return "";
            }
            String actionType = HistoricalRowSpec.field(row, "action_type").toLowerCase(Locale.ROOT);
            if (actionType.isEmpty()) {
                return HistoricalRowSpec.joinKeyParts(incidentNumber, studentSisId);
            }
            Optional<LocalDate> startsOn = HistoricalRowSpec.parseDate(
                    HistoricalRowSpec.field(row, "action_starts_on"));
            if (startsOn.isPresent()) {
                return HistoricalRowSpec.joinKeyParts(
                        incidentNumber, studentSisId, actionType, startsOn.get().toString());
            }
            return HistoricalRowSpec.joinKeyParts(incidentNumber, studentSisId, actionType);
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            String incidentNumber = HistoricalRowSpec.field(row, "incident_number");
            if (incidentNumber.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "incident_number", "incident_number is required"));
            } else if (incidentNumber.length() > 32) {
                findings.add(RowFinding.error(
                        "VALUE_TOO_LONG", "incident_number", "incident_number exceeds 32 characters"));
            }

            if (HistoricalRowSpec.field(row, "student_sis_id").isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "student_sis_id", "student_sis_id is required"));
            }

            String schoolYear = HistoricalRowSpec.field(row, "school_year");
            if (schoolYear.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "school_year", "school_year is required"));
            } else if (!HistoricalRowSpec.isValidSchoolYear(schoolYear)) {
                findings.add(RowFinding.error(
                        "INVALID_SCHOOL_YEAR", "school_year", "school_year must be a valid YYYY-YYYY or YYYY-YY range"));
            }

            if (HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "occurred_on")).isEmpty()) {
                findings.add(RowFinding.error("INVALID_DATE", "occurred_on", "occurred_on must be a valid date"));
            }

            validateMaxLength(findings, row, "occurred_time", 16);
            validateRequiredEnum(findings, row, "location_code", DISCIPLINE_LOCATIONS, "INVALID_LOCATION_CODE");
            validateRequiredEnum(findings, row, "behavior_code", DISCIPLINE_BEHAVIORS, "INVALID_BEHAVIOR_CODE");
            validateRequiredEnum(findings, row, "severity", DISCIPLINE_SEVERITIES, "INVALID_SEVERITY");
            validateOptionalEnum(findings, row, "status", DISCIPLINE_STATUSES, "INVALID_STATUS");
            validateOptionalBoolean(findings, row, "seclusion_used");
            validateOptionalBoolean(findings, row, "restraint_used");
            validateMaxLength(findings, row, "summary", 1000);

            validateRequiredEnum(findings, row, "participant_role", PARTICIPANT_ROLES, "INVALID_PARTICIPANT_ROLE");
            validateOptionalBoolean(findings, row, "parent_notified");
            validateOptionalEnum(
                    findings, row, "parent_notification_method", NOTIFICATION_METHODS, "INVALID_NOTIFICATION_METHOD");
            validateMaxLength(findings, row, "participant_notes", 1000);

            String actionType = HistoricalRowSpec.field(row, "action_type").toLowerCase(Locale.ROOT);
            String removalDaysRaw = HistoricalRowSpec.field(row, "removal_days");
            String startsOnRaw = HistoricalRowSpec.field(row, "action_starts_on");
            String endsOnRaw = HistoricalRowSpec.field(row, "action_ends_on");
            String restorativePlan = HistoricalRowSpec.field(row, "restorative_plan");
            String mdrRequiredRaw = HistoricalRowSpec.field(row, "idea_mdr_required");
            String mdrCompletedRaw = HistoricalRowSpec.field(row, "idea_mdr_completed_on");
            String actionStatusRaw = HistoricalRowSpec.field(row, "action_status");

            boolean hasActionPayload = !removalDaysRaw.isEmpty()
                    || !startsOnRaw.isEmpty()
                    || !endsOnRaw.isEmpty()
                    || !restorativePlan.isEmpty()
                    || !mdrRequiredRaw.isEmpty()
                    || !mdrCompletedRaw.isEmpty()
                    || !actionStatusRaw.isEmpty();

            if (!actionType.isEmpty()) {
                if (!DISCIPLINE_ACTION_TYPES.contains(actionType)) {
                    findings.add(RowFinding.error(
                            "INVALID_ACTION_TYPE", "action_type", "action_type is not an allowed value"));
                }
            } else if (hasActionPayload) {
                findings.add(RowFinding.error(
                        "MISSING_ACTION_TYPE", "action_type",
                        "action_type is required when discipline action fields are populated"));
            }

            Optional<BigDecimal> removalDays = Optional.empty();
            if (!removalDaysRaw.isEmpty()) {
                removalDays = HistoricalRowSpec.parseDecimal(removalDaysRaw);
                if (removalDays.isEmpty()) {
                    findings.add(RowFinding.error(
                            "INVALID_DECIMAL", "removal_days", "removal_days must be a valid decimal"));
                } else {
                    BigDecimal val = removalDays.get();
                    if (val.scale() > 2) {
                        findings.add(RowFinding.error(
                                "INVALID_DECIMAL_SCALE", "removal_days",
                                "removal_days supports at most 2 decimal places"));
                    } else if (val.compareTo(BigDecimal.ZERO) < 0 || val.compareTo(MAX_REMOVAL_DAYS) > 0) {
                        findings.add(RowFinding.error(
                                "OUT_OF_RANGE", "removal_days",
                                "removal_days must be between 0.00 and 365.00"));
                    }
                }
            }

            Optional<LocalDate> startsOn = validateOptionalDate(findings, row, "action_starts_on");
            Optional<LocalDate> endsOn = validateOptionalDate(findings, row, "action_ends_on");
            if (startsOn.isPresent() && endsOn.isPresent() && endsOn.get().isBefore(startsOn.get())) {
                findings.add(RowFinding.error(
                        "INVALID_DATE_RANGE", "action_ends_on",
                        "action_ends_on must be on or after action_starts_on"));
            }

            validateMaxLength(findings, row, "restorative_plan", 1000);
            Optional<Boolean> mdrRequired = validateOptionalBoolean(findings, row, "idea_mdr_required");
            validateOptionalDate(findings, row, "idea_mdr_completed_on");
            validateOptionalEnum(findings, row, "action_status", DISCIPLINE_ACTION_STATUSES, "INVALID_ACTION_STATUS");

            if (removalDays.isPresent()
                    && removalDays.get().compareTo(MDR_WARNING_THRESHOLD) >= 0
                    && !mdrRequired.orElse(Boolean.FALSE)) {
                findings.add(RowFinding.warning(
                        "MDR_REVIEW_RECOMMENDED", "idea_mdr_required",
                        "removal_days of 10.00 or more may require IDEA manifestation determination review"));
            }

            return findings;
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> out = new TreeMap<>();
            putNonEmpty(out, "incident_number", HistoricalRowSpec.field(row, "incident_number"));
            putNonEmpty(out, "student_sis_id", HistoricalRowSpec.field(row, "student_sis_id"));
            putNonEmpty(out, "school_code", HistoricalRowSpec.field(row, "school_code"));
            putNonEmpty(out, "school_year", canonicalSchoolYear(HistoricalRowSpec.field(row, "school_year")));
            putCanonicalDate(out, "occurred_on", HistoricalRowSpec.field(row, "occurred_on"));
            putNonEmpty(out, "occurred_time", HistoricalRowSpec.field(row, "occurred_time"));
            putLower(out, "location_code", HistoricalRowSpec.field(row, "location_code"));
            putLower(out, "behavior_code", HistoricalRowSpec.field(row, "behavior_code"));
            putLower(out, "severity", HistoricalRowSpec.field(row, "severity"));
            putCanonicalBoolean(out, "seclusion_used", HistoricalRowSpec.field(row, "seclusion_used"));
            putCanonicalBoolean(out, "restraint_used", HistoricalRowSpec.field(row, "restraint_used"));
            putLower(out, "status", HistoricalRowSpec.field(row, "status"));
            putNonEmpty(out, "summary", HistoricalRowSpec.field(row, "summary"));
            putLower(out, "participant_role", HistoricalRowSpec.field(row, "participant_role"));
            putCanonicalBoolean(out, "parent_notified", HistoricalRowSpec.field(row, "parent_notified"));
            putLower(out, "parent_notification_method", HistoricalRowSpec.field(row, "parent_notification_method"));
            putNonEmpty(out, "participant_notes", HistoricalRowSpec.field(row, "participant_notes"));
            putLower(out, "action_type", HistoricalRowSpec.field(row, "action_type"));
            putCanonicalDecimalScale2(out, "removal_days", HistoricalRowSpec.field(row, "removal_days"));
            putCanonicalDate(out, "action_starts_on", HistoricalRowSpec.field(row, "action_starts_on"));
            putCanonicalDate(out, "action_ends_on", HistoricalRowSpec.field(row, "action_ends_on"));
            putNonEmpty(out, "restorative_plan", HistoricalRowSpec.field(row, "restorative_plan"));
            putCanonicalBoolean(out, "idea_mdr_required", HistoricalRowSpec.field(row, "idea_mdr_required"));
            putCanonicalDate(out, "idea_mdr_completed_on", HistoricalRowSpec.field(row, "idea_mdr_completed_on"));
            putLower(out, "action_status", HistoricalRowSpec.field(row, "action_status"));
            return Map.copyOf(out);
        }
    }

    // ---- 2. Health Immunization & Waiver Specification (V017 / V070) -----------------------------------

    private static final class HealthImmunizationSpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED_HEADERS = List.of(
                "record_type",
                "student_sis_id");

        private static final List<String> OPTIONAL_HEADERS = List.of(
                "cvx_code",
                "vaccine_group",
                "administered_on",
                "dose_number",
                "disease_history_verified",
                "source",
                "provider_name",
                "lot_number",
                "notes",
                "school_year",
                "waiver_type",
                "exempted_vaccine_groups",
                "lhd_certified",
                "lhd_jurisdiction_code",
                "lhd_certified_on",
                "lhd_certificate_number",
                "physician_name",
                "physician_license",
                "is_permanent",
                "effective_on",
                "expires_on",
                "cohort_milestone");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.HEALTH_IMMUNIZATION;
        }

        @Override
        public List<String> requiredHeaders() {
            return REQUIRED_HEADERS;
        }

        @Override
        public List<String> optionalHeaders() {
            return OPTIONAL_HEADERS;
        }

        @Override
        public Set<String> bannedColumns() {
            return HEALTH_BANNED_CLINICAL_COLUMNS;
        }

        @Override
        public String naturalKey(Map<String, String> row) {
            String recordType = HistoricalRowSpec.field(row, "record_type").toLowerCase(Locale.ROOT);
            String studentSisId = HistoricalRowSpec.field(row, "student_sis_id");
            if (studentSisId.isEmpty()) {
                return "";
            }
            if ("dose".equals(recordType)) {
                String cvxCode = HistoricalRowSpec.field(row, "cvx_code");
                String adminDate = HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "administered_on"))
                        .map(LocalDate::toString)
                        .orElse("");
                return HistoricalRowSpec.joinKeyParts("dose", studentSisId, cvxCode, adminDate);
            }
            if ("waiver".equals(recordType)) {
                String schoolYear = canonicalSchoolYear(HistoricalRowSpec.field(row, "school_year"));
                String waiverType = HistoricalRowSpec.field(row, "waiver_type");
                return HistoricalRowSpec.joinKeyParts("waiver", studentSisId, schoolYear, waiverType);
            }
            return "";
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            if (HistoricalRowSpec.field(row, "student_sis_id").isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "student_sis_id", "student_sis_id is required"));
            }

            String recordType = HistoricalRowSpec.field(row, "record_type").toLowerCase(Locale.ROOT);
            if (recordType.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "record_type", "record_type is required"));
                return findings;
            }
            if (!IMMUNIZATION_RECORD_TYPES.contains(recordType)) {
                findings.add(RowFinding.error(
                        "INVALID_RECORD_TYPE", "record_type", "record_type must be 'dose' or 'waiver'"));
                return findings;
            }

            if ("dose".equals(recordType)) {
                validateDoseRow(findings, row);
            } else {
                validateWaiverRow(findings, row);
            }

            return findings;
        }

        private static void validateDoseRow(List<RowFinding> findings, Map<String, String> row) {
            String cvxCode = HistoricalRowSpec.field(row, "cvx_code");
            if (cvxCode.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "cvx_code", "cvx_code is required for dose rows"));
            } else if (cvxCode.length() > 16) {
                findings.add(RowFinding.error("VALUE_TOO_LONG", "cvx_code", "cvx_code exceeds 16 characters"));
            }

            String vaccineGroup = HistoricalRowSpec.field(row, "vaccine_group").toUpperCase(Locale.ROOT);
            if (vaccineGroup.isEmpty()) {
                findings.add(RowFinding.error(
                        "MISSING_VALUE", "vaccine_group", "vaccine_group is required for dose rows"));
            } else if (!VACCINE_GROUPS.contains(vaccineGroup)) {
                findings.add(RowFinding.error(
                        "INVALID_VACCINE_GROUP", "vaccine_group", "vaccine_group is not an allowed vaccine group"));
            }

            if (HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "administered_on")).isEmpty()) {
                findings.add(RowFinding.error(
                        "INVALID_DATE", "administered_on", "administered_on must be a valid date for dose rows"));
            }

            String doseNumRaw = HistoricalRowSpec.field(row, "dose_number");
            if (!doseNumRaw.isEmpty()) {
                Optional<Integer> doseNum = HistoricalRowSpec.parseInt(doseNumRaw);
                if (doseNum.isEmpty() || doseNum.get() < 1 || doseNum.get() > 10) {
                    findings.add(RowFinding.error(
                            "OUT_OF_RANGE", "dose_number", "dose_number must be an integer between 1 and 10"));
                }
            }

            validateOptionalBoolean(findings, row, "disease_history_verified");
            validateOptionalEnum(findings, row, "source", IMMUNIZATION_SOURCES, "INVALID_SOURCE");
            validateMaxLength(findings, row, "provider_name", 200);
            validateMaxLength(findings, row, "lot_number", 64);
            validateMaxLength(findings, row, "notes", 500);
        }

        private static void validateWaiverRow(List<RowFinding> findings, Map<String, String> row) {
            String schoolYear = HistoricalRowSpec.field(row, "school_year");
            if (schoolYear.isEmpty()) {
                findings.add(RowFinding.error(
                        "MISSING_VALUE", "school_year", "school_year is required for waiver rows"));
            } else if (!HistoricalRowSpec.isValidSchoolYear(schoolYear)) {
                findings.add(RowFinding.error(
                        "INVALID_SCHOOL_YEAR", "school_year", "school_year must be a valid YYYY-YYYY or YYYY-YY range"));
            }

            validateRequiredEnum(findings, row, "waiver_type", WAIVER_TYPES, "INVALID_WAIVER_TYPE");

            String rawGroups = HistoricalRowSpec.field(row, "exempted_vaccine_groups");
            if (rawGroups.isEmpty()) {
                findings.add(RowFinding.error(
                        "MISSING_VALUE", "exempted_vaccine_groups",
                        "exempted_vaccine_groups is required for waiver rows"));
            } else {
                Optional<List<String>> parsedGroups = parseStringList(rawGroups, true);
                if (parsedGroups.isEmpty() || parsedGroups.get().isEmpty()) {
                    findings.add(RowFinding.error(
                            "INVALID_VACCINE_GROUPS_JSON", "exempted_vaccine_groups",
                            "exempted_vaccine_groups must contain one or more vaccine groups"));
                } else {
                    for (String group : parsedGroups.get()) {
                        if (!VACCINE_GROUPS.contains(group)) {
                            findings.add(RowFinding.error(
                                    "INVALID_VACCINE_GROUP", "exempted_vaccine_groups",
                                    "exempted_vaccine_groups contains an unrecognized vaccine group"));
                            break;
                        }
                    }
                }
            }

            Optional<Boolean> lhdCertified = validateOptionalBoolean(findings, row, "lhd_certified");
            String jurisdiction = HistoricalRowSpec.field(row, "lhd_jurisdiction_code");
            validateMaxLength(findings, row, "lhd_jurisdiction_code", 32);
            Optional<LocalDate> certifiedOn = validateOptionalDate(findings, row, "lhd_certified_on");
            validateMaxLength(findings, row, "lhd_certificate_number", 80);

            if (lhdCertified.orElse(Boolean.FALSE)) {
                if (jurisdiction.isEmpty()) {
                    findings.add(RowFinding.error(
                            "MISSING_LHD_JURISDICTION", "lhd_jurisdiction_code",
                            "lhd_jurisdiction_code is required when lhd_certified is true"));
                }
                if (certifiedOn.isEmpty()) {
                    findings.add(RowFinding.error(
                            "MISSING_LHD_CERTIFIED_ON", "lhd_certified_on",
                            "lhd_certified_on is required when lhd_certified is true"));
                }
            }

            validateMaxLength(findings, row, "physician_name", 200);
            validateMaxLength(findings, row, "physician_license", 64);
            validateOptionalBoolean(findings, row, "is_permanent");

            Optional<LocalDate> effectiveOn = HistoricalRowSpec.parseDate(
                    HistoricalRowSpec.field(row, "effective_on"));
            if (effectiveOn.isEmpty()) {
                findings.add(RowFinding.error(
                        "INVALID_DATE", "effective_on", "effective_on must be a valid date for waiver rows"));
            }
            Optional<LocalDate> expiresOn = validateOptionalDate(findings, row, "expires_on");
            if (effectiveOn.isPresent() && expiresOn.isPresent() && expiresOn.get().isBefore(effectiveOn.get())) {
                findings.add(RowFinding.error(
                        "INVALID_DATE_RANGE", "expires_on", "expires_on must be on or after effective_on"));
            }

            validateOptionalEnum(findings, row, "cohort_milestone", COHORT_MILESTONES, "INVALID_COHORT_MILESTONE");
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> out = new TreeMap<>();
            String recordType = HistoricalRowSpec.field(row, "record_type").toLowerCase(Locale.ROOT);
            putNonEmpty(out, "record_type", recordType);
            putNonEmpty(out, "student_sis_id", HistoricalRowSpec.field(row, "student_sis_id"));

            if ("dose".equals(recordType)) {
                putNonEmpty(out, "cvx_code", HistoricalRowSpec.field(row, "cvx_code").toUpperCase(Locale.ROOT));
                putUpper(out, "vaccine_group", HistoricalRowSpec.field(row, "vaccine_group"));
                putCanonicalDate(out, "administered_on", HistoricalRowSpec.field(row, "administered_on"));
                putCanonicalInt(out, "dose_number", HistoricalRowSpec.field(row, "dose_number"));
                putCanonicalBoolean(
                        out, "disease_history_verified", HistoricalRowSpec.field(row, "disease_history_verified"));
                String source = HistoricalRowSpec.field(row, "source").toLowerCase(Locale.ROOT);
                putNonEmpty(out, "source", source.isEmpty() ? "transfer_record" : source);
                putNonEmpty(out, "provider_name", HistoricalRowSpec.field(row, "provider_name"));
                putNonEmpty(out, "lot_number", HistoricalRowSpec.field(row, "lot_number"));
                putNonEmpty(out, "notes", HistoricalRowSpec.field(row, "notes"));
            } else if ("waiver".equals(recordType)) {
                putNonEmpty(out, "school_year", canonicalSchoolYear(HistoricalRowSpec.field(row, "school_year")));
                putLower(out, "waiver_type", HistoricalRowSpec.field(row, "waiver_type"));
                Optional<List<String>> groups = parseStringList(
                        HistoricalRowSpec.field(row, "exempted_vaccine_groups"), true);
                if (groups.isPresent() && !groups.get().isEmpty()) {
                    out.put("exempted_vaccine_groups_json", toJsonArray(groups.get()));
                } else {
                    putNonEmpty(out, "exempted_vaccine_groups", HistoricalRowSpec.field(row, "exempted_vaccine_groups"));
                }
                putCanonicalBoolean(out, "lhd_certified", HistoricalRowSpec.field(row, "lhd_certified"));
                putNonEmpty(out, "lhd_jurisdiction_code", HistoricalRowSpec.field(row, "lhd_jurisdiction_code"));
                putCanonicalDate(out, "lhd_certified_on", HistoricalRowSpec.field(row, "lhd_certified_on"));
                putNonEmpty(out, "lhd_certificate_number", HistoricalRowSpec.field(row, "lhd_certificate_number"));
                putNonEmpty(out, "physician_name", HistoricalRowSpec.field(row, "physician_name"));
                putNonEmpty(out, "physician_license", HistoricalRowSpec.field(row, "physician_license"));
                putCanonicalBoolean(out, "is_permanent", HistoricalRowSpec.field(row, "is_permanent"));
                putCanonicalDate(out, "effective_on", HistoricalRowSpec.field(row, "effective_on"));
                putCanonicalDate(out, "expires_on", HistoricalRowSpec.field(row, "expires_on"));
                String milestone = HistoricalRowSpec.field(row, "cohort_milestone").toLowerCase(Locale.ROOT);
                putNonEmpty(out, "cohort_milestone", milestone.isEmpty() ? "kindergarten" : milestone);
            }
            return Map.copyOf(out);
        }
    }

    // ---- 3. Tier-1 Life-Safety Health Alert Specification (V017 / V022 / V026) -------------------------

    private static final class HealthAlertSpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED_HEADERS = List.of(
                "student_sis_id",
                "alert_category",
                "severity",
                "chip_label",
                "action_summary");

        private static final List<String> OPTIONAL_HEADERS = List.of(
                "school_code",
                "compact_chip_label",
                "rescue_med_location",
                "applies_to_host_schools",
                "applies_to_transportation",
                "applies_to_cafeteria",
                "allergen_tags",
                "active",
                "effective_on",
                "review_due_on");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.HEALTH_ALERT;
        }

        @Override
        public List<String> requiredHeaders() {
            return REQUIRED_HEADERS;
        }

        @Override
        public List<String> optionalHeaders() {
            return OPTIONAL_HEADERS;
        }

        @Override
        public Set<String> bannedColumns() {
            return HEALTH_BANNED_CLINICAL_COLUMNS;
        }

        @Override
        public String naturalKey(Map<String, String> row) {
            return HistoricalRowSpec.joinKeyParts(
                    HistoricalRowSpec.field(row, "student_sis_id"),
                    HistoricalRowSpec.field(row, "alert_category"),
                    HistoricalRowSpec.field(row, "chip_label"));
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            if (HistoricalRowSpec.field(row, "student_sis_id").isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "student_sis_id", "student_sis_id is required"));
            }

            validateRequiredEnum(findings, row, "alert_category", HEALTH_ALERT_CATEGORIES, "INVALID_ALERT_CATEGORY");
            validateRequiredEnum(findings, row, "severity", HEALTH_ALERT_SEVERITIES, "INVALID_SEVERITY");

            String chipLabel = HistoricalRowSpec.field(row, "chip_label");
            if (chipLabel.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "chip_label", "chip_label is required"));
            } else if (chipLabel.length() > 60) {
                findings.add(RowFinding.error("VALUE_TOO_LONG", "chip_label", "chip_label exceeds 60 characters"));
            }

            validateMaxLength(findings, row, "compact_chip_label", 24);

            String actionSummary = HistoricalRowSpec.field(row, "action_summary");
            if (actionSummary.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "action_summary", "action_summary is required"));
            } else if (actionSummary.length() > 1000) {
                findings.add(RowFinding.error(
                        "VALUE_TOO_LONG", "action_summary", "action_summary exceeds 1000 characters"));
            }

            validateMaxLength(findings, row, "rescue_med_location", 200);
            validateOptionalBoolean(findings, row, "applies_to_host_schools");
            validateOptionalBoolean(findings, row, "applies_to_transportation");
            validateOptionalBoolean(findings, row, "applies_to_cafeteria");
            validateOptionalBoolean(findings, row, "active");

            String rawAllergens = HistoricalRowSpec.field(row, "allergen_tags");
            if (!rawAllergens.isEmpty()) {
                Optional<List<String>> parsedTags = parseStringList(rawAllergens, false);
                if (parsedTags.isEmpty() || parsedTags.get().isEmpty()) {
                    findings.add(RowFinding.error(
                            "INVALID_ALLERGEN_TAGS", "allergen_tags",
                            "allergen_tags must be a JSON array or delimited list of tags"));
                } else if (toJsonArray(parsedTags.get()).length() > 400) {
                    findings.add(RowFinding.error(
                            "VALUE_TOO_LONG", "allergen_tags",
                            "Serialized allergen_tags JSON exceeds 400 characters"));
                }
            }

            Optional<LocalDate> effectiveOn = validateOptionalDate(findings, row, "effective_on");
            Optional<LocalDate> reviewDueOn = validateOptionalDate(findings, row, "review_due_on");
            if (effectiveOn.isPresent() && reviewDueOn.isPresent() && reviewDueOn.get().isBefore(effectiveOn.get())) {
                findings.add(RowFinding.error(
                        "INVALID_DATE_RANGE", "review_due_on", "review_due_on must be on or after effective_on"));
            }

            return findings;
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> out = new TreeMap<>();
            putNonEmpty(out, "student_sis_id", HistoricalRowSpec.field(row, "student_sis_id"));
            putNonEmpty(out, "school_code", HistoricalRowSpec.field(row, "school_code"));
            putLower(out, "alert_category", HistoricalRowSpec.field(row, "alert_category"));
            putLower(out, "severity", HistoricalRowSpec.field(row, "severity"));
            String chipLabel = HistoricalRowSpec.field(row, "chip_label");
            putNonEmpty(out, "chip_label", chipLabel);
            String compact = HistoricalRowSpec.field(row, "compact_chip_label");
            if (compact.isEmpty() && !chipLabel.isEmpty()) {
                compact = chipLabel.length() <= 24 ? chipLabel : chipLabel.substring(0, 24);
            }
            putNonEmpty(out, "compact_chip_label", compact);
            putNonEmpty(out, "action_summary", HistoricalRowSpec.field(row, "action_summary"));
            putNonEmpty(out, "rescue_med_location", HistoricalRowSpec.field(row, "rescue_med_location"));
            putCanonicalBoolean(
                    out, "applies_to_host_schools", HistoricalRowSpec.field(row, "applies_to_host_schools"));
            putCanonicalBoolean(
                    out, "applies_to_transportation", HistoricalRowSpec.field(row, "applies_to_transportation"));
            putCanonicalBoolean(out, "applies_to_cafeteria", HistoricalRowSpec.field(row, "applies_to_cafeteria"));
            Optional<List<String>> tags = parseStringList(HistoricalRowSpec.field(row, "allergen_tags"), false);
            if (tags.isPresent() && !tags.get().isEmpty()) {
                out.put("allergen_tags_json", toJsonArray(tags.get()));
            }
            putCanonicalBoolean(out, "active", HistoricalRowSpec.field(row, "active"));
            putCanonicalDate(out, "effective_on", HistoricalRowSpec.field(row, "effective_on"));
            putCanonicalDate(out, "review_due_on", HistoricalRowSpec.field(row, "review_due_on"));
            return Map.copyOf(out);
        }
    }

    // ---- 4. Longitudinal Assessment Specification (V058 / V069 / V073) ---------------------------------

    private static final class AssessmentSpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED_HEADERS = List.of(
                "student_sis_id",
                "assessment_family",
                "subject_area",
                "administration_window",
                "administered_on",
                "grade_tested",
                "proficiency_level");

        private static final List<String> OPTIONAL_HEADERS = List.of(
                "school_code",
                "school_year",
                "scale_score",
                "percentile",
                "growth_percentile",
                "lexile_score",
                "rbg3_flagged",
                "is_mde_approved_dyslexia_screener",
                "dyslexia_risk_flagged",
                "notes");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.ASSESSMENT;
        }

        @Override
        public List<String> requiredHeaders() {
            return REQUIRED_HEADERS;
        }

        @Override
        public List<String> optionalHeaders() {
            return OPTIONAL_HEADERS;
        }

        @Override
        public String naturalKey(Map<String, String> row) {
            String administeredOnIso = HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "administered_on"))
                    .map(LocalDate::toString)
                    .orElse("");
            return HistoricalRowSpec.joinKeyParts(
                    HistoricalRowSpec.field(row, "student_sis_id"),
                    HistoricalRowSpec.field(row, "assessment_family"),
                    HistoricalRowSpec.field(row, "subject_area"),
                    HistoricalRowSpec.field(row, "administration_window"),
                    administeredOnIso);
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            if (HistoricalRowSpec.field(row, "student_sis_id").isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "student_sis_id", "student_sis_id is required"));
            }

            validateRequiredEnum(findings, row, "assessment_family", ASSESSMENT_FAMILIES, "INVALID_ASSESSMENT_FAMILY");

            String subjectArea = HistoricalRowSpec.field(row, "subject_area");
            if (subjectArea.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "subject_area", "subject_area is required"));
            } else if (subjectArea.length() > 64) {
                findings.add(RowFinding.error("VALUE_TOO_LONG", "subject_area", "subject_area exceeds 64 characters"));
            }

            validateRequiredEnum(
                    findings, row, "administration_window", ADMINISTRATION_TERMS, "INVALID_ADMINISTRATION_WINDOW");

            if (HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "administered_on")).isEmpty()) {
                findings.add(RowFinding.error(
                        "INVALID_DATE", "administered_on", "administered_on must be a valid date"));
            }

            String gradeTested = HistoricalRowSpec.field(row, "grade_tested");
            if (gradeTested.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "grade_tested", "grade_tested is required"));
            } else if (gradeTested.length() > 10) {
                findings.add(RowFinding.error("VALUE_TOO_LONG", "grade_tested", "grade_tested exceeds 10 characters"));
            }

            validateRequiredEnum(findings, row, "proficiency_level", PROFICIENCY_LEVELS, "INVALID_PROFICIENCY_LEVEL");

            String schoolYear = HistoricalRowSpec.field(row, "school_year");
            if (!schoolYear.isEmpty() && !HistoricalRowSpec.isValidSchoolYear(schoolYear)) {
                findings.add(RowFinding.error(
                        "INVALID_SCHOOL_YEAR", "school_year", "school_year must be a valid YYYY-YYYY or YYYY-YY range"));
            }

            String scaleScoreRaw = HistoricalRowSpec.field(row, "scale_score");
            if (!scaleScoreRaw.isEmpty()) {
                Optional<BigDecimal> parsed = HistoricalRowSpec.parseDecimal(scaleScoreRaw);
                if (parsed.isEmpty()) {
                    findings.add(RowFinding.error(
                            "INVALID_DECIMAL", "scale_score", "scale_score must be a valid decimal"));
                } else {
                    BigDecimal score = parsed.get();
                    if (score.scale() > 2) {
                        findings.add(RowFinding.error(
                                "INVALID_DECIMAL_SCALE", "scale_score",
                                "scale_score supports at most 2 decimal places"));
                    } else if (score.compareTo(MIN_SCALE_SCORE) < 0 || score.compareTo(MAX_SCALE_SCORE) > 0) {
                        findings.add(RowFinding.error(
                                "OUT_OF_RANGE", "scale_score",
                                "scale_score exceeds DECIMAL(9,2) bounds"));
                    }
                }
            }

            validateOptionalPercentile(findings, row, "percentile");
            validateOptionalPercentile(findings, row, "growth_percentile");

            String lexileRaw = HistoricalRowSpec.field(row, "lexile_score");
            if (!lexileRaw.isEmpty()) {
                Optional<Integer> lexile = HistoricalRowSpec.parseInt(lexileRaw);
                if (lexile.isEmpty() || lexile.get() < MIN_LEXILE || lexile.get() > MAX_LEXILE) {
                    findings.add(RowFinding.error(
                            "OUT_OF_RANGE", "lexile_score",
                            "lexile_score must be an integer between -500 and 3000"));
                }
            }

            validateOptionalBoolean(findings, row, "rbg3_flagged");
            validateOptionalBoolean(findings, row, "is_mde_approved_dyslexia_screener");
            validateOptionalBoolean(findings, row, "dyslexia_risk_flagged");
            validateMaxLength(findings, row, "notes", 500);

            return findings;
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> out = new TreeMap<>();
            putNonEmpty(out, "student_sis_id", HistoricalRowSpec.field(row, "student_sis_id"));
            putNonEmpty(out, "school_code", HistoricalRowSpec.field(row, "school_code"));
            putNonEmpty(out, "school_year", canonicalSchoolYear(HistoricalRowSpec.field(row, "school_year")));
            putLower(out, "assessment_family", HistoricalRowSpec.field(row, "assessment_family"));
            putNonEmpty(out, "subject_area", HistoricalRowSpec.field(row, "subject_area"));
            putLower(out, "administration_window", HistoricalRowSpec.field(row, "administration_window"));
            putCanonicalDate(out, "administered_on", HistoricalRowSpec.field(row, "administered_on"));
            putNonEmpty(out, "grade_tested", HistoricalRowSpec.field(row, "grade_tested").toUpperCase(Locale.ROOT));
            putCanonicalDecimalScale2(out, "scale_score", HistoricalRowSpec.field(row, "scale_score"));
            putCanonicalInt(out, "percentile", HistoricalRowSpec.field(row, "percentile"));
            putLower(out, "proficiency_level", HistoricalRowSpec.field(row, "proficiency_level"));
            putCanonicalInt(out, "growth_percentile", HistoricalRowSpec.field(row, "growth_percentile"));
            putCanonicalInt(out, "lexile_score", HistoricalRowSpec.field(row, "lexile_score"));
            putCanonicalBoolean(out, "rbg3_flagged", HistoricalRowSpec.field(row, "rbg3_flagged"));
            putCanonicalBoolean(
                    out, "is_mde_approved_dyslexia_screener",
                    HistoricalRowSpec.field(row, "is_mde_approved_dyslexia_screener"));
            putCanonicalBoolean(out, "dyslexia_risk_flagged", HistoricalRowSpec.field(row, "dyslexia_risk_flagged"));
            putNonEmpty(out, "notes", HistoricalRowSpec.field(row, "notes"));
            return Map.copyOf(out);
        }
    }

    // ---- Shared Pure-JVM Validation & Canonicalization Helpers -----------------------------------------

    private static void validateRequiredEnum(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field,
            Set<String> allowed,
            String invalidCode) {
        String value = HistoricalRowSpec.field(row, field).toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error("MISSING_VALUE", field, field + " is required"));
        } else if (!allowed.contains(value)) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    invalidCode, field, field + " is not an allowed value"));
        }
    }

    private static void validateOptionalEnum(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field,
            Set<String> allowed,
            String invalidCode) {
        String value = HistoricalRowSpec.field(row, field).toLowerCase(Locale.ROOT);
        if (!value.isEmpty() && !allowed.contains(value)) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    invalidCode, field, field + " is not an allowed value"));
        }
    }

    private static Optional<Boolean> validateOptionalBoolean(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field) {
        String raw = HistoricalRowSpec.field(row, field);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        Optional<Boolean> parsed = HistoricalRowSpec.parseBoolean(raw);
        if (parsed.isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    "INVALID_BOOLEAN", field, field + " must be true/false or 1/0"));
        }
        return parsed;
    }

    private static Optional<LocalDate> validateOptionalDate(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field) {
        String raw = HistoricalRowSpec.field(row, field);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        Optional<LocalDate> parsed = HistoricalRowSpec.parseDate(raw);
        if (parsed.isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    "INVALID_DATE", field, field + " must be a valid date"));
        }
        return parsed;
    }

    private static void validateOptionalPercentile(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field) {
        String raw = HistoricalRowSpec.field(row, field);
        if (raw.isEmpty()) {
            return;
        }
        Optional<Integer> parsed = HistoricalRowSpec.parseInt(raw);
        if (parsed.isEmpty() || parsed.get() < MIN_PERCENTILE || parsed.get() > MAX_PERCENTILE) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    "OUT_OF_RANGE", field, field + " must be an integer between 1 and 99"));
        }
    }

    private static void validateMaxLength(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field,
            int maxLength) {
        String value = HistoricalRowSpec.field(row, field);
        if (value.length() > maxLength) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    "VALUE_TOO_LONG", field, field + " exceeds " + maxLength + " characters"));
        }
    }

    /**
     * Parses either a JSON array of strings (e.g. {@code ["MMR","VARICELLA"]}) or a semicolon/pipe/comma-delimited
     * list into sorted, deduplicated tokens without using external JSON libraries.
     */
    static Optional<List<String>> parseStringList(String raw, boolean upperCase) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.strip();
        TreeSet<String> tokens = new TreeSet<>();
        if (trimmed.startsWith("[")) {
            if (!trimmed.endsWith("]")) {
                return Optional.empty();
            }
            String inner = trimmed.substring(1, trimmed.length() - 1).strip();
            if (inner.isEmpty()) {
                return Optional.empty();
            }
            int pos = 0;
            while (pos < inner.length()) {
                while (pos < inner.length() && Character.isWhitespace(inner.charAt(pos))) {
                    pos++;
                }
                if (pos >= inner.length() || inner.charAt(pos) != '"') {
                    return Optional.empty();
                }
                pos++;
                StringBuilder token = new StringBuilder();
                boolean closed = false;
                while (pos < inner.length()) {
                    char c = inner.charAt(pos++);
                    if (c == '\\') {
                        if (pos >= inner.length()) {
                            return Optional.empty();
                        }
                        char escaped = inner.charAt(pos++);
                        switch (escaped) {
                            case '"', '\\', '/' -> token.append(escaped);
                            case 't' -> token.append('\t');
                            default -> {
                                return Optional.empty();
                            }
                        }
                    } else if (c == '"') {
                        closed = true;
                        break;
                    } else {
                        token.append(c);
                    }
                }
                if (!closed) {
                    return Optional.empty();
                }
                String value = token.toString().strip();
                if (value.isEmpty()) {
                    return Optional.empty();
                }
                tokens.add(upperCase ? value.toUpperCase(Locale.ROOT) : value.toLowerCase(Locale.ROOT));
                while (pos < inner.length() && Character.isWhitespace(inner.charAt(pos))) {
                    pos++;
                }
                if (pos < inner.length()) {
                    if (inner.charAt(pos) != ',') {
                        return Optional.empty();
                    }
                    pos++;
                }
            }
            return Optional.of(List.copyOf(tokens));
        }

        String[] parts = trimmed.split("[;|,]");
        for (String part : parts) {
            String value = part.strip();
            if (!value.isEmpty()) {
                tokens.add(upperCase ? value.toUpperCase(Locale.ROOT) : value.toLowerCase(Locale.ROOT));
            }
        }
        return tokens.isEmpty() ? Optional.empty() : Optional.of(List.copyOf(tokens));
    }

    /** Formats a non-empty list of strings as a deterministic RFC-8259 JSON array. */
    static String toJsonArray(List<String> values) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(HistoricalCsvValidator.escapeJson(values.get(i))).append('"');
        }
        sb.append(']');
        return sb.toString();
    }

    /** Normalizes {@code YYYY-YY} (e.g. {@code 2024-25}) to {@code YYYY-YYYY} ({@code 2024-2025}). */
    static String canonicalSchoolYear(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.strip();
        if (HistoricalRowSpec.SCHOOL_YEAR_SHORT.matcher(trimmed).matches()
                && HistoricalRowSpec.isValidSchoolYear(trimmed)) {
            int start = Integer.parseInt(trimmed.substring(0, 4));
            return start + "-" + (start + 1);
        }
        return trimmed;
    }

    private static void putNonEmpty(Map<String, String> out, String key, String value) {
        if (value != null && !value.isEmpty()) {
            out.put(key, value);
        }
    }

    private static void putLower(Map<String, String> out, String key, String value) {
        if (value != null && !value.isEmpty()) {
            out.put(key, value.toLowerCase(Locale.ROOT));
        }
    }

    private static void putUpper(Map<String, String> out, String key, String value) {
        if (value != null && !value.isEmpty()) {
            out.put(key, value.toUpperCase(Locale.ROOT));
        }
    }

    private static void putCanonicalDate(Map<String, String> out, String key, String raw) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        Optional<LocalDate> parsed = HistoricalRowSpec.parseDate(raw);
        out.put(key, parsed.map(LocalDate::toString).orElse(raw));
    }

    private static void putCanonicalBoolean(Map<String, String> out, String key, String raw) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        Optional<Boolean> parsed = HistoricalRowSpec.parseBoolean(raw);
        out.put(key, parsed.map(Object::toString).orElse(raw));
    }

    private static void putCanonicalInt(Map<String, String> out, String key, String raw) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        Optional<Integer> parsed = HistoricalRowSpec.parseInt(raw);
        out.put(key, parsed.map(Object::toString).orElse(raw));
    }

    private static void putCanonicalDecimalScale2(Map<String, String> out, String key, String raw) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        Optional<BigDecimal> parsed = HistoricalRowSpec.parseDecimal(raw);
        if (parsed.isPresent() && parsed.get().scale() <= 2) {
            out.put(key, parsed.get().setScale(2, RoundingMode.UNNECESSARY).toPlainString());
        } else {
            out.put(key, raw);
        }
    }

    /** Convenience map builder for callers inspecting canonical domains supported by this bundle. */
    public static Map<HistoricalDomain, HistoricalRowSpec> specsByDomain() {
        Map<HistoricalDomain, HistoricalRowSpec> map = new LinkedHashMap<>();
        for (HistoricalRowSpec spec : allSpecs()) {
            map.put(spec.domain(), spec);
        }
        return Map.copyOf(map);
    }
}
