package org.hydrogen.domain.grading.gradebook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.grading.gradebook.GradebookPowerToolsModels.GradebookPowerToolsAccessDeniedException;
import org.hydrogen.domain.portals.PortalAccessService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server integration tests for {@link AssignmentAttachmentService}:
 * strict MIME + magic-byte allowlist (PDF, PNG, JPEG, TXT, DOCX), > 2 MiB &amp; dangerous format rejections,
 * teacher vs authorized student portal download gating ({@code visible_to_portal = 1} &amp; {@code published = 1}),
 * and deletion.
 */
class AssignmentAttachmentServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-10-05T14:00:00Z"), ZoneOffset.UTC);

    private static String dbName;
    private static DriverManagerDataSource ds;
    private static JdbcClient jdbc;

    private static AssignmentAttachmentService service;

    private static long schoolA;
    private static long schoolYear;
    private static long teacherA;
    private static long otherTeacher;
    private static long studentPortalUser;
    private static long unlinkedUser;
    private static long sectionA;
    private static long publishedAsgn;
    private static long unpublishedAsgn;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("gb_attachments");
        TenantDescriptor tenant = new TenantDescriptor(
                "gb-att", "Attachments District", Set.of("gb-att.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        jdbc = JdbcClient.create(ds);

        GradebookAccessService gbAccess = new GradebookAccessService(FIXED_CLOCK, ZoneOffset.UTC);
        PortalAccessService portalAccess = new PortalAccessService(
                FIXED_CLOCK, ZoneOffset.UTC, new org.hydrogen.domain.portals.WhatIfCalculator());
        service = new AssignmentAttachmentService(gbAccess, portalAccess);

        long distId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'gb-att', N'Attachments District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + distId + ", N'Alder High')");
        schoolYear = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long termS1 = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYear + ", N'S1', '2026-09-01', '2027-01-20', N'S1', 1)");
        long periodQ1 = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", N'Q1', N'Quarter 1', '2026-09-01', '2026-11-06')");
        long course = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) "
                + "VALUES (" + distId + ", " + schoolA + ", N'HIST1', N'US History', 1.00)");
        sectionA = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, active) "
                + "VALUES (" + schoolYear + ", " + termS1 + ", " + schoolA + ", " + course + ", N'01', 1)");

        teacherA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'ta@att.test', N'Ms. Teacher')");
        otherTeacher = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'tb@att.test', N'Other Teacher')");
        studentPortalUser = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'maya@students.att.test', N'Maya Student')");
        unlinkedUser = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'stranger@att.test', N'Stranger')");

        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'teacher'")
                .params(teacherA, schoolA).update();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'teacher'")
                .params(otherTeacher, schoolA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, starts_on, active) VALUES (?, ?, N'primary', '2026-08-25', 1)")
                .params(sectionA, teacherA).update();

        long studentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status, custom_fields_json) VALUES ("
                + schoolA + ", N'ATT-1', N'Maya', N'Quillfeather', N'10', N'active', N'{\"portalUserId\":" + studentPortalUser + "}')");
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentId, sectionA).update();

        publishedAsgn = insert("INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible, published) VALUES ("
                + sectionA + ", " + periodQ1 + ", N'Published Essay', 50.00, 1)");
        unpublishedAsgn = insert("INSERT INTO dbo.assignments (section_id, grading_period_id, title, points_possible, published) VALUES ("
                + sectionA + ", " + periodQ1 + ", N'Draft Quiz', 20.00, 0)");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void rejectsDangerousExtensionsOversizedAndMagicByteSpoofing() {
        byte[] svg = "<svg xmlns='http://www.w3.org/2000/svg'></svg>".getBytes(StandardCharsets.UTF_8);
        assertThat(service.uploadAttachment(ds, teacherA, sectionA, publishedAsgn, "bad.svg", "image/svg+xml", svg, true).ok())
                .isFalse();

        byte[] html = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
        assertThat(service.uploadAttachment(ds, teacherA, sectionA, publishedAsgn, "bad.html", "text/html", html, true).ok())
                .isFalse();

        // Spoofed PDF: .pdf extension + application/pdf MIME, but NOT %PDF- bytes
        byte[] spoofedPdf = "NOT A REAL PDF FILE".getBytes(StandardCharsets.UTF_8);
        assertThat(service.uploadAttachment(ds, teacherA, sectionA, publishedAsgn, "fake.pdf", "application/pdf", spoofedPdf, true).ok())
                .isFalse();

        // Oversized (> 2 MiB)
        byte[] oversized = new byte[AssignmentAttachmentService.MAX_BYTES + 1];
        oversized[0] = 0x25;
        oversized[1] = 0x50;
        oversized[2] = 0x44;
        oversized[3] = 0x46;
        oversized[4] = 0x2D;
        assertThat(service.uploadAttachment(ds, teacherA, sectionA, publishedAsgn, "big.pdf", "application/pdf", oversized, true).ok())
                .isFalse();
    }

    @Test
    void acceptsValidPdfAndDocxAndEnforcesPortalVisibilityAndAuthorization() throws Exception {
        byte[] pdfBytes = "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
        var uploadedPdf = service.uploadAttachment(
                ds, teacherA, sectionA, publishedAsgn, "../rubric.pdf", "application/pdf", pdfBytes, true);
        assertThat(uploadedPdf.ok()).isTrue();
        assertThat(uploadedPdf.value().fileName()).isEqualTo("rubric.pdf");
        assertThat(uploadedPdf.value().fileKind()).isEqualTo("pdf");
        long pubAttId = uploadedPdf.value().id();

        // Teacher can download
        var teacherDl = service.loadForDownload(ds, teacherA, pubAttId);
        assertThat(teacherDl).isPresent();
        assertThat(teacherDl.get().contentBytes()).isEqualTo(pdfBytes);

        // Authorized student in section can download published + portal-visible attachment
        var studentDl = service.loadForDownload(ds, studentPortalUser, pubAttId);
        assertThat(studentDl).isPresent();
        assertThat(studentDl.get().contentBytes()).isEqualTo(pdfBytes);

        // Unrelated teacher and unlinked user denied
        assertThatThrownBy(() -> service.loadForDownload(ds, otherTeacher, pubAttId))
                .isInstanceOf(GradebookPowerToolsAccessDeniedException.class);
        assertThatThrownBy(() -> service.loadForDownload(ds, unlinkedUser, pubAttId))
                .isInstanceOf(GradebookPowerToolsAccessDeniedException.class);

        // Teacher-only attachment (visible_to_portal = 0) denied to student
        byte[] txtBytes = "Grading key notes".getBytes(StandardCharsets.UTF_8);
        long hiddenAttId = service.uploadAttachment(
                ds, teacherA, sectionA, publishedAsgn, "key.txt", "text/plain", txtBytes, false).value().id();
        assertThatThrownBy(() -> service.loadForDownload(ds, studentPortalUser, hiddenAttId))
                .isInstanceOf(GradebookPowerToolsAccessDeniedException.class);

        // Attachment on unpublished assignment denied to student even if visible_to_portal = 1
        byte[] docxBytes = minimalDocxZip();
        long draftAttId = service.uploadAttachment(
                ds, teacherA, sectionA, unpublishedAsgn, "worksheet.docx", "application/octet-stream", docxBytes, true)
                .value().id();
        assertThatThrownBy(() -> service.loadForDownload(ds, studentPortalUser, draftAttId))
                .isInstanceOf(GradebookPowerToolsAccessDeniedException.class);

        // Delete removes attachment
        assertThat(service.deleteAttachment(ds, teacherA, draftAttId).ok()).isTrue();
        assertThat(service.loadForDownload(ds, teacherA, draftAttId)).isEmpty();
    }

    private static byte[] minimalDocxZip() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zos.write("<Types/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("word/document.xml"));
            zos.write("<document/>".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }
}
