package org.hydrogen.comms;

import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.tenancy.TenantRegistry;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.hydrogen.domain.outreach.ContactOptOutEntry;
import org.hydrogen.domain.outreach.ContactOptOutService;
import org.hydrogen.domain.outreach.OutreachChannel;
import org.hydrogen.voice.twilio.SmsOptOutStore;
import org.springframework.beans.factory.ObjectProvider;

/**
 * District-database-backed {@link SmsOptOutStore} bridging {@code hydrogen-voice-twilio} to
 * {@link ContactOptOutService} ({@code dbo.sms_opt_outs} and {@code dbo.guardians.sms_opted_out_at})
 * without introducing any JDBC or domain dependency inside {@code hydrogen-voice-twilio}.
 *
 * <p>Fails closed with {@link IllegalStateException} whenever a district slug is blank, unknown, or
 * inactive. Logs zero PII.
 */
public class DistrictDatabaseSmsOptOutStore implements SmsOptOutStore {

    private final Supplier<TenantRegistry> registrySupplier;
    private final Supplier<TenantPoolManager> poolsSupplier;
    private final Supplier<ContactOptOutService> optOutServiceSupplier;

    public DistrictDatabaseSmsOptOutStore(
            TenantRegistry registry,
            TenantPoolManager pools,
            ContactOptOutService optOutService) {
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(optOutService, "optOutService");
        this.registrySupplier = () -> registry;
        this.poolsSupplier = () -> pools;
        this.optOutServiceSupplier = () -> optOutService;
    }

    public DistrictDatabaseSmsOptOutStore(
            ObjectProvider<TenantRegistry> registryProvider,
            ObjectProvider<TenantPoolManager> poolsProvider,
            ObjectProvider<ContactOptOutService> optOutServiceProvider) {
        Objects.requireNonNull(registryProvider, "registryProvider");
        Objects.requireNonNull(poolsProvider, "poolsProvider");
        Objects.requireNonNull(optOutServiceProvider, "optOutServiceProvider");
        this.registrySupplier = registryProvider::getIfAvailable;
        this.poolsSupplier = poolsProvider::getIfAvailable;
        this.optOutServiceSupplier = optOutServiceProvider::getIfAvailable;
    }

    @Override
    public void optOut(String districtSlug, String e164Phone, Instant optedOutAt) {
        if (e164Phone == null || e164Phone.isBlank()) {
            throw new IllegalArgumentException("Phone number is required for SMS opt-out");
        }
        TenantDescriptor tenant = resolveActiveTenant(districtSlug);
        DataSource ds = requirePools().primaryFor(tenant);
        ContactOptOutService optOutService = requireOptOutService();
        runInTenant(tenant, () -> {
            ServiceResult<ContactOptOutEntry> result = optOutService.recordOptOut(
                    ds,
                    null,
                    OutreachChannel.SMS,
                    e164Phone,
                    ContactOptOutService.SOURCE_INBOUND_STOP,
                    "STOP");
            if (!result.ok()) {
                throw new IllegalArgumentException("Unable to persist SMS opt-out for district " + tenant.slug());
            }
            return null;
        });
    }

    @Override
    public void optIn(String districtSlug, String e164Phone) {
        if (e164Phone == null || e164Phone.isBlank()) {
            throw new IllegalArgumentException("Phone number is required for SMS opt-in");
        }
        TenantDescriptor tenant = resolveActiveTenant(districtSlug);
        DataSource ds = requirePools().primaryFor(tenant);
        ContactOptOutService optOutService = requireOptOutService();
        runInTenant(tenant, () -> {
            boolean ok = optOutService.processInboundSmsKeyword(ds, e164Phone, "START");
            if (!ok) {
                throw new IllegalArgumentException("Unable to persist SMS START opt-in for district " + tenant.slug());
            }
            return null;
        });
    }

    @Override
    public boolean isOptedOut(String districtSlug, String e164Phone) {
        TenantDescriptor tenant = resolveActiveTenant(districtSlug);
        if (e164Phone == null || e164Phone.isBlank()) {
            return false;
        }
        DataSource ds = requirePools().primaryFor(tenant);
        ContactOptOutService optOutService = requireOptOutService();
        return runInTenant(tenant, () -> optOutService.isOptedOut(ds, OutreachChannel.SMS, e164Phone));
    }

    private TenantDescriptor resolveActiveTenant(String districtSlug) {
        if (districtSlug == null || districtSlug.isBlank()) {
            throw new IllegalStateException("District slug is required for SMS opt-out lookup");
        }
        TenantRegistry registry = registrySupplier.get();
        if (registry == null) {
            throw new IllegalStateException("TenantRegistry is not available");
        }
        String normalizedSlug = districtSlug.trim();
        TenantDescriptor tenant = registry.findBySlug(normalizedSlug)
                .orElseThrow(() -> new IllegalStateException("Unknown district: " + normalizedSlug));
        if (!tenant.isActive()) {
            throw new IllegalStateException("District is inactive: " + normalizedSlug);
        }
        return tenant;
    }

    private TenantPoolManager requirePools() {
        TenantPoolManager pools = poolsSupplier.get();
        if (pools == null) {
            throw new IllegalStateException("TenantPoolManager is not available");
        }
        return pools;
    }

    private ContactOptOutService requireOptOutService() {
        ContactOptOutService service = optOutServiceSupplier.get();
        if (service == null) {
            throw new IllegalStateException("ContactOptOutService is not available");
        }
        return service;
    }

    private static <T> T runInTenant(TenantDescriptor tenant, Supplier<T> action) {
        try {
            return TenantContext.runAs(tenant, action::get);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Tenant-scoped SMS opt-out operation failed", ex);
        }
    }
}
