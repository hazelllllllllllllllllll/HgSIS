package org.hydrogen.domain.schedulebuilder;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.RequestFact;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.SectionFact;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.*;

/**
 * Constraint-respecting automated student seat loader for the Master Schedule Builder ({@code V016}).
 *
 * <p>Strategy:
 * <ol>
 *   <li>Groups draft sections by course and ranks courses by tightness (singletons -&gt; doubletons -&gt; multi).</li>
 *   <li>Orders students with the most constrained requests first (MRV heuristic) for deterministic high placement rates.</li>
 *   <li>For each student, runs bounded exact backtracking across primary requests so picking the wrong section of a
 *       doubleton never starves another required course; breaks ties by choosing the least-loaded section to keep
 *       class sizes balanced!</li>
 *   <li>Guarantees zero period/rotation collisions and zero capacity overflows ({@code placed <= maxSeats}).</li>
 * </ol>
 */
public final class ScheduleSeatLoader {

    private ScheduleSeatLoader() {}

    public static SeatLoadResult load(List<RequestFact> requests, List<SectionFact> sections) {
        Map<Long, List<SectionFact>> sectionsByCourse = new HashMap<>();
        for (SectionFact s : sections) {
            sectionsByCourse.computeIfAbsent(s.courseId(), k -> new ArrayList<>()).add(s);
        }
        for (List<SectionFact> list : sectionsByCourse.values()) {
            list.sort(Comparator.comparingLong(SectionFact::sectionId));
        }

        // Group active requests by student.
        Map<Long, List<RequestFact>> primaryByStudent = new LinkedHashMap<>();
        Map<Long, List<RequestFact>> alternateByStudent = new LinkedHashMap<>();
        int totalPrimary = 0;

        for (RequestFact r : requests) {
            if ("primary".equalsIgnoreCase(r.priority())) {
                primaryByStudent.computeIfAbsent(r.studentId(), k -> new ArrayList<>()).add(r);
                totalPrimary++;
            } else {
                alternateByStudent.computeIfAbsent(r.studentId(), k -> new ArrayList<>()).add(r);
            }
        }

        // Order students: most constrained schedules first (most singletons DESC, most total requests DESC,
        // then lowest sum of section options ASC) so unconstrained students naturally backfill to balance class sizes.
        List<Long> studentIds = new ArrayList<>(primaryByStudent.keySet());
        studentIds.sort(Comparator
                .comparingInt((Long sid) -> singletonCount(primaryByStudent.get(sid), sectionsByCourse)).reversed()
                .thenComparing(Comparator.comparingInt((Long sid) -> primaryByStudent.get(sid).size()).reversed())
                .thenComparingInt(sid -> tightnessScore(primaryByStudent.get(sid), sectionsByCourse))
                .thenComparingLong(Long::longValue));

        Map<Long, Integer> seatLoad = new HashMap<>();
        for (SectionFact s : sections) {
            seatLoad.put(s.sectionId(), 0);
        }

        List<PlacementAssignment> allPlacements = new ArrayList<>();
        List<UnplacedRequest> allUnplaced = new ArrayList<>();
        int placedPrimary = 0;
        int placedAlternate = 0;

        for (long studentId : studentIds) {
            List<RequestFact> studentReqs = new ArrayList<>(primaryByStudent.get(studentId));
            // Order student's courses: singletons first, then doubletons, then multi-section.
            studentReqs.sort(Comparator
                    .comparingInt((RequestFact r) -> sectionsByCourse.getOrDefault(r.courseId(), List.of()).size())
                    .thenComparingLong(RequestFact::courseId));

            // Backtracking solver maximizes placed primary requests for this student while minimizing max load.
            BestSolution best = new BestSolution();
            solveStudent(studentReqs, 0, sectionsByCourse, seatLoad, new ArrayList<>(), new ArrayList<>(), best);

            Set<Long> placedCourseIds = new HashSet<>();
            List<SectionFact> chosenSections = best.sections;
            for (int i = 0; i < chosenSections.size(); i++) {
                SectionFact sec = chosenSections.get(i);
                RequestFact req = best.matchedRequests.get(i);
                seatLoad.merge(sec.sectionId(), 1, Integer::sum);
                allPlacements.add(new PlacementAssignment(studentId, sec.sectionId(), req.requestId()));
                placedCourseIds.add(req.courseId());
                placedPrimary++;
            }

            int unplacedCount = 0;
            for (RequestFact req : studentReqs) {
                if (!placedCourseIds.contains(req.courseId())) {
                    List<SectionFact> candidates = sectionsByCourse.getOrDefault(req.courseId(), List.of());
                    String reason = candidates.isEmpty()
                            ? "No draft section offered for " + req.courseCode()
                            : allFull(candidates, seatLoad)
                                    ? "All sections of " + req.courseCode() + " are at seat capacity"
                                    : "Period/rotation conflict with higher-priority course";
                    allUnplaced.add(new UnplacedRequest(studentId, req.courseId(), req.requestId(), reason));
                    unplacedCount++;
                }
            }

            // Fill missed primary slots using eligible alternate requests (if any).
            if (unplacedCount > 0) {
                List<SectionFact> occupied = new ArrayList<>(chosenSections);
                for (RequestFact alt : alternateByStudent.getOrDefault(studentId, List.of())) {
                    if (unplacedCount <= 0) {
                        break;
                    }
                    SectionFact pick = pickLeastLoadedAvailable(
                            sectionsByCourse.getOrDefault(alt.courseId(), List.of()), seatLoad, occupied);
                    if (pick != null) {
                        seatLoad.merge(pick.sectionId(), 1, Integer::sum);
                        occupied.add(pick);
                        allPlacements.add(new PlacementAssignment(studentId, pick.sectionId(), alt.requestId()));
                        placedAlternate++;
                        unplacedCount--;
                    }
                }
            }
        }

        BigDecimal rate = totalPrimary == 0
                ? new BigDecimal("100.00")
                : BigDecimal.valueOf(placedPrimary)
                        .multiply(new BigDecimal("100"))
                        .divide(BigDecimal.valueOf(totalPrimary), 2, RoundingMode.HALF_UP);

        return new SeatLoadResult(
                totalPrimary, placedPrimary, placedAlternate, rate,
                List.copyOf(allPlacements), List.copyOf(allUnplaced));
    }

    private static final class BestSolution {
        List<SectionFact> sections = List.of();
        List<RequestFact> matchedRequests = List.of();
        int loadPenalty = Integer.MAX_VALUE;
        int steps = 0;
    }

    private static void solveStudent(
            List<RequestFact> reqs,
            int index,
            Map<Long, List<SectionFact>> sectionsByCourse,
            Map<Long, Integer> seatLoad,
            List<SectionFact> currentSections,
            List<RequestFact> currentReqs,
            BestSolution best) {
        if (best.steps > 512) {
            return; // deterministic step cap for huge request sets
        }
        best.steps++;

        int remaining = reqs.size() - index;
        if (currentSections.size() + remaining < best.sections.size()) {
            return; // branch-and-bound prune
        }
        if (index == reqs.size()) {
            int penalty = 0;
            for (SectionFact s : currentSections) {
                penalty += seatLoad.getOrDefault(s.sectionId(), 0);
            }
            if (currentSections.size() > best.sections.size()
                    || (currentSections.size() == best.sections.size() && penalty < best.loadPenalty)) {
                best.sections = List.copyOf(currentSections);
                best.matchedRequests = List.copyOf(currentReqs);
                best.loadPenalty = penalty;
            }
            return;
        }

        RequestFact req = reqs.get(index);
        List<SectionFact> candidates = availableCandidates(
                sectionsByCourse.getOrDefault(req.courseId(), List.of()), seatLoad, currentSections);

        for (SectionFact cand : candidates) {
            currentSections.add(cand);
            currentReqs.add(req);
            solveStudent(reqs, index + 1, sectionsByCourse, seatLoad, currentSections, currentReqs, best);
            currentSections.removeLast();
            currentReqs.removeLast();
        }

        // Also allow skipping this course ONLY if we haven't already found a full placement for all remaining.
        if (candidates.isEmpty() || currentSections.size() + remaining - 1 >= best.sections.size()) {
            solveStudent(reqs, index + 1, sectionsByCourse, seatLoad, currentSections, currentReqs, best);
        }
    }

    private static List<SectionFact> availableCandidates(
            List<SectionFact> sections, Map<Long, Integer> seatLoad, List<SectionFact> occupied) {
        List<SectionFact> out = new ArrayList<>();
        for (SectionFact s : sections) {
            if (seatLoad.getOrDefault(s.sectionId(), 0) >= s.maxSeats()) {
                continue;
            }
            if (!conflictsWithAny(s, occupied)) {
                out.add(s);
            }
        }
        // Try least-loaded sections first so ties naturally balance class rosters!
        out.sort(Comparator.comparingInt((SectionFact s) -> seatLoad.getOrDefault(s.sectionId(), 0))
                .thenComparingLong(SectionFact::sectionId));
        return out;
    }

    private static SectionFact pickLeastLoadedAvailable(
            List<SectionFact> sections, Map<Long, Integer> seatLoad, List<SectionFact> occupied) {
        List<SectionFact> cands = availableCandidates(sections, seatLoad, occupied);
        return cands.isEmpty() ? null : cands.getFirst();
    }

    private static boolean conflictsWithAny(SectionFact candidate, List<SectionFact> occupied) {
        for (SectionFact o : occupied) {
            if (ConflictMatrixEngine.slotsOverlap(
                    candidate.bellPeriodId(), candidate.rotationDayCode(),
                    o.bellPeriodId(), o.rotationDayCode())) {
                return true;
            }
        }
        return false;
    }

    private static boolean allFull(List<SectionFact> candidates, Map<Long, Integer> seatLoad) {
        for (SectionFact s : candidates) {
            if (seatLoad.getOrDefault(s.sectionId(), 0) < s.maxSeats()) {
                return false;
            }
        }
        return true;
    }

    private static int singletonCount(List<RequestFact> reqs, Map<Long, List<SectionFact>> sectionsByCourse) {
        int count = 0;
        for (RequestFact r : reqs) {
            if (sectionsByCourse.getOrDefault(r.courseId(), List.of()).size() == 1) {
                count++;
            }
        }
        return count;
    }

    private static int tightnessScore(List<RequestFact> reqs, Map<Long, List<SectionFact>> sectionsByCourse) {
        int score = 0;
        for (RequestFact r : reqs) {
            int n = sectionsByCourse.getOrDefault(r.courseId(), List.of()).size();
            score += (n == 0 ? 100 : n);
        }
        return score;
    }
}
