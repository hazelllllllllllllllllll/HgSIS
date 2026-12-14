package org.hydrogen.domain.transportation;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.domain.transportation.TransportationModels.CreateConfidentialArrangementRequest;
import org.hydrogen.domain.transportation.TransportationModels.DecryptedConfidentialArrangement;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.WrappedDek;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tier-3 encrypted McKinney-Vento &amp; Foster Care school-of-origin transportation service backed by
 * {@code hydrogen-dr} ({@link DistrictEnvelopeCipher} AES-256-GCM envelope v2 encryption).
 *
 * <p>Plaintext shelter/pickup notes are encrypted in JVM memory BEFORE any SQL {@code INSERT}, and GCM AAD binds
 * every row to {@code districtSlug|studentId|schoolYearId|programType}. Transplanting ciphertext across students,
 * school years, program types, or districts fails authentication with {@link EnvelopeCryptoException}.
 *
 * <p>Operational views, rosters, bus passes, and vendor exports NEVER read this table's program type or notes.
 */
public class TransportationConfidentialService {

    public static final String CRYPTO_PURPOSE = "transport-confidential";
    public static final Set<String> VALID_PROGRAM_TYPES = Set.of("mckinney_vento", "foster_care");
    public static final Set<String> VALID_ARRANGEMENT_TYPES = Set.of(
            "district_bus", "shared_district", "rideshare_cab", "parent_reimbursement", "transit_pass");

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TransportationAccessService access;
    private final DistrictEnvelopeCipher cipher;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    public TransportationConfidentialService(
            TransportationAccessService access, DistrictEnvelopeCipher cipher) {
        this.access = Objects.requireNonNull(access, "access");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
    }

    public static String aadContext(String districtSlug, long studentId, long schoolYearId, String programType) {
        return normalizeSlug(districtSlug) + "|" + studentId + "|" + schoolYearId + "|" + normalizeProgramType(programType);
    }

    public long createArrangement(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            CreateConfidentialArrangementRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        var stuAccess = access.studentAccessFor(ds, actorUserId, req.studentId());
        if (!stuAccess.canAccessConfidential()) {
            throw new SecurityException(
                    "Not authorized to manage Tier-3 confidential transportation for student " + req.studentId());
        }

        JdbcClient jdbc = JdbcClient.create(ds);
        long schoolYearId = currentSchoolYearId(jdbc);
        long schoolOfOriginId = req.schoolOfOriginId() > 0
                ? req.schoolOfOriginId()
                : jdbc.sql("SELECT school_id FROM dbo.students WHERE id = ?")
                        .param(req.studentId())
                        .query(Long.class)
                        .optional()
                        .orElseThrow(() -> new IllegalArgumentException("Student not found: " + req.studentId()));

        String slug = normalizeSlug(districtSlug);
        String programType = normalizeProgramType(req.programType());
        String arrangementType = normalizeArrangementType(req.arrangementType());
        LocalDate effectiveFrom = req.effectiveFrom() != null ? req.effectiveFrom() : LocalDate.now();
        if (req.effectiveTo() != null && req.effectiveTo().isBefore(effectiveFrom)) {
            throw new IllegalArgumentException("Effective end date cannot precede start date.");
        }
        if (req.monthlyCostEstimate() != null && req.monthlyCostEstimate().signum() < 0) {
            throw new IllegalArgumentException("Monthly cost estimate must be non-negative.");
        }
        if (req.costSharePct() != null
                && (req.costSharePct().signum() < 0 || req.costSharePct().compareTo(new BigDecimal("100.00")) > 0)) {
            throw new IllegalArgumentException("Cost share percentage must be between 0 and 100.");
        }

        String encryptedPayload = null;
        String kekVersion = null;
        if (req.notesPlaintext() != null && !req.notesPlaintext().isBlank()) {
            WrappedDek dek = currentDekForDistrict(slug);
            String aad = aadContext(slug, req.studentId(), schoolYearId, programType);
            byte[] encrypted = cipher.encrypt(dek, req.notesPlaintext().trim().getBytes(StandardCharsets.UTF_8), aad);
            encryptedPayload = encodeEnvelope(dek, encrypted);
            kekVersion = dek.kekVersion();
        }

        String finalPayload = encryptedPayload;
        String finalKekVersion = kekVersion;
        String cleanOriginCode = trimToNull(req.originDistrictCode(), 20);

        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO dbo.transport_confidential_arrangements (
                            student_id, school_year_id, program_type, school_of_origin_id,
                            origin_district_code, arrangement_type, monthly_cost_estimate, cost_share_pct,
                            liaison_user_id, effective_from, effective_to, status,
                            notes_ciphertext, kek_version
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, N'active', ?, ?);
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT);
                        """)) {
                    ps.setLong(1, req.studentId());
                    ps.setLong(2, schoolYearId);
                    ps.setString(3, programType);
                    ps.setLong(4, schoolOfOriginId);
                    setNullableString(ps, 5, cleanOriginCode);
                    ps.setString(6, arrangementType);
                    setNullableDecimal(ps, 7, req.monthlyCostEstimate());
                    setNullableDecimal(ps, 8, req.costSharePct());
                    ps.setLong(9, actorUserId);
                    ps.setDate(10, Date.valueOf(effectiveFrom));
                    if (req.effectiveTo() == null) {
                        ps.setNull(11, Types.DATE);
                    } else {
                        ps.setDate(11, Date.valueOf(req.effectiveTo()));
                    }
                    setNullableString(ps, 12, finalPayload);
                    setNullableString(ps, 13, finalKekVersion);
                    return readInsertedId(ps);
                }
            });
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save confidential transportation arrangement", e);
        }
    }

    public List<DecryptedConfidentialArrangement> listDecryptedForStudent(
            DataSource ds, String districtSlug, long actorUserId, long studentId) {
        Objects.requireNonNull(ds, "ds");
        var stuAccess = access.studentAccessFor(ds, actorUserId, studentId);
        if (!stuAccess.canAccessConfidential()) {
            throw new SecurityException(
                    "Not authorized to view Tier-3 confidential transportation for student " + studentId);
        }
        String slug = normalizeSlug(districtSlug);
        return JdbcClient.create(ds)
                .sql("""
                        SELECT tca.id, tca.student_id, st.sis_id, st.last_name, st.first_name,
                               tca.school_year_id, tca.program_type, tca.school_of_origin_id,
                               sc.name AS origin_school_name, tca.origin_district_code,
                               tca.arrangement_type, tca.monthly_cost_estimate, tca.cost_share_pct,
                               tca.effective_from, tca.effective_to, tca.status,
                               tca.notes_ciphertext, tca.kek_version, tca.created_at
                        FROM dbo.transport_confidential_arrangements AS tca
                        JOIN dbo.students AS st ON st.id = tca.student_id
                        JOIN dbo.schools AS sc ON sc.id = tca.school_of_origin_id
                        WHERE tca.student_id = ?
                        ORDER BY tca.effective_from DESC, tca.id DESC
                        """)
                .param(studentId)
                .query((rs, n) -> mapDecrypted(rs, slug))
                .list();
    }

    public List<DecryptedConfidentialArrangement> listDecryptedForDesk(
            DataSource ds, String districtSlug, long actorUserId, long schoolYearId) {
        Objects.requireNonNull(ds, "ds");
        var desk = access.deskAccessFor(ds, actorUserId);
        if (!desk.moduleEnabled() || !desk.canAccessConfidential()) {
            throw new SecurityException("Not authorized to view Tier-3 confidential transportation ledger");
        }
        String slug = normalizeSlug(districtSlug);
        List<DecryptedConfidentialArrangement> all = JdbcClient.create(ds)
                .sql("""
                        SELECT tca.id, tca.student_id, st.sis_id, st.last_name, st.first_name,
                               tca.school_year_id, tca.program_type, tca.school_of_origin_id,
                               sc.name AS origin_school_name, tca.origin_district_code,
                               tca.arrangement_type, tca.monthly_cost_estimate, tca.cost_share_pct,
                               tca.effective_from, tca.effective_to, tca.status,
                               tca.notes_ciphertext, tca.kek_version, tca.created_at
                        FROM dbo.transport_confidential_arrangements AS tca
                        JOIN dbo.students AS st ON st.id = tca.student_id
                        JOIN dbo.schools AS sc ON sc.id = tca.school_of_origin_id
                        WHERE tca.school_year_id = ?
                        ORDER BY tca.status ASC, tca.effective_from DESC, tca.id DESC
                        """)
                .param(schoolYearId)
                .query((rs, n) -> mapDecrypted(rs, slug))
                .list();
        if (desk.districtWide()) {
            return all;
        }
        return all.stream()
                .filter(item -> desk.allowsSchool(item.schoolOfOriginId()))
                .toList();
    }

    /**
     * Internal package-private neutral check so vendor exports can emit a neutral special-eligibility flag
     * without ever reading program type, shelter addresses, or encrypted notes.
     */
    boolean hasActiveConfidentialArrangement(JdbcClient jdbc, long studentId, long schoolYearId) {
        Integer count = jdbc.sql("""
                        SELECT COUNT(*)
                        FROM dbo.transport_confidential_arrangements
                        WHERE student_id = ?
                          AND school_year_id = ?
                          AND status = N'active'
                        """)
                .params(studentId, schoolYearId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    private DecryptedConfidentialArrangement mapDecrypted(ResultSet rs, String slug) throws SQLException {
        long id = rs.getLong("id");
        long studentId = rs.getLong("student_id");
        String sisId = rs.getString("sis_id");
        String displayName = rs.getString("last_name") + ", " + rs.getString("first_name");
        long schoolYearId = rs.getLong("school_year_id");
        String programType = rs.getString("program_type");
        long schoolOfOriginId = rs.getLong("school_of_origin_id");
        String schoolOfOriginName = rs.getString("origin_school_name");
        String originDistrictCode = rs.getString("origin_district_code");
        String arrangementType = rs.getString("arrangement_type");
        BigDecimal monthlyCost = rs.getBigDecimal("monthly_cost_estimate");
        BigDecimal costShare = rs.getBigDecimal("cost_share_pct");
        LocalDate effectiveFrom = rs.getDate("effective_from").toLocalDate();
        Date effTo = rs.getDate("effective_to");
        String status = rs.getString("status");
        String rawCipher = rs.getString("notes_ciphertext");
        String kekVersion = rs.getString("kek_version");
        Timestamp createdTs = rs.getTimestamp("created_at");

        String plaintext = null;
        if (rawCipher != null && !rawCipher.isBlank()) {
            String aad = aadContext(slug, studentId, schoolYearId, programType);
            plaintext = decryptEnvelope(rawCipher, aad);
        }

        return new DecryptedConfidentialArrangement(
                id, studentId, sisId, displayName, schoolYearId, programType,
                schoolOfOriginId, schoolOfOriginName, originDistrictCode, arrangementType,
                monthlyCost, costShare, effectiveFrom, effTo != null ? effTo.toLocalDate() : null,
                status, plaintext, kekVersion, createdTs != null ? createdTs.toInstant() : Instant.now());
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
                throw new EnvelopeCryptoException("Unsupported confidential transport envelope version");
            }
            WrappedDek dek = WrappedDek.decode(node.path("dek").asString(""));
            byte[] ct = Base64.getUrlDecoder().decode(node.path("ct").asString(""));
            byte[] plain = cipher.decrypt(dek, ct, expectedAad);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (EnvelopeCryptoException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Failed to decrypt confidential transport envelope", e);
        }
    }

    private static long currentSchoolYearId(JdbcClient jdbc) {
        return jdbc.sql("""
                        SELECT TOP (1) id
                        FROM dbo.school_years
                        ORDER BY is_current DESC, ends_on DESC, id DESC
                        """)
                .query(Long.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("No school year configured."));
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
        if (slug == null || slug.isBlank()) {
            throw new IllegalArgumentException("District slug is required.");
        }
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeProgramType(String type) {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("Program type is required.");
        }
        String clean = type.trim().toLowerCase(Locale.ROOT);
        if (!VALID_PROGRAM_TYPES.contains(clean)) {
            throw new IllegalArgumentException("Unsupported confidential transport program type: " + type);
        }
        return clean;
    }

    private static String normalizeArrangementType(String type) {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("Arrangement type is required.");
        }
        String clean = type.trim().toLowerCase(Locale.ROOT);
        if (!VALID_ARRANGEMENT_TYPES.contains(clean)) {
            throw new IllegalArgumentException("Unsupported arrangement type: " + type);
        }
        return clean;
    }

    private static String trimToNull(String s, int max) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) ps.setNull(idx, Types.NVARCHAR);
        else ps.setString(idx, value);
    }

    private static void setNullableDecimal(PreparedStatement ps, int idx, BigDecimal value) throws SQLException {
        if (value == null) ps.setNull(idx, Types.DECIMAL);
        else ps.setBigDecimal(idx, value);
    }
}
