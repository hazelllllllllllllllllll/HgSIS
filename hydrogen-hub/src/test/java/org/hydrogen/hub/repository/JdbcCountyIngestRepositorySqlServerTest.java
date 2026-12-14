package org.hydrogen.hub.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import javax.sql.DataSource;
import org.hydrogen.hub.ingest.CountyIngestAuthException;
import org.hydrogen.hub.ingest.CountySnapshotIngestReceipt;
import org.hydrogen.hub.ingest.CountySnapshotIngestService;
import org.hydrogen.hub.migration.CountyHubMigrator;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;
import org.hydrogen.hub.service.CountySummaryService;
import org.hydrogen.hub.service.CountySummaryView;
import org.hydrogen.hub.suppression.SmallCellSuppressor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * End-to-end SQL Server persistence test for {@link JdbcCountyIngestRepository} and {@link
 * CountySnapshotIngestService} against the external SQL Server configured via {@code
 * HYDROGEN_TEST_SQLSERVER_URL} (no Docker, zero {@code hydrogen-db} dependency).
 */
class JdbcCountyIngestRepositorySqlServerTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-13T15:00:00Z");

    private static String adminUrl;
    private static String adminUser;
    private static String adminPassword;
    private static String testDbName;
    private static DataSource countyDataSource;

    @BeforeAll
    static void setUpDatabase() throws Exception {
        adminUrl = System.getenv("HYDROGEN_TEST_SQLSERVER_URL");
        adminUser = System.getenv("HYDROGEN_TEST_SQLSERVER_USER");
        adminPassword = System.getenv("HYDROGEN_TEST_SQLSERVER_PASSWORD");
        assumeTrue(
                adminUrl != null && !adminUrl.isBlank(),
                "HYDROGEN_TEST_SQLSERVER_URL not configured; skipping live SQL Server ingest test");

        byte[] suffix = new byte[4];
        new SecureRandom().nextBytes(suffix);
        testDbName = "hydrogen_hub_ingest_" + HexFormat.of().formatHex(suffix);

        try (Connection conn = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
                Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE DATABASE [" + testDbName + "]");
        }

        String dbUrl = appendDatabaseName(adminUrl, testDbName);
        countyDataSource = new DriverManagerDataSource(dbUrl, adminUser, adminPassword);

        // Migrate the aggregate-only county schema via Flyway
        new CountyHubMigrator().migrate(countyDataSource);

        // Seed one active district, one small active academy, and one inactive district
        JdbcClient jdbc = JdbcClient.create(countyDataSource);
        jdbc.sql("""
                INSERT INTO dbo.county_districts (slug, display_name, district_code, active)
                VALUES (N'plymouth-canton', N'Plymouth-Canton Community Schools', N'82100', 1),
                       (N'cedar-creek-academy', N'Cedar Creek Academy', N'82991', 1),
                       (N'closed-district', N'Closed District', N'82999', 0)
                """).update();
    }

    @AfterAll
    static void tearDownDatabase() {
        if (testDbName == null || adminUrl == null || adminUrl.isBlank()) {
            return;
        }
        try (Connection conn = DriverManager.getConnection(adminUrl, adminUser, adminPassword);
                Statement stmt = conn.createStatement()) {
            stmt.execute("ALTER DATABASE [" + testDbName + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE");
            stmt.execute("DROP DATABASE [" + testDbName + "]");
        } catch (Exception ignored) {
            // Best-effort cleanup of throwaway test database
        }
    }

    @Test
    void upsertsIdempotentlyAcrossAllFourCountyTablesAndFeedsCountySummary() {
        JdbcCountyIngestRepository ingestRepo = new JdbcCountyIngestRepository(countyDataSource);
        JdbcCountyMetricsRepository metricsRepo = new JdbcCountyMetricsRepository(countyDataSource);
        SmallCellSuppressor suppressor = new SmallCellSuppressor(10);
        CountySnapshotIngestService ingestService =
                new CountySnapshotIngestService(ingestRepo, suppressor, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        String initialJson = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "plymouth-canton",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": 16420,
                  "totalEnrollmentSuppressed": false,
                  "attendanceRateBps": 8720,
                  "attendanceRateSuppressed": false,
                  "chronicAbsentCount": 1820,
                  "chronicAbsentSuppressed": false,
                  "chronicAbsentRateBps": 1108,
                  "graduationCohortCount": 1250,
                  "graduationCohortSuppressed": false,
                  "graduationRateBps": 9520,
                  "graduationRateSuppressed": false,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {"metricKey": "support_plan_distribution", "subgroupKey": "iep", "periodDate": "2026-12-12", "numerator": 1800, "denominator": 16420, "suppressed": false},
                    {"metricKey": "support_plan_distribution", "subgroupKey": "general_ed", "periodDate": "2026-12-12", "numerator": 14620, "denominator": 16420, "suppressed": false}
                  ],
                  "generatedAt": "2026-12-13T14:55:00Z"
                }
                """;

        CountySnapshotIngestReceipt first =
                ingestService.ingest("plymouth-canton", initialJson.getBytes(StandardCharsets.UTF_8));
        assertThat(first.status()).isEqualTo("accepted");
        assertThat(first.snapshotId()).isPositive();
        assertThat(first.subgroupMetricsUpserted()).isEqualTo(2);
        assertThat(first.alertsUpserted()).isEqualTo(1);

        // Replay with updated enrollment & subgroup numerator for the same (district_slug, school_year, snapshot_date)
        String updatedJson = initialJson
                .replace("\"totalEnrollment\": 16420", "\"totalEnrollment\": 16500")
                .replace("\"denominator\": 16420", "\"denominator\": 16500")
                .replace("\"numerator\": 14620", "\"numerator\": 14700");

        CountySnapshotIngestReceipt second =
                ingestService.ingest("plymouth-canton", updatedJson.getBytes(StandardCharsets.UTF_8));
        assertThat(second.snapshotId()).isEqualTo(first.snapshotId());

        // Verify all 4 tables in SQL Server directly via JdbcCountyMetricsRepository
        CountyDistrict district = ingestRepo.findDistrictBySlug("plymouth-canton").orElseThrow();
        assertThat(district.lastSnapshotAt()).isEqualTo(Instant.parse("2026-12-13T14:55:00Z"));

        List<CountySnapshot> snapshots = metricsRepo.findLatestSnapshots();
        assertThat(snapshots).hasSize(1);
        assertThat(snapshots.get(0).totalEnrollment()).isEqualTo(16500);
        assertThat(snapshots.get(0).attendanceRateBps()).isEqualTo(8720);
        assertThat(snapshots.get(0).graduationCohortCount()).isEqualTo(1250);
        assertThat(snapshots.get(0).graduationRateBps()).isEqualTo(9520);

        List<CountyMetricPoint> series =
                metricsRepo.findMetricSeries("plymouth-canton", "support_plan_distribution");
        assertThat(series).hasSize(2);
        assertThat(series)
                .filteredOn(p -> p.subgroupKey().equals("general_ed"))
                .singleElement()
                .satisfies(p -> {
                    assertThat(p.numerator()).isEqualTo(14700);
                    assertThat(p.denominator()).isEqualTo(16500);
                    assertThat(p.suppressed()).isFalse();
                });

        // Alert MUST be deduplicated (1 row even after 2 ingests!)
        List<CountyAlert> alerts = metricsRepo.findActiveAlerts();
        assertThat(alerts).hasSize(1);
        assertThat(alerts.get(0).severity()).isEqualTo("warning");
        assertThat(alerts.get(0).category()).isEqualTo("attendance");

        // Also ingest a fully-suppressed small academy snapshot (NULL ints + suppressed BIT = 1)
        String suppressedAcademyJson = """
                {
                  "schemaVersion": "1.0",
                  "districtSlug": "cedar-creek-academy",
                  "schoolYear": "2026-27",
                  "snapshotDate": "2026-12-12",
                  "totalEnrollment": null,
                  "totalEnrollmentSuppressed": true,
                  "attendanceRateBps": null,
                  "attendanceRateSuppressed": true,
                  "chronicAbsentCount": null,
                  "chronicAbsentSuppressed": true,
                  "chronicAbsentRateBps": null,
                  "graduationCohortCount": null,
                  "graduationCohortSuppressed": true,
                  "graduationRateBps": null,
                  "graduationRateSuppressed": true,
                  "suppressionThreshold": 10,
                  "subgroupMetrics": [
                    {"metricKey": "support_plan_distribution", "subgroupKey": "iep", "periodDate": "2026-12-12", "numerator": null, "denominator": null, "suppressed": true},
                    {"metricKey": "support_plan_distribution", "subgroupKey": "general_ed", "periodDate": "2026-12-12", "numerator": null, "denominator": null, "suppressed": true}
                  ],
                  "generatedAt": "2026-12-13T14:56:00Z"
                }
                """;
        ingestService.ingest("cedar-creek-academy", suppressedAcademyJson.getBytes(StandardCharsets.UTF_8));

        // Inactive district fails closed
        assertThatThrownBy(() -> ingestService.ingest(
                        "closed-district",
                        initialJson.replace("plymouth-canton", "closed-district").getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(CountyIngestAuthException.class);

        // Verify CountySummaryService reads the ingested SQL Server rows cleanly
        CountySummaryService summaryService = new CountySummaryService(metricsRepo, suppressor);
        CountySummaryView summary = summaryService.buildSummary();
        assertThat(summary.activeDistrictCount()).isEqualTo(2);
        assertThat(summary.reportingDistrictCount()).isEqualTo(2);
        assertThat(summary.countyTotalEnrollment().count()).isEqualTo(16500);
        assertThat(summary.districts().get(0).slug()).isEqualTo("cedar-creek-academy");
        assertThat(summary.districts().get(0).enrollment().suppressed()).isTrue();
        assertThat(summary.districts().get(1).slug()).isEqualTo("plymouth-canton");
        assertThat(summary.districts().get(1).enrollment().count()).isEqualTo(16500);
        assertThat(summary.latestSnapshotDate()).isEqualTo(LocalDate.of(2026, 12, 12));
    }

    private static String appendDatabaseName(String baseUrl, String dbName) {
        String trimmed = baseUrl.endsWith(";") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return trimmed + ";databaseName=" + dbName;
    }
}
