package org.hydrogen.domain.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.ops.BackupDrModels.BackupDrDashboard;
import org.hydrogen.domain.ops.BackupDrModels.BackupPolicyView;
import org.hydrogen.domain.ops.BackupDrModels.BackupRunRow;
import org.hydrogen.domain.ops.BackupDrModels.SaveBackupPolicyCommand;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Live SQL Server domain tests for {@link BackupDrService} ({@code V059}/{@code V063}):
 * dashboard health telemetry, singleton backup policy validation (encryption cert, offsite URI,
 * RPO/RTO bounds, path-traversal rejection), fail-closed AES-256 backup encryption, PITR log backup
 * recovery-model guard, non-claiming schema/cipher DR check when no isolated {@code .bak} restore
 * service is wired, non-faking {@code verify_only}, RPO-driven scheduled backup checks, hardened
 * PowerShell script generation ({@code Encrypt=True} + AES-256 + manifest), and RBAC denial.
 */
class BackupDrServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final BackupDrService service = new BackupDrService(new AppLockService());

    @Test
    void dashboardPolicyValidationFailClosedEncryptionDrRehearsalVerifyOnlyScriptAndRbac() throws Exception {
        String dbName = SharedSqlServer.createDatabase("backup_dr_svc_test");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "ops-backup-svc", "Backup DR Operations Test District");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts").query(Long.class).single();
            long schoolId = createSchool(db, districtId, "Oakridge High", "04810");
            long schoolYearId = createCurrentSchoolYear(db, "2026-27");

            long adminUserId = createUser(db, "dadmin@ops.test", "Taylor DistrictAdmin");
            long registrarUserId = createUser(db, "registrar@ops.test", "Morgan Registrar");
            long teacherUserId = createUser(db, "teacher@ops.test", "Jordan Teacher");

            assignRole(db, adminUserId, "district_admin", null);
            assignRole(db, registrarUserId, "registrar", schoolId);
            assignRole(db, teacherUserId, "teacher", schoolId);

            long studentId = createStudent(db, schoolId, "OPS-101", "Maya", "Patel", "10");
            enrollStudent(db, studentId, schoolId, schoolYearId, LocalDate.of(2026, 8, 25));

            // 1. RBAC matrix checks
            assertThat(service.canManageBackups(ds, adminUserId)).isTrue();
            assertThat(service.canManageBackups(ds, registrarUserId)).isFalse();
            assertThat(service.canManageBackups(ds, teacherUserId)).isFalse();
            assertThat(service.canManageBackups(ds, 0L)).isFalse();

            assertThatThrownBy(() -> service.loadDashboard(ds, registrarUserId))
                    .isInstanceOf(BackupDrAccessDeniedException.class);
            assertThatThrownBy(() -> service.savePolicy(ds, teacherUserId, new SaveBackupPolicyCommand(
                    true, "C:\\Backups\\Hydrogen", "0 3 * * *", 30, true, true, 30)))
                    .isInstanceOf(BackupDrAccessDeniedException.class);
            assertThatThrownBy(() -> service.triggerBackupRun(ds, registrarUserId, "dr_rehearsal", false))
                    .isInstanceOf(BackupDrAccessDeniedException.class);
            assertThatThrownBy(() -> service.generateBackupScript(ds, teacherUserId))
                    .isInstanceOf(BackupDrAccessDeniedException.class);

            // 2. Initial dashboard load (V063 defaults: require_encryption=1, RPO=1440, RTO=240, health=critical)
            BackupDrDashboard initial = service.loadDashboard(ds, adminUserId);
            assertThat(initial.canManage()).isTrue();
            assertThat(initial.dbHealth().databaseName()).isEqualTo(dbName);
            assertThat(initial.dbHealth().productVersion()).isNotBlank();
            assertThat(initial.dbHealth().edition()).isNotBlank();
            assertThat(initial.dbHealth().recoveryModel()).isNotBlank();
            assertThat(initial.dbHealth().totalSizeMb()).isGreaterThan(BigDecimal.ZERO);
            assertThat(initial.dbHealth().latestMigrationVersion()).isGreaterThanOrEqualTo(63);
            assertThat(initial.policy().enabled()).isTrue();
            assertThat(initial.policy().retentionDays()).isEqualTo(30);
            assertThat(initial.policy().rehearsalCadenceDays()).isEqualTo(30);
            assertThat(initial.policy().requireEncryption()).isTrue();
            assertThat(initial.policy().encryptionCertificate()).isNull();
            assertThat(initial.policy().rpoTargetMinutes()).isEqualTo(1440);
            assertThat(initial.policy().rtoTargetMinutes()).isEqualTo(240);
            assertThat(initial.recentRuns()).isEmpty();
            assertThat(initial.overallHealthStatus()).isEqualTo(BackupDrModels.HEALTH_CRITICAL);
            assertThat(initial.daysSinceBackup()).isNull();
            assertThat(initial.daysSinceRehearsal()).isNull();

            // 3. Fail-closed AES-256 encryption: live full_backup & log_backup refuse when require_encryption=1 and cert blank
            BackupRunRow blockedFull = service.triggerBackupRun(ds, adminUserId, BackupDrModels.RUN_KIND_FULL_BACKUP, false);
            assertThat(blockedFull.status()).isEqualTo(BackupDrModels.STATUS_FAILED);
            assertThat(blockedFull.encrypted()).isFalse();
            assertThat(blockedFull.rpoCompliant()).isFalse();
            assertThat(blockedFull.summaryMessage())
                    .contains("fail-closed")
                    .contains("AES-256")
                    .contains("CREATE CERTIFICATE");
            assertThat(service.loadDashboard(ds, adminUserId).policy().lastBackupAt()).isNull();

            // 4. Policy validation: reject path traversal, SQL injection tokens, bad cert/URI, and out-of-range settings
            for (String badDir : List.of(
                    "",
                    "   ",
                    "C:\\ProgramData\\..\\evil",
                    "../backups",
                    "C:\\Backups'; DROP TABLE dbo.students;--",
                    "C:\\Backups\\dir/*comment*/",
                    "C:\\Backups\\bad|pipe")) {
                assertThatThrownBy(() -> service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                        true, badDir, "0 2 * * *", 30, true, true, 30)))
                        .as("Should reject unsafe backupDirectory: " + badDir)
                        .isInstanceOf(IllegalArgumentException.class);
            }

            assertThatThrownBy(() -> service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                    true, "C:\\Backups\\Hydrogen", "0 2 * * *", 5, true, true, 30)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                    true, "C:\\Backups\\Hydrogen", "0 2 * * *", 400, true, true, 30)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                    true, "C:\\Backups\\Hydrogen", "0 2 * * *", 30, true, true, 0)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                    true, "C:\\Backups\\Hydrogen", "0 2 * * *", 30, true, true, 200)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                    true, "C:\\Backups\\Hydrogen", "0 2 * * *", 30, true, true, 30,
                    "Bad Cert; DROP", true, null, false, 1440, 240)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                    true, "C:\\Backups\\Hydrogen", "0 2 * * *", 30, true, true, 30,
                    "HydrogenBackupCert", true, "ftp://insecure.example/bak", false, 1440, 240)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                    true, "C:\\Backups\\Hydrogen", "0 2 * * *", 30, true, true, 30,
                    "HydrogenBackupCert", true, "s3://district-backups/sis", true, 5, 240)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                    true, "C:\\Backups\\Hydrogen", "0 2 * * *", 30, true, true, 30,
                    "HydrogenBackupCert", true, "s3://district-backups/sis", true, 1440, 5000)))
                    .isInstanceOf(IllegalArgumentException.class);

            // Valid policy save + audit trigger capture
            BackupPolicyView saved = service.savePolicy(ds, adminUserId, new SaveBackupPolicyCommand(
                    true, "D:\\SqlBackups\\DistrictAlpha", "30 1 * * *", 45, true, true, 14,
                    "HydrogenBackupCert", true, "s3://district-backups/alpha", true, 720, 120));
            assertThat(saved.enabled()).isTrue();
            assertThat(saved.backupDirectory()).isEqualTo("D:\\SqlBackups\\DistrictAlpha");
            assertThat(saved.scheduleCron()).isEqualTo("30 1 * * *");
            assertThat(saved.retentionDays()).isEqualTo(45);
            assertThat(saved.verifyChecksum()).isTrue();
            assertThat(saved.compressBackup()).isTrue();
            assertThat(saved.rehearsalCadenceDays()).isEqualTo(14);
            assertThat(saved.encryptionCertificate()).isEqualTo("HydrogenBackupCert");
            assertThat(saved.requireEncryption()).isTrue();
            assertThat(saved.offsiteTargetUri()).isEqualTo("s3://district-backups/alpha");
            assertThat(saved.offsiteImmutableLock()).isTrue();
            assertThat(saved.rpoTargetMinutes()).isEqualTo(720);
            assertThat(saved.rtoTargetMinutes()).isEqualTo(120);

            Long policyAuditRows = db.sql("""
                            SELECT COUNT(*)
                            FROM dbo.record_changes
                            WHERE table_name = N'district_backup_policies'
                              AND record_id = 1
                              AND actor_user_id = ?
                              AND column_name IN (N'backup_directory', N'encryption_certificate', N'offsite_target_uri')
                            """)
                    .param(adminUserId)
                    .query(Long.class)
                    .single();
            assertThat(policyAuditRows).isGreaterThanOrEqualTo(3L);

            // 5. DR rehearsal without wired DistrictBackupRehearsalService records schema & cipher check ONLY
            BackupRunRow rehearsal = service.runDrRehearsal(ds, adminUserId, false);
            assertThat(rehearsal.id()).isPositive();
            assertThat(rehearsal.runKind()).isEqualTo(BackupDrModels.RUN_KIND_DR_REHEARSAL);
            assertThat(rehearsal.triggerSource()).isEqualTo(BackupDrModels.TRIGGER_MANUAL);
            assertThat(rehearsal.status()).isEqualTo(BackupDrModels.STATUS_SIMULATED);
            assertThat(rehearsal.databaseName()).isEqualTo(dbName);
            assertThat(rehearsal.sha256Hex()).hasSize(64);
            assertThat(rehearsal.durationMs()).isNotNull().isGreaterThanOrEqualTo(0L);
            assertThat(rehearsal.triggeredByName()).isEqualTo("Taylor DistrictAdmin");
            assertThat(rehearsal.summaryMessage())
                    .startsWith("Schema & cipher check only — isolated .bak restore rehearsal required for DR compliance")
                    .doesNotContain("DR rehearsal passed");
            assertThat(rehearsal.rehearsalRowCountsJson()).isNotBlank();

            JsonNode countsNode = JSON.readTree(rehearsal.rehearsalRowCountsJson());
            assertThat(countsNode.get("isolated_restore_rehearsal").asBoolean()).isFalse();
            assertThat(countsNode.get("students").asLong()).isEqualTo(1L);
            assertThat(countsNode.get("enrollments").asLong()).isEqualTo(1L);
            assertThat(countsNode.get("flyway_integrity_verified").asBoolean()).isTrue();
            assertThat(countsNode.get("envelope_crypto_verified").asBoolean()).isTrue();
            assertThat(countsNode.get("sis_query_isolation_verified").asBoolean()).isTrue();

            BackupDrDashboard afterRehearsal = service.loadDashboard(ds, adminUserId);
            assertThat(afterRehearsal.policy().lastRehearsalAt()).isNotNull();
            assertThat(afterRehearsal.policy().lastRehearsalStatus())
                    .isEqualTo(BackupDrModels.REHEARSAL_STATUS_SIMULATED);
            assertThat(afterRehearsal.daysSinceRehearsal()).isZero();

            // 6. verify_only MUST NEVER update last_backup_at
            BackupRunRow verifyRun = service.triggerBackupRun(ds, adminUserId, BackupDrModels.RUN_KIND_VERIFY_ONLY, true);
            assertThat(verifyRun.runKind()).isEqualTo(BackupDrModels.RUN_KIND_VERIFY_ONLY);
            assertThat(verifyRun.status()).isEqualTo(BackupDrModels.STATUS_SIMULATED);
            assertThat(verifyRun.backupPath()).startsWith("D:\\SqlBackups\\DistrictAlpha\\");
            assertThat(verifyRun.sha256Hex()).hasSize(64);

            BackupDrDashboard afterVerify = service.loadDashboard(ds, adminUserId);
            assertThat(afterVerify.policy().lastBackupAt()).isNull();
            assertThat(afterVerify.daysSinceBackup()).isNull();
            assertThat(afterVerify.overallHealthStatus()).isEqualTo(BackupDrModels.HEALTH_CRITICAL);
            assertThat(afterVerify.recentRuns()).hasSize(3);
            assertThat(afterVerify.recentRuns().get(0).id()).isEqualTo(verifyRun.id());

            // 7. PowerShell script generation enforces Encrypt=True, AES-256 encryption, DMK setup comment & offsite sync
            String script = service.generateBackupScript(ds, adminUserId);
            assertThat(script)
                    .contains(dbName)
                    .contains("D:\\SqlBackups\\DistrictAlpha")
                    .contains("$RetentionDays             = 45")
                    .contains("Encrypt=True")
                    .contains("ENCRYPTION (ALGORITHM = AES_256, SERVER CERTIFICATE = [$EncryptionCertificate])")
                    .contains("HydrogenBackupCert")
                    .contains("CREATE MASTER KEY")
                    .contains("RESTORE VERIFYONLY")
                    .contains("CHECKSUM")
                    .contains("STATS = 10")
                    .contains("SHA256")
                    .contains("manifest.json")
                    .contains("HYDROGEN_BACKUP_MANIFEST_HMAC_KEY")
                    .contains("s3://district-backups/alpha")
                    .contains("--object-lock-mode COMPLIANCE");

            // 8. Scheduled overdue backup check respects rpo_target_minutes (720 min = 12h)
            db.sql("""
                            UPDATE dbo.district_backup_policies
                            SET last_backup_at = DATEADD(MINUTE, -60, SYSUTCDATETIME()),
                                last_backup_status = N'succeeded'
                            WHERE id = 1
                            """).update();
            assertThat(service.runScheduledBackupIfDue(ds, BackupDrModels.RUN_KIND_VERIFY_ONLY, true)).isEmpty();

            db.sql("""
                            UPDATE dbo.district_backup_policies
                            SET last_backup_at = DATEADD(MINUTE, -900, SYSUTCDATETIME())
                            WHERE id = 1
                            """).update();
            Optional<BackupRunRow> scheduledRun =
                    service.runScheduledBackupIfDue(ds, BackupDrModels.RUN_KIND_VERIFY_ONLY, true);
            assertThat(scheduledRun).isPresent();
            assertThat(scheduledRun.get().triggerSource()).isEqualTo(BackupDrModels.TRIGGER_SCHEDULED);
            assertThat(scheduledRun.get().triggeredByName()).isNull();
            assertThat(scheduledRun.get().status()).isEqualTo(BackupDrModels.STATUS_SIMULATED);
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    private static DataSource migrateFreshDistrict(String dbName, String slug, String name) {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        TenantDescriptor tenant = new TenantDescriptor(
                slug, name, Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);
        JdbcClient.create(ds)
                .sql("INSERT INTO dbo.districts (slug, name) VALUES (?, ?)")
                .params(slug, name)
                .update();
        return ds;
    }

    private static long createSchool(JdbcClient db, long districtId, String name, String stateCode) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, ?, ?)")
                .params(districtId, name, stateCode)
                .update(keyHolder);
        return keyHolder.getKey().longValue();
    }

    private static long createCurrentSchoolYear(JdbcClient db, String name) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("""
                        INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                        VALUES (?, '2026-08-25', '2027-06-15', 1)
                        """)
                .param(name)
                .update(keyHolder);
        return keyHolder.getKey().longValue();
    }

    private static long createUser(JdbcClient db, String email, String displayName) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("""
                        INSERT INTO dbo.users (email, display_name, status)
                        VALUES (?, ?, N'active')
                        """)
                .params(email, displayName)
                .update(keyHolder);
        return keyHolder.getKey().longValue();
    }

    private static void assignRole(JdbcClient db, long userId, String roleKey, Long schoolId) {
        long roleId = db.sql("SELECT id FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?")
                .param(roleKey)
                .query(Long.class)
                .single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(userId, roleId)
                    .update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(userId, roleId, schoolId)
                    .update();
        }
    }

    private static long createStudent(
            JdbcClient db,
            long schoolId,
            String sisId,
            String firstName,
            String lastName,
            String gradeLevel) {
        db.sql("""
                        INSERT INTO dbo.students
                            (school_id, sis_id, first_name, last_name, grade_level, status)
                        VALUES (?, ?, ?, ?, ?, N'active')
                        """)
                .params(schoolId, sisId, firstName, lastName, gradeLevel)
                .update();
        return db.sql("SELECT id FROM dbo.students WHERE sis_id COLLATE DATABASE_DEFAULT = ?")
                .param(sisId)
                .query(Long.class)
                .single();
    }

    private static void enrollStudent(
            JdbcClient db, long studentId, long schoolId, long schoolYearId, LocalDate startDate) {
        db.sql("""
                        INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary, fte, status)
                        VALUES (?, ?, ?, ?, 1, 1.00, N'active')
                        """)
                .params(studentId, schoolId, schoolYearId, Date.valueOf(startDate))
                .update();
    }
}
