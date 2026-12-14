package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.grading.GpaCalculator;
import org.hydrogen.state.mi.grading.MarkResolver;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;
import org.hydrogen.state.mi.grading.RetakePolicy;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Computes exact {@link BigDecimal} unweighted/weighted GPA, retake exclusions, and 8-area Michigan
 * Merit Curriculum graduation progress by delegating directly to {@code hydrogen-state-mi}
 * ({@link MarkResolver}, {@link RetakePolicy}, {@link GpaCalculator}, {@link MichiganMmcAudit}).
 */
public class TranscriptSummaryService {

    public static final String DEFAULT_RETAKE_POLICY = "keep_both_single_credit";

    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final MichiganMmcAudit MMC_AUDIT = new MichiganMmcAudit();

    private record RawEntryRow(
            long id,
            long studentId,
            long schoolYearId,
            String schoolYearName,
            long schoolId,
            String schoolName,
            Long termMarkId,
            String courseCode,
            String courseTitle,
            String scedCode,
            String subjectArea,
            String gradeLevel,
            String termLabel,
            String letterGrade,
            BigDecimal percentage,
            BigDecimal gpaPoints,
            BigDecimal weightedGpaPoints,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            String courseLevel,
            boolean transfer,
            String transferSchoolName,
            boolean retakeExcluded,
            String status,
            Long postedByUserId,
            Instant postedAt,
            Instant amendedAt) {}

    /** Computes the student's transcript summary under the default retake policy ({@code keep_both_single_credit}). */
    public TranscriptSummary summarize(DataSource ds, long studentId) {
        return summarize(ds, studentId, DEFAULT_RETAKE_POLICY);
    }

    /**
     * Computes the student's transcript summary under {@code retakePolicy}
     * ({@code keep_both_single_credit}, {@code replace_grade}, or {@code average}).
     */
    public TranscriptSummary summarize(DataSource ds, long studentId, String retakePolicy) {
        Objects.requireNonNull(ds, "ds");
        String effectivePolicy = retakePolicy == null || retakePolicy.isBlank()
                ? DEFAULT_RETAKE_POLICY
                : retakePolicy.strip();
        JdbcClient jdbc = JdbcClient.create(ds);

        Long homeSchoolId = loadStudentHomeSchoolId(jdbc, studentId);
        List<GradeBand> scale = GradingScaleLoader.loadDefaultScale(ds, homeSchoolId);
        String gradeLevel = loadStudentGradeLevel(jdbc, studentId);
        List<RawEntryRow> rawRows = loadRawEntries(jdbc, studentId);
        Map<String, BigDecimal> courseDefaults = loadCourseDefaultCredits(jdbc);

        List<TranscriptEntry> spiEntries = toSpiEntries(rawRows, scale);
        List<TranscriptEntry> retakeApplied = RetakePolicy.apply(spiEntries, effectivePolicy, courseDefaults);
        GpaCalculator.GpaSummary gpa = GpaCalculator.summarize(retakeApplied);
        List<GraduationAuditInput.CurriculumOverride> pcOverrides = jdbc.sql("""
                        SELECT mmc_requirement_area, required_credits
                        FROM dbo.student_personal_curriculum_overrides
                        WHERE student_id = ? AND active = 1
                        ORDER BY id ASC
                        """)
                .param(studentId)
                .query((rs, n) -> new GraduationAuditInput.CurriculumOverride(
                        rs.getString("mmc_requirement_area"),
                        rs.getBigDecimal("required_credits")))
                .list();
        GraduationAudit mmcAudit = MMC_AUDIT.audit(new GraduationAuditInput(
                MichiganMmcAudit.defaultRequirements(),
                retakeApplied,
                pcOverrides,
                gradeLevel));

        List<TranscriptEntryRecord> records = new ArrayList<>(rawRows.size());
        for (int i = 0; i < rawRows.size(); i++) {
            RawEntryRow raw = rawRows.get(i);
            TranscriptEntry applied = retakeApplied.get(i);
            records.add(new TranscriptEntryRecord(
                    raw.id(),
                    raw.studentId(),
                    raw.schoolYearId(),
                    raw.schoolYearName(),
                    raw.schoolId(),
                    raw.schoolName(),
                    raw.termMarkId(),
                    raw.courseCode(),
                    raw.courseTitle(),
                    raw.scedCode(),
                    raw.subjectArea(),
                    raw.gradeLevel(),
                    raw.termLabel(),
                    raw.letterGrade(),
                    raw.percentage(),
                    raw.gpaPoints(),
                    raw.weightedGpaPoints(),
                    raw.creditsAttempted(),
                    raw.creditsEarned(),
                    raw.courseLevel(),
                    raw.transfer(),
                    raw.transferSchoolName(),
                    raw.retakeExcluded() || applied.retakeExcludedFromCredit() || applied.retakeExcludedFromGpa(),
                    applied.retakeExcludedFromCredit(),
                    applied.retakeExcludedFromGpa(),
                    applied.countsInGpa(),
                    applied.gpaCredits(),
                    raw.status(),
                    raw.postedByUserId(),
                    raw.postedAt(),
                    raw.amendedAt()));
        }

        List<TranscriptAmendmentRecord> amendments = loadAmendments(jdbc, studentId);
        TranscriptSummary.GpaMetrics gpaMetrics = new TranscriptSummary.GpaMetrics(
                gpa.unweightedGpa(),
                gpa.weightedGpa(),
                gpa.creditsAttempted(),
                gpa.creditsEarned(),
                gpa.entryCount());
        return new TranscriptSummary(studentId, gpaMetrics, mmcAudit, records, amendments, effectivePolicy);
    }

    /**
     * Re-evaluates {@link RetakePolicy} for {@code studentId} within the caller's active transaction and
     * synchronizes {@code dbo.transcript_entries.retake_excluded}.
     */
    void recomputeAndPersistRetakeFlags(JdbcClient jdbc, DataSource ds, long studentId, String retakePolicy) {
        String effectivePolicy = retakePolicy == null || retakePolicy.isBlank()
                ? DEFAULT_RETAKE_POLICY
                : retakePolicy.strip();
        Long homeSchoolId = loadStudentHomeSchoolId(jdbc, studentId);
        List<GradeBand> scale = GradingScaleLoader.loadDefaultScale(ds, homeSchoolId);
        List<RawEntryRow> rawRows = loadRawEntries(jdbc, studentId);
        if (rawRows.isEmpty()) {
            return;
        }
        Map<String, BigDecimal> courseDefaults = loadCourseDefaultCredits(jdbc);
        List<TranscriptEntry> spiEntries = toSpiEntries(rawRows, scale);
        List<TranscriptEntry> applied = RetakePolicy.apply(spiEntries, effectivePolicy, courseDefaults);
        for (int i = 0; i < rawRows.size(); i++) {
            RawEntryRow raw = rawRows.get(i);
            TranscriptEntry after = applied.get(i);
            // reporting.gpa_summary_v drops every row with retake_excluded = 1 from both GPA and credits, so
            // the column must track only the GPA exclusion GpaCalculator applies. Under
            // keep_both_single_credit a duplicate is excluded from credit but still counts in the GPA.
            boolean shouldExclude = after.retakeExcludedFromGpa();
            if (shouldExclude != raw.retakeExcluded()) {
                jdbc.sql("""
                        UPDATE dbo.transcript_entries
                        SET retake_excluded = ?, updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(shouldExclude ? 1 : 0, raw.id())
                        .update();
            }
        }
    }

    /** Loads the append-only amendment history for {@code studentId}, most recent first. */
    public List<TranscriptAmendmentRecord> listAmendments(DataSource ds, long studentId) {
        return loadAmendments(JdbcClient.create(ds), studentId);
    }

    private static List<TranscriptEntry> toSpiEntries(List<RawEntryRow> rawRows, List<GradeBand> scale) {
        List<TranscriptEntry> out = new ArrayList<>(rawRows.size());
        for (RawEntryRow row : rawRows) {
            String weightTier = GradingScaleLoader.weightTierFromCourseLevel(row.courseLevel());
            MarkResolver.ResolvedMark resolved = MarkResolver.resolve(
                    row.letterGrade(), weightTier, "completed", scale, GradingScaleLoader.WEIGHTING);
            BigDecimal attempted = row.creditsAttempted().setScale(2, RoundingMode.HALF_UP);
            BigDecimal earned = row.creditsEarned().setScale(2, RoundingMode.HALF_UP);
            BigDecimal gpaCredits = resolved.countsInGpa() ? attempted : ZERO_CREDITS;
            out.add(new TranscriptEntry(
                    row.id(),
                    row.courseCode(),
                    row.courseTitle(),
                    resolved.mark().isEmpty() ? row.letterGrade() : resolved.mark(),
                    weightTier,
                    true,
                    row.subjectArea(),
                    attempted,
                    earned,
                    resolved.countsInGpa(),
                    gpaCredits,
                    row.gpaPoints().setScale(3, RoundingMode.HALF_UP),
                    row.weightedGpaPoints().setScale(3, RoundingMode.HALF_UP),
                    false,
                    false,
                    row.postedAt() != null ? row.postedAt() : Instant.EPOCH));
        }
        return out;
    }

    private static List<RawEntryRow> loadRawEntries(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT te.id, te.student_id, te.school_year_id, sy.name AS school_year_name,
                       te.school_id, sc.name AS school_name, te.term_mark_id,
                       te.course_code, te.course_title, te.sced_code, te.subject_area,
                       te.grade_level, te.term_label, te.letter_grade, te.percentage,
                       te.gpa_points, te.weighted_gpa_points, te.credits_attempted, te.credits_earned,
                       te.course_level, te.is_transfer, te.transfer_school_name, te.retake_excluded,
                       te.status, te.posted_by_user_id, te.posted_at, te.amended_at
                FROM dbo.transcript_entries te
                JOIN dbo.school_years sy ON sy.id = te.school_year_id
                JOIN dbo.schools sc ON sc.id = te.school_id
                WHERE te.student_id = ?
                ORDER BY sy.starts_on ASC, te.term_label ASC, te.course_code ASC, te.id ASC
                """)
                .param(studentId)
                .query((rs, n) -> {
                    long termMarkId = rs.getLong("term_mark_id");
                    Long termMark = rs.wasNull() ? null : termMarkId;
                    long postedBy = rs.getLong("posted_by_user_id");
                    Long postedByUserId = rs.wasNull() ? null : postedBy;
                    Timestamp postedTs = rs.getTimestamp("posted_at");
                    Timestamp amendedTs = rs.getTimestamp("amended_at");
                    return new RawEntryRow(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("school_year_id"),
                            rs.getString("school_year_name"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            termMark,
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("sced_code"),
                            rs.getString("subject_area"),
                            rs.getString("grade_level"),
                            rs.getString("term_label"),
                            rs.getString("letter_grade"),
                            rs.getBigDecimal("percentage"),
                            rs.getBigDecimal("gpa_points"),
                            rs.getBigDecimal("weighted_gpa_points"),
                            rs.getBigDecimal("credits_attempted"),
                            rs.getBigDecimal("credits_earned"),
                            rs.getString("course_level"),
                            rs.getBoolean("is_transfer"),
                            rs.getString("transfer_school_name"),
                            rs.getBoolean("retake_excluded"),
                            rs.getString("status"),
                            postedByUserId,
                            postedTs != null ? postedTs.toInstant() : null,
                            amendedTs != null ? amendedTs.toInstant() : null);
                })
                .list();
    }

    private static List<TranscriptAmendmentRecord> loadAmendments(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT ta.id, ta.transcript_entry_id, ta.student_id,
                       te.course_code, te.course_title,
                       ta.amendment_reason, ta.prior_snapshot_json, ta.new_snapshot_json,
                       ta.requested_by_user_id, ta.approved_by_user_id,
                       u.display_name AS approved_by_name,
                       ta.approved_at, ta.created_at
                FROM dbo.transcript_amendments ta
                JOIN dbo.transcript_entries te ON te.id = ta.transcript_entry_id
                LEFT JOIN dbo.users u ON u.id = ta.approved_by_user_id
                WHERE ta.student_id = ?
                ORDER BY ta.created_at DESC, ta.id DESC
                """)
                .param(studentId)
                .query((rs, n) -> {
                    String priorJson = rs.getString("prior_snapshot_json");
                    String newJson = rs.getString("new_snapshot_json");
                    long reqId = rs.getLong("requested_by_user_id");
                    Long requestedBy = rs.wasNull() ? null : reqId;
                    long appId = rs.getLong("approved_by_user_id");
                    Long approvedBy = rs.wasNull() ? null : appId;
                    Timestamp approvedTs = rs.getTimestamp("approved_at");
                    Timestamp createdTs = rs.getTimestamp("created_at");
                    return new TranscriptAmendmentRecord(
                            rs.getLong("id"),
                            rs.getLong("transcript_entry_id"),
                            rs.getLong("student_id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("amendment_reason"),
                            priorJson,
                            newJson,
                            extractLetterGrade(priorJson),
                            extractLetterGrade(newJson),
                            requestedBy,
                            approvedBy,
                            rs.getString("approved_by_name"),
                            approvedTs != null ? approvedTs.toInstant() : null,
                            createdTs != null ? createdTs.toInstant() : Instant.EPOCH);
                })
                .list();
    }

    private static Map<String, BigDecimal> loadCourseDefaultCredits(JdbcClient jdbc) {
        Map<String, BigDecimal> defaults = new HashMap<>();
        jdbc.sql("SELECT course_code, credits FROM dbo.courses WHERE credits > 0")
                .query((rs, n) -> {
                    String code = rs.getString("course_code");
                    BigDecimal credits = rs.getBigDecimal("credits");
                    if (code != null && !code.isBlank() && credits != null && credits.signum() > 0) {
                        String key = code.strip().toUpperCase(Locale.ROOT);
                        defaults.merge(key, credits, BigDecimal::max);
                    }
                    return null;
                })
                .list();
        return defaults;
    }

    private static Long loadStudentHomeSchoolId(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT TOP 1 e.school_id
                FROM dbo.enrollments e
                WHERE e.student_id = ? AND e.is_primary = 1
                ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, e.start_date DESC, e.id DESC
                """)
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseGet(() -> jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                        .param(studentId)
                        .query(Long.class)
                        .optional()
                        .orElse(null));
    }

    private static String loadStudentGradeLevel(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT TOP 1 e.grade_level
                FROM dbo.enrollments e
                WHERE e.student_id = ? AND e.is_primary = 1 AND e.grade_level IS NOT NULL
                ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, e.start_date DESC, e.id DESC
                """)
                .param(studentId)
                .query(String.class)
                .optional()
                .orElseGet(() -> jdbc.sql("SELECT grade_level FROM dbo.students WHERE id = ?")
                        .param(studentId)
                        .query(String.class)
                        .optional()
                        .orElse(null));
    }

    static String extractLetterGrade(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return "";
        }
        try {
            JsonNode node = JSON.readTree(snapshotJson);
            JsonNode grade = node.get("letter_grade");
            if (grade != null && grade.isString()) {
                return grade.asString();
            }
            JsonNode alt = node.get("mark");
            return alt != null && alt.isString() ? alt.asString() : "";
        } catch (RuntimeException ignored) {
            return "";
        }
    }
}
