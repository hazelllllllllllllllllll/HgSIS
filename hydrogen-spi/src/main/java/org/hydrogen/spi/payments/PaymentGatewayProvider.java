package org.hydrogen.spi.payments;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hydrogen.spi.SpiComponent;

/**
 * Shared PCI-free hosted-checkout payment gateway SPI for both Cafeteria meal accounts and Student Fees.
 *
 * <p>Implementations live in dedicated transport adapter modules (never in {@code hydrogen-domain}),
 * accept only decrypted district credentials supplied per call, and NEVER handle raw cardholder PANs,
 * CVVs, or bank routing numbers. All guardian/student payments redirect to the gateway's hosted checkout
 * page and settle asynchronously via signed, replay-checked inbound webhooks.
 */
public interface PaymentGatewayProvider extends SpiComponent {

    String MODULE_CAFETERIA = "cafeteria";
    String MODULE_FEES = "fees";

    String EVENT_CHECKOUT_COMPLETED = "checkout.completed";
    String EVENT_CHECKOUT_EXPIRED = "checkout.expired";
    String EVENT_REFUND_SUCCEEDED = "refund.succeeded";
    String EVENT_DISPUTE_CREATED = "dispute.created";

    /** Stable lowercase adapter identifier, e.g. {@code stripe-checkout}, {@code revtrak-hosted}, {@code efunds-hosted}. */
    String providerKey();

    /** Human-readable provider label shown in district settings. */
    String displayName();

    /** Whether this adapter supports programmatic refunds via {@link #issueRefund}. */
    default boolean supportsRefunds() {
        return true;
    }

    /** Creates a hosted checkout session for one or more student account or fee allocations. */
    CheckoutSession createCheckoutSession(CheckoutRequest request, Map<String, String> decryptedCredentials);

    /** Verifies cryptographic signature and replay tolerance on an inbound webhook request. */
    VerifiedWebhookEvent verifyWebhook(
            Map<String, String> headers,
            byte[] rawBody,
            Map<String, String> decryptedCredentials);

    /** Issues a full or partial refund against a previously settled provider payment reference. */
    RefundResult issueRefund(RefundRequest request, Map<String, String> decryptedCredentials);

    /** Performs a non-mutating credential/connectivity check against the payment provider. */
    ConnectionCheckResult testConnection(Map<String, String> decryptedCredentials);

    /** One line allocation inside a multi-child or multi-obligation checkout cart (exact integer cents). */
    record LineAllocation(
            String targetType,
            long targetId,
            String description,
            int amountCents) {

        public LineAllocation {
            Objects.requireNonNull(targetType, "targetType");
            Objects.requireNonNull(description, "description");
            if (amountCents <= 0) {
                throw new IllegalArgumentException("amountCents must be positive");
            }
        }
    }

    /** Request to open a PCI-free hosted checkout session. */
    record CheckoutRequest(
            String moduleKey,
            String intentUuid,
            String districtSlug,
            long payerUserId,
            String payerEmail,
            String currencyCode,
            List<LineAllocation> allocations,
            int convenienceFeeCents,
            String successReturnUrl,
            String cancelReturnUrl,
            Map<String, String> metadata) {

        public CheckoutRequest {
            Objects.requireNonNull(moduleKey, "moduleKey");
            Objects.requireNonNull(intentUuid, "intentUuid");
            Objects.requireNonNull(districtSlug, "districtSlug");
            Objects.requireNonNull(currencyCode, "currencyCode");
            Objects.requireNonNull(successReturnUrl, "successReturnUrl");
            Objects.requireNonNull(cancelReturnUrl, "cancelReturnUrl");
            allocations = allocations == null ? List.of() : List.copyOf(allocations);
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
            if (allocations.isEmpty()) {
                throw new IllegalArgumentException("At least one allocation is required");
            }
            if (convenienceFeeCents < 0) {
                throw new IllegalArgumentException("convenienceFeeCents must be non-negative");
            }
        }

        public int subtotalCents() {
            int sum = 0;
            for (LineAllocation line : allocations) {
                sum += line.amountCents();
            }
            return sum;
        }

        public int totalChargedCents() {
            return subtotalCents() + convenienceFeeCents;
        }
    }

    /** Hosted checkout URL and provider session handle returned to the caller. */
    record CheckoutSession(
            String providerSessionId,
            String checkoutUrl,
            Instant expiresAt) {

        public CheckoutSession {
            Objects.requireNonNull(providerSessionId, "providerSessionId");
            Objects.requireNonNull(checkoutUrl, "checkoutUrl");
        }
    }

    /** Verified, normalized inbound webhook event ready for idempotent ledger settlement. */
    record VerifiedWebhookEvent(
            String providerEventId,
            String eventType,
            String intentUuid,
            String providerSessionId,
            String providerPaymentRef,
            int amountCents,
            Instant occurredAt,
            String summary) {

        public VerifiedWebhookEvent {
            Objects.requireNonNull(providerEventId, "providerEventId");
            Objects.requireNonNull(eventType, "eventType");
            Objects.requireNonNull(occurredAt, "occurredAt");
        }
    }

    /** Request to refund a settled online payment. */
    record RefundRequest(
            String intentUuid,
            String providerPaymentRef,
            int amountCents,
            String reason) {

        public RefundRequest {
            Objects.requireNonNull(intentUuid, "intentUuid");
            Objects.requireNonNull(providerPaymentRef, "providerPaymentRef");
            if (amountCents <= 0) {
                throw new IllegalArgumentException("Refund amountCents must be positive");
            }
        }
    }

    /** Outcome of a provider refund call. */
    record RefundResult(
            boolean succeeded,
            String providerRefundId,
            String statusMessage) {}

    /** Outcome of a non-mutating provider connection test. */
    record ConnectionCheckResult(
            boolean ok,
            String mode,
            String message) {}
}
