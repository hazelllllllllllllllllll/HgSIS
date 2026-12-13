package org.hydrogen.core.tenant;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * The district the current request or job is working for.
 *
 * <p>The binding lasts exactly as long as the action passed to {@link #runAs}, is removed when the
 * action returns or throws, and cannot be changed in between: there is no setter. It lives in a
 * {@link ScopedValue}, so it is visible only on the thread that called {@code runAs}; a thread started
 * inside the action does not inherit it and must call {@code runAs} itself.
 */
public final class TenantContext {

    private static final ScopedValue<TenantDescriptor> CURRENT = ScopedValue.newInstance();

    private TenantContext() {}

    /**
     * Runs {@code action} with {@code tenant} bound and returns its result. Any exception the action
     * throws propagates unchanged.
     *
     * <p>Calling this again for the same slug while bound is allowed and keeps the existing binding.
     *
     * @throws TenantSwitchProhibitedException if a different district is already bound
     */
    public static <T> T runAs(TenantDescriptor tenant, Callable<T> action) throws Exception {
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(action, "action");
        if (CURRENT.isBound()) {
            TenantDescriptor bound = CURRENT.get();
            if (!bound.slug().equals(tenant.slug())) {
                throw new TenantSwitchProhibitedException(bound.slug(), tenant.slug());
            }
            return action.call();
        }
        return ScopedValue.where(CURRENT, tenant).call(action::call);
    }

    public static Optional<TenantDescriptor> current() {
        return CURRENT.isBound() ? Optional.of(CURRENT.get()) : Optional.empty();
    }

    /** @throws IllegalStateException if no tenant is bound */
    public static TenantDescriptor requireCurrent() {
        if (!CURRENT.isBound()) {
            throw new IllegalStateException("No tenant is bound; call TenantContext.runAs first");
        }
        return CURRENT.get();
    }
}
