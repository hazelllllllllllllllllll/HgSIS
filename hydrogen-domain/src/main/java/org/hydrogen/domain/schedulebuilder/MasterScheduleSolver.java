package org.hydrogen.domain.schedulebuilder;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.RequestFact;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.SectionFact;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.ConflictMatrixReport;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.ConflictPair;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.PlacementAssignment;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.ResourceCollision;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.SeatLoadResult;

/**
 * Deterministic algorithmic master-schedule period solver and seat-load balancer ({@code V093}).
 *
 * <p>Pipeline:
 * <ol>
 *   <li>Constructs a course-conflict graph from {@link ConflictMatrixEngine#analyze} over active primary
 *       course requests;</li>
 *   <li>In {@link SolverMode#PLACE_AND_LOAD}, places unlocked {@code scenario_sections} across available
 *       {@code (bell_period_id, rotation_day_code)} slots using degree-ordered greedy placement followed by
 *       bounded local-move and pairwise local-swap hill-climbing to eliminate teacher, room, and singleton
 *       collisions while preserving locked sections untouched;</li>
 *   <li>Loads student seats with {@link ScheduleSeatLoader#load};</li>
 *   <li>Applies conflict-free seat-load smoothing across multi-section courses to minimize exact
 *       {@link BigDecimal} seat-load variance without ever exceeding {@code max_seats} or introducing period
 *       overlaps.</li>
 * </ol>
 */
public final class MasterScheduleSolver {

    private static final int MAX_LOCAL_SEARCH_PASSES = 40;
    private static final int MAX_SMOOTHING_MOVES = 200;

    private static final long PENALTY_TEACHER_COLLISION = 100_000L;
    private static final long PENALTY_ROOM_COLLISION = 100_000L;
    private static final long PENALTY_SINGLETON_CONFLICT_PER_STUDENT = 10_000L;
    private static final long PENALTY_SAME_COURSE_OVERLAP = 500L;
    private static final long PENALTY_SHARED_REQUEST_WEIGHT = 10L;

    private static final BigDecimal MAX_STORED_VARIANCE = new BigDecimal("9999.99");
    private static final BigDecimal ZERO_SCALE_2 = new BigDecimal("0.00");

    private MasterScheduleSolver() {}

    public enum SolverMode {
        PLACE_AND_LOAD("place_and_load"),
        REBALANCE_ONLY("rebalance_only");

        private final String dbValue;

        SolverMode(String dbValue) {
            this.dbValue = dbValue;
        }

        public String dbValue() {
            return dbValue;
        }

        public static SolverMode fromDb(String raw) {
            if (raw == null || raw.isBlank()) {
                return PLACE_AND_LOAD;
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            for (SolverMode mode : values()) {
                if (mode.dbValue.equals(norm)) {
                    return mode;
                }
            }
            throw new IllegalArgumentException("Unsupported solver mode: " + raw);
        }
    }

    public record SlotCandidate(long bellPeriodId, String periodCode, String rotationDayCode) {
        public SlotCandidate {
            if (bellPeriodId <= 0) {
                throw new IllegalArgumentException("bellPeriodId must be positive");
            }
            periodCode = periodCode == null ? "P" + bellPeriodId : periodCode.trim();
            rotationDayCode = normalizeDay(rotationDayCode);
        }

        public boolean matchesSlot(long periodId, String dayCode) {
            return bellPeriodId == periodId && Objects.equals(rotationDayCode, normalizeDay(dayCode));
        }
    }

    public record SolvableSection(
            long sectionId,
            long courseId,
            String courseCode,
            String courseTitle,
            String sectionNumber,
            long bellPeriodId,
            String periodCode,
            String rotationDayCode,
            Long teacherUserId,
            String teacherName,
            String room,
            int maxSeats,
            boolean locked) {

        public SolvableSection {
            rotationDayCode = normalizeDay(rotationDayCode);
        }

        public SolvableSection withSlot(SlotCandidate slot) {
            Objects.requireNonNull(slot, "slot");
            return new SolvableSection(
                    sectionId,
                    courseId,
                    courseCode,
                    courseTitle,
                    sectionNumber,
                    slot.bellPeriodId(),
                    slot.periodCode(),
                    slot.rotationDayCode(),
                    teacherUserId,
                    teacherName,
                    room,
                    maxSeats,
                    locked);
        }

        public SectionFact toSectionFact() {
            return new SectionFact(
                    sectionId,
                    courseId,
                    courseCode,
                    courseTitle,
                    sectionNumber,
                    bellPeriodId,
                    periodCode,
                    rotationDayCode,
                    teacherUserId,
                    teacherName,
                    room,
                    maxSeats);
        }
    }

    public record SectionPlacementMove(
            long sectionId,
            long courseId,
            String courseCode,
            String sectionNumber,
            long fromBellPeriodId,
            String fromRotationDayCode,
            long toBellPeriodId,
            String toRotationDayCode) {}

    public record SolverDiagnostics(
            int totalSections,
            int lockedSections,
            int movedSections,
            int initialResourceCollisions,
            int finalResourceCollisions,
            int initialSingletonCollisions,
            int finalSingletonCollisions,
            int swapIterations,
            int smoothedStudents,
            BigDecimal initialLoadVariance,
            BigDecimal finalLoadVariance,
            List<String> warnings) {

        public SolverDiagnostics {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    public record SolverResult(
            SolverMode mode,
            List<SolvableSection> solvedSections,
            List<SectionPlacementMove> sectionMoves,
            SeatLoadResult seatLoadResult,
            ConflictMatrixReport conflictReport,
            BigDecimal loadVariance,
            SolverDiagnostics diagnostics) {

        public SolverResult {
            solvedSections = List.copyOf(solvedSections);
            sectionMoves = List.copyOf(sectionMoves);
        }
    }

    /**
     * Runs algorithmic period placement (for {@link SolverMode#PLACE_AND_LOAD}) and/or constraint-respecting
     * seat loading plus load-balance smoothing across {@code sections}.
     */
    public static SolverResult solve(
            List<RequestFact> requests,
            List<SolvableSection> sections,
            List<SlotCandidate> availableSlots,
            SolverMode mode) {
        List<RequestFact> safeRequests = requests == null ? List.of() : List.copyOf(requests);
        List<SolvableSection> inputSections = sections == null
                ? List.of()
                : sections.stream()
                        .sorted(Comparator.comparingLong(SolvableSection::sectionId))
                        .toList();
        SolverMode effectiveMode = mode == null ? SolverMode.PLACE_AND_LOAD : mode;
        List<SlotCandidate> slots = normalizeSlots(availableSlots, inputSections);

        ConflictMatrixReport initialReport = ConflictMatrixEngine.analyze(safeRequests, toSectionFacts(inputSections));

        // Build conflict graph & course metadata from ConflictMatrixEngine output.
        Map<Long, Map<Long, Integer>> conflictGraph = new HashMap<>();
        Map<Long, Integer> courseWeightedDegree = new HashMap<>();
        for (ConflictPair cp : initialReport.conflicts()) {
            conflictGraph.computeIfAbsent(cp.courseAId(), k -> new HashMap<>())
                    .put(cp.courseBId(), cp.sharedStudentCount());
            conflictGraph.computeIfAbsent(cp.courseBId(), k -> new HashMap<>())
                    .put(cp.courseAId(), cp.sharedStudentCount());
            courseWeightedDegree.merge(cp.courseAId(), cp.sharedStudentCount(), Integer::sum);
            courseWeightedDegree.merge(cp.courseBId(), cp.sharedStudentCount(), Integer::sum);
        }

        Map<Long, Integer> primaryDemandByCourse = new HashMap<>();
        for (RequestFact r : safeRequests) {
            if ("primary".equalsIgnoreCase(r.priority())) {
                primaryDemandByCourse.merge(r.courseId(), 1, Integer::sum);
            }
        }

        Map<Long, Integer> sectionCountByCourse = new HashMap<>();
        for (SolvableSection s : inputSections) {
            sectionCountByCourse.merge(s.courseId(), 1, Integer::sum);
        }

        List<SolvableSection> placed;
        int swapIterations = 0;

        if (effectiveMode == SolverMode.PLACE_AND_LOAD && !slots.isEmpty() && !inputSections.isEmpty()) {
            PlacementOutcome outcome = placeAndOptimize(
                    inputSections, slots, conflictGraph, courseWeightedDegree, primaryDemandByCourse, sectionCountByCourse);
            placed = outcome.sections();
            swapIterations = outcome.iterations();
        } else {
            placed = inputSections;
        }

        // Preserve deterministic order by sectionId.
        List<SolvableSection> solvedOrdered = placed.stream()
                .sorted(Comparator.comparingLong(SolvableSection::sectionId))
                .toList();

        // Compute section moves relative to initial positions.
        Map<Long, SolvableSection> originalById = new HashMap<>();
        for (SolvableSection s : inputSections) {
            originalById.put(s.sectionId(), s);
        }
        List<SectionPlacementMove> moves = new ArrayList<>();
        int lockedCount = 0;
        for (SolvableSection after : solvedOrdered) {
            if (after.locked()) {
                lockedCount++;
            }
            SolvableSection before = originalById.get(after.sectionId());
            if (before != null
                    && (before.bellPeriodId() != after.bellPeriodId()
                            || !Objects.equals(before.rotationDayCode(), after.rotationDayCode()))) {
                moves.add(new SectionPlacementMove(
                        after.sectionId(),
                        after.courseId(),
                        after.courseCode(),
                        after.sectionNumber(),
                        before.bellPeriodId(),
                        before.rotationDayCode(),
                        after.bellPeriodId(),
                        after.rotationDayCode()));
            }
        }

        // Load student seats using ScheduleSeatLoader, then smooth seat loads across multi-section courses.
        List<SectionFact> solvedFacts = toSectionFacts(solvedOrdered);
        SeatLoadResult initialLoad = ScheduleSeatLoader.load(safeRequests, solvedFacts);
        BigDecimal initialVariance = computeLoadVariance(solvedOrdered, initialLoad.placements());

        SmoothingOutcome smoothed = smoothSeatLoads(solvedOrdered, initialLoad.placements());
        SeatLoadResult finalLoad = new SeatLoadResult(
                initialLoad.totalPrimaryRequests(),
                initialLoad.placedPrimaryRequests(),
                initialLoad.placedAlternateRequests(),
                initialLoad.placementRatePct(),
                smoothed.placements(),
                initialLoad.unplaced());
        BigDecimal finalVariance = computeLoadVariance(solvedOrdered, finalLoad.placements());

        ConflictMatrixReport finalReport = ConflictMatrixEngine.analyze(safeRequests, solvedFacts);

        List<String> warnings = new ArrayList<>();
        for (ResourceCollision col : finalReport.resourceCollisions()) {
            warnings.add(col.kind() + ": " + col.detail());
        }

        int initialResourceCount = countTeacherAndRoomCollisions(initialReport);
        int finalResourceCount = countTeacherAndRoomCollisions(finalReport);

        SolverDiagnostics diagnostics = new SolverDiagnostics(
                solvedOrdered.size(),
                lockedCount,
                moves.size(),
                initialResourceCount,
                finalResourceCount,
                initialReport.hardSingletonCollisionCount(),
                finalReport.hardSingletonCollisionCount(),
                swapIterations,
                smoothed.movedStudents(),
                initialVariance,
                finalVariance,
                warnings);

        return new SolverResult(
                effectiveMode,
                solvedOrdered,
                moves,
                finalLoad,
                finalReport,
                finalVariance,
                diagnostics);
    }

    /**
     * Computes exact {@link BigDecimal} within-course seat-load variance across all multi-section courses
     * (scale 2, {@link RoundingMode#HALF_UP}). Returns {@code 0.00} when no course has 2+ sections.
     */
    public static BigDecimal computeLoadVariance(
            List<SolvableSection> sections, List<PlacementAssignment> placements) {
        if (sections == null || sections.isEmpty()) {
            return ZERO_SCALE_2;
        }
        Map<Long, List<SolvableSection>> byCourse = new LinkedHashMap<>();
        for (SolvableSection s : sections) {
            byCourse.computeIfAbsent(s.courseId(), k -> new ArrayList<>()).add(s);
        }

        Map<Long, Integer> counts = new HashMap<>();
        for (SolvableSection s : sections) {
            counts.put(s.sectionId(), 0);
        }
        if (placements != null) {
            for (PlacementAssignment p : placements) {
                counts.merge(p.scenarioSectionId(), 1, Integer::sum);
            }
        }

        BigDecimal sumSquaredDeviations = BigDecimal.ZERO;
        int multiSectionTotal = 0;

        for (List<SolvableSection> courseSections : byCourse.values()) {
            if (courseSections.size() < 2) {
                continue;
            }
            BigDecimal sum = BigDecimal.ZERO;
            for (SolvableSection s : courseSections) {
                sum = sum.add(BigDecimal.valueOf(counts.getOrDefault(s.sectionId(), 0)));
            }
            BigDecimal countBd = BigDecimal.valueOf(courseSections.size());
            BigDecimal mean = sum.divide(countBd, MathContext.DECIMAL128);
            for (SolvableSection s : courseSections) {
                BigDecimal diff = BigDecimal.valueOf(counts.getOrDefault(s.sectionId(), 0)).subtract(mean);
                sumSquaredDeviations = sumSquaredDeviations.add(diff.multiply(diff, MathContext.DECIMAL128));
            }
            multiSectionTotal += courseSections.size();
        }

        if (multiSectionTotal == 0) {
            return ZERO_SCALE_2;
        }
        BigDecimal variance = sumSquaredDeviations
                .divide(BigDecimal.valueOf(multiSectionTotal), 6, RoundingMode.HALF_UP)
                .setScale(2, RoundingMode.HALF_UP);
        return variance.compareTo(MAX_STORED_VARIANCE) > 0 ? MAX_STORED_VARIANCE : variance;
    }

    // ---- Period Placement & Local Search ----------------------------------------------------------------

    private record PlacementOutcome(List<SolvableSection> sections, int iterations) {}

    private static PlacementOutcome placeAndOptimize(
            List<SolvableSection> inputSections,
            List<SlotCandidate> slots,
            Map<Long, Map<Long, Integer>> conflictGraph,
            Map<Long, Integer> courseWeightedDegree,
            Map<Long, Integer> primaryDemandByCourse,
            Map<Long, Integer> sectionCountByCourse) {

        List<SolvableSection> locked = new ArrayList<>();
        List<SolvableSection> unlocked = new ArrayList<>();
        for (SolvableSection s : inputSections) {
            if (s.locked()) {
                locked.add(s);
            } else {
                unlocked.add(s);
            }
        }
        if (unlocked.isEmpty()) {
            return new PlacementOutcome(inputSections, 0);
        }

        // Order unlocked sections: singletons first, then highest conflict degree, highest demand,
        // most resource constraints (teacher/room), then deterministic sectionId.
        unlocked.sort(Comparator
                .comparingInt((SolvableSection s) -> offeringTightnessRank(sectionCountByCourse.getOrDefault(s.courseId(), 1)))
                .thenComparing(Comparator.comparingInt(
                        (SolvableSection s) -> courseWeightedDegree.getOrDefault(s.courseId(), 0)).reversed())
                .thenComparing(Comparator.comparingInt(
                        (SolvableSection s) -> primaryDemandByCourse.getOrDefault(s.courseId(), 0)).reversed())
                .thenComparing(Comparator.comparingInt(MasterScheduleSolver::resourceConstraintRank).reversed())
                .thenComparingLong(SolvableSection::sectionId));

        // Phase 1: Greedy degree-ordered slot placement.
        List<SolvableSection> schedule = new ArrayList<>(inputSections.size());
        schedule.addAll(locked);

        for (SolvableSection sec : unlocked) {
            SlotCandidate bestSlot = null;
            long bestCost = Long.MAX_VALUE;
            for (SlotCandidate slot : slots) {
                SolvableSection candidate = sec.withSlot(slot);
                long cost = incrementalCost(candidate, schedule, conflictGraph, sectionCountByCourse);
                // Mild preference for staying put on exact ties to avoid needless grid churn.
                if (slot.matchesSlot(sec.bellPeriodId(), sec.rotationDayCode())) {
                    cost -= 1L;
                }
                if (cost < bestCost) {
                    bestCost = cost;
                    bestSlot = slot;
                }
            }
            schedule.add(bestSlot != null ? sec.withSlot(bestSlot) : sec);
        }

        // Phase 2: Bounded local-move and pairwise local-swap optimization over unlocked indices.
        int unlockedStart = locked.size();
        int n = schedule.size();
        long currentObjective = totalObjective(schedule, conflictGraph, sectionCountByCourse);
        int iterations = 0;

        for (int pass = 0; pass < MAX_LOCAL_SEARCH_PASSES && currentObjective > 0; pass++) {
            boolean improved = false;

            // 2a. Single-section relocations.
            for (int i = unlockedStart; i < n; i++) {
                SolvableSection cur = schedule.get(i);
                SlotCandidate bestSlot = null;
                long bestObj = currentObjective;

                for (SlotCandidate slot : slots) {
                    if (slot.matchesSlot(cur.bellPeriodId(), cur.rotationDayCode())) {
                        continue;
                    }
                    schedule.set(i, cur.withSlot(slot));
                    long obj = totalObjective(schedule, conflictGraph, sectionCountByCourse);
                    if (obj < bestObj) {
                        bestObj = obj;
                        bestSlot = slot;
                    }
                }

                if (bestSlot != null) {
                    schedule.set(i, cur.withSlot(bestSlot));
                    currentObjective = bestObj;
                    improved = true;
                    iterations++;
                } else {
                    schedule.set(i, cur);
                }
            }

            // 2b. Pairwise swaps between unlocked sections in distinct slots.
            for (int i = unlockedStart; i < n; i++) {
                for (int j = i + 1; j < n; j++) {
                    SolvableSection a = schedule.get(i);
                    SolvableSection b = schedule.get(j);
                    if (a.bellPeriodId() == b.bellPeriodId()
                            && Objects.equals(a.rotationDayCode(), b.rotationDayCode())) {
                        continue;
                    }
                    SlotCandidate slotA = new SlotCandidate(a.bellPeriodId(), a.periodCode(), a.rotationDayCode());
                    SlotCandidate slotB = new SlotCandidate(b.bellPeriodId(), b.periodCode(), b.rotationDayCode());
                    schedule.set(i, a.withSlot(slotB));
                    schedule.set(j, b.withSlot(slotA));
                    long obj = totalObjective(schedule, conflictGraph, sectionCountByCourse);
                    if (obj < currentObjective) {
                        currentObjective = obj;
                        improved = true;
                        iterations++;
                    } else {
                        schedule.set(i, a);
                        schedule.set(j, b);
                    }
                }
            }

            if (!improved) {
                break;
            }
        }

        return new PlacementOutcome(schedule, iterations);
    }

    private static long incrementalCost(
            SolvableSection candidate,
            List<SolvableSection> existing,
            Map<Long, Map<Long, Integer>> conflictGraph,
            Map<Long, Integer> sectionCountByCourse) {
        long cost = 0L;
        int slotOccupancy = 0;
        for (SolvableSection other : existing) {
            if (other.bellPeriodId() == candidate.bellPeriodId()
                    && Objects.equals(other.rotationDayCode(), candidate.rotationDayCode())) {
                slotOccupancy++;
            }
            cost += pairPenalty(candidate, other, conflictGraph, sectionCountByCourse);
        }
        return cost + slotOccupancy;
    }

    private static long totalObjective(
            List<SolvableSection> schedule,
            Map<Long, Map<Long, Integer>> conflictGraph,
            Map<Long, Integer> sectionCountByCourse) {
        long total = 0L;
        int n = schedule.size();
        for (int i = 0; i < n; i++) {
            SolvableSection a = schedule.get(i);
            for (int j = i + 1; j < n; j++) {
                total += pairPenalty(a, schedule.get(j), conflictGraph, sectionCountByCourse);
            }
        }
        return total;
    }

    private static long pairPenalty(
            SolvableSection a,
            SolvableSection b,
            Map<Long, Map<Long, Integer>> conflictGraph,
            Map<Long, Integer> sectionCountByCourse) {
        if (!ConflictMatrixEngine.slotsOverlap(
                a.bellPeriodId(), a.rotationDayCode(), b.bellPeriodId(), b.rotationDayCode())) {
            return 0L;
        }
        long penalty = 0L;
        if (a.teacherUserId() != null && a.teacherUserId().equals(b.teacherUserId())) {
            penalty += PENALTY_TEACHER_COLLISION;
        }
        String ra = normalizeRoom(a.room());
        String rb = normalizeRoom(b.room());
        if (ra != null && ra.equals(rb)) {
            penalty += PENALTY_ROOM_COLLISION;
        }
        if (a.courseId() == b.courseId()) {
            penalty += PENALTY_SAME_COURSE_OVERLAP;
            return penalty;
        }

        int shared = conflictGraph.getOrDefault(a.courseId(), Map.of()).getOrDefault(b.courseId(), 0);
        if (shared > 0) {
            int countA = sectionCountByCourse.getOrDefault(a.courseId(), 1);
            int countB = sectionCountByCourse.getOrDefault(b.courseId(), 1);
            if (countA == 1 && countB == 1) {
                penalty += PENALTY_SINGLETON_CONFLICT_PER_STUDENT * shared;
            } else if (countA == 1 || countB == 1) {
                penalty += (PENALTY_SHARED_REQUEST_WEIGHT * 3L) * shared;
            } else {
                penalty += PENALTY_SHARED_REQUEST_WEIGHT * shared;
            }
        }
        return penalty;
    }

    // ---- Seat-Load Smoothing ----------------------------------------------------------------------------

    private record SmoothingOutcome(List<PlacementAssignment> placements, int movedStudents) {}

    private static SmoothingOutcome smoothSeatLoads(
            List<SolvableSection> sections, List<PlacementAssignment> initialPlacements) {
        if (sections.size() < 2 || initialPlacements.isEmpty()) {
            return new SmoothingOutcome(initialPlacements, 0);
        }

        Map<Long, SolvableSection> sectionById = new HashMap<>();
        Map<Long, List<SolvableSection>> sectionsByCourse = new LinkedHashMap<>();
        Map<Long, Integer> loadBySection = new HashMap<>();

        for (SolvableSection s : sections) {
            sectionById.put(s.sectionId(), s);
            sectionsByCourse.computeIfAbsent(s.courseId(), k -> new ArrayList<>()).add(s);
            loadBySection.put(s.sectionId(), 0);
        }

        List<PlacementAssignment> mutablePlacements = new ArrayList<>(initialPlacements);
        Map<Long, List<Integer>> placementIndicesByStudent = new HashMap<>();
        Map<Long, List<Integer>> placementIndicesBySection = new HashMap<>();

        for (int idx = 0; idx < mutablePlacements.size(); idx++) {
            PlacementAssignment p = mutablePlacements.get(idx);
            loadBySection.merge(p.scenarioSectionId(), 1, Integer::sum);
            placementIndicesByStudent.computeIfAbsent(p.studentId(), k -> new ArrayList<>()).add(idx);
            placementIndicesBySection.computeIfAbsent(p.scenarioSectionId(), k -> new ArrayList<>()).add(idx);
        }

        int movedStudents = 0;
        for (int step = 0; step < MAX_SMOOTHING_MOVES; step++) {
            boolean movedAny = false;

            for (List<SolvableSection> courseSections : sectionsByCourse.values()) {
                if (courseSections.size() < 2) {
                    continue;
                }
                List<SolvableSection> sortedDesc = new ArrayList<>(courseSections);
                sortedDesc.sort(Comparator
                        .comparingInt((SolvableSection s) -> loadBySection.getOrDefault(s.sectionId(), 0)).reversed()
                        .thenComparingLong(SolvableSection::sectionId));

                SolvableSection heaviest = sortedDesc.getFirst();
                SolvableSection lightest = sortedDesc.getLast();
                int heavyLoad = loadBySection.getOrDefault(heaviest.sectionId(), 0);
                int lightLoad = loadBySection.getOrDefault(lightest.sectionId(), 0);

                if (heavyLoad - lightLoad < 2) {
                    continue;
                }

                // Try moving one eligible student from a heavier section to a strictly lighter section with room.
                boolean courseMoved = false;
                for (SolvableSection from : sortedDesc) {
                    int fromLoad = loadBySection.getOrDefault(from.sectionId(), 0);
                    List<Integer> fromIndices = new ArrayList<>(
                            placementIndicesBySection.getOrDefault(from.sectionId(), List.of()));
                    fromIndices.sort(Comparator.comparingLong(i -> mutablePlacements.get(i).studentId()));

                    for (int targetIdx = sortedDesc.size() - 1; targetIdx >= 0; targetIdx--) {
                        SolvableSection to = sortedDesc.get(targetIdx);
                        int toLoad = loadBySection.getOrDefault(to.sectionId(), 0);
                        if (from.sectionId() == to.sectionId() || fromLoad - toLoad < 2 || toLoad >= to.maxSeats()) {
                            continue;
                        }
                        for (int placementIdx : fromIndices) {
                            PlacementAssignment pa = mutablePlacements.get(placementIdx);
                            if (canStudentMoveToSection(
                                    pa.studentId(), placementIdx, to, mutablePlacements, placementIndicesByStudent, sectionById)) {
                                mutablePlacements.set(
                                        placementIdx,
                                        new PlacementAssignment(pa.studentId(), to.sectionId(), pa.courseRequestId()));
                                loadBySection.put(from.sectionId(), fromLoad - 1);
                                loadBySection.put(to.sectionId(), toLoad + 1);
                                placementIndicesBySection.get(from.sectionId()).remove(Integer.valueOf(placementIdx));
                                placementIndicesBySection.computeIfAbsent(to.sectionId(), k -> new ArrayList<>())
                                        .add(placementIdx);
                                movedStudents++;
                                movedAny = true;
                                courseMoved = true;
                                break;
                            }
                        }
                        if (courseMoved) {
                            break;
                        }
                    }
                    if (courseMoved) {
                        break;
                    }
                }
            }

            if (!movedAny) {
                break;
            }
        }

        return new SmoothingOutcome(List.copyOf(mutablePlacements), movedStudents);
    }

    private static boolean canStudentMoveToSection(
            long studentId,
            int movingPlacementIdx,
            SolvableSection target,
            List<PlacementAssignment> placements,
            Map<Long, List<Integer>> indicesByStudent,
            Map<Long, SolvableSection> sectionById) {
        for (int idx : indicesByStudent.getOrDefault(studentId, List.of())) {
            if (idx == movingPlacementIdx) {
                continue;
            }
            PlacementAssignment otherPlacement = placements.get(idx);
            SolvableSection other = sectionById.get(otherPlacement.scenarioSectionId());
            if (other != null
                    && ConflictMatrixEngine.slotsOverlap(
                            target.bellPeriodId(), target.rotationDayCode(),
                            other.bellPeriodId(), other.rotationDayCode())) {
                return false;
            }
        }
        return true;
    }

    // ---- Utility helpers --------------------------------------------------------------------------------

    private static List<SlotCandidate> normalizeSlots(
            List<SlotCandidate> availableSlots, List<SolvableSection> sections) {
        Map<String, SlotCandidate> dedup = new LinkedHashMap<>();
        if (availableSlots != null) {
            for (SlotCandidate sc : availableSlots) {
                if (sc != null) {
                    dedup.putIfAbsent(slotKey(sc.bellPeriodId(), sc.rotationDayCode()), sc);
                }
            }
        }
        if (dedup.isEmpty()) {
            for (SolvableSection s : sections) {
                dedup.putIfAbsent(
                        slotKey(s.bellPeriodId(), s.rotationDayCode()),
                        new SlotCandidate(s.bellPeriodId(), s.periodCode(), s.rotationDayCode()));
            }
        }
        return dedup.values().stream()
                .sorted(Comparator.comparingLong(SlotCandidate::bellPeriodId)
                        .thenComparing(s -> s.rotationDayCode() == null ? "" : s.rotationDayCode()))
                .toList();
    }

    private static String slotKey(long periodId, String dayCode) {
        return periodId + "|" + (dayCode == null ? "" : dayCode);
    }

    private static List<SectionFact> toSectionFacts(List<SolvableSection> sections) {
        return sections.stream().map(SolvableSection::toSectionFact).toList();
    }

    private static int offeringTightnessRank(int sectionCount) {
        return switch (sectionCount) {
            case 0, 1 -> 0;
            case 2 -> 1;
            default -> 2;
        };
    }

    private static int resourceConstraintRank(SolvableSection s) {
        int rank = 0;
        if (s.teacherUserId() != null) {
            rank += 2;
        }
        if (normalizeRoom(s.room()) != null) {
            rank += 1;
        }
        return rank;
    }

    private static int countTeacherAndRoomCollisions(ConflictMatrixReport report) {
        int count = 0;
        for (ResourceCollision c : report.resourceCollisions()) {
            if ("teacher".equals(c.kind()) || "room".equals(c.kind())) {
                count++;
            }
        }
        return count;
    }

    private static String normalizeDay(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    private static String normalizeRoom(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }
}
