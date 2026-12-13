package org.hydrogen.voice.twilio;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TwilioSignatureVerifierTest {

    private static final String OFFICIAL_URL = "https://mycompany.com/myapp.php?foo=1&bar=2";
    private static final String OFFICIAL_TOKEN = "12345";
    private static final String OFFICIAL_SIGNATURE = "0/KCTR6DLpKmkAf8muzZqo1nDgQ=";

    private final TwilioSignatureVerifier verifier = new TwilioSignatureVerifier();

    @Test
    void verifiesOfficialTwilioFormWebhookVectorRegardlessOfInsertionOrder() {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("To", "+18005551212");
        params.put("From", "+12349013030");
        params.put("Digits", "1234");
        params.put("Caller", "+12349013030");
        params.put("CallSid", "CA1234567890ABCDE");

        assertThat(verifier.computeFormSignature(OFFICIAL_URL, params, OFFICIAL_TOKEN))
                .isEqualTo(OFFICIAL_SIGNATURE);
        assertThat(verifier.verifyFormWebhook(OFFICIAL_URL, params, OFFICIAL_SIGNATURE, OFFICIAL_TOKEN))
                .isTrue();
    }

    @Test
    void rejectsTamperedParamUrlOrSignature() {
        Map<String, String> params = Map.of(
                "CallSid", "CA1234567890ABCDE",
                "Caller", "+12349013030",
                "Digits", "1234",
                "From", "+12349013030",
                "To", "+18005551212"
        );

        Map<String, String> tamperedParams = Map.of(
                "CallSid", "CA1234567890ABCDE",
                "Caller", "+12349013030",
                "Digits", "9999",
                "From", "+12349013030",
                "To", "+18005551212"
        );

        assertThat(verifier.verifyFormWebhook(OFFICIAL_URL, tamperedParams, OFFICIAL_SIGNATURE, OFFICIAL_TOKEN))
                .isFalse();
        assertThat(verifier.verifyFormWebhook(
                "https://mycompany.com/myapp.php?foo=1&bar=3", params, OFFICIAL_SIGNATURE, OFFICIAL_TOKEN))
                .isFalse();
        assertThat(verifier.verifyFormWebhook(OFFICIAL_URL, params, "bad-signature", OFFICIAL_TOKEN))
                .isFalse();
        assertThat(verifier.verifyFormWebhook(OFFICIAL_URL, params, OFFICIAL_SIGNATURE, "wrong-token"))
                .isFalse();
        assertThat(verifier.verifyFormWebhook("", params, OFFICIAL_SIGNATURE, OFFICIAL_TOKEN)).isFalse();
        assertThat(verifier.verifyFormWebhook(OFFICIAL_URL, params, "", OFFICIAL_TOKEN)).isFalse();
        assertThat(verifier.verifyFormWebhook(OFFICIAL_URL, params, OFFICIAL_SIGNATURE, "")).isFalse();
    }

    @Test
    void verifiesMultiValueFormParamsInSortedValueOrder() {
        Map<String, List<String>> multiParams = Map.of(
                "Event", List.of("completed", "answered", "initiated"),
                "AccountSid", List.of("AC123")
        );
        String url = "https://sis.example.org/webhooks/twilio/status";
        String expected = verifier.computeMultiValueFormSignature(url, multiParams, "secret");

        assertThat(verifier.verifyMultiValueFormWebhook(url, multiParams, expected, "secret")).isTrue();
        assertThat(verifier.verifyMultiValueFormWebhook(
                url,
                Map.of("Event", List.of("completed", "ringing"), "AccountSid", List.of("AC123")),
                expected,
                "secret"))
                .isFalse();
    }

    @Test
    void verifiesGetRequestWithNoBodyOrFormParams() {
        String url = "wss://sis.example.org/webhooks/twilio/conversation-relay?token=abc123";
        String sig = verifier.computeFormSignature(url, Map.of(), "relay-secret");

        assertThat(verifier.verifyGetRequest(url, sig, "relay-secret")).isTrue();
        assertThat(verifier.verifyGetRequest(url + "x", sig, "relay-secret")).isFalse();
    }

    @Test
    void verifiesJsonBodySha256WebhookAndRejectsTamperedBody() throws Exception {
        String body = "{\"type\":\"status\",\"callSid\":\"CA999\"}";
        String bodySha256 = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8)));
        String url = "https://sis.example.org/webhooks/twilio/events?bodySHA256=" + bodySha256;
        String sig = verifier.computeFormSignature(url, Map.of(), "json-secret");

        assertThat(verifier.verifyBodyWebhook(url, body, sig, "json-secret")).isTrue();
        assertThat(verifier.verifyBodyWebhook(url, "{\"type\":\"tampered\"}", sig, "json-secret")).isFalse();
        assertThat(verifier.verifyBodyWebhook(
                "https://sis.example.org/webhooks/twilio/events", body, sig, "json-secret"))
                .isFalse();
    }
}
