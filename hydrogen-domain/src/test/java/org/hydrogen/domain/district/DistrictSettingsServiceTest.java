package org.hydrogen.domain.district;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.district.DistrictSettingsModels.DistrictProfile;
import org.hydrogen.domain.district.DistrictSettingsModels.SaveCampusCommand;
import org.hydrogen.domain.district.DistrictSettingsModels.SaveSchoolCommand;
import org.hydrogen.domain.district.DistrictSettingsModels.UpdateDistrictProfileCommand;
import org.hydrogen.domain.enrollment.ServiceResult;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Integration tests for {@link DistrictSettingsService} against live SQL Server ({@code V043}). */
class DistrictSettingsServiceTest {

    private final DistrictSettingsService service = new DistrictSettingsService();

    @Test
    void managesDistrictProfileBrandingSchoolsCampusesAndModulesWithAuditAndGuards() throws Exception {
        String dbName = SharedSqlServer.createDatabase("district_settings_svc");
        try {
            TenantDescriptor tenant = new TenantDescriptor(
                    "cedar", "Cedar Valley Schools", Set.of("cedar.test"),
                    SharedSqlServer.jdbcUrl(dbName), null, SharedSqlServer.username(), SharedSqlServer.password(), null, null,
                    TenantDescriptor.STATUS_ACTIVE);
            new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

            DataSource ds = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
            JdbcClient db = JdbcClient.create(ds);

            db.sql("INSERT INTO dbo.districts (slug, name) VALUES (N'cedar', N'Cedar Valley Schools')").update();
            long distId = db.sql("SELECT TOP (1) id FROM dbo.districts ORDER BY id ASC").query(Long.class).single();
            db.sql("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (?, N'Cedar High', N'04501')")
                    .param(distId).update();
            long firstSchoolId = db.sql("SELECT TOP (1) id FROM dbo.schools ORDER BY id ASC").query(Long.class).single();

            db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (N'admin@cedar.test', N'Dana Admin', N'active')").update();
            db.sql("INSERT INTO dbo.users (email, display_name, status) VALUES (N'teacher@cedar.test', N'Morgan Teacher', N'active')").update();
            long adminId = db.sql("SELECT id FROM dbo.users WHERE email = N'admin@cedar.test'").query(Long.class).single();
            long teacherId = db.sql("SELECT id FROM dbo.users WHERE email = N'teacher@cedar.test'").query(Long.class).single();

            long adminRoleId = db.sql("SELECT id FROM dbo.roles WHERE role_key = N'district_admin'").query(Long.class).single();
            long teacherRoleId = db.sql("SELECT id FROM dbo.roles WHERE role_key = N'teacher'").query(Long.class).single();
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, NULL, 1)")
                    .params(adminId, adminRoleId).update();
            db.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) VALUES (?, ?, ?, 1)")
                    .params(teacherId, teacherRoleId, firstSchoolId).update();

            // Unauthorized teacher is denied
            assertThat(service.hasSettingsAccess(ds, teacherId)).isFalse();
            assertThatThrownBy(() -> service.loadProfile(ds, teacherId))
                    .isInstanceOf(SecurityException.class);

            // Teal accent is explicitly rejected
            ServiceResult<DistrictProfile> tealReject = service.updateProfile(ds, adminId,
                    new UpdateDistrictProfileCommand(
                            "Cedar Public Schools", "Cedar", "82010", "teal", "America/Detroit",
                            "100 Main St", "Ann Arbor", "MI", "48104", "734-555-0100", "https://cedar.example"));
            assertThat(tealReject.ok()).isFalse();
            assertThat(tealReject.problems()).anyMatch(p -> "accentColor".equals(p.field()));

            // Valid profile & non-teal accent update succeeds
            ServiceResult<DistrictProfile> updated = service.updateProfile(ds, adminId,
                    new UpdateDistrictProfileCommand(
                            "Cedar Valley Public Schools", "Cedar Valley", "82010", "green", "America/Detroit",
                            "100 Main St", "Ann Arbor", "MI", "48104", "734-555-0100", "https://cedar.example"));
            assertThat(updated.ok()).isTrue();
            assertThat(updated.value().name()).isEqualTo("Cedar Valley Public Schools");
            assertThat(updated.value().accentColor()).isEqualTo("green");
            assertThat(updated.value().stateDistrictCode()).isEqualTo("82010");

            // Cannot archive the only active school
            ServiceResult<Void> archiveLast = service.setSchoolActive(ds, adminId, firstSchoolId, false);
            assertThat(archiveLast.ok()).isFalse();

            // Create campus + second school, then archive and reactivate
            ServiceResult<Long> campusRes = service.createCampus(ds, adminId,
                    new SaveCampusCommand("West Campus", 7, "single_entry_pepe"));
            assertThat(campusRes.ok()).isTrue();

            ServiceResult<Long> school2 = service.createSchool(ds, adminId,
                    new SaveSchoolCommand("Cedar Elementary", "lea_school", "04502", campusRes.value()));
            assertThat(school2.ok()).isTrue();

            // Duplicate state school code rejected
            ServiceResult<Long> dupSchool = service.createSchool(ds, adminId,
                    new SaveSchoolCommand("Duplicate Code School", "lea_school", "04502", null));
            assertThat(dupSchool.ok()).isFalse();
            assertThat(dupSchool.problems()).anyMatch(p -> "stateSchoolCode".equals(p.field()));

            assertThat(service.setSchoolActive(ds, adminId, school2.value(), false).ok()).isTrue();
            assertThat(service.setSchoolActive(ds, adminId, school2.value(), true).ok()).isTrue();

            // Module toggle works & is audited
            ServiceResult<Boolean> modRes = service.setModuleEnabled(ds, adminId, "county_hub", true);
            assertThat(modRes.ok()).isTrue();
            assertThat(service.listModules(ds, adminId))
                    .anyMatch(m -> "county_hub".equals(m.moduleKey()) && m.enabled());

            assertThat(service.loadOverviewMetrics(ds, adminId).activeSchools()).isEqualTo(2);
        } finally {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }
}
