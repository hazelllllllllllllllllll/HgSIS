package org.hydrogen.domain.discipline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.SeclusionRestraintReportRenderer;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.CreateEmergencyInterventionPlanCommand;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.EmergencyInterventionPlan;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.RecordDebriefCommand;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.RecordSeclusionRestraintCommand;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.SeclusionRestraintDeskView;
import org.hydrogen.domain.discipline.SeclusionRestraintModels.SeclusionRestraintEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for Michigan {@code MCL 380.1307}-{@code 380.1307h} Seclusion &amp; Restraint:
 * <ul>
 *   <li>Written report due date calculation {@code min(next school day, occurredOn + 7 calendar days)};</li>
 *   <li>Continuous adult observation enforcement &amp; prohibited-practice escalation flagging;</li>
 *   <li>Automatic {@code eip_required = 1} pattern detection on 2nd event in a school year;</li>
 *   <li>Emergency Intervention Plan lifecycle, formal {@code MCL 380.1307d} Parent Written Report PDF,
 *       and annual disaggregated {@code MCL 380.1307f} CSV export;</li>
 *   <li>RBAC isolation ({@code school_admin}/{@code sped_director} manage vs {@code counselor} view-only
 *       vs {@code teacher} denied).</li>
 * </ul>
 */
class SeclusionRestraintServiceTest {

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static SeclusionRestraintService service;
    private static SeclusionRestraintReportRenderer renderer;

    private static long schoolA;
    private static long yearId;
    private static long adminA;
    private static long counselorA;
    private static long teacherA;
    private static long spedDirector;
    private static long studentA;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("sr_domain");
        TenantDescriptor tenant = new TenantDescriptor(
                "sr-d", "Riverbend Public Schools", Set.of("sr-d.test"),
                SharedSqlServer.jdbcUrl(dbName), null,
                SharedSqlServer.username(), SharedSqlServer.password(),
                null, null, TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(4);
        jdbc = JdbcClient.create(ds);

        service = new SeclusionRestraintService();
        renderer = new SeclusionRestraintReportRenderer();

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'sr-d', N'Riverbend Public Schools')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES (" + district + ", N'Riverbend High', N'01201')", "schools");
        yearId = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '2026-08-25', '2027-06-15', 1)", "school_years");

        // Seed October instructional days + winter break calendar days: Dec 18 instructional, Dec 21-Jan 1 no_school, Jan 4 instructional.
        jdbc.sql("INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type) VALUES (?, NULL, '2026-10-05', N'instructional')")
                .param(yearId).update();
        jdbc.sql("INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type) VALUES (?, NULL, '2026-10-06', N'instructional')")
                .param(yearId).update();
        jdbc.sql("INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type) VALUES (?, NULL, '2026-12-18', N'instructional')")
                .param(yearId).update();
        for (int day = 21; day <= 31; day++) {
            jdbc.sql("INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type) VALUES (?, NULL, ?, N'no_school')")
                    .params(yearId, java.sql.Date.valueOf(LocalDate.of(2026, 12, day))).update();
        }
        jdbc.sql("INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type) VALUES (?, NULL, '2027-01-01', N'no_school')")
                .param(yearId).update();
        jdbc.sql("INSERT INTO dbo.calendar_days (school_year_id, school_id, calendar_date, day_type) VALUES (?, NULL, '2027-01-04', N'instructional')")
                .param(yearId).update();

        adminA = userWithRole("admin@sr.test", "Sam Principal", "school_admin", schoolA);
        counselorA = userWithRole("counselor@sr.test", "Casey Counselor", "counselor", schoolA);
        teacherA = userWithRole("teacher@sr.test", "Taylor Teacher", "teacher", schoolA);
        spedDirector = userWithRole("sped@sr.test", "Dana Director", "sped_director", null);

        studentA = insert("INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, gender) VALUES ("
                + schoolA + ", N'SR-1001', N'Jordan', N'Ellis', N'09', N'F')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, start_date, is_primary) VALUES (?, ?, ?, '2026-08-25', 1)")
                .params(studentA, schoolA, yearId).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void enforcesTimersObservationProhibitedPracticePatternEipPdfAndAnnualCsv() {
        // 1. Written report due date = min(next school day, +7 calendar days).
        // Normal Monday Oct 5 -> Tuesday Oct 6 (1 school day < 7 calendar days).
        assertThat(service.computeWrittenReportDueOn(ds, schoolA, LocalDate.of(2026, 10, 5)))
                .isEqualTo(LocalDate.of(2026, 10, 6));
        // Friday Dec 18 right before 2-week winter break (next school day Jan 4) -> capped at Dec 25 (+7 calendar days)!
        assertThat(service.computeWrittenReportDueOn(ds, schoolA, LocalDate.of(2026, 12, 18)))
                .isEqualTo(LocalDate.of(2026, 12, 25));

        // 2. Non-prohibited event WITHOUT continuous observation verification is rejected.
        assertThatThrownBy(() -> service.recordEvent(ds, adminA, new RecordSeclusionRestraintCommand(
                studentA, schoolA, null, "emergency_seclusion",
                Instant.parse("2026-10-05T14:00:00Z"), Instant.parse("2026-10-05T14:08:00Z"),
                null, false, adminA, "Unverified observation test", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Continuous adult observation");

        // 3. First valid emergency seclusion event -> eipRequired = false, writtenReportDueOn = 2026-10-06.
        SeclusionRestraintEvent first = service.recordEvent(ds, adminA, new RecordSeclusionRestraintCommand(
                studentA, schoolA, null, "emergency_seclusion",
                Instant.parse("2026-10-05T14:00:00Z"), Instant.parse("2026-10-05T14:08:00Z"),
                null, true, adminA, "Prevented imminent harm during classroom crisis.", null));
        assertThat(first.durationMinutes()).isEqualTo(8);
        assertThat(first.prohibitedPracticeFlagged()).isFalse();
        assertThat(first.eipRequired()).isFalse();
        assertThat(first.writtenReportDueOn()).isEqualTo(LocalDate.of(2026, 10, 6));

        // Verbal notice, written report sent, and debriefing updates.
        SeclusionRestraintEvent noticed = service.recordParentVerbalNotice(
                ds, adminA, first.id(), Instant.parse("2026-10-05T15:30:00Z"));
        assertThat(noticed.parentVerbalNoticeAt()).isNotNull();
        SeclusionRestraintEvent sent = service.recordWrittenReportSent(
                ds, adminA, first.id(), Instant.parse("2026-10-06T12:00:00Z"));
        assertThat(sent.writtenReportSentAt()).isNotNull();
        SeclusionRestraintEvent debriefed = service.recordDebrief(
                ds, adminA, first.id(), new RecordDebriefCommand(
                        LocalDate.of(2026, 10, 7), "Staff and family reviewed calm-down cues."));
        assertThat(debriefed.debriefCompletedOn()).isEqualTo(LocalDate.of(2026, 10, 7));

        // 4. Second event in the same school year with a prohibited prone hold -> eipRequired = true AND prohibitedFlagged = true!
        SeclusionRestraintEvent second = service.recordEvent(ds, spedDirector, new RecordSeclusionRestraintCommand(
                studentA, schoolA, null, "emergency_restraint",
                Instant.parse("2026-10-12T16:00:00Z"), Instant.parse("2026-10-12T16:05:00Z"),
                "prone", true, adminA, "Reported prohibited prone hold escalated immediately.", null));
        assertThat(second.prohibitedPracticeFlagged()).isTrue();
        assertThat(second.prohibitedPracticeKind()).isEqualTo("prone");
        assertThat(second.eipRequired()).isTrue();

        // 5. Emergency Intervention Plan creation & status update.
        EmergencyInterventionPlan eip = service.createEmergencyInterventionPlan(ds, spedDirector,
                new CreateEmergencyInterventionPlanCommand(
                        studentA, schoolA, LocalDate.of(2026, 10, 14), true, true,
                        "Proactive de-escalation breaks and sensory tools agreed with family.", "active"));
        assertThat(eip.status()).isEqualTo("active");
        assertThat(eip.parentConsulted()).isTrue();
        assertThat(eip.medicalReviewCompleted()).isTrue();

        EmergencyInterventionPlan reviewed = service.updateEmergencyInterventionPlanStatus(
                ds, spedDirector, eip.id(), "reviewed");
        assertThat(reviewed.status()).isEqualTo("reviewed");

        // 6. Parent Written Report PDF bytes start with %PDF-.
        byte[] pdfBytes = service.renderParentWrittenReportPdf(
                ds, "Riverbend Public Schools", "82099", adminA, second.id(), renderer);
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(pdfBytes.length).isGreaterThan(1000);

        // 7. Annual disaggregated MCL 380.1307f CSV export.
        byte[] csvBytes = service.exportAnnualDisaggregatedCsv(ds, counselorA, yearId);
        String csv = new String(csvBytes, StandardCharsets.UTF_8);
        assertThat(csv)
                .contains("school_id,school_name,subgroup_category,subgroup_value,total_events")
                .contains("Riverbend High,overall,All Students,2,1,1,1,1")
                .contains("grade_level,09")
                .contains("gender,F");

        // 8. RBAC checks: counselor views desk but cannot write; teacher is completely denied.
        SeclusionRestraintDeskView counselorView = service.loadDesk(ds, counselorA, null);
        assertThat(counselorView.canView()).isTrue();
        assertThat(counselorView.canManage()).isFalse();
        assertThat(counselorView.metrics().prohibitedEscalationsCount()).isEqualTo(1);

        assertThatThrownBy(() -> service.recordEvent(ds, counselorA, new RecordSeclusionRestraintCommand(
                studentA, schoolA, null, "emergency_seclusion",
                Instant.parse("2026-10-15T10:00:00Z"), Instant.parse("2026-10-15T10:05:00Z"),
                null, true, adminA, "Unauthorized write", null)))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.loadDesk(ds, teacherA, null))
                .isInstanceOf(SecurityException.class);
    }

    private static long userWithRole(String email, String displayName, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name) VALUES (N'" + email + "', N'" + displayName + "')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id) SELECT ?, id, ? FROM dbo.roles WHERE role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT CAST(IDENT_CURRENT(?) AS BIGINT)").param("dbo." + table).query(Long.class).single();
    }
}
