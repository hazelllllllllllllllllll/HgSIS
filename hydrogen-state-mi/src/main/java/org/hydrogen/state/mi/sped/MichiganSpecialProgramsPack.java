package org.hydrogen.state.mi.sped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.spi.sped.SpecialProgramsCompliancePack;

/**
 * Pure-JVM Michigan Administrative Rules for Special Education (MARSE), IDEA Part B,
 * Michigan School-Based Services (SBS / Medicaid), and CEPI MSDS Special Education
 * compliance pack.
 *
 * <p>Stateless and free of database or network I/O; safe to share across threads.
 */
public final class MichiganSpecialProgramsPack implements SpecialProgramsCompliancePack {

    public static final MichiganSpecialProgramsPack INSTANCE = new MichiganSpecialProgramsPack();

    private static final BigDecimal ZERO_UNITS = new BigDecimal("0.00");
    private static final BigDecimal ONE_UNIT = new BigDecimal("1.00");
    private static final BigDecimal EIGHT_MINUTES = new BigDecimal("8.00");
    private static final BigDecimal MAX_SESSION_MINUTES = new BigDecimal("480.00");
    private static final BigDecimal MDR_TRIGGER_DAYS = new BigDecimal("10.00");
    private static final BigDecimal LRE_80_PCT = new BigDecimal("80.00");
    private static final BigDecimal LRE_40_PCT = new BigDecimal("40.00");

    private static final Pattern CPT_HCPCS_PATTERN = Pattern.compile("^[A-Z0-9]{5}$");
    private static final Pattern ICD10_CM_PATTERN = Pattern.compile("^[A-Z][0-9]{2}(\\.[A-Z0-9]{1,4})?$");
    private static final Pattern PROGRAM_SERVICE_CODE_PATTERN = Pattern.compile("^[A-Z0-9]{2,10}$");

    /** Michigan MARSE R 340.1721b(1)(b)-(d) post-IEP statutory school-day clocks. */
    public static final int MARSE_FAPE_NOTICE_SCHOOL_DAYS = 7;
    public static final int MARSE_PARENT_INITIAL_CONSENT_SCHOOL_DAYS = 10;
    public static final int MARSE_IEP_IMPLEMENTATION_SCHOOL_DAYS = 15;

    private static final StatutoryClockConfig STATUTORY_CLOCKS = new StatutoryClockConfig(
            10,
            30,
            60,
            365,
            3,
            10,
            MDR_TRIGGER_DAYS,
            16,
            17,
            4,
            MARSE_FAPE_NOTICE_SCHOOL_DAYS,
            MARSE_PARENT_INITIAL_CONSENT_SCHOOL_DAYS,
            MARSE_IEP_IMPLEMENTATION_SCHOOL_DAYS);

    /** All 13 Michigan MARSE disability categories with official CEPI MSDS 2-digit codes. */
    private static final List<DisabilityCategorySpec> DISABILITY_CATEGORIES = List.of(
            new DisabilityCategorySpec("CI", "Cognitive Impairment", "01", true),
            new DisabilityCategorySpec("EI", "Emotional Impairment", "02", true),
            new DisabilityCategorySpec("HI", "Deaf or Hard of Hearing", "03", true),
            new DisabilityCategorySpec("VI", "Visual Impairment", "04", true),
            new DisabilityCategorySpec("PI", "Physical Impairment", "05", true),
            new DisabilityCategorySpec("OHI", "Other Health Impairment", "06", true),
            new DisabilityCategorySpec("SLI", "Speech and Language Impairment", "07", true),
            new DisabilityCategorySpec("ECDD", "Early Childhood Developmental Delay", "08", true),
            new DisabilityCategorySpec("SLD", "Specific Learning Disability", "09", true),
            new DisabilityCategorySpec("SXI", "Severe Multiple Impairment", "10", true),
            new DisabilityCategorySpec("ASD", "Autism Spectrum Disorder", "11", true),
            new DisabilityCategorySpec("TBI", "Traumatic Brain Injury", "12", true),
            new DisabilityCategorySpec("DB", "Deaf-Blindness", "13", true));

    private static final Map<String, String> DISABILITY_CODE_ALIASES = Map.of(
            "AI", "ASD",
            "DHH", "HI");

    /** Michigan CEPI MSDS Special Education LRE educational setting categories. */
    private static final List<LreSettingSpec> LRE_SETTINGS = List.of(
            new LreSettingSpec("GEN_ED_80_PLUS", "Inside Regular Class 80% or More of the Day", "01", 80, 100),
            new LreSettingSpec("GEN_ED_40_TO_79", "Inside Regular Class 40% to 79% of the Day", "02", 40, 79),
            new LreSettingSpec("GEN_ED_UNDER_40", "Inside Regular Class Less Than 40% of the Day", "03", 0, 39),
            new LreSettingSpec("SEPARATE_SCHOOL", "Separate School or Center Program", "04", 0, 0),
            new LreSettingSpec("RESIDENTIAL_FACILITY", "Residential Facility", "05", 0, 0),
            new LreSettingSpec("HOMEBOUND_HOSPITAL", "Homebound or Hospitalized", "06", 0, 0),
            new LreSettingSpec("CORRECTIONAL_FACILITY", "Correctional Facility", "07", 0, 0),
            new LreSettingSpec("PARENTALLY_PLACED_NONPUBLIC", "Parentally Placed in Nonpublic School", "08", 0, 100),
            new LreSettingSpec("EC_REGULAR_PROGRAM", "Early Childhood Regular Program", "31", 80, 100),
            new LreSettingSpec("EC_SEPARATE_CLASS", "Early Childhood Separate Class or Program", "32", 0, 79));

    private static final Set<String> PHYSICIAN_REFERRAL_DISCIPLINES = Set.of(
            "slp", "ot", "pt", "nursing", "audiology");

    /** Untimed / per-encounter Michigan SBS CPT codes (1.00 unit per valid encounter). */
    private static final Set<String> UNTIMED_ENCOUNTER_CPTS = Set.of(
            "92507", "92508", "92521", "92522", "92523", "92524", "90853", "92557", "92609");

    /** Individual-only CPT codes that cannot be billed when groupSize > 1. */
    private static final Set<String> INDIVIDUAL_ONLY_CPTS = Set.of(
            "92507", "97110", "97112", "97116", "97530", "97535", "97140", "90832", "90834", "90837");

    /** Group-only CPT codes that require groupSize > 1. */
    private static final Set<String> GROUP_ONLY_CPTS = Set.of(
            "92508", "97150", "90853");

    public MichiganSpecialProgramsPack() {}

    @Override
    public StatutoryClockConfig statutoryClocks() {
        return STATUTORY_CLOCKS;
    }

    @Override
    public List<DisabilityCategorySpec> disabilityCategories() {
        return DISABILITY_CATEGORIES;
    }

    @Override
    public List<LreSettingSpec> lreSettings() {
        return LRE_SETTINGS;
    }

    @Override
    public Optional<DisabilityCategorySpec> findDisabilityCategory(String codeOrMsdsCode) {
        if (codeOrMsdsCode == null || codeOrMsdsCode.isBlank()) {
            return Optional.empty();
        }
        String norm = codeOrMsdsCode.trim().toUpperCase(Locale.ROOT);
        String canonical = DISABILITY_CODE_ALIASES.getOrDefault(norm, norm);
        for (DisabilityCategorySpec spec : DISABILITY_CATEGORIES) {
            if (spec.code().equalsIgnoreCase(canonical) || spec.stateMsdsCode().equalsIgnoreCase(canonical)) {
                return Optional.of(spec);
            }
        }
        return Optional.empty();
    }

    /** Maps a general-education percentage (0.00-100.00) to the standard school-age CEPI LRE setting. */
    public Optional<LreSettingSpec> lreSettingForGenEdPct(BigDecimal genEdPct) {
        if (genEdPct == null
                || genEdPct.compareTo(BigDecimal.ZERO) < 0
                || genEdPct.compareTo(new BigDecimal("100.00")) > 0) {
            return Optional.empty();
        }
        if (genEdPct.compareTo(LRE_80_PCT) >= 0) {
            return findLreSetting("GEN_ED_80_PLUS");
        }
        if (genEdPct.compareTo(LRE_40_PCT) >= 0) {
            return findLreSetting("GEN_ED_40_TO_79");
        }
        return findLreSetting("GEN_ED_UNDER_40");
    }

    @Override
    public LocalDate addInstructionalDays(
            LocalDate startDate,
            int schoolDays,
            Set<LocalDate> instructionalDates,
            Set<LocalDate> nonSchoolDates) {
        Objects.requireNonNull(startDate, "startDate");
        if (schoolDays < 0) {
            throw new IllegalArgumentException("schoolDays must not be negative: " + schoolDays);
        }
        if (schoolDays == 0) {
            return startDate;
        }

        Set<LocalDate> safeInstructional = instructionalDates == null ? Set.of() : instructionalDates;
        Set<LocalDate> safeNonSchool = nonSchoolDates == null ? Set.of() : nonSchoolDates;

        LocalDate lastConfiguredInstructional = null;
        for (LocalDate d : safeInstructional) {
            if (d != null && (lastConfiguredInstructional == null || d.isAfter(lastConfiguredInstructional))) {
                lastConfiguredInstructional = d;
            }
        }

        LocalDate cursor = startDate;
        int counted = 0;
        while (counted < schoolDays) {
            cursor = cursor.plusDays(1);
            if (safeNonSchool.contains(cursor)) {
                continue;
            }
            boolean isInstructional;
            if (!safeInstructional.isEmpty()
                    && lastConfiguredInstructional != null
                    && !cursor.isAfter(lastConfiguredInstructional)) {
                isInstructional = safeInstructional.contains(cursor);
            } else {
                DayOfWeek dow = cursor.getDayOfWeek();
                isInstructional = dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
            }
            if (isInstructional) {
                counted++;
            }
        }
        return cursor;
    }

    @Override
    public MdrEvaluationResult evaluateMdr(MdrEvaluationInput input) {
        Objects.requireNonNull(input, "input");

        BigDecimal cumulative = input.cumulativeRemovalDays() == null
                ? ZERO_UNITS
                : input.cumulativeRemovalDays();
        BigDecimal current = input.currentRemovalDays() == null
                ? ZERO_UNITS
                : input.currentRemovalDays();
        if (cumulative.compareTo(BigDecimal.ZERO) < 0 || current.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Removal day counts must not be negative.");
        }

        String normalizedCircumstance = normalizeSpecialCircumstance(input.specialCircumstance());
        boolean hasSpecialCircumstance = !SPECIAL_CIRCUMSTANCE_NONE.equals(normalizedCircumstance);

        boolean ideaProtected = input.hasActiveIepOr504() || input.hasPendingEvaluationBasisOfKnowledge();
        if (!ideaProtected) {
            return new MdrEvaluationResult(
                    false,
                    false,
                    false,
                    false,
                    FBA_BIP_NONE,
                    List.of("34 CFR 300.534"));
        }

        BigDecimal effectiveRemovalDays = cumulative.max(current);
        boolean meetsTenDayThreshold = effectiveRemovalDays.compareTo(MDR_TRIGGER_DAYS) >= 0;
        boolean mdrRequired = meetsTenDayThreshold || hasSpecialCircumstance;

        if (!mdrRequired) {
            List<String> citations = new ArrayList<>();
            citations.add("34 CFR 300.530(b)");
            if (input.hasPendingEvaluationBasisOfKnowledge() && !input.hasActiveIepOr504()) {
                citations.add("34 CFR 300.534");
            }
            return new MdrEvaluationResult(
                    false,
                    false,
                    false,
                    false,
                    FBA_BIP_NONE,
                    citations);
        }

        boolean isManifestation = input.prong1CausedByDisability() || input.prong2FailureToImplement();
        boolean eligibleFor45DayIaes = hasSpecialCircumstance;
        boolean requiresReturnToPlacement = isManifestation && !eligibleFor45DayIaes;
        String fbaBipAction = isManifestation ? FBA_BIP_CONDUCT_NEW : FBA_BIP_NONE;

        List<String> citations = new ArrayList<>();
        citations.add("34 CFR 300.530(e)");
        if (meetsTenDayThreshold) {
            citations.add("34 CFR 300.536");
        }
        if (input.hasPendingEvaluationBasisOfKnowledge() && !input.hasActiveIepOr504()) {
            citations.add("34 CFR 300.534");
        }
        if (input.prong2FailureToImplement()) {
            citations.add("34 CFR 300.530(e)(3)");
        }
        if (isManifestation) {
            citations.add("34 CFR 300.530(f)");
        } else {
            citations.add("34 CFR 300.530(c)");
            citations.add("34 CFR 300.530(d)");
        }
        if (eligibleFor45DayIaes) {
            citations.add("34 CFR 300.530(g)");
        }
        citations.add("MARSE R 340.1724f");

        return new MdrEvaluationResult(
                true,
                isManifestation,
                requiresReturnToPlacement,
                eligibleFor45DayIaes,
                fbaBipAction,
                citations);
    }

    @Override
    public TransitionAndRightsEvaluation evaluateTransitionAndRights(
            LocalDate birthDate,
            LocalDate referenceDate,
            LocalDate iepEndDate,
            Integer configuredTransitionMinAge,
            boolean courtGuardianshipOnFile) {
        TransitionAndRightsEvaluation base = SpecialProgramsCompliancePack.super.evaluateTransitionAndRights(
                birthDate, referenceDate, iepEndDate, configuredTransitionMinAge, courtGuardianshipOnFile);
        if (!base.secondaryTransitionRequired() && !base.transferOfRightsNoticeRequired()) {
            return base;
        }
        List<String> citations = new ArrayList<>(base.statutoryCitations());
        citations.add("MARSE R 340.1721e");
        return new TransitionAndRightsEvaluation(
                base.ageOnReferenceDate(),
                base.ageAtIepEndDate(),
                base.secondaryTransitionRequired(),
                base.transferOfRightsNoticeRequired(),
                base.adultRightsTransferred(),
                base.eighteenthBirthday(),
                citations);
    }

    @Override
    public MedicaidClaimValidationResult validateMedicaidClaim(MedicaidClaimValidationInput input) {
        Objects.requireNonNull(input, "input");

        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        String discipline = normalizeLower(input.providerDiscipline());
        String cpt = normalizeUpper(input.cptHcpcsCode());
        String icd10 = normalizeUpper(input.icd10Code());

        if (!input.parentMedicaidConsentActive()) {
            errors.add("Active parent one-time Medicaid billing consent (34 CFR 300.154(d)) is required.");
        }

        if (PHYSICIAN_REFERRAL_DISCIPLINES.contains(discipline) && !input.physicianReferralOnFile()) {
            errors.add("Michigan SBS requires a current physician or qualified practitioner order on file for discipline '"
                    + discipline + "'.");
        }

        if (!isValidNpi(input.renderingNpi())) {
            errors.add("Rendering provider NPI must be a valid 10-digit Luhn-checked NPI.");
        }

        if (input.providerRequiresCosign()) {
            if (!input.sessionCosigned()) {
                errors.add("Supervised provider session must be co-signed by a clinical supervisor before Medicaid SBS claiming.");
            }
            if (!isValidNpi(input.supervisingNpi())) {
                errors.add("A valid 10-digit Luhn-checked supervising provider NPI is required for supervised sessions.");
            } else if (isValidNpi(input.renderingNpi())
                    && input.renderingNpi().trim().equals(input.supervisingNpi().trim())) {
                warnings.add("Supervising provider NPI matches rendering provider NPI; verify supervisor assignment.");
            }
        } else if (input.supervisingNpi() != null
                && !input.supervisingNpi().isBlank()
                && !isValidNpi(input.supervisingNpi())) {
            errors.add("Supervising provider NPI is malformed; must be a valid 10-digit Luhn-checked NPI.");
        }

        boolean validCpt = !cpt.isEmpty() && CPT_HCPCS_PATTERN.matcher(cpt).matches();
        if (!validCpt) {
            errors.add("CPT/HCPCS procedure code must be a 5-character alphanumeric code.");
        }

        if (icd10.isEmpty() || !ICD10_CM_PATTERN.matcher(icd10).matches()) {
            errors.add("ICD-10-CM diagnosis code must match standard format (e.g., F80.9 or F84.0).");
        }

        if (input.groupSize() <= 0) {
            errors.add("Group size must be at least 1.");
        } else if (validCpt) {
            if (input.groupSize() > 1 && INDIVIDUAL_ONLY_CPTS.contains(cpt)) {
                if ("92507".equals(cpt)) {
                    errors.add("Group SLP session (groupSize > 1) must use group CPT 92508 rather than individual CPT 92507.");
                } else {
                    errors.add("Group session (groupSize > 1) cannot bill individual-only CPT code " + cpt + ".");
                }
            } else if (input.groupSize() == 1 && GROUP_ONLY_CPTS.contains(cpt)) {
                errors.add("Individual session (groupSize == 1) cannot bill group-only CPT code " + cpt + ".");
            }
        }

        BigDecimal minutes = input.deliveredMinutes();
        BigDecimal computedUnits = ZERO_UNITS;
        if (minutes == null || minutes.compareTo(BigDecimal.ZERO) <= 0) {
            errors.add("Delivered minutes must be greater than 0.00.");
        } else if (minutes.compareTo(MAX_SESSION_MINUTES) > 0) {
            errors.add("Delivered minutes (" + minutes.setScale(2, RoundingMode.HALF_UP)
                    + ") cannot exceed 480.00 minutes per session.");
        } else if (validCpt && UNTIMED_ENCOUNTER_CPTS.contains(cpt)) {
            computedUnits = ONE_UNIT;
            if (minutes.compareTo(EIGHT_MINUTES) < 0) {
                warnings.add("Untimed encounter duration is under 8 minutes; confirm clinical documentation supports a full encounter.");
            }
        } else {
            computedUnits = calculateEightMinuteUnits(minutes);
            if (computedUnits.compareTo(BigDecimal.ZERO) <= 0) {
                errors.add("Timed 15-minute service requires at least 8 delivered minutes for 1 billable unit under the Medicaid 8-minute rule.");
            }
        }

        boolean billable = errors.isEmpty();
        return new MedicaidClaimValidationResult(
                billable,
                billable ? computedUnits : ZERO_UNITS,
                errors,
                warnings);
    }

    @Override
    public List<MsdsSpecialEdDiagnostic> validateMsdsSpecialEd(SpecialEducationMsdsDetail detail) {
        if (detail == null) {
            return List.of(new MsdsSpecialEdDiagnostic(
                    SEVERITY_ERROR,
                    "MISSING_SPED_DETAIL",
                    "specialEducation",
                    "SpecialEducationMsdsDetail record is required."));
        }

        List<MsdsSpecialEdDiagnostic> diagnostics = new ArrayList<>();

        Optional<DisabilityCategorySpec> primary = findDisabilityCategory(detail.primaryDisabilityCode());
        if (primary.isEmpty()) {
            diagnostics.add(new MsdsSpecialEdDiagnostic(
                    SEVERITY_ERROR,
                    "INVALID_PRIMARY_DISABILITY",
                    "primaryDisabilityCode",
                    "Primary disability code '" + safeLabel(detail.primaryDisabilityCode())
                            + "' is not a valid Michigan MARSE disability category (CI, EI, HI, VI, PI, OHI, SLI, ECDD, SLD, SXI, ASD, TBI, DB or CEPI 01-13)."));
        }

        Set<String> seenDisabilities = new LinkedHashSet<>();
        primary.ifPresent(spec -> seenDisabilities.add(spec.code()));
        for (String secCode : detail.secondaryDisabilityCodes()) {
            Optional<DisabilityCategorySpec> sec = findDisabilityCategory(secCode);
            if (sec.isEmpty()) {
                diagnostics.add(new MsdsSpecialEdDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_SECONDARY_DISABILITY",
                        "secondaryDisabilityCodes",
                        "Secondary disability code '" + safeLabel(secCode)
                                + "' is not a valid Michigan MARSE disability category."));
            } else if (!seenDisabilities.add(sec.get().code())) {
                diagnostics.add(new MsdsSpecialEdDiagnostic(
                        SEVERITY_ERROR,
                        "DUPLICATE_DISABILITY_CODE",
                        "secondaryDisabilityCodes",
                        "Disability category '" + sec.get().code()
                                + "' cannot be duplicated across primary and secondary disability codes."));
            }
        }

        if (findLreSetting(detail.lreSettingCode()).isEmpty()) {
            diagnostics.add(new MsdsSpecialEdDiagnostic(
                    SEVERITY_ERROR,
                    "INVALID_LRE_SETTING",
                    "lreSettingCode",
                    "Educational setting '" + safeLabel(detail.lreSettingCode())
                            + "' is not a valid Michigan CEPI LRE setting code."));
        }

        if (detail.primaryProgramServiceCode() == null || detail.primaryProgramServiceCode().isBlank()) {
            diagnostics.add(new MsdsSpecialEdDiagnostic(
                    SEVERITY_WARNING,
                    "MISSING_PROGRAM_SERVICE_CODE",
                    "primaryProgramServiceCode",
                    "Michigan CEPI primary program/service code is recommended for active Special Education students."));
        } else {
            String normalizedProgram = detail.primaryProgramServiceCode().trim().toUpperCase(Locale.ROOT);
            if (!PROGRAM_SERVICE_CODE_PATTERN.matcher(normalizedProgram).matches()) {
                diagnostics.add(new MsdsSpecialEdDiagnostic(
                        SEVERITY_ERROR,
                        "INVALID_PROGRAM_SERVICE_CODE",
                        "primaryProgramServiceCode",
                        "Primary program/service code '" + detail.primaryProgramServiceCode()
                                + "' must be 2 to 10 alphanumeric characters."));
            }
        }

        if (detail.initialIepDate() == null) {
            diagnostics.add(new MsdsSpecialEdDiagnostic(
                    SEVERITY_ERROR,
                    "MISSING_INITIAL_IEP_DATE",
                    "initialIepDate",
                    "Initial IEP date is required for CEPI MSDS Special Education reporting."));
        }

        if (detail.planReviewDate() != null
                && detail.initialIepDate() != null
                && detail.planReviewDate().isBefore(detail.initialIepDate())) {
            diagnostics.add(new MsdsSpecialEdDiagnostic(
                    SEVERITY_ERROR,
                    "PLAN_REVIEW_BEFORE_INITIAL_IEP",
                    "planReviewDate",
                    "Plan review date (" + detail.planReviewDate()
                            + ") must not precede initial IEP date (" + detail.initialIepDate() + ")."));
        }

        boolean hasExitCode = detail.specialEdExitCode() != null && !detail.specialEdExitCode().isBlank();
        if (detail.specialEdExitDate() != null) {
            if (!hasExitCode) {
                diagnostics.add(new MsdsSpecialEdDiagnostic(
                        SEVERITY_ERROR,
                        "MISSING_SPED_EXIT_CODE",
                        "specialEdExitCode",
                        "CEPI Special Education exit reason code is required whenever specialEdExitDate is populated."));
            }
            if (detail.initialIepDate() != null && detail.specialEdExitDate().isBefore(detail.initialIepDate())) {
                diagnostics.add(new MsdsSpecialEdDiagnostic(
                        SEVERITY_ERROR,
                        "SPED_EXIT_BEFORE_INITIAL_IEP",
                        "specialEdExitDate",
                        "Special Education exit date (" + detail.specialEdExitDate()
                                + ") must not precede initial IEP date (" + detail.initialIepDate() + ")."));
            }
        } else if (hasExitCode) {
            diagnostics.add(new MsdsSpecialEdDiagnostic(
                    SEVERITY_ERROR,
                    "SPED_EXIT_CODE_WITHOUT_DATE",
                    "specialEdExitDate",
                    "Special Education exit date is required whenever specialEdExitCode is populated."));
        }

        return List.copyOf(diagnostics);
    }

    /**
     * Calculates exact timed 15-minute Medicaid billable units under the CMS / Medicaid 8-minute rule
     * using exact {@link BigDecimal} and integer arithmetic only:
     * {@code < 8 min = 0.00}, {@code 8-22 min = 1.00}, {@code 23-37 min = 2.00},
     * {@code 38-52 min = 3.00}, {@code 53-67 min = 4.00}, etc.
     */
    public static BigDecimal calculateEightMinuteUnits(BigDecimal deliveredMinutes) {
        if (deliveredMinutes == null || deliveredMinutes.compareTo(EIGHT_MINUTES) < 0) {
            return ZERO_UNITS;
        }
        int wholeMinutes = deliveredMinutes.setScale(0, RoundingMode.DOWN).intValueExact();
        int units = (wholeMinutes + 7) / 15;
        return BigDecimal.valueOf(units).setScale(2, RoundingMode.UNNECESSARY);
    }

    /**
     * Validates a 10-digit National Provider Identifier (NPI) using the CMS ISO/IEC 7812 Luhn
     * algorithm with the standard {@code 80840} US healthcare prefix (prefix digit sum = 24).
     */
    public static boolean isValidNpi(String rawNpi) {
        if (rawNpi == null) {
            return false;
        }
        String npi = rawNpi.trim();
        if (npi.length() != 10) {
            return false;
        }
        // Prefix "80840" contributes 8 + (0*2) + 8 + (4*2) + 0 = 24 in the 15-digit Luhn checksum.
        int sum = 24;
        for (int i = 0; i < 10; i++) {
            char ch = npi.charAt(i);
            if (ch < '0' || ch > '9') {
                return false;
            }
            int digit = ch - '0';
            if ((i % 2) == 0) {
                int doubled = digit * 2;
                sum += doubled > 9 ? doubled - 9 : doubled;
            } else {
                sum += digit;
            }
        }
        return (sum % 10) == 0;
    }

    private static String normalizeSpecialCircumstance(String raw) {
        if (raw == null || raw.isBlank()) {
            return SPECIAL_CIRCUMSTANCE_NONE;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case SPECIAL_CIRCUMSTANCE_NONE -> SPECIAL_CIRCUMSTANCE_NONE;
            case SPECIAL_CIRCUMSTANCE_WEAPONS -> SPECIAL_CIRCUMSTANCE_WEAPONS;
            case SPECIAL_CIRCUMSTANCE_DRUGS, SPECIAL_CIRCUMSTANCE_ILLEGAL_DRUGS -> SPECIAL_CIRCUMSTANCE_DRUGS;
            case SPECIAL_CIRCUMSTANCE_SERIOUS_BODILY_INJURY -> SPECIAL_CIRCUMSTANCE_SERIOUS_BODILY_INJURY;
            default -> throw new IllegalArgumentException(
                    "Unsupported IDEA IAES special circumstance: '" + raw
                            + "' (expected none, weapons, drugs, illegal_drugs, or serious_bodily_injury).");
        };
    }

    private static String normalizeLower(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeUpper(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    }

    private static String safeLabel(String raw) {
        return raw == null ? "<null>" : raw.trim();
    }
}
