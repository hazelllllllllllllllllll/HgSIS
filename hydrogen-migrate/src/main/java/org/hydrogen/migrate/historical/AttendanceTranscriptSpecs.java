package org.hydrogen.migrate.historical;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Pure-JVM {@link HistoricalRowSpec} definitions for historical attendance ({@code ATTENDANCE_DAILY},
 * {@code ATTENDANCE_PERIOD}) and academic history ({@code TRANSCRIPT_HISTORY}, {@code TERM_MARKS}).
 *
 * <p>All numeric validations use exact {@link BigDecimal} arithmetic (zero binary floating point), all dates
 * are validated strictly, and all {@link HistoricalRowSpec.RowFinding} messages are strictly PII-free.
 */
public final class AttendanceTranscriptSpecs {

    /** Allowed {@code dbo.daily_attendances.daily_status} values ({@code V007}). */
    public static final Set<String> DAILY_STATUSES = Set.of(
            "present",
            "half_day_present",
            "absent_excused",
            "absent_unexcused",
            "tardy",
            "not_in_session");

    /** Allowed {@code dbo.transcript_entries.course_level} values ({@code V009}). */
    public static final Set<String> COURSE_LEVELS = Set.of(
            "regular",
            "honors",
            "ap",
            "ib",
            "dual_enrollment",
            "credit_recovery");

    /** Allowed {@code dbo.transcript_entries.mmc_sub_requirement} values ({@code V069}). */
    public static final Set<String> MMC_SUB_REQUIREMENTS = Set.of(
            "algebra_1",
            "geometry",
            "algebra_2",
            "grade_12_math",
            "biology",
            "chemistry_or_physics",
            "us_history",
            "world_history",
            "civics",
            "economics",
            "personal_finance",
            "online_learning_experience");

    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final BigDecimal ONE = BigDecimal.ONE;
    private static final BigDecimal MAX_GPA_POINTS = new BigDecimal("10.000");
    private static final BigDecimal MAX_PERCENTAGE = new BigDecimal("100.000");
    private static final BigDecimal MAX_CREDITS = new BigDecimal("999.99");
    private static final int MAX_MINUTES_PER_DAY = 1440;

    private static final HistoricalRowSpec ATTENDANCE_DAILY_SPEC = new AttendanceDailySpec();
    private static final HistoricalRowSpec ATTENDANCE_PERIOD_SPEC = new AttendancePeriodSpec();
    private static final HistoricalRowSpec TRANSCRIPT_HISTORY_SPEC = new TranscriptHistorySpec();
    private static final HistoricalRowSpec TERM_MARKS_SPEC = new TermMarksSpec();

    private static final List<HistoricalRowSpec> ALL_SPECS = List.of(
            ATTENDANCE_DAILY_SPEC,
            ATTENDANCE_PERIOD_SPEC,
            TRANSCRIPT_HISTORY_SPEC,
            TERM_MARKS_SPEC);

    private AttendanceTranscriptSpecs() {}

    /** Specification for {@link HistoricalDomain#ATTENDANCE_DAILY} ({@code dbo.daily_attendances}). */
    public static HistoricalRowSpec attendanceDailySpec() {
        return ATTENDANCE_DAILY_SPEC;
    }

    /** Specification for {@link HistoricalDomain#ATTENDANCE_PERIOD} ({@code dbo.attendance_records}). */
    public static HistoricalRowSpec attendancePeriodSpec() {
        return ATTENDANCE_PERIOD_SPEC;
    }

    /** Specification for {@link HistoricalDomain#TRANSCRIPT_HISTORY} ({@code dbo.transcript_entries}). */
    public static HistoricalRowSpec transcriptHistorySpec() {
        return TRANSCRIPT_HISTORY_SPEC;
    }

    /** Specification for {@link HistoricalDomain#TERM_MARKS} ({@code dbo.term_marks}). */
    public static HistoricalRowSpec termMarksSpec() {
        return TERM_MARKS_SPEC;
    }

    /** All four historical attendance and transcript/term-mark specifications in canonical order. */
    public static List<HistoricalRowSpec> allSpecs() {
        return ALL_SPECS;
    }

    /**
     * Normalizes a valid school year string ({@code YYYY-YYYY} or {@code YYYY-YY}) into canonical
     * {@code YYYY-YYYY} form, or returns {@code ""} if invalid.
     */
    public static String canonicalSchoolYear(String raw) {
        if (!HistoricalRowSpec.isValidSchoolYear(raw)) {
            return "";
        }
        String trimmed = raw.strip();
        if (trimmed.length() == 9) {
            return trimmed;
        }
        int start = Integer.parseInt(trimmed.substring(0, 4));
        return start + "-" + (start + 1);
    }

    /**
     * Converts a canonical {@code YYYY-YYYY} (or valid {@code YYYY-YY}) school year into short
     * {@code YYYY-YY} form (e.g. {@code 2024-2025} -> {@code 2024-25}), or returns {@code ""} if invalid.
     */
    public static String shortSchoolYear(String raw) {
        String full = canonicalSchoolYear(raw);
        if (full.isEmpty()) {
            return "";
        }
        return full.substring(0, 5) + full.substring(7, 9);
    }

    // ---- 1. ATTENDANCE_DAILY ---------------------------------------------------------------------------

    private static final class AttendanceDailySpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED = List.of(
                "student_sis_id",
                "attendance_date",
                "daily_status",
                "attendance_ratio");

        private static final List<String> OPTIONAL = List.of(
                "school_code",
                "minutes_present",
                "minutes_scheduled");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.ATTENDANCE_DAILY;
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
        public String naturalKey(Map<String, String> row) {
            String sisId = HistoricalRowSpec.field(row, "student_sis_id");
            String isoDate = HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "attendance_date"))
                    .map(LocalDate::toString)
                    .orElse("");
            return HistoricalRowSpec.joinKeyParts(sisId, isoDate);
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            validateRequiredString(findings, row, "student_sis_id", 32);
            validateOptionalLength(findings, row, "school_code", 200);

            String rawDate = HistoricalRowSpec.field(row, "attendance_date");
            if (rawDate.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "attendance_date", "attendance_date is required"));
            } else if (HistoricalRowSpec.parseDate(rawDate).isEmpty()) {
                findings.add(RowFinding.error("INVALID_DATE", "attendance_date",
                        "attendance_date must be a valid calendar date"));
            }

            String rawStatus = HistoricalRowSpec.field(row, "daily_status");
            String normalizedStatus = rawStatus.toLowerCase(Locale.ROOT);
            if (rawStatus.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "daily_status", "daily_status is required"));
            } else if (!DAILY_STATUSES.contains(normalizedStatus)) {
                findings.add(RowFinding.error("INVALID_DAILY_STATUS", "daily_status",
                        "daily_status is not an allowed daily attendance status"));
            }

            Optional<BigDecimal> ratioOpt = validateRequiredDecimal(
                    findings, row, "attendance_ratio", 4, ZERO, ONE);

            Optional<Integer> minutesPresent = validateOptionalInt(
                    findings, row, "minutes_present", 0, MAX_MINUTES_PER_DAY);
            Optional<Integer> minutesScheduled = validateOptionalInt(
                    findings, row, "minutes_scheduled", 0, MAX_MINUTES_PER_DAY);

            if (minutesPresent.isPresent() && minutesScheduled.isPresent()
                    && minutesScheduled.get() > 0 && minutesPresent.get() > minutesScheduled.get()) {
                findings.add(RowFinding.warning("MINUTES_EXCEED_SCHEDULED", "minutes_present",
                        "minutes_present exceeds minutes_scheduled"));
            }

            if (ratioOpt.isPresent() && DAILY_STATUSES.contains(normalizedStatus)) {
                BigDecimal ratio = ratioOpt.get();
                if ("present".equals(normalizedStatus) && ratio.compareTo(ZERO) == 0) {
                    findings.add(RowFinding.warning("ZERO_RATIO_PRESENT", "attendance_ratio",
                            "present daily_status has zero attendance_ratio"));
                } else if (("absent_excused".equals(normalizedStatus) || "absent_unexcused".equals(normalizedStatus))
                        && ratio.compareTo(ZERO) > 0) {
                    findings.add(RowFinding.warning("NONZERO_RATIO_ABSENT", "attendance_ratio",
                            "absent daily_status has positive attendance_ratio"));
                }
            }

            return findings;
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> out = baseSortedNonBlank(row);
            canonicalizeDateField(out, "attendance_date");
            canonicalizeLowerField(out, "daily_status");
            canonicalizeFixedScaleDecimal(out, "attendance_ratio", 4);
            canonicalizeIntField(out, "minutes_present");
            canonicalizeIntField(out, "minutes_scheduled");
            return Map.copyOf(out);
        }
    }

    // ---- 2. ATTENDANCE_PERIOD --------------------------------------------------------------------------

    private static final class AttendancePeriodSpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED = List.of(
                "student_sis_id",
                "school_year",
                "course_code",
                "section_number",
                "attendance_date",
                "attendance_code");

        private static final List<String> OPTIONAL = List.of(
                "school_code",
                "section_id",
                "minutes_present",
                "minutes_possible",
                "comment");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.ATTENDANCE_PERIOD;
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
        public String naturalKey(Map<String, String> row) {
            String sisId = HistoricalRowSpec.field(row, "student_sis_id");
            String isoDate = HistoricalRowSpec.parseDate(HistoricalRowSpec.field(row, "attendance_date"))
                    .map(LocalDate::toString)
                    .orElse("");
            String rawSectionId = HistoricalRowSpec.field(row, "section_id");
            if (!rawSectionId.isEmpty()) {
                Optional<Long> parsedSectionId = parsePositiveLong(rawSectionId);
                if (parsedSectionId.isPresent()) {
                    return HistoricalRowSpec.joinKeyParts(sisId, "sid:" + parsedSectionId.get(), isoDate);
                }
                return "";
            }
            String year = canonicalSchoolYear(HistoricalRowSpec.field(row, "school_year"));
            String courseCode = HistoricalRowSpec.field(row, "course_code");
            String sectionNumber = HistoricalRowSpec.field(row, "section_number");
            String base = HistoricalRowSpec.joinKeyParts(sisId, year, courseCode, sectionNumber, isoDate);
            if (base.isEmpty()) {
                return "";
            }
            String schoolCode = HistoricalRowSpec.field(row, "school_code");
            if (!schoolCode.isEmpty()) {
                return base + "|sc=" + HistoricalRowSpec.normalizeKeyPart(schoolCode);
            }
            return base;
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            validateRequiredString(findings, row, "student_sis_id", 32);
            validateRequiredSchoolYear(findings, row);
            validateRequiredString(findings, row, "course_code", 40);
            validateRequiredString(findings, row, "section_number", 24);
            validateRequiredString(findings, row, "attendance_code", 16);

            String rawDate = HistoricalRowSpec.field(row, "attendance_date");
            if (rawDate.isEmpty()) {
                findings.add(RowFinding.error("MISSING_VALUE", "attendance_date", "attendance_date is required"));
            } else if (HistoricalRowSpec.parseDate(rawDate).isEmpty()) {
                findings.add(RowFinding.error("INVALID_DATE", "attendance_date",
                        "attendance_date must be a valid calendar date"));
            }

            validateOptionalLength(findings, row, "school_code", 200);
            validateOptionalPositiveLong(findings, row, "section_id");
            validateOptionalLength(findings, row, "comment", 400);

            Optional<Integer> minutesPresent = validateOptionalInt(
                    findings, row, "minutes_present", 0, MAX_MINUTES_PER_DAY);
            Optional<Integer> minutesPossible = validateOptionalInt(
                    findings, row, "minutes_possible", 0, MAX_MINUTES_PER_DAY);

            if (minutesPresent.isPresent() && minutesPossible.isPresent()
                    && minutesPresent.get() > minutesPossible.get()) {
                findings.add(RowFinding.error("MINUTES_EXCEED_POSSIBLE", "minutes_present",
                        "minutes_present must not exceed minutes_possible"));
            }

            return findings;
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> out = baseSortedNonBlank(row);
            canonicalizeSchoolYearField(out, "school_year");
            canonicalizeDateField(out, "attendance_date");
            String code = out.get("attendance_code");
            if (code != null && !code.isEmpty()) {
                out.put("attendance_code", code.toUpperCase(Locale.ROOT));
            }
            canonicalizeLongField(out, "section_id");
            canonicalizeIntField(out, "minutes_present");
            canonicalizeIntField(out, "minutes_possible");
            return Map.copyOf(out);
        }
    }

    // ---- 3. TRANSCRIPT_HISTORY -------------------------------------------------------------------------

    private static final class TranscriptHistorySpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED = List.of(
                "student_sis_id",
                "school_year",
                "course_code",
                "course_title",
                "term_label",
                "letter_grade",
                "credits_attempted",
                "credits_earned",
                "gpa_points");

        private static final List<String> OPTIONAL = List.of(
                "school_code",
                "sced_code",
                "subject_area",
                "grade_level",
                "percentage",
                "weighted_gpa_points",
                "course_level",
                "is_transfer",
                "transfer_school_name",
                "retake_excluded",
                "mmc_sub_requirement");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.TRANSCRIPT_HISTORY;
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
        public String naturalKey(Map<String, String> row) {
            String sisId = HistoricalRowSpec.field(row, "student_sis_id");
            String year = canonicalSchoolYear(HistoricalRowSpec.field(row, "school_year"));
            String courseCode = HistoricalRowSpec.field(row, "course_code");
            String termLabel = HistoricalRowSpec.field(row, "term_label");
            return HistoricalRowSpec.joinKeyParts(sisId, year, courseCode, termLabel);
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            validateRequiredString(findings, row, "student_sis_id", 32);
            validateRequiredSchoolYear(findings, row);
            validateRequiredString(findings, row, "course_code", 40);
            validateRequiredString(findings, row, "course_title", 160);
            validateRequiredString(findings, row, "term_label", 50);
            validateRequiredString(findings, row, "letter_grade", 10);

            validateOptionalLength(findings, row, "school_code", 200);
            validateOptionalLength(findings, row, "sced_code", 20);
            validateOptionalLength(findings, row, "subject_area", 40);
            validateOptionalLength(findings, row, "grade_level", 10);
            validateOptionalLength(findings, row, "transfer_school_name", 200);

            Optional<BigDecimal> creditsAttempted = validateRequiredDecimal(
                    findings, row, "credits_attempted", 2, ZERO, MAX_CREDITS);
            Optional<BigDecimal> creditsEarned = validateRequiredDecimal(
                    findings, row, "credits_earned", 2, ZERO, MAX_CREDITS);

            if (creditsAttempted.isPresent() && creditsEarned.isPresent()
                    && creditsEarned.get().compareTo(creditsAttempted.get()) > 0) {
                findings.add(RowFinding.error("CREDITS_EARNED_EXCEEDS_ATTEMPTED", "credits_earned",
                        "credits_earned must not exceed credits_attempted"));
            }

            Optional<BigDecimal> gpaPoints = validateRequiredDecimal(
                    findings, row, "gpa_points", 3, ZERO, MAX_GPA_POINTS);
            Optional<BigDecimal> weightedGpaPoints = validateOptionalDecimal(
                    findings, row, "weighted_gpa_points", 3, ZERO, MAX_GPA_POINTS);

            if (gpaPoints.isPresent() && weightedGpaPoints.isPresent()
                    && weightedGpaPoints.get().compareTo(gpaPoints.get()) < 0) {
                findings.add(RowFinding.warning("WEIGHTED_BELOW_UNWEIGHTED", "weighted_gpa_points",
                        "weighted_gpa_points is less than gpa_points"));
            }

            validateOptionalDecimal(findings, row, "percentage", 3, ZERO, MAX_PERCENTAGE);

            String rawCourseLevel = HistoricalRowSpec.field(row, "course_level");
            if (!rawCourseLevel.isEmpty()
                    && !COURSE_LEVELS.contains(rawCourseLevel.toLowerCase(Locale.ROOT))) {
                findings.add(RowFinding.error("INVALID_COURSE_LEVEL", "course_level",
                        "course_level is not an allowed transcript course level"));
            }

            Optional<Boolean> isTransfer = validateOptionalBoolean(findings, row, "is_transfer");
            validateOptionalBoolean(findings, row, "retake_excluded");

            String transferSchoolName = HistoricalRowSpec.field(row, "transfer_school_name");
            if (isTransfer.isPresent() && isTransfer.get() && transferSchoolName.isEmpty()) {
                findings.add(RowFinding.warning("MISSING_TRANSFER_SCHOOL", "transfer_school_name",
                        "transfer_school_name should be supplied when is_transfer is true"));
            } else if (!transferSchoolName.isEmpty() && isTransfer.isPresent() && !isTransfer.get()) {
                findings.add(RowFinding.warning("TRANSFER_SCHOOL_WITHOUT_FLAG", "is_transfer",
                        "transfer_school_name is populated while is_transfer is false"));
            }

            String rawMmc = HistoricalRowSpec.field(row, "mmc_sub_requirement");
            if (!rawMmc.isEmpty()
                    && !MMC_SUB_REQUIREMENTS.contains(rawMmc.toLowerCase(Locale.ROOT))) {
                findings.add(RowFinding.error("INVALID_MMC_SUB_REQUIREMENT", "mmc_sub_requirement",
                        "mmc_sub_requirement is not a recognized graduation sub-requirement"));
            }

            return findings;
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> out = baseSortedNonBlank(row);
            canonicalizeSchoolYearField(out, "school_year");
            canonicalizeFixedScaleDecimal(out, "credits_attempted", 2);
            canonicalizeFixedScaleDecimal(out, "credits_earned", 2);
            canonicalizeFixedScaleDecimal(out, "gpa_points", 3);
            canonicalizeFixedScaleDecimal(out, "weighted_gpa_points", 3);
            canonicalizeFixedScaleDecimal(out, "percentage", 3);
            canonicalizeLowerField(out, "course_level");
            canonicalizeLowerField(out, "mmc_sub_requirement");
            canonicalizeBooleanField(out, "is_transfer");
            canonicalizeBooleanField(out, "retake_excluded");
            return Map.copyOf(out);
        }
    }

    // ---- 4. TERM_MARKS ---------------------------------------------------------------------------------

    private static final class TermMarksSpec implements HistoricalRowSpec {

        private static final List<String> REQUIRED = List.of(
                "student_sis_id",
                "school_year",
                "course_code",
                "section_number",
                "grading_period_code",
                "letter_grade");

        private static final List<String> OPTIONAL = List.of(
                "school_code",
                "section_id",
                "percentage",
                "gpa_points",
                "credits_attempted",
                "credits_earned",
                "comment");

        @Override
        public HistoricalDomain domain() {
            return HistoricalDomain.TERM_MARKS;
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
        public String naturalKey(Map<String, String> row) {
            String sisId = HistoricalRowSpec.field(row, "student_sis_id");
            String gpCode = HistoricalRowSpec.field(row, "grading_period_code");
            String rawSectionId = HistoricalRowSpec.field(row, "section_id");
            if (!rawSectionId.isEmpty()) {
                Optional<Long> parsedSectionId = parsePositiveLong(rawSectionId);
                if (parsedSectionId.isPresent()) {
                    return HistoricalRowSpec.joinKeyParts(sisId, "sid:" + parsedSectionId.get(), gpCode);
                }
                return "";
            }
            String year = canonicalSchoolYear(HistoricalRowSpec.field(row, "school_year"));
            String courseCode = HistoricalRowSpec.field(row, "course_code");
            String sectionNumber = HistoricalRowSpec.field(row, "section_number");
            String base = HistoricalRowSpec.joinKeyParts(sisId, year, courseCode, sectionNumber, gpCode);
            if (base.isEmpty()) {
                return "";
            }
            String schoolCode = HistoricalRowSpec.field(row, "school_code");
            if (!schoolCode.isEmpty()) {
                return base + "|sc=" + HistoricalRowSpec.normalizeKeyPart(schoolCode);
            }
            return base;
        }

        @Override
        public List<RowFinding> validateRow(int lineNumber, Map<String, String> row) {
            List<RowFinding> findings = new ArrayList<>();

            validateRequiredString(findings, row, "student_sis_id", 32);
            validateRequiredSchoolYear(findings, row);
            validateRequiredString(findings, row, "course_code", 40);
            validateRequiredString(findings, row, "section_number", 24);
            validateRequiredString(findings, row, "grading_period_code", 20);

            validateOptionalLength(findings, row, "school_code", 200);
            validateOptionalPositiveLong(findings, row, "section_id");
            validateOptionalLength(findings, row, "comment", 1000);

            String letterGrade = HistoricalRowSpec.field(row, "letter_grade");
            String rawPercentage = HistoricalRowSpec.field(row, "percentage");
            if (letterGrade.isEmpty() && rawPercentage.isEmpty()) {
                findings.add(RowFinding.error("MISSING_MARK_VALUE", "letter_grade",
                        "At least one of letter_grade or percentage is required"));
            } else if (letterGrade.length() > 10) {
                findings.add(RowFinding.error("MAX_LENGTH_EXCEEDED", "letter_grade",
                        "letter_grade exceeds maximum length of 10 characters"));
            }

            validateOptionalDecimal(findings, row, "percentage", 3, ZERO, MAX_PERCENTAGE);
            validateOptionalDecimal(findings, row, "gpa_points", 3, ZERO, MAX_GPA_POINTS);

            Optional<BigDecimal> creditsAttempted = validateOptionalDecimal(
                    findings, row, "credits_attempted", 2, ZERO, MAX_CREDITS);
            Optional<BigDecimal> creditsEarned = validateOptionalDecimal(
                    findings, row, "credits_earned", 2, ZERO, MAX_CREDITS);

            BigDecimal effectiveAttempted = creditsAttempted.orElse(ZERO);
            if ((HistoricalRowSpec.field(row, "credits_attempted").isEmpty() || creditsAttempted.isPresent())
                    && creditsEarned.isPresent()
                    && creditsEarned.get().compareTo(effectiveAttempted) > 0) {
                findings.add(RowFinding.error("CREDITS_EARNED_EXCEEDS_ATTEMPTED", "credits_earned",
                        "credits_earned must not exceed credits_attempted"));
            }

            return findings;
        }

        @Override
        public Map<String, String> canonicalizeRow(Map<String, String> row) {
            Map<String, String> out = baseSortedNonBlank(row);
            canonicalizeSchoolYearField(out, "school_year");
            canonicalizeLongField(out, "section_id");
            canonicalizeFixedScaleDecimal(out, "percentage", 3);
            canonicalizeFixedScaleDecimal(out, "gpa_points", 3);
            canonicalizeFixedScaleDecimal(out, "credits_attempted", 2);
            canonicalizeFixedScaleDecimal(out, "credits_earned", 2);
            return Map.copyOf(out);
        }
    }

    // ---- Shared Pure-JVM Validation & Canonicalization Helpers -----------------------------------------

    private static void validateRequiredString(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field,
            int maxLen) {
        String val = HistoricalRowSpec.field(row, field);
        if (val.isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error("MISSING_VALUE", field, field + " is required"));
        } else if (val.length() > maxLen) {
            findings.add(HistoricalRowSpec.RowFinding.error("MAX_LENGTH_EXCEEDED", field,
                    field + " exceeds maximum length of " + maxLen + " characters"));
        }
    }

    private static void validateOptionalLength(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field,
            int maxLen) {
        String val = HistoricalRowSpec.field(row, field);
        if (val.length() > maxLen) {
            findings.add(HistoricalRowSpec.RowFinding.error("MAX_LENGTH_EXCEEDED", field,
                    field + " exceeds maximum length of " + maxLen + " characters"));
        }
    }

    private static void validateRequiredSchoolYear(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row) {
        String raw = HistoricalRowSpec.field(row, "school_year");
        if (raw.isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error("MISSING_VALUE", "school_year",
                    "school_year is required"));
        } else if (!HistoricalRowSpec.isValidSchoolYear(raw)) {
            findings.add(HistoricalRowSpec.RowFinding.error("INVALID_SCHOOL_YEAR", "school_year",
                    "school_year must be a consecutive YYYY-YYYY or YYYY-YY school year"));
        }
    }

    private static Optional<BigDecimal> validateRequiredDecimal(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field,
            int maxScale,
            BigDecimal min,
            BigDecimal max) {
        String raw = HistoricalRowSpec.field(row, field);
        if (raw.isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error("MISSING_VALUE", field, field + " is required"));
            return Optional.empty();
        }
        return validateDecimalValue(findings, raw, field, maxScale, min, max);
    }

    private static Optional<BigDecimal> validateOptionalDecimal(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field,
            int maxScale,
            BigDecimal min,
            BigDecimal max) {
        String raw = HistoricalRowSpec.field(row, field);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        return validateDecimalValue(findings, raw, field, maxScale, min, max);
    }

    private static Optional<BigDecimal> validateDecimalValue(
            List<HistoricalRowSpec.RowFinding> findings,
            String raw,
            String field,
            int maxScale,
            BigDecimal min,
            BigDecimal max) {
        Optional<BigDecimal> parsed = HistoricalRowSpec.parseDecimal(raw);
        if (parsed.isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error("INVALID_DECIMAL", field,
                    field + " must be a valid decimal number"));
            return Optional.empty();
        }
        BigDecimal value = parsed.get();
        int effectiveScale = Math.max(0, value.stripTrailingZeros().scale());
        if (effectiveScale > maxScale) {
            findings.add(HistoricalRowSpec.RowFinding.error("INVALID_SCALE", field,
                    field + " must have at most " + maxScale + " decimal places"));
            return Optional.empty();
        }
        if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            findings.add(HistoricalRowSpec.RowFinding.error("OUT_OF_RANGE", field,
                    field + " must be between " + min.toPlainString() + " and " + max.toPlainString()));
            return Optional.empty();
        }
        return Optional.of(value);
    }

    private static Optional<Integer> validateOptionalInt(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field,
            int min,
            int max) {
        String raw = HistoricalRowSpec.field(row, field);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        Optional<Integer> parsed = HistoricalRowSpec.parseInt(raw);
        if (parsed.isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error("INVALID_INTEGER", field,
                    field + " must be a valid integer"));
            return Optional.empty();
        }
        int val = parsed.get();
        if (val < min || val > max) {
            findings.add(HistoricalRowSpec.RowFinding.error("OUT_OF_RANGE", field,
                    field + " must be between " + min + " and " + max));
            return Optional.empty();
        }
        return Optional.of(val);
    }

    private static void validateOptionalPositiveLong(
            List<HistoricalRowSpec.RowFinding> findings,
            Map<String, String> row,
            String field) {
        String raw = HistoricalRowSpec.field(row, field);
        if (raw.isEmpty()) {
            return;
        }
        if (parsePositiveLong(raw).isEmpty()) {
            findings.add(HistoricalRowSpec.RowFinding.error("INVALID_IDENTIFIER", field,
                    field + " must be a positive integer identifier"));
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
            findings.add(HistoricalRowSpec.RowFinding.error("INVALID_BOOLEAN", field,
                    field + " must be a boolean value (true/false/1/0/yes/no)"));
        }
        return parsed;
    }

    private static Optional<Long> parsePositiveLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            long val = Long.parseLong(raw.strip());
            return val > 0 ? Optional.of(val) : Optional.empty();
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static Map<String, String> baseSortedNonBlank(Map<String, String> row) {
        Map<String, String> sorted = new TreeMap<>();
        if (row != null) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k != null && !k.isBlank() && v != null && !v.isEmpty()) {
                    sorted.put(k, v);
                }
            }
        }
        return sorted;
    }

    private static void canonicalizeDateField(Map<String, String> out, String field) {
        String raw = out.get(field);
        if (raw != null) {
            HistoricalRowSpec.parseDate(raw).ifPresent(d -> out.put(field, d.toString()));
        }
    }

    private static void canonicalizeSchoolYearField(Map<String, String> out, String field) {
        String raw = out.get(field);
        if (raw != null) {
            String canonical = canonicalSchoolYear(raw);
            if (!canonical.isEmpty()) {
                out.put(field, canonical);
            }
        }
    }

    private static void canonicalizeLowerField(Map<String, String> out, String field) {
        String raw = out.get(field);
        if (raw != null) {
            out.put(field, raw.toLowerCase(Locale.ROOT));
        }
    }

    private static void canonicalizeFixedScaleDecimal(Map<String, String> out, String field, int targetScale) {
        String raw = out.get(field);
        if (raw != null) {
            HistoricalRowSpec.parseDecimal(raw).ifPresent(bd -> {
                BigDecimal stripped = bd.stripTrailingZeros();
                if (Math.max(0, stripped.scale()) <= targetScale) {
                    out.put(field, stripped.setScale(targetScale).toPlainString());
                }
            });
        }
    }

    private static void canonicalizeIntField(Map<String, String> out, String field) {
        String raw = out.get(field);
        if (raw != null) {
            HistoricalRowSpec.parseInt(raw).ifPresent(v -> out.put(field, Integer.toString(v)));
        }
    }

    private static void canonicalizeLongField(Map<String, String> out, String field) {
        String raw = out.get(field);
        if (raw != null) {
            parsePositiveLong(raw).ifPresent(v -> out.put(field, Long.toString(v)));
        }
    }

    private static void canonicalizeBooleanField(Map<String, String> out, String field) {
        String raw = out.get(field);
        if (raw != null) {
            HistoricalRowSpec.parseBoolean(raw).ifPresent(b -> out.put(field, Boolean.toString(b)));
        }
    }
}
