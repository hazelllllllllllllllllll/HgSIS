package org.hydrogen.domain.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.health.HealthPhase2Models.*;
import org.hydrogen.domain.roles.StudentScopeService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for School Health &amp; Clinic Phase 2 ({@code V017}): Tier-2B RBAC, the Daily Clinic Log,
 * the attendance dismissal bridge (clerk handoff and direct post), RN co-sign, controlled-substance witness rules,
 * transactional inventory balances and the append-only MAR.
 */
class HealthPhase2ServiceTest {

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static HealthPhase2Service clinic;

    private static long schoolA;
    private static long yearCurrent;
    private static long sectionA;
    private static long sectionB;

    private static long nurse;
    private static long aide;
    private static long registrar;
    private static long schoolAdmin;
    private static long teacher;
    private static long clerk;

    private static long sClinic;
    private static long sDirect;
    private static long sNoSchedule;
    private static long sCosign;
    private static long sControlled;
    private static long sAmend;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("health_p2");
        TenantDescriptor tenant = new TenantDescriptor(
                "health-p2", "Health District P2", Set.of("health-p2.test"),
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
        clinic = new HealthPhase2Service(new HealthAccessService(new StudentScopeService()));

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'health-p2', N'Health District P2')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Cedar Elementary', N'04123')", "schools");
        LocalDate today = LocalDate.now();
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'Current', '"
                + today.minusMonths(3) + "', '" + today.plusMonths(8) + "', 1)", "school_years");

        nurse = userWithRole("nurse@p2.test", "school_nurse", null);
        aide = userWithRole("aide@p2.test", "health_aide", schoolA);
        registrar = userWithRole("reg@p2.test", "registrar", schoolA);
        schoolAdmin = userWithRole("sadmin@p2.test", "school_admin", schoolA);
        teacher = userWithRole("teacher@p2.test", "teacher", schoolA);
        clerk = userWithRole("clerk@p2.test", "attendance_clerk", schoolA);

        long term = insert("INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                + yearCurrent + ", N'Full Year', '" + today.minusMonths(3) + "', '" + today.plusMonths(8) + "')", "terms");
        long course = insert("INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                + district + ", " + schoolA + ", N'HR-1', N'Homeroom', 0.00)", "courses");
        sectionA = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + yearCurrent + ", " + term + ", " + schoolA + ", " + course + ", N'01')", "sections");
        sectionB = insert("INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) VALUES ("
                + yearCurrent + ", " + term + ", " + schoolA + ", " + course + ", N'02')", "sections");

        sClinic = studentAt("P2-1001", "Maya", "Solis");
        sDirect = studentAt("P2-1002", "Noah", "Chen");
        sNoSchedule = studentAt("P2-1003", "Ava", "Brooks");
        sCosign = studentAt("P2-1004", "Liam", "Hassan");
        sControlled = studentAt("P2-1005", "Zoe", "Reyes");
        sAmend = studentAt("P2-1006", "Eli", "Park");
        schedule(sClinic, sectionA);
        schedule(sDirect, sectionA);
        schedule(sDirect, sectionB);
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    // ---- RBAC ---------------------------------------------------------------------------------------------

    @Test
    void tier2bClinicAndMarAreLimitedToNurseAndHealthAideAndFailClosedWhenModuleOff() {
        assertThat(clinic.loadClinicDashboard(ds, nurse, null, null).visitDate()).isEqualTo(LocalDate.now());
        assertThat(clinic.loadClinicDashboard(ds, aide, schoolA, null).kpis()).isNotNull();
        assertThat(clinic.loadMedicationsDashboard(ds, nurse, null).canCosign()).isTrue();
        HealthPhase2Models.MedicationsDashboardView aideView = clinic.loadMedicationsDashboard(ds, aide, schoolA);
        assertThat(aideView.canCosign()).isFalse();
        assertThat(aideView.canAdminister()).isTrue();

        for (long denied : new long[] {registrar, schoolAdmin, teacher, clerk}) {
            assertThatThrownBy(() -> clinic.loadClinicDashboard(ds, denied, null, null)).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> clinic.loadMedicationsDashboard(ds, denied, null)).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> clinic.checkInVisit(ds, denied, new CheckInRequest(sClinic, "headache", null, null, null, null)))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> clinic.listStudentPickupContacts(ds, denied, sClinic)).isInstanceOf(SecurityException.class);
        }
        // A health aide may not co-sign, and the aide's reach is only their own building.
        long otherSchool = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) SELECT TOP (1) district_id, N'Other Middle', N'04777' FROM dbo.schools", "schools");
        assertThatThrownBy(() -> clinic.loadClinicDashboard(ds, aide, otherSchool, null)).isInstanceOf(SecurityException.class);

        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'health'").update();
        try {
            assertThatThrownBy(() -> clinic.loadClinicDashboard(ds, nurse, null, null)).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> clinic.loadMedicationsDashboard(ds, nurse, null)).isInstanceOf(SecurityException.class);
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'health'").update();
        }
    }

    // ---- Daily Clinic Log + clerk handoff -----------------------------------------------------------------

    @Test
    void checkInOutPendingClerkHandoffThenClerkPostsExcusedAbsence() {
        long g1 = insert("INSERT INTO dbo.guardians (first_name, last_name, phone_mobile) VALUES (N'Rosa', N'Solis', N'555-0101')", "guardians");
        long g2 = insert("INSERT INTO dbo.guardians (first_name, last_name, phone_mobile) VALUES (N'Carl', N'Blocked', N'555-0102')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json) VALUES (?, ?, N'Mother', 1, N'[\"pickup_allowed\"]')")
                .params(sClinic, g1).update();
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json) VALUES (?, ?, N'Other', 2, N'[\"no_contact\"]')")
                .params(sClinic, g2).update();
        jdbc.sql("INSERT INTO dbo.emergency_contacts (student_id, first_name, last_name, relationship, phone_primary, priority, can_pick_up) VALUES (?, N'Ana', N'Neighbor', N'Neighbor', N'555-0103', 3, 1)")
                .params(sClinic).update();

        long visitId = clinic.checkInVisit(ds, aide, new CheckInRequest(
                sClinic, "headache", "Mild headache, drank water.", new BigDecimal("99.1"), 82, 98));
        assertThat(jdbc.sql("SELECT status FROM dbo.health_clinic_visits WHERE id = ?").param(visitId).query(String.class).single())
                .isEqualTo("in_clinic");
        assertThatThrownBy(() -> clinic.checkInVisit(ds, nurse, new CheckInRequest(sClinic, "headache", null, null, null, null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already checked in");

        ClinicDashboardView dash = clinic.loadClinicDashboard(ds, nurse, schoolA, LocalDate.now());
        assertThat(dash.inClinic()).extracting(ClinicVisitRow::visitId).contains(visitId);
        assertThat(dash.kpis().inClinicCount()).isGreaterThanOrEqualTo(1);

        // Neutral Tier-1 presence carries nothing but the student id and check-in time.
        List<ClinicPresence> presence = clinic.listActiveClinicPresence(ds, nurse, schoolA);
        assertThat(presence).extracting(ClinicPresence::studentId).contains(sClinic);
        assertThat(Arrays.stream(ClinicPresence.class.getRecordComponents()).map(c -> c.getName()).toList())
                .containsExactly("studentId", "checkedInAt");
        assertThat(clinic.listActiveClinicPresence(ds, teacher, schoolA)).isEmpty();

        List<PickupContact> contacts = clinic.listStudentPickupContacts(ds, aide, sClinic);
        assertThat(contacts).extracting(PickupContact::priority).containsExactly(1, 2, 3);
        assertThat(contacts.get(0).pickupAllowed()).isTrue();
        assertThat(contacts.get(1).noContact()).isTrue();
        assertThat(contacts.get(1).phone()).isNull();
        assertThat(contacts.get(2).kind()).isEqualTo("emergency");

        assertThatThrownBy(() -> clinic.checkOutVisit(ds, aide, new CheckOutRequest(visitId, "sent_home", "Sent home", g2, null, true)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no-contact");
        assertThatThrownBy(() -> clinic.checkOutVisit(ds, aide, new CheckOutRequest(visitId, "sent_home", "Sent home", null, null, false)))
                .isInstanceOf(IllegalArgumentException.class);

        CheckOutResult out = clinic.checkOutVisit(ds, aide, new CheckOutRequest(visitId, "sent_home", "Sent home with parent.", g1, null, true));
        assertThat(out.attendanceHandoffStatus()).isEqualTo("pending_clerk");
        assertThat(out.attendanceRowsPosted()).isZero();
        assertThat(clinic.loadClinicDashboard(ds, nurse, schoolA, LocalDate.now()).pendingHandoffs())
                .extracting(ClinicVisitRow::visitId).contains(visitId);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM dbo.attendance_records WHERE student_id = ?").param(sClinic).query(Integer.class).single()).isZero();
        assertThatThrownBy(() -> clinic.checkOutVisit(ds, aide, new CheckOutRequest(visitId, "returned_to_class", null, null, null, false)))
                .isInstanceOf(IllegalArgumentException.class);

        // Only the clinic or an attendance clerk may resolve; a teacher may not.
        assertThatThrownBy(() -> clinic.resolveAttendanceHandoff(ds, teacher, visitId, true)).isInstanceOf(SecurityException.class);
        int posted = clinic.resolveAttendanceHandoff(ds, clerk, visitId, true);
        assertThat(posted).isEqualTo(1);
        assertThat(jdbc.sql("SELECT attendance_handoff_status FROM dbo.health_clinic_visits WHERE id = ?").param(visitId).query(String.class).single())
                .isEqualTo("posted_clerk");
        var mark = jdbc.sql("""
                        SELECT c.code, r.source, r.comment, r.clerk_locked
                        FROM dbo.attendance_records r JOIN dbo.attendance_codes c ON c.id = r.attendance_code_id
                        WHERE r.student_id = ? AND r.section_id = ?
                        """)
                .params(sClinic, sectionA)
                .query((rs, n) -> rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getBoolean(4))
                .single();
        assertThat(mark).isEqualTo("E|clerk|School clinic dismissal|true");
        assertThatThrownBy(() -> clinic.resolveAttendanceHandoff(ds, clerk, visitId, true)).isInstanceOf(IllegalArgumentException.class);

        // A second visit that the clerk dismisses without posting.
        long visit2 = clinic.checkInVisit(ds, nurse, new CheckInRequest(sClinic, "stomachache", null, null, null, null));
        CheckOutResult out2 = clinic.checkOutVisit(ds, nurse, new CheckOutRequest(visit2, "ems_transport", "EMS called.", null, "EMS crew", true));
        assertThat(out2.attendanceHandoffStatus()).isEqualTo("pending_clerk");
        assertThat(clinic.resolveAttendanceHandoff(ds, nurse, visit2, false)).isZero();
        assertThat(jdbc.sql("SELECT attendance_handoff_status FROM dbo.health_clinic_visits WHERE id = ?").param(visit2).query(String.class).single())
                .isEqualTo("dismissed");

        // Returning to class never triggers a handoff.
        long visit3 = clinic.checkInVisit(ds, aide, new CheckInRequest(sClinic, "nosebleed", null, null, null, null));
        assertThat(clinic.checkOutVisit(ds, aide, new CheckOutRequest(visit3, "returned_to_class", "Ice pack.", null, null, false))
                .attendanceHandoffStatus()).isEqualTo("none");
    }

    @Test
    void directPostWritesExcusedAbsenceWithHealthSourceAndRespectsClerkLocks() {
        jdbc.sql("UPDATE dbo.health_district_settings SET attendance_dismissal_mode = N'direct_excused' WHERE id = 1").update();
        try {
            // sectionB already carries a clerk-locked unexcused mark for today: it must stay untouched.
            long aCode = jdbc.sql("SELECT id FROM dbo.attendance_codes WHERE code = N'A'").query(Long.class).single();
            jdbc.sql("""
                            INSERT INTO dbo.attendance_records
                                (student_id, section_id, school_id, attendance_date, attendance_code_id, source, clerk_locked, locked_by_user_id, locked_at)
                            VALUES (?, ?, ?, ?, ?, N'clerk', 1, ?, SYSUTCDATETIME())
                            """)
                    .params(sDirect, sectionB, schoolA, java.sql.Date.valueOf(LocalDate.now()), aCode, clerk).update();

            long visitId = clinic.checkInVisit(ds, aide, new CheckInRequest(sDirect, "fever", null, new BigDecimal("101.4"), null, null));
            CheckOutResult out = clinic.checkOutVisit(ds, aide, new CheckOutRequest(visitId, "sent_home", "Sent home.", null, "Dad (ID checked)", true));
            assertThat(out.attendanceHandoffStatus()).isEqualTo("posted_direct");
            assertThat(out.attendanceRowsPosted()).isEqualTo(1);

            var sectionAMark = jdbc.sql("""
                            SELECT c.code, r.source, r.comment
                            FROM dbo.attendance_records r JOIN dbo.attendance_codes c ON c.id = r.attendance_code_id
                            WHERE r.student_id = ? AND r.section_id = ?
                            """)
                    .params(sDirect, sectionA)
                    .query((rs, n) -> rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3)).single();
            assertThat(sectionAMark).isEqualTo("E|health|School clinic dismissal");
            var lockedMark = jdbc.sql("""
                            SELECT c.code, r.source FROM dbo.attendance_records r
                            JOIN dbo.attendance_codes c ON c.id = r.attendance_code_id
                            WHERE r.student_id = ? AND r.section_id = ?
                            """)
                    .params(sDirect, sectionB).query((rs, n) -> rs.getString(1) + "|" + rs.getString(2)).single();
            assertThat(lockedMark).isEqualTo("A|clerk");
            assertThat(jdbc.sql("SELECT attendance_posted_by_user_id FROM dbo.health_clinic_visits WHERE id = ?")
                    .param(visitId).query(Long.class).single()).isEqualTo(aide);

            // Nothing postable (no schedule): fall back to a clerk handoff rather than claim a post.
            long visit2 = clinic.checkInVisit(ds, nurse, new CheckInRequest(sNoSchedule, "injury", null, null, null, null));
            CheckOutResult out2 = clinic.checkOutVisit(ds, nurse, new CheckOutRequest(visit2, "sent_home", null, null, "Grandparent", true));
            assertThat(out2.attendanceHandoffStatus()).isEqualTo("pending_clerk");
        } finally {
            jdbc.sql("UPDATE dbo.health_district_settings SET attendance_dismissal_mode = N'clerk_handoff' WHERE id = 1").update();
        }
    }

    // ---- Medication orders, RN co-sign ----------------------------------------------------------------------

    @Test
    void rnCosignIsEnforcedWhenRequiredAndOnlyRnsMayCosign() {
        jdbc.sql("UPDATE dbo.health_district_settings SET require_rn_cosign_med_orders = 1 WHERE id = 1").update();
        try {
            long pending = clinic.createMedicationOrder(ds, aide, order(sCosign, "Albuterol", false));
            assertThat(orderStatus(pending)).isEqualTo("pending_rn_cosign");
            assertThat(clinic.loadMedicationsDashboard(ds, nurse, schoolA).pendingCosignOrders())
                    .extracting(MedicationOrderRow::orderId).contains(pending);

            assertThatThrownBy(() -> clinic.recordMarAdministration(ds, aide,
                    new RecordMarRequest(pending, null, null, null, "given", null, null, null)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("pending");
            assertThatThrownBy(() -> clinic.cosignMedicationOrder(ds, aide, pending)).isInstanceOf(SecurityException.class);
            assertThat(orderStatus(pending)).isEqualTo("pending_rn_cosign");

            clinic.cosignMedicationOrder(ds, nurse, pending);
            assertThat(orderStatus(pending)).isEqualTo("active");
            assertThat(jdbc.sql("SELECT rn_cosigned_by_user_id FROM dbo.health_medication_orders WHERE id = ?")
                    .param(pending).query(Long.class).single()).isEqualTo(nurse);
            assertThatThrownBy(() -> clinic.cosignMedicationOrder(ds, nurse, pending)).isInstanceOf(IllegalArgumentException.class);

            // An RN's own order is active immediately and carries the RN's co-sign.
            long rnOrder = clinic.createMedicationOrder(ds, nurse, order(sCosign, "Cetirizine", false));
            assertThat(orderStatus(rnOrder)).isEqualTo("active");
            assertThat(jdbc.sql("SELECT rn_cosigned_by_user_id FROM dbo.health_medication_orders WHERE id = ?")
                    .param(rnOrder).query(Long.class).single()).isEqualTo(nurse);
        } finally {
            jdbc.sql("UPDATE dbo.health_district_settings SET require_rn_cosign_med_orders = 0 WHERE id = 1").update();
        }
        // With the setting off, an aide's order is active straight away.
        long direct = clinic.createMedicationOrder(ds, aide, order(sCosign, "Ibuprofen", false));
        assertThat(orderStatus(direct)).isEqualTo("active");
        assertThatThrownBy(() -> clinic.createMedicationOrder(ds, registrar, order(sCosign, "Nope", false)))
                .isInstanceOf(SecurityException.class);
    }

    // ---- Controlled substances, inventory, MAR --------------------------------------------------------------

    @Test
    void controlledDoseNeedsDistinctMarWitnessAndInventoryBalanceDecrementsAtomically() {
        long orderId = clinic.createMedicationOrder(ds, nurse, order(sControlled, "Methylphenidate", true));
        long lot = clinic.receiveInventory(ds, nurse, new ReceiveInventoryRequest(
                schoolA, null, sControlled, orderId, "Methylphenidate", true, "LOT-9", LocalDate.now().plusMonths(6),
                "Locked cabinet", "tablet", new BigDecimal("10"), new BigDecimal("3")));
        assertThat(balance(lot)).isEqualByComparingTo("10");

        RecordMarRequest noWitness = new RecordMarRequest(orderId, lot, null, null, "given", new BigDecimal("1"), "AM dose", null);
        assertThatThrownBy(() -> clinic.recordMarAdministration(ds, nurse, noWitness))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("witness");
        RecordMarRequest selfWitness = new RecordMarRequest(orderId, lot, null, null, "given", new BigDecimal("1"), "AM dose", nurse);
        assertThatThrownBy(() -> clinic.recordMarAdministration(ds, nurse, selfWitness))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("different");
        RecordMarRequest nonMarWitness = new RecordMarRequest(orderId, lot, null, null, "given", new BigDecimal("1"), "AM dose", registrar);
        assertThatThrownBy(() -> clinic.recordMarAdministration(ds, nurse, nonMarWitness))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("MAR");
        assertThat(balance(lot)).isEqualByComparingTo("10");
        assertThat(marCount(orderId)).isZero();

        RecordMarRequest witnessed = new RecordMarRequest(orderId, lot, null, null, "given", new BigDecimal("1"), "AM dose", aide);
        long marId = clinic.recordMarAdministration(ds, nurse, witnessed);
        assertThat(balance(lot)).isEqualByComparingTo("9");
        assertThat(marCount(orderId)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT witness_user_id FROM dbo.health_mar_administrations WHERE id = ?").param(marId).query(Long.class).single())
                .isEqualTo(aide);
        assertThat(txns(lot)).containsExactly("received|10|10", "dispensed|-1|9");

        // Insufficient stock rolls the whole administration back: no ledger row, no MAR row, no balance change.
        RecordMarRequest tooMuch = new RecordMarRequest(orderId, lot, null, null, "given", new BigDecimal("100"), null, aide);
        assertThatThrownBy(() -> clinic.recordMarAdministration(ds, nurse, tooMuch))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Insufficient");
        assertThat(balance(lot)).isEqualByComparingTo("9");
        assertThat(marCount(orderId)).isEqualTo(1);
        assertThat(txns(lot)).hasSize(2);

        // Receiving more into the same lot appends a 'received' row and raises the balance.
        clinic.receiveInventory(ds, aide, new ReceiveInventoryRequest(
                schoolA, lot, null, null, null, true, null, null, null, null, new BigDecimal("5"), null));
        assertThat(balance(lot)).isEqualByComparingTo("14");
        assertThat(txns(lot)).containsExactly("received|10|10", "dispensed|-1|9", "received|5|14");

        // Only a MAR holder may receive stock.
        assertThatThrownBy(() -> clinic.receiveInventory(ds, registrar, new ReceiveInventoryRequest(
                schoolA, lot, null, null, null, true, null, null, null, null, new BigDecimal("1"), null)))
                .isInstanceOf(SecurityException.class);

        // A controlled dose with the witness requirement switched off no longer needs one.
        jdbc.sql("UPDATE dbo.health_district_settings SET controlled_med_witness_required = 0 WHERE id = 1").update();
        try {
            clinic.recordMarAdministration(ds, nurse,
                    new RecordMarRequest(orderId, lot, null, null, "given", new BigDecimal("1"), null, null));
            assertThat(balance(lot)).isEqualByComparingTo("13");
        } finally {
            jdbc.sql("UPDATE dbo.health_district_settings SET controlled_med_witness_required = 1 WHERE id = 1").update();
        }
    }

    @Test
    void marAmendmentsAreAppendOnlyAndNeverRewriteTheOriginal() {
        long orderId = clinic.createMedicationOrder(ds, nurse, order(sAmend, "Ondansetron", false));
        long original = clinic.recordMarAdministration(ds, aide,
                new RecordMarRequest(orderId, null, null, null, "given", null, "Given in error", nurse));

        assertThatThrownBy(() -> clinic.amendMarAdministration(ds, aide, original, "error_voided", " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> clinic.amendMarAdministration(ds, registrar, original, "error_voided", "Wrong student"))
                .isInstanceOf(SecurityException.class);

        long amendment = clinic.amendMarAdministration(ds, aide, original, "error_voided", "Entered on wrong student.");
        assertThat(amendment).isNotEqualTo(original);
        assertThat(marCount(orderId)).isEqualTo(2);
        assertThat(jdbc.sql("SELECT amendment_of_id FROM dbo.health_mar_administrations WHERE id = ?").param(amendment).query(Long.class).single())
                .isEqualTo(original);
        assertThat(jdbc.sql("SELECT outcome FROM dbo.health_mar_administrations WHERE id = ?").param(original).query(String.class).single())
                .isEqualTo("given");
        assertThat(clinic.loadMedicationsDashboard(ds, nurse, schoolA).recentMar())
                .filteredOn(m -> m.marId() == original).first().extracting(MarRow::amended).isEqualTo(true);

        assertThatThrownBy(() -> jdbc.sql("UPDATE dbo.health_mar_administrations SET notes = N'rewritten' WHERE id = ?")
                .param(original).update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dbo.health_mar_administrations WHERE id = ?")
                .param(amendment).update()).hasMessageContaining("append-only");
    }

    @Test
    void medicationOrderConsentPrescriberSelfCarryAndNonRnWitnessRules() {
        // Missing parent consent is rejected (MCL 380.1178).
        assertThatThrownBy(() -> clinic.createMedicationOrder(ds, nurse, new CreateMedOrderRequest(
                sAmend, "Amoxicillin", "250 mg", "oral", "scheduled", "12:00", null,
                false, false, false, "Dr. Patel", null, LocalDate.now(), LocalDate.now().plusDays(10))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("parent consent");

        // Missing prescriber is rejected unless marked OTC standing order.
        assertThatThrownBy(() -> clinic.createMedicationOrder(ds, nurse, new CreateMedOrderRequest(
                sAmend, "Acetaminophen", "325 mg", "oral", "prn", null, "Headache",
                false, false, false, null, LocalDate.now(), LocalDate.now(), LocalDate.now().plusMonths(3))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Prescriber");

        long otcId = clinic.createMedicationOrder(ds, nurse, new CreateMedOrderRequest(
                sAmend, "Acetaminophen", "325 mg", "oral", "prn", null, "Headache",
                false, false, false, null, LocalDate.now(), LocalDate.now(), LocalDate.now().plusMonths(3),
                true, false));
        assertThat(orderStatus(otcId)).isEqualTo("active");

        // Self-carry requires prescriber + parent consent + physician ECP (MCL 380.1179).
        assertThatThrownBy(() -> clinic.createMedicationOrder(ds, nurse, new CreateMedOrderRequest(
                sAmend, "Albuterol Inhaler", "2 puffs", "inhaled", "prn", null, "Asthma",
                false, true, true, "Dr. Patel", LocalDate.now(), LocalDate.now(), LocalDate.now().plusMonths(6),
                false, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Emergency Care Plan");

        long selfCarryId = clinic.createMedicationOrder(ds, nurse, new CreateMedOrderRequest(
                sAmend, "Albuterol Inhaler", "2 puffs", "inhaled", "prn", null, "Asthma",
                false, true, true, "Dr. Patel", LocalDate.now(), LocalDate.now(), LocalDate.now().plusMonths(6),
                false, true));
        assertThat(orderStatus(selfCarryId)).isEqualTo("active");

        // Non-RN (health_aide) administering non-emergency med without 2nd adult witness is rejected (MCL 380.1178(1)).
        assertThatThrownBy(() -> clinic.recordMarAdministration(ds, aide,
                new RecordMarRequest(otcId, null, null, null, "given", null, "Afternoon dose", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("witness");
        // Self-witness is rejected.
        assertThatThrownBy(() -> clinic.recordMarAdministration(ds, aide,
                new RecordMarRequest(otcId, null, null, null, "given", null, "Afternoon dose", aide)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("different");
        // Distinct adult witness succeeds for non-RN non-controlled med.
        long witnessedMar = clinic.recordMarAdministration(ds, aide,
                new RecordMarRequest(otcId, null, null, null, "given", null, "Afternoon dose", registrar));
        assertThat(witnessedMar).isPositive();
        // Emergency override allows non-RN administration without 2nd adult witness.
        long emergencyMar = clinic.recordMarAdministration(ds, aide,
                new RecordMarRequest(selfCarryId, null, null, null, "given", null, "Emergency rescue", null, true));
        assertThat(emergencyMar).isPositive();
        // RN (school_nurse) administering non-controlled med does not require a witness.
        long rnMar = clinic.recordMarAdministration(ds, nurse,
                new RecordMarRequest(otcId, null, null, null, "given", null, "RN dose", null));
        assertThat(rnMar).isPositive();
    }

    @Test
    void stockEpinephrineAndNaloxoneReadinessNullableStudentAdminAndMdeCsvExport() {
        LocalDate today = LocalDate.now();
        // Initially building has 0 doses and 0 trained staff -> non-compliant.
        StockEpiReadinessResult initial = clinic.checkBuildingStockEpiReadiness(ds, nurse, schoolA, today);
        assertThat(initial.unexpiredEpiDoses()).isZero();
        assertThat(initial.activeEpiTrainedStaff()).isZero();
        assertThat(initial.fullyCompliant()).isFalse();

        // Record 1 unexpired adult epi, 1 expired pediatric epi (excluded), 1 unexpired pediatric epi, and 1 naloxone lot.
        long adultEpiLot = clinic.recordStockInventory(ds, nurse, new RecordStockInventoryRequest(
                schoolA, "epinephrine_adult", "EPI-A-01", today.plusMonths(8), "Clinic Wall Cabinet", 1, "active"));
        clinic.recordStockInventory(ds, schoolAdmin, new RecordStockInventoryRequest(
                schoolA, "epinephrine_pediatric", "EPI-EXP-99", today.minusDays(5), "Expired Box", 4, "active"));
        clinic.recordStockInventory(ds, schoolAdmin, new RecordStockInventoryRequest(
                schoolA, "epinephrine_pediatric", "EPI-P-01", today.plusMonths(6), "Clinic Wall Cabinet", 1, "active"));
        clinic.recordStockInventory(ds, nurse, new RecordStockInventoryRequest(
                schoolA, "opioid_antagonist_naloxone", "NAL-01", today.plusMonths(12), "AED Station", 2, "active"));

        // Record 2 distinct active epinephrine-trained staff.
        clinic.recordTrainedStaff(ds, schoolAdmin, new RecordTrainedStaffRequest(
                schoolA, nurse, "epinephrine_auto_injector", today.minusMonths(2), today.plusMonths(10), "Red Cross", "active"));
        clinic.recordTrainedStaff(ds, schoolAdmin, new RecordTrainedStaffRequest(
                schoolA, aide, "epinephrine_auto_injector", today.minusMonths(1), today.plusMonths(11), "Red Cross", "active"));

        StockEpiReadinessResult ready = clinic.checkBuildingStockEpiReadiness(ds, schoolAdmin, schoolA, today);
        assertThat(ready.unexpiredEpiDoses()).isEqualTo(2);
        assertThat(ready.activeEpiTrainedStaff()).isEqualTo(2);
        assertThat(ready.unexpiredNaloxoneDoses()).isEqualTo(2);
        assertThat(ready.epiDosesCompliant()).isTrue();
        assertThat(ready.epiStaffCompliant()).isTrue();
        assertThat(ready.fullyCompliant()).isTrue();

        // Log emergency stock epinephrine administration with studentId = null (unknown student / visitor).
        long adminId = clinic.recordEmergencyStockAdministration(ds, nurse, new RecordEmergencyStockAdminRequest(
                schoolA, null, adultEpiLot, "epinephrine_adult", today.atTime(10, 30),
                false, true, 1, today.atTime(10, 31), null, "Campus visitor anaphylaxis; EMS transported."));
        assertThat(adminId).isPositive();

        // Stock lot decremented to 0 and marked 'used' -> building drops below 2 unexpired doses.
        StockEpiReadinessResult afterUse = clinic.checkBuildingStockEpiReadiness(ds, nurse, schoolA, today);
        assertThat(afterUse.unexpiredEpiDoses()).isEqualTo(1);
        assertThat(afterUse.epiDosesCompliant()).isFalse();
        assertThat(afterUse.fullyCompliant()).isFalse();

        // Mark reported to MDE and export annual CSV.
        clinic.markEmergencyStockAdminReportedToMde(ds, nurse, adminId, today);
        String csv = clinic.exportAnnualMdeStockEpiCsv(ds, nurse, schoolA, today.minusDays(1), today.plusDays(1));
        assertThat(csv).contains("administration_id,school_name,state_school_code,administered_at,agent_kind,recipient_type");
        assertThat(csv).contains("epinephrine_adult,unknown_or_visitor,,false,true,1");
        assertThat(csv).contains(today.toString());
        assertThat(csv).contains("Campus visitor anaphylaxis");

        // Teacher cannot access stock inventory or MDE export.
        assertThatThrownBy(() -> clinic.exportAnnualMdeStockEpiCsv(ds, teacher, schoolA, null, null))
                .isInstanceOf(SecurityException.class);
    }

    // ---- Helpers -----------------------------------------------------------------------------------------------

    private static CreateMedOrderRequest order(long studentId, String name, boolean controlled) {
        return new CreateMedOrderRequest(
                studentId, name, "1 unit", "oral", "prn", "", "As needed for symptoms", controlled,
                false, false, "Dr. Rivera", LocalDate.now().minusDays(2), LocalDate.now().minusDays(1),
                LocalDate.now().plusMonths(6));
    }

    private static String orderStatus(long orderId) {
        return jdbc.sql("SELECT status FROM dbo.health_medication_orders WHERE id = ?").param(orderId).query(String.class).single();
    }

    private static BigDecimal balance(long inventoryId) {
        return jdbc.sql("SELECT quantity_on_hand FROM dbo.health_medication_inventory WHERE id = ?")
                .param(inventoryId).query(BigDecimal.class).single();
    }

    private static int marCount(long orderId) {
        return jdbc.sql("SELECT COUNT(*) FROM dbo.health_mar_administrations WHERE medication_order_id = ?")
                .param(orderId).query(Integer.class).single();
    }

    private static List<String> txns(long inventoryId) {
        return jdbc.sql("SELECT txn_type, quantity_delta, balance_after FROM dbo.health_medication_inventory_txns WHERE inventory_id = ? ORDER BY id")
                .param(inventoryId)
                .query((rs, n) -> rs.getString(1) + "|" + rs.getBigDecimal(2).stripTrailingZeros().toPlainString()
                        + "|" + rs.getBigDecimal(3).stripTrailingZeros().toPlainString())
                .list();
    }

    private static void schedule(long studentId, long sectionId) {
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                .params(studentId, sectionId, java.sql.Date.valueOf(LocalDate.now().minusMonths(1))).update();
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static int uicSeq = 0;

    private static long studentAt(String sisId, String first, String last) {
        String uic = "99403" + String.format("%05d", ++uicSeq);
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolA + ", N'" + sisId + "', N'" + uic + "', N'" + uic
                + "', N'" + first + "', N'" + last + "', '2015-04-15', N'03', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                        + "VALUES (?, ?, ?, N'03', ?, N'active', 1)")
                .params(id, schoolA, yearCurrent, java.sql.Date.valueOf(LocalDate.now().minusMonths(2))).update();
        return id;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
