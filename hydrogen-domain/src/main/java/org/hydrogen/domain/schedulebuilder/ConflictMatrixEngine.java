package org.hydrogen.domain.schedulebuilder;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.*;

/**
 * Pure-JVM conflict-matrix, singleton/doubleton, and teacher/room collision analyzer for the
 * Master Schedule Builder ({@code V016}).
 */
public final class ConflictMatrixEngine {

    private ConflictMatrixEngine() {}

    public record RequestFact(
            long requestId,
            long studentId,
            long courseId,
            String courseCode,
            String courseTitle,
            String priority) {}

    public record SectionFact(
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
            int maxSeats) {}

    public static ConflictMatrixReport analyze(List<RequestFact> requests, List<SectionFact> sections) {
        Map<Long, String> courseCodeById = new LinkedHashMap<>();
        Map<Long, String> courseTitleById = new LinkedHashMap<>();
        Map<Long, Integer> primaryCounts = new HashMap<>();
        Map<Long, Integer> alternateCounts = new HashMap<>();
        Map<Long, Set<Long>> studentPrimaryCourses = new HashMap<>();

        for (RequestFact r : requests) {
            courseCodeById.putIfAbsent(r.courseId(), r.courseCode());
            courseTitleById.putIfAbsent(r.courseId(), r.courseTitle());
            if ("primary".equalsIgnoreCase(r.priority())) {
                primaryCounts.merge(r.courseId(), 1, Integer::sum);
                studentPrimaryCourses.computeIfAbsent(r.studentId(), k -> new HashSet<>()).add(r.courseId());
            } else {
                alternateCounts.merge(r.courseId(), 1, Integer::sum);
            }
        }

        Map<Long, List<SectionFact>> sectionsByCourse = new HashMap<>();
        for (SectionFact s : sections) {
            courseCodeById.putIfAbsent(s.courseId(), s.courseCode());
            courseTitleById.putIfAbsent(s.courseId(), s.courseTitle());
            sectionsByCourse.computeIfAbsent(s.courseId(), k -> new ArrayList<>()).add(s);
        }

        // 1. Course demand & singleton/doubleton classification.
        List<CourseDemandRow> demand = new ArrayList<>();
        Map<Long, String> classByCourse = new HashMap<>();
        for (Long cid : courseCodeById.keySet()) {
            List<SectionFact> secList = sectionsByCourse.getOrDefault(cid, List.of());
            int secCount = secList.size();
            int seats = secList.stream().mapToInt(SectionFact::maxSeats).sum();
            String cls = switch (secCount) {
                case 0 -> "unscheduled";
                case 1 -> "singleton";
                case 2 -> "doubleton";
                default -> "multi";
            };
            classByCourse.put(cid, cls);
            demand.add(new CourseDemandRow(
                    cid, courseCodeById.get(cid), courseTitleById.get(cid),
                    primaryCounts.getOrDefault(cid, 0),
                    alternateCounts.getOrDefault(cid, 0),
                    secCount, seats, cls));
        }
        demand.sort(Comparator.comparingInt((CourseDemandRow d) -> classPriority(d.offeringClass()))
                .thenComparing(Comparator.comparingInt(CourseDemandRow::primaryRequests).reversed())
                .thenComparing(CourseDemandRow::courseCode));

        // 2. Pairwise student conflict matrix across primary requests.
        record PairKey(long a, long b) {}
        Map<PairKey, Integer> pairCounts = new HashMap<>();
        for (Set<Long> courses : studentPrimaryCourses.values()) {
            List<Long> sorted = new ArrayList<>(courses);
            sorted.sort(Long::compareTo);
            for (int i = 0; i < sorted.size(); i++) {
                for (int j = i + 1; j < sorted.size(); j++) {
                    pairCounts.merge(new PairKey(sorted.get(i), sorted.get(j)), 1, Integer::sum);
                }
            }
        }

        List<ConflictPair> conflicts = new ArrayList<>();
        List<ResourceCollision> collisions = new ArrayList<>();

        for (var entry : pairCounts.entrySet()) {
            long a = entry.getKey().a();
            long b = entry.getKey().b();
            int shared = entry.getValue();
            String clsA = classByCourse.getOrDefault(a, "unscheduled");
            String clsB = classByCourse.getOrDefault(b, "unscheduled");
            boolean hardCollision = false;
            if ("singleton".equals(clsA) && "singleton".equals(clsB)) {
                SectionFact sa = sectionsByCourse.get(a).getFirst();
                SectionFact sb = sectionsByCourse.get(b).getFirst();
                if (slotsOverlap(sa.bellPeriodId(), sa.rotationDayCode(), sb.bellPeriodId(), sb.rotationDayCode())) {
                    hardCollision = true;
                    collisions.add(new ResourceCollision(
                            "singleton_pair",
                            sa.courseCode() + " + " + sb.courseCode(),
                            sa.periodCode(),
                            shared + " student(s) requested both singleton courses placed in period " + sa.periodCode() + "."));
                }
            }
            conflicts.add(new ConflictPair(
                    a, courseCodeById.get(a), courseTitleById.get(a), clsA,
                    b, courseCodeById.get(b), courseTitleById.get(b), clsB,
                    shared, hardCollision));
        }
        conflicts.sort(Comparator.comparing(ConflictPair::hardSingletonCollision).reversed()
                .thenComparing(Comparator.comparingInt(ConflictPair::sharedStudentCount).reversed())
                .thenComparing(ConflictPair::courseACode)
                .thenComparing(ConflictPair::courseBCode));

        // 3. Teacher & Room period collisions across draft sections.
        for (int i = 0; i < sections.size(); i++) {
            SectionFact s1 = sections.get(i);
            for (int j = i + 1; j < sections.size(); j++) {
                SectionFact s2 = sections.get(j);
                if (!slotsOverlap(s1.bellPeriodId(), s1.rotationDayCode(), s2.bellPeriodId(), s2.rotationDayCode())) {
                    continue;
                }
                if (s1.teacherUserId() != null && s1.teacherUserId().equals(s2.teacherUserId())) {
                    String name = s1.teacherName() != null ? s1.teacherName() : "Teacher #" + s1.teacherUserId();
                    collisions.add(new ResourceCollision(
                            "teacher", name, s1.periodCode(),
                            s1.courseCode() + "-" + s1.sectionNumber() + " and "
                                    + s2.courseCode() + "-" + s2.sectionNumber()
                                    + " double-book " + name + " in period " + s1.periodCode() + "."));
                }
                String r1 = normalizeRoom(s1.room());
                String r2 = normalizeRoom(s2.room());
                if (r1 != null && r1.equals(r2)) {
                    collisions.add(new ResourceCollision(
                            "room", s1.room().trim(), s1.periodCode(),
                            s1.courseCode() + "-" + s1.sectionNumber() + " and "
                                    + s2.courseCode() + "-" + s2.sectionNumber()
                                    + " double-book room " + s1.room().trim() + " in period " + s1.periodCode() + "."));
                }
            }
        }

        return new ConflictMatrixReport(List.copyOf(demand), List.copyOf(conflicts), List.copyOf(collisions));
    }

    /** True when two (period, rotationDay) slots overlap in time. Null/blank rotation means daily (all days). */
    public static boolean slotsOverlap(long periodA, String dayA, long periodB, String dayB) {
        if (periodA != periodB) {
            return false;
        }
        String a = normalizeDay(dayA);
        String b = normalizeDay(dayB);
        if (a == null || b == null) {
            return true;
        }
        return a.equals(b);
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

    private static int classPriority(String offeringClass) {
        return switch (offeringClass) {
            case "singleton" -> 0;
            case "doubleton" -> 1;
            case "unscheduled" -> 2;
            default -> 3;
        };
    }
}
