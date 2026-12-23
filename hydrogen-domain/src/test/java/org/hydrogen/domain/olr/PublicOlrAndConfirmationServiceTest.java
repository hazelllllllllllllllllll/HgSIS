package org.hydrogen.domain.olr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hydrogen.domain.olr.OlrModels.*;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server domain tests for {@link PublicOlrService} and
 * {@link AnnualDataConfirmationService} ({@code V081}).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PublicOlrAndConfirmationServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-08-20T14:30:00Z");

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static PublicOlrService olrService;
    private static AnnualDataConfirmationService confirmationService;

    private static long districtId;
    private static long elemSchoolId;
    private static long highSchoolId;
    private static long currentYearId;

    private static long registrarUserId;
    private static long teacherUserId;
    private static long guardianUserId;
    private static long otherGuardianUserId;

    private static long guardianId;
    private static long studentAId;
    private static long studentBId;
    private static long studentHighId;
    private static long householdId;

    @BeforeAll
    static void setUp() throws Exception {
        dbName = SharedSqlServer.createDatabase("olr_confirm_svc");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        config.setUsername(SharedSqlServer.username());
        config.setPassword(SharedSqlServer.password());
        config.setMaximumPoolSize(8);
        ds = new HikariDataSource(config);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "olr-svc", "Maple Ridge Public Schools", Set.of("olr-svc.test"),
                SharedSqlServer.jdbcUrl(dbName), null, null, null, null, null,
                TenantDescriptor.STATUS_ACTIVE), ds);

        jdbc = JdbcClient.create(ds);
        Clock fixedClock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        olrService = new PublicOlrService(fixedClock);
        confirmationService = new AnnualDataConfirmationService(fixedClock);

        districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'maple-ridge', N'Maple Ridge Public Schools')");
        elemSchoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Maple Elementary')");
        highSchoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Maple High')");

        currentYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");

        registrarUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'registrar@maple.test', N'Nadia Park')");
        teacherUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@maple.test', N'Ben Ortiz')");
        guardianUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'elena.santos@family.test', N'Elena Santos')");
        otherGuardianUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'other.parent@family.test', N'Other Parent')");

        assignRole(registrarUserId, "registrar", elemSchoolId);
        assignRole(teacherUserId, "teacher", elemSchoolId);

        studentAId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + elemSchoolId + ", N'8101', N'Mateo', N'Santos', N'03', N'active')");
        studentBId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + elemSchoolId + ", N'8102', N'Sofia', N'Santos', N'05', N'active')");
        studentHighId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + highSchoolId + ", N'8103', N'Devon', N'Cole', N'10', N'active')");

        householdId = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code, residency_verified_on) "
                + "VALUES (N'100 Maple Ln', N'Ann Arbor', N'MI', N'48104', '2025-08-20')");
        insert("INSERT INTO dbo.household_members (household_id, student_id) VALUES (" + householdId + ", " + studentAId + ")");
        insert("INSERT INTO dbo.household_members (household_id, student_id) VALUES (" + householdId + ", " + studentBId + ")");

        guardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) "
                + "VALUES (" + guardianUserId + ", N'Elena', N'Santos', N'elena.santos@family.test', N'734-555-0100', N'es')");
        long otherGuardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                + "VALUES (" + otherGuardianUserId + ", N'Other', N'Parent', N'other.parent@family.test')");

        insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, lives_with, emergency_priority) "
                + "VALUES (" + studentAId + ", " + guardianId + ", N'Mother', 1, 1)");
        insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, lives_with, emergency_priority) "
                + "VALUES (" + studentBId + ", " + guardianId + ", N'Mother', 1, 1)");
        insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, lives_with, emergency_priority) "
                + "VALUES (" + studentHighId + ", " + otherGuardianId + ", N'Father', 1, 1)");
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
    void defaultCampaignIsDisabledAndPermissionCheckDistinguishesRoles() {
        OlrCampaignView initial = olrService.loadCurrentCampaign(ds);
        assertThat(initial.schoolYearId()).isEqualTo(currentYearId);
        assertThat(initial.schoolYearName()).isEqualTo("2026-27");
        assertThat(initial.publicOlrEnabled()).isFalse();
        assertThat(initial.dataConfirmationEnabled()).isFalse();
        assertThat(initial.gateScheduleUntilConfirmed()).isFalse();
        assertThat(olrService.listEligibleSchools(ds)).isEmpty();

        assertThat(olrService.hasManagePermission(ds, registrarUserId)).isTrue();
        assertThat(olrService.hasManagePermission(ds, teacherUserId)).isFalse();
        assertThat(olrService.hasManagePermission(ds, guardianUserId)).isFalse();

        assertThatThrownBy(() -> olrService.submitPublicPacket(ds, sampleSubmission(elemSchoolId, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    @Test
    @Order(2)
    void saveCampaignOpensEligibleSchoolsAndPublicSubmissionVerifiesResumeToken() {
        OlrCampaignView saved = olrService.saveCampaign(
                ds,
                registrarUserId,
                true,
                List.of(elemSchoolId),
                "Welcome to Maple Ridge Online Registration!",
                true,
                true);

        assertThat(saved.publicOlrEnabled()).isTrue();
        assertThat(saved.allowedSchoolIds()).containsExactly(elemSchoolId);
        assertThat(saved.welcomeMessage()).isEqualTo("Welcome to Maple Ridge Online Registration!");
        assertThat(saved.dataConfirmationEnabled()).isTrue();
        assertThat(saved.gateScheduleUntilConfirmed()).isTrue();
        assertThat(saved.updatedAt()).isNotNull();

        List<PublicOlrSchoolOption> eligible = olrService.listEligibleSchools(ds);
        assertThat(eligible).containsExactly(new PublicOlrSchoolOption(elemSchoolId, "Maple Elementary"));

        // Non-eligible school rejected.
        assertThatThrownBy(() -> olrService.submitPublicPacket(ds, sampleSubmission(highSchoolId, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not open");

        // Submit child 1 publicly (no created_by_user_id).
        PublicOlrSubmittedResult result1 = olrService.submitPublicPacket(ds, sampleSubmission(elemSchoolId, null));
        assertThat(result1.packetId()).isPositive();
        assertThat(result1.packetNumber()).startsWith("OLR-2026-");
        assertThat(result1.resumeToken()).isNotBlank();
        assertThat(result1.siblingGroupKey()).isNotBlank();
        assertThat(result1.status()).isEqualTo("submitted");

        // Verify stored row has NULL created_by_user_id and SHA-256 hash (never plaintext token).
        String storedHash = jdbc.sql("SELECT resume_token_hash_sha256 FROM dbo.pre_enrollment_packets WHERE id = ?")
                .param(result1.packetId())
                .query(String.class)
                .single();
        assertThat(storedHash.trim()).isEqualTo(PublicOlrService.sha256Hex(result1.resumeToken()));
        assertThat(storedHash).doesNotContain(result1.resumeToken());

        Integer createdByIsNull = jdbc.sql(
                        "SELECT CASE WHEN created_by_user_id IS NULL THEN 1 ELSE 0 END FROM dbo.pre_enrollment_packets WHERE id = ?")
                .param(result1.packetId())
                .query(Integer.class)
                .single();
        assertThat(createdByIsNull).isEqualTo(1);

        // All 6 checklist items seeded; home_language_survey is 'received', other 5 'missing'.
        Integer totalChecklist = jdbc.sql(
                        "SELECT COUNT(*) FROM dbo.pre_enrollment_checklist_items WHERE packet_id = ?")
                .param(result1.packetId())
                .query(Integer.class)
                .single();
        assertThat(totalChecklist).isEqualTo(6);

        // Wrong token or wrong packet number returns empty (zero PII leakage).
        assertThat(olrService.lookupPacketStatus(ds, result1.packetNumber(), "wrong-token")).isEmpty();
        assertThat(olrService.lookupPacketStatus(ds, "OLR-2026-NOPE99", result1.resumeToken())).isEmpty();

        // Exact token returns full status view with 5 missing checklist items and exact UTC submittedAt.
        Optional<PublicOlrPacketStatusView> statusOpt =
                olrService.lookupPacketStatus(ds, result1.packetNumber(), result1.resumeToken());
        assertThat(statusOpt).isPresent();
        PublicOlrPacketStatusView status = statusOpt.get();
        assertThat(status.packetId()).isEqualTo(result1.packetId());
        assertThat(status.schoolName()).isEqualTo("Maple Elementary");
        assertThat(status.studentFirstName()).isEqualTo("Amira");
        assertThat(status.preferredLanguage()).isEqualTo("ar");
        assertThat(status.submittedAt()).isEqualTo(FIXED_NOW);
        assertThat(status.missingChecklistItems()).hasSize(5);

        // Sibling submission links via siblingGroupKey.
        PublicOlrSubmittedResult result2 =
                olrService.submitPublicPacket(ds, sampleSubmission(elemSchoolId, result1.siblingGroupKey()));
        assertThat(result2.siblingGroupKey()).isEqualTo(result1.siblingGroupKey());
    }

    @Test
    @Order(3)
    void annualConfirmationGatesScheduleAppliesSafeUpdatesAndRoutesAddressChangesToResidencyReview() {
        // Gate is active for both linked children before confirmation.
        assertThat(confirmationService.isScheduleGatedForGuardian(ds, guardianUserId, studentAId)).isTrue();
        assertThat(confirmationService.isScheduleGatedForGuardian(ds, guardianUserId, studentBId)).isTrue();
        // Unlinked guardian is never gated by this student's check.
        assertThat(confirmationService.isScheduleGatedForGuardian(ds, otherGuardianUserId, studentAId)).isFalse();

        List<ConfirmationStudentDraft> drafts =
                confirmationService.listGuardianStudentsForConfirmation(ds, guardianUserId);
        assertThat(drafts).hasSize(2);
        assertThat(drafts).extracting(ConfirmationStudentDraft::studentId)
                .containsExactlyInAnyOrder(studentAId, studentBId);
        assertThat(drafts).allSatisfy(d -> {
            assertThat(d.status()).isEqualTo("pending");
            assertThat(d.streetLine1()).isEqualTo("100 Maple Ln");
            assertThat(d.city()).isEqualTo("Ann Arbor");
            assertThat(d.guardianName()).isEqualTo("Elena Santos");
        });

        // Unlinked guardian cannot submit confirmation for Mateo.
        assertThatThrownBy(() -> confirmationService.submitConfirmation(
                ds,
                otherGuardianUserId,
                new AnnualConfirmationSubmitRequest(
                        studentAId, "Matty", "es",
                        "100 Maple Ln", null, "Ann Arbor", "MI", "48104",
                        "734-555-0199", "elena.updated@family.test",
                        "Carlos Santos", "734-555-0188",
                        false, true, "Other Parent")))
                .isInstanceOf(SecurityException.class);

        // 1) Student A submits with UNCHANGED address -> confirmed + updates preferred name, phone, email.
        ConfirmationStudentDraft confirmedA = confirmationService.submitConfirmation(
                ds,
                guardianUserId,
                new AnnualConfirmationSubmitRequest(
                        studentAId, "Matty", "Spanish",
                        "100 Maple Ln", null, "Ann Arbor", "MI", "48104",
                        "734-555-0199", "elena.updated@family.test",
                        "Carlos Santos", "734-555-0188",
                        true, true, "Elena Santos"));

        assertThat(confirmedA.status()).isEqualTo("confirmed");
        assertThat(confirmedA.addressChanged()).isFalse();
        assertThat(confirmedA.firstName()).isEqualTo("Matty");
        assertThat(confirmedA.homeLanguage()).isEqualTo("Spanish");
        assertThat(confirmedA.guardianPhone()).isEqualTo("734-555-0199");
        assertThat(confirmedA.guardianEmail()).isEqualTo("elena.updated@family.test");
        assertThat(confirmedA.eSignedName()).isEqualTo("Elena Santos");
        assertThat(confirmedA.confirmedAt()).isEqualTo(FIXED_NOW);
        assertThat(confirmationService.isScheduleGatedForGuardian(ds, guardianUserId, studentAId)).isFalse();

        // 2) Student B submits with CHANGED address -> residency_review, verified household untouched!
        ConfirmationStudentDraft reviewB = confirmationService.submitConfirmation(
                ds,
                guardianUserId,
                new AnnualConfirmationSubmitRequest(
                        studentBId, null, "Spanish",
                        "999 New Oak Rd", "Apt 4B", "Ypsilanti", "MI", "48197",
                        "734-555-0199", "elena.updated@family.test",
                        "Carlos Santos", "734-555-0188",
                        false, true, "Elena Santos"));

        assertThat(reviewB.status()).isEqualTo("residency_review");
        assertThat(reviewB.addressChanged()).isTrue();
        assertThat(reviewB.streetLine1()).isEqualTo("100 Maple Ln");
        assertThat(confirmationService.isScheduleGatedForGuardian(ds, guardianUserId, studentBId)).isFalse();

        String householdStreet = jdbc.sql("SELECT street_line_1 FROM dbo.households WHERE id = ?")
                .param(householdId)
                .query(String.class)
                .single();
        assertThat(householdStreet).isEqualTo("100 Maple Ln");

        String proposedJson = jdbc.sql(
                        "SELECT proposed_address_json FROM dbo.annual_data_confirmations WHERE student_id = ?")
                .param(studentBId)
                .query(String.class)
                .single();
        assertThat(proposedJson).contains("999 New Oak Rd").contains("48197");

        // 3) School-by-school completion rollup reflects exact counts.
        List<ConfirmationCompletionSummary> summaries =
                confirmationService.listSchoolCompletionSummaries(ds);
        assertThat(summaries).containsExactly(
                new ConfirmationCompletionSummary(elemSchoolId, "Maple Elementary", 2, 1, 1, 0),
                new ConfirmationCompletionSummary(highSchoolId, "Maple High", 1, 0, 0, 1));
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static PublicOlrSubmissionRequest sampleSubmission(long schoolId, String siblingGroupKey) {
        return new PublicOlrSubmissionRequest(
                schoolId,
                "Amira",
                "N",
                "Mansour",
                LocalDate.of(2019, 4, 12),
                "F",
                "01",
                "Arabic",
                "Sunrise Preschool",
                "250 River St",
                null,
                "Ann Arbor",
                "MI",
                "48104",
                LocalDate.of(2026, 9, 1),
                "ar",
                "mansour.family@example.test",
                "Karim",
                "Mansour",
                "Father",
                "mansour.family@example.test",
                "734-555-0244",
                true,
                "Karim Mansour",
                siblingGroupKey);
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) throws SQLException {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolId);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql, Statement.RETURN_GENERATED_KEYS);
            try (ResultSet keys = s.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
