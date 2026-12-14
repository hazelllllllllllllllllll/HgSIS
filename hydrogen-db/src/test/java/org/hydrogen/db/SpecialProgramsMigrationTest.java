package org.hydrogen.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for the Unified Special Programs Suite migrations (V038 and V039):
 * clean V001-to-V039 migration, zero-regression preservation of V012/V013/V022 artifacts,
 * THROW 51022 immutability triggers, SHA-256-only ciphertext audit triggers, explicit DENY to
 * sis_query on all 24 new base tables, ownership-chained reporting_sped.* views, and fail-closed
 * Tier-3A / Tier-3B restricted.* views returning 0 rows when sis_ai_mode = 1.
 */
class SpecialProgramsMigrationTest {

    private static String db;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final int PERMISSION_DENIED = 229;
    private static final int APPEND_ONLY_SPED_VIOLATION = 51022;

    private static final String SHA256_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA256_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA256_C = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

    private static final List<String> NEW_BASE_TABLES = List.of(
            "sped_district_settings",
            "sped_referrals",
            "sped_evaluations",
            "sped_evaluation_assessments",
            "plan_goal_benchmarks",
            "plan_transition_plans",
            "sped_behavior_plans",
            "sped_mdr_reviews",
            "sped_meetings",
            "sped_prior_written_notices",
            "sped_procedural_safeguards_logs",
            "sped_consent_signatures",
            "plan_service_providers",
            "sped_service_delivery_sessions",
            "sped_goal_progress_reports",
            "sped_goal_progress_entries",
            "plan_accommodation_receipts",
            "sped_medicaid_consents",
            "sped_medicaid_claim_batches",
            "sped_medicaid_claim_lines",
            "student_el_profiles",
            "student_program_enrollments",
            "student_stability_cases",
            "student_stability_access_grants");

    private static final List<String> REPORTING_SPED_VIEWS = List.of(
            "reporting_sped.compliance_deadlines_v",
            "reporting_sped.referrals_and_evaluations_v",
            "reporting_sped.mdr_removal_alerts_v",
            "reporting_sped.service_delivery_compliance_v",
            "reporting_sped.goal_progress_v",
            "reporting_sped.accommodation_receipts_v",
            "reporting_sped.medicaid_sbs_claims_v",
            "reporting_sped.el_and_programs_v");

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static long districtId;
    private static long schoolOne;
    private static long schoolTwo;
    private static long schoolYear;
    private static long termId;
    private static long gradingPeriod;
    private static long courseId;
    private static long sectionOne;

    private static long specialProgramsDirector;
    private static long spedDirector;
    private static long caseManager;
    private static long serviceProvider;
    private static long schoolOneAdmin;
    private static long schoolOneTeacher;
    private static long stabilityLiaison;

    private static long studentOne;
    private static long studentTwo;
    private static long planOne;
    private static long planTwo;
    private static long goalOne;
    private static long serviceMinutesOne;
    private static long serviceMinutesTwo;
    private static long referralOne;
    private static long evaluationOne;
    private static long sessionOne;

    private static int counter;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("special_programs_suite");
        MIGRATOR.migrateDistrict(district(db), dataSource());

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sped-suite', N'Special Programs District')");
        schoolOne = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'North Elementary')");
        schoolTwo = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'South High')");
        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2025-2026', '2025-07-01', '2026-06-30', 1)");
        termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYear + ", N'Semester 1', '2025-09-01', '2026-01-20', N'S1', 1)");
        gradingPeriod = insert("INSERT INTO dbo.grading_periods "
                + "(school_year_id, term_id, code, name, starts_on, ends_on) VALUES ("
                + schoolYear + ", " + termId + ", N'Q1', N'Quarter 1', '2025-09-01', '2025-11-07')");
        courseId = insert("INSERT INTO dbo.courses (district_id, course_code, title, credits) "
                + "VALUES (" + districtId + ", N'ELA101', N'English Language Arts', 1.00)");
        sectionOne = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) "
                + "VALUES (" + schoolYear + ", " + termId + ", " + schoolOne + ", " + courseId + ", N'01')");

        specialProgramsDirector = user("sp-director");
        spedDirector = user("sped-director");
        caseManager = user("case-manager");
        serviceProvider = user("slp-provider");
        schoolOneAdmin = user("school-one-admin");
        schoolOneTeacher = user("school-one-teacher");
        stabilityLiaison = user("stability-liaison");

        assign(specialProgramsDirector, "special_programs_director", null);
        assign(spedDirector, "sped_director", null);
        assign(caseManager, "case_manager", schoolOne);
        assign(serviceProvider, "related_service_provider", schoolOne);
        assign(schoolOneAdmin, "school_admin", schoolOne);
        assign(schoolOneTeacher, "teacher", schoolOne);
        assign(stabilityLiaison, "student_stability_liaison", null);

        execute("INSERT INTO dbo.section_teachers (section_id, user_id, starts_on) VALUES ("
                + sectionOne + ", " + schoolOneTeacher + ", '2025-08-15')");

        studentOne = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) "
                + "VALUES (" + schoolOne + ", N'SP-101', N'Avery', N'North', N'05')");
        studentTwo = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level) "
                + "VALUES (" + schoolTwo + ", N'SP-202', N'Jordan', N'South', N'10')");

        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, fte, enrollment_role, is_primary) VALUES "
                + "(" + studentOne + ", " + schoolOne + ", " + schoolYear + ", '2025-09-01', 1.00, N'home', 1), "
                + "(" + studentTwo + ", " + schoolTwo + ", " + schoolYear + ", '2025-09-01', 1.00, N'home', 1)");
        execute("INSERT INTO dbo.student_schedules (student_id, section_id, start_date) VALUES ("
                + studentOne + ", " + sectionOne + ", '2025-09-01')");

        planOne = insert("INSERT INTO dbo.support_plans "
                + "(student_id, school_id, school_year_id, plan_type, status, effective_on, annual_review_due_on, "
                + "reeval_due_on, case_manager_user_id, primary_disability_code, lre_code, lre_gen_ed_pct, "
                + "specialized_transportation_required) VALUES ("
                + studentOne + ", " + schoolOne + ", " + schoolYear + ", N'iep', N'active', '2025-09-01', "
                + "'2026-09-01', '2028-09-01', " + caseManager + ", N'SLD', N'01', 85.00, 1)");
        planTwo = insert("INSERT INTO dbo.support_plans "
                + "(student_id, school_id, school_year_id, plan_type, status, effective_on, annual_review_due_on, "
                + "primary_disability_code, lre_code) VALUES ("
                + studentTwo + ", " + schoolTwo + ", " + schoolYear + ", N'iep', N'active', '2025-09-01', "
                + "'2026-09-15', N'SLI', N'01')");

        goalOne = insert("INSERT INTO dbo.plan_goals (support_plan_id, domain, goal_text, goal_number, progress_reporting_schedule) "
                + "VALUES (" + planOne + ", N'Reading', N'Read grade-level passages with 90% accuracy', 1, N'each_grading_period')");
        serviceMinutesOne = insert("INSERT INTO dbo.plan_service_minutes "
                + "(support_plan_id, service_type, service_category, provider_discipline, primary_provider_user_id, "
                + "minutes_per_period, frequency_unit, medicaid_billable_candidate, default_cpt_code) VALUES ("
                + planOne + ", N'Speech Therapy', N'related_service', N'slp', " + serviceProvider
                + ", 60.00, N'week', 1, N'92507')");
        serviceMinutesTwo = insert("INSERT INTO dbo.plan_service_minutes "
                + "(support_plan_id, service_type, service_category, provider_discipline, minutes_per_period, frequency_unit) VALUES ("
                + planTwo + ", N'Occupational Therapy', N'related_service', N'ot', 45.00, N'week')");

        // Assign serviceProvider strictly to planOne (NOT planTwo).
        execute("INSERT INTO dbo.plan_service_providers "
                + "(support_plan_id, plan_service_minutes_id, student_id, provider_user_id, discipline, provider_npi, starts_on, active) VALUES ("
                + planOne + ", " + serviceMinutesOne + ", " + studentOne + ", " + serviceProvider
                + ", N'slp', N'1234567893', '2025-08-15', 1)");

        sessionOne = insert("INSERT INTO dbo.sped_service_delivery_sessions "
                + "(support_plan_id, plan_service_minutes_id, student_id, school_id, provider_user_id, session_date, "
                + "delivery_mode, session_status, delivered_minutes, makeup_owed_minutes, cpt_hcpcs_code, icd10_code, cosign_status) VALUES ("
                + planOne + ", " + serviceMinutesOne + ", " + studentOne + ", " + schoolOne + ", " + serviceProvider
                + ", '2025-10-03', N'individual', N'delivered', 45.00, 15.00, N'92507', N'F80.9', N'not_required')");

        // Referral, Evaluation & Tier-3A sealed assessment for studentOne
        referralOne = insert("INSERT INTO dbo.sped_referrals "
                + "(student_id, school_id, school_year_id, referral_track, referral_source, received_on, response_due_on, "
                + "status, reason_summary, assigned_user_id, created_by_user_id) VALUES ("
                + studentOne + ", " + schoolOne + ", " + schoolYear + ", N'idea_reeval', N'teacher_staff', "
                + "'2025-09-10', '2025-09-24', N'evaluating', N'Triennial speech re-evaluation', "
                + caseManager + ", " + caseManager + ")");
        evaluationOne = insert("INSERT INTO dbo.sped_evaluations "
                + "(student_id, school_id, school_year_id, referral_id, prior_support_plan_id, evaluation_type, "
                + "status, clock_basis, statutory_due_on, lead_evaluator_user_id) VALUES ("
                + studentOne + ", " + schoolOne + ", " + schoolYear + ", " + referralOne + ", " + planOne
                + ", N'triennial_reeval', N'assessing', N'mi_30_school_days', '2025-11-15', " + caseManager + ")");
        execute("INSERT INTO dbo.sped_evaluation_assessments "
                + "(evaluation_id, student_id, domain, instrument_name, evaluator_user_id, administered_on, status, "
                + "is_tier3_sealed, report_ciphertext, kek_version) VALUES ("
                + evaluationOne + ", " + studentOne + ", N'cognitive_psych', N'WISC-V', " + spedDirector
                + ", '2025-10-10', N'completed', 1, N'aes256gcm:v1:seeded-psych-ciphertext', N'kek-v1')");

        // Discipline removals crossing 10.00 cumulative days + MDR review
        long incOne = insert("INSERT INTO dbo.discipline_incidents "
                + "(school_id, school_year_id, incident_number, occurred_on, location_code, behavior_code, severity, "
                + "summary, reported_by_user_id) VALUES ("
                + schoolOne + ", " + schoolYear + ", N'INC-SP-01', '2025-10-15', N'classroom', N'disruption', N'major', "
                + "N'Repeated classroom disruption', " + schoolOneAdmin + ")");
        long actOne = insert("INSERT INTO dbo.discipline_actions "
                + "(incident_id, student_id, action_type, removal_days, idea_mdr_required, decided_by_user_id) VALUES ("
                + incOne + ", " + studentOne + ", N'out_of_school_suspension', 11.00, 1, " + schoolOneAdmin + ")");
        execute("INSERT INTO dbo.sped_mdr_reviews "
                + "(student_id, school_id, school_year_id, support_plan_id, triggering_incident_id, triggering_action_id, "
                + "trigger_basis, cumulative_removal_days, removal_decision_on, mdr_due_on, status, lead_user_id) VALUES ("
                + studentOne + ", " + schoolOne + ", " + schoolYear + ", " + planOne + ", " + incOne + ", " + actOne
                + ", N'cumulative_10_days', 11.00, '2025-10-15', '2025-10-29', N'open', " + caseManager + ")");

        // Goal progress report + entry
        long progressReport = insert("INSERT INTO dbo.sped_goal_progress_reports "
                + "(support_plan_id, student_id, school_id, grading_period_id, status, published_to_portal) VALUES ("
                + planOne + ", " + studentOne + ", " + schoolOne + ", " + gradingPeriod + ", N'published', 1)");
        execute("INSERT INTO dbo.sped_goal_progress_entries "
                + "(progress_report_id, plan_goal_id, progress_code, probe_score_value, probe_score_unit, narrative, recorded_by_user_id) VALUES ("
                + progressReport + ", " + goalOne + ", N'sufficient_progress', 84.50, N'percent', "
                + "N'Steady fluency gains across Q1 probes.', " + caseManager + ")");

        // Teacher accommodation read-receipt
        execute("INSERT INTO dbo.plan_accommodation_receipts "
                + "(support_plan_id, student_id, school_year_id, teacher_user_id, section_id, plan_revision_sha256) VALUES ("
                + planOne + ", " + studentOne + ", " + schoolYear + ", " + schoolOneTeacher + ", " + sectionOne
                + ", N'" + SHA256_A + "')");

        // Medicaid consent, claim batch, and claim line
        execute("INSERT INTO dbo.sped_medicaid_consents "
                + "(student_id, medicaid_beneficiary_id, consent_status, consented_on) VALUES ("
                + studentOne + ", N'MI99887766', N'consented', '2025-09-05')");
        long seededBatch = insert("INSERT INTO dbo.sped_medicaid_claim_batches "
                + "(school_year_id, batch_code, export_format, service_from_date, service_to_date, status, "
                + "line_count, total_units, payload_sha256_hex, created_by_user_id, finalized_by_user_id, finalized_at) VALUES ("
                + schoolYear + ", N'SBS-2025-001', N'csv_837p', '2025-10-01', '2025-10-31', N'finalized', "
                + "1, 3.00, N'" + SHA256_B + "', " + spedDirector + ", " + spedDirector + ", SYSUTCDATETIME())");
        execute("INSERT INTO dbo.sped_medicaid_claim_lines "
                + "(batch_id, service_delivery_session_id, student_id, service_date, cpt_hcpcs_code, icd10_code, "
                + "service_units, rendering_provider_user_id, rendering_provider_npi, finalized) VALUES ("
                + seededBatch + ", " + sessionOne + ", " + studentOne + ", '2025-10-03', N'92507', N'F80.9', "
                + "3.00, " + serviceProvider + ", N'1234567893', 1)");

        // Phase 3 EL & Gifted enrollments across School 1 & School 2
        execute("INSERT INTO dbo.student_el_profiles "
                + "(student_id, school_id, home_language_code, primary_language_code, el_status, wida_composite_score) VALUES ("
                + studentOne + ", " + schoolOne + ", N'es', N'es', N'active_el', 3.40)");
        execute("INSERT INTO dbo.student_program_enrollments "
                + "(student_id, school_id, school_year_id, program_code, status, identified_on, area_or_focus) VALUES ("
                + studentTwo + ", " + schoolTwo + ", " + schoolYear + ", N'gifted_alp', N'active', '2025-09-12', N'Mathematics')");

        // Phase 3 Tier-3B Sealed Liaison McKinney-Vento case
        execute("INSERT INTO dbo.student_stability_cases "
                + "(student_id, school_year_id, program_type, status, identified_on, nighttime_residence_code, "
                + "school_of_origin_id, liaison_user_id, notes_ciphertext, kek_version) VALUES ("
                + studentOne + ", " + schoolYear + ", N'mckinney_vento', N'active', '2025-09-04', N'doubled_up', "
                + schoolOne + ", " + stabilityLiaison + ", N'aes256gcm:v1:seeded-stability-ciphertext', N'kek-stab-v1')");
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void migrationV001ToV039PreservesInvariantsRolesPermissionsAndPriorViews() throws SQLException {
        assertThat(scalar("SELECT CAST(is_read_committed_snapshot_on AS INT) FROM sys.databases WHERE database_id = DB_ID()"))
                .isEqualTo(1);
        assertThat(scalar("SELECT CAST(snapshot_isolation_state AS INT) FROM sys.databases WHERE database_id = DB_ID()"))
                .isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM dbo.flyway_schema_history WHERE success = 0")).isEqualTo(0);
        assertThat(scalar("SELECT COUNT(*) FROM sys.security_policies")).isEqualTo(0);
        assertThat(scalar("SELECT USER_NAME(principal_id) FROM sys.schemas WHERE name = N'reporting_sped'"))
                .isEqualTo("dbo");

        // Prior V013 views and V022 column stay intact
        for (String existingView : List.of(
                "reporting_plans.active_plans_v",
                "reporting_plans.accommodations_v",
                "restricted.plan_details_v")) {
            assertThat(scalar("SELECT OBJECT_ID(N'" + existingView + "', N'V')")).as(existingView).isNotNull();
        }
        assertThat(scalar("SELECT COL_LENGTH(N'dbo.support_plans', N'specialized_transportation_required')"))
                .isNotNull();

        // All 24 new base tables exist with zero FLOAT/REAL columns and zero ON DELETE CASCADE FKs
        String tableList = "'" + String.join("','", NEW_BASE_TABLES) + "'";
        assertThat(scalar("SELECT COUNT(*) FROM sys.tables WHERE schema_id = SCHEMA_ID(N'dbo') AND name IN (" + tableList + ")"))
                .isEqualTo(24);
        assertThat(scalar("SELECT COUNT(*) FROM sys.columns c "
                + "JOIN sys.tables t ON t.object_id = c.object_id "
                + "JOIN sys.types ty ON ty.user_type_id = c.user_type_id "
                + "WHERE t.schema_id = SCHEMA_ID(N'dbo') AND t.name IN (" + tableList + ") "
                + "AND ty.name IN (N'float', N'real')")).isEqualTo(0);
        assertThat(scalar("SELECT COUNT(*) FROM sys.foreign_keys fk "
                + "JOIN sys.tables t ON t.object_id = fk.parent_object_id "
                + "WHERE t.schema_id = SCHEMA_ID(N'dbo') AND t.name IN (" + tableList + ") "
                + "AND fk.delete_referential_action <> 0")).isEqualTo(0);

        // Singleton settings row, 3 built-in roles, and 19 permissions at sort_order 1800-1980
        assertThat(scalar("SELECT COUNT(*) FROM dbo.sped_district_settings WHERE id = 1")).isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM dbo.roles WHERE built_in = 1 AND role_key IN ("
                + "N'related_service_provider', N'special_programs_director', N'student_stability_liaison')")).isEqualTo(3);
        assertThat(scalar("SELECT COUNT(*) FROM dbo.permissions WHERE sort_order BETWEEN 1800 AND 1980")).isEqualTo(19);
        assertThat(((Number) scalar("SELECT COUNT(*) FROM dbo.role_permissions rp "
                + "JOIN dbo.permissions p ON p.permission_key = rp.permission_key "
                + "WHERE p.sort_order BETWEEN 1800 AND 1980")).intValue()).isGreaterThanOrEqualTo(19);

        // Baseline default_role_keys + role_permissions synced for new roles
        assertThat(scalar("SELECT COUNT(*) FROM dbo.permissions "
                + "WHERE permission_key = N'sped.desk' AND CHARINDEX(N'related_service_provider', default_role_keys) > 0"))
                .isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM dbo.role_permissions rp "
                + "JOIN dbo.roles r ON r.id = rp.role_id "
                + "WHERE r.role_key = N'student_stability_liaison' AND rp.permission_key = N'special_programs.mckinney_vento_liaison'"))
                .isEqualTo(1);
    }

    @Test
    void throw51022EnforcesImmutabilityOnFinalizedPwnConsentSignaturesAndMedicaidBatches() throws SQLException {
        // 1. PWN: draft editable, finalized immutable on content edit or delete, finalized -> superseded allowed
        long pwnId = insert("INSERT INTO dbo.sped_prior_written_notices "
                + "(student_id, school_id, support_plan_id, notice_action_category, status, action_proposed_or_refused, "
                + "explanation_why, evaluation_basis, other_options_considered, safeguards_statement, "
                + "parent_assistance_contacts, created_by_user_id) VALUES ("
                + studentOne + ", " + schoolOne + ", " + planOne + ", N'annual_iep_revision', N'draft', "
                + "N'Continue speech therapy', N'Student benefits from SLP support', N'Q1 probes and MET', "
                + "N'Consult-only model rejected', N'Procedural safeguards enclosed', N'District SpEd Hotline', "
                + caseManager + ")");

        execute("UPDATE dbo.sped_prior_written_notices SET explanation_why = N'Updated draft rationale' WHERE id = " + pwnId);

        execute("UPDATE dbo.sped_prior_written_notices SET status = N'finalized', "
                + "finalized_snapshot_json = N'{\"v\":1}', snapshot_sha256_hex = N'" + SHA256_A + "', "
                + "finalized_by_user_id = " + caseManager + ", finalized_at = SYSUTCDATETIME() WHERE id = " + pwnId);

        assertThat(errorCode("UPDATE dbo.sped_prior_written_notices SET action_proposed_or_refused = N'Tampered' WHERE id = " + pwnId))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);
        assertThat(errorCode("UPDATE dbo.sped_prior_written_notices SET explanation_why = N'Tampered' WHERE id = " + pwnId))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);
        assertThat(errorCode("DELETE FROM dbo.sped_prior_written_notices WHERE id = " + pwnId))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);

        // Superseding a finalized PWN is allowed; un-superseding is blocked
        execute("UPDATE dbo.sped_prior_written_notices SET status = N'superseded' WHERE id = " + pwnId);
        assertThat(errorCode("UPDATE dbo.sped_prior_written_notices SET status = N'finalized' WHERE id = " + pwnId))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);

        // 2. Consent signatures: strictly append-only
        long consentId = insert("INSERT INTO dbo.sped_consent_signatures "
                + "(student_id, school_id, consent_purpose, support_plan_id, decision, capture_channel, signer_role, "
                + "signer_user_id, typed_signature_name, document_sha256_hex, receipt_sha256_hex) VALUES ("
                + studentOne + ", " + schoolOne + ", N'initial_iep_services', " + planOne + ", N'consented', "
                + "N'portal_esign', N'guardian', " + caseManager + ", N'Pat North', N'" + SHA256_A + "', N'" + SHA256_B + "')");
        assertThat(errorCode("UPDATE dbo.sped_consent_signatures SET decision = N'declined' WHERE id = " + consentId))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);
        assertThat(errorCode("DELETE FROM dbo.sped_consent_signatures WHERE id = " + consentId))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);

        // 3. Medicaid SBS claim batch & claim line: draft editable, finalized immutable
        // Use planTwo/studentTwo so planOne's seeded service delivery metrics remain order-independent across tests.
        long extraSession = insert("INSERT INTO dbo.sped_service_delivery_sessions "
                + "(support_plan_id, plan_service_minutes_id, student_id, school_id, provider_user_id, session_date, "
                + "delivery_mode, session_status, delivered_minutes, makeup_owed_minutes, cosign_status) VALUES ("
                + planTwo + ", " + serviceMinutesTwo + ", " + studentTwo + ", " + schoolTwo + ", " + serviceProvider
                + ", '2025-10-10', N'individual', N'delivered', 30.00, 0.00, N'not_required')");
        long draftBatch = insert("INSERT INTO dbo.sped_medicaid_claim_batches "
                + "(school_year_id, batch_code, export_format, service_from_date, service_to_date, status, "
                + "line_count, total_units, created_by_user_id) VALUES ("
                + schoolYear + ", N'SBS-2025-IMMUT', N'json_837p', '2025-10-01', '2025-10-31', N'draft', "
                + "1, 2.00, " + spedDirector + ")");
        long draftLine = insert("INSERT INTO dbo.sped_medicaid_claim_lines "
                + "(batch_id, service_delivery_session_id, student_id, service_date, cpt_hcpcs_code, icd10_code, "
                + "service_units, rendering_provider_user_id, rendering_provider_npi, finalized) VALUES ("
                + draftBatch + ", " + extraSession + ", " + studentTwo + ", '2025-10-10', N'92507', N'F80.9', "
                + "2.00, " + serviceProvider + ", N'1234567893', 0)");

        execute("UPDATE dbo.sped_medicaid_claim_lines SET finalized = 1 WHERE id = " + draftLine);
        execute("UPDATE dbo.sped_medicaid_claim_batches SET status = N'finalized', payload_sha256_hex = N'" + SHA256_C
                + "', finalized_by_user_id = " + spedDirector + ", finalized_at = SYSUTCDATETIME() WHERE id = " + draftBatch);

        assertThat(errorCode("UPDATE dbo.sped_medicaid_claim_batches SET line_count = 99 WHERE id = " + draftBatch))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);
        // Deleting a batch with child lines is blocked by ON DELETE NO ACTION (547); a finalized header-only batch triggers THROW 51022.
        assertThat(errorCode("DELETE FROM dbo.sped_medicaid_claim_batches WHERE id = " + draftBatch))
                .isEqualTo(547);
        long emptyFinalBatch = insert("INSERT INTO dbo.sped_medicaid_claim_batches "
                + "(school_year_id, batch_code, export_format, service_from_date, service_to_date, status, "
                + "line_count, total_units, payload_sha256_hex, created_by_user_id, finalized_by_user_id, finalized_at) VALUES ("
                + schoolYear + ", N'SBS-2025-EMPTY', N'json_837p', '2025-10-01', '2025-10-31', N'finalized', "
                + "0, 0.00, N'" + SHA256_C + "', " + spedDirector + ", " + spedDirector + ", SYSUTCDATETIME())");
        assertThat(errorCode("DELETE FROM dbo.sped_medicaid_claim_batches WHERE id = " + emptyFinalBatch))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);
        assertThat(errorCode("UPDATE dbo.sped_medicaid_claim_lines SET service_units = 9.00 WHERE id = " + draftLine))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);
        assertThat(errorCode("DELETE FROM dbo.sped_medicaid_claim_lines WHERE id = " + draftLine))
                .isEqualTo(APPEND_ONLY_SPED_VIOLATION);
    }

    @Test
    void ciphertextAuditTriggersLogSha256DigestsOnlyAndNeverRawCiphertext() throws SQLException {
        String evalCipher1 = "aes256gcm:v1:SENSITIVE-EVAL-BLOB-ALPHA-12345";
        String evalCipher2 = "aes256gcm:v1:SENSITIVE-EVAL-BLOB-BETA-67890";
        String stabCipher1 = "aes256gcm:v1:SENSITIVE-LIAISON-BLOB-ONE-12345";
        String stabCipher2 = "aes256gcm:v1:SENSITIVE-LIAISON-BLOB-TWO-67890";

        long assessId;
        long caseId;
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("EXEC sp_set_session_context N'sis_actor_user_id', " + spedDirector);
            assessId = insertWith(c, "INSERT INTO dbo.sped_evaluation_assessments "
                    + "(evaluation_id, student_id, domain, instrument_name, evaluator_user_id, status, "
                    + "is_tier3_sealed, report_ciphertext, kek_version) VALUES ("
                    + evaluationOne + ", " + studentOne + ", N'speech_language', N'CELF-5', " + spedDirector
                    + ", N'completed', 1, N'" + evalCipher1 + "', N'kek-v1')");
            s.execute("UPDATE dbo.sped_evaluation_assessments SET report_ciphertext = N'" + evalCipher2
                    + "' WHERE id = " + assessId);

            s.execute("EXEC sp_set_session_context N'sis_actor_user_id', " + stabilityLiaison);
            caseId = insertWith(c, "INSERT INTO dbo.student_stability_cases "
                    + "(student_id, school_year_id, program_type, status, identified_on, nighttime_residence_code, "
                    + "school_of_origin_id, liaison_user_id, notes_ciphertext, kek_version) VALUES ("
                    + studentTwo + ", " + schoolYear + ", N'foster_care', N'active', '2025-09-20', N'foster_home', "
                    + schoolTwo + ", " + stabilityLiaison + ", N'" + stabCipher1 + "', N'kek-stab-v1')");
            s.execute("UPDATE dbo.student_stability_cases SET notes_ciphertext = N'" + stabCipher2
                    + "' WHERE id = " + caseId);
        }

        List<String> evalShaRows = strings("SELECT new_value FROM dbo.record_changes "
                + "WHERE table_name = N'sped_evaluation_assessments' AND record_id = " + assessId
                + " AND column_name = N'report_ciphertext_sha256' ORDER BY id");
        assertThat(evalShaRows).hasSize(2);
        assertThat(evalShaRows).allSatisfy(hex -> assertThat(hex).matches("^[0-9A-Fa-f]{64}$"));
        assertThat(evalShaRows.get(0)).isNotEqualTo(evalShaRows.get(1));
        assertThat(scalar("SELECT COUNT(*) FROM dbo.record_changes "
                + "WHERE table_name = N'sped_evaluation_assessments' AND record_id = " + assessId
                + " AND (old_value LIKE N'%SENSITIVE-EVAL%' OR new_value LIKE N'%SENSITIVE-EVAL%')"))
                .isEqualTo(0);

        List<String> stabShaRows = strings("SELECT new_value FROM dbo.record_changes "
                + "WHERE table_name = N'student_stability_cases' AND record_id = " + caseId
                + " AND column_name = N'notes_ciphertext_sha256' ORDER BY id");
        assertThat(stabShaRows).hasSize(2);
        assertThat(stabShaRows).allSatisfy(hex -> assertThat(hex).matches("^[0-9A-Fa-f]{64}$"));
        assertThat(stabShaRows.get(0)).isNotEqualTo(stabShaRows.get(1));
        assertThat(scalar("SELECT COUNT(*) FROM dbo.record_changes "
                + "WHERE table_name = N'student_stability_cases' AND record_id = " + caseId
                + " AND (old_value LIKE N'%SENSITIVE-LIAISON%' OR new_value LIKE N'%SENSITIVE-LIAISON%')"))
                .isEqualTo(0);
    }

    @Test
    void sisQueryIsDeniedDirectAccessToAll24NewBaseTablesAndInternalTvfs() {
        for (String table : NEW_BASE_TABLES) {
            SisQueryException ex = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(db), specialProgramsDirector,
                            "SELECT TOP (1) * FROM dbo." + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(ex).as("sis_query SELECT on dbo." + table).isNotNull();
            assertThat(sqlErrorCode(ex)).as("error code for dbo." + table).isEqualTo(PERMISSION_DENIED);
        }

        for (String tvfCall : List.of(
                "SELECT * FROM sis_internal.student_has_service_provider_reach(1, 1)",
                "SELECT * FROM sis_internal.student_has_sped_compliance_reach(1, 1, 1)",
                "SELECT * FROM sis_internal.student_has_stability_liaison_reach(1, N'mckinney_vento')")) {
            SisQueryException ex = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(db), specialProgramsDirector, tvfCall, TIMEOUT),
                    SisQueryException.class);
            assertThat(ex).as("sis_query SELECT on " + tvfCall).isNotNull();
            assertThat(sqlErrorCode(ex)).as("error code for " + tvfCall).isEqualTo(PERMISSION_DENIED);
        }
    }

    @Test
    void reportingSpedViewsAllowSisQueryAndEnforceRoleAndCaseloadScoping() {
        // All 8 reporting_sped.* views execute cleanly as sis_query for special_programs_director
        for (String view : REPORTING_SPED_VIEWS) {
            SisQueryResult result = RUNNER.queryAsUser(district(db), specialProgramsDirector,
                    "SELECT * FROM " + view, TIMEOUT);
            assertThat(result.rows()).as("rows in " + view).isNotEmpty();
        }

        // MDR removal alerts reflect exact DECIMAL(5,2) 11.00 cumulative days & mdr_required_10_plus flag
        SisQueryResult mdrRows = RUNNER.queryAsUser(district(db), caseManager,
                "SELECT sis_id, cumulative_removal_days, mdr_required_10_plus, latest_mdr_status "
                        + "FROM reporting_sped.mdr_removal_alerts_v", TIMEOUT);
        assertThat(mdrRows.rows()).hasSize(1);
        assertThat(mdrRows.rows().get(0).get("sis_id")).isEqualTo("SP-101");
        assertThat((BigDecimal) mdrRows.rows().get(0).get("cumulative_removal_days"))
                .isEqualByComparingTo("11.00");
        assertThat(mdrRows.rows().get(0).get("mdr_required_10_plus")).isEqualTo(Boolean.TRUE);
        assertThat(mdrRows.rows().get(0).get("latest_mdr_status")).isEqualTo("open");

        // Related-service provider (reach = 'none') sees ONLY assigned planOne (SP-101), NEVER planTwo (SP-202)
        SisQueryResult providerServices = RUNNER.queryAsUser(district(db), serviceProvider,
                "SELECT sis_id, delivered_minutes, makeup_owed_minutes, compliance_pct "
                        + "FROM reporting_sped.service_delivery_compliance_v", TIMEOUT);
        assertThat(providerServices.rows()).hasSize(1);
        assertThat(providerServices.rows().get(0).get("sis_id")).isEqualTo("SP-101");
        assertThat((BigDecimal) providerServices.rows().get(0).get("compliance_pct"))
                .isEqualByComparingTo("75.00");

        SisQueryResult providerProgress = RUNNER.queryAsUser(district(db), serviceProvider,
                "SELECT sis_id, progress_code FROM reporting_sped.goal_progress_v", TIMEOUT);
        assertThat(providerProgress.rows()).hasSize(1);
        assertThat(providerProgress.rows().get(0).get("sis_id")).isEqualTo("SP-101");

        // Accommodation receipts show acknowledged_bit = true for scheduled teacher
        SisQueryResult receipts = RUNNER.queryAsUser(district(db), caseManager,
                "SELECT sis_id, acknowledged_bit FROM reporting_sped.accommodation_receipts_v", TIMEOUT);
        assertThat(receipts.rows()).hasSize(1);
        assertThat(receipts.rows().get(0).get("acknowledged_bit")).isEqualTo(Boolean.TRUE);

        // Medicaid SBS claims gated strictly on sped.medicaid_billing
        assertThat(RUNNER.queryAsUser(district(db), spedDirector,
                "SELECT batch_code, cpt_hcpcs_code FROM reporting_sped.medicaid_sbs_claims_v", TIMEOUT).rows())
                .isNotEmpty();
        assertThat(RUNNER.queryAsUser(district(db), caseManager,
                "SELECT batch_code FROM reporting_sped.medicaid_sbs_claims_v", TIMEOUT).rows())
                .isEmpty();
        assertThat(RUNNER.queryAsUser(district(db), serviceProvider,
                "SELECT batch_code FROM reporting_sped.medicaid_sbs_claims_v", TIMEOUT).rows())
                .isEmpty();

        // Phase 3 EL & Gifted view: schoolOneAdmin sees School 1 EL only, zero School 2 and zero McKinney-Vento rows
        SisQueryResult adminPrograms = RUNNER.queryAsUser(district(db), schoolOneAdmin,
                "SELECT sis_id, program_code FROM reporting_sped.el_and_programs_v", TIMEOUT);
        assertThat(adminPrograms.rows()).hasSize(1);
        assertThat(adminPrograms.rows().get(0).get("sis_id")).isEqualTo("SP-101");
        assertThat(adminPrograms.rows().get(0).get("program_code")).isEqualTo("el");
    }

    @Test
    void restrictedViewsEnforceCompartmentIsolationAndReturnZeroRowsInAiMode() throws SQLException {
        // Tier 3A: spedDirector sees evaluation assessment metadata (has_ciphertext=true, no ciphertext column) when AI mode is off
        SisQueryResult evalMeta = RUNNER.queryAsUser(district(db), spedDirector,
                "SELECT * FROM restricted.evaluation_assessments_v WHERE sis_id = N'SP-101'", TIMEOUT);
        assertThat(evalMeta.rows()).isNotEmpty();
        assertThat(evalMeta.columns()).doesNotContain("report_ciphertext", "educational_summary");
        assertThat(evalMeta.rows().get(0).get("has_ciphertext")).isEqualTo(Boolean.TRUE);

        // Tier 3A compartment isolation: stabilityLiaison & related_service_provider see 0 rows
        assertThat(RUNNER.queryAsUser(district(db), stabilityLiaison,
                "SELECT assessment_id FROM restricted.evaluation_assessments_v", TIMEOUT).rows()).isEmpty();
        assertThat(RUNNER.queryAsUser(district(db), serviceProvider,
                "SELECT assessment_id FROM restricted.evaluation_assessments_v", TIMEOUT).rows()).isEmpty();

        // Tier 3B: stabilityLiaison sees sealed McKinney-Vento metadata (has_ciphertext=true, no notes_ciphertext column)
        SisQueryResult stabMeta = RUNNER.queryAsUser(district(db), stabilityLiaison,
                "SELECT * FROM restricted.stability_liaison_cases_v WHERE sis_id = N'SP-101'", TIMEOUT);
        assertThat(stabMeta.rows()).hasSize(1);
        assertThat(stabMeta.columns()).doesNotContain("notes_ciphertext");
        assertThat(stabMeta.rows().get(0).get("has_ciphertext")).isEqualTo(Boolean.TRUE);
        assertThat(stabMeta.rows().get(0).get("program_type")).isEqualTo("mckinney_vento");

        // Tier 3B compartment isolation: spedDirector, specialProgramsDirector, caseManager, schoolOneAdmin all see 0 rows
        for (long nonLiaisonUser : List.of(spedDirector, specialProgramsDirector, caseManager, schoolOneAdmin)) {
            assertThat(RUNNER.queryAsUser(district(db), nonLiaisonUser,
                    "SELECT stability_case_id FROM restricted.stability_liaison_cases_v", TIMEOUT).rows())
                    .as("non-liaison user " + nonLiaisonUser + " on restricted.stability_liaison_cases_v")
                    .isEmpty();
        }

        // Fail-closed AI mode: BOTH restricted.* views return 0 rows when SESSION_CONTEXT(N'sis_ai_mode') = N'1'
        assertRestrictedViewCountWithAiMode(spedDirector, "restricted.evaluation_assessments_v", "N'0'", 1);
        assertRestrictedViewCountWithAiMode(spedDirector, "restricted.evaluation_assessments_v", "N'1'", 0);

        assertRestrictedViewCountWithAiMode(stabilityLiaison, "restricted.stability_liaison_cases_v", "N'0'", 1);
        assertRestrictedViewCountWithAiMode(stabilityLiaison, "restricted.stability_liaison_cases_v", "N'1'", 0);
    }

    // ---- Helpers -----------------------------------------------------------------------------------------

    private static void assertRestrictedViewCountWithAiMode(
            long userId, String viewName, String aiModeSqlLiteral, int expectedMinOrZero) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("EXEC sp_set_session_context N'sis_user_id', " + userId + ", @read_only = 1");
            s.execute("EXEC sp_set_session_context N'sis_ai_mode', " + aiModeSqlLiteral + ", @read_only = 1");
            s.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
            try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + viewName)) {
                assertThat(rs.next()).isTrue();
                int count = rs.getInt(1);
                if (expectedMinOrZero == 0) {
                    assertThat(count).as(viewName + " with sis_ai_mode=" + aiModeSqlLiteral).isEqualTo(0);
                } else {
                    assertThat(count).as(viewName + " with sis_ai_mode=" + aiModeSqlLiteral)
                            .isGreaterThanOrEqualTo(expectedMinOrZero);
                }
            }
        }
    }

    private static int sqlErrorCode(SisQueryException ex) {
        Throwable cause = ex.getCause();
        while (cause != null) {
            if (cause instanceof SQLException sqlEx) {
                return sqlEx.getErrorCode();
            }
            cause = cause.getCause();
        }
        return -1;
    }

    private static long user(String prefix) throws SQLException {
        return insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + prefix + "-" + (++counter)
                + "@sped-suite.test', N'" + prefix + "')");
    }

    private static void assign(long userId, String roleKey, Long schoolId) throws SQLException {
        String schoolSql = schoolId == null ? "NULL" : String.valueOf(schoolId);
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + schoolSql + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static int errorCode(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        } catch (SQLException ex) {
            return ex.getErrorCode();
        }
        throw new AssertionError("Expected SQL Server to refuse: " + sql);
    }

    private static List<String> strings(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    private static Object scalar(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertThat(rs.next()).as("row from: " + sql).isTrue();
            return rs.getObject(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect()) {
            return insertWith(c, sql);
        }
    }

    private static long insertWith(Connection c, String sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district(String database) {
        return new TenantDescriptor(
                "sped-suite", "Special Programs District", Set.of("sped-suite.test"),
                SharedSqlServer.jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
