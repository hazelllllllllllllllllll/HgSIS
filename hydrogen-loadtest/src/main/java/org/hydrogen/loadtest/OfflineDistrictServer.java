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
 * <p>It picks the district from {@code X-Forwarded-Host} when present, otherwise from
 * {@code Host}, serves the default routes of every {@link EndpointKind}, stamps every answer with
 * the district's marker, and returns 404 for a student or section of another district. For tests
 * and demos it can be told to leak (serve a sibling's student, and name a sibling in quick-jump
 * results for the first district) or to slow one endpoint down.
 */
public final class OfflineDistrictServer implements AutoCloseable {

    private final HttpServer server;
    private final ExecutorService executor;
    private final Map<String, SyntheticDistrictPlan.SyntheticDistrict> districtsByHost = new HashMap<>();
    private final SyntheticDistrictPlan plan;
    private final AtomicBoolean leakMode = new AtomicBoolean();
    private final EnumMap<EndpointKind, AtomicLong> delayMillis = new EnumMap<>(EndpointKind.class);
    private final AtomicLong handled = new AtomicLong();
    private final Set<String> hostsSeen = ConcurrentHashMap.newKeySet();
    private final Set<String> credentialsSeen = ConcurrentHashMap.newKeySet();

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

    public OfflineDistrictServer injectCrossTenantLeak(boolean enabled) {
        leakMode.set(enabled);
        return this;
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

            String routedHost = exchange.getRequestHeaders().getFirst("X-Forwarded-Host");
            if (routedHost == null) {
                routedHost = exchange.getRequestHeaders().getFirst("Host");
            }
            SyntheticDistrictPlan.SyntheticDistrict tenant = routedHost == null ? null : districtsByHost.get(stripPort(routedHost));
            if (tenant == null) {
                send(exchange, 404, "{\"error\":\"unknown district\"}");
                return;
            }
            hostsSeen.add(tenant.hostname());

            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            String marker = tenant.markerToken();

            if ("POST".equals(method) && path.startsWith("/attendance/sections/") && path.endsWith("/submit")) {
                pause(EndpointKind.ATTENDANCE_SUBMIT);
                long sectionId = parseId(path.substring("/attendance/sections/".length(), path.length() - "/submit".length()));
                if (sectionId / 10_000L != tenant.districtNumber()) {
                    send(exchange, 404, "{\"error\":\"not_found\",\"district\":\"" + marker + "\"}");
                    return;
                }
                send(exchange, 200, "{\"status\":\"recorded\",\"sectionId\":" + sectionId + ",\"district\":\"" + marker + "\"}");
                return;
            }
            if ("GET".equals(method) && path.equals("/quick-jump")) {
                pause(EndpointKind.QUICK_JUMP_SEARCH);
                if (leakMode.get() && tenant.districtNumber() == 1 && plan.districts().size() > 1) {
                    String sibling = plan.districts().getLast().markerToken();
                    send(exchange, 200, "{\"results\":[\"" + sibling + "\"],\"district\":\"" + marker + "\"}");
                    return;
                }
                send(exchange, 200, "{\"results\":[],\"district\":\"" + marker + "\"}");
                return;
            }
            if ("GET".equals(method) && path.startsWith("/students/") && path.endsWith("/record")) {
                pause(EndpointKind.STUDENT_RECORD);
                long studentId = parseId(path.substring("/students/".length(), path.length() - "/record".length()));
                SyntheticDistrictPlan.SyntheticDistrict owner = ownerOf(studentId);
                if (owner == null) {
                    send(exchange, 404, "{\"error\":\"not_found\",\"district\":\"" + marker + "\"}");
                } else if (owner.districtNumber() == tenant.districtNumber()) {
                    send(exchange, 200, "{\"studentId\":" + studentId + ",\"district\":\"" + marker + "\"}");
                } else if (leakMode.get()) {
                    // deliberate isolation bug: ignores the district boundary
                    send(exchange, 200, "{\"studentId\":" + studentId + ",\"district\":\"" + owner.markerToken() + "\"}");
                } else {
                    send(exchange, 404, "{\"error\":\"not_found\",\"district\":\"" + marker + "\"}");
                }
                return;
            }
            if ("GET".equals(method) && path.equals("/")) {
                pause(EndpointKind.SMART_HOME);
                send(exchange, 200, "<!doctype html><title>Home</title><main data-district=\"" + marker
                        + "\">Good morning, " + tenant.hostname() + "</main>");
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

    private static String stripPort(String host) {
        String h = host.strip().toLowerCase(Locale.ROOT);
        int colon = h.lastIndexOf(':');
        return colon >= 0 ? h.substring(0, colon) : h;
    }

    private static long parseId(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type",
                body.startsWith("<") ? "text/html; charset=utf-8" : "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }
}
