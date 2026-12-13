package org.hydrogen.hub.migration;

import java.util.Objects;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.output.MigrateResult;

/**
 * Runs Flyway migrations for the county aggregate database ({@code hydrogen_county}) using a
 * dedicated migration location and history table so the hub remains decoupled from district and ops
 * schemas.
 */
public final class CountyHubMigrator {

    public static final String COUNTY_LOCATION = "classpath:db/migration/county";
    public static final String COUNTY_HISTORY_TABLE = "flyway_county_schema_history";

    /** Builds the Flyway configuration targeting {@code hydrogen_county}. */
    public FluentConfiguration configure(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        return Flyway.configure()
                .dataSource(dataSource)
                .locations(COUNTY_LOCATION)
                .table(COUNTY_HISTORY_TABLE)
                .baselineOnMigrate(true)
                .baselineVersion("0");
    }

    /** Executes pending county aggregate migrations against {@code dataSource}. */
    public MigrateResult migrate(DataSource dataSource) {
        return configure(dataSource).load().migrate();
    }
}
