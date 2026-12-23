package org.hydrogen.domain.lockers;

import java.time.Clock;
import java.time.ZoneId;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.fees.FeeAccessService;
import org.hydrogen.domain.fees.FeeLedgerService;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring wiring for Lockers and Parking Permits ({@code V087}).
 *
 * <p>Registers live {@link FeesParkingFeeBridge} whenever {@link FeeLedgerService} is present in the
 * application context (checking {@code dbo.district_modules('fees') = 1} at runtime), falling back
 * cleanly to {@link NoOpParkingFeeBridge} when Fees is absent.
 */
@Configuration(proxyBeanMethods = false)
public class LockerParkingDomainConfig {

    @Bean
    LockerParkingAccessService lockerParkingAccessService(StudentScopeService studentScope) {
        return new LockerParkingAccessService(studentScope);
    }

    @Bean
    @ConditionalOnMissingBean(ParkingFeeBridge.class)
    ParkingFeeBridge parkingFeeBridge(
            ObjectProvider<FeeLedgerService> feeLedgerProvider,
            ObjectProvider<FeeAccessService> feeAccessProvider,
            ObjectProvider<AppLockService> locksProvider) {
        FeeLedgerService feeLedger = feeLedgerProvider.getIfAvailable();
        if (feeLedger == null) {
            return new NoOpParkingFeeBridge();
        }
        return new FeesParkingFeeBridge(
                feeLedger,
                feeAccessProvider.getIfAvailable(),
                locksProvider.getIfAvailable(AppLockService::new));
    }

    @Bean
    LockerService lockerService(
            LockerParkingAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            ObjectProvider<PortalAccessService> portalAccessProvider,
            @Value("${hydrogen.district-time-zone:America/Detroit}") String timeZone) {
        ZoneId zone = ZoneId.of(timeZone);
        return new LockerService(
                access,
                locksProvider.getIfAvailable(AppLockService::new),
                portalAccessProvider.getIfAvailable(PortalAccessService::new),
                Clock.system(zone));
    }

    @Bean
    ParkingPermitService parkingPermitService(
            LockerParkingAccessService access,
            ObjectProvider<AppLockService> locksProvider,
            ParkingFeeBridge feeBridge,
            ObjectProvider<PortalAccessService> portalAccessProvider) {
        return new ParkingPermitService(
                access,
                locksProvider.getIfAvailable(AppLockService::new),
                feeBridge,
                portalAccessProvider.getIfAvailable(PortalAccessService::new));
    }
}
