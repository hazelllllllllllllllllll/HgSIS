package org.hydrogen.domain.athletics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import static org.hydrogen.domain.athletics.AthleticsModels.*;

import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.grading.gradebook.GradebookCalculator;
import org.hydrogen.domain.grading.gradebook.GradingScaleRules;
import org.hydrogen.domain.grading.gradebook.ScoreStatus;
import org.hydrogen.domain.grading.transcript.GradingScaleLoader;
import org.hydrogen.domain.grading.transcript.TranscriptEntryRecord;
import org.hydrogen.domain.grading.transcript.TranscriptSummary;
import org.hydrogen.domain.grading.transcript.TranscriptSummaryService;
import org.hydrogen.spi.grading.GradeBand;
import org.hydrogen.state.mi.grading.MarkResolver;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Append-only weekly and manual MHSAA Eligibility Audit Engine ({@code V092}).
 *
 * <p>Evaluates every active/probation/suspended rostered student at a school against:
 * <ul>
 *   <li>Live {@code dbo.gradebook_scores} via {@link GradebookCalculator} (for open grading periods)
 *       combined with posted {@code dbo.term_marks} and prior-semester {@code dbo.transcript_entries}
 *       via {@link TranscriptSummaryService};</li>
 *   <li>MHSAA statutory credit-load passing threshold ({@code mhsaa_credit_pct_min}, default
 *       {@code 66.00%}, computed as exact {@code DECIMAL(6,3)}) and minimum term GPA
 *       ({@code min_gpa}, default {@code 2.000}, exact {@code DECIMAL(5,3)});</li>
 *   <li>Non-clinical {@code dbo.athletic_clearances} MHSAA April-15 status (never querying
 *       {@code dbo.health_clinical_notes});</li>
 *   <li>Stigma-free boolean {@code fee_cleared} (never querying or exposing dollar amounts or
 *       waiver grounds).</li>
 * </ul>
 *
 * <p>Eligibility status decision table:
 * <ul>
 *   <li>{@code ineligible}: credit pass % below {@code mhsaa_credit_pct_min}, OR term GPA below
 *       {@code min_gpa}, OR required physical/concussion/consent clearance is {@code missing} or
 *       {@code expired}, OR roster status is {@code suspended}.</li>
 *   <li>{@code probation}: not ineligible, and clearance is {@code expiring_soon} (within 30 days),
 *       OR {@code fee_cleared == false}, OR roster status is {@code probation}.</li>
 *   <li>{@code eligible}: all academic, clearance, and fee checks pass cleanly.</li>
 * </ul>
 */
public class MhsaaEligibilityAuditService {

    private static final int LOCK_SECONDS = 30;
    private static final int MAX_LIST_LIMIT = 200;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AthleticsAccessService access;
    private final AppLockService locks;
    private final TranscriptSummaryService transcriptSummary;
    private final Clock clock;

    public MhsaaEligibilityAuditService(
            AthleticsAccessService access,
            AppLockService locks,
            TranscriptSummaryService transcriptSummary,
            Clock clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.locks = locks != null ? locks : new AppLockService();
        this.transcriptSummary = transcriptSummary != null ? transcriptSummary : new TranscriptSummaryService();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Runs an immutable MHSAA weekly or manual eligibility audit snapshot for {@code schoolId}.
     *
     * <p>When {@code triggerSource} is {@code "scheduled"}, execution is strictly idempotent per
     * {@code (schoolId, auditWeekOf)}: if a scheduled snapshot already exists for that week, it is
     * returned without inserting duplicates. When {@code triggerSource} is {@code "manual"}, a new
     * immutable snapshot is appended so athletic directors can re-verify after grade or clearance updates.
     */
    public EligibilityAuditRunDetail runWeeklyAudit(
            DataSource ds,
            long schoolId,
            LocalDate auditWeekOf,
            Long actorUserId,
            String triggerSource) {
        Objects.requireNonNull(ds, "ds");
        if (schoolId <= 0) {
            throw new IllegalArgumentException("schoolId must be positive.");
        }

        String normalizedTrigger = normalizeTriggerSource(triggerSource, actorUserId);
        if (actorUserId != null) {
            access.requireManage(ds, actorUserId, schoolId);
        } else if (!TRIGGER_SCHEDULED.equals(normalizedTrigger)) {
            throw new SecurityException("Manual eligibility audits require an authenticated actor.");
        }

        LocalDate effectiveWeekOf = auditWeekOf != null
                ? auditWeekOf
                : LocalDate.now(clock).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));

        String lockKey = "athletics:eligibility-audit:" + schoolId + ":" + effectiveWeekOf;

        long runId = locks.withTransactionLock(ds, lockKey, LOCK_SECONDS, jdbc -> {
            if (TRIGGER_SCHEDULED.equals(normalizedTrigger)) {
                Optional<Long> existingScheduledId = jdbc.sql("""
                                SELECT TOP (1) id
                                FROM dbo.eligibility_audit_runs
                                WHERE school_id = ?
                                  AND audit_week_of = ?
                                  AND trigger_source COLLATE DATABASE_DEFAULT = N'scheduled'
                                ORDER BY id DESC
                                """)
                        .params(schoolId, Date.valueOf(effectiveWeekOf))
                        .query(Long.class)
                        .optional();
                if (existingScheduledId.isPresent()) {
                    return existingScheduledId.get();
                }
            }

            SchoolYearInfo schoolYear = resolveSchoolYearForDate(jdbc, effectiveWeekOf);
            GradingPeriodInfo gradingPeriod = resolveGradingPeriod(jdbc, schoolId, schoolYear.id(), effectiveWeekOf);
            GradingScaleRules.ResolvedScale scale = GradingScaleRules.loadForSchool(jdbc, schoolId);

            List<RosterTarget> rosterTargets = loadActiveRosterTargets(jdbc, schoolId, schoolYear.id());
            Set<Long> uniqueStudentIds = new LinkedHashSet<>();
            for (RosterTarget target : rosterTargets) {
                uniqueStudentIds.add(target.studentId());
            }

            Map<Long, AcademicStanding> academicsByStudent = new LinkedHashMap<>();
            for (Long studentId : uniqueStudentIds) {
                academicsByStudent.put(
                        studentId,
                        evaluateStudentAcademics(ds, jdbc, schoolId, schoolYear.id(), gradingPeriod, scale.bands(), studentId));
            }

            Map<Long, ClearanceInfo> clearancesByStudent = loadClearancesForStudents(
                    jdbc, schoolYear, uniqueStudentIds, effectiveWeekOf);

            List<EvaluatedAuditRow> evaluatedRows = new ArrayList<>(rosterTargets.size());
            int eligibleCount = 0;
            int probationCount = 0;
            int ineligibleCount = 0;

            for (RosterTarget target : rosterTargets) {
                AcademicStanding standing = academicsByStudent.getOrDefault(target.studentId(), AcademicStanding.empty());
                ClearanceInfo clearance = clearancesByStudent.getOrDefault(
                        target.studentId(), new ClearanceInfo(CLEARANCE_MISSING, null));
                String clearanceStatus = clearance.status();
                boolean feeCleared = target.feeCleared();

                EvaluatedAuditRow evaluated = evaluateEligibility(target, standing, clearanceStatus, feeCleared);
                evaluatedRows.add(evaluated);
                switch (evaluated.eligibilityStatus()) {
                    case ELIGIBILITY_ELIGIBLE -> eligibleCount++;
                    case ELIGIBILITY_PROBATION -> probationCount++;
                    case ELIGIBILITY_INELIGIBLE -> ineligibleCount++;
                    default -> ineligibleCount++;
                }
            }

            // Insert append-only header ONCE with final precomputed counts (no UPDATE after INSERT).
            long insertedRunId = jdbc.sql("""
                            SET NOCOUNT ON;
                            INSERT INTO dbo.eligibility_audit_runs (
                                school_id, school_year_id, grading_period_id,
                                audit_week_of, trigger_source,
                                total_students, eligible_count, probation_count, ineligible_count,
                                created_by_user_id
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                            SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                            """)
                    .params(
                            schoolId,
                            schoolYear.id(),
                            nullableLong(gradingPeriod != null ? gradingPeriod.id() : null),
                            Date.valueOf(effectiveWeekOf),
                            normalizedTrigger,
                            evaluatedRows.size(),
                            eligibleCount,
                            probationCount,
                            ineligibleCount,
                            nullableLong(actorUserId))
                    .query(Long.class)
                    .single();

            // Insert append-only detail rows referencing insertedRunId.
            for (EvaluatedAuditRow row : evaluatedRows) {
                String reasonsJson = writeReasonCodesJson(row.reasonCodes());
                jdbc.sql("""
                                INSERT INTO dbo.eligibility_audit_rows (
                                    audit_run_id, team_id, student_id,
                                    credits_attempted, credits_passing, credit_pass_pct, term_gpa,
                                    clearance_status, fee_cleared, eligibility_status, reason_codes_json
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)
                        .params(
                                insertedRunId,
                                row.teamId(),
                                row.studentId(),
                                row.creditsAttempted(),
                                row.creditsPassing(),
                                row.creditPassPct(),
                                nullableDecimal(row.termGpa()),
                                row.clearanceStatus(),
                                row.feeCleared(),
                                row.eligibilityStatus(),
                                reasonsJson)
                        .update();
            }

            return insertedRunId;
        });

        return loadAuditRunDetail(JdbcClient.create(ds), runId).orElseThrow();
    }

    // ---- Query Methods ---------------------------------------------------------------------------------

    public List<EligibilityAuditRunRow> listAuditRuns(
            DataSource ds, long actorUserId, long schoolId, Long schoolYearId, int limit) {
        Objects.requireNonNull(ds, "ds");
        access.requireAnyAthleticsAccess(ds, actorUserId, schoolId);

        int safeLimit = limit <= 0 ? 50 : Math.min(limit, MAX_LIST_LIMIT);
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (?) r.id, r.school_id, sc.name AS school_name,
                       r.school_year_id, sy.name AS school_year_name,
                       r.grading_period_id, gp.name AS grading_period_name,
                       r.audit_week_of, r.trigger_source,
                       r.total_students, r.eligible_count, r.probation_count, r.ineligible_count,
                       r.created_by_user_id, u.display_name AS created_by_name,
                       r.created_at
                FROM dbo.eligibility_audit_runs AS r
                JOIN dbo.schools AS sc ON sc.id = r.school_id
                JOIN dbo.school_years AS sy ON sy.id = r.school_year_id
                LEFT JOIN dbo.grading_periods AS gp ON gp.id = r.grading_period_id
                LEFT JOIN dbo.users AS u ON u.id = r.created_by_user_id
                WHERE r.school_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(safeLimit);
        params.add(schoolId);
        if (schoolYearId != null) {
            sql.append(" AND r.school_year_id = ? ");
            params.add(schoolYearId);
        }
        sql.append(" ORDER BY r.audit_week_of DESC, r.created_at DESC, r.id DESC");

        return JdbcClient.create(ds)
                .sql(sql.toString())
                .params(params)
                .query(MhsaaEligibilityAuditService::mapAuditRunRow)
                .list();
    }

    public Optional<EligibilityAuditRunDetail> getAuditRun(DataSource ds, long actorUserId, long auditRunId) {
        Objects.requireNonNull(ds, "ds");
        if (auditRunId <= 0) {
            return Optional.empty();
        }
        Optional<EligibilityAuditRunDetail> detail = loadAuditRunDetail(JdbcClient.create(ds), auditRunId);
        if (detail.isEmpty()) {
            return Optional.empty();
        }
        access.requireAnyAthleticsAccess(ds, actorUserId, detail.get().run().schoolId());
        return detail;
    }

    public Optional<EligibilityAuditRunDetail> getLatestAuditRun(DataSource ds, long actorUserId, long schoolId) {
        Objects.requireNonNull(ds, "ds");
        access.requireAnyAthleticsAccess(ds, actorUserId, schoolId);
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<Long> latestId = jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.eligibility_audit_runs
                        WHERE school_id = ?
                        ORDER BY audit_week_of DESC, created_at DESC, id DESC
                        """)
                .param(schoolId)
                .query(Long.class)
                .optional();
        return latestId.flatMap(id -> loadAuditRunDetail(jdbc, id));
    }

    public List<EligibilityAuditStudentRow> listStudentAuditHistory(
            DataSource ds, long actorUserId, long schoolId, long studentId, int limit) {
        Objects.requireNonNull(ds, "ds");
        access.requireAnyAthleticsAccess(ds, actorUserId, schoolId);
        int safeLimit = limit <= 0 ? 50 : Math.min(limit, MAX_LIST_LIMIT);

        return JdbcClient.create(ds)
                .sql("""
                        SELECT TOP (?) ear.id, ear.audit_run_id,
                               ear.team_id, t.name AS team_name, t.team_type, t.season_code, t.level_code,
                               ear.student_id, st.sis_id AS student_sis_id,
                               (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                               st.grade_level,
                               ear.credits_attempted, ear.credits_passing, ear.credit_pass_pct, ear.term_gpa,
                               ear.clearance_status, ear.fee_cleared, ear.eligibility_status,
                               ear.reason_codes_json, ear.created_at
                        FROM dbo.eligibility_audit_rows AS ear
                        JOIN dbo.eligibility_audit_runs AS run ON run.id = ear.audit_run_id
                        JOIN dbo.activity_teams AS t ON t.id = ear.team_id
                        JOIN dbo.students AS st ON st.id = ear.student_id
                        WHERE run.school_id = ?
                          AND ear.student_id = ?
                        ORDER BY run.audit_week_of DESC, ear.created_at DESC, ear.id DESC
                        """)
                .params(safeLimit, schoolId, studentId)
                .query(MhsaaEligibilityAuditService::mapAuditStudentRow)
                .list();
    }

    // ---- Pure Evaluation Logic -------------------------------------------------------------------------

    static EvaluatedAuditRow evaluateEligibility(
            RosterTarget target,
            AcademicStanding standing,
            String clearanceStatus,
            boolean feeCleared) {
        List<String> reasons = new ArrayList<>();
        boolean hardFail = false;
        boolean softWarning = false;

        boolean hasAcademicCredits = standing.creditsAttempted().signum() > 0;
        if (hasAcademicCredits
                && standing.creditPassPct().compareTo(target.mhsaaCreditPctMin()) < 0) {
            reasons.add(REASON_CREDIT_LOAD_BELOW_MIN);
            hardFail = true;
        }
        if (standing.termGpa() != null
                && target.minGpa().signum() > 0
                && standing.termGpa().compareTo(target.minGpa()) < 0) {
            reasons.add(REASON_GPA_BELOW_MIN);
            hardFail = true;
        }
        if (target.requiresPhysical()) {
            if (CLEARANCE_MISSING.equals(clearanceStatus)) {
                reasons.add(REASON_CLEARANCE_MISSING);
                hardFail = true;
            } else if (CLEARANCE_EXPIRED.equals(clearanceStatus)) {
                reasons.add(REASON_CLEARANCE_EXPIRED);
                hardFail = true;
            } else if (CLEARANCE_EXPIRING_SOON.equals(clearanceStatus)) {
                reasons.add(REASON_CLEARANCE_EXPIRING_SOON);
                softWarning = true;
            }
        }
        if (!feeCleared) {
            reasons.add(REASON_FEE_PENDING);
            softWarning = true;
        }
        if (ROSTER_SUSPENDED.equals(target.rosterStatus())) {
            reasons.add(REASON_ROSTER_SUSPENDED);
            hardFail = true;
        } else if (ROSTER_PROBATION.equals(target.rosterStatus())) {
            reasons.add(REASON_ROSTER_PROBATION);
            softWarning = true;
        }

        String status;
        if (hardFail) {
            status = ELIGIBILITY_INELIGIBLE;
        } else if (softWarning) {
            status = ELIGIBILITY_PROBATION;
        } else {
            status = ELIGIBILITY_ELIGIBLE;
        }

        return new EvaluatedAuditRow(
                target.teamId(),
                target.studentId(),
                standing.creditsAttempted(),
                standing.creditsPassing(),
                standing.creditPassPct(),
                standing.termGpa(),
                clearanceStatus,
                feeCleared,
                status,
                List.copyOf(reasons));
    }

    // ---- Academic Calculation (Live Gradebook + Posted Term Marks + Transcripts) -----------------------

    private AcademicStanding evaluateStudentAcademics(
            DataSource ds,
            JdbcClient jdbc,
            long schoolId,
            long schoolYearId,
            GradingPeriodInfo gradingPeriod,
            List<GradeBand> scaleBands,
            long studentId) {
        BigDecimal creditsAttempted = ZERO_CREDITS;
        BigDecimal creditsPassing = ZERO_CREDITS;
        BigDecimal gpaWeightedSum = BigDecimal.ZERO;
        BigDecimal gpaCreditsDenom = BigDecimal.ZERO;

        Set<Long> evaluatedSectionIds = new LinkedHashSet<>();

        // 1. Evaluate student's active/completed scheduled sections for the current grading period.
        if (gradingPeriod != null) {
            List<ScheduledSection> sections = loadScheduledSections(jdbc, studentId, schoolYearId, gradingPeriod.termId());
            Map<Long, TermMarkRow> periodMarksBySection = loadTermMarksForPeriod(jdbc, studentId, gradingPeriod.id());
            boolean periodOpen = "open".equalsIgnoreCase(gradingPeriod.status());

            for (ScheduledSection sec : sections) {
                evaluatedSectionIds.add(sec.sectionId());
                BigDecimal secCredits = sec.credits().setScale(2, RoundingMode.HALF_UP);
                if (secCredits.signum() <= 0) {
                    continue;
                }

                TermMarkRow tm = periodMarksBySection.get(sec.sectionId());
                boolean hasPostedMark = tm != null
                        && ("posted".equalsIgnoreCase(tm.status()) || "approved".equalsIgnoreCase(tm.status()));

                SectionEval eval = null;
                if (!periodOpen && hasPostedMark) {
                    eval = evaluateTermMark(tm, secCredits, scaleBands);
                } else {
                    SectionEval live = evaluateLiveGradebookSection(jdbc, sec, gradingPeriod.id(), studentId, scaleBands);
                    if (live != null) {
                        eval = live;
                    } else if (tm != null) {
                        eval = evaluateTermMark(tm, secCredits, scaleBands);
                    }
                }

                if (eval != null) {
                    creditsAttempted = creditsAttempted.add(eval.creditsAttempted());
                    creditsPassing = creditsPassing.add(eval.creditsPassing());
                    if (eval.gpaPoints() != null && eval.gpaCredits().signum() > 0) {
                        gpaWeightedSum = gpaWeightedSum.add(eval.gpaPoints().multiply(eval.gpaCredits()));
                        gpaCreditsDenom = gpaCreditsDenom.add(eval.gpaCredits());
                    }
                }
            }

            // Include any term marks in the active grading period whose section wasn't in active student_schedules.
            for (TermMarkRow tm : periodMarksBySection.values()) {
                if (evaluatedSectionIds.contains(tm.sectionId())) {
                    continue;
                }
                BigDecimal fallbackCredits = tm.creditsAttempted().signum() > 0
                        ? tm.creditsAttempted().setScale(2, RoundingMode.HALF_UP)
                        : tm.courseCredits().setScale(2, RoundingMode.HALF_UP);
                if (fallbackCredits.signum() <= 0) {
                    continue;
                }
                SectionEval eval = evaluateTermMark(tm, fallbackCredits, scaleBands);
                if (eval != null) {
                    creditsAttempted = creditsAttempted.add(eval.creditsAttempted());
                    creditsPassing = creditsPassing.add(eval.creditsPassing());
                    if (eval.gpaPoints() != null && eval.gpaCredits().signum() > 0) {
                        gpaWeightedSum = gpaWeightedSum.add(eval.gpaPoints().multiply(eval.gpaCredits()));
                        gpaCreditsDenom = gpaCreditsDenom.add(eval.gpaCredits());
                    }
                }
            }
        }

        // 2. Fallback to most recent posted/approved term marks if no live/current-period grades exist yet.
        if (creditsAttempted.signum() == 0) {
            Optional<Long> latestPostedPeriodId = jdbc.sql("""
                            SELECT TOP (1) tm.grading_period_id
                            FROM dbo.term_marks AS tm
                            JOIN dbo.grading_periods AS gp ON gp.id = tm.grading_period_id
                            WHERE tm.student_id = ?
                              AND tm.status COLLATE DATABASE_DEFAULT IN (N'posted', N'approved')
                            ORDER BY gp.ends_on DESC, gp.id DESC
                            """)
                    .param(studentId)
                    .query(Long.class)
                    .optional();

            if (latestPostedPeriodId.isPresent()) {
                Map<Long, TermMarkRow> priorMarks = loadTermMarksForPeriod(jdbc, studentId, latestPostedPeriodId.get());
                for (TermMarkRow tm : priorMarks.values()) {
                    if (!"posted".equalsIgnoreCase(tm.status()) && !"approved".equalsIgnoreCase(tm.status())) {
                        continue;
                    }
                    BigDecimal fallbackCredits = tm.creditsAttempted().signum() > 0
                            ? tm.creditsAttempted().setScale(2, RoundingMode.HALF_UP)
                            : tm.courseCredits().setScale(2, RoundingMode.HALF_UP);
                    if (fallbackCredits.signum() <= 0) {
                        continue;
                    }
                    SectionEval eval = evaluateTermMark(tm, fallbackCredits, scaleBands);
                    if (eval != null) {
                        creditsAttempted = creditsAttempted.add(eval.creditsAttempted());
                        creditsPassing = creditsPassing.add(eval.creditsPassing());
                        if (eval.gpaPoints() != null && eval.gpaCredits().signum() > 0) {
                            gpaWeightedSum = gpaWeightedSum.add(eval.gpaPoints().multiply(eval.gpaCredits()));
                            gpaCreditsDenom = gpaCreditsDenom.add(eval.gpaCredits());
                        }
                    }
                }
            }
        }

        // 3. Fallback to posted transcript entries (prior semester verification) via TranscriptSummaryService.
        if (creditsAttempted.signum() == 0) {
            TranscriptSummary summary = transcriptSummary.summarize(ds, studentId);
            List<TranscriptEntryRecord> entries = summary.entries();
            if (!entries.isEmpty()) {
                // Entries are ordered chronologically ascending by school_years.starts_on, term_label;
                // take the most recent (schoolYearId, termLabel) term for MHSAA prior-semester verification.
                TranscriptEntryRecord last = entries.getLast();
                long targetSyId = last.schoolYearId();
                String targetTerm = last.termLabel();
                for (TranscriptEntryRecord entry : entries) {
                    if (entry.schoolYearId() != targetSyId
                            || !Objects.equals(entry.termLabel(), targetTerm)
                            || entry.retakeExcludedFromCredit()) {
                        continue;
                    }
                    BigDecimal att = entry.creditsAttempted() == null
                            ? ZERO_CREDITS
                            : entry.creditsAttempted().setScale(2, RoundingMode.HALF_UP);
                    if (att.signum() <= 0) {
                        continue;
                    }
                    BigDecimal earned = entry.creditsEarned() == null
                            ? ZERO_CREDITS
                            : entry.creditsEarned().setScale(2, RoundingMode.HALF_UP).min(att);
                    creditsAttempted = creditsAttempted.add(att);
                    creditsPassing = creditsPassing.add(earned);
                    if (entry.countsInGpa() && !entry.retakeExcludedFromGpa()
                            && entry.gpaPoints() != null && entry.gpaCredits() != null
                            && entry.gpaCredits().signum() > 0) {
                        gpaWeightedSum = gpaWeightedSum.add(entry.gpaPoints().multiply(entry.gpaCredits()));
                        gpaCreditsDenom = gpaCreditsDenom.add(entry.gpaCredits());
                    }
                }
            }
        }

        BigDecimal passPct = computeCreditPassPct(creditsPassing, creditsAttempted);
        BigDecimal termGpa = gpaCreditsDenom.signum() > 0
                ? gpaWeightedSum.divide(gpaCreditsDenom, 3, RoundingMode.HALF_UP)
                : null;
        return new AcademicStanding(
                creditsAttempted.setScale(2, RoundingMode.HALF_UP),
                creditsPassing.setScale(2, RoundingMode.HALF_UP),
                passPct,
                termGpa);
    }

    private SectionEval evaluateLiveGradebookSection(
            JdbcClient jdbc,
            ScheduledSection sec,
            long gradingPeriodId,
            long studentId,
            List<GradeBand> scaleBands) {
        List<GradebookCalculator.AssignmentSpec> assignments = jdbc.sql("""
                        SELECT id, category_id, title, points_possible, counts_in_grade, extra_credit, active
                        FROM dbo.assignments
                        WHERE section_id = ?
                          AND grading_period_id = ?
                          AND active = 1
                          AND counts_in_grade = 1
                        ORDER BY sort_order ASC, id ASC
                        """)
                .params(sec.sectionId(), gradingPeriodId)
                .query((rs, n) -> new GradebookCalculator.AssignmentSpec(
                        rs.getLong("id"),
                        readNullableLong(rs, "category_id"),
                        rs.getString("title"),
                        rs.getBigDecimal("points_possible"),
                        rs.getBoolean("counts_in_grade"),
                        rs.getBoolean("extra_credit"),
                        rs.getBoolean("active")))
                .list();

        if (assignments.isEmpty()) {
            return null;
        }

        List<GradebookCalculator.CategorySpec> categories = jdbc.sql("""
                        SELECT id, name, weight_percent, drop_lowest, sort_order, active
                        FROM dbo.assignment_categories
                        WHERE section_id = ? AND active = 1
                        ORDER BY sort_order ASC, id ASC
                        """)
                .param(sec.sectionId())
                .query((rs, n) -> new GradebookCalculator.CategorySpec(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getBigDecimal("weight_percent"),
                        rs.getInt("drop_lowest"),
                        rs.getInt("sort_order"),
                        rs.getBoolean("active")))
                .list();

        List<GradebookCalculator.ScoreSpec> scores = jdbc.sql("""
                        SELECT gs.assignment_id, gs.student_id, gs.raw_score, gs.status_code
                        FROM dbo.gradebook_scores AS gs
                        JOIN dbo.assignments AS a ON a.id = gs.assignment_id
                        WHERE a.section_id = ?
                          AND a.grading_period_id = ?
                          AND a.active = 1
                          AND a.counts_in_grade = 1
                          AND gs.student_id = ?
                        """)
                .params(sec.sectionId(), gradingPeriodId, studentId)
                .query((rs, n) -> new GradebookCalculator.ScoreSpec(
                        rs.getLong("assignment_id"),
                        rs.getLong("student_id"),
                        rs.getBigDecimal("raw_score"),
                        ScoreStatus.fromDbValue(rs.getString("status_code")).orElse(ScoreStatus.SCORED)))
                .list();

        if (scores.isEmpty()) {
            return null;
        }

        GradebookCalculator.StudentGradeResult calc = GradebookCalculator.calculateStudent(
                studentId, categories, assignments, scores, scaleBands, sec.gpaWeightTier());
        if (calc == null || (calc.percent() == null && !calc.incomplete())) {
            return null;
        }

        BigDecimal attempted = sec.credits().setScale(2, RoundingMode.HALF_UP);
        BigDecimal passing = calc.earnsCredit() ? attempted : ZERO_CREDITS;
        BigDecimal gpaPts = calc.gpaPoints() != null ? calc.gpaPoints().setScale(3, RoundingMode.HALF_UP) : null;
        BigDecimal gpaCreds = (gpaPts != null && !calc.incomplete()) ? attempted : ZERO_CREDITS;
        return new SectionEval(attempted, passing, gpaPts, gpaCreds);
    }

    private SectionEval evaluateTermMark(
            TermMarkRow tm, BigDecimal defaultCredits, List<GradeBand> scaleBands) {
        BigDecimal attempted = tm.creditsAttempted().signum() > 0
                ? tm.creditsAttempted().setScale(2, RoundingMode.HALF_UP)
                : defaultCredits.setScale(2, RoundingMode.HALF_UP);
        if (attempted.signum() <= 0) {
            return null;
        }

        BigDecimal passing;
        BigDecimal gpaPts = tm.gpaPoints() != null ? tm.gpaPoints().setScale(3, RoundingMode.HALF_UP) : null;
        boolean countsInGpa = gpaPts != null;

        if (tm.letterGrade() != null && !tm.letterGrade().isBlank()) {
            MarkResolver.ResolvedMark resolved = MarkResolver.resolve(
                    tm.letterGrade(),
                    GradingScaleLoader.weightTierFromCourseLevel(tm.gpaWeightTier()),
                    "completed",
                    scaleBands,
                    GradingScaleLoader.WEIGHTING);
            if (tm.creditsEarned().signum() > 0) {
                passing = tm.creditsEarned().setScale(2, RoundingMode.HALF_UP).min(attempted);
            } else {
                passing = resolved.earnsCredit() ? attempted : ZERO_CREDITS;
            }
            if (gpaPts == null && resolved.countsInGpa()) {
                gpaPts = resolved.gpaPoints();
            }
            countsInGpa = resolved.countsInGpa() && gpaPts != null;
        } else if (tm.percentage() != null) {
            Optional<GradeBand> band = GradebookCalculator.resolveBand(tm.percentage(), scaleBands);
            if (tm.creditsEarned().signum() > 0) {
                passing = tm.creditsEarned().setScale(2, RoundingMode.HALF_UP).min(attempted);
            } else {
                passing = band.map(b -> b.earnsCredit() ? attempted : ZERO_CREDITS).orElse(ZERO_CREDITS);
            }
            if (gpaPts == null && band.isPresent()) {
                gpaPts = band.get().gpaPoints();
                countsInGpa = true;
            }
        } else {
            passing = tm.creditsEarned().signum() > 0
                    ? tm.creditsEarned().setScale(2, RoundingMode.HALF_UP).min(attempted)
                    : ZERO_CREDITS;
        }

        BigDecimal gpaCreds = countsInGpa ? attempted : ZERO_CREDITS;
        return new SectionEval(attempted, passing, gpaPts, gpaCreds);
    }

    // ---- Database Loaders ------------------------------------------------------------------------------

    private List<RosterTarget> loadActiveRosterTargets(JdbcClient jdbc, long schoolId, long schoolYearId) {
        return jdbc.sql("""
                        SELECT t.id AS team_id, t.team_type,
                               t.mhsaa_credit_pct_min, t.min_gpa,
                               t.requires_physical, t.fee_athletic_program_id,
                               rm.student_id, rm.roster_status,
                               CASE
                                   WHEN t.fee_athletic_program_id IS NOT NULL THEN
                                       CASE WHEN pf.student_id IS NOT NULL THEN 0 ELSE 1 END
                                   WHEN t.team_type COLLATE DATABASE_DEFAULT = N'athletics' THEN
                                       CASE WHEN gf.student_id IS NOT NULL THEN 0 ELSE 1 END
                                   ELSE 1
                               END AS fee_cleared
                        FROM dbo.activity_teams AS t
                        JOIN dbo.activity_roster_members AS rm
                          ON rm.team_id = t.id
                         AND rm.roster_status COLLATE DATABASE_DEFAULT IN (N'active', N'probation', N'suspended')
                        LEFT JOIN (
                            SELECT DISTINCT ae.program_id, ae.student_id
                            FROM dbo.fee_athletic_enrollments AS ae
                            JOIN dbo.fee_student_obligations AS ob ON ob.id = ae.obligation_id
                            WHERE ob.remaining_balance > 0.00
                              AND ob.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                        ) AS pf
                          ON pf.program_id = t.fee_athletic_program_id
                         AND pf.student_id = rm.student_id
                        LEFT JOIN (
                            SELECT DISTINCT ob.student_id, ob.school_year_id
                            FROM dbo.fee_student_obligations AS ob
                            WHERE ob.fee_category COLLATE DATABASE_DEFAULT = N'athletics'
                              AND ob.remaining_balance > 0.00
                              AND ob.status COLLATE DATABASE_DEFAULT IN (N'open', N'partially_paid')
                        ) AS gf
                          ON gf.student_id = rm.student_id
                         AND gf.school_year_id = t.school_year_id
                        WHERE t.school_id = ?
                          AND t.school_year_id = ?
                          AND t.active = 1
                        ORDER BY t.id ASC, rm.student_id ASC
                        """)
                .params(schoolId, schoolYearId)
                .query((rs, n) -> new RosterTarget(
                        rs.getLong("team_id"),
                        rs.getLong("student_id"),
                        rs.getString("roster_status"),
                        rs.getBigDecimal("mhsaa_credit_pct_min"),
                        rs.getBigDecimal("min_gpa"),
                        rs.getBoolean("requires_physical"),
                        rs.getInt("fee_cleared") == 1))
                .list();
    }

    private Map<Long, ClearanceInfo> loadClearancesForStudents(
            JdbcClient jdbc,
            SchoolYearInfo schoolYear,
            Set<Long> studentIds,
            LocalDate evalDate) {
        if (studentIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(", ", studentIds.stream().map(id -> "?").toList());
        List<Object> params = new ArrayList<>();
        params.add(schoolYear.id());
        params.addAll(studentIds);

        Map<Long, ClearanceInfo> result = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT student_id, physical_exam_date, physical_expires_on,
                               concussion_ack_on, parent_consent_on
                        FROM dbo.athletic_clearances
                        WHERE school_year_id = ?
                          AND student_id IN (""" + placeholders + ")")
                .params(params)
                .query((rs, n) -> {
                    long studentId = rs.getLong("student_id");
                    LocalDate examDate = readLocalDate(rs, "physical_exam_date");
                    LocalDate storedExp = readLocalDate(rs, "physical_expires_on");
                    LocalDate concAck = readLocalDate(rs, "concussion_ack_on");
                    LocalDate parentConsent = readLocalDate(rs, "parent_consent_on");
                    LocalDate effectiveExp = storedExp != null
                            ? storedExp
                            : computeMhsaaPhysicalExpiration(examDate, schoolYear.startsOn(), schoolYear.endsOn());
                    String status = deriveClearanceStatus(
                            examDate, effectiveExp, concAck, parentConsent,
                            schoolYear.startsOn(), schoolYear.endsOn(), evalDate);
                    result.put(studentId, new ClearanceInfo(status, effectiveExp));
                    return null;
                })
                .list();
        return result;
    }

    private List<ScheduledSection> loadScheduledSections(
            JdbcClient jdbc, long studentId, long schoolYearId, Long termId) {
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT sec.id AS section_id, c.credits, c.gpa_weight_tier
                FROM dbo.student_schedules AS ss
                JOIN dbo.sections AS sec ON sec.id = ss.section_id
                JOIN dbo.courses AS c ON c.id = sec.course_id
                WHERE ss.student_id = ?
                  AND ss.status COLLATE DATABASE_DEFAULT IN (N'active', N'completed')
                  AND sec.school_year_id = ?
                  AND sec.active = 1
                """);
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.add(schoolYearId);
        if (termId != null) {
            sql.append(" AND (sec.term_id IS NULL OR sec.term_id = ?) ");
            params.add(termId);
        }
        sql.append(" ORDER BY sec.id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new ScheduledSection(
                        rs.getLong("section_id"),
                        rs.getBigDecimal("credits"),
                        rs.getString("gpa_weight_tier")))
                .list();
    }

    private Map<Long, TermMarkRow> loadTermMarksForPeriod(
            JdbcClient jdbc, long studentId, long gradingPeriodId) {
        Map<Long, TermMarkRow> map = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT tm.section_id, tm.percentage, tm.letter_grade, tm.gpa_points,
                               tm.credits_attempted, tm.credits_earned, tm.status,
                               c.credits AS course_credits, c.gpa_weight_tier
                        FROM dbo.term_marks AS tm
                        JOIN dbo.sections AS sec ON sec.id = tm.section_id
                        JOIN dbo.courses AS c ON c.id = sec.course_id
                        WHERE tm.student_id = ?
                          AND tm.grading_period_id = ?
                        """)
                .params(studentId, gradingPeriodId)
                .query((rs, n) -> {
                    TermMarkRow row = new TermMarkRow(
                            rs.getLong("section_id"),
                            rs.getBigDecimal("percentage"),
                            rs.getString("letter_grade"),
                            rs.getBigDecimal("gpa_points"),
                            rs.getBigDecimal("credits_attempted"),
                            rs.getBigDecimal("credits_earned"),
                            rs.getString("status"),
                            rs.getBigDecimal("course_credits"),
                            rs.getString("gpa_weight_tier"));
                    map.put(row.sectionId(), row);
                    return null;
                })
                .list();
        return map;
    }

    private SchoolYearInfo resolveSchoolYearForDate(JdbcClient jdbc, LocalDate date) {
        return jdbc.sql("""
                        SELECT TOP (1) id, name, starts_on, ends_on
                        FROM dbo.school_years
                        ORDER BY
                            CASE WHEN ? BETWEEN starts_on AND ends_on THEN 0
                                 WHEN is_current = 1 THEN 1
                                 ELSE 2 END,
                            starts_on DESC, id DESC
                        """)
                .param(Date.valueOf(date))
                .query((rs, n) -> new SchoolYearInfo(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate()))
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school years configured."));
    }

    private GradingPeriodInfo resolveGradingPeriod(
            JdbcClient jdbc, long schoolId, long schoolYearId, LocalDate auditWeekOf) {
        return jdbc.sql("""
                        SELECT TOP (1) id, term_id, name, status
                        FROM dbo.grading_periods
                        WHERE school_year_id = ?
                          AND (school_id = ? OR school_id IS NULL)
                        ORDER BY
                            CASE WHEN ? BETWEEN starts_on AND ends_on THEN 0
                                 WHEN starts_on <= ? THEN 1
                                 ELSE 2 END,
                            CASE WHEN school_id = ? THEN 0 ELSE 1 END,
                            CASE WHEN status COLLATE DATABASE_DEFAULT = N'open' THEN 0 ELSE 1 END,
                            ends_on DESC, id DESC
                        """)
                .params(schoolYearId, schoolId, Date.valueOf(auditWeekOf), Date.valueOf(auditWeekOf), schoolId)
                .query((rs, n) -> new GradingPeriodInfo(
                        rs.getLong("id"),
                        readNullableLong(rs, "term_id"),
                        rs.getString("name"),
                        rs.getString("status")))
                .optional()
                .orElse(null);
    }

    private Optional<EligibilityAuditRunDetail> loadAuditRunDetail(JdbcClient jdbc, long auditRunId) {
        Optional<EligibilityAuditRunRow> run = jdbc.sql("""
                        SELECT r.id, r.school_id, sc.name AS school_name,
                               r.school_year_id, sy.name AS school_year_name,
                               r.grading_period_id, gp.name AS grading_period_name,
                               r.audit_week_of, r.trigger_source,
                               r.total_students, r.eligible_count, r.probation_count, r.ineligible_count,
                               r.created_by_user_id, u.display_name AS created_by_name,
                               r.created_at
                        FROM dbo.eligibility_audit_runs AS r
                        JOIN dbo.schools AS sc ON sc.id = r.school_id
                        JOIN dbo.school_years AS sy ON sy.id = r.school_year_id
                        LEFT JOIN dbo.grading_periods AS gp ON gp.id = r.grading_period_id
                        LEFT JOIN dbo.users AS u ON u.id = r.created_by_user_id
                        WHERE r.id = ?
                        """)
                .param(auditRunId)
                .query(MhsaaEligibilityAuditService::mapAuditRunRow)
                .optional();

        if (run.isEmpty()) {
            return Optional.empty();
        }

        List<EligibilityAuditStudentRow> rows = jdbc.sql("""
                        SELECT ear.id, ear.audit_run_id,
                               ear.team_id, t.name AS team_name, t.team_type, t.season_code, t.level_code,
                               ear.student_id, st.sis_id AS student_sis_id,
                               (st.last_name COLLATE DATABASE_DEFAULT + N', ' + st.first_name COLLATE DATABASE_DEFAULT) AS student_name,
                               st.grade_level,
                               ear.credits_attempted, ear.credits_passing, ear.credit_pass_pct, ear.term_gpa,
                               ear.clearance_status, ear.fee_cleared, ear.eligibility_status,
                               ear.reason_codes_json, ear.created_at
                        FROM dbo.eligibility_audit_rows AS ear
                        JOIN dbo.activity_teams AS t ON t.id = ear.team_id
                        JOIN dbo.students AS st ON st.id = ear.student_id
                        WHERE ear.audit_run_id = ?
                        ORDER BY t.season_code ASC, t.name ASC, st.last_name ASC, st.first_name ASC, ear.id ASC
                        """)
                .param(auditRunId)
                .query(MhsaaEligibilityAuditService::mapAuditStudentRow)
                .list();

        return Optional.of(new EligibilityAuditRunDetail(run.get(), rows));
    }

    private static EligibilityAuditRunRow mapAuditRunRow(ResultSet rs, int rowNum) throws SQLException {
        Long gradingPeriodId = readNullableLong(rs, "grading_period_id");
        Long createdByUserId = readNullableLong(rs, "created_by_user_id");
        return new EligibilityAuditRunRow(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("school_year_id"),
                rs.getString("school_year_name"),
                gradingPeriodId,
                rs.getString("grading_period_name"),
                readLocalDate(rs, "audit_week_of"),
                rs.getString("trigger_source"),
                rs.getInt("total_students"),
                rs.getInt("eligible_count"),
                rs.getInt("probation_count"),
                rs.getInt("ineligible_count"),
                createdByUserId,
                rs.getString("created_by_name"),
                fromUtcTimestamp(rs.getTimestamp("created_at")));
    }

    private static EligibilityAuditStudentRow mapAuditStudentRow(ResultSet rs, int rowNum) throws SQLException {
        return new EligibilityAuditStudentRow(
                rs.getLong("id"),
                rs.getLong("audit_run_id"),
                rs.getLong("team_id"),
                rs.getString("team_name"),
                rs.getString("team_type"),
                rs.getString("season_code"),
                rs.getString("level_code"),
                rs.getLong("student_id"),
                rs.getString("student_sis_id"),
                rs.getString("student_name"),
                rs.getString("grade_level"),
                rs.getBigDecimal("credits_attempted"),
                rs.getBigDecimal("credits_passing"),
                rs.getBigDecimal("credit_pass_pct"),
                rs.getBigDecimal("term_gpa"),
                rs.getString("clearance_status"),
                rs.getBoolean("fee_cleared"),
                rs.getString("eligibility_status"),
                AthleticsRosterAndClearanceService.parseReasonCodes(rs.getString("reason_codes_json")),
                fromUtcTimestamp(rs.getTimestamp("created_at")));
    }

    // ---- Internal Records & Utilities ------------------------------------------------------------------

    record SchoolYearInfo(long id, String name, LocalDate startsOn, LocalDate endsOn) {}

    record GradingPeriodInfo(long id, Long termId, String name, String status) {}

    record RosterTarget(
            long teamId,
            long studentId,
            String rosterStatus,
            BigDecimal mhsaaCreditPctMin,
            BigDecimal minGpa,
            boolean requiresPhysical,
            boolean feeCleared) {}

    record ClearanceInfo(String status, LocalDate physicalExpiresOn) {}

    record ScheduledSection(long sectionId, BigDecimal credits, String gpaWeightTier) {}

    record TermMarkRow(
            long sectionId,
            BigDecimal percentage,
            String letterGrade,
            BigDecimal gpaPoints,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            String status,
            BigDecimal courseCredits,
            String gpaWeightTier) {}

    record SectionEval(
            BigDecimal creditsAttempted,
            BigDecimal creditsPassing,
            BigDecimal gpaPoints,
            BigDecimal gpaCredits) {}

    record AcademicStanding(
            BigDecimal creditsAttempted,
            BigDecimal creditsPassing,
            BigDecimal creditPassPct,
            BigDecimal termGpa) {

        static AcademicStanding empty() {
            return new AcademicStanding(ZERO_CREDITS, ZERO_CREDITS, ZERO_PASS_PCT, null);
        }
    }

    record EvaluatedAuditRow(
            long teamId,
            long studentId,
            BigDecimal creditsAttempted,
            BigDecimal creditsPassing,
            BigDecimal creditPassPct,
            BigDecimal termGpa,
            String clearanceStatus,
            boolean feeCleared,
            String eligibilityStatus,
            List<String> reasonCodes) {}

    private static String normalizeTriggerSource(String triggerSource, Long actorUserId) {
        if (triggerSource == null || triggerSource.isBlank()) {
            return actorUserId == null ? TRIGGER_SCHEDULED : TRIGGER_MANUAL;
        }
        String normalized = triggerSource.trim().toLowerCase(Locale.ROOT);
        if (!VALID_TRIGGER_SOURCES.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported triggerSource: " + triggerSource);
        }
        return normalized;
    }

    private static String writeReasonCodesJson(List<String> reasonCodes) {
        try {
            return JSON.writeValueAsString(reasonCodes == null ? List.of() : reasonCodes);
        } catch (JacksonException e) {
            return "[]";
        }
    }

    private static Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static LocalDate readLocalDate(ResultSet rs, String column) throws SQLException {
        Date d = rs.getDate(column);
        return d == null ? null : d.toLocalDate();
    }

    private static Object nullableLong(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableDecimal(BigDecimal value) {
        return value == null ? new SqlParameterValue(Types.DECIMAL, null) : value;
    }
}
