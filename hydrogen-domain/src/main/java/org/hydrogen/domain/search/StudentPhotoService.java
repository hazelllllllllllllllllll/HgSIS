package org.hydrogen.domain.search;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.ferpa.FerpaComplianceModels;
import org.hydrogen.domain.ferpa.FerpaComplianceService;
import org.hydrogen.domain.roles.PermissionCatalog;
import org.hydrogen.domain.search.UnifiedSearchModels.StudentPhotoBinary;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Storage and authorization service for student portrait photos ({@code dbo.student_photos}, {@code V051}).
 *
 * <p>Enforces strict magic-byte validation for JPEG, PNG, and WebP payloads (1 to 512 KiB), rejects SVG/HTML
 * and disguised payloads, records SHA-256 checksums, and runs all audited writes through
 * {@link ActorContextConnection} so SQL Server's set-based {@code dbo.record_changes} trigger captures
 * {@code sis_actor_user_id} while strictly excluding binary {@code photo_bytes}.
 */
@Service
public class StudentPhotoService {

    private static final int SQL_INVALID_OBJECT_NAME = 208;
    private static final int BATCH_CHUNK_SIZE = 200;

    private static final String MIME_JPEG = "image/jpeg";
    private static final String MIME_PNG = "image/png";
    private static final String MIME_WEBP = "image/webp";

    private static final Set<String> ALLOWED_SOURCE_KINDS = Set.of("upload", "pspa_import", "demo_avatar");

    private final FerpaComplianceService ferpaService;

    public StudentPhotoService() {
        this(new FerpaComplianceService());
    }

    public StudentPhotoService(FerpaComplianceService ferpaService) {
        this.ferpaService = Objects.requireNonNull(ferpaService, "ferpaService");
    }

    /**
     * Returns {@code true} if {@code studentId} has opted out of external photo or all-directory releases
     * ({@code student_photos} or {@code all_directory} under {@code 34 CFR § 99.37}).
     */
    public boolean isPhotoDirectoryOptedOut(DataSource ds, long studentId) {
        return ferpaService.isDirectoryOptedOut(ds, studentId, FerpaComplianceModels.USE_KEY_STUDENT_PHOTOS);
    }

    /**
     * Loads the current portrait binary for {@code studentId}, or {@link Optional#empty()} when none exists
     * or when {@code dbo.student_photos} is not present yet in pre-V051 test databases.
     */
    public Optional<StudentPhotoBinary> loadCurrentPhoto(DataSource ds, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (studentId <= 0) {
            return Optional.empty();
        }
        try {
            return JdbcClient.create(ds)
                    .sql("""
                            SELECT TOP (1) id, student_id, content_type, photo_bytes, sha256_hex, uploaded_at
                            FROM dbo.student_photos
                            WHERE student_id = ?
                              AND is_current = 1
                            ORDER BY id DESC
                            """)
                    .param(studentId)
                    .query((rs, rowNum) -> new StudentPhotoBinary(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            trimToEmpty(rs.getString("content_type")),
                            rs.getBytes("photo_bytes"),
                            trimToEmpty(rs.getString("sha256_hex")),
                            readUtcInstant(rs, "uploaded_at")))
                    .optional();
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    /**
     * Batched lookup returning the subset of {@code studentIds} that currently have a portrait with
     * {@code is_current = 1}. Degrades safely to {@link Set#of()} on pre-V051 schemas.
     */
    public Set<Long> findStudentIdsWithPhotos(DataSource ds, Collection<Long> studentIds) {
        Objects.requireNonNull(ds, "ds");
        if (studentIds == null || studentIds.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<Long> uniqueIds = new LinkedHashSet<>();
        for (Long id : studentIds) {
            if (id != null && id > 0) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return Set.of();
        }

        List<Long> idList = new ArrayList<>(uniqueIds);
        LinkedHashSet<Long> matched = new LinkedHashSet<>();
        JdbcClient jdbc = JdbcClient.create(ds);
        try {
            for (int start = 0; start < idList.size(); start += BATCH_CHUNK_SIZE) {
                List<Long> chunk = idList.subList(start, Math.min(start + BATCH_CHUNK_SIZE, idList.size()));
                String placeholders = String.join(", ", Collections.nCopies(chunk.size(), "?"));
                List<Long> found = jdbc.sql(
                                "SELECT DISTINCT student_id FROM dbo.student_photos "
                                        + "WHERE is_current = 1 AND student_id IN (" + placeholders + ")")
                        .params(chunk)
                        .query(Long.class)
                        .list();
                matched.addAll(found);
            }
            return Set.copyOf(matched);
        } catch (DataAccessException ex) {
            if (isMissingObject(ex)) {
                return Set.of();
            }
            throw ex;
        }
    }

    /**
     * Validates magic bytes and payload size (1..524,288 bytes), marks any prior current portrait for
     * {@code studentId} non-current, and inserts the new current portrait inside an audited
     * {@link ActorContextConnection} transaction.
     */
    public StudentPhotoBinary uploadPhoto(
            DataSource ds,
            long actorUserId,
            long studentId,
            String declaredContentType,
            byte[] bytes,
            String sourceKind) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            throw new IllegalArgumentException("actorUserId must be positive");
        }
        if (studentId <= 0) {
            throw new IllegalArgumentException("studentId must be positive");
        }
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Photo bytes must not be empty");
        }
        if (bytes.length > UnifiedSearchModels.MAX_PHOTO_BYTES) {
            throw new IllegalArgumentException(
                    "Photo exceeds maximum size of " + UnifiedSearchModels.MAX_PHOTO_BYTES + " bytes");
        }

        String verifiedContentType = validateAndDetectContentType(declaredContentType, bytes);
        String normalizedSource = normalizeSourceKind(sourceKind);
        String sha256Hex = sha256Hex(bytes);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean originalAutoCommit = conn.getAutoCommit();
                if (originalAutoCommit) {
                    conn.setAutoCommit(false);
                }
                try {
                    try (PreparedStatement clear = conn.prepareStatement(
                            "UPDATE dbo.student_photos SET is_current = 0 WHERE student_id = ? AND is_current = 1")) {
                        clear.setLong(1, studentId);
                        clear.executeUpdate();
                    }

                    long newId;
                    try (PreparedStatement insert = conn.prepareStatement("""
                            INSERT INTO dbo.student_photos
                                (student_id, content_type, photo_bytes, byte_size, sha256_hex,
                                 source_kind, is_current, uploaded_by_user_id)
                            VALUES (?, ?, ?, ?, ?, ?, 1, ?)
                            """, Statement.RETURN_GENERATED_KEYS)) {
                        insert.setLong(1, studentId);
                        insert.setString(2, verifiedContentType);
                        insert.setBytes(3, bytes);
                        insert.setInt(4, bytes.length);
                        insert.setString(5, sha256Hex);
                        insert.setString(6, normalizedSource);
                        insert.setLong(7, actorUserId);
                        insert.executeUpdate();
                        try (ResultSet keys = insert.getGeneratedKeys()) {
                            if (!keys.next()) {
                                throw new SQLException("Failed to read generated id from dbo.student_photos");
                            }
                            newId = keys.getLong(1);
                        }
                    }

                    Instant uploadedAt = Instant.now();
                    try (PreparedStatement query = conn.prepareStatement(
                            "SELECT uploaded_at FROM dbo.student_photos WHERE id = ?")) {
                        query.setLong(1, newId);
                        try (ResultSet rs = query.executeQuery()) {
                            if (rs.next()) {
                                Instant dbUploadedAt = readUtcInstant(rs, "uploaded_at");
                                if (dbUploadedAt != null) {
                                    uploadedAt = dbUploadedAt;
                                }
                            }
                        }
                    }

                    if (originalAutoCommit) {
                        conn.commit();
                    }
                    return new StudentPhotoBinary(
                            newId, studentId, verifiedContentType, bytes, sha256Hex, uploadedAt);
                } catch (Throwable t) {
                    if (originalAutoCommit) {
                        try {
                            conn.rollback();
                        } catch (SQLException rollbackEx) {
                            t.addSuppressed(rollbackEx);
                        }
                    }
                    throw t;
                } finally {
                    if (originalAutoCommit) {
                        conn.setAutoCommit(true);
                    }
                }
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to store student photo for student " + studentId, ex);
        }
    }

    /**
     * Marks the current portrait for {@code studentId} non-current inside {@link ActorContextConnection}.
     *
     * @return {@code true} if a current portrait was deactivated, {@code false} if none existed.
     */
    public boolean deleteCurrentPhoto(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0 || studentId <= 0) {
            return false;
        }
        try {
            int updated = new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE dbo.student_photos SET is_current = 0 WHERE student_id = ? AND is_current = 1")) {
                    ps.setLong(1, studentId);
                    return ps.executeUpdate();
                }
            });
            return updated > 0;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to remove student photo for student " + studentId, ex);
        }
    }

    /**
     * Returns {@code true} when {@code actorUserId} is an active user holding an active, non-ended role
     * assignment with {@code students.photos_manage} or {@code students.edit_details}.
     */
    public boolean canManagePhotos(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        Long count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS ura
                        JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                        JOIN dbo.users AS u ON u.id = ura.user_id
                        WHERE ura.user_id = ?
                          AND ura.active = 1
                          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                          AND u.status = N'active'
                          AND rp.permission_key IN (?, ?)
                        """)
                .params(
                        actorUserId,
                        UnifiedSearchModels.PERM_STUDENTS_PHOTOS_MANAGE,
                        PermissionCatalog.STUDENTS_EDIT_DETAILS)
                .query(Long.class)
                .single();
        return count != null && count > 0;
    }

    // ---- Validation & Helpers ---------------------------------------------------------------------------

    static String validateAndDetectContentType(String declaredContentType, byte[] bytes) {
        String normalizedDeclared = normalizeDeclaredContentType(declaredContentType);
        if (normalizedDeclared != null) {
            if (normalizedDeclared.contains("svg")
                    || normalizedDeclared.contains("html")
                    || normalizedDeclared.contains("xml")
                    || normalizedDeclared.contains("script")) {
                throw new IllegalArgumentException(
                        "Disallowed photo content type: " + declaredContentType);
            }
        }

        String detected = detectMagicContentType(bytes);
        if (detected == null) {
            throw new IllegalArgumentException(
                    "Invalid photo binary: only JPEG, PNG, and WebP images are supported");
        }

        if (normalizedDeclared != null && !"application/octet-stream".equals(normalizedDeclared)) {
            if (!normalizedDeclared.equals(detected)) {
                throw new IllegalArgumentException(
                        "Declared content type '" + declaredContentType
                                + "' does not match detected image format '" + detected + "'");
            }
        }
        return detected;
    }

    private static String normalizeDeclaredContentType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String base = raw.trim();
        int semi = base.indexOf(';');
        if (semi >= 0) {
            base = base.substring(0, semi).trim();
        }
        if (base.isEmpty()) {
            return null;
        }
        String lower = base.toLowerCase(Locale.ROOT);
        if ("image/jpg".equals(lower)) {
            return MIME_JPEG;
        }
        return lower;
    }

    private static String detectMagicContentType(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) {
            return MIME_JPEG;
        }
        if (bytes.length >= 8
                && bytes[0] == (byte) 0x89
                && bytes[1] == 0x50
                && bytes[2] == 0x4E
                && bytes[3] == 0x47
                && bytes[4] == 0x0D
                && bytes[5] == 0x0A
                && bytes[6] == 0x1A
                && bytes[7] == 0x0A) {
            return MIME_PNG;
        }
        if (bytes.length >= 12
                && bytes[0] == 0x52 // R
                && bytes[1] == 0x49 // I
                && bytes[2] == 0x46 // F
                && bytes[3] == 0x46 // F
                && bytes[8] == 0x57 // W
                && bytes[9] == 0x45 // E
                && bytes[10] == 0x42 // B
                && bytes[11] == 0x50) { // P
            return MIME_WEBP;
        }
        return null;
    }

    private static String normalizeSourceKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return "upload";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_SOURCE_KINDS.contains(normalized)) {
            throw new IllegalArgumentException("Invalid photo source_kind: " + raw);
        }
        return normalized;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static Instant readUtcInstant(ResultSet rs, String column) throws SQLException {
        LocalDateTime ldt = rs.getObject(column, LocalDateTime.class);
        if (ldt != null) {
            return ldt.toInstant(ZoneOffset.UTC);
        }
        Timestamp ts = rs.getTimestamp(column);
        return ts != null ? ts.toInstant() : Instant.EPOCH;
    }

    private static boolean isMissingObject(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQL_INVALID_OBJECT_NAME) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
