package org.hydrogen.domain.schedulebuilder;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.RequestFact;
import org.hydrogen.domain.schedulebuilder.ConflictMatrixEngine.SectionFact;
import org.hydrogen.domain.schedulebuilder.ScheduleBuilderModels.*;
import org.junit.jupiter.api.Test;

/**
 * Pure-JVM algorithmic proofs for {@link ConflictMatrixEngine} and {@link ScheduleSeatLoader}:
 * singleton-first backtracking, balanced multi-section seat loads, A/B rotation non-overlap,
 * hard singleton collision flagging, and teacher/room collision detection.
 */
class ConflictMatrixAndSeatLoaderTest {

    @Test
    void detectsSingletonCollisionsTeacherCollisionsAndRoomCollisions() {
        List<RequestFact> requests = List.of(
                new RequestFact(1, 101, 10, "APCALC", "AP Calculus", "primary"),
                new RequestFact(2, 101, 20, "BAND", "Concert Band", "primary"),
                new RequestFact(3, 102, 10, "APCALC", "AP Calculus", "primary"),
                new RequestFact(4, 102, 20, "BAND", "Concert Band", "primary"));

        // Both singletons placed in Period 1 daily -> hard singleton collision for 2 students!
        // Plus same teacher and same room in Period 1 -> teacher & room collisions!
        List<SectionFact> sections = List.of(
                new SectionFact(1001, 10, "APCALC", "AP Calculus", "01", 1, "P1", null, 50L, "Ms. Rivera", "204", 25),
                new SectionFact(1002, 20, "BAND", "Concert Band", "01", 1, "P1", null, 50L, "Ms. Rivera", "204", 25));

        ConflictMatrixReport report = ConflictMatrixEngine.analyze(requests, sections);
        assertThat(report.singletonCount()).isEqualTo(2);
        assertThat(report.hardSingletonCollisionCount()).isEqualTo(1);
        assertThat(report.conflicts()).hasSize(1);
        assertThat(report.conflicts().getFirst().sharedStudentCount()).isEqualTo(2);
        assertThat(report.conflicts().getFirst().hardSingletonCollision()).isTrue();
        assertThat(report.resourceCollisions())
                .extracting(ResourceCollision::kind)
                .containsExactlyInAnyOrder("singleton_pair", "teacher", "room");
    }

    @Test
    void seatLoaderPlacesSingletonsFirstBalancesMultiSectionsAndHonorsAbRotation() {
        // Course 10 (APCALC): singleton in P1 (daily)
        // Course 20 (ENG11): doubleton in P1 (daily) and P2 (daily) -> students taking APCALC MUST take ENG11 in P2!
        // Course 30 (BIO): doubleton in P3 Day A and P3 Day B
        // Course 40 (ART): singleton in P3 Day B -> compatible with BIO Day A, conflicts with BIO Day B!
        List<SectionFact> sections = List.of(
                new SectionFact(1, 10, "APCALC", "AP Calc", "01", 1, "P1", null, 1L, "T1", "101", 20),
                new SectionFact(2, 20, "ENG11", "English 11", "01", 1, "P1", null, 2L, "T2", "102", 20),
                new SectionFact(3, 20, "ENG11", "English 11", "02", 2, "P2", null, 3L, "T3", "103", 20),
                new SectionFact(4, 30, "BIO", "Biology", "01", 3, "P3", "A", 4L, "T4", "104", 20),
                new SectionFact(5, 30, "BIO", "Biology", "02", 3, "P3", "B", 5L, "T5", "105", 20),
                new SectionFact(6, 40, "ART", "Studio Art", "01", 3, "P3", "B", 6L, "T6", "106", 20));

        List<RequestFact> requests = new ArrayList<>();
        long reqId = 1;
        // 10 students requesting all 4 courses -> 100% must place!
        for (long stu = 1; stu <= 10; stu++) {
            requests.add(new RequestFact(reqId++, stu, 20, "ENG11", "English 11", "primary"));
            requests.add(new RequestFact(reqId++, stu, 10, "APCALC", "AP Calc", "primary"));
            requests.add(new RequestFact(reqId++, stu, 30, "BIO", "Biology", "primary"));
            requests.add(new RequestFact(reqId++, stu, 40, "ART", "Studio Art", "primary"));
        }
        // 10 more students requesting only ENG11 -> should fill P1 first to balance against the 10 already in P2!
        for (long stu = 11; stu <= 20; stu++) {
            requests.add(new RequestFact(reqId++, stu, 20, "ENG11", "English 11", "primary"));
        }

        SeatLoadResult result = ScheduleSeatLoader.load(requests, sections);
        assertThat(result.totalPrimaryRequests()).isEqualTo(50);
        assertThat(result.placedPrimaryRequests()).isEqualTo(50);
        assertThat(result.placementRatePct()).isEqualByComparingTo(new BigDecimal("100.00"));
        assertThat(result.unplaced()).isEmpty();

        // Check balanced ENG11 seats: section 2 (P1) has 10 seats, section 3 (P2) has 10 seats!
        Map<Long, Integer> counts = new HashMap<>();
        for (PlacementAssignment p : result.placements()) {
            counts.merge(p.scenarioSectionId(), 1, Integer::sum);
        }
        assertThat(counts.get(2L)).isEqualTo(10);
        assertThat(counts.get(3L)).isEqualTo(10);
        // All 10 BIO+ART students got BIO Day A (sec 4) and ART Day B (sec 6) with zero conflict!
        assertThat(counts.get(4L)).isEqualTo(10);
        assertThat(counts.get(6L)).isEqualTo(10);
    }

    @Test
    void seatLoaderRespectsSeatCapsAndReportsUnplacedConflicts() {
        List<SectionFact> sections = List.of(
                new SectionFact(1, 10, "CHEM", "Chemistry", "01", 1, "P1", null, 1L, "T1", "201", 2));
        List<RequestFact> requests = List.of(
                new RequestFact(1, 1, 10, "CHEM", "Chemistry", "primary"),
                new RequestFact(2, 2, 10, "CHEM", "Chemistry", "primary"),
                new RequestFact(3, 3, 10, "CHEM", "Chemistry", "primary"));

        SeatLoadResult result = ScheduleSeatLoader.load(requests, sections);
        assertThat(result.placedPrimaryRequests()).isEqualTo(2);
        assertThat(result.unplaced()).hasSize(1);
        assertThat(result.placementRatePct()).isEqualByComparingTo(new BigDecimal("66.67"));
    }
}
