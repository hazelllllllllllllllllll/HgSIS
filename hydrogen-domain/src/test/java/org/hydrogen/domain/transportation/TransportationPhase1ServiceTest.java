package org.hydrogen.domain.transportation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.query.SisQueryRunner;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.roles.RoleRepository;
import org.hydrogen.domain.roles.RoleService;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.transportation.TransportationModels.*;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.EnvelopeCryptoException;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.spi.transportation.TransportationCompliancePack;
import org.hydrogen.state.mi.transportation.MichiganTransportationPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for Transportation &amp; Daily Dismissal Phase 1 ({@code V022} + {@code V023}):
 * <ul>
 *   <li>Post-V022 roles ({@code transportation_coordinator}, {@code bus_driver}) &amp; 14 permissions (sort 700-830);</li>
 *   <li>Split-custody Mon-Fri {@code days_mask}, mid-day shuttle, and weekday overlap rejection;</li>
 *   <li>Route-only {@code bus_driver} isolation in Java and {@code reporting_transportation.*};</li>
 *   <li>Tier-3 McKinney-Vento AES-256-GCM encryption, SHA-256-only audit trigger, AAD tamper rejection
 *       ({@link EnvelopeCryptoException}), and fail-closed {@code sis_ai_mode = 1} AI firewall;</li>
 *   <li>Traversa &amp; Polyplot CSV export (zero McKinney-Vento leak, formula neutralization, street splitting)
 *       and dry-run/commit import respecting {@code manual_lock = 1};</li>
 *   <li>Michigan SE-4159 Count Week certification lock &amp; SE-4094 IEP-to-Specialized-Route reconciliation;</li>
 *   <li>Zero-egress Driver Route Safety Roster PDF ({@code %PDF-}), multilingual PM Bus Delay Outreach
 *       (early-dismissal exclusion + FERPA Age-18 suppression), and module kill-switch.</li>
 * </ul>
 */
class TransportationPhase1ServiceTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    private static String dbName;
    private static TenantDescriptor tenant;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static TransportationAccessService access;
    private static TransportationConfidentialService confidential;
    private static TransportationService transport;

    private static long schoolA;
    private static long yearCurrent;

    private static long coordinator;
    private static long liaison;
    private static long schoolAdmin;
    private static long registrar;
    private static long teacher;
    private static long driver1;
    private static long driver2;

    private static long studentSplit;
    private static long studentLocked;
    private static long studentIepMissing;
    private static long studentNoIepSpec;
    private static long studentAdult;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("transport_p1");
        tenant = new TenantDescriptor(
                "trn-a", "Oakridge District", Set.of("trn-a.test"),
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

        access = new TransportationAccessService(new StudentScopeService());
        DistrictEnvelopeCipher cipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        confidential = new TransportationConfidentialService(access, cipher);
        transport = new TransportationService(
                access, confidential, new TransportationVendorCodec(),
                new MichiganTransportationPack(), new PdfDocumentRenderer(),
                Clock.system(DETROIT), DETROIT);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'trn-a', N'Oakridge District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'04210')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        coordinator = userWithRole("coord@trn.test", "transportation_coordinator", null);
        liaison = userWithRole("liaison@trn.test", "student_stability_liaison", null);
        schoolAdmin = userWithRole("sadmin@trn.test", "school_admin", schoolA);
        registrar = userWithRole("reg@trn.test", "registrar", schoolA);
        teacher = userWithRole("teacher@trn.test", "teacher", schoolA);
        driver1 = userWithRole("driver1@trn.test", "bus_driver", null);
        driver2 = userWithRole("driver2@trn.test", "bus_driver", null);

        studentSplit = studentAt(schoolA, yearCurrent, "T-1001", "9950100001", "Maya", "Patel", "02", LocalDate.of(2018, 5, 12));
        studentLocked = studentAt(schoolA, yearCurrent, "T-1002", "9950100002", "Noah", "Rivera", "04", LocalDate.of(2016, 3, 20));
        studentIepMissing = studentAt(schoolA, yearCurrent, "T-1003", "9950100003", "Amir", "Khoury", "03", LocalDate.of(2017, 9, 4));
        studentNoIepSpec = studentAt(schoolA, yearCurrent, "T-1004", "9950100004", "Zoe", "Taylor", "K", LocalDate.of(2020, 8, 10));
        studentAdult = studentAt(schoolA, yearCurrent, "T-1005", "9950100005", "Alex", "Jordan", "12", LocalDate.of(2005, 1, 15));

        // Seed residential household with Michigan address on standard student for Polyplot/Traversa export testing.
        long hh = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'12345 North Telegraph Road Apt 2B', N'Dearborn', N'MI', N'48124')", "households");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)").params(hh, studentIepMissing).update();
        // Raw shelter address on studentSplit (who holds an active confidential arrangement — must be suppressed in CSV!).
        long hhShelter = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'777 Safe Haven Court', N'Dearborn', N'MI', N'48124')", "households");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)").params(hhShelter, studentSplit).update();
        // Formula-injection test address on studentLocked.
        long hh2 = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'=CMD|calc', N'Detroit', N'MI', N'48201')", "households");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)").params(hh2, studentLocked).update();

        // Seed Tier-1 health alert with applies_to_transportation = 1 on studentSplit.
        jdbc.sql("""
                        INSERT INTO dbo.health_alerts (
                            student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                            action_summary, rescue_med_location, applies_to_host_schools, applies_to_transportation, active
                        ) VALUES (?, ?, N'severe_allergy', N'life_threatening', N'Severe Allergy · EpiPen', N'Allergy',
                                  N'Administer EpiPen and call 911.', N'Backpack front pocket', 1, 1, 1)
                        """).params(studentSplit, schoolA).update();

        // Seed Spanish guardian on studentSplit and English guardian on studentAdult (no FERPA waiver).
        long gEs = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) "
                + "VALUES (N'Priya', N'Patel', N'priya@example.test', N'+13135550101', N'es')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, flags_json) "
                        + "VALUES (?, ?, N'Mother', N'[\"pickup_allowed\"]')")
                .params(studentSplit, gEs).update();

        long gAdult = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile, preferred_language) "
                + "VALUES (N'Sam', N'Jordan', N'sam@example.test', N'+13135550109', N'en')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, flags_json) "
                        + "VALUES (?, ?, N'Parent', N'[]')")
                .params(studentAdult, gAdult).update();

        // Seed active IEP with specialized_transportation_required = 1 for studentIepMissing.
        jdbc.sql("""
                        INSERT INTO dbo.support_plans (
                            student_id, school_id, plan_type, status, specialized_transportation_required
                        ) VALUES (?, ?, N'iep', N'active', 1)
                        """).params(studentIepMissing, schoolA).update();
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void v022SeedsRolesPermissionsAndBlocksSchoolAdminEscalation() {
        int trnPerms = jdbc.sql(
                        "SELECT COUNT(*) FROM dbo.permissions WHERE (permission_key LIKE N'transportation.%' OR permission_key LIKE N'todos.transport_%') AND sort_order BETWEEN 700 AND 830")
                .query(Integer.class).single();
        assertThat(trnPerms).isEqualTo(14);

        List<String> driverPerms = jdbc.sql("""
                        SELECT rp.permission_key
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = N'bus_driver'
                        """).query(String.class).list();
        assertThat(driverPerms).containsExactly("transportation.driver_roster");

        RoleService roleService = new RoleService(new RoleRepository());
        long coordRoleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = N'transportation_coordinator'")
                .query(Long.class).single();
        long driverRoleId = jdbc.sql("SELECT id FROM dbo.roles WHERE role_key = N'bus_driver'")
                .query(Long.class).single();
        assertThatThrownBy(() -> roleService.assignRole(ds, schoolAdmin, teacher, coordRoleId, schoolA))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> roleService.assignRole(ds, schoolAdmin, teacher, driverRoleId, schoolA))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void splitCustodyDriverIsolationConfidentialEncryptionVendorSyncCompliancePdfAndOutreach() throws Exception {
        // 1. Create routes & stops; assign driver1 to R-14 AM/PM and driver2 to R-08 AM.
        long r14Am = transport.createRoute(ds, coordinator, new CreateRouteRequest(
                schoolA, "R-14", "Maple Run AM", "14", "am", "regular_vocational", 48, driver1, "Driver One", null));
        long r08Am = transport.createRoute(ds, coordinator, new CreateRouteRequest(
                schoolA, "R-08", "Daycare Run AM", "08", "am", "regular_vocational", 48, driver2, "Driver Two", null));
        long r14Pm = transport.createRoute(ds, coordinator, new CreateRouteRequest(
                schoolA, "R-14", "Maple Run PM", "14", "pm", "regular_vocational", 48, driver1, "Driver One", null));
        long rCte = transport.createRoute(ds, coordinator, new CreateRouteRequest(
                schoolA, "CTE-1", "Career Center Shuttle", "22", "midday_shuttle", "regular_vocational", 36, null, "Shuttle Driver", null));
        long rSpec = transport.createRoute(ds, coordinator, new CreateRouteRequest(
                schoolA, "SE-01", "Specialized Lift Bus", "51", "am", "specialized_se", 14, null, "Spec Driver", null));

        long stop1 = transport.createStop(ds, coordinator, new CreateStopRequest(
                r14Am, "S-101", 1, "Oak & 4th", "400 Oak St", LocalTime.of(7, 42), false));
        long stop2 = transport.createStop(ds, coordinator, new CreateStopRequest(
                r08Am, "S-201", 1, "Maple Daycare", "200 Maple Rd", LocalTime.of(7, 51), false));

        // 2. Split-custody AM (MWF=21 on R-14, TuTh=10 on R-08) + PM (Mon-Fri=31) + Mid-Day Shuttle succeed!
        LocalDate eff = LocalDate.now(DETROIT).minusDays(5);
        transport.upsertStudentProfile(ds, coordinator, new UpsertProfileRequest(
                studentSplit, "eligible", "bus", "bus", "CL-42", true,
                List.of("curb_to_curb", "front_seat"), false, "Hand-to-hand at Oak & 4th"));
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentSplit, "am", r14Am, stop1, 21, eff, null, "manual", false));
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentSplit, "am", r08Am, stop2, 10, eff, null, "manual", false));
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentSplit, "pm", r14Pm, null, 31, eff, null, "manual", false));
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentSplit, "midday_shuttle", rCte, null, 31, eff, null, "manual", false));

        // Overlapping AM assignment on Monday (bit 1) is rejected cleanly!
        assertThatThrownBy(() -> transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentSplit, "am", r08Am, stop2, 1, eff, null, "manual", false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Overlapping");

        // Assign studentLocked with manual_lock = 1 on R-08 AM (so driver1 does NOT see studentLocked, and vendor CSV cannot overwrite!).
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentLocked, "am", r08Am, stop2, 31, eff, null, "manual", true));
        // Assign studentAdult + studentLocked on PM R-14 for outreach test.
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentAdult, "pm", r14Pm, null, 31, eff, null, "manual", false));
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentLocked, "pm", r14Pm, null, 31, eff, null, "manual", true));
        // Assign studentNoIepSpec to specialized_se route WITHOUT an IEP mandate -> SE-4094 mismatch!
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentNoIepSpec, "am", rSpec, null, 31, eff, null, "manual", false));

        // 3. bus_driver strict route-only isolation!
        DriverPortalView drv1Portal = transport.loadDriverPortal(ds, driver1, r14Am);
        assertThat(drv1Portal.assignedRoutes()).extracting(RouteSummary::routeCode).containsOnly("R-14");
        assertThat(drv1Portal.activeRoster().riders()).extracting(DriverRiderRow::sisId)
                .containsExactly("T-1001")
                .doesNotContain("T-1002", "T-1004");
        assertThat(drv1Portal.activeRoster().riders().getFirst().healthAlerts())
                .extracting(TransportHealthAlertChip::chipLabel).contains("Severe Allergy · EpiPen");
        // driver1 cannot view r08Am (belongs to driver2), cannot open desk, cannot open confidential ledger!
        assertThatThrownBy(() -> transport.loadDriverPortal(ds, driver1, r08Am))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> transport.loadDeskDashboard(ds, driver1, "trn-a", null, null, null))
                .isInstanceOf(SecurityException.class);

        // 4. Tier-3 McKinney-Vento encryption, SHA-256-only audit trigger, AAD tamper & AI firewall!
        String secretShelterNote = "Temporary shelter pickup at 777 Safe Haven Ct, Room 12 — call liaison.";
        long confId = confidential.createArrangement(ds, "trn-a", liaison,
                new CreateConfidentialArrangementRequest(
                        studentSplit, "mckinney_vento", schoolA, "82010", "rideshare_cab",
                        new BigDecimal("420.00"), new BigDecimal("50.00"), eff, null, secretShelterNote));

        String rawCipher = jdbc.sql("SELECT notes_ciphertext FROM dbo.transport_confidential_arrangements WHERE id = ?")
                .param(confId).query(String.class).single();
        assertThat(rawCipher).doesNotContain("Safe Haven").doesNotContain("shelter");

        List<String> auditCols = jdbc.sql(
                        "SELECT column_name FROM dbo.record_changes WHERE table_name = N'transport_confidential_arrangements' AND record_id = ?")
                .param(confId).query(String.class).list();
        List<String> auditVals = jdbc.sql(
                        "SELECT new_value FROM dbo.record_changes WHERE table_name = N'transport_confidential_arrangements' AND record_id = ?")
                .param(confId).query(String.class).list();
        assertThat(auditCols).contains("notes_ciphertext_sha256");
        assertThat(auditVals).allSatisfy(v -> assertThat(v).doesNotContain("Safe Haven").doesNotContain("shelter"));

        // Non-liaison roles (including transportation_coordinator!) are denied Tier-3 decryption!
        assertThatThrownBy(() -> confidential.listDecryptedForStudent(ds, "trn-a", coordinator, studentSplit))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> confidential.listDecryptedForStudent(ds, "trn-a", driver1, studentSplit))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> confidential.listDecryptedForStudent(ds, "trn-a", schoolAdmin, studentSplit))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> confidential.listDecryptedForStudent(ds, "trn-a", registrar, studentSplit))
                .isInstanceOf(SecurityException.class);

        // student_stability_liaison (reach = 'none') decrypts cleanly.
        assertThat(confidential.listDecryptedForStudent(ds, "trn-a", liaison, studentSplit))
                .anyMatch(a -> secretShelterNote.equals(a.notesPlaintext()));

        // Direct sis_query SELECT on base table fails with SQL Server permission denied.
        SisQueryRunner runner = new SisQueryRunner();
        assertThatThrownBy(() -> runner.queryAsUser(tenant, liaison,
                "SELECT id FROM dbo.transport_confidential_arrangements", Duration.ofSeconds(5)))
                .hasRootCauseInstanceOf(SQLException.class)
                .hasMessageContaining("permission was denied");

        // sis_query views: driver1 sees ONLY riders on their assigned R-14 routes (zero R-08 rows!).
        var driver1ViewRows = runner.queryAsUser(tenant, driver1,
                "SELECT route_code, sis_id FROM reporting_transportation.student_assignments_v",
                Duration.ofSeconds(5)).rows();
        assertThat(driver1ViewRows).isNotEmpty();
        assertThat(driver1ViewRows).allSatisfy(row -> assertThat(row.get("route_code")).isEqualTo("R-14"));

        // restricted.transport_confidential_v: visible to student_stability_liaison, 0 rows to coordinator/schoolAdmin/driver1, and 0 rows under sis_ai_mode=1!
        assertThat(runner.queryAsUser(tenant, liaison,
                "SELECT arrangement_id FROM restricted.transport_confidential_v", Duration.ofSeconds(5)).rows())
                .hasSize(1);
        assertThat(runner.queryAsUser(tenant, coordinator,
                "SELECT arrangement_id FROM restricted.transport_confidential_v", Duration.ofSeconds(5)).rows())
                .isEmpty();
        assertThat(runner.queryAsUser(tenant, schoolAdmin,
                "SELECT arrangement_id FROM restricted.transport_confidential_v", Duration.ofSeconds(5)).rows())
                .isEmpty();
        assertThat(runner.queryAsUser(tenant, driver1,
                "SELECT arrangement_id FROM restricted.transport_confidential_v", Duration.ofSeconds(5)).rows())
                .isEmpty();
        assertThat(countRowsAsSisQuery(liaison, true,
                "SELECT COUNT(*) FROM restricted.transport_confidential_v")).isZero();

        // AAD tamper test: transplanting notes_ciphertext to another student throws EnvelopeCryptoException!
        long clonedConf = insert("INSERT INTO dbo.transport_confidential_arrangements "
                + "(student_id, school_year_id, program_type, school_of_origin_id, arrangement_type, effective_from, status, notes_ciphertext, kek_version) "
                + "SELECT " + studentLocked + ", school_year_id, program_type, school_of_origin_id, arrangement_type, effective_from, status, notes_ciphertext, kek_version "
                + "FROM dbo.transport_confidential_arrangements WHERE id = " + confId,
                "transport_confidential_arrangements");
        try {
            assertThatThrownBy(() -> confidential.listDecryptedForStudent(ds, "trn-a", liaison, studentLocked))
                    .isInstanceOf(EnvelopeCryptoException.class);
        } finally {
            jdbc.sql("DELETE FROM dbo.transport_confidential_arrangements WHERE id = ?").param(clonedConf).update();
        }

        // 5. Traversa & Polyplot CSV export + manual_lock import guard!
        VendorExportResult traversa = transport.exportVendorFeed(ds, coordinator, "traversa-v1", null);
        String traversaCsv = new String(traversa.content(), StandardCharsets.UTF_8);
        assertThat(traversaCsv).contains("T-1001").contains("ALLERGY_EPIPEN").doesNotContain("ELIG_SPEC");
        assertThat(traversaCsv).contains("'=CMD|CALC"); // CSV formula injection neutralized!
        assertThat(traversaCsv.toLowerCase())
                .doesNotContain("mckinney")
                .doesNotContain("homeless")
                .doesNotContain("foster")
                .doesNotContain("safe haven");

        VendorExportResult polyplot = transport.exportVendorFeed(ds, coordinator, "polyplot-wayne-v1", null);
        String polyplotCsv = new String(polyplot.content(), StandardCharsets.UTF_8);
        assertThat(polyplotCsv).contains(",12345,N TELEGRAPH RD,APT 2B,Dearborn,MI,48124,");
        assertThat(polyplotCsv).doesNotContain("ELIG_SPEC");
        assertThat(polyplotCsv.toLowerCase())
                .doesNotContain("mckinney")
                .doesNotContain("homeless")
                .doesNotContain("foster")
                .doesNotContain("safe haven");

        // Import Traversa CSV attempting to overwrite studentLocked (manual_lock = 1) and add studentIepMissing.
        String importCsv = "StudentID,AMRoute,AMBus,AMStopCode,AMStopDesc,AMTime,DaysMask\r\n"
                + "T-1002,R-99,99,S-999,Attempted Overwrite,07:30,31\r\n"
                + "T-1003,R-14,14,S-101,Oak & 4th,07:42,31\r\n"
                + "GHOST-99,R-14,14,S-101,Unknown,07:42,31\r\n";
        VendorImportResult preview = transport.importVendorFeed(
                ds, coordinator, "traversa-v1", "traversa-in.csv", importCsv.getBytes(StandardCharsets.UTF_8), false);
        assertThat(preview.status()).isEqualTo("preview");
        assertThat(preview.skippedLockedCount()).isEqualTo(1);
        assertThat(preview.insertedCount()).isEqualTo(1);
        assertThat(preview.unmatchedCount()).isEqualTo(1);

        VendorImportResult committed = transport.importVendorFeed(
                ds, coordinator, "traversa-v1", "traversa-in.csv", importCsv.getBytes(StandardCharsets.UTF_8), true);
        assertThat(committed.status()).isEqualTo("committed");
        assertThat(committed.skippedLockedCount()).isEqualTo(1);
        assertThat(committed.insertedCount()).isEqualTo(1);
        // Verify studentLocked's AM route is STILL R-08 (never overwritten to R-99!).
        String lockedAmRoute = jdbc.sql("""
                        SELECT tr.route_code
                        FROM dbo.student_transport_assignments sta
                        JOIN dbo.transport_routes tr ON tr.id = sta.route_id
                        WHERE sta.student_id = ? AND sta.leg_type = N'am' AND sta.active = 1
                        """).param(studentLocked).query(String.class).single();
        assertThat(lockedAmRoute).isEqualTo("R-08");

        // 6. SE-4159 Count Week logging + certification lock + SE-4094 reconciliation!
        LocalDate cwMon = LocalDate.of(2026, 10, 5);
        transport.recordCountWeekLog(ds, coordinator, new RecordCountWeekRequest(
                r14Am, cwMon, new BigDecimal("1000.0"), new BigDecimal("1015.5"),
                42, 0, 1, 0, 0, "Driver One", true));
        // Editing certified log throws!
        assertThatThrownBy(() -> transport.recordCountWeekLog(ds, coordinator, new RecordCountWeekRequest(
                r14Am, cwMon, new BigDecimal("1000.0"), new BigDecimal("1015.5"),
                45, 0, 1, 0, 0, "Driver One", true)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("locked");

        var cwEval = transport.evaluateCountWeek(ds, coordinator);
        assertThat(cwEval.regularVocationalRoutes()).hasSize(1);
        assertThat(cwEval.regularVocationalRoutes().getFirst().totalMiles()).isEqualByComparingTo("15.5");

        var se4094 = transport.reconcileSe4094(ds, coordinator, schoolA);
        assertThat(se4094.iepMissingRouteCount()).isEqualTo(1);
        assertThat(se4094.routeWithoutIepCount()).isEqualTo(1);
        assertThat(se4094.diagnostics()).anyMatch(d ->
                d.studentId() == studentIepMissing && TransportationCompliancePack.DIAG_IEP_MISSING_ROUTE.equals(d.code()));
        assertThat(se4094.diagnostics()).anyMatch(d ->
                d.studentId() == studentNoIepSpec && TransportationCompliancePack.DIAG_ROUTE_WITHOUT_IEP.equals(d.code()));

        // 7. Zero-egress Driver Route Safety Roster PDF starts with %PDF-!
        byte[] pdf = transport.renderDriverRosterPdf(ds, coordinator, "Oakridge District", r14Am);
        assertThat(pdf.length).isGreaterThan(500);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");

        // 8. Multilingual PM Bus Delay Outreach: excludes early-dismissal studentLocked & suppresses FERPA Age-18 studentAdult!
        jdbc.sql("""
                        INSERT INTO dbo.student_sign_in_out_logs (
                            school_id, student_id, log_date, direction, reason_code, recorded_by_user_id
                        ) VALUES (?, ?, ?, N'early_dismissal', N'parent_pickup', ?)
                        """).params(schoolA, studentLocked, java.sql.Date.valueOf(LocalDate.now(DETROIT)), registrar).update();

        DelayAlertResult alertRes = transport.sendRouteDelayAlert(ds, coordinator, "Oakridge District",
                new DelayAlertRequest(r14Pm, "delay", 20, null, null, true));
        assertThat(alertRes.excludedTodayCount()).isEqualTo(1);
        assertThat(alertRes.suppressedFerpaAge18Count()).isEqualTo(1);
        assertThat(alertRes.queuedCount()).isGreaterThanOrEqualTo(1);

        List<String> spanishBodies = jdbc.sql("""
                        SELECT rendered_body_text FROM dbo.outreach_deliveries
                        WHERE broadcast_id = ? AND language_code = N'es'
                        """).param(alertRes.broadcastId()).query(String.class).list();
        assertThat(spanishBodies).isNotEmpty();
        assertThat(spanishBodies.getFirst()).contains("autobus 14").contains("20 minutos");

        // 9. Module kill-switch: disabling 'transportation' denies Java access & returns 0 rows in all views!
        jdbc.sql("UPDATE dbo.district_modules SET enabled = 0 WHERE module_key = N'transportation'").update();
        try {
            assertThat(access.deskAccessFor(ds, coordinator).moduleEnabled()).isFalse();
            assertThat(runner.queryAsUser(tenant, coordinator,
                    "SELECT route_id FROM reporting_transportation.routes_v", Duration.ofSeconds(5)).rows()).isEmpty();
            assertThat(runner.queryAsUser(tenant, liaison,
                    "SELECT arrangement_id FROM restricted.transport_confidential_v", Duration.ofSeconds(5)).rows()).isEmpty();
        } finally {
            jdbc.sql("UPDATE dbo.district_modules SET enabled = 1 WHERE module_key = N'transportation'").update();
        }
    }

    private static int countRowsAsSisQuery(long userId, boolean aiMode, String sql) throws SQLException {
        try (Connection conn = ds.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("EXECUTE AS USER = N'sis_query'")) {
                ps.execute();
            }
            try (CallableStatement cs = conn.prepareCall("{call sys.sp_set_session_context(?, ?)}")) {
                cs.setString(1, "sis_user_id");
                cs.setLong(2, userId);
                cs.execute();
                if (aiMode) {
                    cs.setString(1, "sis_ai_mode");
                    cs.setInt(2, 1);
                    cs.execute();
                }
            }
            try (PreparedStatement q = conn.prepareStatement(sql); ResultSet rs = q.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            } finally {
                try (PreparedStatement revert = conn.prepareStatement("REVERT")) {
                    revert.execute();
                }
            }
        }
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
