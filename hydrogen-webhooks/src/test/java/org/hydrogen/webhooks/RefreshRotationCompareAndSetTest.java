package org.hydrogen.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator.IssuedToken;
import org.hydrogen.webhooks.oauth.OpaqueTokenGenerator.TokenType;
import org.hydrogen.webhooks.oauth.RefreshDecision;
import org.hydrogen.webhooks.oauth.RefreshPolicy;
import org.hydrogen.webhooks.oauth.RefreshTokenFamilyEvaluator;
import org.hydrogen.webhooks.oauth.RefreshTokenRecord;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/**
 * Finding 4: the rotation compare-and-set is part of the decision's type, a lost compare-and-set revokes the family,
 * and a revoked family (family-level state, not per-token) can never rotate again.
 */
class RefreshRotationCompareAndSetTest {

    private static final Instant T0 = Instant.parse("2026-12-13T12:00:00Z");
    private static final String DISTRICT = "springfield";
    private static final String CLIENT = "family-app";
    private static final Set<String> SCOPES = Set.of("students:read");
    private static final RefreshPolicy POLICY = RefreshPolicy.defaults();

    private static RefreshTokenRecord record(String hash, RefreshTokenRecord.State state, Instant familyRevokedAt) {
        return new RefreshTokenRecord(hash, "fam-1", DISTRICT, CLIENT, SCOPES, T0, T0.plus(Duration.ofDays(30)), state,
                familyRevokedAt);
    }

    private static RefreshTokenFamilyEvaluator evaluator() {
        return new RefreshTokenFamilyEvaluator(Clock.fixed(T0.plusSeconds(60), ZoneOffset.UTC), POLICY);
    }

    @Test
    void aRotateDecisionCarriesTheCompareAndSetCommand() {
        RefreshDecision decision = evaluator().evaluate(record("h1", RefreshTokenRecord.State.ACTIVE, null), DISTRICT,
                CLIENT, null);
        assertThat(decision.outcome()).isEqualTo(RefreshDecision.Outcome.ROTATE);
        RefreshDecision.RotationCommand command = decision.rotation();
        assertThat(command.presentedHash()).isEqualTo("h1");
        assertThat(command.familyId()).isEqualTo("fam-1");
        assertThat(command.expectedState()).isEqualTo(RefreshTokenRecord.State.ACTIVE);
        assertThat(command.newState()).isEqualTo(RefreshTokenRecord.State.ROTATED);
        RefreshDecision lost = command.lostCompareAndSet();
        assertThat(lost.outcome()).isEqualTo(RefreshDecision.Outcome.REVOKE_ENTIRE_FAMILY);
        assertThat(lost.reason()).isEqualTo(RefreshDecision.Reason.REUSE_DETECTED);
        assertThat(lost.familyId()).isEqualTo("fam-1");
        assertThat(lost.rotation()).isNull();
        assertThat(command.toString()).doesNotContain("h1");
    }

    @Test
    void onlyRotateDecisionsCarryACommand() {
        assertThat(evaluator().evaluate(record("h1", RefreshTokenRecord.State.ROTATED, null), DISTRICT, CLIENT, null)
                .rotation()).isNull();
        assertThat(evaluator().evaluate(record("h1", RefreshTokenRecord.State.ACTIVE, null), "other", CLIENT, null)
                .rotation()).isNull();
    }

    @Test
    void aRevokedFamilyNeverRotatesEvenWhenTheTokenRowStillSaysActive() {
        RefreshDecision decision = evaluator().evaluate(
                record("h2", RefreshTokenRecord.State.ACTIVE, T0.plusSeconds(1)), DISTRICT, CLIENT, null);
        assertThat(decision.outcome()).isEqualTo(RefreshDecision.Outcome.REJECT);
        assertThat(decision.reason()).isEqualTo(RefreshDecision.Reason.FAMILY_REVOKED);
        assertThat(decision.rotation()).isNull();
    }

    @Test
    void aRotatedTokenInAnAlreadyRevokedFamilyIsRejectedNotRevokedAgain() {
        RefreshDecision decision = evaluator().evaluate(
                record("h1", RefreshTokenRecord.State.ROTATED, T0.plusSeconds(1)), DISTRICT, CLIENT, null);
        assertThat(decision.outcome()).isEqualTo(RefreshDecision.Outcome.REJECT);
        assertThat(decision.reason()).isEqualTo(RefreshDecision.Reason.FAMILY_REVOKED);
    }

    /**
     * An atomic store shaped like the real one: a token table with a compare-and-set on state, and a family table
     * whose revocation stamp is joined into every token lookup.
     */
    private static final class AtomicStore {
        final Map<String, RefreshTokenRecord> tokens = new ConcurrentHashMap<>();
        final Map<String, Instant> familyRevokedAt = new ConcurrentHashMap<>();
        final OpaqueTokenGenerator generator = new OpaqueTokenGenerator();

        /** SELECT t.*, f.revoked_at FROM tokens t JOIN families f ... WHERE t.hash = ? */
        RefreshTokenRecord lookup(String hash) {
            RefreshTokenRecord row = tokens.get(hash);
            if (row == null) {
                return null;
            }
            return new RefreshTokenRecord(row.tokenHash(), row.familyId(), row.districtSlug(), row.clientId(),
                    row.scopes(), row.familyIssuedAt(), row.expiresAt(), row.state(),
                    familyRevokedAt.get(row.familyId()));
        }

        /** UPDATE tokens SET state = :new WHERE hash = :presented AND state = :expected; true when one row changed. */
        boolean compareAndSet(RefreshDecision.RotationCommand command) {
            RefreshTokenRecord row = tokens.get(command.presentedHash());
            if (row == null || row.state() != command.expectedState()) {
                return false;
            }
            return tokens.replace(command.presentedHash(), row, new RefreshTokenRecord(row.tokenHash(), row.familyId(),
                    row.districtSlug(), row.clientId(), row.scopes(), row.familyIssuedAt(), row.expiresAt(),
                    command.newState(), null));
        }

        void revokeFamily(String familyId, Instant at) {
            familyRevokedAt.putIfAbsent(familyId, at);
        }

        IssuedToken insertSuccessor(RefreshTokenRecord parent, RefreshDecision decision) {
            IssuedToken t = generator.issue(TokenType.REFRESH_TOKEN);
            tokens.put(t.tokenHash(), new RefreshTokenRecord(t.tokenHash(), parent.familyId(), parent.districtSlug(),
                    parent.clientId(), decision.grantedScopes(), parent.familyIssuedAt(),
                    decision.newRefreshExpiresAt(), RefreshTokenRecord.State.ACTIVE, null));
            return t;
        }

        IssuedToken issueFirst() {
            IssuedToken t = generator.issue(TokenType.REFRESH_TOKEN);
            tokens.put(t.tokenHash(), record(t.tokenHash(), RefreshTokenRecord.State.ACTIVE, null));
            return t;
        }

        /** Applies a decision the documented way; returns the successor, or null. */
        IssuedToken apply(RefreshTokenRecord presented, RefreshDecision decision) {
            switch (decision.outcome()) {
                case ROTATE -> {
                    if (compareAndSet(decision.rotation())) {
                        return insertSuccessor(presented, decision);
                    }
                    apply(presented, decision.rotation().lostCompareAndSet());
                    return null;
                }
                case REVOKE_ENTIRE_FAMILY -> {
                    revokeFamily(decision.familyId(), T0.plusSeconds(60));
                    return null;
                }
                case REJECT -> {
                    return null;
                }
            }
            return null;
        }
    }

    @RepeatedTest(25)
    void twoConcurrentPresentersOneWinsAndTheLoserRevokesTheFamily() throws Exception {
        AtomicStore store = new AtomicStore();
        IssuedToken first = store.issueFirst();
        RefreshTokenFamilyEvaluator evaluator = evaluator();
        CountDownLatch bothEvaluated = new CountDownLatch(2);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<IssuedToken> a = pool.submit(() -> present(store, evaluator, first, bothEvaluated));
            Future<IssuedToken> b = pool.submit(() -> present(store, evaluator, first, bothEvaluated));
            IssuedToken successorA = a.get();
            IssuedToken successorB = b.get();
            assertThat(successorA == null ^ successorB == null).as("exactly one compare-and-set wins").isTrue();
            IssuedToken winner = successorA != null ? successorA : successorB;

            assertThat(store.familyRevokedAt).as("the loser revoked the family").containsKey("fam-1");
            RefreshDecision next = evaluator.evaluate(store.lookup(winner.tokenHash()), DISTRICT, CLIENT, null);
            assertThat(next.outcome()).as("the winner's successor is dead too").isEqualTo(RefreshDecision.Outcome.REJECT);
            assertThat(next.reason()).isEqualTo(RefreshDecision.Reason.FAMILY_REVOKED);
        }
    }

    private static IssuedToken present(AtomicStore store, RefreshTokenFamilyEvaluator evaluator, IssuedToken token,
                                       CountDownLatch bothEvaluated) throws InterruptedException {
        RefreshTokenRecord presented = store.lookup(token.tokenHash());
        RefreshDecision decision = evaluator.evaluate(presented, DISTRICT, CLIENT, null);
        assertThat(decision.outcome()).isEqualTo(RefreshDecision.Outcome.ROTATE); // both saw ACTIVE
        bothEvaluated.countDown();
        bothEvaluated.await();
        return store.apply(presented, decision);
    }

    @Test
    void theLoserRevokingBeforeTheWinnerInsertsItsSuccessorStillLeavesThatSuccessorDead() {
        AtomicStore store = new AtomicStore();
        IssuedToken first = store.issueFirst();
        RefreshTokenFamilyEvaluator evaluator = evaluator();
        RefreshTokenRecord presented = store.lookup(first.tokenHash());
        RefreshDecision winnerDecision = evaluator.evaluate(presented, DISTRICT, CLIENT, null);
        RefreshDecision loserDecision = evaluator.evaluate(presented, DISTRICT, CLIENT, null);

        assertThat(store.compareAndSet(winnerDecision.rotation())).isTrue();   // winner's CAS lands
        assertThat(store.compareAndSet(loserDecision.rotation())).isFalse();   // loser's CAS changes 0 rows
        store.apply(presented, loserDecision.rotation().lostCompareAndSet());  // loser revokes the family now
        IssuedToken late = store.insertSuccessor(presented, winnerDecision);   // winner inserts afterwards

        // The successor row is ACTIVE, but the family-level stamp is joined in, so it can never rotate.
        assertThat(store.tokens.get(late.tokenHash()).state()).isEqualTo(RefreshTokenRecord.State.ACTIVE);
        RefreshDecision attempt = evaluator.evaluate(store.lookup(late.tokenHash()), DISTRICT, CLIENT, null);
        assertThat(attempt.outcome()).isEqualTo(RefreshDecision.Outcome.REJECT);
        assertThat(attempt.reason()).isEqualTo(RefreshDecision.Reason.FAMILY_REVOKED);
    }
}
