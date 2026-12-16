package org.hydrogen.domain.printing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Set;
import javax.imageio.ImageIO;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.AveryMailingLabelsDocument;
import org.hydrogen.documents.MailMergeLettersDocument;
import org.hydrogen.documents.PhotoIdBadgeSheetDocument;
import org.hydrogen.documents.PrintStudioRenderer;
import org.hydrogen.domain.printing.PrintStudioModels.LetterTemplateRow;
import org.hydrogen.domain.printing.PrintStudioModels.OptionItem;
import org.hydrogen.domain.printing.PrintStudioModels.PrintStudioSnapshot;
import org.hydrogen.domain.printing.PrintStudioModels.SaveLetterTemplateCommand;
import org.hydrogen.domain.printing.PrintStudioModels.StudioFilter;
import org.hydrogen.domain.printing.PrintStudioModels.StudioStudentPreview;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.search.StudentPhotoService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration tests for {@link PrintStudioService} and {@link PrintStudioRenderer}:
 * <ul>
 *   <li>CR80 Photo ID Badges PDF (both 8-up Letter cut sheets and 1-up CR80 thermal cards, with real
 *       embedded PNG portrait, WebP and missing-photo initials fallback, and real Code 39 barcodes);</li>
 *   <li>Avery 5160 and Avery 5163 mailing &amp; student folder label PDFs with guardian/household
 *       address resolution and no-contact exclusion;</li>
 *   <li>Batch #10 envelope mail-merge letter PDFs with full token substitution, XHTML escaping,
 *       and audited template CRUD via {@code dbo.print_letter_templates};</li>
 *   <li>Strict RBAC denial, building-scoped {@link StudentScopeService} isolation, and zero Tier-3
 *       confidential leakage.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PrintStudioServiceTest {

    private static final LocalDate FIXED_DATE = LocalDate.of(2026, 10, 15);
    private static final String CLINICAL_SENTINEL = "TIER3_SEALED_CLINICAL_SECRET_8821";

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static StudentPhotoService photoService;
    private static PrintStudioRenderer renderer;
    private static PrintStudioService service;

    private static long districtId;
    private static long schoolAId;
    private static long schoolBId;
    private static long schoolYearId;
    private static long homeroomSectionId;

    private static long districtAdminId;
    private static long schoolARegistrarId;
    private static long teacherUserId;

    private static long studentPngId;
    private static long studentNoPhotoId;
    private static long studentWebpId;
    private static long studentSchoolBId;

    @BeforeAll
    static void setUp() throws Exception {
        dbName = SharedSqlServer.createDatabase("print_studio");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        config.setUsername(SharedSqlServer.username());
        config.setPassword(SharedSqlServer.password());
        config.setMaximumPoolSize(8);
        ds = new HikariDataSource(config);

        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "print-studio",
                "Cedar Lakes Public Schools",
                Set.of("print-studio.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                null,
                null,
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE), ds);

        jdbc = JdbcClient.create(ds);
        photoService = new StudentPhotoService();
        renderer = new PrintStudioRenderer();
        Clock fixedClock = Clock.fixed(FIXED_DATE.atTime(LocalTime.NOON).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        service = new PrintStudioService(new StudentScopeService(), photoService, renderer, fixedClock);

        districtId = insert("INSERT INTO dbo.districts (slug, name, state_district_code) "
                + "VALUES (N'cedar-lakes', N'Cedar Lakes Public Schools', N'81020')");
        schoolAId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Northview High', N'05501')");
        schoolBId = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) "
                + "VALUES (" + districtId + ", N'Lakewood Middle', N'05502')");

        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)");

        districtAdminId = createUserWithRole("admin@ps.test", "Taylor Admin", "district_admin", null);
        schoolARegistrarId = createUserWithRole("registrar@ps.test", "Morgan Registrar", "registrar", schoolAId);
        teacherUserId = createUserWithRole("teacher@ps.test", "Devon Teacher", "teacher", schoolAId);
        long homeroomTeacherId = createUser("rivera@ps.test", "Ms. Rivera");

        // Homeroom section at School A
        long bellScheduleId = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active) "
                + "VALUES (" + schoolAId + ", " + schoolYearId + ", N'Regular Bell', N'regular', 1, 1)");
        long hrPeriodId = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, is_attendance_period, sort_order) "
                + "VALUES (" + bellScheduleId + ", 0, N'HR', N'Homeroom', '08:00:00', '08:25:00', 25, 1, 1, 10)");
        long hrCourseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + districtId + ", " + schoolAId + ", N'HR100', N'Advisory')");
        homeroomSectionId = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, bell_period_id, room, active, is_homeroom) "
                + "VALUES (" + schoolYearId + ", " + schoolAId + ", " + hrCourseId + ", N'01', " + hrPeriodId + ", N'204', 1, 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(homeroomSectionId, homeroomTeacherId).update();

        // Students
        studentPngId = createStudent(schoolAId, "S-1001", "Zoe", "Alvarez", "10");
        studentNoPhotoId = createStudent(schoolAId, "S-1002", "Liam", "Bennett", "09");
        studentWebpId = createStudent(schoolAId, "S-1003", "Maya", "Chen", "11");
        studentSchoolBId = createStudent(schoolBId, "S-2001", "Ethan", "Evans", "07");

        // Assign Zoe to homeroom 204
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentPngId, homeroomSectionId).update();

        // Upload genuine PNG portrait for Zoe and WebP portrait for Maya (Liam has no photo)
        photoService.uploadPhoto(ds, districtAdminId, studentPngId, "image/png", createValidPngBytes(), "upload");
        photoService.uploadPhoto(ds, districtAdminId, studentWebpId, "image/webp", createMinimalWebpBytes(), "upload");

        // Households & Guardians for School A students
        long householdZoeId = insert("""
                INSERT INTO dbo.households (street_line_1, street_line_2, city, state_code, postal_code)
                VALUES (N'412 Oak Street', N'Apt 3B', N'Ann Arbor', N'MI', N'48104')
                """);
        insert("INSERT INTO dbo.household_members (household_id, student_id) VALUES (" + householdZoeId + ", " + studentPngId + ")");

        // No-contact guardian has priority 1, active guardian has priority 2 -> active guardian MUST win!
        long noContactGuardianId = insert("INSERT INTO dbo.guardians (first_name, last_name) VALUES (N'Blocked', N'Contact')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians
                    (student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority, flags_json)
                VALUES (?, ?, N'Father', 1, 1, 1, N'["no_contact"]')
                """).params(studentPngId, noContactGuardianId).update();

        long zoeGuardianId = insert("INSERT INTO dbo.guardians (first_name, last_name) VALUES (N'Elena', N'Alvarez')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians
                    (student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority, flags_json)
                VALUES (?, ?, N'Mother', 1, 1, 2, N'[]')
                """).params(studentPngId, zoeGuardianId).update();

        // Liam inherits household via his active guardian
        long liamGuardianId = insert("INSERT INTO dbo.guardians (first_name, last_name) VALUES (N'Marcus', N'Bennett')");
        long householdLiamId = insert("""
                INSERT INTO dbo.households (street_line_1, city, state_code, postal_code)
                VALUES (N'905 Maple Ave', N'Chelsea', N'MI', N'48118')
                """);
        insert("INSERT INTO dbo.household_members (household_id, guardian_id) VALUES (" + householdLiamId + ", " + liamGuardianId + ")");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians
                    (student_id, guardian_id, relationship, educational_rights, lives_with, emergency_priority)
                VALUES (?, ?, N'Father', 1, 1, 1)
                """).params(studentNoPhotoId, liamGuardianId).update();

        // Seed Tier-3 confidential records on Zoe to guarantee zero leakage across all Print Studio outputs
        long planId = insert("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status) VALUES ("
                + studentPngId + ", " + schoolAId + ", N'iep', N'active')");
        insert("INSERT INTO dbo.plan_clinical_notes (support_plan_id, student_id, note_type, title, body_ciphertext, kek_version) VALUES ("
                + planId + ", " + studentPngId + ", N'clinical', N'Sealed', N'" + CLINICAL_SENTINEL + "', N'v1')");
        insert("INSERT INTO dbo.health_alerts (student_id, school_id, alert_category, severity, chip_label, compact_chip_label, action_summary, active) VALUES ("
                + studentPngId + ", " + schoolAId + ", N'severe_allergy', N'high', N'" + CLINICAL_SENTINEL + "', N'Allergy', N'Carry EpiPen', 1)");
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
    void rbacDenialAndSchoolScopeIsolationAreStrictlyEnforced() {
        assertThat(service.canUseStudio(ds, districtAdminId)).isTrue();
        assertThat(service.canUseStudio(ds, schoolARegistrarId)).isTrue();
        assertThat(service.canUseStudio(ds, teacherUserId)).isFalse();

        // Unauthorized teacher gets an empty snapshot with canUseStudio = false
        PrintStudioSnapshot deniedSnap = service.loadStudioSnapshot(ds, teacherUserId, null);
        assertThat(deniedSnap.canUseStudio()).isFalse();
        assertThat(deniedSnap.matchedStudents()).isEmpty();
        assertThat(deniedSnap.letterTemplates()).isEmpty();
        assertThat(deniedSnap.totalMatched()).isZero();

        // Unauthorized teacher is blocked from every mutation and PDF render
        SaveLetterTemplateCommand cmd = new SaveLetterTemplateCommand(
                null, "unauth-key", "Unauthorized", "general", "Subject", "Body", true);
        assertThatThrownBy(() -> service.saveLetterTemplate(ds, teacherUserId, cmd))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.deleteLetterTemplate(ds, teacherUserId, 1L))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.renderBadgesPdf(ds, teacherUserId, null, null, null, "SHEET_8UP", true))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.renderLabelsPdf(ds, teacherUserId, null, "AVERY_5160", "HOUSEHOLD_MAILING"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.renderMailMergePdf(ds, teacherUserId, null, null, null, 0L, "Subj", "Body", "Sig", "Title"))
                .isInstanceOf(SecurityException.class);

        // School A registrar sees ONLY School A students and NEVER School B students
        PrintStudioSnapshot registrarSnap = service.loadStudioSnapshot(ds, schoolARegistrarId, null);
        assertThat(registrarSnap.canUseStudio()).isTrue();
        assertThat(registrarSnap.schools())
                .extracting(OptionItem::value)
                .containsExactly(Long.toString(schoolAId));
        assertThat(registrarSnap.totalMatched()).isEqualTo(3);
        assertThat(registrarSnap.matchedWithPhotos()).isEqualTo(2);
        assertThat(registrarSnap.matchedWithAddresses()).isEqualTo(2);
        assertThat(registrarSnap.letterTemplates()).hasSizeGreaterThanOrEqualTo(3);
        assertThat(registrarSnap.matchedStudents())
                .extracting(StudioStudentPreview::studentId)
                .containsExactly(studentPngId, studentNoPhotoId, studentWebpId)
                .doesNotContain(studentSchoolBId);

        StudioStudentPreview zoePreview = registrarSnap.matchedStudents().get(0);
        assertThat(zoePreview.fullName()).isEqualTo("Zoe Alvarez");
        assertThat(zoePreview.homeroom()).isEqualTo("Rm 204 \u00B7 Ms. Rivera");
        assertThat(zoePreview.hasPhoto()).isTrue();
        assertThat(zoePreview.mailingAddressSummary()).isEqualTo("412 Oak Street, Apt 3B, Ann Arbor, MI 48104");
    }

    @Test
    @Order(2)
    void cr80BadgesRender8UpAndSingleThermalPdfsWithPngPortraitInitialsFallbackAndCode39Barcode() {
        StudioFilter schoolAFilter = new StudioFilter(schoolAId, null, null, null);

        // Verify XHTML structure for 8-up badges with Code 39 barcodes
        PhotoIdBadgeSheetDocument doc8Up = service.buildBadgesDocument(
                ds, schoolARegistrarId, schoolAFilter, "Cedar Lakes Public Schools", "2026-27", "SHEET_8UP", true);
        assertThat(doc8Up.layout()).isEqualTo(PhotoIdBadgeSheetDocument.BadgeLayout.SHEET_8UP);
        assertThat(doc8Up.cards()).hasSize(3);

        // Zoe (index 0) has embeddable PNG; Liam (1) has no photo; Maya (2) has WebP -> falls back to initials
        String xhtml8Up = renderer.renderBadgesXhtml(doc8Up);
        assertThat(xhtml8Up)
                .contains("hydrogen-photo://card-0")
                .doesNotContain("hydrogen-photo://card-1")
                .doesNotContain("hydrogen-photo://card-2")
                .contains(">LB<")
                .contains(">MC<")
                .contains("Zoe Alvarez")
                .contains("Northview High")
                .contains("Rm 204 \u00B7 Ms. Rivera")
                .contains("*S-1001*")
                .contains("class=\"bc-strip\"")
                .contains("class=\"bc-b\"")
                .doesNotContain("Ethan Evans")
                .doesNotContain(CLINICAL_SENTINEL);

        // Render actual 8-up PDF bytes
        byte[] pdf8Up = service.renderBadgesPdf(
                ds, schoolARegistrarId, schoolAFilter, "Cedar Lakes Public Schools", "2026-27", "SHEET_8UP", true);
        assertThat(pdf8Up).hasSizeGreaterThan(2000);
        assertThat(new String(pdf8Up, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(new String(pdf8Up, StandardCharsets.ISO_8859_1)).doesNotContain(CLINICAL_SENTINEL);

        // Render actual Single CR80 thermal PVC card PDF bytes
        PhotoIdBadgeSheetDocument docSingle = service.buildBadgesDocument(
                ds, schoolARegistrarId, schoolAFilter, "Cedar Lakes Public Schools", "2026-27", "SINGLE_CR80", true);
        assertThat(docSingle.layout()).isEqualTo(PhotoIdBadgeSheetDocument.BadgeLayout.SINGLE_CR80);
        assertThat(renderer.renderBadgesXhtml(docSingle)).contains("@page { size: 3.375in 2.125in; margin: 0; }");

        byte[] pdfSingle = service.renderBadgesPdf(
                ds, schoolARegistrarId, schoolAFilter, "Cedar Lakes Public Schools", "2026-27", "SINGLE_CR80", true);
        assertThat(pdfSingle).hasSizeGreaterThan(2000);
        assertThat(new String(pdfSingle, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }

    @Test
    @Order(3)
    void avery5160And5163LabelsRenderHouseholdMailingAndStudentFolderPdfs() {
        StudioFilter schoolAFilter = new StudioFilter(schoolAId, null, null, null);

        // Avery 5160 Household Mailing Labels
        AveryMailingLabelsDocument mailingDoc = service.buildLabelsDocument(
                ds, schoolARegistrarId, schoolAFilter, "AVERY_5160", "HOUSEHOLD_MAILING");
        assertThat(mailingDoc.format()).isEqualTo(AveryMailingLabelsDocument.LabelFormat.AVERY_5160);
        assertThat(mailingDoc.mode()).isEqualTo(AveryMailingLabelsDocument.LabelMode.HOUSEHOLD_MAILING);
        assertThat(mailingDoc.entries()).hasSize(3);

        String mailingXhtml = renderer.renderLabelsXhtml(mailingDoc);
        assertThat(mailingXhtml)
                .contains("Elena Alvarez")
                .contains("412 Oak Street")
                .contains("Apt 3B")
                .contains("Ann Arbor, MI 48104")
                .contains("Marcus Bennett")
                .contains("905 Maple Ave")
                .contains("Chelsea, MI 48118")
                .contains("Parent/Guardian of Maya Chen")
                .doesNotContain("Blocked Contact")
                .doesNotContain("Ethan Evans")
                .doesNotContain(CLINICAL_SENTINEL);

        byte[] pdf5160 = service.renderLabelsPdf(
                ds, schoolARegistrarId, schoolAFilter, "AVERY_5160", "HOUSEHOLD_MAILING");
        assertThat(pdf5160).hasSizeGreaterThan(1500);
        assertThat(new String(pdf5160, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // Avery 5163 Student Folder Labels
        AveryMailingLabelsDocument folderDoc = service.buildLabelsDocument(
                ds, schoolARegistrarId, schoolAFilter, "AVERY_5163", "STUDENT_FOLDER");
        assertThat(folderDoc.format()).isEqualTo(AveryMailingLabelsDocument.LabelFormat.AVERY_5163);
        assertThat(folderDoc.mode()).isEqualTo(AveryMailingLabelsDocument.LabelMode.STUDENT_FOLDER);

        String folderXhtml = renderer.renderLabelsXhtml(folderDoc);
        assertThat(folderXhtml)
                .contains("Alvarez, Zoe")
                .contains("ID: S-1001")
                .contains("Grade 10")
                .contains("Northview High")
                .contains("Rm 204 \u00B7 Ms. Rivera")
                .doesNotContain(CLINICAL_SENTINEL);

        byte[] pdf5163 = service.renderLabelsPdf(
                ds, schoolARegistrarId, schoolAFilter, "AVERY_5163", "STUDENT_FOLDER");
        assertThat(pdf5163).hasSizeGreaterThan(1500);
        assertThat(new String(pdf5163, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }

    @Test
    @Order(4)
    void mailMergeSubstitutesAllTokensEscapesHtmlAndSupportsAuditedTemplateCrud() {
        // 1. Custom template CRUD via ActorContextConnection
        LetterTemplateRow created = service.saveLetterTemplate(ds, schoolARegistrarId, new SaveLetterTemplateCommand(
                null,
                "spring-conference-invite",
                "Spring Conference Invitation",
                "academic",
                "Conference Invite for {{student_name}} ({{first_name}} {{last_name}}) & Family",
                "Dear {{guardian_name}},\n\n"
                        + "{{student_name}} (ID {{local_id}}, Grade {{grade_level}}, {{homeroom}}) at {{school_name}} "
                        + "in {{district_name}} is scheduled on {{date}}.\n\n"
                        + "Literal tags test: <script>alert('xss')</script> & <img src=\"http://127.0.0.1:1/ssrf.png\"/>",
                true));
        assertThat(created.id()).isPositive();
        assertThat(created.templateKey()).isEqualTo("spring-conference-invite");
        assertThat(created.category()).isEqualTo("academic");
        assertThat(created.active()).isTrue();

        // Duplicate slug rejected
        assertThatThrownBy(() -> service.saveLetterTemplate(ds, schoolARegistrarId, new SaveLetterTemplateCommand(
                null, "spring-conference-invite", "Dup", "general", "Subj", "Body", true)))
                .isInstanceOf(IllegalArgumentException.class);

        // Update existing template
        LetterTemplateRow updated = service.saveLetterTemplate(ds, schoolARegistrarId, new SaveLetterTemplateCommand(
                created.id(),
                "spring-conference-invite",
                "Spring Conference Notice (Updated)",
                "academic",
                created.subjectLine(),
                created.bodyTemplate(),
                true));
        assertThat(updated.id()).isEqualTo(created.id());
        assertThat(updated.name()).isEqualTo("Spring Conference Notice (Updated)");

        // Confirm ActorContextConnection recorded sis_actor_user_id in dbo.record_changes
        Long auditCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = N'print_letter_templates'
                  AND record_id = ?
                  AND actor_user_id = ?
                """)
                .params(created.id(), schoolARegistrarId)
                .query(Long.class)
                .single();
        assertThat(auditCount).isGreaterThan(0L);

        // 2. Render Mail-Merge PDF using saved template filtered to Zoe's homeroom
        StudioFilter homeroomFilter = new StudioFilter(schoolAId, null, Long.toString(homeroomSectionId), null);
        MailMergeLettersDocument letterDoc = service.buildMailMergeDocument(
                ds,
                schoolARegistrarId,
                homeroomFilter,
                "Cedar Lakes Public Schools",
                "100 Main St\nAnn Arbor, MI 48104",
                created.id(),
                null,
                null,
                "Morgan Registrar",
                "Building Registrar");
        assertThat(letterDoc.pages()).hasSize(1);

        String letterXhtml = renderer.renderLettersXhtml(letterDoc);
        assertThat(letterXhtml)
                .contains("Elena Alvarez")
                .contains("412 Oak Street, Apt 3B")
                .contains("Ann Arbor, MI 48104")
                .contains("Conference Invite for Zoe Alvarez (Zoe Alvarez) &amp; Family")
                .contains("Dear Elena Alvarez,")
                .contains("Zoe Alvarez (ID S-1001, Grade 10, Rm 204 \u00B7 Ms. Rivera) at Northview High in Cedar Lakes Public Schools is scheduled on October 15, 2026.")
                .contains("&lt;script&gt;alert(&#39;xss&#39;)&lt;/script&gt;")
                .contains("&lt;img src=&quot;http://127.0.0.1:1/ssrf.png&quot;/&gt;")
                .doesNotContain("<script>")
                .doesNotContain("http://127.0.0.1:1/ssrf.png\" />")
                .doesNotContain("{{")
                .doesNotContain(CLINICAL_SENTINEL);

        byte[] letterPdf = service.renderMailMergePdf(
                ds,
                schoolARegistrarId,
                homeroomFilter,
                "Cedar Lakes Public Schools",
                "100 Main St\nAnn Arbor, MI 48104",
                created.id(),
                null,
                null,
                "Morgan Registrar",
                "Building Registrar");
        assertThat(letterPdf).hasSizeGreaterThan(2000);
        assertThat(new String(letterPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(new String(letterPdf, StandardCharsets.ISO_8859_1)).doesNotContain(CLINICAL_SENTINEL);

        // 3. Soft-delete template and confirm it disappears from active snapshot
        service.deleteLetterTemplate(ds, schoolARegistrarId, created.id());
        PrintStudioSnapshot afterDelete = service.loadStudioSnapshot(ds, schoolARegistrarId, null);
        assertThat(afterDelete.letterTemplates())
                .extracting(LetterTemplateRow::id)
                .doesNotContain(created.id());
    }

    // ---- Test Helpers -----------------------------------------------------------------------------------

    private static byte[] createValidPngBytes() throws IOException {
        BufferedImage img = new BufferedImage(12, 16, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(30, 58, 138));
        g.fillRect(0, 0, 12, 16);
        g.setColor(Color.WHITE);
        g.fillRect(3, 3, 6, 6);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] createMinimalWebpBytes() {
        // Valid 1x1 lossless WebP header/payload recognized by StudentPhotoService magic-byte check
        return new byte[] {
                'R', 'I', 'F', 'F', 0x1A, 0x00, 0x00, 0x00,
                'W', 'E', 'B', 'P', 'V', 'P', '8', 'L',
                0x0D, 0x00, 0x00, 0x00, 0x2F, 0x00, 0x00, 0x00,
                0x10, 0x07, 0x10, 0x11, 0x11, (byte) 0x88, (byte) 0x88, (byte) 0xFE, 0x07, 0x00
        };
    }

    private static long createUser(String email, String displayName) {
        return insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
    }

    private static long createUserWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long userId = createUser(email, displayName);
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey)
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, new SqlParameterValue(Types.BIGINT, schoolId))
                .update();
        return userId;
    }

    private static long createStudent(long schoolId, String sisId, String first, String last, String grade) {
        long studentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + first + "', N'" + last + "', N'" + grade + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, grade_level, start_date, is_primary, status)
                VALUES (?, ?, ?, ?, '2026-08-25', 1, N'active')
                """).params(studentId, schoolId, schoolYearId, grade).update();
        return studentId;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")
                .query(Long.class)
                .single();
    }
}
