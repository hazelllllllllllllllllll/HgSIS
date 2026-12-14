package org.hydrogen.domain.standards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.grading.gradebook.GradebookAccessService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.reportcards.ReportCardAccessService;
import org.hydrogen.domain.reportcards.ReportCardModels.PublishRequest;
import org.hydrogen.domain.reportcards.ReportCardModels.PublishResult;
import org.hydrogen.domain.reportcards.ReportCardPublishingService;
import org.hydrogen.domain.standards.PortalStandardsAndReportCardService.PortalAccessDeniedException;
import org.hydrogen.domain.standards.PortalStandardsAndReportCardService.PortalSnapshotResult;
import org.hydrogen.domain.standards.StandardsModels.EvidenceRequest;
import org.hydrogen.domain.standards.StandardsModels.EvidenceScoreEntry;
import org.hydrogen.domain.standards.StandardsModels.MarkEntry;
import org.hydrogen.domain.standards.StandardsPhase2Models.BengaliPrintBatchView;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintJobSummary;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintPacketDownload;
import org.hydrogen.domain.standards.StandardsPhase2Models.BulkPrintRequest;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalDomainMasteryBar;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalDomainProgressSection;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalReportCardsWorkspace;
import org.hydrogen.domain.standards.StandardsPhase2Models.PortalStandardsProgressView;
import org.hydrogen.state.mi.standards.MichiganK5StandardsPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration proof for Phase 2 of K-5 Standards Gradebook &amp; K-12 Report Cards:
 * language-grouped bulk PDF/ZIP print packets with 24-hour TTL and Bengali/Arabic browser print queues,
 * double-gated Portal Released Report Cards (FERPA Age-18 + {@code portal_release_at <= now}) with
 * {@code dbo.report_card_view_receipts} read receipts, and the Family Standards Mastery Progress Summary.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StandardsPhase2ServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-14T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static StandardsCatalogService catalog;
    private static StandardsGradebookService gradebook;
    private static ReportCardPublishingService publishing;
    private static ReportCardBulkPrintService bulkPrint;
    private static PortalAccessService portalAccess;
    private static PortalStandardsAndReportCardService portalStandards;

    private static long schoolA;
    private static long yearId;
    private static long t1;
    private static long t2;
    private static long homeSec;
    private static long hsSec;
    private static long admin;
    private static long teacherHome;

    private static long studentEn;
    private static long studentEs;
    private static long studentAr;
    private static long studentBn;
    private static long adultStudent;

    private static long guardianEsUser;
    private static long guardianEsId;
    private static long guardianAdultUser;
    private static long guardianAdultId;
    private static long adultStudentUser;

    private static long publishedRunId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sbg_p2_svc");
        TenantDescriptor tenant = new TenantDescriptor(
                "sbg-p2", "Phase 2 Standards District", Set.of("sbg-p2.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);

        StandardsAccessService stdAccess = new StandardsAccessService(new GradebookAccessService());
        ReportCardAccessService rcAccess = new ReportCardAccessService();
        catalog = new StandardsCatalogService(stdAccess, new MichiganK5StandardsPack());
        gradebook = new StandardsGradebookService(stdAccess);
        publishing = new ReportCardPublishingService(rcAccess, FIXED_CLOCK);
        bulkPrint = new ReportCardBulkPrintService(rcAccess, publishing, FIXED_CLOCK);
        portalAccess = new PortalAccessService(FIXED_CLOCK, PortalAccessService.DISTRICT_ZONE, new WhatIfCalculator());
        portalStandards = new PortalStandardsAndReportCardService(portalAccess, publishing, FIXED_CLOCK);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sbg-p2', N'Phase 2 District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04210')", "schools");
        yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");
        t1 = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status) VALUES ("
                + yearId + ", " + schoolA + ", N'T1', N'Trimester 1', '2026-08-25', '2026-11-20', N'open')", "grading_periods");
        t2 = insert("INSERT INTO dbo.grading_periods (school_year_id, school_id, code, name, starts_on, ends_on, status) VALUES ("
                + yearId + ", " + schoolA + ", N'T2', N'Trimester 2', '2026-11-23', '2027-03-12', N'open')", "grading_periods");

        admin = userWithRole("admin@p2.test", "school_admin", schoolA);
        teacherHome = userWithRole("teacher@p2.test", "teacher", schoolA);

        long homeCourse = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'GR2-HOME', N'Grade 2 Homeroom', 0.00)", "courses");
        long hsCourse = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'ENG12', N'English 12', 1.00)", "courses");
        homeSec = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, is_homeroom) VALUES ("
                + yearId + ", " + schoolA + ", " + homeCourse + ", N'01', 1)", "sections");
        hsSec = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number) VALUES ("
                + yearId + ", " + schoolA + ", " + hsCourse + ", N'01')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(homeSec, teacherHome).update();

        studentEn = student("P2-EN", "Maya", "Adams", "2", "2018-04-10");
        studentEs = student("P2-ES", "Mateo", "Cruz", "2", "2018-06-15");
        studentAr = student("P2-AR", "Layla", "Hassan", "2", "2018-02-20");
        studentBn = student("P2-BN", "Aarav", "Rahman", "2", "2018-09-05");
        adultStudent = student("P2-18", "Jordan", "Ellis", "12", "2008-01-10");

        for (long sid : List.of(studentEn, studentEs, studentAr, studentBn)) {
            schedule(sid, homeSec);
        }
        schedule(adultStudent, hsSec);

        // Guardians with distinct preferred languages + portal accounts.
        guardianEsUser = plainUser("parent.es@p2.test", "Rosa Cruz");
        guardianEsId = guardianWithUser(studentEs, guardianEsUser, "Rosa", "Cruz", "Spanish");
        guardian(studentAr, "Layla", "Hassan", "Arabic");
        guardian(studentBn, "Ananya", "Rahman", "Bengali");

        guardianAdultUser = plainUser("parent.adult@p2.test", "Dana Ellis");
        guardianAdultId = guardianWithUser(adultStudent, guardianAdultUser, "Dana", "Ellis", "English");

        // Adult student's own portal account linked via custom_fields_json.portalUserId.
        adultStudentUser = plainUser("jordan.ellis@p2.test", "Jordan Ellis");
        jdbc.sql("UPDATE dbo.students SET custom_fields_json = ? WHERE id = ?")
                .params("{\"portalUserId\":" + adultStudentUser + "}", adultStudent)
                .update();

        catalog.importPack(ds, admin, yearId, null);
        long ela2 = domainId("MDE-2", "ELA");
        long math2 = domainId("MDE-2", "MATH");
        catalog.mapCourse(ds, admin, homeCourse, ela2, null);
        catalog.mapCourse(ds, admin, homeCourse, math2, null);

        List<Long> elaStds = jdbc.sql("SELECT id FROM dbo.reporting_standards WHERE domain_id = ? ORDER BY sort_order")
                .param(ela2).query(Long.class).list();
        long elaStd1 = elaStds.get(0);
        long elaStd2 = elaStds.get(1);
        long mathStd1 = jdbc.sql("SELECT TOP 1 id FROM dbo.reporting_standards WHERE domain_id = ? ORDER BY sort_order")
                .param(math2).query(Long.class).single();

        // Enter & post T1 marks for all 4 K-5 students, plus T2 draft mark on studentEs that must NOT leak to Portal.
        gradebook.saveMarks(ds, teacherHome, homeSec, t1, List.of(
                new MarkEntry(studentEn, elaStd1, "4", false),
                new MarkEntry(studentEs, elaStd1, "4", false),
                new MarkEntry(studentEs, elaStd2, "3", true),
                new MarkEntry(studentEs, mathStd1, "2", false),
                new MarkEntry(studentAr, elaStd1, "3", false),
                new MarkEntry(studentBn, elaStd1, "3", false)));
        gradebook.saveComment(ds, teacherHome, homeSec, t1, studentEs, ela2, List.of(), "Mateo reads with strong expression.");
        gradebook.postMarks(ds, teacherHome, homeSec, t1);

        // Draft T2 mark for studentEs (must remain hidden from Portal standards progress).
        gradebook.saveMarks(ds, teacherHome, homeSec, t2, List.of(
                new MarkEntry(studentEs, elaStd1, "1", false)));

        // One published formative check + one unpublished check for studentEs.
        gradebook.addEvidence(ds, teacherHome, new EvidenceRequest(
                homeSec, t1, "Reading fluency check", LocalDate.of(2026, 10, 10), "Great pacing",
                true, List.of(elaStd1), List.of(new EvidenceScoreEntry(studentEs, elaStd1, "4"))));
        gradebook.addEvidence(ds, teacherHome, new EvidenceRequest(
                homeSec, t1, "Internal teacher observation", LocalDate.of(2026, 10, 12), "Private draft note",
                false, List.of(elaStd1), List.of(new EvidenceScoreEntry(studentEs, elaStd1, "2"))));

        // Posted Grade 12 secondary term mark for adultStudent.
        jdbc.sql("INSERT INTO dbo.term_marks (student_id, section_id, grading_period_id, school_year_id, school_id, "
                + "percentage, letter_grade, credits_attempted, credits_earned, status) "
                + "VALUES (?, ?, ?, ?, ?, 94.000, N'A', 1.00, 1.00, N'posted')")
                .params(adultStudent, hsSec, t1, yearId, schoolA).update();

        // Publish run initially HELD (portal_release_at = NULL).
        PublishResult pub = publishing.publish(ds, admin, new PublishRequest(schoolA, t1, "report_card", "T1 Official", null));
        assertThat(pub.published()).isEqualTo(5);
        publishedRunId = pub.runId();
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
    void bulkPrintGroupsByLanguageGeneratesDuplexPdfAndZipAndEnforces24HourTtl() throws Exception {
        // Teacher without report_cards.bulk_print is denied.
        assertThatThrownBy(() -> bulkPrint.generatePackets(ds, teacherHome, BulkPrintRequest.defaults(schoolA, publishedRunId)))
                .isInstanceOf(SecurityException.class);

        BulkPrintJobSummary summary = bulkPrint.generatePackets(
                ds, admin, BulkPrintRequest.defaults(schoolA, publishedRunId));
        assertThat(summary.bulkPrintStatus()).isEqualTo("ready");
        assertThat(summary.totalStudents()).isEqualTo(5);
        assertThat(summary.englishCount()).isEqualTo(2);
        assertThat(summary.spanishCount()).isEqualTo(1);
        assertThat(summary.arabicCount()).isEqualTo(1);
        assertThat(summary.bengaliCount()).isEqualTo(1);
        assertThat(summary.hasBengaliQueue()).isTrue();
        assertThat(summary.packets()).hasSize(3); // en, es, ar fallback

        // Native PDFs for en & es plus fallback PDF for ar start with %PDF-.
        BulkPrintPacketDownload enPdf = bulkPrint.loadPacketByRunAndLanguage(ds, admin, publishedRunId, "en");
        assertThat(enPdf.bytes()).startsWith("%PDF-".getBytes(StandardCharsets.US_ASCII));
        assertThat(enPdf.contentType()).isEqualTo("application/pdf");

        BulkPrintPacketDownload esPdf = bulkPrint.loadPacketByRunAndLanguage(ds, admin, publishedRunId, "es");
        assertThat(esPdf.bytes()).startsWith("%PDF-".getBytes(StandardCharsets.US_ASCII));

        // Bengali refuses PDF packet and uses UTF-8 browser-print batch queue.
        assertThatThrownBy(() -> bulkPrint.loadPacketByRunAndLanguage(ds, admin, publishedRunId, "bn"))
                .isInstanceOf(UnsupportedOperationException.class);

        BengaliPrintBatchView bnBatch = bulkPrint.loadBrowserPrintBatch(ds, admin, publishedRunId, "bn", true);
        assertThat(bnBatch.languageCode()).isEqualTo("bn");
        assertThat(bnBatch.rtl()).isFalse();
        assertThat(bnBatch.duplexPad()).isTrue();
        assertThat(bnBatch.cards()).hasSize(1);
        assertThat(bnBatch.cards().getFirst().printView().t("title")).isEqualTo("\u09b0\u09bf\u09aa\u09cb\u09b0\u09cd\u099f \u0995\u09be\u09b0\u09cd\u09a1");

        BengaliPrintBatchView arBatch = bulkPrint.loadBrowserPrintBatch(ds, admin, publishedRunId, "ar", true);
        assertThat(arBatch.languageCode()).isEqualTo("ar");
        assertThat(arBatch.rtl()).isTrue();
        assertThat(arBatch.cards()).hasSize(1);
        assertThat(arBatch.cards().getFirst().printView().t("title")).isEqualTo("\u0628\u0637\u0627\u0642\u0629 \u0627\u0644\u062a\u0642\u0631\u064a\u0631");

        // Per-student ZIP packet contains valid PDFs.
        BulkPrintJobSummary zipSummary = bulkPrint.generatePackets(
                ds, admin, new BulkPrintRequest(
                        schoolA, publishedRunId, "grade", "en", "all",
                        StandardsPhase2Models.FORMAT_ZIP_PER_STUDENT, true, true, false));
        BulkPrintPacketDownload zipDl = bulkPrint.loadPacketById(ds, admin, zipSummary.packets().getFirst().packetId());
        assertThat(zipDl.contentType()).isEqualTo("application/zip");
        List<String> zipEntries = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipDl.bytes()))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                zipEntries.add(entry.getName());
                byte[] header = zis.readNBytes(5);
                assertThat(header).isEqualTo("%PDF-".getBytes(StandardCharsets.US_ASCII));
            }
        }
        assertThat(zipEntries).hasSize(2);

        // Expire packets past 24 hours and verify fail-closed rejection + purge.
        LocalDateTime expiredAt = LocalDateTime.ofInstant(FIXED_NOW.minusSeconds(60), ZoneOffset.UTC);
        jdbc.sql("UPDATE dbo.report_card_print_packets SET expires_at = ? WHERE run_id = ?")
                .params(expiredAt, publishedRunId).update();
        assertThatThrownBy(() -> bulkPrint.loadPacketByRunAndLanguage(ds, admin, publishedRunId, "en"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("expired");
        assertThat(bulkPrint.purgeExpiredPackets(ds, admin)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(2)
    void portalReportCardsEnforceDoubleGateAndRecordGuardianReadReceipts() {
        long esSnapId = snapshotId(studentEs);
        long adultSnapId = snapshotId(adultStudent);

        // Held run (portal_release_at = NULL) is invisible in Portal and rejected on direct access.
        PortalReportCardsWorkspace heldWs = portalStandards.loadReleasedReportCards(ds, guardianEsUser, studentEs);
        assertThat(heldWs.releasedCards()).isEmpty();
        assertThatThrownBy(() -> portalStandards.loadReleasedSnapshotForPortal(ds, guardianEsUser, studentEs, esSnapId))
                .isInstanceOf(IllegalArgumentException.class);

        // Future-scheduled portal_release_at is ALSO invisible.
        LocalDateTime futureRelease = LocalDateTime.ofInstant(FIXED_NOW.plusSeconds(86400), ZoneOffset.UTC);
        publishing.setPortalRelease(ds, admin, publishedRunId, futureRelease);
        assertThat(portalStandards.loadReleasedReportCards(ds, guardianEsUser, studentEs).releasedCards()).isEmpty();
        assertThatThrownBy(() -> portalStandards.loadReleasedSnapshotForPortal(ds, guardianEsUser, studentEs, esSnapId))
                .isInstanceOf(IllegalArgumentException.class);

        // Release into the past -> visible to minor student's guardian.
        LocalDateTime pastRelease = LocalDateTime.ofInstant(FIXED_NOW.minusSeconds(300), ZoneOffset.UTC);
        publishing.setPortalRelease(ds, admin, publishedRunId, pastRelease);

        PortalReportCardsWorkspace releasedWs = portalStandards.loadReleasedReportCards(ds, guardianEsUser, studentEs);
        assertThat(releasedWs.viewerPreferredLanguage()).isEqualTo("es");
        assertThat(releasedWs.releasedCards()).hasSize(1);
        assertThat(releasedWs.releasedCards().getFirst().isK5()).isTrue();
        assertThat(releasedWs.releasedCards().getFirst().termUnweightedGpa()).isNull();

        // Downloading / opening records guardian read receipt in dbo.report_card_view_receipts.
        PortalSnapshotResult loaded = portalStandards.loadReleasedSnapshotForPortal(ds, guardianEsUser, studentEs, esSnapId);
        byte[] esPdf = portalStandards.renderPortalPdf(loaded, null);
        assertThat(esPdf).startsWith("%PDF-".getBytes(StandardCharsets.US_ASCII));
        assertThat(jdbc.sql("SELECT view_count FROM dbo.report_card_view_receipts WHERE snapshot_id = ? AND guardian_id = ?")
                .params(esSnapId, guardianEsId).query(Integer.class).single()).isEqualTo(1);

        // Second open increments view_count.
        portalStandards.loadReleasedSnapshotForPortal(ds, guardianEsUser, studentEs, esSnapId);
        assertThat(jdbc.sql("SELECT view_count FROM dbo.report_card_view_receipts WHERE snapshot_id = ? AND guardian_id = ?")
                .params(esSnapId, guardianEsId).query(Integer.class).single()).isEqualTo(2);

        // FERPA Age-18: unwaived guardian of adult student is BLOCKED, while adult student is ALLOWED.
        assertThatThrownBy(() -> portalStandards.loadReleasedReportCards(ds, guardianAdultUser, adultStudent))
                .isInstanceOf(PortalAccessDeniedException.class)
                .satisfies(ex -> assertThat(((PortalAccessDeniedException) ex).decision().status())
                        .isEqualTo(AccessStatus.AGE_18_CONSENT_REQUIRED));
        assertThatThrownBy(() -> portalStandards.loadReleasedSnapshotForPortal(ds, guardianAdultUser, adultStudent, adultSnapId))
                .isInstanceOf(PortalAccessDeniedException.class);

        PortalReportCardsWorkspace adultSelfWs = portalStandards.loadReleasedReportCards(ds, adultStudentUser, adultStudent);
        assertThat(adultSelfWs.releasedCards()).hasSize(1);
        PortalSnapshotResult adultSnap = portalStandards.loadReleasedSnapshotForPortal(ds, adultStudentUser, adultStudent, adultSnapId);
        assertThat(portalStandards.renderPortalPdf(adultSnap, "en")).startsWith("%PDF-".getBytes(StandardCharsets.US_ASCII));

        // After adult student grants consent waiver, guardian gains access.
        portalAccess.grantAdultFerpaConsent(ds, adultStudentUser, adultStudent, guardianAdultId, "student_consent", null, "Approved");
        assertThat(portalStandards.loadReleasedReportCards(ds, guardianAdultUser, adultStudent).releasedCards()).hasSize(1);
    }

    @Test
    @Order(3)
    void familyStandardsMasterySummaryExcludesDraftsAndUnpublishedEvidenceAndHonorsKillSwitch() {
        PortalStandardsProgressView view = portalStandards.loadStandardsProgress(ds, guardianEsUser, studentEs, "es");
        assertThat(view.moduleEnabled()).isTrue();
        assertThat(view.k5Student()).isTrue();
        assertThat(view.languageCode()).isEqualTo("es");
        assertThat(view.hasAccommodated()).isTrue();
        assertThat(view.accommodatedKey()).contains("adaptaciones");
        assertThat(view.domains()).hasSize(2);

        PortalDomainProgressSection elaSection = view.domains().stream()
                .filter(d -> "ELA".equals(d.bar().domainCode()))
                .findFirst().orElseThrow();
        PortalDomainMasteryBar elaBar = elaSection.bar();
        // T1 posted marks: 4 and 3 (T2 draft mark of 1 MUST NOT appear).
        assertThat(elaBar.exceedsCount()).isEqualTo(1);
        assertThat(elaBar.meetsCount()).isEqualTo(1);
        assertThat(elaBar.concernCount()).isZero();
        assertThat(elaBar.exceedsWidth() + elaBar.meetsWidth() + elaBar.progressingWidth()
                + elaBar.concernWidth() + elaBar.notAssessedWidth()).isEqualTo(200);
        assertThat(elaSection.domainComment()).contains("Mateo reads with strong expression.");

        // Only published_to_portal = 1 evidence is exposed.
        assertThat(view.publishedEvidence()).hasSize(1);
        assertThat(view.publishedEvidence().getFirst().title()).isEqualTo("Reading fluency check");

        // Kill-switch: standards_grading = 0 returns moduleEnabled = false with zero domains.
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'standards_grading'").update();
        try {
            PortalStandardsProgressView off = portalStandards.loadStandardsProgress(ds, guardianEsUser, studentEs, "en");
            assertThat(off.moduleEnabled()).isFalse();
            assertThat(off.domains()).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'standards_grading'").update();
        }
    }

    // ---- Helpers -----------------------------------------------------------------------------------------

    private static long snapshotId(long studentId) {
        return jdbc.sql("SELECT TOP 1 id FROM dbo.report_card_snapshots WHERE student_id = ? AND superseded_by_snapshot_id IS NULL ORDER BY id DESC")
                .param(studentId).query(Long.class).single();
    }

    private static long domainId(String frameworkCode, String domainCode) {
        return jdbc.sql("SELECT d.id FROM dbo.standards_domains d JOIN dbo.standards_frameworks f ON f.id = d.framework_id "
                + "WHERE f.code = ? AND d.code = ?").params(frameworkCode, domainCode).query(Long.class).single();
    }

    private static long plainUser(String email, String displayName) {
        return insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')", "users");
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = plainUser(email, email);
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long student(String sisId, String first, String last, String grade, String birthDate) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolA + ", N'" + sisId + "', N'99701" + sisId.replace("-", "") + "', N'99701" + sisId.replace("-", "")
                + "', N'" + first + "', N'" + last + "', '" + birthDate + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                        + "VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1)")
                .params(id, schoolA, yearId, grade).update();
        return id;
    }

    private static void schedule(long studentId, long sectionId) {
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentId, sectionId).update();
    }

    private static long guardianWithUser(long studentId, long userId, String first, String last, String lang) {
        long g = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, preferred_language) VALUES ("
                + userId + ", N'" + first + "', N'" + last + "', N'" + lang + "')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, educational_rights, emergency_priority) VALUES (?, ?, 1, 1)")
                .params(studentId, g).update();
        return g;
    }

    private static void guardian(long studentId, String first, String last, String lang) {
        long g = insert("INSERT INTO dbo.guardians (first_name, last_name, preferred_language) VALUES (N'"
                + first + "', N'" + last + "', N'" + lang + "')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, educational_rights, emergency_priority) VALUES (?, ?, 1, 1)")
                .params(studentId, g).update();
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
