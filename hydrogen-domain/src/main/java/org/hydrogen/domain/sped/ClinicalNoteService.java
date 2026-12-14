package org.hydrogen.domain.sped;

import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tier 3 encrypted clinical notes service backed by {@code hydrogen-dr} ({@link DistrictEnvelopeCipher}
 * AES-256-GCM envelope encryption).
 *
 * <ul>
 *   <li>Every clinical note body is encrypted in JVM memory BEFORE any SQL {@code INSERT}, so plaintext
 *       NEVER touches SQL Server tables, transaction logs, or {@code dbo.record_changes} (whose V012 trigger
 *       records only the SHA-256 digest of {@code body_ciphertext}).</li>
 *   <li>GCM Additional Authenticated Data (AAD) is bound to {@code district_slug|support_plan_id|student_id}
 *       (in addition to {@link DistrictEnvelopeCipher}'s envelope header and purpose binding), so a ciphertext
 *       transplanted across students, plans, or districts fails authentication on decryption.</li>
 *   <li>Both reads and writes strictly enforce {@link SpedAccessTier#CLINICAL_NOTES} via
 *       {@link SpedAccessService} before touching ciphertext or decrypting.</li>
 * </ul>
 */
public class ClinicalNoteService {

    public static final String CRYPTO_PURPOSE = "sped-clinical-notes";

    public static final Set<String> VALID_NOTE_TYPES =
            Set.of("psych_eval", "clinical", "meeting_notes", "behavior_plan");

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final SpedAccessService accessService;
    private final DistrictEnvelopeCipher cipher;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    public ClinicalNoteService(SpedAccessService accessService, DistrictEnvelopeCipher cipher) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
    }

    /** Exact AAD context string binding a clinical note's ciphertext to its district, support plan, and student. */
    public static String aadContext(String districtSlug, long supportPlanId, long studentId) {
        String slug = normalizeSlug(districtSlug);
        return slug + "|" + supportPlanId + "|" + studentId;
    }

    /**
     * Encrypts {@code bodyPlaintext} using AES-256-GCM envelope encryption and stores ONLY the ciphertext
     * envelope and KEK version in {@code dbo.plan_clinical_notes} inside {@link ActorContextConnection}.
     */
    public long createNote(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long studentId,
            long supportPlanId,
            String noteType,
            String title,
            String bodyPlaintext) {
        Objects.requireNonNull(ds, "ds");
        String slug = normalizeSlug(districtSlug);
        accessService.requirePlanTier(ds, actorUserId, studentId, supportPlanId, SpedAccessTier.CLINICAL_NOTES);

        String cleanType = normalizeNoteType(noteType);
        String cleanTitle = requireTrimmed(title, "Clinical note title", 200);
        String cleanBody = requireNonBlank(bodyPlaintext, "Clinical note body");

        WrappedDek dek = currentDekForDistrict(slug);
        String context = aadContext(slug, supportPlanId, studentId);
        byte[] encryptedBytes = cipher.encrypt(dek, cleanBody.getBytes(StandardCharsets.UTF_8), context);
        String ciphertextPayload = encodeEnvelope(dek, encryptedBytes);
        String kekVersion = dek.kekVersion();

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.plan_clinical_notes
                            (support_plan_id, student_id, note_type, title, body_ciphertext, kek_version, author_user_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS)) {
                    ps.setLong(1, supportPlanId);
                    ps.setLong(2, studentId);
                    ps.setString(3, cleanType);
                    ps.setString(4, cleanTitle);
                    ps.setString(5, ciphertextPayload);
                    ps.setString(6, kekVersion);
                    if (actorUserId > 0) {
                        ps.setLong(7, actorUserId);
                    } else {
                        ps.setNull(7, Types.BIGINT);
                    }
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("Insert into plan_clinical_notes returned no key");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to persist encrypted clinical note", e);
        }
    }

    /**
     * Loads and decrypts all clinical notes for {@code supportPlanId} AFTER verifying Tier 3
     * ({@link SpedAccessTier#CLINICAL_NOTES}) authorization.
     *
     * @throws SpedAccessDeniedException if the actor lacks Tier 3 access on this specific plan
     * @throws EnvelopeCryptoException if ciphertext, KEK version, or AAD binding was tampered with
     */
    public List<ClinicalNote> listDecryptedNotes(
            DataSource ds, String districtSlug, long actorUserId, long studentId, long supportPlanId) {
        Objects.requireNonNull(ds, "ds");
        String slug = normalizeSlug(districtSlug);
        accessService.requirePlanTier(ds, actorUserId, studentId, supportPlanId, SpedAccessTier.CLINICAL_NOTES);

        record RawRow(
                long id,
                long supportPlanId,
                long studentId,
                String noteType,
                String title,
                String bodyCiphertext,
                String kekVersion,
                Long authorUserId,
                String authorName,
                Instant createdAt,
                Instant updatedAt) {}

        List<RawRow> rows = JdbcClient.create(ds)
                .sql("""
                        SELECT cn.id,
                               cn.support_plan_id,
                               cn.student_id,
                               cn.note_type,
                               cn.title,
                               cn.body_ciphertext,
                               cn.kek_version,
                               cn.author_user_id,
                               u.display_name AS author_name,
                               cn.created_at,
                               cn.updated_at
                        FROM dbo.plan_clinical_notes cn
                        LEFT JOIN dbo.users u ON u.id = cn.author_user_id
                        WHERE cn.support_plan_id = ?
                          AND cn.student_id = ?
                        ORDER BY cn.created_at DESC, cn.id DESC
                        """)
                .params(supportPlanId, studentId)
                .query((rs, n) -> {
                    long authorId = rs.getLong("author_user_id");
                    Long author = rs.wasNull() ? null : authorId;
                    Timestamp created = rs.getTimestamp("created_at");
                    Timestamp updated = rs.getTimestamp("updated_at");
                    return new RawRow(
                            rs.getLong("id"),
                            rs.getLong("support_plan_id"),
                            rs.getLong("student_id"),
                            rs.getString("note_type"),
                            rs.getString("title"),
                            rs.getString("body_ciphertext"),
                            rs.getString("kek_version"),
                            author,
                            rs.getString("author_name"),
                            created == null ? null : created.toInstant(),
                            updated == null ? null : updated.toInstant());
                })
                .list();

        String expectedContext = aadContext(slug, supportPlanId, studentId);
        return rows.stream()
                .map(row -> {
                    String plaintext = decryptEnvelope(
                            row.bodyCiphertext(), slug, row.kekVersion(), expectedContext);
                    return new ClinicalNote(
                            row.id(),
                            row.supportPlanId(),
                            row.studentId(),
                            row.noteType(),
                            row.title(),
                            plaintext,
                            row.kekVersion(),
                            row.authorUserId(),
                            row.authorName(),
                            row.createdAt(),
                            row.updatedAt());
                })
                .toList();
    }

    /** Package-private/public helper to decrypt an envelope string under explicit district/plan/student AAD. */
    public String decryptEnvelope(
            String storedCiphertext,
            String expectedDistrictSlug,
            String expectedKekVersion,
            String expectedContext) {
        if (storedCiphertext == null || storedCiphertext.isBlank()) {
            throw new EnvelopeCryptoException("Clinical note ciphertext is empty");
        }
        JsonNode root;
        try {
            root = JSON.readTree(storedCiphertext);
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Clinical note ciphertext envelope is malformed", e);
        }
        if (root == null || root.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
            throw new EnvelopeCryptoException("Unsupported clinical note ciphertext version");
        }
        String encodedDek = root.path("dek").asString(null);
        String encodedCt = root.path("ct").asString(null);
        if (encodedDek == null || encodedCt == null) {
            throw new EnvelopeCryptoException("Clinical note ciphertext envelope missing required fields");
        }
        WrappedDek dek = WrappedDek.decode(encodedDek);
        if (!dek.districtSlug().equals(expectedDistrictSlug)
                || !CRYPTO_PURPOSE.equals(dek.purpose())
                || (expectedKekVersion != null && !dek.kekVersion().equals(expectedKekVersion))) {
            throw new EnvelopeCryptoException(
                    "Authentication failed: wrong key, wrong district binding, or corrupted data");
        }
        byte[] ctBytes;
        try {
            ctBytes = Base64.getUrlDecoder().decode(encodedCt);
        } catch (IllegalArgumentException e) {
            throw new EnvelopeCryptoException("Clinical note ciphertext is not valid base64url", e);
        }
        byte[] plainBytes = cipher.decrypt(dek, ctBytes, expectedContext);
        return new String(plainBytes, StandardCharsets.UTF_8);
    }

    private WrappedDek currentDekForDistrict(String districtSlug) {
        return districtDeks.compute(districtSlug, (slug, existing) -> {
            if (existing == null || cipher.needsRewrap(existing)) {
                return cipher.generateDek(slug, CRYPTO_PURPOSE);
            }
            return existing;
        });
    }

    private static String encodeEnvelope(WrappedDek dek, byte[] ciphertextBytes) {
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertextBytes));
        return JSON.writeValueAsString(node);
    }

    private static String normalizeSlug(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException("District slug is required");
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeNoteType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException("Note type is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_NOTE_TYPES.contains(normalized)) {
            throw new SpedValidationException("Invalid clinical note type: " + raw);
        }
        return normalized;
    }

    private static String requireTrimmed(String raw, String field, int maxLength) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw new SpedValidationException(field + " must be at most " + maxLength + " characters");
        }
        return trimmed;
    }

    private static String requireNonBlank(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new SpedValidationException(field + " is required");
        }
        return raw.trim();
    }
}
