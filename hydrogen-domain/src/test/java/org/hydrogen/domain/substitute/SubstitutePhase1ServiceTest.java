package org.hydrogen.domain.substitute;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Date;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.attendance.DailyAttendanceRollupService;
import org.hydrogen.domain.auth.AuthSecrets;
import org.hydrogen.domain.scheduling.SchedulingClock;
import org.hydrogen.domain.substitute.SubstituteModels.AssignmentRequest;
import org.hydrogen.domain.substitute.SubstituteModels.AssignmentResult;
import org.hydrogen.domain.substitute.SubstituteModels.IssuedPass;
import org.hydrogen.domain.substitute.SubstituteModels.PassState;
import org.hydrogen.domain.substitute.SubstituteModels.RedeemOutcome;
import org.hydrogen.domain.substitute.SubstituteModels.RollCallResult;
import org.hydrogen.domain.substitute.SubstituteModels.SectionSheet;
import org.hydrogen.domain.substitute.SubstituteModels.SubstituteActor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for V024 / V025, Phase 1 of the Substitute Console and Coverage Desk:
 * <ul>
 *   <li>a Day Pass stores ONLY keyed HMAC hashes (no plaintext in the table or the audit log), redeems from the code
 *       or the QR token, locks after five wrong guesses, re-issue revokes the earlier pass, and live validation ends a
 *       session on revocation, on a second device, and when the module is switched off;</li>
 *   <li>rostered and internal coverage syncs date-bounded {@code substitute} rows into {@code section_teachers}
 *       (non-contiguous dates succeed, overlaps are refused, a cancellation never touches a {@code primary} row);</li>
 *   <li>roll-call writes {@code source = 'substitute'} with the substitute's own attribution (never the absent
 *       teacher), preserves {@code clerk_locked} marks, and a clerk can confirm the sheet;</li>
 *   <li>the console shows life-safety chips and a neutral "In Clinic" time with no clinical notes, and gates
 *       accommodations for Day Passes on the setting;</li>
 *   <li>RBAC, and {@code sis_query} isolation (DENY on base tables, scoped reporting views).</li>
 * </ul>
 */
class SubstitutePhase1ServiceTest {

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static SubstituteAccessService access;
    private static SubstituteDayPassService passes;
    private static SubstituteCoverageService coverage;
    private static SubstituteConsoleService console;

    private static long district;
    private static long schoolA;
    private static long year;
    private static long course;
    private static long schoolAdmin;
    private static long clerk;
    private static long absentTeacher;
    private static long internalTeacher;
    private static long subAccount;
    private static LocalDate today;
    private static int sectionCounter;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sub_domain");
        tenant = new TenantDescriptor(
                "sub-a", "Sub A", Set.of("sub-a.test"),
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

        byte[] key = new byte[AuthSecrets.KEY_BYTES];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) (i + 7);
        }
        access = new SubstituteAccessService();
        passes = new SubstituteDayPassService(new AuthSecrets(key), access);
        coverage = new SubstituteCoverageService(access, passes);
        console = new SubstituteConsoleService(access, new DailyAttendanceRollupService());
        today = SchedulingClock.today();

        district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sub-a', N'Sub A')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'Alder High')", "schools");
        year = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-11', 1)", "school_years");
        course = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) VALUES ("
                + district + ", " + schoolA + ", N'ALG1', N'Algebra I')", "courses");

        schoolAdmin = userWithRole("admin@sub.test", "school_admin", schoolA);
        clerk = userWithRole("clerk@sub.test", "attendance_clerk", schoolA);
        absentTeacher = userWithRole("absent@sub.test", "teacher", schoolA);
        internalTeacher = userWithRole("prep@sub.test", "teacher", schoolA);
        subAccount = userWithRole("builder.sub@sub.test", "substitute", schoolA);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    // ---- Day Pass --------------------------------------------------------------------------------------------

    @Test
    void dayPassStoresOnlyHashesRedeemsByCodeAndQrAndIsRevokedLive() {
        long section = coveredSection(absentTeacher);
        AssignmentResult created = coverage.createAssignment(ds, schoolAdmin, dayPass(section, "Jane", "Doe"));
        IssuedPass pass = created.pass();
        assertThat(pass).isNotNull();
        assertThat(pass.code()).matches("[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{8}");
        assertThat(pass.formattedCode()).matches("[A-Z2-9]{4}-[A-Z2-9]{4}");
        assertThat(pass.qrToken()).hasSizeGreaterThanOrEqualTo(43);

        // Zero plaintext at rest: only a 32-byte keyed hash, a non-secret 4-character prefix, and no audit trail of it.
        byte[] codeHash = jdbc.sql("SELECT code_hash FROM dbo.substitute_day_passes WHERE id = ?")
                .param(pass.passId()).query(byte[].class).single();
        byte[] qrHash = jdbc.sql("SELECT qr_token_hash FROM dbo.substitute_day_passes WHERE id = ?")
                .param(pass.passId()).query(byte[].class).single();
        assertThat(codeHash).hasSize(32).isNotEqualTo(pass.code().getBytes());
        assertThat(qrHash).hasSize(32).isNotEqualTo(pass.qrToken().getBytes());
        String prefix = jdbc.sql("SELECT code_prefix FROM dbo.substitute_day_passes WHERE id = ?")
                .param(pass.passId()).query(String.class).single();
        assertThat(prefix).isEqualTo(pass.code().substring(0, 4));
        Integer leaked = jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.record_changes
                        WHERE table_name = N'substitute_day_passes'
                          AND (column_name IN (N'code_hash', N'qr_token_hash', N'active_session_id')
                               OR new_value LIKE ? OR new_value LIKE ?)
                        """)
                .params("%" + pass.code() + "%", "%" + pass.qrToken() + "%")
                .query(Integer.class).single();
        assertThat(leaked).isZero();
        Integer audited = jdbc.sql("SELECT COUNT(*) FROM dbo.record_changes WHERE table_name = N'substitute_day_passes' "
                        + "AND record_id = ? AND actor_user_id = ?")
                .params(pass.passId(), schoolAdmin).query(Integer.class).single();
        assertThat(audited).isGreaterThan(0);

        // The QR confirmation preview shows the school and covered teacher but redeems nothing.
        assertThat(passes.preview(ds, pass.qrToken())).isPresent();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.substitute_day_passes WHERE id = ? AND redeemed_at IS NOT NULL")
                .param(pass.passId()).query(Integer.class).single()).isZero();
        assertThat(passes.preview(ds, "not-a-real-token")).isEmpty();

        // Redeem by a typed code (any case, hyphen optional).
        RedeemOutcome byCode = passes.redeemCode(ds, pass.formattedCode().toLowerCase());
        assertThat(byCode.ok()).isTrue();
        assertThat(byCode.pass().passId()).isEqualTo(pass.passId());
        assertThat(byCode.pass().substituteDisplayName()).isEqualTo("Jane Doe");
        assertThat(byCode.pass().idleTimeoutMinutes()).isEqualTo(120);
        passes.bindSession(ds, pass.passId(), "session-one");
        assertThat(passes.validate(ds, pass.passId(), "session-one").valid()).isTrue();

        // Redeeming on a second device replaces the first device's session.
        RedeemOutcome byQr = passes.redeemQrToken(ds, pass.qrToken());
        assertThat(byQr.ok()).isTrue();
        passes.bindSession(ds, pass.passId(), "session-two");
        assertThat(passes.validate(ds, pass.passId(), "session-one")).isEqualTo(PassState.invalid("session_replaced"));
        assertThat(passes.validate(ds, pass.passId(), "session-two").valid()).isTrue();

        // Live revocation ends the session on the very next check; only a desk user may revoke.
        assertThatThrownBy(() -> passes.revoke(ds, absentTeacher, pass.passId(), "manual"))
                .isInstanceOf(SecurityException.class);
        assertThat(passes.revoke(ds, clerk, pass.passId(), "manual")).isTrue();
        assertThat(passes.validate(ds, pass.passId(), "session-two")).isEqualTo(PassState.invalid("revoked"));
        assertThat(passes.redeemCode(ds, pass.code()).ok()).isFalse();
    }

    @Test
    void reissueRevokesThePriorPassAndFiveWrongGuessesLockAPass() {
        long section = coveredSection(absentTeacher);
        AssignmentResult created = coverage.createAssignment(ds, clerk, dayPass(section, "Sam", "Rivera"));
        IssuedPass first = created.pass();
        IssuedPass second = passes.issue(ds, clerk, created.assignmentId());
        assertThat(second.code()).isNotEqualTo(first.code());

        String reason = jdbc.sql("SELECT revoke_reason FROM dbo.substitute_day_passes WHERE id = ?")
                .param(first.passId()).query(String.class).single();
        assertThat(reason).isEqualTo("reissued");
        assertThat(passes.redeemCode(ds, first.code()).ok()).isFalse();

        // Wrong guesses sharing the live pass's prefix are charged to it; the fifth locks it.
        String prefix = second.code().substring(0, 4);
        for (int i = 0; i < SubstituteModels.MAX_FAILED_ATTEMPTS; i++) {
            String wrong = prefix + wrongSuffix(second.code(), i);
            assertThat(passes.redeemCode(ds, wrong).ok()).isFalse();
        }
        RedeemOutcome locked = passes.redeemCode(ds, second.code());
        assertThat(locked.ok()).isFalse();
        assertThat(locked.locked()).isTrue();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.substitute_day_passes WHERE id = ? AND locked_at IS NOT NULL")
                .param(second.passId()).query(Integer.class).single()).isEqualTo(1);

        // A teacher cannot issue passes; the issuing user needs substitutes.issue_pass.
        assertThatThrownBy(() -> passes.issue(ds, absentTeacher, created.assignmentId()))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void disablingTheModuleFailsClosedEverywhere() {
        long section = coveredSection(absentTeacher);
        IssuedPass pass = coverage.createAssignment(ds, schoolAdmin, dayPass(section, "Lee", "Park")).pass();
        passes.bindSession(ds, pass.passId(), "s1");
        assertThat(passes.validate(ds, pass.passId(), "s1").valid()).isTrue();

        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'substitutes'").update();
        try {
            assertThat(passes.validate(ds, pass.passId(), "s1")).isEqualTo(PassState.invalid("module_disabled"));
            assertThat(passes.redeemCode(ds, pass.code()).ok()).isFalse();
            assertThat(access.deskAccess(ds, schoolAdmin).canAny(SubstituteAccessService.PERM_DESK)).isFalse();
            assertThat(console.sections(ds, SubstituteActor.pass(pass.passId(), pass.assignmentId(), "Lee Park"), today))
                    .isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'substitutes'").update();
        }
        assertThat(passes.validate(ds, pass.passId(), "s1").valid()).isTrue();
    }

    // ---- Coverage and section_teachers sync -----------------------------------------------------------------

    @Test
    void rosteredCoverageSyncsDateBoundedSubstituteRowsAndCancelNeverTouchesPrimary() {
        long section = coveredSection(absentTeacher);
        LocalDate monday = today.plusDays(21);
        LocalDate friday = today.plusDays(25);

        AssignmentResult first = coverage.createAssignment(ds, schoolAdmin, rostered("sub_account", subAccount, section, monday, monday));
        assertThat(first.pass()).isNull();
        // Non-contiguous dates for the same substitute on the same section do not collide (the split index).
        AssignmentResult second = coverage.createAssignment(ds, schoolAdmin, rostered("sub_account", subAccount, section, friday, friday));
        assertThat(second.assignmentId()).isNotEqualTo(first.assignmentId());

        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.section_teachers
                        WHERE section_id = ? AND user_id = ? AND teacher_role = N'substitute' AND active = 1
                        """).params(section, subAccount).query(Integer.class).single()).isEqualTo(2);

        // Overlapping coverage of the same section and date is refused.
        assertThatThrownBy(() -> coverage.createAssignment(
                ds, schoolAdmin, rostered("internal_prep", internalTeacher, section, monday, monday)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already has coverage");

        coverage.cancelAssignment(ds, clerk, first.assignmentId());
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.section_teachers
                        WHERE section_id = ? AND user_id = ? AND teacher_role = N'substitute' AND active = 1
                        """).params(section, subAccount).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.section_teachers
                        WHERE section_id = ? AND user_id = ? AND teacher_role = N'primary' AND active = 1
                        """).params(section, absentTeacher).query(Integer.class).single()).isEqualTo(1);

        // Internal prep coverage of a freed date now works; the gradebook opt-in needs substitutes.grant_gradebook.
        assertThatThrownBy(() -> coverage.createAssignment(ds, clerk,
                withGradebook(rostered("internal_prep", internalTeacher, section, monday, monday))))
                .isInstanceOf(SecurityException.class);
        AssignmentResult prep = coverage.createAssignment(ds, schoolAdmin,
                withGradebook(rostered("internal_prep", internalTeacher, section, monday, monday)));
        assertThat(jdbc.sql("SELECT allow_gradebook FROM dbo.substitute_assignments WHERE id = ?")
                .param(prep.assignmentId()).query(Boolean.class).single()).isTrue();

        // A teacher has no desk rights at all.
        assertThatThrownBy(() -> coverage.createAssignment(ds, absentTeacher,
                rostered("sub_account", subAccount, section, today.plusDays(40), today.plusDays(40))))
                .isInstanceOf(SecurityException.class);
        // A Day Pass assignment can never carry gradebook access (also a database CHECK).
        long dayPassAssignment = coverage.createAssignment(ds, schoolAdmin, dayPass(coveredSection(absentTeacher), "Zed", "Ng"))
                .assignmentId();
        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.substitute_assignments SET allow_gradebook = 1 WHERE id = ?")
                .param(dayPassAssignment).update())
                .hasRootCauseInstanceOf(SQLException.class);
    }

    @Test
    void unfilledPlaceholderIsReleasedWhenTheSectionIsCovered() {
        long section = coveredSection(absentTeacher);
        LocalDate day = today.plusDays(30);
        AssignmentResult placeholder = coverage.createAssignment(ds, schoolAdmin, new AssignmentRequest(
                schoolA, absentTeacher, "unfilled", "full_day", null, null, null, null, day, day,
                List.of(section), false, null, null, null));
        var board = coverage.board(ds, schoolAdmin, schoolA, day);
        assertThat(board.uncoveredSections()).isEqualTo(1);

        AssignmentResult filled = coverage.createAssignment(ds, schoolAdmin,
                rostered("sub_account", subAccount, section, day, day));
        assertThat(filled.assignmentId()).isNotEqualTo(placeholder.assignmentId());
        assertThat(coverage.board(ds, schoolAdmin, schoolA, day).uncoveredSections()).isZero();
        assertThat(jdbc.sql("SELECT status FROM dbo.substitute_assignments WHERE id = ?")
                .param(placeholder.assignmentId()).query(String.class).single()).isEqualTo("cancelled");
    }

    // ---- Roll-call and the console ----------------------------------------------------------------------------

    @Test
    void rollCallWritesSubstituteSourceWithOwnAttributionRespectsDeskLockAndClerkConfirms() {
        long section = coveredSection(absentTeacher);
        long maya = enrolled("Maya", "Solis", "Sammy", section, "A-03");
        long liam = enrolled("Liam", "Carter", null, section, "B-01");
        long noah = enrolled("Noah", "Brooks", null, section, "A-04");

        // Life-safety chip, a clinic visit with a secret note, and an accommodation with a disability code.
        jdbc.sql("""
                        INSERT INTO dbo.health_alerts (student_id, school_id, alert_category, severity, chip_label,
                                                       compact_chip_label, action_summary, rescue_med_location)
                        VALUES (?, ?, N'severe_allergy', N'life_threatening', N'Severe Allergy EpiPen', N'Allergy',
                                N'Give the EpiPen and call 911', N'Front pocket of backpack')
                        """).params(maya, schoolA).update();
        jdbc.sql("""
                        INSERT INTO dbo.health_clinic_visits (student_id, school_id, visit_date, checked_in_at,
                                                              chief_complaint_code, assessment_summary)
                        VALUES (?, ?, ?, SYSUTCDATETIME(), N'headache', N'SECRET-CLINIC-NOTE')
                        """).params(noah, schoolA, Date.valueOf(today)).update();
        long plan = insert("INSERT INTO dbo.support_plans (student_id, school_id, plan_type, status, primary_disability_code) "
                + "VALUES (" + liam + ", " + schoolA + ", N'iep', N'active', N'ZZQ9')", "support_plans");
        jdbc.sql("INSERT INTO dbo.plan_accommodations (support_plan_id, category, description) VALUES (?, N'testing', N'Extended time')")
                .param(plan).update();

        // A desk-locked mark the substitute must not change.
        jdbc.sql("""
                        INSERT INTO dbo.attendance_records (student_id, section_id, school_id, attendance_date,
                            attendance_code_id, source, recorded_by_user_id, clerk_locked, locked_by_user_id, locked_at)
                        SELECT ?, ?, ?, ?, id, N'clerk', ?, 1, ?, SYSUTCDATETIME() FROM dbo.attendance_codes WHERE code = N'A'
                        """).params(noah, section, schoolA, Date.valueOf(today), clerk, clerk).update();

        IssuedPass pass = coverage.createAssignment(ds, schoolAdmin, dayPass(section, "Jane", "Doe")).pass();
        SubstituteActor actor = SubstituteActor.pass(pass.passId(), pass.assignmentId(), "Jane Doe");

        SectionSheet sheet = console.sheet(ds, actor, section, today).orElseThrow();
        assertThat(sheet.students()).extracting(s -> s.listName())
                .containsExactly("Brooks, Noah", "Carter, Liam", "Solis, Maya");
        var mayaRow = sheet.students().stream().filter(s -> s.studentId() == maya).findFirst().orElseThrow();
        assertThat(mayaRow.preferredFirstName()).isEqualTo("Sammy");
        assertThat(mayaRow.seat()).isEqualTo("A-03");
        assertThat(mayaRow.chips()).extracting(c -> c.label()).containsExactly("Severe Allergy EpiPen");
        var noahRow = sheet.students().stream().filter(s -> s.studentId() == noah).findFirst().orElseThrow();
        assertThat(noahRow.inClinicSince()).matches("\\d{2}:\\d{2}");
        assertThat(noahRow.deskLocked()).isTrue();
        var liamRow = sheet.students().stream().filter(s -> s.studentId() == liam).findFirst().orElseThrow();
        assertThat(liamRow.accommodations()).extracting(a -> a.description()).containsExactly("Extended time");

        // Minimum necessary: no clinical note, complaint, disability code, or student link ever reaches the model.
        String everything = sheet.toString();
        assertThat(everything).doesNotContain("SECRET-CLINIC-NOTE").doesNotContain("headache").doesNotContain("ZZQ9");

        // Day Passes follow the accommodations setting; the life-safety chip stays.
        jdbc.sql("UPDATE dbo.substitute_district_settings SET day_pass_show_accommodations = 0 WHERE school_id IS NULL").update();
        try {
            SectionSheet hidden = console.sheet(ds, actor, section, today).orElseThrow();
            assertThat(hidden.accommodationsVisible()).isFalse();
            assertThat(hidden.students()).allSatisfy(s -> assertThat(s.accommodations()).isEmpty());
            assertThat(hidden.students().stream().filter(s -> s.studentId() == maya).findFirst().orElseThrow().chips())
                    .hasSize(1);
        } finally {
            jdbc.sql("UPDATE dbo.substitute_district_settings SET day_pass_show_accommodations = 1 WHERE school_id IS NULL").update();
        }

        RollCallResult result = console.submitRollCall(ds, actor, section, today,
                java.util.Map.of(maya, "A", liam, "T"));
        assertThat(result.ok()).as(String.valueOf(result.error())).isTrue();
        assertThat(result.savedCount()).isEqualTo(2);
        assertThat(result.deskLockedPreserved()).isEqualTo(1);
        assertThat(result.submissionId()).isNotNull();

        // Source and attribution: the substitute, never the absent teacher.
        assertThat(markSource(maya, section)).isEqualTo("substitute");
        assertThat(markCode(maya, section)).isEqualTo("A");
        assertThat(markCode(liam, section)).isEqualTo("T");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.attendance_records WHERE student_id = ? AND section_id = ? "
                        + "AND recorded_by_user_id IS NULL").params(maya, section).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT substitute_assignment_id FROM dbo.attendance_records WHERE student_id = ? AND section_id = ?")
                .params(maya, section).query(Long.class).single()).isEqualTo(pass.assignmentId());
        // The desk's locked mark is exactly as the desk left it.
        assertThat(markSource(noah, section)).isEqualTo("clerk");
        assertThat(markCode(noah, section)).isEqualTo("A");

        var submission = jdbc.sql("""
                        SELECT submitted_by_user_id, submitted_by_pass_id, substitute_assignment_id,
                               submitted_by_display_name, clerk_confirmed_at
                        FROM dbo.attendance_submissions WHERE section_id = ? AND attendance_date = ?
                        """)
                .params(section, Date.valueOf(today))
                .query((rs, n) -> new Object[] {
                    rs.getObject("submitted_by_user_id"), rs.getObject("submitted_by_pass_id"),
                    rs.getObject("substitute_assignment_id"), rs.getString("submitted_by_display_name"),
                    rs.getObject("clerk_confirmed_at")})
                .single();
        assertThat(submission[0]).isNull();
        assertThat(((Number) submission[1]).longValue()).isEqualTo(pass.passId());
        assertThat(((Number) submission[2]).longValue()).isEqualTo(pass.assignmentId());
        assertThat(submission[3]).isEqualTo("Jane Doe");
        assertThat(submission[4]).isNull();
        Integer teacherAttributed = jdbc.sql("""
                        SELECT (SELECT COUNT(*) FROM dbo.attendance_records WHERE recorded_by_user_id = ? AND section_id = ?)
                             + (SELECT COUNT(*) FROM dbo.attendance_submissions WHERE submitted_by_user_id = ? AND section_id = ?)
                        """).params(absentTeacher, section, absentTeacher, section).query(Integer.class).single();
        assertThat(teacherAttributed).isZero();

        // The coverage board now shows a sheet to spot-check; only a desk user may confirm it, and once.
        var board = coverage.board(ds, clerk, schoolA, today);
        var row = board.rows().stream().filter(r -> r.assignmentId() == pass.assignmentId()).findFirst().orElseThrow();
        assertThat(row.submittedCount()).isEqualTo(1);
        assertThat(row.needsSpotCheckCount()).isEqualTo(1);
        assertThat(row.hasActivePass()).isTrue();
        assertThatThrownBy(() -> coverage.confirmSubSheet(ds, absentTeacher, row.spotCheckSubmissionId()))
                .isInstanceOf(SecurityException.class);
        assertThat(coverage.confirmSubSheet(ds, clerk, row.spotCheckSubmissionId())).isTrue();
        assertThat(coverage.confirmSubSheet(ds, clerk, row.spotCheckSubmissionId())).isFalse();
        assertThat(jdbc.sql("SELECT clerk_confirmed_by_user_id FROM dbo.attendance_submissions WHERE id = ?")
                .param(row.spotCheckSubmissionId()).query(Long.class).single()).isEqualTo(clerk);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.attendance_records WHERE section_id = ? AND source = N'substitute' "
                        + "AND sub_verified_at IS NOT NULL").param(section).query(Integer.class).single()).isEqualTo(2);

        // A substitute can never work a section they are not covering.
        long otherSection = coveredSection(absentTeacher);
        assertThat(console.sheet(ds, actor, otherSection, today)).isEmpty();
        assertThatThrownBy(() -> console.submitRollCall(ds, actor, otherSection, today, java.util.Map.of()))
                .isInstanceOf(SecurityException.class);
        // A Day Pass only works today.
        assertThat(console.sections(ds, actor, today.minusDays(1))).isEmpty();
    }

    @Test
    void tierTwoSubstituteAccountsAreSubstituteOnlyAndWorkTheirSyncedSections() {
        long section = coveredSection(absentTeacher);
        enrolled("Ivy", "Nguyen", null, section, "C-01");
        coverage.createAssignment(ds, schoolAdmin, rostered("sub_account", subAccount, section, today, today));

        assertThat(access.isSubstituteOnlyAccount(ds, subAccount)).isTrue();
        assertThat(access.isSubstituteOnlyAccount(ds, absentTeacher)).isFalse();
        assertThat(access.isSubstituteOnlyAccount(ds, schoolAdmin)).isFalse();

        SubstituteActor actor = SubstituteActor.user(subAccount, "Building Sub");
        assertThat(console.sections(ds, actor, today)).extracting(s -> s.sectionId()).contains(section);
        RollCallResult result = console.submitRollCall(ds, actor, section, today, java.util.Map.of());
        assertThat(result.ok()).isTrue();
        // Unmarked students become the default Present, attributed to the substitute account.
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM dbo.attendance_records
                        WHERE section_id = ? AND source = N'substitute' AND recorded_by_user_id = ?
                        """).params(section, subAccount).query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT submitted_by_user_id FROM dbo.attendance_submissions WHERE section_id = ? AND attendance_date = ?")
                .params(section, Date.valueOf(today)).query(Long.class).single()).isEqualTo(subAccount);
    }

    // ---- sis_query isolation -------------------------------------------------------------------------------------

    @Test
    void sisQueryIsDeniedOnBaseTablesAndSeesScopedAggregatesOnly() {
        long section = coveredSection(absentTeacher);
        coverage.createAssignment(ds, schoolAdmin, dayPass(section, "Quinn", "Ames"));

        SisQueryRunner runner = new SisQueryRunner();
        for (String table : List.of("substitute_assignments", "substitute_day_passes", "substitute_district_settings",
                "substitute_assignment_sections", "substitute_binders", "substitute_period_notes",
                "substitute_inbound_webhooks", "substitute_import_runs")) {
            assertThatThrownBy(() -> runner.queryAsUser(tenant, clerk, "SELECT * FROM dbo." + table, Duration.ofSeconds(5)))
                    .hasCauseInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(229));
        }

        var clerkRows = runner.queryAsUser(tenant, clerk,
                "SELECT school_id, absent_teachers_count, covered_sections_count FROM reporting.substitute_coverage_v",
                Duration.ofSeconds(5));
        assertThat(clerkRows.rows()).isNotEmpty();
        assertThat(clerkRows.rows()).allSatisfy(r ->
                assertThat(String.valueOf(r.get("school_id"))).isEqualTo(String.valueOf(schoolA)));

        // A teacher holds no substitutes.desk permission: no aggregate rows; and no view exposes a secret column.
        assertThat(runner.queryAsUser(tenant, absentTeacher,
                "SELECT school_id FROM reporting.substitute_coverage_v", Duration.ofSeconds(5)).rows()).isEmpty();
        assertThatThrownBy(() -> runner.queryAsUser(tenant, clerk,
                "SELECT code_hash FROM reporting.substitute_assignments_v", Duration.ofSeconds(5)))
                .hasCauseInstanceOf(SQLException.class);

        // The absent teacher sees their own absence on the assignments view.
        assertThat(runner.queryAsUser(tenant, absentTeacher,
                "SELECT assignment_id FROM reporting.substitute_assignments_v", Duration.ofSeconds(5)).rows()).isNotEmpty();
    }

    @Test
    void migrationSeedsModuleRolePermissionsAndSplitsTheSectionTeacherIndex() {
        assertThat(jdbc.sql("SELECT enabled FROM dbo.district_modules WHERE module_key = N'substitutes'")
                .query(Boolean.class).single()).isTrue();
        var role = jdbc.sql("SELECT reach, scope_rule, assignable_by FROM dbo.roles WHERE role_key = N'substitute' AND built_in = 1")
                .query((rs, n) -> new String[] {rs.getString("reach"), rs.getString("scope_rule"), rs.getString("assignable_by")})
                .single();
        assertThat(role).containsExactly("own_classes", "either", "school_admins");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.permissions WHERE permission_key LIKE N'substitutes.%' "
                        + "OR permission_key LIKE N'todos.substitutes_%'").query(Integer.class).single()).isEqualTo(9);
        assertThat(jdbc.sql("SELECT MIN(sort_order) FROM dbo.permissions WHERE permission_key LIKE N'substitutes.%'")
                .query(Integer.class).single()).isEqualTo(840);
        // The substitute role holds exactly the two baseline classroom-safety permissions plus nothing sensitive.
        assertThat(jdbc.sql("""
                        SELECT rp.permission_key FROM dbo.role_permissions rp JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = N'substitute' ORDER BY rp.permission_key
                        """).query(String.class).list())
                .containsExactly("health.view_safety_alerts", "sped.view_accommodations");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.indexes WHERE name IN "
                        + "(N'ux_section_teachers_active_non_sub', N'ux_section_teachers_active_sub')")
                .query(Integer.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.indexes WHERE name = N'ux_section_teachers_active'")
                .query(Integer.class).single()).isZero();
        // The source check keeps 'health' (V017) and adds 'substitute'.
        String check = jdbc.sql("SELECT definition FROM sys.check_constraints WHERE name = N'ck_attendance_records_source'")
                .query(String.class).single();
        assertThat(check).contains("health").contains("substitute");
    }

    @Test
    void qrCodeIsPureInlineSvgWithNoExternalReferences() {
        String svg = QrSvg.svg("https://district.example/sub/pass/AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcde");
        assertThat(svg).startsWith("<svg").contains("<path").endsWith("</svg>")
                .doesNotContain("href").doesNotContain("http://www.w3.org/1999/xlink").doesNotContain("<image");
        assertThat(SubstituteDayPassService.normalizeCode("k7m4-p9qx")).isEqualTo("K7M4P9QX");
        assertThat(SubstituteDayPassService.normalizeCode("K7M4-P9Q0")).isNull();
        assertThat(SubstituteDayPassService.normalizeCode("short")).isNull();
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private static String wrongSuffix(String realCode, int attempt) {
        String suffix = realCode.substring(4);
        char first = suffix.charAt(0);
        char alt = first == '2' ? '3' : '2';
        // Four characters that can never equal the real suffix: the first character is always different.
        return alt + "ABC".substring(0, 2) + (char) ('D' + attempt);
    }

    private static AssignmentRequest dayPass(long section, String first, String last) {
        return new AssignmentRequest(schoolA, absentTeacher, "day_pass", "full_day", null, first, last, null,
                today, today, List.of(section), false, "edustaff", null, null);
    }

    private static AssignmentRequest rostered(String tier, long user, long section, LocalDate from, LocalDate to) {
        return new AssignmentRequest(schoolA, absentTeacher, tier, "full_day", user, null, null, null,
                from, to, List.of(section), false, null, null, null);
    }

    private static AssignmentRequest withGradebook(AssignmentRequest r) {
        return new AssignmentRequest(r.schoolId(), r.absentTeacherUserId(), r.coverageTier(), r.coverageSpan(),
                r.substituteUserId(), r.substituteFirstName(), r.substituteLastName(), r.substituteEmail(), r.startsOn(),
                r.endsOn(), r.sectionIds(), true, r.externalVendor(), r.externalJobId(), r.deskNotes());
    }

    private static long coveredSection(long teacher) {
        long section = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number) VALUES ("
                + year + ", " + schoolA + ", " + course + ", N'S" + (++sectionCounter) + "')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role) VALUES (?, ?, N'primary')")
                .params(section, teacher).update();
        return section;
    }

    private static long enrolled(String first, String last, String preferred, long section, String seat) {
        long sid = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, preferred_first_name) VALUES ("
                + schoolA + ", N'SUB-" + first + last + "', N'" + first + "', N'" + last + "', N'10', "
                + (preferred == null ? "NULL" : "N'" + preferred + "'") + ")", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(sid, schoolA, year).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, seat_number, status) "
                        + "VALUES (?, ?, '2020-01-01', ?, N'active')")
                .params(sid, section, seat).update();
        return sid;
    }

    private static String markCode(long student, long section) {
        return jdbc.sql("SELECT c.code FROM dbo.attendance_records ar JOIN dbo.attendance_codes c "
                        + "ON c.id = ar.attendance_code_id WHERE ar.student_id = ? AND ar.section_id = ? "
                        + "AND ar.attendance_date = ?")
                .params(student, section, Date.valueOf(today)).query(String.class).single();
    }

    private static String markSource(long student, long section) {
        return jdbc.sql("SELECT source FROM dbo.attendance_records WHERE student_id = ? AND section_id = ? "
                        + "AND attendance_date = ?")
                .params(student, section, Date.valueOf(today)).query(String.class).single();
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + email + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)").param("dbo." + table).query(Long.class).single();
    }
}
