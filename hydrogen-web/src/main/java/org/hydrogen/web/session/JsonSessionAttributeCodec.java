package org.hydrogen.web.session;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.time.Instant;
import org.springframework.core.convert.ConversionService;
import org.springframework.core.convert.support.GenericConversionService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes HTTP session attributes to {@code dbo.spring_session_attributes.attribute_bytes} as UTF-8 JSON
 * instead of Java serialization, so a session row never holds a serialized object graph.
 *
 * <p>Each attribute is stored as {@code {"type":"<class name>","value":<json>}}. Only classes on the
 * allow-list can be written or read back: String, Boolean, Integer, Long, Double, UUID and Instant, plus
 * any passed to the constructor. A stored {@code type} that is not on the list is refused, so crafted
 * session bytes cannot make the server build an arbitrary class.
 *
 * <p>{@link #asConversionService()} is what Spring Session JDBC asks for: register it as the bean
 * {@code springSessionConversionService}.
 */
public final class JsonSessionAttributeCodec {

    private static final Class<?>[] DEFAULT_TYPES = {
        String.class, Boolean.class, Integer.class, Long.class, Double.class, UUID.class, Instant.class
    };

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Map<String, Class<?>> allowed = new HashMap<>();

    public JsonSessionAttributeCodec(Class<?>... additionalTypes) {
        for (Class<?> type : DEFAULT_TYPES) {
            allowed.put(type.getName(), type);
        }
        for (Class<?> type : additionalTypes) {
            allowed.put(type.getName(), type);
        }
    }

    public byte[] serialize(Object value) {
        if (value == null) {
            throw new IllegalArgumentException("A session attribute value cannot be null");
        }
        String type = value.getClass().getName();
        if (allowed.get(type) != value.getClass()) {
            throw new IllegalArgumentException("Session attribute type " + type + " is not allowed in a session");
        }
        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("type", type);
        envelope.set("value", mapper.valueToTree(value));
        return mapper.writeValueAsBytes(envelope);
    }

    public Object deserialize(byte[] bytes) {
        JsonNode envelope = mapper.readTree(bytes);
        JsonNode typeNode = envelope.get("type");
        JsonNode valueNode = envelope.get("value");
        if (typeNode == null || !typeNode.isString() || valueNode == null) {
            throw new IllegalArgumentException("Session attribute bytes are not a {type, value} envelope");
        }
        Class<?> type = allowed.get(typeNode.asString());
        if (type == null) {
            throw new IllegalArgumentException(
                    "Session attribute type " + typeNode.asString() + " is not allowed in a session");
        }
        return mapper.treeToValue(valueNode, type);
    }

    /** Object to bytes and bytes to Object, which is how Spring Session JDBC converts attributes. */
    public ConversionService asConversionService() {
        GenericConversionService conversion = new GenericConversionService();
        conversion.addConverter(Object.class, byte[].class, this::serialize);
        conversion.addConverter(byte[].class, Object.class, this::deserialize);
        return conversion;
    }
}
