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
import javax.sql.DataSource;
import org.hydrogen.core.role.ConditionalOnHydrogenRole;
import org.hydrogen.core.role.HydrogenRole;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.web.audit.AccessLogInterceptor;
import org.hydrogen.web.security.TemplateSecurity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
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
    private final TenantPoolManager pools;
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
        this(ops, (TenantPoolManager) null, heartbeatSeconds, pollIntervalMs, timeoutSeconds, DEFAULT_MAX_PER_CLIENT);
    }

    public SseStreamController(
            OpsDataSourceProvider ops,
            long heartbeatSeconds,
            long pollIntervalMs,
            long timeoutSeconds,
            int maxPerClient) {
        this(ops, (TenantPoolManager) null, heartbeatSeconds, pollIntervalMs, timeoutSeconds, maxPerClient);
    }

    @Autowired
    public SseStreamController(
            OpsDataSourceProvider ops,
            ObjectProvider<TenantPoolManager> poolsProvider,
            @Value("${hydrogen.sse.heartbeat-seconds:15}") long heartbeatSeconds,
            @Value("${hydrogen.sse.poll-interval-ms:500}") long pollIntervalMs,
            @Value("${hydrogen.sse.timeout-seconds:1800}") long timeoutSeconds,
            @Value("${hydrogen.sse.max-per-client:8}") int maxPerClient) {
        this(
                ops,
                poolsProvider == null ? null : poolsProvider.getIfAvailable(),
                heartbeatSeconds,
                pollIntervalMs,
                timeoutSeconds,
                maxPerClient);
    }

    public SseStreamController(
            OpsDataSourceProvider ops,
            TenantPoolManager pools,
            long heartbeatSeconds,
            long pollIntervalMs,
            long timeoutSeconds,
            int maxPerClient) {
        if (heartbeatSeconds < 1 || pollIntervalMs < 10 || timeoutSeconds < 1 || maxPerClient < 1) {
            throw new IllegalArgumentException("hydrogen.sse needs heartbeat-seconds >= 1, poll-interval-ms >= 10, "
                    + "timeout-seconds >= 1 and max-per-client >= 1");
        }
        this.ops = Objects.requireNonNull(ops, "ops");
        this.pools = pools;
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
        TenantDescriptor tenant = TenantContext.requireCurrent();
        String districtSlug = tenant.slug();
        String channelKey;
        try {
            channelKey = LiveEventPublisher.channelKey(districtSlug, channel);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        Long currentUserId = resolveCurrentUserId(request);
        enforceChannelAuthorization(
                channel,
                currentUserId,
                (prefix, targetId, actorUserId) -> canAccessScopedChannel(tenant, prefix, targetId, actorUserId));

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

    @FunctionalInterface
    interface ChannelScopeAuthorizer {
        boolean canAccess(String prefix, long targetId, long actorUserId);
    }

    /**
     * Enforces a strict FERPA ({@code 34 CFR § 99.31(a)(1)}) channel prefix allowlist without external scope
     * verification (only {@code user:<actorUserId>} / {@code user:<actorUserId>:<topic>} can pass).
     */
    static void enforceChannelAuthorization(String channel, Long currentUserId) {
        enforceChannelAuthorization(channel, currentUserId, null);
    }

    /**
     * Enforces a strict channel prefix allowlist:
     * <ul>
     *   <li>{@code user:<actorUserId>} or {@code user:<actorUserId>:<topic>} — signed-in user must match {@code <actorUserId>};</li>
     *   <li>{@code school:<schoolId>} or {@code school:<schoolId>:<topic>} — actor must hold active school scope;</li>
     *   <li>{@code section:<sectionId>} or {@code section:<sectionId>:<topic>} — actor must be assigned to or have
     *       school-level enrollment scope over the active section;</li>
     *   <li>Any other channel prefix or anonymous request is refused with {@code 403 Forbidden}.</li>
     * </ul>
     */
    static void enforceChannelAuthorization(
            String channel, Long currentUserId, ChannelScopeAuthorizer authorizer) {
        if (channel == null || channel.isBlank() || currentUserId == null || currentUserId.longValue() <= 0) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this channel");
        }
        if (channel.startsWith("user:")) {
            long targetUserId = parseScopedTargetId(channel, "user:");
            if (targetUserId != currentUserId.longValue()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this channel");
            }
            return;
        }
        if (channel.startsWith("school:")) {
            long schoolId = parseScopedTargetId(channel, "school:");
            if (authorizer == null || !authorizer.canAccess("school", schoolId, currentUserId.longValue())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this school channel");
            }
            return;
        }
        if (channel.startsWith("section:")) {
            long sectionId = parseScopedTargetId(channel, "section:");
            if (authorizer == null || !authorizer.canAccess("section", sectionId, currentUserId.longValue())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this section channel");
            }
            return;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Channel prefix is not permitted");
    }

    private static long parseScopedTargetId(String channel, String prefix) {
        String rest = channel.substring(prefix.length());
        int colon = rest.indexOf(':');
        String idSegment = colon >= 0 ? rest.substring(0, colon) : rest;
        if (colon >= 0 && rest.substring(colon + 1).isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this channel");
        }
        long targetId;
        try {
            targetId = Long.parseLong(idSegment);
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this channel");
        }
        if (targetId <= 0) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized for this channel");
        }
        return targetId;
    }

    private boolean canAccessScopedChannel(
            TenantDescriptor tenant, String prefix, long targetId, long actorUserId) {
        if (pools == null || tenant == null) {
            return false;
        }
        DataSource ds = pools.primaryFor(tenant);
        if (ds == null) {
            return false;
        }
        return switch (prefix) {
            case "school" -> hasSchoolScope(ds, actorUserId, targetId);
            case "section" -> hasSectionScope(ds, actorUserId, targetId);
            default -> false;
        };
    }

    static boolean hasSchoolScope(DataSource ds, long actorUserId, long schoolId) {
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.user_role_assignments AS a
                        JOIN dbo.roles AS r ON r.id = a.role_id
                        JOIN dbo.users AS u ON u.id = a.user_id
                             AND u.status COLLATE DATABASE_DEFAULT = N'active'
                        WHERE a.user_id = ?
                          AND a.active = 1
                          AND (a.ended_at IS NULL OR a.ended_at > SYSUTCDATETIME())
                          AND r.reach COLLATE DATABASE_DEFAULT <> N'none'
                          AND (
                              a.school_id = ?
                              OR (a.school_id IS NULL
                                  AND r.reach COLLATE DATABASE_DEFAULT IN (N'open_enrollments', N'all_enrollments'))
                          )
                          AND EXISTS (SELECT 1 FROM dbo.schools AS sc WHERE sc.id = ?)
                        """)
                .params(actorUserId, schoolId, schoolId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    static boolean hasSectionScope(DataSource ds, long actorUserId, long sectionId) {
        Integer count = JdbcClient.create(ds)
                .sql("""
                        SELECT COUNT(*)
                        FROM dbo.sections AS sec
                        WHERE sec.id = ?
                          AND sec.active = 1
                          AND (
                              EXISTS (
                                  SELECT 1
                                  FROM dbo.section_teachers AS st
                                  JOIN dbo.users AS u ON u.id = st.user_id
                                       AND u.status COLLATE DATABASE_DEFAULT = N'active'
                                  WHERE st.section_id = sec.id
                                    AND st.user_id = ?
                                    AND st.active = 1
                              )
                              OR EXISTS (
                                  SELECT 1
                                  FROM dbo.user_role_assignments AS a
                                  JOIN dbo.roles AS r ON r.id = a.role_id
                                  JOIN dbo.users AS u ON u.id = a.user_id
                                       AND u.status COLLATE DATABASE_DEFAULT = N'active'
                                  WHERE a.user_id = ?
                                    AND a.active = 1
                                    AND (a.ended_at IS NULL OR a.ended_at > SYSUTCDATETIME())
                                    AND r.reach COLLATE DATABASE_DEFAULT IN (N'open_enrollments', N'all_enrollments')
                                    AND (a.school_id IS NULL OR a.school_id = sec.school_id)
                              )
                          )
                        """)
                .params(sectionId, actorUserId, actorUserId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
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
