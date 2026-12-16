package org.hydrogen.domain.registrar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaImportBatchRow;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.PspaImportResult;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyChangeRequestRow;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.ResidencyQueueDashboard;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeDashboard;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergePreview;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.StudentMergeResult;
import org.hydrogen.domain.registrar.RegistrarDataOpsModels.SubmitResidencyRequestCommand;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.search.StudentPhotoService;
import org.hydrogen.domain.search.UnifiedSearchModels.StudentPhotoBinary;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/**
 * Live SQL Server integration tests for Wave B Track B3 registrar domain services:
 * {@link StudentMergeService}, {@link PspaPhotoImportService}, and {@link ResidencyChangeService}.
 */
class StudentMergePspaAndResidencyServiceTest {

    private static final byte[] VALID_PNG = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    };
    private static final byte[] VALID_JPEG = new byte[] {
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
            0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01
    };

    private final StudentScopeService scopeService = new StudentScopeService();
    private final StudentPhotoService photoService = new StudentPhotoService();
    private final StudentMergeService mergeService = new StudentMergeService(scopeService, new AppLockService());
    private final PspaPhotoImportService pspaService = new PspaPhotoImportService(scopeService, photoService);
    private final ResidencyChangeService residencyService = new ResidencyChangeService(scopeService);

    @Test
    void studentMergePreviewExecutesTransactionallyAndMergesGuardians() {
        String dbName = SharedSqlServer.createDatabase("reg_merge_svc_test");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "reg-merge", "Registrar Merge Test District");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts").query(Long.class).single();
            long schoolAId = createSchool(db, districtId, "Oakridge High");
            long schoolBId = createSchool(db, districtId, "Riverbend Middle");
            long schoolYearId = createCurrentSchoolYear(db, "2026-27");

            long registrarAId = createUser(db, "reg-a@merge.test", "Taylor Registrar");
            long teacherId = createUser(db, "teacher@merge.test", "Alex Teacher");
            assignRole(db, registrarAId, "registrar", schoolAId);
            assignRole(db, teacherId, "teacher", schoolAId);

            // Permissions
            assertThat(mergeService.canMerge(ds, registrarAId)).isTrue();
            assertThat(mergeService.canMerge(ds, teacherId)).isFalse();
            assertThatThrownBy(() -> mergeService.loadDashboard(ds, teacherId))
                    .isInstanceOf(RegistrarDataOpsAccessDeniedException.class);

            // Duplicate students at School A: survivor has no UIC yet, duplicate has UIC + photo + extra guardian.
            long survivorId = createStudent(
                    db, schoolAId, "S-2001", null, "Maya", "Rivera",
                    LocalDate.of(2011, 4, 12), "09", "active");
            long retiredId = createStudent(
                    db, schoolAId, "S-2002", "9988776655", "Maya", "Rivera",
                    LocalDate.of(2011, 4, 12), "09", "active");
            long schoolBStudentId = createStudent(
                    db, schoolBId, "S-3001", "1122334455", "Liam", "Chen",
                    LocalDate.of(2012, 8, 5), "08", "active");

            enrollStudent(db, survivorId, schoolAId, schoolYearId, LocalDate.of(2026, 8, 25));
            enrollStudent(db, retiredId, schoolAId, schoolYearId, LocalDate.of(2026, 8, 26));
            enrollStudent(db, schoolBStudentId, schoolBId, schoolYearId, LocalDate.of(2026, 8, 25));

            // Shared guardian + unique guardian on retired + duplicate guardian for guardian merge test.
            long sharedGuardianId = createGuardian(db, "Rosa", "Rivera", "rosa@family.test", null);
            long uniqueGuardianId = createGuardian(db, "Carlos", "Rivera", null, "555-0102");
            long dupGuardianId = createGuardian(db, "Rosa", "Rivera", null, "555-0199");

            linkGuardian(db, survivorId, sharedGuardianId, "Mother");
            linkGuardian(db, retiredId, sharedGuardianId, "Mother");
            linkGuardian(db, retiredId, uniqueGuardianId, "Father");

            long household1 = createHousehold(db, "101 Maple St", "Ann Arbor", "MI", "48104");
            long household2 = createHousehold(db, "202 Birch Ave", "Ann Arbor", "MI", "48104");
            addStudentToHousehold(db, household1, survivorId);
            addStudentToHousehold(db, household1, retiredId);
            addStudentToHousehold(db, household2, retiredId);
            addGuardianToHousehold(db, household1, sharedGuardianId);
            addGuardianToHousehold(db, household1, dupGuardianId);
            addGuardianToHousehold(db, household2, dupGuardianId);

            // Photos: upload current portrait on retired student; survivor has none so it should become current on survivor.
            photoService.uploadPhoto(ds, registrarAId, retiredId, "image/png", VALID_PNG, "upload");

            // Emergency contact on retired student.
            db.sql("""
                    INSERT INTO dbo.emergency_contacts (student_id, first_name, last_name, relationship, phone_primary, priority)
                    VALUES (?, N'Elena', N'Gomez', N'Aunt', N'555-0144', 1)
                    """).param(retiredId).update();

            // Dashboard detects duplicate pair.
            StudentMergeDashboard dashboard = mergeService.loadDashboard(ds, registrarAId);
            assertThat(dashboard.canMerge()).isTrue();
            assertThat(dashboard.suggestedDuplicates()).anySatisfy(pair -> {
                assertThat(pair.primaryStudentId()).isEqualTo(survivorId);
                assertThat(pair.duplicateStudentId()).isEqualTo(retiredId);
                assertThat(pair.matchReason()).contains("Exact name");
            });

            // School-A registrar cannot preview merge involving out-of-scope School-B student.
            assertThatThrownBy(() -> mergeService.previewMerge(ds, registrarAId, survivorId, schoolBStudentId))
                    .isInstanceOf(RegistrarDataOpsAccessDeniedException.class);

            // Preview merge counts child rows accurately.
            StudentMergePreview preview = mergeService.previewMerge(ds, registrarAId, survivorId, retiredId);
            assertThat(preview.canExecute()).isTrue();
            assertThat(preview.childCountsToMove().get("enrollments")).isEqualTo(1);
            assertThat(preview.childCountsToMove().get("student_guardians")).isEqualTo(2);
            assertThat(preview.childCountsToMove().get("student_photos")).isEqualTo(1);
            assertThat(preview.childCountsToMove().get("emergency_contacts")).isEqualTo(1);

            // Execute merge transactionally.
            StudentMergeResult result = mergeService.executeMerge(
                    ds, registrarAId, survivorId, retiredId, "Duplicate fall intake entry");
            assertThat(result.mergeLogId()).isPositive();
            assertThat(result.survivorStudentId()).isEqualTo(survivorId);
            assertThat(result.retiredStudentId()).isEqualTo(retiredId);
            assertThat(result.totalRowsMoved()).isGreaterThanOrEqualTo(5);
            assertThat(result.movedByTable().get("enrollments")).isEqualTo(1);
            assertThat(result.movedByTable().get("student_guardians")).isEqualTo(1);
            assertThat(result.movedByTable().get("student_photos")).isEqualTo(1);
            assertThat(result.movedByTable().get("emergency_contacts")).isEqualTo(1);

            // Retired student is marked merged with pointer and UIC cleared; survivor inherited UIC.
            Map<String, Object> retiredRow = db.sql(
                    "SELECT status, merged_into_student_id, uic, state_student_id FROM dbo.students WHERE id = ?")
                    .param(retiredId).query().singleRow();
            assertThat(retiredRow.get("status")).isEqualTo("merged");
            assertThat(((Number) retiredRow.get("merged_into_student_id")).longValue()).isEqualTo(survivorId);
            assertThat(retiredRow.get("uic")).isNull();

            Map<String, Object> survivorRow = db.sql(
                    "SELECT uic, state_student_id FROM dbo.students WHERE id = ?")
                    .param(survivorId).query().singleRow();
            assertThat(survivorRow.get("uic")).isEqualTo("9988776655");
            assertThat(survivorRow.get("state_student_id")).isEqualTo("9988776655");

            // Survivor now owns the current portrait photo.
            Optional<StudentPhotoBinary> survivorPhoto = photoService.loadCurrentPhoto(ds, survivorId);
            assertThat(survivorPhoto).isPresent();
            assertThat(survivorPhoto.get().bytes()).isEqualTo(VALID_PNG);

            // Merge history appears in dashboard and duplicate pair disappears.
            StudentMergeDashboard afterDashboard = mergeService.loadDashboard(ds, registrarAId);
            assertThat(afterDashboard.suggestedDuplicates()).isEmpty();
            assertThat(afterDashboard.mergeHistory()).hasSize(1);
            assertThat(afterDashboard.mergeHistory().get(0).id()).isEqualTo(result.mergeLogId());
            assertThat(afterDashboard.mergeHistory().get(0).retiredLocalId()).isEqualTo("S-2002");

            // Audit trail captured registrar actor.
            Integer mergeAuditCount = db.sql("""
                    SELECT COUNT(*)
                    FROM dbo.record_changes
                    WHERE table_name = N'student_merge_log'
                      AND record_id = ?
                      AND actor_user_id = ?
                    """).params(result.mergeLogId(), registrarAId).query(Integer.class).single();
            assertThat(mergeAuditCount).isPositive();

            // Guardian merge: link dupGuardianId to survivorId (duplicate open link) + another student (unique link).
            long siblingId = createStudent(
                    db, schoolAId, "S-2003", null, "Mateo", "Rivera",
                    LocalDate.of(2013, 6, 1), "07", "active");
            enrollStudent(db, siblingId, schoolAId, schoolYearId, LocalDate.of(2026, 8, 25));
            linkGuardian(db, survivorId, dupGuardianId, "Mother");
            linkGuardian(db, siblingId, dupGuardianId, "Mother");

            int movedGuardianRows = mergeService.mergeGuardians(ds, registrarAId, sharedGuardianId, dupGuardianId);
            assertThat(movedGuardianRows).isGreaterThanOrEqualTo(2);

            // Shared guardian now linked to both survivorId and siblingId, and backfilled mobile phone.
            Integer openLinksForShared = db.sql(
                    "SELECT COUNT(*) FROM dbo.student_guardians WHERE guardian_id = ? AND ended_at IS NULL")
                    .param(sharedGuardianId).query(Integer.class).single();
            assertThat(openLinksForShared).isEqualTo(2);

            Integer openLinksForRetiredGuardian = db.sql(
                    "SELECT COUNT(*) FROM dbo.student_guardians WHERE guardian_id = ? AND ended_at IS NULL")
                    .param(dupGuardianId).query(Integer.class).single();
            assertThat(openLinksForRetiredGuardian).isZero();

            String backfilledPhone = db.sql("SELECT phone_mobile FROM dbo.guardians WHERE id = ?")
                    .param(sharedGuardianId).query(String.class).single();
            assertThat(backfilledPhone).isEqualTo("555-0199");
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void pspaPhotoImportSupportsDryRunCommitDirectFilenamesAndRejectsZipSlip() throws IOException {
        String dbName = SharedSqlServer.createDatabase("reg_pspa_svc_test");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "reg-pspa", "Registrar PSPA Test District");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts").query(Long.class).single();
            long schoolId = createSchool(db, districtId, "Cedar Valley Elementary");
            long schoolYearId = createCurrentSchoolYear(db, "2026-27");

            long registrarId = createUser(db, "reg@pspa.test", "Morgan Registrar");
            long teacherId = createUser(db, "teacher@pspa.test", "Jordan Teacher");
            assignRole(db, registrarId, "registrar", schoolId);
            assignRole(db, teacherId, "teacher", schoolId);

            assertThat(pspaService.canImportPhotos(ds, registrarId)).isTrue();
            assertThat(pspaService.canImportPhotos(ds, teacherId)).isFalse();
            assertThatThrownBy(() -> pspaService.listRecentBatches(ds, teacherId))
                    .isInstanceOf(RegistrarDataOpsAccessDeniedException.class);

            long studentBySis = createStudent(
                    db, schoolId, "L-1001", "8800001001", "Noah", "Kim",
                    LocalDate.of(2016, 2, 10), "04", "active");
            long studentByUic = createStudent(
                    db, schoolId, "L-1002", "8800001002", "Sofia", "Diaz",
                    LocalDate.of(2015, 11, 3), "05", "active");
            long studentByName = createStudent(
                    db, schoolId, "L-1003", null, "Avery", "Brooks",
                    LocalDate.of(2016, 7, 19), "04", "active");
            enrollStudent(db, studentBySis, schoolId, schoolYearId, LocalDate.of(2026, 8, 25));
            enrollStudent(db, studentByUic, schoolId, schoolYearId, LocalDate.of(2026, 8, 25));
            enrollStudent(db, studentByName, schoolId, schoolYearId, LocalDate.of(2026, 8, 25));

            // Standard Lifetouch PSPA index.txt:
            // Vol \t Folder \t FileName \t Grade \t LastName \t FirstName \t StudentID \t Homeroom
            String indexTxt = String.join("\n",
                    "VOL1\tImages\t00001.jpg\t04\tKim\tNoah\tL-1001\tHR-4A",
                    "VOL1\tImages\t00002.png\t05\tDiaz\tSofia\t8800001002\tHR-5B",
                    "VOL1\tImages\t00003.jpg\t4\tBrooks\tAvery\t\tHR-4A",
                    "VOL1\tImages\t00004.jpg\t04\tGhost\tUnknown\tNO-SUCH-ID\tHR-4A");

            Map<String, byte[]> zipEntries = new LinkedHashMap<>();
            zipEntries.put("index.txt", indexTxt.getBytes(StandardCharsets.UTF_8));
            zipEntries.put("Images/00001.jpg", VALID_JPEG);
            zipEntries.put("Images/00002.png", VALID_PNG);
            zipEntries.put("Images/00003.jpg", VALID_JPEG);
            zipEntries.put("Images/00004.jpg", VALID_JPEG);
            byte[] pspaZip = buildZip(zipEntries);

            // 1. Dry-run matches 3, leaves 1 unmatched, imports 0 into dbo.student_photos.
            PspaImportResult dryRun = pspaService.importPspaZip(ds, registrarId, "fall-pspa.zip", pspaZip, true);
            assertThat(dryRun.batchId()).isPositive();
            assertThat(dryRun.totalRows()).isEqualTo(4);
            assertThat(dryRun.matchedRows()).isEqualTo(3);
            assertThat(dryRun.importedRows()).isZero();
            assertThat(dryRun.unmatchedRows()).isEqualTo(1);
            assertThat(photoService.loadCurrentPhoto(ds, studentBySis)).isEmpty();
            assertThat(photoService.loadCurrentPhoto(ds, studentByUic)).isEmpty();
            assertThat(photoService.loadCurrentPhoto(ds, studentByName)).isEmpty();

            // 2. Live commit imports all 3 matched students into dbo.student_photos with source_kind = 'pspa_import'.
            PspaImportResult committed = pspaService.importPspaZip(ds, registrarId, "fall-pspa.zip", pspaZip, false);
            assertThat(committed.totalRows()).isEqualTo(4);
            assertThat(committed.matchedRows()).isEqualTo(3);
            assertThat(committed.importedRows()).isEqualTo(3);
            assertThat(committed.unmatchedRows()).isEqualTo(1);

            assertThat(photoService.loadCurrentPhoto(ds, studentBySis)).isPresent();
            assertThat(photoService.loadCurrentPhoto(ds, studentByUic)).isPresent();
            assertThat(photoService.loadCurrentPhoto(ds, studentByName)).isPresent();

            String sourceKind = db.sql(
                    "SELECT source_kind FROM dbo.student_photos WHERE student_id = ? AND is_current = 1")
                    .param(studentBySis).query(String.class).single();
            assertThat(sourceKind).isEqualTo("pspa_import");

            List<PspaImportBatchRow> batches = pspaService.listRecentBatches(ds, registrarId);
            assertThat(batches).hasSize(2);
            assertThat(batches.get(0).status()).isEqualTo("committed");
            assertThat(batches.get(0).committedAt()).isNotNull();
            assertThat(batches.get(1).status()).isEqualTo("dry_run");
            assertThat(batches.get(1).committedAt()).isNull();

            // 3. Direct filename ZIP (no index.txt) matches <sis_id>.png cleanly.
            byte[] directZip = buildZip(Map.of("L-1001.png", VALID_PNG));
            PspaImportResult directResult = pspaService.importPspaZip(ds, registrarId, "direct.zip", directZip, false);
            assertThat(directResult.importedRows()).isEqualTo(1);
            assertThat(photoService.loadCurrentPhoto(ds, studentBySis).orElseThrow().contentType())
                    .isEqualTo("image/png");

            // 4. Zip-slip traversal entry is rejected before extraction.
            byte[] evilZip = buildZip(Map.of("../escape.jpg", VALID_JPEG));
            assertThatThrownBy(() -> pspaService.importPspaZip(ds, registrarId, "evil.zip", evilZip, true))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("traversal");
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void residencyChangeWorkflowSupportsSubmitSiblingPropagationTransportFlagAndDeny() {
        String dbName = SharedSqlServer.createDatabase("reg_residency_svc_test");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "reg-res", "Registrar Residency Test District");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts").query(Long.class).single();
            long schoolId = createSchool(db, districtId, "Lakeview Elementary");
            long schoolYearId = createCurrentSchoolYear(db, "2026-27");

            long registrarId = createUser(db, "reg@res.test", "Casey Registrar");
            long schoolAdminId = createUser(db, "principal@res.test", "Dana Principal");
            long teacherId = createUser(db, "teacher@res.test", "Riley Teacher");
            long parentUserId = createUser(db, "parent@res.test", "Elena Parent");
            long unrelatedUserId = createUser(db, "stranger@res.test", "Unrelated Person");

            assignRole(db, registrarId, "registrar", schoolId);
            assignRole(db, schoolAdminId, "school_admin", schoolId);
            assignRole(db, teacherId, "teacher", schoolId);

            assertThat(residencyService.canReview(ds, registrarId)).isTrue();
            assertThat(residencyService.canReview(ds, schoolAdminId)).isTrue();
            assertThat(residencyService.canReview(ds, teacherId)).isFalse();
            assertThat(residencyService.canReview(ds, parentUserId)).isFalse();

            long student1Id = createStudent(
                    db, schoolId, "R-5001", null, "Owen", "Park",
                    LocalDate.of(2016, 3, 21), "04", "active");
            long siblingId = createStudent(
                    db, schoolId, "R-5002", null, "Chloe", "Park",
                    LocalDate.of(2018, 9, 14), "02", "active");
            enrollStudent(db, student1Id, schoolId, schoolYearId, LocalDate.of(2026, 8, 25));
            enrollStudent(db, siblingId, schoolId, schoolYearId, LocalDate.of(2026, 8, 25));

            long guardianId = createGuardianWithUser(db, parentUserId, "Elena", "Park", "parent@res.test");
            linkGuardian(db, student1Id, guardianId, "Mother");
            linkGuardian(db, siblingId, guardianId, "Mother");

            long householdId = createHousehold(db, "100 Old Cedar Ln", "Ypsilanti", "MI", "48197");
            addStudentToHousehold(db, householdId, student1Id);
            addStudentToHousehold(db, householdId, siblingId);
            addGuardianToHousehold(db, householdId, guardianId);

            // Seed transport profiles for both siblings to verify routing review flagging on approval.
            db.sql("""
                    INSERT INTO dbo.student_transport_profiles (student_id, school_year_id, eligibility_status, notes)
                    VALUES (?, ?, N'eligible', N'AM Bus 14'),
                           (?, ?, N'eligible', N'AM Bus 14')
                    """).params(student1Id, schoolYearId, siblingId, schoolYearId).update();

            SubmitResidencyRequestCommand moveCmd = new SubmitResidencyRequestCommand(
                    "742 Evergreen Terrace", "Apt 2B", "Ann Arbor", "mi", "48104",
                    LocalDate.of(2026, 11, 1), "Lease signed");

            // Unrelated user cannot submit.
            assertThatThrownBy(() -> residencyService.submitRequest(ds, unrelatedUserId, student1Id, moveCmd))
                    .isInstanceOf(RegistrarDataOpsAccessDeniedException.class);

            // Linked parent submits request -> snapshots old address and counts 1 household sibling.
            ResidencyChangeRequestRow submitted = residencyService.submitRequest(
                    ds, parentUserId, student1Id, moveCmd);
            assertThat(submitted.id()).isPositive();
            assertThat(submitted.status()).isEqualTo("pending");
            assertThat(submitted.currentAddress()).isNotNull();
            assertThat(submitted.currentAddress().streetLine1()).isEqualTo("100 Old Cedar Ln");
            assertThat(submitted.proposedAddress().streetLine1()).isEqualTo("742 Evergreen Terrace");
            assertThat(submitted.proposedAddress().stateCode()).isEqualTo("MI");
            assertThat(submitted.householdSiblingCount()).isEqualTo(1);

            assertThat(residencyService.listForStudent(ds, student1Id)).hasSize(1);

            // Registrar sees pending request in queue.
            ResidencyQueueDashboard queueBefore = residencyService.loadQueue(ds, registrarId, "pending", schoolId);
            assertThat(queueBefore.canReview()).isTrue();
            assertThat(queueBefore.pendingCount()).isEqualTo(1);
            assertThat(queueBefore.approvedCount()).isZero();
            assertThat(queueBefore.deniedCount()).isZero();
            assertThat(queueBefore.requests()).hasSize(1);

            // Approve with sibling propagation + transportation routing flag.
            int affected = residencyService.approveRequest(
                    ds, registrarId, submitted.id(), true, true, "Verified utility bill");
            assertThat(affected).isEqualTo(2);

            // Household address updated & verified for both siblings.
            Map<String, Object> updatedHousehold = db.sql(
                    "SELECT street_line_1, street_line_2, city, state_code, postal_code, residency_verified_on FROM dbo.households WHERE id = ?")
                    .param(householdId).query().singleRow();
            assertThat(updatedHousehold.get("street_line_1")).isEqualTo("742 Evergreen Terrace");
            assertThat(updatedHousehold.get("street_line_2")).isEqualTo("Apt 2B");
            assertThat(updatedHousehold.get("city")).isEqualTo("Ann Arbor");
            assertThat(updatedHousehold.get("state_code")).isEqualTo("MI");
            assertThat(updatedHousehold.get("postal_code")).isEqualTo("48104");
            assertThat(updatedHousehold.get("residency_verified_on")).isNotNull();

            // Both siblings' transport profiles flagged for routing review.
            Integer flaggedTransportCount = db.sql("""
                    SELECT COUNT(*)
                    FROM dbo.student_transport_profiles
                    WHERE student_id IN (?, ?)
                      AND eligibility_status = N'pending_review'
                      AND notes LIKE N'%routing review requested%'
                    """).params(student1Id, siblingId).query(Integer.class).single();
            assertThat(flaggedTransportCount).isEqualTo(2);

            // Submit a second request and deny it; household remains unchanged.
            ResidencyChangeRequestRow secondReq = residencyService.submitRequest(
                    ds, parentUserId, student1Id,
                    new SubmitResidencyRequestCommand("999 Missing Proof Rd", null, "Saline", "MI", "48176", null, null));
            residencyService.denyRequest(ds, schoolAdminId, secondReq.id(), "Missing residency documentation");

            ResidencyQueueDashboard queueAfter = residencyService.loadQueue(ds, registrarId, "all", schoolId);
            assertThat(queueAfter.pendingCount()).isZero();
            assertThat(queueAfter.approvedCount()).isEqualTo(1);
            assertThat(queueAfter.deniedCount()).isEqualTo(1);
            assertThat(queueAfter.requests()).hasSize(2);

            String stillVerifiedStreet = db.sql("SELECT street_line_1 FROM dbo.households WHERE id = ?")
                    .param(householdId).query(String.class).single();
            assertThat(stillVerifiedStreet).isEqualTo("742 Evergreen Terrace");
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void exhaustiveSchemaIntrospectionMergeRepointsEveryMutableFkAndEnqueuesDualUicCollision() {
        String dbName = SharedSqlServer.createDatabase("reg_merge_exhaustive_test");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "reg-exh", "Exhaustive Merge Test District");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts").query(Long.class).single();
            long schoolId = createSchool(db, districtId, "Cedar Creek High");
            long schoolYearId = createCurrentSchoolYear(db, "2026-27");
            long registrarId = createUser(db, "reg@exhaustive.test", "Jordan Registrar");
            assignRole(db, registrarId, "registrar", null);

            // Distinct non-blank UICs on survivor vs duplicate -> must auto-enqueue cepi_uic_resolution_queue!
            long survivorId = createStudent(
                    db, schoolId, "EXH-1001", "5550001111", "Sora", "Tanaka",
                    LocalDate.of(2011, 5, 14), "09", "active");
            long duplicateId = createStudent(
                    db, schoolId, "EXH-1002", "5550002222", "Sora", "Tanaka",
                    LocalDate.of(2011, 5, 14), "09", "active");
            enrollStudent(db, survivorId, schoolId, schoolYearId, LocalDate.of(2026, 8, 25));
            enrollStudent(db, duplicateId, schoolId, schoolYearId, LocalDate.of(2026, 8, 26));

            // 1. FERPA waiver on duplicate student (P0-06 / P0-17)
            long guardianId = createGuardian(db, "Kenji", "Tanaka", "kenji@family.test", "555-0155");
            linkGuardian(db, survivorId, guardianId, "Father");
            linkGuardian(db, duplicateId, guardianId, "Father");
            db.sql("""
                    INSERT INTO dbo.student_ferpa_waivers
                        (student_id, guardian_id, waiver_type, effective_on, recorded_by_user_id)
                    VALUES (?, ?, N'student_consent', '2026-09-01', ?)
                    """).params(duplicateId, guardianId, registrarId).update();

            // 2. Directory info opt-outs (union semantics: survivor has yearbook=0, duplicate has yearbook=1 + military=1)
            db.sql("""
                    INSERT INTO dbo.student_directory_opt_outs (student_id, use_key, opted_out, recorded_by_user_id)
                    VALUES (?, N'yearbook', 0, ?),
                           (?, N'yearbook', 1, ?),
                           (?, N'military_recruiters', 1, ?)
                    """).params(survivorId, registrarId, duplicateId, registrarId, duplicateId, registrarId).update();

            // 3. Longitudinal assessment on duplicate
            db.sql("""
                    INSERT INTO dbo.student_assessments
                        (student_id, school_id, school_year_id, assessment_family, subject_area,
                         administration_window, administered_on, grade_tested, scale_score, proficiency_level)
                    VALUES (?, ?, ?, N'm_step', N'ela', N'spring', '2026-05-12', N'08', 1842.00, N'proficient')
                    """).params(duplicateId, schoolId, schoolYearId).update();

            // 4. Health immunization dose on duplicate
            db.sql("""
                    INSERT INTO dbo.health_immunization_doses
                        (student_id, cvx_code, vaccine_group, administered_on, dose_number)
                    VALUES (?, N'115', N'DTAP_TDAP', '2024-08-20', 1)
                    """).param(duplicateId).update();

            // 5. Support plan on duplicate
            db.sql("""
                    INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status)
                    VALUES (?, ?, N'iep', N'active')
                    """).params(duplicateId, schoolId).update();

            // 6. Discipline incident + participant + action on duplicate
            KeyHolder incidentKey = new GeneratedKeyHolder();
            db.sql("""
                    INSERT INTO dbo.discipline_incidents
                        (school_id, school_year_id, incident_number, occurred_on, location_code,
                         behavior_code, severity, summary, reported_by_user_id)
                    VALUES (?, ?, N'INC-EXH-001', '2026-09-18', N'hallway',
                            N'disruption', N'minor', N'Hallway disruption', ?)
                    """).params(schoolId, schoolYearId, registrarId).update(incidentKey);
            long incidentId = incidentKey.getKey().longValue();
            db.sql("""
                    INSERT INTO dbo.discipline_participants (incident_id, student_id, role)
                    VALUES (?, ?, N'offender')
                    """).params(incidentId, duplicateId).update();
            db.sql("""
                    INSERT INTO dbo.discipline_actions
                        (incident_id, student_id, action_type, removal_days, decided_by_user_id)
                    VALUES (?, ?, N'restorative_conference', 0.00, ?)
                    """).params(incidentId, duplicateId, registrarId).update();

            // 7. Cafeteria account, dietary note, and colliding cafeteria_student_eligibility
            db.sql("""
                    INSERT INTO dbo.cafeteria_accounts (account_type, student_id, school_id, balance_cents)
                    VALUES (N'student', ?, ?, 1500)
                    """).params(duplicateId, schoolId).update();
            db.sql("""
                    INSERT INTO dbo.cafeteria_dietary_notes (student_id, note_type, cashier_banner_text)
                    VALUES (?, N'medical_diet_order', N'Peanut allergy')
                    """).param(duplicateId).update();
            db.sql("""
                    INSERT INTO dbo.cafeteria_student_eligibility
                        (student_id, school_year_id, eligibility_status, basis_code, effective_from, active)
                    VALUES (?, ?, N'free', N'direct_cert_snap', '2026-08-25', 1),
                           (?, ?, N'reduced', N'app_income', '2026-08-26', 1)
                    """).params(survivorId, schoolYearId, duplicateId, schoolYearId).update();

            // 8. Records transfer request on duplicate
            db.sql("""
                    INSERT INTO dbo.records_transfer_requests
                        (student_id, school_id, direction, partner_district_name, requested_date, due_date, status, created_by_user_id)
                    VALUES (?, ?, N'inbound', N'Prior Valley Schools', '2026-08-27', '2026-09-10', N'requested', ?)
                    """).params(duplicateId, schoolId, registrarId).update();

            // 9. Colliding unique-keyed profiles: EL profile & transport profile
            db.sql("""
                    INSERT INTO dbo.student_el_profiles (student_id, school_id, home_language_code, primary_language_code)
                    VALUES (?, ?, N'jpn', N'eng'),
                           (?, ?, N'jpn', N'jpn')
                    """).params(survivorId, schoolId, duplicateId, schoolId).update();
            db.sql("""
                    INSERT INTO dbo.student_transport_profiles (student_id, school_year_id, eligibility_status)
                    VALUES (?, ?, N'eligible'),
                           (?, ?, N'pending_review')
                    """).params(survivorId, schoolYearId, duplicateId, schoolYearId).update();

            // 10. V067 tables: missing-child flag + alert on duplicate, and pending/verified identity verifications
            KeyHolder mcFlagKey = new GeneratedKeyHolder();
            db.sql("""
                    INSERT INTO dbo.student_missing_child_flags
                        (student_id, law_enforcement_agency, agency_phone, case_reference, flagged_on, status, recorded_by_user_id)
                    VALUES (?, N'Michigan State Police', N'517-555-0199', N'MSP-MERGE-1', '2026-09-10', N'active', ?)
                    """).params(duplicateId, registrarId).update(mcFlagKey);
            long mcFlagId = mcFlagKey.getKey().longValue();
            db.sql("""
                    INSERT INTO dbo.missing_child_request_alerts
                        (flag_id, student_id, requester_name, notes)
                    VALUES (?, ?, N'External Requester', N'Alert prior to merge')
                    """).params(mcFlagId, duplicateId).update();

            db.sql("""
                    INSERT INTO dbo.student_identity_verifications
                        (student_id, enrollment_date, proof_kind, verified_on, thirty_day_due_on)
                    VALUES (?, '2026-08-25', N'pending', NULL, '2026-09-24'),
                           (?, '2026-08-26', N'birth_certificate', '2026-09-02', '2026-09-25')
                    """).params(survivorId, duplicateId).update();

            // Preview warns about dual-UIC collision and surfaces non-core compliance tables.
            StudentMergePreview preview = mergeService.previewMerge(ds, registrarId, survivorId, duplicateId);
            assertThat(preview.canExecute()).isTrue();
            assertThat(preview.warnings()).anyMatch(w -> w.contains("CEPI UIC resolution queue"));
            assertThat(preview.childCountsToMove().get("student_ferpa_waivers")).isEqualTo(1);
            assertThat(preview.childCountsToMove().get("student_assessments")).isEqualTo(1);
            assertThat(preview.childCountsToMove().get("health_immunization_doses")).isEqualTo(1);
            assertThat(preview.childCountsToMove().get("records_transfer_requests")).isEqualTo(1);

            // Execute exhaustive merge.
            StudentMergeResult result = mergeService.executeMerge(
                    ds, registrarId, survivorId, duplicateId, "Exhaustive compliance merge test");
            assertThat(result.mergeLogId()).isPositive();

            // Schema-introspection assertion across ALL 67 migrations: ZERO orphaned rows on duplicateId
            // in EVERY mutable FK referencing dbo.students(id)!
            record FkColumn(String tableName, String columnName) {}
            List<FkColumn> allStudentFks = db.sql("""
                    SELECT t.name AS table_name, c.name AS column_name
                    FROM sys.foreign_keys AS fk
                    JOIN sys.foreign_key_columns AS fkc ON fkc.constraint_object_id = fk.object_id
                    JOIN sys.tables AS t ON t.object_id = fk.parent_object_id
                    JOIN sys.schemas AS s ON s.schema_id = t.schema_id
                    JOIN sys.columns AS c ON c.object_id = fkc.parent_object_id AND c.column_id = fkc.parent_column_id
                    JOIN sys.tables AS rt ON rt.object_id = fk.referenced_object_id
                    JOIN sys.schemas AS rs ON rs.schema_id = rt.schema_id
                    JOIN sys.columns AS rc ON rc.object_id = fkc.referenced_object_id AND rc.column_id = fkc.referenced_column_id
                    WHERE s.name = N'dbo'
                      AND rs.name = N'dbo'
                      AND rt.name = N'students'
                      AND rc.name = N'id'
                    ORDER BY t.name, c.name
                    """)
                    .query((rs, n) -> new FkColumn(rs.getString("table_name"), rs.getString("column_name")))
                    .list();

            List<FkColumn> mutableFks = allStudentFks.stream()
                    .filter(fk -> !StudentMergeService.IMMUTABLE_OR_LEDGER_STUDENT_TABLES.contains(
                            fk.tableName().toLowerCase(java.util.Locale.ROOT)))
                    .toList();
            assertThat(mutableFks.size()).isGreaterThanOrEqualTo(50);

            for (FkColumn fk : mutableFks) {
                Integer remaining = db.sql(
                        "SELECT COUNT(*) FROM dbo.[" + fk.tableName() + "] WHERE [" + fk.columnName() + "] = ?")
                        .param(duplicateId)
                        .query(Integer.class)
                        .single();
                assertThat(remaining)
                        .as("Zero orphaned rows expected on duplicate student in dbo.%s.%s",
                                fk.tableName(), fk.columnName())
                        .isZero();
            }

            // Verify critical compliance records landed on survivorId cleanly.
            assertThat(countByStudent(db, "student_ferpa_waivers", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "student_assessments", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "health_immunization_doses", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "support_plans", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "discipline_participants", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "discipline_actions", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "cafeteria_accounts", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "cafeteria_dietary_notes", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "records_transfer_requests", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "student_missing_child_flags", survivorId)).isEqualTo(1);
            assertThat(countByStudent(db, "missing_child_request_alerts", survivorId)).isEqualTo(1);

            // Directory opt-outs preserved union (yearbook upgraded to opted_out=1 AND military_recruiters moved).
            Boolean yearbookOptedOut = db.sql("""
                    SELECT opted_out
                    FROM dbo.student_directory_opt_outs
                    WHERE student_id = ? AND use_key = N'yearbook'
                    """).param(survivorId).query(Boolean.class).single();
            assertThat(yearbookOptedOut).isTrue();
            assertThat(countByStudent(db, "student_directory_opt_outs", survivorId)).isEqualTo(2);

            // Identity verification promoted retired's verified birth_certificate over survivor's pending row.
            String verifiedProof = db.sql(
                    "SELECT proof_kind FROM dbo.student_identity_verifications WHERE student_id = ?")
                    .param(survivorId).query(String.class).single();
            assertThat(verifiedProof).isEqualTo("birth_certificate");

            // Dual-UIC sync & auto-enqueue into dbo.cepi_uic_resolution_queue.
            Map<String, Object> survivorIds = db.sql(
                    "SELECT uic, state_student_id FROM dbo.students WHERE id = ?")
                    .param(survivorId).query().singleRow();
            assertThat(survivorIds.get("uic")).isEqualTo("5550001111");
            assertThat(survivorIds.get("state_student_id")).isEqualTo("5550001111");

            Map<String, Object> queueRow = db.sql("""
                    SELECT student_id, status, request_batch_key, notes
                    FROM dbo.cepi_uic_resolution_queue
                    WHERE student_id = ?
                    """).param(survivorId).query().singleRow();
            assertThat(((Number) queueRow.get("student_id")).longValue()).isEqualTo(survivorId);
            assertThat(queueRow.get("status")).isEqualTo("pending_request");
            assertThat((String) queueRow.get("notes"))
                    .contains("5550001111")
                    .contains("5550002222");
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    private static int countByStudent(JdbcClient db, String tableName, long studentId) {
        Integer cnt = db.sql("SELECT COUNT(*) FROM dbo.[" + tableName + "] WHERE student_id = ?")
                .param(studentId)
                .query(Integer.class)
                .single();
        return cnt == null ? 0 : cnt;
    }

    // ---- Test Seeding & ZIP Helpers ----------------------------------------------------------------------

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

    private static long createSchool(JdbcClient db, long districtId, String name) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("INSERT INTO dbo.schools (district_id, name) VALUES (?, ?)")
                .params(districtId, name)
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
            String uic,
            String firstName,
            String lastName,
            LocalDate birthDate,
            String gradeLevel,
            String status) {
        db.sql("""
                        INSERT INTO dbo.students
                            (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status)
                        VALUES (?, ?, NULLIF(?, N''), NULLIF(?, N''), ?, ?, ?, ?, ?)
                        """)
                .params(schoolId, sisId, uic == null ? "" : uic, uic == null ? "" : uic,
                        firstName, lastName, birthDate == null ? null : Date.valueOf(birthDate), gradeLevel, status)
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

    private static long createGuardian(
            JdbcClient db, String firstName, String lastName, String email, String mobile) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("""
                        INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile)
                        VALUES (?, ?, NULLIF(?, N''), NULLIF(?, N''))
                        """)
                .params(firstName, lastName, email == null ? "" : email, mobile == null ? "" : mobile)
                .update(keyHolder);
        return keyHolder.getKey().longValue();
    }

    private static long createGuardianWithUser(
            JdbcClient db, long userId, String firstName, String lastName, String email) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("""
                        INSERT INTO dbo.guardians (user_id, first_name, last_name, email)
                        VALUES (?, ?, ?, NULLIF(?, N''))
                        """)
                .params(userId, firstName, lastName, email == null ? "" : email)
                .update(keyHolder);
        return keyHolder.getKey().longValue();
    }

    private static void linkGuardian(JdbcClient db, long studentId, long guardianId, String relationship) {
        db.sql("""
                        INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, lives_with)
                        VALUES (?, ?, ?, 1)
                        """)
                .params(studentId, guardianId, relationship)
                .update();
    }

    private static long createHousehold(
            JdbcClient db, String street1, String city, String stateCode, String postalCode) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        db.sql("""
                        INSERT INTO dbo.households (street_line_1, city, state_code, postal_code)
                        VALUES (?, ?, ?, ?)
                        """)
                .params(street1, city, stateCode, postalCode)
                .update(keyHolder);
        return keyHolder.getKey().longValue();
    }

    private static void addStudentToHousehold(JdbcClient db, long householdId, long studentId) {
        db.sql("INSERT INTO dbo.household_members (household_id, student_id, guardian_id) VALUES (?, ?, NULL)")
                .params(householdId, studentId)
                .update();
    }

    private static void addGuardianToHousehold(JdbcClient db, long householdId, long guardianId) {
        db.sql("INSERT INTO dbo.household_members (household_id, student_id, guardian_id) VALUES (?, NULL, ?)")
                .params(householdId, guardianId)
                .update();
    }

    private static byte[] buildZip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }
}
