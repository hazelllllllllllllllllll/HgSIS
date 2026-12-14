package org.hydrogen.domain.assets;

import java.util.Optional;
import javax.sql.DataSource;

/**
 * Optional billing bridge seam between Asset damage/loss assessments and the Fees &amp; Student Accounts module.
 *
 * <p>When Fees is absent or disabled, {@link NoOpAssetFeeBridge} supplies the default bean so assessments
 * record {@code fee_sync_status = 'fees_module_inactive'} and remain cleanly trackable inside Assets.
 */
public interface AssetFeeBridge {

    record FeeChargeRequest(
            long assessmentId,
            long studentId,
            long schoolId,
            long schoolYearId,
            String reasonCode,
            String description,
            int amountCents,
            long actorUserId) {}

    record PostedFeeCharge(long externalFeeChargeId, String receiptReference) {}

    boolean isFeesModuleActive(DataSource ds);

    Optional<PostedFeeCharge> postCharge(DataSource ds, FeeChargeRequest request);

    void voidCharge(DataSource ds, long externalFeeChargeId, String reason, long actorUserId);
}
