package org.hydrogen.webhooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator.IssuedToken;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator.TokenType;
import org.hydrogen.webhooks.oauth.PkceVerifier;
import org.hydrogen.webhooks.oauth.RefreshDecision;
import org.hydrogen.webhooks.oauth.RefreshPolicy;
import org.hydrogen.webhooks.oauth.RefreshTokenFamilyEvaluator;
import org.hydrogen.webhooks.oauth.RefreshTokenRecord;
import org.hydrogen.webhooks.oauth.ScopeMatcher;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class PkceAndTokenRotationTest {

    // RFC 7636 Appendix B
    private static final String RFC_VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String RFC_CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";

    @Nested
    class Pkce {
        @Test
        void rfc7636AppendixBVectorVerifies() {
            assertThat(PkceVerifier.challengeFor(RFC_VERIFIER)).isEqualTo(RFC_CHALLENGE);
            assertThat(PkceVerifier.verify("S256", RFC_CHALLENGE, RFC_VERIFIER)).isEqualTo(PkceVerifier.Result.VALID);
            assertThat(PkceVerifier.matches("S256", RFC_CHALLENGE, RFC_VERIFIER)).isTrue();
        }

        @Test
        void plainMethodIsRejectedEvenWhenVerifierEqualsChallenge() {
            // With "plain" the challenge IS the verifier; a verifier-shaped challenge must still be refused.
            assertThat(PkceVerifier.verify("plain", RFC_VERIFIER, RFC_VERIFIER))
                    .isEqualTo(PkceVerifier.Result.UNSUPPORTED_METHOD);
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", "plain", "PLAIN", "s256", "S512", "S256 ", " S256", "sha256"})
        void everyMethodOtherThanExactS256IsRejectedIncludingMissing(String method) {
            assertThat(PkceVerifier.verify(method, RFC_CHALLENGE, RFC_VERIFIER))
                    .isEqualTo(PkceVerifier.Result.UNSUPPORTED_METHOD);
        }

        @Test
        void verifierLengthBoundsAre43To128() {
            assertThat(PkceVerifier.isValidVerifier("a".repeat(42))).isFalse();
            assertThat(PkceVerifier.isValidVerifier("a".repeat(43))).isTrue();
            assertThat(PkceVerifier.isValidVerifier("a".repeat(128))).isTrue();
            assertThat(PkceVerifier.isValidVerifier("a".repeat(129))).isFalse();
            assertThat(PkceVerifier.isValidVerifier(null)).isFalse();
            assertThat(PkceVerifier.verify("S256", RFC_CHALLENGE, "short"))
                    .isEqualTo(PkceVerifier.Result.MALFORMED_VERIFIER);
        }

        @ParameterizedTest
        @ValueSource(strings = {"+", "/", "=", " ", "\n", "%41", "é", "!", "*", ":", "@", "\u0000"})
        void verifierOutsideTheUnreservedAlphabetIsRejected(String bad) {
            String verifier = "a".repeat(42) + bad;
            assertThat(PkceVerifier.isValidVerifier(verifier)).isFalse();
            assertThat(PkceVerifier.verify("S256", RFC_CHALLENGE, verifier))
                    .isEqualTo(PkceVerifier.Result.MALFORMED_VERIFIER);
        }

        @Test
        void allUnreservedPunctuationIsAccepted() {
            assertThat(PkceVerifier.isValidVerifier("-._~".repeat(11))).isTrue();
        }

        @Test
        void wrongVerifierAndTamperedChallengeMismatch() {
            String other = "A".repeat(43);
            assertThat(PkceVerifier.verify("S256", RFC_CHALLENGE, other)).isEqualTo(PkceVerifier.Result.MISMATCH);
            String flipped = "F" + RFC_CHALLENGE.substring(1);
            assertThat(PkceVerifier.verify("S256", flipped, RFC_VERIFIER)).isEqualTo(PkceVerifier.Result.MISMATCH);
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", "short", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM=", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw+cM",
                "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-c"})
        void malformedChallengeShapeIsRejected(String challenge) {
            assertThat(PkceVerifier.verify("S256", challenge, RFC_VERIFIER))
                    .isEqualTo(PkceVerifier.Result.MALFORMED_CHALLENGE);
        }

        @Test
        void challengeForRefusesAnInvalidVerifier() {
            assertThatThrownBy(() -> PkceVerifier.challengeFor("too-short"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    class Tokens {
        private final OpaqueTokenGenerator generator = new OpaqueTokenGenerator(new SecureRandom());

        @Test
        void issuesTypedPrefixedHighEntropyTokensAndHashesThem() {
            for (TokenType type : TokenType.values()) {
                IssuedToken token = generator.issue(type);
                assertThat(token.rawToken()).startsWith(type.prefix());
                assertThat(token.rawToken().length()).isEqualTo(type.prefix().length() + 43);
                assertThat(token.tokenHash()).matches("[0-9a-f]{64}").isEqualTo(OpaqueTokenGenerator.hash(token.rawToken()));
                assertThat(OpaqueTokenGenerator.typeOf(token.rawToken())).contains(type);
            }
            assertThat(TokenType.AUTHORIZATION_CODE.prefix()).isEqualTo("hyd_code_");
            assertThat(TokenType.ACCESS_TOKEN.prefix()).isEqualTo("hyd_at_");
            assertThat(TokenType.REFRESH_TOKEN.prefix()).isEqualTo("hyd_rt_");
        }

        @Test
        void tokensAreUnique() {
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < 500; i++) {
                assertThat(seen.add(generator.issue(TokenType.ACCESS_TOKEN).rawToken())).isTrue();
            }
        }

        @Test
        void issuedTokenToStringNeverPrintsTheRawSecret() {
            IssuedToken token = generator.issue(TokenType.REFRESH_TOKEN);
            assertThat(token.toString()).doesNotContain(token.rawToken()).contains("redacted");
        }

        @Test
        void wellFormedLookupRejectsWrongTypeAndGarbage() {
            IssuedToken access = generator.issue(TokenType.ACCESS_TOKEN);
            assertThat(OpaqueTokenGenerator.hashIfWellFormed(access.rawToken(), TokenType.ACCESS_TOKEN))
                    .contains(access.tokenHash());
            assertThat(OpaqueTokenGenerator.hashIfWellFormed(access.rawToken(), TokenType.REFRESH_TOKEN)).isEmpty();
            assertThat(OpaqueTokenGenerator.hashIfWellFormed("hyd_at_short", TokenType.ACCESS_TOKEN)).isEmpty();
            assertThat(OpaqueTokenGenerator.hashIfWellFormed(null, TokenType.ACCESS_TOKEN)).isEmpty();
            assertThat(OpaqueTokenGenerator.typeOf("hyd_at_" + "!".repeat(43))).isEqualTo(Optional.empty());
        }

        @Test
        void hashComparisonIsExactAndNullSafe() {
            String h = OpaqueTokenGenerator.hash("x");
            assertThat(OpaqueTokenGenerator.hashesEqual(h, h)).isTrue();
            assertThat(OpaqueTokenGenerator.hashesEqual(h, OpaqueTokenGenerator.hash("y"))).isFalse();
            assertThat(OpaqueTokenGenerator.hashesEqual(null, h)).isFalse();
        }
    }

    @Nested
    class Scopes {
        private final Set<String> allowed = Set.of("students:read", "attendance:read", "grades:read");

        @Test
        void grantsExactSubsetAndDeduplicates() {
            var decision = ScopeMatcher.authorize(allowed, "grades:read students:read  grades:read");
            assertThat(decision.granted()).isTrue();
            assertThat(decision.scopes()).containsExactly("grades:read", "students:read");
        }

        @ParameterizedTest
        @ValueSource(strings = {"students:write", "students", "students:read:extra", "STUDENTS:READ", "grades:read admin"})
        void unknownScopeIsRejectedEvenAlongsideValidOnes(String requested) {
            var decision = ScopeMatcher.authorize(allowed, requested);
            assertThat(decision.granted()).isFalse();
            assertThat(decision.reason()).isEqualTo(ScopeMatcher.Reason.UNKNOWN_SCOPE);
            assertThat(decision.scopes()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"*", "students:*", "* students:read", "grades:read *"})
        void wildcardEscalationIsRejectedEvenForAClientRegisteredWithAStar(String requested) {
            assertThat(ScopeMatcher.authorize(allowed, requested).reason()).isEqualTo(ScopeMatcher.Reason.WILDCARD_SCOPE);
            assertThat(ScopeMatcher.authorize(Set.of("*"), requested).granted()).isFalse();
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", "   "})
        void emptyRequestIsRejectedRatherThanDefaultedToEverything(String requested) {
            assertThat(ScopeMatcher.authorize(allowed, requested).reason()).isEqualTo(ScopeMatcher.Reason.EMPTY_SCOPE);
        }

        @ParameterizedTest
        @ValueSource(strings = {"students:read\tgrades:read", "students:read\ngrades:read", "bad\"quote", "back\\slash", "é"})
        void malformedCharactersAreRejected(String requested) {
            assertThat(ScopeMatcher.authorize(allowed, requested).reason()).isEqualTo(ScopeMatcher.Reason.MALFORMED_SCOPE);
        }
    }

    @Nested
    class RefreshRotation {
        private static final String DISTRICT = "springfield";
        private static final String CLIENT = "family-app";
        private static final Instant T0 = Instant.parse("2026-12-13T12:00:00Z");

        /** Minimal in-memory host that applies decisions the way the real store must. */
        private final class Host {
            final OpaqueTokenGenerator generator = new OpaqueTokenGenerator();
            final Map<String, RefreshTokenRecord> byHash = new HashMap<>();
            Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
            final RefreshPolicy policy = new RefreshPolicy(Duration.ofMinutes(15), Duration.ofDays(30), Duration.ofDays(90));

            IssuedToken issueFirst(String district, String client, Set<String> scopes) {
                IssuedToken t = generator.issue(TokenType.REFRESH_TOKEN);
                byHash.put(t.tokenHash(), new RefreshTokenRecord(t.tokenHash(), "fam-1", district, client, scopes,
                        clock.instant(), clock.instant().plus(policy.refreshTokenTtl()), RefreshTokenRecord.State.ACTIVE,
                        null));
                return t;
            }

            RefreshDecision refresh(IssuedToken presented, String district, String client, String scope) {
                var evaluator = new RefreshTokenFamilyEvaluator(clock, policy);
                RefreshTokenRecord stored = byHash.get(OpaqueTokenGenerator.hash(presented.rawToken()));
                RefreshDecision decision = evaluator.evaluate(stored, district, client, scope);
                switch (decision.outcome()) {
                    case ROTATE -> byHash.put(stored.tokenHash(), withState(stored, RefreshTokenRecord.State.ROTATED));
                    case REVOKE_ENTIRE_FAMILY -> byHash.replaceAll((h, r) ->
                            r.familyId().equals(decision.familyId()) ? withState(r, RefreshTokenRecord.State.REVOKED) : r);
                    case REJECT -> { }
                }
                return decision;
            }

            IssuedToken successor(RefreshTokenRecord parent, RefreshDecision decision) {
                IssuedToken t = generator.issue(TokenType.REFRESH_TOKEN);
                byHash.put(t.tokenHash(), new RefreshTokenRecord(t.tokenHash(), parent.familyId(), parent.districtSlug(),
                        parent.clientId(), decision.grantedScopes(), parent.familyIssuedAt(),
                        decision.newRefreshExpiresAt(), RefreshTokenRecord.State.ACTIVE, null));
                return t;
            }

            RefreshTokenRecord record(IssuedToken t) {
                return byHash.get(t.tokenHash());
            }

            private RefreshTokenRecord withState(RefreshTokenRecord r, RefreshTokenRecord.State state) {
                return new RefreshTokenRecord(r.tokenHash(), r.familyId(), r.districtSlug(), r.clientId(), r.scopes(),
                        r.familyIssuedAt(), r.expiresAt(), state, r.familyRevokedAt());
            }
        }

        private final Set<String> granted = Set.of("students:read", "grades:read");

        @Test
        void normalRotationIssuesASuccessorAndAdvancesExpiry() {
            Host host = new Host();
            IssuedToken first = host.issueFirst(DISTRICT, CLIENT, granted);
            RefreshTokenRecord firstRecord = host.record(first);

            host.clock = Clock.fixed(T0.plus(Duration.ofDays(1)), ZoneOffset.UTC);
            RefreshDecision decision = host.refresh(first, DISTRICT, CLIENT, null);

            assertThat(decision.outcome()).isEqualTo(RefreshDecision.Outcome.ROTATE);
            assertThat(decision.grantedScopes()).containsExactlyInAnyOrderElementsOf(granted);
            assertThat(decision.newRefreshExpiresAt()).isEqualTo(T0.plus(Duration.ofDays(31)));
            assertThat(decision.newAccessExpiresAt()).isEqualTo(T0.plus(Duration.ofDays(1)).plus(Duration.ofMinutes(15)));

            IssuedToken second = host.successor(firstRecord, decision);
            assertThat(host.refresh(second, DISTRICT, CLIENT, null).outcome()).isEqualTo(RefreshDecision.Outcome.ROTATE);
        }

        @Test
        void reuseOfARotatedTokenRevokesTheWholeFamilyIncludingTheLegitimateSuccessor() {
            Host host = new Host();
            IssuedToken first = host.issueFirst(DISTRICT, CLIENT, granted);
            RefreshTokenRecord firstRecord = host.record(first);
            RefreshDecision d1 = host.refresh(first, DISTRICT, CLIENT, null);
            IssuedToken second = host.successor(firstRecord, d1);

            // An attacker (or a buggy client) replays the first token.
            RefreshDecision replay = host.refresh(first, DISTRICT, CLIENT, null);
            assertThat(replay.outcome()).isEqualTo(RefreshDecision.Outcome.REVOKE_ENTIRE_FAMILY);
            assertThat(replay.reason()).isEqualTo(RefreshDecision.Reason.REUSE_DETECTED);
            assertThat(replay.familyId()).isEqualTo("fam-1");

            // The never-used legitimate successor is now dead too: breach containment.
            RefreshDecision afterRevoke = host.refresh(second, DISTRICT, CLIENT, null);
            assertThat(afterRevoke.outcome()).isEqualTo(RefreshDecision.Outcome.REJECT);
            assertThat(afterRevoke.reason()).isEqualTo(RefreshDecision.Reason.FAMILY_REVOKED);
        }

        @Test
        void crossDistrictPresentationIsRejectedWithoutTouchingTheFamily() {
            Host host = new Host();
            IssuedToken first = host.issueFirst(DISTRICT, CLIENT, granted);

            RefreshDecision other = host.refresh(first, "shelbyville", CLIENT, null);
            assertThat(other.outcome()).isEqualTo(RefreshDecision.Outcome.REJECT);
            assertThat(other.reason()).isEqualTo(RefreshDecision.Reason.TENANT_MISMATCH);
            assertThat(other.familyId()).isNull();
            assertThat(host.record(first).state()).isEqualTo(RefreshTokenRecord.State.ACTIVE);

            // Even a ROTATED token presented cross-tenant must not be usable to revoke the family.
            host.refresh(first, DISTRICT, CLIENT, null);
            RefreshDecision otherAgain = host.refresh(first, "shelbyville", CLIENT, null);
            assertThat(otherAgain.outcome()).isEqualTo(RefreshDecision.Outcome.REJECT);
        }

        @Test
        void wrongClientIsRejectedWithoutRotating() {
            Host host = new Host();
            IssuedToken first = host.issueFirst(DISTRICT, CLIENT, granted);
            RefreshDecision d = host.refresh(first, DISTRICT, "student-app", null);
            assertThat(d.reason()).isEqualTo(RefreshDecision.Reason.CLIENT_MISMATCH);
            assertThat(host.record(first).state()).isEqualTo(RefreshTokenRecord.State.ACTIVE);
        }

        @Test
        void scopeEscalationIsRejectedAndNarrowingIsAllowed() {
            Host host = new Host();
            IssuedToken first = host.issueFirst(DISTRICT, CLIENT, granted);

            // attendance:read may be registered for the client, but it was never granted on this family.
            RefreshDecision escalate = host.refresh(first, DISTRICT, CLIENT, "students:read attendance:read");
            assertThat(escalate.outcome()).isEqualTo(RefreshDecision.Outcome.REJECT);
            assertThat(escalate.reason()).isEqualTo(RefreshDecision.Reason.SCOPE_ESCALATION);
            assertThat(host.refresh(first, DISTRICT, CLIENT, "*").reason()).isEqualTo(RefreshDecision.Reason.SCOPE_WILDCARD);
            assertThat(host.refresh(first, DISTRICT, CLIENT, " ").reason()).isEqualTo(RefreshDecision.Reason.SCOPE_EMPTY);
            assertThat(host.record(first).state()).isEqualTo(RefreshTokenRecord.State.ACTIVE);

            RefreshDecision narrow = host.refresh(first, DISTRICT, CLIENT, "students:read");
            assertThat(narrow.outcome()).isEqualTo(RefreshDecision.Outcome.ROTATE);
            assertThat(narrow.grantedScopes()).containsExactly("students:read");
        }

        @Test
        void expiredTokenIsRejectedAtTheBoundary() {
            Host host = new Host();
            IssuedToken first = host.issueFirst(DISTRICT, CLIENT, granted);
            host.clock = Clock.fixed(T0.plus(Duration.ofDays(30)).minusSeconds(1), ZoneOffset.UTC);
            assertThat(new RefreshTokenFamilyEvaluator(host.clock, host.policy)
                    .evaluate(host.record(first), DISTRICT, CLIENT, null).outcome())
                    .isEqualTo(RefreshDecision.Outcome.ROTATE);
            host.clock = Clock.fixed(T0.plus(Duration.ofDays(30)), ZoneOffset.UTC);
            RefreshDecision d = host.refresh(first, DISTRICT, CLIENT, null);
            assertThat(d.outcome()).isEqualTo(RefreshDecision.Outcome.REJECT);
            assertThat(d.reason()).isEqualTo(RefreshDecision.Reason.EXPIRED);
        }

        @Test
        void familyAbsoluteLifetimeCapsSlidingRotation() {
            Host host = new Host();
            IssuedToken t = host.issueFirst(DISTRICT, CLIENT, granted);
            RefreshTokenRecord parent = host.record(t);
            // Rotate at day 80: the sliding 30 days would reach day 110, but the family dies at day 90.
            host.clock = Clock.fixed(T0.plus(Duration.ofDays(29)), ZoneOffset.UTC);
            RefreshDecision d = host.refresh(t, DISTRICT, CLIENT, null);
            IssuedToken t2 = host.successor(parent, d);
            host.clock = Clock.fixed(T0.plus(Duration.ofDays(58)), ZoneOffset.UTC);
            RefreshDecision d2 = host.refresh(t2, DISTRICT, CLIENT, null);
            IssuedToken t3 = host.successor(host.record(t2), d2);
            host.clock = Clock.fixed(T0.plus(Duration.ofDays(80)), ZoneOffset.UTC);
            RefreshDecision d3 = host.refresh(t3, DISTRICT, CLIENT, null);
            assertThat(d3.outcome()).isEqualTo(RefreshDecision.Outcome.ROTATE);
            assertThat(d3.newRefreshExpiresAt()).isEqualTo(T0.plus(Duration.ofDays(90)));
            assertThat(d3.newAccessExpiresAt()).isBeforeOrEqualTo(T0.plus(Duration.ofDays(90)));
        }

        @Test
        void unknownTokenIsRejected() {
            var evaluator = new RefreshTokenFamilyEvaluator(Clock.fixed(T0, ZoneOffset.UTC), RefreshPolicy.defaults());
            RefreshDecision d = evaluator.evaluate(null, DISTRICT, CLIENT, null);
            assertThat(d.outcome()).isEqualTo(RefreshDecision.Outcome.REJECT);
            assertThat(d.reason()).isEqualTo(RefreshDecision.Reason.UNKNOWN_TOKEN);
        }

        @Test
        void recordToStringDoesNotLeakTheTokenHash() {
            Host host = new Host();
            IssuedToken first = host.issueFirst(DISTRICT, CLIENT, granted);
            assertThat(host.record(first).toString()).doesNotContain(first.tokenHash());
        }
    }
}
