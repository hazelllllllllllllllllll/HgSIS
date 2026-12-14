package org.hydrogen.domain.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.ApiV1QueryService.EnrollmentApiDto;
import org.hydrogen.domain.api.ApiV1QueryService.Page;
import org.hydrogen.domain.api.ApiV1QueryService.SectionApiDto;
import org.hydrogen.domain.api.ApiV1QueryService.StudentApiDto;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.portals.WhatIfCalculator;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server tests for {@link ApiV1QueryService}: bounded keyset pagination, chunked {@code IN} lists, and
 * student visibility that comes only from {@link StudentScopeService} (a section aide gets no roster bypass).
 */
class PortalApiV1QueryServiceTest {

    private static final int GUARDIAN_CHILDREN = 520; // two IN-list chunks: 500 + 20

    private static String db;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static ApiV1QueryService service;

    private static long schoolA;
    private static long schoolB;
    private static long sectionA;
    private static long sectionB;
    private static long registrarA;
    private static long aideUser;
    private static long guardianUser;
    private static List<Long> studentsAtA;
    private static List<Long> studentsAtB;
    private static long scheduledStudent;

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("m3_apiv1_query");
        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        new HydrogenMigrator().migrateDistrict(new TenantDescriptor(
                "apiv1-query", "ApiV1 Query District", Set.of("apiv1-query.test"),
                SharedSqlServer.jdbcUrl(db), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE), ds);
        jdbc = JdbcClient.create(ds);
        service = new ApiV1QueryService(
                new StudentScopeService(),
                new PortalAccessService(Clock.system(ZoneOffset.UTC), new WhatIfCalculator()));

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'apiv1-query', N'ApiV1 Query District')");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'School A')");
        schoolB = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + district + ", N'School B')");
        long year = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        long course = insert("INSERT INTO dbo.courses (district_id, course_code, title) "
                + "VALUES (" + district + ", N'ENG101', N'English 101')");
        sectionA = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + year + ", " + schoolA + ", " + course + ", N'A1', N'101', 1)");
        sectionB = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, room, active) "
                + "VALUES (" + year + ", " + schoolB + ", " + course + ", N'B1', N'201', 1)");

        registrarA = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'reg@apiv1.test', N'Registrar A')");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'registrar'").params(registrarA, schoolA).update();

        aideUser = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'aide@apiv1.test', N'Section Aide')");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT ?, id, ? FROM dbo.roles WHERE role_key = N'teacher'").params(aideUser, schoolA).update();
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) "
                + "VALUES (?, ?, N'aide', 1)").params(sectionA, aideUser).update();

        studentsAtA = new ArrayList<>();
        studentsAtB = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            studentsAtA.add(newStudent(schoolA, "A-" + i, year));
        }
        for (int i = 1; i <= 2; i++) {
            studentsAtB.add(newStudent(schoolB, "B-" + i, year));
        }
        scheduledStudent = studentsAtA.getFirst();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) "
                + "VALUES (?, ?, '2026-08-25', N'active')").params(scheduledStudent, sectionA).update();

        guardianUser = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'guardian@apiv1.test', N'Big Family')");
        long guardianId = insert("INSERT INTO dbo.guardians (user_id, first_name, last_name, email) "
                + "VALUES (" + guardianUser + ", N'Big', N'Family', N'guardian@apiv1.test')");
        List<Object[]> childRows = new ArrayList<>();
        List<Object[]> linkRows = new ArrayList<>();
        for (int i = 0; i < GUARDIAN_CHILDREN; i++) {
            childRows.add(new Object[] {schoolB, "G-" + i});
        }
        org.springframework.jdbc.core.JdbcTemplate template = new org.springframework.jdbc.core.JdbcTemplate(ds);
        template.batchUpdate("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (?, ?, N'Kid', N'Family', N'5', N'active')", childRows);
        List<Long> childIds = jdbc.sql("SELECT id FROM dbo.students WHERE sis_id LIKE N'G-%' ORDER BY id")
                .query(Long.class).list();
        for (Long childId : childIds) {
            linkRows.add(new Object[] {childId, guardianId});
        }
        template.batchUpdate("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, "
                + "educational_rights, lives_with) VALUES (?, ?, N'Mother', 1, 1)", linkRows);
    }

    @AfterAll
    static void cleanup() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    private static long newStudent(long school, String sisId, long year) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + school + ", N'" + sisId + "', N'Stu', N'" + sisId + "', N'10', N'active')");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, "
                + "is_primary, enrollment_role, fte, status) "
                + "VALUES (?, ?, ?, N'10', '2026-08-25', 1, N'home', 1.00, N'active')")
                .params(id, school, year).update();
        return id;
    }

    private static long insert(String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    @Test
    void studentPagesAreBoundedOrderedAndWalkTheWholeScopeExactlyOnce() {
        Page<StudentApiDto> first = service.listStudents(ds, registrarA, 2, null);
        assertThat(first.data()).hasSize(2);
        assertThat(first.limit()).isEqualTo(2);
        assertThat(first.nextAfterId()).isEqualTo(first.data().getLast().id());

        List<Long> seen = new ArrayList<>();
        Long cursor = null;
        do {
            Page<StudentApiDto> page = service.listStudents(ds, registrarA, 2, cursor);
            page.data().forEach(s -> seen.add(s.id()));
            cursor = page.nextAfterId();
        } while (cursor != null);
        assertThat(seen).containsExactlyElementsOf(studentsAtA); // ordered, complete, no School B student

        assertThat(service.listStudents(ds, registrarA, null, null).limit()).isEqualTo(ApiV1QueryService.DEFAULT_LIMIT);
        assertThat(service.listStudents(ds, registrarA, 5000, null).limit()).isEqualTo(ApiV1QueryService.MAX_LIMIT);
        assertThatThrownBy(() -> service.listStudents(ds, registrarA, 0, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.listStudents(ds, registrarA, 10, -1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enrollmentAndSectionPagesAreBoundedAndScopedToTheRegistrarsSchool() {
        List<Long> studentIds = new ArrayList<>();
        Long cursor = null;
        do {
            Page<EnrollmentApiDto> page = service.listEnrollments(ds, registrarA, 2, cursor);
            assertThat(page.data()).hasSizeLessThanOrEqualTo(2);
            page.data().forEach(e -> studentIds.add(e.studentId()));
            cursor = page.nextAfterId();
        } while (cursor != null);
        assertThat(studentIds).containsExactlyInAnyOrderElementsOf(studentsAtA);

        Page<SectionApiDto> sections = service.listSections(ds, registrarA, 10, null);
        assertThat(sections.data()).extracting(SectionApiDto::id).containsExactly(sectionA);
        assertThat(sections.nextAfterId()).isNull();
        assertThat(service.listSections(ds, registrarA, 10, sectionA).data()).isEmpty();
        assertThat(sectionB).isNotEqualTo(sectionA);
    }

    @Test
    void aSectionAideGetsNoStudentRosterBypassOnlyCentralScopeDecidesStudentVisibility() {
        // Central scope: the teacher role is own_classes, which StudentScopeService does not (yet) resolve to
        // students. The old ad-hoc section_teachers roster query would have shown the aide this student.
        assertThat(service.listStudents(ds, aideUser, null, null).data()).isEmpty();
        assertThat(service.listEnrollments(ds, aideUser, null, null).data()).isEmpty();
        assertThat(service.findStudent(ds, aideUser, scheduledStudent)).isEmpty();

        // Section catalog metadata for the aide's own assignment is still listed (no student data).
        assertThat(service.listSections(ds, aideUser, null, null).data())
                .extracting(SectionApiDto::id).containsExactly(sectionA);

        // The registrar who legitimately reaches the student still sees them.
        assertThat(service.findStudent(ds, registrarA, scheduledStudent)).isPresent();
    }

    @Test
    void aGuardianWithMoreChildrenThanOneInChunkIsPagedAndChunkedWithoutDroppingOrDuplicatingAnyone() {
        List<Long> seen = new ArrayList<>();
        Long cursor = null;
        int pages = 0;
        do {
            Page<StudentApiDto> page = service.listStudents(ds, guardianUser, 200, cursor);
            assertThat(page.data()).hasSizeLessThanOrEqualTo(200);
            page.data().forEach(s -> seen.add(s.id()));
            cursor = page.nextAfterId();
            pages++;
        } while (cursor != null);

        assertThat(pages).isEqualTo(3); // 200 + 200 + 120
        assertThat(seen).hasSize(GUARDIAN_CHILDREN).doesNotHaveDuplicates().isSorted();
        assertThat(service.findStudent(ds, guardianUser, seen.getFirst())).isPresent();
        assertThat(service.findStudent(ds, guardianUser, studentsAtA.getFirst())).isEmpty();
    }
}
