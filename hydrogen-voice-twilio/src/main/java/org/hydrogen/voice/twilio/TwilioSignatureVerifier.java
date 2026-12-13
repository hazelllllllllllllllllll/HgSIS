package org.hydrogen.voice.twilio;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies Twilio {@code X-Twilio-Signature} headers using Twilio's HMAC-SHA1 algorithm
 * with constant-time digest comparison ({@link MessageDigest#isEqual(byte[], byte[])}).
 */
public final class TwilioSignatureVerifier {

    private static final String HMAC_SHA1 = "HmacSHA1";
    private static final String SHA_256 = "SHA-256";

    public boolean verifyFormWebhook(
            String url, Map<String, String> formParams, String signature, String authToken) {
        if (isBlank(url) || isBlank(signature) || isBlank(authToken)) {
            return false;
        }
        String expected = computeFormSignature(url, formParams, authToken);
        return constantTimeEquals(expected, signature);
    }

    public boolean verifyMultiValueFormWebhook(
            String url, Map<String, List<String>> formParams, String signature, String authToken) {
        if (isBlank(url) || isBlank(signature) || isBlank(authToken)) {
            return false;
        }
        String expected = computeMultiValueFormSignature(url, formParams, authToken);
        return constantTimeEquals(expected, signature);
    }

    public boolean verifyGetRequest(String url, String signature, String authToken) {
        return verifyFormWebhook(url, Map.of(), signature, authToken);
    }

    /**
     * Verifies a Twilio JSON / raw-body webhook where Twilio includes {@code bodySHA256=<hex>}
     * in the request URL query string and signs the URL with HMAC-SHA1.
     */
    public boolean verifyBodyWebhook(
            String url, String rawBody, String signature, String authToken) {
        if (isBlank(url) || isBlank(signature) || isBlank(authToken) || rawBody == null) {
            return false;
        }
        String expectedBodyHash = extractQueryParam(url, "bodySHA256");
        if (isBlank(expectedBodyHash)) {
            return false;
        }
        String actualBodyHash = sha256Hex(rawBody);
        if (!constantTimeEquals(actualBodyHash.toLowerCase(), expectedBodyHash.toLowerCase())) {
            return false;
        }
        return verifyGetRequest(url, signature, authToken);
    }

    public String computeFormSignature(
            String url, Map<String, String> formParams, String authToken) {
        StringBuilder payload = new StringBuilder(url == null ? "" : url);
        if (formParams != null && !formParams.isEmpty()) {
            TreeMap<String, String> sorted = new TreeMap<>();
            for (Map.Entry<String, String> entry : formParams.entrySet()) {
                if (entry.getKey() != null) {
                    sorted.put(entry.getKey(), entry.getValue());
                }
            }
            for (Map.Entry<String, String> entry : sorted.entrySet()) {
                payload.append(entry.getKey());
                if (entry.getValue() != null) {
                    payload.append(entry.getValue());
                }
            }
        }
        return hmacSha1Base64(payload.toString(), authToken);
    }

    public String computeMultiValueFormSignature(
            String url, Map<String, List<String>> formParams, String authToken) {
        StringBuilder payload = new StringBuilder(url == null ? "" : url);
        if (formParams != null && !formParams.isEmpty()) {
            TreeMap<String, List<String>> sorted = new TreeMap<>();
            for (Map.Entry<String, List<String>> entry : formParams.entrySet()) {
                if (entry.getKey() != null) {
                    sorted.put(entry.getKey(), entry.getValue());
                }
            }
            for (Map.Entry<String, List<String>> entry : sorted.entrySet()) {
                List<String> values = entry.getValue();
                if (values == null || values.isEmpty()) {
                    payload.append(entry.getKey());
                    continue;
                }
                List<String> sortedValues = new ArrayList<>(values.size());
                for (String v : values) {
                    sortedValues.add(v == null ? "" : v);
                }
                Collections.sort(sortedValues);
                for (String value : sortedValues) {
                    payload.append(entry.getKey()).append(value);
                }
            }
        }
        return hmacSha1Base64(payload.toString(), authToken);
    }

    private static String hmacSha1Base64(String data, String authToken) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA1);
            mac.init(new SecretKeySpec(authToken.getBytes(StandardCharsets.UTF_8), HMAC_SHA1));
            byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Unable to compute HMAC-SHA1 signature", ex);
        }
    }

    private static String sha256Hex(String body) {
        try {
            MessageDigest md = MessageDigest.getInstance(SHA_256);
            return HexFormat.of().formatHex(md.digest(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Unable to compute SHA-256 digest", ex);
        }
    }

    private static String extractQueryParam(String url, String name) {
        try {
            String rawQuery = URI.create(url).getRawQuery();
            if (rawQuery == null || rawQuery.isEmpty()) {
                return null;
            }
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                if (name.equals(key)) {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                }
            }
            return null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
