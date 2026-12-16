package org.hydrogen.domain.preenrollment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import org.hydrogen.core.state.StateCompliancePacks;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.enrollment.EnrollmentService;
import org.hydrogen.domain.enrollment.StudentService;
import org.hydrogen.domain.preenrollment.PreEnrollmentModels.*;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proofs for V015 Pre-Enrollment &amp; Online Registration:
 * <ul>
 *   <li>Packet creation seeds all 6 compliance checklist items and records audit history in {@code dbo.record_changes};</li>
 *   <li>Enrollment requires verified/waived residency, birth certificate, and immunization records;</li>
 *   <li>Duplicate detection catches matching name + DOB and blocks promotion until confirmed, while exact state ID conflict is strictly blocked;</li>
 *   <li>Atomic {@link PreEnrollmentService#approveAndEnroll} creates {@code dbo.students}, {@code dbo.enrollments},
 *       {@code dbo.households}, {@code dbo.guardians}, and {@code dbo.student_guardians}, and prevents double-promotion;</li>
 *   <li>School-scoped RBAC &amp; {@code sis_query} isolation on {@code reporting.pre_enrollment_packets_v} (error 229 on base tables).</li>
 * </ul>
 */
class PreEnrollmentServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static PreEnrollmentService service;

    private static long schoolA;
    private static long schoolB;
    private static long registrarA;
    private static long registrarB;
    private static long teacherA;
    private static long clerkA;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("preenr_domain");
        tenant = new TenantDescriptor(
                "preenr-a", "PreEnr A", java.util.Set.of("preenr-a.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(tenant.jdbcUrl());
        ds.setUsername(tenant.username());
        ds.setPassword(tenant.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);

        var pack = StateCompliancePacks.find("MI").orElseThrow();
        var locks = new AppLockService();
        var enrollments = new EnrollmentService(pack, locks);
        var students = new StudentService(pack, locks, enrollments);
        service = new PreEnrollmentService(new PreEnrollmentAccessService(), students, new StudentScopeService(), locks);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'preenr-a', N'PreEnr A')", "districts");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)", "school_years");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Alder High')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Birch Middle')", "schools");

        registrarA = userWithRole("reg.a@a.test", "registrar", schoolA);
        registrarB = userWithRole("reg.b@a.test", "registrar", schoolB);
        teacherA = userWithRole("teacher.a@a.test", "teacher", schoolA);
        clerkA = userWithRole("clerk.a@a.test", "attendance_clerk", schoolA);

        // Existing student at School A to exercise duplicate detection.
        long existingId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level) "
                        + "VALUES (" + schoolA + ", N'A-1001', N'5512345678', N'5512345678', N'Maya', N'Hernandez', '2011-05-12', N'10')",
                "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(existingId, schoolA, yearId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void lifecycleEnforcesChecklistDuplicateGuardAtomicPromotionAndNoDoublePromote() {
        long packetId = service.createPacket(ds, registrarA, new CreatePacketRequest(
                schoolA, "Elena", null, "Morales", null,
                LocalDate.of(2012, 4, 15), "F", "09", null, "Spanish", "Oakview Middle",
                "412 Maple Street", null, "Plymouth", "MI", "48170",
                LocalDate.of(2026, 9, 25), "E1", true,
                new GuardianDraft("Sofia", "Morales", "Mother", "sofia@family.test", "734-555-0194",
                        null, "Spanish", true, true, true, 1)));

        PacketDetail detail = service.getPacket(ds, registrarA, packetId).orElseThrow();
        assertThat(detail.status()).isEqualTo("submitted");
        assertThat(detail.checklist()).hasSize(6);
        assertThat(detail.guardians()).hasSize(1);
        assertThat(detail.hasRequiredChecklistComplete()).isFalse();

        // Cannot enroll while required checklist docs are still missing.
        assertThatThrownBy(() -> service.approveAndEnroll(ds, registrarA, packetId, false, "Try early"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Proof of Residency");

        // Verify the 3 required documents.
        service.updateChecklistItem(ds, registrarA, packetId, "residency_proof", "verified", "Lease verified");
        service.updateChecklistItem(ds, registrarA, packetId, "birth_certificate", "verified", "Certified copy");
        service.updateChecklistItem(ds, registrarA, packetId, "immunization_mcir", "verified", "MCIR up to date");

        PromotionResult promoted = service.approveAndEnroll(ds, registrarA, packetId, false, "Approved for grade 9");
        assertThat(promoted.studentId()).isGreaterThan(0);
        assertThat(promoted.enrollmentId()).isGreaterThan(0);
        assertThat(promoted.sisId()).startsWith("3");
        assertThat(promoted.guardiansCreated()).isEqualTo(1);
        assertThat(promoted.householdCreated()).isTrue();

        // Live SIS records exist and match.
        String studentName = jdbc.sql("SELECT last_name FROM dbo.students WHERE id = ?")
                .param(promoted.studentId()).query(String.class).single();
        assertThat(studentName).isEqualTo("Morales");

        int guardianLinks = jdbc.sql("SELECT COUNT(*) FROM dbo.student_guardians WHERE student_id = ?")
                .param(promoted.studentId()).query(Integer.class).single();
        assertThat(guardianLinks).isEqualTo(1);

        int householdMembers = jdbc.sql("SELECT COUNT(*) FROM dbo.household_members WHERE student_id = ?")
                .param(promoted.studentId()).query(Integer.class).single();
        assertThat(householdMembers).isEqualTo(1);

        // Cannot double-promote the same packet!
        assertThatThrownBy(() -> service.approveAndEnroll(ds, registrarA, packetId, false, "Second click"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already enrolled");

        // Audit trigger recorded inserts/updates with actor_user_id = registrarA.
        int audited = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'pre_enrollment_packets' AND record_id = ? AND actor_user_id = ?")
                .params(packetId, registrarA).query(Integer.class).single();
        assertThat(audited).isGreaterThan(0);
    }

    @Test
    void duplicateDetectionBlocksUnconfirmedMatchAndStrictlyBlocksDuplicateStateId() {
        // Name + DOB match against existing Maya Hernandez.
        long dupPacket = service.createPacket(ds, registrarA, new CreatePacketRequest(
                schoolA, "Maya", null, "Hernandez", null,
                LocalDate.of(2011, 5, 12), "F", "10", null, "English", null,
                null, null, null, null, null, LocalDate.of(2026, 9, 20), "E1", true, null));

        service.updateChecklistItem(ds, registrarA, dupPacket, "residency_proof", "verified", null);
        service.updateChecklistItem(ds, registrarA, dupPacket, "birth_certificate", "verified", null);
        service.updateChecklistItem(ds, registrarA, dupPacket, "immunization_mcir", "waived", "Waiver");

        PacketDetail d = service.getPacket(ds, registrarA, dupPacket).orElseThrow();
        assertThat(d.inScopeDuplicates()).hasSize(1);
        assertThat(d.hasPossibleDuplicate()).isTrue();
        assertThat(d.hasExactStateIdConflict()).isFalse();

        assertThatThrownBy(() -> service.approveAndEnroll(ds, registrarA, dupPacket, false, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Possible duplicate");

        // Confirmed not duplicate succeeds.
        PromotionResult ok = service.approveAndEnroll(ds, registrarA, dupPacket, true, "Confirmed twin sibling");
        assertThat(ok.studentId()).isGreaterThan(0);

        // Exact state student ID conflict is blocked EVEN if confirmedNotDuplicate = true!
        long stateConflictPacket = service.createPacket(ds, registrarA, new CreatePacketRequest(
                schoolA, "Different", null, "Student", null,
                LocalDate.of(2011, 9, 1), "F", "10", "5512345678", "English", null,
                null, null, null, null, null, LocalDate.of(2026, 9, 20), "E1", true, null));
        service.updateChecklistItem(ds, registrarA, stateConflictPacket, "residency_proof", "verified", null);
        service.updateChecklistItem(ds, registrarA, stateConflictPacket, "birth_certificate", "verified", null);
        service.updateChecklistItem(ds, registrarA, stateConflictPacket, "immunization_mcir", "verified", null);

        assertThatThrownBy(() -> service.approveAndEnroll(ds, registrarA, stateConflictPacket, true, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("state student ID");
    }

    @Test
    void enforcesRoleSchoolScopeAndSisQueryIsolation() {
        assertThatThrownBy(() -> service.listPackets(ds, teacherA, null, null)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.listPackets(ds, clerkA, null, null)).isInstanceOf(SecurityException.class);

        long packetB = service.createPacket(ds, registrarB, new CreatePacketRequest(
                schoolB, "Noah", null, "Patel", null,
                LocalDate.of(2014, 2, 10), "M", "07", null, "English", null,
                null, null, null, null, null, LocalDate.of(2026, 9, 22), "E1", true, null));

        // Registrar A cannot open School B's packet.
        assertThatThrownBy(() -> service.getPacket(ds, registrarA, packetB)).isInstanceOf(SecurityException.class);

        // sis_query is DENIED on dbo.pre_enrollment_packets (error 229) and scoped on reporting.pre_enrollment_packets_v.
        SisQueryRunner runner = new SisQueryRunner();
        assertThatThrownBy(() -> runner.queryAsUser(
                tenant, registrarB, "SELECT * FROM dbo.pre_enrollment_packets", Duration.ofSeconds(5)))
                .hasCauseInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(229));

        var regBRows = runner.queryAsUser(
                tenant, registrarB, "SELECT packet_id, school_name FROM reporting.pre_enrollment_packets_v", Duration.ofSeconds(5));
        assertThat(regBRows.rows()).isNotEmpty();
        assertThat(regBRows.rows()).allSatisfy(r -> assertThat(r.get("school_name")).isEqualTo("Birch Middle"));

        var teacherRows = runner.queryAsUser(
                tenant, teacherA, "SELECT packet_id FROM reporting.pre_enrollment_packets_v", Duration.ofSeconds(5));
        assertThat(teacherRows.rows()).isEmpty();
    }

    @Test
    void nonEnglishHlsAutoSeedsElScreeningWith30dAnd14dClocksAndImmediateEnrollmentBypassesDocBlocks() {
        // 1. Start-of-year non-English 2-question HLS auto-seeds EL profile with 30-day screening & parent notice deadlines.
        LocalDate startOfYearEntry = LocalDate.of(2026, 9, 1);
        long elPacket = service.createPacket(
                ds,
                registrarA,
                new CreatePacketRequest(
                        schoolA, "Layla", null, "Mansour", null,
                        LocalDate.of(2013, 3, 18), "F", "08", null, null, null,
                        null, null, null, null, null, startOfYearEntry, "E1", true, null),
                new PreEnrollmentService.ComplianceIntakeOptions("Arabic", "Arabic", false, false));

        service.updateChecklistItem(ds, registrarA, elPacket, "residency_proof", "verified", null);
        service.updateChecklistItem(ds, registrarA, elPacket, "birth_certificate", "verified", null);
        service.updateChecklistItem(ds, registrarA, elPacket, "immunization_mcir", "verified", null);

        PromotionResult elPromoted = service.approveAndEnroll(ds, registrarA, elPacket, true, "HLS intake");
        var elRow = jdbc.sql("""
                        SELECT home_language_code, primary_language_code, el_status, screening_due_on, parent_notice_due_on
                        FROM dbo.student_el_profiles
                        WHERE student_id = ?
                        """)
                .param(elPromoted.studentId())
                .query((rs, n) -> List.of(
                        rs.getString("home_language_code"),
                        rs.getString("primary_language_code"),
                        rs.getString("el_status"),
                        rs.getDate("screening_due_on").toLocalDate().toString(),
                        rs.getDate("parent_notice_due_on").toLocalDate().toString()))
                .single();
        assertThat(elRow).containsExactly("ar", "ar", "initial_screening", "2026-10-01", "2026-10-01");

        // 2. McKinney-Vento immediate-enrollment pathway (missing DOB, residency, birth cert, MCIR) + unaccompanied youth!
        LocalDate midYearEntry = LocalDate.of(2026, 11, 10);
        long mvPacket = service.createPacket(
                ds,
                registrarA,
                new CreatePacketRequest(
                        schoolA, "Devon", null, "Carter", null,
                        null, "M", "10", null, "English", "Riverdale High School",
                        null, null, null, null, null, midYearEntry, "E1", true, null),
                new PreEnrollmentService.ComplianceIntakeOptions("English", "English", true, true));

        // Zero required documents verified — immediate-enrollment pathway bypasses all document hard-blocks.
        PromotionResult mvPromoted = service.approveAndEnroll(ds, registrarA, mvPacket, true, "Enrolled immediately");
        assertThat(mvPromoted.studentId()).isGreaterThan(0);

        // Silent referral queued in dbo.stability_intake_referrals linked to student & packet (unaccompanied_youth = 1).
        int referralCount = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.stability_intake_referrals
                        WHERE pre_enrollment_packet_id = ? AND student_id = ? AND unaccompanied_youth = 1 AND status = N'pending'
                        """)
                .params(mvPacket, mvPromoted.studentId())
                .query(Integer.class)
                .single();
        assertThat(referralCount).isEqualTo(1);

        // Auto-initiated inbound records_transfer_requests for prior school with zero homeless label.
        String transferNote = jdbc.sql("""
                        SELECT tracking_note
                        FROM dbo.records_transfer_requests
                        WHERE student_id = ? AND direction = N'inbound' AND partner_district_name = N'Riverdale High School'
                        """)
                .param(mvPromoted.studentId())
                .query(String.class)
                .single();
        assertThat(transferNote).doesNotContainIgnoringCase("homeless");
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)").param("dbo." + table).query(Long.class).single();
    }
}
