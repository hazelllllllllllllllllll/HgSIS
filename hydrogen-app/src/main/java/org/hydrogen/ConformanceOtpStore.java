package org.hydrogen;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.hydrogen.domain.auth.EmailOtpService;
import org.hydrogen.domain.auth.OtpDelivery;

/**
 * Conformance-only {@link OtpDelivery} capture: stores the latest six-digit sign-in code per district and
 * email in memory so automated conformance tests can complete the real email-OTP + CSRF sign-in flow.
 */
final class ConformanceOtpStore implements OtpDelivery {

    private final ConcurrentHashMap<String, String> codes = new ConcurrentHashMap<>();

    @Override
    public void send(String districtSlug, String email, String code) {
        codes.put(key(districtSlug, email), code);
    }

    Optional<String> latest(String districtSlug, String email) {
        return Optional.ofNullable(codes.get(key(districtSlug, email)));
    }

    private static String key(String districtSlug, String email) {
        return districtSlug + "|" + EmailOtpService.normalize(email);
    }
}
