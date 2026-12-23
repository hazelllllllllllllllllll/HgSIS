package org.hydrogen.domain.auth.saml;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.db.audit.ActorContextConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * JDBC repository for per-district SAML 2.0 identity providers ({@code dbo.saml_identity_providers}, {@code V084}).
 *
 * <p>Stateless across tenants: callers pass the district's {@link DataSource}. All mutations run inside
 * {@link ActorContextConnection} when {@code actorUserId > 0} so {@code dbo.record_changes} captures the actor.
 */
@Component
public class SamlIdpRepository {

    private static final String COLUMNS = """
            id, registration_slug, display_name, idp_entity_id, idp_sso_url,
            idp_metadata_xml, idp_x509_cert_pem, sp_entity_id, sp_x509_cert_pem,
            sp_private_key_ciphertext, sp_key_fingerprint_sha256, name_id_format,
            email_attribute_name, sis_id_attribute_name, want_assertions_signed,
            require_signed_responses, allow_student_portal_sso, allowed_email_domains,
            enabled, created_by_user_id, updated_by_user_id, created_at, updated_at
            """;

    private static final int SQL_UNIQUE_INDEX_VIOLATION = 2601;
    private static final int SQL_UNIQUE_KEY_VIOLATION = 2627;

    /** Full persisted row from {@code dbo.saml_identity_providers}. */
    public record StoredSamlIdpRow(
            long id,
            String registrationSlug,
            String displayName,
            String idpEntityId,
            String idpSsoUrl,
            String idpMetadataXml,
            String idpX509CertPem,
            String spEntityId,
            String spX509CertPem,
            byte[] spPrivateKeyCiphertext,
            String spKeyFingerprintSha256,
            String nameIdFormat,
            String emailAttributeName,
            String sisIdAttributeName,
            boolean wantAssertionsSigned,
            boolean requireSignedResponses,
            boolean allowStudentPortalSso,
            List<String> allowedEmailDomains,
            boolean enabled,
            Long createdByUserId,
            Long updatedByUserId,
            Instant createdAt,
            Instant updatedAt) {}

    /** Parameters for inserting or updating a {@code dbo.saml_identity_providers} row. */
    public record SamlIdpWrite(
            String registrationSlug,
            String displayName,
            String idpEntityId,
            String idpSsoUrl,
            String idpMetadataXml,
            String idpX509CertPem,
            String spEntityId,
            String spX509CertPem,
            byte[] spPrivateKeyCiphertext,
            String spKeyFingerprintSha256,
            String nameIdFormat,
            String emailAttributeName,
            String sisIdAttributeName,
            boolean wantAssertionsSigned,
            boolean requireSignedResponses,
            boolean allowStudentPortalSso,
            String allowedEmailDomainsCsv,
            boolean enabled) {}

    public List<StoredSamlIdpRow> listAll(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.saml_identity_providers ORDER BY id ASC")
                .query(SamlIdpRepository::mapRow)
                .list();
    }

    public List<StoredSamlIdpRow> listEnabled(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.saml_identity_providers WHERE enabled = 1 ORDER BY id ASC")
                .query(SamlIdpRepository::mapRow)
                .list();
    }

    public Optional<StoredSamlIdpRow> findById(DataSource ds, long id) {
        Objects.requireNonNull(ds, "ds");
        if (id <= 0) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.saml_identity_providers WHERE id = ?")
                .param(id)
                .query(SamlIdpRepository::mapRow)
                .optional();
    }

    public Optional<StoredSamlIdpRow> findEnabledById(DataSource ds, long id) {
        Objects.requireNonNull(ds, "ds");
        if (id <= 0) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.saml_identity_providers WHERE id = ? AND enabled = 1")
                .param(id)
                .query(SamlIdpRepository::mapRow)
                .optional();
    }

    public Optional<StoredSamlIdpRow> findBySlug(DataSource ds, String registrationSlug) {
        Objects.requireNonNull(ds, "ds");
        if (registrationSlug == null || registrationSlug.isBlank()) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.saml_identity_providers WHERE registration_slug = ?")
                .param(registrationSlug.trim())
                .query(SamlIdpRepository::mapRow)
                .optional();
    }

    public Optional<StoredSamlIdpRow> findEnabledBySlug(DataSource ds, String registrationSlug) {
        Objects.requireNonNull(ds, "ds");
        if (registrationSlug == null || registrationSlug.isBlank()) {
            return Optional.empty();
        }
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.saml_identity_providers WHERE registration_slug = ? AND enabled = 1")
                .param(registrationSlug.trim())
                .query(SamlIdpRepository::mapRow)
                .optional();
    }

    public long insert(DataSource ds, long actorUserId, SamlIdpWrite write) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(write, "write");
        return runWrite(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.saml_identity_providers (
                        registration_slug, display_name, idp_entity_id, idp_sso_url,
                        idp_metadata_xml, idp_x509_cert_pem, sp_entity_id, sp_x509_cert_pem,
                        sp_private_key_ciphertext, sp_key_fingerprint_sha256, name_id_format,
                        email_attribute_name, sis_id_attribute_name, want_assertions_signed,
                        require_signed_responses, allow_student_portal_sso, allowed_email_domains,
                        enabled, created_by_user_id, updated_by_user_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                bindWrite(ps, write);
                setNullableActor(ps, 19, actorUserId);
                setNullableActor(ps, 20, actorUserId);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into dbo.saml_identity_providers returned no generated id");
                    }
                    return keys.getLong(1);
                }
            }
        });
    }

    public boolean update(DataSource ds, long actorUserId, long id, SamlIdpWrite write) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(write, "write");
        return runWrite(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.saml_identity_providers
                    SET registration_slug = ?,
                        display_name = ?,
                        idp_entity_id = ?,
                        idp_sso_url = ?,
                        idp_metadata_xml = ?,
                        idp_x509_cert_pem = ?,
                        sp_entity_id = ?,
                        sp_x509_cert_pem = ?,
                        sp_private_key_ciphertext = ?,
                        sp_key_fingerprint_sha256 = ?,
                        name_id_format = ?,
                        email_attribute_name = ?,
                        sis_id_attribute_name = ?,
                        want_assertions_signed = ?,
                        require_signed_responses = ?,
                        allow_student_portal_sso = ?,
                        allowed_email_domains = ?,
                        enabled = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                bindWrite(ps, write);
                setNullableActor(ps, 19, actorUserId);
                ps.setLong(20, id);
                return ps.executeUpdate() > 0;
            }
        });
    }

    public boolean updateSpKeypair(
            DataSource ds,
            long actorUserId,
            long id,
            String spEntityId,
            String spX509CertPem,
            byte[] spPrivateKeyCiphertext,
            String spKeyFingerprintSha256) {
        Objects.requireNonNull(ds, "ds");
        return runWrite(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.saml_identity_providers
                    SET sp_entity_id = ?,
                        sp_x509_cert_pem = ?,
                        sp_private_key_ciphertext = ?,
                        sp_key_fingerprint_sha256 = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setString(1, spEntityId);
                ps.setString(2, spX509CertPem);
                ps.setBytes(3, spPrivateKeyCiphertext);
                ps.setString(4, spKeyFingerprintSha256);
                setNullableActor(ps, 5, actorUserId);
                ps.setLong(6, id);
                return ps.executeUpdate() > 0;
            }
        });
    }

    public boolean setEnabled(DataSource ds, long actorUserId, long id, boolean enabled) {
        Objects.requireNonNull(ds, "ds");
        return runWrite(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.saml_identity_providers
                    SET enabled = ?,
                        updated_by_user_id = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setBoolean(1, enabled);
                setNullableActor(ps, 2, actorUserId);
                ps.setLong(3, id);
                return ps.executeUpdate() > 0;
            }
        });
    }

    private static void bindWrite(PreparedStatement ps, SamlIdpWrite w) throws SQLException {
        ps.setString(1, w.registrationSlug());
        ps.setString(2, w.displayName());
        ps.setString(3, w.idpEntityId());
        ps.setString(4, w.idpSsoUrl());
        setNullableString(ps, 5, w.idpMetadataXml());
        ps.setString(6, w.idpX509CertPem());
        ps.setString(7, w.spEntityId());
        ps.setString(8, w.spX509CertPem());
        ps.setBytes(9, w.spPrivateKeyCiphertext());
        ps.setString(10, w.spKeyFingerprintSha256());
        ps.setString(11, w.nameIdFormat());
        setNullableString(ps, 12, w.emailAttributeName());
        setNullableString(ps, 13, w.sisIdAttributeName());
        ps.setBoolean(14, w.wantAssertionsSigned());
        ps.setBoolean(15, w.requireSignedResponses());
        ps.setBoolean(16, w.allowStudentPortalSso());
        setNullableString(ps, 17, w.allowedEmailDomainsCsv());
        ps.setBoolean(18, w.enabled());
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null || value.isBlank()) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setNullableActor(PreparedStatement ps, int index, long actorUserId) throws SQLException {
        if (actorUserId > 0) {
            ps.setLong(index, actorUserId);
        } else {
            ps.setNull(index, Types.BIGINT);
        }
    }

    private static <T> T runWrite(DataSource ds, long actorUserId, ActorContextConnection.ConnectionCallback<T> work) {
        try {
            if (actorUserId > 0) {
                return new ActorContextConnection(ds).callAs(actorUserId, work);
            }
            try (Connection conn = ds.getConnection()) {
                return work.doInConnection(conn);
            }
        } catch (SQLException ex) {
            int code = ex.getErrorCode();
            if (code == SQL_UNIQUE_INDEX_VIOLATION || code == SQL_UNIQUE_KEY_VIOLATION) {
                throw new DuplicateKeyException("Duplicate SAML identity provider registration slug", ex);
            }
            throw new DataIntegrityViolationException("Failed to save SAML identity provider configuration", ex);
        }
    }

    private static StoredSamlIdpRow mapRow(ResultSet row, int rowNum) throws SQLException {
        return new StoredSamlIdpRow(
                row.getLong("id"),
                row.getString("registration_slug"),
                row.getString("display_name"),
                row.getString("idp_entity_id"),
                row.getString("idp_sso_url"),
                row.getString("idp_metadata_xml"),
                row.getString("idp_x509_cert_pem"),
                row.getString("sp_entity_id"),
                row.getString("sp_x509_cert_pem"),
                row.getBytes("sp_private_key_ciphertext"),
                row.getString("sp_key_fingerprint_sha256"),
                row.getString("name_id_format"),
                row.getString("email_attribute_name"),
                row.getString("sis_id_attribute_name"),
                row.getBoolean("want_assertions_signed"),
                row.getBoolean("require_signed_responses"),
                row.getBoolean("allow_student_portal_sso"),
                parseDomains(row.getString("allowed_email_domains")),
                row.getBoolean("enabled"),
                getNullableLong(row, "created_by_user_id"),
                getNullableLong(row, "updated_by_user_id"),
                toUtcInstant(row.getTimestamp("created_at")),
                toUtcInstant(row.getTimestamp("updated_at")));
    }

    private static Long getNullableLong(ResultSet row, String column) throws SQLException {
        long val = row.getLong(column);
        return row.wasNull() ? null : val;
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static List<String> parseDomains(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .toList();
    }
}
