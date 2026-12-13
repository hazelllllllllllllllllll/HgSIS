package org.hydrogen.documents;

/**
 * Strict XML 1.0 character filter and XHTML entity escaper.
 *
 * <p>OpenHTMLtoPDF requires well-formed XML 1.0 / XHTML input. Control characters prohibited by XML 1.0
 * ({@code 0x00-0x08}, {@code 0x0B}, {@code 0x0C}, {@code 0x0E-0x1F}, unpaired surrogates, {@code 0xFFFE}, {@code 0xFFFF})
 * are stripped before escaping {@code &}, {@code <}, {@code >}, {@code "}, and {@code '}.
 */
public final class XmlEscaper {

    private XmlEscaper() {}

    /** Strips XML 1.0 illegal control characters and escapes all 5 XML special characters. Null yields {@code ""}. */
    public static String escape(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(input.length() + 16);
        int i = 0;
        while (i < input.length()) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (!isValidXml10CodePoint(cp)) {
                continue;
            }
            switch (cp) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    /** Strips XML 1.0 illegal characters without entity-escaping (for already-structured safe internal text if needed). */
    public static String stripIllegalXml10Chars(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(input.length());
        int i = 0;
        while (i < input.length()) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (isValidXml10CodePoint(cp)) {
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    private static boolean isValidXml10CodePoint(int cp) {
        return cp == 0x09
                || cp == 0x0A
                || cp == 0x0D
                || (cp >= 0x20 && cp <= 0xD7FF)
                || (cp >= 0xE000 && cp <= 0xFFFD)
                || (cp >= 0x10000 && cp <= 0x10FFFF);
    }
}
