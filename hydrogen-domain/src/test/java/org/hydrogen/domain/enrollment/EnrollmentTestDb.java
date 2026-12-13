package org.hydrogen.domain.enrollment;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Shares the warm {@link SharedSqlServer} container across every enrollment test class, creating and
 * dropping a freshly migrated district database per {@link #create()} / {@link #close()} lifecycle.
 */
final class EnrollmentTestDb implements AutoCloseable {

    final String database;
    final HikariDataSource ds;
    final long districtId;
    final long schoolA;
    final long schoolB;
    final long schoolYearId;
    final long staffUser;
    final long otherStaffUser;

    private EnrollmentTestDb(String database, HikariDataSource ds, long districtId, long schoolA, long schoolB,
            long schoolYearId, long staffUser, long otherStaffUser) {
        this.database = database;
        this.ds = ds;
        this.districtId = districtId;
        this.schoolA = schoolA;
        this.schoolB = schoolB;
        this.schoolYearId = schoolYearId;
        this.staffUser = staffUser;
        this.otherStaffUser = otherStaffUser;
    }

    static EnrollmentTestDb create() throws SQLException {
        String database = SharedSqlServer.createDatabase("enroll");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl(database));
        config.setUsername(SharedSqlServer.username());
        config.setPassword(SharedSqlServer.password());
        config.setMaximumPoolSize(8);
        HikariDataSource ds = new HikariDataSource(config);
        new HydrogenMigrator().migrateDistrict(new TenantDescriptor("enroll", "Enroll District",
                Set.of("enroll.test"), jdbcUrl(database), null, null, null, null, null,
                TenantDescriptor.STATUS_ACTIVE), ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc, "INSERT INTO dbo.districts (slug, name) VALUES (N'enroll', N'Enroll District')");
        long schoolA = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Canton High')");
        long schoolB = insert(jdbc, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Ford Career Center')");
        long year = insert(jdbc, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long staff = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'registrar@enroll.test', N'Ms. Alvarez')");
        long other = insert(jdbc, "INSERT INTO dbo.users (email, display_name) VALUES (N'clerk@enroll.test', N'Mr. Chen')");
        return new EnrollmentTestDb(database, ds, districtId, schoolA, schoolB, year, staff, other);
    }

    JdbcClient jdbc() {
        return JdbcClient.create(ds);
    }

    /** A student row with no enrollment, for tests that build their own enrollments. */
    long bareStudent(String sisId, String first, String last) {
        return insert(jdbc(), "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolA + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'09', N'active')");
    }

    long count(String sql, Object... params) {
        return jdbc().sql(sql).params(params).query(Long.class).single();
    }

    /** One column of the first row, as text, or null when there is none. */
    String text(String sql, Object... params) {
        List<String> rows = jdbc().sql(sql).params(params).query((row, n) -> row.getString(1)).list();
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The first row's columns joined with "/" (null as empty), or null when there is no row. For comparing a few fields at once. */
    String row(String sql, Object... params) {
        List<String> rows = jdbc().sql(sql).params(params).query((row, n) -> {
            StringBuilder joined = new StringBuilder();
            for (int i = 1; i <= row.getMetaData().getColumnCount(); i++) {
                if (i > 1) {
                    joined.append('/');
                }
                String value = row.getString(i);
                joined.append(value == null ? "" : value);
            }
            return joined.toString();
        }).list();
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Every row of a two-column query as {@code a|b}. */
    List<String> pairs(String sql, Object... params) throws SQLException {
        try (Connection connection = ds.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            List<String> rows = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(result.getString(1) + "|" + result.getString(2));
                }
            }
            return rows;
        }
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static String jdbcUrl(String database) {
        return SharedSqlServer.jdbcUrl(database);
    }

    @Override
    public void close() {
        try {
            ds.close();
        } finally {
            SharedSqlServer.dropDatabaseQuietly(database);
        }
    }
}
