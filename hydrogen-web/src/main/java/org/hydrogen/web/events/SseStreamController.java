package org.hydrogen.web.events;

import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.security.TemplateSecurity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * {@code GET /events/stream?channel=<suffix>}: a server-sent event stream of the events published to
 * {@code <current district> + ":" + <suffix>}.
 *
 * <p>The district is the one {@link TenantContext} has bound for the request, never anything the client
 * sends, and it is read on the request thread before the stream starts. The stream then follows
 * {@code dbo.live_events} on its own virtual thread: it looks for rows with an {@code id} above the last
 * one it sent, so it sees events published by any node. It starts after the newest event that exists, or
 * after the {@code Last-Event-ID} the client sends when it reconnects.
 *
 * <p>The stream writes a {@code : keep-alive} comment as soon as it opens, so the client sees it open,
 * and then every {@code hydrogen.sse.heartbeat-seconds} (default 15). Its thread ends, and it stops
 * querying, when the client goes away, the stream times out ({@code hydrogen.sse.timeout-seconds}, default
 * 1800), or any write or query fails; the browser then reconnects with {@code Last-Event-ID}. How often
 * it looks for new rows is {@code hydrogen.sse.poll-interval-ms}, default 500.
 */
@RestController
@ConditionalOnHydrogenRole(HydrogenRole.WEB)
public class SseStreamController {

    private static final Logger log = LoggerFactory.getLogger(SseStreamController.class);
    private static final int MAX_EVENTS_PER_POLL = 200;
    public static final int DEFAULT_MAX_PER_CLIENT = 8;

    private final OpsDataSourceProvider ops;
    private final Duration heartbeat;
    private final long pollIntervalMs;
    private final long timeoutMs;
    private final int maxPerClient;
    private final Set<Subscription> active = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, AtomicInteger> activeByClient = new ConcurrentHashMap<>();

    public SseStreamController(
            OpsDataSourceProvider ops,
            long heartbeatSeconds,
            long pollIntervalMs,
            long timeoutSeconds) {
        this(ops, heartbeatSeconds, pollIntervalMs, timeoutSeconds, DEFAULT_MAX_PER_CLIENT);
    }

    @Autowired
    public SseStreamController(
            OpsDataSourceProvider ops,
            @Value("${hydrogen.sse.heartbeat-seconds:15}") long heartbeatSeconds,
            @Value("${hydrogen.sse.poll-interval-ms:500}") long pollIntervalMs,
            @Value("${hydrogen.sse.timeout-seconds:1800}") long timeoutSeconds,
            @Value("${hydrogen.sse.max-per-client:8}") int maxPerClient) {
        if (heartbeatSeconds < 1 || pollIntervalMs < 10 || timeoutSeconds < 1 || maxPerClient < 1) {
            throw new IllegalArgumentException("hydrogen.sse needs heartbeat-seconds >= 1, poll-interval-ms >= 10, "
                    + "timeout-seconds >= 1 and max-per-client >= 1");
        }
        this.ops = Objects.requireNonNull(ops, "ops");
        this.heartbeat = Duration.ofSeconds(heartbeatSeconds);
        this.pollIntervalMs = pollIntervalMs;
        this.timeoutMs = Duration.ofSeconds(timeoutSeconds).toMillis();
        this.maxPerClient = maxPerClient;
    }

    @GetMapping(path = "/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            HttpServletRequest request,
            @RequestParam("channel") String channel,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        String districtSlug = TenantContext.requireCurrent().slug();
        String channelKey;
        try {
            channelKey = LiveEventPublisher.channelKey(districtSlug, channel);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        Long currentUserId = resolveCurrentUserId(request);
        enforceChannelAuthorization(channel, currentUserId);

        String remoteAddr = request == null || request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
        String clientKey = districtSlug + ":" + (currentUserId != null ? "u:" + currentUserId : "ip:" + remoteAddr);
        if (!tryAcquireClientSlot(clientKey)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many concurrent event streams");
        }
        try {
            long cursor = resumeAfter(lastEventId, districtSlug, channelKey);
            Subscription subscription = new Subscription(districtSlug, channelKey, clientKey, cursor);
            subscription.start();
            return subscription.emitter;
        } catch (RuntimeException e) {
            releaseClientSlot(clientKey);
            throw e;
        }
    }

    private static Long resolveCurrentUserId(HttpServletRequest request) {
        AuthUser authUser = TemplateSecurity.currentUser();
        if (authUser != null && authUser.userId() > 0) {
            return authUser.userId();
        }
        if (request != null && request.getAttribute(AccessLogInterceptor.USER_ID_ATTRIBUTE) instanceof Number id
                && id.longValue() > 0) {
            return id.longValue();
        }
        return null;
    }

    /**
     * Private user channels ({@code user:<id>} or {@code user:<id>:<topic>}) require a signed-in user matching
     * {@code <id>}; another user or an anonymous caller is refused with 403.
     */
    static void enforceChannelAuthorization(String channel, Long currentUserId) {
        if (!channel.startsWith("user:")) {
            return;
        }
        String rest = channel.substring("user:".length());
        int colon = rest.indexOf(':');
        String idSegment = colon >= 0 ? rest.substring(0, colon) : rest;
        long targetUserId;
        try {
            targetUserId = Long.parseLong(idSegment);
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this channel");
        }
        if (currentUserId == null || targetUserId <= 0 || currentUserId.longValue() != targetUserId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this channel");
        }
    }

    private boolean tryAcquireClientSlot(String clientKey) {
        AtomicBoolean acquired = new AtomicBoolean(false);
        activeByClient.compute(clientKey, (key, counter) -> {
            if (counter == null) {
                acquired.set(true);
                return new AtomicInteger(1);
            }
            if (counter.get() >= maxPerClient) {
                return counter;
            }
            counter.incrementAndGet();
            acquired.set(true);
            return counter;
        });
        return acquired.get();
    }

    private void releaseClientSlot(String clientKey) {
        activeByClient.computeIfPresent(clientKey, (key, counter) -> counter.decrementAndGet() <= 0 ? null : counter);
    }

    /** How many streams are open on this node. */
    public int activeSubscriptions() {
        return active.size();
    }

    @PreDestroy
    void stopAll() {
        active.forEach(Subscription::close);
    }

    private long resumeAfter(String lastEventId, String districtSlug, String channelKey) {
        if (lastEventId != null && !lastEventId.isBlank()) {
            try {
                long id = Long.parseLong(lastEventId.trim());
                if (id >= 0) {
                    return id;
                }
            } catch (NumberFormatException ignored) {
                // Not an id this controller sent: treat the client as a new subscriber.
            }
        }
        return JdbcClient.create(ops.opsDataSource())
                .sql("SELECT COALESCE(MAX(id), 0) FROM dbo.live_events WHERE district_slug = ? AND channel_key = ?")
                .params(districtSlug, channelKey)
                .query(Long.class)
                .single();
    }

    private record Event(long id, String name, String payload) {}

    /** One open stream and the virtual thread that feeds it. */
    private final class Subscription {

        final SseEmitter emitter = new SseEmitter(timeoutMs);
        private final String districtSlug;
        private final String channelKey;
        private final String clientKey;
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile long lastSeenId;
        private volatile Thread thread;

        Subscription(String districtSlug, String channelKey, String clientKey, long lastSeenId) {
            this.districtSlug = districtSlug;
            this.channelKey = channelKey;
            this.clientKey = clientKey;
            this.lastSeenId = lastSeenId;
        }

        void start() {
            active.add(this);
            emitter.onCompletion(this::close);
            emitter.onTimeout(() -> {
                close();
                emitter.complete();
            });
            emitter.onError(error -> close());
            thread = Thread.ofVirtual().name("sse-" + channelKey).unstarted(this::run);
            thread.start();
            if (closed.get()) { // closed by a callback before the thread field was set
                thread.interrupt();
            }
        }

        private void run() {
            long nextHeartbeat = System.nanoTime();
            try {
                while (!closed.get()) {
                    sendNewEvents();
                    if (System.nanoTime() - nextHeartbeat >= 0) {
                        emitter.send(SseEmitter.event().comment(" keep-alive"));
                        nextHeartbeat = System.nanoTime() + heartbeat.toNanos();
                    }
                    Thread.sleep(pollIntervalMs);
                }
            } catch (InterruptedException stopped) {
                // close() interrupts the thread; nothing more to do.
            } catch (IOException clientGone) {
                closeAndComplete();
            } catch (RuntimeException e) {
                if (!closed.get()) {
                    log.warn("Stream {} stopped after an error; the client will reconnect", channelKey, e);
                }
                closeAndComplete();
            } finally {
                close();
            }
        }

        private void sendNewEvents() throws IOException {
            List<Event> events = JdbcClient.create(ops.opsDataSource())
                    .sql("SELECT TOP (" + MAX_EVENTS_PER_POLL + ") id, event_name, payload_html FROM dbo.live_events "
                            + "WHERE district_slug = ? AND channel_key = ? AND id > ? ORDER BY id")
                    .params(districtSlug, channelKey, lastSeenId)
                    .query((row, n) -> new Event(row.getLong(1), row.getString(2), row.getString(3)))
                    .list();
            for (Event event : events) {
                SseEmitter.SseEventBuilder builder =
                        SseEmitter.event().id(Long.toString(event.id())).name(event.name());
                // One "data:" line per line of the payload: a blank line would end the event early.
                for (String line : event.payload().split("\r\n|\r|\n", -1)) {
                    builder.data(" " + line);
                }
                emitter.send(builder);
                lastSeenId = event.id();
            }
        }

        private void closeAndComplete() {
            close();
            emitter.complete();
        }

        /** Stops the thread and forgets the stream. Safe to call from any callback, more than once. */
        void close() {
            if (closed.compareAndSet(false, true)) {
                active.remove(this);
                releaseClientSlot(clientKey);
                Thread t = thread;
                if (t != null && t != Thread.currentThread()) {
                    t.interrupt();
                }
            }
        }
    }
}
