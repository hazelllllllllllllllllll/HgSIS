package org.hydrogen.domain.registrar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.MichiganCa60PacketDocument;
import org.hydrogen.documents.MichiganCa60PacketRenderer;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.CreateRecordsRequestCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.FeederRuleRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.FlagMissingChildCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.HolisticWithdrawCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.HolisticWithdrawResult;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.IdentityVerificationRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildAlertRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildFlagRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.MissingChildTransferBlockedException;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordIdentityVerificationCommand;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferDashboard;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RecordsTransferRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverDashboard;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverDecisionRow;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverOverrideUpdate;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.RolloverRunSummary;
import org.hydrogen.domain.registrar.RegistrarLifecycleModels.WithdrawWizardSnapshot;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server domain tests for {@link RegistrarLifecycleService} ({@code V055}):
 * school feeder rules, Year-End Rollover preview/override/execute/rollback, Michigan MCL 380.1135
 * 14-day records transfer tracking + overdue detection, non-blocking holistic student withdrawal,
 * and Michigan CA-60 Cumulative Record PDF generation with zero clinical leakage and RBAC enforcement.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RegistrarLifecycleServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final LocalDate BASE_DATE = LocalDate.of(2026, 10, 15);
    private static final String CLINICAL_SENTINEL = "SEALED_CLINICAL_SECRET_9942";

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static RegistrarLifecycleService service;

    private static long districtId;
    private static long elemSchoolId;
    private static long middleSchoolId;
    private static long highSchoolId;
    private static long sourceYearId;
    private static long targetYearId;

    private static long districtAdminUser;
    private static long registrarUser;
    private static long teacherUser;

    private static long studentFifthId;
    private static long studentEleventhId;
    private static long studentTwelfthId;
    private static long studentHoldId;
    private static long studentWithdrawId;
    private static long withdrawSectionId;

    @BeforeAll
    static void setUp() throws Exception {
        dbName = SharedSqlServer.createDatabase("registrar_svc");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        config.setUsername(SharedSqlServer.username());
        config.setPassword(SharedSqlServer.password());
        config.setMaximumPoolSize(8);
        ds = new HikariDataSource(config);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "reg-svc", "Maple Valley Public Schools", Set.of("reg-svc.test"),
                SharedSqlServer.jdbcUrl(dbName), null, null, null, null, null,
                TenantDescriptor.STATUS_ACTIVE), ds);

        jdbc = JdbcClient.create(ds);
        service = serviceAt(BASE_DATE);

        districtId = insert("INSERT INTO dbo.districts (slug, name, state_district_code) "
                + "VALUES (N'maple-valley', N'Maple Valley Public Schools', N'08050')");
        elemSchoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Maple Elementary', N'01101')");
        middleSchoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Maple Middle', N'01102')");
        highSchoolId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Maple High', N'01103')");

        sourceYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");
        targetYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2027-28', '2027-08-24', '2028-06-10', 0)");

        districtAdminUser = createUser("admin@reg.test", "Jordan Miles", "district_admin", null);
        registrarUser = createUser("registrar@reg.test", "Elena Ortiz", "registrar", null);
        teacherUser = createUser("teacher@reg.test", "Devon Brooks", "teacher", highSchoolId);

        studentFifthId = createStudentWithEnrollment(elemSchoolId, "MV-501", "Aiden", "Clark", "05", sourceYearId, "1000000501");
        studentEleventhId = createStudentWithEnrollment(highSchoolId, "MV-1101", "Brianna", "Hayes", "11", sourceYearId, "1000001101");
        studentTwelfthId = createStudentWithEnrollment(highSchoolId, "MV-1201", "Carlos", "Rivera", "12", sourceYearId, "1000001201");
        studentHoldId = createStudentWithEnrollment(elemSchoolId, "MV-401", "Dana", "Kim", "04", sourceYearId, "1000000401");
        studentWithdrawId = createStudentWithEnrollment(highSchoolId, "MV-1001", "Nora", "Bennett", "10", sourceYearId, "1000001001");

        // Seed CA-60 and holistic withdrawal context for studentWithdrawId.
        seedRichStudentContext(studentWithdrawId);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        if (dbName != null) {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    @Order(1)
    void permissionsAndAccessControlAreEnforced() {
        assertThat(service.canManageRollover(ds, districtAdminUser)).isTrue();
        assertThat(service.canManageRollover(ds, registrarUser)).isTrue();
        assertThat(service.canManageRollover(ds, teacherUser)).isFalse();

        assertThat(service.canManageRecordsTransfer(ds, registrarUser)).isTrue();
        assertThat(service.canManageRecordsTransfer(ds, teacherUser)).isFalse();

        assertThat(service.canExportCa60(ds, registrarUser)).isTrue();
        assertThat(service.canExportCa60(ds, teacherUser)).isFalse();

        assertThatThrownBy(() -> service.loadRolloverDashboard(ds, teacherUser, null, null, null, null))
                .isInstanceOf(RegistrarAccessDeniedException.class);
        assertThatThrownBy(() -> service.loadRecordsDashboard(ds, teacherUser, null, null, null))
                .isInstanceOf(RegistrarAccessDeniedException.class);
        assertThatThrownBy(() -> service.renderCa60Pdf(ds, teacherUser, studentWithdrawId, "Maple Valley Public Schools"))
                .isInstanceOf(RegistrarAccessDeniedException.class);
    }

    @Test
    @Order(2)
    void feederRulesUpsertAndDelete() {
        FeederRuleRow elemToMiddle = service.saveFeederRule(ds, registrarUser, elemSchoolId, "05", middleSchoolId, "06");
        assertThat(elemToMiddle.fromSchoolId()).isEqualTo(elemSchoolId);
        assertThat(elemToMiddle.fromGrade()).isEqualTo("05");
        assertThat(elemToMiddle.toSchoolId()).isEqualTo(middleSchoolId);
        assertThat(elemToMiddle.toGrade()).isEqualTo("06");
        assertThat(elemToMiddle.active()).isTrue();

        // Upsert on same (from_school_id, from_grade) updates in place.
        FeederRuleRow updated = service.saveFeederRule(ds, registrarUser, elemSchoolId, "05", middleSchoolId, "06");
        assertThat(updated.id()).isEqualTo(elemToMiddle.id());

        FeederRuleRow tempRule = service.saveFeederRule(ds, registrarUser, middleSchoolId, "08", highSchoolId, "09");
        service.deleteFeederRule(ds, registrarUser, tempRule.id());

        RolloverDashboard dash = service.loadRolloverDashboard(ds, registrarUser, null, null, null, null);
        assertThat(dash.feederRules()).extracting(FeederRuleRow::id).containsExactly(elemToMiddle.id());
        assertThat(dash.schoolYears()).hasSize(2);
        assertThat(dash.schools()).hasSize(3);
    }

    @Test
    @Order(3)
    void rolloverPreviewOverrideExecuteAndRollbackLifecycle() {
        RolloverRunSummary preview = service.createRolloverPreview(ds, registrarUser, sourceYearId, targetYearId);
        assertThat(preview.status()).isEqualTo("preview");
        assertThat(preview.totalStudents()).isEqualTo(5);
        assertThat(preview.promoteCount()).isEqualTo(4);
        assertThat(preview.graduateCount()).isEqualTo(1);

        RolloverDashboard dash = service.loadRolloverDashboard(ds, registrarUser, preview.id(), null, null, null);
        assertThat(dash.selectedRun().id()).isEqualTo(preview.id());
        assertThat(dash.decisions()).hasSize(5);

        RolloverDecisionRow fifthDec = findDecision(dash.decisions(), studentFifthId);
        assertThat(fifthDec.action()).isEqualTo("promote");
        assertThat(fifthDec.targetSchoolId()).isEqualTo(middleSchoolId);
        assertThat(fifthDec.targetGrade()).isEqualTo("06");

        RolloverDecisionRow eleventhDec = findDecision(dash.decisions(), studentEleventhId);
        assertThat(eleventhDec.action()).isEqualTo("promote");
        assertThat(eleventhDec.targetSchoolId()).isEqualTo(highSchoolId);
        assertThat(eleventhDec.targetGrade()).isEqualTo("12");

        RolloverDecisionRow twelfthDec = findDecision(dash.decisions(), studentTwelfthId);
        assertThat(twelfthDec.action()).isEqualTo("graduate");
        assertThat(twelfthDec.targetSchoolId()).isNull();

        RolloverDecisionRow holdDec = findDecision(dash.decisions(), studentHoldId);

        // Apply manual overrides: retain 11th grader and summer_hold 4th grader.
        RolloverRunSummary afterOverrides = service.saveRolloverOverrides(ds, registrarUser, preview.id(), List.of(
                new RolloverOverrideUpdate(eleventhDec.id(), "retain", highSchoolId, "11", "Credit recovery required"),
                new RolloverOverrideUpdate(holdDec.id(), "summer_hold", elemSchoolId, "04", "Pending summer school")
        ));
        assertThat(afterOverrides.promoteCount()).isEqualTo(2);
        assertThat(afterOverrides.retainCount()).isEqualTo(1);
        assertThat(afterOverrides.holdCount()).isEqualTo(1);
        assertThat(afterOverrides.graduateCount()).isEqualTo(1);

        RolloverDashboard overriddenDash = service.loadRolloverDashboard(ds, registrarUser, preview.id(), null, null, "retain");
        assertThat(overriddenDash.decisions()).hasSize(1);
        assertThat(overriddenDash.decisions().getFirst().manualOverride()).isTrue();
        assertThat(overriddenDash.decisions().getFirst().note()).isEqualTo("Credit recovery required");

        // Execute atomically under AppLockService.
        RolloverRunSummary executed = service.executeRolloverRun(ds, registrarUser, preview.id());
        assertThat(executed.status()).isEqualTo("executed");
        assertThat(executed.executedAt()).isNotNull();

        // Verify database state after execution.
        assertThat(studentState(studentFifthId)).isEqualTo(middleSchoolId + "|06|active");
        assertThat(studentState(studentEleventhId)).isEqualTo(highSchoolId + "|11|active");
        assertThat(studentState(studentTwelfthId)).isEqualTo(highSchoolId + "|12|graduated");
        assertThat(studentState(studentHoldId)).isEqualTo(elemSchoolId + "|04|active");

        long targetEnrollments = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.enrollments
                WHERE school_year_id = ? AND status = N'active' AND end_date IS NULL
                """)
                .param(targetYearId)
                .query(Long.class)
                .single();
        assertThat(targetEnrollments).isEqualTo(3L);

        // Cannot re-execute or override an executed run.
        assertThatThrownBy(() -> service.executeRolloverRun(ds, registrarUser, preview.id()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.saveRolloverOverrides(ds, registrarUser, preview.id(), List.of()))
                .isInstanceOf(IllegalStateException.class);

        // Atomically roll back the executed run and confirm exact restoration.
        RolloverRunSummary rolledBack = service.rollbackRolloverRun(ds, registrarUser, preview.id());
        assertThat(rolledBack.status()).isEqualTo("rolled_back");
        assertThat(rolledBack.rolledBackAt()).isNotNull();

        assertThat(studentState(studentFifthId)).isEqualTo(elemSchoolId + "|05|active");
        assertThat(studentState(studentEleventhId)).isEqualTo(highSchoolId + "|11|active");
        assertThat(studentState(studentTwelfthId)).isEqualTo(highSchoolId + "|12|active");
        assertThat(studentState(studentHoldId)).isEqualTo(elemSchoolId + "|04|active");

        long cancelledTargetEnrollments = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.enrollments
                WHERE school_year_id = ? AND status = N'cancelled' AND end_date IS NOT NULL
                """)
                .param(targetYearId)
                .query(Long.class)
                .single();
        assertThat(cancelledTargetEnrollments).isEqualTo(3L);
    }

    @Test
    @Order(4)
    void recordsTransferRequestsFollow14DayStatutoryWindowAndOverdueRules() {
        LocalDate reqDate = LocalDate.of(2026, 9, 25);
        RecordsTransferRow inbound = service.createRecordsRequest(ds, registrarUser, new CreateRecordsRequestCommand(
                studentFifthId,
                elemSchoolId,
                "inbound",
                "Westbrook Public Schools",
                "41090",
                "records@westbrook.example",
                reqDate,
                "Requested CA-60 upon enrollment"));

        assertThat(inbound.requestedDate()).isEqualTo(reqDate);
        assertThat(inbound.dueDate()).isEqualTo(reqDate.plusDays(14));
        assertThat(inbound.status()).isEqualTo("requested");
        // BASE_DATE is Oct 15, 2026 -> due Oct 9, 2026 -> 6 days overdue!
        assertThat(inbound.overdue()).isTrue();
        assertThat(inbound.daysRemaining()).isEqualTo(-6L);

        RecordsTransferDashboard overdueDash = service.loadRecordsDashboard(ds, registrarUser, null, "overdue", null);
        assertThat(overdueDash.overdueCount()).isEqualTo(1);
        assertThat(overdueDash.openInboundCount()).isEqualTo(1);
        assertThat(overdueDash.requests()).extracting(RecordsTransferRow::id).containsExactly(inbound.id());

        RecordsTransferRow completed = service.updateRecordsRequestStatus(
                ds, registrarUser, inbound.id(), "complete", "CA-60 packet verified and filed");
        assertThat(completed.status()).isEqualTo("complete");
        assertThat(completed.completedDate()).isEqualTo(BASE_DATE);
        assertThat(completed.overdue()).isFalse();
        assertThat(completed.daysRemaining()).isZero();
        assertThat(completed.trackingNote()).isEqualTo("CA-60 packet verified and filed");
    }

    @Test
    @Order(5)
    void ca60PdfRendersOfficialPacketWithZeroClinicalLeakage() {
        MichiganCa60PacketDocument doc = service.buildCa60Document(
                ds, registrarUser, studentWithdrawId, "Maple Valley Public Schools");
        String xhtml = new MichiganCa60PacketRenderer().renderXhtml(doc);

        assertThat(xhtml)
                .contains("OFFICIAL MICHIGAN CA-60 CUMULATIVE RECORD")
                .contains("CONFIDENTIAL EDUCATIONAL RECORD (FERPA)")
                .contains("Bennett, Nora")
                .contains("1000001001")
                .contains("Hannah Bennett")
                .contains("Maple High")
                .contains("ENG101")
                .contains("English 9")
                .contains("Complete")
                .contains("Tier-3 sealed clinical")
                .doesNotContain(CLINICAL_SENTINEL);

        byte[] pdf = service.renderCa60Pdf(ds, registrarUser, studentWithdrawId, "Maple Valley Public Schools");
        assertThat(pdf).hasSizeGreaterThan(2000);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(new String(pdf, StandardCharsets.ISO_8859_1)).doesNotContain(CLINICAL_SENTINEL);
    }

    @Test
    @Order(6)
    void holisticWithdrawWizardInspectsAllDomainsAndExecutesCleanly() {
        WithdrawWizardSnapshot snapshot = service.loadWithdrawWizard(ds, registrarUser, studentWithdrawId);
        assertThat(snapshot.studentName()).isEqualTo("Nora Bennett");
        assertThat(snapshot.activeEnrollmentId()).isNotNull();
        assertThat(snapshot.activeSectionCount()).isEqualTo(1);
        assertThat(snapshot.unreturnedAssetCount()).isEqualTo(1);
        assertThat(snapshot.assetReplacementTotalCents()).isEqualTo(28900);
        assertThat(snapshot.unreturnedAssetLabels()).hasSize(1);
        assertThat(snapshot.openFeeBalanceCents()).isEqualTo(4550);
        assertThat(snapshot.cafeteriaBalanceCents()).isEqualTo(1225);
        assertThat(snapshot.hasActiveSpedPlan()).isTrue();
        assertThat(snapshot.hasActiveHealthAlert()).isTrue();
        assertThat(snapshot.hasActiveTransportAssignment()).isTrue();
        assertThat(snapshot.canWithdraw()).isTrue();
        assertThat(snapshot.canExportCa60()).isTrue();
        assertThat(snapshot.canCreateRecordsRequest()).isTrue();

        HolisticWithdrawResult result = service.executeHolisticWithdraw(
                ds,
                registrarUser,
                studentWithdrawId,
                new HolisticWithdrawCommand(
                        BASE_DATE,
                        "08",
                        true,
                        true,
                        true,
                        "East Lansing Public Schools",
                        "33010",
                        "registrar@eastlansing.example",
                        "Family relocated out of district"));

        assertThat(result.studentId()).isEqualTo(studentWithdrawId);
        assertThat(result.droppedSections()).isEqualTo(1);
        assertThat(result.assetsFlagged()).isTrue();
        assertThat(result.recordsRequestId()).isNotNull();
        assertThat(result.summary()).contains("exit code 08");

        // Verify student status, closed enrollment, dropped schedule, flagged asset, and 14-day outbound request.
        assertThat(studentState(studentWithdrawId)).isEqualTo(highSchoolId + "|10|withdrawn");

        String enrStatus = jdbc.sql("SELECT status FROM dbo.enrollments WHERE id = ? AND student_id = ?")
                .params(snapshot.activeEnrollmentId(), studentWithdrawId)
                .query(String.class)
                .single();
        assertThat(enrStatus).isEqualTo("withdrawn");

        String schedStatus = jdbc.sql("SELECT status FROM dbo.student_schedules WHERE student_id = ? AND section_id = ?")
                .params(studentWithdrawId, withdrawSectionId)
                .query(String.class)
                .single();
        assertThat(schedStatus).isEqualTo("dropped");

        String assetClearance = jdbc.sql("SELECT clearance_status FROM dbo.asset_assignments WHERE student_id = ?")
                .param(studentWithdrawId)
                .query(String.class)
                .single();
        assertThat(assetClearance).isEqualTo("withdrawn_unreturned");

        RecordsTransferDashboard outDash = service.loadRecordsDashboard(ds, registrarUser, "outbound", null, highSchoolId);
        assertThat(outDash.requests()).anySatisfy(r -> {
            assertThat(r.id()).isEqualTo(result.recordsRequestId());
            assertThat(r.partnerDistrictName()).isEqualTo("East Lansing Public Schools");
            assertThat(r.dueDate()).isEqualTo(BASE_DATE.plusDays(14));
        });
    }

    @Test
    @Order(7)
    void missingChildFlagHardBlocksCa60AndOutboundTransfersAndLogsLawEnforcementAlerts() {
        assertThat(service.canManageMissingChild(ds, districtAdminUser)).isTrue();
        assertThat(service.canManageMissingChild(ds, registrarUser)).isTrue();
        assertThat(service.canManageMissingChild(ds, teacherUser)).isFalse();

        assertThatThrownBy(() -> service.flagMissingChild(
                ds, teacherUser, studentFifthId, "Michigan State Police", "517-555-0100", "MSP-DENIED", BASE_DATE))
                .isInstanceOf(RegistrarAccessDeniedException.class);

        // Place active MCL 380.1134 hold on studentFifthId.
        MissingChildFlagRow flag = service.flagMissingChild(
                ds,
                registrarUser,
                new FlagMissingChildCommand(
                        studentFifthId,
                        "Michigan State Police",
                        "517-555-0199",
                        "MSP-2026-4410",
                        BASE_DATE));
        assertThat(flag.id()).isPositive();
        assertThat(flag.status()).isEqualTo("active");
        assertThat(service.hasActiveMissingChildFlag(ds, studentFifthId)).isTrue();
        assertThat(service.listActiveMissingChildFlags(ds, registrarUser))
                .extracting(MissingChildFlagRow::id)
                .contains(flag.id());

        // 1. CA-60 PDF export is hard-blocked AND commits a missing_child_request_alerts row.
        assertThatThrownBy(() -> service.renderCa60Pdf(ds, registrarUser, studentFifthId, "Maple Valley Public Schools"))
                .isInstanceOf(MissingChildTransferBlockedException.class)
                .hasMessageContaining("MSP-2026-4410");

        // 2. Outbound records transfer request is hard-blocked AND commits a second alert row (no transfer created).
        assertThatThrownBy(() -> service.createRecordsRequest(ds, registrarUser, new CreateRecordsRequestCommand(
                studentFifthId,
                elemSchoolId,
                "outbound",
                "Bayview Public Schools",
                "82077",
                "records@bayview.test",
                BASE_DATE,
                "Outbound CA-60 request")))
                .isInstanceOf(MissingChildTransferBlockedException.class);

        Integer blockedOutboundRows = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.records_transfer_requests
                WHERE student_id = ?
                  AND partner_district_name = N'Bayview Public Schools'
                """)
                .param(studentFifthId)
                .query(Integer.class)
                .single();
        assertThat(blockedOutboundRows).isZero();

        // 3. Advancing an existing outbound request to 'sent' for a newly flagged student is hard-blocked.
        RecordsTransferRow preFlagOutbound = service.createRecordsRequest(ds, registrarUser, new CreateRecordsRequestCommand(
                studentEleventhId,
                highSchoolId,
                "outbound",
                "Pinehurst Public Schools",
                "82088",
                "records@pinehurst.test",
                BASE_DATE,
                "Pending outbound transfer"));
        MissingChildFlagRow eleventhFlag = service.flagMissingChild(
                ds, registrarUser, studentEleventhId, "County Sheriff Department", "313-555-0188", "CSD-2026-7712", BASE_DATE);

        assertThatThrownBy(() -> service.advanceRecordsRequest(
                ds, registrarUser, preFlagOutbound.id(), "sent", "Attempted send"))
                .isInstanceOf(MissingChildTransferBlockedException.class);

        String unchangedStatus = jdbc.sql("SELECT status FROM dbo.records_transfer_requests WHERE id = ?")
                .param(preFlagOutbound.id())
                .query(String.class)
                .single();
        assertThat(unchangedStatus).isEqualTo("requested");

        // All 3 blocked attempts persisted in dbo.missing_child_request_alerts.
        List<MissingChildAlertRow> alerts = service.listMissingChildAlerts(ds, registrarUser);
        assertThat(alerts).hasSizeGreaterThanOrEqualTo(3);
        assertThat(alerts).anySatisfy(a -> {
            assertThat(a.studentId()).isEqualTo(studentFifthId);
            assertThat(a.requesterName()).isEqualTo("Bayview Public Schools");
            assertThat(a.requesterContact()).isEqualTo("records@bayview.test");
        });

        // 4. Cancel hold (MCL 380.1134(4) 7-day removal clock), confirm CA-60 unblocked, then complete removal.
        MissingChildFlagRow cancelled = service.cancelMissingChildFlag(ds, registrarUser, flag.id(), BASE_DATE);
        assertThat(cancelled.status()).isEqualTo("cancelled_pending_removal");
        assertThat(cancelled.cancellationReceivedOn()).isEqualTo(BASE_DATE);
        assertThat(cancelled.removalDueOn()).isEqualTo(BASE_DATE.plusDays(7));
        assertThat(service.hasActiveMissingChildFlag(ds, studentFifthId)).isFalse();

        byte[] unblockedPdf = service.renderCa60Pdf(ds, registrarUser, studentFifthId, "Maple Valley Public Schools");
        assertThat(new String(unblockedPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        MissingChildFlagRow removed = service.completeMissingChildRemoval(ds, registrarUser, flag.id(), BASE_DATE.plusDays(2));
        assertThat(removed.status()).isEqualTo("removed");
        assertThat(removed.removedOn()).isEqualTo(BASE_DATE.plusDays(2));

        // Clean up eleventh student's hold for any later tests.
        service.cancelMissingChildFlag(ds, registrarUser, eleventhFlag.id(), BASE_DATE);
        service.completeMissingChildRemoval(ds, registrarUser, eleventhFlag.id(), BASE_DATE);
    }

    @Test
    @Order(8)
    void ca60AppliesHouseholdAddressPolicyForAcpSubstituteAndShelterSuppression() {
        long acpStudentId = createStudentWithEnrollment(
                highSchoolId, "MV-ACP-1", "Claire", "Foster", "10", sourceYearId, "1000009001");
        long acpHouseholdId = insert("""
                INSERT INTO dbo.households
                    (street_line_1, city, state_code, postal_code, address_confidentiality_mode, acp_participant_id)
                VALUES (N'PO Box 30001', N'Lansing', N'MI', N'48909', N'acp_substitute', N'ACP-MI-8812')
                """);
        insert("INSERT INTO dbo.household_members (household_id, student_id) VALUES (" + acpHouseholdId + ", " + acpStudentId + ")");

        MichiganCa60PacketDocument acpDoc = service.buildCa60Document(
                ds, registrarUser, acpStudentId, "Maple Valley Public Schools");
        assertThat(acpDoc.homeAddress())
                .contains("PO Box 30001")
                .contains("Lansing");

        long shelterStudentId = createStudentWithEnrollment(
                highSchoolId, "MV-SHL-1", "Owen", "Grant", "10", sourceYearId, "1000009002");
        long shelterHouseholdId = insert("""
                INSERT INTO dbo.households
                    (street_line_1, city, state_code, postal_code, address_confidentiality_mode)
                VALUES (N'999 Confidential Shelter Ln', N'Detroit', N'MI', N'48201', N'standard')
                """);
        insert("INSERT INTO dbo.household_members (household_id, student_id) VALUES (" + shelterHouseholdId + ", " + shelterStudentId + ")");
        insert("""
                INSERT INTO dbo.student_stability_cases
                    (student_id, school_year_id, program_type, status, identified_on, school_of_origin_id, liaison_user_id)
                VALUES (%d, %d, N'mckinney_vento', N'active', '2026-09-01', %d, %d)
                """.formatted(shelterStudentId, sourceYearId, highSchoolId, districtAdminUser));

        MichiganCa60PacketDocument shelterDoc = service.buildCa60Document(
                ds, registrarUser, shelterStudentId, "Maple Valley Public Schools");
        assertThat(shelterDoc.homeAddress()).isEmpty();
        String shelterXhtml = new MichiganCa60PacketRenderer().renderXhtml(shelterDoc);
        assertThat(shelterXhtml).doesNotContain("999 Confidential Shelter Ln");
    }

    @Test
    @Order(9)
    void identityVerificationTracks30DayAnd60DayClocksAndOverdueReferrals() {
        LocalDate enrollDate = BASE_DATE.minusDays(45);
        IdentityVerificationRow overdue = service.recordIdentityVerification(
                ds,
                registrarUser,
                new RecordIdentityVerificationCommand(
                        studentHoldId,
                        enrollDate,
                        "pending",
                        null,
                        enrollDate.plusDays(30),
                        null,
                        null,
                        true,
                        "Affidavit discrepancy pending review"));

        assertThat(overdue.thirtyDayDueOn()).isEqualTo(enrollDate.plusDays(30));
        assertThat(overdue.secondNoticeDueOn()).isEqualTo(enrollDate.plusDays(60));
        assertThat(overdue.overdueThirtyDay()).isTrue();
        assertThat(overdue.suspiciousAffidavitFlagged()).isTrue();

        List<IdentityVerificationRow> overdueList = service.listOverdueIdentityVerifications(ds, registrarUser);
        assertThat(overdueList).extracting(IdentityVerificationRow::studentId).contains(studentHoldId);

        IdentityVerificationRow verified = service.recordIdentityVerification(
                ds,
                registrarUser,
                new RecordIdentityVerificationCommand(
                        studentHoldId,
                        enrollDate,
                        "birth_certificate",
                        BASE_DATE,
                        enrollDate.plusDays(30),
                        null,
                        null,
                        false,
                        "Certified birth certificate inspected"));

        assertThat(verified.proofKind()).isEqualTo("birth_certificate");
        assertThat(verified.verifiedOn()).isEqualTo(BASE_DATE);
        assertThat(verified.overdueThirtyDay()).isFalse();
        assertThat(service.listOverdueIdentityVerifications(ds, registrarUser))
                .extracting(IdentityVerificationRow::studentId)
                .doesNotContain(studentHoldId);
    }

    // ---- Test Seeding & Helpers -------------------------------------------------------------------------

    private static void seedRichStudentContext(long studentId) {
        // Household & guardian
        long householdId = insert("""
                INSERT INTO dbo.households (street_line_1, city, state_code, postal_code)
                VALUES (N'412 Oak Street', N'Hastings', N'MI', N'49058')
                """);
        insert("INSERT INTO dbo.household_members (household_id, student_id) VALUES (" + householdId + ", " + studentId + ")");
        long guardianId = insert("""
                INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile)
                VALUES (N'Hannah', N'Bennett', N'hannah.bennett@example.test', N'269-555-0148')
                """);
        insert("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority)
                VALUES (%d, %d, N'Mother', 1, 1, 1)
                """.formatted(studentId, guardianId));

        // Active course section & schedule
        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, mmc_requirement_area) "
                + "VALUES (" + districtId + ", " + highSchoolId + ", N'ENG101', N'English 9', N'ela')");
        withdrawSectionId = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, takes_attendance, active) "
                + "VALUES (" + sourceYearId + ", " + highSchoolId + ", " + courseId + ", N'01', 1, 1)");
        insert("""
                INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status)
                VALUES (%d, %d, '2026-08-25', N'active')
                """.formatted(studentId, withdrawSectionId));

        // Daily attendance
        insert("""
                INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio)
                VALUES (%d, %d, '2026-09-02', N'present', 360, 360, 1.0000)
                """.formatted(studentId, highSchoolId));

        // Transcript entry
        insert("""
                INSERT INTO dbo.transcript_entries
                    (student_id, school_year_id, school_id, course_code, course_title, subject_area, grade_level,
                     term_label, letter_grade, gpa_points, weighted_gpa_points, credits_attempted, credits_earned)
                VALUES (%d, %d, %d, N'ENG101', N'English 9', N'ela', N'09', N'S1', N'A', 4.000, 4.000, 1.00, 1.00)
                """.formatted(studentId, sourceYearId, highSchoolId));

        // MCIR status + dose
        insert("""
                INSERT INTO dbo.health_mcir_statuses (student_id, school_id, school_year_id, reportable_cohort, mcir_status)
                VALUES (%d, %d, %d, N'grade_7', N'complete')
                """.formatted(studentId, highSchoolId, sourceYearId));
        insert("""
                INSERT INTO dbo.health_immunization_doses (student_id, cvx_code, vaccine_group, administered_on, dose_number)
                VALUES (%d, N'115', N'DTAP_TDAP', '2024-08-15', 1)
                """.formatted(studentId));

        // Unreturned Chromebook asset
        long modelId = insert("""
                INSERT INTO dbo.asset_models (category, manufacturer, model_name, default_replacement_cost_cents)
                VALUES (N'chromebook', N'Dell', N'Chromebook 3110', 28900)
                """);
        long assetId = insert("""
                INSERT INTO dbo.assets (asset_tag, serial_number, model_id, category, home_school_id, current_school_id, lifecycle_state)
                VALUES (N'CB-9001', N'SN-CB-9001', %d, N'chromebook', %d, %d, N'checked_out')
                """.formatted(modelId, highSchoolId, highSchoolId));
        insert("""
                INSERT INTO dbo.asset_assignments (asset_id, student_id, school_id, school_year_id, assignment_kind, checked_out_by_user_id)
                VALUES (%d, %d, %d, %d, N'primary_1to1', %d)
                """.formatted(assetId, studentId, highSchoolId, sourceYearId, registrarUser));

        // Open fee obligation ($45.50)
        long feeAcctId = insert("""
                INSERT INTO dbo.fee_student_accounts (student_id, current_balance)
                VALUES (%d, 45.50)
                """.formatted(studentId));
        long feeCatId = insert("""
                INSERT INTO dbo.fee_catalog_items (school_id, item_code, title, fee_category, default_amount, fund_code, gl_revenue_account)
                VALUES (%d, N'LAB-CHEM', N'Chemistry Lab Fee', N'course_lab', 45.50, N'11', N'11-0181-0000-000-0000-00000')
                """.formatted(highSchoolId));
        insert("""
                INSERT INTO dbo.fee_student_obligations
                    (account_id, student_id, school_id, school_year_id, fee_catalog_id, description, fee_category,
                     fund_code, gl_revenue_account, assessed_amount, remaining_balance, status)
                VALUES (%d, %d, %d, %d, %d, N'Chemistry Lab Fee', N'course_lab', N'11',
                        N'11-0181-0000-000-0000-00000', 45.50, 45.50, N'open')
                """.formatted(feeAcctId, studentId, highSchoolId, sourceYearId, feeCatId));

        // Cafeteria account balance ($12.25 -> 1225 cents)
        insert("""
                INSERT INTO dbo.cafeteria_accounts (account_type, student_id, school_id, balance_cents)
                VALUES (N'student', %d, %d, 1225)
                """.formatted(studentId, highSchoolId));

        // Active SPED plan + sealed clinical note sentinel (must NEVER appear in CA-60 PDF!)
        long planId = insert("""
                INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status)
                VALUES (%d, %d, N'iep', N'active')
                """.formatted(studentId, highSchoolId));
        insert("""
                INSERT INTO dbo.plan_clinical_notes (support_plan_id, student_id, note_type, title, body_ciphertext, kek_version)
                VALUES (%d, %d, N'clinical', N'Private Session', N'%s', N'v1')
                """.formatted(planId, studentId, CLINICAL_SENTINEL));

        // Active life-safety health alert
        insert("""
                INSERT INTO dbo.health_alerts
                    (student_id, school_id, alert_category, severity, chip_label, compact_chip_label, action_summary, active)
                VALUES (%d, %d, N'asthma', N'high', N'Asthma Inhaler', N'Asthma', N'Keep rescue inhaler accessible', 1)
                """.formatted(studentId, highSchoolId));

        // Active transportation assignment
        long routeId = insert("""
                INSERT INTO dbo.transport_routes (school_year_id, school_id, route_code, route_name, leg_type)
                VALUES (%d, %d, N'R-12', N'North Loop AM', N'am')
                """.formatted(sourceYearId, highSchoolId));
        insert("""
                INSERT INTO dbo.student_transport_assignments (student_id, school_year_id, leg_type, route_id, effective_from, active)
                VALUES (%d, %d, N'am', %d, '2026-08-25', 1)
                """.formatted(studentId, sourceYearId, routeId));
    }

    private static RegistrarLifecycleService serviceAt(LocalDate date) {
        Clock fixed = Clock.fixed(date.atTime(LocalTime.of(10, 0)).atZone(DETROIT).toInstant(), DETROIT);
        return new RegistrarLifecycleService(
                new StudentScopeService(), new AppLockService(), null, new MichiganCa60PacketRenderer(), fixed);
    }

    private static long createUser(String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + displayName + "')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                """)
                .params(userId, schoolId == null ? new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.BIGINT, null) : schoolId, roleKey)
                .update();
        return userId;
    }

    private static long createStudentWithEnrollment(
            long schoolId, String sisId, String first, String last, String grade, long yearId, String uic) {
        long studentId = insert("""
                INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, grade_level, status, birth_date)
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'%s', N'%s', N'active', '2011-04-12')
                """.formatted(schoolId, sisId, uic, uic, first, last, grade));
        insert("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary, enrollment_role, fte, entry_code)
                VALUES (%d, %d, %d, N'%s', '2026-08-25', N'active', 1, N'home', 1.00, N'01')
                """.formatted(studentId, schoolId, yearId, grade));
        return studentId;
    }

    private static String studentState(long studentId) {
        return jdbc.sql("SELECT school_id, grade_level, status FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query((rs, n) -> rs.getLong("school_id") + "|" + rs.getString("grade_level") + "|" + rs.getString("status"))
                .single();
    }

    private static RolloverDecisionRow findDecision(List<RolloverDecisionRow> rows, long studentId) {
        return rows.stream()
                .filter(r -> r.studentId() == studentId)
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing rollover decision for student " + studentId));
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
    }
}
