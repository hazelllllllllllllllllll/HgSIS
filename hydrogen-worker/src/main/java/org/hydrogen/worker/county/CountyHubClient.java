package org.hydrogen.worker.county;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import org.hydrogen.webhooks.delivery.WebhookSigner;

/**
 * Pluggable transport client for publishing signed, aggregate-only, PII-free district snapshots to
 * {@code hydrogen-hub}.
 */
@FunctionalInterface
public interface CountyHubClient {

    void publish(SignedCountySnapshot snapshot);

    /** HTTP POST implementation sending signed JSON to a configured County Hub ingestion URL. */
    final class HttpCountyHubClient implements CountyHubClient {

        public static final String HEADER_DISTRICT = "X-Hydrogen-District";

        private final URI endpointUri;
        private final HttpClient httpClient;
        private final Duration timeout;

        public HttpCountyHubClient(URI endpointUri) {
            this(endpointUri, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), Duration.ofSeconds(15));
        }

        public HttpCountyHubClient(URI endpointUri, HttpClient httpClient, Duration timeout) {
            this.endpointUri = Objects.requireNonNull(endpointUri, "endpointUri");
            this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
            this.timeout = Objects.requireNonNull(timeout, "timeout");
        }

        @Override
        public void publish(SignedCountySnapshot snapshot) {
            Objects.requireNonNull(snapshot, "snapshot");
            HttpRequest request = HttpRequest.newBuilder(endpointUri)
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header(HEADER_DISTRICT, snapshot.districtSlug())
                    .header(WebhookSigner.HEADER_TIMESTAMP, snapshot.timestampHeader())
                    .header(WebhookSigner.HEADER_SIGNATURE, snapshot.signatureHeader())
                    .POST(HttpRequest.BodyPublishers.ofString(snapshot.payloadJson()))
                    .build();
            try {
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new IllegalStateException(
                            "County Hub rejected snapshot for " + snapshot.districtSlug()
                                    + " with HTTP " + response.statusCode());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted publishing County Hub snapshot", e);
            } catch (IOException e) {
                throw new IllegalStateException("Failed publishing County Hub snapshot to " + endpointUri, e);
            }
        }
    }
}
