package org.hydrogen.domain.pbis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariDataSource;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.crdc.CrdcAccessService;
import org.hydrogen.domain.crdc.CrdcCrossTabEngine;
import org.hydrogen.domain.crdc.CrdcCsvPackExporter;
import org.hydrogen.domain.crdc.CrdcModels.CreateCrdcRunRequest;
import org.hydrogen.domain.crdc.CrdcModels.CrdcAccessDeniedException;
import org.hydrogen.domain.crdc.CrdcModels.CrdcCrossTabPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcExportPack;
import org.hydrogen.domain.crdc.CrdcModels.CrdcImmutableRunException;
import org.hydrogen.domain.crdc.CrdcModels.CrdcMetricTable;
import org.hydrogen.domain.crdc.CrdcModels.CrdcModule;
import org.hydrogen.domain.crdc.CrdcModels.CrdcRunDetail;
import org.hydrogen.domain.crdc.CrdcModels.DemographicStratum;
import org.hydrogen.domain.crdc.CrdcModels.FederalRaceEthnicity;
import org.hydrogen.domain.crdc.CrdcModels.FederalSex;
import org.hydrogen.domain.crdc.CrdcModels.MatrixSuppressionResult;
import org.hydrogen.domain.crdc.CrdcModels.SuppressionStatus;
import org.hydrogen.domain.crdc.CrdcSubmissionService;
import org.hydrogen.domain.crdc.CrdcSuppressionEngine;
import org.hydrogen.domain.pbis.PbisModels.AwardPointsRequest;
import org.hydrogen.domain.pbis.PbisModels.BatchAwardRequest;
import org.hydrogen.domain.pbis.PbisModels.BatchAwardResult;
import org.hydrogen.domain.pbis.PbisModels.CicoCheckinRow;
import org.hydrogen.domain.pbis.PbisModels.CicoMtssPlanSummary;
import org.hydrogen.domain.pbis.PbisModels.CicoPeriodScore;
import org.hydrogen.domain.pbis.PbisModels.CicoTenDayTrend;
import org.hydrogen.domain.pbis.PbisModels.ExpectationRow;
import org.hydrogen.domain.pbis.PbisModels.PointLedgerEntry;
import org.hydrogen.domain.pbis.PbisModels.RedeemStoreItemRequest;
import org.hydrogen.domain.pbis.PbisModels.RedemptionResult;
import org.hydrogen.domain.pbis.PbisModels.SaveCicoCheckinRequest;
import org.hydrogen.domain.pbis.PbisModels.SaveExpectationRequest;
import org.hydrogen.domain.pbis.PbisModels.SaveStoreItemRequest;
import org.hydrogen.domain.pbis.PbisModels.SchoolEquityReport;
import org.hydrogen.domain.pbis.PbisModels.StoreItemRow;
import org.hydrogen.domain.pbis.PbisModels.SubgroupEquityRow;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server 2022 domain verification for {@code V091__pbis_cico_and_biennial_crdc.sql},
 * PBIS Points/Store/CICO/Equity services, and Biennial Federal CRDC cross-tabulation, suppression,
 * immutability, and deterministic SHA-256 ZIP export.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PbisAndCrdcLiveSqlTest {

    private static final int SQL_ERROR_PERMISSION_DENIED = 229;
    private static final int SQL_ERROR_LEDGER_IMMUTABLE = 52091;
    private static final int SQL_ERROR_CRDC_FINALIZED_IMMUTABLE = 52092;
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(30);
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-10-15T15:00:00Z"), ZoneOffset.UTC);

    private static final SisQueryRunner SIS_QUERY = new SisQueryRunner();

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static PbisAccessService pbisAccess;
    private static PbisService pbisService;
    private static PbisCicoService cicoService;
    private static PbisEquityService equityService;

    private static CrdcAccessService crdcAccess;
    private static CrdcCrossTabEngine crdcCrossTabEngine;
    private static CrdcSuppressionEngine crdcSuppressionEngine;
    private static CrdcCsvPackExporter crdcPackExporter;
    private static CrdcSubmissionService crdcSubmissionService;

    private static long districtId;
    private static long schoolA;
    private static long schoolB;
    private static long schoolYearId;
    private static long termId;

    private static long districtAdmin;
    private static long schoolAdminA;
    private static long teacherA;
    private static long itTechNoAccess;

    private static long studentHispMaleIdea;
    private static long studentBlackFemaleEl;
    private static long studentWhite504;
    private static long studentAsianFemale;
    private static long studentSchoolB;

    private static long behaviorCicoPlanId;
    private static long mathMtssPlanId;

    private static long expectationSafeId;
    private static long ledgerEntryId;
    private static long finalizedCrdcRunId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("t207_pbis_crdc");
        tenant = new TenantDescriptor(
                "pbis-crdc",
                "Cedar Creek Public Schools",
                Set.of("pbis-crdc.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(12);
        jdbc = JdbcClient.create(ds);

        AppLockService appLocks = new AppLockService();
        pbisAccess = new PbisAccessService(new StudentScopeService());
        pbisService = new PbisService(pbisAccess, appLocks, FIXED_CLOCK);
        cicoService = new PbisCicoService(pbisAccess, appLocks, FIXED_CLOCK);
        equityService = new PbisEquityService(pbisAccess);

        crdcAccess = new CrdcAccessService();
        crdcCrossTabEngine = new CrdcCrossTabEngine();
        crdcSuppressionEngine = new CrdcSuppressionEngine();
        crdcPackExporter = new CrdcCsvPackExporter();
        crdcSubmissionService = new CrdcSubmissionService(
                crdcAccess, crdcCrossTabEngine, crdcSuppressionEngine, crdcPackExporter, FIXED_CLOCK);

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) "
                        + "VALUES (N'pbis-crdc', N'Cedar Creek Public Schools', N'41050')");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) "
                        + "VALUES (" + districtId + ", N'Cedar High School', N'09101')");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) "
                        + "VALUES (" + districtId + ", N'Birch Middle School', N'09102')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        termId = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) "
                        + "VALUES (" + schoolYearId + ", N'Full Year', '2026-08-25', '2027-06-15')");

        districtAdmin = createUserWithRole("dadmin@pbis.test", "Jordan DistrictAdmin", "district_admin", null);
        schoolAdminA = createUserWithRole("sadmin@pbis.test", "Taylor Principal", "school_admin", schoolA);
        teacherA = createUserWithRole("teacher@pbis.test", "Morgan Teacher", "teacher", schoolA);
        itTechNoAccess = createUserWithRole("ittech@pbis.test", "Casey Tech", "it_technician", schoolA);

        // Seed diverse cohort across race/ethnicity, sex, IDEA, EL, and Section 504.
        studentHispMaleIdea = enrollStudent(
                schoolA, "PC-101", "Mateo", "Cruz", "10", "M",
                "{\"hispanic_latino\":true,\"race_ethnicity\":\"HI\"}");
        studentBlackFemaleEl = enrollStudent(
                schoolA, "PC-102", "Nia", "Brooks", "11", "F",
                "{\"race_ethnicity\":\"BL\"}");
        studentWhite504 = enrollStudent(
                schoolA, "PC-103", "Owen", "Miller", "12", "X",
                "{\"race_ethnicity\":\"WH\"}");
        studentAsianFemale = enrollStudent(
                schoolA, "PC-104", "Lina", "Park", "11", "F",
                "{\"race_ethnicity\":\"AS\"}");
        studentSchoolB = enrollStudent(
                schoolB, "PC-201", "Caleb", "Reed", "07", "M",
                "{\"race_ethnicity\":\"WH\"}");

        // Special program flags: IDEA (IEP), Section 504, and active EL.
        insert("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, created_by_user_id) "
                + "VALUES (" + studentHispMaleIdea + ", " + schoolA + ", N'iep', N'active', '2026-09-01', " + districtAdmin + ")");
        insert("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, effective_on, created_by_user_id) "
                + "VALUES (" + studentWhite504 + ", " + schoolA + ", N'plan_504', N'active', '2026-09-01', " + districtAdmin + ")");
        insert("INSERT INTO dbo.student_el_profiles (student_id, school_id, home_language_code, primary_language_code, el_status) "
                + "VALUES (" + studentBlackFemaleEl + ", " + schoolA + ", N'fr', N'fr', N'active_el')");

        // V030 MTSS plans: one behavior_cico (valid CICO link) and one math (must be rejected for CICO).
        behaviorCicoPlanId = insert("""
                INSERT INTO dbo.mtss_intervention_plans (
                    student_id, school_id, school_year_id, tier, domain, status,
                    goal_statement, strategy_summary, metric_name, metric_unit,
                    baseline_score, target_score, starts_on, lead_user_id
                ) VALUES (
                    %d, %d, %d, N'tier_2', N'behavior_cico', N'active',
                    N'Meet 80%% daily CICO behavioral goal 4 out of 5 days.',
                    N'AM check-in, teacher period ratings, PM debrief.',
                    N'Daily CICO Percentage', N'percent', 62.00, 80.00, '2026-09-05', %d
                )
                """.formatted(studentHispMaleIdea, schoolA, schoolYearId, schoolAdminA));
        mathMtssPlanId = insert("""
                INSERT INTO dbo.mtss_intervention_plans (
                    student_id, school_id, school_year_id, tier, domain, status,
                    goal_statement, strategy_summary, metric_name, metric_unit,
                    baseline_score, target_score, starts_on, lead_user_id
                ) VALUES (
                    %d, %d, %d, N'tier_2', N'math', N'active',
                    N'Increase algebra fluency.',
                    N'Small-group math tutoring.',
                    N'Algebra Score', N'percent', 55.00, 75.00, '2026-09-05', %d
                )
                """.formatted(studentHispMaleIdea, schoolA, schoolYearId, schoolAdminA));

        // Module 2 (AP / IB / Dual Enrollment) courses + schedules.
        long apCourse = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, gpa_weight_tier) "
                        + "VALUES (" + districtId + ", " + schoolA + ", N'APCALC', N'AP Calculus AB', 1.00, N'advanced_placement')");
        long ibCourse = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, gpa_weight_tier) "
                        + "VALUES (" + districtId + ", " + schoolA + ", N'IBBIO', N'IB Biology HL', 1.00, N'ib')");
        long dualCourse = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits, gpa_weight_tier) "
                        + "VALUES (" + districtId + ", " + schoolA + ", N'DE101', N'College Composition', 1.00, N'dual_enrollment')");

        long apSec = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                        + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolA + ", " + apCourse + ", N'01', N'201', 1)");
        long ibSec = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                        + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolA + ", " + ibCourse + ", N'01', N'202', 1)");
        long dualSec = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                        + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolA + ", " + dualCourse + ", N'01', N'203', 1)");

        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentAsianFemale, apSec).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentBlackFemaleEl, ibSec).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentWhite504, dualSec).update();

        // Module 3 (Chronic Absenteeism): studentHispMaleIdea has 16 absent days out of 20 membership days (>= 15 and >= 10%).
        LocalDate baseDay = LocalDate.of(2026, 9, 1);
        for (int i = 0; i < 20; i++) {
            String status = i < 16 ? "absent_unexcused" : "present";
            jdbc.sql("""
                    INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio)
                    VALUES (?, ?, ?, ?, ?, 360, ?)
                    """)
                    .params(studentHispMaleIdea, schoolA, java.sql.Date.valueOf(baseDay.plusDays(i)), status,
                            i < 16 ? 0 : 360, i < 16 ? BigDecimal.ZERO : BigDecimal.ONE)
                    .update();
        }
        // studentBlackFemaleEl has 2 absent days out of 10 membership days (20% >= 10%, < 15 days).
        for (int i = 0; i < 10; i++) {
            String status = i < 2 ? "absent_excused" : "present";
            jdbc.sql("""
                    INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio)
                    VALUES (?, ?, ?, ?, ?, 360, ?)
                    """)
                    .params(studentBlackFemaleEl, schoolA, java.sql.Date.valueOf(baseDay.plusDays(i)), status,
                            i < 2 ? 0 : 360, i < 2 ? BigDecimal.ZERO : BigDecimal.ONE)
                    .update();
        }

        // Module 4 (V014 Discipline): single ISS, multiple ISS, single OSS, multiple OSS, expulsion, law enforcement referral.
        long inc1 = insert("""
                INSERT INTO dbo.discipline_incidents (
                    school_id, school_year_id, incident_number, occurred_on, location_code,
                    behavior_code, severity, summary, reported_by_user_id
                ) VALUES (
                    %d, %d, N'INC-26-001', '2026-09-18', N'hallway',
                    N'disruption', N'major', N'Hallway disruption incident', %d
                )
                """.formatted(schoolA, schoolYearId, teacherA));
        long inc2 = insert("""
                INSERT INTO dbo.discipline_incidents (
                    school_id, school_year_id, incident_number, occurred_on, location_code,
                    behavior_code, severity, summary, reported_by_user_id
                ) VALUES (
                    %d, %d, N'INC-26-002', '2026-10-02', N'classroom',
                    N'fighting', N'safety_critical', N'Altercation incident', %d
                )
                """.formatted(schoolA, schoolYearId, schoolAdminA));

        insert("INSERT INTO dbo.discipline_participants (incident_id, student_id, role) VALUES (" + inc1 + ", " + studentHispMaleIdea + ", N'offender')");
        insert("INSERT INTO dbo.discipline_participants (incident_id, student_id, role) VALUES (" + inc2 + ", " + studentHispMaleIdea + ", N'offender')");
        insert("INSERT INTO dbo.discipline_participants (incident_id, student_id, role) VALUES (" + inc1 + ", " + studentWhite504 + ", N'offender')");

        // studentHispMaleIdea -> 2 ISS (multiple ISS) + 1 OSS (single OSS) + 1 law_enforcement_referral
        insert("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, decided_by_user_id) "
                + "VALUES (" + inc1 + ", " + studentHispMaleIdea + ", N'in_school_suspension', 1.00, " + schoolAdminA + ")");
        insert("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, decided_by_user_id) "
                + "VALUES (" + inc2 + ", " + studentHispMaleIdea + ", N'in_school_suspension', 1.00, " + schoolAdminA + ")");
        insert("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, decided_by_user_id) "
                + "VALUES (" + inc2 + ", " + studentHispMaleIdea + ", N'out_of_school_suspension', 2.00, " + schoolAdminA + ")");
        insert("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, decided_by_user_id) "
                + "VALUES (" + inc2 + ", " + studentHispMaleIdea + ", N'law_enforcement_referral', 0.00, " + schoolAdminA + ")");
        // studentWhite504 -> 1 ISS (single ISS) + 2 OSS (multiple OSS) + 1 expulsion_hearing
        insert("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, decided_by_user_id) "
                + "VALUES (" + inc1 + ", " + studentWhite504 + ", N'in_school_suspension', 1.00, " + schoolAdminA + ")");
        insert("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, decided_by_user_id) "
                + "VALUES (" + inc1 + ", " + studentWhite504 + ", N'out_of_school_suspension', 3.00, " + schoolAdminA + ")");
        insert("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, decided_by_user_id) "
                + "VALUES (" + inc2 + ", " + studentWhite504 + ", N'out_of_school_suspension', 2.00, " + schoolAdminA + ")");
        insert("INSERT INTO dbo.discipline_actions (incident_id, student_id, action_type, removal_days, decided_by_user_id) "
                + "VALUES (" + inc2 + ", " + studentWhite504 + ", N'expulsion_hearing', 10.00, " + schoolAdminA + ")");

        // Module 5 (V068 Seclusion & Restraint): emergency seclusion + emergency restraint + mechanical/prone flags.
        insert("""
                INSERT INTO dbo.seclusion_restraint_events (
                    student_id, school_id, discipline_incident_id, event_kind,
                    occurred_at, ended_at, duration_minutes,
                    prohibited_practice_flagged, prohibited_practice_kind,
                    continuous_observation_verified, observer_user_id,
                    emergency_justification, written_report_due_on, recorded_by_user_id
                ) VALUES (
                    %d, %d, %d, N'emergency_seclusion',
                    '2026-10-02T14:00:00', '2026-10-02T14:12:00', 12,
                    0, NULL, 1, %d,
                    N'Immediate risk of physical harm to self or others.', '2026-10-03', %d
                )
                """.formatted(studentHispMaleIdea, schoolA, inc2, schoolAdminA, schoolAdminA));
        insert("""
                INSERT INTO dbo.seclusion_restraint_events (
                    student_id, school_id, discipline_incident_id, event_kind,
                    occurred_at, ended_at, duration_minutes,
                    prohibited_practice_flagged, prohibited_practice_kind,
                    continuous_observation_verified, observer_user_id,
                    emergency_justification, written_report_due_on, recorded_by_user_id
                ) VALUES (
                    %d, %d, %d, N'emergency_restraint',
                    '2026-10-03T10:00:00', '2026-10-03T10:05:00', 5,
                    1, N'mechanical', 1, %d,
                    N'Flagged for prohibited practice compliance review.', '2026-10-04', %d
                )
                """.formatted(studentHispMaleIdea, schoolA, inc2, schoolAdminA, schoolAdminA));
        insert("""
                INSERT INTO dbo.seclusion_restraint_events (
                    student_id, school_id, discipline_incident_id, event_kind,
                    occurred_at, ended_at, duration_minutes,
                    prohibited_practice_flagged, prohibited_practice_kind,
                    continuous_observation_verified, observer_user_id,
                    emergency_justification, written_report_due_on, recorded_by_user_id
                ) VALUES (
                    %d, %d, NULL, N'emergency_restraint',
                    '2026-10-04T11:00:00', '2026-10-04T11:04:00', 4,
                    1, N'prone', 1, %d,
                    N'Flagged for prohibited prone restraint review.', '2026-10-05', %d
                )
                """.formatted(studentWhite504, schoolA, schoolAdminA, schoolAdminA));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void v091MigrationSchemaInvariantsAndDualSeededPermissions3110To3140() throws SQLException {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // All 5 base tables exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'pbis_expectations',
                          N'pbis_store_items',
                          N'pbis_point_ledger',
                          N'pbis_cico_checkins',
                          N'crdc_submission_runs'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(5);
            }

            // Zero FLOAT/REAL columns across all 5 tables.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS c
                    JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                    WHERE c.object_id IN (
                        OBJECT_ID(N'dbo.pbis_expectations'),
                        OBJECT_ID(N'dbo.pbis_store_items'),
                        OBJECT_ID(N'dbo.pbis_point_ledger'),
                        OBJECT_ID(N'dbo.pbis_cico_checkins'),
                        OBJECT_ID(N'dbo.crdc_submission_runs')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // Zero ON DELETE CASCADE / SET NULL across all 5 tables.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.pbis_expectations'),
                        OBJECT_ID(N'dbo.pbis_store_items'),
                        OBJECT_ID(N'dbo.pbis_point_ledger'),
                        OBJECT_ID(N'dbo.pbis_cico_checkins'),
                        OBJECT_ID(N'dbo.crdc_submission_runs')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // Zero RLS security policies.
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }

        // Permissions 3110..3140 dual-seeded in dbo.permissions AND dbo.role_permissions.
        List<String> seededPerms = jdbc.sql("""
                        SELECT permission_key + N':' + CAST(sort_order AS NVARCHAR(10)) + N':' + CAST(sensitive AS NVARCHAR(2))
                        FROM dbo.permissions
                        WHERE sort_order BETWEEN 3110 AND 3140
                        ORDER BY sort_order ASC
                        """)
                .query(String.class)
                .list();
        assertThat(seededPerms).containsExactly(
                "pbis.award:3110:0",
                "pbis.manage:3120:0",
                "crdc.view:3130:0",
                "crdc.manage:3140:1");

        for (String key : List.of("pbis.award", "pbis.manage", "crdc.view", "crdc.manage")) {
            Integer grants = jdbc.sql("""
                            SELECT COUNT(*)
                            FROM dbo.role_permissions
                            WHERE permission_key COLLATE DATABASE_DEFAULT = ?
                            """)
                    .param(key)
                    .query(Integer.class)
                    .single();
            assertThat(grants).as("dbo.role_permissions grants for %s", key).isGreaterThanOrEqualTo(3);
        }
    }

    @Test
    @Order(2)
    void pbisAwardsAtomicStoreRedemptionsAndAppendOnlyLedgerThrow52091() {
        ExpectationRow safe = pbisService.createExpectation(ds, schoolAdminA, new SaveExpectationRequest(
                schoolA, "SAFE", "Be Safe", "Keep hands and feet to self", 5, "blue", 10, true));
        expectationSafeId = safe.id();
        ExpectationRow respect = pbisService.createExpectation(ds, schoolAdminA, new SaveExpectationRequest(
                schoolA, "RESPECT", "Be Respectful", "Listen to peers and staff", 3, "emerald", 20, true));

        // 1-tap award & batch award.
        PointLedgerEntry singleEarn = pbisService.awardPoints(ds, teacherA, new AwardPointsRequest(
                schoolA, schoolYearId, studentHispMaleIdea, safe.id(), null, "classroom", "Helped lab partner"));
        ledgerEntryId = singleEarn.id();
        assertThat(singleEarn.pointsDelta()).isEqualTo(5);

        BatchAwardResult batch = pbisService.awardBatchPoints(ds, teacherA, new BatchAwardRequest(
                schoolA, schoolYearId,
                List.of(studentHispMaleIdea, studentBlackFemaleEl, studentAsianFemale),
                respect.id(), 4, "hallway", "Smooth transition"));
        assertThat(batch.awardedCount()).isEqualTo(3);
        assertThat(batch.totalPointsAwarded()).isEqualTo(12);
        assertThat(pbisService.getStudentBalance(ds, teacherA, schoolA, schoolYearId, studentHispMaleIdea))
                .isEqualTo(9);

        // Atomic store item with finite stock = 1 and cost = 6.
        StoreItemRow hoodiePass = pbisService.createStoreItem(ds, schoolAdminA, new SaveStoreItemRequest(
                schoolA, "Front-of-Line Lunch Pass", "privilege", "Skip the line once", 6, 1, true));
        StoreItemRow expensivePass = pbisService.createStoreItem(ds, schoolAdminA, new SaveStoreItemRequest(
                schoolA, "Principal Shadow Day", "event", "Full day pass", 50, null, true));

        // Insufficient balance rejected atomically.
        assertThatThrownBy(() -> pbisService.redeemStoreItem(ds, teacherA, new RedeemStoreItemRequest(
                schoolA, schoolYearId, studentHispMaleIdea, expensivePass.id(), "Too costly")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Insufficient PBIS point balance");
        assertThat(pbisService.getStudentBalance(ds, teacherA, schoolA, schoolYearId, studentHispMaleIdea))
                .isEqualTo(9);

        // Valid redemption succeeds, decrements balance (9 -> 3) and finite stock (1 -> 0).
        RedemptionResult redeemed = pbisService.redeemStoreItem(ds, teacherA, new RedeemStoreItemRequest(
                schoolA, schoolYearId, studentHispMaleIdea, hoodiePass.id(), "Redeemed at lunch"));
        assertThat(redeemed.remainingBalance()).isEqualTo(3);
        assertThat(redeemed.remainingStockQty()).isEqualTo(0);
        assertThat(redeemed.ledgerEntry().pointsDelta()).isEqualTo(-6);

        // Out-of-stock redemption rejected atomically.
        assertThatThrownBy(() -> pbisService.redeemStoreItem(ds, teacherA, new RedeemStoreItemRequest(
                schoolA, schoolYearId, studentBlackFemaleEl, hoodiePass.id(), "No stock left")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("out of stock");

        // Append-only THROW 52091 on UPDATE and DELETE of dbo.pbis_point_ledger.
        Throwable updateErr = catchThrowableOfType(
                () -> execute("UPDATE dbo.pbis_point_ledger SET points_delta = 99 WHERE id = " + ledgerEntryId),
                SQLException.class);
        assertThat(sqlErrorCode(updateErr)).as("THROW 52091 on ledger UPDATE").isEqualTo(SQL_ERROR_LEDGER_IMMUTABLE);

        Throwable deleteErr = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.pbis_point_ledger WHERE id = " + ledgerEntryId),
                SQLException.class);
        assertThat(sqlErrorCode(deleteErr)).as("THROW 52091 on ledger DELETE").isEqualTo(SQL_ERROR_LEDGER_IMMUTABLE);

        // Reversal appends an offsetting adjustment row and restores stock (0 -> 1).
        PointLedgerEntry reversal = pbisService.reverseLedgerEntry(
                ds, schoolAdminA, redeemed.ledgerEntry().id(), "Student changed mind");
        assertThat(reversal.entryType()).isEqualTo("adjustment");
        assertThat(reversal.pointsDelta()).isEqualTo(6);
        assertThat(reversal.reversedLedgerId()).isEqualTo(redeemed.ledgerEntry().id());
        assertThat(pbisService.getStudentBalance(ds, teacherA, schoolA, schoolYearId, studentHispMaleIdea))
                .isEqualTo(9);

        // Equity analytics computes exact DECIMAL(7,4) PBIS vs V014 discipline rates and risk ratios.
        SchoolEquityReport equity = equityService.computeSchoolEquityReport(ds, schoolAdminA, schoolA, schoolYearId);
        assertThat(equity.totalEnrolledStudents()).isEqualTo(4);
        assertThat(equity.totalPbisAwardedStudents()).isEqualTo(3);
        assertThat(equity.totalDisciplineReferredStudents()).isEqualTo(2);
        assertThat(equity.schoolPbisAwardRate()).isEqualByComparingTo("0.7500");
        assertThat(equity.schoolDisciplineReferralRate()).isEqualByComparingTo("0.5000");
        SubgroupEquityRow ideaRow = equity.byProgram().stream()
                .filter(r -> "idea".equals(r.subgroupCode()))
                .findFirst()
                .orElseThrow();
        assertThat(ideaRow.enrolledStudents()).isEqualTo(1);
        assertThat(ideaRow.disciplineReferredStudents()).isEqualTo(1);
        assertThat(ideaRow.disciplineRiskRatio()).isEqualByComparingTo("3.0000");
    }

    @Test
    @Order(3)
    void cicoCheckinsEnforceExactDecimal52GoalMathAndV030BehaviorCicoPlanLink() {
        // Non-behavior_cico MTSS plan (domain = 'math') is rejected.
        assertThatThrownBy(() -> cicoService.saveDailyCheckin(ds, teacherA, new SaveCicoCheckinRequest(
                schoolA, schoolYearId, studentHispMaleIdea, mathMtssPlanId,
                LocalDate.of(2026, 10, 12), new BigDecimal("80.00"),
                Instant.parse("2026-10-12T12:00:00Z"), Instant.parse("2026-10-12T19:00:00Z"),
                List.of(new CicoPeriodScore("P1", 2, 2, null)), null, "Invalid plan")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("behavior_cico");

        // V030 behavior_cico plan lookup finds the active plan.
        List<CicoMtssPlanSummary> plans = cicoService.listActiveCicoMtssPlans(ds, teacherA, schoolA, schoolYearId);
        assertThat(plans).extracting(CicoMtssPlanSummary::planId).contains(behaviorCicoPlanId);

        // Day 1: AM check-in linked to behavior_cico plan + PM check-out 5/6 = 83.33% >= 80.00% -> goalMet = true.
        LocalDate day1 = LocalDate.of(2026, 10, 13);
        cicoService.recordMorningCheckin(
                ds, teacherA, schoolA, schoolYearId, studentHispMaleIdea, day1, behaviorCicoPlanId, new BigDecimal("80.00"));
        CicoCheckinRow d1 = cicoService.recordAfternoonCheckout(
                ds, teacherA, schoolA, schoolYearId, studentHispMaleIdea, day1,
                List.of(
                        new CicoPeriodScore("Period 1", 2, 2, "Great start"),
                        new CicoPeriodScore("Period 2", 2, 2, null),
                        new CicoPeriodScore("Period 3", 1, 2, "Needed reminder")),
                new BigDecimal("80.00"), day1, "Strong afternoon");
        assertThat(d1.mtssPlanId()).isEqualTo(behaviorCicoPlanId);
        assertThat(d1.pointsEarned()).isEqualTo(5);
        assertThat(d1.pointsPossible()).isEqualTo(6);
        assertThat(d1.achievedPct()).isEqualByComparingTo("83.33");
        assertThat(d1.goalMet()).isTrue();

        // Day 2: 4/6 = 66.67% < 80.00% -> goalMet = false.
        LocalDate day2 = LocalDate.of(2026, 10, 14);
        CicoCheckinRow d2 = cicoService.saveDailyCheckin(ds, teacherA, new SaveCicoCheckinRequest(
                schoolA, schoolYearId, studentHispMaleIdea, behaviorCicoPlanId, day2, new BigDecimal("80.00"),
                Instant.parse("2026-10-14T12:00:00Z"), Instant.parse("2026-10-14T19:00:00Z"),
                List.of(
                        new CicoPeriodScore("Period 1", 1, 2, null),
                        new CicoPeriodScore("Period 2", 2, 2, null),
                        new CicoPeriodScore("Period 3", 1, 2, null)),
                null, null));
        assertThat(d2.achievedPct()).isEqualByComparingTo("66.67");
        assertThat(d2.goalMet()).isFalse();

        // Day 3: exact boundary 4/5 = 80.00% >= 80.00% -> goalMet = true.
        LocalDate day3 = LocalDate.of(2026, 10, 15);
        CicoCheckinRow d3 = cicoService.saveDailyCheckin(ds, teacherA, new SaveCicoCheckinRequest(
                schoolA, schoolYearId, studentHispMaleIdea, behaviorCicoPlanId, day3, new BigDecimal("80.00"),
                Instant.parse("2026-10-15T12:00:00Z"), Instant.parse("2026-10-15T19:00:00Z"),
                List.of(
                        new CicoPeriodScore("Period 1", 2, 2, null),
                        new CicoPeriodScore("Period 2", 2, 3, null)),
                null, null));
        assertThat(d3.achievedPct()).isEqualByComparingTo("80.00");
        assertThat(d3.goalMet()).isTrue();

        // 10-day trend rollup: 3 days, 2 met (66.67%), avg = (83.33 + 66.67 + 80.00) / 3 = 76.67%.
        CicoTenDayTrend trend = cicoService.getTenDayTrend(ds, teacherA, schoolA, schoolYearId, studentHispMaleIdea, day3);
        assertThat(trend.activeMtssPlanId()).isEqualTo(behaviorCicoPlanId);
        assertThat(trend.daysRecorded()).isEqualTo(3);
        assertThat(trend.daysGoalMet()).isEqualTo(2);
        assertThat(trend.averagePct()).isEqualByComparingTo("76.67");
        assertThat(trend.goalMetRatePct()).isEqualByComparingTo("66.67");
    }

    @Test
    @Order(4)
    void sisQueryIsDeniedAll5BaseTablesAndScopedOnPbisEquitySummaryView() {
        for (String table : List.of(
                "dbo.pbis_expectations",
                "dbo.pbis_store_items",
                "dbo.pbis_point_ledger",
                "dbo.pbis_cico_checkins",
                "dbo.crdc_submission_runs")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> SIS_QUERY.queryAsUser(tenant, districtAdmin, "SELECT TOP (1) * FROM " + table, QUERY_TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on " + table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on " + table).isEqualTo(SQL_ERROR_PERMISSION_DENIED);
        }

        // Authorized schoolAdminA sees only schoolA count-only aggregates (zero student PII columns).
        SisQueryResult adminRes = SIS_QUERY.queryAsUser(
                tenant, schoolAdminA,
                "SELECT * FROM reporting.pbis_equity_summary_v ORDER BY school_id ASC",
                QUERY_TIMEOUT);
        assertThat(adminRes.columns()).containsExactly(
                "school_id", "school_name", "school_year_id", "school_year_name",
                "enrolled_student_count", "pbis_award_count", "pbis_awarded_student_count",
                "pbis_points_earned_total", "pbis_points_spent_total",
                "cico_checkin_count", "cico_goal_met_count",
                "discipline_referral_count", "discipline_referred_student_count");
        assertThat(adminRes.columns()).doesNotContain("student_id", "first_name", "last_name", "sis_id", "note");
        assertThat(adminRes.rows()).hasSize(1);
        Map<String, Object> row = adminRes.rows().getFirst();
        assertThat(((Number) row.get("school_id")).longValue()).isEqualTo(schoolA);
        assertThat(((Number) row.get("enrolled_student_count")).intValue()).isEqualTo(4);
        assertThat(((Number) row.get("pbis_award_count")).intValue()).isEqualTo(4);
        assertThat(((Number) row.get("cico_checkin_count")).intValue()).isEqualTo(3);
        assertThat(((Number) row.get("cico_goal_met_count")).intValue()).isEqualTo(2);
        assertThat(((Number) row.get("discipline_referral_count")).intValue()).isEqualTo(3);

        // Unauthorized role (it_technician) sees zero rows (fail-closed).
        SisQueryResult techRes = SIS_QUERY.queryAsUser(
                tenant, itTechNoAccess,
                "SELECT * FROM reporting.pbis_equity_summary_v",
                QUERY_TIMEOUT);
        assertThat(techRes.rows()).isEmpty();
    }

    @Test
    @Order(5)
    void crdcCrossTabsAll5ModulesPrimaryAndSecondarySuppressionFinalizationThrow52092AndZipSha256() throws Exception {
        // 1. Verify deterministic primary + complementary secondary suppression on a controlled matrix.
        int[][] sampleMatrix = {
            {3, 15, 20},
            {12, 18, 25},
            {0, 14, 16}
        };
        MatrixSuppressionResult sup = crdcSuppressionEngine.suppressMatrix(sampleMatrix, 10);
        assertThat(sup.statusAt(0, 0)).isEqualTo(SuppressionStatus.PRIMARY);
        assertThat(sup.primarySuppressedCells()).isEqualTo(1);
        assertThat(sup.secondarySuppressedCells()).isGreaterThanOrEqualTo(3);
        // Zero cells are never masked.
        assertThat(sup.statusAt(2, 0)).isEqualTo(SuppressionStatus.VISIBLE);
        // No row or column with a masked cell may have exactly 1 masked cell (prevents subtraction recovery).
        for (int r = 0; r < 3; r++) {
            int maskedInRow = 0;
            for (int c = 0; c < 3; c++) {
                if (sup.statusAt(r, c).masked()) {
                    maskedInRow++;
                }
            }
            assertThat(maskedInRow).as("row %d cannot have exactly 1 masked cell", r).isNotEqualTo(1);
        }
        for (int c = 0; c < 3; c++) {
            int maskedInCol = 0;
            for (int r = 0; r < 3; r++) {
                if (sup.statusAt(r, c).masked()) {
                    maskedInCol++;
                }
            }
            assertThat(maskedInCol).as("col %d cannot have exactly 1 masked cell", c).isNotEqualTo(1);
        }

        // 2. Create draft district-wide CRDC run across all 5 modules.
        CrdcRunDetail created = crdcSubmissionService.createDraftRun(ds, districtAdmin, new CreateCrdcRunRequest(
                schoolYearId, "2026-27", null, 10));
        finalizedCrdcRunId = created.run().id();
        assertThat(created.run().status()).isEqualTo("draft");
        assertThat(created.run().fileCount()).isEqualTo(6);
        assertThat(created.run().suppressedCellCount()).isGreaterThan(0);

        CrdcCrossTabPack rawPack = created.pack();
        assertThat(rawPack.totalStudentsAudited()).isEqualTo(5);
        assertThat(rawPack.modules()).hasSize(5);

        // Module 1: Enrollment.
        DemographicStratum hispMaleIdeaStratum = new DemographicStratum(FederalSex.MALE, true, false, false);
        DemographicStratum blackFemaleElStratum = new DemographicStratum(FederalSex.FEMALE, false, true, false);
        DemographicStratum whiteX504Stratum = new DemographicStratum(FederalSex.NON_BINARY, false, false, true);
        DemographicStratum asianFemaleGenEdStratum = new DemographicStratum(FederalSex.FEMALE, false, false, false);

        CrdcMetricTable fallEnroll = rawPack.module(CrdcModule.ENROLLMENT).orElseThrow()
                .metric("fall_enrollment").orElseThrow();
        assertThat(fallEnroll.rawGrandTotal()).isEqualTo(5);
        assertThat(fallEnroll.rawCount(hispMaleIdeaStratum, FederalRaceEthnicity.HISPANIC_LATINO)).isEqualTo(1);
        assertThat(fallEnroll.rawCount(blackFemaleElStratum, FederalRaceEthnicity.BLACK_AFRICAN_AMERICAN)).isEqualTo(1);
        assertThat(fallEnroll.rawCount(whiteX504Stratum, FederalRaceEthnicity.WHITE)).isEqualTo(1);
        assertThat(fallEnroll.rawCount(asianFemaleGenEdStratum, FederalRaceEthnicity.ASIAN)).isEqualTo(1);

        // Module 2: AP / IB / Dual Enrollment.
        assertThat(rawPack.module(CrdcModule.AP_IB_DUAL).orElseThrow()
                .metric("ap_students").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.AP_IB_DUAL).orElseThrow()
                .metric("ib_students").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.AP_IB_DUAL).orElseThrow()
                .metric("dual_enrollment_students").orElseThrow().rawGrandTotal()).isEqualTo(1);

        // Module 3: Chronic Absenteeism.
        assertThat(rawPack.module(CrdcModule.CHRONIC_ABSENTEEISM).orElseThrow()
                .metric("chronic_15_plus_days").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.CHRONIC_ABSENTEEISM).orElseThrow()
                .metric("chronic_10_plus_pct").orElseThrow().rawGrandTotal()).isEqualTo(2);

        // Module 4: Discipline (V014).
        assertThat(rawPack.module(CrdcModule.DISCIPLINE).orElseThrow()
                .metric("single_iss_students").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.DISCIPLINE).orElseThrow()
                .metric("multiple_iss_students").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.DISCIPLINE).orElseThrow()
                .metric("single_oss_students").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.DISCIPLINE).orElseThrow()
                .metric("multiple_oss_students").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.DISCIPLINE).orElseThrow()
                .metric("expulsion_students").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.DISCIPLINE).orElseThrow()
                .metric("law_enforcement_referral_students").orElseThrow().rawGrandTotal()).isEqualTo(1);

        // Module 5: Seclusion & Restraint (V068).
        assertThat(rawPack.module(CrdcModule.SECLUSION_RESTRAINT).orElseThrow()
                .metric("emergency_seclusion_instances").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.SECLUSION_RESTRAINT).orElseThrow()
                .metric("physical_restraint_instances").orElseThrow().rawGrandTotal()).isEqualTo(2);
        assertThat(rawPack.module(CrdcModule.SECLUSION_RESTRAINT).orElseThrow()
                .metric("prohibited_mechanical_instances").orElseThrow().rawGrandTotal()).isEqualTo(1);
        assertThat(rawPack.module(CrdcModule.SECLUSION_RESTRAINT).orElseThrow()
                .metric("prohibited_prone_instances").orElseThrow().rawGrandTotal()).isEqualTo(1);

        // 3. School-scoped crdc.view user cannot preview district-wide run or raw counts.
        assertThatThrownBy(() -> crdcSubmissionService.previewRun(ds, schoolAdminA, finalizedCrdcRunId, false))
                .isInstanceOf(CrdcAccessDeniedException.class);

        // Create a schoolA-scoped run so schoolAdminA (crdc.view) can preview suppressed only (raw counts = -1).
        CrdcRunDetail schoolARun = crdcSubmissionService.createDraftRun(ds, districtAdmin, new CreateCrdcRunRequest(
                schoolYearId, "2026-27", schoolA, 10));
        CrdcRunDetail redactedPreview = crdcSubmissionService.previewRun(ds, schoolAdminA, schoolARun.run().id(), false);
        assertThat(redactedPreview.rawCountsVisible()).isFalse();
        assertThat(redactedPreview.pack().module(CrdcModule.ENROLLMENT).orElseThrow()
                .metric("fall_enrollment").orElseThrow()
                .cell(hispMaleIdeaStratum, FederalRaceEthnicity.HISPANIC_LATINO).rawCount()).isEqualTo(-1);
        assertThatThrownBy(() -> crdcSubmissionService.previewRun(ds, schoolAdminA, schoolARun.run().id(), true))
                .isInstanceOf(CrdcAccessDeniedException.class);

        // 4. Preview & finalize district run, verify deterministic ZIP + SHA-256 + THROW 52092 immutability.
        CrdcRunDetail previewed = crdcSubmissionService.previewRun(ds, districtAdmin, finalizedCrdcRunId, true);
        assertThat(previewed.run().status()).isEqualTo("previewed");

        CrdcRunDetail finalized = crdcSubmissionService.finalizeRun(ds, districtAdmin, finalizedCrdcRunId);
        assertThat(finalized.run().isFinalized()).isTrue();
        assertThat(finalized.run().packSha256Hex()).matches("^[0-9a-f]{64}$");

        CrdcExportPack zip1 = crdcSubmissionService.exportZip(ds, districtAdmin, finalizedCrdcRunId);
        CrdcExportPack zip2 = crdcSubmissionService.exportZip(ds, districtAdmin, finalizedCrdcRunId);
        assertThat(zip1.packSha256Hex()).isEqualTo(finalized.run().packSha256Hex());
        assertThat(zip1.packSha256Hex()).isEqualTo(zip2.packSha256Hex());
        assertThat(zip1.zipBytes()).isEqualTo(zip2.zipBytes());

        Map<String, String> zipEntries = unzipUtf8(zip1.zipBytes());
        assertThat(zipEntries.keySet()).containsExactly(
                "01_enrollment.csv",
                "02_ap_ib_dual_enrollment.csv",
                "03_chronic_absenteeism.csv",
                "04_discipline.csv",
                "05_seclusion_restraint.csv",
                "manifest.json");
        assertThat(zipEntries.get("01_enrollment.csv")).contains(",*,");
        assertThat(zipEntries.get("manifest.json")).contains("\"suppressionThreshold\":10");

        // Finalized run rejects service mutations and raw SQL UPDATE/DELETE with THROW 52092.
        assertThatThrownBy(() -> crdcSubmissionService.refreshDraftRun(ds, districtAdmin, finalizedCrdcRunId, 5))
                .isInstanceOf(CrdcImmutableRunException.class);

        Throwable crdcUpdateErr = catchThrowableOfType(
                () -> execute("UPDATE dbo.crdc_submission_runs SET suppression_threshold = 5 WHERE id = " + finalizedCrdcRunId),
                SQLException.class);
        assertThat(sqlErrorCode(crdcUpdateErr))
                .as("THROW 52092 on finalized CRDC run UPDATE")
                .isEqualTo(SQL_ERROR_CRDC_FINALIZED_IMMUTABLE);

        Throwable crdcDeleteErr = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.crdc_submission_runs WHERE id = " + finalizedCrdcRunId),
                SQLException.class);
        assertThat(sqlErrorCode(crdcDeleteErr))
                .as("THROW 52092 on finalized CRDC run DELETE")
                .isEqualTo(SQL_ERROR_CRDC_FINALIZED_IMMUTABLE);
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private static Map<String, String> unzipUtf8(byte[] zipBytes) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                out.put(entry.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                zis.closeEntry();
            }
        }
        return out;
    }

    private static long createUserWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles AS r WHERE r.role_key COLLATE DATABASE_DEFAULT = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long enrollStudent(
            long schoolId, String sisId, String first, String last, String grade, String gender, String stateJson) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, birth_date, gender, grade_level, status, state_fields_json) "
                        + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last
                        + "', '2010-05-10', N'" + gender + "', N'" + grade + "', N'active', N'"
                        + stateJson.replace("'", "''") + "')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, '2026-08-25', 1, N'home', 1.00, N'active')
                """).params(sid, schoolId, schoolYearId, grade).update();
        return sid;
    }

    private static long insert(String sql) {
        return jdbc.sql("SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }

    private static void execute(String sql) throws SQLException {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute(sql);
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
}
