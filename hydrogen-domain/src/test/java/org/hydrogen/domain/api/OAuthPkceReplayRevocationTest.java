package org.hydrogen.domain.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.api.OAuthPkceService.IssuedAuthorizationCode;
import org.hydrogen.domain.api.OAuthPkceService.IssuedTokenPair;
import org.hydrogen.domain.api.OAuthPkceService.OAuthErrorCode;
import org.hydrogen.domain.api.OAuthPkceService.OAuthException;
import org.hydrogen.webhooks.oauth.PkceVerifier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof that revocations triggered by a LOST compare-and-set (a concurrent code redemption, a
 * concurrent refresh-token reuse) or by an inactive user are COMMITTED, not rolled back with the failing
 * exchange. The race is made deterministic with a {@link Clock} whose first read happens after the service has
 * read the stored row and before it runs its compare-and-set; that read runs a complete competing exchange.
 */
class OAuthPkceReplayRevocationTest {

    private static final String DISTRICT = "oauth-replay";
    private static final String REDIRECT_URI = "https://partner.example.test/oauth/callback";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk-hydrogen-pkce-verifier";
    private static final String CHALLENGE = PkceVerifier.challengeFor(VERIFIER);
    private static final Instant NOW = Instant.parse("2026-12-13T18:00:00Z");

    private static String db;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static long userId;
    private static long inactiveUserId;

    /** Fixed clock; the first read after {@link #arm(Runnable)} first runs the supplied racing action. */
    private static final class RacingClock extends Clock {
        private final AtomicReference<Runnable> pending = new AtomicReference<>();
        private final AtomicBoolean fired = new AtomicBoolean();

        void arm(Runnable race) {
            fired.set(false);
            pending.set(race);
        }

        boolean fired() {
            return fired.get();
        }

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
            Runnable race = pending.getAndSet(null);
            if (race != null) {
                fired.set(true);
                race.run();
            }
            return NOW;
        }
    }

    private static final Clock FIXED = Clock.fixed(NOW, ZoneOffset.UTC);

    @BeforeAll
    static void migrateAndSeed() {
        db = SharedSqlServer.createDatabase("m3_oauth_replay");
        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(db));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);

        TenantDescriptor descriptor = new TenantDescriptor(
                DISTRICT, "OAuth Replay District", Set.of("oauth-replay.test"),
                SharedSqlServer.jdbcUrl(db), null, SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(descriptor, ds);
        jdbc = JdbcClient.create(ds);

        jdbc.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'oauth-replay', N'OAuth Replay District')").update();
        userId = jdbc.sql("INSERT INTO dbo.users (email, display_name) VALUES (N'api-user@replay.test', N'Api User'); "
                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
        inactiveUserId = jdbc.sql("INSERT INTO dbo.users (email, display_name) "
                + "VALUES (N'soon-inactive@replay.test', N'Soon Inactive'); "
                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)").query(Long.class).single();
        new OAuthPkceService(FIXED).registerClient(
                ds, userId, "replay-app", "Replay App", "public", null,
                List.of(REDIRECT_URI), Set.of(OAuthPkceService.SCOPE_STUDENTS_READ));
    }

    @AfterAll
    static void cleanup() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(db);
    }

    private IssuedAuthorizationCode newCode(long forUser) {
        return new OAuthPkceService(FIXED).issueAuthorizationCode(
                ds, DISTRICT, forUser, "code", "replay-app", REDIRECT_URI,
                "students:read", CHALLENGE, "S256", null);
    }

    private long countFamily(String familyId, String whereExtra) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.oauth_tokens WHERE family_id = ? " + whereExtra)
                .param(familyId).query(Long.class).single();
    }

    @Test
    void lostCodeCompareAndSetLeavesTheWinnersTokenFamilyRevokedInSqlServer() {
        IssuedAuthorizationCode code = newCode(userId);
        OAuthPkceService winner = new OAuthPkceService(FIXED);
        RacingClock racingClock = new RacingClock();
        OAuthPkceService loser = new OAuthPkceService(racingClock);
        AtomicReference<IssuedTokenPair> winnerTokens = new AtomicReference<>();

        racingClock.arm(() -> winnerTokens.set(winner.exchangeAuthorizationCode(
                ds, DISTRICT, "replay-app", null, code.rawCode(), REDIRECT_URI, VERIFIER)));

        assertThatThrownBy(() -> loser.exchangeAuthorizationCode(
                ds, DISTRICT, "replay-app", null, code.rawCode(), REDIRECT_URI, VERIFIER))
                .isInstanceOf(OAuthException.class)
                .extracting(e -> ((OAuthException) e).errorCode())
                .isEqualTo(OAuthErrorCode.INVALID_GRANT);

        assertThat(racingClock.fired()).as("the race hook ran between the row read and the CAS").isTrue();
        IssuedTokenPair won = winnerTokens.get();
        assertThat(won).isNotNull();
        String family = won.familyId();
        assertThat(countFamily(family, "")).isEqualTo(2L);
        // Both the access and refresh rows carry a committed revocation with the replay reason.
        assertThat(countFamily(family,
                "AND revoked_at IS NOT NULL AND revoked_reason = N'authorization_code_replay'")).isEqualTo(2L);
        assertThat(countFamily(family, "AND revoked_at IS NULL")).isZero();
        assertThat(winner.verifyAccessToken(ds, DISTRICT, won.accessToken())).isEmpty();
    }

    @Test
    void lostRefreshCompareAndSetLeavesTheWholeFamilyRevokedInSqlServer() {
        IssuedAuthorizationCode code = newCode(userId);
        OAuthPkceService plain = new OAuthPkceService(FIXED);
        IssuedTokenPair first = plain.exchangeAuthorizationCode(
                ds, DISTRICT, "replay-app", null, code.rawCode(), REDIRECT_URI, VERIFIER);

        RacingClock racingClock = new RacingClock();
        OAuthPkceService loser = new OAuthPkceService(racingClock);
        AtomicReference<IssuedTokenPair> winnerTokens = new AtomicReference<>();
        racingClock.arm(() -> winnerTokens.set(
                plain.refreshTokens(ds, DISTRICT, "replay-app", null, first.refreshToken(), null)));

        assertThatThrownBy(() -> loser.refreshTokens(
                ds, DISTRICT, "replay-app", null, first.refreshToken(), null))
                .isInstanceOf(OAuthException.class)
                .extracting(e -> ((OAuthException) e).errorCode())
                .isEqualTo(OAuthErrorCode.INVALID_GRANT);

        assertThat(racingClock.fired()).isTrue();
        IssuedTokenPair second = winnerTokens.get();
        assertThat(second).isNotNull();
        String family = first.familyId();
        long total = countFamily(family, "");
        assertThat(total).isGreaterThanOrEqualTo(4L);
        assertThat(countFamily(family, "AND revoked_at IS NULL")).isZero();
        assertThat(countFamily(family, "AND revoked_reason = N'refresh_token_reuse'")).isEqualTo(total);
        assertThat(plain.verifyAccessToken(ds, DISTRICT, second.accessToken())).isEmpty();
    }

    @Test
    void refreshForAUserWhoWentInactiveMidRotationRevokesTheFamilyAndCommitsIt() {
        IssuedAuthorizationCode code = newCode(inactiveUserId);
        OAuthPkceService plain = new OAuthPkceService(FIXED);
        IssuedTokenPair first = plain.exchangeAuthorizationCode(
                ds, DISTRICT, "replay-app", null, code.rawCode(), REDIRECT_URI, VERIFIER);

        RacingClock racingClock = new RacingClock();
        OAuthPkceService racing = new OAuthPkceService(racingClock);
        racingClock.arm(() -> jdbc.sql("UPDATE dbo.users SET status = N'inactive' WHERE id = ?")
                .param(inactiveUserId).update());
        try {
            assertThatThrownBy(() -> racing.refreshTokens(
                    ds, DISTRICT, "replay-app", null, first.refreshToken(), null))
                    .isInstanceOf(OAuthException.class)
                    .extracting(e -> ((OAuthException) e).errorCode())
                    .isEqualTo(OAuthErrorCode.INVALID_GRANT);

            assertThat(racingClock.fired()).isTrue();
            String family = first.familyId();
            assertThat(countFamily(family, "")).isEqualTo(2L);
            assertThat(countFamily(family, "AND revoked_at IS NOT NULL AND revoked_reason = N'family_revoked'"))
                    .isEqualTo(2L);
        } finally {
            jdbc.sql("UPDATE dbo.users SET status = N'active' WHERE id = ?").param(inactiveUserId).update();
        }
    }
}
