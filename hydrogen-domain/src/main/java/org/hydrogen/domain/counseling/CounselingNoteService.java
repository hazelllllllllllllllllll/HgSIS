package org.hydrogen.domain.counseling;

import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.documents.DistrictHeader;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.counseling.CounselingModels.ConfidentialNoteMetadata;
import org.hydrogen.domain.counseling.CounselingModels.CounselingAccessGrantRecord;
import org.hydrogen.domain.counseling.CounselingModels.DecryptedConfidentialNote;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.WrappedDek;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tier-3 AES-256-GCM encrypted confidential counselor notes service backed by {@code hydrogen-dr}
 * ({@link DistrictEnvelopeCipher} envelope v2 encryption).
 *
 * <p>Strictly compartmentalized from both {@code sped.restricted} and {@code health.clinical_notes}.
 * Plaintext is encrypted in JVM memory BEFORE SQL {@code INSERT}, GCM AAD binds every note to
 * {@code districtSlug|studentId|schoolId|noteType}, and the default GET path lists metadata only
 * (zero plaintext or ciphertext ever leaves the database until an explicit audited POST decrypt).
 */
public class CounselingNoteService {

    public static final String CRYPTO_PURPOSE = "counseling-confidential-notes";
    public static final Set<String> VALID_NOTE_TYPES = Set.of(
            "individual_session",
            "crisis_risk_assessment",
            "family_sensitive",
            "external_clinician_consult",
            "mandated_report_log");
    public static final Set<String> VALID_GRANT_LEVELS = Set.of("counseling_desk", "confidential_notes");

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final CounselingAccessService access;
    private final DistrictEnvelopeCipher cipher;
    private final PdfDocumentRenderer pdfRenderer;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    public CounselingNoteService(
            CounselingAccessService access,
            DistrictEnvelopeCipher cipher,
            PdfDocumentRenderer pdfRenderer) {
        this.access = Objects.requireNonNull(access, "access");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
        this.pdfRenderer = Objects.requireNonNull(pdfRenderer, "pdfRenderer");
    }

    public static String aadContext(String districtSlug, long studentId, long schoolId, String noteType) {
        return normalizeSlug(districtSlug) + "|" + studentId + "|" + schoolId + "|" + normalizeNoteType(noteType);
    }

    /** Locked GET metadata view: NEVER decrypts or reads body_ciphertext. */
    public List<ConfidentialNoteMetadata> listLockedMetadata(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new SecurityException("Not authorized to access Tier-3 confidential counselor notes for student " + studentId);
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT n.id, n.student_id, n.school_id, n.note_type, n.title,
                               n.kek_version, u.display_name AS author_name, n.created_at
                        FROM dbo.counseling_confidential_notes AS n
                        LEFT JOIN dbo.users AS u ON u.id = n.author_user_id
                        WHERE n.student_id = ?
                        ORDER BY n.created_at DESC, n.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Timestamp ts = rs.getTimestamp("created_at");
                    return new ConfidentialNoteMetadata(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("school_id"),
                            rs.getString("note_type"),
                            rs.getString("title"),
                            rs.getString("kek_version"),
                            rs.getString("author_name"),
                            ts != null ? ts.toInstant() : Instant.now());
                })
                .list();
    }

    public long createNote(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long studentId,
            String noteType,
            String title,
            String bodyPlaintext) {
        Objects.requireNonNull(ds, "ds");
        var sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new SecurityException("Not authorized to write Tier-3 confidential counselor notes for student " + studentId);
        }
        long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        String slug = normalizeSlug(districtSlug);
        String cleanType = normalizeNoteType(noteType);
        String cleanTitle = requireTrimmed(title, "Note title", 200);
        if (bodyPlaintext == null || bodyPlaintext.isBlank()) {
            throw new IllegalArgumentException("Note body is required.");
        }

        WrappedDek dek = currentDekForDistrict(slug);
        String aad = aadContext(slug, studentId, schoolId, cleanType);
        byte[] encrypted = cipher.encrypt(dek, bodyPlaintext.getBytes(StandardCharsets.UTF_8), aad);
        String payload = encodeEnvelope(dek, encrypted);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.counseling_confidential_notes
                            (student_id, school_id, note_type, title, body_ciphertext, kek_version, author_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, studentId);
                    ps.setLong(2, schoolId);
                    ps.setString(3, cleanType);
                    ps.setString(4, cleanTitle);
                    ps.setString(5, payload);
                    ps.setString(6, dek.kekVersion());
                    ps.setLong(7, actorUserId);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save encrypted confidential counselor note", e);
        }
    }

    /** On-demand POST decrypt path: verifies AAD and decrypts notes in memory only. */
    public List<DecryptedConfidentialNote> listDecryptedNotes(
            DataSource ds, String districtSlug, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new SecurityException("Not authorized to decrypt Tier-3 confidential counselor notes for student " + studentId);
        }
        String slug = normalizeSlug(districtSlug);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT n.id, n.student_id, n.school_id, n.note_type, n.title,
                               n.body_ciphertext, n.kek_version, u.display_name AS author_name, n.created_at
                        FROM dbo.counseling_confidential_notes AS n
                        LEFT JOIN dbo.users AS u ON u.id = n.author_user_id
                        WHERE n.student_id = ?
                        ORDER BY n.created_at DESC, n.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    long id = rs.getLong("id");
                    long sId = rs.getLong("student_id");
                    long schId = rs.getLong("school_id");
                    String type = rs.getString("note_type");
                    String title = rs.getString("title");
                    String rawEnvelope = rs.getString("body_ciphertext");
                    String kekVersion = rs.getString("kek_version");
                    String author = rs.getString("author_name");
                    Timestamp ts = rs.getTimestamp("created_at");
                    String aad = aadContext(slug, sId, schId, type);
                    String plaintext = decryptEnvelope(rawEnvelope, aad);
                    return new DecryptedConfidentialNote(
                            id, sId, schId, type, title, plaintext, kekVersion, author,
                            ts != null ? ts.toInstant() : Instant.now());
                })
                .list();
    }

    // ---- Explicit per-student counseling_access_grants --------------------------------------------------

    public List<CounselingAccessGrantRecord> listAccessGrants(DataSource ds, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new SecurityException("Not authorized to view counseling access grants for student " + studentId);
        }
        return JdbcClient.create(ds)
                .sql("""
                        SELECT g.id, g.student_id, g.user_id, u.display_name AS user_name,
                               g.grant_level, g.reason, gb.display_name AS granted_by_name,
                               g.granted_at, g.expires_at, g.revoked_at
                        FROM dbo.counseling_access_grants AS g
                        JOIN dbo.users AS u ON u.id = g.user_id
                        LEFT JOIN dbo.users AS gb ON gb.id = g.granted_by_user_id
                        WHERE g.student_id = ? AND g.revoked_at IS NULL
                        ORDER BY g.granted_at DESC, g.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> {
                    Timestamp granted = rs.getTimestamp("granted_at");
                    Timestamp expires = rs.getTimestamp("expires_at");
                    Timestamp revoked = rs.getTimestamp("revoked_at");
                    return new CounselingAccessGrantRecord(
                            rs.getLong("id"),
                            rs.getLong("student_id"),
                            rs.getLong("user_id"),
                            rs.getString("user_name"),
                            rs.getString("grant_level"),
                            rs.getString("reason"),
                            rs.getString("granted_by_name"),
                            granted != null ? granted.toInstant() : Instant.now(),
                            expires != null ? expires.toInstant() : null,
                            revoked != null ? revoked.toInstant() : null);
                })
                .list();
    }

    public long grantAccess(
            DataSource ds,
            long actorUserId,
            long studentId,
            long targetUserId,
            String grantLevel,
            String reason,
            Instant expiresAt) {
        Objects.requireNonNull(ds, "ds");
        var sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new SecurityException("Not authorized to grant Tier-3 counseling access for student " + studentId);
        }
        String level = grantLevel == null ? "" : grantLevel.trim().toLowerCase(Locale.ROOT);
        if (!VALID_GRANT_LEVELS.contains(level)) {
            throw new IllegalArgumentException("Unsupported grant level: " + grantLevel);
        }
        String cleanReason = requireTrimmed(reason, "Grant reason", 300);
        if (expiresAt != null && !expiresAt.isAfter(Instant.now())) {
            throw new IllegalArgumentException("Grant expiration must be in the future.");
        }

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                // Revoke any existing active grant for this (student, user) so unique filtered index stays clean.
                try (PreparedStatement rev = conn.prepareStatement("""
                        UPDATE dbo.counseling_access_grants
                        SET revoked_at = SYSUTCDATETIME(), revoked_by_user_id = ?
                        WHERE student_id = ? AND user_id = ? AND revoked_at IS NULL
                        """)) {
                    rev.setLong(1, actorUserId);
                    rev.setLong(2, studentId);
                    rev.setLong(3, targetUserId);
                    rev.executeUpdate();
                }
                try (PreparedStatement ins = conn.prepareStatement("""
                        INSERT INTO dbo.counseling_access_grants
                            (student_id, user_id, grant_level, reason, granted_by_user_id, expires_at)
                        VALUES (?, ?, ?, ?, ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ins.setLong(1, studentId);
                    ins.setLong(2, targetUserId);
                    ins.setString(3, level);
                    ins.setString(4, cleanReason);
                    ins.setLong(5, actorUserId);
                    if (expiresAt != null) {
                        ins.setObject(6, java.time.LocalDateTime.ofInstant(expiresAt, java.time.ZoneOffset.UTC));
                    } else {
                        ins.setNull(6, Types.TIMESTAMP);
                    }
                    return readInsertedId(ins);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save counseling access grant", e);
        }
    }

    public void revokeAccessGrant(DataSource ds, long actorUserId, long studentId, long grantId) {
        Objects.requireNonNull(ds, "ds");
        var sa = access.studentAccessFor(ds, actorUserId, studentId);
        if (!sa.moduleEnabled() || !sa.canAccessTier3()) {
            throw new SecurityException("Not authorized to revoke counseling access grants for student " + studentId);
        }
        try {
            new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE dbo.counseling_access_grants
                        SET revoked_at = SYSUTCDATETIME(), revoked_by_user_id = ?
                        WHERE id = ? AND student_id = ? AND revoked_at IS NULL
                        """)) {
                    ps.setLong(1, actorUserId);
                    ps.setLong(2, grantId);
                    ps.setLong(3, studentId);
                    ps.executeUpdate();
                    return null;
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to revoke counseling access grant", e);
        }
    }

    // ---- Audited Tier-3 Confidential Notes Addendum PDF -------------------------------------------------

    public byte[] renderConfidentialNotesPdf(
            DataSource ds,
            String districtSlug,
            String districtName,
            long actorUserId,
            String actorDisplayName,
            long studentId) {
        List<DecryptedConfidentialNote> notes = listDecryptedNotes(ds, districtSlug, actorUserId, studentId);
        JdbcClient jdbc = JdbcClient.create(ds);

        record StuHeader(String sisId, String displayName, String gradeLevel, String schoolName, String buildingCode) {}
        StuHeader stu = jdbc.sql("""
                        SELECT s.sis_id, s.first_name, s.last_name, s.grade_level,
                               sc.name AS school_name, sc.state_school_code
                        FROM dbo.students AS s
                        JOIN dbo.schools AS sc ON sc.id = s.school_id
                        WHERE s.id = ?
                        """)
                .param(studentId)
                .query((rs, n) -> new StuHeader(
                        rs.getString("sis_id"),
                        rs.getString("last_name") + ", " + rs.getString("first_name"),
                        rs.getString("grade_level"),
                        rs.getString("school_name"),
                        rs.getString("state_school_code")))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        DistrictHeader header = new DistrictHeader(
                districtName == null || districtName.isBlank() ? "Hydrogen District" : districtName,
                "",
                stu.schoolName(),
                stu.buildingCode());

        List<List<String>> rows = new ArrayList<>();
        if (notes.isEmpty()) {
            rows.add(List.of("-", "None", "No confidential counselor notes on file.", "-"));
        } else {
            for (DecryptedConfidentialNote note : notes) {
                rows.add(List.of(
                        note.createdAt().toString(),
                        note.noteType(),
                        note.title() + ": " + note.bodyPlaintext(),
                        note.authorName() == null ? "-" : note.authorName()));
            }
        }

        Instant now = Instant.now();
        String subtitle = "CONFIDENTIAL COUNSELING RECORD - RESTRICTED | Student: " + stu.displayName()
                + " | SIS ID: " + (stu.sisId() == null ? "-" : stu.sisId())
                + " | Printed by: " + (actorDisplayName == null ? "User #" + actorUserId : actorDisplayName)
                + " | UTC: " + now;

        TabularReportDocument doc = new TabularReportDocument(
                "CONFIDENTIAL COUNSELING RECORD - RESTRICTED",
                subtitle,
                now,
                header,
                List.of("Recorded (UTC)", "Note Type", "Confidential Entry", "Author"),
                rows);
        return pdfRenderer.renderTabularReport(doc);
    }

    // ---- Internal envelope helpers ----------------------------------------------------------------------

    private WrappedDek currentDekForDistrict(String districtSlug) {
        return districtDeks.computeIfAbsent(districtSlug, s -> cipher.generateDek(s, CRYPTO_PURPOSE));
    }

    private static String encodeEnvelope(WrappedDek dek, byte[] ciphertext) {
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertext));
        return JSON.writeValueAsString(node);
    }

    private String decryptEnvelope(String envelopeJson, String expectedAad) {
        try {
            JsonNode node = JSON.readTree(envelopeJson);
            if (node == null || node.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
                throw new EnvelopeCryptoException("Unsupported confidential counselor note envelope version");
            }
            WrappedDek dek = WrappedDek.decode(node.path("dek").asString(""));
            byte[] ct = Base64.getUrlDecoder().decode(node.path("ct").asString(""));
            byte[] plain = cipher.decrypt(dek, ct, expectedAad);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (EnvelopeCryptoException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Failed to decrypt confidential counselor note envelope", e);
        }
    }

    private static long readInsertedId(PreparedStatement ps) throws SQLException {
        boolean hasResult = ps.execute();
        while (true) {
            if (hasResult) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs.next()) return rs.getLong(1);
                }
            } else if (ps.getUpdateCount() == -1) {
                throw new SQLException("INSERT did not return SCOPE_IDENTITY()");
            }
            hasResult = ps.getMoreResults();
        }
    }

    private static String normalizeSlug(String slug) {
        if (slug == null || slug.isBlank()) throw new IllegalArgumentException("District slug is required.");
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeNoteType(String type) {
        if (type == null) throw new IllegalArgumentException("Note type is required.");
        String clean = type.trim().toLowerCase(Locale.ROOT);
        if (!VALID_NOTE_TYPES.contains(clean)) {
            throw new IllegalArgumentException("Unsupported confidential counselor note type: " + type);
        }
        return clean;
    }

    private static String requireTrimmed(String s, String field, int max) {
        if (s == null || s.trim().isEmpty()) throw new IllegalArgumentException(field + " is required.");
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
