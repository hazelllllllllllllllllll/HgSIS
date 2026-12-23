package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.query.SisQueryRunner.SisQueryException;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server verification for {@code V087__lockers_and_parking_permits.sql}:
 * <ul>
 *   <li>Permission dual-sync for {@code lockers.view} (2980), {@code lockers.manage} (2990),
 *       {@code parking.view} (3000), and {@code parking.manage} (3010) in both {@code dbo.permissions}
 *       and {@code dbo.role_permissions};</li>
 *   <li>All 4 base tables ({@code dbo.school_lockers}, {@code dbo.student_locker_assignments},
 *       {@code dbo.parking_lots}, {@code dbo.student_parking_permits}) with exact numeric types only
 *       (zero {@code FLOAT}/{@code REAL}), {@code ON DELETE NO ACTION} on every FK, zero RLS policies,
 *       filtered unique indexes, and strict CHECK constraints;</li>
 *   <li>Set-based {@code dbo.record_changes} audit triggers capturing {@code INSERT}, {@code UPDATE},
 *       and {@code DELETE} with {@code actor_user_id} on all 4 tables;</li>
 *   <li>Explicit {@code DENY SELECT, INSERT, UPDATE, DELETE} to {@code sis_query} (SQL error {@code 229})
 *       on all 4 base tables.</li>
 * </ul>
 */
class LockersAndParkingMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminUserId;
    private static long studentAId;
    private static long studentBId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("lockers_parking_v087");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v087-dist', N'V087 Lockers and Parking District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Northside High')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name, status) "
                        + "VALUES (N'admin@v087.test', N'Jordan Admin', N'active')");
        assignRole(adminUserId, "district_admin", null);

        studentAId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'LP-8701', N'Elena', N'Rivera', N'11', N'active')");
        studentBId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'LP-8702', N'Marcus', N'Chen', N'12', N'active')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedIntoPermissionsAndRolePermissions() throws SQLException {
        assertPermission(
                "lockers.view",
                "Operations",
                2980,
                false,
                List.of("district_admin", "school_admin", "registrar", "attendance_clerk"));

        assertPermission(
                "lockers.manage",
                "Operations",
                2990,
                false,
                List.of("district_admin", "school_admin", "registrar"));

        assertPermission(
                "parking.view",
                "Operations",
                3000,
                false,
                List.of("district_admin", "school_admin", "registrar", "attendance_clerk"));

        assertPermission(
                "parking.manage",
                "Operations",
                3010,
                false,
                List.of("district_admin", "school_admin", "registrar"));
    }

    @Test
    void schemaEnforcesExactNumericTypesNoDeleteCascadeZeroRlsAndExpectedIndexes() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            // 1. All 4 V087 tables exist.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'school_lockers',
                          N'student_locker_assignments',
                          N'parking_lots',
                          N'student_parking_permits'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }

            // 2. Exact numeric types only (zero FLOAT/REAL).
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS col
                    JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.school_lockers'),
                        OBJECT_ID(N'dbo.student_locker_assignments'),
                        OBJECT_ID(N'dbo.parking_lots'),
                        OBJECT_ID(N'dbo.student_parking_permits')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 3. ROWVERSION column exists on all 4 tables.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS col
                    JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.school_lockers'),
                        OBJECT_ID(N'dbo.student_locker_assignments'),
                        OBJECT_ID(N'dbo.parking_lots'),
                        OBJECT_ID(N'dbo.student_parking_permits')
                    )
                      AND col.name = N'row_version'
                      AND t.name = N'timestamp'
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }

            // 4. Every FK uses ON DELETE NO ACTION (delete_referential_action = 0) and all 16 FKs exist.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.school_lockers'),
                        OBJECT_ID(N'dbo.student_locker_assignments'),
                        OBJECT_ID(N'dbo.parking_lots'),
                        OBJECT_ID(N'dbo.student_parking_permits')
                    )
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.school_lockers'),
                        OBJECT_ID(N'dbo.student_locker_assignments'),
                        OBJECT_ID(N'dbo.parking_lots'),
                        OBJECT_ID(N'dbo.student_parking_permits')
                    )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(16);
            }

            // 5. Zero RLS policies.
            try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM sys.security_policies")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // 6. Expected filtered unique and supporting indexes exist.
            try (ResultSet rs = s.executeQuery("""
                    SELECT name, is_unique, has_filter
                    FROM sys.indexes
                    WHERE object_id IN (
                        OBJECT_ID(N'dbo.school_lockers'),
                        OBJECT_ID(N'dbo.student_locker_assignments'),
                        OBJECT_ID(N'dbo.parking_lots'),
                        OBJECT_ID(N'dbo.student_parking_permits')
                    )
                      AND name IN (
                          N'ux_locker_assign_active_locker',
                          N'ux_locker_assign_active_student',
                          N'ux_parking_permit_active_number',
                          N'ux_parking_permit_active_student',
                          N'ix_school_lockers_school_loc',
                          N'ix_parking_permits_lot_status',
                          N'ix_parking_permits_school_plate'
                      )
                    ORDER BY name
                    """)) {
                List<String> indexes = new ArrayList<>();
                while (rs.next()) {
                    indexes.add(rs.getString("name") + "|" + rs.getBoolean("is_unique") + "|" + rs.getBoolean("has_filter"));
                }
                assertThat(indexes).containsExactly(
                        "ix_parking_permits_lot_status|false|false",
                        "ix_parking_permits_school_plate|false|false",
                        "ix_school_lockers_school_loc|false|false",
                        "ux_locker_assign_active_locker|true|true",
                        "ux_locker_assign_active_student|true|true",
                        "ux_parking_permit_active_number|true|true",
                        "ux_parking_permit_active_student|true|true");
            }
        }
    }

    @Test
    void checkConstraintsAndFilteredUniqueIndexesRejectInvalidRows() throws SQLException {
        // Invalid combination_slot (outside 1..5) rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.school_lockers
                    (school_id, building, hallway, locker_number, current_combination, combination_slot)
                VALUES (%d, N'Main', N'100 Hall', N'BAD-SLOT', N'12-24-36', 6)
                """.formatted(schoolId)))
                .isInstanceOf(SQLException.class);

        // Invalid JSON in combination_history_json rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.school_lockers
                    (school_id, building, hallway, locker_number, current_combination, combination_history_json)
                VALUES (%d, N'Main', N'100 Hall', N'BAD-JSON', N'12-24-36', N'{not-valid-json')
                """.formatted(schoolId)))
                .isInstanceOf(SQLException.class);

        // Negative parking lot capacity rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.parking_lots (school_id, lot_code, name, capacity)
                VALUES (%d, N'NEG-LOT', N'Negative Lot', -5)
                """.formatted(schoolId)))
                .isInstanceOf(SQLException.class);

        long lockerId = insert("""
                INSERT INTO dbo.school_lockers
                    (school_id, building, hallway, locker_number, current_combination)
                VALUES (%d, N'Main', N'North', N'CHK-101', N'10-20-30')
                """.formatted(schoolId));

        // Status 'released' with NULL released_at rejected by ck_sla_release_consistency.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_locker_assignments
                    (school_id, school_year_id, locker_id, student_id, status, released_at)
                VALUES (%d, %d, %d, %d, N'released', NULL)
                """.formatted(schoolId, schoolYearId, lockerId, studentAId)))
                .isInstanceOf(SQLException.class);

        // Filtered unique index rejects a second active assignment for the same locker.
        long activeAssignId = insert("""
                INSERT INTO dbo.student_locker_assignments
                    (school_id, school_year_id, locker_id, student_id, status)
                VALUES (%d, %d, %d, %d, N'active')
                """.formatted(schoolId, schoolYearId, lockerId, studentAId));
        assertThat(activeAssignId).isPositive();

        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_locker_assignments
                    (school_id, school_year_id, locker_id, student_id, status)
                VALUES (%d, %d, %d, %d, N'active')
                """.formatted(schoolId, schoolYearId, lockerId, studentBId)))
                .isInstanceOf(SQLException.class);

        long lotId = insert("""
                INSERT INTO dbo.parking_lots (school_id, lot_code, name, capacity)
                VALUES (%d, N'CHK-LOT', N'Check Lot', 10)
                """.formatted(schoolId));

        // Invalid fee_sync_status rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_parking_permits
                    (school_id, school_year_id, lot_id, student_id, permit_number, license_plate, fee_sync_status)
                VALUES (%d, %d, %d, %d, N'P-BAD-SYNC', N'ABC1234', N'unknown_state')
                """.formatted(schoolId, schoolYearId, lotId, studentAId)))
                .isInstanceOf(SQLException.class);

        // Out-of-range vehicle_year rejected.
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_parking_permits
                    (school_id, school_year_id, lot_id, student_id, permit_number, license_plate, vehicle_year)
                VALUES (%d, %d, %d, %d, N'P-BAD-YR', N'ABC1234', 1899)
                """.formatted(schoolId, schoolYearId, lotId, studentAId)))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void auditTriggersCaptureInsertUpdateAndDeleteOnAllFourTables() throws Exception {
        ActorContextConnection actorConn = new ActorContextConnection(dataSource());

        long lockerId = actorConn.callAs(adminUserId, conn -> {
            long id = insert(conn, """
                    INSERT INTO dbo.school_lockers
                        (school_id, building, hallway, locker_number, current_combination, notes)
                    VALUES (?, N'Science', N'200 Wing', N'AUD-201', N'11-22-33', N'Initial note')
                    """, schoolId);
            executeUpdate(conn, """
                    UPDATE dbo.school_lockers
                    SET current_combination = N'14-28-42', combination_slot = 2, out_of_service = 1,
                        out_of_service_reason = N'Bent door latch'
                    WHERE id = ?
                    """, id);
            return id;
        });

        long assignmentId = actorConn.callAs(adminUserId, conn -> {
            long id = insert(conn, """
                    INSERT INTO dbo.student_locker_assignments
                        (school_id, school_year_id, locker_id, student_id, assigned_by_user_id, status)
                    VALUES (?, ?, ?, ?, ?, N'active')
                    """, schoolId, schoolYearId, lockerId, studentBId, adminUserId);
            executeUpdate(conn, """
                    UPDATE dbo.student_locker_assignments
                    SET status = N'released', released_at = SYSUTCDATETIME(), released_by_user_id = ?
                    WHERE id = ?
                    """, adminUserId, id);
            executeUpdate(conn, "DELETE FROM dbo.student_locker_assignments WHERE id = ?", id);
            return id;
        });

        actorConn.runAs(adminUserId, conn ->
                executeUpdate(conn, "DELETE FROM dbo.school_lockers WHERE id = ?", lockerId));

        long lotId = actorConn.callAs(adminUserId, conn -> {
            long id = insert(conn, """
                    INSERT INTO dbo.parking_lots (school_id, lot_code, name, capacity)
                    VALUES (?, N'AUD-LOT', N'Senior East Lot', 25)
                    """, schoolId);
            executeUpdate(conn, "UPDATE dbo.parking_lots SET capacity = 30 WHERE id = ?", id);
            return id;
        });

        long permitId = actorConn.callAs(adminUserId, conn -> {
            long id = insert(conn, """
                    INSERT INTO dbo.student_parking_permits
                        (school_id, school_year_id, lot_id, student_id, permit_number, license_plate,
                         vehicle_make, vehicle_model, vehicle_color, vehicle_year, issued_by_user_id)
                    VALUES (?, ?, ?, ?, N'AUD-P01', N'MI-8701', N'Honda', N'Civic', N'Silver', 2021, ?)
                    """, schoolId, schoolYearId, lotId, studentBId, adminUserId);
            executeUpdate(conn, """
                    UPDATE dbo.student_parking_permits
                    SET status = N'revoked', revoked_at = SYSUTCDATETIME(),
                        revoked_by_user_id = ?, revoked_reason = N'Transferred out'
                    WHERE id = ?
                    """, adminUserId, id);
            executeUpdate(conn, "DELETE FROM dbo.student_parking_permits WHERE id = ?", id);
            return id;
        });

        actorConn.runAs(adminUserId, conn ->
                executeUpdate(conn, "DELETE FROM dbo.parking_lots WHERE id = ?", lotId));

        assertAuditOperations("school_lockers", lockerId, adminUserId);
        assertAuditOperations("student_locker_assignments", assignmentId, adminUserId);
        assertAuditOperations("parking_lots", lotId, adminUserId);
        assertAuditOperations("student_parking_permits", permitId, adminUserId);

        Map<String, String> lockerUpdates = auditedValues("school_lockers", lockerId, "UPDATE", adminUserId);
        assertThat(lockerUpdates)
                .containsEntry("current_combination", "14-28-42")
                .containsEntry("combination_slot", "2")
                .containsEntry("out_of_service", "1")
                .containsEntry("out_of_service_reason", "Bent door latch");

        Map<String, String> permitUpdates = auditedValues("student_parking_permits", permitId, "UPDATE", adminUserId);
        assertThat(permitUpdates)
                .containsEntry("status", "revoked")
                .containsEntry("revoked_reason", "Transferred out");
    }

    @Test
    void sisQueryIsDeniedAllFourNewTables() {
        for (String table : List.of(
                "dbo.school_lockers",
                "dbo.student_locker_assignments",
                "dbo.parking_lots",
                "dbo.student_parking_permits")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on %s", table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on %s", table).isEqualTo(PERMISSION_DENIED);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------------

    private static void assertAuditOperations(String tableName, long recordId, long actorId) throws SQLException {
        List<String> ops = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT DISTINCT operation
                        FROM dbo.record_changes
                        WHERE table_name = ?
                          AND record_id = ?
                          AND actor_user_id = ?
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setLong(3, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ops.add(rs.getString("operation"));
                }
            }
        }
        assertThat(ops)
                .as("record_changes operations on %s#%d for actor %d", tableName, recordId, actorId)
                .containsExactlyInAnyOrder("INSERT", "UPDATE", "DELETE");
    }

    private static Map<String, String> auditedValues(
            String tableName, long recordId, String operation, long actorId) throws SQLException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT column_name, new_value
                        FROM dbo.record_changes
                        WHERE table_name = ?
                          AND record_id = ?
                          AND operation = ?
                          AND actor_user_id = ?
                        ORDER BY id ASC
                        """)) {
            ps.setString(1, tableName);
            ps.setLong(2, recordId);
            ps.setString(3, operation);
            ps.setLong(4, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString("column_name"), rs.getString("new_value"));
                }
            }
        }
        return out;
    }

    private static void assertPermission(
            String key,
            String expectedArea,
            int expectedSortOrder,
            boolean expectedSensitive,
            List<String> expectedRoles) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT area, sort_order, sensitive
                        FROM dbo.permissions
                        WHERE permission_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("permission %s exists", key).isTrue();
                assertThat(rs.getString("area")).isEqualTo(expectedArea);
                assertThat(rs.getInt("sort_order")).isEqualTo(expectedSortOrder);
                assertThat(rs.getBoolean("sensitive")).isEqualTo(expectedSensitive);
            }
        }

        List<String> assignedRoles = new ArrayList<>();
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT r.role_key
                        FROM dbo.role_permissions AS rp
                        JOIN dbo.roles AS r ON r.id = rp.role_id
                        WHERE rp.permission_key COLLATE DATABASE_DEFAULT = ?
                        ORDER BY r.role_key
                        """)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    assignedRoles.add(rs.getString(1));
                }
            }
        }
        assertThat(assignedRoles).containsExactlyInAnyOrderElementsOf(expectedRoles);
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

    private static void assignRole(long userId, String roleKey, Long schoolScope) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                        """)) {
            ps.setLong(1, userId);
            if (schoolScope == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, schoolScope);
            }
            ps.setString(3, roleKey);
            ps.executeUpdate();
        }
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static TenantDescriptor district() {
        return new TenantDescriptor(
                "v087-dist", "V087 Lockers and Parking District", Set.of("v087-dist.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect()) {
            return insert(c, sql);
        }
    }

    private static long insert(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SET NOCOUNT ON; " + sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);")) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static void executeUpdate(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }
}
