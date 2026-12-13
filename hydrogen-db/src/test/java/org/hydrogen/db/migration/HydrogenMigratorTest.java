package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Runs the district migrations against a real SQL Server 2022 container and checks what they promise:
 * row versioning, the students audit trigger, the delete and UIC rules, and the sis_query boundary.
 */
@Testcontainers
class HydrogenMigratorTest {

    private static final String A = "district_a";
    private static final String B = "district_b";

    /** SQL Server error numbers. */
    private static final int PERMISSION_DENIED = 229;
    private static final int CROSS_DATABASE_DENIED = 916;
    private static final int FK_VIOLATION = 547;
    private static final int UNIQUE_INDEX_VIOLATION = 2601;

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();

    /** School ids seeded in each district: two schools, and user 1 is scoped to the first only. */
    private static long schoolOne;
    private static long schoolTwo;
    private static long scopedUser;

    @BeforeAll
    static void migrateBothDistrictsInParallelAndSeed() throws SQLException {
        createDatabase(A);
        createDatabase(B);

        MIGRATOR.migrateAllDistricts(List.of(district("district-a", A), district("district-b", B)), 2);

        for (String db : List.of(A, B)) {
            long districtId = insertReturningId(db,
                    "INSERT INTO dbo.districts (slug, name) VALUES (N'" + db + "', N'District " + db + "')");
            schoolOne = insertReturningId(db,
                    "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'School One')");
            schoolTwo = insertReturningId(db,
                    "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'School Two')");
            scopedUser = insertReturningId(db,
                    "INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@" + db + ".test', N'Teacher')");
            execute(db, "INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES ("
                    + scopedUser + ", " + schoolOne + ")");
        }
    }

    @Test
    void bothDistrictsRunWithReadCommittedSnapshotAndSnapshotIsolation() throws SQLException {
        for (String db : List.of(A, B)) {
            assertThat(scalar(db, "SELECT CAST(is_read_committed_snapshot_on AS INT) FROM sys.databases "
                    + "WHERE database_id = DB_ID()")).as(db + " RCSI").isEqualTo(1);
            assertThat(scalar(db, "SELECT CAST(snapshot_isolation_state AS INT) FROM sys.databases "
                    + "WHERE database_id = DB_ID()")).as(db + " snapshot isolation").isEqualTo(1);
        }
    }

    @Test
    void reportingSchemasExistAndAreOwnedByDboSoViewsChainToBaseTables() throws SQLException {
        for (String schema : List.of("reporting", "reporting_plans", "restricted", "sis_internal")) {
            assertThat(scalar(A, "SELECT USER_NAME(principal_id) FROM sys.schemas WHERE name = '" + schema + "'"))
                    .as(schema + " owner").isEqualTo("dbo");
        }
        assertThat(scalar(A, "SELECT COUNT(*) FROM sys.security_policies")).isEqualTo(0);
    }

    @Test
    void migratingAnAlreadyMigratedDistrictChangesNothing() throws SQLException {
        Object before = scalar(A, "SELECT COUNT(*) FROM dbo.flyway_schema_history");

        MIGRATOR.migrateDistrict(district("district-a", A), dataSource(A));

        assertThat(scalar(A, "SELECT COUNT(*) FROM dbo.flyway_schema_history")).isEqualTo(before);
        assertThat(scalar(A, "SELECT COUNT(*) FROM dbo.flyway_schema_history WHERE success = 0")).isEqualTo(0);
    }

    @Test
    void rawSqlInsertAndUpdateAreAuditedWithOldValueNewValueAndActor() throws SQLException {
        try (Connection connection = connect(A);
                Statement sql = connection.createStatement()) {
            sql.execute("EXEC sp_set_session_context N'sis_actor_user_id', 77");
            sql.execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) "
                    + "VALUES (" + schoolOne + ", N'AUD-1', N'Ada', N'Lovelace', N'09')");
            long id = studentId(A, "AUD-1");

            assertThat(changes(A, id, "INSERT")).contains(
                    "INSERT first_name null -> Ada by 77",
                    "INSERT last_name null -> Lovelace by 77",
                    "INSERT sis_id null -> AUD-1 by 77",
                    "INSERT school_id null -> " + schoolOne + " by 77",
                    "INSERT grade_level null -> 09 by 77",
                    "INSERT status null -> active by 77");
            // Columns left NULL on insert have nothing to record.
            assertThat(changes(A, id, "INSERT")).noneMatch(line -> line.contains(" uic "));

            sql.execute("UPDATE dbo.students SET last_name = N'King', grade_level = N'10' WHERE id = " + id);

            assertThat(changes(A, id, "UPDATE")).containsExactlyInAnyOrder(
                    "UPDATE last_name Lovelace -> King by 77",
                    "UPDATE grade_level 09 -> 10 by 77");
        }
    }

    @Test
    void auditRowHasNoActorWhenTheSessionNamesNone() throws SQLException {
        execute(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) "
                + "VALUES (" + schoolOne + ", N'AUD-NOACTOR', N'Grace', N'Hopper')");
        long id = studentId(A, "AUD-NOACTOR");

        assertThat(changes(A, id, "INSERT")).contains("INSERT first_name null -> Grace by null");
    }

    @Test
    void auditTreatsAnUnreadableActorAsUnknownRatherThanFailingTheEdit() throws SQLException {
        try (Connection connection = connect(A);
                Statement sql = connection.createStatement()) {
            sql.execute("EXEC sp_set_session_context N'sis_actor_user_id', N'not-a-number'");
            sql.execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) "
                    + "VALUES (" + schoolOne + ", N'AUD-BADACTOR', N'Alan', N'Turing')");
        }

        assertThat(changes(A, studentId(A, "AUD-BADACTOR"), "INSERT"))
                .contains("INSERT first_name null -> Alan by null");
    }

    @Test
    void oneStatementChangingManyRowsWritesAuditRowsForEveryRow() throws SQLException {
        try (Connection connection = connect(A);
                Statement sql = connection.createStatement()) {
            sql.execute("EXEC sp_set_session_context N'sis_actor_user_id', 5");
            sql.execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) VALUES "
                    + "(" + schoolOne + ", N'BULK-1', N'One', N'Bulk', N'03'), "
                    + "(" + schoolOne + ", N'BULK-2', N'Two', N'Bulk', N'04'), "
                    + "(" + schoolOne + ", N'BULK-3', N'Three', N'Bulk', N'05')");
            long one = studentId(A, "BULK-1");
            long two = studentId(A, "BULK-2");
            long three = studentId(A, "BULK-3");
            assertThat(changes(A, one, "INSERT")).contains("INSERT first_name null -> One by 5");
            assertThat(changes(A, three, "INSERT")).contains("INSERT first_name null -> Three by 5");

            // Each row keeps its own old value; BULK-3 already has the new status so it records nothing.
            sql.execute("UPDATE dbo.students SET status = N'withdrawn' WHERE id = " + three);
            sql.execute("UPDATE dbo.students SET status = N'withdrawn', grade_level = N'06' "
                    + "WHERE sis_id LIKE N'BULK-%'");
            assertThat(changes(A, one, "UPDATE")).containsExactlyInAnyOrder(
                    "UPDATE status active -> withdrawn by 5", "UPDATE grade_level 03 -> 06 by 5");
            assertThat(changes(A, two, "UPDATE")).containsExactlyInAnyOrder(
                    "UPDATE status active -> withdrawn by 5", "UPDATE grade_level 04 -> 06 by 5");
            assertThat(changes(A, three, "UPDATE")).containsExactlyInAnyOrder(
                    "UPDATE status active -> withdrawn by 5", "UPDATE grade_level 05 -> 06 by 5");

            sql.execute("DELETE FROM dbo.students WHERE sis_id LIKE N'BULK-%'");
            assertThat(changes(A, one, "DELETE")).contains(
                    "DELETE first_name One -> null by 5", "DELETE sis_id BULK-1 -> null by 5");
            assertThat(changes(A, two, "DELETE")).contains("DELETE first_name Two -> null by 5");
            assertThat(changes(A, three, "DELETE")).contains(
                    "DELETE first_name Three -> null by 5", "DELETE grade_level 06 -> null by 5");
        }
    }

    @Test
    void auditRecordsACaseOrAccentOnlyNameChangeEvenThoughNameSearchIgnoresBoth() throws SQLException {
        execute(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) "
                + "VALUES (" + schoolOne + ", N'NAME-1', N'Jose', N'smith')");
        long id = studentId(A, "NAME-1");

        execute(A, "UPDATE dbo.students SET first_name = N'José', last_name = N'Smith' WHERE id = " + id);

        assertThat(changes(A, id, "UPDATE")).containsExactlyInAnyOrder(
                "UPDATE first_name Jose -> José by null", "UPDATE last_name smith -> Smith by null");
        // Searching by name ignores case and accents.
        assertThat(scalar(A, "SELECT COUNT(*) FROM dbo.students WHERE first_name = N'JOSE' AND last_name = N'SMITH' "
                + "AND sis_id = N'NAME-1'")).isEqualTo(1);
    }

    @Test
    void updateThatChangesNothingWritesNoAuditRows() throws SQLException {
        execute(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) "
                + "VALUES (" + schoolOne + ", N'NOOP-1', N'Same', N'Same')");
        long id = studentId(A, "NOOP-1");

        execute(A, "UPDATE dbo.students SET first_name = first_name WHERE id = " + id);
        execute(A, "UPDATE dbo.students SET first_name = N'Other' WHERE 1 = 0");

        assertThat(changes(A, id, "UPDATE")).isEmpty();
    }

    @Test
    void deletingAStudentWithAnEnrollmentIsRefusedAndLeavesNoAuditTrail() throws SQLException {
        execute(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) "
                + "VALUES (" + schoolOne + ", N'ENR-1', N'Kept', N'Student')");
        long id = studentId(A, "ENR-1");
        execute(A, "INSERT INTO dbo.enrollments (student_id, school_id, start_date) "
                + "VALUES (" + id + ", " + schoolOne + ", '2026-09-01')");

        assertThat(errorCode(A, "DELETE FROM dbo.students WHERE id = " + id)).isEqualTo(FK_VIOLATION);
        assertThat(scalar(A, "SELECT COUNT(*) FROM dbo.students WHERE id = " + id)).isEqualTo(1);
        assertThat(scalar(A, "SELECT COUNT(*) FROM dbo.enrollments WHERE student_id = " + id)).isEqualTo(1);
        assertThat(changes(A, id, "DELETE")).isEmpty();
        assertThat(scalar(A, "SELECT delete_referential_action_desc FROM sys.foreign_keys "
                + "WHERE parent_object_id = OBJECT_ID('dbo.enrollments') "
                + "AND referenced_object_id = OBJECT_ID('dbo.students')")).isEqualTo("NO_ACTION");
    }

    @Test
    void manyStudentsMayLackAUicButTwoCannotShareOne() throws SQLException {
        execute(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, uic) "
                + "VALUES (" + schoolOne + ", N'UIC-1', N'No', N'Uic', NULL)");
        execute(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, uic) "
                + "VALUES (" + schoolOne + ", N'UIC-2', N'Also', N'None', NULL)");
        execute(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, uic) "
                + "VALUES (" + schoolOne + ", N'UIC-3', N'Has', N'Uic', N'1234567890')");

        assertThat(errorCode(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, uic) "
                + "VALUES (" + schoolOne + ", N'UIC-4', N'Same', N'Uic', N'1234567890')"))
                .isEqualTo(UNIQUE_INDEX_VIOLATION);
        assertThat(scalar(A, "SELECT COUNT(*) FROM dbo.students WHERE sis_id IN (N'UIC-1', N'UIC-2') "
                + "AND uic IS NULL")).isEqualTo(2);
    }

    @Test
    void sisQuerySeesOnlyStudentsInTheSessionUsersSchoolsAndNothingElse() throws SQLException {
        execute(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) VALUES "
                + "(" + schoolOne + ", N'SCOPE-IN', N'In', N'Scope'), "
                + "(" + schoolTwo + ", N'SCOPE-OUT', N'Out', N'OfScope')");

        try (Connection connection = connect(A);
                Statement sql = connection.createStatement()) {
            sql.execute("EXEC sp_set_session_context N'sis_user_id', " + scopedUser + ", @read_only = 1");
            sql.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");

            assertThat(strings(sql, "SELECT sis_id FROM reporting.students_v WHERE sis_id LIKE N'SCOPE-%'"))
                    .containsExactly("SCOPE-IN");
            assertThat(strings(sql, "SELECT DISTINCT school_name FROM reporting.students_v"))
                    .containsExactly("School One");

            assertThat(errorCode(sql, "SELECT * FROM dbo.students")).isEqualTo(PERMISSION_DENIED);
            assertThat(errorCode(sql, "SELECT * FROM dbo.user_school_scopes")).isEqualTo(PERMISSION_DENIED);
            assertThat(errorCode(sql, "SELECT * FROM dbo.record_changes")).isEqualTo(PERMISSION_DENIED);
            assertThat(errorCode(sql, "UPDATE dbo.students SET status = N'x'")).isEqualTo(PERMISSION_DENIED);
            assertThat(errorCode(sql, "DELETE FROM dbo.students")).isEqualTo(PERMISSION_DENIED);
            assertThat(errorCode(sql, "UPDATE reporting.students_v SET status = N'x'"))
                    .isEqualTo(PERMISSION_DENIED);
            assertThat(errorCode(sql, "INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES ("
                    + scopedUser + ", " + schoolTwo + ")")).isEqualTo(PERMISSION_DENIED);
            assertThat(errorCode(sql, "SELECT * FROM " + B + ".reporting.students_v"))
                    .isIn(CROSS_DATABASE_DENIED, PERMISSION_DENIED);
            assertThat(errorCode(sql, "SELECT * FROM " + B + ".dbo.students"))
                    .isIn(CROSS_DATABASE_DENIED, PERMISSION_DENIED);
        }
    }

    @Test
    void sisQuerySeesNoStudentsWhenTheSessionNamesNoUserOrAnUnscopedOne() throws SQLException {
        execute(A, "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) "
                + "VALUES (" + schoolOne + ", N'NOUSER-1', N'Hidden', N'Student')");

        try (Connection connection = connect(A);
                Statement sql = connection.createStatement()) {
            sql.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
            assertThat(strings(sql, "SELECT sis_id FROM reporting.students_v")).isEmpty();
        }
        try (Connection connection = connect(A);
                Statement sql = connection.createStatement()) {
            sql.execute("EXEC sp_set_session_context N'sis_user_id', 999999, @read_only = 1");
            sql.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
            assertThat(strings(sql, "SELECT sis_id FROM reporting.students_v")).isEmpty();
        }
    }

    @Test
    void aDistrictMigratedByAnOrdinaryDatabaseOwnerLoginStillChainsViewsAndDeniesTables() throws SQLException {
        String database = "district_owner_login";
        String login = "hydrogen_migrator";
        String password = "Migr8tor-Test-Pass";
        createDatabase(database);
        execute("master", "CREATE LOGIN " + login + " WITH PASSWORD = '" + password + "', CHECK_POLICY = OFF");
        execute(database, "CREATE USER " + login + " FOR LOGIN " + login);
        execute(database, "ALTER ROLE db_owner ADD MEMBER " + login);
        TenantDescriptor tenant = new TenantDescriptor(
                "district-owner-login", "Owner Login", Set.of("owner-login.test"), jdbcUrl(database), null,
                login, password, null, null, TenantDescriptor.STATUS_ACTIVE);

        // Not sa: a login that is only db_owner of this one database, as a district's migration login is.
        MIGRATOR.migrateAllDistricts(List.of(tenant), 1);

        assertThat(scalar(database, "SELECT CAST(is_read_committed_snapshot_on AS INT) FROM sys.databases "
                + "WHERE database_id = DB_ID()")).isEqualTo(1);
        try (Connection connection = DriverManager.getConnection(jdbcUrl(database), login, password);
                Statement sql = connection.createStatement()) {
            assertThat(strings(sql, "SELECT USER_NAME()")).containsExactly(login);
            sql.execute("INSERT INTO dbo.districts (slug, name) VALUES (N'owner-login', N'Owner Login')");
            sql.execute("INSERT INTO dbo.schools (district_id, name) SELECT id, N'Mine' FROM dbo.districts");
            sql.execute("INSERT INTO dbo.schools (district_id, name) SELECT id, N'Theirs' FROM dbo.districts");
            sql.execute("INSERT INTO dbo.users (email, display_name) VALUES (N't@owner.test', N'Teacher')");
            sql.execute("INSERT INTO dbo.user_school_scopes (user_id, school_id) "
                    + "SELECT u.id, s.id FROM dbo.users u CROSS JOIN dbo.schools s WHERE s.name = N'Mine'");
            sql.execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) "
                    + "SELECT id, CONCAT(N'OWN-', name), N'A', N'Student' FROM dbo.schools");
            assertThat(strings(sql, "SELECT COUNT(*) FROM dbo.record_changes WHERE operation = 'INSERT' "
                    + "AND column_name = N'sis_id'")).containsExactly("2");

            sql.execute("DECLARE @uid BIGINT = (SELECT id FROM dbo.users); "
                    + "EXEC sp_set_session_context N'sis_user_id', @uid, @read_only = 1");
            sql.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");

            assertThat(strings(sql, "SELECT sis_id FROM reporting.students_v")).containsExactly("OWN-Mine");
            assertThat(errorCode(sql, "SELECT * FROM dbo.students")).isEqualTo(PERMISSION_DENIED);
        }
    }

    @Test
    void sisQueryHasNoServerLoginSoItCannotBeUsedToSignIn() throws SQLException {
        assertThat(scalar(A, "SELECT authentication_type_desc FROM sys.database_principals "
                + "WHERE name = 'sis_query'")).isEqualTo("NONE");
        assertThat(scalar(A, "SELECT CAST(is_trustworthy_on AS INT) FROM sys.databases "
                + "WHERE database_id = DB_ID()")).isEqualTo(0);
        // The four denies on dbo are what keep a later, mistaken GRANT on a table from opening it.
        assertThat(strings(A, "SELECT permission_name FROM sys.database_permissions "
                + "WHERE grantee_principal_id = USER_ID('sis_query') AND state_desc = 'DENY' "
                + "AND class_desc = 'SCHEMA' AND major_id = SCHEMA_ID('dbo') ORDER BY permission_name"))
                .containsExactly("DELETE", "INSERT", "SELECT", "UPDATE");
    }

    @Test
    void accessLogEntriesAcceptsTheRowTheAccessLogInterceptorWrites() throws SQLException {
        execute(A, "INSERT INTO dbo.access_log_entries (user_id, district_slug, action, path, http_status) "
                + "VALUES (" + scopedUser + ", N'district-a', N'students.show', N'/students/1', 200)");
        // A request that never signed in is still logged.
        execute(A, "INSERT INTO dbo.access_log_entries (user_id, district_slug, action, path, http_status) "
                + "VALUES (NULL, N'district-a', N'students.show', N'/students/1', 401)");

        assertThat(strings(A, "SELECT name FROM sys.columns WHERE object_id = OBJECT_ID('dbo.access_log_entries') "
                + "ORDER BY column_id"))
                .containsExactly("id", "user_id", "district_slug", "action", "path", "http_status", "created_at");
        assertThat(scalar(A, "SELECT COUNT(*) FROM dbo.access_log_entries WHERE created_at IS NOT NULL "
                + "AND path = N'/students/1'")).isEqualTo(2);
    }

    @Test
    void migratesThroughAPoolEvenThoughTurningOnRowVersioningDropsItsIdleConnections() throws SQLException {
        createDatabase("district_pooled");
        try (HikariDataSource pool = new HikariDataSource()) {
            pool.setJdbcUrl(jdbcUrl("district_pooled"));
            pool.setUsername(SQL_SERVER.getUsername());
            pool.setPassword(SQL_SERVER.getPassword());
            pool.setMaximumPoolSize(4);
            pool.setMinimumIdle(4);
            // Fill the pool, so idle connections are open in the database when RCSI is switched on.
            List<Connection> held = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                held.add(pool.getConnection());
            }
            for (Connection connection : held) {
                connection.close();
            }

            MIGRATOR.migrateDistrict(district("district-pooled", "district_pooled"), pool);

            try (Connection connection = pool.getConnection();
                    Statement sql = connection.createStatement();
                    ResultSet rows = sql.executeQuery("SELECT COUNT(*) FROM dbo.students")) {
                assertThat(rows.next()).isTrue();
            }
        }
        assertThat(scalar("district_pooled", "SELECT CAST(is_read_committed_snapshot_on AS INT) "
                + "FROM sys.databases WHERE database_id = DB_ID()")).isEqualTo(1);
    }

    @Test
    void districtMigrationsRefuseToRunOnADatabaseWithoutRowVersioning() throws SQLException {
        createDatabase("district_no_rcsi");

        // Flyway run directly, skipping the step HydrogenMigrator does first.
        assertThatThrownBy(() -> Flyway.configure()
                        .dataSource(dataSource("district_no_rcsi"))
                        .locations(HydrogenMigrator.DISTRICT_LOCATION)
                        .load()
                        .migrate())
                .hasMessageContaining("READ_COMMITTED_SNAPSHOT is off");

        assertThat(scalar("district_no_rcsi", "SELECT SCHEMA_ID('reporting')")).isNull();
        assertThat(scalar("district_no_rcsi", "SELECT OBJECT_ID('dbo.students')")).isNull();
    }

    @Test
    void migrateAllDistrictsStopsAtTheFirstFailureAndNamesTheDistrict() throws SQLException {
        createDatabase("halt_first");
        createDatabase("halt_last");
        List<TenantDescriptor> tenants = List.of(
                district("halt-first", "halt_first"),
                district("halt-broken", "halt_database_that_does_not_exist"),
                district("halt-last", "halt_last"));

        assertThatThrownBy(() -> MIGRATOR.migrateAllDistricts(tenants, 1))
                .isInstanceOf(HydrogenMigrator.DistrictMigrationException.class)
                .hasMessageContaining("halt-broken")
                .satisfies(failure -> assertThat(
                        ((HydrogenMigrator.DistrictMigrationException) failure).districtSlug())
                        .isEqualTo("halt-broken"));

        assertThat(scalar("halt_first", "SELECT OBJECT_ID('dbo.students')")).isNotNull();
        assertThat(scalar("halt_last", "SELECT OBJECT_ID('dbo.flyway_schema_history')")).isNull();
        assertThat(scalar("halt_last", "SELECT OBJECT_ID('dbo.students')")).isNull();
    }

    @Test
    void migrateAllDistrictsRejectsANonPositiveConcurrencyAndAcceptsNoDistricts() {
        assertThatThrownBy(() -> MIGRATOR.migrateAllDistricts(List.of(district("district-a", A)), 0))
                .isInstanceOf(IllegalArgumentException.class);

        MIGRATOR.migrateAllDistricts(List.of(), 4);
    }

    @Test
    void controlMigrationsCreateTheDistrictRegistry() throws SQLException {
        createDatabase("migrator_control");

        MIGRATOR.migrateControl(dataSource("migrator_control"));

        assertThat(scalar("migrator_control", "SELECT OBJECT_ID('dbo.district_hostnames')")).isNotNull();
        // The control database holds no student data, so it gets none of the district tables.
        assertThat(scalar("migrator_control", "SELECT OBJECT_ID('dbo.students')")).isNull();
    }

    @Test
    void opsMigrationsKeepTheirOwnHistorySoTheyCanShareADistrictDatabase() throws SQLException {
        createDatabase("district_single");
        TenantDescriptor single = district("district-single", "district_single");

        // Single mode: the ops tables live in the district's own database, in either order.
        MIGRATOR.migrateDistrict(single, dataSource("district_single"));
        MIGRATOR.migrateOps(dataSource("district_single"));
        MIGRATOR.migrateDistrict(single, dataSource("district_single"));

        assertThat(scalar("district_single", "SELECT OBJECT_ID('dbo.flyway_ops_schema_history')")).isNotNull();
        assertThat(scalar("district_single", "SELECT COUNT(*) FROM dbo.flyway_schema_history "
                + "WHERE version IN ('001', '002', '003') AND success = 1")).isEqualTo(3);

        createDatabase("district_single_ops_first");
        MIGRATOR.migrateOps(dataSource("district_single_ops_first"));
        MIGRATOR.migrateDistrict(
                district("district-single-ops-first", "district_single_ops_first"),
                dataSource("district_single_ops_first"));
        assertThat(scalar("district_single_ops_first", "SELECT OBJECT_ID('reporting.students_v')")).isNotNull();
    }

    // ---- helpers ----

    /** The audit rows for one student and one operation, as "OP column old -> new by actor". */
    private static List<String> changes(String database, long studentId, String operation) throws SQLException {
        return strings(database, "SELECT CONCAT(operation, ' ', column_name, ' ', ISNULL(old_value, 'null'), ' -> ', "
                + "ISNULL(new_value, 'null'), ' by ', ISNULL(CAST(actor_user_id AS NVARCHAR(20)), 'null')) "
                + "FROM dbo.record_changes WHERE table_name = N'students' AND record_id = " + studentId
                + " AND operation = '" + operation + "' AND changed_at IS NOT NULL ORDER BY id");
    }

    private static long studentId(String database, String sisId) throws SQLException {
        return ((Number) scalar(database, "SELECT id FROM dbo.students WHERE sis_id = N'" + sisId + "'")).longValue();
    }

    private static int errorCode(Statement statement, String sql) {
        try {
            statement.execute(sql);
        } catch (SQLException refused) {
            return refused.getErrorCode();
        }
        throw new AssertionError("Expected SQL Server to refuse: " + sql);
    }

    private static int errorCode(String database, String sql) throws SQLException {
        try (Connection connection = connect(database);
                Statement statement = connection.createStatement()) {
            return errorCode(statement, sql);
        }
    }

    private static List<String> strings(Statement statement, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    private static List<String> strings(String database, String sql) throws SQLException {
        try (Connection connection = connect(database);
                Statement statement = connection.createStatement()) {
            return strings(statement, sql);
        }
    }

    private static Object scalar(String database, String sql) throws SQLException {
        try (Connection connection = connect(database);
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).as("a row from: " + sql).isTrue();
            return rows.getObject(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection connection = connect(database);
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long insertReturningId(String database, String insert) throws SQLException {
        try (Connection connection = connect(database);
                PreparedStatement statement = connection.prepareStatement(insert, Statement.RETURN_GENERATED_KEYS)) {
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static void createDatabase(String database) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                        SQL_SERVER.getJdbcUrl(), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
    }

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static DriverManagerDataSource dataSource(String database) {
        return new DriverManagerDataSource(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district(String slug, String database) {
        return new TenantDescriptor(
                slug, "District " + slug, Set.of(slug + ".test"), jdbcUrl(database), null,
                SQL_SERVER.getUsername(), SQL_SERVER.getPassword(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }
}
