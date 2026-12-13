package org.hydrogen.worker;

import com.github.kagkarlsson.scheduler.exceptions.SerializationException;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stores db-scheduler task data as UTF-8 JSON instead of Java serialization, so a stored job never
 * depends on a class's binary layout and reading one back cannot instantiate an arbitrary class.
 *
 * <p>Only the class the task was declared with is ever read back. Jackson 3 writes records by their
 * components and writes UTF-8 with no byte-order mark.
 */
public final class JsonTaskSerializer implements Serializer {

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Override
    public byte[] serialize(Object data) {
        if (data == null) {
            return null;
        }
        try {
            return mapper.writeValueAsBytes(data);
        } catch (RuntimeException e) {
            throw new SerializationException("Could not write " + data.getClass().getName() + " as JSON", e);
        }
    }

    @Override
    public <T> T deserialize(Class<T> clazz, byte[] serializedData) {
        if (serializedData == null) {
            return null;
        }
        try {
            return mapper.readValue(serializedData, clazz);
        } catch (RuntimeException e) {
            throw new SerializationException("Could not read " + clazz.getName() + " from JSON", e);
        }
    }
}
