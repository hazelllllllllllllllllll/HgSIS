package org.hydrogen.loadtest;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.util.Locale;
import java.util.Set;

/**
 * Decides whether a response that did not leak counts as success for its endpoint.
 *
 * <p>In order:
 * <ol>
 *   <li>A 3xx whose {@code Location} points at the sign-in page is {@link
 *       LatencyHistogram.ErrorCategory#AUTH_REDIRECT AUTH_REDIRECT}, whatever the endpoint expects:
 *       the run is not signed in, so nothing it measured is real.</li>
 *   <li>A body with a {@code Content-Encoding} other than {@code identity} is {@code UNEXPECTED_ENCODING}:
 *       the harness asks for {@code identity} and cannot leak-check a compressed body.</li>
 *   <li>A status outside the endpoint's expected set is an error: {@code UNEXPECTED_PROBE_STATUS}
 *       for a probe, otherwise {@code HTTP_5XX}, {@code HTTP_4XX} or {@code UNEXPECTED_STATUS}.</li>
 *   <li>An expected 3xx must carry a {@code Location} on the requested district's own host (a relative
 *       reference, or an absolute one naming the district hostname) and, when the endpoint has a
 *       redirect prefix, a path equal to it or below it; otherwise {@code BAD_REDIRECT}.</li>
 * </ol>
 * The {@code Location} header is also scanned for sibling districts by {@link CrossTenantLeakVerifier},
 * like every other header.
 */
final class ResponseClassifier {

    private static final String SIGN_IN = "/sign-in";

    private ResponseClassifier() {}

    static LatencyHistogram.ErrorCategory classify(
            LoadTestConfig config, SyntheticDistrictPlan.LoadRequestSpec spec, int status, HttpHeaders headers) {
        EndpointKind kind = spec.endpointKind();
        boolean redirect = status >= 300 && status < 400;
        URI location = null;
        boolean badLocation = false;
        if (redirect) {
            String raw = headers == null ? null : headers.firstValue("Location").orElse(null);
            if (raw == null || raw.isBlank()) {
                badLocation = true;
            } else {
                try {
                    URI requested = URI.create("http://" + spec.targetDistrict().hostname() + spec.pathAndQuery());
                    location = requested.resolve(raw.strip());
                } catch (IllegalArgumentException malformed) {
                    badLocation = true;
                }
            }
            if (location != null && isSignInPath(location.getRawPath())) {
                return LatencyHistogram.ErrorCategory.AUTH_REDIRECT;
            }
        }

        String encoding = headers == null ? null : headers.firstValue("Content-Encoding").orElse(null);
        if (encoding != null && !encoding.isBlank() && !"identity".equalsIgnoreCase(encoding.strip())) {
            return LatencyHistogram.ErrorCategory.UNEXPECTED_ENCODING;
        }

        Set<Integer> expected = config.expectedStatuses(kind);
        if (!expected.contains(status)) {
            if (kind == EndpointKind.CROSS_TENANT_PROBE) {
                return LatencyHistogram.ErrorCategory.UNEXPECTED_PROBE_STATUS;
            }
            if (status >= 500) {
                return LatencyHistogram.ErrorCategory.HTTP_5XX;
            }
            if (status >= 400) {
                return LatencyHistogram.ErrorCategory.HTTP_4XX;
            }
            return LatencyHistogram.ErrorCategory.UNEXPECTED_STATUS;
        }
        if (!redirect) {
            return null;
        }
        if (badLocation || location == null || !sameHost(location, spec.targetDistrict().hostname())) {
            return LatencyHistogram.ErrorCategory.BAD_REDIRECT;
        }
        String prefix = config.expectedLocationPrefix(kind);
        if (prefix != null && !underPrefix(location.getRawPath(), prefix)) {
            return LatencyHistogram.ErrorCategory.BAD_REDIRECT;
        }
        return null;
    }

    /** True for {@code /sign-in} and anything below it. */
    static boolean isSignInPath(String path) {
        if (path == null) {
            return false;
        }
        String p = path.toLowerCase(Locale.ROOT);
        return p.equals(SIGN_IN) || p.startsWith(SIGN_IN + "/");
    }

    private static boolean sameHost(URI location, String districtHost) {
        String host = location.getHost();
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h.equals(districtHost.toLowerCase(Locale.ROOT));
    }

    private static boolean underPrefix(String path, String prefix) {
        if (path == null) {
            return false;
        }
        if (prefix.endsWith("/")) {
            return path.startsWith(prefix);
        }
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }
}
