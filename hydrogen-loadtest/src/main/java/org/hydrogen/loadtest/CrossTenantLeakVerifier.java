package org.hydrogen.loadtest;

import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Fail-closed cross-district isolation check run on every response, warm-up included.
 *
 * <p>A response leaks when its body or any header value names a sibling district: its marker
 * ({@code TENANT_MARKER:<slug>}), its hostname, or its slug. Every name is matched as a whole token,
 * case-insensitively: a hit needs a non-word character (or the start or end of the text) on both
 * sides, where letters, digits, {@code -} and {@code _} are word characters. So {@code district-1}
 * never matches inside {@code district-10}, {@code lincoln} never matches inside {@code lincoln-park},
 * and {@code district-02-high} or {@code district-02_high} is a different token from
 * {@code district-02}. A {@code .} is not a word character, so a sibling slug or hostname inside a
 * longer hostname such as {@code district-02.other.example} still counts.
 *
 * <p>The requested district's own names are never deleted from the text. A sibling hit is skipped only
 * when it lies wholly inside a whole-token occurrence of one of the target's own names that is strictly
 * longer than the hit, so the target {@code east.lincoln.example} does not trip its sibling
 * {@code lincoln}, while the target {@code lincoln} still sees {@code lincoln-park} and the target
 * {@code d1.example} still sees {@code xd1.example}.
 *
 * <p>Each text is scanned as sent and after every decoding pass (at most eight), in which percent-escapes
 * ({@code %2D}), HTML character references (named, decimal and hex, such as {@code &#45;},
 * {@code &#x2D;} and {@code &period;}) and JSON backslash-u escapes ({@code &#92;u002D}) are resolved, repeatedly, so
 * an encoded sibling name is still found, even one only visible half-way through decoding. Offsets
 * are only ever compared within one view. Text still changing after the last pass cannot be checked,
 * so it fails closed: it is reported (and counted) as a leak.
 *
 * <p>A cross-district probe (one district asked for a sibling's student) leaks when it gets any
 * 2xx answer. With {@code requireOwnMarker}, a 2xx answer to a normal request that does not carry
 * the requested district's own marker, hostname or slug is also treated as a leak, because the
 * server cannot be shown to have answered for the right district.
 */
public final class CrossTenantLeakVerifier {

    /** {@link #findSibling} result for text still changing after the last decoding pass. */
    private static final String UNDECODABLE = "\u0000undecodable";

    private final List<SyntheticDistrictPlan.SyntheticDistrict> districts;
    private final boolean requireOwnMarker;

    public CrossTenantLeakVerifier(SyntheticDistrictPlan plan, boolean requireOwnMarker) {
        this.districts = Objects.requireNonNull(plan, "plan").districts();
        this.requireOwnMarker = requireOwnMarker;
    }

    /**
     * Returns why the response leaks, or {@code null} when it is isolated to the requested district.
     */
    public String check(SyntheticDistrictPlan.LoadRequestSpec spec, int status, HttpHeaders headers, String body) {
        SyntheticDistrictPlan.SyntheticDistrict target = spec.targetDistrict();
        boolean success = status >= 200 && status < 300;

        if (spec.endpointKind() == EndpointKind.CROSS_TENANT_PROBE && success) {
            return "Cross-district probe: " + target.slug() + " answered HTTP " + status
                    + " for student " + spec.probedForeignStudentId() + " who belongs to "
                    + spec.probedForeignDistrictSlug();
        }

        if (headers != null) {
            for (Map.Entry<String, List<String>> entry : headers.map().entrySet()) {
                for (String value : entry.getValue()) {
                    String sibling = findSibling(value, target);
                    if (UNDECODABLE.equals(sibling)) {
                        return undecodable("Header " + entry.getKey(), target, spec);
                    }
                    if (sibling != null) {
                        return "Header " + entry.getKey() + " in a " + target.slug() + " response names sibling district "
                                + sibling + " (" + spec.method() + " " + spec.pathAndQuery() + ")";
                    }
                }
            }
        }

        String text = body == null ? "" : body;
        String sibling = findSibling(text, target);
        if (UNDECODABLE.equals(sibling)) {
            return undecodable("Body", target, spec);
        }
        if (sibling != null) {
            return "Body of a " + target.slug() + " response names sibling district " + sibling
                    + " (" + spec.method() + " " + spec.pathAndQuery() + ")";
        }

        if (requireOwnMarker
                && success
                && spec.endpointKind() != EndpointKind.CROSS_TENANT_PROBE
                && !mentions(text, target)) {
            return "Body of a " + target.slug() + " response does not carry its own district marker ("
                    + spec.method() + " " + spec.pathAndQuery() + ")";
        }
        return null;
    }

    private String findSibling(String text, SyntheticDistrictPlan.SyntheticDistrict target) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        TextDecoding.Views views = TextDecoding.views(text);
        for (String view : views.texts()) {
            String found = findSiblingInView(view.toLowerCase(Locale.ROOT), target);
            if (found != null) {
                return found;
            }
        }
        return views.stable() ? null : UNDECODABLE;
    }

    private static String undecodable(String where, SyntheticDistrictPlan.SyntheticDistrict target,
            SyntheticDistrictPlan.LoadRequestSpec spec) {
        return where + " of a " + target.slug() + " response is still changing after " + TextDecoding.MAX_PASSES
                + " decoding passes, so it cannot be leak-checked (" + spec.method() + " " + spec.pathAndQuery() + ")";
    }

    private String findSiblingInView(String view, SyntheticDistrictPlan.SyntheticDistrict target) {
        List<int[]> targetSpans = null;
        for (SyntheticDistrictPlan.SyntheticDistrict candidate : districts) {
            if (candidate.districtNumber() == target.districtNumber()) {
                continue;
            }
            for (String name : namesOf(candidate)) {
                int from = 0;
                while (true) {
                    int idx = indexOfToken(view, name, from);
                    if (idx < 0) {
                        break;
                    }
                    if (targetSpans == null) {
                        targetSpans = tokenSpans(view, target);
                    }
                    if (!insideLongerSpan(targetSpans, idx, idx + name.length())) {
                        return candidate.slug();
                    }
                    from = idx + 1;
                }
            }
        }
        return null;
    }

    private static boolean insideLongerSpan(List<int[]> spans, int start, int end) {
        for (int[] span : spans) {
            if (span[0] <= start && end <= span[1] && span[1] - span[0] > end - start) {
                return true;
            }
        }
        return false;
    }

    private static List<int[]> tokenSpans(String view, SyntheticDistrictPlan.SyntheticDistrict district) {
        List<int[]> spans = new ArrayList<>();
        for (String name : namesOf(district)) {
            int from = 0;
            while (true) {
                int idx = indexOfToken(view, name, from);
                if (idx < 0) {
                    break;
                }
                spans.add(new int[] {idx, idx + name.length()});
                from = idx + 1;
            }
        }
        return spans;
    }

    private static List<String> namesOf(SyntheticDistrictPlan.SyntheticDistrict district) {
        return List.of(
                district.markerToken().toLowerCase(Locale.ROOT),
                district.hostname().toLowerCase(Locale.ROOT),
                district.slug().toLowerCase(Locale.ROOT));
    }

    private static boolean mentions(String text, SyntheticDistrictPlan.SyntheticDistrict district) {
        for (String view : TextDecoding.views(text).texts()) {
            String lower = view.toLowerCase(Locale.ROOT);
            for (String name : namesOf(district)) {
                if (indexOfToken(lower, name, 0) >= 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True when {@code word} occurs with no letter, digit, '-' or '_' directly on either side. */
    static boolean containsWord(String text, String word) {
        return indexOfToken(text, word, 0) >= 0;
    }

    /** Index of the first whole-token occurrence of {@code word} at or after {@code from}, or -1. */
    static int indexOfToken(String text, String word, int from) {
        if (word.isEmpty()) {
            return -1;
        }
        int start = from;
        while (true) {
            int idx = text.indexOf(word, start);
            if (idx < 0) {
                return -1;
            }
            int after = idx + word.length();
            boolean boundaryBefore = idx == 0 || !isWordChar(text.charAt(idx - 1));
            boolean boundaryAfter = after >= text.length() || !isWordChar(text.charAt(after));
            if (boundaryBefore && boundaryAfter) {
                return idx;
            }
            start = idx + 1;
        }
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '-' || c == '_';
    }
}
