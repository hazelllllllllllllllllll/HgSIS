package org.hydrogen.domain.hallpass;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.hallpass.HallPassModels.*;
import org.hydrogen.domain.portals.PortalAccessService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server 2022 integration tests for Digital Hall Pass ({@code V085}, {@link HallPassService}):
 * <ul>
 *   <li>{@code V085} schema invariants (4 tables, exact numerics, zero CASCADE/SET NULL, zero RLS, dual-seeded
 *       permissions, {@code sis_query} explicit DENY on all 4 base tables, and {@code dbo.record_changes} audit
 *       triggers strictly excluding {@code admin_notes});</li>
 *   <li>Multi-threaded {@link CountDownLatch} concurrency race test enforcing {@code max_concurrent_occupancy = 1}
 *       with strictly 1 {@code ISSUED} and 1 {@code CAP_REACHED};</li>
 *   <li>Bidirectional silent encounter-guard prevention returning {@code TEMPORARILY_UNAVAILABLE} with neutral copy
 *       and zero peer/guard/admin-note leakage;</li>
 *   <li>Instant campus freeze blocking staff and student self-passes until lifted, while preserving hall-sweep return.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HallPassEngineIntegrationTest {

    private static final int SQL_PERMISSION_DENIED = 229;
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(15);
    private static final SisQueryRunner SIS_QUERY = new SisQueryRunner();

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static HallPassAccessService accessService;
    private static HallPassService hallPassService;

    private static long schoolA;
    private static long schoolB;
    private static long sectionA;

    private static long districtAdmin;
    private static long schoolAdmin;
    private static long counselor;
    private static long teacher;
    private static long guardianUser;
    private static long studentPortalUser;

    private static long student1;
    private static long student2;
    private static long student3;
    private static long student4;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("hallpass_eng");
        tenant = new TenantDescriptor(
                "hp-eng",
                "Hall Pass Engine District",
                Set.of("hp-eng.test"),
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

        accessService = new HallPassAccessService();
        hallPassService = new HallPassService(accessService);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'hp-eng', N'Hall Pass Engine District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Northview High', N'06101')", "schools");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Southview Middle', N'06102')", "schools");
        long year = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)", "school_years");

        districtAdmin = userWithRole("dadmin@hp.test", "district_admin", null);
        schoolAdmin = userWithRole("sadmin@hp.test", "school_admin", schoolA);
        counselor = userWithRole("counselor@hp.test", "counselor", schoolA);
        teacher = userWithRole("teacher@hp.test", "teacher", schoolA);

        guardianUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'guardian@hp.test', N'Parent Guard', N'active')",
                "users");
        insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) VALUES ("
                + guardianUser + ", N'Parent', N'Guard', N'guardian@hp.test')", "guardians");

        studentPortalUser = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'student1@hp.test', N'Maya Lin', N'active')",
                "users");

        student1 = studentAt(schoolA, year, "HP-101", "9950100101", "Maya", "Lin");
        student2 = studentAt(schoolA, year, "HP-102", "9950100102", "Jordan", "Vega");
        student3 = studentAt(schoolA, year, "HP-103", "9950100103", "Devon", "Patel");
        student4 = studentAt(schoolA, year, "HP-104", "9950100104", "Avery", "Brooks");

        new PortalAccessService().linkStudentAccount(ds, districtAdmin, student1, studentPortalUser);

        long term = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + year + ", N'Full Year', '2026-08-25', '2027-06-15')", "terms");
        long course = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'ALG1', N'Algebra I', 1.00)", "courses");
        sectionA = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room) VALUES ("
                + year + ", " + term + ", " + schoolA + ", " + course + ", N'01', N'Room 204')", "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA, teacher).update();
        for (long sid : new long[] {student1, student2, student3, student4}) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                    .params(sid, sectionA).update();
        }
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
    void v085SchemaPermissionsSisQueryDenyAndAuditTriggersExcludingAdminNotes() throws SQLException {
        List<String> expectedTables = List.of(
                "hall_pass_destinations",
                "hall_passes",
                "hall_pass_encounter_guards",
                "campus_pass_freezes");

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // 1. All 4 V085 base tables exist.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'hall_pass_destinations',
                          N'hall_passes',
                          N'hall_pass_encounter_guards',
                          N'campus_pass_freezes'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }

            // 2. Exact numeric types only (zero FLOAT/REAL).
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS c
                    JOIN sys.types AS t ON t.user_type_id = c.user_type_id
                    WHERE c.object_id IN (
                        OBJECT_ID(N'dbo.hall_pass_destinations'),
                        OBJECT_ID(N'dbo.hall_passes'),
                        OBJECT_ID(N'dbo.hall_pass_encounter_guards'),
                        OBJECT_ID(N'dbo.campus_pass_freezes')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 3. Zero ON DELETE CASCADE / SET NULL on any FK.
            try (ResultSet rs = st.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.hall_pass_destinations'),
                        OBJECT_ID(N'dbo.hall_passes'),
                        OBJECT_ID(N'dbo.hall_pass_encounter_guards'),
                        OBJECT_ID(N'dbo.campus_pass_freezes')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 4. Zero RLS security policies.
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }

        // 5. Module flag + 5 dual-seeded permissions in both dbo.permissions and dbo.role_permissions.
        assertThat(accessService.isModuleEnabled(ds)).isTrue();
        List<String> permKeys = List.of(
                "hallpass.issue",
                "hallpass.monitor",
                "hallpass.manage_destinations",
                "hallpass.encounter_guards",
                "hallpass.freeze_campus");
        for (String key : permKeys) {
            int inPerms = jdbc.sql("SELECT COUNT(*) FROM dbo.permissions WHERE permission_key = ?")
                    .param(key).query(Integer.class).single();
            int inRolePerms = jdbc.sql("SELECT COUNT(*) FROM dbo.role_permissions WHERE permission_key = ?")
                    .param(key).query(Integer.class).single();
            assertThat(inPerms).as("dbo.permissions contains %s", key).isEqualTo(1);
            assertThat(inRolePerms).as("dbo.role_permissions dual-seeded for %s", key).isGreaterThanOrEqualTo(2);
        }

        // 6. Explicit sis_query DENY (SQL Server error 229) on all 4 base tables.
        for (String table : expectedTables) {
            SisQueryException denied = catchThrowableOfType(
                    () -> SIS_QUERY.queryAsUser(tenant, districtAdmin, "SELECT TOP (1) * FROM dbo." + table, QUERY_TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on dbo.%s", table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL 229 on dbo.%s", table).isEqualTo(SQL_PERMISSION_DENIED);
        }

        // 7. Exercise all 4 tables through HallPassService and verify dbo.record_changes triggers
        //    log actor_user_id and strictly EXCLUDE admin_notes on hall_pass_encounter_guards.
        DestinationOccupancyRow dest = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "LIB-MAIN", "Media Center", "library", 4, 15, true, false, true, 10);
        IssuePassResult issued = hallPassService.issuePass(
                ds, teacher, schoolA, student1, sectionA, null, dest.id(), "teacher");
        assertThat(issued.outcome()).isEqualTo(PassOutcome.ISSUED);
        assertThat(issued.pass().originRoom()).isEqualTo("Room 204");
        hallPassService.markReturned(ds, teacher, issued.pass().id());

        String secretAdminNote = "CONFIDENTIAL-GUARD-NOTE-NEVER-IN-RECORD-CHANGES-9901";
        EncounterGuardRow guard = hallPassService.saveEncounterGuard(
                ds, counselor, schoolA, student4, student3, "safety_separation", secretAdminNote,
                LocalDate.now().minusDays(1), LocalDate.now().plusMonths(3));
        assertThat(guard.studentAId()).isEqualTo(Math.min(student3, student4));
        assertThat(guard.studentBId()).isEqualTo(Math.max(student3, student4));
        hallPassService.deactivateEncounterGuard(ds, counselor, guard.id());

        hallPassService.activateFreeze(ds, schoolAdmin, schoolA, "testing", "State assessment window");
        long freezeId = jdbc.sql("SELECT MAX(id) FROM dbo.campus_pass_freezes WHERE school_id = ?")
                .param(schoolA).query(Long.class).single();
        hallPassService.liftFreeze(ds, schoolAdmin, schoolA);

        try (Connection conn = ds.getConnection()) {
            assertAuditPresent(conn, "hall_pass_destinations", dest.id(), schoolAdmin);
            assertAuditPresent(conn, "hall_passes", issued.pass().id(), teacher);
            assertAuditPresent(conn, "hall_pass_encounter_guards", guard.id(), counselor);
            assertAuditPresent(conn, "campus_pass_freezes", freezeId, schoolAdmin);
        }

        // Verify encounter_guards audit rows include pair IDs and active flag, and NEVER admin_notes.
        List<String> guardAuditCols = jdbc.sql("""
                SELECT DISTINCT column_name
                FROM dbo.record_changes
                WHERE table_name = N'hall_pass_encounter_guards' AND record_id = ?
                """).param(guard.id()).query(String.class).list();
        assertThat(guardAuditCols).contains("student_a_id", "student_b_id", "active", "starts_on");
        assertThat(guardAuditCols).doesNotContain("admin_notes");

        int leakedNotes = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = N'hall_pass_encounter_guards'
                  AND (new_value LIKE N'%NEVER-IN-RECORD-CHANGES%' OR old_value LIKE N'%NEVER-IN-RECORD-CHANGES%')
                """).query(Integer.class).single();
        assertThat(leakedNotes).isZero();

        // 8. Fail-closed kill switch when dbo.district_modules('hall_pass') = 0.
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'hall_pass'").update();
        try {
            assertThat(accessService.isModuleEnabled(ds)).isFalse();
            assertThatThrownBy(() -> hallPassService.issuePass(
                    ds, teacher, schoolA, student1, sectionA, "Room 204", dest.id(), "teacher"))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> hallPassService.listActivePassesForSchool(ds, teacher, schoolA))
                    .isInstanceOf(SecurityException.class);
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'hall_pass'").update();
        }
    }

    @Test
    @Order(2)
    void concurrentPassIssuanceEnforcesOccupancyCapWithZeroOverIssuance() throws Exception {
        DestinationOccupancyRow capOneRestroom = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "RR-2N-CAP1", "2nd Floor North Restroom", "restroom", 1, 7, true, false, true, 20);

        // Two threads simultaneously race for max_concurrent_occupancy = 1 -> strictly 1 ISSUED + 1 CAP_REACHED.
        CountDownLatch ready2 = new CountDownLatch(2);
        CountDownLatch go2 = new CountDownLatch(1);
        List<IssuePassResult> results2 = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<IssuePassResult> f1 = pool.submit(() -> {
                ready2.countDown();
                assertThat(go2.await(15, TimeUnit.SECONDS)).isTrue();
                return hallPassService.issuePass(
                        ds, teacher, schoolA, student1, sectionA, "Room 204", capOneRestroom.id(), "teacher");
            });
            Future<IssuePassResult> f2 = pool.submit(() -> {
                ready2.countDown();
                assertThat(go2.await(15, TimeUnit.SECONDS)).isTrue();
                return hallPassService.issuePass(
                        ds, teacher, schoolA, student2, sectionA, "Room 204", capOneRestroom.id(), "teacher");
            });
            assertThat(ready2.await(15, TimeUnit.SECONDS)).isTrue();
            go2.countDown();
            results2.add(f1.get(30, TimeUnit.SECONDS));
            results2.add(f2.get(30, TimeUnit.SECONDS));
        }

        assertThat(results2).extracting(IssuePassResult::outcome)
                .containsExactlyInAnyOrder(PassOutcome.ISSUED, PassOutcome.CAP_REACHED);
        IssuePassResult winner = results2.stream().filter(IssuePassResult::issued).findFirst().orElseThrow();
        IssuePassResult blocked = results2.stream().filter(r -> !r.issued()).findFirst().orElseThrow();
        assertThat(winner.pass()).isNotNull();
        assertThat(blocked.pass()).isNull();

        int dbActiveCount = jdbc.sql("""
                SELECT COUNT(*)
                FROM dbo.hall_passes
                WHERE destination_id = ? AND status IN (N'active', N'overdue')
                """).param(capOneRestroom.id()).query(Integer.class).single();
        assertThat(dbActiveCount).isEqualTo(1);

        // Issuing a second pass for the student who already won returns ALREADY_OUT (even to another open destination).
        DestinationOccupancyRow waterFountain = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "WATER-2N", "2nd Floor Water Station", "water", 2, 5, true, false, true, 30);
        IssuePassResult alreadyOut = hallPassService.issuePass(
                ds, teacher, schoolA, winner.pass().studentId(), sectionA, "Room 204", waterFountain.id(), "teacher");
        assertThat(alreadyOut.outcome()).isEqualTo(PassOutcome.ALREADY_OUT);
        assertThat(alreadyOut.pass()).isNull();

        // Returning the winning pass immediately frees occupancy so the previously blocked student can go.
        hallPassService.markReturned(ds, teacher, winner.pass().id());
        long loserStudentId = winner.pass().studentId() == student1 ? student2 : student1;
        IssuePassResult retryWinner = hallPassService.issuePass(
                ds, teacher, schoolA, loserStudentId, sectionA, "Room 204", capOneRestroom.id(), "teacher");
        assertThat(retryWinner.outcome()).isEqualTo(PassOutcome.ISSUED);
        hallPassService.cancelPass(ds, teacher, retryWinner.pass().id(), "Student decided to stay");
        assertThat(hallPassService.findActivePassForStudent(ds, loserStudentId)).isEmpty();

        // Four-thread race against max_concurrent_occupancy = 2 -> strictly 2 ISSUED + 2 CAP_REACHED.
        CountDownLatch ready4 = new CountDownLatch(4);
        CountDownLatch go4 = new CountDownLatch(1);
        long[] fourStudents = {student1, student2, student3, student4};
        List<IssuePassResult> results4 = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<IssuePassResult>> futures = new ArrayList<>();
            for (long sid : fourStudents) {
                futures.add(pool.submit(() -> {
                    ready4.countDown();
                    assertThat(go4.await(15, TimeUnit.SECONDS)).isTrue();
                    return hallPassService.issuePass(
                            ds, teacher, schoolA, sid, sectionA, "Room 204", waterFountain.id(), "teacher");
                }));
            }
            assertThat(ready4.await(15, TimeUnit.SECONDS)).isTrue();
            go4.countDown();
            for (Future<IssuePassResult> f : futures) {
                results4.add(f.get(30, TimeUnit.SECONDS));
            }
        }
        assertThat(results4).extracting(IssuePassResult::outcome).containsExactlyInAnyOrder(
                PassOutcome.ISSUED, PassOutcome.ISSUED, PassOutcome.CAP_REACHED, PassOutcome.CAP_REACHED);

        for (IssuePassResult r : results4) {
            if (r.issued()) {
                hallPassService.markReturned(ds, teacher, r.pass().id());
            }
        }
    }

    @Test
    @Order(3)
    void bidirectionalSilentEncounterGuardBlocksCoPassWithoutLeakingGuardOrPeer() {
        DestinationOccupancyRow destA = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "RR-EAST", "East Wing Restroom", "restroom", 5, 8, true, false, true, 40);
        DestinationOccupancyRow destB = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "MAIN-DESK", "Main Reception Desk", "main_desk", 5, 10, true, false, true, 45);

        // Teacher cannot view or manage confidential encounter guards.
        assertThatThrownBy(() -> hallPassService.listEncounterGuards(ds, teacher, schoolA))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> hallPassService.saveEncounterGuard(
                ds, teacher, schoolA, student1, student2, "safety_separation", "No access", LocalDate.now(), null))
                .isInstanceOf(SecurityException.class);

        // School admin creates guard in reversed order (student2, student1) to verify canonicalization.
        String secretNotes = "Administrative separation agreement #4482";
        EncounterGuardRow guard = hallPassService.saveEncounterGuard(
                ds, schoolAdmin, schoolA, student2, student1, "safety_separation", secretNotes,
                LocalDate.now().minusDays(1), null);
        assertThat(guard.studentAId()).isEqualTo(Math.min(student1, student2));
        assertThat(guard.studentBId()).isEqualTo(Math.max(student1, student2));
        assertThat(hallPassService.listEncounterGuards(ds, schoolAdmin, schoolA))
                .extracting(EncounterGuardRow::id).contains(guard.id());

        // Direction 1: student1 goes to East Wing Restroom -> student2 is silently blocked even for a DIFFERENT destination.
        IssuePassResult s1Out = hallPassService.issuePass(
                ds, teacher, schoolA, student1, sectionA, "Room 204", destA.id(), "teacher");
        assertThat(s1Out.outcome()).isEqualTo(PassOutcome.ISSUED);

        IssuePassResult s2Blocked = hallPassService.issuePass(
                ds, teacher, schoolA, student2, sectionA, "Room 204", destB.id(), "teacher");
        assertSilentNeutralRejection(s2Blocked, "Maya", "Lin", "HP-101", "East Wing Restroom", secretNotes);

        // An unguarded third student (student3) is NOT blocked while student1 is out.
        IssuePassResult s3Out = hallPassService.issuePass(
                ds, teacher, schoolA, student3, sectionA, "Room 204", destB.id(), "teacher");
        assertThat(s3Out.outcome()).isEqualTo(PassOutcome.ISSUED);
        hallPassService.markReturned(ds, teacher, s3Out.pass().id());

        // Return student1 -> now student2 can leave.
        hallPassService.markReturned(ds, teacher, s1Out.pass().id());
        IssuePassResult s2Out = hallPassService.issuePass(
                ds, teacher, schoolA, student2, sectionA, "Room 204", destB.id(), "teacher");
        assertThat(s2Out.outcome()).isEqualTo(PassOutcome.ISSUED);

        // Direction 2 (bidirectional): while student2 is out, student1 is silently blocked (both staff and self-pass).
        IssuePassResult s1BlockedStaff = hallPassService.issuePass(
                ds, teacher, schoolA, student1, sectionA, "Room 204", destA.id(), "teacher");
        assertSilentNeutralRejection(s1BlockedStaff, "Jordan", "Vega", "HP-102", "Main Reception Desk", secretNotes);

        IssuePassResult s1BlockedSelf = hallPassService.issueStudentSelfPass(
                ds, studentPortalUser, student1, destA.id(), "Room 204");
        assertSilentNeutralRejection(s1BlockedSelf, "Jordan", "Vega", "HP-102", "Main Reception Desk", secretNotes);

        // Deactivating the guard immediately allows student1 to be issued a pass while student2 is still out.
        hallPassService.deactivateEncounterGuard(ds, schoolAdmin, guard.id());
        IssuePassResult s1AllowedAfterDeactivate = hallPassService.issuePass(
                ds, teacher, schoolA, student1, sectionA, "Room 204", destA.id(), "teacher");
        assertThat(s1AllowedAfterDeactivate.outcome()).isEqualTo(PassOutcome.ISSUED);

        hallPassService.markReturned(ds, teacher, s1AllowedAfterDeactivate.pass().id());
        hallPassService.markReturned(ds, teacher, s2Out.pass().id());
    }

    @Test
    @Order(4)
    void campusFreezeImmediatelyBlocksStaffAndStudentSelfPassesAndAllowsIssuanceAfterLift() {
        DestinationOccupancyRow selfAllowedDest = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "RR-WEST", "West Hall Restroom", "restroom", 4, 8, true, false, true, 50);
        DestinationOccupancyRow staffOnlyDest = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "COUNSEL-1", "Counseling Suite", "counseling", 3, 15, false, false, true, 55);

        // Teacher cannot activate or lift a campus freeze.
        assertThatThrownBy(() -> hallPassService.activateFreeze(ds, teacher, schoolA, "hold", "Unauthorized"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> hallPassService.liftFreeze(ds, teacher, schoolA))
                .isInstanceOf(SecurityException.class);

        // Guardian cannot request a student self-pass.
        assertThatThrownBy(() -> hallPassService.issueStudentSelfPass(
                ds, guardianUser, student1, selfAllowedDest.id(), "Room 204"))
                .isInstanceOf(SecurityException.class);

        // Student cannot self-request a staff-only destination.
        IssuePassResult selfDenied = hallPassService.issueStudentSelfPass(
                ds, studentPortalUser, student1, staffOnlyDest.id(), "Room 204");
        assertThat(selfDenied.outcome()).isEqualTo(PassOutcome.SELF_REQUEST_NOT_ALLOWED);

        // Issue a pass for student2 BEFORE the freeze so we can verify hall-sweep visibility & return during freeze.
        IssuePassResult preFreezePass = hallPassService.issuePass(
                ds, teacher, schoolA, student2, sectionA, "Room 204", selfAllowedDest.id(), "teacher");
        assertThat(preFreezePass.outcome()).isEqualTo(PassOutcome.ISSUED);

        // Activate instant campus freeze.
        CampusFreezeState frozen = hallPassService.activateFreeze(
                ds, schoolAdmin, schoolA, "lockdown", "Exterior perimeter safety hold");
        assertThat(frozen.active()).isTrue();
        assertThat(frozen.freezeKind()).isEqualTo("lockdown");
        assertThat(frozen.reason()).isEqualTo("Exterior perimeter safety hold");
        assertThat(hallPassService.getFreezeState(ds, schoolA).active()).isTrue();
        // Other schools remain unfrozen.
        assertThat(hallPassService.getFreezeState(ds, schoolB).active()).isFalse();

        // Both staff issuance and student self-pass are immediately blocked with CAMPUS_FROZEN.
        IssuePassResult staffFrozen = hallPassService.issuePass(
                ds, teacher, schoolA, student3, sectionA, "Room 204", selfAllowedDest.id(), "teacher");
        assertThat(staffFrozen.outcome()).isEqualTo(PassOutcome.CAMPUS_FROZEN);
        assertThat(staffFrozen.pass()).isNull();

        IssuePassResult selfFrozen = hallPassService.issueStudentSelfPass(
                ds, studentPortalUser, student1, selfAllowedDest.id(), "Room 204");
        assertThat(selfFrozen.outcome()).isEqualTo(PassOutcome.CAMPUS_FROZEN);
        assertThat(selfFrozen.pass()).isNull();

        // Hall-sweep still lists students already in hallways and allows checking them back in during freeze.
        assertThat(hallPassService.listActivePassesForSchool(ds, schoolAdmin, schoolA))
                .extracting(ActivePassView::studentId).contains(student2);
        ActivePassView sweptBack = hallPassService.markReturned(ds, schoolAdmin, preFreezePass.pass().id());
        assertThat(sweptBack.status()).isEqualTo("completed");

        // Lift freeze -> staff and student self-passes immediately resume.
        CampusFreezeState lifted = hallPassService.liftFreeze(ds, schoolAdmin, schoolA);
        assertThat(lifted.active()).isFalse();
        assertThat(hallPassService.getFreezeState(ds, schoolA).active()).isFalse();

        IssuePassResult selfAfterLift = hallPassService.issueStudentSelfPass(
                ds, studentPortalUser, student1, selfAllowedDest.id(), "Room 204");
        assertThat(selfAfterLift.outcome()).isEqualTo(PassOutcome.ISSUED);
        assertThat(selfAfterLift.pass().initiatedByRole()).isEqualTo("student");

        IssuePassResult staffAfterLift = hallPassService.issuePass(
                ds, teacher, schoolA, student3, sectionA, "Room 204", selfAllowedDest.id(), "teacher");
        assertThat(staffAfterLift.outcome()).isEqualTo(PassOutcome.ISSUED);

        hallPassService.markReturned(ds, studentPortalUser, selfAfterLift.pass().id());
        hallPassService.markReturned(ds, teacher, staffAfterLift.pass().id());
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private static void assertSilentNeutralRejection(
            IssuePassResult result,
            String peerFirst,
            String peerLast,
            String peerSisId,
            String peerDestination,
            String secretNotes) {
        assertThat(result.outcome()).isEqualTo(PassOutcome.TEMPORARILY_UNAVAILABLE);
        assertThat(result.pass()).isNull();
        assertThat(result.message()).isEqualTo(HallPassModels.NEUTRAL_UNAVAILABLE_MESSAGE);

        String lower = result.message().toLowerCase(Locale.ROOT);
        assertThat(lower)
                .doesNotContain("guard")
                .doesNotContain("encounter")
                .doesNotContain("conflict")
                .doesNotContain("separation")
                .doesNotContain(peerFirst.toLowerCase(Locale.ROOT))
                .doesNotContain(peerLast.toLowerCase(Locale.ROOT))
                .doesNotContain(peerSisId.toLowerCase(Locale.ROOT))
                .doesNotContain(peerDestination.toLowerCase(Locale.ROOT))
                .doesNotContain(secretNotes.toLowerCase(Locale.ROOT));
    }

    private static void assertAuditPresent(Connection conn, String tableName, long recordId, long expectedActor)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COUNT(*)
                FROM dbo.record_changes
                WHERE table_name = ? AND record_id = ? AND actor_user_id = ?
                """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, expectedActor);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1))
                        .as("record_changes rows for %s#%d by actor %d", tableName, recordId, expectedActor)
                        .isGreaterThanOrEqualTo(1);
            }
        }
    }

    private static int sqlErrorCode(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx) {
                return sqlEx.getErrorCode();
            }
            cur = cur.getCause();
        }
        return -1;
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                        + email + "', N'" + email + "', N'active')",
                "users");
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

    private static long studentAt(long schoolId, long yearId, String sisId, String uic, String first, String last) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                        + first + "', N'" + last + "', '2011-05-14', N'10', N'active')",
                "students");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary)
                VALUES (?, ?, ?, N'10', '2026-08-25', N'active', 1)
                """).params(sid, schoolId, yearId).update();
        return sid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
