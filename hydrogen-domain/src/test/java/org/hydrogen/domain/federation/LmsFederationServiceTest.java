package org.hydrogen.domain.federation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.federation.LmsFederationModels.ActorContext;
import org.hydrogen.domain.federation.LmsFederationModels.FederationSettingsView;
import org.hydrogen.domain.federation.LmsFederationModels.GradePassbackReceipt;
import org.hydrogen.domain.federation.LmsFederationModels.GradePassbackRequest;
import org.hydrogen.domain.federation.LmsFederationModels.RecentPassbackRow;
import org.hydrogen.domain.federation.LmsFederationModels.SaveFederationSettingsRequest;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server tests for {@link LmsFederationService} ({@code V074}):
 * <ul>
 *   <li>Permission-gated settings save, URL validation, AES-256-GCM shared-secret encryption at rest,
 *       blank-secret preservation, and SHA-256-only audit logging;</li>
 *   <li>Constant-time HMAC-SHA256 verification and &plusmn;5-minute clock-skew rejection;</li>
 *   <li>Enrollment validation, idempotent gradebook passback, {@code dbo.assignments} +
 *       {@code dbo.gradebook_scores} upsert (including {@code excused} &rarr; {@code exempt}),
 *       and recent passbacks listing.</li>
 * </ul>
 */
class LmsFederationServiceTest {

    private static final String SHARED_SECRET = "lms-fed-shared-secret-32-bytes-minimum-key-material-01";
    private static final Instant FIXED_NOW = Instant.parse("2026-10-15T15:00:00Z");

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;
    private static AtomicReference<Instant> currentNow;
    private static LmsFederationService service;

    private static long adminUserId;
    private static long teacherUserId;
    private static long sectionId;
    private static long enrolledStudentId;
    private static long unenrolledStudentId;

    @BeforeAll
    static void migrateAndSeed() {
        dbName = SharedSqlServer.createDatabase("lms_fed_service");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(district(), ds);
        jdbc = JdbcClient.create(ds);

        currentNow = new AtomicReference<>(FIXED_NOW);
        Clock testClock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return currentNow.get();
            }
        };
        service = new LmsFederationService(KeyRing.of(KeyEncryptionKey.generate("kek-v1")), testClock);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'lms-svc', N'Maple District')");
        long schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Maple High')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + yearId + ", N'Semester 1', '2026-08-25', '2027-01-20', N'S1', 1)");
        insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on, status) "
                + "VALUES (" + yearId + ", " + termId + ", N'Q1', N'Quarter 1', '2026-08-25', '2026-11-15', N'open')");
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + schoolId + ", N'PHYS101', N'Physics 1', 1.00)");
        sectionId = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + yearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', N'410', 1)");

        adminUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@maple.test', N'District Admin')");
        teacherUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@maple.test', N'Physics Teacher')");
        assignRole(adminUserId, "district_admin", null);
        assignRole(teacherUserId, "teacher", schoolId);

        enrolledStudentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'MP-1001', N'Lina', N'Patel', N'11', N'active')");
        unenrolledStudentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'MP-1002', N'Owen', N'Brooks', N'11', N'active')");

        long enrollmentId = insert("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte) "
                + "VALUES (" + enrolledStudentId + ", " + schoolId + ", " + yearId + ", N'11', '2026-08-25', N'active', 1, N'home', 1.00)");
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, enrollment_id, start_date, status) "
                + "VALUES (?, ?, ?, '2026-08-25', N'active')")
                .params(enrolledStudentId, sectionId, enrollmentId).update();
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void settingsSaveEnforcesPermissionValidatesUrlsAndEncryptsSecretAtRest() {
        // Non-admin rejected.
        assertThat(service.hasManagePermission(ds, teacherUserId)).isFalse();
        assertThatThrownBy(() -> service.saveSettings(
                ds,
                new ActorContext(teacherUserId, "teacher@maple.test"),
                new SaveFederationSettingsRequest(true, "https://lms.maple.test", SHARED_SECRET, false, true, true)))
                .isInstanceOf(SecurityException.class);

        // Non-localhost HTTP URL rejected.
        assertThatThrownBy(() -> service.saveSettings(
                ds,
                new ActorContext(adminUserId, "admin@maple.test"),
                new SaveFederationSettingsRequest(true, "http://lms.maple.test", SHARED_SECRET, false, true, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("https://");

        // Enabling without secret rejected.
        assertThatThrownBy(() -> service.saveSettings(
                ds,
                new ActorContext(adminUserId, "admin@maple.test"),
                new SaveFederationSettingsRequest(true, "https://lms.maple.test", null, true, true, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("shared HMAC secret");

        // Localhost HTTP allowed and trailing slash stripped.
        FederationSettingsView savedLocal = service.saveSettings(
                ds,
                new ActorContext(adminUserId, "admin@maple.test"),
                new SaveFederationSettingsRequest(true, "http://localhost:8085/", SHARED_SECRET, false, true, true));
        assertThat(savedLocal.enabled()).isTrue();
        assertThat(savedLocal.lmsBaseUrl()).isEqualTo("http://localhost:8085");
        assertThat(savedLocal.hasSharedSecret()).isTrue();
        assertThat(service.resolveCourseworkUrl(ds, sectionId))
                .isEqualTo("http://localhost:8085/lms/classes/" + sectionId + "/coursework");

        // Ciphertext stored in SQL Server does NOT contain plaintext secret.
        String storedCiphertext = jdbc.sql("SELECT shared_secret_ciphertext FROM dbo.lms_federation_settings WHERE id = 1")
                .query(String.class).single();
        assertThat(storedCiphertext)
                .contains("\"v\":2")
                .doesNotContain(SHARED_SECRET);

        // Audit trigger logged SHA-256 hash only — never plaintext or ciphertext.
        List<String> auditValues = jdbc.sql("""
                        SELECT new_value
                        FROM dbo.record_changes
                        WHERE table_name = N'lms_federation_settings'
                          AND column_name = N'shared_secret_sha256'
                        """)
                .query(String.class).list();
        assertThat(auditValues).isNotEmpty();
        assertThat(auditValues.getLast())
                .matches("^[0-9A-Fa-f]{64}$")
                .doesNotContain(SHARED_SECRET);

        // Blank secret update preserves existing encrypted secret and updates URL to HTTPS.
        FederationSettingsView updated = service.saveSettings(
                ds,
                new ActorContext(adminUserId, "admin@maple.test"),
                new SaveFederationSettingsRequest(true, "https://lms.maple.test/", "", false, false, true));
        assertThat(updated.hasSharedSecret()).isTrue();
        assertThat(updated.lmsBaseUrl()).isEqualTo("https://lms.maple.test");
        assertThat(updated.courseworkTabEnabled()).isFalse();
        assertThat(service.resolveCourseworkUrl(ds, sectionId)).isNull();
    }

    @Test
    void hmacSignatureVerificationEnforcesSecretConstantTimeMatchAndFiveMinuteSkew() {
        currentNow.set(FIXED_NOW);
        service.saveSettings(
                ds,
                new ActorContext(adminUserId, "admin@maple.test"),
                new SaveFederationSettingsRequest(true, "https://lms.maple.test", SHARED_SECRET, false, true, true));

        String ts = String.valueOf(FIXED_NOW.getEpochSecond());
        byte[] body = "{\"idempotencyKey\":\"k1\"}".getBytes(StandardCharsets.UTF_8);
        String validSig = LmsFederationService.computeHmacSignature(
                SHARED_SECRET, ts, "POST", "/api/federation/gradebook/passback", body);

        assertThat(service.verifyHmacSignature(
                ds, ts, validSig, "POST", "/api/federation/gradebook/passback", body)).isTrue();
        // Tampered body rejected.
        assertThat(service.verifyHmacSignature(
                ds, ts, validSig, "POST", "/api/federation/gradebook/passback",
                "{\"idempotencyKey\":\"k2\"}".getBytes(StandardCharsets.UTF_8))).isFalse();
        // Tampered path rejected.
        assertThat(service.verifyHmacSignature(
                ds, ts, validSig, "POST", "/api/federation/shell-manifest", body)).isFalse();
        // Wrong method rejected.
        assertThat(service.verifyHmacSignature(
                ds, ts, validSig, "GET", "/api/federation/gradebook/passback", body)).isFalse();
        // Bad signature rejected.
        assertThat(service.verifyHmacSignature(
                ds, ts, "sha256=" + "0".repeat(64), "POST", "/api/federation/gradebook/passback", body)).isFalse();

        // Clock skew > 5 minutes rejected.
        String staleTs = String.valueOf(FIXED_NOW.minusSeconds(301).getEpochSecond());
        String staleSig = LmsFederationService.computeHmacSignature(
                SHARED_SECRET, staleTs, "POST", "/api/federation/gradebook/passback", body);
        assertThat(service.verifyHmacSignature(
                ds, staleTs, staleSig, "POST", "/api/federation/gradebook/passback", body)).isFalse();

        // Disabled federation rejects even a mathematically valid signature.
        service.saveSettings(
                ds,
                new ActorContext(adminUserId, "admin@maple.test"),
                new SaveFederationSettingsRequest(false, "https://lms.maple.test", null, false, true, true));
        assertThat(service.verifyHmacSignature(
                ds, ts, validSig, "POST", "/api/federation/gradebook/passback", body)).isFalse();
    }

    @Test
    void gradePassbackIsIdempotentValidatesEnrollmentAndUpsertsGradebookScores() {
        currentNow.set(FIXED_NOW);
        service.saveSettings(
                ds,
                new ActorContext(adminUserId, "admin@maple.test"),
                new SaveFederationSettingsRequest(true, "https://lms.maple.test", SHARED_SECRET, false, true, true));

        // Unenrolled student rejected.
        GradePassbackRequest unenrolledReq = new GradePassbackRequest(
                "idem-unenrolled-1",
                sectionId,
                unenrolledStudentId,
                "lms-hw-1",
                "Kinematics Lab",
                "Labs",
                new BigDecimal("42.00"),
                new BigDecimal("50.00"),
                "scored",
                false,
                "B",
                FIXED_NOW);
        assertThatThrownBy(() -> service.recordAndApplyPassback(ds, unenrolledReq))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not actively enrolled");

        // First passback inserts ledger row + assignment + gradebook score.
        GradePassbackRequest firstReq = new GradePassbackRequest(
                "idem-kinematics-001",
                sectionId,
                enrolledStudentId,
                "lms-hw-1",
                "Kinematics Lab",
                "Labs",
                new BigDecimal("45.50"),
                new BigDecimal("50.00"),
                "scored",
                false,
                "A-",
                FIXED_NOW);
        GradePassbackReceipt first = service.recordAndApplyPassback(ds, firstReq);
        assertThat(first.accepted()).isTrue();
        assertThat(first.duplicate()).isFalse();
        assertThat(first.passbackId()).isPositive();

        // Replay with identical idempotencyKey returns duplicate = true without creating another row.
        GradePassbackReceipt replay = service.recordAndApplyPassback(ds, firstReq);
        assertThat(replay.accepted()).isTrue();
        assertThat(replay.duplicate()).isTrue();
        assertThat(replay.passbackId()).isEqualTo(first.passbackId());

        Integer ledgerCount = jdbc.sql("SELECT COUNT(*) FROM dbo.lms_grade_passbacks WHERE idempotency_key = N'idem-kinematics-001'")
                .query(Integer.class).single();
        assertThat(ledgerCount).isEqualTo(1);

        // Verify dbo.assignments and dbo.gradebook_scores were populated.
        Long appliedAssignmentId = jdbc.sql("SELECT applied_assignment_id FROM dbo.lms_grade_passbacks WHERE id = ?")
                .param(first.passbackId()).query(Long.class).single();
        Long appliedScoreId = jdbc.sql("SELECT applied_score_id FROM dbo.lms_grade_passbacks WHERE id = ?")
                .param(first.passbackId()).query(Long.class).single();
        assertThat(appliedAssignmentId).isPositive();
        assertThat(appliedScoreId).isPositive();

        BigDecimal storedScore = jdbc.sql("SELECT raw_score FROM dbo.gradebook_scores WHERE id = ?")
                .param(appliedScoreId).query(BigDecimal.class).single();
        assertThat(storedScore).isEqualByComparingTo("45.50");

        // Second passback for same external assignment updates score & maps excused -> exempt.
        GradePassbackRequest excusedUpdate = new GradePassbackRequest(
                "idem-kinematics-002",
                sectionId,
                enrolledStudentId,
                "lms-hw-1",
                "Kinematics Lab",
                "Labs",
                null,
                new BigDecimal("50.00"),
                "excused",
                false,
                null,
                FIXED_NOW.plusSeconds(60));
        GradePassbackReceipt second = service.recordAndApplyPassback(ds, excusedUpdate);
        assertThat(second.accepted()).isTrue();
        assertThat(second.duplicate()).isFalse();

        String updatedStatus = jdbc.sql("SELECT status_code FROM dbo.gradebook_scores WHERE id = ?")
                .param(appliedScoreId).query(String.class).single();
        assertThat(updatedStatus).isEqualTo("exempt");

        // Recent passbacks list returns newest first.
        List<RecentPassbackRow> recent = service.listRecentPassbacks(ds, 10);
        assertThat(recent).hasSizeGreaterThanOrEqualTo(2);
        assertThat(recent.getFirst().idempotencyKey()).isEqualTo("idem-kinematics-002");
        assertThat(recent.getFirst().studentDisplayName()).isEqualTo("Patel, Lina");
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    private static void assignRole(long userId, String roleKey, Long schoolId) {
        if (schoolId == null) {
            jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                    + "SELECT ?, id, NULL, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?")
                    .params(userId, roleKey).update();
        } else {
            jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                    + "SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?")
                    .params(userId, schoolId, roleKey).update();
        }
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "lms-svc",
                "Maple District",
                Set.of("lms-svc.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
    }
}
