package org.hydrogen.domain.sped;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Date;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.sped.SpedCustomFormService.AttachSpedFormCommand;
import org.hydrogen.domain.sped.SpedCustomFormService.SignSpedPortalFormCommand;
import org.hydrogen.domain.sped.SpedCustomFormService.SpedAttachableFormOption;
import org.hydrogen.domain.sped.SpedCustomFormService.SpedFormAnswerLine;
import org.hydrogen.domain.sped.SpedCustomFormService.SpedPlanFormView;
import org.hydrogen.state.mi.sped.MichiganSpecialProgramsPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link SpedCustomFormService} ({@code V100}):
 * attaching Visual Form Designer templates ({@code dbo.digital_form_templates}) to active IEP/504 plans,
 * strict 3-tier SpEd authorization (Tier 1 general-education teachers receive zero access),
 * guardian &amp; Age-18 adult-student portal electronic signing with SHA-256 verification and re-sign rejection,
 * and {@code no_contact} FERPA enforcement.
 */
class SpedCustomFormServiceTest {

    private static final String DISTRICT_SLUG = "oakridge-sped-forms";
    private static final String DISTRICT_NAME = "Oakridge Public Schools";
    private static final Instant FIXED_NOW = Instant.parse("2026-10-15T14:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private static String dbName;
    private static DriverManagerDataSource ds;

    private static long schoolId;
    private static long yearId;

    private static long directorId;
    private static long caseManagerId;
    private static long genEdTeacherId;

    private static long minorStudentId;
    private static long minorIepPlanId;
    private static long minorGuardianUserId;
    private static long noContactGuardianUserId;

    private static long adultStudentId;
    private static long adultIepPlanId;
    private static long adultGuardianUserId;
    private static long adultStudentUserId;

    private static long iepTemplateId;

    private static SpedAccessService accessService;
    private static SupportPlanService planService;
    private static PortalAccessService portalAccessService;
    private static SpedCustomFormService customFormService;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        dbName = SharedSqlServer.createDatabase("sped_custom_forms");
        String url = SharedSqlServer.jdbcUrl(dbName);
        ds = new DriverManagerDataSource(url, SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG, DISTRICT_NAME, Set.of("oakridge-forms.test"),
                url, null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        JdbcClient jdbc = JdbcClient.create(ds);
        long districtId = insert(jdbc,
                "INSERT INTO dbo.districts (slug, name) VALUES (N'oakridge-sped-forms', N'Oakridge Public Schools')");
        schoolId = insert(jdbc,
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Oakridge High', N'02011')");
        yearId = insert(jdbc,
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        directorId = createUserWithRole(jdbc, "dir@oakridge-forms.test", "Devon Director", "special_programs_director", null);
        caseManagerId = createUserWithRole(jdbc, "cm@oakridge-forms.test", "Casey Manager", "case_manager", schoolId);
        genEdTeacherId = createUserWithRole(jdbc, "teacher@oakridge-forms.test", "Taylor Teacher", "teacher", schoolId);

        minorStudentId = createEnrolledStudent(jdbc, schoolId, "SCF-101", "Maya", "Vargas", LocalDate.of(2012, 5, 10), "09");
        adultStudentId = createEnrolledStudent(jdbc, schoolId, "SCF-102", "Elena", "Kowalski", LocalDate.of(2007, 9, 1), "12");

        // Enroll minor student in genEdTeacherId's active section so genEdTeacherId genuinely holds Tier 1 access.
        long courseId = insert(jdbc,
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                        + districtId + ", " + schoolId + ", N'ENG9', N'English 9')");
        long sectionId = insert(jdbc,
                "INSERT INTO dbo.sections (school_year_id, school_id, host_school_id, course_id, section_number, active) VALUES ("
                        + yearId + ", " + schoolId + ", NULL, " + courseId + ", N'01', 1)");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, active) VALUES (?, ?, 1)")
                .params(sectionId, genEdTeacherId).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(minorStudentId, sectionId, Date.valueOf(LocalDate.now().minusDays(10))).update();

        // Guardians for minor student: authorized legal guardian + no_contact guardian
        minorGuardianUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'rosa.vargas@oakridge-forms.test', N'Rosa Vargas', N'active')");
        long minorGuardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + minorGuardianUserId + ", N'Rosa', N'Vargas', N'rosa.vargas@oakridge-forms.test')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json)
                VALUES (?, ?, N'Mother', 1, N'[]')
                """).params(minorStudentId, minorGuardianId).update();

        noContactGuardianUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'restricted@oakridge-forms.test', N'Restricted Parent', N'active')");
        long noContactGuardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + noContactGuardianUserId + ", N'Restricted', N'Parent', N'restricted@oakridge-forms.test')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json)
                VALUES (?, ?, N'Other', 1, N'["no_contact"]')
                """).params(minorStudentId, noContactGuardianId).update();

        // Adult student (18+, no court guardianship) + guardian with FERPA viewing consent only
        adultGuardianUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'marek.kowalski@oakridge-forms.test', N'Marek Kowalski', N'active')");
        long adultGuardianId = insert(jdbc,
                "INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                        + adultGuardianUserId + ", N'Marek', N'Kowalski', N'marek.kowalski@oakridge-forms.test')");
        jdbc.sql("""
                INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, flags_json)
                VALUES (?, ?, N'Father', 1, N'[]')
                """).params(adultStudentId, adultGuardianId).update();

        adultStudentUserId = insert(jdbc,
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'elena.kowalski@oakridge-forms.test', N'Elena Kowalski', N'active')");

        // Seed an IEP Visual Form Designer template in dbo.digital_form_templates
        String fieldsJson = """
                [
                  {"key":"attending_meeting","type":"yes_no","required":true},
                  {"key":"meeting_format","type":"select","required":true,"options":["In-Person","Video","Phone"]},
                  {"key":"preferred_date","type":"date","required":false},
                  {"key":"parent_concerns","type":"text","required":true},
                  {"key":"rights_ack","type":"attestation","required":true}
                ]
                """;
        String labelsJson = """
                {
                  "en": {
                    "title": "IEP Team Meeting Parent Input Form",
                    "body": "Share your priorities and confirm receipt of meeting materials prior to the IEP review.",
                    "fields": {
                      "attending_meeting": "Will you attend the scheduled IEP meeting?",
                      "meeting_format": "Preferred participation format",
                      "preferred_date": "Preferred alternate date",
                      "parent_concerns": "Strengths and parent/student concerns",
                      "rights_ack": "I confirm I have reviewed the shared IEP materials."
                    }
                  }
                }
                """;
        iepTemplateId = jdbc.sql("""
                        SET NOCOUNT ON;
                        INSERT INTO dbo.digital_form_templates (
                            school_id, template_key, category, signer_audience, version_number,
                            fields_schema_json, labels_json, active, created_by_user_id
                        )
                        VALUES (?, N'iep_parent_input_custom', N'general', N'guardian', 1, ?, ?, 1, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)
                .params(schoolId, fieldsJson, labelsJson, directorId)
                .query(Long.class)
                .single();

        // Wire domain services
        AppLockService appLockService = new AppLockService();
        accessService = new SpedAccessService();
        SpedDistrictSettingsService settingsService =
                new SpedDistrictSettingsService(accessService, MichiganSpecialProgramsPack.INSTANCE);
        planService = new SupportPlanService(accessService, appLockService);
        portalAccessService = new PortalAccessService(
                FIXED_CLOCK, PortalAccessService.DISTRICT_ZONE, new WhatIfCalculator());
        SpedComplianceDocumentService complianceDocumentService =
                new SpedComplianceDocumentService(accessService, settingsService, portalAccessService, appLockService);
        customFormService = new SpedCustomFormService(
                accessService, portalAccessService, complianceDocumentService, settingsService, FIXED_CLOCK);

        // Link adult student portal account and grant viewing-only FERPA waiver to adultGuardianId
        portalAccessService.linkStudentAccount(ds, directorId, adultStudentId, adultStudentUserId);
        portalAccessService.grantAdultFerpaConsent(
                ds, adultStudentUserId, adultStudentId, adultGuardianId, "student_consent", null, "View records only");

        // Create active IEP plans for minorStudentId and adultStudentId assigned to caseManagerId
        minorIepPlanId = planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                minorStudentId, schoolId, "iep", "active",
                LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), LocalDate.of(2029, 9, 1),
                caseManagerId, "SLD", "GEN_ED_80_PLUS", null));
        adultIepPlanId = planService.createPlan(ds, directorId, new SupportPlanService.CreateSupportPlanCommand(
                adultStudentId, schoolId, "iep", "active",
                LocalDate.of(2026, 9, 1), LocalDate.of(2027, 9, 1), LocalDate.of(2029, 9, 1),
                caseManagerId, "OHI", "GEN_ED_80_PLUS", null));
    }

    @AfterAll
    static void dropDatabase() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void caseManagerAttachesAndSharesIepCustomFormWithFamily() {
        List<SpedAttachableFormOption> templates = customFormService.listAttachableTemplates(ds);
        assertThat(templates)
                .anySatisfy(t -> {
                    assertThat(t.templateId()).isEqualTo(iepTemplateId);
                    assertThat(t.templateKey()).isEqualTo("iep_parent_input_custom");
                    assertThat(t.spedRecommended()).isTrue();
                    assertThat(t.fields()).hasSize(5);
                });

        // Attach initially as draft (not yet shared), then share with family -> awaiting_family
        SpedPlanFormView draft = customFormService.attachForm(
                ds,
                caseManagerId,
                new AttachSpedFormCommand(
                        minorStudentId, minorIepPlanId, iepTemplateId, false, "Attach before annual IEP review", Map.of()));
        assertThat(draft.status()).isEqualTo("draft");
        assertThat(draft.shareWithFamily()).isFalse();
        assertThat(draft.supportPlanId()).isEqualTo(minorIepPlanId);
        assertThat(draft.title()).isEqualTo("IEP Team Meeting Parent Input Form");

        // Unshared draft must NOT appear in portal listing yet
        assertThat(customFormService.listPortalFormsForStudent(ds, minorGuardianUserId, minorStudentId))
                .extracting(SpedPlanFormView::id)
                .doesNotContain(draft.id());

        SpedPlanFormView shared = customFormService.shareWithFamily(ds, caseManagerId, minorStudentId, draft.id());
        assertThat(shared.status()).isEqualTo("awaiting_family");
        assertThat(shared.shareWithFamily()).isTrue();
        assertThat(shared.isSigned()).isFalse();

        List<SpedPlanFormView> staffForms = customFormService.listFormsForStudent(
                ds, caseManagerId, minorStudentId, minorIepPlanId);
        assertThat(staffForms)
                .filteredOn(f -> f.id() == shared.id())
                .singleElement()
                .satisfies(f -> {
                    assertThat(f.status()).isEqualTo("awaiting_family");
                    assertThat(f.shareWithFamily()).isTrue();
                });
    }

    @Test
    void tier1GeneralEducationTeacherIsDeniedListingAndAttachingCustomForms() {
        // Confirm genEdTeacherId genuinely has Tier 1 (ACCOMMODATIONS_ONLY) access to minorStudentId.
        SpedAccessDecision tier1 = accessService.evaluateStudentAccess(ds, genEdTeacherId, minorStudentId);
        assertThat(tier1.tier()).isEqualTo(SpedAccessTier.ACCOMMODATIONS_ONLY);

        assertThatThrownBy(() -> customFormService.listFormsForStudent(
                        ds, genEdTeacherId, minorStudentId, minorIepPlanId))
                .isInstanceOf(SpedAccessDeniedException.class);

        assertThatThrownBy(() -> customFormService.attachForm(
                        ds,
                        genEdTeacherId,
                        new AttachSpedFormCommand(
                                minorStudentId, minorIepPlanId, iepTemplateId, true, "Attempted by Tier 1", Map.of())))
                .isInstanceOf(SpedAccessDeniedException.class);
    }

    @Test
    void authorizedGuardianReadsAndSignsPortalFormWithSha256AndCannotResign() {
        SpedPlanFormView attached = customFormService.attachForm(
                ds,
                caseManagerId,
                new AttachSpedFormCommand(
                        minorStudentId, minorIepPlanId, iepTemplateId, true, "For guardian review", Map.of()));
        assertThat(attached.status()).isEqualTo("awaiting_family");

        List<SpedPlanFormView> portalForms =
                customFormService.listPortalFormsForStudent(ds, minorGuardianUserId, minorStudentId);
        assertThat(portalForms).extracting(SpedPlanFormView::id).contains(attached.id());

        // Missing required attestation must fail validation
        assertThatThrownBy(() -> customFormService.signPortalForm(
                        ds,
                        minorGuardianUserId,
                        new SignSpedPortalFormCommand(
                                minorStudentId,
                                attached.id(),
                                "Rosa Vargas",
                                Map.of(
                                        "field_attending_meeting", "yes",
                                        "field_meeting_format", "Video",
                                        "field_parent_concerns", "Focus on reading fluency."))))
                .isInstanceOf(SpedValidationException.class);

        SpedPlanFormView signed = customFormService.signPortalForm(
                ds,
                minorGuardianUserId,
                new SignSpedPortalFormCommand(
                        minorStudentId,
                        attached.id(),
                        "Rosa Vargas",
                        Map.of(
                                "field_attending_meeting", "yes",
                                "field_meeting_format", "Video",
                                "field_preferred_date", "2026-10-22",
                                "field_parent_concerns", "Focus on reading fluency and testing accommodations.",
                                "field_rights_ack", "true")));

        assertThat(signed.status()).isEqualTo("signed");
        assertThat(signed.isSigned()).isTrue();
        assertThat(signed.signerRole()).isEqualTo("guardian");
        assertThat(signed.signedByName()).isEqualTo("Rosa Vargas");
        assertThat(signed.signedAt()).isEqualTo(FIXED_NOW);
        assertThat(signed.contentSha256()).matches("^[0-9a-f]{64}$");
        assertThat(signed.answers())
                .extracting(SpedFormAnswerLine::fieldKey, SpedFormAnswerLine::value)
                .contains(
                        org.assertj.core.groups.Tuple.tuple("attending_meeting", "Yes"),
                        org.assertj.core.groups.Tuple.tuple("meeting_format", "Video"),
                        org.assertj.core.groups.Tuple.tuple("preferred_date", "2026-10-22"),
                        org.assertj.core.groups.Tuple.tuple(
                                "parent_concerns", "Focus on reading fluency and testing accommodations."),
                        org.assertj.core.groups.Tuple.tuple("rights_ack", "Confirmed"));

        // Attempting to re-sign an already-signed form fails with SpedValidationException
        assertThatThrownBy(() -> customFormService.signPortalForm(
                        ds,
                        minorGuardianUserId,
                        new SignSpedPortalFormCommand(
                                minorStudentId,
                                attached.id(),
                                "Rosa Vargas",
                                Map.of(
                                        "field_attending_meeting", "no",
                                        "field_meeting_format", "Phone",
                                        "field_parent_concerns", "Changed mind",
                                        "field_rights_ack", "true"))))
                .isInstanceOf(SpedValidationException.class);
    }

    @Test
    void adultStudentTransferOfRightsBlocksGuardianSigningAndAllowsAdultStudent() {
        SpedPlanFormView adultForm = customFormService.attachForm(
                ds,
                caseManagerId,
                new AttachSpedFormCommand(
                        adultStudentId, adultIepPlanId, iepTemplateId, true, "Adult student IEP input", Map.of()));
        assertThat(adultForm.status()).isEqualTo("awaiting_family");

        Map<String, String> validAnswers = Map.of(
                "field_attending_meeting", "yes",
                "field_meeting_format", "In-Person",
                "field_parent_concerns", "Preparing for college transition accommodations.",
                "field_rights_ack", "true");

        // Guardian (even with FERPA viewing waiver, NO court guardianship) is BLOCKED from signing
        assertThatThrownBy(() -> customFormService.signPortalForm(
                        ds,
                        adultGuardianUserId,
                        new SignSpedPortalFormCommand(adultStudentId, adultForm.id(), "Marek Kowalski", validAnswers)))
                .isInstanceOf(SpedAccessDeniedException.class);

        // Adult student views and signs with signerRole = "adult_student"
        List<SpedPlanFormView> studentPortalForms =
                customFormService.listPortalFormsForStudent(ds, adultStudentUserId, adultStudentId);
        assertThat(studentPortalForms).extracting(SpedPlanFormView::id).contains(adultForm.id());

        SpedPlanFormView signed = customFormService.signPortalForm(
                ds,
                adultStudentUserId,
                new SignSpedPortalFormCommand(adultStudentId, adultForm.id(), "Elena Kowalski", validAnswers));

        assertThat(signed.status()).isEqualTo("signed");
        assertThat(signed.isSigned()).isTrue();
        assertThat(signed.signerRole()).isEqualTo("adult_student");
        assertThat(signed.signedByName()).isEqualTo("Elena Kowalski");
        assertThat(signed.contentSha256()).matches("^[0-9a-f]{64}$");
    }

    @Test
    void noContactGuardianIsBlockedFromListingAndSigningPortalForms() {
        SpedPlanFormView sharedForm = customFormService.attachForm(
                ds,
                caseManagerId,
                new AttachSpedFormCommand(
                        minorStudentId, minorIepPlanId, iepTemplateId, true, "No-contact test form", Map.of()));

        assertThatThrownBy(() -> customFormService.listPortalFormsForStudent(
                        ds, noContactGuardianUserId, minorStudentId))
                .isInstanceOf(SpedAccessDeniedException.class);

        assertThatThrownBy(() -> customFormService.signPortalForm(
                        ds,
                        noContactGuardianUserId,
                        new SignSpedPortalFormCommand(
                                minorStudentId,
                                sharedForm.id(),
                                "Restricted Parent",
                                Map.of(
                                        "field_attending_meeting", "yes",
                                        "field_meeting_format", "Phone",
                                        "field_parent_concerns", "Blocked attempt",
                                        "field_rights_ack", "true"))))
                .isInstanceOf(SpedAccessDeniedException.class);
    }

    // ---- Test Fixture Helpers --------------------------------------------------------------------------

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = insert(jdbc, "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + displayName + "', N'active')");
        long roleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?")
                .param(roleKey)
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                .params(userId, roleId, schoolId)
                .update();
        return userId;
    }

    private static long createEnrolledStudent(
            JdbcClient jdbc, long schoolId, String sisId, String first, String last, LocalDate dob, String grade) {
        String uic = "99" + sisId.replaceAll("[^0-9]", "") + "0001";
        long sid = insert(jdbc, """
                INSERT INTO dbo.students (
                    school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status
                )
                VALUES (%d, N'%s', N'%s', N'%s', N'%s', N'%s', '%s', N'%s', N'active')
                """.formatted(schoolId, sisId, uic, uic, first, last, dob, grade));
        jdbc.sql("""
                INSERT INTO dbo.enrollments (
                    student_id, school_id, school_year_id, grade_level, is_primary, enrollment_role, fte, start_date, status
                )
                VALUES (?, ?, ?, ?, 1, N'home', 1.00, '2026-08-25', N'active')
                """).params(sid, schoolId, yearId, grade).update();
        return sid;
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
