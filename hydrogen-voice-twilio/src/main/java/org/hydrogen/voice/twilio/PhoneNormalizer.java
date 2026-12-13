package org.hydrogen.voice.twilio;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Normalizes North American (US/Canada) and international E.164 phone numbers.
 */
public final class PhoneNormalizer {

    private static final Pattern ALLOWED_PUNCTUATION = Pattern.compile("[\\s\\-().]+");
    private static final Pattern US_TEN_DIGIT = Pattern.compile("^[2-9]\\d{9}$");
    private static final Pattern US_ELEVEN_DIGIT = Pattern.compile("^1[2-9]\\d{9}$");
    private static final Pattern US_E164 = Pattern.compile("^\\+1[2-9]\\d{9}$");
    private static final Pattern INTL_E164 = Pattern.compile("^\\+[2-9]\\d{7,14}$");

    private PhoneNormalizer() {}

    public static Optional<String> normalize(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }

        String compact = ALLOWED_PUNCTUATION.matcher(trimmed).replaceAll("");
        if (US_E164.matcher(compact).matches() || INTL_E164.matcher(compact).matches()) {
            return Optional.of(compact);
        }
        if (US_TEN_DIGIT.matcher(compact).matches()) {
            return Optional.of("+1" + compact);
        }
        if (US_ELEVEN_DIGIT.matcher(compact).matches()) {
            return Optional.of("+" + compact);
        }
        return Optional.empty();
    }
}
