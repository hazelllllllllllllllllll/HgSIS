package org.hydrogen.loadtest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A small multi-district stand-in for Hydrogen, on the JDK's built-in {@link HttpServer}, so the
 * harness can run with no network ({@code LoadTestCli --offline}) and the tests have a real HTTP
 * peer.
 *
 * <p>It picks the district the way {@code DistrictRoutingFilter} in {@code hydrogen-web} does: from the
 * first {@code X-Forwarded-Host} value only when the TCP peer is a trusted proxy (none by default, see
 * {@link #trustForwardedHostFrom}), otherwise from {@code Host}, normalized to lower case without port,
 * brackets or a trailing dot. It serves the default routes of every {@link EndpointKind} with the statuses
 * {@code hydrogen-web} on {@code main} uses (quick-jump answers 303 to {@code /students?q=}, {@code /}
 * redirects to {@code /students}), stamps every 2xx body with the district's marker, and returns 404
 * for a student or section of another district. It can also bounce signed-out requests to
 * {@code /sign-in}. For tests
 * and demos it can be told to leak (serve a sibling's student, and name a sibling in quick-jump
 * results for the first district) or to slow one endpoint down.
 */
public final class OfflineDistrictServer implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService executor;
    private final Map<String, SyntheticDistrictPlan.SyntheticDistrict> districtsByHost = new HashMap<>();
    private final SyntheticDistrictPlan plan;
    private final AtomicBoolean leakMode = new AtomicBoolean();
    private final AtomicBoolean requireSignIn = new AtomicBoolean();
    private final AtomicBoolean studentRecordsMissing = new AtomicBoolean();
    private final AtomicBoolean requireCsrf = new AtomicBoolean();
    private final AtomicLong failuresLeft = new AtomicLong();
    private volatile String contentEncoding;
    private volatile int bodyPadding;
    private final Set<String> failedDistricts = ConcurrentHashMap.newKeySet();
    private volatile EndpointKind hiddenMarkerEndpoint;
    private volatile int hiddenMarkerPadding;
    private final AtomicLong hiddenMarkersLeft = new AtomicLong();
    private volatile long stallBodyMillis;
    private final Set<String> acceptEncodingsSeen = ConcurrentHashMap.newKeySet();
    private final Set<String> csrfSeen = ConcurrentHashMap.newKeySet();
    private final Map<String, String> districtCookies = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> cookiesByHost = new ConcurrentHashMap<>();
    private final EnumMap<EndpointKind, AtomicLong> delayMillis = new EnumMap<>(EndpointKind.class);
    private final AtomicLong handled = new AtomicLong();
    private final Set<String> hostsSeen = ConcurrentHashMap.newKeySet();
    private final Set<String> credentialsSeen = ConcurrentHashMap.newKeySet();
    private final Set<String> trustedProxies = ConcurrentHashMap.newKeySet();

    public OfflineDistrictServer(SyntheticDistrictPlan plan) {
        this.plan = plan;
        for (SyntheticDistrictPlan.SyntheticDistrict d : plan.districts()) {
            districtsByHost.put(d.hostname(), d);
        }
        for (EndpointKind kind : EndpointKind.values()) {
            delayMillis.put(kind, new AtomicLong());
        }
        try {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1024);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot start offline district server", e);
        }
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    public URI baseUri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    /**
     * Honours {@code X-Forwarded-Host} from these peer addresses (exact IP literals), as Hydrogen's
     * trusted-proxy list does. From any other peer the header is ignored.
     */
    public OfflineDistrictServer trustForwardedHostFrom(String... addresses) {
        for (String address : addresses) {
            trustedProxies.add(address.strip());
        }
        return this;
    }

    public OfflineDistrictServer injectCrossTenantLeak(boolean enabled) {
        leakMode.set(enabled);
        return this;
    }

    /**
     * When enabled, a request with neither an {@code Authorization} nor a {@code Cookie} header is
     * answered {@code 302 Location: /sign-in}, as Hydrogen does for a signed-out browser.
     */
    public OfflineDistrictServer requireSignIn(boolean enabled) {
        requireSignIn.set(enabled);
        return this;
    }

    /** When enabled, every student record answers 404, as if no student existed in any district. */
    public OfflineDistrictServer studentRecordsMissing(boolean enabled) {
        studentRecordsMissing.set(enabled);
        return this;
    }

    /** When enabled, a POST without an {@code X-CSRF-TOKEN} header is answered 403, as Hydrogen does. */
    public OfflineDistrictServer requireCsrf(boolean enabled) {
        requireCsrf.set(enabled);
        return this;
    }

    /** Answers the next {@code count} requests with 503, whatever they ask for. */
    public OfflineDistrictServer failFirst(long count) {
        failuresLeft.set(count);
        return this;
    }

    /** Labels every response with this {@code Content-Encoding} (the body itself stays plain). */
    public OfflineDistrictServer contentEncoding(String encoding) {
        this.contentEncoding = encoding;
        return this;
    }

    /** Pads every non-empty body with this many spaces (to test the body cap). */
    public OfflineDistrictServer bodyPadding(int bytes) {
        this.bodyPadding = bytes;
        return this;
    }

    /** Answers every request routed to this district with 503, as if it were down. */
    public OfflineDistrictServer failDistrict(String hostname) {
        failedDistricts.add(hostname);
        return this;
    }

    /**
     * The next {@code count} 2xx bodies get {@code padding} spaces and then a sibling district's marker, so
     * the leak sits beyond a body cap smaller than the padding.
     */
    public OfflineDistrictServer hideSiblingMarkerAfter(int padding, long count) {
        return hideSiblingMarkerAfter(null, padding, count);
    }

    /**
     * Like {@link #hideSiblingMarkerAfter(int, long)}, restricted to 2xx responses of {@code endpoint}
     * (when non-null) so callers can target a specific measured endpoint without colliding with untimed
     * probe positive controls on {@link EndpointKind#STUDENT_RECORD}.
     */
    public OfflineDistrictServer hideSiblingMarkerAfter(EndpointKind endpoint, int padding, long count) {
        this.hiddenMarkerEndpoint = endpoint;
        this.hiddenMarkerPadding = padding;
        this.hiddenMarkersLeft.set(count);
        return this;
    }

    /** Sends the headers of every response with a body, then waits this long before sending the body. */
    public OfflineDistrictServer stallBodyMillis(long millis) {
        this.stallBodyMillis = millis;
        return this;
    }

    /** {@code Accept-Encoding} values received. */
    public Set<String> acceptEncodingsSeen() {
        return Set.copyOf(acceptEncodingsSeen);
    }

    /** {@code "<method> <X-CSRF-TOKEN value>"} for every request that carried the header. */
    public Set<String> csrfSeen() {
        return Set.copyOf(csrfSeen);
    }

    /**
     * Like {@code DistrictSessionRepository}: a request whose {@code Cookie} header is not its own
     * district's (hostname to exact header value) is anonymous there and is sent to {@code /sign-in}.
     */
    public OfflineDistrictServer requireDistrictCookies(Map<String, String> cookieHeaderByHost) {
        districtCookies.putAll(cookieHeaderByHost);
        return this;
    }

    /** {@code Cookie} header values received, by the district each request was routed to. */
    public Map<String, Set<String>> cookiesByHost() {
        Map<String, Set<String>> copy = new HashMap<>();
        cookiesByHost.forEach((h, v) -> copy.put(h, Set.copyOf(v)));
        return copy;
    }

    public OfflineDistrictServer delay(EndpointKind kind, long millis) {
        delayMillis.get(kind).set(millis);
        return this;
    }

    public long handledRequests() {
        return handled.get();
    }

    /** District hostnames requests were routed to. */
    public Set<String> hostsSeen() {
        return Set.copyOf(hostsSeen);
    }

    /** Raw {@code Authorization} and {@code Cookie} header values received. */
    public Set<String> credentialsSeen() {
        return Set.copyOf(credentialsSeen);
    }

    private void handle(HttpExchange exchange) throws IOException {
        handled.incrementAndGet();
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String cookie = exchange.getRequestHeaders().getFirst("Cookie");
            if (auth != null) {
                credentialsSeen.add(auth);
            }
            if (cookie != null) {
                credentialsSeen.add(cookie);
            }
            String acceptEncoding = exchange.getRequestHeaders().getFirst("Accept-Encoding");
            if (acceptEncoding != null) {
                acceptEncodingsSeen.add(acceptEncoding);
            }
            String csrf = exchange.getRequestHeaders().getFirst("X-CSRF-TOKEN");
            if (csrf != null) {
                csrfSeen.add(exchange.getRequestMethod() + " " + csrf);
            }
            if (contentEncoding != null) {
                exchange.getResponseHeaders().set("Content-Encoding", contentEncoding);
            }
            if (failuresLeft.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                send(exchange, 503, "{\"error\":\"unavailable\"}");
                return;
            }

            String routedHost = normalizeHost(effectiveHostHeader(exchange));
            SyntheticDistrictPlan.SyntheticDistrict tenant = routedHost.isEmpty() ? null : districtsByHost.get(routedHost);
            if (tenant == null) {
                send(exchange, 404, "{\"error\":\"unknown district\"}");
                return;
            }
            hostsSeen.add(tenant.hostname());
            if (failedDistricts.contains(tenant.hostname())) {
                send(exchange, 503, "{\"error\":\"district down\"}");
                return;
            }

            if (cookie != null) {
                cookiesByHost.computeIfAbsent(tenant.hostname(), h -> ConcurrentHashMap.newKeySet()).add(cookie);
            }
            String ownCookie = districtCookies.get(tenant.hostname());
            if (!districtCookies.isEmpty() && (ownCookie == null || !ownCookie.equals(cookie))) {
                redirect(exchange, 302, "/sign-in");
                return;
            }
            if (requireSignIn.get() && auth == null && cookie == null) {
                redirect(exchange, 302, "/sign-in");
                return;
            }

            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            String marker = tenant.markerToken();
            if (requireCsrf.get() && "POST".equals(method) && csrf == null) {
                send(exchange, 403, "{\"error\":\"csrf\",\"district\":\"" + marker + "\"}");
                return;
            }

            if ("POST".equals(method) && path.startsWith("/attendance/sections/") && path.endsWith("/submit")) {
                pause(EndpointKind.ATTENDANCE_SUBMIT);
                long sectionId = parseId(path.substring("/attendance/sections/".length(), path.length() - "/submit".length()));
                if (sectionId / 10_000L != tenant.districtNumber()) {
                    send(exchange, 404, "{\"error\":\"not_found\",\"district\":\"" + marker + "\"}");
                    return;
                }
                send(exchange, 200, "{\"status\":\"recorded\",\"sectionId\":" + sectionId + ",\"district\":\"" + marker + "\"}",
                        EndpointKind.ATTENDANCE_SUBMIT);
                return;
            }
            if ("GET".equals(method) && path.equals("/quick-jump")) {
                // like hydrogen-web on main: always 303 to the student list (or one student's record)
                pause(EndpointKind.QUICK_JUMP_SEARCH);
                String query = exchange.getRequestURI().getRawQuery();
                String q = query != null && query.startsWith("q=") ? query.substring(2) : "";
                if (leakMode.get() && tenant.districtNumber() == 1 && plan.districts().size() > 1) {
                    String sibling = plan.districts().getLast().markerToken();
                    redirect(exchange, 303, "/students?q=" + q, "{\"results\":[\"" + sibling + "\"]}");
                    return;
                }
                redirect(exchange, 303, "/students?q=" + q, "");
                return;
            }
            if ("GET".equals(method) && path.startsWith("/students/") && path.endsWith("/record")) {
                pause(EndpointKind.STUDENT_RECORD);
                long studentId = parseId(path.substring("/students/".length(), path.length() - "/record".length()));
                SyntheticDistrictPlan.SyntheticDistrict owner = studentRecordsMissing.get() ? null : ownerOf(studentId);
                if (owner == null) {
                    send(exchange, 404, "{\"error\":\"not_found\",\"district\":\"" + marker + "\"}");
                } else if (owner.districtNumber() == tenant.districtNumber()) {
                    send(exchange, 200, "{\"studentId\":" + studentId + ",\"district\":\"" + marker + "\"}",
                            EndpointKind.STUDENT_RECORD);
                } else if (leakMode.get()) {
                    // deliberate isolation bug: ignores the district boundary
                    send(exchange, 200, "{\"studentId\":" + studentId + ",\"district\":\"" + owner.markerToken() + "\"}",
                            EndpointKind.STUDENT_RECORD);
                } else {
                    send(exchange, 404, "{\"error\":\"not_found\",\"district\":\"" + marker + "\"}");
                }
                return;
            }
            if ("GET".equals(method) && path.equals("/")) {
                // like hydrogen-web on main: the root only redirects to the signed-in landing page
                redirect(exchange, 302, "/students");
                return;
            }
            if ("GET".equals(method) && path.equals("/students")) {
                pause(EndpointKind.SMART_HOME);
                send(exchange, 200, "<!doctype html><title>Students</title><main data-district=\"" + marker
                        + "\">Good morning, " + tenant.hostname() + "</main>", EndpointKind.SMART_HOME);
                return;
            }
            send(exchange, 404, "{\"error\":\"route_not_found\",\"district\":\"" + marker + "\"}");
        }
    }

    private SyntheticDistrictPlan.SyntheticDistrict ownerOf(long studentId) {
        int districtNumber = (int) (studentId / 1_000_000L);
        long offset = studentId % 1_000_000L;
        if (districtNumber < 1 || districtNumber > plan.districts().size()) {
            return null;
        }
        SyntheticDistrictPlan.SyntheticDistrict owner = plan.districts().get(districtNumber - 1);
        return offset >= 1L && offset <= owner.students().size() ? owner : null;
    }

    private void pause(EndpointKind kind) {
        long millis = delayMillis.get(kind).get();
        if (millis > 0L) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Mirrors {@code DistrictRoutingFilter.effectiveHostHeader}. */
    private String effectiveHostHeader(HttpExchange exchange) {
        String peer = exchange.getRemoteAddress().getAddress().getHostAddress();
        if (trustedProxies.contains(peer)) {
            String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-Host");
            if (forwarded != null && !forwarded.isBlank()) {
                int comma = forwarded.indexOf(',');
                return comma < 0 ? forwarded : forwarded.substring(0, comma);
            }
        }
        return exchange.getRequestHeaders().getFirst("Host");
    }

    /** Mirrors {@code DistrictRoutingFilter.normalizeHost}: lower case, no port, brackets or trailing dot. */
    static String normalizeHost(String raw) {
        if (raw == null) {
            return "";
        }
        String host = raw.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            host = close < 0 ? host.substring(1) : host.substring(1, close);
        } else if (host.indexOf(':') == host.lastIndexOf(':') && host.indexOf(':') >= 0) {
            host = host.substring(0, host.indexOf(':'));
        }
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host;
    }

    private static long parseId(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private void redirect(HttpExchange exchange, int status, String location) throws IOException {
        redirect(exchange, status, location, "");
    }

    private void redirect(HttpExchange exchange, int status, String location, String body) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        send(exchange, status, body);
    }

    private void send(HttpExchange exchange, int status, String body) throws IOException {
        send(exchange, status, body, null);
    }

    private void send(HttpExchange exchange, int status, String body, EndpointKind endpoint) throws IOException {
        String padded = body.isEmpty() || bodyPadding <= 0 ? body : body + " ".repeat(bodyPadding);
        EndpointKind targetEndpoint = hiddenMarkerEndpoint;
        if (status >= 200 && status < 300 && !padded.isEmpty() && hiddenMarkerPadding > 0
                && (targetEndpoint == null || targetEndpoint == endpoint)
                && hiddenMarkersLeft.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
            padded = padded + " ".repeat(hiddenMarkerPadding) + plan.districts().getLast().markerToken();
        }
        byte[] bytes = padded.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type",
                body.startsWith("<") ? "text/html; charset=utf-8" : "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream os = exchange.getResponseBody()) {
                if (stallBodyMillis > 0L) {
                    os.flush(); // the headers go out now; the body comes late
                    try {
                        Thread.sleep(stallBodyMillis);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                os.write(bytes);
            } catch (IOException clientGaveUp) {
                // the harness abandoned a stalled or oversized body; nothing to do
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }
}
