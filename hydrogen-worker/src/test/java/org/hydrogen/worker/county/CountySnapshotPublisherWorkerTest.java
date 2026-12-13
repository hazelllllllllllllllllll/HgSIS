package org.hydrogen.worker.county;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Date;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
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

        // Subgroup distribution: 3 plan_504 (<10, primary suppressed), 10 iep (next-smallest non-zero ->
        // COMPLEMENTARY suppressed so 30 - 17 - 10 cannot recover 3!), 17 general_ed (visible)!
        assertThat(p.subgroupMetrics()).hasSize(3);
        var byKey = p.subgroupMetrics().stream()
                .collect(java.util.stream.Collectors.toMap(
                        CountySnapshotPayload.SubgroupMetricPoint::subgroupKey, pt -> pt));
        assertThat(byKey.get("plan_504").suppressed()).isTrue();
        assertThat(byKey.get("plan_504").numerator()).isNull();
        assertThat(byKey.get("iep").suppressed()).isTrue();
        assertThat(byKey.get("iep").numerator()).isNull();
        assertThat(byKey.get("general_ed").suppressed()).isFalse();
        assertThat(byKey.get("general_ed").numerator()).isEqualTo(17);

        assertZeroPiiInPayload(signed.payloadJson());
        assertValidSignature(signed);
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
            } else if (i <= 13) {
                jdbc.sql("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES (?, ?, N'plan_504', N'active')")
                        .params(sid, schoolId).update();
            }
        }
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
