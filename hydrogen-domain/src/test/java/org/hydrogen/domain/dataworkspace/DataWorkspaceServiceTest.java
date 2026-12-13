package org.hydrogen.domain.dataworkspace;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for {@link DataWorkspaceService}, {@link SchemaCatalogService},
 * {@link SavedQueryService}, {@link DataWorkspaceAccessService}, and {@link DataWorkspaceCsvExporter}.
 */
class DataWorkspaceServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static DataSource ds;

    private static long schoolAId;
    private static long schoolBId;
    private static long schoolYearId;

    private static long schoolARegistrarId;
    private static long schoolBRegistrarId;
    private static long districtAdminId;
    private static long teacherId;
    private static long rateLimitUserId;
    private static long reportsPermUserId;
    private static long concurrentUserId;
    private static long reportsViewUserId;

    private final SchemaCatalogService catalogService = new SchemaCatalogService();
    private final SavedQueryService savedQueryService = new SavedQueryService();
    private final DataWorkspaceAccessService accessService = new DataWorkspaceAccessService();
    private final DataWorkspaceCsvExporter csvExporter = new DataWorkspaceCsvExporter();
    private final DataWorkspaceService workspaceService = new DataWorkspaceService();

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("dw_domain");
        tenant = new TenantDescriptor(
                "dw-domain",
                "Cedar Valley Schools",
                Set.of("dw-domain.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());

        execute("INSERT INTO dbo.districts (slug, name) VALUES (N'dw-domain', N'Cedar Valley Schools')");
        long districtId = queryLong("SELECT id FROM dbo.districts WHERE slug = N'dw-domain'");

        execute("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Northview High')");
        schoolAId = queryLong("SELECT id FROM dbo.schools WHERE name = N'Northview High'");
        execute("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Southridge High')");
        schoolBId = queryLong("SELECT id FROM dbo.schools WHERE name = N'Southridge High'");

        execute("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)");
        schoolYearId = queryLong("SELECT id FROM dbo.school_years WHERE is_current = 1");

        schoolARegistrarId = insertUser("reg-a@dw.test", "Registrar North");
        schoolBRegistrarId = insertUser("reg-b@dw.test", "Registrar South");
        districtAdminId = insertUser("admin@dw.test", "District Admin");
        teacherId = insertUser("teacher@dw.test", "Classroom Teacher");
        rateLimitUserId = insertUser("ratelimit@dw.test", "Rate Limit Tester");
        reportsPermUserId = insertUser("reports-perm@dw.test", "Reports Perm User");
        concurrentUserId = insertUser("concurrent@dw.test", "Concurrent Tester");
        reportsViewUserId = insertUser("reports-view@dw.test", "Reports View User");

        assignRole(schoolARegistrarId, "registrar", schoolAId);
        assignRole(schoolBRegistrarId, "registrar", schoolBId);
        assignRole(districtAdminId, "district_admin", null);
        assignRole(teacherId, "teacher", schoolAId);
        assignRole(rateLimitUserId, "registrar", schoolAId);

        // Custom permission reports.sql_workspace to prove alias gating works too.
        execute("INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) "
                + "VALUES (N'reports.sql_workspace', N'Data & reports', N'SQL Workspace', N'Alias permission', 0, N'', 999)");
        execute("INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) "
                + "VALUES (N'sql_analyst', N'SQL Analyst', 0, N'open_enrollments', N'either', N'district_admins')");
        execute("INSERT INTO dbo.role_permissions (role_id, permission_key) "
                + "SELECT id, N'reports.sql_workspace' FROM dbo.roles WHERE role_key = N'sql_analyst'");
        assignRole(reportsPermUserId, "sql_analyst", schoolAId);
        assignRole(concurrentUserId, "registrar", schoolAId);

        // reports.view is NOT a Data Workspace permission: holding it alone must grant nothing.
        execute("INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) "
                + "VALUES (N'reports.view', N'Data & reports', N'View reports', N'Undeclared alias', 0, N'', 998)");
        execute("INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) "
                + "VALUES (N'report_viewer', N'Report Viewer', 0, N'open_enrollments', N'either', N'district_admins')");
        execute("INSERT INTO dbo.role_permissions (role_id, permission_key) "
                + "SELECT id, N'reports.view' FROM dbo.roles WHERE role_key = N'report_viewer'");
        assignRole(reportsViewUserId, "report_viewer", schoolAId);

        // Seed students in School A (3 students, including one with formula-like name) and School B (2 students)
        long sA1 = insertStudent(schoolAId, "A-101", "Maya", "Quillfeather", "11");
        long sA2 = insertStudent(schoolAId, "A-102", "=CMD('calc')", "FormulaKid", "10");
        long sA3 = insertStudent(schoolAId, "A-103", "Noor", "Plainwell", "09");
        long sB1 = insertStudent(schoolBId, "B-201", "Tobias", "Marrowby", "12");
        long sB2 = insertStudent(schoolBId, "B-202", "Clara", "Birchwood", "10");

        // Primary open enrollments so V011 reporting.students_v enrollment-reach picks them up via RBAC
        insertEnrollment(sA1, schoolAId);
        insertEnrollment(sA2, schoolAId);
        insertEnrollment(sA3, schoolAId);
        insertEnrollment(sB1, schoolBId);
        insertEnrollment(sB2, schoolBId);
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void schemaCatalogIntrospectsOnlyReportingAndReportingPlansViews() {
        List<CatalogView> views = catalogService.listViews(ds);

        assertThat(views).isNotEmpty();
        assertThat(views).allSatisfy(v -> {
            assertThat(v.schemaName()).isIn("reporting", "reporting_plans");
            assertThat(v.qualifiedName()).startsWith(v.schemaName() + ".");
            assertThat(v.columns()).isNotEmpty();
            assertThat(v.sampleSql()).startsWith("SELECT TOP 25 ").contains("FROM " + v.qualifiedName());
        });
        assertThat(views).extracting(CatalogView::qualifiedName)
                .contains("reporting.students_v", "reporting_plans.active_plans_v", "reporting_plans.accommodations_v")
                .noneMatch(name -> name.startsWith("dbo.")
                        || name.startsWith("sis_internal.")
                        || name.startsWith("restricted."));
    }

    @Test
    void liveSisQueryExecutionScopesRowsStrictlyToSignedInUsersSchool() {
        String sql = "SELECT sis_id, school_name, first_name FROM reporting.students_v ORDER BY sis_id";

        QueryExecutionResult resA = workspaceService.executePreview(ds, tenant, schoolARegistrarId, sql);
        QueryExecutionResult resB = workspaceService.executePreview(ds, tenant, schoolBRegistrarId, sql);
        QueryExecutionResult resAdmin = workspaceService.executePreview(ds, tenant, districtAdminId, sql);

        assertThat(resA.ok()).isTrue();
        assertThat(resA.queryLogId()).isNotNull();
        assertThat(resA.rows()).extracting(r -> r.get("sis_id")).containsExactly("A-101", "A-102", "A-103");
        assertThat(resA.rows()).extracting(r -> r.get("school_name")).containsOnly("Northview High");
        assertThat(resA.referencedViews()).containsExactly("reporting.students_v");

        assertThat(resB.ok()).isTrue();
        assertThat(resB.rows()).extracting(r -> r.get("sis_id")).containsExactly("B-201", "B-202");
        assertThat(resB.rows()).extracting(r -> r.get("school_name")).containsOnly("Southridge High");

        assertThat(resAdmin.ok()).isTrue();
        assertThat(resAdmin.rows()).extracting(r -> r.get("sis_id"))
                .containsExactly("A-101", "A-102", "A-103", "B-201", "B-202");
    }

    @Test
    void disallowedSchemasAndDmlAreRejectedAndLoggedInQueryLogEntries() throws SQLException {
        String dboSql = "SELECT * FROM dbo.students";
        QueryExecutionResult dboResult = workspaceService.executePreview(ds, tenant, schoolARegistrarId, dboSql);

        assertThat(dboResult.ok()).isFalse();
        assertThat(dboResult.status()).isEqualTo(QueryExecutionStatus.REJECTED);
        assertThat(dboResult.errorCode()).isEqualTo("SCHEMA_NOT_ALLOWED");
        assertThat(dboResult.queryLogId()).isNotNull();

        LogRow logRow = findQueryLog(dboResult.queryLogId());
        assertThat(logRow.userId()).isEqualTo(schoolARegistrarId);
        assertThat(logRow.sqlHash()).isEqualTo(DataWorkspaceService.sha256Hex(dboSql));
        assertThat(logRow.status()).isEqualTo("rejected");
        assertThat(logRow.errorCode()).isEqualTo("SCHEMA_NOT_ALLOWED");
        assertThat(logRow.rowCount()).isNull();
        assertThat(logRow.source()).isEqualTo("workspace");

        // DML, DDL, EXEC, restricted schema, and multi-statement smuggling are all rejected before SQL Server
        for (String badSql : List.of(
                "DELETE FROM dbo.students",
                "DROP VIEW reporting.students_v",
                "EXEC sys.sp_who2",
                "SELECT * FROM restricted.plan_details_v",
                "SELECT sis_id FROM reporting.students_v; SELECT * FROM dbo.students",
                "/* nested /* comment */ SELECT sis_id FROM reporting.students_v")) {
            QueryExecutionResult rejected = workspaceService.executePreview(ds, tenant, schoolARegistrarId, badSql);
            assertThat(rejected.ok()).as(badSql).isFalse();
            assertThat(rejected.status()).as(badSql).isEqualTo(QueryExecutionStatus.REJECTED);
            assertThat(rejected.queryLogId()).as(badSql).isNotNull();
            assertThat(findQueryLog(rejected.queryLogId()).status()).isEqualTo("rejected");
        }
    }

    @Test
    void shapeVerifierRejectsUnknownColumnsAndRuntimeErrorsNeverLeakStudentPii() throws SQLException {
        QueryExecutionResult badCol = workspaceService.executePreview(
                ds, tenant, schoolARegistrarId, "SELECT nonexistent_column FROM reporting.students_v");
        assertThat(badCol.ok()).isFalse();
        assertThat(badCol.status()).isEqualTo(QueryExecutionStatus.REJECTED);
        assertThat(badCol.errorCode()).isEqualTo("ENGINE_ERROR");
        assertThat(findQueryLog(badCol.queryLogId()).status()).isEqualTo("rejected");

        // Force a SQL Server runtime conversion failure on actual student data (first_name = 'Maya').
        // SQL Server's raw exception includes 'Maya', which MUST NOT leak into errorMessage or errorCode.
        QueryExecutionResult convFailure = workspaceService.executePreview(
                ds, tenant, schoolARegistrarId, "SELECT CAST(first_name AS INT) AS bad FROM reporting.students_v");
        assertThat(convFailure.ok()).isFalse();
        assertThat(convFailure.status()).isEqualTo(QueryExecutionStatus.FAILED);
        assertThat(convFailure.errorCode()).startsWith("SQL_ERROR_");
        assertThat(convFailure.errorMessage())
                .doesNotContain("Maya")
                .doesNotContain("Quillfeather")
                .doesNotContain("CMD");
        LogRow logRow = findQueryLog(convFailure.queryLogId());
        assertThat(logRow.status()).isEqualTo("failed");
        assertThat(logRow.errorCode()).startsWith("SQL_ERROR_");
    }

    @Test
    void rowCapTruncatesPreviewAndAllowsLargerExport() {
        DataWorkspaceSettings tightCap = new DataWorkspaceSettings(
                Duration.ofSeconds(10), 2, 5, 60, Duration.ofMinutes(15));
        String sql = "SELECT sis_id FROM reporting.students_v ORDER BY sis_id";

        QueryExecutionResult preview = workspaceService.executePreview(ds, tenant, schoolARegistrarId, sql, tightCap);
        assertThat(preview.ok()).isTrue();
        assertThat(preview.rowCount()).isEqualTo(2);
        assertThat(preview.truncated()).isTrue();
        assertThat(preview.rows()).extracting(r -> r.get("sis_id")).containsExactly("A-101", "A-102");

        QueryExecutionResult exported = workspaceService.executeExport(ds, tenant, schoolARegistrarId, sql, tightCap);
        assertThat(exported.ok()).isTrue();
        assertThat(exported.rowCount()).isEqualTo(3);
        assertThat(exported.truncated()).isFalse();
    }

    @Test
    void rateLimitTriggersCleanlyAndLogsBlockedAttempts() throws SQLException {
        Instant fixed = Instant.parse("2026-12-13T12:00:00Z");
        DataWorkspaceSettings tightLimit = new DataWorkspaceSettings(
                Duration.ofSeconds(10), 500, 5000, 2, Duration.ofMinutes(15));
        DataWorkspaceService limitedService = new DataWorkspaceService(tightLimit, Clock.fixed(fixed, ZoneOffset.UTC));
        String sql = "SELECT COUNT(*) AS n FROM reporting.students_v";

        QueryExecutionResult first = limitedService.executePreview(ds, tenant, rateLimitUserId, sql);
        QueryExecutionResult second = limitedService.executePreview(ds, tenant, rateLimitUserId, sql);
        QueryExecutionResult third = limitedService.executePreview(ds, tenant, rateLimitUserId, sql);

        assertThat(first.ok()).isTrue();
        assertThat(second.ok()).isTrue();
        assertThat(third.ok()).isFalse();
        assertThat(third.status()).isEqualTo(QueryExecutionStatus.RATE_LIMITED);
        assertThat(third.rateLimited()).isTrue();
        assertThat(third.errorCode()).isEqualTo(DataWorkspaceService.ERROR_RATE_LIMITED);
        assertThat(third.queryLogId()).isNotNull();

        LogRow blockedLog = findQueryLog(third.queryLogId());
        assertThat(blockedLog.status()).isEqualTo("rejected");
        assertThat(blockedLog.errorCode()).isEqualTo(DataWorkspaceService.ERROR_RATE_LIMITED);

        // Once the window advances past 15 minutes, the same user can run again.
        DataWorkspaceService afterWindow = new DataWorkspaceService(
                tightLimit, Clock.fixed(fixed.plus(Duration.ofMinutes(16)), ZoneOffset.UTC));
        assertThat(afterWindow.executePreview(ds, tenant, rateLimitUserId, sql).ok()).isTrue();
    }

    @Test
    void savedQueriesValidateSqlIsolatePerUserAndSupportDistrictSharing() {
        // Disallowed SQL cannot be saved
        ServiceResult<SavedQuery> badSave = savedQueryService.create(
                ds, schoolARegistrarId, new SavedQueryInput("Bad", null, "SELECT * FROM dbo.students", false, schoolAId), false);
        assertThat(badSave.ok()).isFalse();

        // Sharing district-wide without permission is rejected
        ServiceResult<SavedQuery> badShare = savedQueryService.create(
                ds, schoolARegistrarId,
                new SavedQueryInput("Unauthorized share", null, "SELECT sis_id FROM reporting.students_v", true, schoolAId),
                false);
        assertThat(badShare.ok()).isFalse();

        // School A registrar creates a private saved query
        ServiceResult<SavedQuery> privateSave = savedQueryService.create(
                ds, schoolARegistrarId,
                new SavedQueryInput("North Roster", "Active roster", "SELECT sis_id FROM reporting.students_v;", false, schoolAId),
                false);
        assertThat(privateSave.ok()).isTrue();
        long privateId = privateSave.value().id();

        // Owner sees it; another user does NOT and cannot open or delete it
        assertThat(savedQueryService.listMyQueries(ds, schoolARegistrarId)).extracting(SavedQuery::id).contains(privateId);
        assertThat(savedQueryService.listMyQueries(ds, schoolBRegistrarId)).extracting(SavedQuery::id).doesNotContain(privateId);
        assertThat(savedQueryService.listSharedQueries(ds, schoolBRegistrarId)).extracting(SavedQuery::id).doesNotContain(privateId);
        assertThat(savedQueryService.findAccessible(ds, schoolBRegistrarId, privateId)).isEmpty();
        assertThat(savedQueryService.delete(ds, schoolBRegistrarId, privateId)).isFalse();

        // District admin creates a shared query; other users see it in sharedQueries and can open it, but cannot delete it
        ServiceResult<SavedQuery> sharedSave = savedQueryService.create(
                ds, districtAdminId,
                new SavedQueryInput("District Roster", "Shared", "SELECT sis_id, grade_level FROM reporting.students_v", true, null),
                true);
        assertThat(sharedSave.ok()).isTrue();
        long sharedId = sharedSave.value().id();

        assertThat(savedQueryService.listSharedQueries(ds, schoolBRegistrarId)).extracting(SavedQuery::id).contains(sharedId);
        assertThat(savedQueryService.findAccessible(ds, schoolBRegistrarId, sharedId)).isPresent();
        assertThat(savedQueryService.delete(ds, schoolBRegistrarId, sharedId)).isFalse();

        // Owners can delete their own queries
        assertThat(savedQueryService.delete(ds, schoolARegistrarId, privateId)).isTrue();
        assertThat(savedQueryService.findAccessible(ds, schoolARegistrarId, privateId)).isEmpty();
        assertThat(savedQueryService.delete(ds, districtAdminId, sharedId)).isTrue();
    }

    @Test
    void csvExporterNeutralizesFormulaCellsAndQuotesRfc4180() {
        List<String> cols = List.of("sis_id", "first_name", "note", "=BAD_HDR");
        Map<String, Object> row1 = new LinkedHashMap<>();
        row1.put("sis_id", "A-102");
        row1.put("first_name", "=CMD('calc')");
        row1.put("note", "has, comma and \"quotes\"");
        row1.put("=BAD_HDR", "+1+1");
        Map<String, Object> row2 = new LinkedHashMap<>();
        row2.put("sis_id", "-2+3");
        row2.put("first_name", "@SUM(A1:A2)");
        row2.put("note", "\t=1+1");
        row2.put("=BAD_HDR", "\r=1+1");

        String csv = csvExporter.export(cols, List.of(row1, row2));

        assertThat(csv).startsWith("sis_id,first_name,note,'=BAD_HDR\r\n");
        assertThat(csv).contains("A-102,'=CMD('calc'),\"has, comma and \"\"quotes\"\"\",'+1+1\r\n");
        assertThat(csv).contains("'-2+3,'@SUM(A1:A2),'\t=1+1,\"'\r=1+1\"\r\n");
    }

    @Test
    void accessServiceGatesByPermissionAndShareRights() {
        DataWorkspaceAccess regAccess = accessService.accessOf(ds, schoolARegistrarId);
        assertThat(regAccess.canUseWorkspace()).isTrue();
        assertThat(regAccess.canShareDistrict()).isFalse();
        assertThat(regAccess.districtWide()).isFalse();
        assertThat(regAccess.scopeLabel()).contains("Northview High");

        DataWorkspaceAccess adminAccess = accessService.accessOf(ds, districtAdminId);
        assertThat(adminAccess.canUseWorkspace()).isTrue();
        assertThat(adminAccess.canShareDistrict()).isTrue();
        assertThat(adminAccess.districtWide()).isTrue();

        DataWorkspaceAccess teacherAccess = accessService.accessOf(ds, teacherId);
        assertThat(teacherAccess.canUseWorkspace()).isFalse();

        DataWorkspaceAccess aliasAccess = accessService.accessOf(ds, reportsPermUserId);
        assertThat(aliasAccess.canUseWorkspace()).isTrue();
    }

    @Test
    void reportsViewAliasNoLongerGrantsAccessAndMissingModuleRowFailsClosed() throws SQLException {
        assertThat(accessService.accessOf(ds, reportsViewUserId).canUseWorkspace()).isFalse();

        assertThat(accessService.accessOf(ds, schoolARegistrarId).canUseWorkspace()).isTrue();
        execute("DELETE FROM dbo.district_modules WHERE module_key = N'data_workspace'");
        try {
            assertThat(accessService.accessOf(ds, schoolARegistrarId).canUseWorkspace()).isFalse();
        } finally {
            execute("INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'data_workspace', 1)");
        }
        assertThat(accessService.accessOf(ds, schoolARegistrarId).canUseWorkspace()).isTrue();
    }

    @Test
    void sqlOverTwentyThousandCharactersIsRejectedBeforeAnyLogWrite() throws SQLException {
        long before = queryLong("SELECT COUNT(*) FROM dbo.query_log_entries WHERE user_id = " + schoolARegistrarId);
        String atLimit = "SELECT sis_id FROM reporting.students_v -- "
                + "x".repeat(DataWorkspaceService.MAX_SQL_LENGTH - "SELECT sis_id FROM reporting.students_v -- ".length());
        assertThat(atLimit).hasSize(DataWorkspaceService.MAX_SQL_LENGTH);
        String tooLong = atLimit + "x";

        QueryExecutionResult result = workspaceService.executePreview(ds, tenant, schoolARegistrarId, tooLong);

        assertThat(result.ok()).isFalse();
        assertThat(result.status()).isEqualTo(QueryExecutionStatus.REJECTED);
        assertThat(result.errorCode()).isEqualTo(DataWorkspaceService.ERROR_SQL_TOO_LONG);
        assertThat(result.queryLogId()).isNull();
        assertThat(queryLong("SELECT COUNT(*) FROM dbo.query_log_entries WHERE user_id = " + schoolARegistrarId))
                .isEqualTo(before);

        ServiceResult<SavedQuery> saved = savedQueryService.create(
                ds, schoolARegistrarId, new SavedQueryInput("Too long", null, tooLong, false, null), false);
        assertThat(saved.ok()).isFalse();
    }

    @Test
    void perUserConcurrencyGuardReturnsRateLimitedWithoutStoringSqlText() throws Exception {
        CountDownLatch entered = new CountDownLatch(DataWorkspaceService.MAX_CONCURRENT_PER_USER);
        CountDownLatch release = new CountDownLatch(1);
        DataWorkspaceService blocking = new DataWorkspaceService(
                DataWorkspaceSettings.DEFAULT,
                Clock.systemUTC(),
                new org.hydrogen.reporting.tsql.TsqlAllowlistValidator(),
                (t, userId, settings, rowCap) -> new DataWorkspaceService.ExecutorHandle() {
                    @Override
                    public org.hydrogen.reporting.engine.ReportingQueryExecutor executor() {
                        return (sql, params) -> {
                            entered.countDown();
                            try {
                                release.await(30, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            throw new IllegalStateException("released");
                        };
                    }

                    @Override
                    public boolean wasTruncated() {
                        return false;
                    }
                });
        String sql = "SELECT sis_id FROM reporting.students_v";
        ExecutorService pool = Executors.newFixedThreadPool(DataWorkspaceService.MAX_CONCURRENT_PER_USER);
        try {
            List<Future<QueryExecutionResult>> running = new ArrayList<>();
            for (int i = 0; i < DataWorkspaceService.MAX_CONCURRENT_PER_USER; i++) {
                running.add(pool.submit(() -> blocking.executePreview(ds, tenant, concurrentUserId, sql)));
            }
            assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();

            QueryExecutionResult blocked = blocking.executePreview(ds, tenant, concurrentUserId, sql);
            assertThat(blocked.status()).isEqualTo(QueryExecutionStatus.RATE_LIMITED);
            assertThat(blocked.rateLimited()).isTrue();
            assertThat(blocked.queryLogId()).isNotNull();
            assertThat(queryString("SELECT sql_text FROM dbo.query_log_entries WHERE id = " + blocked.queryLogId()))
                    .isEmpty();
            assertThat(queryString("SELECT sql_hash FROM dbo.query_log_entries WHERE id = " + blocked.queryLogId()))
                    .isEqualTo(DataWorkspaceService.sha256Hex(sql));

            release.countDown();
            for (Future<QueryExecutionResult> f : running) {
                assertThat(f.get(30, TimeUnit.SECONDS).rateLimited()).isFalse();
            }
            // Permits are released in finally, so the user can run again.
            assertThat(blocking.executePreview(ds, tenant, concurrentUserId, sql).rateLimited()).isFalse();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void csvKeepsNegativeNumbersAndHexEncodesBytesWhileStillNeutralizingStrings() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("balance", -42);
        row.put("ratio", new java.math.BigDecimal("-0.5"));
        row.put("evil", "=-CMD()");
        row.put("neg_text", "-5");
        row.put("ctl", "\u0001=1+1");
        row.put("bin", new byte[] {0x0A, (byte) 0xFF});
        List<String> cols = List.of("balance", "ratio", "evil", "neg_text", "ctl", "bin");

        String csv = csvExporter.export(cols, List.of(row));

        assertThat(csv).isEqualTo("balance,ratio,evil,neg_text,ctl,bin\r\n"
                + "-42,-0.5,'=-CMD(),'-5,'\u0001=1+1,0x0AFF\r\n");
    }

    @Test
    void queryTimeoutLogsTimedOutStatusWithoutLeakingDetails() throws SQLException {
        DataWorkspaceService timingOutService = new DataWorkspaceService(
                DataWorkspaceSettings.DEFAULT,
                Clock.systemUTC(),
                new org.hydrogen.reporting.tsql.TsqlAllowlistValidator(),
                (t, u, settings, cap) -> new DataWorkspaceService.ExecutorHandle() {
                    @Override
                    public org.hydrogen.reporting.engine.ReportingQueryExecutor executor() {
                        return (sql, params) -> {
                            if (!params.isEmpty()) {
                                Map<String, Object> col = new LinkedHashMap<>();
                                col.put("name", "sis_id");
                                col.put("system_type_name", "nvarchar(64)");
                                col.put("is_hidden", false);
                                col.put("error_number", null);
                                col.put("error_message", null);
                                return new org.hydrogen.reporting.engine.ReportingRows(
                                        List.of("name", "system_type_name", "is_hidden", "error_number", "error_message"),
                                        List.of(col));
                            }
                            throw new SisQueryReportingExecutor.SisQueryTimeoutException(
                                    settings.queryTimeout(), new SQLException("The query has timed out.", "HY008"));
                        };
                    }

                    @Override
                    public boolean wasTruncated() {
                        return false;
                    }
                });

        QueryExecutionResult result = timingOutService.executePreview(
                ds, tenant, schoolARegistrarId, "SELECT sis_id FROM reporting.students_v");

        assertThat(result.ok()).isFalse();
        assertThat(result.status()).isEqualTo(QueryExecutionStatus.TIMED_OUT);
        assertThat(result.errorCode()).isEqualTo(DataWorkspaceService.ERROR_QUERY_TIMEOUT);
        assertThat(result.queryLogId()).isNotNull();

        LogRow logRow = findQueryLog(result.queryLogId());
        assertThat(logRow.status()).isEqualTo("timed_out");
        assertThat(logRow.errorCode()).isEqualTo(DataWorkspaceService.ERROR_QUERY_TIMEOUT);
        assertThat(logRow.rowCount()).isNull();
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private record LogRow(Long userId, String sqlHash, String status, Integer rowCount, String errorCode, String source) {}

    private static LogRow findQueryLog(long id) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                var ps = c.prepareStatement(
                        "SELECT user_id, sql_hash, status, row_count, error_code, source FROM dbo.query_log_entries WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("query_log_entries row " + id).isTrue();
                long u = rs.getLong(1);
                Long userId = rs.wasNull() ? null : u;
                int rc = rs.getInt(4);
                Integer rowCount = rs.wasNull() ? null : rc;
                return new LogRow(userId, rs.getString(2), rs.getString(3), rowCount, rs.getString(5), rs.getString(6));
            }
        }
    }

    private static long insertUser(String email, String displayName) throws SQLException {
        execute("INSERT INTO dbo.users (email, display_name, status) VALUES (N'" + email + "', N'" + displayName + "', N'active')");
        return queryLong("SELECT id FROM dbo.users WHERE email = N'" + email + "'");
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + (schoolId == null ? "NULL" : schoolId)
                + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static long insertStudent(long schoolId, String sisId, String firstName, String lastName, String grade)
            throws SQLException {
        String escFirst = firstName.replace("'", "''");
        String escLast = lastName.replace("'", "''");
        execute("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + escFirst + "', N'" + escLast + "', N'" + grade + "', N'active')");
        return queryLong("SELECT id FROM dbo.students WHERE sis_id = N'" + sisId + "'");
    }

    private static void insertEnrollment(long studentId, long schoolId) throws SQLException {
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, grade_level, is_primary) "
                + "VALUES (" + studentId + ", " + schoolId + ", " + schoolYearId + ", '2026-09-01', N'10', 1)");
    }

    private static String queryString(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static long queryLong(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(
                        SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}
