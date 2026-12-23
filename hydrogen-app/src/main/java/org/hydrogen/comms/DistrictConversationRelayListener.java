package org.hydrogen.comms;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.domain.outreach.provider.CommsDeliveryEventService;
import org.hydrogen.domain.outreach.provider.CommsProviderModels;
import org.hydrogen.domain.outreach.provider.CommsProviderModels.CommsDeliveryEventCommand;
import org.hydrogen.voice.relay.ConversationRelaySessionListener;
import org.hydrogen.voice.relay.RelayReply;
import org.hydrogen.voice.relay.RelayTokenService.RelayTokenClaims;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * District-aware {@link ConversationRelaySessionListener} living in {@code hydrogen-app} so
 * {@code hydrogen-voice-twilio} remains strictly free of JDBC and domain imports.
 *
 * <ul>
 *   <li>Resolves the active district {@link DataSource} from {@link RelayTokenClaims#districtSlug()}
 *       and executes every DB operation inside {@link TenantContext#runAs}.</li>
 *   <li>Records anonymized {@code voice_relay_setup} events in {@code dbo.comms_delivery_events}
 *       (keyed by {@code callSid}; zero PII) and tracks caller phone in bounded session memory.</li>
 *   <li>Honors DTMF {@code 9} and spoken TCPA/CTIA revocation phrases immediately on
 *       {@link OutreachChannel#VOICE} via {@link ContactOptOutService#optOut}.</li>
 *   <li>Persists non-keyword spoken callback requests into {@code dbo.comms_inbound_review_queue}
 *       ({@code channel = 'voice'}, 14-calendar-day / 10-business-day SLA per {@code V071}) with zero
 *       student PII disclosed in spoken replies or logs.</li>
 * </ul>
 */
public class DistrictConversationRelayListener implements ConversationRelaySessionListener {

    public static final String SETUP_EVENT_CODE = "voice_relay_setup";
    public static final String OPT_OUT_REPLY_TEXT =
            "You have been unsubscribed from automated voice calls. Goodbye.";
    public static final String CALLBACK_CONFIRMATION_TEXT =
            "Thank you. Your request has been recorded for district staff follow-up. "
                    + "To opt out of automated voice calls at any time, press 9.";

    private static final Logger log = LoggerFactory.getLogger(DistrictConversationRelayListener.class);
    private static final int FCC_REVIEW_SLA_CALENDAR_DAYS = 14;
    private static final Duration SESSION_RETENTION = Duration.ofHours(2);
    private static final int MAX_FROM_LENGTH = 160;
    private static final int MAX_BODY_LENGTH = 1000;

    private final Supplier<TenantRegistry> registrySupplier;
    private final Supplier<TenantPoolManager> poolsSupplier;
    private final Supplier<ContactOptOutService> optOutServiceSupplier;
    private final Supplier<CommsDeliveryEventService> eventServiceSupplier;
    private final Supplier<Clock> clockSupplier;
    private final ConcurrentHashMap<String, SessionCaller> activeCallers = new ConcurrentHashMap<>();

    public DistrictConversationRelayListener(
            TenantRegistry registry,
            TenantPoolManager pools,
            ContactOptOutService optOutService,
            CommsDeliveryEventService eventService) {
        this(registry, pools, optOutService, eventService, Clock.systemUTC());
    }

    public DistrictConversationRelayListener(
            TenantRegistry registry,
            TenantPoolManager pools,
            ContactOptOutService optOutService,
            CommsDeliveryEventService eventService,
            Clock clock) {
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(optOutService, "optOutService");
        Objects.requireNonNull(eventService, "eventService");
        Objects.requireNonNull(clock, "clock");
        this.registrySupplier = () -> registry;
        this.poolsSupplier = () -> pools;
        this.optOutServiceSupplier = () -> optOutService;
        this.eventServiceSupplier = () -> eventService;
        this.clockSupplier = () -> clock;
    }

    public DistrictConversationRelayListener(
            ObjectProvider<TenantRegistry> registryProvider,
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<ContactOptOutService> optOutServiceProvider,
            ObjectProvider<CommsDeliveryEventService> eventServiceProvider,
            ObjectProvider<Clock> clockProvider) {
        Objects.requireNonNull(registryProvider, "registryProvider");
        Objects.requireNonNull(poolsProvider, "poolsProvider");
        Objects.requireNonNull(optOutServiceProvider, "optOutServiceProvider");
        Objects.requireNonNull(eventServiceProvider, "eventServiceProvider");
        Objects.requireNonNull(clockProvider, "clockProvider");
        this.registrySupplier = registryProvider::getIfAvailable;
        this.poolsSupplier = poolsProvider::getIfAvailable;
        this.optOutServiceSupplier = optOutServiceProvider::getIfAvailable;
        this.eventServiceSupplier = eventServiceProvider::getIfAvailable;
        this.clockSupplier = () -> clockProvider.orderedStream().findFirst().orElseGet(Clock::systemUTC);
    }

    @Override
    public void onSetup(RelayTokenClaims claims, String callSid, JsonNode frame) {
        Objects.requireNonNull(claims, "claims");
        String effectiveCallSid = (callSid == null || callSid.isBlank()) ? claims.callSid() : callSid.trim();
        String callerPhone = extractCallerPhone(frame);
        evictExpiredCallers();
        if (!callerPhone.isEmpty()) {
            activeCallers.put(sessionKey(claims.districtSlug(), effectiveCallSid),
                    new SessionCaller(callerPhone, clock().instant()));
        }

        TenantDescriptor tenant = resolveActiveTenant(claims.districtSlug());
        DataSource ds = requirePools().primaryFor(tenant);
        CommsDeliveryEventService eventService = requireEventService();

        runInTenant(tenant, () -> {
            String recipientForHash = callerPhone.isEmpty() ? effectiveCallSid : callerPhone;
            eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                    CommsProviderModels.CHANNEL_VOICE,
                    CommsProviderModels.EVENT_PROVIDER_TWILIO,
                    CommsProviderModels.STATUS_DELIVERED,
                    effectiveCallSid,
                    recipientForHash,
                    200,
                    SETUP_EVENT_CODE,
                    "Voice ConversationRelay session setup (voice_relay_setup)."));
            log.info("ConversationRelay setup recorded: district={} callSid={}",
                    tenant.slug(), effectiveCallSid);
            return null;
        });
    }

    @Override
    public Optional<RelayReply> onDtmf(RelayTokenClaims claims, String digit, JsonNode frame) {
        Objects.requireNonNull(claims, "claims");
        String cleanDigit = digit == null ? "" : digit.trim();
        if (!"9".equals(cleanDigit)) {
            return Optional.empty();
        }

        TenantDescriptor tenant = resolveActiveTenant(claims.districtSlug());
        DataSource ds = requirePools().primaryFor(tenant);
        ContactOptOutService optOutService = requireOptOutService();
        CommsDeliveryEventService eventService = requireEventService();
        String callerPhone = resolveCallerPhone(claims, frame);

        return runInTenant(tenant, () -> {
            if (!callerPhone.isEmpty()) {
                optOutService.optOut(ds, OutreachChannel.VOICE, callerPhone, "DTMF_9");
                eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                        CommsProviderModels.CHANNEL_VOICE,
                        CommsProviderModels.EVENT_PROVIDER_TWILIO,
                        CommsProviderModels.STATUS_INBOUND_STOP,
                        claims.callSid(),
                        callerPhone,
                        200,
                        null,
                        "Voice ConversationRelay DTMF 9 opt-out processed."));
            }
            activeCallers.remove(sessionKey(claims.districtSlug(), claims.callSid()));
            log.info("ConversationRelay DTMF 9 opt-out completed: district={} callSid={}",
                    tenant.slug(), claims.callSid());
            return Optional.of(new RelayReply(OPT_OUT_REPLY_TEXT, true));
        });
    }

    @Override
    public Optional<RelayReply> onPrompt(RelayTokenClaims claims, String voicePrompt, JsonNode frame) {
        Objects.requireNonNull(claims, "claims");
        if (voicePrompt == null || voicePrompt.isBlank()) {
            return Optional.empty();
        }

        TenantDescriptor tenant = resolveActiveTenant(claims.districtSlug());
        DataSource ds = requirePools().primaryFor(tenant);
        ContactOptOutService optOutService = requireOptOutService();
        CommsDeliveryEventService eventService = requireEventService();
        String callerPhone = resolveCallerPhone(claims, frame);
        Optional<String> stopMatch = ContactOptOutService.matchStopKeyword(voicePrompt);

        return runInTenant(tenant, () -> {
            if (stopMatch.isPresent()) {
                if (!callerPhone.isEmpty()) {
                    optOutService.optOut(ds, OutreachChannel.VOICE, callerPhone, stopMatch.get());
                    eventService.recordEvent(ds, new CommsDeliveryEventCommand(
                            CommsProviderModels.CHANNEL_VOICE,
                            CommsProviderModels.EVENT_PROVIDER_TWILIO,
                            CommsProviderModels.STATUS_INBOUND_STOP,
                            claims.callSid(),
                            callerPhone,
                            200,
                            null,
                            "Voice ConversationRelay spoken opt-out processed."));
                }
                activeCallers.remove(sessionKey(claims.districtSlug(), claims.callSid()));
                log.info("ConversationRelay spoken opt-out completed: district={} callSid={}",
                        tenant.slug(), claims.callSid());
                return Optional.of(new RelayReply(OPT_OUT_REPLY_TEXT, true));
            }

            String fromAddress = callerPhone.isEmpty() ? ("call:" + claims.callSid()) : callerPhone;
            enqueueVoiceReview(ds, fromAddress, voicePrompt, clock().instant());
            log.info("ConversationRelay spoken request queued for staff review: district={} callSid={}",
                    tenant.slug(), claims.callSid());
            return Optional.of(new RelayReply(CALLBACK_CONFIRMATION_TEXT, false));
        });
    }

    private static void enqueueVoiceReview(DataSource ds, String fromAddress, String rawBody, Instant now) {
        Instant dueBy = now.plus(FCC_REVIEW_SLA_CALENDAR_DAYS, ChronoUnit.DAYS);
        String safeFrom = fromAddress.trim();
        if (safeFrom.length() > MAX_FROM_LENGTH) {
            safeFrom = safeFrom.substring(0, MAX_FROM_LENGTH);
        }
        String safeBody = rawBody.trim();
        if (safeBody.length() > MAX_BODY_LENGTH) {
            safeBody = safeBody.substring(0, MAX_BODY_LENGTH);
        }
        JdbcClient.create(ds)
                .sql("""
                        INSERT INTO dbo.comms_inbound_review_queue
                            (channel, from_address, raw_body, received_at, due_by_at, status)
                        VALUES (N'voice', ?, ?, ?, ?, N'pending')
                        """)
                .params(
                        safeFrom,
                        safeBody,
                        Timestamp.valueOf(LocalDateTime.ofInstant(now, ZoneOffset.UTC)),
                        Timestamp.valueOf(LocalDateTime.ofInstant(dueBy, ZoneOffset.UTC)))
                .update();
    }

    private String resolveCallerPhone(RelayTokenClaims claims, JsonNode frame) {
        SessionCaller cached = activeCallers.get(sessionKey(claims.districtSlug(), claims.callSid()));
        if (cached != null && !cached.callerPhone().isBlank()) {
            return cached.callerPhone();
        }
        String fromFrame = extractCallerPhone(frame);
        if (!fromFrame.isEmpty()) {
            activeCallers.put(sessionKey(claims.districtSlug(), claims.callSid()),
                    new SessionCaller(fromFrame, clock().instant()));
        }
        return fromFrame;
    }

    private static String extractCallerPhone(JsonNode frame) {
        if (frame == null || frame.isMissingNode()) {
            return "";
        }
        String from = frame.path("from").asString("");
        if (from != null && !from.isBlank()) {
            return from.trim();
        }
        String to = frame.path("to").asString("");
        return to == null ? "" : to.trim();
    }

    private void evictExpiredCallers() {
        Instant cutoff = clock().instant().minus(SESSION_RETENTION);
        activeCallers.entrySet().removeIf(entry -> entry.getValue().capturedAt().isBefore(cutoff));
    }

    private static String sessionKey(String districtSlug, String callSid) {
        return districtSlug.trim() + "|" + callSid.trim();
    }

    private TenantDescriptor resolveActiveTenant(String districtSlug) {
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new IllegalStateException("District slug is required for ConversationRelay handling");
        }
        TenantRegistry registry = registrySupplier.get();
        if (registry == null) {
            throw new IllegalStateException("TenantRegistry is not available");
        }
        String normalizedSlug = districtSlug.trim();
        TenantDescriptor tenant = registry.findBySlug(normalizedSlug)
                .orElseThrow(() -> new IllegalStateException("Unknown district: " + normalizedSlug));
        if (!tenant.isActive()) {
            throw new IllegalStateException("District is inactive: " + normalizedSlug);
        }
        return tenant;
    }

    private TenantPoolManager requirePools() {
        TenantPoolManager pools = poolsSupplier.get();
        if (pools == null) {
            throw new IllegalStateException("TenantPoolManager is not available");
        }
        return pools;
    }

    private ContactOptOutService requireOptOutService() {
        ContactOptOutService service = optOutServiceSupplier.get();
        if (service == null) {
            throw new IllegalStateException("ContactOptOutService is not available");
        }
        return service;
    }

    private CommsDeliveryEventService requireEventService() {
        CommsDeliveryEventService service = eventServiceSupplier.get();
        if (service == null) {
            throw new IllegalStateException("CommsDeliveryEventService is not available");
        }
        return service;
    }

    private Clock clock() {
        Clock c = clockSupplier.get();
        return c == null ? Clock.systemUTC() : c;
    }

    private static <T> T runInTenant(TenantDescriptor tenant, Supplier<T> action) {
        try {
            return TenantContext.runAs(tenant, action::get);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Tenant-scoped ConversationRelay operation failed", ex);
        }
    }

    private record SessionCaller(String callerPhone, Instant capturedAt) {}
}
