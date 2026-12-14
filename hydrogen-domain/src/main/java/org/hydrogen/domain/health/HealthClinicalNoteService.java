package org.hydrogen.domain.health;

import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.WrappedDek;
import org.hydrogen.domain.health.HealthModels.DecryptedClinicalNote;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tier-3 encrypted school nurse clinical notes service backed by {@code hydrogen-dr}
 * ({@link DistrictEnvelopeCipher} AES-256-GCM envelope v2 encryption).
 *
 * <p>Plaintext is encrypted in JVM memory BEFORE any SQL {@code INSERT}, and GCM AAD binds every note to
 * {@code districtSlug|studentId|schoolId|noteType}. Transplanting ciphertext across students, schools,
 * note types, or districts fails authentication with {@link EnvelopeCryptoException}.
 */
public class HealthClinicalNoteService {

    public static final String CRYPTO_PURPOSE = "health-clinical-notes";
    public static final Set<String> VALID_NOTE_TYPES = Set.of(
            "nurse_assessment", "physician_order_note", "care_conference", "sensitive_health");

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HealthAccessService access;
    private final DistrictEnvelopeCipher cipher;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    public HealthClinicalNoteService(HealthAccessService access, DistrictEnvelopeCipher cipher) {
        this.access = Objects.requireNonNull(access, "access");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
    }

    public static String aadContext(String districtSlug, long studentId, long schoolId, String noteType) {
        return normalizeSlug(districtSlug) + "|" + studentId + "|" + schoolId + "|" + normalizeNoteType(noteType);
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
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.canAccessTier3()) {
            throw new SecurityException("Not authorized to write Tier-3 health clinical notes for student " + studentId);
        }
        long schoolId = JdbcClient.create(ds)
                .sql("SELECT school_id FROM dbo.students WHERE id = ?")
                .param(studentId)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("Student not found: " + studentId));

        String slug = normalizeSlug(districtSlug);
        String cleanType = normalizeNoteType(noteType);
        String cleanTitle = requireTrimmed(title, "Clinical note title", 200);
        if (bodyPlaintext == null || bodyPlaintext.isBlank()) {
            throw new IllegalArgumentException("Clinical note body is required.");
        }

        WrappedDek dek = currentDekForDistrict(slug);
        String aad = aadContext(slug, studentId, schoolId, cleanType);
        byte[] encrypted = cipher.encrypt(dek, bodyPlaintext.getBytes(StandardCharsets.UTF_8), aad);
        String payload = encodeEnvelope(dek, encrypted);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.health_clinical_notes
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
            throw new IllegalStateException("Failed to save encrypted health clinical note", e);
        }
    }

    public List<DecryptedClinicalNote> listDecryptedNotes(
            DataSource ds, String districtSlug, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.canAccessTier3()) {
            throw new SecurityException("Not authorized to decrypt Tier-3 health clinical notes for student " + studentId);
        }
        String slug = normalizeSlug(districtSlug);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT n.id, n.student_id, n.school_id, n.note_type, n.title,
                               n.body_ciphertext, n.kek_version, u.display_name AS author_name, n.created_at
                        FROM dbo.health_clinical_notes AS n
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
                    return new DecryptedClinicalNote(
                            id, sId, schId, type, title, plaintext, kekVersion, author,
                            ts != null ? ts.toInstant() : Instant.now());
                })
                .list();
    }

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
                throw new EnvelopeCryptoException("Unsupported health clinical note envelope version");
            }
            WrappedDek dek = WrappedDek.decode(node.path("dek").asString(""));
            byte[] ct = Base64.getUrlDecoder().decode(node.path("ct").asString(""));
            byte[] plain = cipher.decrypt(dek, ct, expectedAad);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (EnvelopeCryptoException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Failed to decrypt health clinical note envelope", e);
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
            throw new IllegalArgumentException("Unsupported health clinical note type: " + type);
        }
        return clean;
    }

    private static String requireTrimmed(String s, String field, int max) {
        if (s == null || s.trim().isEmpty()) throw new IllegalArgumentException(field + " is required.");
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
