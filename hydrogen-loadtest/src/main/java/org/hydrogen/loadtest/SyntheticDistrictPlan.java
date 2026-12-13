package org.hydrogen.loadtest;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.SplittableRandom;

/**
 * Deterministic seeded ({@link SplittableRandom}) synthetic multi-district topology and 8 a.m.
 * attendance rush workload planner.
 *
 * <p>The default topology models 20 districts ({@code district-01.localtest.me} ..
 * {@code district-20.localtest.me}, or the configured hostnames), 50,000 students with disjoint
 * IDs per district, elementary/middle/high schools, section rosters of 28–35 students, and a
 * weighted 8 a.m. bell-rush mix: 45% attendance submit, 20% smart-home load, 20% quick-jump
 * search and 15% student record, plus cross-district isolation probes (about 5% of measured
 * requests, and at least one targeting each district when there are two or more). Where the count
 * allows ({@link LoadTestConfig#minimumMeasuredRequests}), every district gets at least one request of
 * every normal endpoint.
 */
public record SyntheticDistrictPlan(
        long seed,
        int totalStudents,
        int totalSections,
        List<SyntheticDistrict> districts,
        Map<EndpointKind, String> pathTemplates) {

    private static final String[] SURNAMES = {
        "Adams", "Anderson", "Baker", "Barnes", "Bell", "Bennett", "Brooks", "Brown",
        "Butler", "Campbell", "Carter", "Clark", "Coleman", "Collins", "Cook", "Cooper",
        "Cox", "Davis", "Diaz", "Edwards", "Evans", "Flores", "Foster", "Garcia",
        "Gomez", "Gonzalez", "Gray", "Green", "Hall", "Harris", "Hayes", "Hernandez",
        "Hill", "Howard", "Hughes", "Jackson", "James", "Jenkins", "Johnson", "Jones",
        "Kelly", "King", "Lee", "Lewis", "Long", "Lopez", "Martin", "Martinez",
        "Miller", "Mitchell", "Moore", "Morgan", "Morris", "Murphy", "Nelson", "Nguyen",
        "Parker", "Patel", "Perez", "Perry", "Peterson", "Phillips", "Powell", "Price"
    };

    private static final String[] COURSE_CODES = {
        "HOMEROOM-AM", "ELA-101", "MATH-101", "SCI-101", "HIST-101",
        "ALG-201", "BIO-201", "CHEM-301", "CIVICS-201", "ART-105"
    };

    private static final int NORMAL_KINDS = 4;
    private static final long WARMUP_SCHEDULE_SALT = 0xBF58_476D_1CE4_E5B9L;
    private static final long MEASURED_SCHEDULE_SALT = 0x9E37_79B9_7F4A_7C15L;

    public SyntheticDistrictPlan {
        districts = List.copyOf(Objects.requireNonNull(districts, "districts"));
        pathTemplates = Map.copyOf(Objects.requireNonNull(pathTemplates, "pathTemplates"));
    }

    public record SyntheticStudent(
            long studentId,
            String uic,
            String lastName,
            int gradeLevel) {}

    public record SyntheticSection(
            long sectionId,
            int schoolId,
            String courseCode,
            List<SyntheticStudent> roster) {
        public SyntheticSection {
            roster = roster instanceof StudentSliceList ? roster : List.copyOf(roster);
        }
    }

    public record SyntheticSchool(
            int schoolId,
            String name,
            String level,
            List<SyntheticSection> sections,
            int studentCount) {
        public SyntheticSchool {
            sections = List.copyOf(sections);
        }
    }

    public record SyntheticDistrict(
            int districtNumber,
            String slug,
            String hostname,
            String markerToken,
            List<SyntheticSchool> schools,
            List<SyntheticSection> sections,
            List<SyntheticStudent> students,
            List<Long> fixtureStudentIds) {
        public SyntheticDistrict {
            fixtureStudentIds = fixtureStudentIds == null ? List.of() : List.copyOf(fixtureStudentIds);
            schools = List.copyOf(schools);
            sections = List.copyOf(sections);
            students = students instanceof StudentSliceList ? students : List.copyOf(students);
        }
    }

    public record LoadRequestSpec(
            int sequence,
            SyntheticDistrict targetDistrict,
            EndpointKind endpointKind,
            String method,
            String pathAndQuery,
            String requestBody,
            String contentType,
            String probedForeignDistrictSlug,
            long probedForeignStudentId) {}

    /** The marker a district's responses carry, e.g. {@code TENANT_MARKER:district-07}. */
    public static String markerFor(String slug) {
        return "TENANT_MARKER:" + slug;
    }

    /** The synthetic hostname of district {@code number} of {@code count}, e.g. {@code district-07.localtest.me}. */
    public static String syntheticHostname(int number, int count) {
        return "district-" + zeroPad(number, Math.max(2, String.valueOf(count).length())) + ".localtest.me";
    }

    /** The district with this slug, or {@code null}. */
    public SyntheticDistrict districtBySlug(String slug) {
        for (SyntheticDistrict d : districts) {
            if (d.slug().equals(slug)) {
                return d;
            }
        }
        return null;
    }

    public static SyntheticDistrictPlan generate(LoadTestConfig config) {
        Objects.requireNonNull(config, "config");
        SplittableRandom rng = new SplittableRandom(config.seed());

        int districtCount = config.districtCount();
        int totalStudents = config.totalStudents();
        int[] countsPerDistrict = partitionStudentsAcrossDistricts(totalStudents, districtCount, rng);

        List<SyntheticDistrict> districts = new ArrayList<>(districtCount);
        int totalSections = 0;

        for (int d = 0; d < districtCount; d++) {
            int districtNum = d + 1;
            String hostname = config.districtHostnames().isEmpty()
                    ? syntheticHostname(districtNum, districtCount)
                    : config.districtHostnames().get(d);
            String slug = LoadTestConfig.slugOf(hostname);
            String markerToken = markerFor(slug);

            int districtStudentCount = countsPerDistrict[d];
            long studentIdBase = districtNum * 1_000_000L;
            long uicBase = 1_000_000_000L + (districtNum * 10_000_000L);
            int sectionIdBase = districtNum * 10_000;
            int schoolIdBase = districtNum * 100;

            // Compact primitive table (2 bytes per student) + immutable flyweight List slices
            byte[] surnameIndices = new byte[districtStudentCount];
            byte[] gradeLevels = new byte[districtStudentCount];
            int s = 0;
            while (s + 6 <= districtStudentCount) {
                long bits = rng.nextLong();
                for (int k = 0; k < 6; k++) {
                    int chunk = (int) (bits & 0x3FFL);
                    bits >>>= 10;
                    surnameIndices[s + k] = (byte) (chunk & 63);
                    gradeLevels[s + k] = (byte) (((chunk >>> 6) & 15) % 13);
                }
                s += 6;
            }
            while (s < districtStudentCount) {
                surnameIndices[s] = (byte) rng.nextInt(SURNAMES.length);
                gradeLevels[s] = (byte) rng.nextInt(13);
                s++;
            }

            StudentSliceList districtStudents = new StudentSliceList(
                    studentIdBase,
                    uicBase,
                    surnameIndices,
                    gradeLevels,
                    0,
                    districtStudentCount);

            // Partition district students into section rosters of 28..35 students
            List<Integer> sectionSizes = partitionIntoRosterSizes(districtStudentCount, rng);
            int schoolCount = districtStudentCount >= 336 ? 3 : 1;
            String[] levels = schoolCount == 3
                    ? new String[] {"ELEMENTARY", "MIDDLE", "HIGH"}
                    : new String[] {"K12"};
            String[] suffixes = schoolCount == 3
                    ? new String[] {"Elementary", "Middle", "High"}
                    : new String[] {"Community School"};

            @SuppressWarnings("unchecked")
            List<SyntheticSection>[] schoolBuckets = new List[schoolCount];
            int[] schoolStudentTotals = new int[schoolCount];
            for (int sc = 0; sc < schoolCount; sc++) {
                schoolBuckets[sc] = new ArrayList<>();
            }

            List<SyntheticSection> districtSections = new ArrayList<>(sectionSizes.size());
            int cursor = 0;
            for (int secIdx = 0; secIdx < sectionSizes.size(); secIdx++) {
                int size = sectionSizes.get(secIdx);
                int schoolIdx = secIdx % schoolCount;
                int schoolId = schoolIdBase + schoolIdx + 1;
                long sectionId = sectionIdBase + secIdx + 1L;
                String courseCode = COURSE_CODES[rng.nextInt(COURSE_CODES.length)];
                List<SyntheticStudent> roster = districtStudents.slice(cursor, size);
                cursor += size;

                SyntheticSection section = new SyntheticSection(sectionId, schoolId, courseCode, roster);
                districtSections.add(section);
                schoolBuckets[schoolIdx].add(section);
                schoolStudentTotals[schoolIdx] += size;
            }

            List<SyntheticSchool> schools = new ArrayList<>(schoolCount);
            for (int sc = 0; sc < schoolCount; sc++) {
                int schoolId = schoolIdBase + sc + 1;
                schools.add(new SyntheticSchool(
                        schoolId,
                        slug + " " + suffixes[sc],
                        levels[sc],
                        schoolBuckets[sc],
                        schoolStudentTotals[sc]));
            }

            totalSections += districtSections.size();
            districts.add(new SyntheticDistrict(
                    districtNum,
                    slug,
                    hostname,
                    markerToken,
                    schools,
                    districtSections,
                    districtStudents,
                    config.studentIdFixtures().getOrDefault(hostname, List.of())));
        }

        return new SyntheticDistrictPlan(
                config.seed(), totalStudents, totalSections, districts, config.pathTemplates());
    }

    /** Warm-up requests: the normal mix without probes (their responses are still leak-checked). */
    public List<LoadRequestSpec> buildWarmupSchedule(int count) {
        if (count <= 0) {
            return List.of();
        }
        return buildSchedule(count, false, new SplittableRandom(seed ^ WARMUP_SCHEDULE_SALT));
    }

    public List<LoadRequestSpec> buildMeasuredSchedule(int count) {
        if (count <= 0) {
            return List.of();
        }
        return buildSchedule(count, true, new SplittableRandom(seed ^ MEASURED_SCHEDULE_SALT));
    }

    private List<LoadRequestSpec> buildSchedule(int count, boolean includeCrossTenantProbes, SplittableRandom rng) {
        // About 5% probes, but at least one per district so every district is asked for a sibling's
        // student, while leaving room for one request of each normal endpoint.
        int probeCount = 0;
        if (includeCrossTenantProbes && districts.size() >= 2) {
            probeCount = Math.min(Math.max(count / 20, districts.size()), Math.max(0, count - NORMAL_KINDS));
        }

        int normalCount = count - probeCount;
        int[] mix = {
            (int) Math.round(normalCount * 0.45),
            (int) Math.round(normalCount * 0.20),
            (int) Math.round(normalCount * 0.20),
            0
        };
        mix[3] = normalCount - mix[0] - mix[1] - mix[2];
        int districtCount = districts.size();
        // every normal endpoint goes to every district at least once where the count allows
        int minPerKind = normalCount >= NORMAL_KINDS ? Math.min(districtCount, normalCount / NORMAL_KINDS) : 0;
        if (minPerKind > 0) {
            for (int k = 0; k < mix.length; k++) {
                while (mix[k] < minPerKind) {
                    int largest = 0;
                    for (int j = 1; j < mix.length; j++) {
                        if (mix[j] > mix[largest]) {
                            largest = j;
                        }
                    }
                    mix[largest]--;
                    mix[k]++;
                }
            }
        }
        int attendanceCount = mix[0];
        int homeCount = mix[1];
        int searchCount = mix[2];
        int recordCount = mix[3];

        EndpointKind[] kinds = new EndpointKind[count];
        int[] targets = new int[count]; // a fixed district index, or -1 for a jittered round-robin pick
        int idx = 0;
        idx = fill(kinds, targets, idx, attendanceCount, EndpointKind.ATTENDANCE_SUBMIT, districtCount);
        idx = fill(kinds, targets, idx, homeCount, EndpointKind.SMART_HOME, districtCount);
        idx = fill(kinds, targets, idx, searchCount, EndpointKind.QUICK_JUMP_SEARCH, districtCount);
        idx = fill(kinds, targets, idx, recordCount, EndpointKind.STUDENT_RECORD, districtCount);
        fill(kinds, targets, idx, probeCount, EndpointKind.CROSS_TENANT_PROBE, 0);

        // Deterministic Fisher-Yates shuffle across the rush window
        for (int i = count - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            EndpointKind tmp = kinds[i];
            kinds[i] = kinds[j];
            kinds[j] = tmp;
            int t = targets[i];
            targets[i] = targets[j];
            targets[j] = t;
        }

        List<LoadRequestSpec> schedule = new ArrayList<>(count);
        // probes take their targets in turn, so with at least one probe per district every district is a target
        int probeOrdinal = 0;

        for (int seq = 0; seq < count; seq++) {
            EndpointKind kind = kinds[seq];
            if (kind == EndpointKind.CROSS_TENANT_PROBE) {
                int targetIdx = probeOrdinal % districtCount;
                int offset = 1 + rng.nextInt(districtCount - 1);
                int foreignIdx = (targetIdx + offset) % districtCount;
                probeOrdinal++;

                SyntheticDistrict target = districts.get(targetIdx);
                SyntheticDistrict foreign = districts.get(foreignIdx);
                SyntheticStudent foreignStudent = foreign.students().get(rng.nextInt(foreign.students().size()));
                long foreignId = foreign.fixtureStudentIds().isEmpty()
                        ? foreignStudent.studentId()
                        : foreign.fixtureStudentIds().get(rng.nextInt(foreign.fixtureStudentIds().size()));
                String path = expand(kind, 0L, foreignId, foreignStudent.lastName());
                schedule.add(new LoadRequestSpec(
                        seq, target, kind, kind.method(), path, null, null,
                        foreign.slug(), foreignId));
            } else {
                // the first of each kind per district has a fixed target; the rest are round-robin with jitter
                SyntheticDistrict target = targets[seq] >= 0
                        ? districts.get(targets[seq])
                        : districts.get((seq + rng.nextInt(districtCount)) % districtCount);
                schedule.add(buildNormalRequest(seq, target, kind, rng));
            }
        }
        return Collections.unmodifiableList(schedule);
    }

    /** Fills {@code n} slots with {@code kind}; the first {@code coverDistricts} get districts 0, 1, ... */
    private static int fill(EndpointKind[] kinds, int[] targets, int from, int n, EndpointKind kind, int coverDistricts) {
        for (int i = 0; i < n; i++) {
            kinds[from + i] = kind;
            targets[from + i] = i < coverDistricts ? i : -1;
        }
        return from + n;
    }

    private LoadRequestSpec buildNormalRequest(
            int seq,
            SyntheticDistrict district,
            EndpointKind kind,
            SplittableRandom rng) {
        SyntheticSection section = district.sections().get(rng.nextInt(district.sections().size()));
        List<SyntheticStudent> roster = section.roster();
        SyntheticStudent student = roster.get(rng.nextInt(roster.size()));
        long studentId = kind == EndpointKind.STUDENT_RECORD && !district.fixtureStudentIds().isEmpty()
                ? district.fixtureStudentIds().get(rng.nextInt(district.fixtureStudentIds().size()))
                : student.studentId();
        String path = expand(kind, section.sectionId(), studentId, student.lastName());
        if (kind == EndpointKind.ATTENDANCE_SUBMIT) {
            String payload = "{\"sectionId\":" + section.sectionId()
                    + ",\"period\":1"
                    + ",\"presentCount\":" + (roster.size() - 1)
                    + ",\"absentStudentIds\":[" + student.studentId() + "]}";
            return new LoadRequestSpec(seq, district, kind, kind.method(), path, payload, "application/json", null, -1L);
        }
        return new LoadRequestSpec(seq, district, kind, kind.method(), path, null, null, null, -1L);
    }

    private String expand(EndpointKind kind, long sectionId, long studentId, String query) {
        EndpointKind route = kind == EndpointKind.CROSS_TENANT_PROBE ? EndpointKind.STUDENT_RECORD : kind;
        String template = pathTemplates.getOrDefault(route, route.defaultPathTemplate());
        return template
                .replace("{sectionId}", Long.toString(sectionId))
                .replace("{studentId}", Long.toString(studentId))
                .replace("{q}", URLEncoder.encode(query, StandardCharsets.UTF_8));
    }

    private static int[] partitionStudentsAcrossDistricts(
            int totalStudents,
            int districtCount,
            SplittableRandom rng) {
        int[] counts = new int[districtCount];
        if (districtCount == 1) {
            counts[0] = totalStudents;
            return counts;
        }

        // Reserve a sensible floor (at least 112 when average >= 112 so every section can be 28..35)
        int avg = totalStudents / districtCount;
        int floor = avg >= 1_200 ? 1_200 : (avg >= 112 ? 112 : 1);
        int remaining = totalStudents - (floor * districtCount);

        long weightSum = 0L;
        int[] weights = new int[districtCount];
        for (int i = 0; i < districtCount; i++) {
            weights[i] = rng.nextInt(1_000, 2_800);
            weightSum += weights[i];
        }

        int allocatedExtra = 0;
        for (int i = 0; i < districtCount; i++) {
            int extra = (int) ((remaining * (long) weights[i]) / weightSum);
            counts[i] = floor + extra;
            allocatedExtra += extra;
        }

        int leftover = remaining - allocatedExtra;
        for (int i = 0; i < leftover; i++) {
            counts[i % districtCount]++;
        }
        // no district may outgrow its million-ID block; move any excess to districts with room
        long excess = 0L;
        for (int i = 0; i < districtCount; i++) {
            if (counts[i] > LoadTestConfig.MAX_STUDENTS_PER_DISTRICT) {
                excess += counts[i] - LoadTestConfig.MAX_STUDENTS_PER_DISTRICT;
                counts[i] = LoadTestConfig.MAX_STUDENTS_PER_DISTRICT;
            }
        }
        for (int i = 0; i < districtCount && excess > 0L; i++) {
            int room = LoadTestConfig.MAX_STUDENTS_PER_DISTRICT - counts[i];
            int moved = (int) Math.min(room, excess);
            counts[i] += moved;
            excess -= moved;
        }
        return counts;
    }

    /**
     * Deterministically partitions {@code total} students into section sizes. Whenever
     * {@code total >= 112} (or in {@code [28..35]}, {@code [56..70]}, {@code [84..105]}), every
     * resulting section roster is guaranteed by induction to contain between 28 and 35 students.
     */
    static List<Integer> partitionIntoRosterSizes(int total, SplittableRandom rng) {
        List<Integer> sizes = new ArrayList<>((total / 28) + 2);
        int remaining = total;
        while (remaining > 0) {
            int size = nextRosterSize(remaining, rng);
            sizes.add(size);
            remaining -= size;
        }
        return sizes;
    }

    private static int nextRosterSize(int remaining, SplittableRandom rng) {
        if (remaining <= 35) {
            return remaining;
        }
        if (remaining <= 70) {
            int lo = Math.max(28, remaining - 35);
            int hi = Math.min(35, remaining - 28);
            return lo <= hi ? rng.nextInt(lo, hi + 1) : (remaining / 2);
        }
        if (remaining <= 105) {
            int lo = Math.max(28, remaining - 70);
            int hi = Math.min(35, remaining - 56);
            return lo <= hi ? rng.nextInt(lo, hi + 1) : 28;
        }
        if (remaining < 140) {
            int lo = Math.max(28, remaining - 105);
            int hi = Math.min(35, remaining - 84);
            return lo <= hi ? rng.nextInt(lo, hi + 1) : 28;
        }
        int hi = Math.min(35, remaining - 112);
        return rng.nextInt(28, hi + 1);
    }

    private static String zeroPad(int value, int width) {
        String raw = Integer.toString(value);
        if (raw.length() >= width) {
            return raw;
        }
        return "0".repeat(width - raw.length()) + raw;
    }

    private static String formatTenDigitUic(long number) {
        char[] buf = new char[10];
        long v = number;
        for (int i = 9; i >= 0; i--) {
            buf[i] = (char) ('0' + (int) (v % 10L));
            v /= 10L;
        }
        return new String(buf);
    }

    /**
     * Immutable, zero-copy {@link RandomAccess} student slice backed by compact per-district
     * primitive arrays so 50,000-student topology generation finishes in ~1–3 ms with minimal heap.
     */
    private static final class StudentSliceList extends AbstractList<SyntheticStudent> implements RandomAccess {
        private final long studentIdBase;
        private final long uicBase;
        private final byte[] surnameIndices;
        private final byte[] gradeLevels;
        private final int offset;
        private final int length;

        StudentSliceList(
                long studentIdBase,
                long uicBase,
                byte[] surnameIndices,
                byte[] gradeLevels,
                int offset,
                int length) {
            this.studentIdBase = studentIdBase;
            this.uicBase = uicBase;
            this.surnameIndices = surnameIndices;
            this.gradeLevels = gradeLevels;
            this.offset = offset;
            this.length = length;
        }

        StudentSliceList slice(int subOffset, int subLength) {
            Objects.checkFromIndexSize(subOffset, subLength, length);
            return new StudentSliceList(
                    studentIdBase,
                    uicBase,
                    surnameIndices,
                    gradeLevels,
                    offset + subOffset,
                    subLength);
        }

        @Override
        public SyntheticStudent get(int index) {
            Objects.checkIndex(index, length);
            int pos = offset + index;
            return new SyntheticStudent(
                    studentIdBase + pos + 1L,
                    formatTenDigitUic(uicBase + pos + 1L),
                    SURNAMES[surnameIndices[pos] & 0xFF],
                    gradeLevels[pos] & 0xFF);
        }

        @Override
        public int size() {
            return length;
        }
    }
}
