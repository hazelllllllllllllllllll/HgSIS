package org.hydrogen.voice.twilio;

import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory {@link SmsOptOutStore} for dev, conformance, and unit tests.
 */
public final class InMemorySmsOptOutStore implements SmsOptOutStore {

    private record OptOutKey(String districtSlug, String e164Phone) {}

    private final Map<OptOutKey, Instant> optOuts = new ConcurrentHashMap<>();

    @Override
    public void optOut(String districtSlug, String e164Phone, Instant optedOutAt) {
        optOuts.put(key(districtSlug, e164Phone), Objects.requireNonNull(optedOutAt, "optedOutAt is required"));
    }

    @Override
    public void optIn(String districtSlug, String e164Phone) {
        optOuts.remove(key(districtSlug, e164Phone));
    }

    @Override
    public boolean isOptedOut(String districtSlug, String e164Phone) {
        return optOuts.containsKey(key(districtSlug, e164Phone));
    }

    private static OptOutKey key(String districtSlug, String e164Phone) {
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new IllegalArgumentException("districtSlug is required");
        }
        if (e164Phone == null || e164Phone.isBlank()) {
            throw new IllegalArgumentException("e164Phone is required");
        }
        return new OptOutKey(districtSlug.trim().toLowerCase(Locale.ROOT), e164Phone.trim());
    }
}
