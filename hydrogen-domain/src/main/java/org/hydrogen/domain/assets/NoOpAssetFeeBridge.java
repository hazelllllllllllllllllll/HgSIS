package org.hydrogen.domain.assets;

import java.util.Optional;
import javax.sql.DataSource;

/**
 * Default {@link AssetFeeBridge} implementation used when the Fees &amp; Student Accounts module is not
 * installed or not enabled. Leaves {@code dbo.asset_damage_assessments.fee_sync_status = 'fees_module_inactive'}.
 */
public class NoOpAssetFeeBridge implements AssetFeeBridge {

    @Override
    public boolean isFeesModuleActive(DataSource ds) {
        return false;
    }

    @Override
    public Optional<PostedFeeCharge> postCharge(DataSource ds, FeeChargeRequest request) {
        return Optional.empty();
    }

    @Override
    public void voidCharge(DataSource ds, long externalFeeChargeId, String reason, long actorUserId) {
        // Intentional no-op when Fees module is inactive.
    }
}
