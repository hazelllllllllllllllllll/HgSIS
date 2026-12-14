package org.hydrogen.domain.customfields;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Real SQL Server tests for {@link CustomFieldService}:
 * <ul>
 *   <li>Admin CRUD on {@code dbo.custom_field_definitions} for {@code student}, {@code enrollment},
 *       and {@code section} with strict lowercase {@code [a-z0-9_]+} key validation;</li>
 *   <li>Data type validation for {@code text}, {@code number} (exact {@link BigDecimal}), {@code date},
 *       {@code boolean}, and {@code select} via Jackson 3 into {@code custom_fields_json};</li>
 *   <li>Zero-DDL {@code JSON_VALUE}/{@code OPENJSON} round-trip through
 *       {@code reporting.student_custom_fields_v} as {@code sis_query}, including school-scope isolation
 *       and instant hiding of deactivated fields.</li>
 * </ul>
 */
class CustomFieldServiceTest {

    private static String db;
    private static DataSource ds;
    private static TenantDescriptor tenant;
    private static CustomFieldService service;

    private static long districtAdmin;
    private static long registrarNorth;
    private static long teacherNoQuery;
    private static long studentNorth;
    private static long studentSouth;
    private static long enrollmentNorth;
    private static long sectionNorth;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("m4_custom_fields_domain");
        tenant = new TenantDescriptor(
                "district-cf",
                "District Custom Fields",
                Set.of("district-cf.test"),
                SharedSqlServer.jdbcUrl(db),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
        new HydrogenMigrator().migrateDistrict(tenant, ds);

        service = new CustomFieldService(new RoleService(new RoleRepository()));

        long districtId = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'district-cf', N'District CF')");
        long yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)");
        long schoolNorth = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'North High')");
        long schoolSouth = insert("INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'South High')");

        districtAdmin = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'admin@cf.test', N'Admin')");
        registrarNorth = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'reg.n@cf.test', N'North Registrar')");
        teacherNoQuery = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'teacher@cf.test', N'Teacher')");

        assign(districtAdmin, "district_admin", null);
        assign(registrarNorth, "registrar", schoolNorth);
        assign(teacherNoQuery, "teacher", schoolNorth);

        studentNorth = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolNorth + ", N'CF-N1', N'Ava', N'North', N'10', N'active')");
        studentSouth = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                + "VALUES (" + schoolSouth + ", N'CF-S1', N'Ben', N'South', N'10', N'active')");

        enrollmentNorth = insert("INSERT INTO dbo.enrollments "
                + "(student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte) "
                + "VALUES (" + studentNorth + ", " + schoolNorth + ", " + yearId + ", '2026-09-01', 1, N'home', 1.00)");
        execute("INSERT INTO dbo.enrollments "
                + "(student_id, school_id, school_year_id, start_date, is_primary, enrollment_role, fte) "
                + "VALUES (" + studentSouth + ", " + schoolSouth + ", " + yearId + ", '2026-09-01', 1, N'home', 1.00)");

        long courseId = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title) "
                + "VALUES (" + districtId + ", " + schoolNorth + ", N'SCI10', N'Biology')");
        sectionNorth = insert("INSERT INTO dbo.sections (school_year_id, school_id, course_id, section_number, active) "
                + "VALUES (" + yearId + ", " + schoolNorth + ", " + courseId + ", N'01', 1)");
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @BeforeEach
    void clearCustomFields() throws SQLException {
        execute("""
                DELETE FROM dbo.custom_field_definitions;
                UPDATE dbo.students SET custom_fields_json = NULL;
                UPDATE dbo.enrollments SET custom_fields_json = NULL;
                UPDATE dbo.sections SET custom_fields_json = NULL;
                """);
    }

    @Test
    void adminCrudValidatesEntityTypeFieldKeyPatternDuplicatesAndSelectOptions() {
        // Non-admin is forbidden.
        assertThatThrownBy(() -> service.createDefinition(
                        ds,
                        registrarNorth,
                        new CustomFieldService.CreateCustomFieldRequest(
                                CustomFieldEntityType.STUDENT,
                                "bus_route",
                                "Bus Route",
                                CustomFieldDataType.TEXT,
                                List.of(),
                                false,
                                true,
                                10)))
                .isInstanceOf(CustomFieldException.class)
                .extracting(e -> ((CustomFieldException) e).kind())
                .isEqualTo(CustomFieldException.Kind.FORBIDDEN);

        // Reject invalid field_key characters (uppercase, hyphens, JSON path injection chars).
        for (String badKey : List.of("BusRoute", "bus-route", "bus route", "bus$\"key", "")) {
            assertThatThrownBy(() -> service.createDefinition(
                            ds,
                            districtAdmin,
                            new CustomFieldService.CreateCustomFieldRequest(
                                    CustomFieldEntityType.STUDENT,
                                    badKey,
                                    "Bad Key",
                                    CustomFieldDataType.TEXT,
                                    List.of(),
                                    false,
                                    false,
                                    0)))
                    .as("Reject key: " + badKey)
                    .isInstanceOf(CustomFieldException.class)
                    .extracting(e -> ((CustomFieldException) e).kind())
                    .isEqualTo(CustomFieldException.Kind.INVALID);
        }

        // Reject unsupported entity_type outside student/enrollment/section.
        assertThatThrownBy(() -> CustomFieldEntityType.fromDb("guardian"))
                .isInstanceOf(CustomFieldException.class)
                .extracting(e -> ((CustomFieldException) e).kind())
                .isEqualTo(CustomFieldException.Kind.INVALID);
        assertThatThrownBy(() -> CustomFieldEntityType.fromDb("school"))
                .isInstanceOf(CustomFieldException.class)
                .extracting(e -> ((CustomFieldException) e).kind())
                .isEqualTo(CustomFieldException.Kind.INVALID);

        // Select field requires non-empty options.
        assertThatThrownBy(() -> service.createDefinition(
                        ds,
                        districtAdmin,
                        new CustomFieldService.CreateCustomFieldRequest(
                                CustomFieldEntityType.STUDENT,
                                "shirt_size",
                                "Shirt Size",
                                CustomFieldDataType.SELECT,
                                List.of(),
                                false,
                                false,
                                0)))
                .isInstanceOf(CustomFieldException.class)
                .extracting(e -> ((CustomFieldException) e).kind())
                .isEqualTo(CustomFieldException.Kind.INVALID);

        CustomFieldDefinition created = service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.STUDENT,
                        "shirt_size",
                        "Shirt Size",
                        CustomFieldDataType.SELECT,
                        List.of("S", "M", "L"),
                        true,
                        false,
                        5));
        assertThat(created.options()).containsExactly("S", "M", "L");
        assertThat(created.active()).isTrue();

        // Duplicate (entity_type, field_key) returns DUPLICATE.
        assertThatThrownBy(() -> service.createDefinition(
                        ds,
                        districtAdmin,
                        new CustomFieldService.CreateCustomFieldRequest(
                                CustomFieldEntityType.STUDENT,
                                "shirt_size",
                                "Duplicate",
                                CustomFieldDataType.TEXT,
                                List.of(),
                                false,
                                false,
                                1)))
                .isInstanceOf(CustomFieldException.class)
                .extracting(e -> ((CustomFieldException) e).kind())
                .isEqualTo(CustomFieldException.Kind.DUPLICATE);
    }

    @Test
    void jackson3ValueValidationAndJsonValueReportingViewRoundTripAcrossEntities() {
        CustomFieldDefinition busDef = service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.STUDENT,
                        "bus_route",
                        "Bus Route",
                        CustomFieldDataType.TEXT,
                        List.of(),
                        true,
                        true,
                        10));
        CustomFieldDefinition feeDef = service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.STUDENT,
                        "laptop_deposit",
                        "Laptop Deposit",
                        CustomFieldDataType.NUMBER,
                        List.of(),
                        false,
                        false,
                        20));
        service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.STUDENT,
                        "device_issued_on",
                        "Device Issued On",
                        CustomFieldDataType.DATE,
                        List.of(),
                        false,
                        false,
                        30));
        service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.STUDENT,
                        "photo_release",
                        "Photo Release",
                        CustomFieldDataType.BOOLEAN,
                        List.of(),
                        false,
                        false,
                        40));
        service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.STUDENT,
                        "meal_plan",
                        "Meal Plan",
                        CustomFieldDataType.SELECT,
                        List.of("standard", "vegetarian", "halal"),
                        false,
                        false,
                        50));

        // Enrollment & Section definitions also round-trip cleanly into custom_fields_json.
        service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.ENROLLMENT,
                        "tuition_waiver",
                        "Tuition Waiver",
                        CustomFieldDataType.BOOLEAN,
                        List.of(),
                        false,
                        false,
                        10));
        service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.SECTION,
                        "lab_room_code",
                        "Lab Room Code",
                        CustomFieldDataType.TEXT,
                        List.of(),
                        false,
                        false,
                        10));

        // Type validation failures fail closed without writing invalid JSON.
        assertThatThrownBy(() -> service.writeEntityValues(
                        ds, districtAdmin, CustomFieldEntityType.STUDENT, studentNorth,
                        Map.of("bus_route", "Route 7", "laptop_deposit", "not-a-number")))
                .isInstanceOf(CustomFieldException.class);
        assertThatThrownBy(() -> service.writeEntityValues(
                        ds, districtAdmin, CustomFieldEntityType.STUDENT, studentNorth,
                        Map.of("bus_route", "Route 7", "device_issued_on", "2026-02-30")))
                .isInstanceOf(CustomFieldException.class);
        assertThatThrownBy(() -> service.writeEntityValues(
                        ds, districtAdmin, CustomFieldEntityType.STUDENT, studentNorth,
                        Map.of("bus_route", "Route 7", "photo_release", "maybe")))
                .isInstanceOf(CustomFieldException.class);
        assertThatThrownBy(() -> service.writeEntityValues(
                        ds, districtAdmin, CustomFieldEntityType.STUDENT, studentNorth,
                        Map.of("bus_route", "Route 7", "meal_plan", "keto")))
                .isInstanceOf(CustomFieldException.class);
        // Required field missing ('bus_route') is rejected.
        assertThatThrownBy(() -> service.writeEntityValues(
                        ds, districtAdmin, CustomFieldEntityType.STUDENT, studentNorth,
                        Map.of("laptop_deposit", "25.50")))
                .isInstanceOf(CustomFieldException.class);

        // Write valid values for North & South students, plus Enrollment & Section.
        Map<String, Object> northValues = new LinkedHashMap<>();
        northValues.put("bus_route", "Route 14");
        northValues.put("laptop_deposit", new BigDecimal("45.50"));
        northValues.put("device_issued_on", "2026-09-02");
        northValues.put("photo_release", true);
        northValues.put("meal_plan", "vegetarian");
        service.writeEntityValues(ds, districtAdmin, CustomFieldEntityType.STUDENT, studentNorth, northValues);

        service.writeEntityValues(
                ds,
                districtAdmin,
                CustomFieldEntityType.STUDENT,
                studentSouth,
                Map.of("bus_route", "Route 99"));

        service.writeEntityValues(
                ds,
                districtAdmin,
                CustomFieldEntityType.ENROLLMENT,
                enrollmentNorth,
                Map.of("tuition_waiver", true));
        assertThat(service.readEntityValues(ds, CustomFieldEntityType.ENROLLMENT, enrollmentNorth))
                .containsEntry("tuition_waiver", true);

        service.writeEntityValues(
                ds,
                districtAdmin,
                CustomFieldEntityType.SECTION,
                sectionNorth,
                Map.of("lab_room_code", "B-204"));
        assertThat(service.readEntityValues(ds, CustomFieldEntityType.SECTION, sectionNorth))
                .containsEntry("lab_room_code", "B-204");

        // Query via reporting.student_custom_fields_v (JSON_VALUE + OPENJSON as sis_query)!
        // North Registrar sees ONLY North High student (CF-N1), never South High (CF-S1)!
        List<StudentCustomFieldRow> northScoped =
                service.queryStudentCustomFields(tenant, ds, registrarNorth, null);
        assertThat(northScoped).hasSize(5);
        assertThat(northScoped).extracting(StudentCustomFieldRow::sisId).containsOnly("CF-N1");
        assertThat(northScoped)
                .extracting(r -> r.fieldKey() + "=" + r.fieldValue())
                .containsExactly(
                        "bus_route=Route 14",
                        "device_issued_on=2026-09-02",
                        "laptop_deposit=45.50",
                        "meal_plan=vegetarian",
                        "photo_release=true");

        // District admin filtering by field_key='bus_route' sees both North and South students.
        List<StudentCustomFieldRow> allBusRoutes =
                service.queryStudentCustomFields(tenant, ds, districtAdmin, "bus_route");
        assertThat(allBusRoutes)
                .extracting(r -> r.sisId() + ":" + r.fieldValue())
                .containsExactly("CF-N1:Route 14", "CF-S1:Route 99");

        // Deactivating 'laptop_deposit' immediately hides it from reporting.student_custom_fields_v & readEntityValues!
        service.deactivateDefinition(ds, districtAdmin, feeDef.id());
        assertThat(service.readEntityValues(ds, CustomFieldEntityType.STUDENT, studentNorth))
                .doesNotContainKey("laptop_deposit")
                .containsEntry("bus_route", "Route 14");
        assertThat(service.queryStudentCustomFields(tenant, ds, registrarNorth, null))
                .extracting(StudentCustomFieldRow::fieldKey)
                .doesNotContain("laptop_deposit")
                .contains("bus_route");

        // Teacher lacking data.query is forbidden from querying reporting.student_custom_fields_v.
        assertThatThrownBy(() -> service.queryStudentCustomFields(tenant, ds, teacherNoQuery, null))
                .isInstanceOf(CustomFieldException.class)
                .extracting(e -> ((CustomFieldException) e).kind())
                .isEqualTo(CustomFieldException.Kind.FORBIDDEN);

        assertThat(busDef.id()).isPositive();
    }

    @Test
    void numberValuesAndSelectOptionsAreCappedAndEveryWriteNamesItsActor() {
        service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.STUDENT, "locker_fee", "Locker Fee", CustomFieldDataType.NUMBER,
                        List.of(), false, false, 10));

        // A normal number, and one exactly at the 32-character limit, are stored.
        service.writeEntityValues(ds, districtAdmin, CustomFieldEntityType.STUDENT, studentNorth,
                Map.of("locker_fee", "12345678901234567890123456789012"));
        assertThat(service.readEntityValues(ds, CustomFieldEntityType.STUDENT, studentNorth))
                .containsKey("locker_fee");

        // Too long as text, as an exponent that renders a million digits, and as a BigDecimal object (which a
        // string-length check alone would let through).
        for (Object tooBig : List.<Object>of(
                "123456789012345678901234567890123",
                "1E+999999",
                "1E-999999",
                new BigDecimal("1E+999999"),
                new BigDecimal("0.1234567890123456789012345678901234567890"))) {
            assertThatThrownBy(() -> service.writeEntityValues(
                            ds, districtAdmin, CustomFieldEntityType.STUDENT, studentNorth, Map.of("locker_fee", tooBig)))
                    .as(String.valueOf(tooBig).length() > 60 ? "a very long number" : String.valueOf(tooBig))
                    .isInstanceOf(CustomFieldException.class)
                    .extracting(e -> ((CustomFieldException) e).kind())
                    .isEqualTo(CustomFieldException.Kind.INVALID);
        }

        // Select options: 100 of 100 characters is allowed; 101 options, or one of 101 characters, is not.
        List<String> hundred = new java.util.ArrayList<>();
        for (int i = 0; i < CustomFieldService.MAX_SELECT_OPTIONS; i++) {
            hundred.add(String.format("option-%03d", i));
        }
        service.createDefinition(
                ds,
                districtAdmin,
                new CustomFieldService.CreateCustomFieldRequest(
                        CustomFieldEntityType.STUDENT, "many_choices", "Many Choices", CustomFieldDataType.SELECT,
                        hundred, false, false, 20));
        List<String> tooMany = new java.util.ArrayList<>(hundred);
        tooMany.add("one-too-many");
        assertThatThrownBy(() -> service.createDefinition(
                        ds,
                        districtAdmin,
                        new CustomFieldService.CreateCustomFieldRequest(
                                CustomFieldEntityType.STUDENT, "too_many", "Too Many", CustomFieldDataType.SELECT,
                                tooMany, false, false, 30)))
                .isInstanceOf(CustomFieldException.class)
                .extracting(e -> ((CustomFieldException) e).kind())
                .isEqualTo(CustomFieldException.Kind.INVALID);
        assertThatThrownBy(() -> service.createDefinition(
                        ds,
                        districtAdmin,
                        new CustomFieldService.CreateCustomFieldRequest(
                                CustomFieldEntityType.STUDENT, "long_option", "Long Option", CustomFieldDataType.SELECT,
                                List.of("x".repeat(CustomFieldService.MAX_SELECT_OPTION_LENGTH + 1)), false, false, 40)))
                .isInstanceOf(CustomFieldException.class)
                .extracting(e -> ((CustomFieldException) e).kind())
                .isEqualTo(CustomFieldException.Kind.INVALID);

        // An unattributed write to a student's record is refused outright, never silently accepted.
        assertThatThrownBy(() -> service.writeEntityValues(
                        ds, null, CustomFieldEntityType.STUDENT, studentNorth, Map.of("locker_fee", "5")))
                .isInstanceOf(NullPointerException.class);
    }

    // ---- Helpers ----------------------------------------------------------------------------------------

    private static void assign(long userId, String roleKey, Long schoolId) throws SQLException {
        String schoolSql = schoolId == null ? "NULL" : schoolId.toString();
        execute("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) "
                + "SELECT " + userId + ", id, " + schoolSql + " FROM dbo.roles WHERE role_key = N'" + roleKey + "'");
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }
}
