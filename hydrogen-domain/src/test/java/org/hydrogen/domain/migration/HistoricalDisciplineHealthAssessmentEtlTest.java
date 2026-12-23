package org.hydrogen.domain.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.migration.MigrationModels.CommitBatchResult;
import org.hydrogen.domain.migration.MigrationModels.RollbackBatchResult;
import org.hydrogen.domain.migration.MigrationModels.StageBatchResult;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server verification for Track 16C historical migration ETLs orchestrated through
 * {@link MigrationStagingService}:
 * <ul>
 *   <li>{@link HistoricalDomain#DISCIPLINE} ({@code dbo.discipline_incidents}, {@code discipline_participants},
 *       {@code discipline_actions});</li>
 *   <li>{@link HistoricalDomain#HEALTH_IMMUNIZATION} ({@code dbo.health_immunization_doses},
 *       {@code dbo.health_immunization_waivers});</li>
 *   <li>{@link HistoricalDomain#HEALTH_ALERT} (Tier-1 life-safety {@code dbo.health_alerts} only);</li>
 *   <li>{@link HistoricalDomain#ASSESSMENT} ({@code dbo.assessment_import_batches} +
 *       {@code dbo.student_assessments}).</li>
 * </ul>
 *
 * <p>Proves dry-run -&gt; commit -&gt; idempotent re-run -&gt; update + rollback -&gt; full rollback across all
 * four domains while asserting zero rows ever written to {@code dbo.health_clinical_notes}.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HistoricalDisciplineHealthAssessmentEtlTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-09-20T15:00:00Z"), ZoneOffset.UTC);

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static MigrationStagingService service;

    private static long districtAdminId;
    private static long schoolId;
    private static long studentOneId;
    private static long studentTwoId;

    @BeforeAll
    static void migrateAndSeed() {
        dbName = SharedSqlServer.createDatabase("t301_disc_health_assess");
        ds = pool(dbName);
        jdbc = JdbcClient.create(ds);

        TenantDescriptor tenant = new TenantDescriptor(
                "cutover-16c", "Track 16C Verification District", Set.of("cutover16c.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        long districtId = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.districts (slug, name) VALUES (N'cutover-16c', N'Track 16C District');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .query(Long.class)
                .single();

        schoolId = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.schools (district_id, name, state_school_code)
                        VALUES (?, N'Northside Elementary', N'01234');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .param(districtId)
                .query(Long.class)
                .single();

        jdbc.sql("""
                        INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current)
                        VALUES (N'2023-2024', '2023-08-28', '2024-06-14', 0),
                               (N'2024-2025', '2024-08-26', '2025-06-13', 1)
                        """)
                .update();

        studentOneId = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level)
                        VALUES (?, N'S-301', N'Jordan', N'Rivera', N'03');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .param(schoolId)
                .query(Long.class)
                .single();

        studentTwoId = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level)
                        VALUES (?, N'S-302', N'Avery', N'Chen', N'04');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .param(schoolId)
                .query(Long.class)
                .single();

        districtAdminId = userWithRole("dadmin16c@cutover.test", "District Cutover Admin", "district_admin");

        HistoricalDisciplineHealthAssessmentConfig config = new HistoricalDisciplineHealthAssessmentConfig();
        List<HistoricalDomainLoader> loaders = List.of(
                config.historicalDisciplineEtlLoader(),
                config.historicalHealthImmunizationEtlLoader(),
                config.historicalHealthAlertEtlLoader(),
                config.historicalAssessmentEtlLoader());
        service = new MigrationStagingService(loaders, new AppLockService(), FIXED_CLOCK);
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
    void disciplineEtlDryRunCommitIdempotentRerunUpdateAndFullRollback() {
        String csv = """
                incident_number,student_sis_id,school_code,school_year,occurred_on,location_code,behavior_code,severity,seclusion_used,restraint_used,status,summary,participant_role,parent_notified,parent_notification_method,action_type,removal_days,action_starts_on,action_ends_on,idea_mdr_required,action_status
                INC-HIST-100,S-301,01234,2024-2025,2024-10-14,hallway,fighting,major,false,false,closed,Hallway incident,offender,true,phone,out_of_school_suspension,2.50,2024-10-15,2024-10-17,false,executed
                INC-HIST-100,S-302,01234,2024-2025,2024-10-14,hallway,fighting,major,false,false,closed,Hallway incident,victim,true,email,,,,,,
                INC-HIST-200,S-302,01234,2024-2025,2024-11-04,classroom,disruption,major,false,false,resolved,Classroom disruption,offender,true,letter,out_of_school_suspension,10.00,2024-11-05,2024-11-18,true,pending_mdr_hold
                """;
        byte[] csvBytes = csv.getBytes(StandardCharsets.UTF_8);

        // 1. Dry-run stage: zero target writes.
        StageBatchResult staged = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.DISCIPLINE, "discipline_2024.csv", csvBytes);
        assertThat(staged.report().isReady()).isTrue();
        assertThat(staged.batch().canCommit()).isTrue();
        assertThat(count("dbo.discipline_incidents")).isZero();
        assertThat(count("dbo.discipline_participants")).isZero();
        assertThat(count("dbo.discipline_actions")).isZero();

        // 2. Commit batch.
        CommitBatchResult committed = service.commitBatch(ds, districtAdminId, staged.batch().id());
        assertThat(committed.alreadyCommitted()).isFalse();
        assertThat(committed.inserts()).isEqualTo(3);
        assertThat(committed.updates()).isZero();
        assertThat(committed.skips()).isZero();
        assertThat(count("dbo.discipline_incidents")).isEqualTo(2);
        assertThat(count("dbo.discipline_participants")).isEqualTo(3);
        assertThat(count("dbo.discipline_actions")).isEqualTo(2);

        BigDecimal removalDays = jdbc.sql("""
                        SELECT da.removal_days
                        FROM dbo.discipline_actions AS da
                        JOIN dbo.discipline_incidents AS di ON di.id = da.incident_id
                        WHERE di.incident_number = N'INC-HIST-100' AND da.student_id = ?
                        """)
                .param(studentOneId)
                .query(BigDecimal.class)
                .single();
        assertThat(removalDays).isEqualByComparingTo("2.50");

        String actionStatus = jdbc.sql("""
                        SELECT da.action_status
                        FROM dbo.discipline_actions AS da
                        JOIN dbo.discipline_incidents AS di ON di.id = da.incident_id
                        WHERE di.incident_number = N'INC-HIST-200' AND da.student_id = ?
                        """)
                .param(studentTwoId)
                .query(String.class)
                .single();
        assertThat(actionStatus).isEqualTo("pending_mdr_hold");

        // 3. SHA-256 idempotent re-stage + natural-key idempotent re-run with distinct raw bytes.
        StageBatchResult shaDup = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.DISCIPLINE, "discipline_dup.csv", csvBytes);
        assertThat(shaDup.duplicateCommittedBatch()).isTrue();

        byte[] variantBytes = (csv + "\n").getBytes(StandardCharsets.UTF_8);
        StageBatchResult rerunStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.DISCIPLINE, "discipline_rerun.csv", variantBytes);
        assertThat(rerunStage.duplicateCommittedBatch()).isFalse();
        CommitBatchResult rerunCommit = service.commitBatch(ds, districtAdminId, rerunStage.batch().id());
        assertThat(rerunCommit.inserts()).isZero();
        assertThat(rerunCommit.updates()).isZero();
        assertThat(rerunCommit.skips()).isEqualTo(3);
        assertThat(count("dbo.discipline_incidents")).isEqualTo(2);
        assertThat(count("dbo.discipline_participants")).isEqualTo(3);
        assertThat(count("dbo.discipline_actions")).isEqualTo(2);

        // 4. Update batch -> rollback update restores prior removal_days and action_status.
        String updateCsv = """
                incident_number,student_sis_id,school_code,school_year,occurred_on,location_code,behavior_code,severity,seclusion_used,restraint_used,status,summary,participant_role,parent_notified,parent_notification_method,action_type,removal_days,action_starts_on,action_ends_on,idea_mdr_required,action_status
                INC-HIST-100,S-301,01234,2024-2025,2024-10-14,hallway,fighting,major,false,false,closed,Hallway incident,offender,true,phone,out_of_school_suspension,3.50,2024-10-15,2024-10-18,false,iaes_45d
                """;
        StageBatchResult updateStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.DISCIPLINE, "discipline_upd.csv",
                updateCsv.getBytes(StandardCharsets.UTF_8));
        CommitBatchResult updateCommit = service.commitBatch(ds, districtAdminId, updateStage.batch().id());
        assertThat(updateCommit.updates()).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT da.removal_days
                        FROM dbo.discipline_actions AS da
                        JOIN dbo.discipline_incidents AS di ON di.id = da.incident_id
                        WHERE di.incident_number = N'INC-HIST-100' AND da.student_id = ?
                        """)
                .param(studentOneId)
                .query(BigDecimal.class)
                .single()).isEqualByComparingTo("3.50");

        RollbackBatchResult updateRollback = service.rollbackBatch(ds, districtAdminId, updateStage.batch().id());
        assertThat(updateRollback.keysReversed()).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT da.removal_days
                        FROM dbo.discipline_actions AS da
                        JOIN dbo.discipline_incidents AS di ON di.id = da.incident_id
                        WHERE di.incident_number = N'INC-HIST-100' AND da.student_id = ?
                        """)
                .param(studentOneId)
                .query(BigDecimal.class)
                .single()).isEqualByComparingTo("2.50");

        // 5. Full rollback of initial batch reverses actions -> participants -> incidents cleanly.
        RollbackBatchResult fullRollback = service.rollbackBatch(ds, districtAdminId, staged.batch().id());
        assertThat(fullRollback.alreadyRolledBack()).isFalse();
        assertThat(fullRollback.keysReversed()).isEqualTo(7);
        assertThat(count("dbo.discipline_actions")).isZero();
        assertThat(count("dbo.discipline_participants")).isZero();
        assertThat(count("dbo.discipline_incidents")).isZero();
    }

    @Test
    @Order(2)
    void healthImmunizationEtlBlocksClinicalNotesAndSupportsDryRunCommitRerunUpdateAndRollback() {
        // 1. Hard Tier-3 clinical note block.
        byte[] bannedCsv = """
                record_type,student_sis_id,cvx_code,vaccine_group,administered_on,clinical_notes
                dose,S-301,03,MMR,2020-08-15,Private clinician chart narrative
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult blocked = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.HEALTH_IMMUNIZATION, "blocked_imm.csv", bannedCsv);
        assertThat(blocked.report().isReady()).isFalse();
        assertThat(blocked.batch().canCommit()).isFalse();
        assertThatThrownBy(() -> service.commitBatch(ds, districtAdminId, blocked.batch().id()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(count("dbo.health_clinical_notes")).isZero();

        // 2. Dry-run -> commit doses + waivers.
        String csv = """
                record_type,student_sis_id,cvx_code,vaccine_group,administered_on,dose_number,source,school_year,waiver_type,exempted_vaccine_groups,lhd_certified,lhd_jurisdiction_code,lhd_certified_on,lhd_certificate_number,effective_on,expires_on,cohort_milestone
                dose,S-301,03,MMR,2020-08-15,1,transfer_record,,,,,,,,,,
                waiver,S-302,,,,,,2024-2025,nonmedical_philosophical,VARICELLA;MMR,true,MI-WAYNE,2024-08-22,LHD-2024-8821,2024-09-01,2025-06-30,kindergarten
                """;
        byte[] csvBytes = csv.getBytes(StandardCharsets.UTF_8);

        StageBatchResult staged = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.HEALTH_IMMUNIZATION, "imm_2024.csv", csvBytes);
        assertThat(staged.report().isReady()).isTrue();
        assertThat(count("dbo.health_immunization_doses")).isZero();
        assertThat(count("dbo.health_immunization_waivers")).isZero();

        CommitBatchResult committed = service.commitBatch(ds, districtAdminId, staged.batch().id());
        assertThat(committed.inserts()).isEqualTo(2);
        assertThat(count("dbo.health_immunization_doses")).isEqualTo(1);
        assertThat(count("dbo.health_immunization_waivers")).isEqualTo(1);
        assertThat(count("dbo.health_clinical_notes")).isZero();

        String doseSource = jdbc.sql(
                        "SELECT source FROM dbo.health_immunization_doses WHERE student_id = ?")
                .param(studentOneId)
                .query(String.class)
                .single();
        assertThat(doseSource).isEqualTo("transfer_record");

        String certNum = jdbc.sql(
                        "SELECT lhd_certificate_number FROM dbo.health_immunization_waivers WHERE student_id = ?")
                .param(studentTwoId)
                .query(String.class)
                .single();
        assertThat(certNum).isEqualTo("LHD-2024-8821");

        // 3. Idempotent re-run (SHA-256 + natural-key re-run).
        assertThat(service.stageBatch(
                ds, districtAdminId, HistoricalDomain.HEALTH_IMMUNIZATION, "imm_copy.csv", csvBytes)
                .duplicateCommittedBatch()).isTrue();

        StageBatchResult rerunStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.HEALTH_IMMUNIZATION, "imm_rerun.csv",
                (csv + "\n").getBytes(StandardCharsets.UTF_8));
        CommitBatchResult rerunCommit = service.commitBatch(ds, districtAdminId, rerunStage.batch().id());
        assertThat(rerunCommit.skips()).isEqualTo(2);
        assertThat(count("dbo.health_immunization_doses")).isEqualTo(1);
        assertThat(count("dbo.health_immunization_waivers")).isEqualTo(1);

        // 4. Update waiver + rollback update restores prior certificate number.
        String updCsv = """
                record_type,student_sis_id,cvx_code,vaccine_group,administered_on,dose_number,source,school_year,waiver_type,exempted_vaccine_groups,lhd_certified,lhd_jurisdiction_code,lhd_certified_on,lhd_certificate_number,effective_on,expires_on,cohort_milestone
                waiver,S-302,,,,,,2024-2025,nonmedical_philosophical,VARICELLA;MMR,true,MI-WAYNE,2024-08-22,LHD-2024-9999,2024-09-01,2025-06-30,kindergarten
                """;
        StageBatchResult updStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.HEALTH_IMMUNIZATION, "imm_upd.csv",
                updCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(service.commitBatch(ds, districtAdminId, updStage.batch().id()).updates()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT lhd_certificate_number FROM dbo.health_immunization_waivers WHERE student_id = ?")
                .param(studentTwoId).query(String.class).single()).isEqualTo("LHD-2024-9999");

        service.rollbackBatch(ds, districtAdminId, updStage.batch().id());
        assertThat(jdbc.sql("SELECT lhd_certificate_number FROM dbo.health_immunization_waivers WHERE student_id = ?")
                .param(studentTwoId).query(String.class).single()).isEqualTo("LHD-2024-8821");

        // 5. Full rollback of initial batch.
        RollbackBatchResult fullRollback = service.rollbackBatch(ds, districtAdminId, staged.batch().id());
        assertThat(fullRollback.keysReversed()).isEqualTo(2);
        assertThat(count("dbo.health_immunization_doses")).isZero();
        assertThat(count("dbo.health_immunization_waivers")).isZero();
        assertThat(count("dbo.health_clinical_notes")).isZero();
    }

    @Test
    @Order(3)
    void healthAlertEtlWritesTier1AlertsOnlyAndNeverWritesClinicalNotes() {
        // 1. Hard Tier-3 block on diagnosis/chart columns.
        byte[] bannedCsv = """
                student_sis_id,alert_category,severity,chip_label,action_summary,diagnosis
                S-301,asthma,high,Asthma Inhaler,Provide rescue inhaler,J45.909
                """.getBytes(StandardCharsets.UTF_8);
        StageBatchResult blocked = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.HEALTH_ALERT, "blocked_alert.csv", bannedCsv);
        assertThat(blocked.report().isReady()).isFalse();
        assertThat(blocked.batch().canCommit()).isFalse();
        assertThat(count("dbo.health_clinical_notes")).isZero();

        // 2. Dry-run -> commit Tier-1 life-safety alerts.
        String csv = """
                student_sis_id,school_code,alert_category,severity,chip_label,compact_chip_label,action_summary,rescue_med_location,applies_to_host_schools,applies_to_transportation,applies_to_cafeteria,allergen_tags,active,effective_on,review_due_on
                S-301,01234,severe_allergy,life_threatening,Peanut Anaphylaxis,Peanut Allergy,Administer epinephrine auto-injector and call 911,Clinic cabinet A,true,true,true,peanuts;tree_nuts,true,2024-09-01,2025-09-01
                S-302,01234,asthma,high,Asthma Inhaler,Asthma,Allow immediate albuterol rescue inhaler access,Nurse station,true,false,false,,true,2024-09-01,2025-09-01
                """;
        byte[] csvBytes = csv.getBytes(StandardCharsets.UTF_8);

        StageBatchResult staged = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.HEALTH_ALERT, "alerts_2024.csv", csvBytes);
        assertThat(staged.report().isReady()).isTrue();
        assertThat(count("dbo.health_alerts")).isZero();

        CommitBatchResult committed = service.commitBatch(ds, districtAdminId, staged.batch().id());
        assertThat(committed.inserts()).isEqualTo(2);
        assertThat(count("dbo.health_alerts")).isEqualTo(2);
        assertThat(count("dbo.health_clinical_notes")).isZero();

        // 3. Idempotent re-run.
        StageBatchResult rerunStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.HEALTH_ALERT, "alerts_rerun.csv",
                (csv + "\n").getBytes(StandardCharsets.UTF_8));
        CommitBatchResult rerunCommit = service.commitBatch(ds, districtAdminId, rerunStage.batch().id());
        assertThat(rerunCommit.skips()).isEqualTo(2);
        assertThat(count("dbo.health_alerts")).isEqualTo(2);

        // 4. Update alert -> rollback update restores prior severity.
        String updCsv = """
                student_sis_id,school_code,alert_category,severity,chip_label,compact_chip_label,action_summary,rescue_med_location,applies_to_host_schools,applies_to_transportation,applies_to_cafeteria,allergen_tags,active,effective_on,review_due_on
                S-302,01234,asthma,life_threatening,Asthma Inhaler,Asthma,Updated severe asthma action plan,Nurse station,true,true,false,,true,2024-09-01,2025-09-01
                """;
        StageBatchResult updStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.HEALTH_ALERT, "alerts_upd.csv",
                updCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(service.commitBatch(ds, districtAdminId, updStage.batch().id()).updates()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT severity FROM dbo.health_alerts WHERE student_id = ?")
                .param(studentTwoId).query(String.class).single()).isEqualTo("life_threatening");

        service.rollbackBatch(ds, districtAdminId, updStage.batch().id());
        assertThat(jdbc.sql("SELECT severity FROM dbo.health_alerts WHERE student_id = ?")
                .param(studentTwoId).query(String.class).single()).isEqualTo("high");

        // 5. Full rollback of initial batch.
        RollbackBatchResult fullRollback = service.rollbackBatch(ds, districtAdminId, staged.batch().id());
        assertThat(fullRollback.keysReversed()).isEqualTo(2);
        assertThat(count("dbo.health_alerts")).isZero();
        assertThat(count("dbo.health_clinical_notes")).isZero();
    }

    @Test
    @Order(4)
    void assessmentEtlCreatesLinkedBatchUpsertsScoresAndRollsBackParentAfterChildren() {
        String csv = """
                student_sis_id,school_code,school_year,assessment_family,subject_area,administration_window,administered_on,grade_tested,scale_score,percentile,proficiency_level,growth_percentile,lexile_score,rbg3_flagged,notes
                S-301,01234,2023-2024,m_step,ELA,summative,2024-05-03,03,1275.50,24,not_proficient,38,520,true,RBG3 reading follow-up
                S-302,01234,2024-2025,wida_screener,ELP,fall,2024-09-18,04,310.00,62,proficient,,,false,Initial ELP screener
                """;
        byte[] csvBytes = csv.getBytes(StandardCharsets.UTF_8);

        // 1. Dry-run stage: zero target writes.
        StageBatchResult staged = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ASSESSMENT, "assessments_hist.csv", csvBytes);
        assertThat(staged.report().isReady()).isTrue();
        assertThat(count("dbo.assessment_import_batches")).isZero();
        assertThat(count("dbo.student_assessments")).isZero();

        // 2. Commit batch: creates linked assessment_import_batches row + 2 student_assessments rows.
        CommitBatchResult committed = service.commitBatch(ds, districtAdminId, staged.batch().id());
        assertThat(committed.inserts()).isEqualTo(2);
        assertThat(committed.appliedKeysRecorded()).isEqualTo(3);
        assertThat(count("dbo.assessment_import_batches")).isEqualTo(1);
        assertThat(count("dbo.student_assessments")).isEqualTo(2);

        long firstImportBatchId = jdbc.sql("SELECT id FROM dbo.assessment_import_batches")
                .query(Long.class)
                .single();
        int rbg3Count = jdbc.sql(
                        "SELECT rbg3_alerts_triggered FROM dbo.assessment_import_batches WHERE id = ?")
                .param(firstImportBatchId)
                .query(Integer.class)
                .single();
        assertThat(rbg3Count).isEqualTo(1);

        BigDecimal storedScore = jdbc.sql("""
                        SELECT scale_score
                        FROM dbo.student_assessments
                        WHERE student_id = ? AND assessment_family = N'm_step'
                        """)
                .param(studentOneId)
                .query(BigDecimal.class)
                .single();
        assertThat(storedScore).isEqualByComparingTo("1275.50");

        Long linkedBatchId = jdbc.sql("""
                        SELECT import_batch_id
                        FROM dbo.student_assessments
                        WHERE student_id = ? AND assessment_family = N'm_step'
                        """)
                .param(studentOneId)
                .query(Long.class)
                .single();
        assertThat(linkedBatchId).isEqualTo(firstImportBatchId);

        // 3. Idempotent re-run (SHA-256 + natural-key re-run).
        assertThat(service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ASSESSMENT, "assessments_copy.csv", csvBytes)
                .duplicateCommittedBatch()).isTrue();

        StageBatchResult rerunStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ASSESSMENT, "assessments_rerun.csv",
                (csv + "\n").getBytes(StandardCharsets.UTF_8));
        CommitBatchResult rerunCommit = service.commitBatch(ds, districtAdminId, rerunStage.batch().id());
        assertThat(rerunCommit.inserts()).isZero();
        assertThat(rerunCommit.updates()).isZero();
        assertThat(rerunCommit.skips()).isEqualTo(2);
        assertThat(count("dbo.student_assessments")).isEqualTo(2);

        // Roll back the no-op rerun batch so its empty assessment_import_batches header is deleted.
        service.rollbackBatch(ds, districtAdminId, rerunStage.batch().id());
        assertThat(count("dbo.assessment_import_batches")).isEqualTo(1);

        // 4. Update batch -> rollback update restores prior scale_score AND prior import_batch_id, then deletes update header.
        String updCsv = """
                student_sis_id,school_code,school_year,assessment_family,subject_area,administration_window,administered_on,grade_tested,scale_score,percentile,proficiency_level,growth_percentile,lexile_score,rbg3_flagged,notes
                S-301,01234,2023-2024,m_step,ELA,summative,2024-05-03,03,1290.25,31,partially_proficient,44,560,false,Rescored M-STEP
                """;
        StageBatchResult updStage = service.stageBatch(
                ds, districtAdminId, HistoricalDomain.ASSESSMENT, "assessments_upd.csv",
                updCsv.getBytes(StandardCharsets.UTF_8));
        CommitBatchResult updCommit = service.commitBatch(ds, districtAdminId, updStage.batch().id());
        assertThat(updCommit.updates()).isEqualTo(1);
        assertThat(count("dbo.assessment_import_batches")).isEqualTo(2);
        assertThat(jdbc.sql("""
                        SELECT scale_score FROM dbo.student_assessments
                        WHERE student_id = ? AND assessment_family = N'm_step'
                        """)
                .param(studentOneId).query(BigDecimal.class).single()).isEqualByComparingTo("1290.25");

        RollbackBatchResult updRollback = service.rollbackBatch(ds, districtAdminId, updStage.batch().id());
        assertThat(updRollback.keysReversed()).isEqualTo(2);
        assertThat(count("dbo.assessment_import_batches")).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT scale_score FROM dbo.student_assessments
                        WHERE student_id = ? AND assessment_family = N'm_step'
                        """)
                .param(studentOneId).query(BigDecimal.class).single()).isEqualByComparingTo("1275.50");
        assertThat(jdbc.sql("""
                        SELECT import_batch_id FROM dbo.student_assessments
                        WHERE student_id = ? AND assessment_family = N'm_step'
                        """)
                .param(studentOneId).query(Long.class).single()).isEqualTo(firstImportBatchId);

        // 5. Full rollback of initial batch deletes student_assessments BEFORE assessment_import_batches.
        RollbackBatchResult fullRollback = service.rollbackBatch(ds, districtAdminId, staged.batch().id());
        assertThat(fullRollback.keysReversed()).isEqualTo(3);
        assertThat(count("dbo.student_assessments")).isZero();
        assertThat(count("dbo.assessment_import_batches")).isZero();
        assertThat(count("dbo.health_clinical_notes")).isZero();
    }

    // ---- Test Helpers ----------------------------------------------------------------------------------

    private static int count(String table) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    }

    private static long userWithRole(String email, String displayName, String roleKey) {
        long uid = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(email, displayName)
                .query(Long.class)
                .single();
        jdbc.sql("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, r.id, NULL, 1
                        FROM dbo.roles AS r
                        WHERE r.role_key COLLATE DATABASE_DEFAULT = ? COLLATE DATABASE_DEFAULT
                        """)
                .params(uid, roleKey)
                .update();
        return uid;
    }

    private static HikariDataSource pool(String db) {
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        cfg.setUsername(SharedSqlServer.username());
        cfg.setPassword(SharedSqlServer.password());
        cfg.setMaximumPoolSize(6);
        return new HikariDataSource(cfg);
    }
}
