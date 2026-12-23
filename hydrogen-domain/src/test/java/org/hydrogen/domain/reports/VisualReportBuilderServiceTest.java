package org.hydrogen.domain.reports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.ai.AiAssistantService;
import org.hydrogen.domain.dataworkspace.CatalogView;
import org.hydrogen.domain.dataworkspace.SchemaCatalogService;
import org.hydrogen.domain.reports.VisualReportBuilderService.AiNarrativeResult;
import org.hydrogen.domain.reports.VisualReportBuilderService.BuilderAggregate;
import org.hydrogen.domain.reports.VisualReportBuilderService.BuilderFilter;
import org.hydrogen.domain.reports.VisualReportBuilderService.BuilderQuerySpec;
import org.hydrogen.domain.reports.VisualReportBuilderService.BuilderSort;
import org.hydrogen.domain.reports.VisualReportBuilderService.CompiledQueryPreview;
import org.hydrogen.domain.reports.VisualReportBuilderService.NumericVerificationRecord;
import org.hydrogen.domain.reports.VisualReportBuilderService.SaveVisualReportRequest;
import org.hydrogen.domain.reports.VisualReportBuilderService.SavedVisualReport;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.spi.AiProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link VisualReportBuilderService}:
 * <ul>
 *   <li>Schema catalog discovery, allowlist compilation, and live {@code sis_query} school-scoped preview;</li>
 *   <li>Persistence to {@code dbo.custom_reports} + {@code dbo.visual_report_specs} with actor audit context;</li>
 *   <li>Deterministic numeric verification audit rows in {@code dbo.ai_numeric_verifications};</li>
 *   <li>Fail-closed physical AI JAR omission and ZDR-gated verified/blocked AI narrative generation.</li>
 * </ul>
 */
class VisualReportBuilderServiceTest {

    private static String db;
    private static DataSource ds;
    private static JdbcClient jdbc;
    private static TenantDescriptor tenant;
    private static RoleService roles;
    private static BlockReportService blockReports;
    private static SchemaCatalogService schemaCatalog;

    private static long schoolNorth;
    private static long schoolSouth;
    private static long districtAdmin;
    private static long schoolAdminNorth;
    private static long teacherNorth;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("t209_vrb_domain");
        tenant = new TenantDescriptor(
                "district-vrb",
                "Visual Builder District",
                Set.of("district-vrb.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(tenant, ds);
        jdbc = JdbcClient.create(ds);

        roles = new RoleService(new RoleRepository());
        blockReports = new BlockReportService(roles);
        schemaCatalog = new SchemaCatalogService();

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'district-vrb', N'Visual Builder District')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        schoolNorth = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'North High')");
        schoolSouth = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'South High')");

        districtAdmin = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'dadmin@vrb.test', N'Dana Admin')");
        schoolAdminNorth = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'nadmin@vrb.test', N'North Principal')");
        teacherNorth = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@vrb.test', N'Terry Teacher')");

        assign(districtAdmin, "district_admin", null);
        assign(schoolAdminNorth, "school_admin", schoolNorth);
        assign(teacherNorth, "teacher", schoolNorth);

        long s1 = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolNorth + ", N'VRB-101', N'Amina', N'North', N'10', N'active')");
        long s2 = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolNorth + ", N'VRB-102', N'Devon', N'North', N'10', N'active')");
        long s3 = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolSouth + ", N'VRB-201', N'Elena', N'South', N'11', N'active')");

        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte)
                VALUES (?, ?, ?, '2026-09-01', 1, N'home', 1.00),
                       (?, ?, ?, '2026-09-01', 1, N'home', 1.00),
                       (?, ?, ?, '2026-09-01', 1, N'home', 1.00)
                """)
                .params(s1, schoolNorth, yearId, s2, schoolNorth, yearId, s3, schoolSouth, yearId)
                .update();
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @BeforeEach
    void resetBuilderTables() {
        jdbc.sql("DELETE FROM dbo.ai_numeric_verifications").update();
        jdbc.sql("DELETE FROM dbo.visual_report_specs").update();
        jdbc.sql("DELETE FROM dbo.report_schedules").update();
        jdbc.sql("DELETE FROM dbo.custom_reports").update();
        jdbc.sql("DELETE FROM dbo.ai_usage_ledger").update();
        jdbc.sql("UPDATE dbo.ai_district_settings SET enabled = 0, zdr_status = N'unverified', provider_id = NULL WHERE id = 1")
                .update();
    }

    @Test
    void previewsScopedGroupedVisualQueryAndSavesSpecWithAuditTrail() {
        VisualReportBuilderService service = new VisualReportBuilderService(
                blockReports, schemaCatalog, roles, null, List::of);

        // Teacher without data.query is forbidden.
        assertThatThrownBy(() -> service.listCatalogViews(ds, teacherNorth))
                .isInstanceOf(ReportException.class)
                .extracting(e -> ((ReportException) e).kind())
                .isEqualTo(ReportException.Kind.FORBIDDEN);

        List<CatalogView> catalog = service.listCatalogViews(ds, districtAdmin);
        assertThat(catalog).extracting(CatalogView::qualifiedName).contains("reporting.students_v");

        BuilderQuerySpec spec = new BuilderQuerySpec(
                "reporting.students_v",
                List.of("school_name"),
                List.of(new BuilderFilter("status", "=", "active")),
                List.of("school_name"),
                List.of(new BuilderAggregate("COUNT", "*", "student_count")),
                List.of(new BuilderSort("student_count", "DESC")),
                50);

        // District admin sees both North High (2) and South High (1).
        CompiledQueryPreview adminPreview = service.preview(tenant, ds, districtAdmin, spec);
        assertThat(adminPreview.compiledSql()).contains("FROM reporting.students_v").contains("GROUP BY [school_name]");
        assertThat(adminPreview.rows()).hasSize(2);
        assertThat(adminPreview.rows().get(0)).containsEntry("school_name", "North High").containsEntry("student_count", 2);
        assertThat(adminPreview.rows().get(1)).containsEntry("school_name", "South High").containsEntry("student_count", 1);

        // North Principal is scoped by sis_query to North High only!
        CompiledQueryPreview northPreview = service.preview(tenant, ds, schoolAdminNorth, spec);
        assertThat(northPreview.rows()).hasSize(1);
        assertThat(northPreview.rows().getFirst()).containsEntry("school_name", "North High").containsEntry("student_count", 2);

        // Rejects disallowed non-reporting view.
        assertThatThrownBy(() -> service.compileOnly(
                ds,
                districtAdmin,
                new BuilderQuerySpec("dbo.students", List.of("id"), List.of(), List.of(), List.of(), List.of(), 10)))
                .isInstanceOf(ReportException.class)
                .hasMessageContaining("not permitted");

        // Save creates both dbo.custom_reports and dbo.visual_report_specs with actor audit context.
        SavedVisualReport saved = service.saveReport(
                ds,
                districtAdmin,
                new SaveVisualReportRequest(
                        "Active Students by School",
                        "Visual grouped enrollment count",
                        "table",
                        "School Counts",
                        true,
                        spec));
        assertThat(saved.specId()).isPositive();
        assertThat(saved.report().id()).isPositive();
        assertThat(saved.compiledSql()).contains("FROM reporting.students_v");
        assertThat(service.findVisualReport(ds, schoolAdminNorth, saved.report().id())).isPresent();
        assertThat(service.listSavedVisualReports(ds, districtAdmin)).hasSize(1);

        long auditRows = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'visual_report_specs'
                          AND record_id = ?
                          AND actor_user_id = ?""")
                .params(saved.specId(), districtAdmin)
                .query(Long.class)
                .single();
        assertThat(auditRows).isGreaterThan(0L);
    }

    @Test
    void persistsDeterministicVerificationAndHandlesAiJarOmissionAndZdrGatedNarrative() {
        // 1. Physical AI JAR omission: service boots cleanly and reports narrative unavailable.
        VisualReportBuilderService aiFree = new VisualReportBuilderService(
                blockReports, schemaCatalog, roles, null, List::of);
        CompiledQueryPreview preview = aiFree.preview(
                tenant,
                ds,
                districtAdmin,
                new BuilderQuerySpec(
                        "reporting.students_v",
                        List.of("school_name"),
                        List.of(),
                        List.of("school_name"),
                        List.of(new BuilderAggregate("COUNT", "*", "student_count")),
                        List.of(new BuilderSort("student_count", "DESC")),
                        25));

        AiNarrativeResult unavailable = aiFree.generateVerifiedNarrative(
                ds, districtAdmin, "Enrollment by School", null, preview, false);
        assertThat(unavailable.generated()).isFalse();
        assertThat(unavailable.status()).isEqualTo("unavailable");
        assertThat(unavailable.unavailableReason()).contains("no AI provider JAR");

        // 2. Direct deterministic verification persists verified and blocked rows into dbo.ai_numeric_verifications.
        NumericVerificationRecord verifiedRec = aiFree.verifyAndRecordCommentary(
                ds,
                districtAdmin,
                VisualReportBuilderService.SOURCE_KIND_BLOCK_REPORT,
                null,
                "Across 2 schools there are 3 students total: North High has 2 (66.67%) and South High has 1 (33.33%).",
                preview.columns(),
                preview.rows(),
                false);
        assertThat(verifiedRec.isVerified()).isTrue();
        assertThat(verifiedRec.unverifiedClaims()).isZero();

        NumericVerificationRecord blockedRec = aiFree.verifyAndRecordCommentary(
                ds,
                districtAdmin,
                VisualReportBuilderService.SOURCE_KIND_CHAT,
                null,
                "There are 99 students enrolled across 2 schools.",
                preview.columns(),
                preview.rows(),
                false);
        assertThat(blockedRec.isBlocked()).isTrue();
        assertThat(blockedRec.unverifiedClaims()).isEqualTo(1);
        assertThat(blockedRec.safeText()).doesNotContain("99");

        // 3. With a ZDR-verified stub AiProvider + enabled district settings: grounded narrative verifies,
        //    hallucinated narrative blocks fail-closed, and dbo.ai_usage_ledger logs feature = 'block_report'.
        AtomicReference<String> nextModelOutput = new AtomicReference<>(
                "Across 2 schools, total enrollment is 3 students (North High 66.67%, South High 33.33%).");
        AiProvider stubProvider = new AiProvider() {
            @Override
            public String providerId() {
                return "bedrock";
            }

            @Override
            public ZdrStatus zdrStatus() {
                return ZdrStatus.VERIFIED;
            }

            @Override
            public AiResponse complete(AiRequest request) {
                return new AiResponse(nextModelOutput.get(), 140, 28);
            }
        };

        AiAssistantService aiAssistant = new AiAssistantService(() -> List.of(stubProvider), roles, Duration.ofSeconds(10));
        aiAssistant.updateDistrictSettings(
                ds,
                districtAdmin,
                new AiAssistantService.UpdateAiSettingsRequest(true, "bedrock", "us-east-1", 100_000L, 5000, 30, false));

        VisualReportBuilderService aiEnabled = new VisualReportBuilderService(
                blockReports, schemaCatalog, roles, aiAssistant, () -> List.of(stubProvider));

        AiNarrativeResult okNarrative = aiEnabled.generateVerifiedNarrative(
                ds, districtAdmin, "Enrollment by School", null, preview, false);
        assertThat(okNarrative.generated()).isTrue();
        assertThat(okNarrative.status()).isEqualTo("verified");
        assertThat(okNarrative.narrativeText()).contains("66.67%");
        assertThat(okNarrative.verificationId()).isPositive();

        nextModelOutput.set("North High enrolled 412 students with 98.5% attendance.");
        AiNarrativeResult blockedNarrative = aiEnabled.generateVerifiedNarrative(
                ds, districtAdmin, "Enrollment by School", null, preview, false);
        assertThat(blockedNarrative.generated()).isTrue();
        assertThat(blockedNarrative.status()).isEqualTo("blocked");
        assertThat(blockedNarrative.unverifiedClaims()).isEqualTo(2);
        assertThat(blockedNarrative.narrativeText()).doesNotContain("412").doesNotContain("98.5%");

        long ledgerCount = jdbc.sql("SELECT COUNT(*) FROM dbo.ai_usage_ledger WHERE feature = N'block_report'")
                .query(Long.class)
                .single();
        assertThat(ledgerCount).isEqualTo(2L);

        long verificationRows = jdbc.sql("SELECT COUNT(*) FROM dbo.ai_numeric_verifications")
                .query(Long.class)
                .single();
        assertThat(verificationRows).isEqualTo(4L);
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static void assign(long userId, String roleKey, Long schoolId) {
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id)
                SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?""")
                .params(userId, schoolId, roleKey)
                .update();
    }
}
