package org.hydrogen.migrate.historical;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Pure-JVM CSV specifications for historical Special Education ({@code V012}/{@code V038}/{@code V068})
 * migration domains:
 * <ul>
 *   <li>{@link HistoricalDomain#SPED_PLAN} ({@code dbo.support_plans} + optional {@code dbo.plan_accommodations});</li>
 *   <li>{@link HistoricalDomain#SPED_SERVICE_MINUTES} ({@code dbo.plan_service_minutes}).</li>
 * </ul>
 *
 * <p>Hard-refuses all Tier-3 clinical-note and psychological-evaluation columns to guarantee zero writes to
 * {@code dbo.plan_clinical_notes}. All numeric validation uses {@link BigDecimal} exclusively, and all
 * validation findings are strictly PII-free.
 */
public final class SpedHistoricalSpec {

    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final BigDecimal MAX_SERVICE_MINUTES = new BigDecimal("9999.99");

    private static final Set<String> PLAN_STATUSES = Set.of(
            "draft", "active", "expired", "exited", "transferred_in");

    private static final Set<String> STATE_ASSESSMENT_PATHWAYS = Set.of(
            "standard_without_accomm",
            "standard_with_accomm",
            "mi_access_functional",
            "mi_access_supported",
            "mi_access_participation",
            "exempt_not_tested_grade");

    private static final Set<String> PARENT_CONSENT_STATUSES = Set.of(
            "not_requested", "pending", "consented", "partial_consent", "declined", "waived_annual");

    private static final Set<String> ACCOMMODATION_CATEGORIES = Set.of(
            "instructional", "testing", "behavioral", "assistive_tech", "environmental");

    private static final Set<String> ACCOMMODATION_SCOPES = Set.of(
            "classroom", "district_assessment", "state_assessment", "all");

    private static final Set<String> FREQUENCY_UNITS = Set.of(
            "week", "month", "grading_period");

    private static final Set<String> SERVICE_CATEGORIES = Set.of(
            "special_ed_instruction",
            "related_service",
            "supplementary_aid",
            "program_modification",
            "esy_service",
            "nursing_service");

    private static final Set<String> PROVIDER_DISCIPLINES = Set.of(
            "slp", "ot", "pt", "ssw", "psych", "resource", "nursing",
            "audiology", "vision", "orientation_mobility", "at_specialist", "other");

    /**
     * Expanded Tier-3 clinical-note refusal set protecting {@code dbo.plan_clinical_notes} and sealed
     * clinical evaluation content from ever entering historical CSV imports.
     */
    static final Set<String> SPED_BANNED_COLUMNS;

    static {
        Set<String> banned = new HashSet<>(HistoricalRowSpec.DEFAULT_BANNED_CLINICAL_COLUMNS);
        banned.addAll(Set.of(
                "psych_eval",
                "psych_eval_report",
                "meeting_notes",
                "behavior_plan_notes",
                "met_report",
                "fba_clinical",
                "related_eval",
                "body_ciphertext",
                "clinical_summary",
                "evaluation_notes",
                "psychological_notes",
                "report_ciphertext"));
        SPED_BANNED_COLUMNS = Collections.unmodifiableSet(banned);
    }

    private static final HistoricalRowSpec SPED_PLAN_SPEC = new SpedPlanSpec();
    private static final HistoricalRowSpec SPED_SERVICE_MINUTES_SPEC = new SpedServiceMinutesSpec();

    private SpedHistoricalSpec() {}

    /** Specification for {@link HistoricalDomain#SPED_PLAN}. */
    public static HistoricalRowSpec spedPlanSpec() {
        return SPED_PLAN_SPEC;
    }

    /** Specification for {@link HistoricalDomain#SPED_SERVICE_MINUTES}. */
    public static HistoricalRowSpec spedServiceMinutesSpec() {
        return SPED_SERVICE_MINUTES_SPEC;
    }

    /** Returns all SPED historical migration row specifications in deterministic order. */
    public static List<HistoricalRowSpec> allSpecs() {
        return List.of(SPED_PLAN_SPEC, SPED_SERVICE_MINUTES_SPEC);
    }

    /** Normalizes accepted IEP/504 plan type tokens to canonical DB values ({@code iep} or {@code plan_504}). */
    static String normalizePlanType(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return switch (raw.strip().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_')) {
            case "iep" -> "iep";
            case "plan_504", "504", "section_504" -> "plan_504";
            default -> "";
        };
    }

    private static void validateOptionalDate(
            Map<String, String> row,
            String field,
            List<HistoricalRowSpec.RowFinding> findings) {
        String raw = HistoricalRowSpec.field(row, field);
        if (!raw.isEmpty() && HistoricalRowSpec.parseDate(raw).isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    "INVALID_DATE", field, field + " must be a valid calendar date"));
        }
    }

    private static void validateOptionalMaxLen(
            Map<String, String> row,
            String field,
            int maxLen,
            List<HistoricalRowSpec.RowFinding> findings) {
        String raw = HistoricalRowSpec.field(row, field);
        if (raw.length() > maxLen) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    "VALUE_TOO_LONG", field, field + " exceeds maximum length of " + maxLen + " characters"));
        }
    }

    private static void validateOptionalBoolean(
            Map<String, String> row,
            String field,
            List<HistoricalRowSpec.RowFinding> findings) {
        String raw = HistoricalRowSpec.field(row, field);
        if (!raw.isEmpty() && HistoricalRowSpec.parseBoolean(raw).isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    "INVALID_BOOLEAN", field, field + " must be a boolean value (true/false/1/0/yes/no)"));
        }
    }

    private static void validateOptionalEnum(
            Map<String, String> row,
            String field,
            Set<String> allowed,
            String code,
            List<HistoricalRowSpec.RowFinding> findings) {
        String raw = HistoricalRowSpec.field(row, field);
        if (!raw.isEmpty() && !allowed.contains(raw.toLowerCase(Locale.ROOT))) {
            findings.add(HistoricalRowSpec.RowFinding.error(
                    code, field, field + " is not an allowed vocabulary value"));
        }
    }

    private static void putCanonicalDate(Map<String, String> source, Map<String, String> target, String field) {
        String raw = HistoricalRowSpec.field(source, field);
        if (!raw.isEmpty()) {
            HistoricalRowSpec.parseDate(raw).ifPresent(d -> target.put(field, d.toString()));
        }
    }

    private static void putCanonicalLower(Map<String, String> source, Map<String, String> target, String field) {
        String raw = HistoricalRowSpec.field(source, field);
        if (!raw.isEmpty()) {
            target.put(field, raw.toLowerCase(Locale.ROOT));
        }
    }

    private static void putCanonicalBoolean(Map<String, String> source, Map<String, String> target, String field) {
        String raw = HistoricalRowSpec.field(source, field);
        if (!raw.isEmpty()) {
            HistoricalRowSpec.parseBoolean(raw).ifPresent(b -> target.put(field, b.toString()));
        }
    }

    // ---- 1. SPED_PLAN Spec -----------------------------------------------------------------------------

    private static final class SpedPlanSpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED = List.of(
                "student_sis_id", "plan_type", "effective_on");

        private static final List<String> OPTIONAL = List.of(
                "school_code",
                "status",
                "annual_review_due_on",
                "reeval_due_on",
                "primary_disability_code",
                "lre_code",
                "lre_gen_ed_pct",
                "esy_required",
                "initial_iep_date",
                "meeting_held_on",
                "exited_on",
                "exit_reason_code",
                "primary_program_service_code",
                "state_assessment_pathway",
                "parent_consent_status",
                "fape_notice_due_on",
                "fape_notice_delivered_on",
                "fape_notice_delivery_method",
                "parent_consent_due_on",
                "implementation_due_on",
                "implementation_started_on",
                "accommodation_category",
                "accommodation_description",
                "accommodation_scope",
                "applies_to_host_schools",
                "is_modification");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.SPED_PLAN;
        }

        @Override
        public List<String> requiredHeaders() {
            return REQUIRED;
        }

        @Override
        public List<String> optionalHeaders() {
            return OPTIONAL;
        }

        @Override
        public Set<String> bannedColumns() {
            return SPED_BANNED_COLUMNS;
        }

        @Override
        public String naturalKey(Map<String, String> row) {
            String sisId = HistoricalRowSpec.field(row, "student_sis_id");
            String planType = normalizePlanType(HistoricalRowSpec.field(row, "plan_type"));
            String effectiveIso = HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "effective_on"))
                    .map(LocalDate::toString)
                    .orElse("");
            return HistoricalRowSpec.joinKeyParts(sisId, planType, effectiveIso);
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            String sisId = HistoricalRowSpec.field(row, "student_sis_id");
            if (sisId.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "student_sis_id", "student_sis_id is required"));
            }

            String rawPlanType = HistoricalRowSpec.field(row, "plan_type");
            String planType = normalizePlanType(rawPlanType);
            if (rawPlanType.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "plan_type", "plan_type is required"));
            } else if (planType.isEmpty()) {
                findings.add(RowFinding.error(
                        "INVALID_PLAN_TYPE", "plan_type", "plan_type must be iep or plan_504"));
            }

            String rawEffective = HistoricalRowSpec.field(row, "effective_on");
            Optional<LocalDate> effectiveDate = HistoricalRowSpec.parseDate(rawEffective);
            if (rawEffective.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "effective_on", "effective_on is required"));
            } else if (effectiveDate.isEmpty()) {
                findings.add(RowFinding.error(
                        "INVALID_DATE", "effective_on", "effective_on must be a valid calendar date"));
            }

            String rawStatus = HistoricalRowSpec.field(row, "status");
            String effectiveStatus = rawStatus.isEmpty() ? "active" : rawStatus.toLowerCase(Locale.ROOT);
            if (!rawStatus.isEmpty() && !PLAN_STATUSES.contains(effectiveStatus)) {
                findings.add(RowFinding.error(
                        "INVALID_STATUS",
                        "status",
                        "status must be one of draft, active, expired, exited, or transferred_in"));
            }

            String rawAnnual = HistoricalRowSpec.field(row, "annual_review_due_on");
            Optional<LocalDate> annualDate = HistoricalRowSpec.parseDate(rawAnnual);
            if (!rawAnnual.isEmpty()) {
                if (annualDate.isEmpty()) {
                    findings.add(RowFinding.error(
                            "INVALID_DATE",
                            "annual_review_due_on",
                            "annual_review_due_on must be a valid calendar date"));
                } else if (effectiveDate.isPresent() && annualDate.get().isBefore(effectiveDate.get())) {
                    findings.add(RowFinding.error(
                            "INVALID_DATE_ORDER",
                            "annual_review_due_on",
                            "annual_review_due_on cannot precede effective_on"));
                }
            } else if ("active".equals(effectiveStatus)) {
                findings.add(RowFinding.warning(
                        "MISSING_ANNUAL_REVIEW_DATE",
                        "annual_review_due_on",
                        "active plan is missing annual_review_due_on and will surface as overdue"));
            }

            String rawReeval = HistoricalRowSpec.field(row, "reeval_due_on");
            Optional<LocalDate> reevalDate = HistoricalRowSpec.parseDate(rawReeval);
            if (!rawReeval.isEmpty()) {
                if (reevalDate.isEmpty()) {
                    findings.add(RowFinding.error(
                            "INVALID_DATE", "reeval_due_on", "reeval_due_on must be a valid calendar date"));
                } else if (effectiveDate.isPresent() && reevalDate.get().isBefore(effectiveDate.get())) {
                    findings.add(RowFinding.error(
                            "INVALID_DATE_ORDER",
                            "reeval_due_on",
                            "reeval_due_on cannot precede effective_on"));
                }
            }

            String rawExited = HistoricalRowSpec.field(row, "exited_on");
            Optional<LocalDate> exitedDate = HistoricalRowSpec.parseDate(rawExited);
            if (!rawExited.isEmpty()) {
                if (exitedDate.isEmpty()) {
                    findings.add(RowFinding.error(
                            "INVALID_DATE", "exited_on", "exited_on must be a valid calendar date"));
                } else if (effectiveDate.isPresent() && exitedDate.get().isBefore(effectiveDate.get())) {
                    findings.add(RowFinding.error(
                            "INVALID_DATE_ORDER", "exited_on", "exited_on cannot precede effective_on"));
                }
            }

            validateOptionalDate(row, "initial_iep_date", findings);
            validateOptionalDate(row, "meeting_held_on", findings);
            validateOptionalDate(row, "fape_notice_due_on", findings);
            validateOptionalDate(row, "fape_notice_delivered_on", findings);
            validateOptionalDate(row, "parent_consent_due_on", findings);
            validateOptionalDate(row, "implementation_due_on", findings);
            validateOptionalDate(row, "implementation_started_on", findings);

            validateOptionalMaxLen(row, "primary_disability_code", 20, findings);
            validateOptionalMaxLen(row, "lre_code", 20, findings);
            validateOptionalMaxLen(row, "exit_reason_code", 20, findings);
            validateOptionalMaxLen(row, "primary_program_service_code", 20, findings);
            validateOptionalMaxLen(row, "fape_notice_delivery_method", 40, findings);

            String rawLrePct = HistoricalRowSpec.field(row, "lre_gen_ed_pct");
            if (!rawLrePct.isEmpty()) {
                Optional<BigDecimal> pct = HistoricalRowSpec.parseDecimal(rawLrePct);
                if (pct.isEmpty()) {
                    findings.add(RowFinding.error(
                            "INVALID_DECIMAL", "lre_gen_ed_pct", "lre_gen_ed_pct must be a decimal number"));
                } else if (pct.get().compareTo(ZERO) < 0 || pct.get().compareTo(HUNDRED) > 0) {
                    findings.add(RowFinding.error(
                            "OUT_OF_RANGE",
                            "lre_gen_ed_pct",
                            "lre_gen_ed_pct must be between 0.00 and 100.00"));
                } else if (pct.get().stripTrailingZeros().scale() > 2) {
                    findings.add(RowFinding.error(
                            "EXCESSIVE_DECIMAL_SCALE",
                            "lre_gen_ed_pct",
                            "lre_gen_ed_pct supports at most 2 decimal places"));
                }
            }

            validateOptionalBoolean(row, "esy_required", findings);
            validateOptionalEnum(
                    row, "state_assessment_pathway", STATE_ASSESSMENT_PATHWAYS,
                    "INVALID_ASSESSMENT_PATHWAY", findings);
            validateOptionalEnum(
                    row, "parent_consent_status", PARENT_CONSENT_STATUSES,
                    "INVALID_CONSENT_STATUS", findings);

            // Optional inline accommodation validation.
            String accommCat = HistoricalRowSpec.field(row, "accommodation_category");
            String accommDesc = HistoricalRowSpec.field(row, "accommodation_description");
            if (!accommCat.isEmpty() ^ !accommDesc.isEmpty()) {
                findings.add(RowFinding.error(
                        "INCOMPLETE_ACCOMMODATION",
                        accommCat.isEmpty() ? "accommodation_category" : "accommodation_description",
                        "accommodation_category and accommodation_description must both be provided together"));
            }
            if (!accommCat.isEmpty() && !ACCOMMODATION_CATEGORIES.contains(accommCat.toLowerCase(Locale.ROOT))) {
                findings.add(RowFinding.error(
                        "INVALID_ACCOMMODATION_CATEGORY",
                        "accommodation_category",
                        "accommodation_category must be instructional, testing, behavioral, assistive_tech, or environmental"));
            }
            validateOptionalMaxLen(row, "accommodation_description", 1000, findings);
            validateOptionalEnum(
                    row, "accommodation_scope", ACCOMMODATION_SCOPES,
                    "INVALID_ACCOMMODATION_SCOPE", findings);
            validateOptionalBoolean(row, "applies_to_host_schools", findings);
            validateOptionalBoolean(row, "is_modification", findings);

            return findings;
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> canonical = new TreeMap<>(HistoricalRowSpec.super.canonicalizeRow(row));
            String planType = normalizePlanType(HistoricalRowSpec.field(row, "plan_type"));
            if (!planType.isEmpty()) {
                canonical.put("plan_type", planType);
            }
            putCanonicalDate(row, canonical, "effective_on");
            putCanonicalDate(row, canonical, "annual_review_due_on");
            putCanonicalDate(row, canonical, "reeval_due_on");
            putCanonicalDate(row, canonical, "initial_iep_date");
            putCanonicalDate(row, canonical, "meeting_held_on");
            putCanonicalDate(row, canonical, "exited_on");
            putCanonicalDate(row, canonical, "fape_notice_due_on");
            putCanonicalDate(row, canonical, "fape_notice_delivered_on");
            putCanonicalDate(row, canonical, "parent_consent_due_on");
            putCanonicalDate(row, canonical, "implementation_due_on");
            putCanonicalDate(row, canonical, "implementation_started_on");

            putCanonicalLower(row, canonical, "status");
            putCanonicalLower(row, canonical, "state_assessment_pathway");
            putCanonicalLower(row, canonical, "parent_consent_status");
            putCanonicalLower(row, canonical, "accommodation_category");
            putCanonicalLower(row, canonical, "accommodation_scope");

            putCanonicalBoolean(row, canonical, "esy_required");
            putCanonicalBoolean(row, canonical, "applies_to_host_schools");
            putCanonicalBoolean(row, canonical, "is_modification");

            String rawLrePct = HistoricalRowSpec.field(row, "lre_gen_ed_pct");
            if (!rawLrePct.isEmpty()) {
                HistoricalRowSpec.parseDecimal(rawLrePct).ifPresent(d -> {
                    if (d.stripTrailingZeros().scale() <= 2) {
                        canonical.put("lre_gen_ed_pct", d.setScale(2, RoundingMode.UNNECESSARY).toPlainString());
                    }
                });
            }
            return Map.copyOf(canonical);
        }
    }

    // ---- 2. SPED_SERVICE_MINUTES Spec ------------------------------------------------------------------

    private static final class SpedServiceMinutesSpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED = List.of(
                "student_sis_id",
                "plan_type",
                "plan_effective_on",
                "service_type",
                "minutes_per_period",
                "frequency_unit");

        private static final List<String> OPTIONAL = List.of(
                "provider_role",
                "setting",
                "service_category",
                "provider_discipline",
                "starts_on",
                "ends_on",
                "is_group_eligible",
                "medicaid_billable_candidate",
                "default_cpt_code",
                "active");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.SPED_SERVICE_MINUTES;
        }

        @Override
        public List<String> requiredHeaders() {
            return REQUIRED;
        }

        @Override
        public List<String> optionalHeaders() {
            return OPTIONAL;
        }

        @Override
        public Set<String> bannedColumns() {
            return SPED_BANNED_COLUMNS;
        }

        @Override
        public String naturalKey(Map<String, String> row) {
            String sisId = HistoricalRowSpec.field(row, "student_sis_id");
            String planType = normalizePlanType(HistoricalRowSpec.field(row, "plan_type"));
            String planEffectiveIso = HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "plan_effective_on"))
                    .map(LocalDate::toString)
                    .orElse("");
            String serviceType = HistoricalRowSpec.field(row, "service_type");
            String freqUnit = HistoricalRowSpec.field(row, "frequency_unit").toLowerCase(Locale.ROOT);
            return HistoricalRowSpec.joinKeyParts(sisId, planType, planEffectiveIso, serviceType, freqUnit);
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            if (HistoricalRowSpec.field(row, "student_sis_id").isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "student_sis_id", "student_sis_id is required"));
            }

            String rawPlanType = HistoricalRowSpec.field(row, "plan_type");
            if (rawPlanType.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "plan_type", "plan_type is required"));
            } else if (normalizePlanType(rawPlanType).isEmpty()) {
                findings.add(RowFinding.error(
                        "INVALID_PLAN_TYPE", "plan_type", "plan_type must be iep or plan_504"));
            }

            String rawEffective = HistoricalRowSpec.field(row, "plan_effective_on");
            if (rawEffective.isEmpty()) {
                findings.add(RowFinding.error(
                        "MISSING_VALUE", "plan_effective_on", "plan_effective_on is required"));
            } else if (HistoricalRowSpec.parseDate(rawEffective).isEmpty()) {
                findings.add(RowFinding.error(
                        "INVALID_DATE",
                        "plan_effective_on",
                        "plan_effective_on must be a valid calendar date"));
            }

            String serviceType = HistoricalRowSpec.field(row, "service_type");
            if (serviceType.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "service_type", "service_type is required"));
            } else if (serviceType.length() > 100) {
                findings.add(RowFinding.error(
                        "VALUE_TOO_LONG", "service_type", "service_type exceeds maximum length of 100 characters"));
            }

            String rawMinutes = HistoricalRowSpec.field(row, "minutes_per_period");
            if (rawMinutes.isEmpty()) {
                findings.add(RowFinding.error(
                        "MISSING_VALUE", "minutes_per_period", "minutes_per_period is required"));
            } else {
                Optional<BigDecimal> parsed = HistoricalRowSpec.parseDecimal(rawMinutes);
                if (parsed.isEmpty()) {
                    findings.add(RowFinding.error(
                            "INVALID_DECIMAL",
                            "minutes_per_period",
                            "minutes_per_period must be a valid decimal number"));
                } else if (parsed.get().compareTo(ZERO) < 0 || parsed.get().compareTo(MAX_SERVICE_MINUTES) > 0) {
                    findings.add(RowFinding.error(
                            "OUT_OF_RANGE",
                            "minutes_per_period",
                            "minutes_per_period must be between 0.00 and 9999.99"));
                } else if (parsed.get().stripTrailingZeros().scale() > 2) {
                    findings.add(RowFinding.error(
                            "EXCESSIVE_DECIMAL_SCALE",
                            "minutes_per_period",
                            "minutes_per_period supports at most 2 decimal places (DECIMAL(6,2))"));
                } else if (parsed.get().compareTo(ZERO) == 0) {
                    findings.add(RowFinding.warning(
                            "ZERO_SERVICE_MINUTES",
                            "minutes_per_period",
                            "minutes_per_period is 0.00; confirm whether consultative or inactive"));
                }
            }

            String rawFreq = HistoricalRowSpec.field(row, "frequency_unit");
            if (rawFreq.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "frequency_unit", "frequency_unit is required"));
            } else if (!FREQUENCY_UNITS.contains(rawFreq.toLowerCase(Locale.ROOT))) {
                findings.add(RowFinding.error(
                        "INVALID_FREQUENCY_UNIT",
                        "frequency_unit",
                        "frequency_unit must be week, month, or grading_period"));
            }

            validateOptionalMaxLen(row, "provider_role", 100, findings);
            validateOptionalMaxLen(row, "setting", 100, findings);
            validateOptionalMaxLen(row, "default_cpt_code", 16, findings);
            validateOptionalEnum(
                    row, "service_category", SERVICE_CATEGORIES, "INVALID_SERVICE_CATEGORY", findings);
            validateOptionalEnum(
                    row, "provider_discipline", PROVIDER_DISCIPLINES, "INVALID_PROVIDER_DISCIPLINE", findings);

            String rawStarts = HistoricalRowSpec.field(row, "starts_on");
            String rawEnds = HistoricalRowSpec.field(row, "ends_on");
            Optional<LocalDate> startsOn = HistoricalRowSpec.parseDate(rawStarts);
            Optional<LocalDate> endsOn = HistoricalRowSpec.parseDate(rawEnds);
            if (!rawStarts.isEmpty() && startsOn.isEmpty()) {
                findings.add(RowFinding.error("INVALID_DATE", "starts_on", "starts_on must be a valid calendar date"));
            }
            if (!rawEnds.isEmpty() && endsOn.isEmpty()) {
                findings.add(RowFinding.error("INVALID_DATE", "ends_on", "ends_on must be a valid calendar date"));
            }
            if (startsOn.isPresent() && endsOn.isPresent() && endsOn.get().isBefore(startsOn.get())) {
                findings.add(RowFinding.error(
                        "INVALID_DATE_ORDER", "ends_on", "ends_on cannot precede starts_on"));
            }

            validateOptionalBoolean(row, "is_group_eligible", findings);
            validateOptionalBoolean(row, "medicaid_billable_candidate", findings);
            validateOptionalBoolean(row, "active", findings);

            return findings;
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> canonical = new TreeMap<>(HistoricalRowSpec.super.canonicalizeRow(row));
            String planType = normalizePlanType(HistoricalRowSpec.field(row, "plan_type"));
            if (!planType.isEmpty()) {
                canonical.put("plan_type", planType);
            }
            putCanonicalDate(row, canonical, "plan_effective_on");
            putCanonicalDate(row, canonical, "starts_on");
            putCanonicalDate(row, canonical, "ends_on");

            putCanonicalLower(row, canonical, "frequency_unit");
            putCanonicalLower(row, canonical, "service_category");
            putCanonicalLower(row, canonical, "provider_discipline");

            putCanonicalBoolean(row, canonical, "is_group_eligible");
            putCanonicalBoolean(row, canonical, "medicaid_billable_candidate");
            putCanonicalBoolean(row, canonical, "active");

            String rawMinutes = HistoricalRowSpec.field(row, "minutes_per_period");
            if (!rawMinutes.isEmpty()) {
                HistoricalRowSpec.parseDecimal(rawMinutes).ifPresent(d -> {
                    if (d.stripTrailingZeros().scale() <= 2) {
                        canonical.put("minutes_per_period", d.setScale(2, RoundingMode.UNNECESSARY).toPlainString());
                    }
                });
            }
            return Map.copyOf(canonical);
        }
    }
}
