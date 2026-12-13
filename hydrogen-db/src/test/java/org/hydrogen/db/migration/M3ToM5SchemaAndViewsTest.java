package org.hydrogen.db.migration;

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
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.query.SisQueryResult;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Live SQL Server verification for the combined schema foundation wave (V009 to V013):
 * M3 (gradebook, term marks, transcripts with append-only amendments, portals/FERPA, PKCE OAuth2, webhooks),
 * M4c (data workspace, AI caps/conversations, custom reports, zero-DDL custom fields), and
 * M5c (family outreach, Special Ed IEP/504 with ciphertext-only clinical notes, reporting_plans & restricted views).
 */
class M3ToM5SchemaAndViewsTest {

    private static String db;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final int PERMISSION_DENIED = 229;
    private static final int CHECK_OR_FK_VIOLATION = 547;
    private static final int APPEND_ONLY_VIOLATION = 51020;

    private static final List<String> NEW_TABLES = List.of(
            // V009
            "grading_periods", "grading_scales", "assignment_categories", "assignments", "gradebook_scores",
            "comment_snippets", "term_marks", "transcript_entries", "transcript_amendments",
            "guardian_invitations", "student_ferpa_waivers", "residency_change_requests",
            "oauth_clients", "oauth_auth_codes", "oauth_tokens", "webhook_endpoints", "webhook_deliveries",
            // V011
            "query_log_entries", "saved_queries", "ai_district_settings", "ai_usage_ledger",
            "ai_conversations", "ai_messages", "custom_reports", "report_schedules", "custom_field_definitions",
            // V012
            "outreach_broadcasts", "outreach_deliveries", "sms_opt_outs", "attendance_callout_rules",
            "support_plans", "plan_accommodations", "plan_goals", "plan_service_minutes",
            "plan_team_members", "plan_clinical_notes", "plan_access_grants");

    private static final List<String> NEW_VIEWS = List.of(
            "reporting.term_marks_v",
            "reporting.transcript_entries_v",
            "reporting.gpa_summary_v",
            "reporting.student_custom_fields_v",
            "reporting_plans.active_plans_v",
            "reporting_plans.accommodations_v",
            "restricted.plan_details_v");

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static long districtId;
    private static long home;
    private static long center;
    private static long other;
    private static long schoolYear;
    private static long gradingPeriod;
    private static long courseMath;
    private static long courseAuto;
    private static long secHome;
    private static long secCenter;
    private static long secOther;

    private static long districtAdmin;
    private static long homeSchoolAdmin;
    private static long homeRegistrar;
    private static long hostRegistrar;
    private static long homeTeacher;
    private static long hostTeacher;
    private static long spedDirector;
    private static long caseManager;
    private static long explicitGrantee;
    private static long unassigned;

    private static long visitor;
    private static long otherStudent;
    private static long visitorPlan;
    private static long otherPlan;
    private static long visitorTranscriptEntry;
    private static long visitorAssignment;
    private static long visitorGuardian;

    private static int counter;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("m3_m5_schema");
        MIGRATOR.migrateDistrict(district(db), dataSource());

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'm3m5', N'M3-M5 District')");
        home = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Home High')");
        center = insert("INSERT INTO dbo.schools (district_id, name, entity_type) VALUES (" + districtId
                + ", N'Career Center', N'unique_education_provider')");
        other = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Other High')");
        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-2027', '2026-07-01', '2027-06-30', 1)");
        long term = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYear + ", N'Semester 1', '2026-09-01', '2027-01-20', N'S1', 1)");
        gradingPeriod = insert("INSERT INTO dbo.grading_periods "
                + "(school_year_id, term_id, code, name, starts_on, ends_on) VALUES ("
                + schoolYear + ", " + term + ", N'Q1', N'Quarter 1', '2026-09-01', '2026-11-06')");

        courseMath = insert("INSERT INTO dbo.courses (district_id, course_code, title, credits, gpa_weight_tier) "
                + "VALUES (" + districtId + ", N'MTH301', N'AP Calculus', 1.00, N'advanced_placement')");
        courseAuto = insert("INSERT INTO dbo.courses (district_id, course_code, title, credits) "
                + "VALUES (" + districtId + ", N'CTE101', N'Auto Tech', 1.00)");

        secHome = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) "
                + "VALUES (" + schoolYear + ", " + term + ", " + home + ", " + courseMath + ", N'01')");
        secCenter = insert("INSERT INTO dbo.sections "
                + "(school_year_id, term_id, school_id, host_school_id, course_id, section_number) "
                + "VALUES (" + schoolYear + ", " + term + ", " + home + ", " + center + ", " + courseAuto + ", N'CTR1')");
        secOther = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) "
                + "VALUES (" + schoolYear + ", " + term + ", " + other + ", " + courseMath + ", N'O1')");

        districtAdmin = user("district-admin");
        homeSchoolAdmin = user("home-school-admin");
        homeRegistrar = user("home-registrar");
        hostRegistrar = user("host-registrar");
        homeTeacher = user("home-teacher");
        hostTeacher = user("host-teacher");
        spedDirector = user("sped-director");
        caseManager = user("case-manager");
        explicitGrantee = user("explicit-grantee");
        unassigned = user("unassigned");

        assign(districtAdmin, "district_admin", null);
        assign(homeSchoolAdmin, "school_admin", home);
        assign(homeRegistrar, "registrar", home);
        assign(hostRegistrar, "registrar", center);
        assign(homeTeacher, "teacher", home);
        assign(hostTeacher, "teacher", center);
        assign(spedDirector, "sped_director", null);
        assign(caseManager, "case_manager", home);
        assign(explicitGrantee, "teacher", other);

        execute("INSERT INTO dbo.section_teachers (section_id, user_id) VALUES ("
                + secHome + ", " + homeTeacher + "), (" + secCenter + ", " + hostTeacher + ")");

        // Custom field definitions (zero runtime DDL!)
        execute("INSERT INTO dbo.custom_field_definitions (entity_type, field_key, label, field_type, active) VALUES "
                + "(N'student', N'bus_route', N'Bus Route', N'text', 1), "
                + "(N'student', N'locker_number', N'Locker Number', N'number', 1), "
                + "(N'student', N'retired_field', N'Retired Field', N'text', 0)");

        // Visitor student: primary at Home High (0.50 FTE) + non-primary center_program at Career Center (0.50 FTE).
        visitor = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, custom_fields_json) "
                + "VALUES (" + home + ", N'VIS-1', N'Maya', N'Visitor', N'11', "
                + "N'{\"bus_route\":\"Route 14\",\"locker_number\":402,\"retired_field\":\"hidden\",\"unknown_key\":\"ignored\"}')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, fte, enrollment_role, is_primary) "
                + "VALUES (" + visitor + ", " + home + ", " + schoolYear + ", '2026-09-01', 0.50, N'home', 1), "
                + "(" + visitor + ", " + center + ", " + schoolYear + ", '2026-09-01', 0.50, N'center_program', 0)");

        otherStudent = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, custom_fields_json) "
                + "VALUES (" + other + ", N'OTH-1', N'Owen', N'Other', N'11', N'{\"bus_route\":\"Route 99\"}')");
        execute("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, fte, enrollment_role, is_primary) "
                + "VALUES (" + otherStudent + ", " + other + ", " + schoolYear + ", '2026-09-01', 1.00, N'home', 1)");

        execute("INSERT INTO dbo.student_schedules (student_id, section_id, start_date) VALUES "
                + "(" + visitor + ", " + secHome + ", '2026-09-01'), "
                + "(" + visitor + ", " + secCenter + ", '2026-09-01'), "
                + "(" + otherStudent + ", " + secOther + ", '2026-09-01')");

        visitorGuardian = insert("INSERT INTO dbo.guardians (first_name, last_name, email) "
                + "VALUES (N'Elena', N'Visitor', N'elena@example.test')");

        // Gradebook & Term Marks
        long cat = insert("INSERT INTO dbo.assignment_categories (section_id, name, weight_percent) "
                + "VALUES (" + secHome + ", N'Exams', 60.000)");
        visitorAssignment = insert("INSERT INTO dbo.assignments "
                + "(section_id, grading_period_id, category_id, title, points_possible, published) "
                + "VALUES (" + secHome + ", " + gradingPeriod + ", " + cat + ", N'Unit 1 Test', 100.00, 1)");
        execute("INSERT INTO dbo.term_marks "
                + "(student_id, section_id, grading_period_id, school_year_id, school_id, percentage, letter_grade, "
                + "gpa_points, credits_attempted, credits_earned, status) VALUES "
                + "(" + visitor + ", " + secHome + ", " + gradingPeriod + ", " + schoolYear + ", " + home
                + ", 94.500, N'A', 4.000, 1.00, 1.00, N'approved'), "
                + "(" + visitor + ", " + secCenter + ", " + gradingPeriod + ", " + schoolYear + ", " + center
                + ", 88.000, N'B+', 3.300, 0.50, 0.50, N'posted'), "
                + "(" + otherStudent + ", " + secOther + ", " + gradingPeriod + ", " + schoolYear + ", " + other
                + ", 91.000, N'A-', 3.700, 1.00, 1.00, N'approved')");

        // Transcript entries: 2 active + 1 retake-excluded for visitor (exact DECIMAL GPA check) + 1 for otherStudent
        visitorTranscriptEntry = insert("INSERT INTO dbo.transcript_entries "
                + "(student_id, school_year_id, school_id, course_code, course_title, term_label, letter_grade, "
                + "percentage, gpa_points, weighted_gpa_points, credits_attempted, credits_earned, course_level) "
                + "VALUES (" + visitor + ", " + schoolYear + ", " + home + ", N'MTH301', N'AP Calculus', N'S1', "
                + "N'A', 95.000, 4.000, 5.000, 1.00, 1.00, N'ap')");
        execute("INSERT INTO dbo.transcript_entries "
                + "(student_id, school_year_id, school_id, course_code, course_title, term_label, letter_grade, "
                + "percentage, gpa_points, weighted_gpa_points, credits_attempted, credits_earned, course_level, retake_excluded) VALUES "
                + "(" + visitor + ", " + schoolYear + ", " + home + ", N'ENG11', N'English 11', N'S1', "
                + "N'B', 85.000, 3.000, 3.000, 0.50, 0.50, N'regular', 0), "
                + "(" + visitor + ", " + schoolYear + ", " + home + ", N'ENG11', N'English 11 (Retake Excluded)', N'S1', "
                + "N'D', 62.000, 1.000, 1.000, 0.50, 0.00, N'regular', 1), "
                + "(" + otherStudent + ", " + schoolYear + ", " + other + ", N'MTH301', N'AP Calculus', N'S1', "
                + "N'A-', 91.000, 3.700, 4.700, 1.00, 1.00, N'ap', 0)");

        // Special Ed Support Plans
        visitorPlan = insert("INSERT INTO dbo.support_plans "
                + "(student_id, school_id, plan_type, status, effective_on, annual_review_due_on, reeval_due_on, "
                + "case_manager_user_id, primary_disability_code, lre_code, summary_json) VALUES ("
                + visitor + ", " + home + ", N'iep', N'active', '2026-09-01', '2027-09-01', '2029-09-01', "
                + caseManager + ", N'13', N'01', N'{\"source\":\"annual\"}')");
        execute("INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, applies_to_host_schools, active, sort_order) VALUES "
                + "(" + visitorPlan + ", N'testing', N'Extended time 1.5x on assessments', 1, 1, 10), "
                + "(" + visitorPlan + ", N'behavioral', N'Home-school counselor morning check-in', 0, 1, 20), "
                + "(" + visitorPlan + ", N'instructional', N'Inactive legacy accommodation', 1, 0, 30)");
        execute("INSERT INTO dbo.plan_goals (support_plan_id, domain, goal_text, progress_status) VALUES ("
                + visitorPlan + ", N'Reading Comprehension', N'Improve reading fluency to grade-level benchmark', N'on_track')");
        execute("INSERT INTO dbo.plan_service_minutes (support_plan_id, service_type, provider_role, minutes_per_period, frequency_unit) VALUES "
                + "(" + visitorPlan + ", N'Resource Room', N'Special Ed Teacher', 120.50, N'week'), "
                + "(" + visitorPlan + ", N'Speech Therapy', N'SLP', 30.25, N'week')");
        execute("INSERT INTO dbo.plan_clinical_notes (support_plan_id, student_id, note_type, title, body_ciphertext, kek_version, author_user_id) VALUES ("
                + visitorPlan + ", " + visitor + ", N'psych_eval', N'Triennial Psych Evaluation', "
                + "N'aes256gcm:v1:opaque-ciphertext-blob-never-plaintext', N'kek-v1', " + spedDirector + ")");

        otherPlan = insert("INSERT INTO dbo.support_plans "
                + "(student_id, school_id, plan_type, status, effective_on, primary_disability_code, lre_code) VALUES ("
                + otherStudent + ", " + other + ", N'plan_504', N'active', '2026-09-01', N'20', N'01')");
        execute("INSERT INTO dbo.plan_accommodations (support_plan_id, category, description, applies_to_host_schools, active) VALUES ("
                + otherPlan + ", N'environmental', N'Preferential front seating', 1, 1)");
        execute("INSERT INTO dbo.plan_clinical_notes (support_plan_id, student_id, note_type, title, body_ciphertext, kek_version) VALUES ("
                + otherPlan + ", " + otherStudent + ", N'clinical', N'Medical 504 Summary', "
                + "N'aes256gcm:v1:other-student-ciphertext', N'kek-v1')");
    }

    @AfterAll
    static void dropDatabase() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    // ---- Structural invariants -------------------------------------------------------------------------------

    @Test
    void v001ToV013MigrateCleanlyWithRcsiZeroSecurityPoliciesZeroCascadesAndZeroFloats() throws SQLException {
        assertThat(strings("SELECT version FROM dbo.flyway_schema_history WHERE success = 1 AND version IS NOT NULL "
                + "ORDER BY installed_rank"))
                .containsExactly("001", "002", "003", "004", "005", "006", "007", "008",
                        "009", "010", "011", "012", "013");

        assertThat(scalar("SELECT CAST(is_read_committed_snapshot_on AS INT) FROM sys.databases WHERE database_id = DB_ID()"))
                .isEqualTo(1);
        assertThat(scalar("SELECT CAST(snapshot_isolation_state AS INT) FROM sys.databases WHERE database_id = DB_ID()"))
                .isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM sys.security_policies")).isEqualTo(0);

        // Zero CASCADE foreign keys on any table added in V009-V013 (and anywhere except V004's role_permissions).
        assertThat(strings("SELECT CONCAT(OBJECT_NAME(parent_object_id), '.', name) FROM sys.foreign_keys "
                + "WHERE delete_referential_action <> 0 AND OBJECT_NAME(parent_object_id) <> 'role_permissions'"))
                .isEmpty();

        // Zero FLOAT/REAL columns across all V009-V013 tables.
        assertThat(strings("SELECT CONCAT(t.name, '.', c.name, ':', ty.name) "
                + "FROM sys.tables AS t "
                + "JOIN sys.columns AS c ON c.object_id = t.object_id "
                + "JOIN sys.types AS ty ON ty.user_type_id = c.user_type_id "
                + "WHERE ty.name IN ('float', 'real')"))
                .isEmpty();

        for (String table : NEW_TABLES) {
            assertThat(scalar("SELECT OBJECT_ID('dbo." + table + "', 'U')")).as("table " + table).isNotNull();
        }
        for (String view : NEW_VIEWS) {
            assertThat(scalar("SELECT OBJECT_ID('" + view + "', 'V')")).as("view " + view).isNotNull();
        }
    }

    // ---- Append-only transcript amendments & key constraints -------------------------------------------------

    @Test
    void transcriptAmendmentsAreStrictlyAppendOnlyAndRejectUpdateOrDelete() throws SQLException {
        long amendmentId = insert("INSERT INTO dbo.transcript_amendments "
                + "(transcript_entry_id, student_id, amendment_reason, prior_snapshot_json, new_snapshot_json, "
                + "requested_by_user_id, approved_by_user_id, approved_at) VALUES ("
                + visitorTranscriptEntry + ", " + visitor + ", N'Grade correction per teacher rubric audit', "
                + "N'{\"letter_grade\":\"A-\"}', N'{\"letter_grade\":\"A\"}', "
                + homeTeacher + ", " + homeRegistrar + ", SYSUTCDATETIME())");

        assertThat(errorCode("UPDATE dbo.transcript_amendments SET amendment_reason = N'Tampered' WHERE id = "
                + amendmentId)).isEqualTo(APPEND_ONLY_VIOLATION);
        assertThat(errorCode("DELETE FROM dbo.transcript_amendments WHERE id = " + amendmentId))
                .isEqualTo(APPEND_ONLY_VIOLATION);

        // Row survives untouched.
        assertThat(scalar("SELECT amendment_reason FROM dbo.transcript_amendments WHERE id = " + amendmentId))
                .isEqualTo("Grade correction per teacher rubric audit");

        // Blank reason and malformed JSON are refused by CHECK constraints.
        assertThat(errorCode("INSERT INTO dbo.transcript_amendments "
                + "(transcript_entry_id, student_id, amendment_reason, prior_snapshot_json, new_snapshot_json) VALUES ("
                + visitorTranscriptEntry + ", " + visitor + ", N'   ', N'{}', N'{}')"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
        assertThat(errorCode("INSERT INTO dbo.transcript_amendments "
                + "(transcript_entry_id, student_id, amendment_reason, prior_snapshot_json, new_snapshot_json) VALUES ("
                + visitorTranscriptEntry + ", " + visitor + ", N'Valid reason', N'{not-json', N'{}')"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    @Test
    void checkConstraintsEnforcePkceS256AiSingletonCountOnlySchedulesAndNoActionDeletes() throws SQLException {
        long clientId = insert("INSERT INTO dbo.oauth_clients (client_id, name, client_type, redirect_uris_json, allowed_scopes_json) "
                + "VALUES (N'mobile-app', N'Mobile App', N'public', N'[\"familyaccess://signed-in\"]', N'[\"family.read\"]')");

        // PKCE plain method refused; only S256 accepted.
        assertThat(errorCode("INSERT INTO dbo.oauth_auth_codes "
                + "(code_hash, oauth_client_id, user_id, redirect_uri, code_challenge, code_challenge_method, expires_at) VALUES "
                + "(N'hash-plain', " + clientId + ", " + homeRegistrar + ", N'familyaccess://signed-in', N'chal', N'plain', SYSUTCDATETIME())"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);

        // AI settings singleton row exists (id = 1, enabled = 0) and rejects id = 2.
        assertThat(scalar("SELECT CAST(enabled AS INT) FROM dbo.ai_district_settings WHERE id = 1")).isEqualTo(0);
        assertThat(errorCode("INSERT INTO dbo.ai_district_settings (id) VALUES (2)")).isEqualTo(CHECK_OR_FK_VIOLATION);

        // Scheduled reports cannot turn off count_only_verified.
        long reportId = insert("INSERT INTO dbo.custom_reports (title, blocks_json, owner_user_id) VALUES "
                + "(N'Chronic Absence', N'[{\"kind\":\"number\"}]', " + districtAdmin + ")");
        assertThat(errorCode("INSERT INTO dbo.report_schedules "
                + "(custom_report_id, cron_expr, count_only_verified) VALUES (" + reportId + ", N'0 6 * * 1-5', 0)"))
                .isEqualTo(CHECK_OR_FK_VIOLATION);

        // Invalid custom_fields_json rejected.
        assertThat(errorCode("UPDATE dbo.students SET custom_fields_json = N'{bad-json' WHERE id = " + visitor))
                .isEqualTo(CHECK_OR_FK_VIOLATION);

        // Deleting a student with academic/plan history fails with NO ACTION (547).
        assertThat(errorCode("DELETE FROM dbo.students WHERE id = " + visitor)).isEqualTo(CHECK_OR_FK_VIOLATION);
    }

    // ---- Set-based record_changes audit triggers -------------------------------------------------------------

    @Test
    void recordChangesTriggersCaptureActorUserIdAcrossM3AndM5TablesWithoutLeakingCiphertext() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("EXEC sp_set_session_context N'sis_actor_user_id', " + homeRegistrar);

            long scoreId = insertWith(c, "INSERT INTO dbo.gradebook_scores "
                    + "(assignment_id, student_id, raw_score, status_code, recorded_by_user_id) VALUES ("
                    + visitorAssignment + ", " + visitor + ", 92.50, N'scored', " + homeTeacher + ")");
            s.execute("UPDATE dbo.gradebook_scores SET raw_score = 96.00 WHERE id = " + scoreId);

            s.execute("UPDATE dbo.transcript_entries SET status = N'amended', letter_grade = N'A+', amended_at = SYSUTCDATETIME() "
                    + "WHERE id = " + visitorTranscriptEntry);
            // Restore visitorTranscriptEntry letter_grade for deterministic GPA/view assertions.
            s.execute("UPDATE dbo.transcript_entries SET letter_grade = N'A' WHERE id = " + visitorTranscriptEntry);

            long optOutId = insertWith(c, "INSERT INTO dbo.sms_opt_outs (phone_e164, opted_out, source, last_keyword) "
                    + "VALUES (N'+17345550199', 1, N'inbound_stop', N'STOP')");

            s.execute("UPDATE dbo.support_plans SET lre_code = N'02' WHERE id = " + visitorPlan);
            s.execute("UPDATE dbo.support_plans SET lre_code = N'01' WHERE id = " + visitorPlan);

            long noteId = insertWith(c, "INSERT INTO dbo.plan_clinical_notes "
                    + "(support_plan_id, student_id, note_type, title, body_ciphertext, kek_version, author_user_id) VALUES ("
                    + visitorPlan + ", " + visitor + ", N'clinical', N'Speech Eval Update', "
                    + "N'aes256gcm:v1:super-secret-clinical-ciphertext', N'kek-v2', " + spedDirector + ")");

            long waiverId = insertWith(c, "INSERT INTO dbo.student_ferpa_waivers "
                    + "(student_id, guardian_id, waiver_type, effective_on, recorded_by_user_id) VALUES ("
                    + visitor + ", " + visitorGuardian + ", N'student_consent', '2026-09-01', " + homeRegistrar + ")");

            long residencyId = insertWith(c, "INSERT INTO dbo.residency_change_requests "
                    + "(student_id, school_id, submitted_by_user_id, proposed_address_json) VALUES ("
                    + visitor + ", " + home + ", " + homeRegistrar + ", N'{\"street\":\"123 Main St\"}')");

            long webhookId = insertWith(c, "INSERT INTO dbo.webhook_endpoints (name, url, secret_ciphertext, events_json) VALUES "
                    + "(N'SIS Sync', N'https://hooks.example.test/sis', N'aes256gcm:v1:webhook-secret-blob', N'[\"student.updated\"]')");

            assertThat(auditChanges("gradebook_scores", scoreId))
                    .anyMatch(row -> row.equals("UPDATE raw_score 92.50 -> 96.00 by " + homeRegistrar));
            assertThat(auditChanges("transcript_entries", visitorTranscriptEntry))
                    .anyMatch(row -> row.equals("UPDATE status posted -> amended by " + homeRegistrar));
            assertThat(auditChanges("sms_opt_outs", optOutId))
                    .anyMatch(row -> row.equals("INSERT phone_e164 null -> +17345550199 by " + homeRegistrar));
            assertThat(auditChanges("support_plans", visitorPlan))
                    .anyMatch(row -> row.equals("UPDATE lre_code 01 -> 02 by " + homeRegistrar));
            assertThat(auditChanges("plan_clinical_notes", noteId))
                    .anyMatch(row -> row.equals("INSERT title null -> Speech Eval Update by " + homeRegistrar))
                    .anyMatch(row -> row.startsWith("INSERT body_ciphertext_sha256 null -> ") && row.endsWith(" by " + homeRegistrar))
                    .noneMatch(row -> row.contains("super-secret-clinical-ciphertext"));
            assertThat(auditChanges("student_ferpa_waivers", waiverId))
                    .anyMatch(row -> row.equals("INSERT waiver_type null -> student_consent by " + homeRegistrar));
            assertThat(auditChanges("residency_change_requests", residencyId))
                    .anyMatch(row -> row.equals("INSERT status null -> pending by " + homeRegistrar));
            assertThat(auditChanges("webhook_endpoints", webhookId))
                    .anyMatch(row -> row.equals("INSERT name null -> SIS Sync by " + homeRegistrar))
                    .noneMatch(row -> row.contains("webhook-secret-blob"));
        }
    }

    // ---- sis_query base table DENY & missing/blank/garbage session context -----------------------------------

    @Test
    void sisQueryIsDeniedDirectSelectOnEveryNewBaseTableAndHelper() {
        for (String table : NEW_TABLES) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(db), districtAdmin, "SELECT * FROM dbo." + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("dbo." + table).isNotNull();
            assertThat(denied.sqlErrorCode()).as("dbo." + table).isEqualTo(PERMISSION_DENIED);
        }

        SisQueryException helperDenied = catchThrowableOfType(
                () -> RUNNER.queryAsUser(district(db), districtAdmin,
                        "SELECT * FROM sis_internal.student_has_plan_reach(" + visitor + ", N'clinical_notes')", TIMEOUT),
                SisQueryException.class);
        assertThat(helperDenied).isNotNull();
        assertThat(helperDenied.sqlErrorCode()).isEqualTo(PERMISSION_DENIED);
    }

    @Test
    void unsetBlankOrNonNumericSessionUserIdSeesZeroRowsAcrossAllNewViews() throws SQLException {
        for (String setContext : List.of(
                "",
                "EXEC sp_set_session_context N'sis_user_id', N'', @read_only = 1",
                "EXEC sp_set_session_context N'sis_user_id', N'not-a-number', @read_only = 1")) {
            try (Connection c = connect(); Statement s = c.createStatement()) {
                if (!setContext.isEmpty()) {
                    s.execute(setContext);
                }
                s.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
                for (String view : NEW_VIEWS) {
                    try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + view)) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getInt(1))
                                .as(view + " with context [" + setContext + "]")
                                .isEqualTo(0);
                    }
                }
            }
        }
    }

    // ---- Cross-campus FERPA & M3 GPA/Transcript views --------------------------------------------------------

    @Test
    void crossCampusHostStaffNeverSeeHomeTranscriptsGpaCustomFieldsOrActivePlansAndOnlySeeHostAccommodations() {
        for (long hostUser : List.of(hostTeacher, hostRegistrar)) {
            String label = hostUser == hostTeacher ? "hostTeacher" : "hostRegistrar";

            // Term marks: host staff see ONLY the hosted Career Center section mark, NOT Home High's mark.
            assertThat(queryColumn(hostUser, "SELECT course_code FROM reporting.term_marks_v ORDER BY course_code", "course_code"))
                    .as(label + " term_marks_v")
                    .containsExactly("CTE101");

            // Transcripts & GPA: 0 rows!
            assertThat(queryColumn(hostUser, "SELECT sis_id FROM reporting.transcript_entries_v", "sis_id"))
                    .as(label + " transcript_entries_v")
                    .isEmpty();
            assertThat(queryColumn(hostUser, "SELECT sis_id FROM reporting.gpa_summary_v", "sis_id"))
                    .as(label + " gpa_summary_v")
                    .isEmpty();

            // Custom fields: 0 rows!
            assertThat(queryColumn(hostUser, "SELECT field_key FROM reporting.student_custom_fields_v", "field_key"))
                    .as(label + " student_custom_fields_v")
                    .isEmpty();

            // Active plans & restricted details: 0 rows!
            assertThat(queryColumn(hostUser, "SELECT sis_id FROM reporting_plans.active_plans_v", "sis_id"))
                    .as(label + " active_plans_v")
                    .isEmpty();
            assertThat(queryColumn(hostUser, "SELECT sis_id FROM restricted.plan_details_v", "sis_id"))
                    .as(label + " plan_details_v")
                    .isEmpty();

            // Accommodations: ONLY visitor's active accommodations with applies_to_host_schools = 1!
            assertThat(queryColumn(hostUser,
                    "SELECT description FROM reporting_plans.accommodations_v ORDER BY sort_order", "description"))
                    .as(label + " accommodations_v")
                    .containsExactly("Extended time 1.5x on assessments");
        }
    }

    @Test
    void gpaSummaryComputesExactDecimalUnweightedAndWeightedGpaExcludingRetakesAndRespectsSchoolScope() {
        // Home registrar sees visitor ONLY (NOT otherStudent) with exact BigDecimal math:
        //   (4.000 * 1.00 + 3.000 * 0.50) / 1.50 = 5.500 / 1.50 = 3.667 unweighted
        //   (5.000 * 1.00 + 3.000 * 0.50) / 1.50 = 6.500 / 1.50 = 4.333 weighted
        //   credits_attempted = 1.50, credits_earned = 1.50 (retake_excluded = 1 row excluded!)
        SisQueryResult homeResult = RUNNER.queryAsUser(district(db), homeRegistrar,
                "SELECT sis_id, credits_attempted, credits_earned, unweighted_gpa, weighted_gpa "
                        + "FROM reporting.gpa_summary_v ORDER BY sis_id", TIMEOUT);
        assertThat(homeResult.rows()).hasSize(1);
        Map<String, Object> row = homeResult.rows().get(0);
        assertThat(row.get("sis_id")).isEqualTo("VIS-1");
        assertThat(new BigDecimal(row.get("credits_attempted").toString())).isEqualByComparingTo("1.50");
        assertThat(new BigDecimal(row.get("credits_earned").toString())).isEqualByComparingTo("1.50");
        assertThat(new BigDecimal(row.get("unweighted_gpa").toString())).isEqualByComparingTo("3.667");
        assertThat(new BigDecimal(row.get("weighted_gpa").toString())).isEqualByComparingTo("4.333");

        // District admin sees both students.
        assertThat(queryColumn(districtAdmin, "SELECT sis_id FROM reporting.gpa_summary_v ORDER BY sis_id", "sis_id"))
                .containsExactly("OTH-1", "VIS-1");

        // Home teacher sees 0 transcript/GPA rows (no data.transcripts, own_classes only).
        assertThat(queryColumn(homeTeacher, "SELECT sis_id FROM reporting.transcript_entries_v", "sis_id")).isEmpty();
        assertThat(queryColumn(homeTeacher, "SELECT sis_id FROM reporting.gpa_summary_v", "sis_id")).isEmpty();
    }

    // ---- Custom fields JSON_VALUE / OPENJSON proof -----------------------------------------------------------

    @Test
    void studentCustomFieldsViewSurfacesActiveAllowedFieldsForInScopeStudentsOnlyWithZeroDdl() {
        // Home registrar sees visitor's active allowed fields (bus_route, locker_number) — NOT retired_field,
        // NOT unknown_key, and NOT otherStudent's custom fields.
        SisQueryResult homeFields = RUNNER.queryAsUser(district(db), homeRegistrar,
                "SELECT sis_id, field_key, field_value FROM reporting.student_custom_fields_v ORDER BY sis_id, field_key",
                TIMEOUT);
        assertThat(homeFields.rows()).containsExactly(
                Map.of("sis_id", "VIS-1", "field_key", "bus_route", "field_value", "Route 14"),
                Map.of("sis_id", "VIS-1", "field_key", "locker_number", "field_value", "402"));

        // District admin sees both students' active defined custom fields.
        assertThat(queryColumn(districtAdmin,
                "SELECT CONCAT(sis_id, ':', field_key, '=', field_value) AS kv "
                        + "FROM reporting.student_custom_fields_v ORDER BY sis_id, field_key", "kv"))
                .containsExactly("OTH-1:bus_route=Route 99", "VIS-1:bus_route=Route 14", "VIS-1:locker_number=402");
    }

    // ---- Special Ed reporting_plans & restricted clinical notes proof ----------------------------------------

    @Test
    void restrictedPlanDetailsAreHiddenFromGeneralStaffAndVisibleOnlyToSpedDirectorCaseloadCaseManagerAndExplicitGrantees()
            throws SQLException {
        // General teacher, registrar, home school admin, district admin, and unassigned see 0 rows in restricted.plan_details_v.
        for (long nonClinicalUser : List.of(homeTeacher, homeRegistrar, homeSchoolAdmin, districtAdmin, explicitGrantee, unassigned)) {
            assertThat(queryColumn(nonClinicalUser, "SELECT sis_id FROM restricted.plan_details_v", "sis_id"))
                    .as("restricted.plan_details_v for user " + nonClinicalUser)
                    .isEmpty();
        }

        // Home school admin sees active plan metadata + all active accommodations for Home High, NOT Other High.
        assertThat(queryColumn(homeSchoolAdmin, "SELECT sis_id FROM reporting_plans.active_plans_v", "sis_id"))
                .containsExactly("VIS-1");
        assertThat(queryColumn(homeSchoolAdmin,
                "SELECT description FROM reporting_plans.accommodations_v ORDER BY sort_order", "description"))
                .containsExactly("Extended time 1.5x on assessments", "Home-school counselor morning check-in");

        // Home teacher sees BOTH accommodations for visitor (home non-hosted section) and 0 active_plans_v rows.
        assertThat(queryColumn(homeTeacher, "SELECT sis_id FROM reporting_plans.active_plans_v", "sis_id")).isEmpty();
        assertThat(queryColumn(homeTeacher,
                "SELECT description FROM reporting_plans.accommodations_v ORDER BY sort_order", "description"))
                .containsExactly("Extended time 1.5x on assessments", "Home-school counselor morning check-in");

        // SpEd director sees both plans in restricted.plan_details_v with exact DECIMAL service minutes and metadata only.
        SisQueryResult spedDetails = RUNNER.queryAsUser(district(db), spedDirector,
                "SELECT sis_id, primary_disability_code, total_service_minutes, has_clinical_notes, clinical_notes_meta_json "
                        + "FROM restricted.plan_details_v ORDER BY sis_id", TIMEOUT);
        assertThat(spedDetails.rows()).hasSize(2);
        Map<String, Object> visitorRow = spedDetails.rows().get(1);
        assertThat(visitorRow.get("sis_id")).isEqualTo("VIS-1");
        assertThat(visitorRow.get("primary_disability_code")).isEqualTo("13");
        assertThat(new BigDecimal(visitorRow.get("total_service_minutes").toString())).isEqualByComparingTo("150.75");
        assertThat(visitorRow.get("has_clinical_notes")).isEqualTo(true);
        assertThat(visitorRow.get("clinical_notes_meta_json").toString())
                .contains("has_ciphertext")
                .doesNotContain("opaque-ciphertext-blob-never-plaintext");

        // Case manager sees ONLY their caseload student (visitor), NOT otherStudent.
        assertThat(queryColumn(caseManager, "SELECT sis_id FROM restricted.plan_details_v", "sis_id"))
                .containsExactly("VIS-1");
        assertThat(queryColumn(caseManager, "SELECT sis_id FROM reporting_plans.active_plans_v", "sis_id"))
                .containsExactly("VIS-1");

        // Explicit clinical_notes grant opens visitor's plan ONLY; revoking immediately closes access.
        long grantId = insert("INSERT INTO dbo.plan_access_grants (support_plan_id, user_id, grant_level, granted_by_user_id) "
                + "VALUES (" + visitorPlan + ", " + explicitGrantee + ", N'clinical_notes', " + spedDirector + ")");
        try {
            assertThat(queryColumn(explicitGrantee, "SELECT sis_id FROM restricted.plan_details_v", "sis_id"))
                    .containsExactly("VIS-1");
        } finally {
            execute("UPDATE dbo.plan_access_grants SET revoked_at = SYSUTCDATETIME() WHERE id = " + grantId);
        }
        assertThat(queryColumn(explicitGrantee, "SELECT sis_id FROM restricted.plan_details_v", "sis_id")).isEmpty();

        // Defense-in-depth: AI mode (sis_ai_mode = 1) blocks restricted.plan_details_v even for spedDirector!
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("EXEC sp_set_session_context N'sis_user_id', " + spedDirector + ", @read_only = 1");
            s.execute("EXEC sp_set_session_context N'sis_ai_mode', 1, @read_only = 1");
            s.execute("EXECUTE AS USER = 'sis_query' WITH NO REVERT");
            try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM restricted.plan_details_v")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(0);
            }
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------------

    private static List<String> queryColumn(long userId, String sql, String column) {
        SisQueryResult result = RUNNER.queryAsUser(district(db), userId, sql, TIMEOUT);
        return result.rows().stream().map(r -> String.valueOf(r.get(column))).toList();
    }

    private static List<String> auditChanges(String table, long recordId) throws SQLException {
        return strings("SELECT CONCAT(operation, ' ', column_name, ' ', ISNULL(old_value, 'null'), ' -> ', "
                + "ISNULL(new_value, 'null'), ' by ', ISNULL(CAST(actor_user_id AS NVARCHAR(20)), 'null')) "
                + "FROM dbo.record_changes WHERE table_name = N'" + table + "' AND record_id = " + recordId
                + " ORDER BY id");
    }

    private static long user(String prefix) throws SQLException {
        return insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + prefix + "-" + (++counter)
                + "@m3m5.test', N'" + prefix + "')");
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
        return DriverManager.getConnection(SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static org.springframework.jdbc.datasource.DriverManagerDataSource dataSource() {
        return new org.springframework.jdbc.datasource.DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district(String database) {
        return new TenantDescriptor(
                "m3m5", "M3-M5 District", Set.of("m3m5.test"), SharedSqlServer.jdbcUrl(database), null,
                SharedSqlServer.username(), SharedSqlServer.password(), null, null, TenantDescriptor.STATUS_ACTIVE);
    }
}
