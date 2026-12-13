package org.hydrogen.ai.bedrock;

import java.util.Objects;
import org.hydrogen.ai.bedrock.budget.DistrictAiBudgetTracker;
import org.hydrogen.ai.bedrock.budget.TokenCostEstimator;
import org.hydrogen.ai.bedrock.budget.UserRateLimiter;
import org.hydrogen.ai.bedrock.transport.BedrockTransport;
import org.hydrogen.ai.bedrock.transport.BedrockTransportException;
import org.hydrogen.ai.bedrock.transport.ConverseRequest;
import org.hydrogen.ai.bedrock.transport.ConverseResponse;
import org.hydrogen.ai.bedrock.zdr.BedrockZdrGate;
import org.hydrogen.spi.AiProvider;

/**
 * Separable AWS Bedrock {@link AiProvider} registered via {@code META-INF/services/org.hydrogen.spi.AiProvider}.
 *
 * <p>Enforces the hard Zero-Data-Retention ({@code mode = none}) gate BEFORE any network call for requests
 * containing student data, followed by per-user sliding-window rate limiting and atomic per-district daily
 * token/cost budget reservation with automatic rollback on transport errors.
 */
public final class BedrockAiProvider implements AiProvider {

    public static final String PROVIDER_ID = "bedrock";
    public static final String DEFAULT_MODEL_ID = "us.anthropic.claude-sonnet-4-5";
    public static final String DEFAULT_HAIKU_MODEL_ID = "us.anthropic.claude-haiku-4-5-20251001-v1:0";
    public static final int DEFAULT_MAX_TOKENS = 1024;

    private final BedrockZdrGate zdrGate;
    private final BedrockTransport transport;
    private final DistrictAiBudgetTracker budgetTracker;
    private final UserRateLimiter rateLimiter;
    private final String defaultModelId;
    private final int defaultMaxTokens;

    /**
     * Public no-arg constructor required by {@link java.util.ServiceLoader}.
     * Fails closed by default ({@link BedrockZdrGate#unconfigured()}) until explicitly configured.
     */
    public BedrockAiProvider() {
        this(
                BedrockZdrGate.unconfigured(),
                req -> {
                    throw new BedrockTransportException(
                            "BedrockTransport is not configured; provide AWS credentials or a transport adapter.");
                },
                new DistrictAiBudgetTracker(),
                new UserRateLimiter(),
                DEFAULT_MODEL_ID,
                DEFAULT_MAX_TOKENS);
    }

    public BedrockAiProvider(
            BedrockZdrGate zdrGate,
            BedrockTransport transport,
            DistrictAiBudgetTracker budgetTracker,
            UserRateLimiter rateLimiter,
            String defaultModelId,
            int defaultMaxTokens) {
        this.zdrGate = Objects.requireNonNull(zdrGate, "zdrGate");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.transport.region().ifPresent(transportRegion -> {
            if (!transportRegion.equalsIgnoreCase(this.zdrGate.region())) {
                throw new IllegalArgumentException(
                        "BedrockTransport region '" + transportRegion
                                + "' does not match BedrockZdrGate region '" + this.zdrGate.region() + "'");
            }
        });
        this.budgetTracker = Objects.requireNonNull(budgetTracker, "budgetTracker");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
        this.defaultModelId = Objects.requireNonNull(defaultModelId, "defaultModelId").trim();
        this.defaultMaxTokens = defaultMaxTokens > 0 ? defaultMaxTokens : DEFAULT_MAX_TOKENS;
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    @Override
    public ZdrStatus zdrStatus() {
        return zdrGate.status();
    }

    public BedrockZdrGate zdrGate() {
        return zdrGate;
    }

    public DistrictAiBudgetTracker budgetTracker() {
        return budgetTracker;
    }

    /**
     * Single-tenant {@link AiProvider} SPI entry point (uses {@code "default"} district and {@code "system"} user
     * buckets). Multi-tenant callers must use {@link #complete(AiRequest, BedrockRequestContext)} or
     * {@link #converse(ConverseRequest, boolean, BedrockRequestContext)} to enforce per-district budgets and
     * per-user rate limits.
     */
    @Override
    public AiResponse complete(AiRequest request) {
        Objects.requireNonNull(request, "request");
        long estTokens = TokenCostEstimator.estimateTokens(
                request.systemPrompt(), request.userPrompt(), defaultMaxTokens);
        long estCost = TokenCostEstimator.computeCostCents(defaultModelId, (int) estTokens, defaultMaxTokens);
        BedrockRequestContext ctx = new BedrockRequestContext(
                "default", "system", defaultModelId, defaultMaxTokens, estTokens, estCost);
        return complete(request, ctx);
    }

    public AiResponse complete(AiRequest request, BedrockRequestContext context) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(context, "context");
        ConverseRequest converseRequest = ConverseRequest.singleTurn(
                context.modelId(), request.systemPrompt(), request.userPrompt(), context.maxTokens());
        ConverseResponse response = converse(converseRequest, request.containsStudentData(), context);
        return new AiResponse(response.text(), response.inputTokens(), response.outputTokens());
    }

    /**
     * Guarded Bedrock Converse invocation enforcing ZDR gate -> user rate limit -> atomic district budget
     * reservation (rolled back on transport failure, reconciled to actual usage on success).
     */
    public ConverseResponse converse(
            ConverseRequest request, boolean containsStudentData, BedrockRequestContext context) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(context, "context");

        // 1. Hard ZDR gate BEFORE any rate/budget mutation or network call.
        zdrGate.enforce(containsStudentData);
        zdrGate.enforceModelAllowed(request.modelId());

        // 2. Per-user sliding-window rate limit.
        rateLimiter.acquire(context.userId());

        // 3. Atomic per-district daily token & cost reservation.
        DistrictAiBudgetTracker.Reservation reservation = budgetTracker.reserve(
                context.districtId(), context.estimatedTokens(), context.estimatedCostCents());
        try {
            ConverseResponse response = transport.converse(request);
            long actualTokens = (long) Math.max(0, response.inputTokens())
                    + (long) Math.max(0, response.outputTokens());
            long actualCostCents = TokenCostEstimator.computeCostCents(
                    request.modelId(), response.inputTokens(), response.outputTokens());
            reservation.commitActual(actualTokens, actualCostCents);
            return response;
        } catch (RuntimeException | Error ex) {
            reservation.rollback();
            throw ex;
        }
    }
}
