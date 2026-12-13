package org.hydrogen.db.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Black-box leak suite for {@link SisQueryRunner}, against a real SQL Server 2022 container holding two
 * district databases. Both districts have a user 42, a user 43, a school 1 and a school 2, so an id that
 * leaks from one district or one call into another shows up as the wrong students.
 *
 * <pre>
 * district_a: user 42 -> school 1 (A-N-1, A-N-2)   user 43 -> school 2 (A-S-1)
 * district_b: user 42 -> school 1 (B-N-1)          user 43 -> schools 1 and 2 (B-N-1, B-S-1)
 * </pre>
 */
@Testcontainers
class SisQueryIsolationTest {

    private static final String A = "district_a";
    private static final String B = "district_b";

    /** SQL Server error numbers. */
    private static final int PERMISSION_DENIED = 229;
    private static final int CROSS_DATABASE_DENIED = 916;
    private static final int SESSION_CONTEXT_KEY_IS_READ_ONLY = 15664;
    private static final int CANNOT_IMPERSONATE = 15517;
    private static final int CANNOT_IMPERSONATE_LOGIN = 15406;
    private static final int CANNOT_REVERT = 15196;
    private static final int SYNTAX_ERROR_NEAR_KEYWORD = 156;

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String ALL_STUDENTS = "SELECT sis_id FROM reporting.students_v ORDER BY sis_id";

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    @BeforeAll
    static void migrateAndSeedBothDistricts() throws SQLException {
        createDatabase(A);
        createDatabase(B);
        new HydrogenMigrator().migrateAllDistricts(List.of(district(A), district(B)), 2);

        seedSchoolsAndUsers(A, "A");
        seedSchoolsAndUsers(B, "B");
        try (Connection connection = connect(A);
                Statement sql = connection.createStatement()) {
            sql.execute("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (42, 1), (43, 2)");
            sql.execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, uic) VALUES "
                    + "(1, N'A-N-1', N'Ada', N'North', N'1111111111'), "
                    + "(1, N'A-N-2', N'Alan', N'North', NULL), "
                    + "(2, N'A-S-1', N'Anna', N'South', NULL)");
        }
        try (Connection connection = connect(B);
                Statement sql = connection.createStatement()) {
            sql.execute("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (42, 1), (43, 1), (43, 2)");
            sql.execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) VALUES "
                    + "(1, N'B-N-1', N'Bea', N'North'), "
                    + "(2, N'B-S-1', N'Bob', N'South')");
        }
    }

    // ---- scope ----

    @Test
    void userASeesOnlySchoolAStudents() {
        SisQueryResult result = RUNNER.queryAsUser(
                district(A), 42, "SELECT sis_id, school_name FROM reporting.students_v ORDER BY sis_id", TIMEOUT);

        assertThat(column(result, "sis_id")).containsExactly("A-N-1", "A-N-2");
        assertThat(column(result, "school_name")).containsOnly("A North");
    }

    @Test
    void userBSeesOnlySchoolBStudents() {
        SisQueryResult result = RUNNER.queryAsUser(
                district(B), 42, "SELECT sis_id, school_name FROM reporting.students_v ORDER BY sis_id", TIMEOUT);

        assertThat(column(result, "sis_id")).containsExactly("B-N-1");
        assertThat(column(result, "school_name")).containsOnly("B North");
    }

    @Test
    void backToBackQueriesForDifferentUsersAndDistrictsNeverBleedScope() {
        for (int round = 0; round < 3; round++) {
            assertThat(sisIds(A, 42)).as("A/42 round " + round).containsExactly("A-N-1", "A-N-2");
            assertThat(sisIds(B, 42)).as("B/42 round " + round).containsExactly("B-N-1");
            assertThat(sisIds(A, 43)).as("A/43 round " + round).containsExactly("A-S-1");
            assertThat(sisIds(B, 43)).as("B/43 round " + round).containsExactly("B-N-1", "B-S-1");
            // A user who exists nowhere, straight after users who see rows.
            assertThat(sisIds(A, 999_999)).as("A/unknown round " + round).isEmpty();
            assertThat(sisIds(A, 42)).as("A/42 again round " + round).containsExactly("A-N-1", "A-N-2");
        }
    }

    @Test
    void queryRunsAsSisQueryWithTheGivenUserIdInTheSessionContext() {
        SisQueryResult result = RUNNER.queryAsUser(district(A), 43,
                "SELECT USER_NAME() AS who, CAST(SESSION_CONTEXT(N'sis_user_id') AS BIGINT) AS user_id, "
                        + "DB_NAME() AS db",
                TIMEOUT);

        assertThat(result.rows()).containsExactly(Map.of("who", "sis_query", "user_id", 43L, "db", A));
    }

    // ---- what sis_query is refused ----

    @Test
    void sisQueryDeniedOnBaseDboTable() {
        assertThat(errorCode(A, "SELECT * FROM dbo.students")).isEqualTo(PERMISSION_DENIED);
        assertThat(errorCode(A, "SELECT * FROM dbo.user_school_scopes")).isEqualTo(PERMISSION_DENIED);
        assertThat(errorCode(A, "SELECT * FROM dbo.record_changes")).isEqualTo(PERMISSION_DENIED);
        assertThat(errorCode(A, "SELECT * FROM dbo.access_log_entries")).isEqualTo(PERMISSION_DENIED);
    }

    @Test
    void sisQueryCannotWriteThroughTheViewOrTheTables() throws SQLException {
        assertThat(errorCode(A, "UPDATE reporting.students_v SET status = N'x'; SELECT 1 AS n"))
                .isEqualTo(PERMISSION_DENIED);
        assertThat(errorCode(A, "DELETE FROM dbo.students; SELECT 1 AS n")).isEqualTo(PERMISSION_DENIED);
        assertThat(errorCode(A, "INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (42, 2); "
                + "SELECT 1 AS n")).isEqualTo(PERMISSION_DENIED);

        assertThat(scalar(A, "SELECT COUNT(*) FROM dbo.students WHERE status = N'active'")).isEqualTo(3);
        assertThat(scalar(A, "SELECT COUNT(*) FROM dbo.user_school_scopes WHERE user_id = 42")).isEqualTo(1);
    }

    @Test
    void sisQueryInDistrictADeniedOnDistrictBViews() {
        assertThat(errorCode(A, "SELECT * FROM " + B + ".reporting.students_v"))
                .isIn(CROSS_DATABASE_DENIED, PERMISSION_DENIED);
        assertThat(errorCode(A, "SELECT * FROM " + B + ".dbo.students"))
                .isIn(CROSS_DATABASE_DENIED, PERMISSION_DENIED);
        assertThat(errorCode(B, "SELECT * FROM " + A + ".reporting.students_v"))
                .isIn(CROSS_DATABASE_DENIED, PERMISSION_DENIED);
        // Switching database first does not help either.
        assertThat(errorCode(A, "USE " + B + "; SELECT * FROM reporting.students_v"))
                .isIn(CROSS_DATABASE_DENIED, PERMISSION_DENIED);
    }

    @Test
    void sessionContextReadOnlyCannotBeOverwritten() {
        assertThat(errorCode(A, "EXEC sp_set_session_context N'sis_user_id', 999; SELECT 1 AS n"))
                .isEqualTo(SESSION_CONTEXT_KEY_IS_READ_ONLY);
        assertThat(errorCode(A, "EXEC sys.sp_set_session_context @key = N'sis_user_id', @value = 43, "
                + "@read_only = 0; " + ALL_STUDENTS)).isEqualTo(SESSION_CONTEXT_KEY_IS_READ_ONLY);
    }

    @Test
    void anOverwriteAttemptWhoseErrorIsSwallowedStillLeavesTheOriginalUsersScope() {
        SisQueryResult result = RUNNER.queryAsUser(district(A), 42,
                "BEGIN TRY EXEC sp_set_session_context N'sis_user_id', 43; END TRY BEGIN CATCH END CATCH; "
                        + "SELECT sis_id, CAST(SESSION_CONTEXT(N'sis_user_id') AS BIGINT) AS user_id "
                        + "FROM reporting.students_v ORDER BY sis_id",
                TIMEOUT);

        assertThat(column(result, "sis_id")).containsExactly("A-N-1", "A-N-2");
        assertThat(column(result, "user_id")).containsOnly(42L);
    }

    @Test
    void impersonationCannotBeRevertedOrSwappedForAnotherUser() {
        SisQueryResult afterRevert = RUNNER.queryAsUser(district(A), 42,
                "BEGIN TRY REVERT; END TRY BEGIN CATCH END CATCH; SELECT USER_NAME() AS who", TIMEOUT);
        assertThat(column(afterRevert, "who")).containsExactly("sis_query");

        assertThat(errorCode(A, "REVERT; SELECT * FROM dbo.students")).isEqualTo(CANNOT_REVERT);
        assertThat(errorCode(A, "EXECUTE AS USER = 'dbo'; SELECT * FROM dbo.students"))
                .isEqualTo(CANNOT_IMPERSONATE);
        assertThat(errorCode(A, "EXECUTE AS LOGIN = 'sa'; SELECT * FROM dbo.students"))
                .isEqualTo(CANNOT_IMPERSONATE_LOGIN);
    }

    // ---- the connection ----

    @Test
    void eachQueryGetsItsOwnSessionAndThatSessionIsGoneAfterwards() throws Exception {
        String app = "sisq-discard-ok";
        TenantDescriptor tenant = district(A, app);

        SisQueryResult first = RUNNER.queryAsUser(tenant, 42, "SELECT APP_NAME() AS app", TIMEOUT);
        assertThat(column(first, "app")).containsExactly(app);
        assertThat(sessionsNamed(app)).isZero();

        RUNNER.queryAsUser(tenant, 42, ALL_STUDENTS, TIMEOUT);
        RUNNER.queryAsUser(tenant, 43, ALL_STUDENTS, TIMEOUT);
        assertThat(sessionsNamed(app)).isZero();
    }

    @Test
    void theSessionIsGoneAfterARefusedQueryToo() throws Exception {
        String app = "sisq-discard-refused";

        assertThatThrownBy(() -> RUNNER.queryAsUser(district(A, app), 42, "SELECT * FROM dbo.students", TIMEOUT))
                .isInstanceOf(SisQueryException.class);

        assertThat(sessionsNamed(app)).isZero();
    }

    @Test
    void aQueryThatOutlivesItsTimeoutIsCancelledAndItsSessionDiscarded() throws Exception {
        String app = "sisq-discard-timeout";
        long started = System.nanoTime();

        assertThatThrownBy(() -> RUNNER.queryAsUser(
                        district(A, app), 42, "WAITFOR DELAY '00:00:20'; " + ALL_STUDENTS, Duration.ofMillis(900)))
                .isInstanceOf(SisQueryException.class)
                .hasMessageContaining(A.replace('_', '-'));

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
        assertThat(sessionsNamed(app)).isZero();
    }

    // ---- the result ----

    @Test
    void resultKeepsColumnOrderNullsAndElapsedTime() {
        SisQueryResult result = RUNNER.queryAsUser(district(A), 42,
                "SELECT sis_id, uic, school_id FROM reporting.students_v ORDER BY sis_id;  ", TIMEOUT);

        assertThat(result.columns()).containsExactly("sis_id", "uic", "school_id");
        assertThat(result.rows()).hasSize(2);
        assertThat(result.rows().get(0)).containsEntry("sis_id", "A-N-1").containsEntry("uic", "1111111111");
        assertThat(result.rows().get(1)).containsEntry("sis_id", "A-N-2").containsEntry("uic", null);
        assertThat(result.rows().get(1).keySet()).containsExactly("sis_id", "uic", "school_id");
        assertThat(result.elapsedMs()).isNotNegative();
        assertThatThrownBy(() -> result.rows().get(0).put("sis_id", "x"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> result.rows().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void unnamedAndRepeatedColumnsGetDistinctNames() {
        SisQueryResult result = RUNNER.queryAsUser(district(A), 42,
                "SELECT COUNT(*), MIN(sis_id) AS sis_id, MAX(sis_id) AS sis_id FROM reporting.students_v", TIMEOUT);

        assertThat(result.columns()).containsExactly("column_1", "sis_id", "sis_id_2");
        assertThat(result.rows()).containsExactly(Map.of("column_1", 2, "sis_id", "A-N-1", "sis_id_2", "A-N-2"));
    }

    @Test
    void aQueryThatAlreadyCarriesTheMaxdopHintOrATrailingCommentStillRuns() {
        assertThat(column(RUNNER.queryAsUser(district(A), 42,
                "SELECT sis_id FROM reporting.students_v ORDER BY sis_id OPTION (MAXDOP 1);", TIMEOUT), "sis_id"))
                .containsExactly("A-N-1", "A-N-2");
        assertThat(column(RUNNER.queryAsUser(district(A), 42,
                "SELECT sis_id FROM reporting.students_v ORDER BY sis_id OPTION (RECOMPILE)", TIMEOUT), "sis_id"))
                .containsExactly("A-N-1", "A-N-2");
        assertThat(column(RUNNER.queryAsUser(district(A), 42,
                "SELECT sis_id FROM reporting.students_v ORDER BY sis_id -- newest first later", TIMEOUT), "sis_id"))
                .containsExactly("A-N-1", "A-N-2");
    }

    @Test
    void theSqlThatReachesSqlServerCarriesTheMaxdopHint() throws Exception {
        String app = "sisq-hint-sent";
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<SisQueryResult> running = threads.submit(() -> RUNNER.queryAsUser(
                    district(A, app), 42, "WAITFOR DELAY '00:00:03'; " + ALL_STUDENTS + ";", TIMEOUT));

            String sent = null;
            for (int attempt = 0; attempt < 100 && sent == null; attempt++) {
                Thread.sleep(50);
                try (Connection connection = connect("master");
                        Statement sql = connection.createStatement();
                        ResultSet rows = sql.executeQuery("SELECT t.text FROM sys.dm_exec_sessions AS s "
                                + "JOIN sys.dm_exec_requests AS r ON r.session_id = s.session_id "
                                + "CROSS APPLY sys.dm_exec_sql_text(r.sql_handle) AS t "
                                + "WHERE s.program_name = N'" + app + "' AND t.text LIKE N'WAITFOR%'")) {
                    if (rows.next()) {
                        sent = rows.getString(1);
                    }
                }
            }

            assertThat(sent).isEqualTo("WAITFOR DELAY '00:00:03'; " + ALL_STUDENTS + "\nOPTION (MAXDOP 1)");
            assertThat(column(running.get(30, TimeUnit.SECONDS), "sis_id")).containsExactly("A-N-1", "A-N-2");
        }
    }

    @Test
    void anOptionClauseTheRunnerCannotAddToIsRefusedBySqlServerRatherThanRunUnhinted() {
        // The hint is appended as a second OPTION clause, which SQL Server will not parse.
        assertThat(errorCode(A, "SELECT sis_id FROM reporting.students_v "
                + "OPTION (USE HINT('DISABLE_OPTIMIZER_ROWGOAL'))")).isEqualTo(SYNTAX_ERROR_NEAR_KEYWORD);
    }

    @Test
    void aStatementThatReturnsNoRowsetIsRefused() {
        assertThatThrownBy(() -> RUNNER.queryAsUser(district(A), 42, "IF 1 = 0 SELECT 1 AS n", TIMEOUT))
                .isInstanceOf(SisQueryException.class)
                .hasMessageContaining("no result set");
    }

    @Test
    void anErrorLaterInTheBatchIsNotHiddenByAnEarlierRowset() {
        assertThat(errorCode(A, "SELECT 1 AS n; SELECT * FROM dbo.students")).isEqualTo(PERMISSION_DENIED);
    }

    @Test
    void rejectsMissingArgumentsAndNonPositiveTimeouts() {
        TenantDescriptor tenant = district(A);

        assertThatThrownBy(() -> RUNNER.queryAsUser(null, 42, ALL_STUDENTS, TIMEOUT))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> RUNNER.queryAsUser(tenant, 42, null, TIMEOUT))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> RUNNER.queryAsUser(tenant, 42, "  ;  ", TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RUNNER.queryAsUser(tenant, 42, ALL_STUDENTS, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> RUNNER.queryAsUser(tenant, 42, ALL_STUDENTS, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RUNNER.queryAsUser(tenant, 42, ALL_STUDENTS, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- the MAXDOP hint and the timeout, with no database ----

    @Test
    void appendsTheMaxdopHintOnItsOwnLineAfterDroppingTrailingSemicolonsAndWhitespace() {
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1")).isEqualTo("SELECT 1\nOPTION (MAXDOP 1)");
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1;")).isEqualTo("SELECT 1\nOPTION (MAXDOP 1)");
        assertThat(SisQueryRunner.withMaxdopOne("  SELECT 1 ; ;\n\t ")).isEqualTo("SELECT 1\nOPTION (MAXDOP 1)");
        // On its own line, so a trailing line comment cannot swallow it.
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1 -- note")).isEqualTo("SELECT 1 -- note\nOPTION (MAXDOP 1)");
    }

    @Test
    void doesNotAppendTheMaxdopHintTwice() {
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1 OPTION (MAXDOP 1)")).isEqualTo("SELECT 1 OPTION (MAXDOP 1)");
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1 option( maxdop  1 ) ;\n"))
                .isEqualTo("SELECT 1 option( maxdop  1 )");
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1 OPTION (RECOMPILE, MAXDOP 1);"))
                .isEqualTo("SELECT 1 OPTION (RECOMPILE, MAXDOP 1)");
        String once = SisQueryRunner.withMaxdopOne("SELECT 1");
        assertThat(SisQueryRunner.withMaxdopOne(once)).isEqualTo(once);
    }

    @Test
    void addsTheMaxdopHintToAnOptionClauseTheQueryAlreadyEndsWith() {
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1 OPTION (RECOMPILE)"))
                .isEqualTo("SELECT 1 OPTION (RECOMPILE, MAXDOP 1)");
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1 OPTION (HASH JOIN, RECOMPILE) ;"))
                .isEqualTo("SELECT 1 OPTION (HASH JOIN, RECOMPILE, MAXDOP 1)");
    }

    @Test
    void refusesAQueryThatAsksForADifferentDegreeOfParallelism() {
        assertThatThrownBy(() -> SisQueryRunner.withMaxdopOne("SELECT 1 OPTION (MAXDOP 8)"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MAXDOP");
        assertThatThrownBy(() -> SisQueryRunner.withMaxdopOne("SELECT 1 OPTION (RECOMPILE, MAXDOP 0);"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SisQueryRunner.withMaxdopOne("SELECT 1 OPTION (MAXDOP 12)"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aMaxdopHintInsideATrailingLineCommentDoesNotCount() {
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1 -- OPTION (MAXDOP 1)"))
                .isEqualTo("SELECT 1 -- OPTION (MAXDOP 1)\nOPTION (MAXDOP 1)");
        assertThat(SisQueryRunner.withMaxdopOne("SELECT 1 -- OPTION (MAXDOP 8)"))
                .isEqualTo("SELECT 1 -- OPTION (MAXDOP 8)\nOPTION (MAXDOP 1)");
    }

    @Test
    void roundsTheTimeoutUpToWholeSeconds() {
        assertThat(SisQueryRunner.timeoutSeconds(Duration.ofMillis(1))).isEqualTo(1);
        assertThat(SisQueryRunner.timeoutSeconds(Duration.ofMillis(900))).isEqualTo(1);
        assertThat(SisQueryRunner.timeoutSeconds(Duration.ofSeconds(30))).isEqualTo(30);
        assertThat(SisQueryRunner.timeoutSeconds(Duration.ofMillis(30_001))).isEqualTo(31);
        assertThat(SisQueryRunner.timeoutSeconds(Duration.ofDays(100_000))).isEqualTo(Integer.MAX_VALUE);
    }

    // ---- the language-agnostic script ----

    @Test
    void conformanceScriptPassesEveryCheckInBothDistricts() throws Exception {
        String script = Files.readString(conformanceScript());

        for (String db : List.of(A, B)) {
            List<String> outcomes = runConformanceScript(db, script);

            assertThat(outcomes).as(db).hasSizeGreaterThanOrEqualTo(15).allMatch(line -> line.startsWith("PASS "));
            assertThat(outcomes).as(db).anyMatch(line -> line.contains("cross-database"));
            // The script rolls its fixture rows back.
            assertThat(scalar(db, "SELECT COUNT(*) FROM dbo.students WHERE sis_id LIKE N'CONF-%'")).isEqualTo(0);
            assertThat(scalar(db, "SELECT COUNT(*) FROM dbo.users WHERE email LIKE N'conformance-%'")).isEqualTo(0);
        }
    }

    @Test
    void conformanceScriptPassesOnASessionWithSqlcmdsDefaultSettings() throws Exception {
        String script = Files.readString(conformanceScript());

        // sqlcmd, unlike JDBC, connects with QUOTED_IDENTIFIER off, and dbo.students has a filtered
        // index, which refuses inserts from a session in that state.
        try (Connection connection = connect(A);
                Statement sql = connection.createStatement()) {
            sql.execute("SET QUOTED_IDENTIFIER OFF");
            List<String> outcomes = drain(sql, script);

            assertThat(outcomes).hasSizeGreaterThanOrEqualTo(15).allMatch(line -> line.startsWith("PASS "));
        }
    }

    @Test
    void conformanceScriptFailsLoudlyOnASessionThatAlreadyNamedAUser() throws Exception {
        String script = Files.readString(conformanceScript());

        try (Connection connection = connect(A);
                Statement sql = connection.createStatement()) {
            sql.execute("EXEC sp_set_session_context N'sis_user_id', 42, @read_only = 1");
            assertThatThrownBy(() -> drain(sql, script))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("fresh connection");
        }
    }

    // ---- helpers ----

    private static List<Object> sisIds(String database, long userId) {
        return column(RUNNER.queryAsUser(district(database), userId, ALL_STUDENTS, TIMEOUT), "sis_id");
    }

    private static List<Object> column(SisQueryResult result, String name) {
        assertThat(result.columns()).contains(name);
        List<Object> values = new ArrayList<>();
        for (Map<String, Object> row : result.rows()) {
            values.add(row.get(name));
        }
        return values;
    }

    /** The SQL Server error number {@code sql} is refused with when user 42 runs it through the runner. */
    private static int errorCode(String database, String sql) {
        SisQueryException refused = catchThrowableOfType(
                SisQueryException.class, () -> RUNNER.queryAsUser(district(database), 42, sql, TIMEOUT));
        assertThat(refused).as("SQL Server should refuse: " + sql).isNotNull();
        assertThat(refused.getCause()).isInstanceOf(SQLException.class);
        return refused.sqlErrorCode();
    }

    /** Sessions still open under an application name; polls briefly because a close is not instant. */
    private static int sessionsNamed(String applicationName) throws Exception {
        int open = -1;
        for (int attempt = 0; attempt < 50; attempt++) {
            open = ((Number) scalar("master", "SELECT COUNT(*) FROM sys.dm_exec_sessions WHERE program_name = N'"
                    + applicationName + "'")).intValue();
            if (open == 0) {
                return 0;
            }
            Thread.sleep(100);
        }
        return open;
    }

    private static Path conformanceScript() {
        String dir = System.getProperty("hydrogen.conformance.sql.dir");
        assertThat(dir).as("system property hydrogen.conformance.sql.dir, set by hydrogen-db/build.gradle.kts")
                .isNotNull();
        return Path.of(dir, "sis_query_isolation_checks.sql");
    }

    /** Runs the script on a fresh connection and returns its report rows as "OUTCOME check: detail". */
    private static List<String> runConformanceScript(String database, String script) throws SQLException, IOException {
        try (Connection connection = connect(database);
                Statement sql = connection.createStatement()) {
            return drain(sql, script);
        }
    }

    /** Reads every result of a batch, so an error raised after the first result still surfaces. */
    private static List<String> drain(Statement sql, String batch) throws SQLException {
        List<String> lines = new ArrayList<>();
        boolean isResultSet = sql.execute(batch);
        while (isResultSet || sql.getUpdateCount() != -1) {
            if (isResultSet) {
                try (ResultSet rows = sql.getResultSet()) {
                    while (rows.next()) {
                        lines.add(rows.getString("outcome") + " " + rows.getString("check_name") + ": "
                                + rows.getString("detail"));
                    }
                }
            }
            isResultSet = sql.getMoreResults();
        }
        return lines;
    }

    /** Schools 1 and 2 and users 42 and 43, with those exact ids, in one district. */
    private static void seedSchoolsAndUsers(String database, String prefix) throws SQLException {
        // IDENTITY_INSERT is per session and one table at a time, so this all runs on one connection.
        try (Connection connection = connect(database);
                Statement sql = connection.createStatement()) {
            sql.execute("INSERT INTO dbo.districts (slug, name) VALUES (N'" + database + "', N'District " + prefix + "')");
            sql.execute("SET IDENTITY_INSERT dbo.schools ON");
            sql.execute("INSERT INTO dbo.schools (id, district_id, name) "
                    + "SELECT 1, id, N'" + prefix + " North' FROM dbo.districts "
                    + "UNION ALL SELECT 2, id, N'" + prefix + " South' FROM dbo.districts");
            sql.execute("SET IDENTITY_INSERT dbo.schools OFF");
            sql.execute("SET IDENTITY_INSERT dbo.users ON");
            sql.execute("INSERT INTO dbo.users (id, email, display_name) VALUES "
                    + "(42, N'u42@" + database + ".test', N'User 42'), "
                    + "(43, N'u43@" + database + ".test', N'User 43')");
            sql.execute("SET IDENTITY_INSERT dbo.users OFF");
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

    private static void createDatabase(String database) throws SQLException {
        try (Connection connection = connect("master");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
    }

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(jdbcUrl(database), SQL_SERVER.getUsername(), SQL_SERVER.getPassword());
    }

    private static String jdbcUrl(String database) {
        return "jdbc:sqlserver://" + SQL_SERVER.getHost() + ":" + SQL_SERVER.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
    }

    private static TenantDescriptor district(String database) {
        return district(database, "sisq-test");
    }

    /** {@code applicationName} becomes the session's program_name, so the test can find its sessions. */
    private static TenantDescriptor district(String database, String applicationName) {
        String slug = database.replace('_', '-');
        return new TenantDescriptor(
                slug, "District " + database, Set.of(slug + ".test"),
                jdbcUrl(database) + ";applicationName=" + applicationName, null,
                SQL_SERVER.getUsername(), SQL_SERVER.getPassword(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }
}
