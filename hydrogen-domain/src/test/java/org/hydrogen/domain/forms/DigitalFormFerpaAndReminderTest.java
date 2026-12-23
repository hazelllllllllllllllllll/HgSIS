package org.hydrogen.domain.forms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.forms.DigitalFormModels.CreateAssignmentRequest;
import org.hydrogen.domain.forms.DigitalFormModels.CreateTemplateRequest;
import org.hydrogen.domain.forms.DigitalFormModels.FormAssignment;
import org.hydrogen.domain.forms.DigitalFormModels.FormFieldDefinition;
import org.hydrogen.domain.forms.DigitalFormModels.FormSubmission;
import org.hydrogen.domain.forms.DigitalFormModels.FormTemplate;
import org.hydrogen.domain.forms.DigitalFormModels.LocalizedFormCopy;
import org.hydrogen.domain.forms.DigitalFormModels.PortalSigningContext;
import org.hydrogen.domain.forms.DigitalFormModels.ReminderQueueRequest;
import org.hydrogen.domain.forms.DigitalFormModels.ReminderQueueResult;
import org.hydrogen.domain.forms.DigitalFormModels.SubmitSignatureRequest;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachAccessService;
import org.hydrogen.domain.outreach.OutreachComplianceGuard;
import org.hydrogen.domain.outreach.OutreachSettings;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server 2022 tests for Digital Forms targeting, FERPA Age-18 gating, custody/{@code no_contact}
 * suppression, compliant 1-click reminders, and zero-egress PDF archival ({@code T2-06}, {@code V090}):
 * <ul>
 *   <li>All 5 assignment scopes ({@code school}, {@code grade}, {@code section}, {@code group},
 *       {@code student}) resolve exact active student rosters plus teacher section-reach isolation;</li>
 *   <li>FERPA Age-18 transfer of rights: guardian blocked without waiver, adult 18+ student signs
 *       directly, guardian unblocked when an active {@code dbo.student_ferpa_waivers} record exists;</li>
 *   <li>{@code no_contact} and custody restrictions enforced fail-closed on both portal signing and
 *       1-click {@link DigitalFormReminderService} broadcasts (alongside Age-18 suppression and
 *       multilingual {@code en}/{@code ar} copy);</li>
 *   <li>{@link DigitalFormPdfService} individual signed-form certificates and batch assignment
 *       archives produce valid {@code %PDF-} bytes containing the 64-char SHA-256 digest, sanitized
 *       {@code Hydrogen SIS} metadata, escaped HTML, and zero student PII in PDF {@code /Title} metadata.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DigitalFormFerpaAndReminderTest {

    private static final ZoneId DISTRICT_ZONE = ZoneId.of("America/Detroit");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static Clock daytimeClock;
    private static DigitalFormAccessService accessService;
    private static DigitalFormTemplateService templateService;
    private static DigitalFormAssignmentService assignmentService;
    private static DigitalFormSubmissionService submissionService;
    private static DigitalFormReminderService reminderService;
    private static PdfDocumentRenderer pdfRenderer;
    private static DigitalFormPdfService pdfService;

    private static long schoolA;
    private static long schoolB;
    private static long yearId;
    private static long termId;
    private static long sectionA1;
    private static long tripGroupId;

    private static long districtAdmin;
    private static long schoolAdminA;
    private static long teacherA;
    private static long nurse;

    // 1. Minor in School A, Grade 10, Section A1, Science Group (English guardian)
    private static long minorEnStudent;
    private static long minorEnGuardianUser;
    private static long minorEnGuardianId;

    // 2. Minor in School A, Grade 9, NOT in Section A1, IN Science Group (Arabic guardian)
    private static long minorArStudent;
    private static long minorArGuardianUser;
    private static long minorArGuardianId;

    // 3. Minor in School B, Grade 10 (for cross-school isolation)
    private static long minorSchoolBStudent;
    private static long minorSchoolBGuardianUser;
    private static long minorSchoolBGuardianId;

    // 4. Adult 19-year-old student in School A, Grade 12, Section A1 — NO FERPA waiver
    private static long adultNoWaiverStudent;
    private static long adultNoWaiverStudentUser;
    private static long adultNoWaiverGuardianUser;
    private static long adultNoWaiverGuardianId;

    // 5. Adult 19-year-old student in School A, Grade 12, Section A1 — WITH active FERPA waiver
    private static long adultWithWaiverStudent;
    private static long adultWithWaiverGuardianUser;
    private static long adultWithWaiverGuardianId;

    // 6. Minor in School A, Grade 10, Section A1 — guardian flagged ["no_contact"]
    private static long noContactStudent;
    private static long noContactGuardianUser;
    private static long noContactGuardianId;

    // 7. Minor in School A, Grade 10, Section A1 — guardian flagged ["custody_order"], educational_rights = 0
    private static long custodyBlockedStudent;
    private static long custodyBlockedGuardianUser;
    private static long custodyBlockedGuardianId;

    // Shared template and assignment for reminder & PDF verification.
    private static FormTemplate multilingualTemplate;
    private static FormAssignment schoolAMultilingualAssignment;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("forms_ferpa");
        tenant = new TenantDescriptor(
                "forms-ferpa",
                "Maplewood Unified District",
                Set.of("forms-ferpa.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(10);
        jdbc = JdbcClient.create(ds);

        LocalDate today = LocalDate.now(DISTRICT_ZONE);
        Instant daytimeNoon = today.atTime(12, 0).atZone(DISTRICT_ZONE).toInstant();
        daytimeClock = Clock.fixed(daytimeNoon, DISTRICT_ZONE);

        StudentScopeService scope = new StudentScopeService();
        AppLockService locks = new AppLockService();
        PortalAccessService portalAccess = new PortalAccessService();
        FerpaComplianceService ferpa = new FerpaComplianceService();

        accessService = new DigitalFormAccessService(scope, daytimeClock);
        templateService = new DigitalFormTemplateService(accessService);
        assignmentService = new DigitalFormAssignmentService(
                accessService, templateService, portalAccess, ferpa, daytimeClock);
        submissionService = new DigitalFormSubmissionService(
                accessService, templateService, assignmentService, portalAccess, null, null, locks, daytimeClock);

        OutreachSettings outreachSettings = new OutreachSettings(
                daytimeClock, DISTRICT_ZONE, LocalTime.of(21, 0), LocalTime.of(8, 0));
        OutreachAccessService outreachAccess = new OutreachAccessService(scope);
        ContactOptOutService optOutService = new ContactOptOutService(outreachAccess);
        OutreachComplianceGuard complianceGuard = new OutreachComplianceGuard(optOutService, outreachSettings);
        reminderService = new DigitalFormReminderService(
                accessService, assignmentService, templateService, complianceGuard, ferpa);

        pdfRenderer = new PdfDocumentRenderer();
        pdfService = new DigitalFormPdfService(
                accessService, assignmentService, submissionService, templateService, pdfRenderer);

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'forms-ferpa', N'Maplewood Unified District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Maplewood High', N'08701')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + districtId + ", N'Oakwood Middle', N'08702')");
        yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                + today.minusMonths(2) + "', '" + today.plusMonths(8) + "', 1)");
        termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearId + ", N'Fall Term', '" + today.minusMonths(2) + "', '" + today.plusMonths(4) + "')");

        districtAdmin = userWithRole("dadmin@forms-ferpa.test", "District Admin", "district_admin", null);
        schoolAdminA = userWithRole("sadmin@forms-ferpa.test", "Principal Novak", "school_admin", schoolA);
        teacherA = userWithRole("teacherA@forms-ferpa.test", "Mr. Holloway", "teacher", schoolA);
        nurse = userWithRole("nurse@forms-ferpa.test", "RN Ellis", "school_nurse", null);

        long courseBio = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + districtId + ", " + schoolA + ", N'BIO10', N'Biology 10', 1.00)");
        sectionA1 = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) VALUES ("
                + yearId + ", " + termId + ", " + schoolA + ", " + courseBio + ", N'01', N'Lab 202', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA1, teacherA).update();

        tripGroupId = insert("INSERT INTO dbo.student_groups (name, description, created_by_user_id) VALUES ("
                + "N'Science Club Trip Roster', N'Spring trip participants', " + schoolAdminA + ")");

        // 1. Minor in School A, Grade 10, Section A1, Science Group (English)
        minorEnGuardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'sarah.bennett@forms-ferpa.test', N'Sarah Bennett', N'active')");
        minorEnGuardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + minorEnGuardianUser + ", N'Sarah', N'Bennett', N'sarah.bennett@forms-ferpa.test', N'+17345550301', N'en')");
        minorEnStudent = studentAt(schoolA, yearId, "FF-101", "9950100101", "Claire", "Bennett", today.minusYears(15), "10");
        linkGuardian(minorEnStudent, minorEnGuardianId, "Mother", true, "[]");
        enrollInSection(minorEnStudent, sectionA1, today.minusMonths(1));
        addToGroup(tripGroupId, minorEnStudent, schoolAdminA);

        // 2. Minor in School A, Grade 9, NOT in Section A1, IN Science Group (Arabic)
        minorArGuardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'ahmed.mansour@forms-ferpa.test', N'Ahmed Mansour', N'active')");
        minorArGuardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + minorArGuardianUser + ", N'Ahmed', N'Mansour', N'ahmed.mansour@forms-ferpa.test', N'+17345550302', N'ar')");
        minorArStudent = studentAt(schoolA, yearId, "FF-102", "9950100102", "Layla", "Mansour", today.minusYears(14), "9");
        linkGuardian(minorArStudent, minorArGuardianId, "Father", true, "[]");
        addToGroup(tripGroupId, minorArStudent, schoolAdminA);

        // 3. Minor in School B, Grade 10
        minorSchoolBGuardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'kim.chen@forms-ferpa.test', N'Kim Chen', N'active')");
        minorSchoolBGuardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + minorSchoolBGuardianUser + ", N'Kim', N'Chen', N'kim.chen@forms-ferpa.test', N'+17345550303', N'en')");
        minorSchoolBStudent = studentAt(schoolB, yearId, "FF-201", "9950100201", "Dylan", "Chen", today.minusYears(15), "10");
        linkGuardian(minorSchoolBStudent, minorSchoolBGuardianId, "Mother", true, "[]");

        // 4. Adult 19-year-old student in School A, Grade 12, Section A1 — NO FERPA waiver
        adultNoWaiverGuardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'patricia.cole@forms-ferpa.test', N'Patricia Cole', N'active')");
        adultNoWaiverGuardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + adultNoWaiverGuardianUser + ", N'Patricia', N'Cole', N'patricia.cole@forms-ferpa.test', N'+17345550304', N'en')");
        adultNoWaiverStudent = studentAt(schoolA, yearId, "FF-301", "9950100301", "Ethan", "Cole", today.minusYears(19), "12");
        linkGuardian(adultNoWaiverStudent, adultNoWaiverGuardianId, "Mother", true, "[]");
        enrollInSection(adultNoWaiverStudent, sectionA1, today.minusMonths(1));
        adultNoWaiverStudentUser = userWithRole("ethan.cole@forms-ferpa.test", "Ethan Cole", "student", schoolA);
        jdbc.sql("UPDATE dbo.students SET custom_fields_json = ? WHERE id = ?")
                .params("{\"portalUserId\":" + adultNoWaiverStudentUser + "}", adultNoWaiverStudent).update();
        jdbc.sql("""
                INSERT INTO dbo.student_portal_accounts (student_id, user_id, email, enabled, provisioned_by_user_id)
                VALUES (?, ?, N'ethan.cole@forms-ferpa.test', 1, ?)
                """).params(adultNoWaiverStudent, adultNoWaiverStudentUser, districtAdmin).update();

        // 5. Adult 19-year-old student in School A, Grade 12, Section A1 — WITH active FERPA waiver
        adultWithWaiverGuardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'marcus.grant@forms-ferpa.test', N'Marcus Grant', N'active')");
        adultWithWaiverGuardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + adultWithWaiverGuardianUser + ", N'Marcus', N'Grant', N'marcus.grant@forms-ferpa.test', N'+17345550305', N'en')");
        adultWithWaiverStudent = studentAt(schoolA, yearId, "FF-302", "9950100302", "Jordan", "Grant", today.minusYears(19), "12");
        linkGuardian(adultWithWaiverStudent, adultWithWaiverGuardianId, "Father", true, "[]");
        enrollInSection(adultWithWaiverStudent, sectionA1, today.minusMonths(1));
        jdbc.sql("""
                INSERT INTO dbo.student_ferpa_waivers (
                    student_id, guardian_id, waiver_type, effective_on, expires_on, recorded_by_user_id, note
                ) VALUES (?, ?, N'student_consent', ?, ?, ?, N'Adult student signed FERPA consent')
                """).params(
                adultWithWaiverStudent,
                adultWithWaiverGuardianId,
                java.sql.Date.valueOf(today.minusDays(5)),
                java.sql.Date.valueOf(today.plusDays(90)),
                schoolAdminA).update();

        // 6. Minor in School A, Grade 10, Section A1 — no_contact guardian
        noContactGuardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'victor.shaw@forms-ferpa.test', N'Victor Shaw', N'active')");
        noContactGuardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + noContactGuardianUser + ", N'Victor', N'Shaw', N'victor.shaw@forms-ferpa.test', N'+17345550306', N'en')");
        noContactStudent = studentAt(schoolA, yearId, "FF-401", "9950100401", "Nadia", "Shaw", today.minusYears(15), "10");
        linkGuardian(noContactStudent, noContactGuardianId, "Father", true, "[\"no_contact\"]");
        enrollInSection(noContactStudent, sectionA1, today.minusMonths(1));

        // 7. Minor in School A, Grade 10, Section A1 — custody_order & educational_rights = 0
        custodyBlockedGuardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'derek.stone@forms-ferpa.test', N'Derek Stone', N'active')");
        custodyBlockedGuardianId = insert(
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile, preferred_language) VALUES ("
                        + custodyBlockedGuardianUser + ", N'Derek', N'Stone', N'derek.stone@forms-ferpa.test', N'+17345550307', N'en')");
        custodyBlockedStudent = studentAt(schoolA, yearId, "FF-402", "9950100402", "Liam", "Stone", today.minusYears(15), "10");
        linkGuardian(custodyBlockedStudent, custodyBlockedGuardianId, "Father", false, "[\"custody_order\"]");
        enrollInSection(custodyBlockedStudent, sectionA1, today.minusMonths(1));

        multilingualTemplate = templateService.createTemplate(ds, schoolAdminA, new CreateTemplateRequest(
                schoolA,
                "spring-trip-multilingual",
                "field_trip",
                "guardian",
                List.of(
                        new FormFieldDefinition("consent", "attestation", true, List.of(), null),
                        new FormFieldDefinition("medical_notes", "text", false, List.of(), null),
                        new FormFieldDefinition("emergency_phone", "emergency_contact", true, List.of(), null)),
                Map.of(
                        "en", new LocalizedFormCopy(
                                "Spring Botanical Trip Permission",
                                "Please review trip guidelines and provide emergency contact details.",
                                Map.of(
                                        "consent", "I approve participation in the Spring Botanical Trip.",
                                        "medical_notes", "Medical or allergy notes",
                                        "emergency_phone", "Emergency phone number")),
                        "es", new LocalizedFormCopy(
                                "Permiso para el viaje botánico de primavera",
                                "Revise las normas del viaje y proporcione un número de emergencia.",
                                Map.of(
                                        "consent", "Apruebo la participación en el viaje.",
                                        "medical_notes", "Notas médicas o alergias",
                                        "emergency_phone", "Teléfono de emergencia")),
                        "ar", new LocalizedFormCopy(
                                "إذن رحلة الحديقة النباتية الربيعية",
                                "يرجى مراجعة إرشادات الرحلة وتقديم رقم التواصل في الحالات الطارئة.",
                                Map.of(
                                        "consent", "أوافق على مشاركة الطالب في الرحلة.",
                                        "medical_notes", "ملاحظات طبية أو حساسية",
                                        "emergency_phone", "رقم هاتف الطوارئ"))),
                null));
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
    void fiveTargetScopesResolveExactAudiencesAndEnforceTeacherSectionReach() {
        LocalDate due = LocalDate.now(DISTRICT_ZONE).plusDays(14);

        // 1. school scope -> all 6 School A active students; excludes School B.
        FormAssignment bySchool = assignmentService.createAssignment(ds, schoolAdminA, new CreateAssignmentRequest(
                multilingualTemplate.id(), yearId, "School-Wide Scope", "school",
                schoolA, null, null, null, null, "family", null, false, due, true));
        assertThat(assignmentService.resolveTargetStudentIds(ds, bySchool))
                .containsExactlyInAnyOrder(
                        minorEnStudent, minorArStudent, adultNoWaiverStudent,
                        adultWithWaiverStudent, noContactStudent, custodyBlockedStudent)
                .doesNotContain(minorSchoolBStudent);

        // 2. grade scope -> Grade 10 in School A only.
        FormAssignment byGrade = assignmentService.createAssignment(ds, schoolAdminA, new CreateAssignmentRequest(
                multilingualTemplate.id(), yearId, "Grade 10 Scope", "grade",
                schoolA, "10", null, null, null, "family", null, false, due, true));
        assertThat(assignmentService.resolveTargetStudentIds(ds, byGrade))
                .containsExactlyInAnyOrder(minorEnStudent, noContactStudent, custodyBlockedStudent)
                .doesNotContain(minorArStudent, adultNoWaiverStudent, adultWithWaiverStudent, minorSchoolBStudent);

        // 3. section scope -> students actively scheduled in sectionA1 only.
        FormAssignment bySection = assignmentService.createAssignment(ds, schoolAdminA, new CreateAssignmentRequest(
                multilingualTemplate.id(), yearId, "Biology Section 01 Scope", "section",
                null, null, sectionA1, null, null, "family", null, false, due, true));
        assertThat(assignmentService.resolveTargetStudentIds(ds, bySection))
                .containsExactlyInAnyOrder(
                        minorEnStudent, adultNoWaiverStudent, adultWithWaiverStudent,
                        noContactStudent, custodyBlockedStudent)
                .doesNotContain(minorArStudent, minorSchoolBStudent);

        // 4. group scope -> Science Club Trip Roster members only.
        FormAssignment byGroup = assignmentService.createAssignment(ds, schoolAdminA, new CreateAssignmentRequest(
                multilingualTemplate.id(), yearId, "Science Club Group Scope", "group",
                schoolA, null, null, tripGroupId, null, "family", null, false, due, true));
        assertThat(assignmentService.resolveTargetStudentIds(ds, byGroup))
                .containsExactlyInAnyOrder(minorEnStudent, minorArStudent);

        // 5. student scope -> single targeted student only.
        FormAssignment byStudent = assignmentService.createAssignment(ds, schoolAdminA, new CreateAssignmentRequest(
                multilingualTemplate.id(), yearId, "Single Student Scope", "student",
                null, null, null, null, minorEnStudent, "family", null, false, due, true));
        assertThat(assignmentService.resolveTargetStudentIds(ds, byStudent))
                .containsExactly(minorEnStudent);

        // Teacher A (own_classes reach) sees only their section's students in trackers and cannot manage forms.
        var teacherTracker = assignmentService.loadTracker(ds, teacherA, bySchool.id(), null, null);
        assertThat(teacherTracker.rows().stream().map(DigitalFormModels.CompletionRosterRow::studentId).toList())
                .containsExactlyInAnyOrder(
                        minorEnStudent, adultNoWaiverStudent, adultWithWaiverStudent,
                        noContactStudent, custodyBlockedStudent)
                .doesNotContain(minorArStudent);

        assertThatThrownBy(() -> assignmentService.createAssignment(ds, teacherA, new CreateAssignmentRequest(
                multilingualTemplate.id(), yearId, "Unauthorized Teacher Assignment", "section",
                null, null, sectionA1, null, null, "family", null, false, due, true)))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    @Order(2)
    void ferpaAge18GatingBlocksGuardianAllowsAdultStudentDirectSignAndUnblocksWithWaiver() {
        LocalDate due = LocalDate.now(DISTRICT_ZONE).plusDays(10);
        FormAssignment age18Assignment = assignmentService.createAssignment(ds, schoolAdminA, new CreateAssignmentRequest(
                multilingualTemplate.id(), yearId, "FERPA Age-18 Verification Form", "school",
                schoolA, null, null, null, null, "family", null, false, due, true));

        // 1. Guardian of 19-year-old adult student WITHOUT waiver is blocked on both context load and signing.
        assertThatThrownBy(() -> submissionService.loadPortalSigningContext(
                ds, adultNoWaiverGuardianUser, adultNoWaiverStudent, age18Assignment.id(), "en"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("FERPA Age-18");

        assertThatThrownBy(() -> submissionService.submitSignature(
                ds, adultNoWaiverGuardianUser, new SubmitSignatureRequest(
                        age18Assignment.id(),
                        adultNoWaiverStudent,
                        "Patricia Cole",
                        "en",
                        Map.of("consent", true, "emergency_phone", "734-555-0304"),
                        "198.51.100.21",
                        "TestAgent/1.0")))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("FERPA Age-18");

        // 2. Adult 19-year-old student signs directly even though template signer_audience = 'guardian'.
        PortalSigningContext adultCtx = submissionService.loadPortalSigningContext(
                ds, adultNoWaiverStudentUser, adultNoWaiverStudent, age18Assignment.id(), "en");
        assertThat(adultCtx.adultStudent()).isTrue();
        assertThat(adultCtx.canSignNow()).isTrue();
        assertThat(adultCtx.viewerSignerRole()).isEqualTo("student");

        FormSubmission adultDirectSub = submissionService.submitSignature(
                ds, adultNoWaiverStudentUser, new SubmitSignatureRequest(
                        age18Assignment.id(),
                        adultNoWaiverStudent,
                        "Ethan Cole",
                        "en",
                        Map.of("consent", true, "emergency_phone", "734-555-0399"),
                        "198.51.100.22",
                        "TestAgent/1.0"));
        assertThat(adultDirectSub.signerRole()).isEqualTo("student");
        assertThat(adultDirectSub.guardianId()).isNull();
        assertThat(adultDirectSub.signedName()).isEqualTo("Ethan Cole");
        assertThat(adultDirectSub.contentSha256()).matches("^[0-9a-f]{64}$");

        // 3. Guardian of 19-year-old adult student WITH active student_ferpa_waivers is unblocked!
        PortalSigningContext waiverCtx = submissionService.loadPortalSigningContext(
                ds, adultWithWaiverGuardianUser, adultWithWaiverStudent, age18Assignment.id(), "en");
        assertThat(waiverCtx.adultStudent()).isTrue();
        assertThat(waiverCtx.ferpaAdultConsentGranted()).isTrue();
        assertThat(waiverCtx.canSignNow()).isTrue();
        assertThat(waiverCtx.viewerSignerRole()).isEqualTo("guardian");

        FormSubmission waiverGuardianSub = submissionService.submitSignature(
                ds, adultWithWaiverGuardianUser, new SubmitSignatureRequest(
                        age18Assignment.id(),
                        adultWithWaiverStudent,
                        "Marcus Grant",
                        "en",
                        Map.of("consent", true, "emergency_phone", "734-555-0305"),
                        "198.51.100.23",
                        "TestAgent/1.0"));
        assertThat(waiverGuardianSub.signerRole()).isEqualTo("guardian");
        assertThat(waiverGuardianSub.guardianId()).isEqualTo(adultWithWaiverGuardianId);
    }

    @Test
    @Order(3)
    void noContactAndCustodySuppressionEnforcedOnSigningAndOneClickReminders() {
        LocalDate due = LocalDate.now(DISTRICT_ZONE).plusDays(7);
        schoolAMultilingualAssignment = assignmentService.createAssignment(ds, schoolAdminA, new CreateAssignmentRequest(
                multilingualTemplate.id(), yearId, "Spring Botanical Trip - All School A", "school",
                schoolA, null, null, null, null, "family", null, false, due, true));

        // 1. no_contact guardian is blocked from viewing and signing.
        assertThatThrownBy(() -> submissionService.loadPortalSigningContext(
                ds, noContactGuardianUser, noContactStudent, schoolAMultilingualAssignment.id(), "en"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> submissionService.submitSignature(
                ds, noContactGuardianUser, new SubmitSignatureRequest(
                        schoolAMultilingualAssignment.id(),
                        noContactStudent,
                        "Victor Shaw",
                        "en",
                        Map.of("consent", true, "emergency_phone", "734-555-0306"),
                        "198.51.100.24",
                        "TestAgent/1.0")))
                .isInstanceOf(SecurityException.class);

        // 2. custody_order (educational_rights = 0) guardian is blocked from viewing and signing.
        assertThatThrownBy(() -> submissionService.loadPortalSigningContext(
                ds, custodyBlockedGuardianUser, custodyBlockedStudent, schoolAMultilingualAssignment.id(), "en"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> submissionService.submitSignature(
                ds, custodyBlockedGuardianUser, new SubmitSignatureRequest(
                        schoolAMultilingualAssignment.id(),
                        custodyBlockedStudent,
                        "Derek Stone",
                        "en",
                        Map.of("consent", true, "emergency_phone", "734-555-0307"),
                        "198.51.100.25",
                        "TestAgent/1.0")))
                .isInstanceOf(SecurityException.class);

        // 3. Unauthorized roles (teacher, school_nurse) cannot trigger 1-click reminders.
        assertThatThrownBy(() -> reminderService.queueUnsignedReminders(
                ds, teacherA, new ReminderQueueRequest(schoolAMultilingualAssignment.id(), List.of("email", "sms"), null)))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> reminderService.queueUnsignedReminders(
                ds, nurse, new ReminderQueueRequest(schoolAMultilingualAssignment.id(), List.of("email", "sms"), null)))
                .isInstanceOf(SecurityException.class);

        // 4. School admin triggers 1-click unsigned-family reminder broadcast:
        //    - Contacts minorEnGuardian (en), minorArGuardian (ar), and adultWithWaiverGuardian (en, waiver active)
        //    - Suppresses adultNoWaiverGuardian (FERPA Age-18, no waiver)
        //    - Excludes noContactGuardian (["no_contact"]) and custodyBlockedGuardian (["custody_order"])
        ReminderQueueResult result = reminderService.queueUnsignedReminders(
                ds,
                schoolAdminA,
                new ReminderQueueRequest(
                        schoolAMultilingualAssignment.id(),
                        List.of("email", "sms"),
                        "Please sign before Friday."));

        assertThat(result.broadcastId()).isNotNull().isPositive();
        assertThat(result.unsignedStudentCount()).isEqualTo(6);
        assertThat(result.adultSuppressedStudentCount()).isEqualTo(1);
        assertThat(result.excludedRestrictedGuardians()).isEqualTo(2);
        assertThat(result.queuedDeliveries()).isEqualTo(6); // 3 reachable guardians x (email + sms)
        assertThat(result.languagesUsed()).contains("en", "ar");

        // Verify outreach_deliveries contains ONLY the 3 compliant guardians and ZERO suppressed/restricted guardians.
        List<Long> deliveredGuardians = jdbc.sql("""
                        SELECT DISTINCT guardian_id
                        FROM dbo.outreach_deliveries
                        WHERE broadcast_id = ?
                        """)
                .param(result.broadcastId())
                .query(Long.class)
                .list();
        assertThat(deliveredGuardians)
                .containsExactlyInAnyOrder(minorEnGuardianId, minorArGuardianId, adultWithWaiverGuardianId)
                .doesNotContain(adultNoWaiverGuardianId, noContactGuardianId, custodyBlockedGuardianId);

        // Verify multilingual reminder body stored in dbo.outreach_broadcasts includes both English and Arabic.
        String broadcastBody = jdbc.sql("SELECT body_text FROM dbo.outreach_broadcasts WHERE id = ?")
                .param(result.broadcastId()).query(String.class).single();
        assertThat(broadcastBody)
                .contains("Spring Botanical Trip Permission")
                .contains("إذن رحلة الحديقة النباتية الربيعية")
                .contains("Please sign before Friday.");
    }

    @Test
    @Order(4)
    void digitalFormPdfServiceProducesIndividualAndBatchArchivePdfsWithSha256AndSanitizedMetadata() {
        String rawHtmlNote = "<script>alert('xss')</script> & <b>Mild Peanut Allergy</b>";

        FormSubmission subEn = submissionService.submitSignature(ds, minorEnGuardianUser, new SubmitSignatureRequest(
                schoolAMultilingualAssignment.id(),
                minorEnStudent,
                "Sarah Bennett",
                "en",
                Map.of(
                        "consent", true,
                        "medical_notes", rawHtmlNote,
                        "emergency_phone", "734-555-0301"),
                "203.0.113.42",
                "HydrogenTestBrowser/1.0"));

        FormSubmission subAr = submissionService.submitSignature(ds, minorArGuardianUser, new SubmitSignatureRequest(
                schoolAMultilingualAssignment.id(),
                minorArStudent,
                "أحمد المنصور",
                "ar",
                Map.of(
                        "consent", true,
                        "medical_notes", "لا توجد حساسية",
                        "emergency_phone", "734-555-0302"),
                "203.0.113.43",
                "HydrogenTestBrowser/1.0"));

        // 1. Individual certificate TabularReportDocument & XHTML escaping + SHA-256 verification.
        TabularReportDocument certDoc = pdfService.buildSignedCertificateDocument(
                ds, "Maplewood Unified District", subEn);
        assertThat(certDoc.title())
                .contains("Signed Digital Form Certificate")
                .doesNotContain("Claire")
                .doesNotContain("Bennett")
                .doesNotContain("FF-101");
        String certRowsFlat = flattenRows(certDoc);
        assertThat(certRowsFlat)
                .contains(subEn.contentSha256())
                .contains("VERIFIED")
                .contains("Sarah Bennett")
                .contains("203.0.113.42");

        String certXhtml = pdfRenderer.renderXhtml(certDoc);
        assertThat(certXhtml)
                .contains(subEn.contentSha256())
                .contains("&lt;script&gt;alert(")
                .doesNotContain("<script>alert");

        // 2. Individual PDF bytes (portal English, staff English, and portal Arabic Latin-safe archival fallback).
        byte[] portalPdfEn = pdfService.renderPortalSignedCertificatePdf(
                ds, minorEnGuardianUser, "Maplewood Unified District", minorEnStudent, subEn.id());
        byte[] staffPdfEn = pdfService.renderStaffSignedCertificatePdf(
                ds, schoolAdminA, "Maplewood Unified District", subEn.id());
        byte[] portalPdfAr = pdfService.renderPortalSignedCertificatePdf(
                ds, minorArGuardianUser, "Maplewood Unified District", minorArStudent, subAr.id());

        assertCleanPdfBytes("portal English certificate", portalPdfEn, List.of("Claire", "Bennett", "FF-101"));
        assertCleanPdfBytes("staff English certificate", staffPdfEn, List.of("Claire", "Bennett", "FF-101"));
        assertCleanPdfBytes("portal Arabic certificate", portalPdfAr, List.of("Layla", "Mansour", "FF-102"));

        // Cross-family portal PDF download is denied fail-closed.
        assertThatThrownBy(() -> pdfService.renderPortalSignedCertificatePdf(
                ds, minorArGuardianUser, "Maplewood Unified District", minorEnStudent, subEn.id()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> pdfService.renderPortalSignedCertificatePdf(
                ds, minorArGuardianUser, "Maplewood Unified District", minorArStudent, subEn.id()))
                .isInstanceOf(SecurityException.class);

        // 3. Batch assignment signed-roster archive PDF (chaperone & records retention packet).
        TabularReportDocument archiveDoc = pdfService.buildAssignmentArchiveDocument(
                ds, schoolAdminA, "Maplewood Unified District", schoolAMultilingualAssignment.id());
        assertThat(archiveDoc.title())
                .contains("Signed Form Roster Archive")
                .doesNotContain("Claire")
                .doesNotContain("Bennett")
                .doesNotContain("Layla")
                .doesNotContain("Mansour");
        String archiveRowsFlat = flattenRows(archiveDoc);
        assertThat(archiveRowsFlat)
                .contains(subEn.contentSha256())
                .contains(subAr.contentSha256())
                .contains("ARCHIVE SUMMARY");

        String archiveXhtml = pdfRenderer.renderXhtml(archiveDoc);
        assertThat(archiveXhtml)
                .contains(subEn.contentSha256())
                .contains(subAr.contentSha256())
                .doesNotContain("<script>alert");

        byte[] archivePdf = pdfService.renderAssignmentArchivePdf(
                ds, schoolAdminA, "Maplewood Unified District", schoolAMultilingualAssignment.id());
        assertCleanPdfBytes("batch assignment archive", archivePdf, List.of("Claire", "Bennett", "Layla", "Mansour", "FF-101", "FF-102"));

        // Unauthorized role cannot download batch archive or staff certificate PDF.
        assertThatThrownBy(() -> pdfService.renderAssignmentArchivePdf(
                ds, nurse, "Maplewood Unified District", schoolAMultilingualAssignment.id()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> pdfService.renderStaffSignedCertificatePdf(
                ds, nurse, "Maplewood Unified District", subEn.id()))
                .isInstanceOf(SecurityException.class);
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private static void assertCleanPdfBytes(String label, byte[] pdf, List<String> forbiddenTitlePii) {
        assertThat(pdf).as(label + " non-empty").isNotNull();
        assertThat(pdf.length).as(label + " byte length").isGreaterThan(1000);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII))
                .as(label + " %PDF- magic header")
                .isEqualTo("%PDF-");

        String raw = new String(pdf, StandardCharsets.ISO_8859_1);
        assertThat(raw).as(label + " %%EOF trailer").contains("%%EOF");
        assertThat(raw).as(label + " zero raw <script>").doesNotContain("<script>");

        // PDF 1.6+ stores /Info inside a FlateDecode /ObjStm; inflate all FlateDecode streams to inspect metadata.
        String allInspectableText = raw + "\n" + inflatePdfStreams(pdf);
        assertThat(allInspectableText).as(label + " sanitized Creator").contains("/Creator (Hydrogen SIS)");
        assertThat(allInspectableText).as(label + " sanitized Producer").contains("/Producer (Hydrogen SIS)");

        Matcher titleMatcher = Pattern.compile("/Title\\s*\\(([^)]*)\\)").matcher(allInspectableText);
        if (titleMatcher.find()) {
            String pdfTitle = titleMatcher.group(1);
            assertThat(pdfTitle).as(label + " /Title zero raw HTML").doesNotContain("<").doesNotContain(">");
            for (String pii : forbiddenTitlePii) {
                assertThat(pdfTitle)
                        .as(label + " /Title omits student PII '%s'", pii)
                        .doesNotContainIgnoringCase(pii);
            }
        }
    }

    private static String inflatePdfStreams(byte[] pdf) {
        String raw = new String(pdf, StandardCharsets.ISO_8859_1);
        StringBuilder out = new StringBuilder();
        int idx = 0;
        while ((idx = raw.indexOf("stream", idx)) >= 0) {
            int start = idx + 6;
            if (start < pdf.length && pdf[start] == '\r') start++;
            if (start < pdf.length && pdf[start] == '\n') start++;
            int end = raw.indexOf("endstream", start);
            if (end < 0) break;
            java.util.zip.Inflater inflater = new java.util.zip.Inflater();
            try {
                inflater.setInput(pdf, start, end - start);
                byte[] buf = new byte[4096];
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                while (!inflater.finished()) {
                    int n = inflater.inflate(buf);
                    if (n == 0) break;
                    baos.write(buf, 0, n);
                }
                if (baos.size() > 0) {
                    out.append(baos.toString(StandardCharsets.ISO_8859_1)).append('\n');
                }
            } catch (Exception ignored) {
                // Non-FlateDecode stream; skip.
            } finally {
                inflater.end();
            }
            idx = end + 9;
        }
        return out.toString();
    }

    private static String flattenRows(TabularReportDocument doc) {
        StringBuilder sb = new StringBuilder();
        for (List<String> row : doc.rows()) {
            for (String cell : row) {
                sb.append(cell).append('\n');
            }
        }
        return sb.toString();
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long studentAt(
            long schoolId, long schoolYearId, String sisId, String uic,
            String first, String last, LocalDate birthDate, String gradeLevel) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                + first + "', N'" + last + "', '" + birthDate + "', N'" + gradeLevel + "', N'active')");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status)
                VALUES (?, ?, ?, ?, ?, 1, N'home', 1.00, N'active')
                """)
                .params(sid, schoolId, schoolYearId, gradeLevel, java.sql.Date.valueOf(LocalDate.now(DISTRICT_ZONE).minusMonths(2)))
                .update();
        return sid;
    }

    private static void linkGuardian(
            long studentId, long guardianId, String relationship, boolean educationalRights, String flagsJson) {
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json)
                VALUES (?, ?, ?, ?, 1, ?)
                """).params(studentId, guardianId, relationship, educationalRights, flagsJson).update();
    }

    private static void enrollInSection(long studentId, long sectionId, LocalDate startDate) {
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(studentId, sectionId, java.sql.Date.valueOf(startDate)).update();
    }

    private static void addToGroup(long groupId, long studentId, long actorUserId) {
        jdbc.sql("INSERT INTO dbo.student_group_members (group_id, student_id, added_by_user_id) VALUES (?, ?, ?)")
                .params(groupId, studentId, actorUserId).update();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
