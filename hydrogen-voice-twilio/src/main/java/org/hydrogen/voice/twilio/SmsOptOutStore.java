package org.hydrogen.voice.twilio;

import java.time.Instant;

/**
 * Per-district SMS opt-out registry keyed by {@code (districtSlug, e164Phone)}.
 */
public interface SmsOptOutStore {

    void optOut(String districtSlug, String e164Phone, Instant optedOutAt);

    void optIn(String districtSlug, String e164Phone);

    boolean isOptedOut(String districtSlug, String e164Phone);
}
