package org.hydrogen.domain.outreach;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Normalizes phone numbers to E.164 and email addresses to lowercase trimmed form without depending on
 * any external provider module.
 */
public final class OutreachDestinationNormalizer {

    private static final Pattern PHONE_PUNCTUATION = Pattern.compile("[\\s\\-().]+");
    private static final Pattern US_TEN_DIGIT = Pattern.compile("^[2-9]\\d{9}$");
    private static final Pattern US_ELEVEN_DIGIT = Pattern.compile("^1[2-9]\\d{9}$");
    private static final Pattern US_E164 = Pattern.compile("^\\+1[2-9]\\d{9}$");
    private static final Pattern INTL_E164 = Pattern.compile("^\\+[2-9]\\d{7,14}$");
    private static final Pattern BASIC_EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private OutreachDestinationNormalizer() {}

    public static Optional<String> normalize(OutreachChannel channel, String rawDestination) {
        Objects.requireNonNull(channel, "channel");
        return channel == OutreachChannel.EMAIL ? normalizeEmail(rawDestination) : normalizePhone(rawDestination);
    }

    public static Optional<String> normalizePhone(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        String compact = PHONE_PUNCTUATION.matcher(trimmed).replaceAll("");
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

    public static Optional<String> normalizeEmail(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || trimmed.length() > 320) {
            return Optional.empty();
        }
        return BASIC_EMAIL.matcher(trimmed).matches() ? Optional.of(trimmed) : Optional.empty();
    }
}
