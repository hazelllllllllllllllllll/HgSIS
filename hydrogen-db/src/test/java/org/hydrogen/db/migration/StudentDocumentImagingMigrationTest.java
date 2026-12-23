package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
 * Live SQL Server verification for {@code V082__student_document_imaging_repository.sql}:
 * <ul>
 *   <li>Permission dual-sync for {@code students.documents_view} (2850),
 *       {@code students.documents_manage} (2860), and {@code students.documents_confidential} (2870)
 *       into both {@code dbo.permissions} and {@code dbo.role_permissions};</li>
 *   <li>All 3 base tables ({@code dbo.student_documents}, {@code dbo.student_document_blobs},
 *       {@code dbo.student_document_events}) using exact numeric types only (zero FLOAT/REAL),
 *       {@code ON DELETE NO ACTION} on every FK, expected indexes, and strict CHECK constraints;</li>
 *   <li>Set-based {@code dbo.record_changes} triggers recording metadata with {@code actor_user_id}
 *       while strictly excluding {@code ciphertext_bytes} and {@code wrapped_dek_encoded};</li>
 *   <li>Append-only immutability trigger {@code dbo.trg_student_document_events_immutable} rejecting
 *       {@code UPDATE} and {@code DELETE} with SQL error {@code 52082};</li>
 *   <li>Explicit {@code DENY SELECT, INSERT, UPDATE, DELETE} to {@code sis_query} (SQL error {@code 229})
 *       on all 3 tables.</li>
 * </ul>
 */
class StudentDocumentImagingMigrationTest {

    private static final int PERMISSION_DENIED = 229;
    private static final int APPEND_ONLY_ERROR = 52082;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String SAMPLE_SHA256 =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String SECOND_SHA256 =
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    private static final HydrogenMigrator MIGRATOR = new HydrogenMigrator();
    private static final SisQueryRunner RUNNER = new SisQueryRunner();

    private static String db;
    private static long schoolId;
    private static long adminUserId;
    private static long studentId;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        db = SharedSqlServer.createDatabase("student_docs_v082");
        MIGRATOR.migrateDistrict(district(), dataSource());

        long districtId = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'v082-dist', N'V082 Documents District')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Birchwood High')");
        adminUserId = insert(
                "INSERT INTO dbo.users (email, display_name, status) "
                        + "VALUES (N'admin@v082.test', N'Morgan Admin', N'active')");
        assignRole(adminUserId, "district_admin", null);

        studentId = insert(
                "INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status) "
                        + "VALUES (" + schoolId + ", N'DOC-8201', N'Maya', N'Lin', N'10', N'active')");
    }

    @AfterAll
    static void tearDown() {
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void permissionsAreDualSyncedIntoPermissionsAndRolePermissions() throws SQLException {
        assertPermission(
                "students.documents_view",
                "enrollment",
                2850,
                false,
                List.of(
                        "district_admin", "registrar", "school_admin", "counselor",
                        "attendance_clerk", "school_nurse", "case_manager", "sped_director"));

        assertPermission(
                "students.documents_manage",
                "enrollment",
                2860,
                true,
                List.of("district_admin", "registrar", "school_admin"));

        assertPermission(
                "students.documents_confidential",
                "enrollment",
                2870,
                true,
                List.of("district_admin", "registrar", "school_admin"));
    }

    @Test
    void schemaEnforcesExactNumericTypesNoDeleteCascadeAndExpectedIndexes() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.tables
                    WHERE schema_id = SCHEMA_ID(N'dbo')
                      AND name IN (
                          N'student_documents',
                          N'student_document_blobs',
                          N'student_document_events'
                      )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(3);
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.columns AS col
                    JOIN sys.types AS t ON t.user_type_id = col.user_type_id
                    WHERE col.object_id IN (
                        OBJECT_ID(N'dbo.student_documents'),
                        OBJECT_ID(N'dbo.student_document_blobs'),
                        OBJECT_ID(N'dbo.student_document_events')
                    )
                      AND t.name IN (N'float', N'real')
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT COUNT(*)
                    FROM sys.foreign_keys
                    WHERE parent_object_id IN (
                        OBJECT_ID(N'dbo.student_documents'),
                        OBJECT_ID(N'dbo.student_document_blobs'),
                        OBJECT_ID(N'dbo.student_document_events')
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
                        OBJECT_ID(N'dbo.student_documents'),
                        OBJECT_ID(N'dbo.student_document_blobs'),
                        OBJECT_ID(N'dbo.student_document_events')
                    )
                    """)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(10);
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT name, has_filter
                    FROM sys.indexes
                    WHERE object_id IN (
                        OBJECT_ID(N'dbo.student_documents'),
                        OBJECT_ID(N'dbo.student_document_events')
                    )
                      AND name IN (
                          N'ix_student_documents_student',
                          N'ix_student_documents_packet',
                          N'ix_student_documents_linked_entity',
                          N'ix_student_document_events_doc',
                          N'ix_student_document_events_student'
                      )
                    ORDER BY name
                    """)) {
                List<String> idx = new ArrayList<>();
                while (rs.next()) {
                    idx.add(rs.getString("name") + "|" + rs.getBoolean("has_filter"));
                }
                assertThat(idx).containsExactly(
                        "ix_student_document_events_doc|false",
                        "ix_student_document_events_student|true",
                        "ix_student_documents_linked_entity|true",
                        "ix_student_documents_packet|false",
                        "ix_student_documents_student|false");
            }
        }
    }

    @Test
    void checkConstraintsRejectInvalidMetadataBlobAndEventRows() throws SQLException {
        // Neither student_id nor pre_enrollment_packet_id supplied
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_documents
                    (student_id, pre_enrollment_packet_id, school_id, category_key, confidentiality_tier,
                     title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex)
                VALUES (NULL, NULL, %d, N'cumulative_other', N'tier1_standard',
                        N'Orphan Doc', N'orphan.pdf', N'application/pdf', 128, N'%s')
                """.formatted(schoolId, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);

        // Invalid category_key
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_documents
                    (student_id, school_id, category_key, confidentiality_tier,
                     title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex)
                VALUES (%d, %d, N'unknown_category', N'tier1_standard',
                        N'Bad Cat', N'bad.pdf', N'application/pdf', 128, N'%s')
                """.formatted(studentId, schoolId, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);

        // Disallowed MIME type (SVG)
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_documents
                    (student_id, school_id, category_key, confidentiality_tier,
                     title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex)
                VALUES (%d, %d, N'cumulative_other', N'tier1_standard',
                        N'SVG Reject', N'xss.svg', N'image/svg+xml', 128, N'%s')
                """.formatted(studentId, schoolId, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);

        // Oversized (> 10 MiB = 10,485,760 bytes)
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_documents
                    (student_id, school_id, category_key, confidentiality_tier,
                     title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex)
                VALUES (%d, %d, N'cumulative_other', N'tier1_standard',
                        N'Too Large', N'huge.pdf', N'application/pdf', 10485761, N'%s')
                """.formatted(studentId, schoolId, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);

        // Invalid linked_entity_kind
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_documents
                    (student_id, school_id, category_key, confidentiality_tier,
                     title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex,
                     linked_entity_kind, linked_entity_id)
                VALUES (%d, %d, N'cumulative_other', N'tier1_standard',
                        N'Bad Link', N'link.pdf', N'application/pdf', 128, N'%s', N'bogus_kind', 5)
                """.formatted(studentId, schoolId, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);

        // Valid doc for testing blob & event CHECK constraints
        long validDocId = insert("""
                INSERT INTO dbo.student_documents
                    (student_id, school_id, category_key, confidentiality_tier,
                     title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex)
                VALUES (%d, %d, N'prior_school_records', N'tier1_standard',
                        N'Transfer Transcript', N'transcript.pdf', N'application/pdf', 256, N'%s')
                """.formatted(studentId, schoolId, SAMPLE_SHA256));

        // envelope_version = 1 rejected on student_document_blobs
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_document_blobs
                    (document_id, envelope_version, kek_version, wrapped_dek_encoded,
                     ciphertext_bytes, ciphertext_byte_size, ciphertext_sha256_hex)
                VALUES (%d, 1, N'kek-v1', N'wdek2:test', 0x01020304, 4, N'%s')
                """.formatted(validDocId, SAMPLE_SHA256)))
                .isInstanceOf(SQLException.class);

        // Invalid event_kind rejected on student_document_events
        assertThatThrownBy(() -> insert("""
                INSERT INTO dbo.student_document_events
                    (document_id, student_id, event_kind, actor_user_id)
                VALUES (%d, %d, N'delete_forever', %d)
                """.formatted(validDocId, studentId, adminUserId)))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void auditTriggersLogMetadataOnlyAndNeverLeakCiphertextOrWrappedDek() throws Exception {
        byte[] fakeCipher = "CIPHERTEXT-SECRET-V082-NEVER-AUDIT".getBytes(StandardCharsets.UTF_8);
        String fakeWrappedDek = "wdek2:v082-dist:kek-v1:student-documents:0123456789abcdef:SECRET_WRAPPED_DEK_MARKER";

        long docId = new ActorContextConnection(dataSource()).callAs(adminUserId, conn -> {
            long insertedId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_documents
                        (student_id, school_id, category_key, confidentiality_tier,
                         title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex,
                         uploaded_by_user_id)
                    VALUES (?, ?, N'birth_certificate', N'tier3_confidential',
                            N'State Birth Record', N'birth_cert.pdf', N'application/pdf', 512, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setLong(2, schoolId);
                ps.setString(3, SAMPLE_SHA256);
                ps.setLong(4, adminUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    assertThat(keys.next()).isTrue();
                    insertedId = keys.getLong(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.student_document_blobs
                        (document_id, envelope_version, kek_version, wrapped_dek_encoded,
                         ciphertext_bytes, ciphertext_byte_size, ciphertext_sha256_hex)
                    VALUES (?, 2, N'kek-v1', ?, ?, ?, ?)
                    """)) {
                ps.setLong(1, insertedId);
                ps.setString(2, fakeWrappedDek);
                ps.setBytes(3, fakeCipher);
                ps.setInt(4, fakeCipher.length);
                ps.setString(5, SAMPLE_SHA256);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.student_document_blobs
                    SET kek_version = N'kek-v2',
                        wrapped_dek_encoded = N'wdek2:v082-dist:kek-v2:student-documents:0123456789abcdef:ROTATED_MARKER'
                    WHERE document_id = ?
                    """)) {
                ps.setLong(1, insertedId);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE dbo.student_documents SET status = N'archived', archived_by_user_id = ? WHERE id = ?")) {
                ps.setLong(1, adminUserId);
                ps.setLong(2, insertedId);
                ps.executeUpdate();
            }
            return insertedId;
        });

        List<String> blobColumns = new ArrayList<>();
        boolean sawKekUpdate = false;
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT operation, column_name, old_value, new_value, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'student_document_blobs'
                          AND record_id = ?
                        """)) {
            ps.setLong(1, docId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String col = rs.getString("column_name");
                    String op = rs.getString("operation");
                    String oldVal = rs.getString("old_value");
                    String newVal = rs.getString("new_value");
                    blobColumns.add(col);
                    assertThat(rs.getLong("actor_user_id")).isEqualTo(adminUserId);
                    if (oldVal != null) {
                        assertThat(oldVal).doesNotContain("CIPHERTEXT-SECRET");
                        assertThat(oldVal).doesNotContain("SECRET_WRAPPED_DEK_MARKER");
                    }
                    if (newVal != null) {
                        assertThat(newVal).doesNotContain("CIPHERTEXT-SECRET");
                        assertThat(newVal).doesNotContain("SECRET_WRAPPED_DEK_MARKER");
                        assertThat(newVal).doesNotContain("ROTATED_MARKER");
                    }
                    if ("UPDATE".equals(op) && "kek_version".equals(col)) {
                        sawKekUpdate = true;
                        assertThat(oldVal).isEqualTo("kek-v1");
                        assertThat(newVal).isEqualTo("kek-v2");
                    }
                }
            }
        }
        assertThat(blobColumns).containsOnly("kek_version", "ciphertext_sha256_hex");
        assertThat(blobColumns).doesNotContain("ciphertext_bytes", "wrapped_dek_encoded");
        assertThat(sawKekUpdate).isTrue();

        boolean sawDocStatusArchive = false;
        try (Connection c = connect();
                PreparedStatement ps = c.prepareStatement("""
                        SELECT operation, column_name, old_value, new_value, actor_user_id
                        FROM dbo.record_changes
                        WHERE table_name = N'student_documents'
                          AND record_id = ?
                          AND operation = 'UPDATE'
                          AND column_name = N'status'
                        """)) {
            ps.setLong(1, docId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    sawDocStatusArchive = "active".equals(rs.getString("old_value"))
                            && "archived".equals(rs.getString("new_value"))
                            && rs.getLong("actor_user_id") == adminUserId;
                }
            }
        }
        assertThat(sawDocStatusArchive).isTrue();
    }

    @Test
    void eventsTableIsAppendOnlyRejectingUpdateAndDeleteWith52082() throws SQLException {
        long docId = insert("""
                INSERT INTO dbo.student_documents
                    (student_id, school_id, category_key, confidentiality_tier,
                     title, original_filename, content_type, plaintext_byte_size, plaintext_sha256_hex)
                VALUES (%d, %d, N'home_language_survey', N'tier1_standard',
                        N'Home Language Survey', N'hls.pdf', N'application/pdf', 320, N'%s')
                """.formatted(studentId, schoolId, SECOND_SHA256));

        long eventId = insert("""
                INSERT INTO dbo.student_document_events
                    (document_id, student_id, event_kind, actor_user_id, detail_note)
                VALUES (%d, %d, N'upload', %d, N'Initial upload')
                """.formatted(docId, studentId, adminUserId));

        SQLException updateEx = catchThrowableOfType(() -> {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement(
                            "UPDATE dbo.student_document_events SET detail_note = N'Tampered' WHERE id = ?")) {
                ps.setLong(1, eventId);
                ps.executeUpdate();
            }
        }, SQLException.class);
        assertThat((Throwable) updateEx).isNotNull();
        assertThat(sqlErrorCode(updateEx)).isEqualTo(APPEND_ONLY_ERROR);

        SQLException deleteEx = catchThrowableOfType(() -> {
            try (Connection c = connect();
                    PreparedStatement ps = c.prepareStatement(
                            "DELETE FROM dbo.student_document_events WHERE id = ?")) {
                ps.setLong(1, eventId);
                ps.executeUpdate();
            }
        }, SQLException.class);
        assertThat((Throwable) deleteEx).isNotNull();
        assertThat(sqlErrorCode(deleteEx)).isEqualTo(APPEND_ONLY_ERROR);
    }

    @Test
    void sisQueryIsDeniedAllThreeDocumentTables() {
        for (String table : List.of(
                "dbo.student_documents",
                "dbo.student_document_blobs",
                "dbo.student_document_events")) {
            SisQueryException denied = catchThrowableOfType(
                    () -> RUNNER.queryAsUser(district(), adminUserId, "SELECT TOP (1) * FROM " + table, TIMEOUT),
                    SisQueryException.class);
            assertThat(denied).as("sis_query denied on %s", table).isNotNull();
            assertThat(sqlErrorCode(denied)).as("SQL error 229 on %s", table).isEqualTo(PERMISSION_DENIED);
        }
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
                "v082-dist", "V082 Documents District", Set.of("v082-dist.test"),
                SharedSqlServer.jdbcUrl(db), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(
                SharedSqlServer.jdbcUrl(db), SharedSqlServer.username(), SharedSqlServer.password());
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
