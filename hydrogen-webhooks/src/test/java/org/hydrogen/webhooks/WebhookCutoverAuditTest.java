package org.hydrogen.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.hydrogen.webhooks.delivery.WebhookCutoverAudit;
import org.hydrogen.webhooks.delivery.WebhookCutoverAudit.Endpoint;
import org.hydrogen.webhooks.delivery.WebhookCutoverAudit.Finding;
import org.hydrogen.webhooks.delivery.WebhookCutoverAudit.FindingKind;
import org.hydrogen.webhooks.delivery.WebhookEgressPolicy;
import org.junit.jupiter.api.Test;

class WebhookCutoverAuditTest {

    @Test
    void flagsNon443NonHttpsAndMalformedEndpointsAndClearsExplicitlyAllowedPorts() {
        List<Endpoint> legacy = List.of(
                new Endpoint("ep-ok", "https://hooks.vendor.example/events"),
                new Endpoint("ep-443", "https://hooks.vendor.example:443/events"),
                new Endpoint("ep-8443", "https://hooks.vendor.example:8443/events"),
                new Endpoint("ep-http", "http://hooks.vendor.example/events"),
                new Endpoint("ep-auth", "https://user:pass@hooks.vendor.example/events"),
                new Endpoint("ep-bad", "not a url"));

        List<Finding> findings = WebhookCutoverAudit.production().audit(legacy);

        assertThat(findings).extracting(Finding::endpointId, Finding::kind)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("ep-8443", FindingKind.NON_443_PORT),
                        org.assertj.core.groups.Tuple.tuple("ep-http", FindingKind.SCHEME_NOT_HTTPS),
                        org.assertj.core.groups.Tuple.tuple("ep-auth", FindingKind.USERINFO_OR_FRAGMENT),
                        org.assertj.core.groups.Tuple.tuple("ep-bad", FindingKind.MALFORMED_URL));
        assertThat(findings.getFirst().port()).isEqualTo(8443);
        assertThat(findings.getFirst().guidance()).contains("withAllowedPort(8443)");

        // Once port 8443 is explicitly permitted on the policy, ep-8443 is cleared cleanly.
        WebhookCutoverAudit with8443 = new WebhookCutoverAudit(WebhookEgressPolicy.production().withAllowedPort(8443));
        assertThat(with8443.audit(List.of(new Endpoint("ep-8443", "https://hooks.vendor.example:8443/events"))))
                .isEmpty();
    }
}
