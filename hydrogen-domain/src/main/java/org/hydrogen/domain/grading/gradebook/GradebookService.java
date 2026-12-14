package org.hydrogen.domain.grading.gradebook;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AccessibleSection;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.AssignmentRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.BatchSaveResult;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CategoryInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CellState;
import org.hydrogen.domain.grading.gradebook.GradebookModels.CategoryRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.GradingPeriodSummary;
import org.hydrogen.domain.grading.gradebook.GradebookModels.MutationResult;
import org.hydrogen.domain.grading.gradebook.GradebookModels.RosterStudent;
import org.hydrogen.domain.grading.gradebook.GradebookModels.ScoreCellInput;
import org.hydrogen.domain.grading.gradebook.GradebookModels.ScoreKey;
import org.hydrogen.domain.grading.gradebook.GradebookModels.ScoreRecord;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionGradebookView;
import org.hydrogen.domain.grading.gradebook.GradebookModels.SectionSummary;
import org.hydrogen.domain.grading.gradebook.GradebookModels.TermMarkRecord;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Domain service for section gradebook reads, category CRUD, assignment CRUD, and idempotent/optimistic batch
 * score persistence with {@code ActorContextConnection} audit attribution.
 */
public class GradebookService {

    private static final BigDecimal HUNDRED = new BigDecimal("100.000");
    private static final BigDecimal MAX_POINTS = new BigDecimal("999999.99");
    private static final BigDecimal MIN_POINTS = new BigDecimal("0.01");

    /** Most cells one batch save accepts (a 40-student, 100-assignment grid is 4,000; a JSON edit set is far smaller). */
    public static final int MAX_BATCH_CELLS = 4000;
    /** Most sections the gradebook index lists. */
    public static final int MAX_INDEX_SECTIONS = 500;

    private final GradebookAccessService access;
    private final StudentScopeService studentScope;

    public GradebookService(GradebookAccessService access, StudentScopeService studentScope) {
        this.access = Objects.requireNonNull(access, "access");
        this.studentScope = Objects.requireNonNull(studentScope, "studentScope");
    }

    /**
     * Loads the complete section gradebook view (section metadata, applicable grading periods, categories,
     * assignments, active roster, scores, exact BigDecimal grades, and staged term marks).
     */
    public Optional<SectionGradebookView> loadSectionGradebook(
            DataSource ds, long actorUserId, long sectionId, Long requestedGradingPeriodId) {
        Objects.requireNonNull(ds, "ds");
        JdbcClient jdbc = JdbcClient.create(ds);
        Optional<SectionSummary> maybeSection = loadSectionSummary(jdbc, sectionId);
        if (maybeSection.isEmpty()) {
            return Optional.empty();
        }
        SectionSummary section = maybeSection.get();
        List<GradingPeriodSummary> periods = loadApplicablePeriods(jdbc, section);
        GradingPeriodSummary selectedPeriod = selectPeriod(periods, requestedGradingPeriodId, access.today());

        List<CategoryRecord> categories = loadCategories(jdbc, sectionId);
        List<AssignmentRecord> assignments = selectedPeriod != null
                ? loadAssignments(jdbc, sectionId, selectedPeriod.id())
                : List.of();
        List<RosterStudent> roster = loadRoster(ds, jdbc, actorUserId, sectionId);

        List<Long> assignmentIds = assignments.stream().map(AssignmentRecord::id).toList();
        List<Long> studentIds = roster.stream().map(RosterStudent::studentId).toList();

        List<ScoreRecord> scoreList = loadScores(jdbc, assignmentIds, studentIds);
        Map<ScoreKey, ScoreRecord> scoresByKey = new LinkedHashMap<>();
        for (ScoreRecord s : scoreList) {
            scoresByKey.put(new ScoreKey(s.studentId(), s.assignmentId()), s);
        }

        GradingScaleRules.ResolvedScale scale = GradingScaleRules.loadForSchool(jdbc, section.schoolId());
        Map<Long, GradebookCalculator.StudentGradeResult> gradeResults = selectedPeriod != null
                ? GradebookCalculator.calculateSection(
                        studentIds,
                        categories.stream().map(CategoryRecord::toSpec).toList(),
                        assignments.stream().map(AssignmentRecord::toSpec).toList(),
                        scoreList.stream().map(ScoreRecord::toSpec).toList(),
                        scale.bands(),
                        section.gpaWeightTier())
                : Map.of();

        Map<Long, TermMarkRecord> termMarksByStudent = selectedPeriod != null
                ? loadTermMarks(jdbc, sectionId, selectedPeriod.id())
                : Map.of();

        BigDecimal totalWeight = categories.stream()
                .map(CategoryRecord::weightPercent)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(3, RoundingMode.HALF_UP);
        boolean weightedMode = categories.stream()
                .anyMatch(c -> c.weightPercent().compareTo(BigDecimal.ZERO) > 0);
        boolean editable = access.canEditGradebook(ds, actorUserId, sectionId);

        return Optional.of(new SectionGradebookView(
                section,
                periods,
                selectedPeriod,
                categories,
                assignments,
                roster,
                scoresByKey,
                gradeResults,
                termMarksByStudent,
                scale.name(),
                scale.bands(),
                weightedMode,
                totalWeight,
                editable));
    }

    // ---- Categories CRUD ------------------------------------------------------------------------------------

    public MutationResult<CategoryRecord> createCategory(
            DataSource ds, long actorUserId, long sectionId, CategoryInput input) {
        Objects.requireNonNull(ds, "ds");
        if (input == null) {
            return MutationResult.failure("Category details are required.");
        }
        String name = GradebookDb.clean(input.name());
        if (name == null || name.length() > 100) {
            return MutationResult.failure("Category name must be between 1 and 100 characters.");
        }
        BigDecimal normalizedWeight = normalizeWeight(input.weightPercent());
        if (normalizedWeight == null) {
            return MutationResult.failure("Category weight must be between 0 and 100.");
        }
        if (input.dropLowest() < 0) {
            return MutationResult.failure("Drop-lowest count cannot be negative.");
        }

        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            Optional<SectionSummary> maybeSection = loadSectionSummary(jdbc, sectionId);
            if (maybeSection.isEmpty()) {
                return MutationResult.failure("Section not found.");
            }
            String locked = lockedPeriodBlockingCategoryChange(jdbc, maybeSection.get());
            if (locked != null) {
                return MutationResult.failure(locked);
            }
            Integer dup = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.assignment_categories
                            WHERE section_id = ? AND active = 1 AND LOWER(name) = LOWER(?)
                            """)
                    .params(sectionId, name)
                    .query(Integer.class)
                    .single();
            if (dup != null && dup > 0) {
                return MutationResult.failure("A category named \"" + name + "\" already exists in this section.");
            }
            int sortOrder = input.sortOrder() != null
                    ? input.sortOrder()
                    : nextCategorySortOrder(jdbc, sectionId);

            long id = GradebookDb.insertId(jdbc, """
                            INSERT INTO dbo.assignment_categories
                                (section_id, name, weight_percent, drop_lowest, sort_order, active)
                            VALUES (?, ?, ?, ?, ?, 1)
                            """,
                    sectionId, name, GradebookDb.decimal(normalizedWeight), input.dropLowest(), sortOrder);
            return MutationResult.success(
                    new CategoryRecord(id, sectionId, name, normalizedWeight, input.dropLowest(), sortOrder, true));
        });
    }

    public MutationResult<CategoryRecord> updateCategory(
            DataSource ds, long actorUserId, long sectionId, long categoryId, CategoryInput input) {
        Objects.requireNonNull(ds, "ds");
        if (input == null) {
            return MutationResult.failure("Category details are required.");
        }
        String name = GradebookDb.clean(input.name());
        if (name == null || name.length() > 100) {
            return MutationResult.failure("Category name must be between 1 and 100 characters.");
        }
        BigDecimal normalizedWeight = normalizeWeight(input.weightPercent());
        if (normalizedWeight == null) {
            return MutationResult.failure("Category weight must be between 0 and 100.");
        }
        if (input.dropLowest() < 0) {
            return MutationResult.failure("Drop-lowest count cannot be negative.");
        }

        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            Optional<SectionSummary> maybeSection = loadSectionSummary(jdbc, sectionId);
            if (maybeSection.isEmpty()) {
                return MutationResult.failure("Section not found.");
            }
            String locked = lockedPeriodBlockingCategoryChange(jdbc, maybeSection.get());
            if (locked != null) {
                return MutationResult.failure(locked);
            }
            var existing = loadCategoryById(jdbc, sectionId, categoryId);
            if (existing.isEmpty()) {
                return MutationResult.failure("Category not found in this section.");
            }
            Integer dup = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.assignment_categories
                            WHERE section_id = ? AND active = 1 AND id <> ? AND LOWER(name) = LOWER(?)
                            """)
                    .params(sectionId, categoryId, name)
                    .query(Integer.class)
                    .single();
            if (dup != null && dup > 0) {
                return MutationResult.failure("Another category named \"" + name + "\" already exists in this section.");
            }
            int sortOrder = input.sortOrder() != null ? input.sortOrder() : existing.get().sortOrder();
            jdbc.sql("""
                            UPDATE dbo.assignment_categories
                            SET name = ?, weight_percent = ?, drop_lowest = ?, sort_order = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND section_id = ? AND active = 1
                            """)
                    .params(name, GradebookDb.decimal(normalizedWeight), input.dropLowest(), sortOrder, categoryId, sectionId)
                    .update();
            return MutationResult.success(
                    new CategoryRecord(categoryId, sectionId, name, normalizedWeight, input.dropLowest(), sortOrder, true));
        });
    }

    public MutationResult<Long> deleteCategory(DataSource ds, long actorUserId, long sectionId, long categoryId) {
        Objects.requireNonNull(ds, "ds");
        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            Optional<SectionSummary> maybeSection = loadSectionSummary(jdbc, sectionId);
            if (maybeSection.isEmpty()) {
                return MutationResult.failure("Section not found.");
            }
            if (loadCategoryById(jdbc, sectionId, categoryId).isEmpty()) {
                return MutationResult.failure("Category not found in this section.");
            }
            String locked = lockedPeriodBlockingCategoryChange(jdbc, maybeSection.get());
            if (locked != null) {
                return MutationResult.failure(locked);
            }
            jdbc.sql("""
                            UPDATE dbo.assignments
                            SET category_id = NULL, updated_at = SYSUTCDATETIME()
                            WHERE section_id = ? AND category_id = ? AND active = 1
                            """)
                    .params(sectionId, categoryId)
                    .update();
            jdbc.sql("""
                            UPDATE dbo.assignment_categories
                            SET active = 0, updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND section_id = ?
                            """)
                    .params(categoryId, sectionId)
                    .update();
            return MutationResult.success(categoryId);
        });
    }

    // ---- Assignments CRUD -----------------------------------------------------------------------------------

    public MutationResult<AssignmentRecord> createAssignment(
            DataSource ds, long actorUserId, long sectionId, AssignmentInput input) {
        Objects.requireNonNull(ds, "ds");
        String validationError = validateAssignmentInput(input);
        if (validationError != null) {
            return MutationResult.failure(validationError);
        }
        String title = GradebookDb.clean(input.title());
        String description = GradebookDb.clean(input.description());
        BigDecimal points = GradebookCalculator.roundBounded(input.pointsPossible(), 2);

        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            Optional<SectionSummary> maybeSection = loadSectionSummary(jdbc, sectionId);
            if (maybeSection.isEmpty()) {
                return MutationResult.failure("Section not found.");
            }
            Optional<GradingPeriodSummary> maybePeriod =
                    loadApplicablePeriodById(jdbc, maybeSection.get(), input.gradingPeriodId());
            if (maybePeriod.isEmpty()) {
                return MutationResult.failure("Select a valid grading period for this section.");
            }
            if (maybePeriod.get().isLocked()) {
                return MutationResult.failure("This grading period is locked and cannot be edited.");
            }
            if (input.categoryId() != null && loadCategoryById(jdbc, sectionId, input.categoryId()).isEmpty()) {
                return MutationResult.failure("Selected category does not belong to this section.");
            }
            int sortOrder = input.sortOrder() != null
                    ? input.sortOrder()
                    : nextAssignmentSortOrder(jdbc, sectionId, input.gradingPeriodId());

            long id = GradebookDb.insertId(jdbc, """
                            INSERT INTO dbo.assignments
                                (section_id, grading_period_id, category_id, title, description, points_possible,
                                 due_date, published, published_at, counts_in_grade, extra_credit,
                                 created_by_user_id, sort_order, active)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?,
                                    CASE WHEN ? = 1 THEN SYSUTCDATETIME() ELSE NULL END,
                                    ?, ?, ?, ?, 1)
                            """,
                    sectionId,
                    input.gradingPeriodId(),
                    GradebookDb.bigint(input.categoryId()),
                    title,
                    GradebookDb.text(description),
                    GradebookDb.decimal(points),
                    GradebookDb.date(input.dueDate()),
                    input.publishedToPortal() ? 1 : 0,
                    input.publishedToPortal() ? 1 : 0,
                    input.countsInGrade() ? 1 : 0,
                    input.extraCredit() ? 1 : 0,
                    actorUserId > 0 ? actorUserId : GradebookDb.bigint(null),
                    sortOrder);

            return MutationResult.success(loadAssignmentById(jdbc, sectionId, id).orElseThrow());
        });
    }

    public MutationResult<AssignmentRecord> updateAssignment(
            DataSource ds, long actorUserId, long sectionId, long assignmentId, AssignmentInput input) {
        Objects.requireNonNull(ds, "ds");
        String validationError = validateAssignmentInput(input);
        if (validationError != null) {
            return MutationResult.failure(validationError);
        }
        String title = GradebookDb.clean(input.title());
        String description = GradebookDb.clean(input.description());
        BigDecimal points = GradebookCalculator.roundBounded(input.pointsPossible(), 2);

        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            Optional<SectionSummary> maybeSection = loadSectionSummary(jdbc, sectionId);
            if (maybeSection.isEmpty()) {
                return MutationResult.failure("Section not found.");
            }
            Optional<AssignmentRecord> maybeExisting = loadAssignmentById(jdbc, sectionId, assignmentId);
            if (maybeExisting.isEmpty()) {
                return MutationResult.failure("Assignment not found in this section.");
            }
            AssignmentRecord existing = maybeExisting.get();
            Optional<GradingPeriodSummary> maybePeriod =
                    loadApplicablePeriodById(jdbc, maybeSection.get(), existing.gradingPeriodId());
            if (maybePeriod.isPresent() && maybePeriod.get().isLocked()) {
                return MutationResult.failure("This grading period is locked and cannot be edited.");
            }
            if (input.categoryId() != null && loadCategoryById(jdbc, sectionId, input.categoryId()).isEmpty()) {
                return MutationResult.failure("Selected category does not belong to this section.");
            }
            int sortOrder = input.sortOrder() != null ? input.sortOrder() : existing.sortOrder();
            int pubBit = input.publishedToPortal() ? 1 : 0;

            jdbc.sql("""
                            UPDATE dbo.assignments
                            SET category_id = ?,
                                title = ?,
                                description = ?,
                                points_possible = ?,
                                due_date = ?,
                                published = ?,
                                published_at = CASE
                                    WHEN ? = 1 AND published_at IS NULL THEN SYSUTCDATETIME()
                                    WHEN ? = 0 THEN NULL
                                    ELSE published_at END,
                                counts_in_grade = ?,
                                extra_credit = ?,
                                sort_order = ?,
                                updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND section_id = ? AND active = 1
                            """)
                    .params(
                            GradebookDb.bigint(input.categoryId()),
                            title,
                            GradebookDb.text(description),
                            GradebookDb.decimal(points),
                            GradebookDb.date(input.dueDate()),
                            pubBit,
                            pubBit,
                            pubBit,
                            input.countsInGrade() ? 1 : 0,
                            input.extraCredit() ? 1 : 0,
                            sortOrder,
                            assignmentId,
                            sectionId)
                    .update();

            return MutationResult.success(loadAssignmentById(jdbc, sectionId, assignmentId).orElseThrow());
        });
    }

    public MutationResult<Long> deleteAssignment(DataSource ds, long actorUserId, long sectionId, long assignmentId) {
        Objects.requireNonNull(ds, "ds");
        return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
            JdbcClient jdbc = client(conn);
            Optional<SectionSummary> maybeSection = loadSectionSummary(jdbc, sectionId);
            if (maybeSection.isEmpty()) {
                return MutationResult.failure("Section not found.");
            }
            Optional<AssignmentRecord> maybeExisting = loadAssignmentById(jdbc, sectionId, assignmentId);
            if (maybeExisting.isEmpty()) {
                return MutationResult.failure("Assignment not found in this section.");
            }
            Optional<GradingPeriodSummary> maybePeriod =
                    loadApplicablePeriodById(jdbc, maybeSection.get(), maybeExisting.get().gradingPeriodId());
            if (maybePeriod.isPresent() && maybePeriod.get().isLocked()) {
                return MutationResult.failure("This grading period is locked and cannot be edited.");
            }
            jdbc.sql("""
                            UPDATE dbo.assignments
                            SET active = 0, updated_at = SYSUTCDATETIME()
                            WHERE id = ? AND section_id = ?
                            """)
                    .params(assignmentId, sectionId)
                    .update();
            return MutationResult.success(assignmentId);
        });
    }

    // ---- Batch Score Upsert ---------------------------------------------------------------------------------

    /**
     * Atomically upserts/clears a batch of gradebook score cells for {@code (sectionId, gradingPeriodId)}.
     *
     * <p>Wraps all writes in {@link GradebookDb#auditedInTransaction} so {@code dbo.trg_gradebook_scores_record_changes}
     * attributes every change to {@code actorUserId}. Enforces idempotency (identical values perform no DB update)
     * and real optimistic concurrency: every UPDATE/DELETE is {@code WHERE id = ? AND updated_at = ?} (the client's
     * {@code expectedUpdatedAt} when given, otherwise the timestamp this transaction read) and must affect exactly one
     * row, or the whole batch rolls back with a conflict. Concurrent first inserts surface the unique-key violation
     * as a conflict, never a 500.
     *
     * <p>The result carries the server's current state for EVERY submitted cell (including unchanged and cleared
     * ones), so a client never has to guess what an untouched cell now holds.
     */
    public BatchSaveResult saveScoresBatch(
            DataSource ds,
            long actorUserId,
            long sectionId,
            long gradingPeriodId,
            List<ScoreCellInput> cells) {
        Objects.requireNonNull(ds, "ds");
        List<ScoreCellInput> inputs = cells == null ? List.of() : cells;
        if (inputs.size() > MAX_BATCH_CELLS) {
            return BatchSaveResult.failure("Too many scores in one save (at most " + MAX_BATCH_CELLS + " cells).");
        }
        Set<ScoreKey> submitted = new LinkedHashSet<>();
        for (ScoreCellInput cell : inputs) {
            if (cell != null && !submitted.add(new ScoreKey(cell.studentId(), cell.assignmentId()))) {
                return BatchSaveResult.failure("A score cell was submitted more than once in one save.");
            }
        }

        try {
            return GradebookDb.auditedInTransaction(ds, actorUserId, conn -> {
                JdbcClient jdbc = client(conn);
                Optional<SectionSummary> maybeSection = loadSectionSummary(jdbc, sectionId);
                if (maybeSection.isEmpty()) {
                    throw new RollbackBatch(BatchSaveResult.failure("Section not found."));
                }
                SectionSummary section = maybeSection.get();
                Optional<GradingPeriodSummary> maybePeriod =
                        loadApplicablePeriodById(jdbc, section, gradingPeriodId);
                if (maybePeriod.isEmpty()) {
                    throw new RollbackBatch(BatchSaveResult.failure("Select a valid grading period before saving scores."));
                }
                if (maybePeriod.get().isLocked()) {
                    throw new RollbackBatch(BatchSaveResult.failure("This grading period is locked and cannot be edited."));
                }

                List<CategoryRecord> categories = loadCategories(jdbc, sectionId);
                List<AssignmentRecord> assignments = loadAssignments(jdbc, sectionId, gradingPeriodId);
                Map<Long, AssignmentRecord> assignmentsById = new LinkedHashMap<>();
                for (AssignmentRecord a : assignments) {
                    assignmentsById.put(a.id(), a);
                }
                List<Long> rosterStudentIds = loadActiveRosterIds(jdbc, sectionId);
                Set<Long> rosterSet = new LinkedHashSet<>(rosterStudentIds);

                List<Long> assignmentIds = new ArrayList<>(assignmentsById.keySet());
                Map<ScoreKey, ScoreRecord> existingScores = new LinkedHashMap<>();
                for (ScoreRecord s : loadScores(jdbc, assignmentIds, rosterStudentIds)) {
                    existingScores.put(new ScoreKey(s.studentId(), s.assignmentId()), s);
                }

                int savedCount = 0;
                int deletedCount = 0;
                int unchangedCount = 0;
                Set<ScoreKey> touchedKeys = new LinkedHashSet<>();
                List<ScoreKey> submittedKeys = new ArrayList<>();

                for (ScoreCellInput cell : inputs) {
                    if (cell == null) {
                        continue;
                    }
                    AssignmentRecord assignment = assignmentsById.get(cell.assignmentId());
                    if (assignment == null) {
                        throw new RollbackBatch(BatchSaveResult.failure(
                                "Assignment " + cell.assignmentId() + " does not belong to this section and grading period."));
                    }
                    if (!rosterSet.contains(cell.studentId())) {
                        throw new RollbackBatch(BatchSaveResult.failure(
                                "Student " + cell.studentId() + " is not actively scheduled in this section."));
                    }

                    ScoreKey key = new ScoreKey(cell.studentId(), cell.assignmentId());
                    submittedKeys.add(key);
                    ScoreRecord existing = existingScores.get(key);
                    String conflictMessage = "Scores for \"" + assignment.title()
                            + "\" were updated in another session. Reload before saving.";

                    GradebookCalculator.ParsedScore parsed;
                    try {
                        parsed = resolveCell(cell, assignment, existing);
                    } catch (IllegalArgumentException e) {
                        throw new RollbackBatch(BatchSaveResult.failure(
                                assignment.title() + ": " + e.getMessage()));
                    }

                    // Row-existence expectations the SQL guard below cannot express. The timestamp expectation itself is
                    // enforced ONLY by the atomic UPDATE/DELETE predicate, never by a racy Java compare.
                    Instant expected = cell.expectedUpdatedAt();
                    if (existing == null && expected != null) {
                        throw new RollbackBatch(BatchSaveResult.conflict(conflictMessage));
                    }
                    Instant guard = expected != null
                            ? expected
                            : (existing == null ? null : existing.updatedAt());

                    if (parsed.cleared()) {
                        if (existing == null) {
                            unchangedCount++;
                            continue;
                        }
                        if (expected == null && cell.expectNoRow()) {
                            throw new RollbackBatch(BatchSaveResult.conflict(conflictMessage));
                        }
                        int deleted = jdbc.sql("DELETE FROM dbo.gradebook_scores WHERE id = ? AND updated_at = ?")
                                .params(existing.id(), utcLocal(guard))
                                .update();
                        if (deleted != 1) {
                            throw new RollbackBatch(BatchSaveResult.conflict(conflictMessage));
                        }
                        existingScores.remove(key);
                        deletedCount++;
                        touchedKeys.add(key);
                        continue;
                    }

                    BigDecimal newScore = parsed.rawScore();
                    ScoreStatus newStatus = parsed.status();
                    String newComment = cell.hasComment()
                            ? GradebookDb.clean(cell.comment())
                            : (existing != null ? existing.comment() : null);
                    if (newComment != null && newComment.length() > 1000) {
                        throw new RollbackBatch(BatchSaveResult.failure(
                                assignment.title() + ": Comments must be 1000 characters or fewer."));
                    }

                    if (existing != null) {
                        boolean sameScore = decimalEquals(existing.rawScore(), newScore);
                        boolean sameStatus = existing.status() == newStatus;
                        boolean sameComment = Objects.equals(existing.comment(), newComment);
                        if (sameScore && sameStatus && sameComment) {
                            unchangedCount++;
                            continue;
                        }
                        if (expected == null && cell.expectNoRow()) {
                            throw new RollbackBatch(BatchSaveResult.conflict(conflictMessage));
                        }
                        int updated = jdbc.sql("""
                                        UPDATE dbo.gradebook_scores
                                        SET raw_score = ?,
                                            status_code = ?,
                                            comment = ?,
                                            recorded_by_user_id = ?,
                                            recorded_at = SYSUTCDATETIME(),
                                            updated_at = SYSUTCDATETIME()
                                        WHERE id = ? AND updated_at = ?
                                        """)
                                .params(
                                        GradebookDb.decimal(newScore),
                                        newStatus.dbValue(),
                                        GradebookDb.text(newComment),
                                        actorUserId > 0 ? actorUserId : GradebookDb.bigint(null),
                                        existing.id(),
                                        utcLocal(guard))
                                .update();
                        if (updated != 1) {
                            throw new RollbackBatch(BatchSaveResult.conflict(conflictMessage));
                        }
                        savedCount++;
                        touchedKeys.add(key);
                    } else {
                        try {
                            GradebookDb.insertId(jdbc, """
                                            INSERT INTO dbo.gradebook_scores
                                                (assignment_id, student_id, raw_score, status_code, comment, recorded_by_user_id)
                                            VALUES (?, ?, ?, ?, ?, ?)
                                            """,
                                    cell.assignmentId(),
                                    cell.studentId(),
                                    GradebookDb.decimal(newScore),
                                    newStatus.dbValue(),
                                    GradebookDb.text(newComment),
                                    actorUserId > 0 ? actorUserId : GradebookDb.bigint(null));
                        } catch (DataIntegrityViolationException e) {
                            if (GradebookDb.isUniqueViolation(e)) {
                                throw new RollbackBatch(BatchSaveResult.conflict(conflictMessage));
                            }
                            throw e;
                        }
                        savedCount++;
                        touchedKeys.add(key);
                    }
                }

                // Reload current scores so returned updatedAt timestamps and grades reflect committed DB state.
                List<ScoreRecord> freshScores = loadScores(jdbc, assignmentIds, rosterStudentIds);
                GradingScaleRules.ResolvedScale scale = GradingScaleRules.loadForSchool(jdbc, section.schoolId());
                Map<Long, GradebookCalculator.StudentGradeResult> grades = GradebookCalculator.calculateSection(
                        rosterStudentIds,
                        categories.stream().map(CategoryRecord::toSpec).toList(),
                        assignments.stream().map(AssignmentRecord::toSpec).toList(),
                        freshScores.stream().map(ScoreRecord::toSpec).toList(),
                        scale.bands(),
                        section.gpaWeightTier());

                Map<ScoreKey, ScoreRecord> freshByKey = new LinkedHashMap<>();
                for (ScoreRecord s : freshScores) {
                    freshByKey.put(new ScoreKey(s.studentId(), s.assignmentId()), s);
                }
                List<ScoreRecord> touchedRecords = freshScores.stream()
                        .filter(s -> touchedKeys.contains(new ScoreKey(s.studentId(), s.assignmentId())))
                        .toList();
                List<CellState> cellStates = new ArrayList<>(submittedKeys.size());
                for (ScoreKey key : submittedKeys) {
                    cellStates.add(new CellState(key.studentId(), key.assignmentId(), freshByKey.get(key)));
                }

                return BatchSaveResult.success(
                        savedCount, deletedCount, unchangedCount, grades, touchedRecords, cellStates);
            });
        } catch (RollbackBatch rb) {
            return rb.result;
        }
    }

    private static GradebookCalculator.ParsedScore resolveCell(
            ScoreCellInput cell, AssignmentRecord assignment, ScoreRecord existing) {
        if (cell.rawInput() != null) {
            GradebookCalculator.ParsedScore parsed =
                    GradebookCalculator.parseShorthand(cell.rawInput(), assignment.pointsPossible());
            // "L" alone flags late while keeping previously earned points if present.
            if (parsed.status() == ScoreStatus.LATE && parsed.rawScore() == null
                    && existing != null && existing.rawScore() != null) {
                return new GradebookCalculator.ParsedScore(existing.rawScore(), ScoreStatus.LATE, false);
            }
            return parsed;
        }
        ScoreStatus status = cell.explicitStatus() == null ? ScoreStatus.SCORED : cell.explicitStatus();
        if (status == ScoreStatus.MISSING || status == ScoreStatus.EXEMPT || status == ScoreStatus.INCOMPLETE) {
            return new GradebookCalculator.ParsedScore(null, status, false);
        }
        BigDecimal raw = cell.rawScore();
        if (raw == null) {
            if (status == ScoreStatus.LATE) {
                BigDecimal preserved = existing != null ? existing.rawScore() : null;
                return new GradebookCalculator.ParsedScore(preserved, ScoreStatus.LATE, false);
            }
            return new GradebookCalculator.ParsedScore(null, ScoreStatus.SCORED, true);
        }
        BigDecimal rounded = GradebookCalculator.roundBounded(raw, 2);
        if (rounded.compareTo(BigDecimal.ZERO) < 0 || rounded.compareTo(MAX_POINTS) > 0) {
            throw new IllegalArgumentException("Points earned must be between 0 and 999999.99.");
        }
        return new GradebookCalculator.ParsedScore(rounded, status, false);
    }

    private static String validateAssignmentInput(AssignmentInput input) {
        if (input == null) {
            return "Assignment details are required.";
        }
        String title = GradebookDb.clean(input.title());
        if (title == null || title.length() > 200) {
            return "Assignment title must be between 1 and 200 characters.";
        }
        if (input.description() != null && input.description().trim().length() > 2000) {
            return "Assignment description must be 2000 characters or fewer.";
        }
        // Bound and round to the DB scale FIRST: 0.001 rounds to 0.00 and must not persist, and 1e20000000 must never
        // reach setScale.
        BigDecimal roundedPoints;
        try {
            roundedPoints = GradebookCalculator.roundBounded(input.pointsPossible(), 2);
        } catch (IllegalArgumentException e) {
            return "Points possible must be greater than 0 and at most 999999.99.";
        }
        if (roundedPoints == null
                || roundedPoints.compareTo(MIN_POINTS) < 0
                || roundedPoints.compareTo(MAX_POINTS) > 0) {
            return "Points possible must be greater than 0 and at most 999999.99.";
        }
        if (input.gradingPeriodId() <= 0) {
            return "Select a valid grading period.";
        }
        return null;
    }

    /** Weight rounded to the DB scale (3) and range-checked, or {@code null} when absurd / out of 0..100. */
    private static BigDecimal normalizeWeight(BigDecimal weight) {
        BigDecimal value = weight == null ? BigDecimal.ZERO : weight;
        BigDecimal rounded;
        try {
            rounded = GradebookCalculator.roundBounded(value, 3);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (rounded.compareTo(BigDecimal.ZERO) < 0 || rounded.compareTo(HUNDRED) > 0) {
            return null;
        }
        return rounded;
    }

    /**
     * Categories are section-wide: their weights and drop-lowest counts change the grade in EVERY grading period of
     * the section, so create/update/delete is refused while any applicable period that holds live assignments for
     * this section is locked (and not unlocked). The rule is derived from stored state, never from a client-sent
     * grading period.
     *
     * @return the refusal message, or {@code null} when the change is allowed
     */
    private static String lockedPeriodBlockingCategoryChange(JdbcClient jdbc, SectionSummary section) {
        for (GradingPeriodSummary period : loadApplicablePeriods(jdbc, section)) {
            if (!period.isLocked()) {
                continue;
            }
            Integer live = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.assignments
                            WHERE section_id = ? AND grading_period_id = ? AND active = 1
                            """)
                    .params(section.sectionId(), period.id())
                    .query(Integer.class)
                    .single();
            if (live != null && live > 0) {
                return "Categories cannot change while grading period \"" + period.name()
                        + "\" is locked: they set the weights for every period in this section.";
            }
        }
        return null;
    }

    // ---- Gradebook index ------------------------------------------------------------------------------------

    /** Sections {@code actorUserId} can open (edit or read-only), for the {@code GET /gradebook} index. */
    public List<AccessibleSection> listAccessibleSections(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        Map<Long, Boolean> ids = access.accessibleSections(ds, actorUserId, access.today(), MAX_INDEX_SECTIONS);
        if (ids.isEmpty()) {
            return List.of();
        }
        JdbcClient jdbc = JdbcClient.create(ds);
        List<AccessibleSection> sections = new ArrayList<>(ids.size());
        for (Map.Entry<Long, Boolean> entry : ids.entrySet()) {
            loadSectionSummary(jdbc, entry.getKey())
                    .ifPresent(summary -> sections.add(new AccessibleSection(summary, entry.getValue())));
        }
        return sections;
    }

    // ---- Shared internal queries (also used by TermMarkSyncService) -----------------------------------------

    static JdbcClient client(Connection conn) {
        return JdbcClient.create(new SingleConnectionDataSource(conn, true));
    }

    static Optional<SectionSummary> loadSectionSummary(JdbcClient jdbc, long sectionId) {
        return jdbc.sql("""
                        SELECT s.id AS section_id,
                               s.school_year_id,
                               sy.name AS school_year_name,
                               s.term_id,
                               t.name AS term_name,
                               s.school_id,
                               sc.name AS school_name,
                               s.host_school_id,
                               hs.name AS host_school_name,
                               s.course_id,
                               c.course_code,
                               c.title AS course_title,
                               c.credits AS course_credits,
                               c.gpa_weight_tier,
                               s.section_number,
                               s.room,
                               bp.code AS period_code
                        FROM dbo.sections s
                        JOIN dbo.school_years sy ON sy.id = s.school_year_id
                        JOIN dbo.schools sc ON sc.id = s.school_id
                        LEFT JOIN dbo.schools hs ON hs.id = s.host_school_id
                        LEFT JOIN dbo.terms t ON t.id = s.term_id
                        JOIN dbo.courses c ON c.id = s.course_id
                        LEFT JOIN dbo.bell_periods bp ON bp.id = s.bell_period_id
                        WHERE s.id = ? AND s.active = 1
                        """)
                .param(sectionId)
                .query((rs, n) -> {
                    long termIdVal = rs.getLong("term_id");
                    Long termId = rs.wasNull() ? null : termIdVal;
                    long hostVal = rs.getLong("host_school_id");
                    Long hostId = rs.wasNull() ? null : hostVal;
                    BigDecimal credits = rs.getBigDecimal("course_credits");
                    return new SectionSummary(
                            rs.getLong("section_id"),
                            rs.getLong("school_year_id"),
                            rs.getString("school_year_name"),
                            termId,
                            rs.getString("term_name"),
                            rs.getLong("school_id"),
                            rs.getString("school_name"),
                            hostId,
                            rs.getString("host_school_name"),
                            rs.getLong("course_id"),
                            rs.getString("course_code"),
                            rs.getString("course_title"),
                            credits != null ? credits : new BigDecimal("1.00"),
                            rs.getString("gpa_weight_tier"),
                            rs.getString("section_number"),
                            rs.getString("room"),
                            rs.getString("period_code"));
                })
                .optional();
    }

    static List<GradingPeriodSummary> loadApplicablePeriods(JdbcClient jdbc, SectionSummary section) {
        return jdbc.sql("""
                        SELECT gp.id, gp.school_year_id, gp.school_id, gp.term_id,
                               gp.code, gp.name, gp.starts_on, gp.ends_on,
                               gp.status, gp.posted_at, gp.unlocked_at, gp.unlock_reason
                        FROM dbo.grading_periods gp
                        WHERE gp.school_year_id = ?
                          AND (gp.school_id IS NULL OR gp.school_id = ?)
                          AND (? IS NULL OR gp.term_id IS NULL OR gp.term_id = ?)
                        ORDER BY gp.starts_on ASC, gp.id ASC
                        """)
                .params(section.schoolYearId(), section.schoolId(),
                        GradebookDb.bigint(section.termId()), GradebookDb.bigint(section.termId()))
                .query((rs, n) -> {
                    long schVal = rs.getLong("school_id");
                    Long schId = rs.wasNull() ? null : schVal;
                    long trmVal = rs.getLong("term_id");
                    Long trmId = rs.wasNull() ? null : trmVal;
                    return new GradingPeriodSummary(
                            rs.getLong("id"),
                            rs.getLong("school_year_id"),
                            schId,
                            trmId,
                            rs.getString("code"),
                            rs.getString("name"),
                            toLocalDate(rs.getDate("starts_on")),
                            toLocalDate(rs.getDate("ends_on")),
                            rs.getString("status"),
                            toInstant(rs.getTimestamp("posted_at")),
                            toInstant(rs.getTimestamp("unlocked_at")),
                            rs.getString("unlock_reason"));
                })
                .list();
    }

    static Optional<GradingPeriodSummary> loadApplicablePeriodById(
            JdbcClient jdbc, SectionSummary section, long gradingPeriodId) {
        return loadApplicablePeriods(jdbc, section).stream()
                .filter(p -> p.id() == gradingPeriodId)
                .findFirst();
    }

    static List<CategoryRecord> loadCategories(JdbcClient jdbc, long sectionId) {
        return jdbc.sql("""
                        SELECT id, section_id, name, weight_percent, drop_lowest, sort_order, active
                        FROM dbo.assignment_categories
                        WHERE section_id = ? AND active = 1
                        ORDER BY sort_order ASC, id ASC
                        """)
                .param(sectionId)
                .query((rs, n) -> new CategoryRecord(
                        rs.getLong("id"),
                        rs.getLong("section_id"),
                        rs.getString("name"),
                        rs.getBigDecimal("weight_percent"),
                        rs.getInt("drop_lowest"),
                        rs.getInt("sort_order"),
                        rs.getBoolean("active")))
                .list();
    }

    static Optional<CategoryRecord> loadCategoryById(JdbcClient jdbc, long sectionId, long categoryId) {
        return jdbc.sql("""
                        SELECT id, section_id, name, weight_percent, drop_lowest, sort_order, active
                        FROM dbo.assignment_categories
                        WHERE id = ? AND section_id = ? AND active = 1
                        """)
                .params(categoryId, sectionId)
                .query((rs, n) -> new CategoryRecord(
                        rs.getLong("id"),
                        rs.getLong("section_id"),
                        rs.getString("name"),
                        rs.getBigDecimal("weight_percent"),
                        rs.getInt("drop_lowest"),
                        rs.getInt("sort_order"),
                        rs.getBoolean("active")))
                .optional();
    }

    static List<AssignmentRecord> loadAssignments(JdbcClient jdbc, long sectionId, long gradingPeriodId) {
        return jdbc.sql("""
                        SELECT id, section_id, grading_period_id, category_id, title, description,
                               points_possible, due_date, published, published_at,
                               counts_in_grade, extra_credit, sort_order, active
                        FROM dbo.assignments
                        WHERE section_id = ? AND grading_period_id = ? AND active = 1
                        ORDER BY sort_order ASC, CASE WHEN due_date IS NULL THEN 1 ELSE 0 END ASC, due_date ASC, id ASC
                        """)
                .params(sectionId, gradingPeriodId)
                .query(GradebookService::mapAssignment)
                .list();
    }

    static Optional<AssignmentRecord> loadAssignmentById(JdbcClient jdbc, long sectionId, long assignmentId) {
        return jdbc.sql("""
                        SELECT id, section_id, grading_period_id, category_id, title, description,
                               points_possible, due_date, published, published_at,
                               counts_in_grade, extra_credit, sort_order, active
                        FROM dbo.assignments
                        WHERE id = ? AND section_id = ? AND active = 1
                        """)
                .params(assignmentId, sectionId)
                .query(GradebookService::mapAssignment)
                .optional();
    }

    static List<Long> loadActiveRosterIds(JdbcClient jdbc, long sectionId) {
        return jdbc.sql("""
                        SELECT DISTINCT ss.student_id
                        FROM dbo.student_schedules ss
                        WHERE ss.section_id = ? AND ss.status = N'active'
                        ORDER BY ss.student_id ASC
                        """)
                .param(sectionId)
                .query(Long.class)
                .list();
    }

    static List<ScoreRecord> loadScores(JdbcClient jdbc, List<Long> assignmentIds, List<Long> studentIds) {
        if (assignmentIds.isEmpty() || studentIds.isEmpty()) {
            return List.of();
        }
        String aPlaceholders = placeholders(assignmentIds.size());
        String sPlaceholders = placeholders(studentIds.size());
        List<Object> params = new ArrayList<>(assignmentIds.size() + studentIds.size());
        params.addAll(assignmentIds);
        params.addAll(studentIds);
        return jdbc.sql("""
                        SELECT id, assignment_id, student_id, raw_score, status_code, comment,
                               recorded_by_user_id, recorded_at, updated_at
                        FROM dbo.gradebook_scores
                        WHERE assignment_id IN (""" + aPlaceholders + ") AND student_id IN (" + sPlaceholders + ")")
                .params(params.toArray())
                .query((rs, n) -> {
                    long recByVal = rs.getLong("recorded_by_user_id");
                    Long recBy = rs.wasNull() ? null : recByVal;
                    return new ScoreRecord(
                            rs.getLong("id"),
                            rs.getLong("assignment_id"),
                            rs.getLong("student_id"),
                            rs.getBigDecimal("raw_score"),
                            ScoreStatus.fromDbValue(rs.getString("status_code")).orElse(ScoreStatus.SCORED),
                            rs.getString("comment"),
                            recBy,
                            utcInstant(rs.getObject("recorded_at", LocalDateTime.class)),
                            utcInstant(rs.getObject("updated_at", LocalDateTime.class)));
                })
                .list();
    }

    static Map<Long, TermMarkRecord> loadTermMarks(JdbcClient jdbc, long sectionId, long gradingPeriodId) {
        List<TermMarkRecord> rows = jdbc.sql("""
                        SELECT id, student_id, section_id, grading_period_id, school_year_id, school_id,
                               percentage, letter_grade, gpa_points, credits_attempted, credits_earned,
                               comment, status, posted_by_user_id, posted_at, approved_by_user_id, approved_at
                        FROM dbo.term_marks
                        WHERE section_id = ? AND grading_period_id = ?
                        ORDER BY student_id ASC
                        """)
                .params(sectionId, gradingPeriodId)
                .query((rs, n) -> {
                    long postByVal = rs.getLong("posted_by_user_id");
                    Long postBy = rs.wasNull() ? null : postByVal;
                    long appByVal = rs.getLong("approved_by_user_id");
                    Long appBy = rs.wasNull() ? null : appByVal;
                    return new TermMarkRecord(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("section_id"),
                            rs.getLong("grading_period_id"),
                            rs.getLong("school_year_id"),
                            rs.getLong("school_id"),
                            rs.getBigDecimal("percentage"),
                            rs.getString("letter_grade"),
                            rs.getBigDecimal("gpa_points"),
                            rs.getBigDecimal("credits_attempted"),
                            rs.getBigDecimal("credits_earned"),
                            rs.getString("comment"),
                            rs.getString("status"),
                            postBy,
                            toInstant(rs.getTimestamp("posted_at")),
                            appBy,
                            toInstant(rs.getTimestamp("approved_at")));
                })
                .list();
        Map<Long, TermMarkRecord> byStudent = new LinkedHashMap<>();
        for (TermMarkRecord row : rows) {
            byStudent.put(row.studentId(), row);
        }
        return byStudent;
    }

    private List<RosterStudent> loadRoster(DataSource ds, JdbcClient jdbc, long actorUserId, long sectionId) {
        List<RawRosterRow> rawRows = jdbc.sql("""
                        SELECT st.id AS student_id,
                               st.sis_id,
                               st.first_name,
                               st.last_name,
                               st.preferred_first_name,
                               st.grade_level,
                               ss.seat_number
                        FROM dbo.student_schedules ss
                        JOIN dbo.students st ON st.id = ss.student_id
                        WHERE ss.section_id = ? AND ss.status = N'active'
                        ORDER BY LOWER(st.last_name) ASC, LOWER(st.first_name) ASC, st.id ASC
                        """)
                .param(sectionId)
                .query((rs, n) -> new RawRosterRow(
                        rs.getLong("student_id"),
                        rs.getString("sis_id"),
                        rs.getString("first_name"),
                        rs.getString("last_name"),
                        rs.getString("preferred_first_name"),
                        rs.getString("grade_level"),
                        rs.getString("seat_number")))
                .list();
        if (rawRows.isEmpty()) {
            return List.of();
        }
        Set<Long> viewableIds = visibleProfileStudentIds(ds, jdbc, actorUserId,
                rawRows.stream().map(RawRosterRow::studentId).toList());
        return rawRows.stream()
                .map(r -> new RosterStudent(
                        r.studentId(), r.sisId(), r.firstName(), r.lastName(), r.preferredFirstName(),
                        r.gradeLevel(), r.seatNumber(), viewableIds.contains(r.studentId())))
                .toList();
    }

    private Set<Long> visibleProfileStudentIds(DataSource ds, JdbcClient jdbc, long actorUserId, List<Long> studentIds) {
        if (actorUserId <= 0 || studentIds.isEmpty()) {
            return Set.of();
        }
        StudentScopeService.ScopeFilter filter = studentScope.viewFilter(ds, actorUserId);
        if (filter.isNone()) {
            return Set.of();
        }
        if (filter.isUnrestricted()) {
            return Set.copyOf(studentIds);
        }
        String inClause = placeholders(studentIds.size());
        List<Object> params = new ArrayList<>(studentIds.size() + filter.params().size());
        params.addAll(studentIds);
        params.addAll(filter.params());
        List<Long> found = jdbc.sql(
                        "SELECT s.id FROM dbo.students s WHERE s.id IN (" + inClause + ") AND (" + filter.sql() + ")")
                .params(params.toArray())
                .query(Long.class)
                .list();
        return Set.copyOf(found);
    }

    private static GradingPeriodSummary selectPeriod(
            List<GradingPeriodSummary> periods, Long requestedId, LocalDate today) {
        if (periods.isEmpty()) {
            return null;
        }
        if (requestedId != null) {
            for (GradingPeriodSummary p : periods) {
                if (p.id() == requestedId) {
                    return p;
                }
            }
        }
        for (GradingPeriodSummary p : periods) {
            if (p.startsOn() != null && p.endsOn() != null
                    && !today.isBefore(p.startsOn()) && !today.isAfter(p.endsOn())) {
                return p;
            }
        }
        GradingPeriodSummary latestStarted = null;
        for (GradingPeriodSummary p : periods) {
            if (p.startsOn() != null && !today.isBefore(p.startsOn())) {
                latestStarted = p;
            }
        }
        return latestStarted != null ? latestStarted : periods.get(0);
    }

    private static int nextCategorySortOrder(JdbcClient jdbc, long sectionId) {
        Integer max = jdbc.sql(
                        "SELECT COALESCE(MAX(sort_order), 0) FROM dbo.assignment_categories WHERE section_id = ? AND active = 1")
                .param(sectionId)
                .query(Integer.class)
                .single();
        return (max == null ? 0 : max) + 10;
    }

    private static int nextAssignmentSortOrder(JdbcClient jdbc, long sectionId, long gradingPeriodId) {
        Integer max = jdbc.sql("""
                        SELECT COALESCE(MAX(sort_order), 0)
                        FROM dbo.assignments
                        WHERE section_id = ? AND grading_period_id = ? AND active = 1
                        """)
                .params(sectionId, gradingPeriodId)
                .query(Integer.class)
                .single();
        return (max == null ? 0 : max) + 10;
    }

    private static AssignmentRecord mapAssignment(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        long catVal = rs.getLong("category_id");
        Long categoryId = rs.wasNull() ? null : catVal;
        return new AssignmentRecord(
                rs.getLong("id"),
                rs.getLong("section_id"),
                rs.getLong("grading_period_id"),
                categoryId,
                rs.getString("title"),
                rs.getString("description"),
                rs.getBigDecimal("points_possible"),
                toLocalDate(rs.getDate("due_date")),
                rs.getBoolean("published"),
                toInstant(rs.getTimestamp("published_at")),
                rs.getBoolean("counts_in_grade"),
                rs.getBoolean("extra_credit"),
                rs.getInt("sort_order"),
                rs.getBoolean("active"));
    }

    private static boolean decimalEquals(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.compareTo(b) == 0;
    }

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    private static LocalDate toLocalDate(Date d) {
        return d == null ? null : d.toLocalDate();
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    /** Score timestamps are written by {@code SYSUTCDATETIME()}; read them as UTC wall time, independent of the JVM zone. */
    private static Instant utcInstant(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC);
    }

    /** The UTC wall-clock value to bind against a {@code DATETIME2(3)} column (millisecond precision). */
    private static LocalDateTime utcLocal(Instant instant) {
        return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private record RawRosterRow(
            long studentId,
            String sisId,
            String firstName,
            String lastName,
            String preferredFirstName,
            String gradeLevel,
            String seatNumber) {}

    private static final class RollbackBatch extends RuntimeException {
        final BatchSaveResult result;

        RollbackBatch(BatchSaveResult result) {
            super(result.error(), null, false, false);
            this.result = result;
        }
    }
}
