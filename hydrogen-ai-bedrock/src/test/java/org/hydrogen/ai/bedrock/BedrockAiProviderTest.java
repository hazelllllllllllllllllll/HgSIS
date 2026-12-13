package org.hydrogen.ai.bedrock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.ai.bedrock.budget.BudgetExceededException;
import org.hydrogen.ai.bedrock.budget.DistrictAiBudgetTracker;
import org.hydrogen.ai.bedrock.budget.DistrictBudgetPolicy;
import org.hydrogen.ai.bedrock.budget.RateLimitExceededException;
import org.hydrogen.ai.bedrock.budget.UserRateLimiter;
import org.hydrogen.ai.bedrock.transport.BedrockTransportException;
import org.hydrogen.ai.bedrock.transport.ConverseResponse;
import org.hydrogen.ai.bedrock.transport.SimulatorBedrockTransport;
import org.hydrogen.ai.bedrock.zdr.BedrockZdrGate;
import org.hydrogen.ai.bedrock.zdr.ZdrGateBlockedException;
import org.hydrogen.spi.AiProvider.AiRequest;
import org.hydrogen.spi.AiProvider.AiResponse;
import org.hydrogen.spi.AiProvider.ZdrStatus;
import org.junit.jupiter.api.Test;

class BedrockAiProviderTest {

    private static final Instant START = Instant.parse("2026-12-13T14:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(START, ZoneOffset.UTC);

    @Test
    void blocksStudentDataBeforeAnyNetworkCallWhenZdrGateIsNotVerified() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "s3", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport();
        DistrictAiBudgetTracker budget = new DistrictAiBudgetTracker(new DistrictBudgetPolicy(10_000, 500), FIXED_CLOCK);
        UserRateLimiter limiter = new UserRateLimiter(10, Duration.ofMinutes(1), FIXED_CLOCK);

        BedrockAiProvider provider = new BedrockAiProvider(
                gate, transport, budget, limiter, BedrockAiProvider.DEFAULT_MODEL_ID, 512);

        assertThat(provider.providerId()).isEqualTo("bedrock");
        assertThat(provider.zdrStatus()).isEqualTo(ZdrStatus.NOT_VERIFIED);
        assertThat(provider.mayReceiveStudentData()).isFalse();

        assertThatThrownBy(() -> provider.complete(new AiRequest("sys", "Student Jane Doe attendance?", true)))
                .isInstanceOf(ZdrGateBlockedException.class);

        assertThat(transport.invocationCount()).isZero();
        assertThat(budget.snapshot("default").usedTokens()).isZero();
    }

    @Test
    void completesStudentDataRequestWhenZdrVerifiedAndReconcilesBudget() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "none", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport()
                .enqueue(ConverseResponse.textOnly("95.2% attendance today.", 140, 25));
        DistrictAiBudgetTracker budget = new DistrictAiBudgetTracker(new DistrictBudgetPolicy(10_000, 500), FIXED_CLOCK);
        UserRateLimiter limiter = new UserRateLimiter(10, Duration.ofMinutes(1), FIXED_CLOCK);

        BedrockAiProvider provider = new BedrockAiProvider(
                gate, transport, budget, limiter, BedrockAiProvider.DEFAULT_MODEL_ID, 512);

        assertThat(provider.mayReceiveStudentData()).isTrue();

        AiResponse response = provider.complete(
                new AiRequest("System prompt", "Summarize attendance", true),
                new BedrockRequestContext("plymouth-canton", "user-42", BedrockAiProvider.DEFAULT_MODEL_ID, 256, 100, 5));

        assertThat(response.text()).isEqualTo("95.2% attendance today.");
        assertThat(response.inputTokens()).isEqualTo(140);
        assertThat(response.outputTokens()).isEqualTo(25);
        assertThat(transport.invocationCount()).isEqualTo(1);
        assertThat(budget.snapshot("plymouth-canton").usedTokens()).isEqualTo(165);
    }

    @Test
    void rollsBackDistrictBudgetAtomicallyWhenTransportThrows() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-west-2", "none", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport()
                .enqueueFailure(new BedrockTransportException(503, "ServiceUnavailable"));
        DistrictAiBudgetTracker budget = new DistrictAiBudgetTracker(new DistrictBudgetPolicy(500, 100), FIXED_CLOCK);
        UserRateLimiter limiter = new UserRateLimiter(10, Duration.ofMinutes(1), FIXED_CLOCK);

        BedrockAiProvider provider = new BedrockAiProvider(
                gate, transport, budget, limiter, BedrockAiProvider.DEFAULT_MODEL_ID, 256);

        assertThatThrownBy(() -> provider.complete(
                new AiRequest("sys", "hello", true),
                new BedrockRequestContext("canton", "u1", BedrockAiProvider.DEFAULT_MODEL_ID, 256, 400, 50)))
                .isInstanceOf(BedrockTransportException.class);

        // Reservation was rolled back completely
        assertThat(budget.snapshot("canton").usedTokens()).isZero();
        assertThat(budget.snapshot("canton").usedCostCents()).isZero();

        // Subsequent call succeeds because budget was not leaked
        transport.enqueue(ConverseResponse.textOnly("ok", 100, 20));
        AiResponse retry = provider.complete(
                new AiRequest("sys", "hello", true),
                new BedrockRequestContext("canton", "u1", BedrockAiProvider.DEFAULT_MODEL_ID, 256, 400, 50));
        assertThat(retry.text()).isEqualTo("ok");
        assertThat(budget.snapshot("canton").usedTokens()).isEqualTo(120);
    }

    @Test
    void rejectsWhenDistrictDailyTokenOrCostCapExceededBeforeTransportCall() {
        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-2", "none", FIXED_CLOCK);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport();
        DistrictAiBudgetTracker budget = new DistrictAiBudgetTracker(new DistrictBudgetPolicy(200, 10), FIXED_CLOCK);
        UserRateLimiter limiter = new UserRateLimiter(10, Duration.ofMinutes(1), FIXED_CLOCK);

        BedrockAiProvider provider = new BedrockAiProvider(
                gate, transport, budget, limiter, BedrockAiProvider.DEFAULT_MODEL_ID, 256);

        // Exceeds token cap (250 > 200)
        assertThatThrownBy(() -> provider.complete(
                new AiRequest("sys", "hi", true),
                new BedrockRequestContext("d1", "u1", BedrockAiProvider.DEFAULT_MODEL_ID, 256, 250, 1)))
                .isInstanceOf(BudgetExceededException.class);

        // Exceeds cost-cents cap (15 > 10)
        assertThatThrownBy(() -> provider.complete(
                new AiRequest("sys", "hi", true),
                new BedrockRequestContext("d1", "u1", BedrockAiProvider.DEFAULT_MODEL_ID, 256, 50, 15)))
                .isInstanceOf(BudgetExceededException.class);

        assertThat(transport.invocationCount()).isZero();
    }

    @Test
    void enforcesPerUserSlidingWindowRateLimit() {
        AtomicReference<Instant> now = new AtomicReference<>(START);
        Clock mutableClock = new Clock() {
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
                return now.get();
            }
        };

        BedrockZdrGate gate = BedrockZdrGate.verifiedStatic("us-east-1", "none", mutableClock);
        SimulatorBedrockTransport transport = new SimulatorBedrockTransport();
        DistrictAiBudgetTracker budget = new DistrictAiBudgetTracker(new DistrictBudgetPolicy(100_000, 10_000), mutableClock);
        UserRateLimiter limiter = new UserRateLimiter(2, Duration.ofSeconds(60), mutableClock);

        BedrockAiProvider provider = new BedrockAiProvider(
                gate, transport, budget, limiter, BedrockAiProvider.DEFAULT_MODEL_ID, 128);

        BedrockRequestContext u1 = new BedrockRequestContext("d1", "user-1", BedrockAiProvider.DEFAULT_MODEL_ID, 128, 10, 1);
        BedrockRequestContext u2 = new BedrockRequestContext("d1", "user-2", BedrockAiProvider.DEFAULT_MODEL_ID, 128, 10, 1);

        provider.complete(new AiRequest("s", "q1", true), u1);
        now.set(START.plusSeconds(10));
        provider.complete(new AiRequest("s", "q2", true), u1);

        // 3rd request within 60s for user-1 is rejected before transport
        assertThatThrownBy(() -> provider.complete(new AiRequest("s", "q3", true), u1))
                .isInstanceOf(RateLimitExceededException.class);

        // user-2 has an independent window
        provider.complete(new AiRequest("s", "q1", true), u2);
        assertThat(transport.invocationCount()).isEqualTo(3);

        // After window slides past first request, user-1 can call again
        now.set(START.plusSeconds(61));
        provider.complete(new AiRequest("s", "q4", true), u1);
        assertThat(transport.invocationCount()).isEqualTo(4);
    }

    @Test
    void concurrentBudgetReservationsNeverExceedCap() throws Exception {
        DistrictAiBudgetTracker tracker = new DistrictAiBudgetTracker(new DistrictBudgetPolicy(500, 100), FIXED_CLOCK);
        int threads = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        tracker.reserve("district-concurrent", 100, 10);
                        succeeded.incrementAndGet();
                    } catch (BudgetExceededException ex) {
                        rejected.incrementAndGet();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            ready.await();
            go.countDown();
        }

        assertThat(succeeded.get()).isEqualTo(5);
        assertThat(rejected.get()).isEqualTo(5);
        assertThat(tracker.snapshot("district-concurrent").usedTokens()).isEqualTo(500);
        assertThat(tracker.snapshot("district-concurrent").tokenPercentUsed()).isEqualTo(100);
    }
}
