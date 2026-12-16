package org.hydrogen.domain.academics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.academics.AcademicsModels.ClassRankDashboard;
import org.hydrogen.domain.academics.AcademicsModels.ClassRankRow;
import org.hydrogen.domain.academics.AcademicsModels.CourseDemandSummaryRow;
import org.hydrogen.domain.academics.AcademicsModels.CourseRequestWindowView;
import org.hydrogen.domain.academics.AcademicsModels.CourseRequestsDashboard;
import org.hydrogen.domain.academics.AcademicsModels.CreateCteDualCommand;
import org.hydrogen.domain.academics.AcademicsModels.CteDualCourseOption;
import org.hydrogen.domain.academics.AcademicsModels.CteVirtualDashboard;
import org.hydrogen.domain.academics.AcademicsModels.GraduationAuditDashboard;
import org.hydrogen.domain.academics.AcademicsModels.GraduationAuditRow;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollDashboard;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollRuleView;
import org.hydrogen.domain.academics.AcademicsModels.HonorRollStudentRow;
import org.hydrogen.domain.academics.AcademicsModels.MmcAreaStatus;
import org.hydrogen.domain.academics.AcademicsModels.PortalCourseCatalogItem;
import org.hydrogen.domain.academics.AcademicsModels.PortalCourseRequestView;
import org.hydrogen.domain.academics.AcademicsModels.SaveCourseRequestWindowCommand;
import org.hydrogen.domain.academics.AcademicsModels.SaveHonorRollRuleCommand;
import org.hydrogen.domain.academics.AcademicsModels.SchoolOption;
import org.hydrogen.domain.academics.AcademicsModels.SchoolYearOption;
import org.hydrogen.domain.academics.AcademicsModels.StudentCourseRequestRow;
import org.hydrogen.domain.academics.AcademicsModels.StudentCteDualRow;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.spi.grading.GraduationAudit;
import org.hydrogen.spi.grading.GraduationAudit.AreaProgress;
import org.hydrogen.spi.grading.GraduationAuditInput;
import org.hydrogen.spi.grading.GraduationAuditInput.CurriculumOverride;
import org.hydrogen.spi.grading.TranscriptEntry;
import org.hydrogen.state.mi.grading.MichiganMmcAudit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Academics Core ({@code V057}):
 * <ul>
 *   <li>Honor Roll tier configuration and exact {@link BigDecimal} evaluation from {@code dbo.transcript_entries};</li>
 *   <li>Cohort Class Rank using exact {@link BigDecimal} GPA, standard competition ranking ({@code 1, 1, 3}),
 *       tie counts, percentiles, and cohort median GPA;</li>
 *   <li>Batch Michigan Merit Curriculum (MMC) Graduation Audit backed by {@link MichiganMmcAudit} and
 *       counselor overrides in {@code dbo.student_graduation_audits};</li>
 *   <li>CTE CIP/PSN, Dual Enrollment, Early Middle College, and Section 21f virtual program tracking;</li>
 *   <li>Online student/family course request periods, demand analytics, and portal request submission/withdrawal.</li>
 * </ul>
 */
@Service
public class AcademicsService {

    private static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Detroit");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final int SQL_IN_CHUNK_SIZE = 500;

    private static final BigDecimal ZERO_GPA = new BigDecimal("0.000");
    private static final BigDecimal ZERO_CREDITS = new BigDecimal("0.00");
    private static final BigDecimal MAX_GPA = new BigDecimal("10.000");
    private static final BigDecimal MAX_COLLEGE_CREDITS = new BigDecimal("120.00");
    private static final BigDecimal HUNDRED = new BigDecimal("100");
    private static final BigDecimal TWO = new BigDecimal("2");

    private static final Set<String> VALID_DELIVERY_MODES = Set.of(
            "in_person",
            "section_21f_virtual",
            "dual_enrollment",
            "early_middle_college",
            "blended");

    private static final Set<String> VALID_PROGRAM_TYPES = Set.of(
            "cte",
            "dual_enrollment",
            "early_middle_college",
            "section_21f_virtual");

    /** Michigan 6-digit CTE Classification of Instructional Programs (CIP) format: {@code XX.XXXX}. */
    public static final Pattern MICHIGAN_CTE_CIP_PATTERN = Pattern.compile("^\\d{2}\\.\\d{4}$");
    /** Michigan 5-digit CTE Program Serial Number (PSN) format: {@code XXXXX}. */
    public static final Pattern MICHIGAN_CTE_PSN_PATTERN = Pattern.compile("^\\d{5}$");
    /** Michigan Postsecondary Enrollment Options Act (MCL 388.513) lifetime Dual Enrollment course cap. */
    public static final int DUAL_ENROLLMENT_LIFETIME_COURSE_CAP = 10;
    /** Perkins V / MDE OCTE CTE Concentrator threshold (at least 6 of 12 segments). */
    public static final int CTE_CONCENTRATOR_MIN_SEGMENTS = 6;
    /** Perkins V / MDE OCTE CTE Completer threshold (all 12 segments). */
    public static final int CTE_COMPLETER_SEGMENTS = 12;

    private static final Set<String> VALID_CTE_STATUSES = Set.of(
            "participant",
            "concentrator",
            "completer");

    private static final Set<String> VALID_CREDIT_DESIGNATIONS = Set.of(
            "college_only",
            "high_school_only",
            "both");

    private static final Set<String> VALID_GRADUATION_STATUSES = Set.of(
            "on_track",
            "at_risk",
            "off_track",
            "graduated");

    private static final List<String> HIGH_SCHOOL_GRADE_TOKENS = List.of("09", "9", "10", "11", "12");

    private final StudentScopeService studentScopeService;
    private final Clock clock;

    @Autowired
    public AcademicsService(StudentScopeService studentScopeService) {
        this(studentScopeService != null ? studentScopeService : new StudentScopeService(), Clock.system(DEFAULT_ZONE));
    }

    public AcademicsService() {
        this(new StudentScopeService(), Clock.system(DEFAULT_ZONE));
    }

    public AcademicsService(StudentScopeService studentScopeService, Clock clock) {
        this.studentScopeService = Objects.requireNonNull(studentScopeService, "studentScopeService");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ---- Permission Checks ------------------------------------------------------------------------------

    public boolean canManageHonorRoll(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return !resolvePermissionScope(ds, actorUserId, AcademicsModels.PERM_HONOR_ROLL).isNone();
    }

    public boolean canManageGraduationAudit(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return !resolvePermissionScope(ds, actorUserId, AcademicsModels.PERM_GRADUATION_AUDIT).isNone();
    }

    public boolean canManageCourseRequests(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        return !resolvePermissionScope(ds, actorUserId, AcademicsModels.PERM_COURSE_REQUESTS_PORTAL).isNone();
    }

    // ---- Honor Roll -------------------------------------------------------------------------------------

    public HonorRollDashboard loadHonorRollDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String gradeLevel) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_HONOR_ROLL,
                "You are not authorized to access Honor Roll & Class Rank.");
        if (schoolId != null && !permScope.allowsSchool(schoolId)) {
            throw new AcademicsAccessDeniedException("You are not authorized to view honor roll data for that school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        List<SchoolOption> schools = loadSchools(jdbc, permScope);
        List<HonorRollRuleView> rules = loadHonorRollRules(jdbc, permScope, schoolId);
        List<HonorRollRuleView> activeRules = rules.stream()
                .filter(HonorRollRuleView::active)
                .toList();

        List<ScopedStudent> students = loadScopedStudents(ds, jdbc, actorUserId, permScope, schoolId, gradeLevel, false);
        Map<Long, StudentAcademicMetrics> metricsByStudent = loadTranscriptMetrics(jdbc, students);

        Map<String, Integer> countsByTier = new LinkedHashMap<>();
        for (HonorRollRuleView rule : activeRules) {
            countsByTier.putIfAbsent(rule.tierName(), 0);
        }

        List<HonorRollStudentRow> qualifying = new ArrayList<>();
        for (ScopedStudent student : students) {
            StudentAcademicMetrics metrics = metricsByStudent.get(student.id());
            if (metrics == null || metrics.entryCount() == 0) {
                continue;
            }
            HonorRollRuleView matched = findHighestQualifiedRule(activeRules, student.schoolId(), metrics);
            if (matched != null) {
                qualifying.add(new HonorRollStudentRow(
                        student.id(),
                        student.fullName(),
                        student.sisId(),
                        student.schoolId(),
                        student.schoolName(),
                        student.gradeLevel(),
                        metrics.unweightedGpa(),
                        metrics.weightedGpa(),
                        metrics.creditsAttempted(),
                        matched.tierName(),
                        matched.rankPriority()));
                countsByTier.merge(matched.tierName(), 1, Integer::sum);
            }
        }

        qualifying.sort(Comparator
                .comparingInt(HonorRollStudentRow::tierPriority)
                .thenComparing(HonorRollStudentRow::weightedGpa, Comparator.reverseOrder())
                .thenComparing(HonorRollStudentRow::unweightedGpa, Comparator.reverseOrder())
                .thenComparing(HonorRollStudentRow::studentName, String.CASE_INSENSITIVE_ORDER)
                .thenComparingLong(HonorRollStudentRow::studentId));

        return new HonorRollDashboard(schools, rules, qualifying, countsByTier, true);
    }

    public HonorRollRuleView saveHonorRollRule(
            DataSource ds,
            long actorUserId,
            SaveHonorRollRuleCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_HONOR_ROLL,
                "You are not authorized to configure honor roll rules.");

        if (cmd.schoolId() == null) {
            if (!permScope.districtWide()) {
                throw new AcademicsAccessDeniedException("Only district-wide staff may manage district-wide honor roll rules.");
            }
        } else if (!permScope.allowsSchool(cmd.schoolId())) {
            throw new AcademicsAccessDeniedException("You are not authorized to configure honor roll rules for that school.");
        }

        String tierName = trimToNull(cmd.tierName(), 80);
        if (tierName == null) {
            throw new IllegalArgumentException("Honor roll tier name is required.");
        }
        if (cmd.rankPriority() < 1) {
            throw new IllegalArgumentException("Rank priority must be at least 1.");
        }
        String gpaBasis = normalizeGpaBasis(cmd.gpaBasis(), "unweighted");
        if (cmd.minGpa() == null || cmd.minGpa().compareTo(BigDecimal.ZERO) < 0 || cmd.minGpa().compareTo(MAX_GPA) > 0) {
            throw new IllegalArgumentException("Minimum GPA must be between 0.000 and 10.000.");
        }
        BigDecimal minGpa = cmd.minGpa().setScale(3, RoundingMode.HALF_UP);
        BigDecimal minCredits = cmd.minCreditsAttempted() == null
                ? ZERO_CREDITS
                : cmd.minCreditsAttempted().setScale(2, RoundingMode.HALF_UP);
        if (minCredits.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Minimum credits attempted cannot be negative.");
        }

        List<String> disqualifyingList = parseCsvGradeList(cmd.disqualifyingGradesCsv());
        String disqualifyingJson = JSON.writeValueAsString(disqualifyingList);
        if (disqualifyingJson.length() > 200) {
            throw new IllegalArgumentException("Disqualifying grades list is too long.");
        }

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            if (cmd.schoolId() != null) {
                ensureSchoolExists(jdbc, cmd.schoolId(), "School not found.");
            }

            long ruleId;
            if (cmd.id() != null) {
                ExistingRuleScope existing = jdbc.sql("""
                        SELECT id, school_id
                        FROM dbo.honor_roll_rules
                        WHERE id = ?
                        """)
                        .param(cmd.id())
                        .query((rs, n) -> {
                            long sid = rs.getLong("school_id");
                            return new ExistingRuleScope(rs.getLong("id"), rs.wasNull() ? null : sid);
                        })
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException("Honor roll rule not found."));

                if (existing.schoolId() == null && !permScope.districtWide()) {
                    throw new AcademicsAccessDeniedException("Not authorized to edit district-wide honor roll rules.");
                }
                if (existing.schoolId() != null && !permScope.allowsSchool(existing.schoolId())) {
                    throw new AcademicsAccessDeniedException("Not authorized to edit that school's honor roll rule.");
                }

                jdbc.sql("""
                        UPDATE dbo.honor_roll_rules
                        SET school_id = ?,
                            tier_name = ?,
                            rank_priority = ?,
                            gpa_basis = ?,
                            min_gpa = ?,
                            min_credits_attempted = ?,
                            disqualifying_grades_json = ?,
                            active = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                nullableBigint(cmd.schoolId()),
                                tierName,
                                cmd.rankPriority(),
                                gpaBasis,
                                minGpa,
                                minCredits,
                                disqualifyingJson,
                                cmd.active() ? 1 : 0,
                                cmd.id())
                        .update();
                ruleId = cmd.id();
            } else {
                ruleId = jdbc.sql("""
                        INSERT INTO dbo.honor_roll_rules
                            (school_id, tier_name, rank_priority, gpa_basis, min_gpa,
                             min_credits_attempted, disqualifying_grades_json, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                        .params(
                                nullableBigint(cmd.schoolId()),
                                tierName,
                                cmd.rankPriority(),
                                gpaBasis,
                                minGpa,
                                minCredits,
                                disqualifyingJson,
                                cmd.active() ? 1 : 0)
                        .query(Long.class)
                        .single();
            }

            return loadHonorRollRuleById(jdbc, ruleId);
        });
    }

    public void deleteHonorRollRule(DataSource ds, long actorUserId, long ruleId) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_HONOR_ROLL,
                "You are not authorized to delete honor roll rules.");

        runAuditedTransaction(ds, actorUserId, jdbc -> {
            ExistingRuleScope existing = jdbc.sql("""
                    SELECT id, school_id
                    FROM dbo.honor_roll_rules
                    WHERE id = ?
                    """)
                    .param(ruleId)
                    .query((rs, n) -> {
                        long sid = rs.getLong("school_id");
                        return new ExistingRuleScope(rs.getLong("id"), rs.wasNull() ? null : sid);
                    })
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Honor roll rule not found."));

            if (existing.schoolId() == null && !permScope.districtWide()) {
                throw new AcademicsAccessDeniedException("Not authorized to delete district-wide honor roll rules.");
            }
            if (existing.schoolId() != null && !permScope.allowsSchool(existing.schoolId())) {
                throw new AcademicsAccessDeniedException("Not authorized to delete honor roll rules for that school.");
            }

            jdbc.sql("DELETE FROM dbo.honor_roll_rules WHERE id = ?")
                    .param(ruleId)
                    .update();
            return null;
        });
    }

    // ---- Class Rank -------------------------------------------------------------------------------------

    public ClassRankDashboard loadClassRankDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String gradeLevel,
            String gpaBasis) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_HONOR_ROLL,
                "You are not authorized to access Class Rank.");
        if (schoolId != null && !permScope.allowsSchool(schoolId)) {
            throw new AcademicsAccessDeniedException("You are not authorized to view class rank for that school.");
        }

        String basis = normalizeGpaBasis(gpaBasis, "weighted");
        String normalizedGrade = normalizeFilterGrade(gradeLevel);

        JdbcClient jdbc = JdbcClient.create(ds);
        List<SchoolOption> schools = loadSchools(jdbc, permScope);
        List<ScopedStudent> students = loadScopedStudents(ds, jdbc, actorUserId, permScope, schoolId, normalizedGrade, false);
        Map<Long, StudentAcademicMetrics> metricsByStudent = loadTranscriptMetrics(jdbc, students);

        record RankCandidate(
                ScopedStudent student,
                BigDecimal unweightedGpa,
                BigDecimal weightedGpa,
                BigDecimal creditsEarned,
                BigDecimal basisGpa) {}

        List<RankCandidate> candidates = new ArrayList<>(students.size());
        for (ScopedStudent student : students) {
            StudentAcademicMetrics m = metricsByStudent.getOrDefault(student.id(), StudentAcademicMetrics.EMPTY);
            BigDecimal basisGpa = "weighted".equals(basis) ? m.weightedGpa() : m.unweightedGpa();
            candidates.add(new RankCandidate(student, m.unweightedGpa(), m.weightedGpa(), m.creditsEarned(), basisGpa));
        }

        candidates.sort(Comparator
                .comparing(RankCandidate::basisGpa, Comparator.reverseOrder())
                .thenComparing(RankCandidate::creditsEarned, Comparator.reverseOrder())
                .thenComparing(c -> c.student().fullName(), String.CASE_INSENSITIVE_ORDER)
                .thenComparingLong(c -> c.student().id()));

        int cohortSize = candidates.size();
        List<ClassRankRow> rankings = new ArrayList<>(cohortSize);

        // Standard competition ranking (1, 1, 3) with exact BigDecimal tie detection and percentiles.
        int index = 0;
        while (index < cohortSize) {
            BigDecimal groupGpa = candidates.get(index).basisGpa();
            int end = index + 1;
            while (end < cohortSize && candidates.get(end).basisGpa().compareTo(groupGpa) == 0) {
                end++;
            }
            int rank = index + 1;
            int tiedCount = end - index;
            BigDecimal percentile = BigDecimal.valueOf(cohortSize - rank + 1L)
                    .multiply(HUNDRED)
                    .divide(BigDecimal.valueOf(cohortSize), 1, RoundingMode.HALF_UP);

            for (int i = index; i < end; i++) {
                RankCandidate c = candidates.get(i);
                rankings.add(new ClassRankRow(
                        rank,
                        tiedCount,
                        percentile,
                        c.student().id(),
                        c.student().fullName(),
                        c.student().sisId(),
                        c.student().schoolId(),
                        c.student().schoolName(),
                        c.student().gradeLevel(),
                        c.unweightedGpa(),
                        c.weightedGpa(),
                        c.creditsEarned()));
            }
            index = end;
        }

        BigDecimal medianGpa = computeMedianGpa(candidates.stream().map(RankCandidate::basisGpa).toList());

        return new ClassRankDashboard(
                schools,
                basis,
                schoolId,
                normalizedGrade,
                rankings,
                cohortSize,
                medianGpa);
    }

    // ---- Batch Senior MMC Graduation Audit --------------------------------------------------------------

    public GraduationAuditDashboard loadGraduationAuditDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            String gradeLevel,
            String statusFilter) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_GRADUATION_AUDIT,
                "You are not authorized to access Graduation Audit.");
        if (schoolId != null && !permScope.allowsSchool(schoolId)) {
            throw new AcademicsAccessDeniedException("You are not authorized to view graduation audits for that school.");
        }

        String normalizedGrade = normalizeFilterGrade(gradeLevel);
        String normalizedStatusFilter = normalizeStatusFilter(statusFilter);

        JdbcClient jdbc = JdbcClient.create(ds);
        List<SchoolOption> schools = loadSchools(jdbc, permScope);
        int baseGraduationYear = resolveCurrentSchoolYearEndYear(jdbc);

        // Default to high-school grades 09-12 when gradeLevel is blank; honor explicit grade or "all".
        List<ScopedStudent> students;
        if (normalizedGrade == null) {
            students = loadScopedHighSchoolStudents(ds, jdbc, actorUserId, permScope, schoolId);
        } else if ("ALL".equalsIgnoreCase(normalizedGrade)) {
            students = loadScopedStudents(ds, jdbc, actorUserId, permScope, schoolId, null, true);
        } else {
            students = loadScopedStudents(ds, jdbc, actorUserId, permScope, schoolId, normalizedGrade, true);
        }

        Map<Long, List<RawTranscriptRow>> transcriptsByStudent = loadRawTranscripts(jdbc, students);
        Map<Long, List<CurriculumOverride>> pcOverridesByStudent = loadPersonalCurriculumOverrides(jdbc, students);
        Map<Long, Map<Integer, CounselorAuditOverride>> counselorOverridesByStudent = loadCounselorAuditOverrides(jdbc, students);
        List<DistrictGradRequirementPolicy> districtPolicies = loadDistrictGraduationRequirements(jdbc);

        MichiganMmcAudit mmcAuditor = new MichiganMmcAudit();
        List<GraduationAuditRow> allRows = new ArrayList<>(students.size());
        int onTrackCount = 0;
        int atRiskCount = 0;
        int offTrackCount = 0;
        int graduatedCount = 0;

        for (ScopedStudent student : students) {
            List<RawTranscriptRow> rawRows = transcriptsByStudent.getOrDefault(student.id(), List.of());
            List<TranscriptEntry> spiEntries = new ArrayList<>(rawRows.size());
            Map<Long, String> subRequirementsByEntryId = new HashMap<>();
            BigDecimal gpaDenom = ZERO_CREDITS;
            BigDecimal gpaNum = BigDecimal.ZERO;

            for (RawTranscriptRow row : rawRows) {
                BigDecimal att = row.creditsAttempted() == null ? ZERO_CREDITS : row.creditsAttempted();
                BigDecimal earn = row.creditsEarned() == null ? ZERO_CREDITS : row.creditsEarned();
                BigDecimal pts = row.gpaPoints() == null ? ZERO_GPA : row.gpaPoints();
                BigDecimal wPts = row.weightedGpaPoints() == null ? pts : row.weightedGpaPoints();

                if (!row.retakeExcluded() && att.signum() > 0) {
                    gpaDenom = gpaDenom.add(att);
                    gpaNum = gpaNum.add(pts.multiply(att));
                }

                if (row.effectiveSubRequirement() != null && !row.effectiveSubRequirement().isBlank()) {
                    subRequirementsByEntryId.put(row.id(), row.effectiveSubRequirement().strip());
                }

                spiEntries.add(new TranscriptEntry(
                        row.id(),
                        row.courseCode(),
                        row.courseTitle(),
                        row.letterGrade(),
                        row.courseLevel(),
                        true,
                        normalizeMmcArea(row.effectiveSubjectArea()),
                        att,
                        earn,
                        att.signum() > 0,
                        att,
                        pts,
                        wPts,
                        row.retakeExcluded(),
                        row.retakeExcluded(),
                        row.postedAt()));
            }

            BigDecimal unweightedGpa = gpaDenom.signum() > 0
                    ? gpaNum.divide(gpaDenom, 3, RoundingMode.HALF_UP)
                    : ZERO_GPA;

            int cohortYear = resolveCohortYear(student.graduationCohortYear(), student.gradeLevel(), baseGraduationYear);
            DistrictGradRequirementPolicy policy = resolvePolicyForCohort(districtPolicies, cohortYear);
            BigDecimal pfCredits = policy != null ? policy.personalFinanceCredits() : MichiganMmcAudit.DEFAULT_PERSONAL_FINANCE_CREDITS;
            String substitutionArea = policy != null ? policy.substitutionArea() : "math";

            List<CurriculumOverride> pcOverrides = pcOverridesByStudent.getOrDefault(student.id(), List.of());
            GraduationAudit audit = mmcAuditor.audit(
                    new GraduationAuditInput(
                            MichiganMmcAudit.defaultRequirements(cohortYear, pfCredits, substitutionArea),
                            spiEntries,
                            pcOverrides,
                            student.gradeLevel(),
                            cohortYear - 4),
                    cohortYear,
                    pfCredits,
                    substitutionArea,
                    subRequirementsByEntryId);

            String computedStatus = mapMmcStatusToDashboardStatus(audit.status(), student.status());

            Map<Integer, CounselorAuditOverride> overridesForStudent =
                    counselorOverridesByStudent.getOrDefault(student.id(), Map.of());
            CounselorAuditOverride counselorOverride = overridesForStudent.get(cohortYear);
            if (counselorOverride == null && !overridesForStudent.isEmpty()) {
                counselorOverride = overridesForStudent.values().iterator().next();
            }

            String counselorStatus = counselorOverride == null ? null : counselorOverride.counselorStatus();
            String counselorNote = counselorOverride == null ? null : counselorOverride.counselorNote();
            String effectiveStatus = (counselorStatus != null && !counselorStatus.isBlank())
                    ? counselorStatus
                    : computedStatus;

            switch (effectiveStatus) {
                case "graduated" -> graduatedCount++;
                case "on_track" -> onTrackCount++;
                case "at_risk" -> atRiskCount++;
                default -> offTrackCount++;
            }

            List<MmcAreaStatus> areaBreakdown = new ArrayList<>(audit.areas().size());
            List<String> missingParts = new ArrayList<>();
            int missingCount = 0;
            for (AreaProgress area : audit.areas()) {
                areaBreakdown.add(new MmcAreaStatus(
                        area.area(),
                        area.label(),
                        area.required(),
                        area.earned(),
                        area.met()));
                if (!area.met()) {
                    missingCount++;
                    missingParts.add(area.label() + " (-" + area.remaining().toPlainString() + ")");
                }
            }

            allRows.add(new GraduationAuditRow(
                    student.id(),
                    student.fullName(),
                    student.sisId(),
                    student.schoolId(),
                    student.schoolName(),
                    student.gradeLevel(),
                    cohortYear,
                    audit.totalEarned(),
                    audit.totalRequired(),
                    unweightedGpa,
                    computedStatus,
                    counselorStatus,
                    effectiveStatus,
                    missingCount,
                    String.join(", ", missingParts),
                    counselorNote,
                    areaBreakdown));
        }

        List<GraduationAuditRow> filteredRows = normalizedStatusFilter == null
                ? allRows
                : allRows.stream()
                        .filter(r -> normalizedStatusFilter.equalsIgnoreCase(r.effectiveStatus()))
                        .toList();

        List<GraduationAuditRow> sortedRows = new ArrayList<>(filteredRows);
        sortedRows.sort(Comparator
                .comparingInt((GraduationAuditRow r) -> statusSortOrder(r.effectiveStatus()))
                .thenComparing(GraduationAuditRow::missingAreasCount, Comparator.reverseOrder())
                .thenComparing(GraduationAuditRow::studentName, String.CASE_INSENSITIVE_ORDER)
                .thenComparingLong(GraduationAuditRow::studentId));

        return new GraduationAuditDashboard(
                schools,
                schoolId,
                normalizedGrade,
                normalizedStatusFilter,
                sortedRows,
                onTrackCount,
                atRiskCount,
                offTrackCount,
                graduatedCount,
                true);
    }

    public void saveGraduationOverride(
            DataSource ds,
            long actorUserId,
            long studentId,
            int cohortYear,
            String counselorStatus,
            String counselorNote) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_GRADUATION_AUDIT,
                "You are not authorized to save graduation audit overrides.");

        if (cohortYear < 1900 || cohortYear > 2200) {
            throw new IllegalArgumentException("Cohort year must be between 1900 and 2200.");
        }
        String cleanStatus = normalizeNullableGraduationStatus(counselorStatus);
        String cleanNote = trimToNull(counselorNote, 1000);

        JdbcClient readJdbc = JdbcClient.create(ds);
        Long studentSchoolId = readJdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found."));

        if (!permScope.allowsSchool(studentSchoolId) || !studentScopeService.canView(ds, actorUserId, studentId)) {
            throw new AcademicsAccessDeniedException("You are not authorized to update graduation audit records for this student.");
        }

        runAuditedTransaction(ds, actorUserId, jdbc -> {
            Long existingId = jdbc.sql("""
                    SELECT id
                    FROM dbo.student_graduation_audits
                    WHERE student_id = ? AND cohort_year = ?
                    """)
                    .params(studentId, cohortYear)
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            if (existingId != null) {
                jdbc.sql("""
                        UPDATE dbo.student_graduation_audits
                        SET counselor_status = ?,
                            counselor_note = ?,
                            reviewed_by_user_id = ?,
                            reviewed_at = SYSUTCDATETIME(),
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                nullableText(cleanStatus),
                                nullableText(cleanNote),
                                actorUserId,
                                existingId)
                        .update();
            } else {
                jdbc.sql("""
                        INSERT INTO dbo.student_graduation_audits
                            (student_id, cohort_year, counselor_status, counselor_note,
                             reviewed_by_user_id, reviewed_at)
                        VALUES (?, ?, ?, ?, ?, SYSUTCDATETIME())
                        """)
                        .params(
                                studentId,
                                cohortYear,
                                nullableText(cleanStatus),
                                nullableText(cleanNote),
                                actorUserId)
                        .update();
            }
            return null;
        });
    }

    // ---- CTE CIP/PSN, Dual Enrollment, Early Middle College & Section 21f Virtual -----------------------

    public CteVirtualDashboard loadCteVirtualDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            Long schoolYearId,
            String programType) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_GRADUATION_AUDIT,
                "You are not authorized to access CTE, Dual Enrollment, and Section 21f tracking.");
        if (schoolId != null && !permScope.allowsSchool(schoolId)) {
            throw new AcademicsAccessDeniedException("You are not authorized to view CTE/virtual data for that school.");
        }

        String normalizedProgramFilter = normalizeNullableProgramFilter(programType);
        JdbcClient jdbc = JdbcClient.create(ds);
        List<SchoolOption> schools = loadSchools(jdbc, permScope);
        List<SchoolYearOption> schoolYears = loadSchoolYears(jdbc);
        List<CteDualCourseOption> courses = loadCteDualCourses(jdbc, permScope, schoolId);

        ScopeFilter viewFilter = studentScopeService.viewFilter(ds, actorUserId);
        List<StudentCteDualRow> allEnrollments;
        if (viewFilter.isNone()) {
            allEnrollments = List.of();
        } else {
            StringBuilder sql = new StringBuilder("""
                    SELECT e.id,
                           e.student_id,
                           s.first_name,
                           s.last_name,
                           s.sis_id,
                           e.school_id,
                           sc.name AS school_name,
                           COALESCE(s.grade_level, N'') AS grade_level,
                           e.school_year_id,
                           sy.name AS school_year_name,
                           e.course_id,
                           c.course_code,
                           c.title AS course_title,
                           e.program_type,
                           e.cte_cip_code,
                           e.cte_psn,
                           e.cte_status,
                           e.provider_or_college_name,
                           e.college_credits,
                           e.mentor_name,
                           e.notes,
                           e.credit_designation,
                           e.cte_segments_completed,
                           e.early_middle_college_exempt,
                           e.tuition_billed_cents,
                           e.tuition_cap_cents
                    FROM dbo.student_cte_dual_enrollments AS e
                    JOIN dbo.students AS s ON s.id = e.student_id
                    JOIN dbo.schools AS sc ON sc.id = e.school_id
                    JOIN dbo.school_years AS sy ON sy.id = e.school_year_id
                    LEFT JOIN dbo.courses AS c ON c.id = e.course_id
                    WHERE 1 = 1
                    """);
            List<Object> params = new ArrayList<>();
            if (!viewFilter.isUnrestricted()) {
                sql.append(" AND ").append(viewFilter.sql());
                params.addAll(viewFilter.params());
            }
            if (!permScope.districtWide()) {
                appendInClause(sql, " AND e.school_id", permScope.schoolIds(), params);
            }
            if (schoolId != null) {
                sql.append(" AND e.school_id = ?");
                params.add(schoolId);
            }
            if (schoolYearId != null) {
                sql.append(" AND e.school_year_id = ?");
                params.add(schoolYearId);
            }
            sql.append(" ORDER BY sy.starts_on DESC, sc.name, s.last_name, s.first_name, e.id DESC");

            allEnrollments = jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> {
                        long cid = rs.getLong("course_id");
                        Long courseId = rs.wasNull() ? null : cid;
                        String courseCode = rs.getString("course_code");
                        String courseTitle = rs.getString("course_title");
                        String courseLabel = formatCourseLabel(courseCode, courseTitle);
                        return new StudentCteDualRow(
                                rs.getLong("id"),
                                rs.getLong("student_id"),
                                formatFullName(rs.getString("first_name"), rs.getString("last_name")),
                                rs.getString("sis_id"),
                                rs.getLong("school_id"),
                                rs.getString("school_name"),
                                rs.getString("grade_level"),
                                rs.getLong("school_year_id"),
                                rs.getString("school_year_name"),
                                courseId,
                                courseLabel,
                                rs.getString("program_type"),
                                rs.getString("cte_cip_code"),
                                rs.getString("cte_psn"),
                                rs.getString("cte_status"),
                                rs.getString("provider_or_college_name"),
                                rs.getBigDecimal("college_credits"),
                                rs.getString("mentor_name"),
                                rs.getString("notes"),
                                rs.getString("credit_designation"),
                                rs.getInt("cte_segments_completed"),
                                rs.getBoolean("early_middle_college_exempt"),
                                readNullableInt(rs, "tuition_billed_cents"),
                                readNullableInt(rs, "tuition_cap_cents"));
                    })
                    .list();
        }

        int cteCount = 0;
        int dualEnrollmentCount = 0;
        int virtual21fCount = 0;
        for (StudentCteDualRow row : allEnrollments) {
            switch (row.programType().toLowerCase(Locale.ROOT)) {
                case "cte" -> cteCount++;
                case "dual_enrollment", "early_middle_college" -> dualEnrollmentCount++;
                case "section_21f_virtual" -> virtual21fCount++;
                default -> {
                    // Other program types do not add to summary counters.
                }
            }
        }

        List<StudentCteDualRow> filteredEnrollments = normalizedProgramFilter == null
                ? allEnrollments
                : allEnrollments.stream()
                        .filter(r -> normalizedProgramFilter.equalsIgnoreCase(r.programType()))
                        .toList();

        return new CteVirtualDashboard(
                schools,
                schoolYears,
                courses,
                filteredEnrollments,
                cteCount,
                dualEnrollmentCount,
                virtual21fCount,
                true);
    }

    public CteDualCourseOption updateCourseProgramMetadata(
            DataSource ds,
            long actorUserId,
            long courseId,
            String cteCipCode,
            String ctePsn,
            String deliveryMode,
            String providerName) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_GRADUATION_AUDIT,
                "You are not authorized to update course CTE or delivery metadata.");

        String cleanMode = normalizeDeliveryMode(deliveryMode);
        String cleanCip = validateCteCipCode(cteCipCode);
        String cleanPsn = validateCtePsn(ctePsn);
        String cleanProvider = trimToNull(providerName, 160);

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            ExistingRuleScope courseMeta = jdbc.sql("""
                    SELECT id, school_id
                    FROM dbo.courses
                    WHERE id = ?
                    """)
                    .param(courseId)
                    .query((rs, n) -> {
                        long sid = rs.getLong("school_id");
                        return new ExistingRuleScope(rs.getLong("id"), rs.wasNull() ? null : sid);
                    })
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Course not found."));

            if (courseMeta.schoolId() != null && !permScope.allowsSchool(courseMeta.schoolId())) {
                throw new AcademicsAccessDeniedException("You are not authorized to edit course metadata for that school.");
            }

            jdbc.sql("""
                    UPDATE dbo.courses
                    SET cte_cip_code = ?,
                        cte_psn = ?,
                        delivery_mode = ?,
                        provider_name = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)
                    .params(
                            nullableText(cleanCip),
                            nullableText(cleanPsn),
                            cleanMode,
                            nullableText(cleanProvider),
                            courseId)
                    .update();

            return jdbc.sql("""
                    SELECT id, course_code, title, cte_cip_code, cte_psn, delivery_mode, provider_name, credits
                    FROM dbo.courses
                    WHERE id = ?
                    """)
                    .param(courseId)
                    .query((rs, n) -> new CteDualCourseOption(
                            rs.getLong("id"),
                            rs.getString("course_code"),
                            rs.getString("title"),
                            rs.getString("cte_cip_code"),
                            rs.getString("cte_psn"),
                            rs.getString("delivery_mode"),
                            rs.getString("provider_name"),
                            rs.getBigDecimal("credits")))
                    .single();
        });
    }

    public StudentCteDualRow addStudentCteDualEnrollment(
            DataSource ds,
            long actorUserId,
            CreateCteDualCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_GRADUATION_AUDIT,
                "You are not authorized to record CTE, Dual Enrollment, or Section 21f enrollments.");
        if (!permScope.allowsSchool(cmd.schoolId())) {
            throw new AcademicsAccessDeniedException("You are not authorized to record enrollments for that school.");
        }

        String programType = normalizeRequiredProgramType(cmd.programType());
        String explicitCteStatus = normalizeNullableCteStatus(cmd.cteStatus());
        String creditDesignation = normalizeCreditDesignation(cmd.creditDesignation());
        int cteSegmentsCompleted = validateCteSegmentsCompleted(cmd.cteSegmentsCompleted());
        boolean earlyMiddleCollegeExempt = cmd.earlyMiddleCollegeExempt();
        Integer tuitionBilledCents = validateNonNegativeCents(cmd.tuitionBilledCents(), "Tuition billed");
        Integer tuitionCapCents = validateNonNegativeCents(cmd.tuitionCapCents(), "Tuition cap");
        String cteStatus = "cte".equals(programType)
                ? classifyCteStatus(cteSegmentsCompleted, explicitCteStatus)
                : explicitCteStatus;

        BigDecimal collegeCredits = null;
        if (cmd.collegeCredits() != null) {
            collegeCredits = cmd.collegeCredits().setScale(2, RoundingMode.HALF_UP);
            if (collegeCredits.compareTo(BigDecimal.ZERO) < 0 || collegeCredits.compareTo(MAX_COLLEGE_CREDITS) > 0) {
                throw new IllegalArgumentException("College credits must be between 0.00 and 120.00.");
            }
        }
        String initialCip = validateCteCipCode(cmd.cteCipCode());
        String initialPsn = validateCtePsn(cmd.ctePsn());
        String initialProvider = trimToNull(cmd.providerOrCollegeName(), 160);
        String cleanMentor = trimToNull(cmd.mentorName(), 120);
        String cleanNotes = trimToNull(cmd.notes(), 500);
        BigDecimal finalCollegeCredits = collegeCredits;

        JdbcClient readJdbc = JdbcClient.create(ds);
        Long studentSchoolId = readJdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(cmd.studentId())
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found."));
        if (!permScope.allowsSchool(studentSchoolId) || !studentScopeService.canView(ds, actorUserId, cmd.studentId())) {
            throw new AcademicsAccessDeniedException("You are not authorized to record program enrollments for this student.");
        }

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            ensureSchoolExists(jdbc, cmd.schoolId(), "School not found.");
            ensureSchoolYearExists(jdbc, cmd.schoolYearId(), "School year not found.");

            // MCL 388.513: enforce Michigan's 10-course lifetime Dual Enrollment cap unless Early Middle College exempt.
            if ("dual_enrollment".equals(programType) && !earlyMiddleCollegeExempt) {
                Integer existingDualCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.student_cte_dual_enrollments
                        WHERE student_id = ?
                          AND program_type COLLATE DATABASE_DEFAULT = N'dual_enrollment'
                          AND early_middle_college_exempt = 0
                        """)
                        .param(cmd.studentId())
                        .query(Integer.class)
                        .single();
                if (existingDualCount != null && existingDualCount >= DUAL_ENROLLMENT_LIFETIME_COURSE_CAP) {
                    throw new IllegalStateException(
                            "Student has reached Michigan's 10-course lifetime Dual Enrollment cap (MCL 388.513); "
                                    + "an Early Middle College exemption is required for additional courses.");
                }
            }

            String resolvedCip = initialCip;
            String resolvedPsn = initialPsn;
            String resolvedProvider = initialProvider;

            if (cmd.courseId() != null) {
                record CourseDefaults(String cip, String psn, String provider) {}
                CourseDefaults defaults = jdbc.sql("""
                        SELECT cte_cip_code, cte_psn, provider_name
                        FROM dbo.courses
                        WHERE id = ?
                        """)
                        .param(cmd.courseId())
                        .query((rs, n) -> new CourseDefaults(
                                rs.getString("cte_cip_code"),
                                rs.getString("cte_psn"),
                                rs.getString("provider_name")))
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException("Course not found."));
                if (resolvedCip == null) {
                    resolvedCip = validateCteCipCode(defaults.cip());
                }
                if (resolvedPsn == null) {
                    resolvedPsn = validateCtePsn(defaults.psn());
                }
                if (resolvedProvider == null) {
                    resolvedProvider = trimToNull(defaults.provider(), 160);
                }
            }

            long enrollmentId = jdbc.sql("""
                    INSERT INTO dbo.student_cte_dual_enrollments
                        (student_id, school_id, school_year_id, course_id, program_type,
                         cte_cip_code, cte_psn, cte_status, provider_or_college_name,
                         college_credits, mentor_name, notes,
                         credit_designation, cte_segments_completed, early_middle_college_exempt,
                         tuition_billed_cents, tuition_cap_cents, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            cmd.studentId(),
                            cmd.schoolId(),
                            cmd.schoolYearId(),
                            nullableBigint(cmd.courseId()),
                            programType,
                            nullableText(resolvedCip),
                            nullableText(resolvedPsn),
                            nullableText(cteStatus),
                            nullableText(resolvedProvider),
                            nullableDecimal(finalCollegeCredits),
                            nullableText(cleanMentor),
                            nullableText(cleanNotes),
                            creditDesignation,
                            cteSegmentsCompleted,
                            earlyMiddleCollegeExempt ? 1 : 0,
                            nullableInteger(tuitionBilledCents),
                            nullableInteger(tuitionCapCents),
                            actorUserId)
                    .query(Long.class)
                    .single();

            return jdbc.sql("""
                    SELECT e.id,
                           e.student_id,
                           s.first_name,
                           s.last_name,
                           s.sis_id,
                           e.school_id,
                           sc.name AS school_name,
                           COALESCE(s.grade_level, N'') AS grade_level,
                           e.school_year_id,
                           sy.name AS school_year_name,
                           e.course_id,
                           c.course_code,
                           c.title AS course_title,
                           e.program_type,
                           e.cte_cip_code,
                           e.cte_psn,
                           e.cte_status,
                           e.provider_or_college_name,
                           e.college_credits,
                           e.mentor_name,
                           e.notes,
                           e.credit_designation,
                           e.cte_segments_completed,
                           e.early_middle_college_exempt,
                           e.tuition_billed_cents,
                           e.tuition_cap_cents
                    FROM dbo.student_cte_dual_enrollments AS e
                    JOIN dbo.students AS s ON s.id = e.student_id
                    JOIN dbo.schools AS sc ON sc.id = e.school_id
                    JOIN dbo.school_years AS sy ON sy.id = e.school_year_id
                    LEFT JOIN dbo.courses AS c ON c.id = e.course_id
                    WHERE e.id = ?
                    """)
                    .param(enrollmentId)
                    .query((rs, n) -> {
                        long cid = rs.getLong("course_id");
                        Long courseId = rs.wasNull() ? null : cid;
                        return new StudentCteDualRow(
                                rs.getLong("id"),
                                rs.getLong("student_id"),
                                formatFullName(rs.getString("first_name"), rs.getString("last_name")),
                                rs.getString("sis_id"),
                                rs.getLong("school_id"),
                                rs.getString("school_name"),
                                rs.getString("grade_level"),
                                rs.getLong("school_year_id"),
                                rs.getString("school_year_name"),
                                courseId,
                                formatCourseLabel(rs.getString("course_code"), rs.getString("course_title")),
                                rs.getString("program_type"),
                                rs.getString("cte_cip_code"),
                                rs.getString("cte_psn"),
                                rs.getString("cte_status"),
                                rs.getString("provider_or_college_name"),
                                rs.getBigDecimal("college_credits"),
                                rs.getString("mentor_name"),
                                rs.getString("notes"),
                                rs.getString("credit_designation"),
                                rs.getInt("cte_segments_completed"),
                                rs.getBoolean("early_middle_college_exempt"),
                                readNullableInt(rs, "tuition_billed_cents"),
                                readNullableInt(rs, "tuition_cap_cents"));
                    })
                    .single();
        });
    }

    // ---- Online Course Requests (Staff Dashboard & Student/Family Portal) -------------------------------

    public CourseRequestsDashboard loadCourseRequestsDashboard(
            DataSource ds,
            long actorUserId,
            Long schoolId,
            Long targetSchoolYearId) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_COURSE_REQUESTS_PORTAL,
                "You are not authorized to access Online Course Requests.");
        if (schoolId != null && !permScope.allowsSchool(schoolId)) {
            throw new AcademicsAccessDeniedException("You are not authorized to view course requests for that school.");
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock);
        List<SchoolOption> schools = loadSchools(jdbc, permScope);
        List<SchoolYearOption> schoolYears = loadSchoolYears(jdbc);

        // Request periods configured for schools in scope.
        StringBuilder winSql = new StringBuilder("""
                SELECT w.id,
                       w.school_id,
                       sc.name AS school_name,
                       w.target_school_year_id,
                       sy.name AS target_school_year_name,
                       w.opens_on,
                       w.closes_on,
                       w.min_requests,
                       w.max_requests,
                       w.portal_enabled,
                       w.instructions
                FROM dbo.course_request_windows AS w
                JOIN dbo.schools AS sc ON sc.id = w.school_id
                JOIN dbo.school_years AS sy ON sy.id = w.target_school_year_id
                WHERE 1 = 1
                """);
        List<Object> winParams = new ArrayList<>();
        if (!permScope.districtWide()) {
            appendInClause(winSql, " AND w.school_id", permScope.schoolIds(), winParams);
        }
        if (schoolId != null) {
            winSql.append(" AND w.school_id = ?");
            winParams.add(schoolId);
        }
        if (targetSchoolYearId != null) {
            winSql.append(" AND w.target_school_year_id = ?");
            winParams.add(targetSchoolYearId);
        }
        winSql.append(" ORDER BY sy.starts_on DESC, sc.name, w.id DESC");

        List<CourseRequestWindowView> windowList = jdbc.sql(winSql.toString())
                .params(winParams)
                .query((rs, n) -> mapWindowView(rs, today))
                .list();

        // Course demand summary aggregated across active requests.
        StringBuilder demandSql = new StringBuilder("""
                SELECT c.id AS course_id,
                       c.course_code,
                       c.title,
                       COALESCE(c.department, N'') AS department,
                       c.credits,
                       SUM(CASE WHEN cr.priority COLLATE DATABASE_DEFAULT = N'primary' THEN 1 ELSE 0 END) AS primary_requests,
                       SUM(CASE WHEN cr.priority COLLATE DATABASE_DEFAULT = N'alternate' THEN 1 ELSE 0 END) AS alternate_requests,
                       COUNT(*) AS total_requests
                FROM dbo.course_requests AS cr
                JOIN dbo.courses AS c ON c.id = cr.course_id
                WHERE cr.request_status COLLATE DATABASE_DEFAULT = N'active'
                """);
        List<Object> demandParams = new ArrayList<>();
        if (!permScope.districtWide()) {
            appendInClause(demandSql, " AND cr.school_id", permScope.schoolIds(), demandParams);
        }
        if (schoolId != null) {
            demandSql.append(" AND cr.school_id = ?");
            demandParams.add(schoolId);
        }
        if (targetSchoolYearId != null) {
            demandSql.append(" AND cr.school_year_id = ?");
            demandParams.add(targetSchoolYearId);
        }
        demandSql.append(" GROUP BY c.id, c.course_code, c.title, COALESCE(c.department, N''), c.credits")
                .append(" ORDER BY COUNT(*) DESC, c.course_code ASC");

        List<CourseDemandSummaryRow> demandSummary = jdbc.sql(demandSql.toString())
                .params(demandParams)
                .query((rs, n) -> new CourseDemandSummaryRow(
                        rs.getLong("course_id"),
                        rs.getString("course_code"),
                        rs.getString("title"),
                        rs.getString("department"),
                        rs.getBigDecimal("credits"),
                        rs.getInt("primary_requests"),
                        rs.getInt("alternate_requests"),
                        rs.getInt("total_requests")))
                .list();

        // Recent active requests.
        StringBuilder reqSql = new StringBuilder("""
                SELECT TOP (200)
                       cr.id,
                       cr.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       COALESCE(s.grade_level, N'') AS grade_level,
                       cr.course_id,
                       c.course_code,
                       c.title AS course_title,
                       cr.priority,
                       cr.notes,
                       cr.created_at
                FROM dbo.course_requests AS cr
                JOIN dbo.students AS s ON s.id = cr.student_id
                JOIN dbo.courses AS c ON c.id = cr.course_id
                WHERE cr.request_status COLLATE DATABASE_DEFAULT = N'active'
                """);
        List<Object> reqParams = new ArrayList<>();
        if (!permScope.districtWide()) {
            appendInClause(reqSql, " AND cr.school_id", permScope.schoolIds(), reqParams);
        }
        if (schoolId != null) {
            reqSql.append(" AND cr.school_id = ?");
            reqParams.add(schoolId);
        }
        if (targetSchoolYearId != null) {
            reqSql.append(" AND cr.school_year_id = ?");
            reqParams.add(targetSchoolYearId);
        }
        reqSql.append(" ORDER BY cr.created_at DESC, cr.id DESC");

        List<StudentCourseRequestRow> recentRequests = jdbc.sql(reqSql.toString())
                .params(reqParams)
                .query((rs, n) -> mapStudentRequestRow(rs))
                .list();

        // Totals (exact counts over all matching active requests, not capped at TOP 200).
        StringBuilder totSql = new StringBuilder("""
                SELECT COUNT(*) AS total_active,
                       COUNT(DISTINCT cr.student_id) AS unique_students
                FROM dbo.course_requests AS cr
                WHERE cr.request_status COLLATE DATABASE_DEFAULT = N'active'
                """);
        List<Object> totParams = new ArrayList<>();
        if (!permScope.districtWide()) {
            appendInClause(totSql, " AND cr.school_id", permScope.schoolIds(), totParams);
        }
        if (schoolId != null) {
            totSql.append(" AND cr.school_id = ?");
            totParams.add(schoolId);
        }
        if (targetSchoolYearId != null) {
            totSql.append(" AND cr.school_year_id = ?");
            totParams.add(targetSchoolYearId);
        }

        record Totals(int totalActive, int uniqueStudents) {}
        Totals totals = jdbc.sql(totSql.toString())
                .params(totParams)
                .query((rs, n) -> new Totals(rs.getInt("total_active"), rs.getInt("unique_students")))
                .single();

        return new CourseRequestsDashboard(
                schools,
                schoolYears,
                windowList,
                demandSummary,
                recentRequests,
                totals.totalActive(),
                totals.uniqueStudents(),
                true);
    }

    public CourseRequestWindowView saveCourseRequestWindow(
            DataSource ds,
            long actorUserId,
            SaveCourseRequestWindowCommand cmd) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(cmd, "cmd");
        PermissionScope permScope = requireScope(ds, actorUserId, AcademicsModels.PERM_COURSE_REQUESTS_PORTAL,
                "You are not authorized to configure course request periods.");
        if (!permScope.allowsSchool(cmd.schoolId())) {
            throw new AcademicsAccessDeniedException("You are not authorized to configure course requests for that school.");
        }
        if (cmd.opensOn() == null || cmd.closesOn() == null) {
            throw new IllegalArgumentException("Opening and closing dates are required.");
        }
        if (cmd.closesOn().isBefore(cmd.opensOn())) {
            throw new IllegalArgumentException("Closing date cannot be earlier than opening date.");
        }
        if (cmd.minRequests() < 0 || cmd.maxRequests() < cmd.minRequests() || cmd.maxRequests() > 20) {
            throw new IllegalArgumentException("Request bounds must satisfy 0 <= min <= max <= 20.");
        }

        String cleanInstructions = trimToNull(cmd.instructions(), 1000);
        LocalDate today = LocalDate.now(clock);

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            ensureSchoolExists(jdbc, cmd.schoolId(), "School not found.");
            ensureSchoolYearExists(jdbc, cmd.targetSchoolYearId(), "Target school year not found.");

            Long existingId = jdbc.sql("""
                    SELECT id
                    FROM dbo.course_request_windows
                    WHERE school_id = ? AND target_school_year_id = ?
                    """)
                    .params(cmd.schoolId(), cmd.targetSchoolYearId())
                    .query(Long.class)
                    .optional()
                    .orElse(null);

            long windowId;
            if (existingId != null) {
                jdbc.sql("""
                        UPDATE dbo.course_request_windows
                        SET opens_on = ?,
                            closes_on = ?,
                            min_requests = ?,
                            max_requests = ?,
                            portal_enabled = ?,
                            instructions = ?,
                            updated_by_user_id = ?,
                            updated_at = SYSUTCDATETIME()
                        WHERE id = ?
                        """)
                        .params(
                                Date.valueOf(cmd.opensOn()),
                                Date.valueOf(cmd.closesOn()),
                                cmd.minRequests(),
                                cmd.maxRequests(),
                                cmd.portalEnabled() ? 1 : 0,
                                nullableText(cleanInstructions),
                                actorUserId,
                                existingId)
                        .update();
                windowId = existingId;
            } else {
                windowId = jdbc.sql("""
                        INSERT INTO dbo.course_request_windows
                            (school_id, target_school_year_id, opens_on, closes_on,
                             min_requests, max_requests, portal_enabled, instructions, updated_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                        .params(
                                cmd.schoolId(),
                                cmd.targetSchoolYearId(),
                                Date.valueOf(cmd.opensOn()),
                                Date.valueOf(cmd.closesOn()),
                                cmd.minRequests(),
                                cmd.maxRequests(),
                                cmd.portalEnabled() ? 1 : 0,
                                nullableText(cleanInstructions),
                                actorUserId)
                        .query(Long.class)
                        .single();
            }

            return jdbc.sql("""
                    SELECT w.id,
                           w.school_id,
                           sc.name AS school_name,
                           w.target_school_year_id,
                           sy.name AS target_school_year_name,
                           w.opens_on,
                           w.closes_on,
                           w.min_requests,
                           w.max_requests,
                           w.portal_enabled,
                           w.instructions
                    FROM dbo.course_request_windows AS w
                    JOIN dbo.schools AS sc ON sc.id = w.school_id
                    JOIN dbo.school_years AS sy ON sy.id = w.target_school_year_id
                    WHERE w.id = ?
                    """)
                    .param(windowId)
                    .query((rs, n) -> mapWindowView(rs, today))
                    .single();
        });
    }

    public PortalCourseRequestView loadPortalCourseRequests(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        LocalDate today = LocalDate.now(clock);

        Long schoolId = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found."));

        CourseRequestWindowView openWindow = findOpenPortalWindow(jdbc, schoolId, today);
        if (openWindow == null) {
            return new PortalCourseRequestView(false, null, List.of(), List.of());
        }

        List<StudentCourseRequestRow> studentRequests = jdbc.sql("""
                SELECT cr.id,
                       cr.student_id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       COALESCE(s.grade_level, N'') AS grade_level,
                       cr.course_id,
                       c.course_code,
                       c.title AS course_title,
                       cr.priority,
                       cr.notes,
                       cr.created_at
                FROM dbo.course_requests AS cr
                JOIN dbo.students AS s ON s.id = cr.student_id
                JOIN dbo.courses AS c ON c.id = cr.course_id
                WHERE cr.student_id = ?
                  AND cr.school_year_id = ?
                  AND cr.request_status COLLATE DATABASE_DEFAULT = N'active'
                ORDER BY CASE WHEN cr.priority COLLATE DATABASE_DEFAULT = N'primary' THEN 0 ELSE 1 END,
                         c.course_code ASC, cr.id ASC
                """)
                .params(studentId, openWindow.targetSchoolYearId())
                .query((rs, n) -> mapStudentRequestRow(rs))
                .list();

        Map<Long, String> requestedPriorityByCourse = new HashMap<>();
        for (StudentCourseRequestRow req : studentRequests) {
            requestedPriorityByCourse.put(req.courseId(), req.priority());
        }

        List<PortalCourseCatalogItem> availableCourses = jdbc.sql("""
                SELECT c.id,
                       c.course_code,
                       c.title,
                       COALESCE(c.department, N'') AS department,
                       c.credits,
                       c.delivery_mode
                FROM dbo.courses AS c
                WHERE c.active = 1
                  AND (c.school_id IS NULL OR c.school_id = ?)
                ORDER BY COALESCE(c.department, N'ZZZ'), c.course_code, c.id
                """)
                .param(schoolId)
                .query((rs, n) -> {
                    long cid = rs.getLong("id");
                    String priority = requestedPriorityByCourse.get(cid);
                    return new PortalCourseCatalogItem(
                            cid,
                            rs.getString("course_code"),
                            rs.getString("title"),
                            rs.getString("department"),
                            rs.getBigDecimal("credits"),
                            rs.getString("delivery_mode"),
                            priority != null,
                            priority);
                })
                .list();

        return new PortalCourseRequestView(true, openWindow, availableCourses, studentRequests);
    }

    public StudentCourseRequestRow submitPortalCourseRequest(
            DataSource ds,
            long actorUserId,
            long studentId,
            long courseId,
            String priority,
            String notes) {
        Objects.requireNonNull(ds, "ds");
        String normalizedPriority = normalizeRequestPriority(priority);
        String cleanNotes = trimToNull(notes, 400);
        LocalDate today = LocalDate.now(clock);

        return runAuditedTransaction(ds, actorUserId, jdbc -> {
            Long schoolId = jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                    .param(studentId)
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new IllegalArgumentException("Student not found."));

            CourseRequestWindowView openWindow = findOpenPortalWindow(jdbc, schoolId, today);
            if (openWindow == null) {
                throw new IllegalStateException("Online course requests are not currently open for this school.");
            }

            long matchingCourses = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.courses
                    WHERE id = ?
                      AND active = 1
                      AND (school_id IS NULL OR school_id = ?)
                    """)
                    .params(courseId, schoolId)
                    .query(Long.class)
                    .single();
            if (matchingCourses == 0) {
                throw new IllegalArgumentException("Course is not available for request at this school.");
            }

            long alreadyRequested = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.course_requests
                    WHERE student_id = ?
                      AND school_year_id = ?
                      AND course_id = ?
                      AND request_status COLLATE DATABASE_DEFAULT = N'active'
                    """)
                    .params(studentId, openWindow.targetSchoolYearId(), courseId)
                    .query(Long.class)
                    .single();
            if (alreadyRequested > 0) {
                throw new IllegalArgumentException("This course has already been requested.");
            }

            int activeCount = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM dbo.course_requests
                    WHERE student_id = ?
                      AND school_year_id = ?
                      AND request_status COLLATE DATABASE_DEFAULT = N'active'
                    """)
                    .params(studentId, openWindow.targetSchoolYearId())
                    .query(Integer.class)
                    .single();
            if (activeCount >= openWindow.maxRequests()) {
                throw new IllegalStateException(
                        "Maximum course request limit (" + openWindow.maxRequests() + ") has been reached.");
            }

            long requestId = jdbc.sql("""
                    INSERT INTO dbo.course_requests
                        (school_id, school_year_id, student_id, course_id, priority,
                         request_status, notes, requested_by_user_id)
                    VALUES (?, ?, ?, ?, ?, N'active', ?, ?);
                    SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                    """)
                    .params(
                            schoolId,
                            openWindow.targetSchoolYearId(),
                            studentId,
                            courseId,
                            normalizedPriority,
                            nullableText(cleanNotes),
                            actorUserId)
                    .query(Long.class)
                    .single();

            return jdbc.sql("""
                    SELECT cr.id,
                           cr.student_id,
                           s.first_name,
                           s.last_name,
                           s.sis_id,
                           COALESCE(s.grade_level, N'') AS grade_level,
                           cr.course_id,
                           c.course_code,
                           c.title AS course_title,
                           cr.priority,
                           cr.notes,
                           cr.created_at
                    FROM dbo.course_requests AS cr
                    JOIN dbo.students AS s ON s.id = cr.student_id
                    JOIN dbo.courses AS c ON c.id = cr.course_id
                    WHERE cr.id = ?
                    """)
                    .param(requestId)
                    .query((rs, n) -> mapStudentRequestRow(rs))
                    .single();
        });
    }

    public void withdrawPortalCourseRequest(
            DataSource ds,
            long actorUserId,
            long studentId,
            long requestId) {
        Objects.requireNonNull(ds, "ds");

        runAuditedTransaction(ds, actorUserId, jdbc -> {
            int updated = jdbc.sql("""
                    UPDATE dbo.course_requests
                    SET request_status = N'withdrawn',
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                      AND student_id = ?
                      AND request_status COLLATE DATABASE_DEFAULT = N'active'
                    """)
                    .params(requestId, studentId)
                    .update();
            if (updated == 0) {
                throw new IllegalArgumentException("Active course request not found for student.");
            }
            return null;
        });
    }

    // ---- Internal Helpers & Queries ---------------------------------------------------------------------

    private record PermissionScope(boolean districtWide, Set<Long> schoolIds) {
        boolean isNone() {
            return !districtWide && schoolIds.isEmpty();
        }

        boolean allowsSchool(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    private record ExistingRuleScope(long id, Long schoolId) {}

    private record ScopedStudent(
            long id,
            String firstName,
            String lastName,
            String sisId,
            long schoolId,
            String schoolName,
            String gradeLevel,
            String status,
            Integer graduationCohortYear) {

        String fullName() {
            return formatFullName(firstName, lastName);
        }
    }

    private record StudentAcademicMetrics(
            int entryCount,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            BigDecimal unweightedGpa,
            BigDecimal weightedGpa,
            Set<String> letterGrades) {

        static final StudentAcademicMetrics EMPTY =
                new StudentAcademicMetrics(0, ZERO_CREDITS, ZERO_CREDITS, ZERO_GPA, ZERO_GPA, Set.of());
    }

    private record RawTranscriptRow(
            long id,
            long studentId,
            String courseCode,
            String courseTitle,
            String effectiveSubjectArea,
            String effectiveSubRequirement,
            String letterGrade,
            BigDecimal creditsAttempted,
            BigDecimal creditsEarned,
            BigDecimal gpaPoints,
            BigDecimal weightedGpaPoints,
            String courseLevel,
            boolean retakeExcluded,
            Instant postedAt) {}

    private record DistrictGradRequirementPolicy(
            int cohortYearFrom,
            BigDecimal personalFinanceCredits,
            String substitutionArea) {}

    private record CounselorAuditOverride(
            int cohortYear,
            String counselorStatus,
            String counselorNote) {}

    private PermissionScope resolvePermissionScope(DataSource ds, long actorUserId, String permissionKey) {
        if (actorUserId <= 0) {
            return new PermissionScope(false, Set.of());
        }
        List<Long> schoolIds = JdbcClient.create(ds).sql("""
                SELECT ura.school_id
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.users AS u ON u.id = ura.user_id
                JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                  AND u.status COLLATE DATABASE_DEFAULT = N'active'
                  AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                """)
                .params(actorUserId, permissionKey)
                .query((rs, n) -> {
                    long sid = rs.getLong("school_id");
                    return rs.wasNull() ? null : sid;
                })
                .list();

        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        for (Long sid : schoolIds) {
            if (sid == null) {
                districtWide = true;
            } else {
                schools.add(sid);
            }
        }
        return new PermissionScope(districtWide, Set.copyOf(schools));
    }

    private PermissionScope requireScope(DataSource ds, long actorUserId, String permissionKey, String message) {
        PermissionScope scope = resolvePermissionScope(ds, actorUserId, permissionKey);
        if (scope.isNone()) {
            throw new AcademicsAccessDeniedException(message);
        }
        return scope;
    }

    private List<SchoolOption> loadSchools(JdbcClient jdbc, PermissionScope scope) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, COALESCE(state_school_code, N'') AS code, name
                FROM dbo.schools
                WHERE active = 1
                """);
        List<Object> params = new ArrayList<>();
        if (!scope.districtWide()) {
            appendInClause(sql, " AND id", scope.schoolIds(), params);
        }
        sql.append(" ORDER BY name, id");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new SchoolOption(rs.getLong("id"), rs.getString("code"), rs.getString("name")))
                .list();
    }

    private List<SchoolYearOption> loadSchoolYears(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT id, name, starts_on, ends_on, is_current
                FROM dbo.school_years
                ORDER BY starts_on DESC, id DESC
                """)
                .query((rs, n) -> new SchoolYearOption(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getDate("starts_on").toLocalDate(),
                        rs.getDate("ends_on").toLocalDate(),
                        rs.getBoolean("is_current")))
                .list();
    }

    private List<HonorRollRuleView> loadHonorRollRules(JdbcClient jdbc, PermissionScope scope, Long schoolId) {
        StringBuilder sql = new StringBuilder("""
                SELECT r.id,
                       r.school_id,
                       COALESCE(sc.name, N'District-Wide') AS school_name,
                       r.tier_name,
                       r.rank_priority,
                       r.gpa_basis,
                       r.min_gpa,
                       r.min_credits_attempted,
                       r.disqualifying_grades_json,
                       r.active
                FROM dbo.honor_roll_rules AS r
                LEFT JOIN dbo.schools AS sc ON sc.id = r.school_id
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolId != null) {
            sql.append(" AND (r.school_id IS NULL OR r.school_id = ?)");
            params.add(schoolId);
        } else if (!scope.districtWide()) {
            sql.append(" AND (r.school_id IS NULL");
            if (!scope.schoolIds().isEmpty()) {
                sql.append(" OR r.school_id IN (");
                boolean first = true;
                for (Long sid : scope.schoolIds()) {
                    if (!first) {
                        sql.append(", ");
                    }
                    sql.append("?");
                    params.add(sid);
                    first = false;
                }
                sql.append(")");
            }
            sql.append(")");
        }
        sql.append(" ORDER BY r.rank_priority ASC, CASE WHEN r.school_id IS NOT NULL THEN 0 ELSE 1 END, r.id ASC");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapHonorRollRule(rs))
                .list();
    }

    private HonorRollRuleView loadHonorRollRuleById(JdbcClient jdbc, long ruleId) {
        return jdbc.sql("""
                SELECT r.id,
                       r.school_id,
                       COALESCE(sc.name, N'District-Wide') AS school_name,
                       r.tier_name,
                       r.rank_priority,
                       r.gpa_basis,
                       r.min_gpa,
                       r.min_credits_attempted,
                       r.disqualifying_grades_json,
                       r.active
                FROM dbo.honor_roll_rules AS r
                LEFT JOIN dbo.schools AS sc ON sc.id = r.school_id
                WHERE r.id = ?
                """)
                .param(ruleId)
                .query((rs, n) -> mapHonorRollRule(rs))
                .single();
    }

    private static HonorRollRuleView mapHonorRollRule(java.sql.ResultSet rs) throws SQLException {
        long sid = rs.getLong("school_id");
        Long schoolId = rs.wasNull() ? null : sid;
        return new HonorRollRuleView(
                rs.getLong("id"),
                schoolId,
                rs.getString("school_name"),
                rs.getString("tier_name"),
                rs.getInt("rank_priority"),
                rs.getString("gpa_basis"),
                rs.getBigDecimal("min_gpa").setScale(3, RoundingMode.HALF_UP),
                rs.getBigDecimal("min_credits_attempted").setScale(2, RoundingMode.HALF_UP),
                parseDisqualifyingJson(rs.getString("disqualifying_grades_json")),
                rs.getBoolean("active"));
    }

    private static HonorRollRuleView findHighestQualifiedRule(
            List<HonorRollRuleView> activeRules,
            long studentSchoolId,
            StudentAcademicMetrics metrics) {
        for (HonorRollRuleView rule : activeRules) {
            if (rule.schoolId() != null && rule.schoolId().longValue() != studentSchoolId) {
                continue;
            }
            BigDecimal basisGpa = "weighted".equalsIgnoreCase(rule.gpaBasis())
                    ? metrics.weightedGpa()
                    : metrics.unweightedGpa();
            if (basisGpa.compareTo(rule.minGpa()) < 0) {
                continue;
            }
            if (metrics.creditsAttempted().compareTo(rule.minCreditsAttempted()) < 0) {
                continue;
            }
            boolean disqualified = false;
            for (String badGrade : rule.disqualifyingGrades()) {
                if (metrics.letterGrades().contains(badGrade.toUpperCase(Locale.ROOT))) {
                    disqualified = true;
                    break;
                }
            }
            if (!disqualified) {
                return rule;
            }
        }
        return null;
    }

    private List<ScopedStudent> loadScopedStudents(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            PermissionScope permScope,
            Long schoolId,
            String gradeLevel,
            boolean includeGraduated) {
        ScopeFilter viewFilter = studentScopeService.viewFilter(ds, actorUserId);
        if (viewFilter.isNone()) {
            return List.of();
        }

        StringBuilder sql = new StringBuilder("""
                SELECT s.id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       s.school_id,
                       sc.name AS school_name,
                       COALESCE(s.grade_level, N'') AS grade_level,
                       s.status,
                       s.graduation_cohort_year
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.merged_into_student_id IS NULL
                """);
        List<Object> params = new ArrayList<>();
        if (includeGraduated) {
            sql.append(" AND s.status COLLATE DATABASE_DEFAULT IN (N'active', N'graduated')");
        } else {
            sql.append(" AND s.status COLLATE DATABASE_DEFAULT = N'active'");
        }
        if (!viewFilter.isUnrestricted()) {
            sql.append(" AND ").append(viewFilter.sql());
            params.addAll(viewFilter.params());
        }
        if (!permScope.districtWide()) {
            appendInClause(sql, " AND s.school_id", permScope.schoolIds(), params);
        }
        if (schoolId != null) {
            sql.append(" AND s.school_id = ?");
            params.add(schoolId);
        }
        List<String> gradeVariants = gradeQueryVariants(gradeLevel);
        if (!gradeVariants.isEmpty()) {
            appendStringInClause(sql, " AND s.grade_level COLLATE DATABASE_DEFAULT", gradeVariants, params);
        }
        sql.append(" ORDER BY sc.name, s.last_name, s.first_name, s.id");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapScopedStudent(rs))
                .list();
    }

    private List<ScopedStudent> loadScopedHighSchoolStudents(
            DataSource ds,
            JdbcClient jdbc,
            long actorUserId,
            PermissionScope permScope,
            Long schoolId) {
        ScopeFilter viewFilter = studentScopeService.viewFilter(ds, actorUserId);
        if (viewFilter.isNone()) {
            return List.of();
        }

        StringBuilder sql = new StringBuilder("""
                SELECT s.id,
                       s.first_name,
                       s.last_name,
                       s.sis_id,
                       s.school_id,
                       sc.name AS school_name,
                       COALESCE(s.grade_level, N'') AS grade_level,
                       s.status,
                       s.graduation_cohort_year
                FROM dbo.students AS s
                JOIN dbo.schools AS sc ON sc.id = s.school_id
                WHERE s.merged_into_student_id IS NULL
                  AND s.status COLLATE DATABASE_DEFAULT IN (N'active', N'graduated')
                """);
        List<Object> params = new ArrayList<>();
        if (!viewFilter.isUnrestricted()) {
            sql.append(" AND ").append(viewFilter.sql());
            params.addAll(viewFilter.params());
        }
        if (!permScope.districtWide()) {
            appendInClause(sql, " AND s.school_id", permScope.schoolIds(), params);
        }
        if (schoolId != null) {
            sql.append(" AND s.school_id = ?");
            params.add(schoolId);
        }
        appendStringInClause(sql, " AND s.grade_level COLLATE DATABASE_DEFAULT", HIGH_SCHOOL_GRADE_TOKENS, params);
        sql.append(" ORDER BY sc.name, s.last_name, s.first_name, s.id");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> mapScopedStudent(rs))
                .list();
    }

    private static ScopedStudent mapScopedStudent(java.sql.ResultSet rs) throws SQLException {
        int cohort = rs.getInt("graduation_cohort_year");
        Integer cohortYear = rs.wasNull() ? null : cohort;
        return new ScopedStudent(
                rs.getLong("id"),
                rs.getString("first_name"),
                rs.getString("last_name"),
                rs.getString("sis_id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getString("grade_level"),
                rs.getString("status"),
                cohortYear);
    }

    private Map<Long, StudentAcademicMetrics> loadTranscriptMetrics(JdbcClient jdbc, List<ScopedStudent> students) {
        if (students.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = students.stream().map(ScopedStudent::id).toList();
        Map<Long, List<RawTranscriptRow>> byStudent = loadRawTranscriptsByIds(jdbc, ids);
        Map<Long, StudentAcademicMetrics> result = new HashMap<>(byStudent.size());

        for (Map.Entry<Long, List<RawTranscriptRow>> entry : byStudent.entrySet()) {
            int count = 0;
            BigDecimal creditsAttempted = ZERO_CREDITS;
            BigDecimal creditsEarned = ZERO_CREDITS;
            BigDecimal gpaDenom = ZERO_CREDITS;
            BigDecimal unwNum = BigDecimal.ZERO;
            BigDecimal wNum = BigDecimal.ZERO;
            Set<String> grades = new HashSet<>();

            for (RawTranscriptRow row : entry.getValue()) {
                if (row.retakeExcluded()) {
                    continue;
                }
                count++;
                BigDecimal att = row.creditsAttempted() == null ? ZERO_CREDITS : row.creditsAttempted();
                BigDecimal earn = row.creditsEarned() == null ? ZERO_CREDITS : row.creditsEarned();
                BigDecimal pts = row.gpaPoints() == null ? ZERO_GPA : row.gpaPoints();
                BigDecimal wPts = row.weightedGpaPoints() == null ? pts : row.weightedGpaPoints();

                creditsAttempted = creditsAttempted.add(att);
                creditsEarned = creditsEarned.add(earn);
                if (att.signum() > 0) {
                    gpaDenom = gpaDenom.add(att);
                    unwNum = unwNum.add(pts.multiply(att));
                    wNum = wNum.add(wPts.multiply(att));
                }
                if (row.letterGrade() != null && !row.letterGrade().isBlank()) {
                    grades.add(row.letterGrade().strip().toUpperCase(Locale.ROOT));
                }
            }

            BigDecimal unweightedGpa = gpaDenom.signum() > 0
                    ? unwNum.divide(gpaDenom, 3, RoundingMode.HALF_UP)
                    : ZERO_GPA;
            BigDecimal weightedGpa = gpaDenom.signum() > 0
                    ? wNum.divide(gpaDenom, 3, RoundingMode.HALF_UP)
                    : ZERO_GPA;

            result.put(entry.getKey(), new StudentAcademicMetrics(
                    count,
                    creditsAttempted.setScale(2, RoundingMode.HALF_UP),
                    creditsEarned.setScale(2, RoundingMode.HALF_UP),
                    unweightedGpa,
                    weightedGpa,
                    Set.copyOf(grades)));
        }
        return result;
    }

    private Map<Long, List<RawTranscriptRow>> loadRawTranscripts(JdbcClient jdbc, List<ScopedStudent> students) {
        if (students.isEmpty()) {
            return Map.of();
        }
        return loadRawTranscriptsByIds(jdbc, students.stream().map(ScopedStudent::id).toList());
    }

    private Map<Long, List<RawTranscriptRow>> loadRawTranscriptsByIds(JdbcClient jdbc, List<Long> studentIds) {
        Map<Long, List<RawTranscriptRow>> map = new HashMap<>();
        for (int start = 0; start < studentIds.size(); start += SQL_IN_CHUNK_SIZE) {
            List<Long> chunk = studentIds.subList(start, Math.min(studentIds.size(), start + SQL_IN_CHUNK_SIZE));
            StringBuilder sql = new StringBuilder("""
                    SELECT te.id,
                           te.student_id,
                           te.course_code,
                           te.course_title,
                           COALESCE(NULLIF(LTRIM(RTRIM(te.subject_area COLLATE DATABASE_DEFAULT)), N''),
                                    cm.mmc_requirement_area COLLATE DATABASE_DEFAULT) AS effective_subject_area,
                           COALESCE(NULLIF(LTRIM(RTRIM(te.mmc_sub_requirement COLLATE DATABASE_DEFAULT)), N''),
                                    cm.mmc_sub_requirement COLLATE DATABASE_DEFAULT) AS effective_sub_requirement,
                           te.letter_grade,
                           te.credits_attempted,
                           te.credits_earned,
                           te.gpa_points,
                           te.weighted_gpa_points,
                           te.course_level,
                           te.retake_excluded,
                           te.posted_at
                    FROM dbo.transcript_entries AS te
                    OUTER APPLY (
                        SELECT TOP (1) c.mmc_requirement_area, c.mmc_sub_requirement
                        FROM dbo.courses AS c
                        WHERE c.course_code COLLATE DATABASE_DEFAULT = te.course_code COLLATE DATABASE_DEFAULT
                          AND (c.school_id = te.school_id OR c.school_id IS NULL)
                        ORDER BY CASE WHEN c.school_id = te.school_id THEN 0 ELSE 1 END, c.id ASC
                    ) AS cm
                    WHERE 1 = 1
                    """);
            List<Object> params = new ArrayList<>(chunk.size());
            appendInClause(sql, " AND te.student_id", new LinkedHashSet<>(chunk), params);
            sql.append(" ORDER BY te.student_id ASC, te.posted_at ASC, te.id ASC");

            List<RawTranscriptRow> rows = jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> {
                        Timestamp posted = rs.getTimestamp("posted_at");
                        return new RawTranscriptRow(
                                rs.getLong("id"),
                                rs.getLong("student_id"),
                                rs.getString("course_code"),
                                rs.getString("course_title"),
                                rs.getString("effective_subject_area"),
                                rs.getString("effective_sub_requirement"),
                                rs.getString("letter_grade"),
                                rs.getBigDecimal("credits_attempted"),
                                rs.getBigDecimal("credits_earned"),
                                rs.getBigDecimal("gpa_points"),
                                rs.getBigDecimal("weighted_gpa_points"),
                                rs.getString("course_level"),
                                rs.getBoolean("retake_excluded"),
                                posted == null ? null : posted.toInstant());
                    })
                    .list();
            for (RawTranscriptRow row : rows) {
                map.computeIfAbsent(row.studentId(), k -> new ArrayList<>()).add(row);
            }
        }
        return map;
    }

    private List<DistrictGradRequirementPolicy> loadDistrictGraduationRequirements(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT cohort_year_from, personal_finance_credits, substitution_area
                        FROM dbo.district_graduation_requirements
                        ORDER BY cohort_year_from DESC
                        """)
                .query((rs, n) -> new DistrictGradRequirementPolicy(
                        rs.getInt("cohort_year_from"),
                        rs.getBigDecimal("personal_finance_credits"),
                        rs.getString("substitution_area")))
                .list();
    }

    private static DistrictGradRequirementPolicy resolvePolicyForCohort(
            List<DistrictGradRequirementPolicy> policies, int cohortYear) {
        for (DistrictGradRequirementPolicy p : policies) {
            if (cohortYear >= p.cohortYearFrom()) {
                return p;
            }
        }
        return null;
    }

    private Map<Long, List<CurriculumOverride>> loadPersonalCurriculumOverrides(JdbcClient jdbc, List<ScopedStudent> students) {
        if (students.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = students.stream().map(ScopedStudent::id).toList();
        Map<Long, List<CurriculumOverride>> map = new HashMap<>();
        for (int start = 0; start < ids.size(); start += SQL_IN_CHUNK_SIZE) {
            List<Long> chunk = ids.subList(start, Math.min(ids.size(), start + SQL_IN_CHUNK_SIZE));
            // Only apply approved Personal Curriculum overrides (MCL 380.1278b(5)-(9) / P1-21).
            StringBuilder sql = new StringBuilder("""
                    SELECT student_id, mmc_requirement_area, required_credits
                    FROM dbo.student_personal_curriculum_overrides
                    WHERE active = 1
                      AND approved_on IS NOT NULL
                    """);
            List<Object> params = new ArrayList<>(chunk.size());
            appendInClause(sql, " AND student_id", new LinkedHashSet<>(chunk), params);

            record PcRow(long studentId, CurriculumOverride override) {}
            List<PcRow> rows = jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> new PcRow(
                            rs.getLong("student_id"),
                            new CurriculumOverride(
                                    rs.getString("mmc_requirement_area"),
                                    rs.getBigDecimal("required_credits"))))
                    .list();
            for (PcRow row : rows) {
                map.computeIfAbsent(row.studentId(), k -> new ArrayList<>()).add(row.override());
            }
        }
        return map;
    }

    private Map<Long, Map<Integer, CounselorAuditOverride>> loadCounselorAuditOverrides(
            JdbcClient jdbc, List<ScopedStudent> students) {
        if (students.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = students.stream().map(ScopedStudent::id).toList();
        Map<Long, Map<Integer, CounselorAuditOverride>> map = new HashMap<>();
        for (int start = 0; start < ids.size(); start += SQL_IN_CHUNK_SIZE) {
            List<Long> chunk = ids.subList(start, Math.min(ids.size(), start + SQL_IN_CHUNK_SIZE));
            StringBuilder sql = new StringBuilder("""
                    SELECT student_id, cohort_year, counselor_status, counselor_note
                    FROM dbo.student_graduation_audits
                    WHERE 1 = 1
                    """);
            List<Object> params = new ArrayList<>(chunk.size());
            appendInClause(sql, " AND student_id", new LinkedHashSet<>(chunk), params);
            sql.append(" ORDER BY cohort_year DESC, id DESC");

            record AuditRow(long studentId, CounselorAuditOverride override) {}
            List<AuditRow> rows = jdbc.sql(sql.toString())
                    .params(params)
                    .query((rs, n) -> new AuditRow(
                            rs.getLong("student_id"),
                            new CounselorAuditOverride(
                                    rs.getInt("cohort_year"),
                                    rs.getString("counselor_status"),
                                    rs.getString("counselor_note"))))
                    .list();
            for (AuditRow row : rows) {
                map.computeIfAbsent(row.studentId(), k -> new LinkedHashMap<>())
                        .putIfAbsent(row.override().cohortYear(), row.override());
            }
        }
        return map;
    }

    private List<CteDualCourseOption> loadCteDualCourses(JdbcClient jdbc, PermissionScope scope, Long schoolId) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, course_code, title, cte_cip_code, cte_psn, delivery_mode, provider_name, credits
                FROM dbo.courses
                WHERE active = 1
                """);
        List<Object> params = new ArrayList<>();
        if (schoolId != null) {
            sql.append(" AND (school_id IS NULL OR school_id = ?)");
            params.add(schoolId);
        } else if (!scope.districtWide()) {
            sql.append(" AND (school_id IS NULL");
            if (!scope.schoolIds().isEmpty()) {
                sql.append(" OR school_id IN (");
                boolean first = true;
                for (Long sid : scope.schoolIds()) {
                    if (!first) {
                        sql.append(", ");
                    }
                    sql.append("?");
                    params.add(sid);
                    first = false;
                }
                sql.append(")");
            }
            sql.append(")");
        }
        sql.append(" ORDER BY CASE WHEN cte_cip_code IS NOT NULL OR delivery_mode COLLATE DATABASE_DEFAULT <> N'in_person' THEN 0 ELSE 1 END, course_code, id");

        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new CteDualCourseOption(
                        rs.getLong("id"),
                        rs.getString("course_code"),
                        rs.getString("title"),
                        rs.getString("cte_cip_code"),
                        rs.getString("cte_psn"),
                        rs.getString("delivery_mode"),
                        rs.getString("provider_name"),
                        rs.getBigDecimal("credits")))
                .list();
    }

    private CourseRequestWindowView findOpenPortalWindow(JdbcClient jdbc, long schoolId, LocalDate today) {
        return jdbc.sql("""
                SELECT TOP (1)
                       w.id,
                       w.school_id,
                       sc.name AS school_name,
                       w.target_school_year_id,
                       sy.name AS target_school_year_name,
                       w.opens_on,
                       w.closes_on,
                       w.min_requests,
                       w.max_requests,
                       w.portal_enabled,
                       w.instructions
                FROM dbo.course_request_windows AS w
                JOIN dbo.schools AS sc ON sc.id = w.school_id
                JOIN dbo.school_years AS sy ON sy.id = w.target_school_year_id
                WHERE w.school_id = ?
                  AND w.portal_enabled = 1
                  AND w.opens_on <= ?
                  AND w.closes_on >= ?
                ORDER BY sy.starts_on DESC, w.id DESC
                """)
                .params(schoolId, Date.valueOf(today), Date.valueOf(today))
                .query((rs, n) -> mapWindowView(rs, today))
                .optional()
                .orElse(null);
    }

    private static CourseRequestWindowView mapWindowView(java.sql.ResultSet rs, LocalDate today) throws SQLException {
        LocalDate opensOn = rs.getDate("opens_on").toLocalDate();
        LocalDate closesOn = rs.getDate("closes_on").toLocalDate();
        boolean portalEnabled = rs.getBoolean("portal_enabled");
        boolean currentlyOpen = portalEnabled && !today.isBefore(opensOn) && !today.isAfter(closesOn);
        return new CourseRequestWindowView(
                rs.getLong("id"),
                rs.getLong("school_id"),
                rs.getString("school_name"),
                rs.getLong("target_school_year_id"),
                rs.getString("target_school_year_name"),
                opensOn,
                closesOn,
                rs.getInt("min_requests"),
                rs.getInt("max_requests"),
                portalEnabled,
                currentlyOpen,
                rs.getString("instructions"));
    }

    private static StudentCourseRequestRow mapStudentRequestRow(java.sql.ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        return new StudentCourseRequestRow(
                rs.getLong("id"),
                rs.getLong("student_id"),
                formatFullName(rs.getString("first_name"), rs.getString("last_name")),
                rs.getString("sis_id"),
                rs.getString("grade_level"),
                rs.getLong("course_id"),
                rs.getString("course_code"),
                rs.getString("course_title"),
                rs.getString("priority"),
                rs.getString("notes"),
                created == null ? Instant.EPOCH : created.toInstant());
    }

    private int resolveCurrentSchoolYearEndYear(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT TOP (1) YEAR(ends_on)
                FROM dbo.school_years
                ORDER BY is_current DESC, ends_on DESC, id DESC
                """)
                .query(Integer.class)
                .optional()
                .orElseGet(() -> LocalDate.now(clock).getYear());
    }

    private static int resolveCohortYear(Integer storedCohortYear, String gradeLevel, int baseGraduationYear) {
        if (storedCohortYear != null && storedCohortYear >= 1900 && storedCohortYear <= 2200) {
            return storedCohortYear;
        }
        String canon = canonicalGrade(gradeLevel);
        return switch (canon) {
            case "12" -> baseGraduationYear;
            case "11" -> baseGraduationYear + 1;
            case "10" -> baseGraduationYear + 2;
            case "09" -> baseGraduationYear + 3;
            case "08" -> baseGraduationYear + 4;
            case "07" -> baseGraduationYear + 5;
            case "06" -> baseGraduationYear + 6;
            default -> baseGraduationYear;
        };
    }

    private static String mapMmcStatusToDashboardStatus(String mmcStatus, String studentStatus) {
        if ("graduated".equalsIgnoreCase(studentStatus)) {
            return "graduated";
        }
        if (mmcStatus == null) {
            return "off_track";
        }
        return switch (mmcStatus.strip().toLowerCase(Locale.ROOT)) {
            case GraduationAudit.Status.MET, GraduationAudit.Status.ON_TRACK -> "on_track";
            case GraduationAudit.Status.BEHIND -> "at_risk";
            default -> "off_track";
        };
    }

    private static int statusSortOrder(String status) {
        if (status == null) {
            return 4;
        }
        return switch (status.toLowerCase(Locale.ROOT)) {
            case "off_track" -> 0;
            case "at_risk" -> 1;
            case "on_track" -> 2;
            case "graduated" -> 3;
            default -> 4;
        };
    }

    private static BigDecimal computeMedianGpa(List<BigDecimal> sortedDesc) {
        int n = sortedDesc.size();
        if (n == 0) {
            return ZERO_GPA;
        }
        if (n % 2 == 1) {
            return sortedDesc.get(n / 2).setScale(3, RoundingMode.HALF_UP);
        }
        return sortedDesc.get((n / 2) - 1)
                .add(sortedDesc.get(n / 2))
                .divide(TWO, 3, RoundingMode.HALF_UP);
    }

    private <T> T runAuditedTransaction(DataSource ds, long actorUserId, Function<JdbcClient, T> work) {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        return tx.execute(status -> {
            try {
                return new ActorContextConnection(ds).callAs(actorUserId, conn -> work.apply(JdbcClient.create(ds)));
            } catch (SQLException e) {
                throw new IllegalStateException("Audited academics transaction failed.", e);
            }
        });
    }

    private static void ensureSchoolExists(JdbcClient jdbc, long schoolId, String message) {
        long count = jdbc.sql("SELECT COUNT(*) FROM dbo.schools WHERE id = ?")
                .param(schoolId)
                .query(Long.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException(message);
        }
    }

    private static void ensureSchoolYearExists(JdbcClient jdbc, long schoolYearId, String message) {
        long count = jdbc.sql("SELECT COUNT(*) FROM dbo.school_years WHERE id = ?")
                .param(schoolYearId)
                .query(Long.class)
                .single();
        if (count == 0) {
            throw new IllegalArgumentException(message);
        }
    }

    private static List<String> parseDisqualifyingJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JSON.readValue(json, STRING_LIST_TYPE);
            if (parsed == null || parsed.isEmpty()) {
                return List.of();
            }
            List<String> clean = new ArrayList<>(parsed.size());
            for (String item : parsed) {
                if (item != null && !item.isBlank()) {
                    clean.add(item.strip().toUpperCase(Locale.ROOT));
                }
            }
            return List.copyOf(clean);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static List<String> parseCsvGradeList(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String token : csv.split("[,;\\s]+")) {
            String trimmed = token.strip().toUpperCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                seen.add(trimmed);
            }
        }
        return List.copyOf(seen);
    }

    private static String normalizeGpaBasis(String raw, String defaultBasis) {
        if (raw == null || raw.isBlank()) {
            return defaultBasis;
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "unweighted", "unweighted_gpa" -> "unweighted";
            case "weighted", "weighted_gpa" -> "weighted";
            default -> throw new IllegalArgumentException("Unsupported GPA basis: " + raw);
        };
    }

    private static String normalizeDeliveryMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "in_person";
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (!VALID_DELIVERY_MODES.contains(norm)) {
            throw new IllegalArgumentException("Unsupported delivery mode: " + raw);
        }
        return norm;
    }

    private static String normalizeRequiredProgramType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Program type is required.");
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (!VALID_PROGRAM_TYPES.contains(norm)) {
            throw new IllegalArgumentException("Unsupported program type: " + raw);
        }
        return norm;
    }

    private static String normalizeNullableProgramFilter(String raw) {
        if (raw == null || raw.isBlank() || "all".equalsIgnoreCase(raw.strip())) {
            return null;
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (!VALID_PROGRAM_TYPES.contains(norm)) {
            throw new IllegalArgumentException("Unsupported program type filter: " + raw);
        }
        return norm;
    }

    private static String normalizeNullableCteStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (!VALID_CTE_STATUSES.contains(norm)) {
            throw new IllegalArgumentException("Unsupported CTE status: " + raw);
        }
        return norm;
    }

    /** Validates a 6-digit Michigan CTE CIP code ({@code XX.XXXX}) when non-blank. */
    public static String validateCteCipCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.strip();
        if (!MICHIGAN_CTE_CIP_PATTERN.matcher(cleaned).matches()) {
            throw new IllegalArgumentException(
                    "Michigan CTE CIP code must match 6-digit XX.XXXX format (got '" + cleaned + "').");
        }
        return cleaned;
    }

    /** Validates a 5-digit Michigan CTE Program Serial Number ({@code XXXXX}) when non-blank. */
    public static String validateCtePsn(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.strip();
        if (!MICHIGAN_CTE_PSN_PATTERN.matcher(cleaned).matches()) {
            throw new IllegalArgumentException(
                    "Michigan CTE PSN must be a 5-digit numeric Program Serial Number (got '" + cleaned + "').");
        }
        return cleaned;
    }

    static String normalizeCreditDesignation(String raw) {
        if (raw == null || raw.isBlank()) {
            return "both";
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (!VALID_CREDIT_DESIGNATIONS.contains(norm)) {
            throw new IllegalArgumentException("Unsupported credit designation: " + raw);
        }
        return norm;
    }

    static int validateCteSegmentsCompleted(Integer raw) {
        if (raw == null) {
            return 0;
        }
        if (raw < 0 || raw > CTE_COMPLETER_SEGMENTS) {
            throw new IllegalArgumentException(
                    "CTE segments completed must be between 0 and " + CTE_COMPLETER_SEGMENTS + " (got " + raw + ").");
        }
        return raw;
    }

    /**
     * Classifies Michigan Perkins V / MDE OCTE 12-segment CTE status:
     * {@code 12} segments = {@code completer}, {@code >= 6} segments = {@code concentrator},
     * {@code 1..5} segments = {@code participant} (when no explicit status was supplied).
     */
    public static String classifyCteStatus(int segmentsCompleted, String explicitStatus) {
        if (segmentsCompleted >= CTE_COMPLETER_SEGMENTS) {
            return "completer";
        }
        if (segmentsCompleted >= CTE_CONCENTRATOR_MIN_SEGMENTS) {
            return "concentrator";
        }
        if (explicitStatus != null && !explicitStatus.isBlank()) {
            return explicitStatus;
        }
        if (segmentsCompleted > 0) {
            return "participant";
        }
        return null;
    }

    private static Integer validateNonNegativeCents(Integer raw, String fieldName) {
        if (raw != null && raw < 0) {
            throw new IllegalArgumentException(fieldName + " cannot be negative.");
        }
        return raw;
    }

    private static String normalizeNullableGraduationStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (!VALID_GRADUATION_STATUSES.contains(norm)) {
            throw new IllegalArgumentException("Unsupported counselor graduation status: " + raw);
        }
        return norm;
    }

    private static String normalizeStatusFilter(String raw) {
        if (raw == null || raw.isBlank() || "all".equalsIgnoreCase(raw.strip())) {
            return null;
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (!VALID_GRADUATION_STATUSES.contains(norm)) {
            throw new IllegalArgumentException("Unsupported graduation status filter: " + raw);
        }
        return norm;
    }

    private static String normalizeRequestPriority(String raw) {
        if (raw == null || raw.isBlank()) {
            return "primary";
        }
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (!"primary".equals(norm) && !"alternate".equals(norm)) {
            throw new IllegalArgumentException("Unsupported course request priority: " + raw);
        }
        return norm;
    }

    private static String normalizeFilterGrade(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.strip();
        if ("all".equalsIgnoreCase(trimmed)) {
            return "ALL";
        }
        return canonicalGrade(trimmed);
    }

    private static List<String> gradeQueryVariants(String raw) {
        if (raw == null || raw.isBlank() || "ALL".equalsIgnoreCase(raw.strip())) {
            return List.of();
        }
        String canon = canonicalGrade(raw);
        if (canon.length() == 2 && canon.charAt(0) == '0' && Character.isDigit(canon.charAt(1))) {
            return List.of(canon, canon.substring(1));
        }
        return List.of(canon);
    }

    private static String canonicalGrade(String raw) {
        if (raw == null) {
            return "";
        }
        String norm = raw.strip().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "1", "01" -> "01";
            case "2", "02" -> "02";
            case "3", "03" -> "03";
            case "4", "04" -> "04";
            case "5", "05" -> "05";
            case "6", "06" -> "06";
            case "7", "07" -> "07";
            case "8", "08" -> "08";
            case "9", "09" -> "09";
            default -> norm;
        };
    }

    private static String normalizeMmcArea(String subjectArea) {
        if (subjectArea == null || subjectArea.isBlank()) {
            return "elective";
        }
        String norm = subjectArea.strip().toLowerCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
        return switch (norm) {
            case "ela", "english", "english_language_arts" -> "ela";
            case "math", "mathematics" -> "math";
            case "science", "sciences" -> "science";
            case "social_studies", "history", "civics", "economics" -> "social_studies";
            case "world_language", "world_languages", "foreign_language" -> "world_language";
            case "vp_arts", "visual_performing_arts", "arts", "music", "art" -> "vp_arts";
            case "pe_health", "physical_education", "health", "pe" -> "pe_health";
            case "personal_finance", "financial_literacy", "personal_financial_literacy" -> "personal_finance";
            default -> "elective";
        };
    }

    private static String formatFullName(String first, String last) {
        String f = first == null ? "" : first.strip();
        String l = last == null ? "" : last.strip();
        if (f.isEmpty()) {
            return l;
        }
        if (l.isEmpty()) {
            return f;
        }
        return f + " " + l;
    }

    private static String formatCourseLabel(String courseCode, String courseTitle) {
        String code = courseCode == null ? "" : courseCode.strip();
        String title = courseTitle == null ? "" : courseTitle.strip();
        if (code.isEmpty() && title.isEmpty()) {
            return "";
        }
        if (code.isEmpty()) {
            return title;
        }
        if (title.isEmpty()) {
            return code;
        }
        return code + " - " + title;
    }

    private static String trimToNull(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > maxLen ? trimmed.substring(0, maxLen) : trimmed;
    }

    private static Object nullableBigint(Long value) {
        return value == null ? new SqlParameterValue(Types.BIGINT, null) : value;
    }

    private static Object nullableText(String value) {
        return value == null ? new SqlParameterValue(Types.NVARCHAR, null) : value;
    }

    private static Object nullableDecimal(BigDecimal value) {
        return value == null ? new SqlParameterValue(Types.DECIMAL, null) : value;
    }

    private static Object nullableInteger(Integer value) {
        return value == null ? new SqlParameterValue(Types.INTEGER, null) : value;
    }

    private static Integer readNullableInt(java.sql.ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static void appendInClause(StringBuilder sql, String prefix, Set<Long> ids, List<Object> params) {
        if (ids == null || ids.isEmpty()) {
            sql.append(" AND 1 = 0");
            return;
        }
        sql.append(prefix).append(" IN (");
        boolean first = true;
        for (Long id : ids) {
            if (!first) {
                sql.append(", ");
            }
            sql.append("?");
            params.add(id);
            first = false;
        }
        sql.append(")");
    }

    private static void appendStringInClause(StringBuilder sql, String prefix, List<String> values, List<Object> params) {
        if (values == null || values.isEmpty()) {
            sql.append(" AND 1 = 0");
            return;
        }
        sql.append(prefix).append(" IN (");
        boolean first = true;
        for (String val : values) {
            if (!first) {
                sql.append(", ");
            }
            sql.append("?");
            params.add(val);
            first = false;
        }
        sql.append(")");
    }
}
