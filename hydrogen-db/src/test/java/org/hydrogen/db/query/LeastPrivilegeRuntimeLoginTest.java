package org.hydrogen.db.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Proves that a production install does not need to run the application as a database owner.
 *
 * <p>The runtime login here is what an installer provisions: a SQL login with {@code db_datareader},
 * {@code db_datawriter} and {@code IMPERSONATE} on {@code sis_query}, and nothing else. It is neither
 * {@code sysadmin} nor {@code db_owner}. {@link SisQueryRunner} must still work through it, and
 * {@code sis_query} must still be refused the base tables and unable to rewrite its session context.
 */
@Testcontainers
class LeastPrivilegeRuntimeLoginTest {

    private static final String DATABASE = "district_least_privilege";
    private static final String RUNTIME_LOGIN = "hydrogen_runtime";
    private static final String RUNTIME_PASSWORD = "Rt!Least-Priv-9x";

    private static final int PERMISSION_DENIED = 229;
    private static final int SESSION_CONTEXT_KEY_IS_READ_ONLY = 15664;

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    @BeforeAll
    static void migrateAsOwnerThenProvisionTheRuntimeLogin() throws SQLException {
        try (Connection connection = admin("master");
                Statement sql = connection.createStatement()) {
            sql.execute("CREATE DATABASE " + DATABASE);
        }
        // The migrations are run by the owner, as the installer would run them; the runtime login never is.
        new HydrogenMigrator().migrateAllDistricts(List.of(descriptor(SQL_SERVER.getUsername(), SQL_SERVER.getPassword())), 1);

        try (Connection connection = admin(DATABASE);
                Statement sql = connection.createStatement()) {
            sql.execute("CREATE LOGIN " + RUNTIME_LOGIN + " WITH PASSWORD = '" + RUNTIME_PASSWORD + "', CHECK_POLICY = OFF");
            sql.execute("CREATE USER " + RUNTIME_LOGIN + " FOR LOGIN " + RUNTIME_LOGIN);
            sql.execute("ALTER ROLE db_datareader ADD MEMBER " + RUNTIME_LOGIN);
            sql.execute("ALTER ROLE db_datawriter ADD MEMBER " + RUNTIME_LOGIN);
            sql.execute("GRANT IMPERSONATE ON USER::sis_query TO " + RUNTIME_LOGIN);

            sql.execute("INSERT INTO dbo.districts (slug, name) VALUES (N'least-privilege', N'Least Privilege')");
            sql.execute("SET IDENTITY_INSERT dbo.schools ON");
            sql.execute("INSERT INTO dbo.schools (id, district_id, name) SELECT 1, id, N'North' FROM dbo.districts");
            sql.execute("SET IDENTITY_INSERT dbo.schools OFF");
            sql.execute("SET IDENTITY_INSERT dbo.users ON");
            sql.execute("INSERT INTO dbo.users (id, email, display_name) VALUES (42, N'u42@least.test', N'User 42')");
            sql.execute("SET IDENTITY_INSERT dbo.users OFF");
            sql.execute("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (42, 1)");
            sql.execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) VALUES "
                    + "(1, N'LP-1', N'Lena', N'North'), (1, N'LP-2', N'Leo', N'North')");
        }
    }

    @Test
    void theRuntimeLoginIsNotAnOwnerOfAnything() throws SQLException {
        try (Connection connection = runtime();
                Statement sql = connection.createStatement();
                ResultSet rows = sql.executeQuery("SELECT IS_SRVROLEMEMBER('sysadmin') AS sa, IS_MEMBER('db_owner') AS owner, "
                        + "IS_MEMBER('db_datareader') AS reader, IS_MEMBER('db_datawriter') AS writer")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt("sa")).isZero();
            assertThat(rows.getInt("owner")).isZero();
            assertThat(rows.getInt("reader")).isEqualTo(1);
            assertThat(rows.getInt("writer")).isEqualTo(1);
        }
        try (Connection connection = runtime();
                Statement sql = connection.createStatement()) {
            assertThatThrownBy(() -> sql.execute("CREATE TABLE dbo.not_allowed (id INT)"))
                    .as("the runtime login must not be able to change the schema")
                    .isInstanceOf(SQLException.class);
        }
    }

    @Test
    void sisQueryRunnerWorksThroughTheLeastPrivilegeLogin() {
        SisQueryResult result = RUNNER.queryAsUser(
                tenant(), 42, "SELECT sis_id, USER_NAME() AS who FROM reporting.students_v ORDER BY sis_id", TIMEOUT);

        assertThat(result.rows()).extracting(row -> row.get("sis_id")).containsExactly("LP-1", "LP-2");
        assertThat(result.rows()).extracting(row -> row.get("who")).containsOnly("sis_query");
    }

    @Test
    void sisQueryIsStillRefusedTheBaseTablesThroughTheLeastPrivilegeLogin() {
        assertThat(errorCode("SELECT * FROM dbo.students")).isEqualTo(PERMISSION_DENIED);
        assertThat(errorCode("SELECT * FROM dbo.user_school_scopes")).isEqualTo(PERMISSION_DENIED);
    }

    @Test
    void sisQueryStillCannotRewriteItsSessionContextThroughTheLeastPrivilegeLogin() {
        assertThat(errorCode("EXEC sp_set_session_context N'sis_user_id', 999; SELECT 1 AS n"))
                .isEqualTo(SESSION_CONTEXT_KEY_IS_READ_ONLY);
    }

    private static int errorCode(String sql) {
        SisQueryException refused =
                catchThrowableOfType(SisQueryException.class, () -> RUNNER.queryAsUser(tenant(), 42, sql, TIMEOUT));
        assertThat(refused).as("SQL Server should refuse: " + sql).isNotNull();
        return refused.sqlErrorCode();
    }

    private static TenantDescriptor tenant() {
        return descriptor(RUNTIME_LOGIN, RUNTIME_PASSWORD);
    }

    private static TenantDescriptor descriptor(String username, String password) {
        return new TenantDescriptor("district-least-privilege", "Least Privilege", Set.of("least.test"), jdbcUrl(), null,
                username, password, null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection runtime() throws SQLException {
        return DriverManager.getConnection(jdbcUrl(), RUNTIME_LOGIN, RUNTIME_PASSWORD);
    }

    private static Connection admin(String database) throws SQLException {
        return DriverManager.getConnection(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static String jdbcUrl() {
        return jdbcUrl(DATABASE);
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }
}
