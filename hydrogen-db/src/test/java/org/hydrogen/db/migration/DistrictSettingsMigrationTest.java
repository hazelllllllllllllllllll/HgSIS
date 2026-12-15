package org.hydrogen.db.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Verifies {@code V043__district_settings_and_branding.sql} columns, teal-lock CHECK, and audit triggers. */
class DistrictSettingsMigrationTest {

    @Test
    void v043AddsBrandingColumnsEnforcesNonTealCheckAndAuditsChanges() throws Exception {
        String dbName = SharedSqlServer.createDatabase("v043_district_settings");
        try {
            TenantDescriptor tenant = new TenantDescriptor(
                    "oakridge", "Oakridge Public Schools", Set.of("oakridge.test"),
                    SharedSqlServer.jdbcUrl(dbName), null, SharedSqlServer.username(), SharedSqlServer.password(), null, null,
                    TenantDescriptor.STATUS_ACTIVE);
            new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

            DataSource ds = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
            JdbcClient db = JdbcClient.create(ds);

            db.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'oakridge', N'Oakridge Public Schools')").update();
            long districtId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();

            // Defaults on V043 expand-only columns
            String defaultAccent = db.sql("SELECT accent_color FROM dbo.districts WHERE id = ?")
                    .param(districtId).query(String.class).single();
            String defaultTz = db.sql("SELECT time_zone FROM dbo.districts WHERE id = ?")
                    .param(districtId).query(String.class).single();
            assertThat(defaultAccent).isEqualTo("blue");
            assertThat(defaultTz).isEqualTo("America/Detroit");

            // Teal is strictly rejected by ck_districts_accent_color
            assertThatThrownBy(() -> db.sql("UPDATE dbo.districts SET accent_color = N'teal' WHERE id = ?")
                    .param(districtId).update())
                    .hasRootCauseInstanceOf(SQLException.class);

            // Create an actor user & verify record_changes audit triggers on districts, schools, campuses, district_modules
            db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (N'admin@oak.test', N'Admin', N'active')")
                    .update();
            long actorId = db.sql("SELECT id FROM dbo.users WHERE email = N'admin@oak.test'").query(Long.class).single();

            new ActorContextConnection(ds).runAs(actorId, conn -> {
                try (var ps = conn.prepareStatement(
                        "UPDATE dbo.districts SET name = N'Oakridge Schools', accent_color = N'indigo' WHERE id = ?")) {
                    ps.setLong(1, districtId);
                    ps.executeUpdate();
                }
                try (var ps = conn.prepareStatement(
                        "INSERT INTO dbo.campuses (district_id, name, passing_minutes) VALUES (?, N'North Campus', 6)")) {
                    ps.setLong(1, districtId);
                    ps.executeUpdate();
                }
                try (var ps = conn.prepareStatement(
                        "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Oakridge HS', N'01234')")) {
                    ps.setLong(1, districtId);
                    ps.executeUpdate();
                }
                try (var ps = conn.prepareStatement(
                        "UPDATE dbo.district_modules SET enabled = 1, updated_by_user_id = ? WHERE module_key = N'ai_assistant'")) {
                    ps.setLong(1, actorId);
                    ps.executeUpdate();
                }
            });

            Long distAudits = db.sql("""
                            SELECT COUNT(*) FROM dbo.record_changes
                            WHERE table_name = N'districts' AND operation = 'UPDATE' AND actor_user_id = ?
                              AND column_name IN (N'name', N'accent_color')
                            """).param(actorId).query(Long.class).single();
            Long schoolAudits = db.sql("""
                            SELECT COUNT(*) FROM dbo.record_changes
                            WHERE table_name = N'schools' AND operation = 'INSERT' AND actor_user_id = ?
                            """).param(actorId).query(Long.class).single();
            Long campusAudits = db.sql("""
                            SELECT COUNT(*) FROM dbo.record_changes
                            WHERE table_name = N'campuses' AND operation = 'INSERT' AND actor_user_id = ?
                            """).param(actorId).query(Long.class).single();
            Long modAudits = db.sql("""
                            SELECT COUNT(*) FROM dbo.record_changes
                            WHERE table_name = N'district_modules' AND operation = 'UPDATE'
                              AND column_name = N'ai_assistant' AND actor_user_id = ?
                            """).param(actorId).query(Long.class).single();

            assertThat(distAudits).isEqualTo(2L);
            assertThat(schoolAudits).isGreaterThanOrEqualTo(1L);
            assertThat(campusAudits).isGreaterThanOrEqualTo(1L);
            assertThat(modAudits).isEqualTo(1L);
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }
}
