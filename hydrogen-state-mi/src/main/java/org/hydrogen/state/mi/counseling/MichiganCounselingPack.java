package org.hydrogen.state.mi.counseling;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.spi.counseling.CounselingCompliancePack;

/**
 * Michigan statutory counseling compliance rules:
 * <ul>
 *   <li>Educational Development Plans (MCL 380.1278b(11)): Grade 7 initial creation, annual Grade 8-12 review,
 *       and the 6 official Michigan Career Pathways;</li>
 *   <li>Personal Curriculum statutory floors (MCL 380.1278b(5)) across the 8 Michigan Merit Curriculum areas;</li>
 *   <li>Read by Grade Three Individual Reading Improvement Plans (IRIP, MCL 380.1280f): Grades K-3,
 *       30-calendar-day creation deadline, parent written notification, and Read-at-Home plan;</li>
 *   <li>Deterministic BigDecimal / basis-point Early Warning System (ABC) scoring.</li>
 * </ul>
 */
public final class MichiganCounselingPack implements CounselingCompliancePack {

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal MAX_CREDITS = new BigDecimal("10.00");
    private static final BigDecimal SENIOR_MIN_CREDITS = new BigDecimal("16.00");
    private static final BigDecimal MDR_PROXIMITY_DAYS = new BigDecimal("7.00");

    private static final List<CareerPathwaySpec> PATHWAYS = List.of(
            new CareerPathwaySpec(
                    "arts_communication",
                    "Arts & Communication",
                    "Creative, performing, visual, literary, media, and journalism careers."),
            new CareerPathwaySpec(
                    "business_management_tech",
                    "Business, Management, Marketing & Technology",
                    "Business operations, finance, accounting, marketing, and information technology."),
            new CareerPathwaySpec(
                    "engineering_manufacturing",
                    "Engineering / Manufacturing & Industrial Technology",
                    "Engineering, architecture, construction, skilled trades, and advanced manufacturing."),
            new CareerPathwaySpec(
                    "health_sciences",
                    "Health Sciences",
                    "Medicine, nursing, allied health, therapy, dentistry, and biomedical research."),
            new CareerPathwaySpec(
                    "human_services",
                    "Human Services",
                    "Education, public safety, law, government, counseling, and social services."),
            new CareerPathwaySpec(
                    "natural_resources_agriscience",
                    "Natural Resources & Agriscience",
                    "Agriculture, environmental science, forestry, conservation, and veterinary science."));

    private static final Set<String> EDP_GRADES = Set.of("07", "08", "09", "10", "11", "12");

    private static final Map<String, BigDecimal> DEFAULT_MMC_CREDITS = Map.of(
            "ela", new BigDecimal("4.00"),
            "math", new BigDecimal("4.00"),
            "science", new BigDecimal("3.00"),
            "social_studies", new BigDecimal("3.00"),
            "world_language", new BigDecimal("2.00"),
            "vp_arts", new BigDecimal("1.00"),
            "pe_health", new BigDecimal("1.00"),
            "elective", new BigDecimal("4.00"));

    private static final Set<String> VALID_BASES = Set.of(
            BASIS_IEP_MODIFICATION,
            BASIS_TRANSFER_STUDENT,
            BASIS_ENRICHMENT_SUBSTITUTION,
            BASIS_ALGEBRA_II_MODIFICATION,
            BASIS_PE_HEALTH_CTE_SUBSTITUTION,
            BASIS_WORLD_LANGUAGE_CTE_SUBSTITUTION);

    private static final LiteracyInterventionSpec IRIP_SPEC = new LiteracyInterventionSpec(
            "Michigan Read by Grade Three (IRIP)",
            "MCL 380.1280f",
            Set.of("K", "01", "02", "03"),
            30,
            true,
            true,
            List.of("phonemic_awareness", "phonics", "fluency", "vocabulary", "comprehension"));

    @Override
    public List<CareerPathwaySpec> careerPathways() {
        return PATHWAYS;
    }

    @Override
    public Set<String> requiredEdpGrades() {
        return EDP_GRADES;
    }

    @Override
    public Optional<LiteracyInterventionSpec> earlyLiteracySpec() {
        return Optional.of(IRIP_SPEC);
    }

    @Override
    public PersonalCurriculumValidation validatePersonalCurriculum(PersonalCurriculumInput input) {
        Objects.requireNonNull(input, "input");
        String area = normalize(input.mmcRequirementArea());
        String basis = normalize(input.modificationBasis());
        BigDecimal requested = input.requiredCredits() == null
                ? null
                : input.requiredCredits().setScale(2, RoundingMode.HALF_UP);

        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        BigDecimal defaultCredits = DEFAULT_MMC_CREDITS.get(area);
        if (defaultCredits == null) {
            errors.add("Unknown Michigan Merit Curriculum area: " + input.mmcRequirementArea());
            return new PersonalCurriculumValidation(false, area, requested, ZERO, errors, warnings);
        }
        if (requested == null || requested.compareTo(ZERO) < 0 || requested.compareTo(MAX_CREDITS) > 0) {
            errors.add("Required credits must be between 0.00 and 10.00.");
            return new PersonalCurriculumValidation(false, area, requested, defaultCredits, errors, warnings);
        }
        if (!VALID_BASES.contains(basis)) {
            errors.add("Unsupported Personal Curriculum modification basis: " + input.modificationBasis());
            return new PersonalCurriculumValidation(false, area, requested, defaultCredits, errors, warnings);
        }
        if (BASIS_IEP_MODIFICATION.equals(basis) && !input.hasActiveIep()) {
            errors.add("An IEP modification basis requires an active IEP on file for the student.");
        }
        if (BASIS_TRANSFER_STUDENT.equals(basis) && !input.isTransferStudent()) {
            warnings.add("Verify out-of-state or nonpublic transfer documentation for a transfer-student Personal Curriculum.");
        }

        boolean iepOrTransfer = BASIS_IEP_MODIFICATION.equals(basis) || BASIS_TRANSFER_STUDENT.equals(basis);
        BigDecimal floor = computeStatutoryFloor(area, basis, iepOrTransfer, defaultCredits);

        switch (area) {
            case "ela" -> {
                if (requested.compareTo(floor) < 0) {
                    errors.add("MCL 380.1278b(5): English Language Arts cannot be reduced below 4.00 credits without an IEP modification or eligible transfer-student basis.");
                }
            }
            case "math" -> {
                if (requested.compareTo(floor) < 0) {
                    errors.add("MCL 380.1278b(5): Mathematics cannot be reduced below " + floor
                            + " credits under basis '" + basis + "' (3.50 minimum with Algebra II modification; lower requires IEP or transfer basis).");
                } else if (BASIS_ALGEBRA_II_MODIFICATION.equals(basis) && requested.compareTo(defaultCredits) < 0) {
                    warnings.add("Student must still complete at least 1.00 math or math-related credit during the final year of high school.");
                }
            }
            case "science" -> {
                if (requested.compareTo(floor) < 0) {
                    errors.add("MCL 380.1278b(5): Science cannot be reduced below 3.00 credits without an IEP modification or eligible transfer-student basis.");
                }
            }
            case "social_studies" -> {
                if (requested.compareTo(floor) < 0) {
                    errors.add("MCL 380.1278b(5): Social Studies cannot be reduced below " + floor
                            + " credits (minimum 2.00 including 0.50 Civics under enrichment substitution; lower requires IEP or transfer basis).");
                } else if (BASIS_ENRICHMENT_SUBSTITUTION.equals(basis) && requested.compareTo(defaultCredits) < 0) {
                    warnings.add("Civics (0.50 credit) remains mandatory and the exchanged credit must be replaced with additional ELA, Math, Science, World Language, or CTE.");
                }
            }
            case "world_language" -> {
                if (requested.compareTo(floor) < 0) {
                    errors.add("MCL 380.1278b(5): World Languages requires at least " + floor
                            + " credit under CTE/VP Arts substitution (lower requires IEP or transfer basis).");
                }
            }
            case "vp_arts" -> {
                if (requested.compareTo(floor) < 0) {
                    errors.add("MCL 380.1278b(5): Visual, Performing & Applied Arts reduction requires enrichment substitution, IEP modification, or transfer basis.");
                }
            }
            case "pe_health" -> {
                if (requested.compareTo(floor) < 0) {
                    errors.add("MCL 380.1278b(5): Physical Education & Health reduction requires enrichment or CTE substitution, IEP modification, or transfer basis.");
                }
            }
            default -> {
                // elective: any non-negative credit value within [0.00, 10.00] is allowed.
            }
        }

        return new PersonalCurriculumValidation(errors.isEmpty(), area, requested, floor, errors, warnings);
    }

    @Override
    public EwsEvaluation evaluateEws(EwsStudentInput input, EwsThresholdConfig rawConfig) {
        Objects.requireNonNull(input, "input");
        EwsThresholdConfig cfg = rawConfig == null ? EwsThresholdConfig.defaults() : rawConfig;
        List<String> reasons = new ArrayList<>();

        // A — Attendance
        String attendanceTier = RISK_ON_TRACK;
        if (input.absenceRateBps() >= cfg.chronicAbsenceHighBps()) {
            attendanceTier = maxTier(attendanceTier, RISK_HIGH);
            reasons.add("Chronic absence rate " + formatBps(input.absenceRateBps()) + " meets or exceeds high threshold.");
        } else if (input.absenceRateBps() >= cfg.chronicAbsenceModBps()) {
            attendanceTier = maxTier(attendanceTier, RISK_MODERATE);
            reasons.add("Absence rate " + formatBps(input.absenceRateBps()) + " meets moderate threshold.");
        }
        if (input.unexcusedStreakDays() >= Math.max(5, cfg.unexcusedStreakDays() + 2)) {
            attendanceTier = maxTier(attendanceTier, RISK_HIGH);
            reasons.add("Unexcused absence streak of " + input.unexcusedStreakDays() + " consecutive days.");
        } else if (input.unexcusedStreakDays() >= cfg.unexcusedStreakDays()) {
            attendanceTier = maxTier(attendanceTier, RISK_MODERATE);
            reasons.add("Unexcused absence streak of " + input.unexcusedStreakDays() + " days.");
        }
        if (input.tardies20d() >= cfg.tardyCount20d()) {
            attendanceTier = maxTier(attendanceTier, RISK_WATCH);
            reasons.add(input.tardies20d() + " tardies in the last 20 instructional days.");
        }

        // B — Behavior
        String behaviorTier = RISK_ON_TRACK;
        BigDecimal removalDays = input.removalDaysYtd() == null ? ZERO : input.removalDaysYtd();
        BigDecimal removalHigh = cfg.behaviorRemovalDaysHigh() == null ? new BigDecimal("1.00") : cfg.behaviorRemovalDaysHigh();
        if (input.majorIncidentCount() >= cfg.behaviorMajorHigh() || removalDays.compareTo(removalHigh) >= 0) {
            behaviorTier = maxTier(behaviorTier, RISK_HIGH);
            reasons.add("Behavior threshold triggered (" + input.majorIncidentCount() + " major, "
                    + removalDays.setScale(2, RoundingMode.HALF_UP) + " removal days).");
        } else if (input.majorIncidentCount() >= 1 || input.minorIncidentCount() >= 3) {
            behaviorTier = maxTier(behaviorTier, RISK_MODERATE);
            reasons.add("Behavior watch triggered (" + input.majorIncidentCount() + " major, "
                    + input.minorIncidentCount() + " minor).");
        }
        boolean mdrWarning = input.hasActiveIepOr504() && removalDays.compareTo(MDR_PROXIMITY_DAYS) >= 0;
        if (mdrWarning) {
            reasons.add("IDEA 10-day MDR proximity warning: " + removalDays.setScale(2, RoundingMode.HALF_UP) + " cumulative removal days.");
        }

        // C — Course Performance & MMC Pace
        String courseTier = RISK_ON_TRACK;
        if (input.failingCourseCount() >= cfg.failingCoursesHigh()) {
            courseTier = maxTier(courseTier, RISK_HIGH);
            reasons.add(input.failingCourseCount() + " current failing courses.");
        } else if (input.failingCourseCount() >= cfg.failingCoursesMod()) {
            courseTier = maxTier(courseTier, RISK_MODERATE);
            reasons.add(input.failingCourseCount() + " current failing course.");
        }
        if (input.currentGpa() != null && input.priorGpa() != null && cfg.gpaDropThreshold() != null) {
            BigDecimal drop = input.priorGpa().subtract(input.currentGpa());
            if (drop.compareTo(cfg.gpaDropThreshold()) >= 0) {
                courseTier = maxTier(courseTier, RISK_MODERATE);
                reasons.add("GPA dropped by " + drop.setScale(3, RoundingMode.HALF_UP) + " from prior term.");
            }
        }
        String mmc = normalize(input.mmcStatus());
        String normGrade = normalizeGrade(input.gradeLevel());
        if ("action_needed".equals(mmc)
                || ("12".equals(normGrade) && input.earnedCredits() != null && input.earnedCredits().compareTo(SENIOR_MIN_CREDITS) < 0)) {
            courseTier = maxTier(courseTier, RISK_HIGH);
            reasons.add("High school MMC graduation pace requires action.");
        } else if ("behind".equals(mmc)) {
            courseTier = maxTier(courseTier, RISK_MODERATE);
            reasons.add("High school MMC graduation pace is behind target.");
        }

        String composite = maxTier(maxTier(attendanceTier, behaviorTier), courseTier);
        return new EwsEvaluation(composite, attendanceTier, behaviorTier, courseTier, mdrWarning, reasons);
    }

    /** True when the given raw grade code (e.g. {@code K}, {@code 1}, {@code 03}) is in Michigan K-3 IRIP scope. */
    public static boolean isIripGrade(String rawGrade) {
        String g = normalizeGrade(rawGrade);
        return g != null && (g.equals("K") || g.equals("KG") || g.equals("01") || g.equals("02") || g.equals("03"));
    }

    /** Normalizes a grade level for consistent matching (e.g., {@code "7"} -> {@code "07"}, {@code "k"} -> {@code "K"}). */
    public static String normalizeGrade(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().toUpperCase(Locale.ROOT);
        if (s.length() == 1 && Character.isDigit(s.charAt(0))) {
            return "0" + s;
        }
        return s;
    }

    private static BigDecimal computeStatutoryFloor(
            String area, String basis, boolean iepOrTransfer, BigDecimal defaultCredits) {
        if (iepOrTransfer) {
            return ZERO;
        }
        return switch (area) {
            case "ela" -> defaultCredits;
            case "math" -> BASIS_ALGEBRA_II_MODIFICATION.equals(basis) ? new BigDecimal("3.50") : defaultCredits;
            case "science" -> defaultCredits;
            case "social_studies" -> BASIS_ENRICHMENT_SUBSTITUTION.equals(basis) ? new BigDecimal("2.00") : defaultCredits;
            case "world_language" -> BASIS_WORLD_LANGUAGE_CTE_SUBSTITUTION.equals(basis) ? new BigDecimal("1.00") : defaultCredits;
            case "vp_arts" -> BASIS_ENRICHMENT_SUBSTITUTION.equals(basis) ? ZERO : defaultCredits;
            case "pe_health" -> (BASIS_ENRICHMENT_SUBSTITUTION.equals(basis) || BASIS_PE_HEALTH_CTE_SUBSTITUTION.equals(basis))
                    ? ZERO : defaultCredits;
            case "elective" -> ZERO;
            default -> defaultCredits;
        };
    }

    private static String maxTier(String a, String b) {
        return tierRank(a) >= tierRank(b) ? a : b;
    }

    private static int tierRank(String tier) {
        return switch (tier) {
            case RISK_HIGH -> 3;
            case RISK_MODERATE -> 2;
            case RISK_WATCH -> 1;
            default -> 0;
        };
    }

    private static String formatBps(int bps) {
        return BigDecimal.valueOf(bps, 2).toPlainString() + "%";
    }

    private static String normalize(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
