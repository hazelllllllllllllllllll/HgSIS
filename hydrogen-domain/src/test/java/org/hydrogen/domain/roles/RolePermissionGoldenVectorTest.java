package org.hydrogen.domain.roles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs {@code conformance/vectors/role-permission-matrix.json}, the language-agnostic golden vectors for
 * roles, permissions, reach, school scoping and privilege-escalation denial, against {@link RoleService}
 * and {@link StudentScopeService} on a real SQL Server 2022.
 *
 * <p>The sections are stateful and run in the order the vectors list them, one database for the class.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RolePermissionGoldenVectorTest {

    private static String dbName;
    private static JsonNode vectors;
    private static DataSource ds;
    private static JdbcClient jdbc;
    private static final RoleService ROLES = new RoleService(new RoleRepository());
    private static final StudentScopeService SCOPE = new StudentScopeService();

    private static final Map<String, Long> users = new LinkedHashMap<>();
    private static final Map<String, Long> schools = new LinkedHashMap<>();
    private static final Map<String, Long> students = new LinkedHashMap<>();
    private static final Map<String, Long> roleIds = new HashMap<>();
    private static final Map<String, Long> assignmentByCase = new HashMap<>();

    @BeforeAll
    static void migrateAndLoadVectors() throws Exception {
        users.clear();
        schools.clear();
        students.clear();
        roleIds.clear();
        assignmentByCase.clear();

        Path file = Path.of(System.getProperty("hydrogen.conformance.vectors.dir"), "role-permission-matrix.json");
        vectors = JsonMapper.builder().build().readTree(Files.readString(file));
        assertThat(vectors.path("schemaVersion").asInt()).isEqualTo(1);

        dbName = SharedSqlServer.createDatabase("roles_golden");
        ds = RolesTestDb.migrateTo(dbName, "006");
        jdbc = RolesTestDb.jdbc(ds);
        for (Map.Entry<String, Long> role : jdbc.sql("SELECT role_key, id FROM dbo.roles")
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getLong(2))).list()) {
            roleIds.put(role.getKey(), role.getValue());
        }
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    // ---- the seed matches the vectors, both directions ------------------------------------------

    @Test
    @Order(1)
    void theReachOrderingMatchesTheEnum() {
        JsonNode covers = vectors.path("reach").path("covers");
        List<String> values = strings(vectors.path("reach").path("values"));
        assertThat(values).isNotEmpty();
        assertThat(values).containsExactlyInAnyOrderElementsOf(
                java.util.Arrays.stream(RoleReach.values()).map(RoleReach::dbValue).toList());
        for (String from : values) {
            Set<String> expected = new TreeSet<>(strings(covers.path(from)));
            Set<String> actual = new TreeSet<>();
            for (RoleReach to : RoleReach.values()) {
                if (RoleReach.fromDb(from).covers(to)) {
                    actual.add(to.dbValue());
                }
            }
            assertThat(actual).as("reach covered by " + from).isEqualTo(expected);
        }
    }

    @Test
    @Order(2)
    void theCatalogAndTheTenBuiltInRolesMatchTheSeed() {
        JsonNode catalog = vectors.path("catalog");
        PermissionCatalog loaded = new RoleRepository().catalog(jdbc);
        assertThat(loaded.all()).hasSize(catalog.path("permissionCount").asInt()).hasSize(46);
        assertThat(loaded.all().stream().filter(PermissionDef::sensitive).map(PermissionDef::key).toList())
                .containsExactlyInAnyOrderElementsOf(strings(catalog.path("sensitive")));
        assertThat(PermissionCatalog.LOCKED_ON_DISTRICT_ADMIN)
                .containsExactlyInAnyOrderElementsOf(strings(catalog.path("lockedOnDistrictAdmin")));

        JsonNode builtIns = vectors.path("builtInRoles");
        assertThat(builtIns).hasSize(10);
        Set<String> vectorKeys = new TreeSet<>();
        for (JsonNode expected : builtIns) {
            String key = expected.path("key").asString();
            vectorKeys.add(key);
            Role role = new RoleRepository().findByKey(jdbc, key).orElseGet(() -> fail("no role " + key));
            assertThat(role.builtIn()).as(key + " built in").isTrue();
            assertThat(role.reach().dbValue()).as(key + " reach").isEqualTo(expected.path("reach").asString());
            assertThat(role.scopeRule().dbValue()).as(key + " scope rule").isEqualTo(expected.path("scopeRule").asString());
            assertThat(role.assignableBy().dbValue()).as(key + " assignable by")
                    .isEqualTo(expected.path("assignableBy").asString());
            assertThat(role.permissions()).as(key + " permissions")
                    .containsExactlyInAnyOrderElementsOf(strings(expected.path("permissions")));
            // Every permission named by a vector is in the catalog.
            assertThat(strings(expected.path("permissions"))).allMatch(loaded::contains);
        }
        assertThat(new TreeSet<>(jdbc.sql("SELECT role_key FROM dbo.roles WHERE built_in = 1")
                .query(String.class).list())).isEqualTo(vectorKeys);
    }

    // ---- the fixture ------------------------------------------------------------------------------

    @Test
    @Order(3)
    void buildTheFixture() {
        JsonNode fixture = vectors.path("fixture");
        long district = RolesTestDb.insertDistrict(jdbc);

        Map<String, Long> years = new HashMap<>();
        for (JsonNode year : fixture.path("schoolYears")) {
            jdbc.sql("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (?, ?, ?, ?)")
                    .params(year.path("name").asString(), LocalDate.parse(year.path("startsOn").asString()),
                            LocalDate.parse(year.path("endsOn").asString()), year.path("current").asBoolean())
                    .update();
            years.put(year.path("name").asString(), jdbc.sql("SELECT id FROM dbo.school_years WHERE name = ?")
                    .param(year.path("name").asString()).query(Long.class).single());
        }
        for (String school : strings(fixture.path("schools"))) {
            jdbc.sql("INSERT INTO dbo.schools (district_id, name) VALUES (?, ?)").params(district, school).update();
            schools.put(school, jdbc.sql("SELECT id FROM dbo.schools WHERE name = ?").param(school)
                    .query(Long.class).single());
        }
        for (String user : strings(fixture.path("users"))) {
            jdbc.sql("INSERT INTO dbo.users (email, display_name) VALUES (?, ?)")
                    .params(user + "@example.test", user).update();
            users.put(user, jdbc.sql("SELECT id FROM dbo.users WHERE email = ?").param(user + "@example.test")
                    .query(Long.class).single());
        }
        assertThat(users).isNotEmpty();

        for (JsonNode a : fixture.path("baseAssignments")) {
            insertAssignment(a);
        }

        List<JsonNode> custom = list(fixture.path("customRoles"));
        assertThat(custom).isNotEmpty();
        for (JsonNode spec : custom) {
            Role created = ROLES.createRole(ds, users.get(spec.path("createdBy").asString()), new RoleService.NewRole(
                    spec.path("name").asString(), null, RoleReach.fromDb(spec.path("reach").asString()),
                    ScopeRule.fromDb(spec.path("scopeRule").asString()),
                    AssignableBy.fromDb(spec.path("assignableBy").asString()),
                    new TreeSet<>(strings(spec.path("permissions")))));
            assertThat(created.key()).isEqualTo(spec.path("expectKey").asString());
            assertThat(created.builtIn()).isFalse();
            roleIds.put(created.key(), created.id());
        }
        for (JsonNode a : fixture.path("customRoleAssignments")) {
            insertAssignment(a);
        }

        for (JsonNode student : fixture.path("students")) {
            String name = student.path("name").asString();
            jdbc.sql("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name) VALUES (?, ?, ?, ?)")
                    .params(schools.get(student.path("homeSchool").asString()), name, name, "Fixture").update();
            students.put(name, jdbc.sql("SELECT id FROM dbo.students WHERE sis_id = ?").param(name)
                    .query(Long.class).single());
        }
        for (JsonNode e : fixture.path("enrollments")) {
            JsonNode year = null;
            for (JsonNode y : fixture.path("schoolYears")) {
                if (y.path("name").asString().equals(e.path("year").asString())) {
                    year = y;
                }
            }
            LocalDate start = LocalDate.parse(year.path("startsOn").asString());
            boolean open = e.path("open").asBoolean();
            jdbc.sql("""
                    INSERT INTO dbo.enrollments (student_id, school_id, start_date, end_date, school_year_id,
                                                 is_primary, enrollment_role, fte)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(students.get(e.path("student").asString()), schools.get(e.path("school").asString()),
                            start, open ? null : start.plusDays(30), years.get(e.path("year").asString()),
                            e.path("primary").asBoolean(), e.path("role").asString(), e.path("fte").decimalValue())
                    .update();
        }
        assertThat(students).isNotEmpty();
    }

    // ---- assigning roles ----------------------------------------------------------------------------

    @Test
    @Order(4)
    void everyAssignmentCaseGivesTheExpectedResult() {
        List<JsonNode> cases = list(vectors.path("assignmentCases"));
        assertThat(cases).as("assignment cases run").hasSizeGreaterThanOrEqualTo(20);
        for (JsonNode c : cases) {
            String id = c.path("id").asString();
            long actor = users.get(c.path("actor").asString());
            long target = users.get(c.path("target").asString());
            long role = roleIds.get(c.path("role").asString());
            Long school = schoolOf(c.path("school"));
            String expect = c.path("expect").asString();
            try {
                long assignment = ROLES.assignRole(ds, actor, target, role, school);
                assertThat(expect).as(id + ": " + c.path("why").asString() + " (assignment was allowed)")
                        .isEqualTo("allowed");
                assignmentByCase.put(id, assignment);
                Boolean active = jdbc.sql("SELECT active FROM dbo.user_role_assignments WHERE id = ?")
                        .param(assignment).query(Boolean.class).single();
                assertThat(active).as(id + " row is active").isTrue();
            } catch (RoleException e) {
                assertThat(e.kind().code()).as(id + ": " + c.path("why").asString() + " -> " + e.getMessage())
                        .isEqualTo(expect);
                assertThat(e.getMessage()).as(id + " message").isNotBlank();
                if (expect.equals("privilege_escalation")) {
                    assertThat(e).isInstanceOf(PrivilegeEscalationException.class);
                    PrivilegeEscalationException pe = (PrivilegeEscalationException) e;
                    if (c.has("expectMissingPermissions")) {
                        assertThat(pe.missingPermissions())
                                .containsExactlyInAnyOrderElementsOf(strings(c.path("expectMissingPermissions")));
                        assertThat(e.getMessage()).contains(pe.missingPermissions().iterator().next());
                    }
                    if (c.has("expectReachExceeded")) {
                        assertThat(pe.reachExceeded()).as(id + " reach exceeded").isTrue();
                        assertThat(pe.missingPermissions()).as(id + " only reach is over").isEmpty();
                    }
                }
            }
        }
    }

    @Test
    @Order(5)
    void everyEndAssignmentCaseGivesTheExpectedResult() {
        List<JsonNode> cases = list(vectors.path("endAssignmentCases"));
        assertThat(cases).as("end-assignment cases run").hasSizeGreaterThanOrEqualTo(8);
        for (JsonNode c : cases) {
            String id = c.path("id").asString();
            long actor = users.get(c.path("actor").asString());
            long target = users.get(c.path("target").asString());
            long role = roleIds.get(c.path("role").asString());
            Long school = schoolOf(c.path("school"));
            // The assignment to end is whichever row of the target holds this role here, active or not.
            long assignment = jdbc.sql("""
                    SELECT TOP (1) id FROM dbo.user_role_assignments
                    WHERE user_id = ? AND role_id = ? AND ((school_id IS NULL AND ? IS NULL) OR school_id = ?)
                    ORDER BY id DESC""")
                    .params(target, role, school, school).query(Long.class).single();
            String expect = c.path("expect").asString();
            try {
                ROLES.endAssignment(ds, actor, assignment);
                assertThat(expect).as(id + ": " + c.path("why").asString() + " (end was allowed)").isEqualTo("allowed");
                Map<String, Object> row = jdbc.sql("SELECT active, ended_at FROM dbo.user_role_assignments WHERE id = ?")
                        .param(assignment).query().singleRow();
                assertThat(row.get("active")).as(id + " ended").isEqualTo(false);
                assertThat(row.get("ended_at")).as(id + " ended_at set").isNotNull();
            } catch (RoleException e) {
                assertThat(e.kind().code()).as(id + ": " + c.path("why").asString() + " -> " + e.getMessage())
                        .isEqualTo(expect);
            }
        }
    }

    @Test
    @Order(6)
    void assignmentChangesAreAuditedWithTheActorWhoMadeThem() {
        List<JsonNode> expectations = list(vectors.path("auditExpectations"));
        assertThat(expectations).as("audit expectations run").isNotEmpty();
        for (JsonNode x : expectations) {
            long assignment = assignmentByCase.get(x.path("assignmentFromCase").asString());
            List<Map<String, Object>> rows = jdbc.sql("""
                    SELECT operation, column_name, old_value, new_value, actor_user_id FROM dbo.record_changes
                    WHERE table_name = N'user_role_assignments' AND record_id = ? AND operation = ?
                    """).params(assignment, x.path("operation").asString()).query().listOfRows();
            if (x.has("column")) {
                rows = rows.stream().filter(r -> r.get("column_name").equals(x.path("column").asString())).toList();
                assertThat(rows).as("change of " + x.path("column").asString()).isNotEmpty();
                assertThat(rows.get(0).get("old_value")).isEqualTo(x.path("oldValue").asString());
                assertThat(rows.get(0).get("new_value")).isEqualTo(x.path("newValue").asString());
            }
            assertThat(rows).as(x.toString()).isNotEmpty()
                    .allSatisfy(r -> assertThat(r.get("actor_user_id")).isEqualTo(users.get(x.path("actor").asString())));
        }
    }

    // ---- student scope ----------------------------------------------------------------------------

    @Test
    @Order(7)
    void everyStudentScopeCaseSeesExactlyTheExpectedStudents() {
        List<JsonNode> cases = list(vectors.path("studentScopeCases"));
        assertThat(cases).as("student scope cases run").hasSizeGreaterThanOrEqualTo(10);
        for (JsonNode c : cases) {
            String user = c.path("user").asString();
            Set<String> view = new TreeSet<>(strings(c.path("view")));
            Set<String> edit = new TreeSet<>(strings(c.path("edit")));
            assertThat(view).containsAll(edit);
            Set<String> seen = new TreeSet<>();
            Set<String> editable = new TreeSet<>();
            for (Map.Entry<String, Long> student : students.entrySet()) {
                if (SCOPE.canView(ds, users.get(user), student.getValue())) {
                    seen.add(student.getKey());
                }
                if (SCOPE.canEdit(ds, users.get(user), student.getValue())) {
                    editable.add(student.getKey());
                }
            }
            assertThat(seen).as(user + " views (" + c.path("why").asString("") + ")").isEqualTo(view);
            assertThat(editable).as(user + " edits").isEqualTo(edit);
            // The list answer agrees with the one-student answers.
            Set<Long> listed = new TreeSet<>(SCOPE.visibleStudentIds(ds, users.get(user)));
            Set<Long> expectedIds = new TreeSet<>();
            view.forEach(name -> expectedIds.add(students.get(name)));
            assertThat(listed).as(user + " visible list").isEqualTo(expectedIds);
        }
    }

    // ---- editing roles ----------------------------------------------------------------------------

    @Test
    @Order(8)
    void everyRoleEditCaseGivesTheExpectedResult() {
        List<JsonNode> cases = list(vectors.path("roleEditCases"));
        assertThat(cases).as("role edit cases run").hasSizeGreaterThanOrEqualTo(12);
        for (JsonNode c : cases) {
            String id = c.path("id").asString();
            long actor = users.get(c.path("actor").asString());
            String expect = c.path("expect").asString();
            RoleReach reach = RoleReach.fromDb(c.path("reach").asString());
            Set<String> permissions = new TreeSet<>(strings(c.path("permissions")));
            try {
                Role result;
                if (c.path("action").asString().equals("create")) {
                    result = ROLES.createRole(ds, actor, new RoleService.NewRole(
                            c.path("name").asString(), null, reach, ScopeRule.EITHER, AssignableBy.DISTRICT_ADMINS,
                            permissions));
                } else {
                    Role current = new RoleRepository().findByKey(jdbc, c.path("role").asString()).orElseThrow();
                    byte[] version = c.path("expectedVersion").asString("").equals("stale")
                            ? new byte[8]
                            : current.rowVersion();
                    result = ROLES.updateRole(ds, actor, current.id(), reach, permissions, version);
                }
                assertThat(expect).as(id + ": " + c.path("why").asString() + " (edit was allowed)").isEqualTo("allowed");
                assertThat(result.key()).isEqualTo(c.path("afterKey").asString());
                assertThat(result.reach().dbValue()).isEqualTo(c.path("afterReach").asString());
                assertThat(result.permissions()).containsExactlyInAnyOrderElementsOf(strings(c.path("afterPermissions")));
                Role stored = new RoleRepository().findByKey(jdbc, result.key()).orElseThrow();
                assertThat(stored.permissions()).containsExactlyInAnyOrderElementsOf(strings(c.path("afterPermissions")));
                assertThat(stored.assignableBy()).as("a new custom role defaults to district admins only")
                        .isEqualTo(c.path("action").asString().equals("create")
                                ? AssignableBy.DISTRICT_ADMINS : stored.assignableBy());
                if (c.path("afterEdited").asBoolean(false)) {
                    assertThat(stored.editedAt()).as(id + " built-in role is marked edited").isNotNull();
                }
            } catch (RoleException e) {
                assertThat(e.kind().code()).as(id + ": " + c.path("why").asString() + " -> " + e.getMessage())
                        .isEqualTo(expect);
            }
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static void insertAssignment(JsonNode a) {
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active, from_sync, ended_at)
                VALUES (?, ?, ?, ?, ?, CASE WHEN ? = 1 THEN NULL ELSE SYSUTCDATETIME() END)""")
                .params(users.get(a.path("user").asString()), roleIds.get(a.path("role").asString()),
                        schoolOf(a.path("school")), a.path("active").asBoolean(true), a.path("fromSync").asBoolean(false),
                        a.path("active").asBoolean(true) ? 1 : 0)
                .update();
    }

    private static Long schoolOf(JsonNode node) {
        return node.isNull() || node.isMissingNode() ? null : schools.get(node.asString());
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : array) {
            out.add(n.asString());
        }
        return out;
    }

    private static List<JsonNode> list(JsonNode array) {
        List<JsonNode> out = new ArrayList<>();
        array.forEach(out::add);
        return out;
    }
}
