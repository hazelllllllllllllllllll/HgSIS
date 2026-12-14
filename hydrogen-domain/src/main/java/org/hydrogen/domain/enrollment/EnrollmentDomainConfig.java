package org.hydrogen.domain.enrollment;

import org.hydrogen.core.state.StateCompliancePack;
import org.hydrogen.core.state.StateCompliancePacks;
import org.hydrogen.db.lock.AppLockService;
import org.hydrogen.domain.assets.AssetWithdrawalGuardService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the enrollment services. The state's rules come from the {@link StateCompliancePack} for
 * {@code hydrogen.state-code} (Michigan, {@code MI}, unless set): core code never names a state.
 *
 * <p>The state pack and the application lock are kept inside this class on purpose, not published as
 * beans, so this configuration cannot clash with another module that defines its own.
 */
@Configuration(proxyBeanMethods = false)
public class EnrollmentDomainConfig {

    private final StateCompliancePack pack;
    private final AppLockService locks = new AppLockService();

    public EnrollmentDomainConfig(@Value("${hydrogen.state-code:MI}") String stateCode) {
        this.pack = StateCompliancePacks.find(stateCode)
                .orElseThrow(() -> new IllegalStateException("No state compliance pack is installed for state code '"
                        + stateCode + "'. Set hydrogen.state-code to one that is."));
    }

    @Bean
    EnrollmentService enrollmentService(ObjectProvider<AssetWithdrawalGuardService> assetGuardProvider) {
        return new EnrollmentService(pack, locks, assetGuardProvider.getIfAvailable());
    }

    @Bean
    StudentService studentService(EnrollmentService enrollments) {
        return new StudentService(pack, locks, enrollments);
    }

    @Bean
    SchoolDirectory schoolDirectory() {
        return new SchoolDirectory();
    }

    @Bean
    GuardianService guardianService() {
        return new GuardianService();
    }

    @Bean
    HouseholdService householdService() {
        return new HouseholdService();
    }

    @Bean
    RecordHistoryService recordHistoryService() {
        return new RecordHistoryService();
    }

    @Bean
    StudentSearchService studentSearchService() {
        return new StudentSearchService();
    }

    @Bean
    QuickJumpService quickJumpService(StudentSearchService search) {
        return new QuickJumpService(search);
    }

    @Bean
    EdlinkOneWayImporter edlinkOneWayImporter(EnrollmentService enrollments) {
        return new EdlinkOneWayImporter(pack, locks, enrollments);
    }
}
