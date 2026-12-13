package org.hydrogen.loadtest;

import java.util.Map;

/**
 * A tolerant decoder that undoes the encodings a response might use to spell a district name:
 * percent-escapes ({@code %2D}), HTML character references (decimal {@code &#45;}, hex
 * {@code &#x2D;} and a table of named ones) and JSON {@code \}{@code uXXXX} escapes. Malformed escapes
 * (a stray {@code %} or {@code &}) are left as they are; it never throws. {@code +} is left alone.
 * Decoding repeats, at most {@value #MAX_PASSES} times, until the text stops changing, so double
 * encoding such as {@code %252D} is also undone. {@link #views} returns every intermediate pass, so a
 * name visible only half-way through decoding is still found.
 */
final class TextDecoding {

    static final int MAX_PASSES = 8;
    /** The longest reference looked for after an {@code &}, so a body of ampersands scans in linear time. */
    private static final int MAX_REFERENCE = 13;

    /**
     * Named references that can spell hostname or slug characters. The Unicode hyphens and minus are
     * folded to {@code -}, so a name written with a typographic hyphen still matches.
     */
    private static final Map<String, String> NAMED = Map.ofEntries(
            Map.entry("amp", "&"), Map.entry("lt", "<"), Map.entry("gt", ">"), Map.entry("quot", "\""),
            Map.entry("apos", "'"), Map.entry("nbsp", " "), Map.entry("period", "."), Map.entry("sol", "/"),
            Map.entry("colon", ":"), Map.entry("lowbar", "_"), Map.entry("hyphen", "-"), Map.entry("dash", "-"),
            Map.entry("minus", "-"), Map.entry("ndash", "-"), Map.entry("commat", "@"), Map.entry("num", "#"),
            Map.entry("percnt", "%"), Map.entry("quest", "?"), Map.entry("equals", "="), Map.entry("comma", ","),
            Map.entry("semi", ";"), Map.entry("excl", "!"), Map.entry("bsol", "\\"), Map.entry("plus", "+"));

    private TextDecoding() {}

    /** The fully decoded text (the last of {@link #views}). */
    static String decode(String text) {
        Views v = views(text);
        return v.texts().get(v.texts().size() - 1);
    }

    /**
     * The text as sent followed by each decoding pass that changed it.
     *
     * @param stable false when the text was still changing after {@value #MAX_PASSES} passes
     */
    record Views(java.util.List<String> texts, boolean stable) {}

    static Views views(String text) {
        java.util.List<String> texts = new java.util.ArrayList<>();
        String current = text == null ? "" : text;
        texts.add(current);
        for (int pass = 0; pass < MAX_PASSES; pass++) {
            String next = decodeOnce(current);
            if (next.equals(current)) {
                return new Views(texts, true);
            }
            texts.add(next);
            current = next;
        }
        return new Views(texts, decodeOnce(current).equals(current));
    }

    private static String decodeOnce(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < n && isHex(s.charAt(i + 1)) && isHex(s.charAt(i + 2))) {
                int value = Integer.parseInt(s.substring(i + 1, i + 3), 16);
                if (value < 0x80) {
                    out.append((char) value);
                    i += 3;
                    continue;
                }
            } else if (c == '\\' && i + 5 < n && (s.charAt(i + 1) == 'u' || s.charAt(i + 1) == 'U')
                    && isHex(s.charAt(i + 2)) && isHex(s.charAt(i + 3)) && isHex(s.charAt(i + 4))
                    && isHex(s.charAt(i + 5))) {
                out.append(fold((char) Integer.parseInt(s.substring(i + 2, i + 6), 16)));
                i += 6;
                continue;
            } else if (c == '&') {
                int semi = -1;
                int limit = Math.min(n, i + MAX_REFERENCE);
                for (int k = i + 1; k < limit; k++) {
                    if (s.charAt(k) == ';') {
                        semi = k;
                        break;
                    }
                }
                if (semi > i + 1) {
                    String ref = s.substring(i + 1, semi);
                    String replacement = reference(ref);
                    if (replacement != null) {
                        out.append(replacement);
                        i = semi + 1;
                        continue;
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static String reference(String ref) {
        if (ref.startsWith("#x") || ref.startsWith("#X")) {
            return codePoint(ref.substring(2), 16);
        }
        if (ref.startsWith("#")) {
            return codePoint(ref.substring(1), 10);
        }
        return NAMED.get(ref.toLowerCase(java.util.Locale.ROOT));
    }

    private static String codePoint(String digits, int radix) {
        if (digits.isEmpty() || digits.length() > 7) {
            return null;
        }
        try {
            int cp = Integer.parseInt(digits, radix);
            if (!Character.isValidCodePoint(cp)) {
                return null;
            }
            return cp <= 0xFFFF ? String.valueOf(fold((char) cp)) : new String(Character.toChars(cp));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Folds the Unicode hyphens and minus sign to an ASCII hyphen. */
    private static char fold(char c) {
        return switch (c) {
            case '‐', '‑', '‒', '–', '−', '﹣', '－' -> '-';
            default -> c;
        };
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }
}
