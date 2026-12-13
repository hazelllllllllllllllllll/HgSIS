package org.hydrogen.domain.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.OAuthPkceService.IssuedAuthorizationCode;
import org.hydrogen.domain.api.OAuthPkceService.IssuedTokenPair;
import org.hydrogen.domain.api.OAuthPkceService.OAuthErrorCode;
import org.hydrogen.domain.api.OAuthPkceService.OAuthException;
import org.hydrogen.domain.api.OAuthPkceService.VerifiedAccessToken;
import org.hydrogen.webhooks.oauth.PkceVerifier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server tests for {@link OAuthPkceService}:
 * <ul>
 *   <li>{@code S256}-only PKCE enforcement (rejects {@code plain}, missing, and malformed challenges);</li>
 *   <li>Hash-only persistence in {@code dbo.oauth_auth_codes} and {@code dbo.oauth_tokens};</li>
 *   <li>Single-use code exchange with replay detection revoking previously issued tokens;</li>
 *   <li>Refresh token rotation with reuse detection revoking the entire family.</li>
 * </ul>
 */
class OAuthPkceServiceTest {

    private static final String DISTRICT = "oauth-dist";
    private static final String REDIRECT_URI = "https://partner.example.test/oauth/callback";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk-hydrogen-pkce-verifier";
    private static final String CHALLENGE = PkceVerifier.challengeFor(VERIFIER);

    private static String db;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static long userId;

    private final AtomicReference<Instant> nowRef =
            new AtomicReference<>(Instant.parse("2026-12-13T18:00:00Z"));
    private final Clock mutableClock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return nowRef.get();
        }
    };

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("m3_oauth_domain");
        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);

        TenantDescriptor descriptor = new TenantDescriptor(
                DISTRICT, "OAuth District", Set.of("oauth.test"),
                SharedSqlServer.jdbcUrl(db), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(descriptor, ds);
        jdbc = JdbcClient.create(ds);

        jdbc.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'oauth-dist', N'OAuth District')").update();
        userId = jdbc.sql("INSERT INTO dbo.users (email, display_name) VALUES (N'api-user@oauth.test', N'Api User'); "
                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
    }

    @AfterAll
    static void cleanup() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    @Test
    void rejectsPlainPkceStoresOnlySha256HashesAndRevokesTokensOnCodeReplay() {
        OAuthPkceService service = new OAuthPkceService(mutableClock);
        service.registerClient(
                ds,
                userId,
                "roster-sync-app",
                "Roster Sync App",
                "public",
                null,
                List.of(REDIRECT_URI),
                Set.of(OAuthPkceService.SCOPE_STUDENTS_READ, OAuthPkceService.SCOPE_SECTIONS_READ));

        // 1) plain, missing, or lowercase s256 PKCE methods are rejected fail-closed!
        for (String badMethod : new String[] {"plain", "PLAIN", "s256", ""}) {
            assertThatThrownBy(() -> service.issueAuthorizationCode(
                    ds, DISTRICT, userId, "code", "roster-sync-app", REDIRECT_URI,
                    "students:read", CHALLENGE, badMethod, "st1"))
                    .isInstanceOf(OAuthException.class)
                    .extracting(e -> ((OAuthException) e).errorCode())
                    .isEqualTo(OAuthErrorCode.INVALID_REQUEST);
        }

        // Unregistered redirect_uri and ungranted scopes are rejected.
        assertThatThrownBy(() -> service.issueAuthorizationCode(
                ds, DISTRICT, userId, "code", "roster-sync-app", "https://evil.example.test/cb",
                "students:read", CHALLENGE, "S256", "st1"))
                .isInstanceOf(OAuthException.class);
        assertThatThrownBy(() -> service.issueAuthorizationCode(
                ds, DISTRICT, userId, "code", "roster-sync-app", REDIRECT_URI,
                "enrollments:read", CHALLENGE, "S256", "st1"))
                .isInstanceOf(OAuthException.class)
                .extracting(e -> ((OAuthException) e).errorCode())
                .isEqualTo(OAuthErrorCode.INVALID_SCOPE);

        // 2) Valid S256 authorization code stores ONLY SHA-256 hash in dbo.oauth_auth_codes.
        IssuedAuthorizationCode code = service.issueAuthorizationCode(
                ds, DISTRICT, userId, "code", "roster-sync-app", REDIRECT_URI,
                "students:read sections:read", CHALLENGE, "S256", "xyz");
        assertThat(code.rawCode()).startsWith("hyd_code_");

        Long rawCodeInDb = jdbc.sql("SELECT COUNT(*) FROM dbo.oauth_auth_codes WHERE code_hash = ?")
                .param(code.rawCode()).query(Long.class).single();
        Long hashedCodeInDb = jdbc.sql("SELECT COUNT(*) FROM dbo.oauth_auth_codes WHERE code_hash = ?")
                .param(OAuthPkceService.sha256Hex(code.rawCode())).query(Long.class).single();
        assertThat(rawCodeInDb).isZero();
        assertThat(hashedCodeInDb).isEqualTo(1L);

        // Wrong code_verifier fails without consuming the code.
        assertThatThrownBy(() -> service.exchangeAuthorizationCode(
                ds, DISTRICT, "roster-sync-app", null, code.rawCode(), REDIRECT_URI,
                "wrong-verifier-that-is-at-least-forty-three-characters-long-12345"))
                .isInstanceOf(OAuthException.class)
                .extracting(e -> ((OAuthException) e).errorCode())
                .isEqualTo(OAuthErrorCode.INVALID_GRANT);

        // 3) Correct code_verifier exchanges once and stores ONLY SHA-256 token hashes in dbo.oauth_tokens.
        IssuedTokenPair tokens = service.exchangeAuthorizationCode(
                ds, DISTRICT, "roster-sync-app", null, code.rawCode(), REDIRECT_URI, VERIFIER);
        assertThat(tokens.accessToken()).startsWith("hyd_at_");
        assertThat(tokens.refreshToken()).startsWith("hyd_rt_");

        Long rawTokenCount = jdbc.sql("SELECT COUNT(*) FROM dbo.oauth_tokens WHERE token_hash IN (?, ?)")
                .params(tokens.accessToken(), tokens.refreshToken()).query(Long.class).single();
        assertThat(rawTokenCount).isZero();

        VerifiedAccessToken verified = service.verifyAccessToken(ds, DISTRICT, tokens.accessToken()).orElseThrow();
        assertThat(verified.userId()).isEqualTo(userId);
        assertThat(verified.scopes()).containsExactlyInAnyOrder("sections:read", "students:read");

        // 4) Replaying the used authorization code is rejected AND immediately revokes the minted access & refresh tokens!
        assertThatThrownBy(() -> service.exchangeAuthorizationCode(
                ds, DISTRICT, "roster-sync-app", null, code.rawCode(), REDIRECT_URI, VERIFIER))
                .isInstanceOf(OAuthException.class)
                .extracting(e -> ((OAuthException) e).errorCode())
                .isEqualTo(OAuthErrorCode.INVALID_GRANT);

        assertThat(service.verifyAccessToken(ds, DISTRICT, tokens.accessToken())).isEmpty();
        assertThatThrownBy(() -> service.refreshTokens(
                ds, DISTRICT, "roster-sync-app", null, tokens.refreshToken(), null))
                .isInstanceOf(OAuthException.class);
    }

    @Test
    void refreshRotationRetiresPriorTokensAndReuseRevokesEntireFamily() {
        nowRef.set(Instant.parse("2026-12-13T19:00:00Z"));
        OAuthPkceService service = new OAuthPkceService(mutableClock);
        service.registerClient(
                ds,
                userId,
                "confidential-partner",
                "Confidential Partner",
                "confidential",
                "super-secret-client-credential-998877",
                List.of(REDIRECT_URI),
                Set.of(OAuthPkceService.SCOPE_STUDENTS_READ));

        IssuedAuthorizationCode code = service.issueAuthorizationCode(
                ds, DISTRICT, userId, "code", "confidential-partner", REDIRECT_URI,
                "students:read", CHALLENGE, "S256", null);

        // Confidential client without right secret fails with INVALID_CLIENT.
        assertThatThrownBy(() -> service.exchangeAuthorizationCode(
                ds, DISTRICT, "confidential-partner", "wrong-secret", code.rawCode(), REDIRECT_URI, VERIFIER))
                .isInstanceOf(OAuthException.class)
                .extracting(e -> ((OAuthException) e).errorCode())
                .isEqualTo(OAuthErrorCode.INVALID_CLIENT);

        IssuedTokenPair first = service.exchangeAuthorizationCode(
                ds, DISTRICT, "confidential-partner", "super-secret-client-credential-998877",
                code.rawCode(), REDIRECT_URI, VERIFIER);

        nowRef.updateAndGet(t -> t.plus(Duration.ofMinutes(5)));
        IssuedTokenPair second = service.refreshTokens(
                ds, DISTRICT, "confidential-partner", "super-secret-client-credential-998877",
                first.refreshToken(), null);

        assertThat(service.verifyAccessToken(ds, DISTRICT, first.accessToken())).isEmpty();
        assertThat(service.verifyAccessToken(ds, DISTRICT, second.accessToken())).isPresent();

        // Re-presenting first.refreshToken() triggers RFC 9700 reuse detection -> revokes second.accessToken() too!
        assertThatThrownBy(() -> service.refreshTokens(
                ds, DISTRICT, "confidential-partner", "super-secret-client-credential-998877",
                first.refreshToken(), null))
                .isInstanceOf(OAuthException.class);

        assertThat(service.verifyAccessToken(ds, DISTRICT, second.accessToken())).isEmpty();
    }
}
