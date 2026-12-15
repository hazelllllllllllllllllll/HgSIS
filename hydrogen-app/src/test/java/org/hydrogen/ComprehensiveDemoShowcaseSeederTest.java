package org.hydrogen;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;
import org.hydrogen.db.test.SharedSqlServer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Verifies the full-district {@code richShowcase} seeding pipeline ({@link DevSeedRunner} +
 * {@link RichModuleDemoSeeder} + {@link org.hydrogen.showcase.ShowcaseCoreAcademicsSeeder} +
 * {@link org.hydrogen.showcase.ShowcaseOperationsSeeder}) against live SQL Server, including
 * strict idempotency on a second run.
 */
class ComprehensiveDemoShowcaseSeederTest {

    @Test
    void richShowcaseSeedsEveryModuleAndSecondRunIsIdempotent() throws Exception {
        String prefix = "sc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8) + "_";
        String serverUrl = SharedSqlServer.serverJdbcUrl();
        String user = SharedSqlServer.username();
        String pass = SharedSqlServer.password();

        try (DevSeedRunner runner = new DevSeedRunner(serverUrl, user, pass, 0, prefix, true)) {
            // Run 1: fresh migration + full District A showcase seed
            runner.seed();

            DriverManagerDataSource dsA = new DriverManagerDataSource(
                    SharedSqlServer.jdbcUrl(prefix + "district_a"), user, pass);
            JdbcClient db = JdbcClient.create(dsA);

            long students = count(db, "dbo.students");
            long staffProfiles = count(db, "dbo.staff_profiles");
            long sections = count(db, "dbo.sections");
            long gradeScores = count(db, "dbo.gradebook_scores");
            long subAssignments = count(db, "dbo.substitute_assignments");
            long transportRoutes = count(db, "dbo.transport_routes");
            long cafeteriaSales = count(db, "dbo.cafeteria_pos_sales");
            long feeObligations = count(db, "dbo.fee_student_obligations");
            long healthVisits = count(db, "dbo.health_clinic_visits");
            long assets = count(db, "dbo.assets");
            long supportPlans = count(db, "dbo.support_plans");
            long stabilityCases = count(db, "dbo.student_stability_cases");
            long visitors = count(db, "dbo.visitor_entries");
            long commsEvents = count(db, "dbo.comms_delivery_events");

            assertThat(students).isGreaterThanOrEqualTo(103);
            assertThat(staffProfiles).isGreaterThanOrEqualTo(20);
            assertThat(sections).isGreaterThanOrEqualTo(20);
            assertThat(gradeScores).isGreaterThanOrEqualTo(500);
            assertThat(subAssignments).isGreaterThanOrEqualTo(9);
            assertThat(transportRoutes).isGreaterThanOrEqualTo(5);
            assertThat(cafeteriaSales).isGreaterThanOrEqualTo(30);
            assertThat(feeObligations).isGreaterThanOrEqualTo(50);
            assertThat(healthVisits).isGreaterThanOrEqualTo(18);
            assertThat(assets).isGreaterThanOrEqualTo(75);
            assertThat(supportPlans).isGreaterThanOrEqualTo(12);
            assertThat(stabilityCases).isGreaterThanOrEqualTo(3);
            assertThat(visitors).isGreaterThanOrEqualTo(6);
            assertThat(commsEvents).isGreaterThanOrEqualTo(18);

            // Run 2: strict idempotency — zero duplicate keys or append-only trigger errors
            runner.seed();

            assertThat(count(db, "dbo.students")).isEqualTo(students);
            assertThat(count(db, "dbo.staff_profiles")).isEqualTo(staffProfiles);
            assertThat(count(db, "dbo.substitute_assignments")).isEqualTo(subAssignments);
            assertThat(count(db, "dbo.cafeteria_pos_sales")).isEqualTo(cafeteriaSales);
            assertThat(count(db, "dbo.assets")).isEqualTo(assets);
            assertThat(count(db, "dbo.student_stability_cases")).isEqualTo(stabilityCases);
            assertThat(count(db, "dbo.comms_delivery_events")).isEqualTo(commsEvents);
        } finally {
            dropDatabasesQuietly(prefix + "hydrogen_control", prefix + "hydrogen_ops",
                    prefix + "district_a", prefix + "district_b");
        }
    }

    private static long count(JdbcClient db, String table) {
        return db.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    private static void dropDatabasesQuietly(String... names) {
        for (String name : names) {
            SharedSqlServer.dropDatabaseQuietly(name);
        }
    }
}
