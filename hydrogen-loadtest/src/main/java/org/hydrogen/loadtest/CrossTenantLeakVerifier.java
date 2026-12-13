package org.hydrogen.loadtest;

import java.net.http.HttpHeaders;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Fail-closed cross-district isolation check run on every response, warm-up included.
 *
 * <p>A response leaks when its body or any header value names a sibling district: its marker
 * ({@code TENANT_MARKER:<slug>}), its hostname, or its slug as a whole word (so
 * {@code district-1} never matches inside {@code district-10}, nor {@code lincoln} inside
 * {@code lincoln-park}). The requested district's own hostname and marker are blanked out first
 * so a hostname such as {@code east.lincoln.example} cannot trip the sibling {@code lincoln}.
 *
 * <p>A cross-district probe (one district asked for a sibling's student) leaks when it gets any
 * 2xx answer. With {@code requireOwnMarker}, a 2xx answer to a normal request that does not carry
 * the requested district's own marker, hostname or slug is also treated as a leak, because the
 * server cannot be shown to have answered for the right district.
 */
public final class CrossTenantLeakVerifier {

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
                    if (sibling != null) {
                        return "Header " + entry.getKey() + " in a " + target.slug() + " response names sibling district "
                                + sibling + " (" + spec.method() + " " + spec.pathAndQuery() + ")";
                    }
                }
            }
        }

        String text = body == null ? "" : body;
        String sibling = findSibling(text, target);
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
        String scrubbed = text.replace(target.markerToken(), " ").replace(target.hostname(), " ");
        for (SyntheticDistrictPlan.SyntheticDistrict candidate : districts) {
            if (candidate.districtNumber() != target.districtNumber() && mentions(scrubbed, candidate)) {
                return candidate.slug();
            }
        }
        return null;
    }

    private static boolean mentions(String text, SyntheticDistrictPlan.SyntheticDistrict district) {
        return text.contains(district.markerToken())
                || text.contains(district.hostname())
                || containsWord(text, district.slug());
    }

    /** True when {@code word} occurs with no letter, digit, '-' or '_' directly on either side. */
    static boolean containsWord(String text, String word) {
        int from = 0;
        while (true) {
            int idx = text.indexOf(word, from);
            if (idx < 0) {
                return false;
            }
            int after = idx + word.length();
            boolean boundaryBefore = idx == 0 || !isWordChar(text.charAt(idx - 1));
            boolean boundaryAfter = after >= text.length() || !isWordChar(text.charAt(after));
            if (boundaryBefore && boundaryAfter) {
                return true;
            }
            from = idx + 1;
        }
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '-' || c == '_';
    }
}
