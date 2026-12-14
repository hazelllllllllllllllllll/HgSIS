package org.hydrogen.domain.auth.webauthn;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

/**
 * Binary parser for W3C WebAuthn {@code authenticatorData} structures.
 *
 * <p>Layout: {@code rpIdHash[32] || flags[1] || signCount[4] || [attestedCredentialData] || [extensions]}.
 */
public record AuthenticatorData(
        byte[] rpIdHash,
        int flags,
        long signCount,
        String aaguid,
        byte[] credentialId,
        CosePublicKey cosePublicKey) {

    public static final int FLAG_UP = 0x01;
    public static final int FLAG_UV = 0x04;
    public static final int FLAG_BE = 0x08;
    public static final int FLAG_BS = 0x10;
    public static final int FLAG_AT = 0x40;
    public static final int FLAG_ED = 0x80;

    private static final int MIN_LENGTH = 37;
    private static final int MAX_CREDENTIAL_ID_BYTES = 1023;

    public AuthenticatorData {
        rpIdHash = rpIdHash == null ? new byte[0] : rpIdHash.clone();
        credentialId = credentialId == null ? null : credentialId.clone();
    }

    @Override
    public byte[] rpIdHash() {
        return rpIdHash.clone();
    }

    @Override
    public byte[] credentialId() {
        return credentialId == null ? null : credentialId.clone();
    }

    public boolean userPresent() {
        return (flags & FLAG_UP) != 0;
    }

    public boolean userVerified() {
        return (flags & FLAG_UV) != 0;
    }

    public boolean backupEligible() {
        return (flags & FLAG_BE) != 0;
    }

    public boolean backupState() {
        return (flags & FLAG_BS) != 0;
    }

    public boolean attestedCredentialDataIncluded() {
        return (flags & FLAG_AT) != 0;
    }

    public boolean extensionDataIncluded() {
        return (flags & FLAG_ED) != 0;
    }

    /** Parses raw {@code authenticatorData} bytes and rejects truncated or trailing-byte inputs. */
    public static AuthenticatorData parse(byte[] raw) {
        if (raw == null || raw.length < MIN_LENGTH) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT, "authenticatorData is shorter than 37 bytes");
        }
        byte[] rpIdHash = Arrays.copyOfRange(raw, 0, 32);
        int flags = raw[32] & 0xFF;
        long signCount = ((long) (raw[33] & 0xFF) << 24)
                | ((long) (raw[34] & 0xFF) << 16)
                | ((long) (raw[35] & 0xFF) << 8)
                | (raw[36] & 0xFF);

        int pos = MIN_LENGTH;
        String aaguid = null;
        byte[] credentialId = null;
        CosePublicKey cosePublicKey = null;

        if ((flags & FLAG_AT) != 0) {
            if (raw.length < pos + 18) {
                throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                        "authenticatorData AT flag set but attestedCredentialData is truncated");
            }
            ByteBuffer aaguidBuf = ByteBuffer.wrap(raw, pos, 16);
            aaguid = new UUID(aaguidBuf.getLong(), aaguidBuf.getLong()).toString();
            pos += 16;

            int credIdLen = ((raw[pos] & 0xFF) << 8) | (raw[pos + 1] & 0xFF);
            pos += 2;
            if (credIdLen < 1 || credIdLen > MAX_CREDENTIAL_ID_BYTES) {
                throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                        "WebAuthn credentialId length out of bounds: " + credIdLen);
            }
            if (raw.length < pos + credIdLen + 1) {
                throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                        "authenticatorData credentialId or public key is truncated");
            }
            credentialId = Arrays.copyOfRange(raw, pos, pos + credIdLen);
            pos += credIdLen;

            MinimalCborDecoder.DecodedItem coseItem = MinimalCborDecoder.decodePrefix(raw, pos);
            byte[] rawCoseBytes = Arrays.copyOfRange(raw, pos, coseItem.nextOffset());
            if (rawCoseBytes.length > 2048) {
                throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                        "COSE public key exceeds 2048-byte limit");
            }
            cosePublicKey = CosePublicKey.fromMap(coseItem.value(), rawCoseBytes);
            pos = coseItem.nextOffset();
        }

        if ((flags & FLAG_ED) != 0) {
            if (pos >= raw.length) {
                throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                        "authenticatorData ED flag set but extension CBOR is missing");
            }
            MinimalCborDecoder.DecodedItem extItem = MinimalCborDecoder.decodePrefix(raw, pos);
            if (!(extItem.value() instanceof Map<?, ?>)) {
                throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                        "authenticatorData extensions must be a CBOR map");
            }
            pos = extItem.nextOffset();
        }

        if (pos != raw.length) {
            throw new WebAuthnException(WebAuthnException.Reason.INVALID_FORMAT,
                    "authenticatorData contains unexpected trailing bytes");
        }

        return new AuthenticatorData(rpIdHash, flags, signCount, aaguid, credentialId, cosePublicKey);
    }
}
