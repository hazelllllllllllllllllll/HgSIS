package org.hydrogen.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SyntheticDistrictPlanTest {

    private static final LoadTestConfig DEFAULTS = LoadTestConfig.builder().build();

    @Test
    void fiftyThousandStudentsAcrossTwentyDistrictsWithDisjointIdsAndRealisticRosters() {
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(DEFAULTS);
        assertThat(plan.districts()).hasSize(20);
        assertThat(plan.districts().stream().mapToInt(d -> d.students().size()).sum()).isEqualTo(50_000);

        Set<Long> ids = new HashSet<>();
        for (SyntheticDistrictPlan.SyntheticDistrict d : plan.districts()) {
            assertThat(d.hostname()).isEqualTo(d.slug() + ".localtest.me");
            assertThat(d.markerToken()).isEqualTo("TENANT_MARKER:" + d.slug());
            d.students().forEach(s -> assertThat(ids.add(s.studentId())).isTrue());
            assertThat(d.sections()).allSatisfy(s -> assertThat(s.roster().size()).isBetween(28, 35));
            assertThat(d.schools()).hasSize(3);
        }
        assertThat(ids).hasSize(50_000);
    }

    @Test
    void sameSeedGivesTheSameScheduleAndAllEndpointsTakePart() {
        List<SyntheticDistrictPlan.LoadRequestSpec> a = SyntheticDistrictPlan.generate(DEFAULTS).buildMeasuredSchedule(1_000);
        List<SyntheticDistrictPlan.LoadRequestSpec> b = SyntheticDistrictPlan.generate(DEFAULTS).buildMeasuredSchedule(1_000);
        assertThat(a).hasSize(1_000);
        for (int i = 0; i < a.size(); i++) {
            assertThat(a.get(i).pathAndQuery()).isEqualTo(b.get(i).pathAndQuery());
            assertThat(a.get(i).targetDistrict().slug()).isEqualTo(b.get(i).targetDistrict().slug());
        }

        Map<EndpointKind, Integer> counts = new EnumMap<>(EndpointKind.class);
        Set<String> districtsHit = new HashSet<>();
        for (SyntheticDistrictPlan.LoadRequestSpec spec : a) {
            counts.merge(spec.endpointKind(), 1, Integer::sum);
            districtsHit.add(spec.targetDistrict().slug());
            if (spec.endpointKind() == EndpointKind.CROSS_TENANT_PROBE) {
                assertThat(spec.probedForeignDistrictSlug()).isNotEqualTo(spec.targetDistrict().slug());
                assertThat(spec.pathAndQuery()).isEqualTo("/students/" + spec.probedForeignStudentId() + "/record");
            }
        }
        assertThat(counts).containsEntry(EndpointKind.CROSS_TENANT_PROBE, 50);
        assertThat(counts.get(EndpointKind.ATTENDANCE_SUBMIT)).isEqualTo(428);
        assertThat(counts.keySet()).containsExactlyInAnyOrder(EndpointKind.values());
        assertThat(districtsHit).hasSize(20);

        assertThat(SyntheticDistrictPlan.generate(DEFAULTS).buildWarmupSchedule(200))
                .noneMatch(s -> s.endpointKind() == EndpointKind.CROSS_TENANT_PROBE);
    }

    @Test
    void routesFollowTheDefaultsAndOverrides() {
        LoadTestConfig custom = LoadTestConfig.builder()
                .districtHostnames(List.of("wayne.sis.test", "oakland.sis.test"))
                .totalStudents(400)
                .pathTemplate(EndpointKind.ATTENDANCE_SUBMIT, "/api/att/{sectionId}")
                .build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(custom);
        assertThat(plan.districts()).extracting(SyntheticDistrictPlan.SyntheticDistrict::slug).containsExactly("wayne", "oakland");
        for (SyntheticDistrictPlan.LoadRequestSpec spec : plan.buildMeasuredSchedule(200)) {
            switch (spec.endpointKind()) {
                case ATTENDANCE_SUBMIT -> {
                    assertThat(spec.pathAndQuery()).matches("/api/att/\\d+");
                    assertThat(spec.method()).isEqualTo("POST");
                    assertThat(spec.requestBody()).contains("\"sectionId\"");
                }
                case QUICK_JUMP_SEARCH -> assertThat(spec.pathAndQuery()).matches("/quick-jump\\?q=[A-Za-z]+");
                case STUDENT_RECORD, CROSS_TENANT_PROBE -> assertThat(spec.pathAndQuery()).matches("/students/\\d+/record");
                case SMART_HOME -> assertThat(spec.pathAndQuery()).isEqualTo("/students");
            }
        }
    }

    @Test
    void everyDistrictIsProbedAndEveryEndpointRunsEvenInASmallRun() {
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(DEFAULTS);
        List<SyntheticDistrictPlan.LoadRequestSpec> small = plan.buildMeasuredSchedule(60);
        Map<EndpointKind, Integer> counts = new EnumMap<>(EndpointKind.class);
        Set<String> probedFrom = new HashSet<>();
        for (SyntheticDistrictPlan.LoadRequestSpec spec : small) {
            counts.merge(spec.endpointKind(), 1, Integer::sum);
            if (spec.endpointKind() == EndpointKind.CROSS_TENANT_PROBE) {
                probedFrom.add(spec.targetDistrict().slug());
            }
        }
        assertThat(counts.keySet()).containsExactlyInAnyOrder(EndpointKind.values());
        assertThat(probedFrom).hasSize(20);

        // five requests across two districts: one of each normal endpoint plus one probe
        SyntheticDistrictPlan two = SyntheticDistrictPlan.generate(
                LoadTestConfig.builder().districtCount(2).totalStudents(400).build());
        assertThat(two.buildMeasuredSchedule(5)).extracting(SyntheticDistrictPlan.LoadRequestSpec::endpointKind)
                .containsExactlyInAnyOrder(EndpointKind.values());
    }

    @Test
    void probesFollowTheStudentRecordRouteOverride() {
        LoadTestConfig custom = LoadTestConfig.builder()
                .districtCount(3).totalStudents(600)
                .pathTemplate(EndpointKind.STUDENT_RECORD, "/api/v2/students/{studentId}")
                .build();
        assertThat(custom.pathTemplate(EndpointKind.CROSS_TENANT_PROBE)).isEqualTo("/api/v2/students/{studentId}");
        List<SyntheticDistrictPlan.LoadRequestSpec> schedule = SyntheticDistrictPlan.generate(custom).buildMeasuredSchedule(100);
        assertThat(schedule).filteredOn(s -> s.endpointKind() == EndpointKind.CROSS_TENANT_PROBE).isNotEmpty()
                .allSatisfy(s -> assertThat(s.pathAndQuery()).isEqualTo("/api/v2/students/" + s.probedForeignStudentId()));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> LoadTestConfig.builder()
                        .pathTemplate(EndpointKind.CROSS_TENANT_PROBE, "/x/{studentId}").build())
                .hasMessageContaining("student_record");
    }

    @Test
    void fixtureStudentIdsReplaceSyntheticOnesForRecordsAndProbes() {
        LoadTestConfig fixtures = LoadTestConfig.builder()
                .districtHostnames(List.of("wayne.sis.test", "oakland.sis.test"))
                .totalStudents(400)
                .studentIdFixtures(Map.of("wayne.sis.test", List.of(77L, 78L), "oakland.sis.test", List.of(91L)))
                .build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(fixtures);
        for (SyntheticDistrictPlan.LoadRequestSpec spec : plan.buildMeasuredSchedule(200)) {
            if (spec.endpointKind() == EndpointKind.CROSS_TENANT_PROBE) {
                assertThat(spec.probedForeignStudentId())
                        .isIn("wayne".equals(spec.probedForeignDistrictSlug()) ? List.of(77L, 78L) : List.of(91L));
            } else if (spec.endpointKind() == EndpointKind.STUDENT_RECORD) {
                long id = Long.parseLong(spec.pathAndQuery().replaceAll("\\D", ""));
                assertThat(id).isIn("wayne".equals(spec.targetDistrict().slug()) ? List.of(77L, 78L) : List.of(91L));
            }
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> LoadTestConfig.builder()
                        .districtHostnames(List.of("wayne.sis.test", "oakland.sis.test")).totalStudents(400)
                        .studentIdFixtures(Map.of("wayne.sis.test", List.of(1L))).build())
                .hasMessageContaining("oakland.sis.test");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> LoadTestConfig.builder()
                        .districtCount(2).totalStudents(400)
                        .studentIdFixtures(Map.of("district-01.localtest.me", List.of(1L), "district-02.localtest.me",
                                List.of(2L), "elsewhere.test", List.of(3L))).build())
                .hasMessageContaining("elsewhere.test");
    }

    @Test
    void theMinimumScheduleProbesAndServesEveryDistrictOnEveryEndpoint() {
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(DEFAULTS);
        Map<String, Set<EndpointKind>> served = new java.util.HashMap<>();
        for (SyntheticDistrictPlan.LoadRequestSpec spec : plan.buildMeasuredSchedule(100)) {
            served.computeIfAbsent(spec.targetDistrict().slug(), k -> new HashSet<>()).add(spec.endpointKind());
        }
        assertThat(served).hasSize(20);
        assertThat(served.values()).allSatisfy(kinds -> assertThat(kinds).containsExactlyInAnyOrder(EndpointKind.values()));
    }

    @Test
    void theStudentCapPerDistrictHoldsEvenWithUnevenWeights() {
        LoadTestConfig full = LoadTestConfig.builder().districtCount(3)
                .totalStudents(3 * LoadTestConfig.MAX_STUDENTS_PER_DISTRICT).build();
        SyntheticDistrictPlan plan = SyntheticDistrictPlan.generate(full);
        assertThat(plan.districts()).allSatisfy(d ->
                assertThat(d.students().size()).isLessThanOrEqualTo(LoadTestConfig.MAX_STUDENTS_PER_DISTRICT));
        assertThat(plan.districts().stream().mapToInt(d -> d.students().size()).sum())
                .isEqualTo(3 * LoadTestConfig.MAX_STUDENTS_PER_DISTRICT);
    }
}
