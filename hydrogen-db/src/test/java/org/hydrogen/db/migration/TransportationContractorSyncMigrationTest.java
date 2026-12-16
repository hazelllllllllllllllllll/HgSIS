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
import java.util.HashMap;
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
 * Live SQL Server verification for {@code V052__transportation_contractor_sync.sql}:
 * <ul>
 *   <li>4 turnkey contractor sync profiles seeded ({@code durham-edulog-v1},
 *       {@code first-student-firstview-v1}, {@code trinity-wayne-v1}, {@code zonar-tracker-v1})
 *       alongside all 5 preserved V022 profiles;</li>
 *   <li>Expanded {@code vendor_type} ({@code edulog}, {@code firstview}, {@code zonar}),
 *       {@code contractor_brand}, and {@code last_sftp_status} CHECK constraints;</li>
 *   <li>Alternate AM/PM daycare &amp; split-custody address columns and {@code days_mask} (0..31)
 *       CHECK constraints on {@code dbo.student_transport_profiles};</li>
 *   <li>{@code dbo.transport_ridership_scans} exact numeric types, zero {@code ON DELETE CASCADE},
 *       filtered unique index {@code ux_transport_ridership_scans_ext} idempotent dedupe,
 *       append-only {@code THROW 51026} immutability trigger, and {@code sis_query} SQL error 229 denial;</li>
 *   <li>{@code dbo.trg_transport_sync_profiles_record_changes} audits {@code contractor_brand},
 *       {@code sftp_enabled}, {@code last_sftp_status}, and SHA-256 hash ONLY of
 *       {@code webhook_secret_ciphertext} (zero plaintext or raw ciphertext).</li>
 * </ul>
 */
class TransportationContractorSyncMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int DUPLICATE_UNIQUE_INDEX = 2601;
    private static final int APPEND_ONLY_RIDERSHIP_VIOLATION = 51026;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long schoolYearId;
    private static long adminId;
    private static long studentAId;
    private static long studentBId;
    private static long routeId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("transport_contractor_v052");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'transport-v052', N'Transport V052 District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Cedar Creek Elementary')");
        schoolYearId = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)");

        adminId = insert(
                "INSERT INTO dbo.users (email, display_name, status) "
                        + "VALUES (N'admin@v052.test', N'Taylor Admin', N'active')");
        assignRole(adminId, "district_admin", null);

        studentAId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'T-5201', N'Avery', N'Brooks', N'04', N'active')");
        studentBId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'T-5202', N'Jordan', N'Reyes', N'05', N'active')");

        routeId = insert(
                "INSERT INTO dbo.transport_routes (school_year_id, school_id, route_code, route_name, bus_number, leg_type) "
                        + "VALUES (" + schoolYearId + ", " + schoolId + ", N'R-101', N'North Loop AM', N'BUS-42', N'am')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void contractorSyncProfilesAreSeededAlongsideV022Profiles() throws SQLException {
        Map<String, String> seeded = new HashMap<>();
        try (Connection c = connect();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("""
                        SELECT profile_key, display_name, vendor_type, contractor_brand,
                               direction, schedule_cron, sftp_enabled
                        FROM dbo.transport_sync_profiles
                        """)) {
            while (rs.next()) {
                seeded.put(
                        rs.getString("profile_key"),
                        rs.getString("display_name")
                                + "|" + rs.getString("vendor_type")
                                + "|" + rs.getString("contractor_brand")
                                + "|" + rs.getString("direction")
                                + "|" + rs.getString("schedule_cron")
                                + "|" + rs.getBoolean("sftp_enabled"));
            }
        }

        // All 5 existing V022 profiles remain untouched.
        assertThat(seeded.keySet()).contains(
                "traversa-v1",
                "polyplot-wayne-v1",
                "transfinder-v1",
                "versatrans-v1",
                "generic-v1");

        // All 4 new V052 contractor profiles are seeded with exact metadata.
        assertThat(seeded.get("durham-edulog-v1"))
                .isEqualTo("Durham School Services — EduLog / Traversa|edulog|durham|bidirectional|0 0 2 * * *|false");
        assertThat(seeded.get("first-student-firstview-v1"))
                .isEqualTo("First Student — FirstView & Traversa|firstview|first_student|bidirectional|0 0 2 * * *|false");
        assertThat(seeded.get("trinity-wayne-v1"))
                .isEqualTo("Trinity Transportation — Wayne County (Transfinder/Traversa)|transfinder|trinity|bidirectional|0 0 2 * * *|false");
        assertThat(seeded.get("zonar-tracker-v1"))
                .isEqualTo("Zonar Bus Tracker / Z-Pass Ridership|zonar|durham|bidirectional|0 30 2 * * *|false");
    }

    @Test
    void syncProfileExpandedVendorTypeAndBrandCheckConstraintsEnforced() throws SQLException {
        // Valid new vendor_type values (edulog, firstview, zonar), contractor_brand, and last_sftp_status succeed.
        long edulogId = insert("""
                INSERT INTO dbo.transport_sync_profiles
                    (profile_key, display_name, vendor_type, contractor_brand, sftp_enabled, last_sftp_status)
                VALUES (N'test-edulog-v52', N'Test EduLog', N'edulog', N'district_fleet', 1, N'ok')
                """);
        long firstviewId = insert("""
                INSERT INTO dbo.transport_sync_profiles
                    (profile_key, display_name, vendor_type, contractor_brand, last_sftp_status)
                VALUES (N'test-firstview-v52', N'Test FirstView', N'firstview', N'other', N'dry_run')
                """);
        long zonarId = insert("""
                INSERT INTO dbo.transport_sync_profiles
                    (profile_key, display_name, vendor_type, contractor_brand, last_sftp_status)
                VALUES (N'test-zonar-v52', N'Test Zonar', N'zonar', N'trinity', N'pending')
                """);
        assertThat(edulogId).isPositive();
        assertThat(firstviewId).isPositive();
        assertThat(zonarId).isPositive();

        // Invalid vendor_type rejected.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.transport_sync_profiles (profile_key, display_name, vendor_type)
                VALUES (N'bad-vendor-v52', N'Bad Vendor', N'unsupported_vendor')
                """)).isInstanceOf(SQLException.class);

        // Invalid contractor_brand rejected.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.transport_sync_profiles (profile_key, display_name, vendor_type, contractor_brand)
                VALUES (N'bad-brand-v52', N'Bad Brand', N'edulog', N'unknown_contractor')
                """)).isInstanceOf(SQLException.class);

        // Invalid last_sftp_status rejected.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.transport_sync_profiles (profile_key, display_name, vendor_type, last_sftp_status)
                VALUES (N'bad-sftp-status-v52', N'Bad Status', N'zonar', N'crashed')
                """)).isInstanceOf(SQLException.class);
    }

    @Test
    void studentTransportProfilesAlternateAddressesAndDaysMaskConstraintsEnforced() throws SQLException {
        // Default values for alt_am_days_mask and alt_pm_days_mask are 0.
        long profileAId = insert("""
                INSERT INTO dbo.student_transport_profiles (student_id, school_year_id)
                VALUES (%d, %d)
                """.formatted(studentAId, schoolYearId));

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT alt_am_address_line1, alt_am_days_mask,
                               alt_pm_address_line1, alt_pm_days_mask,
                               alt_caregiver_name, alt_caregiver_phone
                        FROM dbo.student_transport_profiles
                        WHERE id = ?
                        """)) {
            ps.setLong(1, profileAId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("alt_am_address_line1")).isNull();
                assertThat(rs.getInt("alt_am_days_mask")).isZero();
                assertThat(rs.getString("alt_pm_address_line1")).isNull();
                assertThat(rs.getInt("alt_pm_days_mask")).isZero();
                assertThat(rs.getString("alt_caregiver_name")).isNull();
                assertThat(rs.getString("alt_caregiver_phone")).isNull();
            }
        }

        // Valid alternate AM/PM daycare & split-custody values round-trip cleanly.
        execute("""
                UPDATE dbo.student_transport_profiles
                SET alt_am_address_line1 = N'415 Maple St',
                    alt_am_city = N'Canton',
                    alt_am_postal_code = N'48187',
                    alt_am_days_mask = 21,
                    alt_pm_address_line1 = N'900 Oakwood Dr',
                    alt_pm_city = N'Plymouth',
                    alt_pm_postal_code = N'48170',
                    alt_pm_days_mask = 31,
                    alt_caregiver_name = N'Sunrise Daycare',
                    alt_caregiver_phone = N'734-555-0192'
                WHERE id = %d
                """.formatted(profileAId));

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT alt_am_address_line1, alt_am_city, alt_am_postal_code, alt_am_days_mask,
                               alt_pm_address_line1, alt_pm_city, alt_pm_postal_code, alt_pm_days_mask,
                               alt_caregiver_name, alt_caregiver_phone
                        FROM dbo.student_transport_profiles
                        WHERE id = ?
                        """)) {
            ps.setLong(1, profileAId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString("alt_am_address_line1")).isEqualTo("415 Maple St");
                assertThat(rs.getString("alt_am_city")).isEqualTo("Canton");
                assertThat(rs.getString("alt_am_postal_code")).isEqualTo("48187");
                assertThat(rs.getInt("alt_am_days_mask")).isEqualTo(21);
                assertThat(rs.getString("alt_pm_address_line1")).isEqualTo("900 Oakwood Dr");
                assertThat(rs.getString("alt_pm_city")).isEqualTo("Plymouth");
                assertThat(rs.getString("alt_pm_postal_code")).isEqualTo("48170");
                assertThat(rs.getInt("alt_pm_days_mask")).isEqualTo(31);
                assertThat(rs.getString("alt_caregiver_name")).isEqualTo("Sunrise Daycare");
                assertThat(rs.getString("alt_caregiver_phone")).isEqualTo("734-555-0192");
            }
        }

        // days_mask outside 0..31 rejected by CHECK constraints.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.student_transport_profiles (student_id, school_year_id, alt_am_days_mask)
                VALUES (%d, %d, 32)
                """.formatted(studentBId, schoolYearId))).isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.student_transport_profiles (student_id, school_year_id, alt_pm_days_mask)
                VALUES (%d, %d, 32)
                """.formatted(studentBId, schoolYearId))).isInstanceOf(SQLException.class);
    }

    @Test
    void ridershipScansSchemaInvariantsIndexesAndDedupeEnforced() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            // Exact numeric types only (zero float/real) across touched and new tables.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS col
                    JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.transport_ridership_scans'),
                        OBJECT_ID(N'dbo.transport_sync_profiles'),
                        OBJECT_ID(N'dbo.student_transport_profiles')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // Zero ON DELETE CASCADE on dbo.transport_ridership_scans.
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id = OBJECT_ID(N'dbo.transport_ridership_scans')
                      AND delete_referential_action <> 0
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            // Exactly 4 foreign keys on dbo.transport_ridership_scans (profile, student, school, route).
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id = OBJECT_ID(N'dbo.transport_ridership_scans')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(4);
            }

            // Required indexes exist with expected uniqueness and filter metadata.
            try (ResultSet rs = s.executeQuery("""
                    SELECT name, is_unique, has_filter
                    FROM sys.indexes
                    WHERE object_id = OBJECT_ID(N'dbo.transport_ridership_scans')
                      AND name IN (
                          N'ux_transport_ridership_scans_ext',
                          N'ix_transport_ridership_scans_student_date',
                          N'ix_transport_ridership_scans_school_date'
                      )
                    ORDER BY name
                    """)) {
                List<String> idx = new ArrayList<>();
                while (rs.next()) {
                    idx.add(rs.getString("name") + "|" + rs.getBoolean("is_unique") + "|" + rs.getBoolean("has_filter"));
                }
                assertThat(idx).containsExactly(
                        "ix_transport_ridership_scans_school_date|false|false",
                        "ix_transport_ridership_scans_student_date|false|false",
                        "ux_transport_ridership_scans_ext|true|true");
            }
        }

        // Invalid event_type, leg_type, source_vendor rejected.
        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.transport_ridership_scans
                    (student_id, event_type, leg_type, source_vendor, scanned_at)
                VALUES (%d, N'skipped', N'am', N'zonar', '2026-09-14T11:30:00.000')
                """.formatted(studentAId))).isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.transport_ridership_scans
                    (student_id, event_type, leg_type, source_vendor, scanned_at)
                VALUES (%d, N'boarded', N'overnight', N'zonar', '2026-09-14T11:30:00.000')
                """.formatted(studentAId))).isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> execute("""
                INSERT INTO dbo.transport_ridership_scans
                    (student_id, event_type, leg_type, source_vendor, scanned_at)
                VALUES (%d, N'boarded', N'am', N'unknown_vendor', '2026-09-14T11:30:00.000')
                """.formatted(studentAId))).isInstanceOf(SQLException.class);

        // Idempotent webhook replay dedupe via filtered unique index ux_transport_ridership_scans_ext.
        long firstScanId = insert("""
                INSERT INTO dbo.transport_ridership_scans
                    (student_id, school_id, route_id, event_type, leg_type, bus_number, route_code,
                     stop_description, source_vendor, external_event_id, scanned_at)
                VALUES (%d, %d, %d, N'boarded', N'am', N'BUS-42', N'R-101',
                        N'Maple & 4th', N'zonar', N'zonar-evt-001', '2026-09-14T11:32:10.000')
                """.formatted(studentAId, schoolId, routeId));
        assertThat(firstScanId).isPositive();

        // Duplicate (source_vendor, external_event_id) is rejected by unique index.
        SQLException dupErr = catchThrowableOfType(
                () -> execute("""
                        INSERT INTO dbo.transport_ridership_scans
                            (student_id, event_type, leg_type, source_vendor, external_event_id, scanned_at)
                        VALUES (%d, N'boarded', N'am', N'zonar', N'zonar-evt-001', '2026-09-14T11:32:10.000')
                        """.formatted(studentAId)),
                SQLException.class);
        assertThat((Throwable) dupErr).isNotNull();
        assertThat(dupErr.getErrorCode()).isEqualTo(DUPLICATE_UNIQUE_INDEX);

        // Same external_event_id under a different source_vendor is permitted.
        long otherVendorId = insert("""
                INSERT INTO dbo.transport_ridership_scans
                    (student_id, event_type, leg_type, source_vendor, external_event_id, scanned_at)
                VALUES (%d, N'exited', N'pm', N'firstview', N'zonar-evt-001', '2026-09-14T19:45:00.000')
                """.formatted(studentAId));
        assertThat(otherVendorId).isPositive();

        // Multiple rows with NULL external_event_id are permitted (filtered index).
        long nullEvt1 = insert("""
                INSERT INTO dbo.transport_ridership_scans
                    (student_id, event_type, leg_type, source_vendor, external_event_id, scanned_at)
                VALUES (%d, N'boarded', N'shuttle', N'tyler_drive', NULL, '2026-09-14T15:10:00.000')
                """.formatted(studentBId));
        long nullEvt2 = insert("""
                INSERT INTO dbo.transport_ridership_scans
                    (student_id, event_type, leg_type, source_vendor, external_event_id, scanned_at)
                VALUES (%d, N'exited', N'shuttle', N'tyler_drive', NULL, '2026-09-14T15:28:00.000')
                """.formatted(studentBId));
        assertThat(nullEvt1).isPositive();
        assertThat(nullEvt2).isPositive();
    }

    @Test
    void ridershipScansTableIsStrictlyAppendOnlyWithThrow51026() throws SQLException {
        long scanId = insert("""
                INSERT INTO dbo.transport_ridership_scans
                    (student_id, school_id, route_id, event_type, leg_type, bus_number,
                     source_vendor, external_event_id, scanned_at)
                VALUES (%d, %d, %d, N'boarded', N'am', N'BUS-42',
                        N'durham', N'durham-immutable-1', '2026-09-15T11:30:00.000')
                """.formatted(studentAId, schoolId, routeId));

        SQLException updateErr = catchThrowableOfType(
                () -> execute("UPDATE dbo.transport_ridership_scans SET bus_number = N'BUS-99' WHERE id = " + scanId),
                SQLException.class);
        assertThat((Throwable) updateErr).isNotNull();
        assertThat(updateErr.getErrorCode()).isEqualTo(APPEND_ONLY_RIDERSHIP_VIOLATION);

        SQLException deleteErr = catchThrowableOfType(
                () -> execute("DELETE FROM dbo.transport_ridership_scans WHERE id = " + scanId),
                SQLException.class);
        assertThat((Throwable) deleteErr).isNotNull();
        assertThat(deleteErr.getErrorCode()).isEqualTo(APPEND_ONLY_RIDERSHIP_VIOLATION);
    }

    @Test
    void sisQueryIsDeniedTransportRidershipScansWithSqlError229() {
        for (String table : List.of(
                "dbo.transport_ridership_scans",
                "dbo.transport_sync_profiles",
                "dbo.student_transport_profiles")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on " + table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on " + table).isEqualTo(PERMISSION_DENIED);
        }
    }

    @Test
    void syncProfileAuditTriggerHashesWebhookSecretCiphertextNeverPlaintext() throws Exception {
        String initialCiphertext = "{\"v\":2,\"dek\":\"opaque-webhook-dek-1\",\"ct\":\"SUPER-RAW-WEBHOOK-SECRET-V052-INIT\"}";
        String rotatedCiphertext = "{\"v\":2,\"dek\":\"opaque-webhook-dek-2\",\"ct\":\"SUPER-RAW-WEBHOOK-SECRET-V052-ROTATED\"}";

        long profileId = new ActorContextConnection(dataSource()).callAs(adminId, conn -> {
            long insertedId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.transport_sync_profiles
                        (profile_key, display_name, vendor_type, contractor_brand, sftp_enabled,
                         last_sftp_status, webhook_secret_ciphertext)
                    VALUES (N'audit-webhook-v52', N'Audit Webhook Profile', N'zonar', N'durham', 1, N'ok', ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, initialCiphertext);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    insertedId = keys.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.transport_sync_profiles
                    SET last_sftp_status = N'failed',
                        webhook_secret_ciphertext = ?
                    WHERE id = ?
                    """)) {
                ps.setString(1, rotatedCiphertext);
                ps.setLong(2, insertedId);
                ps.executeUpdate();
            }
            return insertedId;
        });

        List<String> auditedColumns = new ArrayList<>();
        String insertHash = null;
        String updateOldHash = null;
        String updateNewHash = null;
        boolean sawStatusUpdate = false;

        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT operation, column_name, old_value, new_value, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'transport_sync_profiles'
                          AND record_id = ?
                        """)) {
            ps.setLong(1, profileId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String op = rs.getString("operation");
                    String col = rs.getString("column_name");
                    String oldVal = rs.getString("old_value");
                    String newVal = rs.getString("new_value");
                    auditedColumns.add(col);
                    assertThat(rs.getLong("actor_user_id")).isEqualTo(adminId);
                    if (oldVal != null) {
                        assertThat(oldVal).doesNotContain("SUPER-RAW-WEBHOOK-SECRET");
                        assertThat(oldVal).doesNotContain("opaque-webhook-dek");
                    }
                    if (newVal != null) {
                        assertThat(newVal).doesNotContain("SUPER-RAW-WEBHOOK-SECRET");
                        assertThat(newVal).doesNotContain("opaque-webhook-dek");
                    }
                    if ("webhook_secret_ciphertext_sha256".equals(col)) {
                        if ("INSERT".equals(op)) {
                            insertHash = newVal;
                        } else if ("UPDATE".equals(op)) {
                            updateOldHash = oldVal;
                            updateNewHash = newVal;
                        }
                    }
                    if ("UPDATE".equals(op) && "last_sftp_status".equals(col)) {
                        sawStatusUpdate = true;
                        assertThat(oldVal).isEqualTo("ok");
                        assertThat(newVal).isEqualTo("failed");
                    }
                }
            }
        }

        assertThat(auditedColumns).contains(
                "contractor_brand",
                "sftp_enabled",
                "last_sftp_status",
                "webhook_secret_ciphertext_sha256");
        assertThat(auditedColumns).doesNotContain("webhook_secret_ciphertext");
        assertThat(sawStatusUpdate).isTrue();
        assertThat(insertHash).isNotNull().matches("^[0-9A-F]{64}$");
        assertThat(updateOldHash).isEqualTo(insertHash);
        assertThat(updateNewHash).isNotNull().matches("^[0-9A-F]{64}$").isNotEqualTo(insertHash);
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

    private static void assignRole(long userId, String roleKey, Long assignedSchoolId) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                        SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key = ?
                        """)) {
            ps.setLong(1, userId);
            if (assignedSchoolId == null) {
                ps.setNull(2, java.sql.Types.BIGINT);
            } else {
                ps.setLong(2, assignedSchoolId);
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
                "transport-v052", "Transport V052 District", Set.of("transport-v052.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
    }

    private static void execute(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static long insert(String sql) throws SQLException {
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }
}
