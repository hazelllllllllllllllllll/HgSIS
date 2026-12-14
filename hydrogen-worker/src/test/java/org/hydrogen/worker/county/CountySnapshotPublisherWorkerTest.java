package org.hydrogen.worker.county;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.webhooks.delivery.SigningSecret;
import org.hydrogen.webhooks.delivery.WebhookSigner;
import org.hydrogen.worker.DistrictTaskRunner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Real SQL Server tests for {@link CountySnapshotPublisherWorker} and {@link CountySnapshotAggregator}:
 * <ul>
 *   <li>Small-cell suppression ({@code n < 10}) enforced BEFORE any payload leaves the district (counts, rates,
 *       graduation cohort complement, and complementary subgroup suppression);</li>
 *   <li>100% PII-free outbound JSON payload: zero student names, SIS IDs, or UICs can ever appear;</li>
 *   <li>HMAC-SHA256 signature via {@link WebhookSigner} validates cleanly and rejects tampering;</li>
 *   <li>Respects {@code dbo.district_modules(module_key = 'county_hub')} opt-in switch during sweeps.</li>
 * </ul>
 */
class CountySnapshotPublisherWorkerTest {

    private static final LocalDate SNAPSHOT_DATE = LocalDate.of(2026, 10, 15);
    private static final Instant FIXED_NOW = Instant.parse("2026-10-15T23:45:00Z");
    private static final SigningSecret TEST_SECRET =
            SigningSecret.of("whsec_county_hub_test_secret_material_0123456789abcdef");

    private static String smallDistrictDb;
    private static String largeDistrictDb;
    private static HikariDataSource smallDs;
    private static HikariDataSource largeDs;
    private static TenantDescriptor smallTenant;
    private static TenantDescriptor largeTenant;
    private static TenantPoolManager pools;
    private static TenantRegistry registry;

    private static final List<String> SEEDED_PII_TOKENS = new ArrayList<>();

    @BeforeAll
    static void migrateAndSeedTwoDistricts() {
        smallDistrictDb = SharedSqlServer.createDatabase("county_small");
        largeDistrictDb = SharedSqlServer.createDatabase("county_large");
        smallDs = pool(smallDistrictDb);
        largeDs = pool(largeDistrictDb);

        smallTenant = tenant("maple-small", "Maple Small District", smallDistrictDb);
        largeTenant = tenant("wayne-large", "Wayne Large District", largeDistrictDb);

        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateDistrict(smallTenant, smallDs);
        migrator.migrateDistrict(largeTenant, largeDs);

        seedSmallDistrict(JdbcClient.create(smallDs));
        seedLargeDistrict(JdbcClient.create(largeDs));

        pools = new TenantPoolManager(10, 4);
        registry = new TenantRegistry() {
            @Override
            public Optional<TenantDescriptor> findByHost(String normalizedHost) {
                return Optional.empty();
            }

            @Override
            public Optional<TenantDescriptor> findBySlug(String slug) {
                if (smallTenant.slug().equals(slug)) {
                    return Optional.of(smallTenant);
                }
                if (largeTenant.slug().equals(slug)) {
                    return Optional.of(largeTenant);
                }
                return Optional.empty();
            }

            @Override
            public List<TenantDescriptor> listActive() {
                return List.of(smallTenant, largeTenant);
            }
        };
    }

    @AfterAll
    static void cleanup() {
        if (pools != null) {
            pools.close();
        }
        if (smallDs != null) {
            smallDs.close();
        }
        if (largeDs != null) {
            largeDs.close();
        }
        SharedSqlServer.dropDatabaseQuietly(smallDistrictDb);
        SharedSqlServer.dropDatabaseQuietly(largeDistrictDb);
    }

    @Test
    void smallCellDistrictSuppressesCountsAndRatesBeforeLeavingDistrict() {
        List<SignedCountySnapshot> captured = new ArrayList<>();
        CountySnapshotPublisherWorker worker = newWorker(captured);

        SignedCountySnapshot signed = worker.publishDistrict(smallDs, smallTenant.slug(), SNAPSHOT_DATE);
        assertThat(captured).hasSize(1);

        CountySnapshotPayload p = signed.payload();
        assertThat(p.districtSlug()).isEqualTo("maple-small");
        assertThat(p.schoolYear()).isEqualTo("2026-27");
        assertThat(p.suppressionThreshold()).isEqualTo(10);

        // 7 enrolled students (< 10): enrollment, attendance rate, chronic absenteeism ALL suppressed!
        assertThat(p.totalEnrollmentSuppressed()).isTrue();
        assertThat(p.totalEnrollment()).isNull();
        assertThat(p.attendanceRateSuppressed()).isTrue();
        assertThat(p.attendanceRateBps()).isNull();
        assertThat(p.chronicAbsentSuppressed()).isTrue();
        assertThat(p.chronicAbsentCount()).isNull();
        assertThat(p.chronicAbsentRateBps()).isNull();

        // 5 seniors (< 10): cohort count and graduation rate BOTH suppressed!
        assertThat(p.graduationCohortSuppressed()).isTrue();
        assertThat(p.graduationCohortCount()).isNull();
        assertThat(p.graduationRateSuppressed()).isTrue();
        assertThat(p.graduationRateBps()).isNull();

        // Subgroup points all suppressed with null numerator & denominator!
        assertThat(p.subgroupMetrics()).isNotEmpty();
        assertThat(p.subgroupMetrics()).allSatisfy(pt -> {
            assertThat(pt.suppressed()).isTrue();
            assertThat(pt.numerator()).isNull();
            assertThat(pt.denominator()).isNull();
        });

        assertZeroPiiInPayload(signed.payloadJson());
        assertValidSignature(signed);
    }

    @Test
    void largeDistrictEmitsAccurateAggregatesWithComplementarySubgroupSuppressionAndZeroPii() {
        List<SignedCountySnapshot> captured = new ArrayList<>();
        CountySnapshotPublisherWorker worker = newWorker(captured);

        SignedCountySnapshot signed = worker.publishDistrict(largeDs, largeTenant.slug(), SNAPSHOT_DATE);
        CountySnapshotPayload p = signed.payload();

        // 30 active students -> unsuppressed totalEnrollment = 30
        assertThat(p.totalEnrollmentSuppressed()).isFalse();
        assertThat(p.totalEnrollment()).isEqualTo(30);

        // 20 students at 100% present (300/300 min), 10 students at 80% present (240/300 min) ->
        // total present = 20*300 + 10*240 = 8400, total scheduled = 9000 -> 9333 bps; 10 chronic absent -> 3333 bps!
        assertThat(p.attendanceRateSuppressed()).isFalse();
        assertThat(p.attendanceRateBps()).isEqualTo(9333);
        assertThat(p.chronicAbsentSuppressed()).isFalse();
        assertThat(p.chronicAbsentCount()).isEqualTo(10);
        assertThat(p.chronicAbsentRateBps()).isEqualTo(3333);

        // 24 seniors in 2027 cohort, 14 graduated (complement = 10 >= 10) -> cohort = 24, rate = 5833 bps!
        assertThat(p.graduationCohortSuppressed()).isFalse();
        assertThat(p.graduationCohortCount()).isEqualTo(24);
        assertThat(p.graduationRateSuppressed()).isFalse();
        assertThat(p.graduationRateBps()).isEqualTo(5833);

        // Subgroup distribution: 3 plan_504_only (<10, primary suppressed), 10 iep (next-smallest non-zero ->
        // COMPLEMENTARY suppressed so 30 - 17 - 10 cannot recover 3!), 17 general_ed (visible)!
        assertThat(p.subgroupMetrics()).hasSize(3);
        var byKey = p.subgroupMetrics().stream()
                .collect(java.util.stream.Collectors.toMap(
                        CountySnapshotPayload.SubgroupMetricPoint::subgroupKey, pt -> pt));
        assertThat(byKey.get("plan_504_only").suppressed()).isTrue();
        assertThat(byKey.get("plan_504_only").numerator()).isNull();
        assertThat(byKey.get("iep").suppressed()).isTrue();
        assertThat(byKey.get("iep").numerator()).isNull();
        assertThat(byKey.get("general_ed").suppressed()).isFalse();
        assertThat(byKey.get("general_ed").numerator()).isEqualTo(17);

        assertZeroPiiInPayload(signed.payloadJson());
        assertValidSignature(signed);
    }

    @Test
    void breakdownKeepsSuppressingUntilTheSuppressedSumReachesTheThreshold() {
        CountySmallCellSuppressor suppressor = new CountySmallCellSuppressor(10);

        // 3 IEPs + 4 504-only (both < 10) sum to 7 < 10: hiding just one more cell would still let
        // 500 - 493 = 7 disclose the combined small cell, so the large cell must be hidden too.
        Map<String, Integer> small = new LinkedHashMap<>();
        small.put("iep", 3);
        small.put("plan_504_only", 4);
        small.put("general_ed", 493);
        assertThat(suppressor.suppressBreakdown(small).values()).allMatch(CountySmallCellSuppressor.SuppressedCount::suppressed);

        // With a mid-size cell available, only as many extra cells as needed go: 3 + 4 + 12 = 19 >= 10.
        Map<String, Integer> mid = new LinkedHashMap<>();
        mid.put("iep", 3);
        mid.put("plan_504_only", 4);
        mid.put("other", 12);
        mid.put("general_ed", 481);
        Map<String, CountySmallCellSuppressor.SuppressedCount> out = suppressor.suppressBreakdown(mid);
        assertThat(out.get("iep").suppressed()).isTrue();
        assertThat(out.get("plan_504_only").suppressed()).isTrue();
        assertThat(out.get("other").suppressed()).isTrue();
        assertThat(out.get("general_ed").suppressed()).isFalse();
        assertThat(out.get("general_ed").count()).isEqualTo(481);

        // Nothing small: nothing extra is hidden.
        Map<String, Integer> clean = new LinkedHashMap<>();
        clean.put("iep", 20);
        clean.put("general_ed", 80);
        assertThat(suppressor.suppressBreakdown(clean).values()).noneMatch(CountySmallCellSuppressor.SuppressedCount::suppressed);
    }

    @Test
    void supportPlanSubgroupsPartitionOpenPrimaryEnrollmentsExactly() {
        String db = SharedSqlServer.createDatabase("county_partition");
        HikariDataSource partitionDs = pool(db);
        try {
            TenantDescriptor tenant = tenant("partition-district", "Partition District", db);
            new HydrogenMigrator().migrateDistrict(tenant, partitionDs);
            JdbcClient jdbc = JdbcClient.create(partitionDs);
            long distId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'partition-district', N'Partition District')");
            long schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Partition High')");
            long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

            // 70 enrolled: 20 IEP (5 of them ALSO hold a 504), 15 only-504, 35 general ed.
            for (int i = 1; i <= 70; i++) {
                long sid = insert(jdbc, """
                        INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, status)
                        VALUES (%d, N'PRT-%04d', N'84%08d', N'84%08d', N'PartFirst%d', N'PartLast%d', N'09', N'active')
                        """.formatted(schoolId, i, i, i, i, i));
                jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) VALUES (?, ?, ?, N'09', 1, N'home', 1.00, '2026-08-25', N'active')")
                        .params(sid, schoolId, yearId).update();
                if (i <= 20) {
                    jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'iep', N'active')")
                            .params(sid, schoolId).update();
                }
                if (i <= 5 || (i > 20 && i <= 35)) {
                    jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'plan_504', N'active')")
                            .params(sid, schoolId).update();
                }
            }
            // 8 former students (enrollment ended) with active IEPs: must not appear in any subgroup.
            for (int i = 1; i <= 8; i++) {
                long sid = insert(jdbc, """
                        INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, status)
                        VALUES (%d, N'OLD-%04d', N'85%08d', N'85%08d', N'OldFirst%d', N'OldLast%d', N'09', N'withdrawn')
                        """.formatted(schoolId, i, i, i, i, i));
                jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, end_date, status) VALUES (?, ?, ?, N'09', 1, N'home', 1.00, '2025-08-25', '2026-02-01', N'withdrawn')")
                        .params(sid, schoolId, yearId).update();
                jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'iep', N'active')")
                        .params(sid, schoolId).update();
            }

            CountySnapshotPayload p = new CountySnapshotAggregator(
                            new CountySmallCellSuppressor(10), Clock.fixed(FIXED_NOW, ZoneId.of("UTC")))
                    .aggregate(partitionDs, "partition-district", SNAPSHOT_DATE);

            assertThat(p.totalEnrollment()).isEqualTo(70);
            Map<String, CountySnapshotPayload.SubgroupMetricPoint> byKey = new LinkedHashMap<>();
            p.subgroupMetrics().forEach(pt -> byKey.put(pt.subgroupKey(), pt));
            assertThat(byKey).containsOnlyKeys("iep", "plan_504_only", "general_ed");
            assertThat(byKey.values()).noneMatch(CountySnapshotPayload.SubgroupMetricPoint::suppressed);
            assertThat(byKey.get("iep").numerator()).isEqualTo(20);
            assertThat(byKey.get("plan_504_only").numerator()).isEqualTo(15); // the 5 who hold both count as iep only
            assertThat(byKey.get("general_ed").numerator()).isEqualTo(35);
            int sum = byKey.values().stream().mapToInt(CountySnapshotPayload.SubgroupMetricPoint::numerator).sum();
            assertThat(sum).isEqualTo(p.totalEnrollment());
            assertThat(byKey.values()).allSatisfy(pt -> {
                assertThat(pt.denominator()).isEqualTo(70);
                assertThat(pt.numerator()).isLessThanOrEqualTo(pt.denominator());
            });
        } finally {
            partitionDs.close();
            SharedSqlServer.dropDatabaseQuietly(db);
        }
    }

    @Test
    void publishBoundDistrictHonoursTheCountyHubOptIn() throws Exception {
        List<SignedCountySnapshot> captured = new ArrayList<>();
        CountySnapshotPublisherWorker worker = newWorker(captured);
        DistrictTaskRunner runner = new DistrictTaskRunner(registry);

        // The small district never enabled county_hub, so the one-time task path publishes nothing.
        List<Optional<SignedCountySnapshot>> results = new ArrayList<>();
        runner.runUnchecked(CountySnapshotPublisherWorker.payload(smallTenant.slug(), SNAPSHOT_DATE),
                p -> results.add(worker.publishBoundDistrict(p)));
        assertThat(results).singleElement().satisfies(r -> assertThat(r).isEmpty());
        assertThat(captured).isEmpty();

        runner.runUnchecked(CountySnapshotPublisherWorker.payload(largeTenant.slug(), SNAPSHOT_DATE),
                p -> results.add(worker.publishBoundDistrict(p)));
        assertThat(results).hasSize(2);
        assertThat(results.get(1)).isPresent();
        assertThat(captured).hasSize(1);
    }

    @Test
    void workerRefusesToStartPublishingOverHttpWithoutAnExplicitSigningSecret() {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();

        StandardEnvironment endpointOnly = new StandardEnvironment();
        endpointOnly.getPropertySources().addFirst(new MapPropertySource("t", Map.of(
                CountySnapshotPublisherWorker.PROP_ENDPOINT_URL, "https://hub.example.test/ingest")));
        assertThatThrownBy(() -> new CountySnapshotPublisherWorker(
                        pools, registry, beans.getBeanProvider(CountyHubClient.class),
                        beans.getBeanProvider(SigningSecret.class), endpointOnly))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(CountySnapshotPublisherWorker.PROP_SIGNING_SECRET);

        StandardEnvironment withSecret = new StandardEnvironment();
        withSecret.getPropertySources().addFirst(new MapPropertySource("t", Map.of(
                CountySnapshotPublisherWorker.PROP_ENDPOINT_URL, "https://hub.example.test/ingest",
                CountySnapshotPublisherWorker.PROP_SIGNING_SECRET, "whsec_county_hub_test_secret_material_0123456789abcdef")));
        assertThat(new CountySnapshotPublisherWorker(
                        pools, registry, beans.getBeanProvider(CountyHubClient.class),
                        beans.getBeanProvider(SigningSecret.class), withSecret))
                .isNotNull();

        // Plain http to a remote host is refused at construction.
        StandardEnvironment plainHttp = new StandardEnvironment();
        plainHttp.getPropertySources().addFirst(new MapPropertySource("t", Map.of(
                CountySnapshotPublisherWorker.PROP_ENDPOINT_URL, "http://hub.example.test/ingest",
                CountySnapshotPublisherWorker.PROP_SIGNING_SECRET, "whsec_county_hub_test_secret_material_0123456789abcdef")));
        assertThatThrownBy(() -> new CountySnapshotPublisherWorker(
                        pools, registry, beans.getBeanProvider(CountyHubClient.class),
                        beans.getBeanProvider(SigningSecret.class), plainHttp))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("https");
    }

    @Test
    void httpCountyHubClientRequiresHttpsAndOnlyExactLoopbackHostsMayUsePlainHttp() {
        assertThat(new CountyHubClient.HttpCountyHubClient(URI.create("https://hub.example.test/ingest"))).isNotNull();

        assertThatThrownBy(() -> new CountyHubClient.HttpCountyHubClient(URI.create("http://hub.example.test/ingest")))
                .isInstanceOf(IllegalArgumentException.class);
        // Loopback http is closed by default and needs the explicit flag.
        assertThatThrownBy(() -> new CountyHubClient.HttpCountyHubClient(URI.create("http://127.0.0.1:8081/ingest")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new CountyHubClient.HttpCountyHubClient(URI.create("http://127.0.0.1:8081/ingest"), true)).isNotNull();
        assertThat(new CountyHubClient.HttpCountyHubClient(URI.create("http://localhost:8081/ingest"), true)).isNotNull();

        // Look-alike hosts never pass, even with the flag.
        for (String sneaky : List.of(
                "http://127.0.0.1.evil.example/ingest",
                "http://localhost.evil.example/ingest",
                "http://localhost@evil.example/ingest",
                "http://127.0.0.1@evil.example/ingest",
                "ftp://hub.example.test/ingest")) {
            assertThatThrownBy(() -> new CountyHubClient.HttpCountyHubClient(URI.create(sneaky), true))
                    .as(sneaky)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void sweepRespectsCountyHubModuleOptInSwitch() {
        List<SignedCountySnapshot> captured = new ArrayList<>();
        CountySnapshotPublisherWorker worker = newWorker(captured);
        DistrictTaskRunner runner = new DistrictTaskRunner(registry);

        // smallDistrict has county_hub = 0 (default from V004); largeDistrict has county_hub = 1.
        List<SignedCountySnapshot> published = worker.publishAllEnabledDistricts(runner, SNAPSHOT_DATE);
        assertThat(published).hasSize(1);
        assertThat(published.getFirst().districtSlug()).isEqualTo("wayne-large");
        assertThat(captured).hasSize(1);
    }

    private static CountySnapshotPublisherWorker newWorker(List<SignedCountySnapshot> captured) {
        Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneId.of("UTC"));
        CountySnapshotAggregator aggregator =
                new CountySnapshotAggregator(new CountySmallCellSuppressor(10), fixedClock);
        return new CountySnapshotPublisherWorker(
                pools,
                registry,
                aggregator,
                captured::add,
                TEST_SECRET,
                fixedClock,
                ZoneId.of("America/Detroit"));
    }

    private static void assertZeroPiiInPayload(String json) {
        assertThat(SEEDED_PII_TOKENS).isNotEmpty();
        for (String pii : SEEDED_PII_TOKENS) {
            assertThat(json)
                    .as("Outbound County Hub JSON must NEVER contain student PII token: %s", pii)
                    .doesNotContain(pii);
        }
    }

    private static void assertValidSignature(SignedCountySnapshot signed) {
        assertThat(WebhookSigner.verify(
                        TEST_SECRET,
                        signed.timestampHeader(),
                        signed.signatureHeader(),
                        signed.payloadJson(),
                        FIXED_NOW,
                        Duration.ofSeconds(300)))
                .isEqualTo(WebhookSigner.Verification.VALID);

        // Tampering with JSON invalidates HMAC signature.
        assertThat(WebhookSigner.verify(
                        TEST_SECRET,
                        signed.timestampHeader(),
                        signed.signatureHeader(),
                        signed.payloadJson() + " ",
                        FIXED_NOW,
                        Duration.ofSeconds(300)))
                .isEqualTo(WebhookSigner.Verification.SIGNATURE_MISMATCH);
    }

    private static void seedSmallDistrict(JdbcClient jdbc) {
        long distId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'maple-small', N'Maple Small District')");
        long schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Maple K-12')");
        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        // 7 active students (5 of them seniors in 2027 cohort) -> ALL < 10!
        for (int i = 1; i <= 7; i++) {
            String first = "SmallFirst" + i;
            String last = "SmallLast" + i;
            String sisId = "SML-00" + i;
            String uic = "910000000" + i;
            SEEDED_PII_TOKENS.addAll(List.of(first, last, sisId, uic));

            Integer cohort = i <= 5 ? 2027 : 2029;
            String status = i <= 3 ? "graduated" : "active";
            long sid = insert(jdbc, """
                    INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                    VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'%s', N'%s', %d, N'%s')
                    """.formatted(schoolId, sisId, uic, uic, first, last, i <= 5 ? "12" : "10", cohort, status));
            jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) VALUES (?, ?, ?, N'12', 1, N'home', 1.00, '2026-08-25', N'active')")
                    .params(sid, schoolId, yearId).update();
            int present = i <= 2 ? 200 : 300;
            jdbc.sql("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio) VALUES (?, ?, ?, N'present', ?, 300, ?)")
                    .params(sid, schoolId, Date.valueOf(LocalDate.of(2026, 10, 1)), present, present == 300 ? 1.0 : 0.6667).update();
        }
    }

    private static void seedLargeDistrict(JdbcClient jdbc) {
        // Enable county_hub module switch for this district!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'county_hub'").update();

        long distId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'wayne-large', N'Wayne Large District')");
        long schoolId = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Wayne Central High')");
        long yearId = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        // 30 active students:
        // - Students 1..24 are in 2027 senior cohort; 1..14 are graduated (14/24 = 5833 bps, complement 10 >= 10!)
        // - Students 1..20 have 300/300 attendance; 21..30 have 240/300 (80% -> 10 chronic absent!)
        // - Students 1..10 have active IEPs (10); 11..13 have active 504 plans (3 < 10 -> primary + complementary suppression!)
        for (int i = 1; i <= 30; i++) {
            String first = "WayneFirst" + i;
            String last = "WayneLast" + i;
            String sisId = String.format("WYN-%04d", i);
            String uic = String.format("820000%04d", i);
            SEEDED_PII_TOKENS.addAll(List.of(first, last, sisId, uic));

            Integer cohort = i <= 24 ? 2027 : 2029;
            String studentStatus = i <= 14 ? "graduated" : "active";
            long sid = insert(jdbc, """
                    INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                    VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'%s', N'%s', %d, N'%s')
                    """.formatted(schoolId, sisId, uic, uic, first, last, i <= 24 ? "12" : "10", cohort, studentStatus));
            jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status) VALUES (?, ?, ?, N'12', 1, N'home', 1.00, '2026-08-25', N'active')")
                    .params(sid, schoolId, yearId).update();

            int present = i <= 20 ? 300 : 240;
            jdbc.sql("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio) VALUES (?, ?, ?, N'present', ?, 300, ?)")
                    .params(sid, schoolId, Date.valueOf(LocalDate.of(2026, 10, 2)), present, present == 300 ? 1.0 : 0.8000).update();

            if (i <= 10) {
                jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'iep', N'active')")
                        .params(sid, schoolId).update();
                if (i == 1) {
                    // Holds BOTH plan types: counts once, as iep, never again as plan_504_only.
                    jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'plan_504', N'active')")
                            .params(sid, schoolId).update();
                }
            } else if (i <= 13) {
                jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'plan_504', N'active')")
                        .params(sid, schoolId).update();
            }
        }
        seedFormerStudentWithIep(jdbc, schoolId, yearId);
    }

    /** A student whose primary enrollment already ended: their plans must never count toward enrollment subgroups. */
    private static void seedFormerStudentWithIep(JdbcClient jdbc, long schoolId, long yearId) {
        long sid = insert(jdbc, """
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, graduation_cohort_year, status)
                VALUES (%d, N'FORMER-0001', N'830000FORM', N'830000FORM', N'FormerFirst', N'FormerLast', N'09', 2030, N'withdrawn')
                """.formatted(schoolId));
        SEEDED_PII_TOKENS.addAll(List.of("FormerFirst", "FormerLast", "FORMER-0001", "830000FORM"));
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, end_date, status) VALUES (?, ?, ?, N'09', 1, N'home', 1.00, '2025-08-25', '2026-01-15', N'withdrawn')")
                .params(sid, schoolId, yearId).update();
        jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'iep', N'active')")
                .params(sid, schoolId).update();
        jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'plan_504', N'active')")
                .params(sid, schoolId).update();
    }

    private static TenantDescriptor tenant(String slug, String name, String dbName) {
        return new TenantDescriptor(
                slug, name, Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static HikariDataSource pool(String dbName) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        cfg.setUsername(SharedSqlServer.username());
        cfg.setPassword(SharedSqlServer.password());
        cfg.setMaximumPoolSize(4);
        return new HikariDataSource(cfg);
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
