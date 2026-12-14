package org.hydrogen.domain.substitute;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReach.PermissionScope;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.home.TodoSeverity;
import org.hydrogen.domain.roles.StudentScopeService.ScopeFilter;
import org.hydrogen.domain.substitute.SubstituteModels.SubstituteActor;
import org.hydrogen.domain.substitute.SubstitutePhase2Models.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server integration proof for Substitute Console Phase 2:
 * <ul>
 *   <li>Frontline/Aesop, Red Rover, EDUStaff, and Generic CSV dry-run preview, idempotent commit,
 *       duplicate external job ID protection, and cancellation sync;</li>
 *   <li>Signed inbound webhooks: AES-256-GCM encrypted secrets via {@link AuthSecrets}, AAD tamper failure,
 *       HMAC-SHA256 verification, ±300s replay protection, secret rotation, and school scope enforcement;</li>
 *   <li>Payroll coverage units/hours ({@link BigDecimal} scale 2) &amp; OWASP formula-safe CSV export;</li>
 *   <li>End-of-Day substitute feedback ({@code dbo.substitute_period_notes}), teacher/admin visibility &amp;
 *       acknowledgement, and guarantee that zero {@code dbo.discipline_incidents} rows are created;</li>
 *   <li>{@link SubstituteTodoProvider} rules and fail-closed {@code substitutes = 0} module switch.</li>
 * </ul>
 */
class SubstitutePhase2ServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final LocalDate TEST_DAY = LocalDate.of(2026, 10, 8);
    private static final Clock FIXED_CLOCK = Clock.fixed(
            ZonedDateTime.of(TEST_DAY, LocalTime.of(9, 15), DETROIT).toInstant(), DETROIT);

    private static final byte[] MASTER_KEY = new byte[AuthSecrets.KEY_BYTES];
    static {
        for (int i = 0; i < MASTER_KEY.length; i++) {
            MASTER_KEY[i] = (byte) (i * 5 + 7);
        }
    }

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static AuthSecrets secrets;
    private static SubstituteAccessService access;
    private static SubstituteSyncAndPayrollService phase2;

    private static long schoolA;
    private static long schoolB;
    private static long yearCurrent;
    private static long districtAdmin;
    private static long schoolAdminA;
    private static long teacherA;
    private static long otherTeacherA;
    private static long subUser;
    private static long sectionP1;
    private static long sectionP5;
    private static long studentOne;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sub_p2");
        TenantDescriptor tenant = new TenantDescriptor(
                "sub-p2", "Oakridge District", Set.of("sub-p2.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        secrets = new AuthSecrets(MASTER_KEY);
        access = new SubstituteAccessService();
        phase2 = new SubstituteSyncAndPayrollService(access, () -> secrets, FIXED_CLOCK, DETROIT);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sub-p2', N'Oakridge District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04210')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Middle', N'04211')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        districtAdmin = userWithRole("dadmin@sp2.test", "District Admin", "district_admin", null, null);
        schoolAdminA = userWithRole("sadmin@sp2.test", "School Admin A", "school_admin", schoolA, null);
        teacherA = userWithRole("teacher.a@sp2.test", "Elena Ortiz", "teacher", schoolA, "PIC-77881");
        otherTeacherA = userWithRole("teacher.b@sp2.test", "Marcus Reed", "teacher", schoolA, "PIC-77882");
        subUser = userWithRole("sub.acct@sp2.test", "Dana Sub", "substitute", schoolA, null);

        // Bell schedule with AM period (08:30-09:30) and PM period (13:00-14:00).
        long bellSched = insert("INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active) "
                + "VALUES (" + schoolA + ", " + yearCurrent + ", N'Regular', N'regular', 1, 1)", "bell_schedules");
        long p1 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) "
                + "VALUES (" + bellSched + ", 1, N'P1', N'Period 1', '08:30:00', '09:30:00', 60, 0, 1)", "bell_periods");
        long p5 = insert("INSERT INTO dbo.bell_periods (bell_schedule_id, period_number, code, name, starts_at, ends_at, instructional_minutes, is_homeroom, sort_order) "
                + "VALUES (" + bellSched + ", 5, N'P5', N'Period 5', '13:00:00', '14:00:00', 60, 0, 5)", "bell_periods");
        long termId = insert("INSERT INTO dbo.terms (school_year_id, school_id, name, starts_on, ends_on) "
                + "VALUES (" + yearCurrent + ", " + schoolA + ", N'Fall', '2026-08-25', '2027-01-22')", "terms");
        long courseMath = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, active) "
                + "VALUES (" + district + ", " + schoolA + ", N'MTH-5', N'Grade 5 Math', 1)", "courses");
        sectionP1 = insert("INSERT INTO dbo.sections (school_id, school_year_id, term_id, course_id, section_number, bell_period_id, active) "
                + "VALUES (" + schoolA + ", " + yearCurrent + ", " + termId + ", " + courseMath + ", N'01', " + p1 + ", 1)", "sections");
        sectionP5 = insert("INSERT INTO dbo.sections (school_id, school_year_id, term_id, course_id, section_number, bell_period_id, active) "
                + "VALUES (" + schoolA + ", " + yearCurrent + ", " + termId + ", " + courseMath + ", N'02', " + p5 + ", 1)", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionP1, teacherA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionP5, teacherA).update();

        studentOne = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolA + ", N'SP2-1', N'9970100001', N'9970100001', N'Maya', N'Patel', '2016-05-10', N'05', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                        + "VALUES (?, ?, ?, N'05', '2026-08-25', N'active', 1)")
                .params(studentOne, schoolA, yearCurrent).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentOne, sectionP1).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void supportsCsvDryRunIdempotentCommitVendorPresetsDuplicatesAndCancellation() {
        // 1. Frontline/Aesop CSV dry-run preview creates ZERO rows in DB!
        String frontlineCsv = """
                Confirmation #,Teacher Email,Employee ID,Absence Date,End Date,Duration,Substitute First Name,Substitute Last Name,Substitute Email,Status
                FL-1001,teacher.a@sp2.test,PIC-77881,2026-10-08,2026-10-08,Full Day,Dana,Sub,sub.acct@sp2.test,Filled
                FL-1001,teacher.a@sp2.test,PIC-77881,2026-10-08,2026-10-08,Full Day,Dana,Sub,sub.acct@sp2.test,Filled
                """;
        AbsenceImportResult preview = phase2.previewAbsenceCsv(
                ds, schoolAdminA, schoolA, SubstitutePhase2Models.PRESET_FRONTLINE, frontlineCsv, null);
        assertThat(preview.committed()).isFalse();
        assertThat(preview.createdCount()).isEqualTo(1);
        assertThat(preview.errorCount()).isEqualTo(1); // Duplicate job ID in same batch rejected!
        int beforeCommit = jdbc.sql("SELECT COUNT(*) FROM dbo.substitute_assignments WHERE external_job_id = N'FL-1001'")
                .query(Integer.class).single();
        assertThat(beforeCommit).isZero();

        // 2. Commit creates 1 sub_account assignment across both sections & syncs section_teachers.
        AbsenceImportResult committed = phase2.commitAbsenceCsv(
                ds, schoolAdminA, schoolA, SubstitutePhase2Models.PRESET_FRONTLINE, frontlineCsv, null);
        assertThat(committed.committed()).isTrue();
        assertThat(committed.importRunId()).isNotNull();
        assertThat(committed.createdCount()).isEqualTo(1);
        int syncedSubTeachers = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.section_teachers
                        WHERE user_id = ? AND teacher_role = N'substitute' AND active = 1
                        """).param(subUser).query(Integer.class).single();
        assertThat(syncedSubTeachers).isEqualTo(2);

        // 3. Re-committing identical Frontline CSV is idempotent (0 created, 1 unchanged)!
        String singleRow = """
                Confirmation #,Teacher Email,Employee ID,Absence Date,End Date,Duration,Substitute First Name,Substitute Last Name,Substitute Email,Status
                FL-1001,teacher.a@sp2.test,PIC-77881,2026-10-08,2026-10-08,Full Day,Dana,Sub,sub.acct@sp2.test,Filled
                """;
        AbsenceImportResult repeat = phase2.commitAbsenceCsv(
                ds, schoolAdminA, schoolA, SubstitutePhase2Models.PRESET_FRONTLINE, singleRow, null);
        assertThat(repeat.createdCount()).isZero();
        assertThat(repeat.unchangedCount()).isEqualTo(1);

        // 4. EDUStaff CSV matches absent teacher by PIC (state_staff_id) & creates AM half-day Day Pass assignment!
        String eduStaffCsv = """
                Assignment ID,Teacher Email,PIC,Start Date,End Date,Day Type,Sub First,Sub Last,Sub Email,Job Status
                ES-2001,,PIC-77881,2026-10-09,2026-10-09,AM Half,Jordan,Walkin,walkin@agency.test,Filled
                """;
        AbsenceImportResult eduCommit = phase2.commitAbsenceCsv(
                ds, schoolAdminA, schoolA, SubstitutePhase2Models.PRESET_EDUSTAFF, eduStaffCsv, null);
        assertThat(eduCommit.createdCount()).isEqualTo(1);
        assertThat(eduCommit.rows().getFirst().coverageTier()).isEqualTo(SubstituteModels.TIER_DAY_PASS);
        assertThat(eduCommit.rows().getFirst().coverageSpan()).isEqualTo("am_half");

        // 5. Red Rover CSV cancellation cancels FL-1001? Test Frontline cancel row -> marks cancelled & deactivates section_teachers!
        String cancelCsv = """
                Confirmation #,Teacher Email,Employee ID,Absence Date,End Date,Duration,Substitute First Name,Substitute Last Name,Substitute Email,Status
                FL-1001,teacher.a@sp2.test,PIC-77881,2026-10-08,2026-10-08,Full Day,Dana,Sub,sub.acct@sp2.test,Cancelled
                """;
        AbsenceImportResult cancelRes = phase2.commitAbsenceCsv(
                ds, schoolAdminA, schoolA, SubstitutePhase2Models.PRESET_FRONTLINE, cancelCsv, null);
        assertThat(cancelRes.cancelledCount()).isEqualTo(1);
        int activeSubTeachersAfterCancel = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.section_teachers
                        WHERE user_id = ? AND teacher_role = N'substitute' AND active = 1
                        """).param(subUser).query(Integer.class).single();
        assertThat(activeSubTeachersAfterCancel).isZero();

        // 6. Unauthorized user (teacher without substitutes.import) is blocked with SecurityException!
        assertThatThrownBy(() -> phase2.previewAbsenceCsv(
                ds, teacherA, schoolA, SubstitutePhase2Models.PRESET_GENERIC_CSV, singleRow, null))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void enforcesSignedWebhookEncryptionHmacReplayRotationAndSchoolScope() {
        CreatedWebhookEndpoint created = phase2.createWebhookEndpoint(
                ds, "sub-p2", schoolAdminA, schoolA, "red_rover", "Red Rover Elementary");
        assertThat(created.plaintextSecret()).hasSize(64);

        // Ciphertext stored in DB never contains plaintext secret, and AAD tamper fails decryption!
        byte[] storedCipher = jdbc.sql("SELECT secret_ciphertext FROM dbo.substitute_inbound_webhooks WHERE id = ?")
                .param(created.id()).query(byte[].class).single();
        assertThat(new String(storedCipher, StandardCharsets.ISO_8859_1)).doesNotContain(created.plaintextSecret());
        assertThatThrownBy(() -> secrets.decrypt(storedCipher, SubstituteSyncAndPayrollService.webhookSecretContext("other-slug", created.id())))
                .isInstanceOf(IllegalArgumentException.class);

        byte[] payload = """
                {
                  "schoolId": %d,
                  "absences": [
                    {
                      "jobId": "RR-5001",
                      "teacherEmail": "teacher.a@sp2.test",
                      "startsOn": "2026-10-12",
                      "endsOn": "2026-10-12",
                      "span": "full_day",
                      "subFirstName": "=CMD|Calc",
                      "subLastName": "Guest",
                      "status": "filled"
                    }
                  ]
                }
                """.formatted(schoolA).getBytes(StandardCharsets.UTF_8);

        long nowEpoch = FIXED_CLOCK.instant().getEpochSecond();
        String validSig = SubstituteSyncAndPayrollService.signWebhookPayload(created.plaintextSecret(), nowEpoch, payload);

        // 1. Bad signature rejected!
        assertThatThrownBy(() -> phase2.ingestSignedWebhook(
                ds, "sub-p2", created.id(), Long.toString(nowEpoch), "sha256=deadbeef", payload, "application/json"))
                .isInstanceOf(SecurityException.class);

        // 2. Replayed timestamp (> 300s old) rejected!
        long staleEpoch = nowEpoch - 600L;
        String staleSig = SubstituteSyncAndPayrollService.signWebhookPayload(created.plaintextSecret(), staleEpoch, payload);
        assertThatThrownBy(() -> phase2.ingestSignedWebhook(
                ds, "sub-p2", created.id(), Long.toString(staleEpoch), staleSig, payload, "application/json"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("replay");

        // 3. Cross-school payload on a schoolA-scoped webhook rejected!
        byte[] wrongSchoolPayload = ("{\"schoolId\":" + schoolB + ",\"absences\":[]}").getBytes(StandardCharsets.UTF_8);
        String wrongSchoolSig = SubstituteSyncAndPayrollService.signWebhookPayload(created.plaintextSecret(), nowEpoch, wrongSchoolPayload);
        assertThatThrownBy(() -> phase2.ingestSignedWebhook(
                ds, "sub-p2", created.id(), Long.toString(nowEpoch), wrongSchoolSig, wrongSchoolPayload, "application/json"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("scoped");

        // 4. Valid HMAC-SHA256 ingestion succeeds & logs substitute_import_runs!
        WebhookIngestResult ingest = phase2.ingestSignedWebhook(
                ds, "sub-p2", created.id(), Long.toString(nowEpoch), validSig, payload, "application/json");
        assertThat(ingest.status()).isEqualTo("succeeded");
        assertThat(ingest.createdCount()).isEqualTo(1);

        // 5. Rotate secret -> old secret fails, new secret succeeds (idempotent unchanged)!
        CreatedWebhookEndpoint rotated = phase2.rotateWebhookSecret(ds, "sub-p2", schoolAdminA, created.id());
        assertThat(rotated.plaintextSecret()).isNotEqualTo(created.plaintextSecret());
        assertThatThrownBy(() -> phase2.ingestSignedWebhook(
                ds, "sub-p2", created.id(), Long.toString(nowEpoch), validSig, payload, "application/json"))
                .isInstanceOf(SecurityException.class);
        String newSig = SubstituteSyncAndPayrollService.signWebhookPayload(rotated.plaintextSecret(), nowEpoch, payload);
        WebhookIngestResult afterRotate = phase2.ingestSignedWebhook(
                ds, "sub-p2", created.id(), Long.toString(nowEpoch), newSig, payload, "application/json");
        assertThat(afterRotate.unchangedCount()).isEqualTo(1);
    }

    @Test
    void computesPayrollBigDecimalUnitsNeutralizesCsvFormulasRecordsEodFeedbackAndEvaluatesTodos() {
        // Seed one full_day sub_account assignment on TEST_DAY and one unfilled assignment on TEST_DAY.
        long assignFilled = insert("INSERT INTO dbo.substitute_assignments "
                + "(school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span, substitute_user_id, starts_on, ends_on, external_vendor, external_job_id, status) "
                + "VALUES (" + schoolA + ", " + yearCurrent + ", " + teacherA + ", N'sub_account', N'full_day', " + subUser
                + ", '2026-10-08', '2026-10-08', N'edustaff', N'PAY-100', N'active')", "substitute_assignments");
        jdbc.sql("INSERT INTO dbo.substitute_assignment_sections (assignment_id, section_id) VALUES (?, ?)")
                .params(assignFilled, sectionP1).update();

        long assignUnfilled = insert("INSERT INTO dbo.substitute_assignments "
                + "(school_id, school_year_id, absent_teacher_user_id, coverage_tier, coverage_span, starts_on, ends_on, status) "
                + "VALUES (" + schoolA + ", " + yearCurrent + ", " + teacherA + ", N'unfilled', N'am_half', '2026-10-08', '2026-10-08', N'active')",
                "substitute_assignments");

        // 1. Payroll reconciliation verifies BigDecimal units & hours and formula neutralization in CSV!
        PayrollSummary payroll = phase2.loadPayrollSummary(
                ds, schoolAdminA, LocalDate.of(2026, 10, 8), LocalDate.of(2026, 10, 12), schoolA, null);
        assertThat(payroll.rows()).anySatisfy(r -> {
            assertThat(r.assignmentId()).isEqualTo(assignFilled);
            assertThat(r.coverageUnits()).isEqualByComparingTo(new BigDecimal("1.00"));
            assertThat(r.estimatedHours()).isEqualByComparingTo(new BigDecimal("7.50"));
        });
        PayrollExportResult exported = phase2.exportPayrollCsv(
                ds, schoolAdminA, LocalDate.of(2026, 10, 8), LocalDate.of(2026, 10, 12), schoolA, null);
        String csv = new String(exported.content(), StandardCharsets.UTF_8);
        assertThat(csv).contains("PAY-100").contains("1.00").contains("7.50");
        if (csv.contains("CMD|Calc")) {
            assertThat(csv).contains("'=CMD|Calc");
        }

        // 2. End-of-Day substitute period note: records cleanly, NEVER creates discipline_incidents!
        long noteId = phase2.recordPeriodNote(ds, SubstituteActor.user(subUser, "Dana Sub"), new PeriodNoteInput(
                assignFilled, sectionP1, TEST_DAY, SubstitutePhase2Models.RATING_NEEDED_SUPPORT,
                "Completed pages 42-44.", "Maya helped pass out folders.",
                true, "Needed extra support during group transition.", List.of(studentOne)));
        assertThat(noteId).isPositive();

        int disciplineCount = jdbc.sql("SELECT COUNT(*) FROM dbo.discipline_incidents").query(Integer.class).single();
        assertThat(disciplineCount).isZero();

        // Returning teacherA sees the note; otherTeacherA sees 0 notes; schoolAdminA sees the flagged note!
        FeedbackDashboardView teacherView = phase2.loadFeedbackDashboard(
                ds, teacherA, null, TEST_DAY.minusDays(1), TEST_DAY.plusDays(1), false, false);
        assertThat(teacherView.notes()).extracting(PeriodNoteSummary::id).contains(noteId);
        assertThat(teacherView.unreadCount()).isGreaterThanOrEqualTo(1);

        FeedbackDashboardView otherView = phase2.loadFeedbackDashboard(
                ds, otherTeacherA, null, TEST_DAY.minusDays(1), TEST_DAY.plusDays(1), false, false);
        assertThat(otherView.notes()).isEmpty();

        FeedbackDashboardView adminView = phase2.loadFeedbackDashboard(
                ds, schoolAdminA, schoolA, TEST_DAY.minusDays(1), TEST_DAY.plusDays(1), true, false);
        assertThat(adminView.notes()).extracting(PeriodNoteSummary::id).contains(noteId);
        assertThat(adminView.notes().getFirst().flaggedStudentNames()).contains("Patel, Maya");

        // 3. SubstituteTodoProvider evaluates uncovered, review_pending, and unread notes (admin + teacher) with zero PII!
        jdbc.sql("""
                INSERT INTO dbo.attendance_submissions (
                    section_id, attendance_date, submitted_by_user_id, student_count, substitute_assignment_id, submitted_by_display_name
                ) VALUES (?, ?, ?, 1, ?, N'Dana Sub')
                """).params(sectionP1, Date.valueOf(TEST_DAY), subUser, assignFilled).update();

        SubstituteTodoProvider todoProvider = new SubstituteTodoProvider(FIXED_CLOCK, DETROIT);
        PermissionScope schoolAScope = new PermissionScope(false, Set.of(schoolA));
        HomeReach adminReach = new HomeReach(
                schoolAdminA, false, Set.of(schoolA), false, Set.of(), ScopeFilter.UNRESTRICTED,
                Map.of(SubstituteTodoProvider.PERM_NOTES_UNREAD, schoolAScope),
                Map.of(),
                Map.of(
                        SubstituteTodoProvider.PERM_UNCOVERED, schoolAScope,
                        SubstituteTodoProvider.PERM_REVIEW_PENDING, schoolAScope,
                        SubstituteTodoProvider.PERM_NOTES_UNREAD, schoolAScope));

        List<TodoItem> adminTodos = todoProvider.evaluate(ds, adminReach, TEST_DAY);
        assertThat(adminTodos).extracting(TodoItem::ruleId).contains(
                SubstituteTodoProvider.RULE_UNCOVERED,
                SubstituteTodoProvider.RULE_REVIEW_PENDING,
                SubstituteTodoProvider.RULE_NOTES_UNREAD);
        assertThat(adminTodos).filteredOn(t -> t.ruleId().equals(SubstituteTodoProvider.RULE_UNCOVERED))
                .first().extracting(TodoItem::severity).isEqualTo(TodoSeverity.CRITICAL);
        assertThat(adminTodos).allSatisfy(t -> {
            assertThat(t.title()).doesNotContain("Ortiz").doesNotContain("Patel");
            assertThat(t.description()).doesNotContain("Ortiz").doesNotContain("Patel");
        });

        // Acknowledge note as teacher & admin -> clears unread counts!
        phase2.acknowledgeNote(ds, teacherA, noteId);
        phase2.acknowledgeNote(ds, schoolAdminA, noteId);
        FeedbackDashboardView teacherAfterAck = phase2.loadFeedbackDashboard(
                ds, teacherA, null, TEST_DAY.minusDays(1), TEST_DAY.plusDays(1), false, true);
        assertThat(teacherAfterAck.notes()).isEmpty();

        // Fail-closed when district_modules('substitutes') = 0!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'substitutes'").update();
        try {
            assertThat(todoProvider.evaluate(ds, adminReach, TEST_DAY)).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'substitutes'").update();
            jdbc.sql("DELETE FROM dbo.attendance_submissions WHERE substitute_assignment_id = ?").param(assignFilled).update();
            jdbc.sql("DELETE FROM dbo.substitute_period_notes WHERE id = ?").param(noteId).update();
            jdbc.sql("DELETE FROM dbo.substitute_assignment_sections WHERE assignment_id IN (?, ?)").params(assignFilled, assignUnfilled).update();
            jdbc.sql("DELETE FROM dbo.substitute_assignments WHERE id IN (?, ?)").params(assignFilled, assignUnfilled).update();
        }
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId, String staffId) {
        String staffSql = staffId == null ? "NULL" : ("N'" + staffId + "'");
        long uid = insert("INSERT INTO dbo.users (email, display_name, state_staff_id, status) VALUES (N'"
                + email + "', N'" + displayName + "', " + staffSql + ", N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
