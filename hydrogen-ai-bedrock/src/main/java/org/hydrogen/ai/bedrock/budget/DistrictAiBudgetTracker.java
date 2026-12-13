package org.hydrogen.ai.bedrock.budget;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe per-district daily AI token and cost-cents tracker with atomic reservation,
 * reconciliation to actual token counts, and idempotent rollback on transport errors.
 */
public final class DistrictAiBudgetTracker {

    private final DistrictBudgetPolicy defaultPolicy;
    private final ConcurrentHashMap<String, DistrictBudgetPolicy> overrides = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<DistrictDayKey, DailyLedger> ledgers = new ConcurrentHashMap<>();
    private final Clock clock;

    public DistrictAiBudgetTracker() {
        this(DistrictBudgetPolicy.DEFAULT, Clock.systemUTC());
    }

    public DistrictAiBudgetTracker(DistrictBudgetPolicy defaultPolicy, Clock clock) {
        this.defaultPolicy = Objects.requireNonNull(defaultPolicy, "defaultPolicy");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public void setPolicy(String districtId, DistrictBudgetPolicy policy) {
        overrides.put(normalizeDistrict(districtId), Objects.requireNonNull(policy, "policy"));
    }

    public DistrictBudgetPolicy policyFor(String districtId) {
        return overrides.getOrDefault(normalizeDistrict(districtId), defaultPolicy);
    }

    /**
     * Atomically reserves estimated tokens and cost-cents for today's district ledger.
     *
     * @throws BudgetExceededException if reserving would exceed either daily cap
     */
    public Reservation reserve(String districtId, long estimatedTokens, long estimatedCostCents) {
        String normalized = normalizeDistrict(districtId);
        long tokens = Math.max(0L, estimatedTokens);
        long cents = Math.max(0L, estimatedCostCents);
        DistrictBudgetPolicy policy = policyFor(normalized);
        LocalDate today = LocalDate.now(clock);
        DailyLedger ledger = ledgers.computeIfAbsent(new DistrictDayKey(normalized, today), k -> new DailyLedger());

        synchronized (ledger) {
            if (policy.dailyTokenCap() == 0 || ledger.usedTokens + tokens > policy.dailyTokenCap()) {
                throw new BudgetExceededException(
                        "District '" + normalized + "' daily AI token cap (" + policy.dailyTokenCap() + ") exceeded.");
            }
            if (policy.dailyCostCentsCap() == 0 || ledger.usedCostCents + cents > policy.dailyCostCentsCap()) {
                throw new BudgetExceededException(
                        "District '" + normalized + "' daily AI cost cap (" + policy.dailyCostCentsCap()
                                + " cents) exceeded.");
            }
            ledger.usedTokens += tokens;
            ledger.usedCostCents += cents;
        }
        return new Reservation(ledger, tokens, cents);
    }

    public BudgetSnapshot snapshot(String districtId) {
        String normalized = normalizeDistrict(districtId);
        LocalDate today = LocalDate.now(clock);
        DistrictBudgetPolicy policy = policyFor(normalized);
        DailyLedger ledger = ledgers.get(new DistrictDayKey(normalized, today));
        if (ledger == null) {
            return new BudgetSnapshot(normalized, today, 0, policy.dailyTokenCap(), 0, policy.dailyCostCentsCap());
        }
        synchronized (ledger) {
            return new BudgetSnapshot(
                    normalized,
                    today,
                    ledger.usedTokens,
                    policy.dailyTokenCap(),
                    ledger.usedCostCents,
                    policy.dailyCostCentsCap());
        }
    }

    private static String normalizeDistrict(String districtId) {
        return districtId == null || districtId.isBlank() ? "default" : districtId.trim();
    }

    private record DistrictDayKey(String districtId, LocalDate date) {}

    private static final class DailyLedger {
        long usedTokens;
        long usedCostCents;
    }

    /**
     * Handle for one reserved budget slice; supports idempotent rollback or reconciliation to actual usage.
     */
    public static final class Reservation {

        private final DailyLedger ledger;
        private final long reservedTokens;
        private final long reservedCostCents;
        private final AtomicBoolean finalized = new AtomicBoolean(false);

        private Reservation(DailyLedger ledger, long reservedTokens, long reservedCostCents) {
            this.ledger = ledger;
            this.reservedTokens = reservedTokens;
            this.reservedCostCents = reservedCostCents;
        }

        public void rollback() {
            if (!finalized.compareAndSet(false, true)) {
                return;
            }
            synchronized (ledger) {
                ledger.usedTokens = Math.max(0L, ledger.usedTokens - reservedTokens);
                ledger.usedCostCents = Math.max(0L, ledger.usedCostCents - reservedCostCents);
            }
        }

        public void commitActual(long actualTokens, long actualCostCents) {
            if (!finalized.compareAndSet(false, true)) {
                return;
            }
            long clampedTokens = Math.max(0L, actualTokens);
            long clampedCents = Math.max(0L, actualCostCents);
            synchronized (ledger) {
                ledger.usedTokens = Math.max(0L, ledger.usedTokens - reservedTokens + clampedTokens);
                ledger.usedCostCents = Math.max(0L, ledger.usedCostCents - reservedCostCents + clampedCents);
            }
        }
    }
}
