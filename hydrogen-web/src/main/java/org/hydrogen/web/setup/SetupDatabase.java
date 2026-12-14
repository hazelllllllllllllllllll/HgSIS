package org.hydrogen.web.setup;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * What the setup wizard does to SQL Server: look at a database, and migrate it with {@link HydrogenMigrator}.
 *
 * <p>The connection string is built here from validated parts, never taken from the form, so nothing a person
 * types can add a JDBC property such as {@code integratedSecurity} or {@code trustServerCertificate}. The
 * login and password travel as connection properties, not in the URL.
 */
class SetupDatabase {

    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");
    private static final Pattern DATABASE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_-]{0,127}");
    private static final int MIGRATION_CONCURRENCY = 1;

    /** Where one database is and who may change it. */
    record Target(
            String host,
            int port,
            String database,
            String username,
            String password,
            boolean trustServerCertificate,
            boolean integratedSecurity) {

        Target(String host, int port, String database, String username, String password, boolean trustServerCertificate) {
            this(host, port, database, username, password, trustServerCertificate, false);
        }

        Target {
            if (host == null || !HOST.matcher(host).matches()) {
                throw new IllegalArgumentException("The database host must be a host name or IPv4 address: letters, digits, dots and hyphens.");
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("The port must be a number from 1 to 65535.");
            }
            if (database == null || !DATABASE.matcher(database).matches()) {
                throw new IllegalArgumentException("The database name may use letters, digits, underscores and hyphens, up to 128 characters.");
            }
            if (integratedSecurity) {
                username = null;
                password = null;
            } else {
                if (username == null || username.isBlank() || username.length() > 128) {
                    throw new IllegalArgumentException("Enter the SQL Server login that may create tables in this database.");
                }
                if (password == null || password.isEmpty()) {
                    throw new IllegalArgumentException("Enter that login's password.");
                }
            }
        }

        /** Certificate checking stays on unless the operator says the server's certificate is self-issued. */
        String jdbcUrl() {
            return "jdbc:sqlserver://" + host + ":" + port + ";databaseName=" + database
                    + ";encrypt=true;trustServerCertificate=" + trustServerCertificate
                    + (integratedSecurity ? ";integratedSecurity=true" : "")
                    + ";loginTimeout=10";
        }

        Connection open() throws SQLException {
            if (integratedSecurity) {
                return DriverManager.getConnection(jdbcUrl());
            }
            Properties credentials = new Properties();
            credentials.setProperty("user", username);
            credentials.setProperty("password", password);
            return DriverManager.getConnection(jdbcUrl(), credentials);
        }

        TenantDescriptor asDistrict(String slug) {
            return new TenantDescriptor(slug, slug, Set.of(), jdbcUrl(), null, username, password, null, null,
                    TenantDescriptor.STATUS_ACTIVE);
        }

        DriverManagerDataSource asDataSource() {
            return integratedSecurity
                    ? new DriverManagerDataSource(jdbcUrl())
                    : new DriverManagerDataSource(jdbcUrl(), username, password);
        }

        @Override
        public String toString() {
            return "Target[" + host + ":" + port + "/" + database
                    + (integratedSecurity ? ", auth=integrated" : ", user=" + username) + "]";
        }
    }

    /** What {@link #check} found. */
    record Check(String database, boolean connected, boolean rowVersioningOn, String message) {}

    /** Connects and reads the row-versioning setting; changes nothing. */
    Check check(Target target) {
        try (Connection connection = target.open();
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery(
                        "SELECT is_read_committed_snapshot_on FROM sys.databases WHERE database_id = DB_ID()")) {
            boolean on = row.next() && row.getBoolean(1);
            return new Check(target.database(), true, on, null);
        } catch (SQLException e) {
            return new Check(target.database(), false, false, oneLine(e));
        }
    }

    /** One district's database: its tables, and the ops tables beside them, which share the database in single mode. */
    void initializeSingle(String slug, Target target) {
        TenantDescriptor district = target.asDistrict(slug);
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateAllDistricts(java.util.List.of(district), MIGRATION_CONCURRENCY);
        migrator.migrateOps(target.asDataSource());
    }

    /** Many districts: the control database that lists them and the ops database. District databases come later. */
    void initializeMulti(Target control, Target ops) {
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateControl(control.asDataSource());
        migrator.migrateOps(ops.asDataSource());
    }

    /** A failure's first line, capped; SQL Server and Flyway messages name the problem but never carry the password. */
    static String oneLine(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String text = root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
        String first = text.lines().findFirst().orElse(text).strip();
        return first.length() > 300 ? first.substring(0, 300) + "…" : first;
    }
}
