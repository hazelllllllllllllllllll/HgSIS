package org.hydrogen.domain.lockers;

import java.math.BigDecimal;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Optional billing bridge seam between Student Parking Permits ({@code V087}) and the
 * Fees &amp; Student Accounts module ({@code V028}).
 *
 * <p>When Fees is absent or disabled ({@code dbo.district_modules('fees') = 0}), {@link NoOpParkingFeeBridge}
 * or {@link FeesParkingFeeBridge} degrades cleanly so permits record
 * {@code fee_sync_status = 'fees_module_inactive'} without failing permit issuance.
 */
public interface ParkingFeeBridge {

    record ParkingFeeChargeRequest(
            long permitId,
            long studentId,
            long schoolId,
            long schoolYearId,
            Long feeCatalogId,
            BigDecimal amountOverride,
            String permitNumber,
            String description,
            long actorUserId) {}

    record PostedParkingFee(long obligationId, String receiptReference) {}

    boolean isFeesModuleActive(DataSource ds);

    Optional<PostedParkingFee> postParkingCharge(DataSource ds, ParkingFeeChargeRequest request);

    /**
     * Voids an unpaid parking fee obligation when a permit is revoked.
     *
     * @return {@code true} if an unpaid obligation was voided, {@code false} if Fees is inactive,
     *         the obligation was not found, or payments have already been applied.
     */
    boolean voidUnpaidCharge(DataSource ds, long obligationId, String reason, long actorUserId);
}
