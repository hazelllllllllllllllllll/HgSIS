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

            assertThat(students).isGreaterThanOrEqualTo(1050);
            assertThat(count(db, "dbo.schools WHERE active = 1")).isGreaterThanOrEqualTo(9);
            assertThat(count(db, "dbo.campuses")).isGreaterThanOrEqualTo(3);
            assertThat(count(db, "dbo.schools WHERE campus_id IS NOT NULL")).isGreaterThanOrEqualTo(7);
            assertThat(count(db, "dbo.schools WHERE lms_enabled = 1")).isGreaterThanOrEqualTo(4);
            assertThat(count(db, "dbo.schools WHERE lms_enabled = 0")).isGreaterThanOrEqualTo(5);
            assertThat(staffProfiles).isGreaterThanOrEqualTo(20);
            assertThat(sections).isGreaterThanOrEqualTo(20);
            assertThat(gradeScores).isGreaterThanOrEqualTo(3000);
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

            // ShowcaseModernFeaturesSeeder (V064-V099) coverage checks
            long digitalTemplates = count(db, "dbo.digital_form_templates");
            long digitalSubmissions = count(db, "dbo.digital_form_submissions");
            long behaviorChips = count(db, "dbo.discipline_behavior_chips");
            long formTriggers = count(db, "dbo.discipline_form_triggers");
            long incidentForms = count(db, "dbo.discipline_incident_forms");
            long hallPasses = count(db, "dbo.hall_passes");
            long familyMessages = count(db, "dbo.family_messages");
            long conferenceBookings = count(db, "dbo.conference_bookings");
            long lockers = count(db, "dbo.school_lockers");
            long parkingPermits = count(db, "dbo.student_parking_permits");
            long activityTeams = count(db, "dbo.activity_teams");
            long flexSignups = count(db, "dbo.flex_win_signups");
            long lotteryApps = count(db, "dbo.lottery_applications");
            long studentDocs = count(db, "dbo.student_documents");
            long kioskStations = count(db, "dbo.kiosk_stations");
            long pbisCheckins = count(db, "dbo.pbis_cico_checkins");
            long mtssGroupMembers = count(db, "dbo.mtss_group_members");
            long assessments = count(db, "dbo.student_assessments");

            assertThat(digitalTemplates).isGreaterThanOrEqualTo(8);
            assertThat(digitalSubmissions).isGreaterThanOrEqualTo(80);
            assertThat(behaviorChips).isGreaterThanOrEqualTo(16);
            assertThat(formTriggers).isGreaterThanOrEqualTo(4);
            assertThat(incidentForms).isGreaterThanOrEqualTo(10);
            assertThat(hallPasses).isGreaterThanOrEqualTo(40);
            assertThat(familyMessages).isGreaterThanOrEqualTo(60);
            assertThat(conferenceBookings).isGreaterThanOrEqualTo(40);
            assertThat(lockers).isGreaterThanOrEqualTo(150);
            assertThat(parkingPermits).isGreaterThanOrEqualTo(50);
            assertThat(activityTeams).isGreaterThanOrEqualTo(8);
            assertThat(flexSignups).isGreaterThanOrEqualTo(100);
            assertThat(lotteryApps).isGreaterThanOrEqualTo(40);
            assertThat(studentDocs).isGreaterThanOrEqualTo(35);
            assertThat(kioskStations).isGreaterThanOrEqualTo(6);
            assertThat(pbisCheckins).isGreaterThanOrEqualTo(50);
            assertThat(mtssGroupMembers).isGreaterThanOrEqualTo(30);
            assertThat(assessments).isGreaterThanOrEqualTo(150);

            // Run 2: strict idempotency — zero duplicate keys or append-only trigger errors
            runner.seed();

            assertThat(count(db, "dbo.students")).isEqualTo(students);
            assertThat(count(db, "dbo.staff_profiles")).isEqualTo(staffProfiles);
            assertThat(count(db, "dbo.substitute_assignments")).isEqualTo(subAssignments);
            assertThat(count(db, "dbo.cafeteria_pos_sales")).isEqualTo(cafeteriaSales);
            assertThat(count(db, "dbo.assets")).isEqualTo(assets);
            assertThat(count(db, "dbo.student_stability_cases")).isEqualTo(stabilityCases);
            assertThat(count(db, "dbo.comms_delivery_events")).isEqualTo(commsEvents);
            assertThat(count(db, "dbo.digital_form_submissions")).isEqualTo(digitalSubmissions);
            assertThat(count(db, "dbo.discipline_incident_forms")).isEqualTo(incidentForms);
            assertThat(count(db, "dbo.hall_passes")).isEqualTo(hallPasses);
            assertThat(count(db, "dbo.family_messages")).isEqualTo(familyMessages);
            assertThat(count(db, "dbo.school_lockers")).isEqualTo(lockers);
            assertThat(count(db, "dbo.lottery_applications")).isEqualTo(lotteryApps);
            assertThat(count(db, "dbo.student_documents")).isEqualTo(studentDocs);
            assertThat(count(db, "dbo.kiosk_stations")).isEqualTo(kioskStations);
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
