package org.hydrogen.web.events;

import java.util.Objects;
import java.util.regex.Pattern;
import org.hydrogen.db.ops.OpsDataSourceProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Publishes a server-sent event to every node that serves a stream for its channel, by inserting a row
 * into {@code dbo.live_events} in the ops database. Streams poll that table, so a node does not need to
 * know which node a client is connected to.
 *
 * <p>Each call is its own statement and commits on its own. Call it after the change it announces has
 * committed, so a client never hears about something it cannot yet read.
 */
@Component
public class LiveEventPublisher {

    static final int MAX_SLUG_LENGTH = 64;
    static final int MAX_CHANNEL_KEY_LENGTH = 256;
    private static final Pattern EVENT_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    private final OpsDataSourceProvider ops;

    public LiveEventPublisher(OpsDataSourceProvider ops) {
        this.ops = Objects.requireNonNull(ops, "ops");
    }

    /**
     * Stores an event on channel {@code districtSlug + ":" + channelSuffix}.
     *
     * @param eventName the SSE {@code event:} name, letters, digits, {@code _ . -}, at most 64
     * @param payloadHtml the event's data; may span several lines
     * @return the event's id, which grows with every event
     * @throws IllegalArgumentException if the slug, channel or event name is blank, too long or unsafe
     */
    public long publish(String districtSlug, String channelSuffix, String eventName, String payloadHtml) {
        String channelKey = channelKey(districtSlug, channelSuffix);
        if (eventName == null || !EVENT_NAME.matcher(eventName).matches()) {
            throw new IllegalArgumentException("eventName must be 1-64 characters from A-Z a-z 0-9 _ . -");
        }
        Objects.requireNonNull(payloadHtml, "payloadHtml");
        return JdbcClient.create(ops.opsDataSource())
                .sql("INSERT INTO dbo.live_events (district_slug, channel_key, event_name, payload_html) "
                        + "OUTPUT INSERTED.id VALUES (?, ?, ?, ?)")
                .params(districtSlug, channelKey, eventName, payloadHtml)
                .query(Long.class)
                .single();
    }

    /** The key a district's channel is stored under; the only place the district prefix is added. */
    static String channelKey(String districtSlug, String channelSuffix) {
        if (districtSlug == null || districtSlug.isBlank() || districtSlug.length() > MAX_SLUG_LENGTH) {
            throw new IllegalArgumentException("districtSlug must be 1-" + MAX_SLUG_LENGTH + " characters");
        }
        if (channelSuffix == null || channelSuffix.isBlank()) {
            throw new IllegalArgumentException("channel must not be blank");
        }
        if (channelSuffix.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("channel must not contain control characters");
        }
        String key = districtSlug + ":" + channelSuffix;
        if (key.length() > MAX_CHANNEL_KEY_LENGTH) {
            throw new IllegalArgumentException("channel is too long: the key may be at most "
                    + MAX_CHANNEL_KEY_LENGTH + " characters including the district");
        }
        return key;
    }
}
