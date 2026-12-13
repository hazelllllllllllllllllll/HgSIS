package org.hydrogen.hub.repository;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.hydrogen.hub.model.CountyAlert;
import org.hydrogen.hub.model.CountyDistrict;
import org.hydrogen.hub.model.CountyMetricPoint;
import org.hydrogen.hub.model.CountySnapshot;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * {@link JdbcClient}-backed repository targeting the aggregate-only {@code hydrogen_county}
 * database. Never accesses district pools or student tables.
 */
public class JdbcCountyMetricsRepository implements CountyMetricsRepository {

    private static final String SELECT_ACTIVE_DISTRICTS = """
            SELECT slug, display_name, district_code, active, last_snapshot_at
            FROM dbo.county_districts
            WHERE active = 1
            ORDER BY display_name ASC
            """;

    private static final String SELECT_LATEST_SNAPSHOTS = """
            WITH ranked AS (
                SELECT s.id,
                       s.district_slug,
                       s.school_year,
                       s.snapshot_date,
                       s.total_enrollment,
                       s.attendance_rate_bps,
                       s.chronic_absent_count,
                       s.chronic_absent_suppressed,
                       s.graduation_cohort_count,
                       s.graduation_rate_bps,
                       s.created_at,
                       ROW_NUMBER() OVER (
                           PARTITION BY s.district_slug
                           ORDER BY s.snapshot_date DESC, s.id DESC
                       ) AS rn
                FROM dbo.county_snapshots s
                JOIN dbo.county_districts d ON d.slug = s.district_slug
                WHERE d.active = 1
            )
            SELECT id,
                   district_slug,
                   school_year,
                   snapshot_date,
                   total_enrollment,
                   attendance_rate_bps,
                   chronic_absent_count,
                   chronic_absent_suppressed,
                   graduation_cohort_count,
                   graduation_rate_bps,
                   created_at
            FROM ranked
            WHERE rn = 1
            ORDER BY district_slug ASC
            """;

    private static final String SELECT_METRIC_SERIES = """
            SELECT id,
                   district_slug,
                   metric_key,
                   subgroup_key,
                   period_date,
                   numerator,
                   denominator,
                   suppressed,
                   created_at
            FROM dbo.county_metric_series
            WHERE district_slug = ? AND metric_key = ?
            ORDER BY period_date DESC, subgroup_key ASC
            """;

    private static final String SELECT_ACTIVE_ALERTS = """
            SELECT a.id,
                   a.district_slug,
                   a.severity,
                   a.category,
                   a.summary_text,
                   a.created_at,
                   a.acknowledged_at
            FROM dbo.county_alerts a
            JOIN dbo.county_districts d ON d.slug = a.district_slug
            WHERE d.active = 1 AND a.acknowledged_at IS NULL
            ORDER BY a.created_at DESC, a.id DESC
            """;

    private final JdbcClient jdbcClient;

    public JdbcCountyMetricsRepository(DataSource countyDataSource) {
        this(JdbcClient.create(Objects.requireNonNull(countyDataSource, "countyDataSource")));
    }

    public JdbcCountyMetricsRepository(JdbcClient jdbcClient) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
    }

    @Override
    public List<CountyDistrict> findActiveDistricts() {
        return jdbcClient
                .sql(SELECT_ACTIVE_DISTRICTS)
                .query((row, n) -> new CountyDistrict(
                        row.getString("slug"),
                        row.getString("display_name"),
                        row.getString("district_code"),
                        row.getBoolean("active"),
                        nullableInstant(row, "last_snapshot_at")))
                .list();
    }

    @Override
    public List<CountySnapshot> findLatestSnapshots() {
        return jdbcClient
                .sql(SELECT_LATEST_SNAPSHOTS)
                .query((row, n) -> new CountySnapshot(
                        row.getLong("id"),
                        row.getString("district_slug"),
                        row.getString("school_year"),
                        requiredLocalDate(row, "snapshot_date"),
                        nullableInt(row, "total_enrollment"),
                        nullableInt(row, "attendance_rate_bps"),
                        nullableInt(row, "chronic_absent_count"),
                        row.getBoolean("chronic_absent_suppressed"),
                        nullableInt(row, "graduation_cohort_count"),
                        nullableInt(row, "graduation_rate_bps"),
                        nullableInstant(row, "created_at")))
                .list();
    }

    @Override
    public List<CountyMetricPoint> findMetricSeries(String districtSlug, String metricKey) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        Objects.requireNonNull(metricKey, "metricKey");
        return jdbcClient
                .sql(SELECT_METRIC_SERIES)
                .param(districtSlug)
                .param(metricKey)
                .query((row, n) -> new CountyMetricPoint(
                        row.getLong("id"),
                        row.getString("district_slug"),
                        row.getString("metric_key"),
                        row.getString("subgroup_key"),
                        requiredLocalDate(row, "period_date"),
                        nullableInt(row, "numerator"),
                        nullableInt(row, "denominator"),
                        row.getBoolean("suppressed"),
                        nullableInstant(row, "created_at")))
                .list();
    }

    @Override
    public List<CountyAlert> findActiveAlerts() {
        return jdbcClient
                .sql(SELECT_ACTIVE_ALERTS)
                .query((row, n) -> new CountyAlert(
                        row.getLong("id"),
                        row.getString("district_slug"),
                        row.getString("severity"),
                        row.getString("category"),
                        row.getString("summary_text"),
                        nullableInstant(row, "created_at"),
                        nullableInstant(row, "acknowledged_at")))
                .list();
    }

    private static Integer nullableInt(ResultSet row, String column) throws SQLException {
        int value = row.getInt(column);
        return row.wasNull() ? null : value;
    }

    private static Instant nullableInstant(ResultSet row, String column) throws SQLException {
        Timestamp timestamp = row.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static LocalDate requiredLocalDate(ResultSet row, String column) throws SQLException {
        Date date = row.getDate(column);
        if (date == null) {
            throw new SQLException("Expected non-null DATE column '" + column + "'");
        }
        return date.toLocalDate();
    }
}
