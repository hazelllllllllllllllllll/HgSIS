package org.hydrogen.domain.roles;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * What {@link StudentScopeService} does as rows change, on a real SQL Server 2022. The fixed matrix of
 * roles against students lives in the golden vectors; this class checks the moving parts: an enrollment
 * that ends, an assignment that ends, a student who does not exist, and the empty cases.
 */
@Testcontainers
class StudentScopeServiceTest {

    @Container
    static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest");

    private static DataSource ds;
    private static JdbcClient jdbc;
    private static final StudentScopeService SCOPE = new StudentScopeService();

    private static long schoolA;
    private static long schoolB;
    private static long year;
    private static int counter;

    @BeforeAll
    static void migrate() throws Exception {
        ds = RolesTestDb.createMigrated(SQL_SERVER, "scope_service");
        jdbc = RolesTestDb.jdbc(ds);
        long district = RolesTestDb.insertDistrict(jdbc);
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'School A')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'School B')");
        year = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-24', '2027-06-11', 1)");
    }

    @Test
    void aSchoolScopedRegistrarSeesAndEditsOnlyItsOwnSchoolsOpenEnrollments() {
        long registrar = userWithRole("registrar", schoolA);
        long ownStudent = studentEnrolledAt(schoolA, true);
        long otherStudent = studentEnrolledAt(schoolB, true);

        assertThat(SCOPE.canView(ds, registrar, ownStudent)).isTrue();
        assertThat(SCOPE.canEdit(ds, registrar, ownStudent)).isTrue();
        assertThat(SCOPE.canView(ds, registrar, otherStudent)).isFalse();
        assertThat(SCOPE.canEdit(ds, registrar, otherStudent)).isFalse();
        assertThat(SCOPE.visibleStudentIds(ds, registrar)).contains(ownStudent).doesNotContain(otherStudent);
    }

    @Test
    void withdrawingTheStudentTakesAwayAnOpenEnrollmentReachAtOnce() {
        long registrar = userWithRole("registrar", schoolA);
        long student = studentEnrolledAt(schoolA, true);
        assertThat(SCOPE.canView(ds, registrar, student)).isTrue();

        jdbc.sql("UPDATE dbo.enrollments SET end_date = start_date, updated_at = SYSUTCDATETIME() WHERE student_id = ?")
                .param(student).update();

        assertThat(SCOPE.canView(ds, registrar, student)).isFalse();
        assertThat(SCOPE.canEdit(ds, registrar, student)).isFalse();
    }

    @Test
    void endingTheAssignmentTakesAwayTheReach() {
        long registrar = userWithRole("registrar", schoolA);
        long student = studentEnrolledAt(schoolA, true);
        assertThat(SCOPE.canView(ds, registrar, student)).isTrue();

        jdbc.sql("UPDATE dbo.user_role_assignments SET active = 0, ended_at = SYSUTCDATETIME() WHERE user_id = ?")
                .param(registrar).update();

        assertThat(SCOPE.canView(ds, registrar, student)).isFalse();
        assertThat(SCOPE.visibleStudentIds(ds, registrar)).isEmpty();
    }

    @Test
    void aDistrictAdminSeesEveryStudentIncludingOneWithNoEnrollment() {
        long admin = userWithRole("district_admin", null);
        long enrolled = studentEnrolledAt(schoolB, true);
        long unenrolled = studentEnrolledAt(schoolA, null);

        assertThat(SCOPE.canView(ds, admin, enrolled)).isTrue();
        assertThat(SCOPE.canView(ds, admin, unenrolled)).isTrue();
        assertThat(SCOPE.canEdit(ds, admin, unenrolled)).isTrue();
        assertThat(SCOPE.visibleStudentIds(ds, admin)).contains(enrolled, unenrolled);
    }

    @Test
    void reachNoneAndANonexistentStudentAndAnUnknownUserSeeNothing() {
        long staffOnly = userWithCustomRole(RoleReach.NONE, "students.edit_details");
        long student = studentEnrolledAt(schoolA, true);

        assertThat(SCOPE.canView(ds, staffOnly, student)).isFalse();
        assertThat(SCOPE.canEdit(ds, staffOnly, student)).isFalse();
        assertThat(SCOPE.visibleStudentIds(ds, staffOnly)).isEmpty();

        long admin = userWithRole("district_admin", null);
        assertThat(SCOPE.canView(ds, admin, 9_999_999L)).isFalse();
        assertThat(SCOPE.canView(ds, 9_999_999L, student)).isFalse();
        assertThat(SCOPE.visibleStudentIds(ds, 9_999_999L)).isEmpty();
    }

    @Test
    void theNarrowReachesCoverNoOneUntilTheirTablesExist() {
        long student = studentEnrolledAt(schoolA, true);
        for (String role : new String[] {"teacher", "counselor", "case_manager"}) {
            long user = userWithRole(role, schoolA);
            assertThat(SCOPE.canView(ds, user, student)).as(role).isFalse();
            assertThat(SCOPE.visibleStudentIds(ds, user)).as(role).isEmpty();
        }
    }

    // ---- fixtures -----------------------------------------------------------------------------------

    private static long userWithRole(String roleKey, Long school) {
        long user = newUser();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                        + "SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(user, school, roleKey).update();
        return user;
    }

    private static long userWithCustomRole(RoleReach reach, String permission) {
        long user = newUser();
        jdbc.sql("INSERT INTO dbo.roles (role_key, name, reach) VALUES (?, ?, ?)")
                .params("custom_" + counter, "Custom " + counter, reach.dbValue()).update();
        long role = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param("custom_" + counter)
                .query(Long.class).single();
        jdbc.sql("INSERT INTO dbo.role_permissions (role_id, permission_key) VALUES (?, ?)")
                .params(role, permission).update();
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) VALUES (?, ?, ?)")
                .params(user, role, schoolA).update();
        return user;
    }

    private static long newUser() {
        counter++;
        return insert("INSERT INTO dbo.users (email, display_name) VALUES (N'u" + counter + "@example.test', N'User "
                + counter + "')");
    }

    /** {@code open}: true = open enrollment, false = ended, null = no enrollment row. */
    private static long studentEnrolledAt(long school, Boolean open) {
        counter++;
        long student = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) VALUES ("
                + school + ", N'S" + counter + "', N'First', N'Last')");
        if (open != null) {
            LocalDate start = LocalDate.of(2026, 8, 24);
            jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, start_date, end_date, school_year_id) "
                            + "VALUES (?, ?, ?, ?, ?)")
                    .params(student, school, start, open ? null : start.plusDays(10), year).update();
        }
        return student;
    }

    private static long insert(String sql) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)")
                .param(tableOf(sql)).query(Long.class).single();
    }

    private static String tableOf(String insertSql) {
        String after = insertSql.substring(insertSql.indexOf("dbo.") + 4);
        return "dbo." + after.substring(0, after.indexOf(' '));
    }
}
