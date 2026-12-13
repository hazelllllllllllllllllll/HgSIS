package org.hydrogen.hub.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.api.configuration.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class CountyHubMigratorTest {

    @Test
    void migratorUsesDedicatedCountyLocationAndHistoryTable() {
        DataSource dataSource = new DriverManagerDataSource("jdbc:sqlserver://localhost:1433;databaseName=hydrogen_county");
        CountyHubMigrator migrator = new CountyHubMigrator();

        Configuration config = migrator.configure(dataSource).load().getConfiguration();

        assertThat(config.getTable()).isEqualTo("flyway_county_schema_history");
        assertThat(Arrays.stream(config.getLocations()).map(Object::toString))
                .containsExactly("classpath:db/migration/county");
        assertThat(config.isBaselineOnMigrate()).isTrue();
        assertThat(config.getBaselineVersion().getVersion()).isEqualTo("0");
    }

    @Test
    void migratorRejectsNullDataSource() {
        CountyHubMigrator migrator = new CountyHubMigrator();

        assertThatThrownBy(() -> migrator.migrate(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> migrator.configure(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void migrationSqlDefinesAllFourAggregateTablesAndRequiredColumns() throws IOException {
        String sql = readMigration("db/migration/county/V001__create_county_aggregates.sql");

        assertThat(sql)
                .contains("CREATE TABLE dbo.county_districts")
                .contains("CREATE TABLE dbo.county_snapshots")
                .contains("CREATE TABLE dbo.county_metric_series")
                .contains("CREATE TABLE dbo.county_alerts");

        // dbo.county_districts columns
        for (String column : List.of("slug", "display_name", "district_code", "active", "last_snapshot_at")) {
            assertThat(sql).as("county_districts column %s", column).containsPattern("\\b" + column + "\\b");
        }

        // dbo.county_snapshots columns
        for (String column : List.of(
                "id",
                "district_slug",
                "school_year",
                "snapshot_date",
                "total_enrollment",
                "attendance_rate_bps",
                "chronic_absent_count",
                "chronic_absent_suppressed",
                "graduation_rate_bps",
                "created_at")) {
            assertThat(sql).as("county_snapshots column %s", column).containsPattern("\\b" + column + "\\b");
        }

        // dbo.county_metric_series columns
        for (String column : List.of(
                "metric_key", "subgroup_key", "period_date", "numerator", "denominator", "suppressed")) {
            assertThat(sql).as("county_metric_series column %s", column).containsPattern("\\b" + column + "\\b");
        }

        // dbo.county_alerts columns
        for (String column : List.of("severity", "category", "summary_text", "acknowledged_at")) {
            assertThat(sql).as("county_alerts column %s", column).containsPattern("\\b" + column + "\\b");
        }

        // Balanced parentheses and SQL Server types (no Postgres-only syntax)
        assertThat(countChar(sql, '(')).isEqualTo(countChar(sql, ')'));
        assertThat(sql).doesNotContainIgnoringCase("SERIAL").doesNotContainIgnoringCase("TIMESTAMPTZ");
        assertThat(sql).contains("NVARCHAR").contains("DATETIME2(3)").contains("SYSUTCDATETIME()");
    }

    private static String readMigration(String resourcePath) throws IOException {
        try (InputStream in = CountyHubMigratorTest.class.getClassLoader().getResourceAsStream(resourcePath)) {
            assertThat(in).as("migration resource %s", resourcePath).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static long countChar(String text, char target) {
        return text.chars().filter(c -> c == target).count();
    }
}
