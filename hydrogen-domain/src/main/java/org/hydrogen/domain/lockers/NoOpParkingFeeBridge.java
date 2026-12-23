package org.hydrogen.domain.lockers;

import java.util.Optional;
import javax.sql.DataSource;

/**
 * Default {@link ParkingFeeBridge} implementation used when the Fees &amp; Student Accounts module
 * is not wired into the application context.
 */
public class NoOpParkingFeeBridge implements ParkingFeeBridge {

    @Override
    public boolean isFeesModuleActive(DataSource ds) {
        return false;
    }

    @Override
    public Optional<PostedParkingFee> postParkingCharge(DataSource ds, ParkingFeeChargeRequest request) {
        return Optional.empty();
    }

    @Override
    public boolean voidUnpaidCharge(DataSource ds, long obligationId, String reason, long actorUserId) {
        return false;
    }
}
