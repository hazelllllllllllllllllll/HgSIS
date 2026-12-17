package org.hydrogen.domain.auth;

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
 * Reads and writes the district's identity providers in its own database ({@code dbo.district_oidc_configs}).
 * The caller passes the district's {@link DataSource}, so one district can never be handed another's provider.
 */
@Component
public class DistrictOidcConfigRepository {

    private static final String COLUMNS =
            "id, provider, display_name, issuer_uri, client_id, client_secret_ciphertext, "
                    + "scopes, require_mfa_amr, allowed_email_domains, "
                    + "external_district_id, authorization_uri, token_uri, userinfo_uri, "
                    + "sis_id_claim, allow_student_portal_sso";

    private static final String COLUMNS_WITH_META = COLUMNS + ", enabled, created_at, updated_at";

    private static final int SQL_UNIQUE_INDEX_VIOLATION = 2601;
    private static final int SQL_UNIQUE_KEY_VIOLATION = 2627;

    /** Full provider row including admin metadata ({@code enabled}, {@code created_at}, {@code updated_at}). */
    public record StoredProviderRow(
            DistrictOidcConfig config,
            boolean enabled,
            Instant createdAt,
            Instant updatedAt) {}

    /** Parameters for inserting or updating a {@code dbo.district_oidc_configs} row. */
    public record ProviderWrite(
            String provider,
            String displayName,
            String issuerUri,
            String clientId,
            byte[] clientSecretCiphertext,
            String scopes,
            boolean requireMfaAmr,
            String allowedEmailDomains,
            String externalDistrictId,
            String authorizationUri,
            String tokenUri,
            String userinfoUri,
            String sisIdClaim,
            boolean allowStudentPortalSso,
            boolean enabled) {}

    /** Enabled providers, in the order they were added. */
    public List<DistrictOidcConfig> listEnabled(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.district_oidc_configs WHERE enabled = 1 ORDER BY id")
                .query(DistrictOidcConfigRepository::config)
                .list();
    }

    public Optional<DistrictOidcConfig> findEnabled(DataSource ds, long id) {
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.district_oidc_configs WHERE id = ? AND enabled = 1")
                .param(id)
                .query(DistrictOidcConfigRepository::config)
                .optional();
    }

    /** All configured providers (enabled and disabled), in id order. */
    public List<DistrictOidcConfig> listAll(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.district_oidc_configs ORDER BY id")
                .query(DistrictOidcConfigRepository::config)
                .list();
    }

    public Optional<DistrictOidcConfig> findById(DataSource ds, long id) {
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS + " FROM dbo.district_oidc_configs WHERE id = ?")
                .param(id)
                .query(DistrictOidcConfigRepository::config)
                .optional();
    }

    /** All configured providers with admin metadata ({@code enabled}, timestamps), in id order. */
    public List<StoredProviderRow> listAllWithMetadata(DataSource ds) {
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS_WITH_META + " FROM dbo.district_oidc_configs ORDER BY id")
                .query(DistrictOidcConfigRepository::storedRow)
                .list();
    }

    public Optional<StoredProviderRow> findWithMetadataById(DataSource ds, long id) {
        return JdbcClient.create(ds)
                .sql("SELECT " + COLUMNS_WITH_META + " FROM dbo.district_oidc_configs WHERE id = ?")
                .param(id)
                .query(DistrictOidcConfigRepository::storedRow)
                .optional();
    }

    public long insert(DataSource ds, ProviderWrite write) {
        return insert(ds, 0L, write);
    }

    public long insert(DataSource ds, long actorUserId, ProviderWrite write) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(write, "write");
        return runWrite(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO dbo.district_oidc_configs (
                        provider, display_name, issuer_uri, client_id, client_secret_ciphertext,
                        scopes, require_mfa_amr, allowed_email_domains,
                        external_district_id, authorization_uri, token_uri, userinfo_uri,
                        sis_id_claim, allow_student_portal_sso, enabled
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                bindWrite(ps, write);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("Insert into dbo.district_oidc_configs returned no generated id");
                    }
                    return keys.getLong(1);
                }
            }
        });
    }

    public boolean update(DataSource ds, long id, ProviderWrite write) {
        return update(ds, 0L, id, write);
    }

    public boolean update(DataSource ds, long actorUserId, long id, ProviderWrite write) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(write, "write");
        return runWrite(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.district_oidc_configs
                    SET provider = ?,
                        display_name = ?,
                        issuer_uri = ?,
                        client_id = ?,
                        client_secret_ciphertext = ?,
                        scopes = ?,
                        require_mfa_amr = ?,
                        allowed_email_domains = ?,
                        external_district_id = ?,
                        authorization_uri = ?,
                        token_uri = ?,
                        userinfo_uri = ?,
                        sis_id_claim = ?,
                        allow_student_portal_sso = ?,
                        enabled = ?,
                        updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                bindWrite(ps, write);
                ps.setLong(16, id);
                return ps.executeUpdate() > 0;
            }
        });
    }

    public boolean setEnabled(DataSource ds, long id, boolean enabled) {
        return setEnabled(ds, 0L, id, enabled);
    }

    public boolean setEnabled(DataSource ds, long actorUserId, long id, boolean enabled) {
        Objects.requireNonNull(ds, "ds");
        return runWrite(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.district_oidc_configs
                    SET enabled = ?, updated_at = SYSUTCDATETIME()
                    WHERE id = ?
                    """)) {
                ps.setBoolean(1, enabled);
                ps.setLong(2, id);
                return ps.executeUpdate() > 0;
            }
        });
    }

    public boolean delete(DataSource ds, long id) {
        return delete(ds, 0L, id);
    }

    public boolean delete(DataSource ds, long actorUserId, long id) {
        Objects.requireNonNull(ds, "ds");
        return runWrite(ds, actorUserId, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM dbo.district_oidc_configs WHERE id = ?")) {
                ps.setLong(1, id);
                return ps.executeUpdate() > 0;
            }
        });
    }

    private static void bindWrite(PreparedStatement ps, ProviderWrite w) throws SQLException {
        ps.setString(1, w.provider());
        ps.setString(2, w.displayName());
        ps.setString(3, w.issuerUri());
        ps.setString(4, w.clientId());
        if (w.clientSecretCiphertext() == null) {
            ps.setNull(5, Types.VARBINARY);
        } else {
            ps.setBytes(5, w.clientSecretCiphertext());
        }
        ps.setString(6, w.scopes());
        ps.setBoolean(7, w.requireMfaAmr());
        setNullableString(ps, 8, w.allowedEmailDomains());
        setNullableString(ps, 9, w.externalDistrictId());
        setNullableString(ps, 10, w.authorizationUri());
        setNullableString(ps, 11, w.tokenUri());
        setNullableString(ps, 12, w.userinfoUri());
        setNullableString(ps, 13, w.sisIdClaim());
        ps.setBoolean(14, w.allowStudentPortalSso());
        ps.setBoolean(15, w.enabled());
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null || value.isBlank()) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, value);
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
                throw new DuplicateKeyException("Duplicate identity provider configuration", ex);
            }
            throw new DataIntegrityViolationException("Failed to save identity provider configuration", ex);
        }
    }

    private static DistrictOidcConfig config(ResultSet row, int n) throws SQLException {
        return new DistrictOidcConfig(
                row.getLong("id"),
                row.getString("provider"),
                row.getString("display_name"),
                row.getString("issuer_uri"),
                row.getString("client_id"),
                row.getBytes("client_secret_ciphertext"),
                split(row.getString("scopes"), "[\\s,]+"),
                row.getBoolean("require_mfa_amr"),
                split(row.getString("allowed_email_domains"), ",").stream()
                        .map(d -> d.toLowerCase(Locale.ROOT))
                        .toList(),
                row.getString("external_district_id"),
                row.getString("authorization_uri"),
                row.getString("token_uri"),
                row.getString("userinfo_uri"),
                row.getString("sis_id_claim"),
                row.getBoolean("allow_student_portal_sso"));
    }

    private static StoredProviderRow storedRow(ResultSet row, int n) throws SQLException {
        return new StoredProviderRow(
                config(row, n),
                row.getBoolean("enabled"),
                toUtcInstant(row.getTimestamp("created_at")),
                toUtcInstant(row.getTimestamp("updated_at")));
    }

    private static Instant toUtcInstant(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toInstant(ZoneOffset.UTC);
    }

    private static List<String> split(String value, String separator) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.trim().split(separator))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
