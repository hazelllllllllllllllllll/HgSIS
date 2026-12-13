package org.hydrogen.domain.roles;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/** Creates and migrates one district database on a test container. */
final class RolesTestDb {

    private RolesTestDb() {}

    /** Creates {@code database}, migrates it through the newest district migration, and returns its data source. */
    static DataSource createMigrated(MSSQLServerContainer container, String database) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                        container.getJdbcUrl(), container.getUsername(), container.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
        String url = "jdbc:sqlserver://" + container.getHost() + ":" + container.getMappedPort(1433)
                + ";databaseName=" + database + ";encrypt=true;trustServerCertificate=true";
        DataSource dataSource = new DriverManagerDataSource(url, container.getUsername(), container.getPassword());
        TenantDescriptor descriptor = new TenantDescriptor(database.toLowerCase().replace('_', '-'),
                "District " + database, Set.of(), url, null, null, null, null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateDistrict(descriptor, dataSource);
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
