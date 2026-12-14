package org.hydrogen.domain.outreach.provider;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Constant-time Twilio {@code X-Twilio-Signature} HMAC-SHA1 verifier in {@code hydrogen-domain}
 * (zero dependency on {@code hydrogen-voice-twilio}).
 *
 * <p>Implements Twilio's exact webhook signing algorithm: concatenate the full request URL with
 * form parameters sorted lexicographically by key ({@code key + value}), compute HMAC-SHA1 with
 * the district's Twilio Auth Token, Base64-encode the digest, and compare via
 * {@link MessageDigest#isEqual(byte[], byte[])}. Always fails closed on missing or blank inputs.
 */
public class TwilioWebhookSignatureVerifier {

    private static final String HMAC_SHA1 = "HmacSHA1";

    public boolean verify(
            String url, Map<String, String> formParams, String signatureHeader, String authToken) {
        if (isBlank(url) || isBlank(signatureHeader) || isBlank(authToken)) {
            return false;
        }
        String expected = computeSignature(url, formParams, authToken);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signatureHeader.trim().getBytes(StandardCharsets.UTF_8));
    }

    public boolean verifyMultiValue(
            String url, Map<String, List<String>> formParams, String signatureHeader, String authToken) {
        if (isBlank(url) || isBlank(signatureHeader) || isBlank(authToken)) {
            return false;
        }
        String expected = computeMultiValueSignature(url, formParams, authToken);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signatureHeader.trim().getBytes(StandardCharsets.UTF_8));
    }

    public String computeSignature(String url, Map<String, String> formParams, String authToken) {
        StringBuilder payload = new StringBuilder(url == null ? "" : url);
        if (formParams != null && !formParams.isEmpty()) {
            TreeMap<String, String> sorted = new TreeMap<>();
            for (Map.Entry<String, String> entry : formParams.entrySet()) {
                if (entry.getKey() != null) {
                    sorted.put(entry.getKey(), entry.getValue() == null ? "" : entry.getValue());
                }
            }
            for (Map.Entry<String, String> entry : sorted.entrySet()) {
                payload.append(entry.getKey()).append(entry.getValue());
            }
        }
        return hmacSha1Base64(payload.toString(), authToken);
    }

    public String computeMultiValueSignature(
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

    private static String hmacSha1Base64(String payload, String authToken) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA1);
            mac.init(new SecretKeySpec(authToken.getBytes(StandardCharsets.UTF_8), HMAC_SHA1));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to compute HMAC-SHA1 signature", e);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
