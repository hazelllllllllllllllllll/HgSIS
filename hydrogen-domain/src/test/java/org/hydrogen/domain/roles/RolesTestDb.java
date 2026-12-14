package org.hydrogen.domain.roles;

import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Creates and migrates one isolated district database on {@link SharedSqlServer}. */
final class RolesTestDb {

    private RolesTestDb() {}

    /** Migrates {@code database} through the newest district migration and returns its data source. */
    static DataSource migrate(String database) {
        return migrateTo(database, null);
    }

    /** Migrates {@code database} up to a specific district migration version (for version-pinned golden vectors). */
    static DataSource migrateTo(String database, String targetVersion) {
        String url = SharedSqlServer.jdbcUrl(database);
        DataSource dataSource = SharedSqlServer.dataSource(database);
        TenantDescriptor descriptor = new TenantDescriptor(database.toLowerCase().replace('_', '-'),
                "District " + database, Set.of(), url, null, null, null, null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrictUpTo(descriptor, dataSource, targetVersion);
        return dataSource;
    }

    static JdbcClient jdbc(DataSource dataSource) {
        return JdbcClient.create(dataSource);
    }

    /** One district row, which every school needs; returns its id. */
    static long insertDistrict(JdbcClient jdbc) {
        jdbc.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'test', N'Test District')").update();
        return jdbc.sql("SELECT id FROM dbo.districts WHERE slug = N'test'").query(Long.class).single();
    }
}
