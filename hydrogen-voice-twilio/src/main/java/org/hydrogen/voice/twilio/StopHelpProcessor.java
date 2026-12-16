package org.hydrogen.voice.twilio;

import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Processes inbound SMS CTIA and FCC 24-24 (47 CFR 64.1200(a)(10)) revocation keywords
 * ({@code STOP}, {@code REVOKE}, {@code OPT OUT}, natural-language opt-out phrases, {@code START},
 * {@code HELP}) per district and returns compliant TwiML responses.
 */
public final class StopHelpProcessor {

    public static final Set<String> STOP_KEYWORDS = Set.of(
            "STOP", "STOPALL", "UNSUBSCRIBE", "CANCEL", "END", "QUIT",
            "REVOKE", "OPTOUT", "OPT OUT", "OPT-OUT");
    public static final List<String> NATURAL_STOP_PHRASES = List.of(
            "opt out", "stop texting", "please stop", "do not text", "dont text", "unsubscribe me", "remove me");
    public static final Set<String> START_KEYWORDS = Set.of("START", "YES", "UNSTOP");
    public static final Set<String> HELP_KEYWORDS = Set.of("HELP", "INFO");

    public enum Action {
        OPT_OUT,
        OPT_IN,
        HELP,
        NONE,
        INVALID_PHONE
    }

    public record ProcessResult(Action action, String normalizedPhone, String twiml) {}

    private final SmsOptOutStore optOutStore;
    private final Clock clock;

    public StopHelpProcessor(SmsOptOutStore optOutStore, Clock clock) {
        this.optOutStore = Objects.requireNonNull(optOutStore, "optOutStore is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    public ProcessResult process(
            String districtSlug, String rawFromPhone, String rawBody, String supportContact) {
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new IllegalArgumentException("districtSlug is required");
        }

        Optional<String> normalized = PhoneNormalizer.normalize(rawFromPhone);
        if (normalized.isEmpty()) {
            return new ProcessResult(Action.INVALID_PHONE, null, emptyTwiml());
        }

        String e164Phone = normalized.get();
        String trimmedUpper = rawBody == null ? "" : rawBody.trim().toUpperCase(Locale.ROOT);

        if (isStopRevocation(rawBody)) {
            optOutStore.optOut(districtSlug, e164Phone, clock.instant());
            return new ProcessResult(
                    Action.OPT_OUT,
                    e164Phone,
                    messageTwiml(
                            "You have been unsubscribed from all SMS alerts. "
                                    + "No further text messages will be sent. Reply START to re-subscribe."));
        }

        if (START_KEYWORDS.contains(trimmedUpper)) {
            optOutStore.optIn(districtSlug, e164Phone);
            return new ProcessResult(
                    Action.OPT_IN,
                    e164Phone,
                    messageTwiml("Text alerts have been resumed. Reply STOP at any time to opt out."));
        }

        if (HELP_KEYWORDS.contains(trimmedUpper)) {
            String contact = (supportContact == null || supportContact.isBlank())
                    ? "your school district desk"
                    : supportContact.trim();
            return new ProcessResult(
                    Action.HELP,
                    e164Phone,
                    messageTwiml(
                            "For assistance, contact " + contact
                                    + ". Reply STOP to opt out of SMS alerts or START to resume."));
        }

        return new ProcessResult(Action.NONE, e164Phone, emptyTwiml());
    }

    public static boolean isStopRevocation(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return false;
        }
        String normalized = rawBody
                .replace("'", "")
                .replace("\u2019", "")
                .trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (normalized.isEmpty()) {
            return false;
        }
        int space = normalized.indexOf(' ');
        String firstWord = (space > 0 ? normalized.substring(0, space) : normalized).toUpperCase(Locale.ROOT);
        if (STOP_KEYWORDS.contains(firstWord)) {
            return true;
        }
        if ("opt out".equals(normalized) || normalized.startsWith("opt out ")) {
            return true;
        }
        for (String phrase : NATURAL_STOP_PHRASES) {
            if (normalized.contains(phrase)) {
                return true;
            }
        }
        return false;
    }

    private static String emptyTwiml() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Response/>";
    }

    private static String messageTwiml(String text) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Response><Message>"
                + escapeXml(text)
                + "</Message></Response>";
    }

    private static String escapeXml(String input) {
        StringBuilder out = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                default -> {
                    if (c >= 0x20 || c == '\t' || c == '\n' || c == '\r') {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
