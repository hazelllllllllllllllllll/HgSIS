package org.hydrogen.domain.cepi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.cepi.mi.gad.GadSubmission;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.cepi.CepiCompletenessModels.GadCohortRowView;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CepiXmlDownload;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.CollectionRunDetail;
import org.hydrogen.domain.cepi.CepiWorkbenchModels.UpsertEemEntityRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V083__cepi_completeness_uic_gad_form4061.sql},
 * {@link CepiGadCohortService}, and Early Roster / GAD run generation in {@link CepiWorkbenchService}.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CepiGadAndMigrationV083Test {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String SENTINEL_TIER3 = "SEALED-TIER3-STABILITY-NARRATIVE-V083";

    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static TenantDescriptor tenant;
    private static CepiGadCohortService gadService;
    private static CepiWorkbenchService workbenchService;

    private static long districtId;
    private static long schoolHighId;
    private static long schoolElemId;
    private static long priorSchoolYearId;
    private static long currentSchoolYearId;
    private static long adminId;
    private static long pupilAccountantId;
    private static long registrarId;
    private static long spedDirectorId;
    private static long teacherId;

    private static long studentGradId;
    private static long studentTransferId;
    private static long studentFifthYearId;
    private static long studentNinthId;
    private static long studentElemId;
    private static long auditId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("cepi_v083_gad");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        tenant = new TenantDescriptor(
                "cepi-v083",
                "Kalamazoo Valley Public Schools",
                Set.of("cepi-v083.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        districtId = insert(jdbc, """
                INSERT INTO dbo.districts (slug, name, state_district_code)
                VALUES (N'cepi-v083', N'Kalamazoo Valley Public Schools', N'39010')
                """);
        schoolHighId = insert(jdbc, """
                INSERT INTO dbo.schools (district_id, name, state_school_code)
                VALUES (%d, N'Valley Central High School', N'05120')
                """.formatted(districtId));
        schoolElemId = insert(jdbc, """
                INSERT INTO dbo.schools (district_id, name, state_school_code)
                VALUES (%d, N'Oakridge Elementary School', N'05121')
                """.formatted(districtId));

        priorSchoolYearId = insert(jdbc, """
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                VALUES (N'2022-23', '2022-08-29', '2023-06-14', 0)
                """);
        currentSchoolYearId = insert(jdbc, """
                INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)
                """);

        adminId = createUserWithRole(jdbc, "admin@v083.test", "Taylor DistrictAdmin", "district_admin", null);
        pupilAccountantId = createUserWithRole(jdbc, "pupil@v083.test", "Jordan Accountant", "pupil_accountant", null);
        registrarId = createUserWithRole(jdbc, "registrar@v083.test", "Morgan Registrar", "registrar", null);
        spedDirectorId = createUserWithRole(jdbc, "sped@v083.test", "Riley SpEdDirector", "sped_director", null);
        teacherId = createUserWithRole(jdbc, "teacher@v083.test", "Casey Educator", "teacher", schoolHighId);

        // Student 1: Grade 12 graduate (exit_code = '01' -> cohort 2027, graduated) + Tier-3 sentinel
        studentGradId = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'V83-1001', N'3102938475', N'3102938475', N'Avery', N'Bennett',
                        '2009-02-14', N'F', N'12', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, end_date, grade_level, is_primary, enrollment_role, fte, entry_code, exit_code)
                VALUES (%d, %d, %d, '2026-08-25', '2027-06-05', N'12', 1, N'home', 1.00, N'10', N'01')
                """.formatted(studentGradId, schoolHighId, currentSchoolYearId));
        jdbc.sql("""
                INSERT INTO dbo.student_stability_cases
                    (student_id, school_year_id, program_type, status, identified_on, nighttime_residence_code,
                     school_of_origin_id, liaison_user_id, notes_ciphertext, kek_version)
                VALUES (?, ?, N'mckinney_vento', N'active', '2026-09-02', N'doubled_up', ?, ?, ?, N'v1-test-kek')
                """).params(studentGradId, currentSchoolYearId, schoolHighId, adminId, SENTINEL_TIER3).update();

        // Student 2: Grade 11 transfer out-of-district (exit_code = '08' -> cohort 2028, transfer_verified)
        studentTransferId = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'V83-1002', N'4102938476', N'4102938476', N'Devon', N'Clark',
                        '2010-05-20', N'M', N'11', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, end_date, grade_level, is_primary, enrollment_role, fte, entry_code, exit_code)
                VALUES (%d, %d, %d, '2026-08-25', '2026-11-18', N'11', 1, N'home', 1.00, N'10', N'08')
                """.formatted(studentTransferId, schoolHighId, currentSchoolYearId));

        // Student 3: 5th-year high-school student (first 9th grade in Fall 2022 -> cohort 2026!)
        studentFifthYearId = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'V83-1003', N'5102938477', N'5102938477', N'Samira', N'Diaz',
                        '2008-09-10', N'F', N'12', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, end_date, grade_level, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, '2022-08-29', '2023-06-14', N'09', 1, N'home', 1.00, N'10')
                """.formatted(studentFifthYearId, schoolHighId, priorSchoolYearId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, '2026-08-25', N'12', 1, N'home', 1.00, N'10')
                """.formatted(studentFifthYearId, schoolHighId, currentSchoolYearId));

        // Student 4: Entering Grade 09 (Fall 2026 -> cohort 2030, on_track)
        studentNinthId = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'V83-1004', N'6102938478', N'6102938478', N'Noah', N'Ellis',
                        '2012-03-04', N'M', N'09', N'active')
                """.formatted(schoolHighId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, '2026-08-25', N'09', 1, N'home', 1.00, N'10')
                """.formatted(studentNinthId, schoolHighId, currentSchoolYearId));

        // Student 5: Elementary Grade 05 (included in Early Roster, excluded from GAD high-school cohorts)
        studentElemId = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, gender, grade_level, status)
                VALUES (%d, N'V83-1005', N'7102938479', N'7102938479', N'Maya', N'Foster',
                        '2016-07-22', N'F', N'05', N'active')
                """.formatted(schoolElemId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, '2026-08-25', N'05', 1, N'home', 1.00, N'10')
                """.formatted(studentElemId, schoolElemId, currentSchoolYearId));

        // Merged duplicate student (must NEVER appear in GAD or Early Roster)
        long mergedDupId = insert(jdbc, """
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, uic, first_name, last_name, birth_date, gender, grade_level, status, merged_into_student_id)
                VALUES (%d, N'V83-MERGED', N'8102938480', N'8102938480', N'Duplicate', N'Merged',
                        '2009-02-14', N'F', N'12', N'inactive', %d)
                """.formatted(schoolHighId, studentGradId));
        insert(jdbc, """
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, grade_level, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, '2026-08-25', N'12', 1, N'home', 1.00, N'10')
                """.formatted(mergedDupId, schoolHighId, currentSchoolYearId));

        // Count Day audit row for count_day_worksheets FK testing
        auditId = insert(jdbc, """
                INSERT INTO dbo.count_day_audits (school_year_id, cycle_kind, count_date, status, created_by_user_id)
                VALUES (%d, N'fall_october', '2026-10-07', N'open', %d)
                """.formatted(currentSchoolYearId, pupilAccountantId));

        gadService = new CepiGadCohortService();
        workbenchService = new CepiWorkbenchService();
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void v083SchemaEnforcesExactNumericsNoCascadeNoRlsConstraintsAndAuditTriggers() throws SQLException {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // All 3 new base tables exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (N'cepi_uic_requests', N'cepi_gad_cohorts', N'count_day_worksheets')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(3);
            }

            // Exact numeric types only (zero float/real across all 3 new tables).
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS c
                    JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                    WHERE c.object_id IN (
                        OBJECT_ID(N'dbo.cepi_uic_requests'),
                        OBJECT_ID(N'dbo.cepi_gad_cohorts'),
                        OBJECT_ID(N'dbo.count_day_worksheets')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // count_day_worksheets FTE columns use exact DECIMAL(10,4).
            try (ResultSet rs = st.executeQuery("""
                    SELECT c.name, t.name AS type_name, c.precision, c.scale
                    FROM sys.columns AS c
                    JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                    WHERE c.object_id = OBJECT_ID(N'dbo.count_day_worksheets')
                      AND c.name IN (N'gen_ed_fte', N'sped_sec52_fte', N'sped_sec53a_fte', N'shared_time_fte', N'total_fte')
                    ORDER BY c.name
                    """)) {
                List<String> fteCols = new ArrayList<>();
                while (rs.next()) {
                    fteCols.add(rs.getString("name") + ":" + rs.getString("type_name")
                            + "(" + rs.getInt("precision") + "," + rs.getInt("scale") + ")");
                }
                assertThat(fteCols).containsExactly(
                        "gen_ed_fte:decimal(10,4)",
                        "shared_time_fte:decimal(10,4)",
                        "sped_sec52_fte:decimal(10,4)",
                        "sped_sec53a_fte:decimal(10,4)",
                        "total_fte:decimal(10,4)");
            }

            // Zero ON DELETE CASCADE / SET NULL on all 3 new tables and altered queue table.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.cepi_uic_requests'),
                        OBJECT_ID(N'dbo.cepi_gad_cohorts'),
                        OBJECT_ID(N'dbo.count_day_worksheets'),
                        OBJECT_ID(N'dbo.cepi_uic_resolution_queue')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // Zero RLS security policies in database.
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }

        // Verify collection_type CHECK accepts new types and schema_version defaults to 2026-2027,
        // and verify audit triggers log actor_user_id on all 3 new tables.
        String sha = "b".repeat(64);
        long[] ids = new ActorContextConnection(ds).callAs(adminId, conn -> {
            long uicReqId = insertOn(conn, """
                    INSERT INTO dbo.cepi_uic_requests
                        (school_year_id, batch_key, district_eem_code, status, request_count, request_xml_sha256, exported_by_user_id, exported_at)
                    VALUES (%d, N'UIC-XML-20261001', N'39010', N'exported', 2, N'%s', %d, SYSUTCDATETIME())
                    """.formatted(currentSchoolYearId, sha, adminId));

            long queueId = insertOn(conn, """
                    INSERT INTO dbo.cepi_uic_resolution_queue
                        (student_id, request_batch_key, uic_request_id, match_confidence, status, notes)
                    VALUES (%d, N'UIC-XML-20261001', %d, N'exact', N'exported', N'Linked to XML batch')
                    """.formatted(studentGradId, uicReqId));

            long worksheetId = insertOn(conn, """
                    INSERT INTO dbo.count_day_worksheets
                        (audit_id, school_id, form_code, headcount, gen_ed_fte, sped_sec52_fte, sped_sec53a_fte,
                         shared_time_fte, total_fte, breakdown_json, packet_sha256, status, prepared_by_user_id)
                    VALUES (%d, NULL, N'ds4061', 5, 4.5000, 0.2500, 0.0000, 0.2500, 5.0000,
                            N'{"grade09":1,"grade12":2}', N'%s', N'draft', %d)
                    """.formatted(auditId, sha, adminId));

            long reqRunId = insertOn(conn, """
                    INSERT INTO dbo.cepi_collection_runs
                        (school_year_id, collection_type, status, district_eem_code, generated_by_user_id)
                    VALUES (%d, N'request_for_uic', N'draft', N'39010', %d)
                    """.formatted(currentSchoolYearId, adminId));

            return new long[] {uicReqId, queueId, worksheetId, reqRunId};
        });

        try (Connection conn = ds.getConnection()) {
            assertAuditPresent(conn, "cepi_uic_requests", ids[0], adminId);
            assertAuditPresent(conn, "cepi_uic_resolution_queue", ids[1], adminId);
            assertAuditPresent(conn, "count_day_worksheets", ids[2], adminId);
            assertAuditPresent(conn, "cepi_collection_runs", ids[3], adminId);

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT schema_version FROM dbo.cepi_collection_runs WHERE id = ?")) {
                ps.setLong(1, ids[3]);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("schema_version")).isEqualTo("2026-2027");
                }
            }
        }

        // CHECK constraints reject bad breakdown_json and invalid cohort outcome.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.count_day_worksheets
                    (audit_id, form_code, headcount, breakdown_json)
                VALUES (%d, N'ds4061', 1, N'NOT-JSON')
                """.formatted(auditId))).isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.cepi_gad_cohorts
                    (school_year_id, student_id, cohort_year, cohort_outcome)
                VALUES (%d, %d, 2027, N'invalid_outcome')
                """.formatted(currentSchoolYearId, studentGradId))).isInstanceOf(SQLException.class);
    }

    @Test
    @Order(2)
    void gadCohortSyncVerificationLifecycleAndAssemblyEnforceDocumentationRules() throws SQLException {
        // Sync cohorts from enrollments: should pick up 4 high-school non-merged students (not Grade 05 or merged dup).
        int synced = gadService.syncCohortsFromEnrollments(ds, registrarId, currentSchoolYearId);
        assertThat(synced).isEqualTo(4);

        List<GadCohortRowView> allRows = gadService.listCohorts(ds, currentSchoolYearId, null);
        assertThat(allRows).hasSize(4);
        assertThat(allRows).extracting(GadCohortRowView::studentId)
                .containsExactlyInAnyOrder(studentGradId, studentTransferId, studentFifthYearId, studentNinthId)
                .doesNotContain(studentElemId);

        GadCohortRowView gradRow = findByStudent(allRows, studentGradId);
        assertThat(gradRow.cohortYear()).isEqualTo(2027);
        assertThat(gradRow.cepiExitStatusCode()).isEqualTo("01");
        assertThat(gradRow.cohortOutcome()).isEqualTo("graduated");
        assertThat(gradRow.verified()).isFalse();

        GadCohortRowView fifthYearRow = findByStudent(allRows, studentFifthYearId);
        assertThat(fifthYearRow.cohortYear()).isEqualTo(2026);
        assertThat(fifthYearRow.firstNinthGradeDate().toString()).isEqualTo("2022-08-29");
        assertThat(fifthYearRow.cohortOutcome()).isEqualTo("on_track");

        GadCohortRowView ninthRow = findByStudent(allRows, studentNinthId);
        assertThat(ninthRow.cohortYear()).isEqualTo(2030);
        assertThat(ninthRow.firstNinthGradeDate().toString()).isEqualTo("2026-08-25");
        assertThat(ninthRow.cohortOutcome()).isEqualTo("on_track");

        GadCohortRowView transferRow = findByStudent(allRows, studentTransferId);
        assertThat(transferRow.cohortYear()).isEqualTo(2028);
        assertThat(transferRow.cepiExitStatusCode()).isEqualTo("08");
        assertThat(transferRow.cohortOutcome()).isEqualTo("transfer_verified");

        // Cohort year filter narrows accurately.
        List<GadCohortRowView> cohort2026 = gadService.listCohorts(ds, currentSchoolYearId, 2026);
        assertThat(cohort2026).hasSize(1);
        assertThat(cohort2026.getFirst().studentId()).isEqualTo(studentFifthYearId);

        // Verification requires transfer/exemption documentation reference.
        assertThatThrownBy(() -> gadService.updateCohortOutcome(
                ds, pupilAccountantId, transferRow.id(), "08", "transfer_verified", "   ", true, "Missing proof"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("documentation reference is required");

        // Verify transfer with evidence reference and audit trail.
        GadCohortRowView verifiedTransfer = gadService.updateCohortOutcome(
                ds, pupilAccountantId, transferRow.id(), "08", "transfer_verified",
                "Signed records request from District 82015 (2026-11-20)", true, "Transfer verified by pupil accountant");
        assertThat(verifiedTransfer.verified()).isTrue();
        assertThat(verifiedTransfer.verifiedByName()).isEqualTo("Jordan Accountant");
        assertThat(verifiedTransfer.verifiedAt()).isNotNull();
        assertThat(verifiedTransfer.transferEvidenceRef()).contains("District 82015");

        // Re-sync preserves verified auditor outcome and does not reset verified flag.
        gadService.syncCohortsFromEnrollments(ds, registrarId, currentSchoolYearId);
        GadCohortRowView reloadedTransfer = findByStudent(
                gadService.listCohorts(ds, currentSchoolYearId, 2028), studentTransferId);
        assertThat(reloadedTransfer.verified()).isTrue();
        assertThat(reloadedTransfer.transferEvidenceRef()).contains("District 82015");

        try (Connection conn = ds.getConnection()) {
            assertAuditPresent(conn, "cepi_gad_cohorts", transferRow.id(), pupilAccountantId);
        }

        // Assemble GadSubmission directly via CepiGadCohortService.
        GadSubmission submission = gadService.assembleGadSubmission(ds, currentSchoolYearId);
        assertThat(submission.districtCode()).isEqualTo("39010");
        assertThat(submission.schoolYear()).isEqualTo("2026-2027");
        assertThat(submission.records()).hasSize(4);
        assertThat(submission.records()).anySatisfy(r -> {
            assertThat(r.uic()).isEqualTo("5102938477");
            assertThat(r.cohortYear()).isEqualTo(2026);
            assertThat(r.outcome()).isEqualTo("on_track");
        });
    }

    @Test
    @Order(3)
    void sisQueryIsDeniedBaseTablesAndScopedOnGadCohortAndCollectionSummaryViews() {
        // Explicit DENY (SQL error 229) on all 3 new base tables.
        for (String table : List.of(
                "dbo.cepi_uic_requests",
                "dbo.cepi_gad_cohorts",
                "dbo.count_day_worksheets")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(tenant, adminId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on " + table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on " + table).isEqualTo(PERMISSION_DENIED);
        }

        // Authorized roles see count-only aggregates on reporting_cepi.gad_cohort_summary_v (zero student PII).
        SisQueryResult pupilRes = RUNNER.queryAsUser(
                tenant, pupilAccountantId,
                "SELECT * FROM reporting_cepi.gad_cohort_summary_v ORDER BY cohort_year ASC",
                TIMEOUT);
        assertThat(pupilRes.columns()).containsExactly(
                "school_year_id", "school_year_name", "cohort_year", "cohort_outcome",
                "student_count", "verified_count", "unverified_count");
        assertThat(pupilRes.columns()).doesNotContain(
                "student_id", "uic", "first_name", "last_name", "transfer_evidence_ref", "notes");
        assertThat(pupilRes.rows()).hasSize(4);

        Map<String, Object> transferSummary = pupilRes.rows().stream()
                .filter(r -> ((Number) r.get("cohort_year")).intValue() == 2028)
                .findFirst()
                .orElseThrow();
        assertThat(transferSummary.get("cohort_outcome")).isEqualTo("transfer_verified");
        assertThat(((Number) transferSummary.get("student_count")).intValue()).isEqualTo(1);
        assertThat(((Number) transferSummary.get("verified_count")).intValue()).isEqualTo(1);
        assertThat(((Number) transferSummary.get("unverified_count")).intValue()).isZero();

        SisQueryResult spedRes = RUNNER.queryAsUser(
                tenant, spedDirectorId,
                "SELECT cohort_year, student_count FROM reporting_cepi.gad_cohort_summary_v",
                TIMEOUT);
        assertThat(spedRes.rows()).hasSize(4);

        // Unauthorized role (teacher) receives zero rows (fail-closed).
        SisQueryResult teacherGadRes = RUNNER.queryAsUser(
                tenant, teacherId,
                "SELECT * FROM reporting_cepi.gad_cohort_summary_v",
                TIMEOUT);
        assertThat(teacherGadRes.rows()).isEmpty();

        // Refreshed reporting_cepi.collection_summary_v includes schema_version for authorized users.
        SisQueryResult colSummaryRes = RUNNER.queryAsUser(
                tenant, pupilAccountantId,
                "SELECT run_id, collection_type, schema_version FROM reporting_cepi.collection_summary_v",
                TIMEOUT);
        assertThat(colSummaryRes.columns()).contains("schema_version");
        assertThat(colSummaryRes.rows()).isNotEmpty();
        assertThat(colSummaryRes.rows().getFirst().get("schema_version")).isEqualTo("2026-2027");
    }

    @Test
    @Order(4)
    void workbenchGeneratesAndValidatesEarlyRosterAndGadRunsWithSchemaVersion20262027() throws SQLException {
        // Sync EEM entities so EEM cross-checks pass cleanly for both buildings.
        int eemSynced = workbenchService.syncEemEntitiesFromSchools(ds, registrarId);
        assertThat(eemSynced).isEqualTo(3);
        workbenchService.upsertEemEntity(ds, registrarId, new UpsertEemEntityRequest(
                "05120", "Valley Central High School", "school_building", "39010", schoolHighId, "09-12", true));
        workbenchService.upsertEemEntity(ds, registrarId, new UpsertEemEntityRequest(
                "05121", "Oakridge Elementary School", "school_building", "39010", schoolElemId, "00-05", true));

        // 1. Early Roster run covers all 5 active non-merged students (high + elem), passes XSD, excludes Tier-3.
        CollectionRunDetail earlyRosterRun = workbenchService.generateAndValidateRun(
                ds, pupilAccountantId, "early_roster", "Fall 2026 Early Roster");
        assertThat(earlyRosterRun.run().collectionType()).isEqualTo("early_roster");
        assertThat(earlyRosterRun.run().recordCount()).isEqualTo(5);
        assertThat(earlyRosterRun.run().openErrorCount()).isZero();
        assertThat(earlyRosterRun.run().xmlVerified()).isTrue();
        assertThat(earlyRosterRun.run().status()).isEqualTo("validated");
        assertThat(earlyRosterRun.run().xmlSha256Hex()).matches("^[0-9a-f]{64}$");

        CepiXmlDownload earlyRosterXml = workbenchService.downloadRunXml(ds, adminId, earlyRosterRun.run().id());
        assertThat(earlyRosterXml.verified()).isTrue();
        assertThat(earlyRosterXml.xmlContent())
                .contains("39010")
                .contains("05120")
                .contains("05121")
                .contains("3102938475")
                .contains("7102938479")
                .doesNotContain("V83-MERGED")
                .doesNotContain(SENTINEL_TIER3);

        // 2. GAD run covers all 4 high-school cohort rows, passes XSD, excludes Tier-3 & elementary students.
        CollectionRunDetail gadRun = workbenchService.generateAndValidateRun(
                ds, pupilAccountantId, "gad", "SY 2026-27 GAD Submission");
        assertThat(gadRun.run().collectionType()).isEqualTo("gad");
        assertThat(gadRun.run().recordCount()).isEqualTo(4);
        assertThat(gadRun.run().openErrorCount()).isZero();
        assertThat(gadRun.run().xmlVerified()).isTrue();
        assertThat(gadRun.run().status()).isEqualTo("validated");
        assertThat(gadRun.run().xmlSha256Hex()).matches("^[0-9a-f]{64}$");

        CepiXmlDownload gadXml = workbenchService.downloadRunXml(ds, adminId, gadRun.run().id());
        assertThat(gadXml.verified()).isTrue();
        assertThat(gadXml.xmlContent())
                .contains("39010")
                .contains("3102938475")
                .contains("5102938477")
                .contains("2026")
                .contains("2027")
                .doesNotContain("7102938479")
                .doesNotContain("V83-MERGED")
                .doesNotContain(SENTINEL_TIER3);

        // Both runs persisted schema_version = '2026-2027'.
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT schema_version FROM dbo.cepi_collection_runs WHERE id IN (?, ?)")) {
            ps.setLong(1, earlyRosterRun.run().id());
            ps.setLong(2, gadRun.run().id());
            try (ResultSet rs = ps.executeQuery()) {
                int count = 0;
                while (rs.next()) {
                    assertThat(rs.getString("schema_version")).isEqualTo("2026-2027");
                    count++;
                }
                assertThat(count).isEqualTo(2);
            }
        }
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private static GadCohortRowView findByStudent(List<GadCohortRowView> rows, long studentId) {
        return rows.stream()
                .filter(r -> r.studentId() == studentId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing GAD cohort row for student " + studentId));
    }

    private static void assertAuditPresent(Connection conn, String tableName, long recordId, long expectedActor)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = ? AND record_id = ? AND actor_user_id = ?
                """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, expectedActor);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).as("audit rows for " + tableName).isGreaterThanOrEqualTo(1);
            }
        }
    }

    private static int sqlErrorCode(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx) {
                return sqlEx.getErrorCode();
            }
            cur = cur.getCause();
        }
        return -1;
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                """).params(userId, schoolId, roleKey).update();
        return userId;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static long insertOn(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }
}
