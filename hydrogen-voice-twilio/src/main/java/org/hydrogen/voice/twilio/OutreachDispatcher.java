package org.hydrogen.voice.twilio;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Coordinates destination normalization, CTIA {@code STOP} opt-out enforcement, quiet hours,
 * and transport dispatch.
 *
 * <p><strong>Compliance invariant:</strong> An active {@code STOP} opt-out for
 * {@code (districtSlug, e164Phone)} suppresses <em>all</em> SMS messages — including
 * {@link Priority#EMERGENCY} SMS — while allowing {@link Priority#EMERGENCY} Voice and Email
 * deliveries to proceed.
 */
public final class OutreachDispatcher {

    private static final Pattern BASIC_EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private final Function<String, QuietHoursGuard> quietHoursResolver;
    private final SmsOptOutStore smsOptOutStore;
    private final OutreachTransport transport;
    private final Clock clock;

    public OutreachDispatcher(
            QuietHoursGuard quietHoursGuard,
            SmsOptOutStore smsOptOutStore,
            OutreachTransport transport,
            Clock clock) {
        this(
                districtSlug -> Objects.requireNonNull(quietHoursGuard, "quietHoursGuard is required"),
                smsOptOutStore,
                transport,
                clock);
        Objects.requireNonNull(quietHoursGuard, "quietHoursGuard is required");
    }

    public OutreachDispatcher(
            Function<String, QuietHoursGuard> quietHoursResolver,
            SmsOptOutStore smsOptOutStore,
            OutreachTransport transport,
            Clock clock) {
        this.quietHoursResolver = Objects.requireNonNull(quietHoursResolver, "quietHoursResolver is required");
        this.smsOptOutStore = Objects.requireNonNull(smsOptOutStore, "smsOptOutStore is required");
        this.transport = Objects.requireNonNull(transport, "transport is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    public DispatchResult dispatch(OutreachMessage message) {
        Objects.requireNonNull(message, "message is required");

        Optional<String> normalizedDest = normalizeDestination(message.channel(), message.destination());
        if (normalizedDest.isEmpty()) {
            return DispatchResult.invalidDestination("Invalid destination for channel " + message.channel());
        }
        String destination = normalizedDest.get();

        // CRITICAL COMPLIANCE INVARIANT: STOP suppresses ALL SMS, including Priority.EMERGENCY.
        if (message.channel() == OutreachChannel.SMS
                && smsOptOutStore.isOptedOut(message.districtSlug(), destination)) {
            return DispatchResult.suppressedStopOptOut(destination);
        }

        QuietHoursGuard guard = Objects.requireNonNull(
                quietHoursResolver.apply(message.districtSlug()),
                "quietHoursResolver returned null for district " + message.districtSlug());
        if (guard.isBlocked(clock.instant(), message.priority())) {
            return DispatchResult.deferredQuietHours(destination);
        }

        TransportResult transportResult = transport.send(message.withDestination(destination));
        if (!transportResult.ok()) {
            return DispatchResult.transportFailed(destination, transportResult.errorMessage());
        }
        return DispatchResult.sent(destination, transportResult.providerSid());
    }

    private static Optional<String> normalizeDestination(OutreachChannel channel, String rawDestination) {
        if (channel == OutreachChannel.EMAIL) {
            if (rawDestination == null) {
                return Optional.empty();
            }
            String trimmed = rawDestination.trim();
            return BASIC_EMAIL.matcher(trimmed).matches() ? Optional.of(trimmed) : Optional.empty();
        }
        return PhoneNormalizer.normalize(rawDestination);
    }
}
