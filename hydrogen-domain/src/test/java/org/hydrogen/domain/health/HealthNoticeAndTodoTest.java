package org.hydrogen.domain.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.documents.TabularReportDocument;
import org.hydrogen.domain.health.HealthModels.AddScreeningRequest;
import org.hydrogen.domain.health.HealthModels.AddWaiverRequest;
import org.hydrogen.domain.health.HealthModels.CreateAlertRequest;
import org.hydrogen.domain.health.HealthNoticeService.ComplianceNoticeDocument;
import org.hydrogen.domain.health.HealthNoticeService.PortalHealthComplianceSummary;
import org.hydrogen.domain.health.HealthNoticeService.QueuedOutreachResult;
import org.hydrogen.domain.home.HealthTodoProvider;
import org.hydrogen.domain.home.HomeReach;
import org.hydrogen.domain.home.HomeReachService;
import org.hydrogen.domain.home.TodoEngine;
import org.hydrogen.domain.home.TodoItem;
import org.hydrogen.domain.portals.PortalAccessService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.state.mi.Michigan2026StatePack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for School Health cross-module integrations ({@code V017}):
 * <ul>
 *   <li>Emergency Action Plan PDF generation ({@code %PDF-}), host-school filtering
 *       ({@code applies_to_host_schools = 1}), and zero Tier-3 clinical note leakage;</li>
 *   <li>Multilingual compliance notices ({@code en}/{@code es} PDF, {@code ar} RTL &amp; {@code bn} UTF-8,
 *       guardian {@code preferred_language} fallback);</li>
 *   <li>FERPA Age-18 transfer-of-rights suppression ({@code suppressed_ferpa_age_18}),
 *       {@code no_contact} &amp; {@code sms_opted_out_at} suppression ({@code suppressed_opt_out}),
 *       and persisted {@code language_code} / {@code rendered_body_text};</li>
 *   <li>Read-only Parent/Student Portal compliance summary;</li>
 *   <li>All 5 Health Smart Home To-Dos with permission gating, school scoping, and
 *       {@code dbo.district_modules('health') = 0} fail-closed behavior.</li>
 * </ul>
 */
class HealthNoticeAndTodoTest {

    private static final ZoneId DETROIT = PortalAccessService.DISTRICT_ZONE;
    private static final LocalDate TEST_TODAY = LocalDate.of(2026, 12, 10);
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-10T15:00:00Z"), DETROIT);

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;
    private static HealthAccessService access;
    private static HealthClinicalNoteService clinicalNotes;
    private static HealthPhase1Service healthPhase1;
    private static HealthNoticeService noticeService;
    private static HomeReachService reachService;
    private static HealthTodoProvider todoProvider;

    private static long schoolA;
    private static long hostSchool;
    private static long yearCurrent;

    private static long nurse;
    private static long registrarA;
    private static long teacherA;
    private static long hostTeacher;

    private static long hostedStudent;
    private static long kinderStudent;
    private static long adultStudent;
    private static long minorOutreachStudent;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("health_hi");
        TenantDescriptor tenant = new TenantDescriptor(
                "health-hi", "Health Integration District", Set.of("health-hi.test"),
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

        StudentScopeService studentScope = new StudentScopeService();
        access = new HealthAccessService(studentScope);
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        clinicalNotes = new HealthClinicalNoteService(access, cipher);
        Michigan2026StatePack statePack = new Michigan2026StatePack();
        healthPhase1 = new HealthPhase1Service(access, clinicalNotes, statePack);
        noticeService = new HealthNoticeService(
                access, healthPhase1, statePack, new PdfDocumentRenderer(), FIXED_CLOCK, DETROIT);
        reachService = new HomeReachService(studentScope);
        todoProvider = new HealthTodoProvider(statePack, DETROIT);

        long district = insert(
                "INSERT INTO dbo.districts (slug, name) VALUES (N'health-hi', N'Health Integration District')",
                "districts");
        schoolA = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + district + ", N'Maple Elementary', N'05101')",
                "schools");
        hostSchool = insert(
                "INSERT INTO dbo.schools (district_id, name, entity_type, state_school_code) VALUES ("
                        + district + ", N'Riverbend Tech Campus', N'unique_education_provider', N'05901')",
                "schools");
        yearCurrent = insert(
                "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                        + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)",
                "school_years");

        nurse = userWithRole("nurse@hi.test", "school_nurse", null);
        registrarA = userWithRole("reg@hi.test", "registrar", schoolA);
        teacherA = userWithRole("teacher@hi.test", "teacher", schoolA);
        hostTeacher = userWithRole("host.teacher@hi.test", "teacher", hostSchool);

        hostedStudent = studentAt(
                schoolA, yearCurrent, "HI-1001", "9950100001", "Liam", "Brooks", "11", LocalDate.of(2010, 1, 20));
        kinderStudent = studentAt(
                schoolA, yearCurrent, "HI-1002", "9950100002", "Maya", "Solis", "K", LocalDate.of(2020, 4, 15));
        adultStudent = studentAt(
                schoolA, yearCurrent, "HI-1003", "9950100003", "Jordan", "Reed", "12", LocalDate.of(2007, 5, 1));
        minorOutreachStudent = studentAt(
                schoolA, yearCurrent, "HI-1004", "9950100004", "Amina", "Hassan", "07", LocalDate.of(2014, 9, 10));

        // Seed home and host sections for hostedStudent so hostTeacher has host-school-only Tier-1 access.
        long term = insert(
                "INSERT INTO dbo.terms (school_year_id, name, starts_on, ends_on) VALUES ("
                        + yearCurrent + ", N'Full Year', '2026-08-25', '2027-06-12')",
                "terms");
        long course = insert(
                "INSERT INTO dbo.courses (district_id, school_id, course_code, title, credits) VALUES ("
                        + district + ", " + schoolA + ", N'CTE-200', N'Robotics Lab', 1.00)",
                "courses");
        long hostSection = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, host_school_id, course_id, section_number) "
                        + "VALUES (" + yearCurrent + ", " + term + ", " + schoolA + ", " + hostSchool + ", " + course + ", N'01')",
                "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(hostSection, hostTeacher).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(hostedStudent, hostSection).update();

        long homeSection = insert(
                "INSERT INTO dbo.sections (school_year_id, term_id, school_id, course_id, section_number) "
                        + "VALUES (" + yearCurrent + ", " + term + ", " + schoolA + ", " + course + ", N'02')",
                "sections");
        jdbc.sql("INSERT INTO dbo.section_teachers (section_id, user_id, teacher_role, active) VALUES (?, ?, N'primary', 1)")
                .params(homeSection, teacherA).update();
        jdbc.sql("INSERT INTO dbo.student_schedules (student_id, section_id, start_date, status) VALUES (?, ?, '2026-08-25', N'active')")
                .params(hostedStudent, homeSection).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void actionPlanPdfStartsWithPdfHeaderHonorsHostSchoolFilterAndExcludesTier3Notes() {
        healthPhase1.createAlert(ds, nurse, new CreateAlertRequest(
                hostedStudent, "severe_allergy", "life_threatening", "Severe Allergy - EpiPen", "Allergy",
                "Administer EpiPen immediately and call 911.", "Clinic cabinet A", true, null));
        healthPhase1.createAlert(ds, nurse, new CreateAlertRequest(
                hostedStudent, "other_safety", "standard", "Home Building Check-In", "Check-In",
                "Check in with home campus nurse at noon.", null, false, null));

        jdbc.sql("""
                        INSERT INTO dbo.emergency_contacts
                            (student_id, first_name, last_name, relationship, phone_primary, priority, can_pick_up)
                        VALUES (?, N'Elena', N'Brooks', N'Aunt', N'313-555-0199', 1, 1)
                        """)
                .param(hostedStudent).update();

        String secretTier3 = "Confidential Tier-3 nurse note: private counseling details.";
        clinicalNotes.createNote(ds, "health-hi", nurse, hostedStudent, "nurse_assessment", "Private", secretTier3);

        // Home nurse gets valid PDF with both alerts + emergency contact, and ZERO Tier-3 note text.
        byte[] nursePdf = noticeService.renderActionPlanPdf(ds, nurse, "Health Integration District", hostedStudent);
        assertThat(nursePdf.length).isGreaterThan(500);
        assertThat(new String(nursePdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        TabularReportDocument nurseDoc = noticeService.buildActionPlanDocument(
                ds, nurse, "Health Integration District", hostedStudent);
        String nurseText = flattenRows(nurseDoc);
        assertThat(nurseText)
                .contains("Severe Allergy - EpiPen")
                .contains("Clinic cabinet A")
                .contains("Home Building Check-In")
                .contains("Elena Brooks")
                .doesNotContain("private counseling details")
                .doesNotContain("Confidential Tier-3");

        // Host teacher gets valid PDF with ONLY applies_to_host_schools = 1 alert!
        byte[] hostPdf = noticeService.renderActionPlanPdf(ds, hostTeacher, "Health Integration District", hostedStudent);
        assertThat(new String(hostPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        TabularReportDocument hostDoc = noticeService.buildActionPlanDocument(
                ds, hostTeacher, "Health Integration District", hostedStudent);
        String hostText = flattenRows(hostDoc);
        assertThat(hostText)
                .contains("Severe Allergy - EpiPen")
                .doesNotContain("Home Building Check-In")
                .doesNotContain("private counseling details");

        // Host teacher is denied Tier-1 access to an unrelated student they do not teach.
        assertThatThrownBy(() -> noticeService.renderActionPlanPdf(
                ds, hostTeacher, "Health Integration District", kinderStudent))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void multilingualComplianceNoticesRenderEnEsPdfAndArBnUtf8() {
        // Attach a primary guardian whose preferred_language is Arabic to verify auto-detection.
        long arabicGuardian = insert(
                "INSERT INTO dbo.guardians (first_name, last_name, email, preferred_language) "
                        + "VALUES (N'Fatima', N'Solis', N'fatima.solis@hi.test', N'Arabic')",
                "guardians");
        jdbc.sql("""
                        INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json)
                        VALUES (?, ?, N'Mother', 1, N'[]')
                        """)
                .params(kinderStudent, arabicGuardian).update();

        // Default language picks up guardian preferred_language -> ar (RTL, UTF-8 Arabic, PDF cleanly rejected).
        ComplianceNoticeDocument autoNotice = noticeService.buildComplianceNotice(
                ds, nurse, "Health Integration District", kinderStudent, "combined", null);
        assertThat(autoNotice.languageCode()).isEqualTo("ar");
        assertThat(autoNotice.rtl()).isTrue();
        assertThat(autoNotice.pdfSupported()).isFalse();
        assertThat(autoNotice.heading()).contains("\u0625\u0634\u0639\u0627\u0631");
        assertThatThrownBy(() -> noticeService.renderComplianceLetterPdf(
                ds, nurse, "Health Integration District", kinderStudent, "combined", "ar"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("compliance-notice?lang=ar");

        // Bengali -> UTF-8 Bengali, LTR, PDF cleanly rejected.
        ComplianceNoticeDocument bnNotice = noticeService.buildComplianceNotice(
                ds, nurse, "Health Integration District", kinderStudent, "mcir", "Bengali");
        assertThat(bnNotice.languageCode()).isEqualTo("bn");
        assertThat(bnNotice.rtl()).isFalse();
        assertThat(bnNotice.pdfSupported()).isFalse();
        assertThat(bnNotice.heading()).contains("\u099f\u09bf\u0995\u09be");
        assertThatThrownBy(() -> noticeService.renderComplianceLetterPdf(
                ds, nurse, "Health Integration District", kinderStudent, "mcir", "bn"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("compliance-notice?lang=bn");

        // English & Spanish -> valid %PDF- letters!
        byte[] enPdf = noticeService.renderComplianceLetterPdf(
                ds, nurse, "Health Integration District", kinderStudent, "combined", "en");
        assertThat(new String(enPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        byte[] esPdf = noticeService.renderComplianceLetterPdf(
                ds, nurse, "Health Integration District", kinderStudent, "combined", "es");
        assertThat(new String(esPdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
    }

    @Test
    void queueOutreachNoticeEnforcesFerpaAge18NoContactAndSmsOptOutAndPersistsLanguage() {
        // 1. FERPA Age-18 student without active waiver -> status = suppressed_ferpa_age_18!
        long adultGuardian = insert(
                "INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) "
                        + "VALUES (N'Pat', N'Reed', N'pat.reed@hi.test', N'3135550111', N'en')",
                "guardians");
        jdbc.sql("""
                        INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json)
                        VALUES (?, ?, N'Parent', 1, N'[]')
                        """)
                .params(adultStudent, adultGuardian).update();

        QueuedOutreachResult blockedRes = noticeService.queueOutreachNotice(
                ds, nurse, adultStudent, "mcir", null);
        assertThat(blockedRes.queuedCount()).isZero();
        assertThat(blockedRes.suppressedFerpaAge18Count()).isEqualTo(1);

        String dbStatus = jdbc.sql("SELECT status FROM dbo.outreach_deliveries WHERE broadcast_id = ?")
                .param(blockedRes.broadcastId()).query(String.class).single();
        String dbLang = jdbc.sql("SELECT language_code FROM dbo.outreach_deliveries WHERE broadcast_id = ?")
                .param(blockedRes.broadcastId()).query(String.class).single();
        String dbBody = jdbc.sql("SELECT rendered_body_text FROM dbo.outreach_deliveries WHERE broadcast_id = ?")
                .param(blockedRes.broadcastId()).query(String.class).single();
        assertThat(dbStatus).isEqualTo("suppressed_ferpa_age_18");
        assertThat(dbLang).isEqualTo("en");
        assertThat(dbBody).contains("Jordan Reed");

        // Grant active FERPA adult waiver -> subsequent notice queues normally!
        jdbc.sql("""
                        INSERT INTO dbo.student_ferpa_waivers
                            (student_id, guardian_id, waiver_type, effective_on, recorded_by_user_id)
                        VALUES (?, ?, N'student_consent', '2026-12-01', ?)
                        """)
                .params(adultStudent, adultGuardian, nurse).update();

        QueuedOutreachResult allowedRes = noticeService.queueOutreachNotice(
                ds, nurse, adultStudent, "mcir", "en");
        assertThat(allowedRes.suppressedFerpaAge18Count()).isZero();
        assertThat(allowedRes.queuedCount()).isEqualTo(2); // SMS + email both queued

        // 2. Minor student: no_contact guardian + sms_opted_out_at guardian + eligible Spanish guardian.
        long noContactGuardian = insert(
                "INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) "
                        + "VALUES (N'Blocked', N'Parent', N'blocked@hi.test', N'3135550222', N'en')",
                "guardians");
        jdbc.sql("""
                        INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json)
                        VALUES (?, ?, N'Parent', 1, N'["no_contact"]')
                        """)
                .params(minorOutreachStudent, noContactGuardian).update();

        long smsOptedOutGuardian = insert(
                "INSERT INTO dbo.guardians (first_name, last_name, phone_mobile, preferred_language, sms_opted_out_at) "
                        + "VALUES (N'OptedOut', N'Parent', N'3135550333', N'en', SYSUTCDATETIME())",
                "guardians");
        jdbc.sql("""
                        INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json)
                        VALUES (?, ?, N'Parent', 2, N'[]')
                        """)
                .params(minorOutreachStudent, smsOptedOutGuardian).update();

        long spanishGuardian = insert(
                "INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) "
                        + "VALUES (N'Rosa', N'Hassan', N'rosa.hassan@hi.test', N'3135550444', N'Spanish')",
                "guardians");
        jdbc.sql("""
                        INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json)
                        VALUES (?, ?, N'Mother', 3, N'[]')
                        """)
                .params(minorOutreachStudent, spanishGuardian).update();

        QueuedOutreachResult minorRes = noticeService.queueOutreachNotice(
                ds, nurse, minorOutreachStudent, "mcir", null);
        assertThat(minorRes.suppressedFerpaAge18Count()).isZero();
        assertThat(minorRes.suppressedOptOutCount()).isEqualTo(2);
        assertThat(minorRes.queuedCount()).isEqualTo(2);

        List<String> noContactStatuses = jdbc.sql(
                        "SELECT status FROM dbo.outreach_deliveries WHERE broadcast_id = ? AND guardian_id = ?")
                .params(minorRes.broadcastId(), noContactGuardian).query(String.class).list();
        assertThat(noContactStatuses).containsExactly("suppressed_opt_out");

        List<String> optOutStatuses = jdbc.sql(
                        "SELECT status FROM dbo.outreach_deliveries WHERE broadcast_id = ? AND guardian_id = ?")
                .params(minorRes.broadcastId(), smsOptedOutGuardian).query(String.class).list();
        assertThat(optOutStatuses).containsExactly("suppressed_opt_out");

        List<String> spanishLangs = jdbc.sql(
                        "SELECT language_code FROM dbo.outreach_deliveries WHERE broadcast_id = ? AND guardian_id = ?")
                .params(minorRes.broadcastId(), spanishGuardian).query(String.class).list();
        assertThat(spanishLangs).containsOnly("es");

        String spanishBody = jdbc.sql(
                        "SELECT TOP (1) rendered_body_text FROM dbo.outreach_deliveries WHERE broadcast_id = ? AND guardian_id = ?")
                .params(minorRes.broadcastId(), spanishGuardian).query(String.class).single();
        assertThat(spanishBody).contains("Aviso de Cumplimiento de Vacunas Escolares");

        // Unauthorized teacher cannot queue compliance notices.
        assertThatThrownBy(() -> noticeService.queueOutreachNotice(ds, teacherA, minorOutreachStudent, "mcir", "en"))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void portalComplianceSummaryIsReadOnlyAndHonorsModuleSwitch() {
        healthPhase1.addWaiver(ds, nurse, new AddWaiverRequest(
                minorOutreachStudent, "nonmedical_religious", List.of("ALL"), true, "MI-82",
                LocalDate.of(2026, 8, 20), null, false, LocalDate.of(2026, 8, 20), null, "grade_7"));
        healthPhase1.recordScreening(ds, nurse, new AddScreeningRequest(
                kinderStudent, "vision", LocalDate.of(2026, 9, 10), "pass", null, "lhd", "Health Dept", null));

        PortalHealthComplianceSummary g7Summary = noticeService.loadPortalComplianceSummary(ds, minorOutreachStudent);
        assertThat(g7Summary.moduleEnabled()).isTrue();
        assertThat(g7Summary.mcirStatus()).isEqualTo("waiver");
        assertThat(g7Summary.hasActiveWaiver()).isTrue();
        assertThat(g7Summary.missingVaccineGroups()).isEmpty();

        PortalHealthComplianceSummary kSummary = noticeService.loadPortalComplianceSummary(ds, kinderStudent);
        assertThat(kSummary.moduleEnabled()).isTrue();
        assertThat(kSummary.kindergartenScreeningRequired()).isTrue();
        assertThat(kSummary.visionScreeningComplete()).isTrue();
        assertThat(kSummary.hearingScreeningComplete()).isFalse();
        assertThat(kSummary.dentalKohaComplete()).isFalse();
        assertThat(kSummary.missingScreenings()).containsExactlyInAnyOrder("hearing", "dental_koha");

        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'health'").update();
        try {
            assertThat(noticeService.loadPortalComplianceSummary(ds, kinderStudent).moduleEnabled()).isFalse();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'health'").update();
        }
    }

    @Test
    void allFiveHealthTodosFireAccuratelyAndRespectPermissionsAndModuleSwitch() {
        // Seed provisional expiring student (within 14 days of TEST_TODAY) + incomplete reportable student.
        long provisionalStudent = studentAt(
                schoolA, yearCurrent, "HI-2001", "9950200001", "Sam", "Rivera", "K", LocalDate.of(2020, 6, 1));
        jdbc.sql("""
                        INSERT INTO dbo.health_mcir_statuses
                            (student_id, school_id, school_year_id, reportable_cohort, mcir_status,
                             status_source, provisional_next_due_on)
                        VALUES (?, ?, ?, N'kindergarten_entry', N'provisional', N'mcir_import', ?)
                        """)
                .params(provisionalStudent, schoolA, yearCurrent, TEST_TODAY.plusDays(7)).update();

        // Seed active scheduled medication order with NO MAR row today.
        long orderId = insert("INSERT INTO dbo.health_medication_orders "
                + "(student_id, school_id, school_year_id, medication_name, dosage_text, route, schedule_type, is_controlled, status, starts_on, created_by_user_id) "
                + "VALUES (" + kinderStudent + ", " + schoolA + ", " + yearCurrent
                + ", N'Albuterol Daily', N'2 puffs', N'inhaled', N'scheduled', 0, N'active', '2026-08-25', " + nurse + ")",
                "health_medication_orders");

        // Seed two inventory lots: one expiring within 30 days (building stock) and one low stock.
        jdbc.sql("""
                        INSERT INTO dbo.health_medication_inventory
                            (school_id, student_id, medication_order_id, medication_name, is_controlled,
                             expires_on, storage_location, unit_label, quantity_on_hand, low_stock_threshold, active)
                        VALUES (?, NULL, NULL, N'EpiPen Building Stock', 0, ?, N'Clinic Cabinet 1', N'auto-injector', 4.00, 1.00, 1)
                        """)
                .params(schoolA, TEST_TODAY.plusDays(15)).update();
        jdbc.sql("""
                        INSERT INTO dbo.health_medication_inventory
                            (school_id, student_id, medication_order_id, medication_name, is_controlled,
                             expires_on, storage_location, unit_label, quantity_on_hand, low_stock_threshold, active)
                        VALUES (?, ?, ?, N'Albuterol Inhaler', 0, ?, N'Clinic Cabinet 2', N'dose', 2.00, 5.00, 1)
                        """)
                .params(schoolA, kinderStudent, orderId, TEST_TODAY.plusDays(180)).update();

        // 1. School Nurse receives ALL 6 Health To-Dos (including MCL 380.1179a stock epi readiness) with valid keys.
        HomeReach nurseReach = reachService.reachOf(ds, nurse);
        List<TodoItem> nurseTodos = todoProvider.evaluate(ds, nurseReach, TEST_TODAY);
        assertThat(nurseTodos).extracting(TodoItem::ruleId).containsExactlyInAnyOrder(
                HealthTodoProvider.RULE_MCIR_THRESHOLD_RISK,
                HealthTodoProvider.RULE_PROVISIONAL_EXPIRING,
                HealthTodoProvider.RULE_K_SCREENING_MISSING,
                HealthTodoProvider.RULE_MED_DUE_OVERDUE,
                HealthTodoProvider.RULE_MED_EXPIRING,
                HealthTodoProvider.RULE_STOCK_EPI_READINESS);
        assertThat(nurseTodos).allSatisfy(item ->
                assertThat(TodoEngine.KEY.matcher(item.key()).matches()).isTrue());

        TodoItem medExpiring = nurseTodos.stream()
                .filter(i -> HealthTodoProvider.RULE_MED_EXPIRING.equals(i.ruleId()))
                .findFirst().orElseThrow();
        assertThat(medExpiring.count()).isGreaterThanOrEqualTo(2);
        assertThat(medExpiring.href()).startsWith("/health/medications");

        TodoItem medDue = nurseTodos.stream()
                .filter(i -> HealthTodoProvider.RULE_MED_DUE_OVERDUE.equals(i.ruleId()))
                .findFirst().orElseThrow();
        assertThat(medDue.count()).isEqualTo(1);
        assertThat(medDue.href()).startsWith("/health/medications");

        TodoItem stockEpi = nurseTodos.stream()
                .filter(i -> HealthTodoProvider.RULE_STOCK_EPI_READINESS.equals(i.ruleId()))
                .findFirst().orElseThrow();
        assertThat(stockEpi.count()).isEqualTo(2);
        assertThat(stockEpi.href()).startsWith("/health/medications");

        // Satisfying >=2 unexpired stock epi doses and >=2 active trained staff clears the stock-epi To-Do!
        jdbc.sql("""
                        INSERT INTO dbo.health_emergency_stock_inventory
                            (school_id, agent_kind, lot_number, expires_on, location_label, quantity_on_hand, status, recorded_by_user_id)
                        VALUES (?, N'epinephrine_adult', N'EPI-TODO-1', ?, N'Clinic Cabinet', 2, N'active', ?)
                        """)
                .params(schoolA, TEST_TODAY.plusMonths(6), nurse).update();
        jdbc.sql("""
                        INSERT INTO dbo.health_trained_staff
                            (school_id, user_id, training_kind, certified_on, expires_on, status)
                        VALUES (?, ?, N'epinephrine_auto_injector', ?, ?, N'active'),
                               (?, ?, N'epinephrine_auto_injector', ?, ?, N'active')
                        """)
                .params(schoolA, nurse, TEST_TODAY.minusMonths(1), TEST_TODAY.plusMonths(11),
                        schoolA, teacherA, TEST_TODAY.minusMonths(1), TEST_TODAY.plusMonths(11))
                .update();
        List<TodoItem> afterStockEpi = todoProvider.evaluate(ds, nurseReach, TEST_TODAY);
        assertThat(afterStockEpi).extracting(TodoItem::ruleId)
                .doesNotContain(HealthTodoProvider.RULE_STOCK_EPI_READINESS);

        // Recording a 'given' MAR row today clears the scheduled med due To-Do!
        jdbc.sql("""
                        INSERT INTO dbo.health_mar_administrations
                            (student_id, school_id, medication_order_id, administered_at, outcome, dose_quantity, administered_by_user_id)
                        VALUES (?, ?, ?, '2026-12-10T15:30:00', N'given', 1.00, ?)
                        """)
                .params(kinderStudent, schoolA, orderId, nurse).update();
        List<TodoItem> afterMar = todoProvider.evaluate(ds, nurseReach, TEST_TODAY);
        assertThat(afterMar).extracting(TodoItem::ruleId)
                .doesNotContain(HealthTodoProvider.RULE_MED_DUE_OVERDUE);

        // 2. Registrar receives ONLY the 3 Tier-2A To-Dos (never MAR / inventory).
        HomeReach regReach = reachService.reachOf(ds, registrarA);
        List<TodoItem> regTodos = todoProvider.evaluate(ds, regReach, TEST_TODAY);
        assertThat(regTodos).extracting(TodoItem::ruleId).containsExactlyInAnyOrder(
                HealthTodoProvider.RULE_MCIR_THRESHOLD_RISK,
                HealthTodoProvider.RULE_PROVISIONAL_EXPIRING,
                HealthTodoProvider.RULE_K_SCREENING_MISSING);

        // 3. Teacher lacks all todos.health_* permissions -> empty list!
        HomeReach teacherReach = reachService.reachOf(ds, teacherA);
        assertThat(todoProvider.evaluate(ds, teacherReach, TEST_TODAY)).isEmpty();

        // 4. Module kill-switch (dbo.district_modules('health') = 0) -> empty list even for nurse!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'health'").update();
        try {
            assertThat(todoProvider.evaluate(ds, nurseReach, TEST_TODAY)).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'health'").update();
        }
    }

    private static String flattenRows(TabularReportDocument doc) {
        StringBuilder sb = new StringBuilder();
        sb.append(doc.title()).append(' ').append(doc.subtitle()).append('\n');
        for (List<String> row : doc.rows()) {
            for (String cell : row) {
                sb.append(cell).append(" | ");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static long userWithRole(String email, String roleKey, Long schoolId) {
        long uid = insert("INSERT INTO dbo.users (email, display_name, status) VALUES (N'"
                + email + "', N'" + email + "', N'active')", "users");
        jdbc.sql("INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active) "
                        + "SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?")
                .params(uid, schoolId, roleKey).update();
        return uid;
    }

    private static long studentAt(long schoolId, long yearId, String sisId, String uic,
                                  String first, String last, String grade, LocalDate dob) {
        long id = insert("INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                + "VALUES (" + schoolId + ", N'" + sisId + "', N'" + uic + "', N'" + uic + "', N'"
                + first + "', N'" + last + "', '" + dob + "', N'" + grade + "', N'active')", "students");
        jdbc.sql("INSERT INTO dbo.enrollments (student_id, school_id, school_year_id, grade_level, start_date, status, is_primary) "
                        + "VALUES (?, ?, ?, ?, '2026-08-25', N'active', 1)")
                .params(id, schoolId, yearId, grade).update();
        return id;
    }

    private static long insert(String sql, String table) {
        jdbc.sql(sql).update();
        return jdbc.sql("SELECT MAX(id) FROM dbo." + table).query(Long.class).single();
    }
}
