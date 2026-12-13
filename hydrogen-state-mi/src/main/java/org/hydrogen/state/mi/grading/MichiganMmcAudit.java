package org.hydrogen.state.mi.grading;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAudit.AreaProgress;
import org.hydrogen.spi.grading.GraduationAudit.CoreShortfall;
import org.hydrogen.spi.grading.GraduationAudit.FailedCourse;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.GraduationAuditInput.Requirement;
import org.hydrogen.spi.grading.TranscriptEntry;

/**
 * Michigan Merit Curriculum 8-area graduation audit: Personal Curriculum overrides, core-to-elective spillover, pace
 * status, core shortfalls and unrecovered failures. Port of {@code Grading::MmcAudit} (l24-sis).
 */
public final class MichiganMmcAudit implements GraduationAuditor {

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final List<String> CORE_AREAS = List.of("ela", "math", "science", "social_studies");
    private static final BigDecimal CORE_SHORTFALL_TOLERANCE = new BigDecimal("1.00");
    private static final BigDecimal PACE_ACTION_TOLERANCE = new BigDecimal("2.00");
    private static final BigDecimal SENIOR_MINIMUM_CREDITS = new BigDecimal("16.00");
    private static final Map<String, BigDecimal> EXPECTED_TOTAL_BY_GRADE = Map.of(
            "09", new BigDecimal("0.00"), "10", new BigDecimal("5.00"),
            "11", new BigDecimal("10.50"), "12", new BigDecimal("16.00"));
    private static final Map<String, BigDecimal> EXPECTED_CORE_BY_GRADE = Map.of(
            "09", new BigDecimal("0.00"), "10", new BigDecimal("1.00"),
            "11", new BigDecimal("2.00"), "12", new BigDecimal("3.00"));

    /** The statutory defaults used when a district has not configured its own requirement rows. */
    public static List<Requirement> defaultRequirements() {
        return List.of(
                new Requirement("ela", "English Language Arts", new BigDecimal("4.00")),
                new Requirement("math", "Mathematics", new BigDecimal("4.00")),
                new Requirement("science", "Science", new BigDecimal("3.00")),
                new Requirement("social_studies", "Social Studies", new BigDecimal("3.00")),
                new Requirement("world_language", "World Languages", new BigDecimal("2.00")),
                new Requirement("vp_arts", "Visual, Performing & Applied Arts", new BigDecimal("1.00")),
                new Requirement("pe_health", "Physical Education & Health", new BigDecimal("1.00")),
                new Requirement("elective", "Electives", new BigDecimal("4.00")));
    }

    @Override
    public GraduationAudit audit(GraduationAuditInput input) {
        List<Requirement> requirements = input.requirements().isEmpty() ? defaultRequirements() : input.requirements();
        Map<String, CurriculumOverride> overrides = new HashMap<>();
        input.overrides().forEach(o -> overrides.put(o.area(), o));
        List<TranscriptEntry> entries = input.entries().stream().filter(TranscriptEntry::highSchoolCredit).toList();
        String grade = normaliseGrade(input.gradeLevel());

        Set<String> knownAreas = new HashSet<>();
        requirements.forEach(r -> knownAreas.add(r.area()));
        Map<String, BigDecimal> rawByArea = new HashMap<>();
        BigDecimal totalEarned = ZERO;
        for (TranscriptEntry entry : entries) {
            if (entry.retakeExcludedFromCredit() || entry.creditsEarned().signum() <= 0) {
                continue;
            }
            totalEarned = totalEarned.add(entry.creditsEarned());
            String area = entry.mmcRequirementArea() != null && !entry.mmcRequirementArea().isBlank()
                    && knownAreas.contains(entry.mmcRequirementArea()) ? entry.mmcRequirementArea() : "elective";
            rawByArea.merge(area, entry.creditsEarned(), BigDecimal::add);
        }

        BigDecimal spillover = ZERO;
        Map<String, AreaProgress> nonElective = new LinkedHashMap<>();
        for (Requirement req : requirements) {
            if (req.area().equals("elective")) {
                continue;
            }
            CurriculumOverride override = overrides.get(req.area());
            BigDecimal required = override != null ? override.requiredCredits() : req.requiredCredits();
            BigDecimal earned = rawByArea.getOrDefault(req.area(), ZERO);
            spillover = spillover.add(earned.subtract(required).max(ZERO));
            nonElective.put(req.area(), progress(req, earned, required, override));
        }

        List<AreaProgress> areas = new ArrayList<>();
        for (Requirement req : requirements) {
            if (req.area().equals("elective")) {
                CurriculumOverride override = overrides.get("elective");
                BigDecimal required = override != null ? override.requiredCredits() : req.requiredCredits();
                BigDecimal earned = rawByArea.getOrDefault("elective", ZERO).add(spillover);
                areas.add(progress(req, earned, required, override));
            } else {
                areas.add(nonElective.get(req.area()));
            }
        }

        BigDecimal totalRequired = areas.stream().map(AreaProgress::required).reduce(ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
        totalEarned = totalEarned.setScale(2, RoundingMode.HALF_UP);

        List<FailedCourse> failed = unrecoveredFailures(entries);
        List<CoreShortfall> shortfalls = coreShortfalls(areas, grade);
        String status = status(areas, totalEarned, totalRequired, grade, failed, shortfalls);
        return new GraduationAudit(status, totalEarned, totalRequired, areas, failed, shortfalls);
    }

    private static AreaProgress progress(Requirement req, BigDecimal earned, BigDecimal required, CurriculumOverride override) {
        BigDecimal remaining = required.subtract(earned).max(ZERO);
        return new AreaProgress(req.area(), req.label(), earned.setScale(2, RoundingMode.HALF_UP),
                required.setScale(2, RoundingMode.HALF_UP), remaining.setScale(2, RoundingMode.HALF_UP),
                remaining.signum() <= 0, override);
    }

    private static List<FailedCourse> unrecoveredFailures(List<TranscriptEntry> entries) {
        Set<String> passed = new HashSet<>();
        for (TranscriptEntry e : entries) {
            String code = normaliseCode(e.courseCode());
            if (e.creditsEarned().signum() > 0 && code != null) {
                passed.add(code);
            }
        }
        List<FailedCourse> failed = new ArrayList<>();
        for (TranscriptEntry e : entries) {
            if (e.creditsEarned().signum() <= 0 && e.countsInGpa()) {
                String code = normaliseCode(e.courseCode());
                if (code == null || !passed.contains(code)) {
                    failed.add(new FailedCourse(e.id(), e.courseCode(), e.courseTitle(), e.mark()));
                }
            }
        }
        return failed;
    }

    private static List<CoreShortfall> coreShortfalls(List<AreaProgress> areas, String grade) {
        BigDecimal expectedBase = grade == null ? ZERO : EXPECTED_CORE_BY_GRADE.getOrDefault(grade, ZERO);
        if (expectedBase.signum() <= 0) {
            return List.of();
        }
        Map<String, AreaProgress> byArea = new HashMap<>();
        areas.forEach(a -> byArea.put(a.area(), a));
        List<CoreShortfall> shortfalls = new ArrayList<>();
        for (String coreArea : CORE_AREAS) {
            AreaProgress p = byArea.get(coreArea);
            if (p == null) {
                continue;
            }
            BigDecimal expected = expectedBase.min(p.required());
            if (p.earned().compareTo(expected.subtract(CORE_SHORTFALL_TOLERANCE)) < 0) {
                shortfalls.add(new CoreShortfall(p.area(), p.label(), p.earned(), expected, p.required()));
            }
        }
        return shortfalls;
    }

    private static String status(List<AreaProgress> areas, BigDecimal totalEarned, BigDecimal totalRequired,
                                 String grade, List<FailedCourse> failed, List<CoreShortfall> shortfalls) {
        if (areas.stream().allMatch(AreaProgress::met) && totalEarned.compareTo(totalRequired) >= 0) {
            return GraduationAudit.Status.MET;
        }
        BigDecimal expectedTotal = grade == null ? ZERO : EXPECTED_TOTAL_BY_GRADE.getOrDefault(grade, ZERO);
        if (("12".equals(grade) && totalEarned.compareTo(SENIOR_MINIMUM_CREDITS) < 0)
                || totalEarned.compareTo(expectedTotal.subtract(PACE_ACTION_TOLERANCE)) < 0
                || !shortfalls.isEmpty() || !failed.isEmpty()) {
            return GraduationAudit.Status.ACTION_NEEDED;
        }
        return totalEarned.compareTo(expectedTotal) < 0 ? GraduationAudit.Status.BEHIND : GraduationAudit.Status.ON_TRACK;
    }

    private static String normaliseGrade(String raw) {
        if (raw == null || raw.strip().isEmpty()) {
            return null;
        }
        String grade = raw.strip();
        return grade.matches("\\d") ? "0" + grade : grade;
    }

    private static String normaliseCode(String code) {
        if (code == null) {
            return null;
        }
        String normalised = code.strip().toUpperCase(Locale.ROOT);
        return normalised.isEmpty() ? null : normalised;
    }
}
