package org.hydrogen.domain.hallpass;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.audit.ActorContextConnection;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.hallpass.HallPassModels.*;
import org.hydrogen.domain.health.HealthAccessService;
import org.hydrogen.domain.health.HealthClinicalNoteService;
import org.hydrogen.domain.health.HealthModels.DecryptedClinicalNote;
import org.hydrogen.domain.health.HealthPhase2Models.*;
import org.hydrogen.domain.health.HealthPhase2Service;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server 2022 proof of the Tier-3 Medical Privacy Boundary for Clinic E-Pass Handoff ({@code V085}):
 * <ul>
 *   <li>Issuing a Clinic E-Pass sets {@code clinic_arrival_status = 'pending_clinic'} (neutral: {@code En route to Health Room});</li>
 *   <li>Only clinic staff holding {@code health.clinic_log} may view the arrival queue, click Receive in Clinic, or Return from Clinic;</li>
 *   <li>{@link ClinicEPassHandoffService#receiveInClinic} creates a real {@code dbo.health_clinic_visits} row via
 *       {@link HealthPhase2Service};</li>
 *   <li>Adding Tier-2B clinical assessment/vitals/action-taken/MAR and Tier-3 AES-256-GCM encrypted clinical notes
 *       NEVER leaks any clinical field or note into {@link ActivePassView} (teacher, kiosk, or student views) or
 *       {@link PendingClinicArrivalRow}.</li>
 * </ul>
 */
class ClinicEPassPrivacyBoundaryTest {

    private static final String DISTRICT_SLUG = "hp-clinic-priv";
    private static final String SENTINEL_COMPLAINT = "acute_migraine_aura";
    private static final String SENTINEL_ASSESSMENT = "CONFIDENTIAL_CLINIC_ASSESSMENT_9918_PHOTOPHOBIA";
    private static final String SENTINEL_ACTION = "CONFIDENTIAL_CLINIC_ACTION_7724_ICE_AND_REST";
    private static final String SENTINEL_TIER3_NOTE = "TIER3_SEALED_RN_CLINICAL_NOTE_5512_PANIC_HISTORY";
    private static final String SENTINEL_MED_NAME = "SumatriptanConfidential3311";

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static HallPassService hallPassService;
    private static ClinicEPassHandoffService clinicHandoffService;
    private static HealthPhase2Service healthPhase2Service;
    private static HealthClinicalNoteService clinicalNoteService;

    private static long schoolA;
    private static long schoolB;
    private static long sectionA;

    private static long nurse;
    private static long aideSchoolB;
    private static long schoolAdmin;
    private static long counselor;
    private static long teacher;

    private static long studentA;
    private static long studentB;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("hallpass_clinic_priv");
        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG,
                "Clinic E-Pass Privacy District",
                Set.of("hp-clinic-priv.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new HikariDataSource();
        ds.setJdbcUrl(SharedSqlServer.jdbcUrl(dbName));
        ds.setUsername(SharedSqlServer.username());
        ds.setPassword(SharedSqlServer.password());
        ds.setMaximumPoolSize(6);
        jdbc = JdbcClient.create(ds);

        HallPassAccessService hallPassAccess = new HallPassAccessService();
        HealthAccessService healthAccess = new HealthAccessService(new StudentScopeService());
        healthPhase2Service = new HealthPhase2Service(healthAccess);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        clinicalNoteService = new HealthClinicalNoteService(healthAccess, cipher);

        hallPassService = new HallPassService(hallPassAccess);
        clinicHandoffService = new ClinicEPassHandoffService(hallPassAccess, healthAccess, healthPhase2Service);

        long district = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'" + DISTRICT_SLUG + "', N'Clinic E-Pass Privacy District')",
                "districts");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + district + ", N'Maple Grove High', N'06201')",
                "schools");
        schoolB = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + district + ", N'Riverbend Middle', N'06202')",
                "schools");
        LocalDate today = LocalDate.now();
        long year = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) VALUES (N'2026-27', '"
                        + today.minusMonths(2) + "', '" + today.plusMonths(8) + "', 1)",
                "school_years");

        nurse = userWithRole("nurse@cp.test", "school_nurse", null);
        aideSchoolB = userWithRole("aide-b@cp.test", "health_aide", schoolB);
        schoolAdmin = userWithRole("sadmin@cp.test", "school_admin", schoolA);
        counselor = userWithRole("counselor@cp.test", "counselor", schoolA);
        teacher = userWithRole("teacher@cp.test", "teacher", schoolA);

        studentA = studentAt(schoolA, year, "CP-201", "9950200201", "Elena", "Solis");
        studentB = studentAt(schoolA, year, "CP-202", "9950200202", "Liam", "Carter");

        long term = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                        + year + ", N'Full Year', '" + today.minusMonths(2) + "', '" + today.plusMonths(8) + "')",
                "terms");
        long course = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                        + district + ", " + schoolA + ", N'BIO10', N'Biology', 1.00)",
                "courses");
        sectionA = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number, room) VALUES ("
                        + year + ", " + term + ", " + schoolA + ", " + course + ", N'01', N'Lab 112')",
                "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(sectionA, teacher).update();
        for (long sid : new long[] {studentA, studentB}) {
            jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, ?, N'active')")
                    .params(sid, sectionA, java.sql.Date.valueOf(today.minusMonths(1))).update();
        }
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void clinicEPassHandoffCreatesRealClinicVisitAndEnforcesZeroClinicalLeakageToTeacherKioskAndStudentViews()
            throws Exception {
        // 1. Structural reflection proof: ActivePassView & PendingClinicArrivalRow expose ZERO clinical fields.
        List<String> forbiddenFieldTokens = List.of(
                "complaint", "vital", "temp", "pulse", "spo2", "assessment",
                "action", "clinical", "note", "med", "mar", "diagnosis", "pickup");
        for (Class<?> dto : List.of(ActivePassView.class, PendingClinicArrivalRow.class)) {
            List<String> componentNames = Arrays.stream(dto.getRecordComponents())
                    .map(RecordComponent::getName)
                    .toList();
            for (String field : componentNames) {
                String lower = field.toLowerCase(Locale.ROOT);
                for (String forbidden : forbiddenFieldTokens) {
                    assertThat(lower)
                            .as("%s.%s must not expose clinical data (%s)", dto.getSimpleName(), field, forbidden)
                            .doesNotContain(forbidden);
                }
            }
        }

        // 2. Create Clinic destination with is_clinic_handoff = 1 and issue Clinic E-Pass from classroom.
        DestinationOccupancyRow clinicDest = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "CLINIC-MAIN", "Health Room", "clinic", 6, 20, true, true, true, 10);

        IssuePassResult issued = hallPassService.issuePass(
                ds, teacher, schoolA, studentA, sectionA, "Lab 112", clinicDest.id(), "teacher");
        assertThat(issued.outcome()).isEqualTo(PassOutcome.ISSUED);
        long passId = issued.pass().id();
        assertThat(issued.pass().isClinicHandoff()).isTrue();
        assertThat(issued.pass().clinicArrivalStatus()).isEqualTo("pending_clinic");
        assertThat(issued.pass().neutralClinicStatusLabel()).isEqualTo("En route to Health Room");

        // 3. Non-clinic roles (teacher, schoolAdmin, counselor) and out-of-school health aide are DENIED the clinic queue.
        for (long denied : new long[] {teacher, schoolAdmin, counselor, aideSchoolB}) {
            assertThatThrownBy(() -> clinicHandoffService.listExpectedClinicArrivals(ds, denied, schoolA))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> clinicHandoffService.receiveInClinic(ds, denied, passId))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> clinicHandoffService.returnFromClinic(ds, denied, passId))
                    .isInstanceOf(SecurityException.class);
        }

        // 4. Nurse sees the student in Expected Clinic Arrivals and clicks Receive in Clinic.
        List<PendingClinicArrivalRow> expectedBefore = clinicHandoffService.listExpectedClinicArrivals(ds, nurse, schoolA);
        assertThat(expectedBefore).anySatisfy(row -> {
            assertThat(row.passId()).isEqualTo(passId);
            assertThat(row.studentId()).isEqualTo(studentA);
            assertThat(row.clinicArrivalStatus()).isEqualTo("pending_clinic");
            assertThat(row.clinicVisitId()).isNull();
        });

        PendingClinicArrivalRow received = clinicHandoffService.receiveInClinic(ds, nurse, passId);
        assertThat(received.clinicArrivalStatus()).isEqualTo("arrived_clinic");
        assertThat(received.clinicVisitId()).isNotNull().isPositive();
        long visitId = received.clinicVisitId();

        // Real dbo.health_clinic_visits row exists and is linked to the pass.
        String visitStatus = jdbc.sql("SELECT status FROM dbo.health_clinic_visits WHERE id = ?")
                .param(visitId).query(String.class).single();
        assertThat(visitStatus).isEqualTo("in_clinic");
        Long linkedVisitId = jdbc.sql("SELECT clinic_visit_id FROM dbo.hall_passes WHERE id = ?")
                .param(passId).query(Long.class).single();
        assertThat(linkedVisitId).isEqualTo(visitId);

        // 5. Nurse records confidential Tier-2B clinical data (complaint, vitals, assessment, MAR) AND a Tier-3 clinical note!
        new ActorContextConnection(ds).runAs(nurse, conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE dbo.health_clinic_visits
                       SET chief_complaint_code = ?,
                           assessment_summary = ?,
                           temperature_f = ?,
                           pulse_bpm = ?,
                           spo2_pct = ?
                     WHERE id = ?
                    """)) {
                ps.setString(1, SENTINEL_COMPLAINT);
                ps.setString(2, SENTINEL_ASSESSMENT);
                ps.setBigDecimal(3, new BigDecimal("101.60"));
                ps.setInt(4, 112);
                ps.setInt(5, 96);
                ps.setLong(6, visitId);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
        });

        long medOrderId = healthPhase2Service.createMedicationOrder(ds, nurse, new CreateMedOrderRequest(
                studentA, SENTINEL_MED_NAME, "50 mg", "oral", "prn", "", "Migraine aura", false,
                false, false, "Dr. Patel", LocalDate.now().minusDays(5), LocalDate.now().minusDays(2),
                LocalDate.now().plusMonths(6)));
        healthPhase2Service.recordMarAdministration(ds, nurse, new RecordMarRequest(
                medOrderId, null, visitId, null, "given", null, "Administered in clinic", null));

        long tier3NoteId = clinicalNoteService.createNote(
                ds, DISTRICT_SLUG, nurse, studentA, "nurse_assessment", "RN Clinical Note", SENTINEL_TIER3_NOTE);
        assertThat(tier3NoteId).isPositive();

        // Confirm the nurse CAN read the clinical visit and decrypted Tier-3 note, while teacher & admin CANNOT.
        ClinicDashboardView nurseDash = healthPhase2Service.loadClinicDashboard(ds, nurse, schoolA, LocalDate.now());
        assertThat(nurseDash.inClinic()).anySatisfy(v -> {
            assertThat(v.visitId()).isEqualTo(visitId);
            assertThat(v.chiefComplaintCode()).isEqualTo(SENTINEL_COMPLAINT);
            assertThat(v.assessmentSummary()).isEqualTo(SENTINEL_ASSESSMENT);
        });
        List<DecryptedClinicalNote> nurseNotes = clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, nurse, studentA);
        assertThat(nurseNotes).extracting(DecryptedClinicalNote::bodyPlaintext).contains(SENTINEL_TIER3_NOTE);
        assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, teacher, studentA))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> clinicalNoteService.listDecryptedNotes(ds, DISTRICT_SLUG, schoolAdmin, studentA))
                .isInstanceOf(SecurityException.class);

        // 6. Prove teacher, monitor/kiosk, student portal, AND arrival queue DTOs contain ZERO clinical data!
        List<ActivePassView> teacherPasses = hallPassService.listActivePassesForSchool(ds, teacher, schoolA);
        ActivePassView teacherView = teacherPasses.stream()
                .filter(p -> p.id() == passId)
                .findFirst()
                .orElseThrow();
        assertThat(teacherView.clinicArrivalStatus()).isEqualTo("arrived_clinic");
        assertThat(teacherView.neutralClinicStatusLabel()).isEqualTo("Checked in at Health Room");
        assertZeroClinicalLeakage("Teacher ActivePassView", teacherView.toString());

        ActivePassView studentPortalView = hallPassService.findActivePassForStudent(ds, studentA).orElseThrow();
        assertThat(studentPortalView.clinicArrivalStatus()).isEqualTo("arrived_clinic");
        assertThat(studentPortalView.neutralClinicStatusLabel()).isEqualTo("Checked in at Health Room");
        assertZeroClinicalLeakage("Student ActivePassView", studentPortalView.toString());

        List<PendingClinicArrivalRow> arrivedQueue = clinicHandoffService.listExpectedClinicArrivals(ds, nurse, schoolA);
        PendingClinicArrivalRow queueRow = arrivedQueue.stream()
                .filter(r -> r.passId() == passId)
                .findFirst()
                .orElseThrow();
        assertZeroClinicalLeakage("PendingClinicArrivalRow", queueRow.toString());

        // 7. Nurse checks out clinical visit with confidential actionTaken AND returns student from clinic on E-Pass.
        CheckOutResult checkout = healthPhase2Service.checkOutVisit(ds, nurse, new CheckOutRequest(
                visitId, "returned_to_class", SENTINEL_ACTION, null, null, false));
        assertThat(checkout.status()).isEqualTo("returned_to_class");

        PendingClinicArrivalRow returned = clinicHandoffService.returnFromClinic(ds, nurse, passId);
        assertThat(returned.clinicArrivalStatus()).isEqualTo("returned_from_clinic");
        assertZeroClinicalLeakage("Returned PendingClinicArrivalRow", returned.toString());

        assertThat(hallPassService.findActivePassForStudent(ds, studentA)).isEmpty();
        assertThat(clinicHandoffService.listExpectedClinicArrivals(ds, nurse, schoolA))
                .extracting(PendingClinicArrivalRow::passId)
                .doesNotContain(passId);

        String finalPassState = jdbc.sql("""
                SELECT status + N'|' + clinic_arrival_status
                FROM dbo.hall_passes
                WHERE id = ?
                """).param(passId).query(String.class).single();
        assertThat(finalPassState).isEqualTo("completed|returned_from_clinic");
    }

    @Test
    void nonClinicPassAndDuplicateReceiveAreRejectedCleanly() {
        DestinationOccupancyRow restroom = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "RR-PRIV-1", "1st Floor Restroom", "restroom", 3, 7, true, false, true, 20);
        DestinationOccupancyRow clinicDest = hallPassService.saveDestination(
                ds, schoolAdmin, schoolA, null,
                "CLINIC-DUP", "Nurse Suite", "clinic", 4, 20, true, true, true, 25);

        // Non-clinic pass is invisible to Expected Clinic Arrivals and rejected by receive/return.
        IssuePassResult rrPass = hallPassService.issuePass(
                ds, teacher, schoolA, studentB, sectionA, "Lab 112", restroom.id(), "teacher");
        assertThat(rrPass.outcome()).isEqualTo(PassOutcome.ISSUED);
        assertThat(rrPass.pass().clinicArrivalStatus()).isEqualTo("none");
        assertThat(clinicHandoffService.listExpectedClinicArrivals(ds, nurse, schoolA))
                .extracting(PendingClinicArrivalRow::passId)
                .doesNotContain(rrPass.pass().id());
        assertThatThrownBy(() -> clinicHandoffService.receiveInClinic(ds, nurse, rrPass.pass().id()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> clinicHandoffService.returnFromClinic(ds, nurse, rrPass.pass().id()))
                .isInstanceOf(IllegalArgumentException.class);
        hallPassService.markReturned(ds, teacher, rrPass.pass().id());

        // Duplicate receiveInClinic on the same Clinic E-Pass is rejected without creating a second visit.
        IssuePassResult clinicPass = hallPassService.issuePass(
                ds, teacher, schoolA, studentB, sectionA, "Lab 112", clinicDest.id(), "teacher");
        assertThat(clinicPass.outcome()).isEqualTo(PassOutcome.ISSUED);
        PendingClinicArrivalRow firstReceive = clinicHandoffService.receiveInClinic(ds, nurse, clinicPass.pass().id());
        assertThat(firstReceive.clinicVisitId()).isNotNull();

        int visitsBefore = jdbc.sql("SELECT COUNT(*) FROM dbo.health_clinic_visits WHERE student_id = ?")
                .param(studentB).query(Integer.class).single();
        assertThatThrownBy(() -> clinicHandoffService.receiveInClinic(ds, nurse, clinicPass.pass().id()))
                .isInstanceOf(IllegalArgumentException.class);
        int visitsAfter = jdbc.sql("SELECT COUNT(*) FROM dbo.health_clinic_visits WHERE student_id = ?")
                .param(studentB).query(Integer.class).single();
        assertThat(visitsAfter).isEqualTo(visitsBefore);

        healthPhase2Service.checkOutVisit(ds, nurse, new CheckOutRequest(
                firstReceive.clinicVisitId(), "returned_to_class", "Cleared to return", null, null, false));
        clinicHandoffService.returnFromClinic(ds, nurse, clinicPass.pass().id());
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private static void assertZeroClinicalLeakage(String surface, String serialized) {
        String lower = serialized.toLowerCase(Locale.ROOT);
        for (String secret : List.of(
                SENTINEL_COMPLAINT,
                SENTINEL_ASSESSMENT,
                SENTINEL_ACTION,
                SENTINEL_TIER3_NOTE,
                SENTINEL_MED_NAME,
                "101.6",
                "photophobia",
                "panic_history")) {
            assertThat(lower)
                    .as("%s must NEVER expose clinical value '%s'", surface, secret)
                    .doesNotContain(secret.toLowerCase(Locale.ROOT));
        }
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert(
                "INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                        + email + "', N'" + email + "', N'active')",
                "users");
        jdbc.sql("""
                INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                """).params(uid, schoolId, roleKey).update();
        if (schoolId != null) {
            jdbc.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(uid, schoolId).update();
        }
        return uid;
    }

    private static long studentAt(long schoolId, long yearId, String sisId, String uic, String first, String last) {
        long sid = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) VALUES ("
                        + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                        + first + "', N'" + last + "', '2011-08-22', N'10', N'active')",
                "students");
        jdbc.sql("""
                INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary)
                VALUES (?, ?, ?, N'10', ?, N'active', 1)
                """).params(sid, schoolId, yearId, java.sql.Date.valueOf(LocalDate.now().minusMonths(1))).update();
        return sid;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
