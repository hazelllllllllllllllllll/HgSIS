package org.hydrogen.ai.bedrock.transport;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Deterministic in-memory {@link BedrockTransport} for offline conformance and unit testing.
 * Records every request sent so tests can assert zero network invocations when blocked.
 */
public final class SimulatorBedrockTransport implements BedrockTransport {

    private final Deque<Function<ConverseRequest, ConverseResponse>> handlers = new ArrayDeque<>();
    private final List<ConverseRequest> recorded = Collections.synchronizedList(new ArrayList<>());
    private Function<ConverseRequest, ConverseResponse> defaultHandler =
            req -> ConverseResponse.textOnly("Simulated Bedrock response.", 50, 20);

    public SimulatorBedrockTransport enqueue(ConverseResponse response) {
        Objects.requireNonNull(response, "response");
        handlers.addLast(req -> response);
        return this;
    }

    public SimulatorBedrockTransport enqueueFailure(RuntimeException failure) {
        Objects.requireNonNull(failure, "failure");
        handlers.addLast(req -> {
            throw failure;
        });
        return this;
    }

    public SimulatorBedrockTransport withDefaultHandler(Function<ConverseRequest, ConverseResponse> handler) {
        this.defaultHandler = Objects.requireNonNull(handler, "handler");
        return this;
    }

    @Override
    public ConverseResponse converse(ConverseRequest request) {
        recorded.add(request);
        Function<ConverseRequest, ConverseResponse> next;
        synchronized (handlers) {
            next = handlers.pollFirst();
        }
        return (next != null ? next : defaultHandler).apply(request);
    }

    public List<ConverseRequest> recordedRequests() {
        return List.copyOf(recorded);
    }

    public int invocationCount() {
        return recorded.size();
    }
}
