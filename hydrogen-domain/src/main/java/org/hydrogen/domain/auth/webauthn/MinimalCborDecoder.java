package org.hydrogen.domain.auth.webauthn;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strict, bounded pure-Java RFC 8949 CBOR decoder for WebAuthn attestation objects, COSE public keys,
 * and optional authenticator data extensions.
 *
 * <p>Fail-closed limits:
 * <ul>
 *   <li>Rejects indefinite-length items (additional info {@code 31}) and unassigned additional info ({@code 28..30}).</li>
 *   <li>Rejects nesting depth &gt; {@value #MAX_DEPTH}.</li>
 *   <li>Rejects arrays or maps with &gt; {@value #MAX_CONTAINER_ENTRIES} entries.</li>
 *   <li>Rejects duplicate map keys.</li>
 *   <li>Rejects byte or text strings &gt; {@value #MAX_STRING_BYTES} bytes.</li>
 *   <li>Rejects malformed UTF-8 in text strings and trailing bytes in {@link #decodeExact(byte[])}.</li>
 * </ul>
 */
public final class MinimalCborDecoder {

    public static final int MAX_DEPTH = 6;
    public static final int MAX_CONTAINER_ENTRIES = 64;
    public static final int MAX_STRING_BYTES = 8_192;

    /** Result of decoding a single CBOR item starting at an offset in a buffer. */
    public record DecodedItem(Object value, int nextOffset) {}

    private final byte[] data;
    private int pos;

    private MinimalCborDecoder(byte[] data, int offset) {
        this.data = data;
        this.pos = offset;
    }

    /** Decodes a complete CBOR buffer and rejects any trailing bytes. */
    public static Object decodeExact(byte[] data) {
        if (data == null || data.length == 0) {
            throw invalid("CBOR payload is empty");
        }
        if (data.length > MAX_STRING_BYTES * 2) {
            throw invalid("CBOR payload exceeds maximum allowed size");
        }
        MinimalCborDecoder decoder = new MinimalCborDecoder(data, 0);
        Object value = decoder.readItem(0);
        if (decoder.pos != data.length) {
            throw invalid("CBOR payload contains trailing bytes");
        }
        return value;
    }

    /** Decodes one CBOR item starting at {@code offset} and returns the item plus the index immediately after it. */
    public static DecodedItem decodePrefix(byte[] data, int offset) {
        if (data == null || offset < 0 || offset >= data.length) {
            throw invalid("CBOR offset out of bounds");
        }
        MinimalCborDecoder decoder = new MinimalCborDecoder(data, offset);
        Object value = decoder.readItem(0);
        return new DecodedItem(value, decoder.pos);
    }

    private Object readItem(int depth) {
        if (depth > MAX_DEPTH) {
            throw invalid("CBOR nesting depth exceeds limit");
        }
        int head = readByte();
        int major = (head >>> 5) & 0x07;
        int additional = head & 0x1F;
        if (additional == 31) {
            throw invalid("Indefinite-length CBOR items are not permitted");
        }
        if (additional >= 28) {
            throw invalid("Unassigned CBOR additional info: " + additional);
        }

        return switch (major) {
            case 0 -> readUnsignedInt(additional);
            case 1 -> readNegativeInt(additional);
            case 2 -> readByteString(additional);
            case 3 -> readTextString(additional);
            case 4 -> readArray(additional, depth);
            case 5 -> readMap(additional, depth);
            case 7 -> readSimpleValue(additional);
            default -> throw invalid("Unsupported CBOR major type: " + major);
        };
    }

    private long readUnsignedInt(int additional) {
        long value = readArgument(additional);
        if (value < 0) {
            throw invalid("CBOR unsigned integer exceeds signed 64-bit range");
        }
        return value;
    }

    private long readNegativeInt(int additional) {
        long arg = readArgument(additional);
        if (arg < 0) {
            throw invalid("CBOR negative integer exceeds signed 64-bit range");
        }
        return -1L - arg;
    }

    private byte[] readByteString(int additional) {
        int len = readBoundedLength(additional, MAX_STRING_BYTES, "CBOR byte string");
        return readBytes(len);
    }

    private String readTextString(int additional) {
        int len = readBoundedLength(additional, MAX_STRING_BYTES, "CBOR text string");
        byte[] raw = readBytes(len);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "CBOR text string is not valid UTF-8", e);
        }
    }

    private List<Object> readArray(int additional, int depth) {
        int count = readBoundedLength(additional, MAX_CONTAINER_ENTRIES, "CBOR array");
        List<Object> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(readItem(depth + 1));
        }
        return Collections.unmodifiableList(list);
    }

    private Map<Object, Object> readMap(int additional, int depth) {
        int count = readBoundedLength(additional, MAX_CONTAINER_ENTRIES, "CBOR map");
        Map<Object, Object> map = new LinkedHashMap<>(count);
        for (int i = 0; i < count; i++) {
            Object key = readItem(depth + 1);
            if (!(key instanceof Long) && !(key instanceof String)) {
                throw invalid("CBOR map key must be integer or text string");
            }
            Object value = readItem(depth + 1);
            if (map.containsKey(key)) {
                throw invalid("CBOR map contains duplicate key: " + key);
            }
            map.put(key, value);
        }
        return Collections.unmodifiableMap(map);
    }

    private Object readSimpleValue(int additional) {
        return switch (additional) {
            case 20 -> Boolean.FALSE;
            case 21 -> Boolean.TRUE;
            case 22 -> null;
            default -> throw invalid("Unsupported CBOR simple or floating-point value: " + additional);
        };
    }

    private int readBoundedLength(int additional, int maxAllowed, String label) {
        long len = readArgument(additional);
        if (len < 0 || len > maxAllowed) {
            throw invalid(label + " length out of bounds: " + len);
        }
        return (int) len;
    }

    private long readArgument(int additional) {
        if (additional < 24) {
            return additional;
        }
        return switch (additional) {
            case 24 -> readByte();
            case 25 -> ((long) readByte() << 8) | readByte();
            case 26 -> ((long) readByte() << 24)
                    | ((long) readByte() << 16)
                    | ((long) readByte() << 8)
                    | readByte();
            case 27 -> ((long) readByte() << 56)
                    | ((long) readByte() << 48)
                    | ((long) readByte() << 40)
                    | ((long) readByte() << 32)
                    | ((long) readByte() << 24)
                    | ((long) readByte() << 16)
                    | ((long) readByte() << 8)
                    | readByte();
            default -> throw invalid("Unsupported CBOR additional info: " + additional);
        };
    }

    private int readByte() {
        if (pos >= data.length) {
            throw invalid("Unexpected end of CBOR payload");
        }
        return data[pos++] & 0xFF;
    }

    private byte[] readBytes(int len) {
        if (len < 0 || pos + len > data.length) {
            throw invalid("Unexpected end of CBOR payload while reading " + len + " bytes");
        }
        byte[] out = new byte[len];
        System.arraycopy(data, pos, out, 0, len);
        pos += len;
        return out;
    }

    private static WebAuthnException invalid(String message) {
        return new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, message);
    }
}
