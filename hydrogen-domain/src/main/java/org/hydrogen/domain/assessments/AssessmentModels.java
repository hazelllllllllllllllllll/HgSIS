package org.hydrogen.domain.assessments;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Domain models, permission constants, enums, and DTOs for the Longitudinal Assessment Repository
 * and Michigan Read by Grade Three (RBG3) IRIP Alert Engine ({@code V058}).
 */
public final class AssessmentModels {

    public static final String PERM_ASSESSMENTS_VIEW = "assessments.view";
    public static final String PERM_ASSESSMENTS_MANAGE = "assessments.manage";

    private AssessmentModels() {}

    /** Supported state summative and district benchmark assessment families. */
    public enum AssessmentFamily {
        M_STEP("m_step", "M-STEP"),
        PSAT_SAT("psat_sat", "PSAT / SAT"),
        MI_ACCESS("mi_access", "MI-Access"),
        WIDA_ACCESS("wida_access", "WIDA ACCESS"),
        NWEA_MAP("nwea_map", "NWEA MAP"),
        I_READY("i_ready", "i-Ready"),
        DIBELS("dibels", "DIBELS"),
        LOCAL_BENCHMARK("local_benchmark", "Local Benchmark");

        private final String dbValue;
        private final String displayLabel;

        AssessmentFamily(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public static AssessmentFamily fromDbValue(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("Assessment family is required.");
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT)
                    .replace('-', '_')
                    .replace('/', '_')
                    .replace(' ', '_');
            while (normalized.contains("__")) {
                normalized = normalized.replace("__", "_");
            }
            for (AssessmentFamily family : values()) {
                if (family.dbValue.equals(normalized) || family.name().equalsIgnoreCase(normalized)) {
                    return family;
                }
            }
            return switch (normalized) {
                case "mstep" -> M_STEP;
                case "psat", "sat", "psatsat" -> PSAT_SAT;
                case "miaccess" -> MI_ACCESS;
                case "wida", "widaaccess" -> WIDA_ACCESS;
                case "nwea", "map", "nweamap" -> NWEA_MAP;
                case "iready" -> I_READY;
                case "dibels8", "dibels_8", "acadience" -> DIBELS;
                case "local", "benchmark" -> LOCAL_BENCHMARK;
                default -> throw new IllegalArgumentException("Unknown assessment family: " + value);
            };
        }
    }

    /** Normalized four-band proficiency scale across state and benchmark assessments. */
    public enum ProficiencyLevel {
        ADVANCED("advanced", "Advanced"),
        PROFICIENT("proficient", "Proficient"),
        PARTIALLY_PROFICIENT("partially_proficient", "Partially Proficient"),
        NOT_PROFICIENT("not_proficient", "Not Proficient");

        private final String dbValue;
        private final String displayLabel;

        ProficiencyLevel(String dbValue, String displayLabel) {
            this.dbValue = dbValue;
            this.displayLabel = displayLabel;
        }

        public String dbValue() {
            return dbValue;
        }

        public String displayLabel() {
            return displayLabel;
        }

        public boolean isProficientOrAbove() {
            return this == ADVANCED || this == PROFICIENT;
        }

        public static ProficiencyLevel fromDbValue(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("Proficiency level is required.");
            }
            String normalized = value.trim().toLowerCase(Locale.ROOT)
                    .replace('-', '_')
                    .replace(' ', '_');
            while (normalized.contains("__")) {
                normalized = normalized.replace("__", "_");
            }
            for (ProficiencyLevel level : values()) {
                if (level.dbValue.equals(normalized) || level.name().equalsIgnoreCase(normalized)) {
                    return level;
                }
            }
            throw new IllegalArgumentException("Unknown proficiency level: " + value);
        }
    }

    public record SchoolOption(
            long id,
            String code,
            String name) {}

    public record AssessmentScoreRow(
            long id,
            long studentId,
            String studentName,
            String localId,
            long schoolId,
            String schoolName,
            String gradeTested,
            String assessmentFamily,
            String familyLabel,
            String subjectArea,
            String administrationWindow,
            LocalDate administeredOn,
            BigDecimal scaleScore,
            Integer percentile,
            String proficiencyLevel,
            String proficiencyLabel,
            Integer growthPercentile,
            Integer lexileScore,
            boolean rbg3Flagged,
            Long linkedIripPlanId,
            String notes,
            boolean isMdeApprovedDyslexiaScreener,
            boolean dyslexiaRiskFlagged,
            String subskillScoresJson) {

        /** Backwards-compatible constructor prior to PA 146/147 dyslexia fields ({@code V073}). */
        public AssessmentScoreRow(
                long id,
                long studentId,
                String studentName,
                String localId,
                long schoolId,
                String schoolName,
                String gradeTested,
                String assessmentFamily,
                String familyLabel,
                String subjectArea,
                String administrationWindow,
                LocalDate administeredOn,
                BigDecimal scaleScore,
                Integer percentile,
                String proficiencyLevel,
                String proficiencyLabel,
                Integer growthPercentile,
                Integer lexileScore,
                boolean rbg3Flagged,
                Long linkedIripPlanId,
                String notes) {
            this(id, studentId, studentName, localId, schoolId, schoolName, gradeTested,
                    assessmentFamily, familyLabel, subjectArea, administrationWindow, administeredOn,
                    scaleScore, percentile, proficiencyLevel, proficiencyLabel, growthPercentile,
                    lexileScore, rbg3Flagged, linkedIripPlanId, notes, false, false, null);
        }
    }

    public record Rbg3AlertRow(
            long assessmentId,
            long studentId,
            String studentName,
            String localId,
            long schoolId,
            String schoolName,
            String gradeLevel,
            String familyLabel,
            String subjectArea,
            LocalDate administeredOn,
            BigDecimal scaleScore,
            Integer percentile,
            String proficiencyLabel,
            boolean hasActiveIrip,
            Long activeIripPlanId) {}

    public record FamilyProficiencySummary(
            String familyDbValue,
            String familyLabel,
            int totalCount,
            int advancedCount,
            int proficientCount,
            int partiallyProficientCount,
            int notProficientCount,
            BigDecimal proficientPct) {}

    public record AssessmentImportBatchRow(
            long id,
            String assessmentFamily,
            String familyLabel,
            String fileName,
            String status,
            int totalRows,
            int importedRows,
            int skippedRows,
            int rbg3AlertsTriggered,
            String uploadedByName,
            Instant createdAt) {}

    public record AssessmentDashboard(
            List<SchoolOption> schools,
            List<FamilyProficiencySummary> familySummaries,
            List<Rbg3AlertRow> rbg3Alerts,
            List<AssessmentScoreRow> scores,
            List<AssessmentImportBatchRow> recentBatches,
            int totalScores,
            int openRbg3AlertsCount,
            BigDecimal overallProficientPct,
            boolean canManage) {

        public AssessmentDashboard {
            schools = schools == null ? List.of() : List.copyOf(schools);
            familySummaries = familySummaries == null ? List.of() : List.copyOf(familySummaries);
            rbg3Alerts = rbg3Alerts == null ? List.of() : List.copyOf(rbg3Alerts);
            scores = scores == null ? List.of() : List.copyOf(scores);
            recentBatches = recentBatches == null ? List.of() : List.copyOf(recentBatches);
            overallProficientPct = overallProficientPct == null ? BigDecimal.ZERO : overallProficientPct;
        }
    }

    public record StudentAssessmentProfile(
            long studentId,
            String studentName,
            String localId,
            String gradeLevel,
            List<AssessmentScoreRow> scores,
            Map<String, List<AssessmentScoreRow>> scoresByFamily,
            boolean hasOpenRbg3Alert,
            boolean hasActiveIrip,
            boolean canManage) {

        public StudentAssessmentProfile {
            scores = scores == null ? List.of() : List.copyOf(scores);
            if (scoresByFamily == null || scoresByFamily.isEmpty()) {
                scoresByFamily = Map.of();
            } else {
                Map<String, List<AssessmentScoreRow>> copy = new LinkedHashMap<>();
                for (Map.Entry<String, List<AssessmentScoreRow>> entry : scoresByFamily.entrySet()) {
                    copy.put(entry.getKey(), entry.getValue() == null ? List.of() : List.copyOf(entry.getValue()));
                }
                scoresByFamily = Collections.unmodifiableMap(copy);
            }
        }
    }

    public record RecordAssessmentCommand(
            long studentId,
            String assessmentFamily,
            String subjectArea,
            String administrationWindow,
            LocalDate administeredOn,
            String gradeTested,
            BigDecimal scaleScore,
            Integer percentile,
            String proficiencyLevel,
            Integer growthPercentile,
            Integer lexileScore,
            String notes,
            boolean isMdeApprovedDyslexiaScreener,
            boolean dyslexiaRiskFlagged,
            String subskillScoresJson) {

        /** Backwards-compatible constructor prior to PA 146/147 dyslexia fields ({@code V073}). */
        public RecordAssessmentCommand(
                long studentId,
                String assessmentFamily,
                String subjectArea,
                String administrationWindow,
                LocalDate administeredOn,
                String gradeTested,
                BigDecimal scaleScore,
                Integer percentile,
                String proficiencyLevel,
                Integer growthPercentile,
                Integer lexileScore,
                String notes) {
            this(studentId, assessmentFamily, subjectArea, administrationWindow, administeredOn,
                    gradeTested, scaleScore, percentile, proficiencyLevel, growthPercentile,
                    lexileScore, notes, false, false, null);
        }
    }

    /**
     * Active K-3 student lacking a fall literacy/dyslexia screening within Michigan's 30-school-day
     * statutory screening period ({@code MCL 380.1280f(2)}).
     */
    public record UnscreenedK3StudentRow(
            long studentId,
            String studentName,
            String localId,
            long schoolId,
            String schoolName,
            String gradeLevel,
            LocalDate enrollmentStartDate,
            int schoolDaysElapsed,
            LocalDate screeningDueOn,
            boolean overdue) {}

    /**
     * Collaborative sign-off status for a Michigan Read by Grade Three IRIP plan ({@code MCL 380.1280f(3)}).
     */
    public record IripSignOffView(
            long iripPlanId,
            long studentId,
            LocalDate teacherSignedOn,
            LocalDate principalSignedOn,
            LocalDate parentSignedOn,
            String structuredLiteracyFocus,
            boolean fullySigned) {}

    public record AssessmentImportResult(
            long batchId,
            String fileName,
            String familyLabel,
            boolean dryRun,
            int totalRows,
            int matchedRows,
            int importedRows,
            int skippedRows,
            int rbg3AlertsTriggered,
            List<String> previewErrors) {

        public AssessmentImportResult {
            previewErrors = previewErrors == null ? List.of() : List.copyOf(previewErrors);
        }
    }
}
