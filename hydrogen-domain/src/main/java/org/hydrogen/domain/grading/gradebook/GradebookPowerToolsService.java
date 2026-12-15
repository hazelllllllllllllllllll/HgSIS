package org.hydrogen.domain.grading.gradebook;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CategoryRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.GradingPeriodSummary;
import org.hydrogen.domain.grading.gradebook.GradebookModels.MutationResult;
import org.hydrogen.domain.grading.gradebook.GradebookModels.RosterStudent;
import org.hydrogen.domain.grading.gradebook.GradebookModels.ScoreRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionSummary;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.BulkFillAction;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.BulkFillResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.CopyAssignmentsResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.GradebookPowerToolsAccessDeniedException;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.LatePenaltyPolicy;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.MissingWorkOutreachDraftResult;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.MissingWorkOutreachPreview;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.MissingWorkStudentItem;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachComplianceGuard.ComplianceDecision;
import org.hydrogen.domain.outreach.OutreachPriority;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Domain service for Track 2C Teacher Everyday Gradebook Power Tools:
 * <ol>
 *   <li>Assignment column bulk fill ({@link BulkFillAction}).</li>
 *   <li>Cross-section assignment copy with automatic matching category creation.</li>
 *   <li>Per-section late-work penalty policy CRUD ({@code dbo.section_late_policies}).</li>
 *   <li>Missing-work &amp; low-grade family outreach preview and FERPA-isolated per-student draft creation.</li>
 * </ol>
 */
public class GradebookPowerToolsService {

    public static final String PERM_GRADEBOOK_POWER_TOOLS = "gradebook.power_tools";

    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    private static final BigDecimal MAX_SCORE = new BigDecimal("999999.99");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final GradebookAccessService access;
    private final GradebookService gradebookService;
    private final OutreachComplianceGuard complianceGuard;

    public GradebookPowerToolsService(
            GradebookAccessService access,
            GradebookService gradebookService,
            OutreachComplianceGuard complianceGuard) {
        this.access = Objects.requireNonNull(access, "access");
        this.gradebookService = Objects.requireNonNull(gradebookService, "gradebookService");
        this.complianceGuard = Objects.requireNonNull(complianceGuard, "complianceGuard");
    }

    /** Whether {@code actorUserId} may edit {@code sectionId} AND holds {@code gradebook.power_tools}. */
    public boolean canUsePowerTools(DataSource ds, long actorUserId, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        return access.canEditGradebook(ds, actorUserId, sectionId)
                && hasPowerToolsPermission(ds, actorUserId, sectionId);
    }

    static boolean hasPowerToolsPermission(DataSource ds, long actorUserId, long sectionId) {
        if (actorUserId <= 0 || sectionId <= 0) {
            return false;
        }
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.sections s
                        WHERE s.id = ?
                          AND s.active = 1
                          AND EXISTS (
                              SELECT 1
                              FROM dbo.user_role_assignments ura
                              JOIN dbo.users u ON u.id = ura.user_id AND u.status = N'active'
                              JOIN dbo.role_permissions rp ON rp.role_id = ura.role_id
                              WHERE ura.user_id = ?
                                AND ura.active = 1
                                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                                AND rp.permission_key = N'gradebook.power_tools'
                                AND (ura.school_id IS NULL
                                     OR ura.school_id = s.school_id
                                     OR ura.school_id = s.host_school_id)
                          )
                        """)
                .params(sectionId, actorUserId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private void requirePowerTools(DataSource ds, long actorUserId, long sectionId) {
        if (!canUsePowerTools(ds, actorUserId, sectionId)) {
            throw new GradebookPowerToolsAccessDeniedException(
                    "You are not authorized to use gradebook power tools for section " + sectionId + ".");
        }
    }

    // ---- 1. Assignment Column Bulk Fill ---------------------------------------------------------------------

    /**
     * Applies a bulk column operation to one assignment inside an {@code ActorContextConnection} transaction.
     */
    public BulkFillResult bulkFillColumn(
            DataSource ds,
            long actorUserId,
            long sectionId,
            long assignmentId,
            BulkFillAction action,
            BigDecimal scoreValue) {
        Objects.requireNonNull(ds, "ds");
        requirePowerTools(ds, actorUserId, sectionId);

        if (action == null) {
            return BulkFillResult.failure(null, "Select a valid bulk fill action.");
        }
        BigDecimal validatedScore = null;
        if (action == BulkFillAction.FILL_EMPTY_WITH_SCORE) {
            if (scoreValue == null) {
                return BulkFillResult.failure(action, "Enter a score value for filling blank cells.");
            }
            if (scoreValue.compareTo(BigDecimal.ZERO) < 0 || scoreValue.compareTo(MAX_SCORE) > 0) {
                return BulkFillResult.failure(action, "Score must be between 0 and 999,999.99.");
            }
            validatedScore = scoreValue.setScale(2, RoundingMode.HALF_UP);
        }

        final BigDecimal scoreToWrite = validatedScore;
        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = GradebookService.client(conn);
            Optional<SectionSummary> secOpt = GradebookService.loadSectionSummary(jdbc, sectionId);
            if (secOpt.isEmpty()) {
                return BulkFillResult.failure(action, "Section not found.");
            }
            Optional<AssignmentRecord> asgnOpt = GradebookService.loadAssignmentById(jdbc, sectionId, assignmentId);
            if (asgnOpt.isEmpty()) {
                return BulkFillResult.failure(action, "Assignment not found in this section.");
            }
            AssignmentRecord assignment = asgnOpt.get();
            Optional<GradingPeriodSummary> periodOpt = GradebookService.loadApplicablePeriodById(
                    jdbc, secOpt.get(), assignment.gradingPeriodId());
            if (periodOpt.isEmpty()) {
                return BulkFillResult.failure(action, "Grading period not found for this assignment.");
            }
            if (periodOpt.get().isLocked()) {
                return BulkFillResult.failure(action, "Grading period \"" + periodOpt.get().name()
                        + "\" is locked. Unlock it before changing scores.");
            }

            if (action == BulkFillAction.CLEAR_COLUMN) {
                int deleted = jdbc.sql("DELETE FROM dbo.gradebook_scores WHERE assignment_id = ?")
                        .param(assignmentId)
                        .update();
                return BulkFillResult.success(action, deleted, 0);
            }

            List<Long> rosterIds = GradebookService.loadActiveRosterIds(jdbc, sectionId);
            if (rosterIds.isEmpty()) {
                return BulkFillResult.success(action, 0, 0);
            }
            String rosterJson = JSON.writeValueAsString(rosterIds);

            if (action == BulkFillAction.SET_ALL_FULL_CREDIT) {
                BigDecimal fullCredit = assignment.pointsPossible().setScale(2, RoundingMode.HALF_UP);
                jdbc.sql("""
                        MERGE dbo.gradebook_scores WITH (HOLDLOCK) AS target
                        USING (
                            SELECT CAST([value] AS BIGINT) AS student_id
                            FROM OPENJSON(?)
                        ) AS src
                           ON target.assignment_id = ? AND target.student_id = src.student_id
                        WHEN MATCHED THEN
                            UPDATE SET raw_score = ?, status_code = N'scored',
                                       recorded_by_user_id = ?, recorded_at = SYSUTCDATETIME(),
                                       updated_at = SYSUTCDATETIME()
                        WHEN NOT MATCHED THEN
                            INSERT (assignment_id, student_id, raw_score, status_code, recorded_by_user_id)
                            VALUES (?, src.student_id, ?, N'scored', ?);
                        """)
                        .params(rosterJson, assignmentId,
                                GradebookDb.decimal(fullCredit), actorUserId,
                                assignmentId, GradebookDb.decimal(fullCredit), actorUserId)
                        .update();
                return BulkFillResult.success(action, rosterIds.size(), 0);
            }

            // Fill-blank-only actions: FILL_EMPTY_WITH_SCORE, MARK_EMPTY_MISSING, MARK_EMPTY_EXEMPT
            String statusCode = switch (action) {
                case FILL_EMPTY_WITH_SCORE -> ScoreStatus.SCORED.dbValue();
                case MARK_EMPTY_MISSING -> ScoreStatus.MISSING.dbValue();
                case MARK_EMPTY_EXEMPT -> ScoreStatus.EXEMPT.dbValue();
                default -> throw new IllegalStateException("Unexpected action: " + action);
            };
            Object rawScoreParam = action == BulkFillAction.FILL_EMPTY_WITH_SCORE
                    ? GradebookDb.decimal(scoreToWrite)
                    : GradebookDb.nullable(null, Types.DECIMAL);

            int inserted = jdbc.sql("""
                    INSERT INTO dbo.gradebook_scores
                        (assignment_id, student_id, raw_score, status_code, recorded_by_user_id)
                    SELECT ?, CAST(j.[value] AS BIGINT), ?, ?, ?
                    FROM OPENJSON(?) AS j
                    WHERE NOT EXISTS (
                        SELECT 1 FROM dbo.gradebook_scores gs
                        WHERE gs.assignment_id = ? AND gs.student_id = CAST(j.[value] AS BIGINT)
                    )
                    """)
                    .params(assignmentId, rawScoreParam, statusCode, actorUserId, rosterJson, assignmentId)
                    .update();

            int skipped = Math.max(0, rosterIds.size() - inserted);
            return BulkFillResult.success(action, inserted, skipped);
        });
    }

    // ---- 2. Copy Assignments Across Sections ----------------------------------------------------------------

    public CopyAssignmentsResult copyAssignmentsToSections(
            DataSource ds,
            long actorUserId,
            long sourceSectionId,
            List<Long> assignmentIds,
            List<Long> targetSectionIds,
            Long targetGradingPeriodId,
            boolean copyPublishedState) {
        return copyAssignmentsToSections(
                ds, actorUserId, sourceSectionId, assignmentIds, targetSectionIds,
                targetGradingPeriodId, copyPublishedState, false);
    }

    public CopyAssignmentsResult copyAssignmentsToSections(
            DataSource ds,
            long actorUserId,
            long sourceSectionId,
            List<Long> assignmentIds,
            List<Long> targetSectionIds,
            Long targetGradingPeriodId,
            boolean copyPublishedState,
            boolean clearDueDates) {
        Objects.requireNonNull(ds, "ds");
        if (!access.canViewGradebook(ds, actorUserId, sourceSectionId)) {
            throw new GradebookPowerToolsAccessDeniedException(
                    "You are not authorized to view source section " + sourceSectionId + ".");
        }
        if (assignmentIds == null || assignmentIds.isEmpty()) {
            return CopyAssignmentsResult.failure("Select at least one assignment to copy.");
        }
        if (targetSectionIds == null || targetSectionIds.isEmpty()) {
            return CopyAssignmentsResult.failure("Select at least one target section.");
        }

        List<Long> uniqueAssignments = assignmentIds.stream()
                .filter(id -> id != null && id > 0)
                .distinct()
                .toList();
        List<Long> uniqueTargets = targetSectionIds.stream()
                .filter(id -> id != null && id > 0 && id != sourceSectionId)
                .distinct()
                .toList();

        if (uniqueAssignments.isEmpty()) {
            return CopyAssignmentsResult.failure("Select at least one valid assignment to copy.");
        }
        if (uniqueTargets.isEmpty()) {
            return CopyAssignmentsResult.failure("Select at least one target section different from the source section.");
        }

        // Refuse the entire request if ANY target section is unauthorized.
        for (Long targetId : uniqueTargets) {
            requirePowerTools(ds, actorUserId, targetId);
        }

        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = GradebookService.client(conn);
            Optional<SectionSummary> sourceSecOpt = GradebookService.loadSectionSummary(jdbc, sourceSectionId);
            if (sourceSecOpt.isEmpty()) {
                return CopyAssignmentsResult.failure("Source section not found.");
            }
            List<GradingPeriodSummary> sourcePeriods = GradebookService.loadApplicablePeriods(jdbc, sourceSecOpt.get());
            Map<Long, GradingPeriodSummary> sourcePeriodsById = new LinkedHashMap<>();
            for (GradingPeriodSummary gp : sourcePeriods) {
                sourcePeriodsById.put(gp.id(), gp);
            }

            List<CategoryRecord> sourceCategories = GradebookService.loadCategories(jdbc, sourceSectionId);
            Map<Long, CategoryRecord> sourceCategoriesById = new LinkedHashMap<>();
            for (CategoryRecord c : sourceCategories) {
                sourceCategoriesById.put(c.id(), c);
            }

            List<AssignmentRecord> toCopy = new ArrayList<>();
            for (Long aid : uniqueAssignments) {
                Optional<AssignmentRecord> a = GradebookService.loadAssignmentById(jdbc, sourceSectionId, aid);
                if (a.isEmpty()) {
                    return CopyAssignmentsResult.failure("Assignment " + aid + " was not found in the source section.");
                }
                toCopy.add(a.get());
            }

            int copiedCount = 0;
            int createdCategories = 0;
            List<String> warnings = new ArrayList<>();

            // Pre-validate every target section and grading period before inserting anything.
            record TargetPlan(
                    SectionSummary section,
                    Map<Long, GradingPeriodSummary> periodForSourceAssignment) {}
            List<TargetPlan> plans = new ArrayList<>();

            for (Long targetId : uniqueTargets) {
                Optional<SectionSummary> targetSecOpt = GradebookService.loadSectionSummary(jdbc, targetId);
                if (targetSecOpt.isEmpty()) {
                    return CopyAssignmentsResult.failure("Target section " + targetId + " was not found.");
                }
                SectionSummary targetSec = targetSecOpt.get();
                List<GradingPeriodSummary> targetPeriods = GradebookService.loadApplicablePeriods(jdbc, targetSec);
                if (targetPeriods.isEmpty()) {
                    return CopyAssignmentsResult.failure("Target section " + targetSec.courseCode() + " §"
                            + targetSec.sectionNumber() + " has no grading periods configured.");
                }
                Map<Long, GradingPeriodSummary> periodBySrcAsgn = new LinkedHashMap<>();
                for (AssignmentRecord src : toCopy) {
                    GradingPeriodSummary resolved = resolveTargetPeriod(
                            targetPeriods, targetGradingPeriodId, sourcePeriodsById.get(src.gradingPeriodId()));
                    if (resolved == null) {
                        return CopyAssignmentsResult.failure("Selected target grading period does not apply to "
                                + targetSec.courseCode() + " §" + targetSec.sectionNumber() + ".");
                    }
                    if (resolved.isLocked()) {
                        return CopyAssignmentsResult.failure("Target grading period \"" + resolved.name()
                                + "\" in " + targetSec.courseCode() + " §" + targetSec.sectionNumber() + " is locked.");
                    }
                    periodBySrcAsgn.put(src.id(), resolved);
                }
                plans.add(new TargetPlan(targetSec, periodBySrcAsgn));
            }

            for (TargetPlan plan : plans) {
                long targetSectionId = plan.section().sectionId();
                List<CategoryRecord> targetCats = GradebookService.loadCategories(jdbc, targetSectionId);
                Map<String, CategoryRecord> targetCatsByLowerName = new LinkedHashMap<>();
                int nextCatSort = 10;
                for (CategoryRecord tc : targetCats) {
                    targetCatsByLowerName.put(tc.name().trim().toLowerCase(Locale.ROOT), tc);
                    nextCatSort = Math.max(nextCatSort, tc.sortOrder() + 10);
                }

                Integer maxAsgnSort = jdbc.sql(
                                "SELECT ISNULL(MAX(sort_order), 0) FROM dbo.assignments WHERE section_id = ? AND active = 1")
                        .param(targetSectionId)
                        .query(Integer.class)
                        .single();
                int nextAsgnSort = (maxAsgnSort == null ? 0 : maxAsgnSort) + 10;

                for (AssignmentRecord src : toCopy) {
                    GradingPeriodSummary targetPeriod = plan.periodForSourceAssignment().get(src.id());
                    Long targetCategoryId = null;
                    if (src.categoryId() != null) {
                        CategoryRecord srcCat = sourceCategoriesById.get(src.categoryId());
                        if (srcCat != null) {
                            String key = srcCat.name().trim().toLowerCase(Locale.ROOT);
                            CategoryRecord match = targetCatsByLowerName.get(key);
                            if (match != null) {
                                targetCategoryId = match.id();
                            } else {
                                long newCatId = GradebookDb.insertId(jdbc, """
                                        INSERT INTO dbo.assignment_categories
                                            (section_id, name, weight_percent, drop_lowest, sort_order, active)
                                        VALUES (?, ?, ?, ?, ?, 1)
                                        """,
                                        targetSectionId,
                                        srcCat.name(),
                                        GradebookDb.decimal(srcCat.weightPercent()),
                                        srcCat.dropLowest(),
                                        nextCatSort);
                                CategoryRecord created = new CategoryRecord(
                                        newCatId, targetSectionId, srcCat.name(),
                                        srcCat.weightPercent(), srcCat.dropLowest(), nextCatSort, true);
                                targetCatsByLowerName.put(key, created);
                                nextCatSort += 10;
                                targetCategoryId = newCatId;
                                createdCategories++;
                            }
                        }
                    }

                    boolean publish = copyPublishedState && src.publishedToPortal();
                    GradebookDb.insertId(jdbc, """
                            INSERT INTO dbo.assignments
                                (section_id, grading_period_id, category_id, title, description,
                                 points_possible, due_date, published, published_at,
                                 counts_in_grade, extra_credit, created_by_user_id, sort_order, active)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                            """,
                            targetSectionId,
                            targetPeriod.id(),
                            GradebookDb.bigint(targetCategoryId),
                            src.title(),
                            GradebookDb.text(src.description()),
                            GradebookDb.decimal(src.pointsPossible()),
                            GradebookDb.date(clearDueDates ? null : src.dueDate()),
                            publish ? 1 : 0,
                            publish ? java.sql.Timestamp.from(Instant.now()) : GradebookDb.nullable(null, Types.TIMESTAMP),
                            src.countsInGrade() ? 1 : 0,
                            src.extraCredit() ? 1 : 0,
                            actorUserId,
                            nextAsgnSort);
                    nextAsgnSort += 10;
                    copiedCount++;
                }
            }

            return CopyAssignmentsResult.success(copiedCount, createdCategories, plans.size(), warnings);
        });
    }

    private static GradingPeriodSummary resolveTargetPeriod(
            List<GradingPeriodSummary> targetPeriods,
            Long explicitTargetPeriodId,
            GradingPeriodSummary sourcePeriod) {
        if (explicitTargetPeriodId != null) {
            return targetPeriods.stream()
                    .filter(p -> p.id() == explicitTargetPeriodId)
                    .findFirst()
                    .orElse(null);
        }
        if (sourcePeriod != null && sourcePeriod.code() != null) {
            for (GradingPeriodSummary p : targetPeriods) {
                if (sourcePeriod.code().equalsIgnoreCase(p.code())) {
                    return p;
                }
            }
        }
        return targetPeriods.stream()
                .filter(p -> !p.isLocked())
                .findFirst()
                .orElse(targetPeriods.getFirst());
    }

    // ---- 3. Per-Section Late Penalty Policy CRUD ------------------------------------------------------------

    /** Loads the persisted late penalty policy for {@code sectionId}, or defaults when not yet configured. */
    public LatePenaltyPolicy loadLatePolicy(DataSource ds, long sectionId) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("""
                        SELECT section_id, enabled, penalty_pct_per_day, max_penalty_pct,
                               grace_days, missing_floor_pct
                        FROM dbo.section_late_policies
                        WHERE section_id = ?
                        """)
                .param(sectionId)
                .query((rs, n) -> new LatePenaltyPolicy(
                        rs.getLong("section_id"),
                        rs.getBoolean("enabled"),
                        rs.getBigDecimal("penalty_pct_per_day"),
                        rs.getBigDecimal("max_penalty_pct"),
                        rs.getInt("grace_days"),
                        rs.getBigDecimal("missing_floor_pct")))
                .optional()
                .orElseGet(() -> LatePenaltyPolicy.defaults(sectionId));
    }

    /** Validates and saves the per-section late penalty policy inside an {@code ActorContextConnection} transaction. */
    public MutationResult<LatePenaltyPolicy> saveLatePolicy(
            DataSource ds, long actorUserId, LatePenaltyPolicy policy) {
        Objects.requireNonNull(ds, "ds");
        if (policy == null) {
            return MutationResult.failure("Late penalty policy details are required.");
        }
        requirePowerTools(ds, actorUserId, policy.sectionId());

        if (policy.penaltyPctPerDay() == null
                || policy.penaltyPctPerDay().compareTo(ZERO) < 0
                || policy.penaltyPctPerDay().compareTo(HUNDRED) > 0) {
            return MutationResult.failure("Deduction per late day must be between 0 and 100 percent.");
        }
        if (policy.maxPenaltyPct() == null
                || policy.maxPenaltyPct().compareTo(ZERO) < 0
                || policy.maxPenaltyPct().compareTo(HUNDRED) > 0) {
            return MutationResult.failure("Maximum penalty cap must be between 0 and 100 percent.");
        }
        if (policy.graceDays() < 0 || policy.graceDays() > 30) {
            return MutationResult.failure("Grace period must be between 0 and 30 days.");
        }
        if (policy.missingFloorPct() != null
                && (policy.missingFloorPct().compareTo(ZERO) < 0
                || policy.missingFloorPct().compareTo(HUNDRED) > 0)) {
            return MutationResult.failure("Minimum floor must be between 0 and 100 percent.");
        }

        BigDecimal perDay = policy.penaltyPctPerDay().setScale(2, RoundingMode.HALF_UP);
        BigDecimal maxCap = policy.maxPenaltyPct().setScale(2, RoundingMode.HALF_UP);
        BigDecimal floor = policy.missingFloorPct() == null
                ? null
                : policy.missingFloorPct().setScale(2, RoundingMode.HALF_UP);

        LatePenaltyPolicy normalized = new LatePenaltyPolicy(
                policy.sectionId(), policy.enabled(), perDay, maxCap, policy.graceDays(), floor);

        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = GradebookService.client(conn);
            if (GradebookService.loadSectionSummary(jdbc, normalized.sectionId()).isEmpty()) {
                return MutationResult.failure("Section not found.");
            }
            jdbc.sql("""
                    MERGE dbo.section_late_policies WITH (HOLDLOCK) AS target
                    USING (SELECT ? AS section_id) AS src
                       ON target.section_id = src.section_id
                    WHEN MATCHED THEN
                        UPDATE SET enabled = ?,
                                   penalty_pct_per_day = ?,
                                   max_penalty_pct = ?,
                                   grace_days = ?,
                                   missing_floor_pct = ?,
                                   updated_by_user_id = ?,
                                   updated_at = SYSUTCDATETIME()
                    WHEN NOT MATCHED THEN
                        INSERT (section_id, enabled, penalty_pct_per_day, max_penalty_pct,
                                grace_days, missing_floor_pct, updated_by_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?);
                    """)
                    .params(normalized.sectionId(),
                            normalized.enabled() ? 1 : 0,
                            GradebookDb.decimal(normalized.penaltyPctPerDay()),
                            GradebookDb.decimal(normalized.maxPenaltyPct()),
                            normalized.graceDays(),
                            GradebookDb.decimal(normalized.missingFloorPct()),
                            actorUserId,
                            normalized.sectionId(),
                            normalized.enabled() ? 1 : 0,
                            GradebookDb.decimal(normalized.penaltyPctPerDay()),
                            GradebookDb.decimal(normalized.maxPenaltyPct()),
                            normalized.graceDays(),
                            GradebookDb.decimal(normalized.missingFloorPct()),
                            actorUserId)
                    .update();
            return MutationResult.success(normalized);
        });
    }

    // ---- 4. Missing-Work & Low-Grade Family Outreach (Strict FERPA Isolation) -------------------------------

    private record GuardianEmailRow(
            long studentId,
            long guardianId,
            String email,
            Boolean educationalRights,
            String flagsJson,
            boolean ended) {}

    private record EligibleEmailRecipient(long guardianId, String normalizedEmail) {}

    private record ResolvedMissingWork(
            SectionGradebookView gradebook,
            MissingWorkOutreachPreview preview,
            Map<Long, List<EligibleEmailRecipient>> recipientsByStudent) {}

    /**
     * Previews students in {@code sectionId} who have missing assignments and/or current percentage below
     * {@code belowPercentThreshold}, along with compliance-filtered guardian email counts.
     */
    public MissingWorkOutreachPreview buildMissingWorkOutreachPreview(
            DataSource ds,
            long actorUserId,
            long sectionId,
            Long gradingPeriodId,
            BigDecimal belowPercentThreshold,
            boolean includeMissingFlagged) {
        return buildMissingWorkOutreachPreview(
                ds, actorUserId, sectionId, gradingPeriodId, belowPercentThreshold, includeMissingFlagged, null);
    }

    public MissingWorkOutreachPreview buildMissingWorkOutreachPreview(
            DataSource ds,
            long actorUserId,
            long sectionId,
            Long gradingPeriodId,
            BigDecimal belowPercentThreshold,
            boolean includeMissingFlagged,
            Long filterAssignmentId) {
        Objects.requireNonNull(ds, "ds");
        requirePowerTools(ds, actorUserId, sectionId);
        return resolveMissingWork(
                ds, actorUserId, sectionId, gradingPeriodId,
                belowPercentThreshold, includeMissingFlagged, filterAssignmentId).preview();
    }

    /**
     * Creates <strong>one separate {@code draft} broadcast per matched student</strong> in
     * {@code dbo.outreach_broadcasts} and {@code dbo.outreach_deliveries} for strict FERPA isolation:
     * no draft broadcast ever mixes two students' names, grades, missing assignments, or guardian emails.
     */
    public MissingWorkOutreachDraftResult createMissingWorkOutreachDraft(
            DataSource ds,
            long actorUserId,
            long sectionId,
            Long gradingPeriodId,
            BigDecimal belowPercentThreshold,
            boolean includeMissingFlagged,
            String customSubject,
            String customMessageTemplate) {
        return createMissingWorkOutreachDraft(
                ds, actorUserId, sectionId, gradingPeriodId, belowPercentThreshold,
                includeMissingFlagged, null, customSubject, customMessageTemplate);
    }

    public MissingWorkOutreachDraftResult createMissingWorkOutreachDraft(
            DataSource ds,
            long actorUserId,
            long sectionId,
            Long gradingPeriodId,
            BigDecimal belowPercentThreshold,
            boolean includeMissingFlagged,
            Long filterAssignmentId,
            String customSubject,
            String customMessageTemplate) {
        Objects.requireNonNull(ds, "ds");
        requirePowerTools(ds, actorUserId, sectionId);

        ResolvedMissingWork resolved = resolveMissingWork(
                ds, actorUserId, sectionId, gradingPeriodId,
                belowPercentThreshold, includeMissingFlagged, filterAssignmentId);
        MissingWorkOutreachPreview preview = resolved.preview();
        if (preview.students().isEmpty()) {
            return MissingWorkOutreachDraftResult.failure("No students matched the selected criteria.");
        }

        SectionSummary sec = resolved.gradebook().section();
        String sectionLabel = sec.courseCode() + " §" + sec.sectionNumber();
        String subject = GradebookDb.clean(customSubject);
        if (subject == null) {
            subject = "Missing work update · " + sectionLabel;
        }
        if (subject.length() > 200) {
            subject = subject.substring(0, 200);
        }
        String template = GradebookDb.clean(customMessageTemplate);
        String batchKey = "mw-" + UUID.randomUUID();
        String channelsJson = "[\"email\"]";

        final String finalSubject = subject;
        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = GradebookService.client(conn);
            List<Long> broadcastIds = new ArrayList<>();
            int deliveriesQueued = 0;
            int skippedNoEligible = 0;

            for (MissingWorkStudentItem item : preview.students()) {
                List<EligibleEmailRecipient> recipients =
                        resolved.recipientsByStudent().getOrDefault(item.studentId(), List.of());
                if (recipients.isEmpty()) {
                    skippedNoEligible++;
                    continue;
                }

                String bodyText = renderStudentMessage(sec, item, template);
                Map<String, Object> filterObj = new LinkedHashMap<>();
                filterObj.put("origin", "gradebook_missing_work");
                filterObj.put("batchKey", batchKey);
                filterObj.put("sectionId", sectionId);
                filterObj.put("studentId", item.studentId());
                if (resolved.gradebook().selectedPeriod() != null) {
                    filterObj.put("gradingPeriodId", resolved.gradebook().selectedPeriod().id());
                }
                String audienceFilterJson = JSON.writeValueAsString(filterObj);

                long broadcastId = GradebookDb.insertId(jdbc, """
                        INSERT INTO dbo.outreach_broadcasts
                            (school_id, title, body_text, channels_json, priority, audience_filter_json,
                             status, created_by_user_id, updated_at)
                        VALUES (?, ?, ?, ?, N'routine', ?, N'draft', ?, SYSUTCDATETIME())
                        """,
                        sec.schoolId(),
                        finalSubject,
                        bodyText,
                        channelsJson,
                        audienceFilterJson,
                        actorUserId);
                broadcastIds.add(broadcastId);

                for (EligibleEmailRecipient recipient : recipients) {
                    jdbc.sql("""
                            INSERT INTO dbo.outreach_deliveries
                                (broadcast_id, student_id, guardian_id, channel, destination_e164_or_email,
                                 status, attempt_count, updated_at)
                            VALUES (?, ?, ?, N'email', ?, N'queued', 0, SYSUTCDATETIME())
                            """)
                            .params(broadcastId, item.studentId(), recipient.guardianId(), recipient.normalizedEmail())
                            .update();
                    deliveriesQueued++;
                }
            }

            if (broadcastIds.isEmpty()) {
                return MissingWorkOutreachDraftResult.failure(
                        "None of the matched students have an eligible guardian email address on file.");
            }
            return MissingWorkOutreachDraftResult.success(
                    batchKey, broadcastIds.size(), deliveriesQueued, skippedNoEligible, broadcastIds);
        });
    }

    private ResolvedMissingWork resolveMissingWork(
            DataSource ds,
            long actorUserId,
            long sectionId,
            Long gradingPeriodId,
            BigDecimal belowPercentThreshold,
            boolean includeMissingFlagged,
            Long filterAssignmentId) {
        SectionGradebookView gb = gradebookService
                .loadSectionGradebook(ds, actorUserId, sectionId, gradingPeriodId)
                .orElseThrow(() -> new IllegalArgumentException("Section not found: " + sectionId));

        BigDecimal threshold = belowPercentThreshold;
        if (threshold != null) {
            if (threshold.compareTo(ZERO) < 0) {
                threshold = ZERO;
            } else if (threshold.compareTo(HUNDRED) > 0) {
                threshold = HUNDRED;
            } else {
                threshold = threshold.setScale(2, RoundingMode.HALF_UP);
            }
        }

        List<AssignmentRecord> scopeAssignments = filterAssignmentId != null
                ? gb.assignments().stream().filter(a -> a.id() == filterAssignmentId).toList()
                : gb.assignments();

        // First identify matched students before querying guardians.
        record MatchedRaw(
                RosterStudent student,
                BigDecimal currentPercent,
                String currentLetter,
                List<String> missingTitles) {}

        List<MatchedRaw> matched = new ArrayList<>();
        Set<Long> matchedIds = new LinkedHashSet<>();

        for (RosterStudent stu : gb.roster()) {
            List<String> missingTitles = new ArrayList<>();
            for (AssignmentRecord a : scopeAssignments) {
                ScoreRecord score = gb.scoreFor(stu.studentId(), a.id());
                if (score != null && score.status() == ScoreStatus.MISSING) {
                    missingTitles.add(a.title());
                }
            }
            GradebookCalculator.StudentGradeResult grade = gb.gradeFor(stu.studentId());
            BigDecimal pct = grade != null ? grade.percent() : null;
            String letter = grade != null ? grade.letterGrade() : null;

            boolean matchesMissing = includeMissingFlagged && !missingTitles.isEmpty();
            boolean matchesBelow = threshold != null && pct != null && pct.compareTo(threshold) < 0;
            if (matchesMissing || matchesBelow) {
                matched.add(new MatchedRaw(stu, pct, letter, missingTitles));
                matchedIds.add(stu.studentId());
            }
        }

        Map<Long, List<GuardianEmailRow>> guardiansByStudent = matchedIds.isEmpty()
                ? Map.of()
                : loadGuardianEmails(JdbcClient.create(ds), matchedIds);
        Set<String> activeOptOutKeys = matchedIds.isEmpty()
                ? Set.of()
                : complianceGuard.optOutService().loadActiveOptOutKeys(ds);
        Instant evalNow = complianceGuard.settings().nowInstant();

        Map<Long, List<EligibleEmailRecipient>> recipientsByStudent = new LinkedHashMap<>();
        List<MissingWorkStudentItem> items = new ArrayList<>();
        int totalMissingItems = 0;
        int reachableStudents = 0;
        int noContactStudents = 0;
        int totalEligibleEmails = 0;
        int totalExcluded = 0;

        for (MatchedRaw m : matched) {
            long studentId = m.student().studentId();
            List<GuardianEmailRow> rows = guardiansByStudent.getOrDefault(studentId, List.of());
            List<EligibleEmailRecipient> eligible = new ArrayList<>();
            Set<String> seenEmailsForStudent = new LinkedHashSet<>();
            int suppressedCount = 0;

            for (GuardianEmailRow row : rows) {
                if (row.ended()) {
                    continue;
                }
                if (!complianceGuard.isGuardianLinkContactable(
                        false, row.flagsJson(), row.educationalRights(), OutreachPriority.ROUTINE)) {
                    suppressedCount++;
                    continue;
                }
                if (row.email() == null || row.email().isBlank()) {
                    continue;
                }
                boolean linkEmailOptOut = OutreachComplianceGuard.hasLinkChannelOptOut(
                        row.flagsJson(), OutreachChannel.EMAIL);
                ComplianceDecision decision = complianceGuard.evaluateWithSnapshot(
                        activeOptOutKeys,
                        OutreachChannel.EMAIL,
                        row.email(),
                        OutreachPriority.ROUTINE,
                        linkEmailOptOut,
                        evalNow);
                if (!decision.allowed() || decision.normalizedDestination() == null) {
                    suppressedCount++;
                    continue;
                }
                if (seenEmailsForStudent.add(decision.normalizedDestination())) {
                    eligible.add(new EligibleEmailRecipient(row.guardianId(), decision.normalizedDestination()));
                }
            }

            recipientsByStudent.put(studentId, List.copyOf(eligible));
            totalMissingItems += m.missingTitles().size();
            totalEligibleEmails += eligible.size();
            totalExcluded += suppressedCount;
            if (!eligible.isEmpty()) {
                reachableStudents++;
            } else {
                noContactStudents++;
            }

            String firstForMsg = (m.student().preferredFirstName() != null
                    && !m.student().preferredFirstName().isBlank())
                    ? m.student().preferredFirstName()
                    : m.student().firstName();
            items.add(new MissingWorkStudentItem(
                    studentId,
                    m.student().sisId(),
                    m.student().displayName(),
                    firstForMsg,
                    m.currentPercent(),
                    m.currentLetter(),
                    m.missingTitles().size(),
                    m.missingTitles(),
                    eligible.size(),
                    suppressedCount));
        }

        SectionSummary sec = gb.section();
        String sectionLabel = sec.courseCode() + " §" + sec.sectionNumber() + " · " + sec.courseTitle();
        MissingWorkOutreachPreview preview = new MissingWorkOutreachPreview(
                sectionId,
                sectionLabel,
                threshold,
                includeMissingFlagged,
                items.size(),
                totalMissingItems,
                reachableStudents,
                noContactStudents,
                totalEligibleEmails,
                totalExcluded,
                items);
        return new ResolvedMissingWork(gb, preview, recipientsByStudent);
    }

    private static Map<Long, List<GuardianEmailRow>> loadGuardianEmails(JdbcClient jdbc, Set<Long> studentIds) {
        Map<Long, List<GuardianEmailRow>> byStudent = new LinkedHashMap<>();
        String idsJson = JSON.writeValueAsString(new ArrayList<>(studentIds));
        List<GuardianEmailRow> rows = jdbc.sql("""
                SELECT sg.student_id, sg.guardian_id, g.email,
                       sg.educational_rights, sg.flags_json, sg.ended_at
                FROM dbo.student_guardians sg
                JOIN dbo.guardians g ON g.id = sg.guardian_id
                WHERE sg.student_id IN (SELECT CAST([value] AS BIGINT) FROM OPENJSON(?))
                ORDER BY CASE WHEN sg.emergency_priority IS NULL THEN 1 ELSE 0 END,
                         sg.emergency_priority, sg.id
                """)
                .param(idsJson)
                .query((rs, n) -> {
                    boolean rightsKnown = rs.getObject("educational_rights") != null;
                    boolean rights = rs.getBoolean("educational_rights");
                    return new GuardianEmailRow(
                            rs.getLong("student_id"),
                            rs.getLong("guardian_id"),
                            rs.getString("email"),
                            rightsKnown ? rights : null,
                            rs.getString("flags_json"),
                            rs.getTimestamp("ended_at") != null);
                })
                .list();
        for (GuardianEmailRow r : rows) {
            byStudent.computeIfAbsent(r.studentId(), k -> new ArrayList<>()).add(r);
        }
        return byStudent;
    }

    private static String renderStudentMessage(
            SectionSummary section, MissingWorkStudentItem item, String customTemplate) {
        String missingList = item.missingAssignmentTitles().isEmpty()
                ? "None currently flagged missing"
                : String.join(", ", item.missingAssignmentTitles());
        String gradeSummary = item.currentPercent() != null
                ? GradebookCalculator.formatCompact(item.currentPercent()) + "%"
                        + (item.currentLetter() != null ? " (" + item.currentLetter() + ")" : "")
                : "Not yet calculated";

        if (customTemplate != null && !customTemplate.isBlank()) {
            String rendered = customTemplate
                    .replace("{student_first_name}", item.firstNameForMessage())
                    .replace("{missing_list}", missingList)
                    .replace("{current_grade}", gradeSummary)
                    .replace("{course_title}", section.courseTitle());
            if (!rendered.contains(missingList) && !item.missingAssignmentTitles().isEmpty()) {
                rendered = rendered + "\n\nMissing assignments: " + missingList;
            }
            return rendered;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Hello,\n\n");
        sb.append("This is a progress update for ").append(item.firstNameForMessage())
                .append(" in ").append(section.courseTitle())
                .append(" (").append(section.courseCode()).append(" §").append(section.sectionNumber()).append(").\n");
        if (!item.missingAssignmentTitles().isEmpty()) {
            sb.append("Missing assignments: ").append(missingList).append(".\n");
        }
        if (item.currentPercent() != null) {
            sb.append("Current class standing: ").append(gradeSummary).append(".\n");
        }
        sb.append("\nPlease reach out if you would like to review a plan to complete this work.");
        return sb.toString();
    }
}
