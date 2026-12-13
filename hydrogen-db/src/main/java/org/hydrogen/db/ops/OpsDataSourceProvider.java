package org.hydrogen.db.ops;

import java.util.Objects;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;

/**
 * Where the operational tables (jobs, sessions, live events) live: the district's own database in
 * {@code single} mode, or the separate {@code hydrogen_ops} database in {@code multi} mode.
 *
 * <p>Call {@link #opsDataSource()} each time rather than keeping the result, because in single mode it
 * is the district's pool from {@link TenantPoolManager} and that pool can be replaced.
 */
public final class OpsDataSourceProvider {

    private final Supplier<DataSource> source;

    private OpsDataSourceProvider(Supplier<DataSource> source) {
        this.source = source;
    }

    /** Single mode: the ops tables share the one district's database and its primary pool. */
    public static OpsDataSourceProvider single(TenantPoolManager pools, TenantDescriptor tenant) {
        Objects.requireNonNull(pools, "pools");
        Objects.requireNonNull(tenant, "tenant");
        return new OpsDataSourceProvider(() -> pools.primaryFor(tenant));
    }

    /** Multi mode: a dedicated pool for {@code hydrogen_ops}, owned and closed by the caller. */
    public static OpsDataSourceProvider multi(DataSource opsDataSource) {
        Objects.requireNonNull(opsDataSource, "opsDataSource");
        return new OpsDataSourceProvider(() -> opsDataSource);
    }

    public DataSource opsDataSource() {
        return source.get();
    }
}
