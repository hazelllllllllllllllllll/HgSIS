package org.hydrogen.web.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.convert.ConversionService;

class JsonSessionAttributeCodecTest {

    private final JsonSessionAttributeCodec codec = new JsonSessionAttributeCodec();

    @Test
    void attributeBytesAreUtf8JsonNotJavaSerialization() {
        byte[] bytes = codec.serialize("Zoë ☃");

        assertThat(bytes[0]).isEqualTo((byte) '{');
        assertThat(bytes.length > 1 && (bytes[0] & 0xFF) == 0xAC && (bytes[1] & 0xFF) == 0xED).isFalse();
        assertThat(new String(bytes, StandardCharsets.UTF_8))
                .isEqualTo("{\"type\":\"java.lang.String\",\"value\":\"Zoë ☃\"}");
    }

    @Test
    void commonAttributeTypesRoundTrip() {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-13T10:15:30.123456Z");

        assertThat(codec.deserialize(codec.serialize("text"))).isEqualTo("text");
        assertThat(codec.deserialize(codec.serialize(42L))).isEqualTo(42L);
        assertThat(codec.deserialize(codec.serialize(7))).isEqualTo(7);
        assertThat(codec.deserialize(codec.serialize(true))).isEqualTo(true);
        assertThat(codec.deserialize(codec.serialize(id))).isEqualTo(id);
        assertThat(codec.deserialize(codec.serialize(now))).isEqualTo(now);
    }

    @Test
    void aTypeThatWasNotAllowedIsNotWrittenOrRead() {
        assertThatThrownBy(() -> codec.serialize(new java.util.concurrent.atomic.AtomicLong(1)))
                .isInstanceOf(IllegalArgumentException.class);

        byte[] gadget = "{\"type\":\"javax.script.ScriptEngineManager\",\"value\":{}}".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> codec.deserialize(gadget)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anExtraTypeCanBeAllowedExplicitly() {
        JsonSessionAttributeCodec custom = new JsonSessionAttributeCodec(Flash.class);

        assertThat(custom.deserialize(custom.serialize(new Flash("saved")))).isEqualTo(new Flash("saved"));
    }

    @Test
    void theConversionServiceMatchesWhatSpringSessionJdbcAsksFor() {
        ConversionService conversion = codec.asConversionService();

        byte[] bytes = conversion.convert("hello", byte[].class);

        assertThat(bytes).isNotNull();
        assertThat(bytes[0]).isEqualTo((byte) '{');
        assertThat(conversion.convert(bytes, Object.class)).isEqualTo("hello");
    }

    record Flash(String message) {}
}
