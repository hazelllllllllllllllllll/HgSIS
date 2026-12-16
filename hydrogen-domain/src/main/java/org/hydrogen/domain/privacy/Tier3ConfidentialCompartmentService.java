package org.hydrogen.domain.privacy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyMaterialZeroizer;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.dr.crypto.WrappedDek;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tier-3B sealed compartment service ({@code V062}) protecting:
 * <ul>
 *   <li>Title IX grievance cases &amp; 34 CFR § 106.45 separated role assignments
 *       ({@code dbo.title_ix_cases}, {@code dbo.title_ix_case_roles}; {@code tier3.title_ix_manage});</li>
 *   <li>Behavioral threat assessment cases ({@code dbo.threat_assessment_cases};
 *       {@code tier3.threat_assessment_manage});</li>
 *   <li>Michigan Juvenile Justice court notifications ({@code MCL 712A.28};
 *       {@code dbo.juvenile_justice_notices}; {@code tier3.juvenile_justice_manage}).</li>
 * </ul>
 *
 * <p>Every confidential payload is encrypted with AES-256-GCM envelope v2 ({@link DistrictEnvelopeCipher})
 * with AAD bound to {@code (districtSlug, tableName, recordId)} so ciphertext transplanted across records,
 * compartments, or districts fails authentication with {@link EnvelopeCryptoException}.
 */
@Service
public class Tier3ConfidentialCompartmentService {

    public static final String PERM_TITLE_IX_MANAGE = "tier3.title_ix_manage";
    public static final String PERM_THREAT_ASSESSMENT_MANAGE = "tier3.threat_assessment_manage";
    public static final String PERM_JUVENILE_JUSTICE_MANAGE = "tier3.juvenile_justice_manage";

    public static final String CRYPTO_PURPOSE = "tier3b-compartments";
    public static final String PROP_KEK = "hydrogen.privacy.tier3.kek";
    public static final String PROP_KEK_VERSION = "hydrogen.privacy.tier3.kek-version";
    public static final String DEFAULT_KEK_VERSION = "kek-v1";

    private static final int ENVELOPE_SCHEMA_VERSION = 2;
    private static final int SQL_ERR_TITLE_IX_SEPARATION = 51031;
    private static final String CONFORMANCE_KEK_LABEL = "hydrogen-conformance-only-tier3b-compartments-kek";

    private static final Set<String> VALID_TITLE_IX_STATUSES = Set.of(
            "intake", "supportive_measures", "investigation", "hearing_decision", "appeal", "closed");
    private static final Set<String> VALID_TITLE_IX_ROLES = Set.of(
            "coordinator", "investigator", "decision_maker", "appeal_reviewer");
    private static final Set<String> VALID_THREAT_RISK_LEVELS = Set.of(
            "low", "moderate", "high", "imminent");
    private static final Set<String> VALID_THREAT_STATUSES = Set.of(
            "open", "monitoring", "closed");
    private static final Set<String> VALID_JUVENILE_STATUSES = Set.of(
            "active", "archived", "expunged");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DistrictEnvelopeCipher cipher;
    private final ConcurrentHashMap<String, WrappedDek> districtDeks = new ConcurrentHashMap<>();

    @Autowired
    public Tier3ConfidentialCompartmentService(
            Environment environment,
            ObjectProvider<KeyRing> customKeyRing) {
        this(buildCipher(environment, customKeyRing));
    }

    public Tier3ConfidentialCompartmentService(DistrictEnvelopeCipher cipher) {
        this.cipher = Objects.requireNonNull(cipher, "cipher");
    }

    // ---- Exception Types & DTOs ------------------------------------------------------------------------

    public static final class Tier3AccessDeniedException extends SecurityException {
        public Tier3AccessDeniedException(String message) {
            super(message);
        }
    }

    public static final class TitleIxRoleSeparationException extends IllegalStateException {
        public TitleIxRoleSeparationException(String message) {
            super(message);
        }

        public TitleIxRoleSeparationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record CreateTitleIxCaseRequest(
            String caseNumber,
            long schoolId,
            LocalDate openedOn,
            String status,
            String sealedPayloadPlaintext) {}

    public record TitleIxCaseRoleView(
            long id,
            long caseId,
            long userId,
            String roleKind,
            Instant assignedAt) {}

    public record TitleIxCaseSummary(
            long id,
            String caseNumber,
            long schoolId,
            LocalDate openedOn,
            String status,
            int keyVersion,
            Long createdByUserId,
            Instant createdAt,
            Instant updatedAt) {}

    public record TitleIxCaseDetail(
            long id,
            String caseNumber,
            long schoolId,
            LocalDate openedOn,
            String status,
            String sealedPayloadPlaintext,
            int keyVersion,
            Long createdByUserId,
            Instant createdAt,
            Instant updatedAt,
            List<TitleIxCaseRoleView> roles) {

        public TitleIxCaseDetail {
            roles = roles == null ? List.of() : List.copyOf(roles);
        }
    }

    public record CreateThreatAssessmentRequest(
            long schoolId,
            Long subjectStudentId,
            LocalDate openedOn,
            String riskLevel,
            String status,
            String sealedPayloadPlaintext) {}

    public record ThreatAssessmentSummary(
            long id,
            long schoolId,
            Long subjectStudentId,
            LocalDate openedOn,
            String riskLevel,
            String status,
            int keyVersion,
            Long createdByUserId,
            Instant createdAt,
            Instant updatedAt) {}

    public record ThreatAssessmentDetail(
            long id,
            long schoolId,
            Long subjectStudentId,
            LocalDate openedOn,
            String riskLevel,
            String status,
            String sealedPayloadPlaintext,
            int keyVersion,
            Long createdByUserId,
            Instant createdAt,
            Instant updatedAt) {}

    public record CreateJuvenileJusticeNoticeRequest(
            long schoolId,
            long studentId,
            LocalDate receivedOn,
            String courtReference,
            LocalDate retainUntilOn,
            String status,
            String sealedPayloadPlaintext) {}

    public record JuvenileJusticeNoticeSummary(
            long id,
            long schoolId,
            long studentId,
            LocalDate receivedOn,
            String courtReference,
            LocalDate retainUntilOn,
            String status,
            int keyVersion,
            Long createdByUserId,
            Instant createdAt) {}

    public record JuvenileJusticeNoticeDetail(
            long id,
            long schoolId,
            long studentId,
            LocalDate receivedOn,
            String courtReference,
            LocalDate retainUntilOn,
            String status,
            String sealedPayloadPlaintext,
            int keyVersion,
            Long createdByUserId,
            Instant createdAt) {}

    // ---- 1. Title IX Grievance Cases (tier3.title_ix_manage) -------------------------------------------

    public TitleIxCaseDetail createTitleIxCase(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            CreateTitleIxCaseRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        String slug = normalizeSlug(districtSlug);
        String caseNumber = requireTrimmed(req.caseNumber(), "caseNumber", 40);
        if (req.schoolId() <= 0) {
            throw new IllegalArgumentException("schoolId must be positive.");
        }
        LocalDate openedOn = req.openedOn() != null ? req.openedOn() : LocalDate.now();
        String status = normalizeEnum(req.status(), "intake", VALID_TITLE_IX_STATUSES, "status");
        String plaintext = requirePlaintext(req.sealedPayloadPlaintext(), "sealedPayloadPlaintext");

        requirePermissionForSchool(ds, actorUserId, PERM_TITLE_IX_MANAGE, req.schoolId());

        long id = inAuditedTx(ds, actorUserId, conn -> {
            long createdId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.title_ix_cases
                        (case_number, school_id, opened_on, status, sealed_payload_ciphertext, key_version, created_by_user_id)
                    VALUES (?, ?, ?, ?, 0x, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, caseNumber);
                ps.setLong(2, req.schoolId());
                ps.setDate(3, Date.valueOf(openedOn));
                ps.setString(4, status);
                ps.setLong(5, actorUserId);
                ps.executeUpdate();
                createdId = readGeneratedId(ps);
            }
            byte[] sealed = encryptRecordPayload(slug, "title_ix_cases", createdId, plaintext);
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.title_ix_cases
                    SET sealed_payload_ciphertext = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setBytes(1, sealed);
                upd.setLong(2, createdId);
                upd.executeUpdate();
            }
            return createdId;
        });

        return readTitleIxCase(ds, slug, actorUserId, id);
    }

    public TitleIxCaseRoleView assignTitleIxRole(
            DataSource ds,
            long actorUserId,
            long caseId,
            long targetUserId,
            String roleKind) {
        Objects.requireNonNull(ds, "ds");
        if (caseId <= 0 || targetUserId <= 0) {
            throw new IllegalArgumentException("caseId and targetUserId must be positive.");
        }
        String cleanRole = normalizeEnum(roleKind, null, VALID_TITLE_IX_ROLES, "roleKind");

        long schoolId = lookupSchoolId(ds, "dbo.title_ix_cases", caseId, "Title IX case");
        requirePermissionForSchool(ds, actorUserId, PERM_TITLE_IX_MANAGE, schoolId);

        long roleId = inAuditedTx(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.title_ix_case_roles (case_id, user_id, role_kind)
                    VALUES (?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, caseId);
                ps.setLong(2, targetUserId);
                ps.setString(3, cleanRole);
                ps.executeUpdate();
                return readGeneratedId(ps);
            } catch (SQLException ex) {
                if (ex.getErrorCode() == SQL_ERR_TITLE_IX_SEPARATION) {
                    throw new TitleIxRoleSeparationException(
                            "Title IX role separation violation (34 CFR 106.45): user " + targetUserId
                                    + " cannot serve as decision_maker and coordinator or investigator on case " + caseId,
                            ex);
                }
                throw ex;
            }
        });

        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT id, case_id, user_id, role_kind, assigned_at
                        FROM dbo.title_ix_case_roles
                        WHERE id = ?
                        """)) {
            ps.setLong(1, roleId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("Assigned Title IX role not found: " + roleId);
                }
                return mapTitleIxRole(rs);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load assigned Title IX role.", e);
        }
    }

    public List<TitleIxCaseSummary> listTitleIxCases(DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requirePermissionScope(ds, actorUserId, PERM_TITLE_IX_MANAGE, schoolIdFilter);

        StringBuilder sql = new StringBuilder("""
                SELECT id, case_number, school_id, opened_on, status, key_version,
                       created_by_user_id, created_at, updated_at
                FROM dbo.title_ix_cases
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        appendSchoolFilter(sql, params, scope, schoolIdFilter);
        sql.append(" ORDER BY opened_on DESC, id DESC");

        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            bindParams(ps, params);
            List<TitleIxCaseSummary> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new TitleIxCaseSummary(
                            rs.getLong("id"),
                            rs.getString("case_number"),
                            rs.getLong("school_id"),
                            rs.getDate("opened_on").toLocalDate(),
                            rs.getString("status"),
                            rs.getInt("key_version"),
                            nullableLong(rs, "created_by_user_id"),
                            toInstant(rs.getTimestamp("created_at")),
                            toInstant(rs.getTimestamp("updated_at"))));
                }
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list Title IX cases.", e);
        }
    }

    public TitleIxCaseDetail readTitleIxCase(
            DataSource ds, String districtSlug, long actorUserId, long caseId) {
        Objects.requireNonNull(ds, "ds");
        String slug = normalizeSlug(districtSlug);
        long schoolId = lookupSchoolId(ds, "dbo.title_ix_cases", caseId, "Title IX case");
        requirePermissionForSchool(ds, actorUserId, PERM_TITLE_IX_MANAGE, schoolId);

        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT id, case_number, school_id, opened_on, status,
                               sealed_payload_ciphertext, key_version,
                               created_by_user_id, created_at, updated_at
                        FROM dbo.title_ix_cases
                        WHERE id = ?
                        """)) {
            ps.setLong(1, caseId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Title IX case not found: " + caseId);
                }
                byte[] sealed = rs.getBytes("sealed_payload_ciphertext");
                String plaintext = decryptRecordPayload(slug, "title_ix_cases", caseId, sealed);
                List<TitleIxCaseRoleView> roles = loadTitleIxRoles(conn, caseId);
                return new TitleIxCaseDetail(
                        rs.getLong("id"),
                        rs.getString("case_number"),
                        rs.getLong("school_id"),
                        rs.getDate("opened_on").toLocalDate(),
                        rs.getString("status"),
                        plaintext,
                        rs.getInt("key_version"),
                        nullableLong(rs, "created_by_user_id"),
                        toInstant(rs.getTimestamp("created_at")),
                        toInstant(rs.getTimestamp("updated_at")),
                        roles);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read Title IX case " + caseId, e);
        }
    }

    // ---- 2. Behavioral Threat Assessment Cases (tier3.threat_assessment_manage) ------------------------

    public ThreatAssessmentDetail createThreatAssessmentCase(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            CreateThreatAssessmentRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        String slug = normalizeSlug(districtSlug);
        if (req.schoolId() <= 0) {
            throw new IllegalArgumentException("schoolId must be positive.");
        }
        LocalDate openedOn = req.openedOn() != null ? req.openedOn() : LocalDate.now();
        String riskLevel = normalizeEnum(req.riskLevel(), "low", VALID_THREAT_RISK_LEVELS, "riskLevel");
        String status = normalizeEnum(req.status(), "open", VALID_THREAT_STATUSES, "status");
        String plaintext = requirePlaintext(req.sealedPayloadPlaintext(), "sealedPayloadPlaintext");

        requirePermissionForSchool(ds, actorUserId, PERM_THREAT_ASSESSMENT_MANAGE, req.schoolId());

        long id = inAuditedTx(ds, actorUserId, conn -> {
            long createdId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.threat_assessment_cases
                        (school_id, subject_student_id, opened_on, risk_level, status,
                         sealed_payload_ciphertext, key_version, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, 0x, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, req.schoolId());
                if (req.subjectStudentId() == null) {
                    ps.setNull(2, Types.BIGINT);
                } else {
                    ps.setLong(2, req.subjectStudentId());
                }
                ps.setDate(3, Date.valueOf(openedOn));
                ps.setString(4, riskLevel);
                ps.setString(5, status);
                ps.setLong(6, actorUserId);
                ps.executeUpdate();
                createdId = readGeneratedId(ps);
            }
            byte[] sealed = encryptRecordPayload(slug, "threat_assessment_cases", createdId, plaintext);
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.threat_assessment_cases
                    SET sealed_payload_ciphertext = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                upd.setBytes(1, sealed);
                upd.setLong(2, createdId);
                upd.executeUpdate();
            }
            return createdId;
        });

        return readThreatAssessmentCase(ds, slug, actorUserId, id);
    }

    public List<ThreatAssessmentSummary> listThreatAssessmentCases(
            DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requirePermissionScope(ds, actorUserId, PERM_THREAT_ASSESSMENT_MANAGE, schoolIdFilter);

        StringBuilder sql = new StringBuilder("""
                SELECT id, school_id, subject_student_id, opened_on, risk_level, status,
                       key_version, created_by_user_id, created_at, updated_at
                FROM dbo.threat_assessment_cases
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        appendSchoolFilter(sql, params, scope, schoolIdFilter);
        sql.append(" ORDER BY opened_on DESC, id DESC");

        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            bindParams(ps, params);
            List<ThreatAssessmentSummary> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new ThreatAssessmentSummary(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            nullableLong(rs, "subject_student_id"),
                            rs.getDate("opened_on").toLocalDate(),
                            rs.getString("risk_level"),
                            rs.getString("status"),
                            rs.getInt("key_version"),
                            nullableLong(rs, "created_by_user_id"),
                            toInstant(rs.getTimestamp("created_at")),
                            toInstant(rs.getTimestamp("updated_at"))));
                }
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list threat assessment cases.", e);
        }
    }

    public ThreatAssessmentDetail readThreatAssessmentCase(
            DataSource ds, String districtSlug, long actorUserId, long caseId) {
        Objects.requireNonNull(ds, "ds");
        String slug = normalizeSlug(districtSlug);
        long schoolId = lookupSchoolId(ds, "dbo.threat_assessment_cases", caseId, "Threat assessment case");
        requirePermissionForSchool(ds, actorUserId, PERM_THREAT_ASSESSMENT_MANAGE, schoolId);

        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT id, school_id, subject_student_id, opened_on, risk_level, status,
                               sealed_payload_ciphertext, key_version,
                               created_by_user_id, created_at, updated_at
                        FROM dbo.threat_assessment_cases
                        WHERE id = ?
                        """)) {
            ps.setLong(1, caseId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Threat assessment case not found: " + caseId);
                }
                byte[] sealed = rs.getBytes("sealed_payload_ciphertext");
                String plaintext = decryptRecordPayload(slug, "threat_assessment_cases", caseId, sealed);
                return new ThreatAssessmentDetail(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        nullableLong(rs, "subject_student_id"),
                        rs.getDate("opened_on").toLocalDate(),
                        rs.getString("risk_level"),
                        rs.getString("status"),
                        plaintext,
                        rs.getInt("key_version"),
                        nullableLong(rs, "created_by_user_id"),
                        toInstant(rs.getTimestamp("created_at")),
                        toInstant(rs.getTimestamp("updated_at")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read threat assessment case " + caseId, e);
        }
    }

    // ---- 3. Michigan Juvenile Justice Notices (MCL 712A.28; tier3.juvenile_justice_manage) -------------

    public JuvenileJusticeNoticeDetail createJuvenileJusticeNotice(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            CreateJuvenileJusticeNoticeRequest req) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        String slug = normalizeSlug(districtSlug);
        if (req.schoolId() <= 0 || req.studentId() <= 0) {
            throw new IllegalArgumentException("schoolId and studentId must be positive.");
        }
        LocalDate receivedOn = req.receivedOn() != null ? req.receivedOn() : LocalDate.now();
        String courtRef = trimToNull(req.courtReference(), 120);
        String status = normalizeEnum(req.status(), "active", VALID_JUVENILE_STATUSES, "status");
        String plaintext = requirePlaintext(req.sealedPayloadPlaintext(), "sealedPayloadPlaintext");

        requirePermissionForSchool(ds, actorUserId, PERM_JUVENILE_JUSTICE_MANAGE, req.schoolId());

        long id = inAuditedTx(ds, actorUserId, conn -> {
            long createdId;
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.juvenile_justice_notices
                        (school_id, student_id, received_on, court_reference, retain_until_on, status,
                         sealed_payload_ciphertext, key_version, created_by_user_id)
                    VALUES (?, ?, ?, ?, ?, ?, 0x, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, req.schoolId());
                ps.setLong(2, req.studentId());
                ps.setDate(3, Date.valueOf(receivedOn));
                if (courtRef == null) {
                    ps.setNull(4, Types.NVARCHAR);
                } else {
                    ps.setString(4, courtRef);
                }
                if (req.retainUntilOn() == null) {
                    ps.setNull(5, Types.DATE);
                } else {
                    ps.setDate(5, Date.valueOf(req.retainUntilOn()));
                }
                ps.setString(6, status);
                ps.setLong(7, actorUserId);
                ps.executeUpdate();
                createdId = readGeneratedId(ps);
            }
            byte[] sealed = encryptRecordPayload(slug, "juvenile_justice_notices", createdId, plaintext);
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE dbo.juvenile_justice_notices
                    SET sealed_payload_ciphertext = ?
                    WHERE id = ?
                    """)) {
                upd.setBytes(1, sealed);
                upd.setLong(2, createdId);
                upd.executeUpdate();
            }
            return createdId;
        });

        return readJuvenileJusticeNotice(ds, slug, actorUserId, id);
    }

    public List<JuvenileJusticeNoticeSummary> listJuvenileJusticeNotices(
            DataSource ds, long actorUserId, Long schoolIdFilter) {
        Objects.requireNonNull(ds, "ds");
        PermissionScope scope = requirePermissionScope(ds, actorUserId, PERM_JUVENILE_JUSTICE_MANAGE, schoolIdFilter);

        StringBuilder sql = new StringBuilder("""
                SELECT id, school_id, student_id, received_on, court_reference, retain_until_on,
                       status, key_version, created_by_user_id, created_at
                FROM dbo.juvenile_justice_notices
                WHERE 1 = 1
                """);
        List<Object> params = new ArrayList<>();
        appendSchoolFilter(sql, params, scope, schoolIdFilter);
        sql.append(" ORDER BY received_on DESC, id DESC");

        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            bindParams(ps, params);
            List<JuvenileJusticeNoticeSummary> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Date retain = rs.getDate("retain_until_on");
                    out.add(new JuvenileJusticeNoticeSummary(
                            rs.getLong("id"),
                            rs.getLong("school_id"),
                            rs.getLong("student_id"),
                            rs.getDate("received_on").toLocalDate(),
                            rs.getString("court_reference"),
                            retain != null ? retain.toLocalDate() : null,
                            rs.getString("status"),
                            rs.getInt("key_version"),
                            nullableLong(rs, "created_by_user_id"),
                            toInstant(rs.getTimestamp("created_at"))));
                }
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list juvenile justice notices.", e);
        }
    }

    public JuvenileJusticeNoticeDetail readJuvenileJusticeNotice(
            DataSource ds, String districtSlug, long actorUserId, long noticeId) {
        Objects.requireNonNull(ds, "ds");
        String slug = normalizeSlug(districtSlug);
        long schoolId = lookupSchoolId(ds, "dbo.juvenile_justice_notices", noticeId, "Juvenile justice notice");
        requirePermissionForSchool(ds, actorUserId, PERM_JUVENILE_JUSTICE_MANAGE, schoolId);

        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT id, school_id, student_id, received_on, court_reference, retain_until_on,
                               status, sealed_payload_ciphertext, key_version, created_by_user_id, created_at
                        FROM dbo.juvenile_justice_notices
                        WHERE id = ?
                        """)) {
            ps.setLong(1, noticeId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException("Juvenile justice notice not found: " + noticeId);
                }
                byte[] sealed = rs.getBytes("sealed_payload_ciphertext");
                String plaintext = decryptRecordPayload(slug, "juvenile_justice_notices", noticeId, sealed);
                Date retain = rs.getDate("retain_until_on");
                return new JuvenileJusticeNoticeDetail(
                        rs.getLong("id"),
                        rs.getLong("school_id"),
                        rs.getLong("student_id"),
                        rs.getDate("received_on").toLocalDate(),
                        rs.getString("court_reference"),
                        retain != null ? retain.toLocalDate() : null,
                        rs.getString("status"),
                        plaintext,
                        rs.getInt("key_version"),
                        nullableLong(rs, "created_by_user_id"),
                        toInstant(rs.getTimestamp("created_at")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read juvenile justice notice " + noticeId, e);
        }
    }

    // ---- Authorization & Scope Helpers -----------------------------------------------------------------

    private record PermissionScope(boolean districtWide, Set<Long> schoolIds) {
        boolean isEmpty() {
            return !districtWide && schoolIds.isEmpty();
        }

        boolean allowsSchool(long schoolId) {
            return districtWide || schoolIds.contains(schoolId);
        }
    }

    private PermissionScope loadPermissionScope(DataSource ds, long actorUserId, String permissionKey) {
        if (actorUserId <= 0) {
            return new PermissionScope(false, Set.of());
        }
        String sql = """
                SELECT ura.school_id
                FROM dbo.user_role_assignments AS ura
                JOIN dbo.users AS u
                  ON u.id = ura.user_id
                 AND u.status COLLATE DATABASE_DEFAULT = N'active'
                JOIN dbo.role_permissions AS rp
                  ON rp.role_id = ura.role_id
                 AND rp.permission_key COLLATE DATABASE_DEFAULT = ?
                WHERE ura.user_id = ?
                  AND ura.active = 1
                  AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                """;
        boolean districtWide = false;
        Set<Long> schools = new LinkedHashSet<>();
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, permissionKey);
            ps.setLong(2, actorUserId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long s = rs.getLong("school_id");
                    if (rs.wasNull()) {
                        districtWide = true;
                    } else {
                        schools.add(s);
                    }
                }
            }
            return new PermissionScope(districtWide, Set.copyOf(schools));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to evaluate Tier-3B permission " + permissionKey, e);
        }
    }

    private void requirePermissionForSchool(
            DataSource ds, long actorUserId, String permissionKey, long schoolId) {
        PermissionScope scope = loadPermissionScope(ds, actorUserId, permissionKey);
        if (!scope.allowsSchool(schoolId)) {
            throw new Tier3AccessDeniedException(
                    "User " + actorUserId + " lacks " + permissionKey + " for school " + schoolId);
        }
    }

    private PermissionScope requirePermissionScope(
            DataSource ds, long actorUserId, String permissionKey, Long schoolIdFilter) {
        PermissionScope scope = loadPermissionScope(ds, actorUserId, permissionKey);
        if (scope.isEmpty()) {
            throw new Tier3AccessDeniedException("User " + actorUserId + " lacks " + permissionKey);
        }
        if (schoolIdFilter != null && schoolIdFilter > 0 && !scope.allowsSchool(schoolIdFilter)) {
            throw new Tier3AccessDeniedException(
                    "User " + actorUserId + " lacks " + permissionKey + " for school " + schoolIdFilter);
        }
        return scope;
    }

    private static void appendSchoolFilter(
            StringBuilder sql, List<Object> params, PermissionScope scope, Long schoolIdFilter) {
        if (schoolIdFilter != null && schoolIdFilter > 0) {
            sql.append(" AND school_id = ?");
            params.add(schoolIdFilter);
            return;
        }
        if (!scope.districtWide()) {
            sql.append(" AND school_id IN (");
            int idx = 0;
            for (Long sid : scope.schoolIds()) {
                if (idx++ > 0) {
                    sql.append(", ");
                }
                sql.append('?');
                params.add(sid);
            }
            sql.append(')');
        }
    }

    // ---- Envelope AES-256-GCM Encryption Helpers (AAD = tenant + table + recordId) ---------------------

    public static String aadContext(String tableName, long recordId) {
        return tableName + ":" + recordId;
    }

    private byte[] encryptRecordPayload(String districtSlug, String tableName, long recordId, String plaintext) {
        WrappedDek dek = districtDeks.computeIfAbsent(districtSlug, s -> cipher.generateDek(s, CRYPTO_PURPOSE));
        String context = aadContext(tableName, recordId);
        byte[] ciphertext = cipher.encrypt(dek, plaintext.getBytes(StandardCharsets.UTF_8), context);
        ObjectNode node = JSON.createObjectNode();
        node.put("v", ENVELOPE_SCHEMA_VERSION);
        node.put("dek", dek.encode());
        node.put("ct", Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertext));
        return JSON.writeValueAsString(node).getBytes(StandardCharsets.UTF_8);
    }

    private String decryptRecordPayload(String districtSlug, String tableName, long recordId, byte[] envelopeBytes) {
        if (envelopeBytes == null || envelopeBytes.length == 0) {
            throw new EnvelopeCryptoException("Sealed Tier-3B payload is empty");
        }
        try {
            JsonNode node = JSON.readTree(new String(envelopeBytes, StandardCharsets.UTF_8));
            if (node == null || node.path("v").asInt(-1) != ENVELOPE_SCHEMA_VERSION) {
                throw new EnvelopeCryptoException("Unsupported Tier-3B sealed envelope version");
            }
            WrappedDek dek = WrappedDek.decode(node.path("dek").asString(""));
            if (!districtSlug.equals(dek.districtSlug())) {
                throw new EnvelopeCryptoException("Tier-3B envelope district binding mismatch");
            }
            byte[] ct = Base64.getUrlDecoder().decode(node.path("ct").asString(""));
            byte[] plain = cipher.decrypt(dek, ct, aadContext(tableName, recordId));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (EnvelopeCryptoException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new EnvelopeCryptoException("Failed to decrypt Tier-3B sealed payload", e);
        }
    }

    // ---- DB & Cipher Bootstrap Helpers -----------------------------------------------------------------

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }

    private static <T> T inAuditedTx(DataSource ds, long actorUserId, SqlWork<T> work) {
        try {
            return new ActorContextConnection(ds).callAs(actorUserId, conn -> {
                boolean prevAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    T result = work.run(conn);
                    conn.commit();
                    return result;
                } catch (SQLException | RuntimeException ex) {
                    try {
                        conn.rollback();
                    } catch (SQLException suppressed) {
                        ex.addSuppressed(suppressed);
                    }
                    throw ex;
                } finally {
                    try {
                        conn.setAutoCommit(prevAutoCommit);
                    } catch (SQLException ignored) {
                        // connection returning to pool
                    }
                }
            });
        } catch (TitleIxRoleSeparationException | Tier3AccessDeniedException | IllegalArgumentException ex) {
            throw ex;
        } catch (SQLException e) {
            throw new IllegalStateException("Tier-3B database operation failed.", e);
        }
    }

    private static long lookupSchoolId(DataSource ds, String tableName, long recordId, String label) {
        if (recordId <= 0) {
            throw new IllegalArgumentException(label + " id must be positive.");
        }
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT school_id FROM " + tableName + " WHERE id = ?")) {
            ps.setLong(1, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalArgumentException(label + " not found: " + recordId);
                }
                return rs.getLong("school_id");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to resolve school for " + label + " " + recordId, e);
        }
    }

    private static List<TitleIxCaseRoleView> loadTitleIxRoles(Connection conn, long caseId) throws SQLException {
        List<TitleIxCaseRoleView> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, case_id, user_id, role_kind, assigned_at
                FROM dbo.title_ix_case_roles
                WHERE case_id = ?
                ORDER BY id ASC
                """)) {
            ps.setLong(1, caseId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(mapTitleIxRole(rs));
                }
            }
        }
        return out;
    }

    private static TitleIxCaseRoleView mapTitleIxRole(ResultSet rs) throws SQLException {
        return new TitleIxCaseRoleView(
                rs.getLong("id"),
                rs.getLong("case_id"),
                rs.getLong("user_id"),
                rs.getString("role_kind"),
                toInstant(rs.getTimestamp("assigned_at")));
    }

    private static long readGeneratedId(PreparedStatement ps) throws SQLException {
        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (!keys.next()) {
                throw new SQLException("INSERT returned no generated primary key.");
            }
            return keys.getLong(1);
        }
    }

    private static void bindParams(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long val = rs.getLong(col);
        return rs.wasNull() ? null : val;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? Instant.EPOCH : ts.toInstant();
    }

    private static String normalizeSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            throw new IllegalArgumentException("District slug is required.");
        }
        return slug.trim().toLowerCase(Locale.ROOT);
    }

    private static String requireTrimmed(String value, String field, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        String clean = value.trim();
        if (clean.length() > maxLen) {
            throw new IllegalArgumentException(field + " exceeds maximum length " + maxLen);
        }
        return clean;
    }

    private static String requirePlaintext(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required.");
        }
        return value.trim();
    }

    private static String trimToNull(String value, int maxLen) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String clean = value.trim();
        return clean.length() > maxLen ? clean.substring(0, maxLen) : clean;
    }

    private static String normalizeEnum(String raw, String defaultVal, Set<String> allowed, String field) {
        String candidate = (raw == null || raw.isBlank()) ? defaultVal : raw.trim().toLowerCase(Locale.ROOT);
        if (candidate == null || !allowed.contains(candidate)) {
            throw new IllegalArgumentException("Invalid " + field + ": " + raw);
        }
        return candidate;
    }

    private static DistrictEnvelopeCipher buildCipher(
            Environment environment, ObjectProvider<KeyRing> customKeyRing) {
        KeyRing provided = customKeyRing != null ? customKeyRing.getIfAvailable() : null;
        if (provided != null) {
            return new DistrictEnvelopeCipher(provided);
        }
        String version = environment.getProperty(PROP_KEK_VERSION, DEFAULT_KEK_VERSION).trim();
        for (String prop : List.of(
                PROP_KEK,
                "hydrogen.sped.clinical-notes.kek",
                "hydrogen.transportation.confidential.kek",
                "hydrogen.auth.secret-key")) {
            String rawProp = environment.getProperty(prop, "");
            if (rawProp != null && !rawProp.isBlank()) {
                byte[] keyBytes = decodeOrDerive32Bytes(rawProp.trim(), version);
                try {
                    return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, keyBytes)));
                } finally {
                    KeyMaterialZeroizer.wipe(keyBytes);
                }
            }
        }
        if (environment.acceptsProfiles(Profiles.of("conformance", "test"))) {
            byte[] key = sha256(CONFORMANCE_KEK_LABEL + ":" + version);
            try {
                return new DistrictEnvelopeCipher(KeyRing.of(new KeyEncryptionKey(version, key)));
            } finally {
                KeyMaterialZeroizer.wipe(key);
            }
        }
        if (isFirstRunSetup(environment)) {
            KeyEncryptionKey locked = KeyEncryptionKey.generate(version);
            locked.destroy();
            return new DistrictEnvelopeCipher(KeyRing.of(locked));
        }
        throw new IllegalStateException(
                "Missing " + PROP_KEK + ": configure a base64-encoded 32-byte AES-256 KEK for Tier-3B compartments.");
    }

    private static byte[] decodeOrDerive32Bytes(String value, String version) {
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            if (decoded.length == 32) {
                return decoded;
            }
            KeyMaterialZeroizer.wipe(decoded);
        } catch (IllegalArgumentException ignored) {
            // Fall through to deterministic SHA-256 KEK derivation from secret string.
        }
        return sha256("hydrogen-tier3b-kek:" + version + ":" + value);
    }

    private static boolean isFirstRunSetup(Environment environment) {
        if (!environment.getProperty("hydrogen.setup.enabled", Boolean.class, false)) {
            return false;
        }
        String tenancyMode = environment.getProperty("hydrogen.tenancy.mode", "");
        if (tenancyMode != null && !tenancyMode.isBlank()) {
            return false;
        }
        String configuredTokenFile = environment.getProperty("hydrogen.setup.token-file", "");
        Path tokenFile;
        if (configuredTokenFile != null && !configuredTokenFile.isBlank()) {
            tokenFile = Path.of(configuredTokenFile.trim()).toAbsolutePath();
        } else if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win")) {
            tokenFile = Path.of("C:\\ProgramData\\HydrogenSIS\\setup-token.txt").toAbsolutePath();
        } else {
            tokenFile = Path.of(System.getProperty("java.io.tmpdir"), "hydrogen-setup", "setup-token.txt").toAbsolutePath();
        }
        return !Files.exists(tokenFile.resolveSibling("setup.lock"));
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
