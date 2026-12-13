package org.hydrogen.domain.auth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reads the district's enabled identity providers from its own database ({@code dbo.district_oidc_configs}).
 * The caller passes the district's {@link DataSource}, so one district can never be handed another's provider.
 */
@Component
public class DistrictOidcConfigRepository {

    private static final String COLUMNS = "id, provider, display_name, issuer_uri, client_id, client_secret_ciphertext, "
            + "scopes, require_mfa_amr, allowed_email_domains";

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
                split(row.getString("allowed_email_domains"), ",").stream().map(d -> d.toLowerCase(Locale.ROOT)).toList());
    }

    private static List<String> split(String value, String separator) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.trim().split(separator)).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
