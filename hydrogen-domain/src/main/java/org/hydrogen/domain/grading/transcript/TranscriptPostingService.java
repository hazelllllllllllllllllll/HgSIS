package org.hydrogen.domain.grading.transcript;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.roles.SchoolRef;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.state.mi.grading.MarkResolver;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Transactional posting of {@code dbo.term_marks} into {@code dbo.transcript_entries} and controlled
 * unlocking of posted term marks.
 *
 * <p>Every student's write runs inside a single transaction holding an exclusive {@link AppLockService}
 * lock ({@code transcript:student:<id>}) and an {@link org.hydrogen.db.audit.ActorContextConnection}
 * session context so {@code dbo.record_changes} triggers capture {@code sis_actor_user_id}.
 */
public class TranscriptPostingService {

    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");

    /** {@code dbo.grading_periods.unlock_reason} is {@code NVARCHAR(500)}. */
    static final int MAX_UNLOCK_REASON_LENGTH = 500;

    private final TranscriptAccessService access;
    private final TranscriptSummaryService summaryService;
    private final AppLockService appLock;

    public TranscriptPostingService(
            TranscriptAccessService access,
            TranscriptSummaryService summaryService,
            AppLockService appLock) {
        this.access = Objects.requireNonNull(access, "access");
        this.summaryService = Objects.requireNonNull(summaryService, "summaryService");
        this.appLock = Objects.requireNonNull(appLock, "appLock");
    }

    private record GradingPeriodInfo(long id, long schoolYearId, Long schoolId, String code, String name) {}

    private record CandidateTermMark(
            long id,
            long studentId,
            long sectionId,
            long schoolYearId,
            long schoolId,
            String courseCode,
            String courseTitle,
            String scedCode,
            String mmcRequirementArea,
            String gpaWeightTier,
            boolean highSchoolCredit,
            BigDecimal courseCredits,
            String letterGrade,
            BigDecimal percentage,
            BigDecimal creditsAttempted,
            String gradeLevel) {}

    private record ExistingTranscriptEntry(long id, String status) {}

    private record StudentPostCounts(int posted, int updated, int skippedAmended, int skippedNonHs, int marksPosted) {}

    /**
     * Posts ready ({@code approved} or graded {@code draft}) {@code dbo.term_marks} for
     * {@code (schoolId, gradingPeriodId)} into {@code dbo.transcript_entries} under the default retake policy.
     */
    public PostingResult postTermMarks(DataSource ds, long actorUserId, long schoolId, long gradingPeriodId) {
        return postTermMarks(ds, actorUserId, schoolId, gradingPeriodId, TranscriptSummaryService.DEFAULT_RETAKE_POLICY);
    }

    /**
     * Posts ready {@code dbo.term_marks} for {@code (schoolId, gradingPeriodId)} into
     * {@code dbo.transcript_entries}, marking {@code term_marks.status = 'posted'}, preserving any
     * previously amended transcript entries, and re-running {@link org.hydrogen.state.mi.grading.RetakePolicy}.
     */
    public PostingResult postTermMarks(
            DataSource ds,
            long actorUserId,
            long schoolId,
            long gradingPeriodId,
            String retakePolicy) {
        Objects.requireNonNull(ds, "ds");
        access.requireCanPostOrUnlockAtSchool(ds, actorUserId, schoolId);

        JdbcClient readJdbc = JdbcClient.create(ds);
        GradingPeriodInfo period = loadPeriod(readJdbc, gradingPeriodId);
        requirePeriodUsableAtSchool(period, schoolId);

        List<GradeBand> scale = GradingScaleLoader.loadDefaultScale(ds, schoolId);
        List<CandidateTermMark> candidates = loadCandidateMarks(readJdbc, schoolId, gradingPeriodId, null, false);

        // Process students in deterministic ascending ID order to avoid lock ordering cycles.
        Map<Long, List<CandidateTermMark>> byStudent = new TreeMap<>();
        for (CandidateTermMark tm : candidates) {
            byStudent.computeIfAbsent(tm.studentId(), k -> new ArrayList<>()).add(tm);
        }

        int totalPosted = 0;
        int totalUpdated = 0;
        int totalSkippedAmended = 0;
        int totalSkippedNonHs = 0;
        int totalMarksPosted = 0;
        List<Long> affectedStudents = new ArrayList<>();

        for (Map.Entry<Long, List<CandidateTermMark>> entry : byStudent.entrySet()) {
            long studentId = entry.getKey();

            // The pre-lock candidate list only decides who to visit; each student's marks are re-read
            // (and row-locked) inside the lock so a concurrent edit or unlock is never overwritten.
            StudentPostCounts counts = TranscriptDb.withStudentLockAudited(
                    appLock, ds, studentId, actorUserId, jdbc -> postStudentMarks(
                            jdbc, ds, actorUserId, period, schoolId, studentId, scale, retakePolicy));

            totalPosted += counts.posted();
            totalUpdated += counts.updated();
            totalSkippedAmended += counts.skippedAmended();
            totalSkippedNonHs += counts.skippedNonHs();
            totalMarksPosted += counts.marksPosted();
            if (counts.marksPosted() > 0) {
                affectedStudents.add(studentId);
            }
        }

        // Record posting timestamp/status on the grading period itself, but only when at least one term mark
        // was actually posted, and only for a period this school owns. A shared district-wide period
        // (school_id IS NULL) belongs to every school, so only a district-wide caller may flip it.
        if (totalMarksPosted > 0) {
            int districtWide = access.postingWriteScope(ds, actorUserId).districtWide() ? 1 : 0;
            TranscriptDb.audited(ds, actorUserId, () -> {
                JdbcClient.create(ds).sql("""
                        UPDATE dbo.grading_periods
                        SET status = N'posted',
                            posted_at = SYSUTCDATETIME(),
                            posted_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND (school_id = ? OR (school_id IS NULL AND ? = 1))
                        """)
                        .params(actorUserId, gradingPeriodId, schoolId, districtWide)
                        .update();
                return null;
            });
        }

        return new PostingResult(
                schoolId,
                gradingPeriodId,
                totalPosted,
                totalUpdated,
                totalSkippedAmended,
                totalSkippedNonHs,
                affectedStudents);
    }

    /**
     * Performs a controlled unlock of a single posted {@code dbo.term_marks} row, returning it to
     * {@code draft}, requiring a non-blank reason and {@code transcripts.edit} permission at the
     * mark's school, and recording both the status change and reason in {@code dbo.record_changes}.
     */
    public UnlockResult unlockTermMark(DataSource ds, long actorUserId, long termMarkId, String reason) {
        Objects.requireNonNull(ds, "ds");
        // Authorize before looking anything up or validating input, so an unprivileged caller always gets the
        // same refusal and cannot probe term-mark ids or reason handling.
        TranscriptAccessService.SchoolScope writeScope = access.requirePostingWriteScope(ds, actorUserId);

        record MarkRef(long id, long studentId, long schoolId, long gradingPeriodId, String status) {}
        MarkRef mark = JdbcClient.create(ds).sql("""
                SELECT id, student_id, school_id, grading_period_id, status
                FROM dbo.term_marks
                WHERE id = ?
                """)
                .param(termMarkId)
                .query((rs, n) -> new MarkRef(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        rs.getLong("grading_period_id"),
                        rs.getString("status")))
                .optional()
                .orElse(null);
        if (mark == null) {
            // Only a district-wide actor may learn that an id does not exist; everyone else gets the same
            // refusal as for a mark at another school.
            if (writeScope.districtWide()) {
                throw new TranscriptNotFoundException("Term mark not found: " + termMarkId);
            }
            throw new TranscriptAccessDeniedException(
                    "You do not have permission to post or unlock term marks for this school.");
        }

        access.requireCanPostOrUnlockAtSchool(ds, actorUserId, mark.schoolId());

        String cleanReason = requireUnlockReason(reason);

        if (!"posted".equalsIgnoreCase(mark.status())) {
            throw new TranscriptValidationException(
                    "Only posted term marks can be unlocked (current status: " + mark.status() + ").");
        }

        return TranscriptDb.withStudentLockAudited(appLock, ds, mark.studentId(), actorUserId, jdbc -> {
            // Re-verify status under the per-student lock.
            String currentStatus = jdbc.sql("SELECT status FROM dbo.term_marks WHERE id = ?")
                    .param(termMarkId)
                    .query(String.class)
                    .single();
            if (!"posted".equalsIgnoreCase(currentStatus)) {
                throw new TranscriptValidationException(
                        "Only posted term marks can be unlocked (current status: " + currentStatus + ").");
            }

            // Triggers dbo.trg_term_marks_record_changes with sis_actor_user_id from ActorContextConnection.
            jdbc.sql("""
                    UPDATE dbo.term_marks
                    SET status = N'draft',
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .param(termMarkId)
                    .update();

            // Record the mandatory unlock reason in dbo.record_changes inside the same transaction.
            jdbc.sql("""
                    INSERT INTO dbo.record_changes
                        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
                    VALUES (N'term_marks', ?, 'UPDATE', N'unlock_reason', NULL, ?, ?)
                    """)
                    .params(termMarkId, cleanReason, actorUserId)
                    .update();

            jdbc.sql("""
                    UPDATE dbo.grading_periods
                    SET status = N'open',
                        unlocked_at = SYSUTCDATETIME(),
                        unlocked_by_user_id = ?,
                        unlock_reason = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND (school_id = ? OR (school_id IS NULL AND ? = 1))
                    """)
                    .params(actorUserId, cleanReason, mark.gradingPeriodId(), mark.schoolId(),
                            writeScope.districtWide() ? 1 : 0)
                    .update();

            return new UnlockResult(
                    mark.id(),
                    mark.studentId(),
                    mark.schoolId(),
                    mark.gradingPeriodId(),
                    currentStatus,
                    "draft",
                    cleanReason,
                    actorUserId);
        });
    }

    /**
     * Controlled unlock of all posted {@code dbo.term_marks} for a {@code (schoolId, gradingPeriodId)} pair.
     */
    public int unlockGradingPeriod(
            DataSource ds, long actorUserId, long schoolId, long gradingPeriodId, String reason) {
        Objects.requireNonNull(ds, "ds");
        // Authorize first, then load the period (404) and refuse one owned by another school (403), and only
        // then look at the reason.
        access.requireCanPostOrUnlockAtSchool(ds, actorUserId, schoolId);
        GradingPeriodInfo period = loadPeriod(JdbcClient.create(ds), gradingPeriodId);
        requirePeriodUsableAtSchool(period, schoolId);
        String cleanReason = requireUnlockReason(reason);

        List<Long> postedIds = JdbcClient.create(ds).sql("""
                SELECT id
                FROM dbo.term_marks
                WHERE school_id = ? AND grading_period_id = ? AND status = N'posted'
                ORDER BY student_id ASC, id ASC
                """)
                .params(schoolId, gradingPeriodId)
                .query(Long.class)
                .list();

        for (long id : postedIds) {
            unlockTermMark(ds, actorUserId, id, cleanReason);
        }

        // A shared district-wide period (school_id IS NULL) is only reopened by a district-wide caller.
        if (postedIds.isEmpty()) {
            int districtWide = access.postingWriteScope(ds, actorUserId).districtWide() ? 1 : 0;
            TranscriptDb.audited(ds, actorUserId, () -> {
                JdbcClient.create(ds).sql("""
                        UPDATE dbo.grading_periods
                        SET status = N'open',
                            unlocked_at = SYSUTCDATETIME(),
                            unlocked_by_user_id = ?,
                            unlock_reason = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ? AND (school_id = ? OR (school_id IS NULL AND ? = 1))
                        """)
                        .params(actorUserId, cleanReason, gradingPeriodId, schoolId, districtWide)
                        .update();
                return null;
            });
        }
        return postedIds.size();
    }

    private static String requireUnlockReason(String reason) {
        String cleanReason = TranscriptDb.clean(reason);
        if (cleanReason == null) {
            throw new TranscriptValidationException("An unlock reason is required.");
        }
        if (cleanReason.length() > MAX_UNLOCK_REASON_LENGTH) {
            throw new TranscriptValidationException(
                    "The unlock reason must be " + MAX_UNLOCK_REASON_LENGTH + " characters or fewer.");
        }
        return cleanReason;
    }

    private static GradingPeriodInfo loadPeriod(JdbcClient jdbc, long gradingPeriodId) {
        return jdbc.sql("""
                SELECT id, school_year_id, school_id, code, name
                FROM dbo.grading_periods
                WHERE id = ?
                """)
                .param(gradingPeriodId)
                .query((rs, n) -> {
                    // wasNull() answers for the most recent getXxx only, so read it straight after school_id.
                    long gpSchool = rs.getLong("school_id");
                    Long owningSchool = rs.wasNull() ? null : gpSchool;
                    return new GradingPeriodInfo(
                            rs.getLong("id"),
                            rs.getLong("school_year_id"),
                            owningSchool,
                            rs.getString("code"),
                            rs.getString("name"));
                })
                .optional()
                .orElseThrow(() -> new TranscriptNotFoundException("Grading period not found: " + gradingPeriodId));
    }

    /** A school-owned grading period may only be posted or unlocked by (and for) its own school. */
    private static void requirePeriodUsableAtSchool(GradingPeriodInfo period, long schoolId) {
        if (period.schoolId() != null && period.schoolId().longValue() != schoolId) {
            throw new TranscriptAccessDeniedException("This grading period belongs to a different school.");
        }
    }

    // ---- Queries for the posting desk screen --------------------------------------------------------

    /** Active schools visible to {@code actorUserId} on the Term Marks Posting screen. */
    public List<SchoolRef> listAccessibleSchools(DataSource ds, long actorUserId) {
        TranscriptAccessService.SchoolScope scope = access.postingViewScope(ds, actorUserId);
        if (!scope.hasAny()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (scope.districtWide()) {
            return jdbc.sql("SELECT id, name FROM dbo.schools WHERE active = 1 ORDER BY name ASC")
                    .query((rs, n) -> new SchoolRef(rs.getLong("id"), rs.getString("name")))
                    .list();
        }
        List<Long> ids = new ArrayList<>(scope.schoolIds());
        String placeholders = String.join(", ", ids.stream().map(id -> "?").toList());
        return jdbc.sql("SELECT id, name FROM dbo.schools WHERE active = 1 AND id IN (" + placeholders + ") ORDER BY name ASC")
                .params(ids)
                .query((rs, n) -> new SchoolRef(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    /** Grading period rows paired with schools in {@code actorUserId}'s scope, with ready/posted mark counts. */
    public List<GradingPeriodPostingRow> listGradingPeriods(DataSource ds, long actorUserId, Long selectedSchoolId) {
        List<SchoolRef> schools = listAccessibleSchools(ds, actorUserId);
        if (schools.isEmpty()) {
            return List.of();
        }
        List<SchoolRef> filteredSchools = selectedSchoolId == null
                ? schools
                : schools.stream().filter(s -> s.id() == selectedSchoolId.longValue()).toList();
        if (filteredSchools.isEmpty()) {
            return List.of();
        }

        TranscriptAccessService.SchoolScope writeScope = access.postingWriteScope(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record PeriodMeta(long id, String code, String name, long schoolYearId, String schoolYearName,
                          Long schoolId, String status, java.time.LocalDate startsOn, java.time.LocalDate endsOn,
                          java.time.Instant postedAt, java.time.Instant unlockedAt, String unlockReason) {}

        List<PeriodMeta> periods = jdbc.sql("""
                SELECT gp.id, gp.code, gp.name, gp.school_year_id, sy.name AS school_year_name,
                       gp.school_id, gp.status, gp.starts_on, gp.ends_on,
                       gp.posted_at, gp.unlocked_at, gp.unlock_reason
                FROM dbo.grading_periods gp
                JOIN dbo.school_years sy ON sy.id = gp.school_year_id
                ORDER BY sy.starts_on DESC, gp.starts_on ASC, gp.id ASC
                """)
                .query((rs, n) -> {
                    long sId = rs.getLong("school_id");
                    Long gpSchool = rs.wasNull() ? null : sId;
                    Date starts = rs.getDate("starts_on");
                    Date ends = rs.getDate("ends_on");
                    Timestamp posted = rs.getTimestamp("posted_at");
                    Timestamp unlocked = rs.getTimestamp("unlocked_at");
                    return new PeriodMeta(
                            rs.getLong("id"),
                            rs.getString("code"),
                            rs.getString("name"),
                            rs.getLong("school_year_id"),
                            rs.getString("school_year_name"),
                            gpSchool,
                            rs.getString("status"),
                            starts != null ? starts.toLocalDate() : null,
                            ends != null ? ends.toLocalDate() : null,
                            posted != null ? posted.toInstant() : null,
                            unlocked != null ? unlocked.toInstant() : null,
                            rs.getString("unlock_reason"));
                })
                .list();

        Map<String, int[]> counts = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT school_id, grading_period_id,
                       SUM(CASE WHEN status IN (N'draft', N'approved')
                                 AND letter_grade IS NOT NULL
                                 AND LEN(LTRIM(RTRIM(letter_grade))) > 0 THEN 1 ELSE 0 END) AS ready_count,
                       SUM(CASE WHEN status = N'posted' THEN 1 ELSE 0 END) AS posted_count
                FROM dbo.term_marks
                GROUP BY school_id, grading_period_id
                """)
                .query((rs, n) -> {
                    String key = rs.getLong("school_id") + ":" + rs.getLong("grading_period_id");
                    counts.put(key, new int[] {rs.getInt("ready_count"), rs.getInt("posted_count")});
                    return null;
                })
                .list();

        List<GradingPeriodPostingRow> out = new ArrayList<>();
        for (PeriodMeta gp : periods) {
            for (SchoolRef school : filteredSchools) {
                if (gp.schoolId() != null && gp.schoolId().longValue() != school.id()) {
                    continue;
                }
                int[] c = counts.getOrDefault(school.id() + ":" + gp.id(), new int[] {0, 0});
                out.add(new GradingPeriodPostingRow(
                        gp.id(),
                        gp.code(),
                        gp.name(),
                        gp.schoolYearId(),
                        gp.schoolYearName(),
                        school.id(),
                        school.name(),
                        gp.status(),
                        gp.startsOn(),
                        gp.endsOn(),
                        c[0],
                        c[1],
                        gp.postedAt(),
                        gp.unlockedAt(),
                        gp.unlockReason(),
                        writeScope.covers(school.id())));
            }
        }
        return out;
    }

    /** Lists term marks for a school (and optional grading period) for registrar review and unlock. */
    public List<TermMarkPostingRow> listTermMarks(
            DataSource ds, long actorUserId, long schoolId, Long gradingPeriodId) {
        if (!access.postingViewScope(ds, actorUserId).covers(schoolId)) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT tm.id, tm.student_id, st.sis_id, st.first_name, st.last_name,
                       tm.section_id, c.course_code, c.title AS course_title,
                       tm.grading_period_id, gp.name AS grading_period_name,
                       tm.school_id, tm.letter_grade, tm.percentage,
                       tm.credits_attempted, tm.credits_earned, tm.status, tm.posted_at,
                       te.id AS transcript_entry_id, te.status AS transcript_status
                FROM dbo.term_marks tm
                JOIN dbo.students st ON st.id = tm.student_id
                JOIN dbo.sections s ON s.id = tm.section_id
                JOIN dbo.courses c ON c.id = s.course_id
                JOIN dbo.grading_periods gp ON gp.id = tm.grading_period_id
                LEFT JOIN dbo.transcript_entries te ON te.term_mark_id = tm.id
                WHERE tm.school_id = ?
                  AND (
                      -- Home-school students only: a visiting center_program student's marks are not this
                      -- school's to list. Mirrors TranscriptAccessService's home-school predicate.
                      EXISTS (
                          SELECT 1 FROM dbo.enrollments e
                          WHERE e.student_id = tm.student_id
                            AND e.school_id = tm.school_id
                            AND e.is_primary = 1
                            AND e.enrollment_role <> N'center_program')
                      OR (
                          NOT EXISTS (
                              SELECT 1 FROM dbo.enrollments ep
                              WHERE ep.student_id = tm.student_id AND ep.is_primary = 1)
                          AND NOT EXISTS (
                              SELECT 1 FROM dbo.enrollments ec
                              WHERE ec.student_id = tm.student_id
                                AND ec.school_id = tm.school_id
                                AND ec.enrollment_role = N'center_program')
                          AND st.school_id = tm.school_id)
                  )
                """);
        List<Object> params = new ArrayList<>();
        params.add(schoolId);
        if (gradingPeriodId != null) {
            sql.append(" AND tm.grading_period_id = ?");
            params.add(gradingPeriodId);
        }
        sql.append(" ORDER BY st.last_name ASC, st.first_name ASC, c.course_code ASC, tm.id ASC");

        return JdbcClient.create(ds).sql(sql.toString()).params(params).query((rs, n) -> {
            Timestamp posted = rs.getTimestamp("posted_at");
            long teId = rs.getLong("transcript_entry_id");
            boolean hasEntry = !rs.wasNull() && teId > 0;
            String teStatus = rs.getString("transcript_status");
            return new TermMarkPostingRow(
                    rs.getLong("id"),
                    rs.getLong("student_id"),
                    rs.getString("sis_id"),
                    rs.getString("last_name") + ", " + rs.getString("first_name"),
                    rs.getLong("section_id"),
                    rs.getString("course_code"),
                    rs.getString("course_title"),
                    rs.getLong("grading_period_id"),
                    rs.getString("grading_period_name"),
                    rs.getLong("school_id"),
                    rs.getString("letter_grade"),
                    rs.getBigDecimal("percentage"),
                    rs.getBigDecimal("credits_attempted"),
                    rs.getBigDecimal("credits_earned"),
                    rs.getString("status"),
                    posted != null ? posted.toInstant() : null,
                    hasEntry,
                    "amended".equalsIgnoreCase(teStatus));
        }).list();
    }

    // ---- Internal posting mechanics -----------------------------------------------------------------

    private StudentPostCounts postStudentMarks(
            JdbcClient jdbc,
            DataSource ds,
            long actorUserId,
            GradingPeriodInfo period,
            long schoolId,
            long studentId,
            List<GradeBand> scale,
            String retakePolicy) {
        int posted = 0;
        int updated = 0;
        int skippedAmended = 0;
        int skippedNonHs = 0;
        int marksPosted = 0;
        boolean touchedTranscript = false;

        // Re-read this student's ready marks now that the lock is held, taking row locks so a gradebook
        // edit or an unlock cannot slip in between the read and the write. Anything that stopped being
        // ready since the desk's first read is simply not in this list.
        List<CandidateTermMark> marks = loadCandidateMarks(jdbc, schoolId, period.id(), studentId, true);

        for (CandidateTermMark tm : marks) {
            String courseLevel = GradingScaleLoader.courseLevelFromWeightTier(tm.gpaWeightTier());
            String weightTier = GradingScaleLoader.weightTierFromCourseLevel(courseLevel);
            MarkResolver.ResolvedMark resolved = MarkResolver.resolve(
                    tm.letterGrade(), weightTier, "completed", scale, GradingScaleLoader.WEIGHTING);

            BigDecimal creditsAttempted = (tm.creditsAttempted() != null && tm.creditsAttempted().signum() > 0)
                    ? tm.creditsAttempted().setScale(2, RoundingMode.HALF_UP)
                    : (tm.courseCredits() != null ? tm.courseCredits().setScale(2, RoundingMode.HALF_UP) : ZERO_CREDITS);
            BigDecimal creditsEarned = resolved.earnsCredit() ? creditsAttempted : ZERO_CREDITS;
            String normalizedMark = resolved.mark().isEmpty() ? tm.letterGrade().strip() : resolved.mark();

            // Mark term_mark posted inside the audited transaction (fires trg_term_marks_record_changes).
            // The status predicate is the last line of defence: if the row is no longer ready, write nothing.
            int marksUpdated = jdbc.sql("""
                    UPDATE dbo.term_marks
                    SET letter_grade = ?,
                        gpa_points = ?,
                        credits_attempted = ?,
                        credits_earned = ?,
                        status = N'posted',
                        posted_by_user_id = ?,
                        posted_at = SYSUTCDATETIME(),
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ? AND status IN (N'draft', N'approved')
                    """)
                    .params(normalizedMark, resolved.gpaPoints(), creditsAttempted, creditsEarned, actorUserId, tm.id())
                    .update();
            if (marksUpdated == 0) {
                continue;
            }
            marksPosted++;

            if (!tm.highSchoolCredit()) {
                skippedNonHs++;
                continue;
            }

            ExistingTranscriptEntry existing = jdbc.sql("""
                    SELECT id, status
                    FROM dbo.transcript_entries
                    WHERE term_mark_id = ?
                    """)
                    .param(tm.id())
                    .query((rs, n) -> new ExistingTranscriptEntry(rs.getLong("id"), rs.getString("status")))
                    .optional()
                    .orElse(null);

            if (existing != null) {
                if ("amended".equalsIgnoreCase(existing.status())) {
                    skippedAmended++;
                    continue;
                }
                jdbc.sql("""
                        UPDATE dbo.transcript_entries
                        SET course_code = ?,
                            course_title = ?,
                            sced_code = ?,
                            subject_area = ?,
                            grade_level = ?,
                            term_label = ?,
                            letter_grade = ?,
                            percentage = ?,
                            gpa_points = ?,
                            weighted_gpa_points = ?,
                            credits_attempted = ?,
                            credits_earned = ?,
                            course_level = ?,
                            posted_by_user_id = ?,
                            posted_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                tm.courseCode(),
                                tm.courseTitle(),
                                TranscriptDb.text(tm.scedCode()),
                                TranscriptDb.text(normalizeSubjectArea(tm.mmcRequirementArea())),
                                TranscriptDb.text(tm.gradeLevel()),
                                period.name(),
                                normalizedMark,
                                TranscriptDb.decimal(tm.percentage()),
                                resolved.gpaPoints(),
                                resolved.weightedGpaPoints(),
                                creditsAttempted,
                                creditsEarned,
                                courseLevel,
                                actorUserId,
                                existing.id())
                        .update();
                updated++;
                touchedTranscript = true;
            } else {
                TranscriptDb.insertId(
                        jdbc,
                        """
                        INSERT INTO dbo.transcript_entries
                            (student_id, school_year_id, school_id, term_mark_id,
                             course_code, course_title, sced_code, subject_area,
                             grade_level, term_label, letter_grade, percentage,
                             gpa_points, weighted_gpa_points, credits_attempted, credits_earned,
                             course_level, is_transfer, retake_excluded, status,
                             posted_by_user_id, posted_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, N'posted', ?, SYSUTCDATETIME())
                        """,
                        studentId,
                        tm.schoolYearId(),
                        tm.schoolId(),
                        tm.id(),
                        tm.courseCode(),
                        tm.courseTitle(),
                        TranscriptDb.text(tm.scedCode()),
                        TranscriptDb.text(normalizeSubjectArea(tm.mmcRequirementArea())),
                        TranscriptDb.text(tm.gradeLevel()),
                        period.name(),
                        normalizedMark,
                        TranscriptDb.decimal(tm.percentage()),
                        resolved.gpaPoints(),
                        resolved.weightedGpaPoints(),
                        creditsAttempted,
                        creditsEarned,
                        courseLevel,
                        actorUserId);
                posted++;
                touchedTranscript = true;
            }
        }

        if (touchedTranscript) {
            summaryService.recomputeAndPersistRetakeFlags(jdbc, ds, studentId, retakePolicy);
        }
        return new StudentPostCounts(posted, updated, skippedAmended, skippedNonHs, marksPosted);
    }

    private static String normalizeSubjectArea(String area) {
        String cleaned = TranscriptDb.clean(area);
        return cleaned == null ? null : cleaned.toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Ready term marks for {@code (schoolId, gradingPeriodId)}, optionally for a single student. With
     * {@code lockRows} the term_marks rows are taken with {@code UPDLOCK, ROWLOCK} so they are held until the
     * caller's transaction ends.
     */
    private static List<CandidateTermMark> loadCandidateMarks(
            JdbcClient jdbc, long schoolId, long gradingPeriodId, Long studentId, boolean lockRows) {
        String studentFilter = studentId != null ? "AND tm.student_id = ?" : "";
        String hint = lockRows ? "WITH (UPDLOCK, ROWLOCK)" : "";
        List<Object> params = new ArrayList<>(List.of(schoolId, gradingPeriodId));
        if (studentId != null) {
            params.add(studentId);
        }
        return jdbc.sql("""
                SELECT tm.id, tm.student_id, tm.section_id, tm.school_year_id, tm.school_id,
                       c.course_code, c.title AS course_title, c.sced_code,
                       c.mmc_requirement_area, c.gpa_weight_tier, c.high_school_credit, c.credits AS course_credits,
                       tm.letter_grade, tm.percentage, tm.credits_attempted,
                       COALESCE(
                           (SELECT TOP 1 e.grade_level
                            FROM dbo.enrollments e
                            WHERE e.student_id = tm.student_id
                              AND e.school_year_id = tm.school_year_id
                              AND e.is_primary = 1
                            ORDER BY CASE WHEN e.end_date IS NULL THEN 0 ELSE 1 END, e.id DESC),
                           st.grade_level
                       ) AS grade_level
                FROM dbo.term_marks tm %s
                JOIN dbo.students st ON st.id = tm.student_id
                JOIN dbo.sections s ON s.id = tm.section_id
                JOIN dbo.courses c ON c.id = s.course_id
                WHERE tm.school_id = ?
                  AND tm.grading_period_id = ?
                  AND tm.status IN (N'draft', N'approved')
                  AND tm.letter_grade IS NOT NULL
                  AND LEN(LTRIM(RTRIM(tm.letter_grade))) > 0
                  %s
                ORDER BY tm.student_id ASC, tm.id ASC
                """.formatted(hint, studentFilter))
                .params(params)
                .query((rs, n) -> new CandidateTermMark(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("section_id"),
                        rs.getLong("school_year_id"),
                        rs.getLong("school_id"),
                        rs.getString("course_code"),
                        rs.getString("course_title"),
                        rs.getString("sced_code"),
                        rs.getString("mmc_requirement_area"),
                        rs.getString("gpa_weight_tier"),
                        rs.getBoolean("high_school_credit"),
                        rs.getBigDecimal("course_credits"),
                        rs.getString("letter_grade"),
                        rs.getBigDecimal("percentage"),
                        rs.getBigDecimal("credits_attempted"),
                        rs.getString("grade_level")))
                .list();
    }
}
