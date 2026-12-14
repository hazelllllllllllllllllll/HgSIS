package org.hydrogen.domain.portals;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.portals.PortalAccessService.AccessDecision;
import org.hydrogen.domain.portals.PortalAccessService.AccessStatus;
import org.hydrogen.domain.portals.PortalAccessService.IssuedInvitation;
import org.hydrogen.domain.portals.PortalAccessService.PortalHomeView;
import org.hydrogen.domain.portals.PortalAccessService.StudentPortalView;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server tests for {@link PortalAccessService}:
 * <ul>
 *   <li>FERPA Age-18 Transfer of Rights gate in {@code America/Detroit} (blocks parent on 18th birthday,
 *       unblocks when adult consent granted, re-blocks immediately when consent revoked);</li>
 *   <li>{@code has_portal_access}, {@code can_view_grades}, {@code can_view_attendance}, and
 *       {@code custody_restrictions} (never leaking restricted guardian phones/emails/addresses);</li>
 *   <li>Published-only assignment filtering and zero-DB-write What-If projection.</li>
 * </ul>
 */
class PortalAccessServiceTest {

    private static String db;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    // 2026-12-13 23:30 EST in America/Detroit == 2026-12-14T04:30:00Z in UTC!
    // Proves Age-18 uses America/Detroit (2026-12-13), NOT UTC (2026-12-14).
    private static final Clock DETROIT_CLOCK =
            Clock.fixed(Instant.parse("2026-12-14T04:30:00Z"), PortalAccessService.DISTRICT_ZONE);

    private static long schoolId;
    private static long schoolYearId;
    private static long gradingPeriodId;
    private static long sectionId;
    private static long publishedExamId;
    private static long publishedMissingQuizId;
    private static long unpublishedDraftId;

    private static long staffActorId;
    private static long parentUserId;
    private static long parentGuardianId;
    private static long restrictedCoParentGuardianId;
    private static long otherParentUserId;

    private static long adultStudentId;
    private static long adultStudentUserId;
    private static long almost18StudentId;
    private static long restrictedFlagsStudentId;
    private static long restrictedFlagsLinkId;

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("m3_portal_domain");
        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);

        TenantDescriptor descriptor = new TenantDescriptor(
                "portal-dist", "Portal District", Set.of("portal.test"),
                SharedSqlServer.jdbcUrl(db), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(descriptor, ds);
        jdbc = JdbcClient.create(ds);

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'portal-dist', N'Portal District')");
        schoolId = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Pioneer High')");
        schoolYearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-2027', '2026-08-25', '2027-06-15', 1)");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on, code, is_current) "
                + "VALUES (" + schoolYearId + ", N'Semester 1', '2026-08-25', '2027-01-20', N'S1', 1)");
        gradingPeriodId = insert("INSERT INTO dbo.grading_periods (school_year_id, term_id, code, name, starts_on, ends_on) "
                + "VALUES (" + schoolYearId + ", " + termId + ", N'Q2', N'Quarter 2', '2026-11-01', '2027-01-20')");

        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + districtId + ", " + schoolId + ", N'CHEM1', N'Chemistry')");
        sectionId = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + schoolYearId + ", " + termId + ", " + schoolId + ", " + courseId + ", N'01', N'Lab 204', 1)");

        staffActorId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'registrar@portal.test', N'Riley Registrar')");
        parentUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'parent@portal.test', N'Pat Parent')");
        otherParentUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'stranger@portal.test', N'Sam Stranger')");
        adultStudentUserId = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'alex18@portal.test', N'Alex Adult')");

        parentGuardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email, phone_mobile) "
                + "VALUES (" + parentUserId + ", N'Pat', N'Parent', N'parent@portal.test', N'734-555-0100')");
        restrictedCoParentGuardianId = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Confidential', N'CoParent', N'secret.safe@example.test', N'734-555-9999')");
        insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                + "VALUES (" + otherParentUserId + ", N'Sam', N'Stranger', N'stranger@portal.test')");

        // 1) Adult student: born 2008-12-13 -> turns 18 on 2026-12-13 in America/Detroit!
        adultStudentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'STU-18', N'Alex', N'Adult', N'12', '2008-12-13', N'active')");
        // 2) Minor student: born 2008-12-14 -> still 17 in America/Detroit on 2026-12-13 (even though UTC is already 2026-12-14)!
        almost18StudentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'STU-17', N'Jamie', N'AlmostEighteen', N'12', '2008-12-14', N'active')");
        // 3) Minor student with granular link flags & custody restriction tests
        restrictedFlagsStudentId = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, birth_date, status) "
                + "VALUES (" + schoolId + ", N'STU-FLG', N'Morgan', N'Flags', N'10', '2010-05-20', N'active')");

        for (long sid : new long[] {adultStudentId, almost18StudentId, restrictedFlagsStudentId}) {
            jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, is_primary, enrollment_role, fte, status) "
                    + "VALUES (?, ?, ?, N'12', '2026-08-25', 1, N'home', 1.00, N'active')")
                    .params(sid, schoolId, schoolYearId).update();
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, sectionId).update();
        }

        // Link parentGuardianId to all 3 students; link restrictedCoParentGuardianId (with custody_restricted) to adultStudentId
        insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                + "VALUES (" + adultStudentId + ", " + parentGuardianId + ", N'Mother', 1, 1)");
        insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with, flags_json) "
                + "VALUES (" + adultStudentId + ", " + restrictedCoParentGuardianId
                + ", N'Father', 0, 0, N'[\"custody_restricted\",\"no_contact\"]')");
        insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                + "VALUES (" + almost18StudentId + ", " + parentGuardianId + ", N'Mother', 1, 1)");
        restrictedFlagsLinkId = insert("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, educational_rights, lives_with) "
                + "VALUES (" + restrictedFlagsStudentId + ", " + parentGuardianId + ", N'Mother', 1, 1)");

        // Confidential household on adultStudentId belonging to restrictedCoParentGuardianId
        long secretHousehold = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'999 Confidential Safe House Ln', N'Ann Arbor', N'MI', N'48104')");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)").params(secretHousehold, adultStudentId).update();
        jdbc.sql("INSERT INTO dbo.household_members (household_id, guardian_id) VALUES (?, ?)").params(secretHousehold, restrictedCoParentGuardianId).update();

        // Gradebook categories + 2 published assignments + 1 UNPUBLISHED draft assignment
        long catId = insert("INSERT INTO dbo.assignment_categories (section_id, name, weight_percent) "
                + "VALUES (" + sectionId + ", N'Labs & Exams', 100.000)");
        publishedExamId = insert("INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, published) "
                + "VALUES (" + sectionId + ", " + gradingPeriodId + ", " + catId + ", N'Stoichiometry Exam', 100.00, 1)");
        publishedMissingQuizId = insert("INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, published) "
                + "VALUES (" + sectionId + ", " + gradingPeriodId + ", " + catId + ", N'Molarity Lab', 50.00, 1)");
        unpublishedDraftId = insert("INSERT INTO dbo.assignments (section_id, grading_period_id, category_id, title, points_possible, published) "
                + "VALUES (" + sectionId + ", " + gradingPeriodId + ", " + catId + ", N'UNPUBLISHED_FINAL_DRAFT', 200.00, 0)");

        for (long sid : new long[] {adultStudentId, almost18StudentId, restrictedFlagsStudentId}) {
            jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, 85.00, N'scored')")
                    .params(publishedExamId, sid).update();
            jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, NULL, N'missing')")
                    .params(publishedMissingQuizId, sid).update();
            jdbc.sql("INSERT INTO dbo.gradebook_scores (assignment_id, student_id, raw_score, status_code) VALUES (?, ?, 0.00, N'scored')")
                    .params(unpublishedDraftId, sid).update();
            jdbc.sql("INSERT INTO dbo.daily_attendances (student_id, home_school_id, attendance_date, daily_status, minutes_present, minutes_scheduled, attendance_ratio) "
                    + "VALUES (?, ?, '2026-12-11', N'present', 360, 360, 1.0000)")
                    .params(sid, schoolId).update();
        }
    }

    @AfterAll
    static void cleanup() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void age18GateInDetroitZoneBlocksParentUntilAdultConsentIsGrantedAndRevokingImmediatelyReBlocks() {
        PortalAccessService service = new PortalAccessService(DETROIT_CLOCK, new WhatIfCalculator());
        service.linkStudentAccount(ds, staffActorId, adultStudentId, adultStudentUserId);

        // 1) Student born 2008-12-14 is still 17 in America/Detroit at 23:30 EST (even though UTC is 2026-12-14) -> ALLOWED!
        AccessDecision minorDecision = service.authorizeStudentAccess(ds, parentUserId, almost18StudentId);
        assertThat(minorDecision.allowed()).isTrue();
        assertThat(minorDecision.adultStudent()).isFalse();

        // 2) Student born 2008-12-13 is 18 today in America/Detroit -> parent AUTOMATICALLY BLOCKED!
        AccessDecision blocked = service.authorizeStudentAccess(ds, parentUserId, adultStudentId);
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.status()).isEqualTo(AccessStatus.AGE_18_CONSENT_REQUIRED);
        assertThat(service.loadStudentPortalView(ds, parentUserId, adultStudentId, null, Map.of())).isEmpty();

        // Portal home lists the 18+ student in locked state without grade/attendance permissions.
        PortalHomeView homeBefore = service.resolvePortalHome(ds, parentUserId);
        assertThat(homeBefore.linkedStudents())
                .filteredOn(c -> c.studentId() == adultStudentId)
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.allowed()).isFalse();
                    assertThat(c.accessStatus()).isEqualTo(AccessStatus.AGE_18_CONSENT_REQUIRED);
                    assertThat(c.canViewGrades()).isFalse();
                    assertThat(c.canViewAttendance()).isFalse();
                    // A locked card is minimal: no SIS id, grade level, or school.
                    assertThat(c.sisId()).isNull();
                    assertThat(c.gradeLevel()).isNull();
                    assertThat(c.schoolName()).isNull();
                    assertThat(c.displayName()).isNotBlank();
                });

        // Under-18 student cannot grant adult student_consent.
        assertThatThrownBy(() -> service.grantAdultFerpaConsent(
                ds, staffActorId, almost18StudentId, parentGuardianId, "student_consent", null, null))
                .isInstanceOf(IllegalStateException.class);

        // 3) Adult student themselves can view their own portal and sees restricted co-parent contact REDACTED!
        StudentPortalView selfView = service.loadStudentPortalView(ds, adultStudentUserId, adultStudentId, null, Map.of())
                .orElseThrow();
        assertThat(selfView.safeHouseholdAddress()).isNull(); // blocked by custody restriction on household
        assertThat(selfView.guardianConsents())
                .filteredOn(g -> g.guardianId() == restrictedCoParentGuardianId)
                .singleElement()
                .satisfies(g -> {
                    assertThat(g.custodyRestricted()).isTrue();
                    assertThat(g.safeEmail()).isNull();
                    assertThat(g.safePhone()).isNull();
                });

        // 4) Adult student grants FERPA adult consent -> parent is immediately unblocked!
        long waiverId = service.grantAdultFerpaConsent(
                ds, adultStudentUserId, adultStudentId, parentGuardianId, "student_consent", null, "Student approved");
        assertThat(waiverId).isPositive();

        AccessDecision unblocked = service.authorizeStudentAccess(ds, parentUserId, adultStudentId);
        assertThat(unblocked.allowed()).isTrue();
        assertThat(unblocked.ferpaAdultConsentGranted()).isTrue();
        Optional<StudentPortalView> parentView = service.loadStudentPortalView(ds, parentUserId, adultStudentId, null, Map.of());
        assertThat(parentView).isPresent();
        // Restricted co-parent address/phone NEVER leaks to parentView!
        assertThat(parentView.get().safeHouseholdAddress()).isNull();
        assertThat(parentView.get().guardianConsents()).isEmpty();

        // Audit trigger recorded actor_user_id on student_ferpa_waivers.
        Long waiverActor = jdbc.sql("SELECT TOP (1) actor_user_id FROM dbo.record_changes WHERE table_name = N'student_ferpa_waivers' AND record_id = ?")
                .param(waiverId).query(Long.class).single();
        assertThat(waiverActor).isEqualTo(adultStudentUserId);

        // 5) Revoking adult consent IMMEDIATELY re-blocks parent!
        int revoked = service.revokeAdultFerpaConsent(ds, adultStudentUserId, adultStudentId, parentGuardianId);
        assertThat(revoked).isEqualTo(1);

        AccessDecision reblocked = service.authorizeStudentAccess(ds, parentUserId, adultStudentId);
        assertThat(reblocked.allowed()).isFalse();
        assertThat(reblocked.status()).isEqualTo(AccessStatus.AGE_18_CONSENT_REQUIRED);
        assertThat(service.loadStudentPortalView(ds, parentUserId, adultStudentId, null, Map.of())).isEmpty();

        // Unlinked stranger guardian gets UNLINKED.
        assertThat(service.authorizeStudentAccess(ds, otherParentUserId, almost18StudentId).status())
                .isEqualTo(AccessStatus.UNLINKED);
    }

    @Test
    void whatIfProjectionPerformsZeroDatabaseWritesExcludesUnpublishedDraftsAndHonorsLinkFlags() {
        PortalAccessService service = new PortalAccessService(DETROIT_CLOCK, new WhatIfCalculator());

        long scoresBefore = jdbc.sql("SELECT COUNT(*) FROM dbo.gradebook_scores").query(Long.class).single();
        long changesBefore = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name IN (N'gradebook_scores', N'term_marks')")
                .query(Long.class).single();

        // Baseline published grade: 85 / (100 + 50) = 56.67% (E); unpublished 0/200 draft MUST be excluded!
        // Hypothetical 47.00 on missing Molarity Lab -> (85 + 47) / 150 = 88.00% (B+)!
        StudentPortalView projected = service.loadStudentPortalView(
                ds,
                parentUserId,
                almost18StudentId,
                sectionId,
                Map.of(publishedMissingQuizId, new BigDecimal("47.00"), unpublishedDraftId, new BigDecimal("200.00")))
                .orElseThrow();

        var section = projected.selectedCourse().orElseThrow();
        assertThat(section.projection().assignments())
                .extracting(a -> a.assignment().title())
                .containsExactly("Stoichiometry Exam", "Molarity Lab")
                .doesNotContain("UNPUBLISHED_FINAL_DRAFT");
        assertThat(section.projection().current().percentage()).isEqualByComparingTo("56.67");
        assertThat(section.projection().current().letterGrade()).isEqualTo("E");
        assertThat(section.projection().projected().percentage()).isEqualByComparingTo("88.00");
        assertThat(section.projection().projected().letterGrade()).isEqualTo("B+");

        // ZERO writes to gradebook_scores or record_changes!
        long scoresAfter = jdbc.sql("SELECT COUNT(*) FROM dbo.gradebook_scores").query(Long.class).single();
        long changesAfter = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name IN (N'gradebook_scores', N'term_marks')")
                .query(Long.class).single();
        String missingStillNull = jdbc.sql("SELECT CONCAT( COALESCE(CAST(raw_score AS NVARCHAR(20)), N'NULL'), ':', status_code ) "
                + "FROM dbo.gradebook_scores WHERE assignment_id = ? AND student_id = ?")
                .params(publishedMissingQuizId, almost18StudentId)
                .query(String.class).single();
        assertThat(scoresAfter).isEqualTo(scoresBefore);
        assertThat(changesAfter).isEqualTo(changesBefore);
        assertThat(missingStillNull).isEqualTo("NULL:missing");

        // Enforce can_view_grades = false -> hides courses while keeping attendance
        try {
            service.updateGuardianPortalFlags(ds, staffActorId, restrictedFlagsLinkId,
                    new GuardianPortalFlags(true, false, true, false));
            StudentPortalView noGrades = service.loadStudentPortalView(
                    ds, parentUserId, restrictedFlagsStudentId, null, Map.of()).orElseThrow();
            assertThat(noGrades.access().canViewGrades()).isFalse();
            assertThat(noGrades.courses()).isEmpty();
            assertThat(noGrades.attendance()).isNotNull();

            // Enforce can_view_attendance = false -> hides attendance while keeping grades
            service.updateGuardianPortalFlags(ds, staffActorId, restrictedFlagsLinkId,
                    new GuardianPortalFlags(true, true, false, false));
            StudentPortalView noAtt = service.loadStudentPortalView(
                    ds, parentUserId, restrictedFlagsStudentId, null, Map.of()).orElseThrow();
            assertThat(noAtt.access().canViewAttendance()).isFalse();
            assertThat(noAtt.attendance()).isNull();
            assertThat(noAtt.courses()).hasSize(1);

            // Enforce has_portal_access = false -> blocks access completely
            service.updateGuardianPortalFlags(ds, staffActorId, restrictedFlagsLinkId,
                    new GuardianPortalFlags(false, false, false, true));
            assertThat(service.authorizeStudentAccess(ds, parentUserId, restrictedFlagsStudentId).status())
                    .isEqualTo(AccessStatus.PORTAL_ACCESS_DISABLED);
            assertThat(service.loadStudentPortalView(ds, parentUserId, restrictedFlagsStudentId, null, Map.of())).isEmpty();
        } finally {
            service.updateGuardianPortalFlags(ds, staffActorId, restrictedFlagsLinkId, GuardianPortalFlags.fullAccess());
        }
    }

    @Test
    void guardianInvitationsStoreOnlySha256HashAndClaimSingleUse() {
        PortalAccessService service = new PortalAccessService(DETROIT_CLOCK, new WhatIfCalculator());
        long newGuardianUser = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'invitee@portal.test', N'Ira Invitee')");
        long newGuardian = insert("INSERT INTO dbo.guardians (first_name, last_name, email) VALUES (N'Ira', N'Invitee', N'invitee@portal.test')");

        IssuedInvitation issued = service.issueGuardianInvitation(
                ds, staffActorId, almost18StudentId, newGuardian, schoolId, "invitee@portal.test");

        String storedHash = jdbc.sql("SELECT token_hash FROM dbo.guardian_invitations WHERE id = ?")
                .param(issued.invitationId()).query(String.class).single();
        assertThat(storedHash).isEqualTo(issued.tokenHash()).isNotEqualTo(issued.rawToken());

        assertThat(service.claimGuardianInvitation(ds, issued.rawToken(), newGuardianUser)).isTrue();
        // Second claim of same token fails closed.
        assertThat(service.claimGuardianInvitation(ds, issued.rawToken(), newGuardianUser)).isFalse();
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }
}
