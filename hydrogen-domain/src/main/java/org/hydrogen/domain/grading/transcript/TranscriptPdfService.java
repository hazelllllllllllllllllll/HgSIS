package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.DocumentRenderException;
import org.hydrogen.documents.HydrogenDocumentTemplatePack;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.ReportCardDocument;
import org.hydrogen.documents.StudentHeader;
import org.hydrogen.documents.TranscriptDocument;
import org.hydrogen.spi.DocumentTemplatePack;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.grading.GpaCalculator;
import org.hydrogen.state.mi.grading.MarkResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Generates real vector PDF documents (Official Transcript, Unofficial Transcript with watermark,
 * and Term Report Card) by mapping domain records directly to {@code hydrogen-documents}
 * ({@link PdfDocumentRenderer}, {@link TranscriptDocument}, {@link ReportCardDocument}) via the
 * {@link DocumentTemplatePack} SPI.
 */
public class TranscriptPdfService {

    /** The zone "today" is read in for issue dates and footnotes: a late-evening print is still that day. */
    public static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");

    /** Shown when the PDF renderer fails; the renderer's own message stays in the logs. */
    static final String RENDER_FAILURE_MESSAGE = "The document could not be generated. Try again, or ask an administrator.";

    private static final Logger LOG = LoggerFactory.getLogger(TranscriptPdfService.class);

    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");
    private static final BigDecimal ONE_DAY = new BigDecimal("1.00");
    private static final BigDecimal HALF_DAY = new BigDecimal("0.50");
    private static final BigDecimal HIGH_HONORS_GPA = new BigDecimal("3.750");
    private static final BigDecimal HONORS_GPA = new BigDecimal("3.500");

    private final TranscriptSummaryService summaryService;
    private final PdfDocumentRenderer renderer;
    private final ZoneId districtZone;

    public TranscriptPdfService(TranscriptSummaryService summaryService) {
        this(summaryService, new PdfDocumentRenderer(resolveTemplatePack()), DISTRICT_ZONE);
    }

    public TranscriptPdfService(TranscriptSummaryService summaryService, ZoneId districtZone) {
        this(summaryService, new PdfDocumentRenderer(resolveTemplatePack()), districtZone);
    }

    TranscriptPdfService(TranscriptSummaryService summaryService, PdfDocumentRenderer renderer) {
        this(summaryService, renderer, DISTRICT_ZONE);
    }

    TranscriptPdfService(TranscriptSummaryService summaryService, PdfDocumentRenderer renderer, ZoneId districtZone) {
        this.summaryService = Objects.requireNonNull(summaryService, "summaryService");
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.districtZone = Objects.requireNonNull(districtZone, "districtZone");
    }

    public ZoneId districtZone() {
        return districtZone;
    }

    private static DocumentTemplatePack resolveTemplatePack() {
        return ServiceLoader.load(DocumentTemplatePack.class)
                .findFirst()
                .orElseGet(HydrogenDocumentTemplatePack::new);
    }

    private record StudentDocumentContext(
            DistrictHeader district,
            StudentHeader student,
            long homeSchoolId) {}

    private record TargetGradingPeriod(
            long id,
            String name,
            String schoolYearName,
            LocalDate startsOn,
            LocalDate endsOn) {}

    /** Renders an Official or Unofficial Academic Transcript PDF with embedded Unicode font support. */
    public byte[] renderTranscriptPdf(
            DataSource ds,
            long studentId,
            boolean official,
            String registrarName,
            LocalDate issuedDate) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = issuedDate == null ? LocalDate.now(districtZone) : issuedDate;
        JdbcClient jdbc = JdbcClient.create(ds);

        StudentDocumentContext ctx = loadStudentContext(jdbc, studentId);
        TranscriptSummary summary = summaryService.summarize(ds, studentId);

        // Group entries chronologically by (schoolYearName, termLabel, schoolName) into TermBlocks.
        record TermKey(String schoolYearName, String termLabel, String schoolName) {}
        Map<TermKey, List<TranscriptEntryRecord>> grouped = new LinkedHashMap<>();
        for (TranscriptEntryRecord entry : summary.entries()) {
            TermKey key = new TermKey(entry.schoolYearName(), entry.termLabel(), entry.schoolName());
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(entry);
        }

        List<TranscriptDocument.TermBlock> termBlocks = new ArrayList<>(grouped.size());
        for (Map.Entry<TermKey, List<TranscriptEntryRecord>> group : grouped.entrySet()) {
            TermKey key = group.getKey();
            List<TranscriptEntryRecord> rows = group.getValue();
            BigDecimal termGpa = computeTermUnweightedGpa(rows);
            List<TranscriptDocument.CourseRow> courseRows = rows.stream()
                    .map(TranscriptPdfService::toCourseRow)
                    .toList();
            termBlocks.add(new TranscriptDocument.TermBlock(
                    key.schoolYearName(), key.termLabel(), key.schoolName(), termGpa, courseRows));
        }

        TranscriptDocument.GpaSummary gpaBlock = new TranscriptDocument.GpaSummary(
                summary.gpa().unweightedGpa(),
                summary.gpa().weightedGpa(),
                summary.gpa().creditsAttempted(),
                summary.gpa().creditsEarned(),
                summary.gpa().entryCount());

        List<TranscriptDocument.MmcAreaRow> mmcAreas = summary.mmcAudit().areas().stream()
                .map(a -> new TranscriptDocument.MmcAreaRow(
                        a.label(),
                        a.earned(),
                        a.required(),
                        a.remaining(),
                        a.met(),
                        a.personalCurriculumOverride() != null))
                .toList();
        TranscriptDocument.MmcSummary mmcBlock = new TranscriptDocument.MmcSummary(
                summary.mmcStatusLabel(),
                summary.mmcAudit().totalEarned(),
                summary.mmcAudit().totalRequired(),
                mmcAreas);

        // Chronological amendment footnotes (1..N).
        List<TranscriptAmendmentRecord> chronologicalAmendments = new ArrayList<>(summary.amendments());
        Collections.reverse(chronologicalAmendments);
        List<TranscriptDocument.AmendmentFootnote> footnotes = new ArrayList<>(chronologicalAmendments.size());
        int seq = 1;
        for (TranscriptAmendmentRecord am : chronologicalAmendments) {
            LocalDate amendedOn = (am.approvedAt() != null ? am.approvedAt() : am.createdAt())
                    .atZone(districtZone)
                    .toLocalDate();
            footnotes.add(new TranscriptDocument.AmendmentFootnote(
                    seq++,
                    amendedOn,
                    am.courseCode() == null ? "" : am.courseCode(),
                    am.previousLetterGrade(),
                    am.newLetterGrade(),
                    am.amendmentReason(),
                    am.approvedByName() == null ? "" : am.approvedByName()));
        }

        TranscriptDocument.RegistrarSignatureBlock signatureBlock = official
                ? new TranscriptDocument.RegistrarSignatureBlock(
                        registrarName == null || registrarName.isBlank() ? "School Registrar" : registrarName,
                        "Registrar",
                        effectiveDate,
                        "HY-" + ctx.student().sisId() + "-" + effectiveDate)
                : null;

        TranscriptDocument document = new TranscriptDocument(
                ctx.district(),
                ctx.student(),
                official,
                effectiveDate,
                termBlocks,
                gpaBlock,
                mmcBlock,
                footnotes,
                signatureBlock);
        return render(() -> renderer.renderPdf(document));
    }

    private static byte[] render(Supplier<byte[]> rendering) {
        try {
            return rendering.get();
        } catch (DocumentRenderException e) {
            LOG.warn("Transcript document render failed", e);
            throw new TranscriptRenderException(RENDER_FAILURE_MESSAGE, e);
        }
    }

    /** Renders a Term Report Card PDF for {@code studentId} and {@code gradingPeriodId} (or latest period). */
    public byte[] renderReportCardPdf(
            DataSource ds,
            long studentId,
            Long gradingPeriodId,
            LocalDate issuedDate) {
        ReportCardDocument document = buildReportCardDocument(ds, studentId, gradingPeriodId, issuedDate);
        return render(() -> renderer.renderPdf(document));
    }

    /**
     * Assembles the report card for {@code studentId}. Only {@code posted} and {@code approved} term marks
     * appear: an unposted {@code draft} grade is still the teacher's working copy and is never printed.
     */
    ReportCardDocument buildReportCardDocument(
            DataSource ds,
            long studentId,
            Long gradingPeriodId,
            LocalDate issuedDate) {
        Objects.requireNonNull(ds, "ds");
        LocalDate effectiveDate = issuedDate == null ? LocalDate.now(districtZone) : issuedDate;
        JdbcClient jdbc = JdbcClient.create(ds);

        StudentDocumentContext ctx = loadStudentContext(jdbc, studentId);
        TargetGradingPeriod period = resolveGradingPeriod(jdbc, studentId, gradingPeriodId);
        List<GradeBand> scale = GradingScaleLoader.loadDefaultScale(ds, ctx.homeSchoolId());

        List<ReportCardDocument.CourseGradeRow> courseRows = new ArrayList<>();
        List<TranscriptEntry> termSpiEntries = new ArrayList<>();
        int totalPeriodAbsences = 0;
        int totalPeriodTardies = 0;

        if (period != null) {
            record MarkJoin(
                    long id,
                    long sectionId,
                    String periodCode,
                    String courseCode,
                    String courseTitle,
                    String gpaWeightTier,
                    String teacherName,
                    String letterGrade,
                    BigDecimal percentage,
                    BigDecimal creditsAttempted,
                    BigDecimal creditsEarned,
                    String comment) {}

            List<MarkJoin> marks = jdbc.sql("""
                    SELECT tm.id, tm.section_id, bp.code AS period_code,
                           c.course_code, c.title AS course_title, c.gpa_weight_tier,
                           (SELECT TOP 1 u.display_name
                            FROM dbo.section_teachers st
                            JOIN dbo.users u ON u.id = st.user_id
                            WHERE st.section_id = s.id AND st.active = 1
                            ORDER BY CASE WHEN st.teacher_role = N'primary' THEN 0 ELSE 1 END, st.id ASC) AS teacher_name,
                           tm.letter_grade, tm.percentage, tm.credits_attempted, tm.credits_earned, tm.comment
                    FROM dbo.term_marks tm
                    JOIN dbo.sections s ON s.id = tm.section_id
                    JOIN dbo.courses c ON c.id = s.course_id
                    LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                    WHERE tm.student_id = ? AND tm.grading_period_id = ?
                      AND tm.status IN (N'posted', N'approved')
                    ORDER BY bp.sort_order ASC, c.course_code ASC, tm.id ASC
                    """)
                    .params(studentId, period.id())
                    .query((rs, n) -> new MarkJoin(
                            rs.getLong("id"),
                            rs.getLong("section_id"),
                            rs.getString("period_code"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            rs.getString("gpa_weight_tier"),
                            rs.getString("teacher_name"),
                            rs.getString("letter_grade"),
                            rs.getBigDecimal("percentage"),
                            rs.getBigDecimal("credits_attempted"),
                            rs.getBigDecimal("credits_earned"),
                            rs.getString("comment")))
                    .list();

            Map<Long, int[]> sectionAtt = loadPeriodAttendanceBySection(jdbc, studentId, period.startsOn(), period.endsOn());

            for (MarkJoin m : marks) {
                int[] counts = sectionAtt.getOrDefault(m.sectionId(), new int[] {0, 0});
                totalPeriodAbsences += counts[0];
                totalPeriodTardies += counts[1];
                String markStr = m.letterGrade() == null || m.letterGrade().isBlank() ? "-" : m.letterGrade().strip();
                BigDecimal earned = m.creditsEarned() == null ? ZERO_CREDITS : m.creditsEarned().setScale(2, RoundingMode.HALF_UP);
                BigDecimal attempted = m.creditsAttempted() == null ? ZERO_CREDITS : m.creditsAttempted().setScale(2, RoundingMode.HALF_UP);
                courseRows.add(new ReportCardDocument.CourseGradeRow(
                        m.periodCode() == null ? "" : m.periodCode(),
                        m.courseCode(),
                        m.courseTitle(),
                        m.teacherName() == null ? "" : m.teacherName(),
                        markStr,
                        m.percentage(),
                        earned,
                        counts[0],
                        counts[1],
                        m.comment() == null ? "" : m.comment()));

                if (!"-".equals(markStr)) {
                    String tier = GradingScaleLoader.weightTierFromCourseLevel(
                            GradingScaleLoader.courseLevelFromWeightTier(m.gpaWeightTier()));
                    MarkResolver.ResolvedMark resolved = MarkResolver.resolve(
                            markStr, tier, "completed", scale, GradingScaleLoader.WEIGHTING);
                    termSpiEntries.add(new TranscriptEntry(
                            m.id(),
                            m.courseCode(),
                            m.courseTitle(),
                            resolved.mark(),
                            tier,
                            true,
                            null,
                            attempted,
                            earned,
                            resolved.countsInGpa(),
                            resolved.countsInGpa() ? attempted : ZERO_CREDITS,
                            resolved.gpaPoints(),
                            resolved.weightedGpaPoints(),
                            false,
                            false,
                            null));
                }
            }
        }

        GpaCalculator.GpaSummary termGpa = GpaCalculator.summarize(termSpiEntries);
        TranscriptSummary cumulative = summaryService.summarize(ds, studentId);
        ReportCardDocument.AttendanceSummary attendance = loadDailyAttendanceSummary(
                jdbc, studentId, period, totalPeriodAbsences, totalPeriodTardies);

        String honorRoll = "";
        if (termGpa.unweightedGpa() != null) {
            if (termGpa.unweightedGpa().compareTo(HIGH_HONORS_GPA) >= 0) {
                honorRoll = "High Honors";
            } else if (termGpa.unweightedGpa().compareTo(HONORS_GPA) >= 0) {
                honorRoll = "Honors";
            }
        }

        ReportCardDocument.GpaHonorSummary gpaHonor = new ReportCardDocument.GpaHonorSummary(
                termGpa.unweightedGpa(),
                termGpa.weightedGpa(),
                cumulative.gpa().unweightedGpa(),
                cumulative.gpa().weightedGpa(),
                honorRoll);

        String schoolYearName = period != null ? period.schoolYearName() : loadCurrentSchoolYearName(jdbc);
        String termName = period != null ? period.name() : "Current Term";

        ReportCardDocument document = new ReportCardDocument(
                ctx.district(),
                ctx.student(),
                schoolYearName,
                termName,
                effectiveDate,
                courseRows,
                attendance,
                gpaHonor,
                "");
        return document;
    }

    private static BigDecimal computeTermUnweightedGpa(List<TranscriptEntryRecord> rows) {
        List<TranscriptEntry> termSpi = rows.stream()
                .map(r -> new TranscriptEntry(
                        r.id(),
                        r.courseCode(),
                        r.courseTitle(),
                        r.letterGrade(),
                        GradingScaleLoader.weightTierFromCourseLevel(r.courseLevel()),
                        true,
                        r.subjectArea(),
                        r.creditsAttempted(),
                        r.creditsEarned(),
                        r.countsInGpa(),
                        r.gpaCredits(),
                        r.gpaPoints(),
                        r.weightedGpaPoints(),
                        r.retakeExcludedFromCredit(),
                        r.retakeExcludedFromGpa(),
                        r.postedAt()))
                .toList();
        return GpaCalculator.summarize(termSpi).unweightedGpa();
    }

    private static TranscriptDocument.CourseRow toCourseRow(TranscriptEntryRecord entry) {
        List<String> notes = new ArrayList<>();
        if (entry.amended()) {
            notes.add("Amended");
        }
        if (entry.transfer()) {
            notes.add("Transfer");
        }
        if (entry.retakeExcludedFromCredit()) {
            notes.add("No dup cr.");
        }
        if (entry.retakeExcludedFromGpa()) {
            notes.add("Excl. GPA");
        }
        return new TranscriptDocument.CourseRow(
                entry.courseCode(),
                entry.scedCode(),
                entry.courseTitle(),
                entry.courseLevelLabel(),
                entry.letterGrade(),
                entry.gpaPoints(),
                entry.creditsAttempted(),
                entry.creditsEarned(),
                notes);
    }

    private static StudentDocumentContext loadStudentContext(JdbcClient jdbc, long studentId) {
        return jdbc.sql("""
                SELECT st.id, st.first_name, st.last_name, st.birth_date, st.sis_id,
                       COALESCE(st.state_student_id, st.uic) AS state_uic,
                       COALESCE(pe.grade_level, st.grade_level) AS grade_level,
                       st.graduation_cohort_year,
                       pe.start_date AS entry_date,
                       COALESCE(pe.school_id, st.school_id) AS home_school_id,
                       sc.name AS school_name,
                       sc.state_school_code AS building_code,
                       d.name AS district_name
                FROM dbo.students st
                OUTER APPLY (
                    SELECT TOP 1 e.school_id, e.grade_level, e.start_date
                    FROM dbo.enrollments e
                    WHERE e.student_id = st.id AND e.is_primary = 1
                    ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, e.start_date DESC, e.id DESC
                ) pe
                JOIN dbo.schools sc ON sc.id = COALESCE(pe.school_id, st.school_id)
                JOIN dbo.districts d ON d.id = sc.district_id
                WHERE st.id = ?
                """)
                .param(studentId)
                .query((rs, n) -> {
                    Date dob = rs.getDate("birth_date");
                    Date entryDate = rs.getDate("entry_date");
                    int gradYearRaw = rs.getInt("graduation_cohort_year");
                    Integer gradYear = rs.wasNull() ? null : gradYearRaw;
                    DistrictHeader district = new DistrictHeader(
                            rs.getString("district_name"),
                            "",
                            rs.getString("school_name"),
                            rs.getString("building_code"));
                    StudentHeader student = new StudentHeader(
                            rs.getString("first_name"),
                            rs.getString("last_name"),
                            dob != null ? dob.toLocalDate() : null,
                            rs.getString("sis_id"),
                            rs.getString("state_uic"),
                            rs.getString("grade_level"),
                            gradYear,
                            entryDate != null ? entryDate.toLocalDate() : null);
                    return new StudentDocumentContext(district, student, rs.getLong("home_school_id"));
                })
                .optional()
                .orElseThrow(() -> new TranscriptNotFoundException("Student not found: " + studentId));
    }

    private static TargetGradingPeriod resolveGradingPeriod(JdbcClient jdbc, long studentId, Long gradingPeriodId) {
        if (gradingPeriodId != null) {
            return jdbc.sql("""
                    SELECT gp.id, gp.name, sy.name AS school_year_name, gp.starts_on, gp.ends_on
                    FROM dbo.grading_periods gp
                    JOIN dbo.school_years sy ON sy.id = gp.school_year_id
                    WHERE gp.id = ?
                    """)
                    .param(gradingPeriodId)
                    .query((rs, n) -> new TargetGradingPeriod(
                            rs.getLong("id"),
                            rs.getString("name"),
                            rs.getString("school_year_name"),
                            rs.getDate("starts_on").toLocalDate(),
                            rs.getDate("ends_on").toLocalDate()))
                    .optional()
                    .orElseThrow(() -> new TranscriptNotFoundException("Grading period not found: " + gradingPeriodId));
        }
        return jdbc.sql("""
                SELECT TOP 1 gp.id, gp.name, sy.name AS school_year_name, gp.starts_on, gp.ends_on
                FROM dbo.term_marks tm
                JOIN dbo.grading_periods gp ON gp.id = tm.grading_period_id
                JOIN dbo.school_years sy ON sy.id = gp.school_year_id
                WHERE tm.student_id = ?
                  AND tm.status IN (N'posted', N'approved')
                ORDER BY gp.ends_on DESC, gp.id DESC
                """)
                .param(studentId)
                .query((rs, n) -> new TargetGradingPeriod(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("school_year_name"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate()))
                .optional()
                .orElseGet(() -> jdbc.sql("""
                        SELECT TOP 1 gp.id, gp.name, sy.name AS school_year_name, gp.starts_on, gp.ends_on
                        FROM dbo.grading_periods gp
                        JOIN dbo.school_years sy ON sy.id = gp.school_year_id
                        ORDER BY sy.is_current DESC, gp.ends_on DESC, gp.id DESC
                        """)
                        .query((rs, n) -> new TargetGradingPeriod(
                                rs.getLong("id"),
                                rs.getString("name"),
                                rs.getString("school_year_name"),
                                rs.getDate("starts_on").toLocalDate(),
                                rs.getDate("ends_on").toLocalDate()))
                        .optional()
                        .orElse(null));
    }

    private static Map<Long, int[]> loadPeriodAttendanceBySection(
            JdbcClient jdbc, long studentId, LocalDate startsOn, LocalDate endsOn) {
        Map<Long, int[]> map = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT ar.section_id,
                       SUM(CASE WHEN ac.category IN (N'absent_excused', N'absent_unexcused', N'suspended') THEN 1 ELSE 0 END) AS absences,
                       SUM(CASE WHEN ac.category IN (N'tardy', N'tardy_excused') THEN 1 ELSE 0 END) AS tardies
                FROM dbo.attendance_records ar
                JOIN dbo.attendance_codes ac ON ac.id = ar.attendance_code_id
                WHERE ar.student_id = ?
                  AND ar.attendance_date >= ?
                  AND ar.attendance_date <= ?
                GROUP BY ar.section_id
                """)
                .params(studentId, Date.valueOf(startsOn), Date.valueOf(endsOn))
                .query((rs, n) -> {
                    map.put(rs.getLong("section_id"), new int[] {rs.getInt("absences"), rs.getInt("tardies")});
                    return null;
                })
                .list();
        return map;
    }

    private static ReportCardDocument.AttendanceSummary loadDailyAttendanceSummary(
            JdbcClient jdbc,
            long studentId,
            TargetGradingPeriod period,
            int periodAbsences,
            int periodTardies) {
        if (period == null) {
            return new ReportCardDocument.AttendanceSummary(
                    ZERO_CREDITS, ZERO_CREDITS, ZERO_CREDITS, 0, periodAbsences, periodTardies);
        }
        List<String> statuses = jdbc.sql("""
                SELECT daily_status
                FROM dbo.daily_attendances
                WHERE student_id = ?
                  AND attendance_date >= ?
                  AND attendance_date <= ?
                  AND daily_status <> N'not_in_session'
                """)
                .params(studentId, Date.valueOf(period.startsOn()), Date.valueOf(period.endsOn()))
                .query(String.class)
                .list();

        BigDecimal enrolled = ZERO_CREDITS;
        BigDecimal present = ZERO_CREDITS;
        BigDecimal absent = ZERO_CREDITS;
        int dailyTardies = 0;

        for (String status : statuses) {
            enrolled = enrolled.add(ONE_DAY);
            switch (status) {
                case "present" -> present = present.add(ONE_DAY);
                case "tardy" -> {
                    present = present.add(ONE_DAY);
                    dailyTardies++;
                }
                case "half_day_present" -> {
                    present = present.add(HALF_DAY);
                    absent = absent.add(HALF_DAY);
                }
                case "absent_excused", "absent_unexcused" -> absent = absent.add(ONE_DAY);
                default -> {
                    // ignore unknown
                }
            }
        }
        return new ReportCardDocument.AttendanceSummary(
                enrolled.setScale(2, RoundingMode.HALF_UP),
                present.setScale(2, RoundingMode.HALF_UP),
                absent.setScale(2, RoundingMode.HALF_UP),
                dailyTardies,
                periodAbsences,
                periodTardies);
    }

    private static String loadCurrentSchoolYearName(JdbcClient jdbc) {
        return jdbc.sql("SELECT TOP 1 name FROM dbo.school_years ORDER BY is_current DESC, starts_on DESC")
                .query(String.class)
                .optional()
                .orElse("Current Year");
    }
}
