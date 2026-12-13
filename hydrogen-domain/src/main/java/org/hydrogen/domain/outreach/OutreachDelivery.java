package org.hydrogen.domain.outreach;

import java.time.Instant;

/**
 * A persisted {@code dbo.outreach_deliveries} row with resolved student and guardian names for per-recipient
 * delivery and suppression audit.
 */
public record OutreachDelivery(
        long id,
        long broadcastId,
        Long studentId,
        String studentName,
        Long guardianId,
        String guardianName,
        OutreachChannel channel,
        String destination,
        String status,
        String providerMessageId,
        int attemptCount,
        String errorCode,
        Instant sentAt,
        Instant updatedAt) {

    /**
     * Human- and machine-auditable outcome distinguishing carrier SMS {@code STOP} suppression on emergency
     * broadcasts ({@code suppressed_carrier_stop}) from routine opt-out suppression.
     */
    public String auditOutcome() {
        if (OutreachComplianceGuard.CODE_SUPPRESSED_CARRIER_STOP.equals(errorCode)) {
            return OutreachComplianceGuard.CODE_SUPPRESSED_CARRIER_STOP;
        }
        return status;
    }

    public boolean isCarrierStopSuppressed() {
        return OutreachComplianceGuard.CODE_SUPPRESSED_CARRIER_STOP.equals(errorCode);
    }
}
