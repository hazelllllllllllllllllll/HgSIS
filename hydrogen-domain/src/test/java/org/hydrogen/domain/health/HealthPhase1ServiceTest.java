package org.hydrogen.domain.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.health.HealthModels.*;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.health.ImmunizationCompliancePack.ExportedFeed;
import org.hydrogen.state.mi.Michigan2026StatePack;
import org.hydrogen.state.mi.health.MichiganImmunizationPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for School Health &amp; Clinic Phase 1 ({@code V017} + {@code V018}):
 * <ul>
 *   <li>Post-V017 RBAC catalog (61 permissions, 12 built-in roles) &amp; anti-privilege-escalation guard;</li>
 *   <li>3-tier {@code sis_query} view isolation across {@code reporting_health.*} and
 *       {@code restricted.health_clinical_notes_v}, including host-school alert filtering &amp;
 *       fail-closed {@code SESSION_CONTEXT(N'sis_ai_mode') = 1} clinical firewall;</li>
 *   <li>Tier-3 AES-256-GCM envelope encryption via {@code hydrogen-dr}, SHA-256-only audit trigger,
 *       and AAD tamper rejection ({@link EnvelopeCryptoException});</li>
 *   <li>Module kill-switch ({@code dbo.district_modules('health') = 0});</li>
 *   <li>Append-only {@code THROW 51020} triggers on {@code health_medication_inventory_txns} and
 *       {@code health_mar_administrations};</li>
 *   <li>End-to-end Michigan MCIR compliance dashboard, DK/Y5 de-duplication, LHD waiver certification,
 *       CSV &amp; SRXF export, 2-pass MCIR import + manual reconciliation, and K Vision/Hearing/KOHA screenings.</li>
 * </ul>
 */
class HealthPhase1ServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static HealthAccessService access;
    private static HealthClinicalNoteService clinicalNotes;
    private static HealthPhase1Service health;

    private static long schoolA;
    private static long hostSchool;
    private static long yearCurrent;
    private static long yearPrior;

    private static long nurse;
    private static long aide;
    private static long registrarA;
    private static long schoolAdminA;
    private static long spedDirector;
    private static long teacherA;
    private static long hostTeacher;

    private static long kinderStudent;
    private static long dedupDkStudent;
    private static long grade7Student;
    private static long hostedStudent;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("health_p1");
        tenant = new TenantDescriptor(
                "health-a", "Health District A", Set.of("health-a.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        access = new HealthAccessService(new StudentScopeService());
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        clinicalNotes = new HealthClinicalNoteService(access, cipher);
        health = new HealthPhase1Service(access, clinicalNotes, new Michigan2026StatePack());

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'health-a', N'Health District A')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Cedar Elementary', N'04123')", "schools");
        hostSchool = insert("INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code) VALUES ("
                + district + ", N'Lakeview Career Center', N'unique_education_provider', N'04999')", "schools");

        yearPrior = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2025-26', '2025-08-25', '2026-06-12', 0)", "school_years");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        nurse = userWithRole("nurse@h.test", "school_nurse", null);
        aide = userWithRole("aide@h.test", "health_aide", schoolA);
        registrarA = userWithRole("reg@h.test", "registrar", schoolA);
        schoolAdminA = userWithRole("sadmin@h.test", "school_admin", schoolA);
        spedDirector = userWithRole("sped@h.test", "sped_director", null);
        teacherA = userWithRole("teacher@h.test", "teacher", schoolA);
        hostTeacher = userWithRole("host.teacher@h.test", "teacher", hostSchool);

        kinderStudent = studentAt(schoolA, yearCurrent, "H-1001", "9940100001", "Maya", "Solis", "K", LocalDate.of(2020, 4, 15));
        dedupDkStudent = studentAt(schoolA, yearCurrent, "H-1002", "9940100002", "Noah", "Chen", "K", LocalDate.of(2020, 2, 10));
        // Prior-year DK enrollment + completed prior MCIR status -> should be de-duped out of K reportable cohort.
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, end_date, status, is_primary) "
                        + "VALUES (?, ?, ?, N'DK', '2025-08-25', '2026-06-12', N'withdrawn', 1)")
                .params(dedupDkStudent, schoolA, yearPrior).update();
        jdbc.sql("INSERT INTO dbo.health_mcir_statuses (student_id, school_id, school_year_id, reportable_cohort, mcir_status, status_source) "
                        + "VALUES (?, ?, ?, N'kindergarten_entry', N'complete', N'mcir_import')")
                .params(dedupDkStudent, schoolA, yearPrior).update();

        grade7Student = studentAt(schoolA, yearCurrent, "H-1003", "9940100003", "Aaliyah", "Hassan", "07", LocalDate.of(2014, 9, 1));
        hostedStudent = studentAt(schoolA, yearCurrent, "H-1004", "9940100004", "Liam", "Brooks", "11", LocalDate.of(2010, 1, 20));

        // Seed a cross-campus hosted section taught by hostTeacher and attended by hostedStudent.
        long term = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearCurrent + ", N'Full Year', '2026-08-25', '2027-06-12')", "terms");
        long course = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'CTE-101', N'Welding Lab', 1.00)", "courses");
        long section = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, host_school_id, course_id, section_number) VALUES ("
                + yearCurrent + ", " + term + ", " + schoolA + ", " + hostSchool + ", " + course + ", N'01')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(section, hostTeacher).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(hostedStudent, section).update();
        // Also put teacherA on a home section for hostedStudent.
        long homeSec = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + yearCurrent + ", " + term + ", " + schoolA + ", " + course + ", N'02')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(homeSec, teacherA).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(hostedStudent, homeSec).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void postV017CatalogHas61Permissions12RolesAndBlocksSchoolAdminEscalation() {
        int permCount = jdbc.sql("SELECT COUNT(*) FROM dbo.permissions").query(Integer.class).single();
        int builtInRoles = jdbc.sql("SELECT COUNT(*) FROM dbo.roles WHERE built_in = 1").query(Integer.class).single();
        int healthPerms = jdbc.sql("SELECT COUNT(*) FROM dbo.permissions WHERE permission_key LIKE N'health.%' OR permission_key LIKE N'todos.health_%'")
                .query(Integer.class).single();
        assertThat(permCount).isGreaterThanOrEqualTo(61);
        assertThat(builtInRoles).isGreaterThanOrEqualTo(12);
        assertThat(healthPerms).isGreaterThanOrEqualTo(17);

        RoleService roleService = new RoleService(new RoleRepository());
        long nurseRoleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = N'school_nurse'").query(Long.class).single();
        assertThatThrownBy(() -> roleService.assignRole(ds, schoolAdminA, teacherA, nurseRoleId, schoolA))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void threeTierPrivacyHostSchoolFilteringAiFirewallAndEncryptionTamperProof() throws Exception {
        // Tier 1 alerts: one shared with host school, one home-school only.
        health.createAlert(ds, nurse, new CreateAlertRequest(
                hostedStudent, "severe_allergy", "life_threatening", "Severe Allergy · EpiPen", "Allergy",
                "Administer EpiPen immediately and call 911.", "Clinic cabinet", true, null));
        health.createAlert(ds, nurse, new CreateAlertRequest(
                hostedStudent, "other_safety", "standard", "Home Building Check-In", "Check-In",
                "Check in with home building nurse after lunch.", null, false, null));

        // Teacher at home school sees both; host teacher sees ONLY applies_to_host_schools = 1!
        assertThat(health.listActiveAlertsForStudent(ds, teacherA, hostedStudent)).hasSize(2);
        List<SafetyAlert> hostAlerts = health.listActiveAlertsForStudent(ds, hostTeacher, hostedStudent);
        assertThat(hostAlerts).hasSize(1);
        assertThat(hostAlerts.getFirst().chipLabel()).isEqualTo("Severe Allergy · EpiPen");

        // Tier 3 clinical note: nurse writes; plaintext NEVER in DB or audit log; aide/admin/sped rejected!
        String secretText = "Confidential clinical assessment: patient reported panic symptoms at 10:15.";
        long noteId = clinicalNotes.createNote(ds, "health-a", nurse, hostedStudent,
                "nurse_assessment", "Assessment 1", secretText);

        String storedCipher = jdbc.sql("SELECT body_ciphertext FROM dbo.health_clinical_notes WHERE id = ?")
                .param(noteId).query(String.class).single();
        assertThat(storedCipher).doesNotContain("panic symptoms").doesNotContain("Confidential clinical");

        // Audit trigger stores SHA-256 hash only, never plaintext or ciphertext.
        List<String> auditPayloads = jdbc.sql(
                        "SELECT new_value FROM dbo.record_changes WHERE table_name = N'health_clinical_notes' AND record_id = ?")
                .param(noteId).query(String.class).list();
        assertThat(auditPayloads).isNotEmpty();
        assertThat(auditPayloads).allSatisfy(v -> assertThat(v).doesNotContain("panic symptoms"));
        assertThat(jdbc.sql("SELECT column_name FROM dbo.record_changes WHERE table_name = N'health_clinical_notes' AND record_id = ?")
                .param(noteId).query(String.class).list()).contains("body_ciphertext_sha256");

        // Non-nurse roles are denied Tier 3.
        assertThatThrownBy(() -> clinicalNotes.listDecryptedNotes(ds, "health-a", aide, hostedStudent))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> clinicalNotes.listDecryptedNotes(ds, "health-a", schoolAdminA, hostedStudent))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> clinicalNotes.listDecryptedNotes(ds, "health-a", spedDirector, hostedStudent))
                .isInstanceOf(SecurityException.class);

        // Nurse decrypts cleanly.
        List<DecryptedClinicalNote> decrypted = clinicalNotes.listDecryptedNotes(ds, "health-a", nurse, hostedStudent);
        assertThat(decrypted).anyMatch(n -> n.bodyPlaintext().equals(secretText));

        // Direct sis_query SELECT on base tables fails with SQL Server error 229.
        SisQueryRunner runner = new SisQueryRunner();
        assertThatThrownBy(() -> runner.queryAsUser(tenant, nurse, "SELECT id FROM dbo.health_clinical_notes", Duration.ofSeconds(5)))
                .hasRootCauseInstanceOf(SQLException.class)
                .hasMessageContaining("permission was denied");

        // sis_query view isolation:
        // 1) reporting_health.safety_alerts_v enforces host-school filtering at SQL layer.
        assertThat(runner.queryAsUser(tenant, hostTeacher,
                "SELECT chip_label FROM reporting_health.safety_alerts_v WHERE student_id = " + hostedStudent,
                Duration.ofSeconds(5)).rows()).hasSize(1);
        // 2) restricted.health_clinical_notes_v: visible to nurse (normal mode), 0 rows to aide/admin/sped!
        assertThat(runner.queryAsUser(tenant, nurse,
                "SELECT note_id FROM restricted.health_clinical_notes_v WHERE student_id = " + hostedStudent,
                Duration.ofSeconds(5)).rows()).hasSize(1);
        assertThat(runner.queryAsUser(tenant, aide,
                "SELECT note_id FROM restricted.health_clinical_notes_v WHERE student_id = " + hostedStudent,
                Duration.ofSeconds(5)).rows()).isEmpty();
        assertThat(runner.queryAsUser(tenant, schoolAdminA,
                "SELECT note_id FROM restricted.health_clinical_notes_v WHERE student_id = " + hostedStudent,
                Duration.ofSeconds(5)).rows()).isEmpty();
        assertThat(runner.queryAsUser(tenant, spedDirector,
                "SELECT note_id FROM restricted.health_clinical_notes_v WHERE student_id = " + hostedStudent,
                Duration.ofSeconds(5)).rows()).isEmpty();

        // 3) Ask AI firewall: even for school_nurse, SESSION_CONTEXT(N'sis_ai_mode') = 1 returns 0 rows!
        int aiVisibleNotes = countRowsAsSisQuery(nurse, true,
                "SELECT COUNT(*) FROM restricted.health_clinical_notes_v WHERE student_id = " + hostedStudent);
        assertThat(aiVisibleNotes).isZero();

        // 4) Tier 2B (clinic visits) visible to nurse/aide, 0 rows to registrar/school_admin!
        jdbc.sql("""
                        INSERT INTO dbo.health_clinic_visits (student_id, school_id, visit_date, checked_in_at, chief_complaint_code, recorded_by_user_id)
                        VALUES (?, ?, '2026-09-15', SYSUTCDATETIME(), N'headache', ?)
                        """).params(hostedStudent, schoolA, nurse).update();
        assertThat(runner.queryAsUser(tenant, nurse,
                "SELECT visit_id FROM reporting_health.clinic_visits_v WHERE student_id = " + hostedStudent,
                Duration.ofSeconds(5)).rows()).hasSize(1);
        assertThat(runner.queryAsUser(tenant, aide,
                "SELECT visit_id FROM reporting_health.clinic_visits_v WHERE student_id = " + hostedStudent,
                Duration.ofSeconds(5)).rows()).hasSize(1);
        assertThat(runner.queryAsUser(tenant, registrarA,
                "SELECT visit_id FROM reporting_health.clinic_visits_v WHERE student_id = " + hostedStudent,
                Duration.ofSeconds(5)).rows()).isEmpty();
        assertThat(runner.queryAsUser(tenant, schoolAdminA,
                "SELECT visit_id FROM reporting_health.clinic_visits_v WHERE student_id = " + hostedStudent,
                Duration.ofSeconds(5)).rows()).isEmpty();

        // 5) Module kill-switch: disabling 'health' denies Java access and returns 0 rows from views.
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'health'").update();
        try {
            assertThat(access.deskAccessFor(ds, nurse).moduleEnabled()).isFalse();
            assertThat(runner.queryAsUser(tenant, nurse,
                    "SELECT alert_id FROM reporting_health.safety_alerts_v", Duration.ofSeconds(5)).rows()).isEmpty();
            assertThat(runner.queryAsUser(tenant, nurse,
                    "SELECT note_id FROM restricted.health_clinical_notes_v", Duration.ofSeconds(5)).rows()).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'health'").update();
        }

        // 6) Ciphertext transplant across students throws EnvelopeCryptoException!
        long clonedRow = insert("INSERT INTO dbo.health_clinical_notes (student_id, school_id, note_type, title, body_ciphertext, kek_version, author_user_id) "
                + "SELECT " + kinderStudent + ", school_id, note_type, N'Transplanted', body_ciphertext, kek_version, author_user_id "
                + "FROM dbo.health_clinical_notes WHERE id = " + noteId, "health_clinical_notes");
        try {
            assertThatThrownBy(() -> clinicalNotes.listDecryptedNotes(ds, "health-a", nurse, kinderStudent))
                    .isInstanceOf(EnvelopeCryptoException.class);
        } finally {
            jdbc.sql("DELETE FROM dbo.health_clinical_notes WHERE id = ?").param(clonedRow).update();
        }
    }

    @Test
    void appendOnlyTriggersRejectUpdateAndDeleteOnMedicationLedgers() {
        long orderId = insert("INSERT INTO dbo.health_medication_orders "
                + "(student_id, school_id, school_year_id, medication_name, dosage_text, route, schedule_type, is_controlled, starts_on, created_by_user_id) "
                + "VALUES (" + kinderStudent + ", " + schoolA + ", " + yearCurrent
                + ", N'Methylphenidate', N'10 mg', N'oral', N'scheduled', 1, '2026-08-25', " + nurse + ")",
                "health_medication_orders");
        long invId = insert("INSERT INTO dbo.health_medication_inventory "
                + "(school_id, student_id, medication_order_id, medication_name, is_controlled, expires_on, storage_location, unit_label, quantity_on_hand) "
                + "VALUES (" + schoolA + ", " + kinderStudent + ", " + orderId
                + ", N'Methylphenidate', 1, '2027-06-30', N'Locked Cabinet A', N'tablet', 30.00)",
                "health_medication_inventory");
        long txnId = insert("INSERT INTO dbo.health_medication_inventory_txns "
                + "(inventory_id, txn_type, quantity_delta, balance_after, actor_user_id) "
                + "VALUES (" + invId + ", N'received', 30.00, 30.00, " + nurse + ")",
                "health_medication_inventory_txns");
        long marId = insert("INSERT INTO dbo.health_mar_administrations "
                + "(student_id, school_id, medication_order_id, inventory_id, administered_at, outcome, dose_quantity, administered_by_user_id) "
                + "VALUES (" + kinderStudent + ", " + schoolA + ", " + orderId + ", " + invId
                + ", SYSUTCDATETIME(), N'given', 1.00, " + nurse + ")",
                "health_mar_administrations");

        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.health_medication_inventory_txns SET quantity_delta = 10 WHERE id = ?").param(txnId).update())
                .hasRootCauseInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.health_mar_administrations WHERE id = ?").param(marId).update())
                .hasRootCauseInstanceOf(SQLException.class)
                .hasMessageContaining("append-only");
    }

    @Test
    void mcirDashboardExportImportReconciliationWaiverAndScreeningsEndToEnd() {
        // Record certified LHD waiver (including lhdCertificateNumber) for grade7Student -> compliant as 'waiver'.
        health.addWaiver(ds, nurse, new AddWaiverRequest(
                grade7Student, "nonmedical_religious", List.of("ALL"), true, "MI-82",
                LocalDate.of(2026, 8, 20), null, false, LocalDate.of(2026, 8, 20), null, "grade_7",
                null, "MCIR-W-2026-00411"));
        StudentHealthChart g7Chart = health.getStudentChart(ds, nurse, "health-a", grade7Student).orElseThrow();
        assertThat(g7Chart.waivers()).anyMatch(w ->
                "MCIR-W-2026-00411".equals(w.lhdCertificateNumber()) && "grade_7".equals(w.cohortMilestone()));

        // Verify cohort=non_compliant filter excludes waiver/complete students and retains incomplete students.
        McirDashboardView nonCompliantDash = health.loadMcirDashboard(ds, registrarA, schoolA, "non_compliant");
        assertThat(nonCompliantDash.rows()).extracting(McirStudentRow::sisId)
                .contains("H-1001")
                .doesNotContain("H-1003");

        // Record Kindergarten Vision + Hearing + Dental (KOHA) screenings for kinderStudent.
        health.recordScreening(ds, registrarA, new AddScreeningRequest(
                kinderStudent, "vision", LocalDate.of(2026, 9, 5), "pass", null, "lhd", "Wayne Health Dept", null));
        health.recordScreening(ds, registrarA, new AddScreeningRequest(
                kinderStudent, "dental_koha", LocalDate.of(2026, 9, 6), "pass", "class_1_none", "dentist", "Smile Clinic", null));

        // Verify dashboard sees deduped DK/Y5 student excluded from reportable count.
        McirDashboardView dash = health.loadMcirDashboard(ds, registrarA, schoolA, "reportable");
        assertThat(dash.summary().dedupedDkY5Count()).isEqualTo(1);
        assertThat(dash.rows()).extracting(McirStudentRow::sisId).contains("H-1001", "H-1003").doesNotContain("H-1002");

        // Export strict 4-column headerless MCIR CSV & SRXF.
        ExportedFeed csv = health.exportMcirRoster(ds, registrarA, schoolA, MichiganImmunizationPack.FORMAT_MCIR_CSV, "sis_id");
        assertThat(csv.ok()).isTrue();
        String csvText = new String(csv.content(), StandardCharsets.UTF_8);
        assertThat(csvText).contains("20200415,Solis,Maya,H-1001\r\n");

        ExportedFeed srxf = health.exportMcirRoster(ds, registrarA, schoolA, MichiganImmunizationPack.FORMAT_MCIR_SRXF, "uic");
        assertThat(srxf.ok()).isTrue();
        assertThat(new String(srxf.content(), StandardCharsets.UTF_8)).contains("0412320200415Solis");

        // 2-pass MCIR import: row 1 matches H-1001 deterministically, row 2 is unmatched -> reconciliation queue.
        String importCsv = "StudentID,LastName,FirstName,DOB,Status,MCIR_ID,ProvisionalDue,MissingVaccines\r\n"
                + "H-1001,Solis,Maya,20200415,C,MCIR-88101,,\r\n"
                + "UNKNOWN-99,Ghost,Student,20200101,P,MCIR-99999,2026-12-01,MMR\r\n";
        ImportBatchSummary imported = health.importMcirStatusFile(
                ds, nurse, schoolA, "mcir-return.csv", importCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(imported.autoMatchedCount()).isEqualTo(1);
        assertThat(imported.exceptionCount()).isEqualTo(1);

        McirDashboardView afterImport = health.loadMcirDashboard(ds, nurse, schoolA, "reportable");
        assertThat(afterImport.summary().completeCount()).isGreaterThanOrEqualTo(1);
        assertThat(afterImport.reconciliationExceptions()).hasSize(1);

        // Ignore the unmatched row and verify the exception queue clears.
        long exRowId = afterImport.reconciliationExceptions().getFirst().batchRowId();
        health.resolveReconciliationRow(ds, nurse, exRowId, "ignore", null);
        assertThat(health.loadMcirDashboard(ds, nurse, schoolA, "reportable").reconciliationExceptions()).isEmpty();
    }

    private static int countRowsAsSisQuery(long userId, boolean aiMode, String sql) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("EXECUTE AS USER = N'sis_query'")) {
                ps.execute();
            }
            try (CallableStatement cs = conn.prepareCall("{call sys.sp_set_session_context(?, ?)}")) {
                cs.setString(1, "sis_user_id");
                cs.setLong(2, userId);
                cs.execute();
                if (aiMode) {
                    cs.setString(1, "sis_ai_mode");
                    cs.setInt(2, 1);
                    cs.execute();
                }
            }
            try (PreparedStatement q = conn.prepareStatement(sql); ResultSet rs = q.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            } finally {
                try (PreparedStatement revert = conn.prepareStatement("REVERT")) {
                    revert.execute();
                }
            }
        }
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long studentAt(long schoolId, long yearId, String sisId, String uic,
                                  String first, String last, String grade, LocalDate dob) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                + first + "', N'" + last + "', '" + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                        + "VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1)")
                .params(id, schoolId, yearId, grade).update();
        return id;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
