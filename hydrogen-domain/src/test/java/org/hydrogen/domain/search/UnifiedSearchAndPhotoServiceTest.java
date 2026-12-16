package org.hydrogen.domain.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.enrollment.ScreenMatch;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.search.UnifiedSearchModels.ClassSearchHit;
import org.hydrogen.domain.search.UnifiedSearchModels.ScreenSearchHit;
import org.hydrogen.domain.search.UnifiedSearchModels.StudentPhotoBinary;
import org.hydrogen.domain.search.UnifiedSearchModels.StudentSearchHit;
import org.hydrogen.domain.search.UnifiedSearchModels.UnifiedSearchResponse;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for {@link StudentPhotoService} and {@link UnifiedSearchService} ({@code V051}).
 */
class UnifiedSearchAndPhotoServiceTest {

    private static final byte[] VALID_PNG = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    };
    private static final byte[] VALID_JPEG = new byte[] {
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
            0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01
    };
    private static final byte[] VALID_WEBP = new byte[] {
            0x52, 0x49, 0x46, 0x46, 0x24, 0x00, 0x00, 0x00,
            0x57, 0x45, 0x42, 0x50, 0x56, 0x50, 0x38, 0x20
    };

    private final StudentScopeService scopeService = new StudentScopeService();
    private final StudentPhotoService photoService = new StudentPhotoService();
    private final UnifiedSearchService searchService = new UnifiedSearchService(scopeService, photoService);

    @Test
    void photoServiceValidatesUploadsReplacesDeletesAndChecksPermissions() {
        String dbName = SharedSqlServer.createDatabase("photo_svc_test");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "photo-svc", "Photo Service Test District");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts").query(Long.class).single();
            long schoolId = createSchool(db, districtId, "Alder Ridge High School");
            long adminId = createUser(db, "admin@photo.test", "Jordan Admin", "active");
            long registrarId = createUser(db, "registrar@photo.test", "Taylor Registrar", "active");
            long teacherId = createUser(db, "teacher@photo.test", "Alex Teacher", "active");
            long inactiveAdminId = createUser(db, "inactive@photo.test", "Casey Inactive", "inactive");

            assignRole(db, adminId, "district_admin", null);
            assignRole(db, registrarId, "registrar", schoolId);
            assignRole(db, teacherId, "teacher", schoolId);
            assignRole(db, inactiveAdminId, "district_admin", null);

            long studentId = createStudent(
                    db, schoolId, "S-9001", "MI-9001001", "Maya", "Lin", "Mimi",
                    LocalDate.of(2010, 5, 14), "10", "active");

            // Permissions
            assertThat(photoService.canManagePhotos(ds, adminId)).isTrue();
            assertThat(photoService.canManagePhotos(ds, registrarId)).isTrue();
            assertThat(photoService.canManagePhotos(ds, teacherId)).isFalse();
            assertThat(photoService.canManagePhotos(ds, inactiveAdminId)).isFalse();
            assertThat(photoService.canManagePhotos(ds, 0L)).isFalse();

            // Validation failures: empty, oversized, SVG, HTML, mismatched MIME
            assertThatThrownBy(() -> photoService.uploadPhoto(ds, adminId, studentId, "image/png", new byte[0], "upload"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> photoService.uploadPhoto(
                    ds, adminId, studentId, "image/jpeg", new byte[UnifiedSearchModels.MAX_PHOTO_BYTES + 1], "upload"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> photoService.uploadPhoto(
                    ds, adminId, studentId, "image/svg+xml",
                    "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".getBytes(StandardCharsets.UTF_8), "upload"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> photoService.uploadPhoto(
                    ds, adminId, studentId, "text/html",
                    "<html><body>not an image</body></html>".getBytes(StandardCharsets.UTF_8), "upload"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> photoService.uploadPhoto(
                    ds, adminId, studentId, "image/png",
                    "<svg>disguised</svg>".getBytes(StandardCharsets.UTF_8), "upload"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> photoService.uploadPhoto(
                    ds, adminId, studentId, "image/jpeg", VALID_PNG, "upload"))
                    .isInstanceOf(IllegalArgumentException.class);

            // Empty initial state
            assertThat(photoService.loadCurrentPhoto(ds, studentId)).isEmpty();
            assertThat(photoService.findStudentIdsWithPhotos(ds, List.of(studentId))).isEmpty();

            // Upload PNG
            StudentPhotoBinary uploadedPng = photoService.uploadPhoto(
                    ds, adminId, studentId, "image/png", VALID_PNG, "upload");
            assertThat(uploadedPng.id()).isPositive();
            assertThat(uploadedPng.studentId()).isEqualTo(studentId);
            assertThat(uploadedPng.contentType()).isEqualTo("image/png");
            assertThat(uploadedPng.bytes()).isEqualTo(VALID_PNG);
            assertThat(uploadedPng.sha256Hex()).hasSize(64);
            assertThat(uploadedPng.uploadedAt()).isNotNull();

            Optional<StudentPhotoBinary> loaded = photoService.loadCurrentPhoto(ds, studentId);
            assertThat(loaded).isPresent();
            assertThat(loaded.get().id()).isEqualTo(uploadedPng.id());
            assertThat(loaded.get().bytes()).isEqualTo(VALID_PNG);
            assertThat(photoService.findStudentIdsWithPhotos(ds, List.of(studentId, 999_999L)))
                    .containsExactly(studentId);

            // Replace with JPEG (deactivates prior row cleanly inside ActorContextConnection)
            StudentPhotoBinary replacedJpeg = photoService.uploadPhoto(
                    ds, registrarId, studentId, "image/jpg", VALID_JPEG, "pspa_import");
            assertThat(replacedJpeg.id()).isGreaterThan(uploadedPng.id());
            assertThat(replacedJpeg.contentType()).isEqualTo("image/jpeg");
            assertThat(photoService.loadCurrentPhoto(ds, studentId).orElseThrow().id()).isEqualTo(replacedJpeg.id());

            Integer totalRows = db.sql("SELECT COUNT(*) FROM dbo.student_photos WHERE student_id = ?")
                    .param(studentId).query(Integer.class).single();
            Integer currentRows = db.sql("SELECT COUNT(*) FROM dbo.student_photos WHERE student_id = ? AND is_current = 1")
                    .param(studentId).query(Integer.class).single();
            assertThat(totalRows).isEqualTo(2);
            assertThat(currentRows).isEqualTo(1);

            // Replace with WebP (null declared content type -> auto-detected from magic bytes)
            StudentPhotoBinary replacedWebp = photoService.uploadPhoto(
                    ds, adminId, studentId, null, VALID_WEBP, "demo_avatar");
            assertThat(replacedWebp.contentType()).isEqualTo("image/webp");

            // Delete current photo
            assertThat(photoService.deleteCurrentPhoto(ds, adminId, studentId)).isTrue();
            assertThat(photoService.deleteCurrentPhoto(ds, adminId, studentId)).isFalse();
            assertThat(photoService.loadCurrentPhoto(ds, studentId)).isEmpty();
            assertThat(photoService.findStudentIdsWithPhotos(ds, List.of(studentId))).isEmpty();

            // Audit log captured actor without photo_bytes
            Long auditCount = db.sql("""
                    SELECT COUNT(*) FROM dbo.record_changes
                    WHERE table_name = N'student_photos' AND actor_user_id IN (?, ?)
                    """).params(adminId, registrarId).query(Long.class).single();
            Long photoBytesAudits = db.sql("""
                    SELECT COUNT(*) FROM dbo.record_changes
                    WHERE table_name = N'student_photos' AND column_name = N'photo_bytes'
                    """).query(Long.class).single();
            assertThat(auditCount).isGreaterThanOrEqualTo(3L);
            assertThat(photoBytesAudits).isZero();
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void unifiedSearchSupportsMultiTokenStudentsScopeIsolationClassesAndScreens() {
        String dbName = SharedSqlServer.createDatabase("unified_search_test");
        try {
            DataSource ds = migrateFreshDistrict(dbName, "search-svc", "Unified Search Test District");
            JdbcClient db = JdbcClient.create(ds);

            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts").query(Long.class).single();
            long highSchoolId = createSchool(db, districtId, "Alder Ridge High School");
            long elemSchoolId = createSchool(db, districtId, "Cedar Creek Elementary");

            long yearId = createSchoolYear(db, "2026-27", true);
            long bsHighId = createBellSchedule(db, highSchoolId, yearId, "High School Bell");
            long hrPeriodId = createBellPeriod(db, bsHighId, 0, "HR", "Homeroom", true, 10);
            long p1PeriodId = createBellPeriod(db, bsHighId, 1, "P1", "Period 1", false, 20);

            long adminId = createUser(db, "admin@search.test", "Jordan DistrictAdmin", "active");
            long highAdminId = createUser(db, "principal@search.test", "Sam HighPrincipal", "active");
            long teacherAId = createUser(db, "teacher.a@search.test", "Elena Rivera", "active");
            long teacherBId = createUser(db, "teacher.b@search.test", "David Kim", "active");

            assignRole(db, adminId, "district_admin", null);
            assignRole(db, highAdminId, "school_admin", highSchoolId);
            assignRole(db, teacherAId, "teacher", highSchoolId);
            assignRole(db, teacherBId, "teacher", elemSchoolId);

            long mayaId = createStudent(
                    db, highSchoolId, "A-1001", "MI-88001122", "Maya", "Lin", "Mimi",
                    LocalDate.of(2010, 5, 14), "10", "active");
            long noahId = createStudent(
                    db, highSchoolId, "A-1002", "MI-88003344", "Noah", "Patel", null,
                    LocalDate.of(2009, 11, 2), "11", "active");
            long liamId = createStudent(
                    db, elemSchoolId, "E-2001", "MI-99005566", "Liam", "Brooks", null,
                    LocalDate.of(2016, 3, 9), "05", "active");

            createOpenEnrollment(db, mayaId, highSchoolId, yearId, "10");
            createOpenEnrollment(db, noahId, highSchoolId, yearId, "11");
            createOpenEnrollment(db, liamId, elemSchoolId, yearId, "05");

            // Upload photo for Maya only
            photoService.uploadPhoto(ds, adminId, mayaId, "image/png", VALID_PNG, "upload");

            // Courses, sections, teachers, and schedules
            long hrCourseId = createCourse(db, districtId, highSchoolId, "HR10", "Grade 10 Homeroom");
            long engCourseId = createCourse(db, districtId, highSchoolId, "ENG101", "English Literature 10");
            long mathCourseId = createCourse(db, districtId, elemSchoolId, "MATH5", "Grade 5 Mathematics");

            long hrSecId = createSection(db, yearId, highSchoolId, hrCourseId, "01", hrPeriodId, "204", true);
            long engSecId = createSection(db, yearId, highSchoolId, engCourseId, "02", p1PeriodId, "212", false);
            long mathSecId = createSection(db, yearId, elemSchoolId, mathCourseId, "01", null, "105", false);

            assignTeacher(db, hrSecId, teacherAId, "primary");
            assignTeacher(db, engSecId, teacherAId, "primary");
            assignTeacher(db, mathSecId, teacherBId, "primary");

            scheduleStudent(db, mayaId, hrSecId);
            scheduleStudent(db, mayaId, engSecId);
            scheduleStudent(db, noahId, engSecId);
            scheduleStudent(db, liamId, mathSecId);

            List<ScreenMatch> screens = List.of(
                    new ScreenMatch("Students", "/students"),
                    new ScreenMatch("Attendance Desk", "/attendance/clerk"),
                    new ScreenMatch("Gradebook", "/gradebook"),
                    new ScreenMatch("District Settings", "/district/settings"),
                    new ScreenMatch("Health Clinic", "/health"),
                    new ScreenMatch("Print Center", "/printing"));

            // 1. Multi-token student search by name ("Maya Lin" and "Lin, Maya") + photo/homeroom/DOB hydration
            UnifiedSearchResponse byName = searchService.search(
                    ds, adminId, "Lin, Maya", "all", null, 10, true, screens);
            assertThat(byName.privacyBlurred()).isTrue();
            assertThat(byName.totalStudents()).isEqualTo(1);
            assertThat(byName.students()).hasSize(1);
            StudentSearchHit mayaHit = byName.students().getFirst();
            assertThat(mayaHit.studentId()).isEqualTo(mayaId);
            assertThat(mayaHit.displayName()).isEqualTo("Maya Lin");
            assertThat(mayaHit.preferredName()).isEqualTo("Mimi");
            assertThat(mayaHit.initials()).isEqualTo("ML");
            assertThat(mayaHit.localId()).isEqualTo("A-1001");
            assertThat(mayaHit.stateId()).isEqualTo("MI-88001122");
            assertThat(mayaHit.dateOfBirth()).isEqualTo("05/14/2010");
            assertThat(mayaHit.isoDob()).isEqualTo("2010-05-14");
            assertThat(mayaHit.ageYears()).isNotNull().isGreaterThanOrEqualTo(15);
            assertThat(mayaHit.gradeLevel()).isEqualTo("10");
            assertThat(mayaHit.schoolId()).isEqualTo(highSchoolId);
            assertThat(mayaHit.schoolName()).isEqualTo("Alder Ridge High School");
            assertThat(mayaHit.homeroom()).contains("204").contains("Elena Rivera");
            assertThat(mayaHit.hasPhoto()).isTrue();
            assertThat(mayaHit.photoUrl()).isEqualTo("/students/" + mayaId + "/photo");
            assertThat(mayaHit.studentHref()).isEqualTo("/students/" + mayaId + "/record");
            assertThat(mayaHit.avatarTone()).isEqualTo(Math.floorMod(mayaId, 6));

            // 2. Search by preferred name, Local ID, State ID, and DOB (MM/DD/YYYY + M/D/YYYY + YYYY-MM-DD)
            assertThat(searchService.search(ds, adminId, "Mimi", "students", null, 15, false, screens)
                    .students()).extracting(StudentSearchHit::studentId).containsExactly(mayaId);
            assertThat(searchService.search(ds, adminId, "A-1002", "students", null, 15, false, screens)
                    .students()).extracting(StudentSearchHit::studentId).containsExactly(noahId);
            assertThat(searchService.search(ds, adminId, "MI-99005566", "students", null, 15, false, screens)
                    .students()).extracting(StudentSearchHit::studentId).containsExactly(liamId);
            assertThat(searchService.search(ds, adminId, "05/14/2010", "students", null, 15, false, screens)
                    .students()).extracting(StudentSearchHit::studentId).containsExactly(mayaId);
            assertThat(searchService.search(ds, adminId, "5/14/2010", "students", null, 15, false, screens)
                    .students()).extracting(StudentSearchHit::studentId).containsExactly(mayaId);
            assertThat(searchService.search(ds, adminId, "2009-11-02", "students", null, 15, false, screens)
                    .students()).extracting(StudentSearchHit::studentId).containsExactly(noahId);

            // 3. Blank query in "students" mode returns active students alphabetically; "all" mode returns empty
            UnifiedSearchResponse pickerList = searchService.search(
                    ds, adminId, "   ", "students", null, 15, false, screens);
            assertThat(pickerList.students())
                    .extracting(StudentSearchHit::studentId)
                    .containsExactly(liamId, mayaId, noahId); // Brooks, Lin, Patel
            assertThat(pickerList.classes()).isEmpty();
            assertThat(pickerList.screens()).isEmpty();

            UnifiedSearchResponse blankAll = searchService.search(
                    ds, adminId, "", "all", null, 10, false, screens);
            assertThat(blankAll.students()).isEmpty();
            assertThat(blankAll.classes()).isEmpty();
            assertThat(blankAll.screens()).isEmpty();
            assertThat(blankAll.totalStudents()).isZero();

            // 4. School filter restricts student hits cleanly
            UnifiedSearchResponse elemOnly = searchService.search(
                    ds, adminId, "", "students", elemSchoolId, 15, false, screens);
            assertThat(elemOnly.students()).extracting(StudentSearchHit::studentId).containsExactly(liamId);

            // 5. School-scoped isolation: High School principal NEVER sees Elementary student Liam
            UnifiedSearchResponse highAdminAll = searchService.search(
                    ds, highAdminId, "", "students", null, 15, false, screens);
            assertThat(highAdminAll.students())
                    .extracting(StudentSearchHit::studentId)
                    .containsExactly(mayaId, noahId);

            UnifiedSearchResponse highAdminProbeElem = searchService.search(
                    ds, highAdminId, "E-2001", "all", null, 10, false, screens);
            assertThat(highAdminProbeElem.students()).isEmpty();
            assertThat(highAdminProbeElem.totalStudents()).isZero();

            // 6. Class search: admin finds ENG101 by course code + teacher + room; teacher sees only own sections
            UnifiedSearchResponse classByCode = searchService.search(
                    ds, adminId, "ENG101 Rivera", "all", null, 10, false, screens);
            assertThat(classByCode.classes()).hasSize(1);
            ClassSearchHit engHit = classByCode.classes().getFirst();
            assertThat(engHit.sectionId()).isEqualTo(engSecId);
            assertThat(engHit.courseCode()).isEqualTo("ENG101");
            assertThat(engHit.courseTitle()).isEqualTo("English Literature 10");
            assertThat(engHit.sectionNumber()).isEqualTo("02");
            assertThat(engHit.periodLabel()).isEqualTo("Period 1");
            assertThat(engHit.room()).isEqualTo("212");
            assertThat(engHit.schoolName()).isEqualTo("Alder Ridge High School");
            assertThat(engHit.teacherName()).isEqualTo("Elena Rivera");
            assertThat(engHit.enrolledCount()).isEqualTo(2);
            assertThat(engHit.classHref()).isEqualTo("/classes/" + engSecId);

            // Teacher A sees own class ENG101, does NOT see Teacher B's MATH5
            assertThat(searchService.search(ds, teacherAId, "ENG101", "all", null, 10, false, screens)
                    .classes()).extracting(ClassSearchHit::sectionId).containsExactly(engSecId);
            assertThat(searchService.search(ds, teacherAId, "MATH5", "all", null, 10, false, screens)
                    .classes()).isEmpty();

            // "students" scopeMode skips classes and screens
            UnifiedSearchResponse studentsModeSkips = searchService.search(
                    ds, adminId, "ENG101", "students", null, 10, false, screens);
            assertThat(studentsModeSkips.classes()).isEmpty();
            assertThat(studentsModeSkips.screens()).isEmpty();

            // 7. Screen search matches permitted screens, ranks exact/prefix first, and infers area
            UnifiedSearchResponse screenSearch = searchService.search(
                    ds, adminId, "attendance", "all", null, 10, false, screens);
            assertThat(screenSearch.screens()).hasSize(1);
            ScreenSearchHit attScreen = screenSearch.screens().getFirst();
            assertThat(attScreen.label()).isEqualTo("Attendance Desk");
            assertThat(attScreen.href()).isEqualTo("/attendance/clerk");
            assertThat(attScreen.area()).isEqualTo("Attendance");

            UnifiedSearchResponse settingsScreen = searchService.search(
                    ds, adminId, "district settings", "all", null, 10, false, screens);
            assertThat(settingsScreen.screens()).extracting(ScreenSearchHit::href).containsExactly("/district/settings");
            assertThat(settingsScreen.screens().getFirst().area()).isEqualTo("District & Staff");
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    // ---- Seed Helpers -----------------------------------------------------------------------------------

    private static DataSource migrateFreshDistrict(String dbName, String slug, String name) {
        TenantDescriptor tenant = new TenantDescriptor(
                slug, name, Set.of(slug + ".test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        DataSource ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        JdbcClient.create(ds)
                .sql("INSERT INTO dbo.districts (slug, name) VALUES (?, ?)")
                .params(slug, name)
                .update();
        return ds;
    }

    private static long createSchool(JdbcClient db, long districtId, String name) {
        db.sql("INSERT INTO dbo.schools (district_id, name, active) VALUES (?, ?, 1)")
                .params(districtId, name)
                .update();
        return db.sql("SELECT TOP (1) id FROM dbo.schools WHERE name = ? ORDER BY id DESC")
                .param(name).query(Long.class).single();
    }

    private static long createSchoolYear(JdbcClient db, String name, boolean current) {
        db.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (?, '2026-08-25', '2027-06-12', ?)")
                .params(name, current ? 1 : 0)
                .update();
        return db.sql("SELECT TOP (1) id FROM dbo.school_years WHERE name = ? ORDER BY id DESC")
                .param(name).query(Long.class).single();
    }

    private static long createBellSchedule(JdbcClient db, long schoolId, long yearId, String name) {
        db.sql("""
                INSERT INTO dbo.bell_schedules (school_id, school_year_id, name, schedule_kind, is_default, active)
                VALUES (?, ?, ?, N'regular', 1, 1)
                """).params(schoolId, yearId, name).update();
        return db.sql("SELECT TOP (1) id FROM dbo.bell_schedules WHERE school_id = ? AND name = ? ORDER BY id DESC")
                .params(schoolId, name).query(Long.class).single();
    }

    private static long createBellPeriod(
            JdbcClient db, long bellScheduleId, int periodNumber, String code, String name, boolean isHomeroom, int sortOrder) {
        db.sql("""
                INSERT INTO dbo.bell_periods
                    (bell_schedule_id, period_number, code, name, starts_at, ends_at,
                     instructional_minutes, is_homeroom, is_attendance_period, sort_order)
                VALUES (?, ?, ?, ?, CAST('08:00:00' AS TIME(0)), CAST('08:50:00' AS TIME(0)), 50, ?, 1, ?)
                """).params(bellScheduleId, periodNumber, code, name, isHomeroom ? 1 : 0, sortOrder).update();
        return db.sql("SELECT TOP (1) id FROM dbo.bell_periods WHERE bell_schedule_id = ? AND code = ? ORDER BY id DESC")
                .params(bellScheduleId, code).query(Long.class).single();
    }

    private static long createCourse(JdbcClient db, long districtId, long schoolId, String code, String title) {
        db.sql("""
                INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits)
                VALUES (?, ?, ?, ?, 1.00)
                """).params(districtId, schoolId, code, title).update();
        return db.sql("SELECT TOP (1) id FROM dbo.courses WHERE course_code = ? ORDER BY id DESC")
                .param(code).query(Long.class).single();
    }

    private static long createSection(
            JdbcClient db, long yearId, long schoolId, long courseId, String secNum, Long periodId, String room, boolean isHomeroom) {
        if (periodId == null) {
            db.sql("""
                    INSERT INTO dbo.sections
                        (school_year_id, school_id, course_id, section_number, bell_period_id, room, is_homeroom, active)
                    VALUES (?, ?, ?, ?, NULL, ?, ?, 1)
                    """).params(yearId, schoolId, courseId, secNum, room, isHomeroom ? 1 : 0).update();
        } else {
            db.sql("""
                    INSERT INTO dbo.sections
                        (school_year_id, school_id, course_id, section_number, bell_period_id, room, is_homeroom, active)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 1)
                    """).params(yearId, schoolId, courseId, secNum, periodId, room, isHomeroom ? 1 : 0).update();
        }
        return db.sql("SELECT TOP (1) id FROM dbo.sections WHERE course_id = ? AND section_number = ? ORDER BY id DESC")
                .params(courseId, secNum).query(Long.class).single();
    }

    private static void assignTeacher(JdbcClient db, long sectionId, long userId, String role) {
        db.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, ?, 1)")
                .params(sectionId, userId, role)
                .update();
    }

    private static void scheduleStudent(JdbcClient db, long studentId, long sectionId) {
        db.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(studentId, sectionId)
                .update();
    }

    private static long createStudent(
            JdbcClient db,
            long schoolId,
            String sisId,
            String stateStudentId,
            String firstName,
            String lastName,
            String preferredFirstName,
            LocalDate birthDate,
            String gradeLevel,
            String status) {
        db.sql("""
                INSERT INTO dbo.students
                    (school_id, sis_id, state_student_id, first_name, last_name, preferred_first_name,
                     birth_date, grade_level, status)
                VALUES (?, ?, ?, ?, ?, NULLIF(?, N''), ?, ?, ?)
                """)
                .params(schoolId, sisId, stateStudentId, firstName, lastName,
                        preferredFirstName == null ? "" : preferredFirstName,
                        birthDate, gradeLevel, status)
                .update();
        return db.sql("SELECT id FROM dbo.students WHERE sis_id = ?").param(sisId).query(Long.class).single();
    }

    private static void createOpenEnrollment(JdbcClient db, long studentId, long schoolId, long yearId, String gradeLevel) {
        db.sql("""
                INSERT INTO dbo.enrollments
                    (student_id, school_id, school_year_id, start_date, status, is_primary, enrollment_role, grade_level)
                VALUES (?, ?, ?, '2026-08-25', N'active', 1, N'home', ?)
                """).params(studentId, schoolId, yearId, gradeLevel).update();
    }

    private static long createUser(JdbcClient db, String email, String displayName, String status) {
        db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, ?)")
                .params(email, displayName, status)
                .update();
        return db.sql("SELECT id FROM dbo.users WHERE email = ?").param(email).query(Long.class).single();
    }

    private static void assignRole(JdbcClient db, long userId, String roleKey, Long schoolId) {
        long roleId = db.sql("SELECT id FROM dbo.roles WHERE role_key = ?").param(roleKey).query(Long.class).single();
        if (schoolId == null) {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(userId, roleId).update();
        } else {
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(userId, roleId, schoolId).update();
        }
    }
}
