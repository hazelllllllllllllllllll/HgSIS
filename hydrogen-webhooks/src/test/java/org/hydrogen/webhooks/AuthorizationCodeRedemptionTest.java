package org.hydrogen.webhooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.hydrogen.webhooks.oauth.AuthorizationCodeEvaluator;
import org.hydrogen.webhooks.oauth.AuthorizationCodePolicy;
import org.hydrogen.webhooks.oauth.AuthorizationCodeRecord;
import org.hydrogen.webhooks.oauth.CodeRedemption;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator.IssuedToken;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator.TokenType;
import org.hydrogen.webhooks.oauth.PkceVerifier;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** Finding 3: authorization-code redemption (TTL cap, client and exact redirect_uri binding, PKCE, single use). */
class AuthorizationCodeRedemptionTest {

    private static final Instant T0 = Instant.parse("2026-12-13T12:00:00Z");
    private static final String DISTRICT = "springfield";
    private static final String CLIENT = "family-app";
    private static final String REDIRECT = "https://app.example.com/oauth/callback";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String CHALLENGE = PkceVerifier.challengeFor(VERIFIER);
    private static final Set<String> SCOPES = Set.of("students:read");

    private static AuthorizationCodeRecord code(Instant issuedAt, Instant expiresAt, Instant usedAt) {
        return new AuthorizationCodeRecord("hash-1", DISTRICT, CLIENT, REDIRECT, CHALLENGE, PkceVerifier.METHOD_S256,
                SCOPES, issuedAt, expiresAt, usedAt);
    }

    private static AuthorizationCodeRecord fresh() {
        return code(T0, T0.plus(Duration.ofMinutes(2)), null);
    }

    private static AuthorizationCodeEvaluator at(Instant now) {
        return new AuthorizationCodeEvaluator(Clock.fixed(now, ZoneOffset.UTC), AuthorizationCodePolicy.defaults());
    }

    private static CodeRedemption redeem(AuthorizationCodeRecord stored, String redirectUri) {
        return at(T0.plusSeconds(10)).redeem(stored, DISTRICT, CLIENT, redirectUri, VERIFIER);
    }

    private static CodeRedemption.Reason rejection(CodeRedemption result) {
        assertThat(result).isInstanceOf(CodeRedemption.Reject.class);
        return ((CodeRedemption.Reject) result).reason();
    }

    @Test
    void aValidRedemptionReturnsACompareAndSetCommandForUsedAt() {
        CodeRedemption result = redeem(fresh(), REDIRECT);
        assertThat(result).isInstanceOf(CodeRedemption.Redeem.class);
        CodeRedemption.Redeem redeem = (CodeRedemption.Redeem) result;
        assertThat(redeem.markUsed().codeHash()).isEqualTo("hash-1");
        assertThat(redeem.markUsed().usedAt()).isEqualTo(T0.plusSeconds(10));
        assertThat(redeem.markUsed().expectedUsedAt()).as("compare-and-set from null").isNull();
        assertThat(redeem.districtSlug()).isEqualTo(DISTRICT);
        assertThat(redeem.clientId()).isEqualTo(CLIENT);
        assertThat(redeem.scopes()).containsExactly("students:read");
        // Losing that compare-and-set is a second use: the command says so in its type.
        assertThat(redeem.markUsed().lostCompareAndSet())
                .isEqualTo(new CodeRedemption.RevokeTokensIssuedFromCode("hash-1"));
    }

    @Test
    void ttlIsAtMostTwoMinutesConfigurableButCapped() {
        assertThat(AuthorizationCodePolicy.MAX_TTL).isEqualTo(Duration.ofMinutes(2));
        assertThat(AuthorizationCodePolicy.defaults().ttl()).isEqualTo(Duration.ofMinutes(2));
        assertThat(new AuthorizationCodePolicy(Duration.ofSeconds(30)).ttl()).isEqualTo(Duration.ofSeconds(30));
        assertThatThrownBy(() -> new AuthorizationCodePolicy(Duration.ofMinutes(2).plusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthorizationCodePolicy(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthorizationCodePolicy(null)).isInstanceOf(NullPointerException.class);
        assertThat(AuthorizationCodePolicy.defaults().expiresAt(T0)).isEqualTo(T0.plus(Duration.ofMinutes(2)));
    }

    @Test
    void expiryIsEnforcedAtTheBoundaryFromIssuedAtEvenIfTheStoredExpiryIsLater() {
        AuthorizationCodeRecord generous = code(T0, T0.plus(Duration.ofHours(1)), null);
        Instant lastGood = T0.plus(Duration.ofMinutes(2)).minusMillis(1);
        assertThat(at(lastGood).redeem(generous, DISTRICT, CLIENT, REDIRECT, VERIFIER))
                .isInstanceOf(CodeRedemption.Redeem.class);
        assertThat(rejection(at(T0.plus(Duration.ofMinutes(2))).redeem(generous, DISTRICT, CLIENT, REDIRECT, VERIFIER)))
                .isEqualTo(CodeRedemption.Reason.EXPIRED);

        AuthorizationCodeEvaluator shortTtl = new AuthorizationCodeEvaluator(
                Clock.fixed(T0.plusSeconds(31), ZoneOffset.UTC), new AuthorizationCodePolicy(Duration.ofSeconds(30)));
        assertThat(rejection(shortTtl.redeem(fresh(), DISTRICT, CLIENT, REDIRECT, VERIFIER)))
                .isEqualTo(CodeRedemption.Reason.EXPIRED);

        AuthorizationCodeRecord storedShorter = code(T0, T0.plusSeconds(20), null);
        assertThat(rejection(at(T0.plusSeconds(20)).redeem(storedShorter, DISTRICT, CLIENT, REDIRECT, VERIFIER)))
                .isEqualTo(CodeRedemption.Reason.EXPIRED);

        // A code with a future issuedAt cannot extend its lifetime past now + ttl; fail closed.
        AuthorizationCodeRecord futureIssued = code(T0.plusSeconds(5), T0.plus(Duration.ofMinutes(2)), null);
        assertThat(rejection(at(T0).redeem(futureIssued, DISTRICT, CLIENT, REDIRECT, VERIFIER)))
                .isEqualTo(CodeRedemption.Reason.EXPIRED);
    }

    @Test
    void unknownCodeWrongTenantAndWrongClientAreRejectedWithoutConsumingTheCode() {
        assertThat(rejection(at(T0).redeem(null, DISTRICT, CLIENT, REDIRECT, VERIFIER)))
                .isEqualTo(CodeRedemption.Reason.UNKNOWN_CODE);
        assertThat(rejection(at(T0).redeem(fresh(), "shelbyville", CLIENT, REDIRECT, VERIFIER)))
                .isEqualTo(CodeRedemption.Reason.TENANT_MISMATCH);
        assertThat(rejection(at(T0).redeem(fresh(), DISTRICT, "student-app", REDIRECT, VERIFIER)))
                .isEqualTo(CodeRedemption.Reason.CLIENT_MISMATCH);
        // A used code presented by another client is rejected, not used to trigger revocation of someone else's grant.
        AuthorizationCodeRecord used = code(T0, T0.plus(Duration.ofMinutes(2)), T0.plusSeconds(1));
        assertThat(rejection(at(T0).redeem(used, DISTRICT, "student-app", REDIRECT, VERIFIER)))
                .isEqualTo(CodeRedemption.Reason.CLIENT_MISMATCH);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            "https://app.example.com/oauth/callback/",          // trailing slash
            "https://app.example.com/oauth/callback?",          // empty query
            "https://app.example.com/oauth/callback?x=1",       // added query
            "https://app.example.com/oauth/callback#frag",      // fragment
            "https://app.example.com/oauth/callback#",          // empty fragment
            "https://APP.example.com/oauth/callback",           // host case
            "https://app.example.com/OAuth/callback",           // path case
            "HTTPS://app.example.com/oauth/callback",           // scheme case
            "http://app.example.com/oauth/callback",            // http vs https
            "https://app.example.com:443/oauth/callback",       // explicit default port
            "https://app.example.com/oauth%2Fcallback",         // encoded slash
            "https://app.example.com/oauth/%63allback",         // encoded unreserved letter
            "https://app.example.com/oauth/callback%20",        // encoded trailing space
            "https://app.example.com/oauth/./callback",         // dot segment
            "https://app.example.com//oauth/callback",          // doubled slash
            "https://app.example.com.evil.example/oauth/callback", // prefix of a longer host
            "https://app.example.com/oauth/callbackx",          // the stored value is a prefix
            "https://app.example.com/oauth/callbac",            // a prefix of the stored value
            "https://app.example.com/oauth/callback ",          // trailing space
            " https://app.example.com/oauth/callback",          // leading space
            "https://app.exаmple.com/oauth/callback"})          // Cyrillic 'а' homoglyph
    void redirectUriMustMatchByteForByte(String presented) {
        assertThat(rejection(redeem(fresh(), presented))).isEqualTo(CodeRedemption.Reason.REDIRECT_URI_MISMATCH);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void aMissingRedirectUriIsAMismatch(String presented) {
        assertThat(rejection(redeem(fresh(), presented))).isEqualTo(CodeRedemption.Reason.REDIRECT_URI_MISMATCH);
    }

    @Test
    void anUnpairedSurrogateNeverMatchesTheCharacterAnEncoderWouldSubstitute() {
        // String.getBytes(UTF_8) turns a lone surrogate into '?', so an encoding-based compare would accept this.
        AuthorizationCodeRecord stored = new AuthorizationCodeRecord("hash-4", DISTRICT, CLIENT,
                "https://app.example.com/cb?x", CHALLENGE, PkceVerifier.METHOD_S256, SCOPES, T0,
                T0.plus(Duration.ofMinutes(2)), null);
        assertThat(rejection(redeem(stored, "https://app.example.com/cb\uD800x")))
                .isEqualTo(CodeRedemption.Reason.REDIRECT_URI_MISMATCH);
        assertThat(rejection(redeem(stored, "https://app.example.com/cb\uDFFFx")))
                .isEqualTo(CodeRedemption.Reason.REDIRECT_URI_MISMATCH);
        assertThat(redeem(stored, "https://app.example.com/cb?x")).isInstanceOf(CodeRedemption.Redeem.class);
    }

    @Test
    void customSchemeRedirectsMatchExactlyToo() {
        AuthorizationCodeRecord mobile = new AuthorizationCodeRecord("hash-2", DISTRICT, CLIENT,
                "familyaccess://signed-in", CHALLENGE, PkceVerifier.METHOD_S256, SCOPES, T0,
                T0.plus(Duration.ofMinutes(2)), null);
        assertThat(redeem(mobile, "familyaccess://signed-in")).isInstanceOf(CodeRedemption.Redeem.class);
        assertThat(rejection(redeem(mobile, "familyaccess://signed-in/"))).isEqualTo(CodeRedemption.Reason.REDIRECT_URI_MISMATCH);
        assertThat(rejection(redeem(mobile, "FamilyAccess://signed-in"))).isEqualTo(CodeRedemption.Reason.REDIRECT_URI_MISMATCH);
    }

    @Test
    void pkceVerifierMustMatchAndOnlyS256IsAccepted() {
        AuthorizationCodeEvaluator evaluator = at(T0.plusSeconds(1));
        assertThat(rejection(evaluator.redeem(fresh(), DISTRICT, CLIENT, REDIRECT, VERIFIER.replace('d', 'e'))))
                .isEqualTo(CodeRedemption.Reason.PKCE_MISMATCH);
        assertThat(rejection(evaluator.redeem(fresh(), DISTRICT, CLIENT, REDIRECT, null)))
                .isEqualTo(CodeRedemption.Reason.PKCE_MALFORMED_VERIFIER);
        AuthorizationCodeRecord plain = new AuthorizationCodeRecord("hash-3", DISTRICT, CLIENT, REDIRECT, CHALLENGE,
                "plain", SCOPES, T0, T0.plus(Duration.ofMinutes(2)), null);
        assertThat(rejection(evaluator.redeem(plain, DISTRICT, CLIENT, REDIRECT, VERIFIER)))
                .isEqualTo(CodeRedemption.Reason.PKCE_UNSUPPORTED_METHOD);
    }

    @Test
    void aSecondUseRevokesEveryTokenIssuedFromTheCode() {
        AuthorizationCodeRecord used = code(T0, T0.plus(Duration.ofMinutes(2)), T0.plusSeconds(5));
        assertThat(at(T0.plusSeconds(6)).redeem(used, DISTRICT, CLIENT, REDIRECT, VERIFIER))
                .isEqualTo(new CodeRedemption.RevokeTokensIssuedFromCode("hash-1"));
        // Even an expired, used code still reports reuse (the tokens it minted may be live).
        assertThat(at(T0.plus(Duration.ofHours(1))).redeem(used, DISTRICT, CLIENT, REDIRECT, VERIFIER))
                .isEqualTo(new CodeRedemption.RevokeTokensIssuedFromCode("hash-1"));
    }

    @Test
    void recordToStringRedactsTheHashAndChallenge() {
        assertThat(fresh().toString()).doesNotContain("hash-1", CHALLENGE).contains("redacted");
    }

    /** A store that applies the evaluator's commands the way a real database must: compare-and-set on used_at. */
    private static final class AtomicCodeStore {
        final Map<String, AuthorizationCodeRecord> codes = new ConcurrentHashMap<>();
        final Map<String, List<String>> tokensByCode = new ConcurrentHashMap<>();
        final Set<String> revokedTokens = ConcurrentHashMap.newKeySet();
        final OpaqueTokenGenerator generator = new OpaqueTokenGenerator();

        /** UPDATE codes SET used_at = ? WHERE code_hash = ? AND used_at IS NULL; true when one row changed. */
        boolean compareAndSetUsedAt(CodeRedemption.MarkCodeUsed command) {
            AuthorizationCodeRecord current = codes.get(command.codeHash());
            if (current == null || current.usedAt() != command.expectedUsedAt()) {
                return false;
            }
            AuthorizationCodeRecord used = new AuthorizationCodeRecord(current.codeHash(), current.districtSlug(),
                    current.clientId(), current.redirectUri(), current.codeChallenge(), current.codeChallengeMethod(),
                    current.scopes(), current.issuedAt(), current.expiresAt(), command.usedAt());
            return codes.replace(command.codeHash(), current, used);
        }

        /** Returns the issued access token, or null when the exchange failed. */
        String exchange(AuthorizationCodeEvaluator evaluator, String codeHash, CountDownLatch bothEvaluated)
                throws InterruptedException {
            CodeRedemption result = evaluator.redeem(codes.get(codeHash), DISTRICT, CLIENT, REDIRECT, VERIFIER);
            if (bothEvaluated != null) {
                bothEvaluated.countDown();
                bothEvaluated.await();
            }
            return switch (result) {
                case CodeRedemption.Redeem redeem -> {
                    // Mint first, as a transaction would before committing; keep it only if the CAS wins.
                    IssuedToken token = generator.issue(TokenType.ACCESS_TOKEN);
                    tokensByCode.computeIfAbsent(codeHash, h -> new CopyOnWriteArrayList<>()).add(token.tokenHash());
                    if (compareAndSetUsedAt(redeem.markUsed())) {
                        yield token.tokenHash();
                    }
                    apply(redeem.markUsed().lostCompareAndSet());
                    yield null;
                }
                case CodeRedemption.RevokeTokensIssuedFromCode revoke -> {
                    apply(revoke);
                    yield null;
                }
                case CodeRedemption.Reject reject -> null;
            };
        }

        void apply(CodeRedemption command) {
            if (command instanceof CodeRedemption.RevokeTokensIssuedFromCode revoke) {
                revokedTokens.addAll(tokensByCode.getOrDefault(revoke.codeHash(), List.of()));
            }
        }
    }

    @RepeatedTest(25)
    void twoConcurrentRedemptionsYieldOneWinnerAndTheLoserRevokesItsTokens() throws Exception {
        AtomicCodeStore store = new AtomicCodeStore();
        store.codes.put("hash-1", fresh());
        AuthorizationCodeEvaluator evaluator = at(T0.plusSeconds(1));
        CountDownLatch bothEvaluated = new CountDownLatch(2);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<String> a = pool.submit(() -> store.exchange(evaluator, "hash-1", bothEvaluated));
            Future<String> b = pool.submit(() -> store.exchange(evaluator, "hash-1", bothEvaluated));
            String tokenA = a.get();
            String tokenB = b.get();
            assertThat(tokenA == null ^ tokenB == null).as("exactly one compare-and-set wins").isTrue();
            String winner = tokenA != null ? tokenA : tokenB;
            assertThat(store.revokedTokens).as("the lost race is a second use: every token from the code is revoked")
                    .contains(winner);
        }
        assertThat(store.codes.get("hash-1").usedAt()).isEqualTo(T0.plusSeconds(1));
    }

    @Test
    void aSequentialReplayAfterSuccessRevokesTheFirstExchangesTokens() throws Exception {
        AtomicCodeStore store = new AtomicCodeStore();
        store.codes.put("hash-1", fresh());
        AuthorizationCodeEvaluator evaluator = at(T0.plusSeconds(1));
        String first = store.exchange(evaluator, "hash-1", null);
        assertThat(first).isNotNull();
        assertThat(store.exchange(evaluator, "hash-1", null)).isNull();
        assertThat(store.revokedTokens).containsExactly(first);
    }
}
