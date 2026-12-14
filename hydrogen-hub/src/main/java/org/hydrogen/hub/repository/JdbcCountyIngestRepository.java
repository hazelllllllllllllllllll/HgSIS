package org.hydrogen.hub.repository;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.hub.ingest.CountyIngestAuthException;
import org.hydrogen.hub.model.CountyDistrict;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SQL Server {@link JdbcClient}-backed ingest repository targeting the aggregate-only {@code
 * hydrogen_county} database. All four tables are updated idempotently inside a single transaction.
 */
public class JdbcCountyIngestRepository implements CountyIngestRepository {

    private static final String SELECT_DISTRICT_BY_SLUG = """
            SELECT slug, display_name, district_code, active, last_snapshot_at
            FROM dbo.county_districts
            WHERE slug = ?
            """;

    private static final String UPDATE_DISTRICT_LAST_SNAPSHOT = """
            UPDATE dbo.county_districts
            SET last_snapshot_at = CASE
                    WHEN last_snapshot_at IS NULL OR last_snapshot_at < ? THEN ?
                    ELSE last_snapshot_at
                END
            WHERE slug = ? AND active = 1
            """;

    private static final String MERGE_SNAPSHOT = """
            MERGE dbo.county_snapshots WITH (HOLDLOCK) AS target
            USING (SELECT ? AS district_slug, ? AS school_year, ? AS snapshot_date) AS src
               ON target.district_slug = src.district_slug
              AND target.school_year = src.school_year
              AND target.snapshot_date = src.snapshot_date
            WHEN MATCHED THEN
                UPDATE SET
                    total_enrollment = ?,
                    attendance_rate_bps = ?,
                    chronic_absent_count = ?,
                    chronic_absent_suppressed = ?,
                    graduation_cohort_count = ?,
                    graduation_rate_bps = ?,
                    created_at = ?
            WHEN NOT MATCHED THEN
                INSERT (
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
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            OUTPUT INSERTED.id;
            """;

    private static final String MERGE_METRIC_POINT = """
            MERGE dbo.county_metric_series WITH (HOLDLOCK) AS target
            USING (
                SELECT ? AS district_slug,
                       ? AS metric_key,
                       ? AS subgroup_key,
                       ? AS period_date
            ) AS src
               ON target.district_slug = src.district_slug
              AND target.metric_key = src.metric_key
              AND target.subgroup_key = src.subgroup_key
              AND target.period_date = src.period_date
            WHEN MATCHED THEN
                UPDATE SET
                    numerator = ?,
                    denominator = ?,
                    suppressed = ?,
                    created_at = ?
            WHEN NOT MATCHED THEN
                INSERT (
                    district_slug,
                    metric_key,
                    subgroup_key,
                    period_date,
                    numerator,
                    denominator,
                    suppressed,
                    created_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?);
            """;

    private static final String MERGE_ALERT = """
            MERGE dbo.county_alerts WITH (HOLDLOCK) AS target
            USING (
                SELECT ? AS district_slug,
                       ? AS category,
                       ? AS summary_text
            ) AS src
               ON target.district_slug = src.district_slug
              AND target.category = src.category
              AND target.summary_text = src.summary_text
              AND target.acknowledged_at IS NULL
            WHEN MATCHED THEN
                UPDATE SET severity = ?
            WHEN NOT MATCHED THEN
                INSERT (
                    district_slug,
                    severity,
                    category,
                    summary_text,
                    created_at,
                    acknowledged_at
                )
                VALUES (?, ?, ?, ?, ?, NULL);
            """;

    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactionTemplate;

    public JdbcCountyIngestRepository(DataSource countyDataSource) {
        Objects.requireNonNull(countyDataSource, "countyDataSource");
        this.jdbcClient = JdbcClient.create(countyDataSource);
        this.transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(countyDataSource));
    }

    @Override
    public Optional<CountyDistrict> findDistrictBySlug(String districtSlug) {
        Objects.requireNonNull(districtSlug, "districtSlug");
        return jdbcClient
                .sql(SELECT_DISTRICT_BY_SLUG)
                .param(districtSlug)
                .query((row, n) -> new CountyDistrict(
                        row.getString("slug"),
                        row.getString("display_name"),
                        row.getString("district_code"),
                        row.getBoolean("active"),
                        nullableInstant(row, "last_snapshot_at")))
                .optional();
    }

    @Override
    public PersistResult persistSnapshot(PersistCommand command) {
        Objects.requireNonNull(command, "command");
        return Objects.requireNonNull(transactionTemplate.execute(status -> persistInTransaction(command)));
    }

    private PersistResult persistInTransaction(PersistCommand command) {
        Timestamp recordedTs = Timestamp.from(command.recordedAt().truncatedTo(ChronoUnit.MILLIS));
        Date snapshotSqlDate = Date.valueOf(command.snapshotDate());

        int updatedDistricts = jdbcClient
                .sql(UPDATE_DISTRICT_LAST_SNAPSHOT)
                .param(recordedTs)
                .param(recordedTs)
                .param(command.districtSlug())
                .update();
        if (updatedDistricts != 1) {
            throw new CountyIngestAuthException("district_unknown_or_inactive");
        }

        SqlParameterValue totalEnrollment = nullableIntParam(command.totalEnrollment());
        SqlParameterValue attendanceRateBps = nullableIntParam(command.attendanceRateBps());
        SqlParameterValue chronicAbsentCount = nullableIntParam(command.chronicAbsentCount());
        SqlParameterValue gradCohortCount = nullableIntParam(command.graduationCohortCount());
        SqlParameterValue gradRateBps = nullableIntParam(command.graduationRateBps());

        long snapshotId = jdbcClient
                .sql(MERGE_SNAPSHOT)
                .params(
                        command.districtSlug(),
                        command.schoolYear(),
                        snapshotSqlDate,
                        // UPDATE
                        totalEnrollment,
                        attendanceRateBps,
                        chronicAbsentCount,
                        command.chronicAbsentSuppressed(),
                        gradCohortCount,
                        gradRateBps,
                        recordedTs,
                        // INSERT
                        command.districtSlug(),
                        command.schoolYear(),
                        snapshotSqlDate,
                        totalEnrollment,
                        attendanceRateBps,
                        chronicAbsentCount,
                        command.chronicAbsentSuppressed(),
                        gradCohortCount,
                        gradRateBps,
                        recordedTs)
                .query(Long.class)
                .single();

        for (MetricPointUpsert point : command.metricPoints()) {
            Date periodSqlDate = Date.valueOf(point.periodDate());
            SqlParameterValue numerator = nullableIntParam(point.numerator());
            SqlParameterValue denominator = nullableIntParam(point.denominator());
            jdbcClient
                    .sql(MERGE_METRIC_POINT)
                    .params(
                            command.districtSlug(),
                            point.metricKey(),
                            point.subgroupKey(),
                            periodSqlDate,
                            // UPDATE
                            numerator,
                            denominator,
                            point.suppressed(),
                            recordedTs,
                            // INSERT
                            command.districtSlug(),
                            point.metricKey(),
                            point.subgroupKey(),
                            periodSqlDate,
                            numerator,
                            denominator,
                            point.suppressed(),
                            recordedTs)
                    .update();
        }

        for (AlertUpsert alert : command.alerts()) {
            jdbcClient
                    .sql(MERGE_ALERT)
                    .params(
                            command.districtSlug(),
                            alert.category(),
                            alert.summaryText(),
                            // UPDATE
                            alert.severity(),
                            // INSERT
                            command.districtSlug(),
                            alert.severity(),
                            alert.category(),
                            alert.summaryText(),
                            recordedTs)
                    .update();
        }

        return new PersistResult(snapshotId, command.metricPoints().size(), command.alerts().size());
    }

    private static SqlParameterValue nullableIntParam(Integer value) {
        return new SqlParameterValue(Types.INTEGER, value);
    }

    private static Instant nullableInstant(ResultSet row, String column) throws SQLException {
        Timestamp timestamp = row.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
