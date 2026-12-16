package org.hydrogen.domain.assessments;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentDashboard;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentFamily;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentImportBatchRow;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentImportResult;
import org.hydrogen.domain.assessments.AssessmentModels.AssessmentScoreRow;
import org.hydrogen.domain.assessments.AssessmentModels.FamilyProficiencySummary;
import org.hydrogen.domain.assessments.AssessmentModels.IripSignOffView;
import org.hydrogen.domain.assessments.AssessmentModels.ProficiencyLevel;
import org.hydrogen.domain.assessments.AssessmentModels.Rbg3AlertRow;
import org.hydrogen.domain.assessments.AssessmentModels.RecordAssessmentCommand;
import org.hydrogen.domain.assessments.AssessmentModels.SchoolOption;
import org.hydrogen.domain.assessments.AssessmentModels.StudentAssessmentProfile;
import org.hydrogen.domain.assessments.AssessmentModels.UnscreenedK3StudentRow;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Longitudinal Assessment Repository service ({@code V058}):
 * <ul>
 *   <li>Multi-family state &amp; benchmark assessment score storage (M-STEP, PSAT/SAT, MI-Access,
 *       WIDA ACCESS, NWEA MAP, i-Ready, DIBELS, and Local Benchmark);</li>
 *   <li>Bounded RFC-4180 CSV importer (max 15 MB, max 25,000 rows) with dry-run preview, flexible
 *       K-12 vendor header mapping, scope-enforced student matching, idempotent upserts, and batch
 *       audit logging in {@code dbo.assessment_import_batches};</li>
 *   <li>Automatic Michigan Read by Grade Three (RBG3, {@code MCL 380.1280f}) alert engine flagging
 *       K-3 reading/ELA/literacy scores that are not proficient or at/below the 25th percentile;</li>
 *   <li>One-click {@code reading_irip} launch into {@code dbo.mtss_intervention_plans} linked back
 *       to {@code dbo.student_assessments.linked_irip_plan_id}.</li>
 * </ul>
 *
 * <p>All audited writes run through {@link ActorContextConnection} so SQL Server's set-based
 * {@code dbo.record_changes} triggers capture {@code sis_actor_user_id}. All scores and proficiency
 * percentages use exact {@link BigDecimal} arithmetic (zero floating-point math).
 */
@Service
public class AssessmentRepositoryService {

    public static final int MAX_CSV_BYTES = 15 * 1024 * 1024;
    public static final int MAX_CSV_ROWS = 25_000;
    /** Michigan Read by Grade Three (MCL 380.1280f) M-STEP Grade 3 ELA statutory cut score. */
    public static final BigDecimal MSTEP_GRADE_3_ELA_RBG3_CUT_SCORE = new BigDecimal("1271");
    /** Michigan MCL 380.1280f(2) fall K-3 literacy screening window in school days. */
    public static final int FALL_SCREENING_SCHOOL_DAY_DEADLINE = 30;

    private static final int MAX_PREVIEW_ERRORS = 100;
    private static final int MAX_FILE_NAME_LENGTH = 260;
    private static final int MAX_SUBJECT_LENGTH = 64;
    private static final int MAX_GRADE_LENGTH = 10;
    private static final int MAX_NOTES_LENGTH = 500;
    private static final int MAX_STRUCTURED_LITERACY_FOCUS_LENGTH = 160;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal ZERO_PCT = new BigDecimal("0.0");
    private static final BigDecimal MAX_SCALE_SCORE = new BigDecimal("9999999.99");
    private static final BigDecimal MIN_SCALE_SCORE = new BigDecimal("-9999999.99");

    private static final Set<String> RBG3_GRADES = Set.of("00", "K", "KG", "0K", "1", "01", "2", "02", "3", "03");
    private static final List<DateTimeFormatter> DATE_FORMATTERS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("M/d/uuuu", Locale.US),
            DateTimeFormatter.ofPattern("MM/dd/uuuu", Locale.US),
            DateTimeFormatter.ofPattern("uuuu/M/d", Locale.US),
            DateTimeFormatter.ofPattern("M-d-uuuu", Locale.US));

    private final StudentScopeService studentScopeService;

    @Autowired
    public AssessmentRepositoryService(StudentScopeService studentScopeService) {
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
    }

    public AssessmentRepositoryService() {
        this(new StudentScopeService());
    }

    // ---- Permission checks -------------------------------------------------------------------------------

    /**
     * Returns {@code true} when {@code actorUserId} is an active user with an active, non-ended
     * role assignment holding {@code assessments.view} or {@code assessments.manage}.
     */
    public boolean canView(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (?, ?)
                        """)
                .params(actorUserId, AssessmentModels.PERM_ASSESSMENTS_VIEW, AssessmentModels.PERM_ASSESSMENTS_MANAGE)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    /**
     * Returns {@code true} when {@code actorUserId} is an active user with an active, non-ended
     * role assignment holding {@code assessments.manage}.
     */
    public boolean canManage(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                        """)
                .params(actorUserId, AssessmentModels.PERM_ASSESSMENTS_MANAGE)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    // ---- Dashboard & Student Profiles --------------------------------------------------------------------

    /**
     * Loads the scope-enforced assessment analytics dashboard, including per-family proficiency
     * summaries, Michigan Read by Grade Three (RBG3) alerts, filtered score rows, and recent CSV
     * import batch audit logs.
     */
    public AssessmentDashboard loadDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String familyFilter,
            String subjectFilter,
            String proficiencyFilter) {
        Objects.requireNonNull(ds, "ds");
        requireViewAccess(ds, actorUserId);

        boolean canManage = canManage(ds, actorUserId);
        JdbcClient jdbc = JdbcClient.create(ds);
        List<SchoolOption> schools = loadVisibleSchools(jdbc, actorUserId);
        ScopeFilter scope = buildAssessmentStudentScope(ds, jdbc, actorUserId);

        List<AssessmentImportBatchRow> recentBatches = loadRecentBatches(jdbc);

        if (scope.isNone()) {
            return new AssessmentDashboard(
                    schools,
                    List.of(),
                    List.of(),
                    List.of(),
                    recentBatches,
                    0,
                    0,
                    ZERO_PCT,
                    canManage);
        }

        AssessmentFamily normalizedFamily = parseOptionalFamily(familyFilter);
        ProficiencyLevel normalizedProficiency = parseOptionalProficiency(proficiencyFilter);
        String normalizedSubject = normalizeFilterText(subjectFilter);

        List<AssessmentScoreRow> scores = loadFilteredScores(
                jdbc, scope, schoolId, normalizedFamily, normalizedSubject, normalizedProficiency);

        List<FamilyProficiencySummary> familySummaries = summarizeByFamily(scores);
        BigDecimal overallProficientPct = computeOverallProficientPct(scores);

        List<Rbg3AlertRow> rbg3Alerts = loadRbg3Alerts(jdbc, scope, schoolId);
        int openRbg3AlertsCount = 0;
        for (Rbg3AlertRow alert : rbg3Alerts) {
            if (!alert.hasActiveIrip()) {
                openRbg3AlertsCount++;
            }
        }

        return new AssessmentDashboard(
                schools,
                familySummaries,
                rbg3Alerts,
                scores,
                recentBatches,
                scores.size(),
                openRbg3AlertsCount,
                overallProficientPct,
                canManage);
    }

    /**
     * Loads a single student's longitudinal assessment profile for an authorized staff member,
     * strictly verifying both {@code assessments.view} and student scope.
     */
    public StudentAssessmentProfile loadStudentProfile(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        requireViewAccess(ds, actorUserId);
        if (studentId <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        if (!studentExists(jdbc, studentId)) {
            throw new IllegalArgumentException("Student not found: " + studentId);
        }
        if (!isStudentInScope(ds, jdbc, actorUserId, studentId)) {
            throw new AssessmentAccessDeniedException(
                    "You do not have scope to view assessments for student " + studentId + ".");
        }

        return buildStudentProfile(jdbc, studentId, canManage(ds, actorUserId));
    }

    /**
     * Loads a student's longitudinal assessment profile for the parent/student portal without a staff
     * permission check (guardian/student authorization is enforced upstream by {@code PortalAccessService}).
     */
    public StudentAssessmentProfile loadPortalAssessmentProfile(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        if (!studentExists(jdbc, studentId)) {
            throw new IllegalArgumentException("Student not found: " + studentId);
        }
        return buildStudentProfile(jdbc, studentId, false);
    }

    // ---- Manual Score Entry ------------------------------------------------------------------------------

    /**
     * Records or updates a single student assessment score inside {@link ActorContextConnection},
     * automatically computing the Michigan Read by Grade Three (RBG3) flag.
     */
    public AssessmentScoreRow recordScore(DataSource ds, long actorUserId, RecordAssessmentCommand command) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(command, "command");
        requireManageAccess(ds, actorUserId);

        if (command.studentId() <= 0) {
            throw new IllegalArgumentException("studentId must be positive.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        ScopedStudent student = loadStudentRow(jdbc, command.studentId());
        if (student == null) {
            throw new IllegalArgumentException("Student not found: " + command.studentId());
        }
        if (!isStudentInScope(ds, jdbc, actorUserId, command.studentId())) {
            throw new AssessmentAccessDeniedException(
                    "You do not have scope to record assessments for student " + command.studentId() + ".");
        }

        AssessmentFamily family = AssessmentFamily.fromDbValue(command.assessmentFamily());
        String subjectArea = requireText(command.subjectArea(), "Subject area", MAX_SUBJECT_LENGTH);
        LocalDate administeredOn = Objects.requireNonNull(command.administeredOn(), "administeredOn is required.");
        String window = normalizeWindow(command.administrationWindow(), family, administeredOn);
        String gradeTested = resolveGradeTested(command.gradeTested(), student.gradeLevel());
        BigDecimal scaleScore = normalizeScaleScore(command.scaleScore());
        Integer percentile = validatePercentile(command.percentile(), "Percentile");
        ProficiencyLevel proficiency = ProficiencyLevel.fromDbValue(command.proficiencyLevel());
        Integer growthPercentile = validatePercentile(command.growthPercentile(), "Growth percentile");
        Integer lexileScore = command.lexileScore();
        String notes = trimToNull(command.notes(), MAX_NOTES_LENGTH);
        boolean mdeApprovedDyslexiaScreener = command.isMdeApprovedDyslexiaScreener();
        boolean dyslexiaRiskFlagged = command.dyslexiaRiskFlagged();
        String subskillScoresJson = normalizeOptionalJson(command.subskillScoresJson());
        boolean rbg3Flagged = isRbg3Flagged(
                family, gradeTested, subjectArea, proficiency, percentile, scaleScore, dyslexiaRiskFlagged);
        Long schoolYearId = resolveSchoolYearIdForDate(jdbc, administeredOn);

        long savedId;
        try {
            savedId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long id = upsertAssessmentRow(
                            conn,
                            student.id(),
                            student.schoolId(),
                            schoolYearId,
                            family,
                            subjectArea,
                            window,
                            administeredOn,
                            gradeTested,
                            scaleScore,
                            percentile,
                            proficiency,
                            growthPercentile,
                            lexileScore,
                            rbg3Flagged,
                            mdeApprovedDyslexiaScreener,
                            dyslexiaRiskFlagged,
                            subskillScoresJson,
                            null,
                            notes,
                            actorUserId);
                    conn.commit();
                    return id;
                } catch (Throwable t) {
                    rollbackQuietly(conn, t);
                    if (t instanceof SQLException sqle) {
                        throw sqle;
                    }
                    if (t instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException("Failed to record assessment score.", t);
                } finally {
                    restoreAutoCommitQuietly(conn, prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record assessment score.", e);
        }

        return loadSingleScoreById(jdbc, savedId);
    }

    // ---- Multi-Family RFC-4180 CSV Importer --------------------------------------------------------------

    /**
     * Parses and validates a K-12 vendor assessment CSV (bounded at 15 MB and 25,000 rows), matches
     * students strictly within the actor's scope, upserts records on the natural key when
     * {@code dryRun} is {@code false}, flags Michigan Read by Grade Three (RBG3) alerts, and logs
     * an audit batch row in {@code dbo.assessment_import_batches}.
     */
    public AssessmentImportResult importCsv(
            DataSource ds,
            long actorUserId,
            String assessmentFamily,
            String fileName,
            byte[] csvBytes,
            boolean dryRun) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);

        AssessmentFamily family = AssessmentFamily.fromDbValue(assessmentFamily);
        if (csvBytes == null || csvBytes.length == 0) {
            throw new IllegalArgumentException("CSV file must not be empty.");
        }
        if (csvBytes.length > MAX_CSV_BYTES) {
            throw new IllegalArgumentException(
                    "CSV file exceeds maximum allowed size of " + MAX_CSV_BYTES + " bytes.");
        }

        String safeFileName = sanitizeFileName(fileName);
        List<List<String>> parsedRows = parseRfc4180Csv(csvBytes);
        if (parsedRows.isEmpty()) {
            throw new IllegalArgumentException("CSV file contains no header row.");
        }

        HeaderMap headers = HeaderMap.fromHeaderRow(parsedRows.getFirst());
        if (headers.localIdCol() < 0 && headers.stateIdCol() < 0) {
            throw new IllegalArgumentException(
                    "CSV header must contain a student identifier column (Local ID / Student ID / sis_id or State ID / UIC).");
        }

        int dataRowCount = parsedRows.size() - 1;
        if (dataRowCount > MAX_CSV_ROWS) {
            throw new IllegalArgumentException(
                    "CSV file contains " + dataRowCount + " rows, exceeding maximum limit of " + MAX_CSV_ROWS + " rows.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        StudentLookupIndex lookup = loadScopedStudents(ds, jdbc, actorUserId);
        List<SchoolYearSpan> schoolYears = loadSchoolYearSpans(jdbc);
        Long currentSchoolYearId = schoolYears.stream()
                .filter(SchoolYearSpan::current)
                .map(SchoolYearSpan::id)
                .findFirst()
                .orElse(schoolYears.isEmpty() ? null : schoolYears.getFirst().id());

        List<ValidatedImportRow> validRows = new ArrayList<>();
        List<String> previewErrors = new ArrayList<>();
        int totalRows = 0;
        int matchedRows = 0;
        int skippedRows = 0;
        int rbg3AlertsTriggered = 0;

        for (int i = 1; i < parsedRows.size(); i++) {
            List<String> row = parsedRows.get(i);
            if (isBlankRow(row)) {
                continue;
            }
            totalRows++;
            int csvLineNumber = i + 1;

            String localId = headers.value(row, headers.localIdCol());
            String stateId = headers.value(row, headers.stateIdCol());

            ScopedStudent student = lookup.find(localId, stateId);
            if (student == null) {
                skippedRows++;
                addPreviewError(
                        previewErrors,
                        "Row " + csvLineNumber + ": Student not found in scope (Local ID='"
                                + localId + "', State ID='" + stateId + "').");
                continue;
            }

            try {
                String subjectArea = resolveImportSubject(headers.value(row, headers.subjectCol()), family);
                LocalDate administeredOn = parseDateFlexible(headers.value(row, headers.testDateCol()));
                if (administeredOn == null) {
                    throw new IllegalArgumentException("Missing or invalid Test Date / Administered On.");
                }
                String window = normalizeWindow(headers.value(row, headers.windowCol()), family, administeredOn);
                String gradeTested = resolveGradeTested(headers.value(row, headers.gradeCol()), student.gradeLevel());
                BigDecimal scaleScore = parseOptionalBigDecimal(headers.value(row, headers.scaleScoreCol()));
                Integer percentile = parseOptionalPercentile(headers.value(row, headers.percentileCol()), "Percentile");
                ProficiencyLevel proficiency = parseProficiencyFlexible(
                        headers.value(row, headers.proficiencyCol()), percentile);
                Integer growthPercentile = parseOptionalPercentile(
                        headers.value(row, headers.growthPercentileCol()), "Growth Percentile");
                Integer lexileScore = parseOptionalLexile(headers.value(row, headers.lexileCol()));
                String notes = trimToNull(headers.value(row, headers.notesCol()), MAX_NOTES_LENGTH);
                boolean mdeApprovedDyslexiaScreener = parseOptionalBoolean(
                        headers.value(row, headers.dyslexiaScreenerCol()));
                boolean dyslexiaRiskFlagged = parseOptionalBoolean(
                        headers.value(row, headers.dyslexiaRiskCol()));
                String subskillScoresJson = normalizeOptionalJson(
                        headers.value(row, headers.subskillScoresCol()));
                boolean rbg3Flagged = isRbg3Flagged(
                        family, gradeTested, subjectArea, proficiency, percentile, scaleScore, dyslexiaRiskFlagged);
                Long schoolYearId = resolveSchoolYearFromSpans(schoolYears, administeredOn, currentSchoolYearId);

                matchedRows++;
                if (rbg3Flagged) {
                    rbg3AlertsTriggered++;
                }
                validRows.add(new ValidatedImportRow(
                        student.id(),
                        student.schoolId(),
                        schoolYearId,
                        subjectArea,
                        window,
                        administeredOn,
                        gradeTested,
                        scaleScore,
                        percentile,
                        proficiency,
                        growthPercentile,
                        lexileScore,
                        rbg3Flagged,
                        mdeApprovedDyslexiaScreener,
                        dyslexiaRiskFlagged,
                        subskillScoresJson,
                        notes));
            } catch (IllegalArgumentException ex) {
                skippedRows++;
                addPreviewError(previewErrors, "Row " + csvLineNumber + ": " + ex.getMessage());
            }
        }

        final int finalTotalRows = totalRows;
        final int finalSkippedRows = skippedRows;
        final int finalRbg3Alerts = rbg3AlertsTriggered;
        final int finalImportedRows = dryRun ? 0 : validRows.size();
        final String batchStatus = dryRun ? "dry_run" : "committed";

        long batchId;
        try {
            batchId = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long createdBatchId = insertImportBatch(
                            conn,
                            family,
                            safeFileName,
                            batchStatus,
                            finalTotalRows,
                            finalImportedRows,
                            finalSkippedRows,
                            finalRbg3Alerts,
                            actorUserId);

                    if (!dryRun) {
                        for (ValidatedImportRow item : validRows) {
                            upsertAssessmentRow(
                                    conn,
                                    item.studentId(),
                                    item.schoolId(),
                                    item.schoolYearId(),
                                    family,
                                    item.subjectArea(),
                                    item.administrationWindow(),
                                    item.administeredOn(),
                                    item.gradeTested(),
                                    item.scaleScore(),
                                    item.percentile(),
                                    item.proficiencyLevel(),
                                    item.growthPercentile(),
                                    item.lexileScore(),
                                    item.rbg3Flagged(),
                                    item.isMdeApprovedDyslexiaScreener(),
                                    item.dyslexiaRiskFlagged(),
                                    item.subskillScoresJson(),
                                    createdBatchId,
                                    item.notes(),
                                    actorUserId);
                        }
                    }

                    conn.commit();
                    return createdBatchId;
                } catch (Throwable t) {
                    rollbackQuietly(conn, t);
                    if (t instanceof SQLException sqle) {
                        throw sqle;
                    }
                    if (t instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException("Failed to import assessment CSV batch.", t);
                } finally {
                    restoreAutoCommitQuietly(conn, prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to import assessment CSV batch.", e);
        }

        return new AssessmentImportResult(
                batchId,
                safeFileName,
                family.displayLabel(),
                dryRun,
                finalTotalRows,
                matchedRows,
                finalImportedRows,
                finalSkippedRows,
                finalRbg3Alerts,
                previewErrors);
    }

    // ---- One-Click Michigan Read by Grade Three (RBG3) IRIP Launch ---------------------------------------

    /**
     * Launches a {@code tier_2} {@code reading_irip} plan in {@code dbo.mtss_intervention_plans}
     * from a flagged assessment (reusing an existing active {@code reading_irip} if the student
     * already has one), links {@code dbo.student_assessments.linked_irip_plan_id}, and returns
     * the MTSS intervention plan ID.
     */
    public long createRbg3IripFromAssessment(DataSource ds, long actorUserId, long assessmentId) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);
        if (assessmentId <= 0) {
            throw new IllegalArgumentException("assessmentId must be positive.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        AssessmentIripSource source = loadAssessmentForIrip(jdbc, assessmentId);
        if (source == null) {
            throw new IllegalArgumentException("Assessment not found: " + assessmentId);
        }
        if (!isStudentInScope(ds, jdbc, actorUserId, source.studentId())) {
            throw new AssessmentAccessDeniedException(
                    "You do not have scope to launch an IRIP for student " + source.studentId() + ".");
        }

        Long fallbackSchoolYearId = resolveSchoolYearIdForDate(jdbc, source.administeredOn());
        long resolvedSchoolYearId = source.schoolYearId() != null
                ? source.schoolYearId()
                : (fallbackSchoolYearId != null ? fallbackSchoolYearId : -1L);
        if (resolvedSchoolYearId <= 0) {
            throw new IllegalStateException("No active school year found for IRIP creation.");
        }

        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        AssessmentFamily family = AssessmentFamily.fromDbValue(source.assessmentFamily());
        ProficiencyLevel proficiency = ProficiencyLevel.fromDbValue(source.proficiencyLevel());

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    Long existingPlanId = findActiveReadingIripPlanId(conn, source.studentId());
                    long planId;
                    if (existingPlanId != null) {
                        planId = existingPlanId;
                    } else {
                        String goalStatement = truncate(
                                "Achieve grade-level reading proficiency under Michigan Read by Grade Three (MCL 380.1280f) "
                                        + "following " + family.displayLabel() + " " + source.subjectArea()
                                        + " Grade " + source.gradeTested() + " result (" + proficiency.displayLabel()
                                        + (source.percentile() != null ? ", " + source.percentile() + "th percentile" : "")
                                        + ").",
                                1000);
                        String strategySummary = truncate(
                                "Provide Tier 2 evidence-based structured literacy small-group instruction targeting "
                                        + "phonemic awareness, phonics, fluency, vocabulary, and comprehension with "
                                        + "bi-weekly progress monitoring probes and family Read-at-Home plan coordination.",
                                1000);
                        String classroomSupports = truncate(
                                "Daily explicit phonics and decodable text practice, scaffolded comprehension checks, "
                                        + "and guided oral reading fluency sessions aligned to Grade " + source.gradeTested()
                                        + " ELA standards.",
                                1000);
                        String metricName = truncate(family.displayLabel() + " - " + source.subjectArea(), 120);
                        String metricUnit = source.scaleScore() != null ? "Scale Score" : "Percentile";
                        String focusArea = deriveIripFocusArea(source.subskillScoresJson());
                        String structuredLiteracyFocus = deriveStructuredLiteracyFocus(
                                focusArea, source.dyslexiaRiskFlagged(), source.subskillScoresJson());

                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO dbo.mtss_intervention_plans (
                                    student_id, school_id, school_year_id, tier, domain, status,
                                    goal_statement, strategy_summary, classroom_supports_summary,
                                    applies_to_host_schools, metric_name, metric_unit,
                                    baseline_score, target_score, monitoring_cadence_days,
                                    starts_on, target_end_on, irip_identified_on,
                                    irip_parent_notified_on, irip_read_at_home_provided,
                                    irip_focus_area, structured_literacy_focus, lead_user_id
                                ) VALUES (
                                    ?, ?, ?, N'tier_2', N'reading_irip', N'active',
                                    ?, ?, ?,
                                    0, ?, ?,
                                    ?, NULL, 14,
                                    ?, NULL, ?,
                                    NULL, 0,
                                    ?, ?, ?
                                )
                                """, Statement.RETURN_GENERATED_KEYS)) {
                            ps.setLong(1, source.studentId());
                            ps.setLong(2, source.schoolId());
                            ps.setLong(3, resolvedSchoolYearId);
                            ps.setString(4, goalStatement);
                            ps.setString(5, strategySummary);
                            ps.setString(6, classroomSupports);
                            ps.setString(7, metricName);
                            ps.setString(8, metricUnit);
                            if (source.scaleScore() != null) {
                                ps.setBigDecimal(9, source.scaleScore());
                            } else {
                                ps.setNull(9, Types.DECIMAL);
                            }
                            ps.setDate(10, Date.valueOf(today));
                            ps.setDate(11, Date.valueOf(source.administeredOn()));
                            ps.setString(12, focusArea);
                            setNullableString(ps, 13, structuredLiteracyFocus);
                            ps.setLong(14, actorUserId);
                            ps.executeUpdate();
                            try (ResultSet keys = ps.getGeneratedKeys()) {
                                if (!keys.next()) {
                                    throw new IllegalStateException("Failed to retrieve generated IRIP plan id.");
                                }
                                planId = keys.getLong(1);
                            }
                        }

                        ensureLeadPlanStaff(conn, planId, actorUserId);
                    }

                    try (PreparedStatement upd = conn.prepareStatement("""
                            UPDATE dbo.student_assessments
                            SET linked_irip_plan_id = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        upd.setLong(1, planId);
                        upd.setLong(2, assessmentId);
                        upd.executeUpdate();
                    }

                    conn.commit();
                    return planId;
                } catch (Throwable t) {
                    rollbackQuietly(conn, t);
                    if (t instanceof SQLException sqle) {
                        throw sqle;
                    }
                    if (t instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException("Failed to create Read by Grade Three IRIP.", t);
                } finally {
                    restoreAutoCommitQuietly(conn, prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create Read by Grade Three IRIP.", e);
        }
    }

    // ---- RBG3 30-School-Day Fall Screening Window & Collaborative IRIP Sign-Off (P1-22) -----------------

    /**
     * Identifies active K-3 students who have not received a fall reading/literacy/dyslexia screening
     * on or after {@code schoolYearStart} as of {@code asOfDate}, flagging those past Michigan's
     * 30-school-day statutory deadline ({@code MCL 380.1280f(2)}).
     */
    public List<UnscreenedK3StudentRow> findUnscreenedK3StudentsForFallWindow(
            DataSource ds, LocalDate schoolYearStart, LocalDate asOfDate) {
        return findUnscreenedK3StudentsForFallWindow(ds, null, schoolYearStart, asOfDate);
    }

    /**
     * School-filterable overload of {@link #findUnscreenedK3StudentsForFallWindow(DataSource, LocalDate, LocalDate)}.
     */
    public List<UnscreenedK3StudentRow> findUnscreenedK3StudentsForFallWindow(
            DataSource ds, Long schoolId, LocalDate schoolYearStart, LocalDate asOfDate) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(schoolYearStart, "schoolYearStart");
        Objects.requireNonNull(asOfDate, "asOfDate");

        JdbcClient jdbc = JdbcClient.create(ds);
        List<LocalDate> instructionalDates = loadInstructionalCalendarDates(jdbc, schoolId, schoolYearStart);

        StringBuilder sql = new StringBuilder("""
                SELECT
                    s.id AS student_id,
                    LTRIM(RTRIM(CONCAT(s.first_name, N' ', s.last_name))) AS student_name,
                    s.sis_id AS local_id,
                    COALESCE(enr.school_id, s.school_id) AS school_id,
                    sc.name AS school_name,
                    COALESCE(s.grade_level, N'') AS grade_level,
                    COALESCE(enr.start_date, ?) AS enrollment_start_date
                FROM dbo.students AS s
                OUTER APPLY (
                    SELECT TOP (1) e.school_id, e.start_date
                    FROM dbo.enrollments AS e
                    WHERE e.student_id = s.id
                      AND e.end_date IS NULL
                      AND e.start_date <= ?
                    ORDER BY e.is_primary DESC, e.start_date DESC, e.id DESC
                ) AS enr
                JOIN dbo.schools AS sc ON sc.id = COALESCE(enr.school_id, s.school_id)
                WHERE s.merged_into_student_id IS NULL
                  AND s.status COLLATE DATABASE_DEFAULT = N'active'
                  AND UPPER(LTRIM(RTRIM(COALESCE(s.grade_level, N'')))) COLLATE DATABASE_DEFAULT
                      IN (N'00', N'K', N'KG', N'0K', N'1', N'01', N'2', N'02', N'3', N'03')
                  AND (enr.start_date IS NOT NULL OR NOT EXISTS (
                      SELECT 1 FROM dbo.enrollments AS any_e WHERE any_e.student_id = s.id
                  ))
                  AND NOT EXISTS (
                      SELECT 1
                      FROM dbo.student_assessments AS sa
                      WHERE sa.student_id = s.id
                        AND sa.administered_on >= ?
                        AND sa.administered_on <= ?
                        AND (
                            sa.administration_window COLLATE DATABASE_DEFAULT = N'fall'
                            OR sa.is_mde_approved_dyslexia_screener = 1
                        )
                        AND (
                            sa.is_mde_approved_dyslexia_screener = 1
                            OR LOWER(sa.subject_area) LIKE N'%read%'
                            OR LOWER(sa.subject_area) = N'ela'
                            OR LOWER(sa.subject_area) LIKE N'ela %'
                            OR LOWER(sa.subject_area) LIKE N'% ela'
                            OR LOWER(sa.subject_area) LIKE N'% ela %'
                            OR LOWER(sa.subject_area) LIKE N'%english language arts%'
                            OR LOWER(sa.subject_area) LIKE N'%literacy%'
                            OR LOWER(sa.subject_area) LIKE N'%phonics%'
                            OR LOWER(sa.subject_area) LIKE N'%dibels%'
                            OR LOWER(sa.subject_area) LIKE N'%orf%'
                            OR LOWER(sa.subject_area) LIKE N'%dyslexia%'
                        )
                  )
                """);

        List<Object> params = new ArrayList<>();
        params.add(Date.valueOf(schoolYearStart));
        params.add(Date.valueOf(asOfDate));
        params.add(Date.valueOf(schoolYearStart));
        params.add(Date.valueOf(asOfDate));
        if (schoolId != null) {
            sql.append(" AND COALESCE(enr.school_id, s.school_id) = ? ");
            params.add(schoolId);
        }
        sql.append(" ORDER BY sc.name, s.grade_level, s.last_name, s.first_name, s.id");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    LocalDate enrollmentStart = readLocalDate(rs, "enrollment_start_date");
                    LocalDate effectiveStart = (enrollmentStart != null && enrollmentStart.isAfter(schoolYearStart))
                            ? enrollmentStart
                            : schoolYearStart;
                    int schoolDaysElapsed = countSchoolDaysInclusive(effectiveStart, asOfDate, instructionalDates);
                    LocalDate dueOn = nthSchoolDayOnOrAfter(
                            effectiveStart, FALL_SCREENING_SCHOOL_DAY_DEADLINE, instructionalDates);
                    boolean overdue = schoolDaysElapsed > FALL_SCREENING_SCHOOL_DAY_DEADLINE;
                    return new UnscreenedK3StudentRow(
                            rs.getLong("student_id"),
                            trimToEmpty(rs.getString("student_name")),
                            trimToEmpty(rs.getString("local_id")),
                            rs.getLong("school_id"),
                            trimToEmpty(rs.getString("school_name")),
                            trimToEmpty(rs.getString("grade_level")),
                            effectiveStart,
                            schoolDaysElapsed,
                            dueOn,
                            overdue);
                })
                .list();
    }

    /**
     * Records teacher, principal, and parent collaborative sign-off dates on a Read by Grade Three
     * IRIP plan ({@code MCL 380.1280f(3)}) inside {@link ActorContextConnection}.
     */
    public IripSignOffView recordIripSignOff(
            DataSource ds,
            long actorUserId,
            long iripPlanId,
            LocalDate teacherSignedOn,
            LocalDate principalSignedOn,
            LocalDate parentSignedOn) {
        return recordIripSignOff(
                ds, actorUserId, iripPlanId, teacherSignedOn, principalSignedOn, parentSignedOn, null);
    }

    /**
     * Records teacher, principal, and parent collaborative sign-off dates and optional structured
     * literacy focus on a Read by Grade Three IRIP plan ({@code MCL 380.1280f(3)}, PA 146/147).
     */
    public IripSignOffView recordIripSignOff(
            DataSource ds,
            long actorUserId,
            long iripPlanId,
            LocalDate teacherSignedOn,
            LocalDate principalSignedOn,
            LocalDate parentSignedOn,
            String structuredLiteracyFocus) {
        Objects.requireNonNull(ds, "ds");
        requireManageAccess(ds, actorUserId);
        if (iripPlanId <= 0) {
            throw new IllegalArgumentException("iripPlanId must be positive.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<Long> studentIds = jdbc.sql("""
                        SELECT student_id
                        FROM dbo.mtss_intervention_plans
                        WHERE id = ?
                          AND domain COLLATE DATABASE_DEFAULT = N'reading_irip'
                        """)
                .param(iripPlanId)
                .query(Long.class)
                .list();
        if (studentIds.isEmpty()) {
            throw new IllegalArgumentException("Reading IRIP plan not found: " + iripPlanId);
        }
        long studentId = studentIds.getFirst();
        if (!isStudentInScope(ds, jdbc, actorUserId, studentId)) {
            throw new AssessmentAccessDeniedException(
                    "You do not have scope to record IRIP sign-off for student " + studentId + ".");
        }

        String cleanFocus = trimToNull(structuredLiteracyFocus, MAX_STRUCTURED_LITERACY_FOCUS_LENGTH);

        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAuto = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE dbo.mtss_intervention_plans
                            SET irip_teacher_signed_on = COALESCE(?, irip_teacher_signed_on),
                                irip_principal_signed_on = COALESCE(?, irip_principal_signed_on),
                                irip_parent_signed_on = COALESCE(?, irip_parent_signed_on),
                                structured_literacy_focus = COALESCE(?, structured_literacy_focus),
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ?
                            """)) {
                        setNullableDate(ps, 1, teacherSignedOn);
                        setNullableDate(ps, 2, principalSignedOn);
                        setNullableDate(ps, 3, parentSignedOn);
                        setNullableString(ps, 4, cleanFocus);
                        ps.setLong(5, iripPlanId);
                        ps.executeUpdate();
                    }
                    conn.commit();
                    return null;
                } catch (Throwable t) {
                    rollbackQuietly(conn, t);
                    if (t instanceof SQLException sqle) {
                        throw sqle;
                    }
                    if (t instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new IllegalStateException("Failed to record IRIP sign-off.", t);
                } finally {
                    restoreAutoCommitQuietly(conn, prevAuto);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record IRIP sign-off.", e);
        }

        return jdbc.sql("""
                        SELECT id, student_id, irip_teacher_signed_on, irip_principal_signed_on,
                               irip_parent_signed_on, structured_literacy_focus
                        FROM dbo.mtss_intervention_plans
                        WHERE id = ?
                        """)
                .param(iripPlanId)
                .query((rs, n) -> {
                    LocalDate tSigned = readLocalDate(rs, "irip_teacher_signed_on");
                    LocalDate prSigned = readLocalDate(rs, "irip_principal_signed_on");
                    LocalDate paSigned = readLocalDate(rs, "irip_parent_signed_on");
                    return new IripSignOffView(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            tSigned,
                            prSigned,
                            paSigned,
                            rs.getString("structured_literacy_focus"),
                            tSigned != null && prSigned != null && paSigned != null);
                })
                .single();
    }

    // ---- Automatic Michigan Read by Grade Three (RBG3) Rule ----------------------------------------------

    static boolean isRbg3Flagged(
            String gradeTested,
            String subjectArea,
            ProficiencyLevel proficiency,
            Integer percentile) {
        return isRbg3Flagged(null, gradeTested, subjectArea, proficiency, percentile, null, false);
    }

    static boolean isRbg3Flagged(
            AssessmentFamily family,
            String gradeTested,
            String subjectArea,
            ProficiencyLevel proficiency,
            Integer percentile,
            BigDecimal scaleScore,
            boolean dyslexiaRiskFlagged) {
        if (gradeTested == null || subjectArea == null || proficiency == null) {
            return false;
        }
        String normGrade = gradeTested.trim().toUpperCase(Locale.ROOT);
        if (!RBG3_GRADES.contains(normGrade)) {
            return false;
        }
        String normSubject = subjectArea.trim().toLowerCase(Locale.ROOT);
        boolean isReadingRelated = normSubject.contains("read")
                || normSubject.equals("ela")
                || normSubject.startsWith("ela ")
                || normSubject.endsWith(" ela")
                || normSubject.contains(" ela ")
                || normSubject.contains("ela/")
                || normSubject.contains("/ela")
                || normSubject.contains("ela-")
                || normSubject.contains("english language arts")
                || normSubject.contains("literacy")
                || normSubject.contains("phonics")
                || normSubject.contains("dibels")
                || normSubject.contains("orf")
                || normSubject.contains("comprehension")
                || normSubject.contains("dyslexia");
        if (!isReadingRelated) {
            return false;
        }
        if (dyslexiaRiskFlagged) {
            return true;
        }
        // MCL 380.1280f: M-STEP Grade 3 ELA scale score <= 1271 automatically flags RBG3 reading deficiency.
        boolean isGrade3 = "3".equals(normGrade) || "03".equals(normGrade);
        if (family == AssessmentFamily.M_STEP
                && isGrade3
                && scaleScore != null
                && scaleScore.compareTo(MSTEP_GRADE_3_ELA_RBG3_CUT_SCORE) <= 0) {
            return true;
        }
        return proficiency == ProficiencyLevel.NOT_PROFICIENT
                || (percentile != null && percentile <= 25);
    }

    // ---- Scope & Access Helpers --------------------------------------------------------------------------

    private void requireViewAccess(DataSource ds, long actorUserId) {
        if (!canView(ds, actorUserId)) {
            throw new AssessmentAccessDeniedException(
                    "You do not have permission to view longitudinal assessment records.");
        }
    }

    private void requireManageAccess(DataSource ds, long actorUserId) {
        if (!canManage(ds, actorUserId)) {
            throw new AssessmentAccessDeniedException(
                    "You do not have permission to manage or import assessment records.");
        }
    }

    /**
     * Composes {@link StudentScopeService#viewFilter(DataSource, long)} with teacher {@code own_classes}
     * roster visibility when the actor holds an active {@code own_classes} role with assessment access.
     */
    private ScopeFilter buildAssessmentStudentScope(DataSource ds, JdbcClient jdbc, long actorUserId) {
        ScopeFilter base = studentScopeService.viewFilter(ds, actorUserId);
        if (base.isUnrestricted()) {
            return ScopeFilter.UNRESTRICTED;
        }

        List<TeacherClassGrant> teacherGrants = jdbc.sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.roles AS r ON r.id = ura.role_id
                        JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND r.reach COLLATE DATABASE_DEFAULT = N'own_classes'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (?, ?)
                        """)
                .params(actorUserId, AssessmentModels.PERM_ASSESSMENTS_VIEW, AssessmentModels.PERM_ASSESSMENTS_MANAGE)
                .query((rs, n) -> {
                    long school = rs.getLong("school_id");
                    return new TeacherClassGrant(rs.wasNull() ? null : school);
                })
                .list();

        if (teacherGrants.isEmpty()) {
            return base;
        }

        List<String> alternatives = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (!base.isNone()) {
            alternatives.add(base.sql());
            params.addAll(base.params());
        }
        boolean districtWideTeacher = teacherGrants.stream().anyMatch(g -> g.schoolId() == null);
        if (districtWideTeacher) {
            alternatives.add("""
                    EXISTS (
                        SELECT 1
                        FROM dbo.student_schedules AS ss
                        JOIN dbo.section_teachers AS st ON st.section_id = ss.section_id
                        JOIN dbo.sections AS sec ON sec.id = ss.section_id
                        WHERE ss.student_id = s.id
                          AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                          AND ss.end_date IS NULL
                          AND st.user_id = ?
                          AND st.active = 1
                          AND sec.active = 1
                    )""");
            params.add(actorUserId);
        } else {
            for (TeacherClassGrant grant : teacherGrants) {
                alternatives.add("""
                        EXISTS (
                            SELECT 1
                            FROM dbo.student_schedules AS ss
                            JOIN dbo.section_teachers AS st ON st.section_id = ss.section_id
                            JOIN dbo.sections AS sec ON sec.id = ss.section_id
                            WHERE ss.student_id = s.id
                              AND ss.status COLLATE DATABASE_DEFAULT = N'active'
                              AND ss.end_date IS NULL
                              AND st.user_id = ?
                              AND st.active = 1
                              AND sec.active = 1
                              AND sec.school_id = ?
                        )""");
                params.add(actorUserId);
                params.add(grant.schoolId());
            }
        }
        return alternatives.isEmpty()
                ? ScopeFilter.NONE
                : new ScopeFilter("(" + String.join(" OR ", alternatives) + ")", params);
    }

    private boolean isStudentInScope(DataSource ds, JdbcClient jdbc, long actorUserId, long studentId) {
        ScopeFilter scope = buildAssessmentStudentScope(ds, jdbc, actorUserId);
        if (scope.isUnrestricted()) {
            return true;
        }
        if (scope.isNone()) {
            return false;
        }
        List<Object> params = new ArrayList<>();
        params.add(studentId);
        params.addAll(scope.params());
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.students AS s WHERE s.id = ? AND (" + scope.sql() + ")")
                .params(params)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private List<SchoolOption> loadVisibleSchools(JdbcClient jdbc, long actorUserId) {
        List<Long> assignedSchoolIds = new ArrayList<>();
        boolean districtWide = false;

        List<SchoolAssignment> assignments = jdbc.sql("""
                        SELECT DISTINCT ura.school_id
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status COLLATE DATABASE_DEFAULT = N'active'
                          AND rp.permission_key COLLATE DATABASE_DEFAULT IN (?, ?)
                        """)
                .params(actorUserId, AssessmentModels.PERM_ASSESSMENTS_VIEW, AssessmentModels.PERM_ASSESSMENTS_MANAGE)
                .query((rs, n) -> {
                    long sid = rs.getLong("school_id");
                    return new SchoolAssignment(rs.wasNull() ? null : sid);
                })
                .list();

        for (SchoolAssignment assignment : assignments) {
            if (assignment.schoolId() == null) {
                districtWide = true;
                break;
            }
            assignedSchoolIds.add(assignment.schoolId());
        }

        if (!districtWide && assignedSchoolIds.isEmpty()) {
            return List.of();
        }

        StringBuilder sql = new StringBuilder("""
                SELECT id, COALESCE(state_school_code, N'') AS code, name
                FROM dbo.schools
                WHERE active = 1
                """);
        List<Object> params = new ArrayList<>();
        if (!districtWide) {
            sql.append(" AND id IN (");
            for (int i = 0; i < assignedSchoolIds.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                sql.append("?");
                params.add(assignedSchoolIds.get(i));
            }
            sql.append(")");
        }
        sql.append(" ORDER BY name, id");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new SchoolOption(
                        rs.getLong("id"),
                        trimToEmpty(rs.getString("code")),
                        trimToEmpty(rs.getString("name"))))
                .list();
    }

    // ---- Query Helpers -----------------------------------------------------------------------------------

    private List<AssessmentScoreRow> loadFilteredScores(
            JdbcClient jdbc,
            ScopeFilter scope,
            Long schoolId,
            AssessmentFamily familyFilter,
            String subjectFilter,
            ProficiencyLevel proficiencyFilter) {
        StringBuilder sql = new StringBuilder("""
                SELECT
                    sa.id,
                    sa.student_id,
                    LTRIM(RTRIM(CONCAT(s.first_name, N' ', s.last_name))) AS student_name,
                    s.sis_id AS local_id,
                    sa.school_id,
                    sc.name AS school_name,
                    sa.grade_tested,
                    sa.assessment_family,
                    sa.subject_area,
                    sa.administration_window,
                    sa.administered_on,
                    sa.scale_score,
                    sa.percentile,
                    sa.proficiency_level,
                    sa.growth_percentile,
                    sa.lexile_score,
                    sa.rbg3_flagged,
                    sa.linked_irip_plan_id,
                    sa.notes,
                    sa.is_mde_approved_dyslexia_screener,
                    sa.dyslexia_risk_flagged,
                    sa.subskill_scores_json
                FROM dbo.student_assessments AS sa
                JOIN dbo.students AS s ON s.id = sa.student_id
                JOIN dbo.schools AS sc ON sc.id = sa.school_id
                WHERE (
                """);
        sql.append(scope.sql()).append(") ");
        List<Object> params = new ArrayList<>(scope.params());

        if (schoolId != null) {
            sql.append(" AND sa.school_id = ? ");
            params.add(schoolId);
        }
        if (familyFilter != null) {
            sql.append(" AND sa.assessment_family COLLATE DATABASE_DEFAULT = ? ");
            params.add(familyFilter.dbValue());
        }
        if (subjectFilter != null) {
            sql.append(" AND LOWER(sa.subject_area) LIKE ? ");
            params.add("%" + subjectFilter.toLowerCase(Locale.ROOT) + "%");
        }
        if (proficiencyFilter != null) {
            sql.append(" AND sa.proficiency_level COLLATE DATABASE_DEFAULT = ? ");
            params.add(proficiencyFilter.dbValue());
        }
        sql.append(" ORDER BY sa.administered_on DESC, sa.id DESC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapScoreRow(rs))
                .list();
    }

    private List<Rbg3AlertRow> loadRbg3Alerts(JdbcClient jdbc, ScopeFilter scope, Long schoolId) {
        StringBuilder sql = new StringBuilder("""
                SELECT
                    sa.id AS assessment_id,
                    sa.student_id,
                    LTRIM(RTRIM(CONCAT(s.first_name, N' ', s.last_name))) AS student_name,
                    s.sis_id AS local_id,
                    sa.school_id,
                    sc.name AS school_name,
                    COALESCE(NULLIF(LTRIM(RTRIM(s.grade_level)) COLLATE DATABASE_DEFAULT, N''), sa.grade_tested COLLATE DATABASE_DEFAULT) AS grade_level,
                    sa.assessment_family,
                    sa.subject_area,
                    sa.administered_on,
                    sa.scale_score,
                    sa.percentile,
                    sa.proficiency_level,
                    active_irip.id AS active_irip_plan_id
                FROM dbo.student_assessments AS sa
                JOIN dbo.students AS s ON s.id = sa.student_id
                JOIN dbo.schools AS sc ON sc.id = sa.school_id
                OUTER APPLY (
                    SELECT TOP (1) mp.id
                    FROM dbo.mtss_intervention_plans AS mp
                    WHERE mp.student_id = sa.student_id
                      AND mp.domain COLLATE DATABASE_DEFAULT = N'reading_irip'
                      AND mp.status COLLATE DATABASE_DEFAULT IN (N'draft', N'active')
                    ORDER BY CASE WHEN mp.status COLLATE DATABASE_DEFAULT = N'active' THEN 0 ELSE 1 END, mp.id DESC
                ) AS active_irip
                WHERE sa.rbg3_flagged = 1
                  AND (
                """);
        sql.append(scope.sql()).append(") ");
        List<Object> params = new ArrayList<>(scope.params());
        if (schoolId != null) {
            sql.append(" AND sa.school_id = ? ");
            params.add(schoolId);
        }
        sql.append("""
                ORDER BY
                    CASE WHEN active_irip.id IS NULL THEN 0 ELSE 1 END,
                    sa.administered_on DESC,
                    sa.id DESC
                """);

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> {
                    AssessmentFamily family = AssessmentFamily.fromDbValue(rs.getString("assessment_family"));
                    ProficiencyLevel prof = ProficiencyLevel.fromDbValue(rs.getString("proficiency_level"));
                    Long activeIripPlanId = readNullableLong(rs, "active_irip_plan_id");
                    return new Rbg3AlertRow(
                            rs.getLong("assessment_id"),
                            rs.getLong("student_id"),
                            trimToEmpty(rs.getString("student_name")),
                            trimToEmpty(rs.getString("local_id")),
                            rs.getLong("school_id"),
                            trimToEmpty(rs.getString("school_name")),
                            trimToEmpty(rs.getString("grade_level")),
                            family.displayLabel(),
                            trimToEmpty(rs.getString("subject_area")),
                            readLocalDate(rs, "administered_on"),
                            rs.getBigDecimal("scale_score"),
                            readNullableInt(rs, "percentile"),
                            prof.displayLabel(),
                            activeIripPlanId != null,
                            activeIripPlanId);
                })
                .list();
    }

    private List<AssessmentImportBatchRow> loadRecentBatches(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (25)
                            b.id,
                            b.assessment_family,
                            b.file_name,
                            b.status,
                            b.total_rows,
                            b.imported_rows,
                            b.skipped_rows,
                            b.rbg3_alerts_triggered,
                            u.display_name AS uploaded_by_name,
                            b.created_at
                        FROM dbo.assessment_import_batches AS b
                        JOIN dbo.users AS u ON u.id = b.uploaded_by_user_id
                        ORDER BY b.created_at DESC, b.id DESC
                        """)
                .query((rs, n) -> {
                    AssessmentFamily family = AssessmentFamily.fromDbValue(rs.getString("assessment_family"));
                    return new AssessmentImportBatchRow(
                            rs.getLong("id"),
                            family.dbValue(),
                            family.displayLabel(),
                            trimToEmpty(rs.getString("file_name")),
                            trimToEmpty(rs.getString("status")),
                            rs.getInt("total_rows"),
                            rs.getInt("imported_rows"),
                            rs.getInt("skipped_rows"),
                            rs.getInt("rbg3_alerts_triggered"),
                            trimToEmpty(rs.getString("uploaded_by_name")),
                            readUtcInstant(rs, "created_at"));
                })
                .list();
    }

    private StudentAssessmentProfile buildStudentProfile(JdbcClient jdbc, long studentId, boolean canManage) {
        ScopedStudent student = loadStudentRow(jdbc, studentId);
        if (student == null) {
            throw new IllegalArgumentException("Student not found: " + studentId);
        }

        List<AssessmentScoreRow> scores = jdbc.sql("""
                        SELECT
                            sa.id,
                            sa.student_id,
                            LTRIM(RTRIM(CONCAT(s.first_name, N' ', s.last_name))) AS student_name,
                            s.sis_id AS local_id,
                            sa.school_id,
                            sc.name AS school_name,
                            sa.grade_tested,
                            sa.assessment_family,
                            sa.subject_area,
                            sa.administration_window,
                            sa.administered_on,
                            sa.scale_score,
                            sa.percentile,
                            sa.proficiency_level,
                            sa.growth_percentile,
                            sa.lexile_score,
                            sa.rbg3_flagged,
                            sa.linked_irip_plan_id,
                            sa.notes,
                            sa.is_mde_approved_dyslexia_screener,
                            sa.dyslexia_risk_flagged,
                            sa.subskill_scores_json
                        FROM dbo.student_assessments AS sa
                        JOIN dbo.students AS s ON s.id = sa.student_id
                        JOIN dbo.schools AS sc ON sc.id = sa.school_id
                        WHERE sa.student_id = ?
                        ORDER BY sa.administered_on DESC, sa.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> mapScoreRow(rs))
                .list();

        Map<String, List<AssessmentScoreRow>> scoresByFamily = new LinkedHashMap<>();
        boolean anyRbg3Flagged = false;
        for (AssessmentScoreRow score : scores) {
            scoresByFamily.computeIfAbsent(score.familyLabel(), k -> new ArrayList<>()).add(score);
            if (score.rbg3Flagged()) {
                anyRbg3Flagged = true;
            }
        }

        Integer activeIripCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.mtss_intervention_plans
                        WHERE student_id = ?
                          AND domain COLLATE DATABASE_DEFAULT = N'reading_irip'
                          AND status COLLATE DATABASE_DEFAULT IN (N'draft', N'active')
                        """)
                .param(studentId)
                .query(Integer.class)
                .single();
        boolean hasActiveIrip = activeIripCount != null && activeIripCount > 0;
        boolean hasOpenRbg3Alert = anyRbg3Flagged && !hasActiveIrip;

        return new StudentAssessmentProfile(
                student.id(),
                student.displayName(),
                student.sisId(),
                student.gradeLevel(),
                scores,
                scoresByFamily,
                hasOpenRbg3Alert,
                hasActiveIrip,
                canManage);
    }

    private AssessmentScoreRow loadSingleScoreById(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                        SELECT
                            sa.id,
                            sa.student_id,
                            LTRIM(RTRIM(CONCAT(s.first_name, N' ', s.last_name))) AS student_name,
                            s.sis_id AS local_id,
                            sa.school_id,
                            sc.name AS school_name,
                            sa.grade_tested,
                            sa.assessment_family,
                            sa.subject_area,
                            sa.administration_window,
                            sa.administered_on,
                            sa.scale_score,
                            sa.percentile,
                            sa.proficiency_level,
                            sa.growth_percentile,
                            sa.lexile_score,
                            sa.rbg3_flagged,
                            sa.linked_irip_plan_id,
                            sa.notes,
                            sa.is_mde_approved_dyslexia_screener,
                            sa.dyslexia_risk_flagged,
                            sa.subskill_scores_json
                        FROM dbo.student_assessments AS sa
                        JOIN dbo.students AS s ON s.id = sa.student_id
                        JOIN dbo.schools AS sc ON sc.id = sa.school_id
                        WHERE sa.id = ?
                        """)
                .param(id)
                .query((rs, n) -> mapScoreRow(rs))
                .single();
    }

    private static AssessmentScoreRow mapScoreRow(ResultSet rs) throws SQLException {
        AssessmentFamily family = AssessmentFamily.fromDbValue(rs.getString("assessment_family"));
        ProficiencyLevel prof = ProficiencyLevel.fromDbValue(rs.getString("proficiency_level"));
        return new AssessmentScoreRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                trimToEmpty(rs.getString("student_name")),
                trimToEmpty(rs.getString("local_id")),
                rs.getLong("school_id"),
                trimToEmpty(rs.getString("school_name")),
                trimToEmpty(rs.getString("grade_tested")),
                family.dbValue(),
                family.displayLabel(),
                trimToEmpty(rs.getString("subject_area")),
                trimToEmpty(rs.getString("administration_window")),
                readLocalDate(rs, "administered_on"),
                rs.getBigDecimal("scale_score"),
                readNullableInt(rs, "percentile"),
                prof.dbValue(),
                prof.displayLabel(),
                readNullableInt(rs, "growth_percentile"),
                readNullableInt(rs, "lexile_score"),
                rs.getBoolean("rbg3_flagged"),
                readNullableLong(rs, "linked_irip_plan_id"),
                rs.getString("notes"),
                rs.getBoolean("is_mde_approved_dyslexia_screener"),
                rs.getBoolean("dyslexia_risk_flagged"),
                rs.getString("subskill_scores_json"));
    }

    private static List<FamilyProficiencySummary> summarizeByFamily(List<AssessmentScoreRow> scores) {
        Map<AssessmentFamily, int[]> counts = new LinkedHashMap<>();
        for (AssessmentFamily family : AssessmentFamily.values()) {
            counts.put(family, new int[5]); // [total, adv, prof, part, not]
        }
        for (AssessmentScoreRow score : scores) {
            AssessmentFamily family = AssessmentFamily.fromDbValue(score.assessmentFamily());
            ProficiencyLevel prof = ProficiencyLevel.fromDbValue(score.proficiencyLevel());
            int[] bucket = counts.get(family);
            bucket[0]++;
            switch (prof) {
                case ADVANCED -> bucket[1]++;
                case PROFICIENT -> bucket[2]++;
                case PARTIALLY_PROFICIENT -> bucket[3]++;
                case NOT_PROFICIENT -> bucket[4]++;
            }
        }
        List<FamilyProficiencySummary> summaries = new ArrayList<>();
        for (Map.Entry<AssessmentFamily, int[]> entry : counts.entrySet()) {
            int[] b = entry.getValue();
            if (b[0] == 0) {
                continue;
            }
            BigDecimal pct = computePercentage(b[1] + b[2], b[0]);
            summaries.add(new FamilyProficiencySummary(
                    entry.getKey().dbValue(),
                    entry.getKey().displayLabel(),
                    b[0],
                    b[1],
                    b[2],
                    b[3],
                    b[4],
                    pct));
        }
        return summaries;
    }

    private static BigDecimal computeOverallProficientPct(List<AssessmentScoreRow> scores) {
        if (scores.isEmpty()) {
            return ZERO_PCT;
        }
        int proficient = 0;
        for (AssessmentScoreRow row : scores) {
            ProficiencyLevel level = ProficiencyLevel.fromDbValue(row.proficiencyLevel());
            if (level.isProficientOrAbove()) {
                proficient++;
            }
        }
        return computePercentage(proficient, scores.size());
    }

    private static BigDecimal computePercentage(int numerator, int denominator) {
        if (denominator <= 0) {
            return ZERO_PCT;
        }
        return BigDecimal.valueOf(numerator)
                .multiply(HUNDRED)
                .divide(BigDecimal.valueOf(denominator), 1, RoundingMode.HALF_UP);
    }

    // ---- Database Write Helpers --------------------------------------------------------------------------

    private static long insertImportBatch(
            Connection conn,
            AssessmentFamily family,
            String fileName,
            String status,
            int totalRows,
            int importedRows,
            int skippedRows,
            int rbg3AlertsTriggered,
            long uploadedByUserId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO dbo.assessment_import_batches (
                    assessment_family, file_name, status,
                    total_rows, imported_rows, skipped_rows, rbg3_alerts_triggered,
                    uploaded_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, family.dbValue());
            ps.setString(2, fileName);
            ps.setString(3, status);
            ps.setInt(4, totalRows);
            ps.setInt(5, importedRows);
            ps.setInt(6, skippedRows);
            ps.setInt(7, rbg3AlertsTriggered);
            ps.setLong(8, uploadedByUserId);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("Failed to retrieve generated assessment import batch id.");
                }
                return keys.getLong(1);
            }
        }
    }

    private static long upsertAssessmentRow(
            Connection conn,
            long studentId,
            long schoolId,
            Long schoolYearId,
            AssessmentFamily family,
            String subjectArea,
            String administrationWindow,
            LocalDate administeredOn,
            String gradeTested,
            BigDecimal scaleScore,
            Integer percentile,
            ProficiencyLevel proficiency,
            Integer growthPercentile,
            Integer lexileScore,
            boolean rbg3Flagged,
            boolean isMdeApprovedDyslexiaScreener,
            boolean dyslexiaRiskFlagged,
            String subskillScoresJson,
            Long importBatchId,
            String notes,
            long actorUserId) throws SQLException {
        Long existingId = null;
        try (PreparedStatement find = conn.prepareStatement("""
                SELECT id
                FROM dbo.student_assessments
                WHERE student_id = ?
                  AND assessment_family COLLATE DATABASE_DEFAULT = ?
                  AND subject_area COLLATE DATABASE_DEFAULT = ?
                  AND administration_window COLLATE DATABASE_DEFAULT = ?
                  AND administered_on = ?
                """)) {
            find.setLong(1, studentId);
            find.setString(2, family.dbValue());
            find.setString(3, subjectArea);
            find.setString(4, administrationWindow);
            find.setDate(5, Date.valueOf(administeredOn));
            try (ResultSet rs = find.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong("id");
                }
            }
        }

        if (existingId != null) {
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.student_assessments
                    SET school_id = ?,
                        school_year_id = ?,
                        grade_tested = ?,
                        scale_score = ?,
                        percentile = ?,
                        proficiency_level = ?,
                        growth_percentile = ?,
                        lexile_score = ?,
                        rbg3_flagged = ?,
                        is_mde_approved_dyslexia_screener = ?,
                        dyslexia_risk_flagged = ?,
                        subskill_scores_json = ?,
                        import_batch_id = COALESCE(?, import_batch_id),
                        notes = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setLong(1, schoolId);
                setNullableLong(upd, 2, schoolYearId);
                upd.setString(3, gradeTested);
                setNullableDecimal(upd, 4, scaleScore);
                setNullableInt(upd, 5, percentile);
                upd.setString(6, proficiency.dbValue());
                setNullableInt(upd, 7, growthPercentile);
                setNullableInt(upd, 8, lexileScore);
                upd.setBoolean(9, rbg3Flagged);
                upd.setBoolean(10, isMdeApprovedDyslexiaScreener);
                upd.setBoolean(11, dyslexiaRiskFlagged);
                setNullableString(upd, 12, subskillScoresJson);
                setNullableLong(upd, 13, importBatchId);
                setNullableString(upd, 14, notes);
                upd.setLong(15, existingId);
                upd.executeUpdate();
            }
            return existingId;
        }

        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.student_assessments (
                    student_id, school_id, school_year_id,
                    assessment_family, subject_area, administration_window, administered_on,
                    grade_tested, scale_score, percentile, proficiency_level,
                    growth_percentile, lexile_score, rbg3_flagged,
                    is_mde_approved_dyslexia_screener, dyslexia_risk_flagged, subskill_scores_json,
                    import_batch_id, notes, created_by_user_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ins.setLong(1, studentId);
            ins.setLong(2, schoolId);
            setNullableLong(ins, 3, schoolYearId);
            ins.setString(4, family.dbValue());
            ins.setString(5, subjectArea);
            ins.setString(6, administrationWindow);
            ins.setDate(7, Date.valueOf(administeredOn));
            ins.setString(8, gradeTested);
            setNullableDecimal(ins, 9, scaleScore);
            setNullableInt(ins, 10, percentile);
            ins.setString(11, proficiency.dbValue());
            setNullableInt(ins, 12, growthPercentile);
            setNullableInt(ins, 13, lexileScore);
            ins.setBoolean(14, rbg3Flagged);
            ins.setBoolean(15, isMdeApprovedDyslexiaScreener);
            ins.setBoolean(16, dyslexiaRiskFlagged);
            setNullableString(ins, 17, subskillScoresJson);
            setNullableLong(ins, 18, importBatchId);
            setNullableString(ins, 19, notes);
            ins.setLong(20, actorUserId);
            ins.executeUpdate();
            try (ResultSet keys = ins.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("Failed to retrieve generated student_assessments id.");
                }
                return keys.getLong(1);
            }
        }
    }

    private static Long findActiveReadingIripPlanId(Connection conn, long studentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT TOP (1) id
                FROM dbo.mtss_intervention_plans
                WHERE student_id = ?
                  AND domain COLLATE DATABASE_DEFAULT = N'reading_irip'
                  AND status COLLATE DATABASE_DEFAULT IN (N'draft', N'active')
                ORDER BY CASE WHEN status COLLATE DATABASE_DEFAULT = N'active' THEN 0 ELSE 1 END, id DESC
                """)) {
            ps.setLong(1, studentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("id") : null;
            }
        }
    }

    private static void ensureLeadPlanStaff(Connection conn, long planId, long userId) throws SQLException {
        try (PreparedStatement check = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.mtss_plan_staff
                WHERE plan_id = ? AND user_id = ?
                """)) {
            check.setLong(1, planId);
            check.setLong(2, userId);
            try (ResultSet rs = check.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    return;
                }
            }
        }
        try (PreparedStatement ins = conn.prepareStatement("""
                INSERT INTO dbo.mtss_plan_staff (plan_id, user_id, staff_role, active)
                VALUES (?, ?, N'lead_interventionist', 1)
                """)) {
            ins.setLong(1, planId);
            ins.setLong(2, userId);
            ins.executeUpdate();
        }
    }

    // ---- Student & School Year Lookup Helpers ------------------------------------------------------------

    private boolean studentExists(JdbcClient jdbc, long studentId) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private ScopedStudent loadStudentRow(JdbcClient jdbc, long studentId) {
        List<ScopedStudent> rows = jdbc.sql("""
                        SELECT
                            s.id,
                            COALESCE(active_enr.school_id, s.school_id) AS school_id,
                            s.sis_id,
                            COALESCE(s.state_student_id, s.uic, N'') AS state_id,
                            LTRIM(RTRIM(CONCAT(s.first_name, N' ', s.last_name))) AS display_name,
                            COALESCE(s.grade_level, N'') AS grade_level
                        FROM dbo.students AS s
                        OUTER APPLY (
                            SELECT TOP (1) e.school_id
                            FROM dbo.enrollments AS e
                            WHERE e.student_id = s.id
                              AND e.end_date IS NULL
                            ORDER BY e.is_primary DESC, e.start_date DESC, e.id DESC
                        ) AS active_enr
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new ScopedStudent(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        trimToEmpty(rs.getString("sis_id")),
                        trimToEmpty(rs.getString("state_id")),
                        trimToEmpty(rs.getString("display_name")),
                        trimToEmpty(rs.getString("grade_level"))))
                .list();
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private AssessmentIripSource loadAssessmentForIrip(JdbcClient jdbc, long assessmentId) {
        List<AssessmentIripSource> rows = jdbc.sql("""
                        SELECT
                            sa.id,
                            sa.student_id,
                            sa.school_id,
                            sa.school_year_id,
                            sa.assessment_family,
                            sa.subject_area,
                            sa.grade_tested,
                            sa.administered_on,
                            sa.scale_score,
                            sa.percentile,
                            sa.proficiency_level,
                            sa.is_mde_approved_dyslexia_screener,
                            sa.dyslexia_risk_flagged,
                            sa.subskill_scores_json
                        FROM dbo.student_assessments AS sa
                        WHERE sa.id = ?
                        """)
                .param(assessmentId)
                .query((rs, n) -> new AssessmentIripSource(
                        rs.getLong("id"),
                        rs.getLong("student_id"),
                        rs.getLong("school_id"),
                        readNullableLong(rs, "school_year_id"),
                        trimToEmpty(rs.getString("assessment_family")),
                        trimToEmpty(rs.getString("subject_area")),
                        trimToEmpty(rs.getString("grade_tested")),
                        readLocalDate(rs, "administered_on"),
                        rs.getBigDecimal("scale_score"),
                        readNullableInt(rs, "percentile"),
                        trimToEmpty(rs.getString("proficiency_level")),
                        rs.getBoolean("is_mde_approved_dyslexia_screener"),
                        rs.getBoolean("dyslexia_risk_flagged"),
                        rs.getString("subskill_scores_json")))
                .list();
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private StudentLookupIndex loadScopedStudents(DataSource ds, JdbcClient jdbc, long actorUserId) {
        ScopeFilter scope = buildAssessmentStudentScope(ds, jdbc, actorUserId);
        if (scope.isNone()) {
            return new StudentLookupIndex(Map.of(), Map.of());
        }
        String sql = """
                SELECT
                    s.id,
                    COALESCE(active_enr.school_id, s.school_id) AS school_id,
                    s.sis_id,
                    COALESCE(s.uic, N'') AS uic,
                    COALESCE(s.state_student_id, N'') AS state_student_id,
                    LTRIM(RTRIM(CONCAT(s.first_name, N' ', s.last_name))) AS display_name,
                    COALESCE(s.grade_level, N'') AS grade_level
                FROM dbo.students AS s
                OUTER APPLY (
                    SELECT TOP (1) e.school_id
                    FROM dbo.enrollments AS e
                    WHERE e.student_id = s.id
                      AND e.end_date IS NULL
                    ORDER BY e.is_primary DESC, e.start_date DESC, e.id DESC
                ) AS active_enr
                WHERE (
                """ + scope.sql() + ")";

        Map<String, ScopedStudent> byLocalId = new HashMap<>();
        Map<String, ScopedStudent> byStateId = new HashMap<>();
        jdbc.sql(sql)
                .params(scope.params())
                .query((rs, n) -> {
                    String sisId = trimToEmpty(rs.getString("sis_id"));
                    String uic = trimToEmpty(rs.getString("uic"));
                    String stateStudentId = trimToEmpty(rs.getString("state_student_id"));
                    ScopedStudent student = new ScopedStudent(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            sisId,
                            !stateStudentId.isEmpty() ? stateStudentId : uic,
                            trimToEmpty(rs.getString("display_name")),
                            trimToEmpty(rs.getString("grade_level")));
                    if (!sisId.isEmpty()) {
                        byLocalId.put(sisId.toLowerCase(Locale.ROOT), student);
                    }
                    if (!uic.isEmpty()) {
                        byStateId.put(uic.toLowerCase(Locale.ROOT), student);
                    }
                    if (!stateStudentId.isEmpty()) {
                        byStateId.put(stateStudentId.toLowerCase(Locale.ROOT), student);
                    }
                    return student;
                })
                .list();

        return new StudentLookupIndex(byLocalId, byStateId);
    }

    private List<SchoolYearSpan> loadSchoolYearSpans(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT id, starts_on, ends_on, is_current
                        FROM dbo.school_years
                        ORDER BY is_current DESC, ends_on DESC, id DESC
                        """)
                .query((rs, n) -> new SchoolYearSpan(
                        rs.getLong("id"),
                        readLocalDate(rs, "starts_on"),
                        readLocalDate(rs, "ends_on"),
                        rs.getBoolean("is_current")))
                .list();
    }

    private Long resolveSchoolYearIdForDate(JdbcClient jdbc, LocalDate date) {
        List<SchoolYearSpan> spans = loadSchoolYearSpans(jdbc);
        Long current = spans.stream()
                .filter(SchoolYearSpan::current)
                .map(SchoolYearSpan::id)
                .findFirst()
                .orElse(spans.isEmpty() ? null : spans.getFirst().id());
        return resolveSchoolYearFromSpans(spans, date, current);
    }

    private static Long resolveSchoolYearFromSpans(
            List<SchoolYearSpan> spans, LocalDate date, Long fallbackSchoolYearId) {
        if (date != null) {
            for (SchoolYearSpan span : spans) {
                if (span.startsOn() != null && span.endsOn() != null
                        && !date.isBefore(span.startsOn())
                        && !date.isAfter(span.endsOn())) {
                    return span.id();
                }
            }
        }
        return fallbackSchoolYearId;
    }

    // ---- RFC-4180 CSV Parser & Field Normalization -------------------------------------------------------

    static List<List<String>> parseRfc4180Csv(byte[] csvBytes) {
        String text = new String(csvBytes, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }

        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        int len = text.length();

        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < len && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(ch);
                }
            } else {
                if (ch == '"' && field.isEmpty()) {
                    inQuotes = true;
                } else if (ch == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (ch == '\r' || ch == '\n') {
                    if (ch == '\r' && i + 1 < len && text.charAt(i + 1) == '\n') {
                        i++;
                    }
                    currentRow.add(field.toString());
                    field.setLength(0);
                    if (!isBlankRow(currentRow) || rows.isEmpty()) {
                        rows.add(currentRow);
                    }
                    currentRow = new ArrayList<>();
                } else {
                    field.append(ch);
                }
            }
        }

        if (inQuotes) {
            throw new IllegalArgumentException("Malformed CSV: unterminated quoted field.");
        }
        if (!field.isEmpty() || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            if (!isBlankRow(currentRow)) {
                rows.add(currentRow);
            }
        }
        return rows;
    }

    private static boolean isBlankRow(List<String> row) {
        for (String cell : row) {
            if (cell != null && !cell.isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeHeaderKey(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    private static String resolveImportSubject(String raw, AssessmentFamily family) {
        String trimmed = trimToEmpty(raw);
        if (!trimmed.isEmpty()) {
            return truncate(trimmed, MAX_SUBJECT_LENGTH);
        }
        return switch (family) {
            case DIBELS -> "Reading";
            case WIDA_ACCESS -> "English Language Proficiency";
            case PSAT_SAT -> "Composite";
            default -> throw new IllegalArgumentException("Missing Subject / Discipline value.");
        };
    }

    private static String normalizeWindow(String raw, AssessmentFamily family, LocalDate administeredOn) {
        String trimmed = trimToEmpty(raw);
        if (trimmed.isEmpty()) {
            if (family == AssessmentFamily.M_STEP
                    || family == AssessmentFamily.PSAT_SAT
                    || family == AssessmentFamily.MI_ACCESS
                    || family == AssessmentFamily.WIDA_ACCESS) {
                return "summative";
            }
            int month = administeredOn.getMonthValue();
            if (month >= 8 && month <= 11) {
                return "fall";
            }
            if (month == 12 || month <= 2) {
                return "winter";
            }
            return "spring";
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.equals("fall") || lower.contains("fall") || lower.equals("boy")
                || lower.contains("beginning") || lower.contains("autumn")) {
            return "fall";
        }
        if (lower.equals("winter") || lower.contains("winter") || lower.equals("moy")
                || lower.contains("mid")) {
            return "winter";
        }
        if (lower.equals("spring") || lower.contains("spring") || lower.equals("eoy")
                || lower.contains("end")) {
            return "spring";
        }
        if (lower.equals("summative") || lower.contains("summative") || lower.contains("annual")
                || lower.contains("state") || lower.equals("final")) {
            return "summative";
        }
        throw new IllegalArgumentException("Unsupported administration window: " + raw);
    }

    private static String resolveGradeTested(String rawGrade, String studentGradeLevel) {
        String grade = trimToEmpty(rawGrade);
        if (grade.isEmpty()) {
            grade = trimToEmpty(studentGradeLevel);
        }
        if (grade.isEmpty()) {
            throw new IllegalArgumentException("Grade tested is required.");
        }
        return truncate(grade, MAX_GRADE_LENGTH);
    }

    private static LocalDate parseDateFlexible(String raw) {
        String trimmed = trimToEmpty(raw);
        if (trimmed.isEmpty()) {
            return null;
        }
        int tIdx = trimmed.indexOf('T');
        if (tIdx > 0) {
            trimmed = trimmed.substring(0, tIdx);
        } else {
            int spIdx = trimmed.indexOf(' ');
            if (spIdx > 0) {
                trimmed = trimmed.substring(0, spIdx);
            }
        }
        for (DateTimeFormatter fmt : DATE_FORMATTERS) {
            try {
                return LocalDate.parse(trimmed, fmt);
            } catch (DateTimeParseException ignored) {
                // try next pattern
            }
        }
        return null;
    }

    private static BigDecimal parseOptionalBigDecimal(String raw) {
        String trimmed = trimToEmpty(raw);
        if (trimmed.isEmpty()) {
            return null;
        }
        String cleaned = trimmed.replace(",", "").replace("%", "").trim();
        try {
            return normalizeScaleScore(new BigDecimal(cleaned));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid numeric scale score: " + raw);
        }
    }

    private static BigDecimal normalizeScaleScore(BigDecimal value) {
        if (value == null) {
            return null;
        }
        BigDecimal scaled = value.setScale(2, RoundingMode.HALF_UP);
        if (scaled.compareTo(MAX_SCALE_SCORE) > 0 || scaled.compareTo(MIN_SCALE_SCORE) < 0) {
            throw new IllegalArgumentException("Scale score out of supported range: " + value);
        }
        return scaled;
    }

    private static Integer parseOptionalPercentile(String raw, String fieldName) {
        String trimmed = trimToEmpty(raw);
        if (trimmed.isEmpty()) {
            return null;
        }
        String cleaned = trimmed.replace("%", "").trim();
        try {
            BigDecimal dec = new BigDecimal(cleaned);
            int val = dec.setScale(0, RoundingMode.HALF_UP).intValueExact();
            return validatePercentile(val, fieldName);
        } catch (NumberFormatException | ArithmeticException ex) {
            throw new IllegalArgumentException("Invalid " + fieldName + ": " + raw);
        }
    }

    private static Integer validatePercentile(Integer value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (value < 1 || value > 99) {
            throw new IllegalArgumentException(fieldName + " must be between 1 and 99 (got " + value + ").");
        }
        return value;
    }

    private static Integer parseOptionalLexile(String raw) {
        String trimmed = trimToEmpty(raw);
        if (trimmed.isEmpty()) {
            return null;
        }
        String upper = trimmed.toUpperCase(Locale.ROOT).replace(" ", "").replace(",", "");
        boolean beginningReader = false;
        if (upper.startsWith("BR")) {
            beginningReader = true;
            upper = upper.substring(2);
        }
        if (upper.endsWith("L")) {
            upper = upper.substring(0, upper.length() - 1);
        }
        if (upper.isEmpty()) {
            return null;
        }
        try {
            int val = Integer.parseInt(upper);
            return beginningReader ? -Math.abs(val) : val;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid Lexile score: " + raw);
        }
    }

    private static ProficiencyLevel parseProficiencyFlexible(String raw, Integer percentile) {
        String trimmed = trimToEmpty(raw);
        if (trimmed.isEmpty()) {
            if (percentile != null) {
                if (percentile >= 85) {
                    return ProficiencyLevel.ADVANCED;
                }
                if (percentile >= 50) {
                    return ProficiencyLevel.PROFICIENT;
                }
                if (percentile >= 26) {
                    return ProficiencyLevel.PARTIALLY_PROFICIENT;
                }
                return ProficiencyLevel.NOT_PROFICIENT;
            }
            throw new IllegalArgumentException("Missing Proficiency / Performance Level.");
        }

        try {
            return ProficiencyLevel.fromDbValue(trimmed);
        } catch (IllegalArgumentException ignored) {
            // fall through to flexible K-12 vendor label mapping
        }

        String lower = trimmed.toLowerCase(Locale.ROOT).replace('_', ' ').replace('-', ' ').trim();
        if (lower.equals("4") || lower.equals("level 4") || lower.equals("5") || lower.equals("6")
                || lower.contains("advanced") || lower.contains("exceed")
                || lower.contains("above benchmark") || lower.contains("mid or above")
                || lower.contains("bridging") || lower.contains("reaching")) {
            return ProficiencyLevel.ADVANCED;
        }
        if (lower.contains("not proficient") || lower.contains("well below")
                || lower.contains("does not meet") || lower.contains("urgent")
                || lower.contains("intensive") || lower.contains("2 or more")
                || lower.contains("below basic") || lower.equals("1") || lower.equals("level 1")
                || lower.contains("entering") || lower.contains("beginning")) {
            return ProficiencyLevel.NOT_PROFICIENT;
        }
        if (lower.contains("partially") || lower.contains("approaching")
                || lower.contains("below benchmark") || lower.contains("1 grade level below")
                || lower.contains("developing") || lower.contains("emerging")
                || lower.equals("2") || lower.equals("level 2") || lower.equals("basic")) {
            return ProficiencyLevel.PARTIALLY_PROFICIENT;
        }
        if (lower.equals("3") || lower.equals("level 3") || lower.contains("proficient")
                || lower.contains("meets") || lower.contains("at benchmark")
                || lower.contains("on grade level") || lower.contains("expanding")) {
            return ProficiencyLevel.PROFICIENT;
        }
        throw new IllegalArgumentException("Unsupported proficiency level: " + raw);
    }

    private static AssessmentFamily parseOptionalFamily(String raw) {
        String norm = normalizeFilterText(raw);
        return norm == null ? null : AssessmentFamily.fromDbValue(norm);
    }

    private static ProficiencyLevel parseOptionalProficiency(String raw) {
        String norm = normalizeFilterText(raw);
        return norm == null ? null : ProficiencyLevel.fromDbValue(norm);
    }

    private static String normalizeFilterText(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "all".equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed;
    }

    private static String sanitizeFileName(String fileName) {
        String base = trimToEmpty(fileName);
        if (base.isEmpty()) {
            return "assessments-import.csv";
        }
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0 && slash + 1 < base.length()) {
            base = base.substring(slash + 1);
        }
        return truncate(base, MAX_FILE_NAME_LENGTH);
    }

    private static void addPreviewError(List<String> previewErrors, String message) {
        if (previewErrors.size() < MAX_PREVIEW_ERRORS) {
            previewErrors.add(message);
        }
    }

    // ---- Low-level JDBC & String Helpers -----------------------------------------------------------------

    private static String requireText(String raw, String fieldName, int maxLength) {
        String trimmed = trimToEmpty(raw);
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " is required.");
        }
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(fieldName + " must be at most " + maxLength + " characters.");
        }
        return trimmed;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String trimToNull(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return truncate(trimmed, maxLength);
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    private static LocalDate readLocalDate(ResultSet rs, String column) throws SQLException {
        Date d = rs.getDate(column);
        return d == null ? null : d.toLocalDate();
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(column);
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static Integer readNullableInt(ResultSet rs, String column) throws SQLException {
        int val = rs.getInt(column);
        return rs.wasNull() ? null : val;
    }

    private static Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long val = rs.getLong(column);
        return rs.wasNull() ? null : val;
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static void setNullableInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }

    private static void setNullableDecimal(PreparedStatement ps, int index, BigDecimal value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DECIMAL);
        } else {
            ps.setBigDecimal(index, value);
        }
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setNullableDate(PreparedStatement ps, int index, LocalDate value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.DATE);
        } else {
            ps.setDate(index, Date.valueOf(value));
        }
    }

    private List<LocalDate> loadInstructionalCalendarDates(
            JdbcClient jdbc, Long schoolId, LocalDate schoolYearStart) {
        StringBuilder sql = new StringBuilder("""
                SELECT DISTINCT calendar_date
                FROM dbo.calendar_days
                WHERE calendar_date >= ?
                  AND day_type COLLATE DATABASE_DEFAULT IN (N'instructional', N'half_day', N'count_day')
                """);
        List<Object> params = new ArrayList<>();
        params.add(Date.valueOf(schoolYearStart));
        if (schoolId != null) {
            sql.append(" AND (school_id = ? OR school_id IS NULL) ");
            params.add(schoolId);
        }
        sql.append(" ORDER BY calendar_date ASC");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> readLocalDate(rs, "calendar_date"))
                .list();
    }

    private static int countSchoolDaysInclusive(
            LocalDate startInclusive, LocalDate endInclusive, List<LocalDate> instructionalDates) {
        if (endInclusive.isBefore(startInclusive)) {
            return 0;
        }
        if (instructionalDates != null && !instructionalDates.isEmpty()) {
            int count = 0;
            for (LocalDate d : instructionalDates) {
                if (d != null && !d.isBefore(startInclusive) && !d.isAfter(endInclusive)) {
                    count++;
                }
            }
            if (count > 0 || !endInclusive.isAfter(instructionalDates.getLast())) {
                return count;
            }
        }
        int weekdays = 0;
        LocalDate cursor = startInclusive;
        while (!cursor.isAfter(endInclusive)) {
            DayOfWeek dow = cursor.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                weekdays++;
            }
            cursor = cursor.plusDays(1);
        }
        return weekdays;
    }

    private static LocalDate nthSchoolDayOnOrAfter(
            LocalDate startInclusive, int targetSchoolDays, List<LocalDate> instructionalDates) {
        int needed = Math.max(1, targetSchoolDays);
        if (instructionalDates != null && !instructionalDates.isEmpty()) {
            int seen = 0;
            for (LocalDate d : instructionalDates) {
                if (d != null && !d.isBefore(startInclusive)) {
                    seen++;
                    if (seen == needed) {
                        return d;
                    }
                }
            }
        }
        LocalDate cursor = startInclusive;
        int seen = 0;
        while (true) {
            DayOfWeek dow = cursor.getDayOfWeek();
            if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) {
                seen++;
                if (seen == needed) {
                    return cursor;
                }
            }
            cursor = cursor.plusDays(1);
        }
    }

    private static String normalizeOptionalJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            JSON.readTree(trimmed);
            return trimmed;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid JSON for subskill_scores_json.", ex);
        }
    }

    private static boolean parseOptionalBoolean(String raw) {
        String trimmed = trimToEmpty(raw).toLowerCase(Locale.ROOT);
        return trimmed.equals("1")
                || trimmed.equals("true")
                || trimmed.equals("yes")
                || trimmed.equals("y");
    }

    private static String deriveIripFocusArea(String subskillScoresJson) {
        if (subskillScoresJson == null || subskillScoresJson.isBlank()) {
            return "comprehension";
        }
        try {
            Map<String, Object> parsed = JSON.readValue(
                    subskillScoresJson, new TypeReference<Map<String, Object>>() {});
            if (parsed == null || parsed.isEmpty()) {
                return "comprehension";
            }
            String lowestFocus = null;
            BigDecimal lowestScore = null;
            for (Map.Entry<String, Object> entry : parsed.entrySet()) {
                String mapped = mapSubskillToIripFocus(entry.getKey());
                if (mapped == null || entry.getValue() == null) {
                    continue;
                }
                BigDecimal numeric;
                try {
                    numeric = new BigDecimal(entry.getValue().toString().trim());
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (lowestScore == null || numeric.compareTo(lowestScore) < 0) {
                    lowestScore = numeric;
                    lowestFocus = mapped;
                }
            }
            return lowestFocus != null ? lowestFocus : "comprehension";
        } catch (RuntimeException ignored) {
            return "comprehension";
        }
    }

    private static String mapSubskillToIripFocus(String rawKey) {
        if (rawKey == null) {
            return null;
        }
        String norm = rawKey.trim().toLowerCase(Locale.ROOT);
        if (norm.contains("phonem") || norm.contains("psf") || norm.contains("sound")) {
            return "phonemic_awareness";
        }
        if (norm.contains("phoni") || norm.contains("decod") || norm.contains("nwf") || norm.contains("orthograph")) {
            return "phonics";
        }
        if (norm.contains("fluen") || norm.contains("orf") || norm.contains("wcpm") || norm.contains("ran")) {
            return "fluency";
        }
        if (norm.contains("vocab") || norm.contains("morph")) {
            return "vocabulary";
        }
        if (norm.contains("comp") || norm.contains("maze")) {
            return "comprehension";
        }
        return null;
    }

    private static String deriveStructuredLiteracyFocus(
            String focusArea, boolean dyslexiaRiskFlagged, String subskillScoresJson) {
        if (!dyslexiaRiskFlagged && (subskillScoresJson == null || subskillScoresJson.isBlank())) {
            return null;
        }
        String focusLabel = switch (focusArea) {
            case "phonemic_awareness" -> "Explicit phonemic awareness and phoneme-grapheme mapping";
            case "phonics" -> "Systematic explicit phonics and decoding with decodable text";
            case "fluency" -> "Guided oral reading fluency and rapid automaticity";
            case "vocabulary" -> "Morphological analysis and academic vocabulary";
            default -> "Structured literacy comprehension and decoding integration";
        };
        String prefix = dyslexiaRiskFlagged ? "PA 146/147 Dyslexia Risk Support: " : "Structured Literacy: ";
        return truncate(prefix + focusLabel, MAX_STRUCTURED_LITERACY_FOCUS_LENGTH);
    }

    private static void rollbackQuietly(Connection conn, Throwable primary) {
        try {
            if (!conn.getAutoCommit()) {
                conn.rollback();
            }
        } catch (SQLException suppressed) {
            primary.addSuppressed(suppressed);
        }
    }

    private static void restoreAutoCommitQuietly(Connection conn, boolean prevAuto) {
        try {
            if (conn.getAutoCommit() != prevAuto) {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException ignored) {
            // ActorContextConnection handles connection eviction on failure.
        }
    }

    // ---- Internal Records --------------------------------------------------------------------------------

    private record TeacherClassGrant(Long schoolId) {}

    private record SchoolAssignment(Long schoolId) {}

    private record ScopedStudent(
            long id,
            long schoolId,
            String sisId,
            String stateId,
            String displayName,
            String gradeLevel) {}

    private record StudentLookupIndex(
            Map<String, ScopedStudent> byLocalId,
            Map<String, ScopedStudent> byStateId) {

        ScopedStudent find(String localId, String stateId) {
            String loc = trimToEmpty(localId).toLowerCase(Locale.ROOT);
            if (!loc.isEmpty()) {
                ScopedStudent match = byLocalId.get(loc);
                if (match != null) {
                    return match;
                }
            }
            String st = trimToEmpty(stateId).toLowerCase(Locale.ROOT);
            if (!st.isEmpty()) {
                return byStateId.get(st);
            }
            return null;
        }
    }

    private record SchoolYearSpan(long id, LocalDate startsOn, LocalDate endsOn, boolean current) {}

    private record AssessmentIripSource(
            long id,
            long studentId,
            long schoolId,
            Long schoolYearId,
            String assessmentFamily,
            String subjectArea,
            String gradeTested,
            LocalDate administeredOn,
            BigDecimal scaleScore,
            Integer percentile,
            String proficiencyLevel,
            boolean isMdeApprovedDyslexiaScreener,
            boolean dyslexiaRiskFlagged,
            String subskillScoresJson) {}

    private record ValidatedImportRow(
            long studentId,
            long schoolId,
            Long schoolYearId,
            String subjectArea,
            String administrationWindow,
            LocalDate administeredOn,
            String gradeTested,
            BigDecimal scaleScore,
            Integer percentile,
            ProficiencyLevel proficiencyLevel,
            Integer growthPercentile,
            Integer lexileScore,
            boolean rbg3Flagged,
            boolean isMdeApprovedDyslexiaScreener,
            boolean dyslexiaRiskFlagged,
            String subskillScoresJson,
            String notes) {}

    private record HeaderMap(
            int localIdCol,
            int stateIdCol,
            int subjectCol,
            int windowCol,
            int testDateCol,
            int gradeCol,
            int scaleScoreCol,
            int percentileCol,
            int proficiencyCol,
            int growthPercentileCol,
            int lexileCol,
            int notesCol,
            int dyslexiaScreenerCol,
            int dyslexiaRiskCol,
            int subskillScoresCol) {

        static HeaderMap fromHeaderRow(List<String> headerRow) {
            int localId = -1;
            int stateId = -1;
            int subject = -1;
            int window = -1;
            int testDate = -1;
            int grade = -1;
            int scaleScore = -1;
            int percentile = -1;
            int proficiency = -1;
            int growthPercentile = -1;
            int lexile = -1;
            int notes = -1;
            int dyslexiaScreener = -1;
            int dyslexiaRisk = -1;
            int subskillScores = -1;

            for (int i = 0; i < headerRow.size(); i++) {
                String key = normalizeHeaderKey(headerRow.get(i));
                switch (key) {
                    case "localid", "studentid", "sisid", "studentnumber", "districtstudentid" -> {
                        if (localId < 0) {
                            localId = i;
                        }
                    }
                    case "stateid", "statestudentid", "uic", "michiganuic", "studentuic" -> {
                        if (stateId < 0) {
                            stateId = i;
                        }
                    }
                    case "subject", "subjectarea", "discipline", "testsubject", "domain", "contentarea" -> {
                        if (subject < 0) {
                            subject = i;
                        }
                    }
                    case "window", "administrationwindow", "term", "termname", "season", "testingwindow" -> {
                        if (window < 0) {
                            window = i;
                        }
                    }
                    case "testdate", "administeredon", "date", "assessmentdate", "completiondate", "datetested" -> {
                        if (testDate < 0) {
                            testDate = i;
                        }
                    }
                    case "grade", "gradetested", "gradelevel", "testedgrade" -> {
                        if (grade < 0) {
                            grade = i;
                        }
                    }
                    case "scalescore", "rit", "ritscore", "score", "compositescore", "totalscore", "overallscalescore" -> {
                        if (scaleScore < 0) {
                            scaleScore = i;
                        }
                    }
                    case "percentile", "percentilerank", "nationalpercentile", "npr", "pctrank" -> {
                        if (percentile < 0) {
                            percentile = i;
                        }
                    }
                    case "proficiency", "proficiencylevel", "performancelevel", "achievementlevel",
                            "level", "status", "benchmarkstatus" -> {
                        if (proficiency < 0) {
                            proficiency = i;
                        }
                    }
                    case "growthpercentile", "sgp", "studentgrowthpercentile", "growthpct",
                            "conditionalgrowthpercentile" -> {
                        if (growthPercentile < 0) {
                            growthPercentile = i;
                        }
                    }
                    case "lexile", "lexilescore", "lexilemeasure" -> {
                        if (lexile < 0) {
                            lexile = i;
                        }
                    }
                    case "notes", "comment", "comments" -> {
                        if (notes < 0) {
                            notes = i;
                        }
                    }
                    case "ismdeapproveddyslexiascreener", "mdeapproveddyslexiascreener", "dyslexiascreener" -> {
                        if (dyslexiaScreener < 0) {
                            dyslexiaScreener = i;
                        }
                    }
                    case "dyslexiariskflagged", "dyslexiarisk", "dyslexiaflag" -> {
                        if (dyslexiaRisk < 0) {
                            dyslexiaRisk = i;
                        }
                    }
                    case "subskillscoresjson", "subskillscores", "subskills" -> {
                        if (subskillScores < 0) {
                            subskillScores = i;
                        }
                    }
                    default -> {
                        // Ignore unrecognized vendor metadata columns.
                    }
                }
            }
            return new HeaderMap(
                    localId, stateId, subject, window, testDate, grade,
                    scaleScore, percentile, proficiency, growthPercentile, lexile, notes,
                    dyslexiaScreener, dyslexiaRisk, subskillScores);
        }

        String value(List<String> row, int colIndex) {
            if (colIndex < 0 || colIndex >= row.size()) {
                return "";
            }
            return trimToEmpty(row.get(colIndex));
        }
    }
}
