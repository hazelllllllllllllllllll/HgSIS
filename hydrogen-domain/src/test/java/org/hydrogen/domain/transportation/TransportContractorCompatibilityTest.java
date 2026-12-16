package org.hydrogen.domain.transportation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.documents.PdfDocumentRenderer;
import org.hydrogen.domain.roles.StudentScopeService;
import org.hydrogen.domain.transportation.TransportSftpSyncService.HostKeyPinnedSftpClient;
import org.hydrogen.domain.transportation.TransportSftpSyncService.HostKeyVerifiedTransport;
import org.hydrogen.domain.transportation.TransportSftpSyncService.SftpConnectionCheck;
import org.hydrogen.domain.transportation.TransportSftpSyncService.SftpCredentials;
import org.hydrogen.domain.transportation.TransportSftpSyncService.SftpTransferClient;
import org.hydrogen.domain.transportation.TransportationModels.AlternateAddressView;
import org.hydrogen.domain.transportation.TransportationModels.ContractorSftpConfigView;
import org.hydrogen.domain.transportation.TransportationModels.CreateAssignmentRequest;
import org.hydrogen.domain.transportation.TransportationModels.CreateConfidentialArrangementRequest;
import org.hydrogen.domain.transportation.TransportationModels.CreateRouteRequest;
import org.hydrogen.domain.transportation.TransportationModels.IngestRidershipScanRequest;
import org.hydrogen.domain.transportation.TransportationModels.RidershipScanRecord;
import org.hydrogen.domain.transportation.TransportationModels.SaveContractorSftpRequest;
import org.hydrogen.domain.transportation.TransportationModels.SftpSyncRunResult;
import org.hydrogen.domain.transportation.TransportationModels.UpdateAlternateAddressRequest;
import org.hydrogen.domain.transportation.TransportationModels.UpsertProfileRequest;
import org.hydrogen.domain.transportation.TransportationModels.VendorExportResult;
import org.hydrogen.domain.transportation.TransportationVendorCodec.ParsedVendorAssignment;
import org.hydrogen.dr.crypto.DistrictEnvelopeCipher;
import org.hydrogen.dr.crypto.KeyEncryptionKey;
import org.hydrogen.dr.crypto.KeyRing;
import org.hydrogen.state.mi.transportation.MichiganTransportationPack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Live SQL Server proof for {@code V052} Contractor Compatibility (Track T2):
 * <ul>
 *   <li>{@code edulog}, {@code firstview}, and {@code zonar} CSV export with guardian emails,
 *       alternate AM/PM daycare addresses, USPS normalization, formula neutralization, and ZERO
 *       McKinney-Vento/Foster leakage;</li>
 *   <li>Contractor return-feed parsing ({@code RouteID}/{@code RunID}, {@code BusNo}/{@code VehicleID},
 *       {@code StopID}, {@code StopName}, {@code StopTime}, {@code Direction}/{@code AM_PM});</li>
 *   <li>Alternate AM/PM daycare address save &amp; load via {@link TransportationService};</li>
 *   <li>Encrypted SFTP config save (AES-256-GCM ciphertext in SQL Server, write-only views, blank-secret
 *       preservation, SHA-256-only audit trigger), dry-run staging, mock {@link SftpTransferClient}
 *       upload/download sync, and scheduled nightly sync runner;</li>
 *   <li>HMAC-SHA256 webhook signature verification, idempotent RFID bus-scan ingestion, and
 *       {@link TransportSftpSyncService#latestScansTodayByStudent}.</li>
 * </ul>
 */
class TransportContractorCompatibilityTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");

    private static String dbName;
    private static HikariDataSource ds;
    private static JdbcClient jdbc;

    private static TransportationAccessService access;
    private static TransportationConfidentialService confidential;
    private static TransportationVendorCodec vendorCodec;
    private static TransportationService transport;
    private static DistrictEnvelopeCipher sftpCipher;

    private static long schoolA;
    private static long yearCurrent;
    private static long coordinator;
    private static long liaison;
    private static long driver;
    private static long studentDaycare;
    private static long studentFormulaLocked;
    private static long studentConfidential;
    private static long studentNonRider;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("transport_v052");
        TenantDescriptor tenant = new TenantDescriptor(
                "trn-v52", "Oakridge Contractor District", Set.of("trn-v52.test"),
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
        DistrictEnvelopeCipher confCipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v1")));
        sftpCipher = new DistrictEnvelopeCipher(KeyRing.of(KeyEncryptionKey.generate("kek-v2")));
        confidential = new TransportationConfidentialService(access, confCipher);
        vendorCodec = new TransportationVendorCodec();
        transport = new TransportationService(
                access, confidential, vendorCodec,
                new MichiganTransportationPack(), new PdfDocumentRenderer(),
                Clock.system(DETROIT), DETROIT);

        long district = insert("INSERT INTO dbo.districts (slug, name) VALUES (N'trn-v52', N'Oakridge Contractor District')", "districts");
        schoolA = insert("INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                + district + ", N'Oakridge Elementary', N'05210')", "schools");
        yearCurrent = insert("INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-27', '2026-08-25', '2027-06-12', 1)", "school_years");

        coordinator = userWithRole("coord@v52.test", "transportation_coordinator", null);
        liaison = userWithRole("liaison@v52.test", "student_stability_liaison", null);
        driver = userWithRole("driver@v52.test", "bus_driver", null);

        studentDaycare = studentAt(schoolA, yearCurrent, "C-2001", "8850200001", "Layla", "Hassan", "03", LocalDate.of(2017, 4, 15));
        studentFormulaLocked = studentAt(schoolA, yearCurrent, "C-2002", "8850200002", "Ethan", "Brooks", "05", LocalDate.of(2015, 11, 2));
        studentConfidential = studentAt(schoolA, yearCurrent, "C-2003", "8850200003", "Samira", "Khoury", "04", LocalDate.of(2016, 6, 9));
        studentNonRider = studentAt(schoolA, yearCurrent, "C-2004", "8850200004", "Noah", "Walker", "02", LocalDate.of(2018, 2, 19));

        // Mark studentFormulaLocked as an eligible bus rider and studentNonRider as a walk-zone non-rider (P1-33).
        transport.upsertStudentProfile(ds, coordinator, new UpsertProfileRequest(
                studentFormulaLocked, "eligible", "bus", "bus", null, false, List.of(), false, null));
        transport.upsertStudentProfile(ds, coordinator, new UpsertProfileRequest(
                studentNonRider, "walk_zone", "walker", "walker", null, false, List.of(), false, null));

        long hh1 = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'4100 West Michigan Avenue Apt 3C', N'Dearborn', N'MI', N'48124')", "households");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)").params(hh1, studentDaycare).update();

        long hh2 = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code) "
                + "VALUES (N'=CMD|calc', N'Detroit', N'MI', N'48202')", "households");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)").params(hh2, studentFormulaLocked).update();

        long hh3 = insert("INSERT INTO dbo.households (street_line_1, city, state_code, postal_code, address_confidentiality_mode) "
                + "VALUES (N'999 Harbor Shelter Way', N'Dearborn', N'MI', N'48124', N'shelter_suppressed')", "households");
        jdbc.sql("INSERT INTO dbo.household_members (household_id, student_id) VALUES (?, ?)").params(hh3, studentConfidential).update();

        // Guardian 1 + Guardian 2 (both safe) and Guardian 3 (custody-restricted, must NEVER export!).
        long g1 = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Nadia', N'Hassan', N'nadia.hassan@family.test', N'+13135550201')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json) "
                        + "VALUES (?, ?, N'Mother', 1, N'[\"pickup_allowed\"]')")
                .params(studentDaycare, g1).update();

        long g2 = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Tariq', N'Hassan', N'tariq.hassan@family.test', N'+13135550202')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json) "
                        + "VALUES (?, ?, N'Father', 2, N'[\"pickup_allowed\"]')")
                .params(studentDaycare, g2).update();

        long gRestricted = insert("INSERT INTO dbo.guardians (first_name, last_name, email, phone_mobile) "
                + "VALUES (N'Restricted', N'Contact', N'restricted@blocked.test', N'+13135550299')", "guardians");
        jdbc.sql("INSERT INTO dbo.student_guardians (student_id, guardian_id, relationship, emergency_priority, flags_json) "
                        + "VALUES (?, ?, N'Other', 3, N'[\"custody_restricted\"]')")
                .params(studentDaycare, gRestricted).update();

        // Tier-1 health alert on studentDaycare.
        jdbc.sql("""
                        INSERT INTO dbo.health_alerts (
                            student_id, school_id, alert_category, severity, chip_label, compact_chip_label,
                            action_summary, rescue_med_location, applies_to_host_schools, applies_to_transportation, active
                        ) VALUES (?, ?, N'asthma', N'high', N'Asthma · Inhaler', N'Asthma',
                                  N'Assist with rescue inhaler.', N'Front pocket', 1, 1, 1)
                        """).params(studentDaycare, schoolA).update();

        // Tier-3 confidential McKinney-Vento arrangement created by student_stability_liaison — MUST NEVER leak into contractor CSVs!
        confidential.createArrangement(ds, "trn-v52", liaison,
                new CreateConfidentialArrangementRequest(
                        studentConfidential, "mckinney_vento", schoolA, "82010", "rideshare_cab",
                        new BigDecimal("350.00"), new BigDecimal("50.00"), LocalDate.now(DETROIT).minusDays(3), null,
                        "Confidential Harbor Shelter pickup Room 4B — McKinney-Vento liaison only"));
    }

    @AfterAll
    static void tearDown() {
        if (ds != null) {
            ds.close();
        }
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    void alternateDaycareAddressAndContractorExportsPreservePrivacyAndNormalization() {
        // Initially empty alternate address view.
        AlternateAddressView before = transport.loadAlternateAddress(ds, studentDaycare);
        assertThat(before.altAmAddressLine1()).isEmpty();
        assertThat(before.altPmAddressLine1()).isEmpty();

        // Unauthorized role (bus_driver) cannot save alternate addresses.
        UpdateAlternateAddressRequest altReq = new UpdateAlternateAddressRequest(
                "250 South Main Street", "Dearborn", "48124", 21, // MWF
                "880 North Oak Drive", "Dearborn", "48124", 31,   // MTWRF
                "Sunshine Daycare", "+13135550333");
        assertThatThrownBy(() -> transport.saveAlternateAddress(ds, driver, studentDaycare, altReq))
                .isInstanceOf(SecurityException.class);

        // Out-of-range days mask rejected.
        assertThatThrownBy(() -> transport.saveAlternateAddress(ds, coordinator, studentDaycare,
                new UpdateAlternateAddressRequest("250 Main St", "Dearborn", "48124", 32, "", "", "", 0, "", "")))
                .isInstanceOf(IllegalArgumentException.class);

        // Coordinator saves alternate AM/PM daycare addresses and reloads them.
        AlternateAddressView saved = transport.saveAlternateAddress(ds, coordinator, studentDaycare, altReq);
        assertThat(saved.altAmAddressLine1()).isEqualTo("250 South Main Street");
        assertThat(saved.altAmDaysMask()).isEqualTo(21);
        assertThat(saved.altPmAddressLine1()).isEqualTo("880 North Oak Drive");
        assertThat(saved.altPmDaysMask()).isEqualTo(31);
        assertThat(saved.altCaregiverName()).isEqualTo("Sunshine Daycare");
        assertThat(saved.altCaregiverPhone()).isEqualTo("+13135550333");

        AlternateAddressView reloaded = transport.loadAlternateAddress(ds, studentDaycare);
        assertThat(reloaded).isEqualTo(saved);

        // 1. Durham School Services / EduLog CSV export.
        VendorExportResult edulog = transport.exportVendorFeed(ds, coordinator, "durham-edulog-v1", null);
        String edulogCsv = new String(edulog.content(), StandardCharsets.UTF_8);
        assertThat(edulogCsv).startsWith(
                "StudentID,StateID,LastName,FirstName,BirthDate,SchoolCode,Grade,StreetNumber,StreetName,AptUnit,"
                        + "City,State,Zip,Guardian1Name,Guardian1Phone,Guardian1Email,AltAMAddress,AltAMDays,"
                        + "AltPMAddress,AltPMDays,Eligible,SpecialCodes,MedicalCodes\r\n");
        assertThat(edulogCsv)
                .contains(",4100,W MICHIGAN AVE,APT 3C,Dearborn,MI,48124,")
                .contains("nadia.hassan@family.test")
                .contains("\"250 S MAIN ST, Dearborn, 48124\",MWF")
                .contains("\"880 N OAK DR, Dearborn, 48124\",MTWRF")
                .doesNotContain("ELIG_SPEC")
                .doesNotContain("HARBOR SHELTER")
                .doesNotContain("C-2004") // P1-33: walk-zone non-rider excluded when riders_only = 1 (default)!
                .contains("ASTHMA_INHALER")
                .contains("'=CMD|CALC");
        assertNoConfidentialLeak(edulogCsv);

        // P1-33: Setting riders_only = 0 opts into exporting non-riders too.
        jdbc.sql("UPDATE dbo.transport_sync_profiles SET riders_only = 0 WHERE profile_key = N'durham-edulog-v1'").update();
        try {
            String allStudentsCsv = new String(
                    transport.exportVendorFeed(ds, coordinator, "durham-edulog-v1", null).content(),
                    StandardCharsets.UTF_8);
            assertThat(allStudentsCsv).contains("C-2004");
        } finally {
            jdbc.sql("UPDATE dbo.transport_sync_profiles SET riders_only = 1 WHERE profile_key = N'durham-edulog-v1'").update();
        }

        // 2. First Student / FirstView CSV export.
        VendorExportResult firstview = transport.exportVendorFeed(ds, coordinator, "first-student-firstview-v1", null);
        String firstviewCsv = new String(firstview.content(), StandardCharsets.UTF_8);
        assertThat(firstviewCsv).startsWith(
                "StudentID,StateID,LastName,FirstName,SchoolCode,Grade,DOB,StreetAddress,City,State,Zip,"
                        + "Guardian1Name,Guardian1Phone,Guardian1Email,Guardian2Name,Guardian2Phone,Guardian2Email,"
                        + "AltAMAddress,AltAMDays,AltPMAddress,AltPMDays,Eligible,SpecialNeeds,MedicalAlerts\r\n");
        assertThat(firstviewCsv)
                .contains("nadia.hassan@family.test")
                .contains("tariq.hassan@family.test")
                .contains("\"250 S MAIN ST, Dearborn, 48124\",MWF")
                .contains("\"880 N OAK DR, Dearborn, 48124\",MTWRF")
                .doesNotContain("ELIG_SPEC")
                .doesNotContain("HARBOR SHELTER")
                .contains("ASTHMA_INHALER")
                .contains("'=CMD|CALC");
        assertNoConfidentialLeak(firstviewCsv);

        // 3. Zonar Bus Tracker / Z-Pass CSV export.
        VendorExportResult zonar = transport.exportVendorFeed(ds, coordinator, "zonar-tracker-v1", null);
        String zonarCsv = new String(zonar.content(), StandardCharsets.UTF_8);
        assertThat(zonarCsv).startsWith(
                "StudentID,StateID,LastName,FirstName,SchoolCode,Grade,Address,City,State,Zip,"
                        + "Guardian1Phone,Guardian1Email,Eligible,MedicalAlerts\r\n");
        assertThat(zonarCsv)
                .contains("nadia.hassan@family.test")
                .contains("ASTHMA_INHALER")
                .contains("'=CMD|CALC");
        assertNoConfidentialLeak(zonarCsv);

        // 4. Contractor tall-format return CSV parsing (EduLog/FirstView/Zonar aliases).
        String contractorReturn = """
                StudentID,RunID,VehicleID,StopID,StopName,StopTime,AM_PM,Days
                C-2001,D-101,BUS-42,ST-01,Michigan & Oak,07:35,AM,MTWRF
                C-2001,D-101P,BUS-42,ST-09,Sunshine Daycare,15:25,PM,MTWRF
                """;
        List<ParsedVendorAssignment> parsed = vendorCodec.parseAssignmentsCsv(
                "edulog", contractorReturn.getBytes(StandardCharsets.UTF_8));
        assertThat(parsed).hasSize(2);
        assertThat(parsed.get(0).legType()).isEqualTo("am");
        assertThat(parsed.get(0).routeCode()).isEqualTo("D-101");
        assertThat(parsed.get(0).busNumber()).isEqualTo("BUS-42");
        assertThat(parsed.get(0).stopCode()).isEqualTo("ST-01");
        assertThat(parsed.get(0).scheduledTime()).isEqualTo(LocalTime.of(7, 35));
        assertThat(parsed.get(1).legType()).isEqualTo("pm");
        assertThat(parsed.get(1).routeCode()).isEqualTo("D-101P");
    }

    @Test
    void encryptedSftpConfigSecretPreservationDryRunMockTransferAndNightlyWorker() {
        List<String> uploadedPaths = new ArrayList<>();
        AtomicReference<byte[]> uploadedPayload = new AtomicReference<>();
        String inboundCsv = """
                StudentID,RouteID,BusNo,StopID,StopName,StopTime,Direction
                C-2001,DUR-07,407,STOP-7A,Michigan & Telegraph,07:40,AM
                C-2002,DUR-99,499,STOP-99,Blocked By Manual Lock,07:50,AM
                """;
        SftpTransferClient mockClient = new SftpTransferClient() {
            @Override
            public SftpConnectionCheck testConnection(SftpCredentials creds) {
                return new SftpConnectionCheck(true, "ok", "Mock SSH-2.0 verified for " + creds.host());
            }

            @Override
            public void uploadFile(SftpCredentials creds, String remotePath, byte[] bytes) {
                assertThat(creds.password()).isEqualTo("SuperSecretSftpPass!99");
                assertThat(creds.privateKeyPem()).contains("BEGIN OPENSSH PRIVATE KEY");
                uploadedPaths.add(remotePath);
                uploadedPayload.set(bytes.clone());
            }

            @Override
            public Optional<byte[]> downloadLatestFile(SftpCredentials creds, String remotePath) {
                return Optional.of(inboundCsv.getBytes(StandardCharsets.UTF_8));
            }
        };

        TransportSftpSyncService sftpService = new TransportSftpSyncService(
                access, transport, sftpCipher, mockClient, Clock.system(DETROIT), DETROIT);

        // Lock studentFormulaLocked on an existing AM route so inbound SFTP import must NOT overwrite it.
        long lockedRoute = transport.createRoute(ds, coordinator, new CreateRouteRequest(
                schoolA, "LOCK-1", "Locked Route", "91", "am", "regular_vocational", 40, null, "Locked Driver", "Durham"));
        transport.assignStudentToRoute(ds, coordinator, new CreateAssignmentRequest(
                studentFormulaLocked, "am", lockedRoute, null, 31, LocalDate.now(DETROIT).minusDays(2), null, "manual", true));

        List<ContractorSftpConfigView> profiles = sftpService.listContractorProfiles(ds, coordinator);
        ContractorSftpConfigView durham = profiles.stream()
                .filter(p -> "durham-edulog-v1".equals(p.profileKey()))
                .findFirst()
                .orElseThrow();

        String rawPassword = "SuperSecretSftpPass!99";
        String rawPrivateKey = "-----BEGIN OPENSSH PRIVATE KEY-----\nMOCKKEYDATA\n-----END OPENSSH PRIVATE KEY-----";
        String rawWebhookSecret = "whsec_durham_9a8b7c6d5e4f";

        // P0-30: sftpEnabled = true MUST reject missing or non-SHA256 hostKeyFingerprint!
        assertThatThrownBy(() -> sftpService.saveContractorSftpConfig(
                ds, coordinator, durham.profileId(),
                new SaveContractorSftpRequest(
                        "durham", true, "0 0 2 * * *", true,
                        "sftp.durham.example.test", 22, "oakridge_sftp",
                        rawPassword, rawPrivateKey, "/outbound/sis", "/inbound/routes",
                        "", rawWebhookSecret)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SHA256:");

        assertThatThrownBy(() -> sftpService.saveContractorSftpConfig(
                ds, coordinator, durham.profileId(),
                new SaveContractorSftpRequest(
                        "durham", true, "0 0 2 * * *", true,
                        "sftp.durham.example.test", 22, "oakridge_sftp",
                        rawPassword, rawPrivateKey, "/outbound/sis", "/inbound/routes",
                        "MD5:deadbeef", rawWebhookSecret)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SHA256:");

        ContractorSftpConfigView saved = sftpService.saveContractorSftpConfig(
                ds, coordinator, durham.profileId(),
                new SaveContractorSftpRequest(
                        "durham", true, "0 0 2 * * *", true,
                        "sftp.durham.example.test", 22, "oakridge_sftp",
                        rawPassword, rawPrivateKey, "/outbound/sis", "/inbound/routes",
                        "SHA256:abc123fingerprint", rawWebhookSecret));

        assertThat(saved.sftpEnabled()).isTrue();
        assertThat(saved.host()).isEqualTo("sftp.durham.example.test");
        assertThat(saved.port()).isEqualTo(22);
        assertThat(saved.username()).isEqualTo("oakridge_sftp");
        assertThat(saved.hasPassword()).isTrue();
        assertThat(saved.hasPrivateKey()).isTrue();
        assertThat(saved.hasWebhookSecret()).isTrue();

        // Verify SQL Server stores ONLY AES-256-GCM ciphertext (zero plaintext secrets in base table or audit log!).
        String storedSettingsCt = jdbc.sql(
                        "SELECT transport_settings_ciphertext FROM dbo.transport_sync_profiles WHERE id = ?")
                .param(durham.profileId()).query(String.class).single();
        String storedWebhookCt = jdbc.sql(
                        "SELECT webhook_secret_ciphertext FROM dbo.transport_sync_profiles WHERE id = ?")
                .param(durham.profileId()).query(String.class).single();
        assertThat(storedSettingsCt).doesNotContain(rawPassword).doesNotContain("MOCKKEYDATA");
        assertThat(storedWebhookCt).doesNotContain(rawWebhookSecret);

        List<String> auditValues = jdbc.sql("""
                        SELECT new_value FROM dbo.record_changes
                        WHERE table_name = N'transport_sync_profiles' AND record_id = ?
                        """).param(durham.profileId()).query(String.class).list();
        assertThat(auditValues).allSatisfy(v -> assertThat(v == null ? "" : v)
                .doesNotContain(rawPassword)
                .doesNotContain("MOCKKEYDATA")
                .doesNotContain(rawWebhookSecret));

        // Blank secret update MUST preserve password, privateKeyPem, and webhookSecret!
        ContractorSftpConfigView updatedNoSecrets = sftpService.saveContractorSftpConfig(
                ds, coordinator, durham.profileId(),
                new SaveContractorSftpRequest(
                        "durham", true, "0 15 2 * * *", true,
                        "sftp.durham.example.test", 2222, "oakridge_sftp",
                        "", "   ", "/outbound/sis", "/inbound/routes",
                        "SHA256:abc123fingerprint", ""));
        assertThat(updatedNoSecrets.port()).isEqualTo(2222);
        assertThat(updatedNoSecrets.hasPassword()).isTrue();
        assertThat(updatedNoSecrets.hasPrivateKey()).isTrue();
        assertThat(updatedNoSecrets.hasWebhookSecret()).isTrue();

        // Connection probe succeeds via mock SFTP client.
        SftpSyncRunResult probe = sftpService.testSftpConnection(ds, coordinator, durham.profileId());
        assertThat(probe.status()).isEqualTo("ok");
        assertThat(probe.summaryMessage()).contains("sftp.durham.example.test");

        // Dry-run sync exports CSV locally without uploading!
        SftpSyncRunResult dryRun = sftpService.runSftpSyncNow(ds, coordinator, durham.profileId(), true);
        assertThat(dryRun.status()).isEqualTo("dry_run");
        assertThat(dryRun.exportedRows()).isGreaterThanOrEqualTo(2);
        assertThat(dryRun.importedRows()).isZero();
        assertThat(uploadedPaths).isEmpty();

        // Live sync uploads EduLog CSV and imports inbound return feed (respecting manual_lock!).
        SftpSyncRunResult liveRun = sftpService.runSftpSyncNow(ds, coordinator, durham.profileId(), false);
        assertThat(liveRun.status()).isEqualTo("ok");
        assertThat(liveRun.exportedRows()).isGreaterThanOrEqualTo(2);
        assertThat(liveRun.importedRows()).isEqualTo(2);
        assertThat(uploadedPaths).containsExactly("/outbound/sis/edulog-students-export.csv");
        assertThat(new String(uploadedPayload.get(), StandardCharsets.UTF_8)).contains("C-2001");

        // Verify C-2001 got assigned DUR-07 while manual_lock kept C-2002 on LOCK-1!
        String c2001Route = jdbc.sql("""
                        SELECT tr.route_code FROM dbo.student_transport_assignments sta
                        JOIN dbo.transport_routes tr ON tr.id = sta.route_id
                        WHERE sta.student_id = ? AND sta.leg_type = N'am' AND sta.active = 1
                        """).param(studentDaycare).query(String.class).single();
        String c2002Route = jdbc.sql("""
                        SELECT tr.route_code FROM dbo.student_transport_assignments sta
                        JOIN dbo.transport_routes tr ON tr.id = sta.route_id
                        WHERE sta.student_id = ? AND sta.leg_type = N'am' AND sta.active = 1
                        """).param(studentFormulaLocked).query(String.class).single();
        assertThat(c2001Route).isEqualTo("DUR-07");
        assertThat(c2002Route).isEqualTo("LOCK-1");

        // Scheduled nightly runner processes enabled profiles automatically.
        int nightlyCount = sftpService.runScheduledNightlySyncs(ds);
        assertThat(nightlyCount).isGreaterThanOrEqualTo(1);

        // P0-30: HostKeyPinnedSftpClient SSRF egress guard & constant-time SHA256 host-key pinning!
        HostKeyPinnedSftpClient prodClient = new HostKeyPinnedSftpClient(
                new HostKeyVerifiedTransport() {
                    @Override
                    public String probeHostKeyFingerprint(InetAddress addr, int port, SftpCredentials c) {
                        return "SHA256:pinnedGoodKey1234567890";
                    }

                    @Override
                    public void upload(InetAddress addr, int port, SftpCredentials c, String path, byte[] b) {
                        // no-op verified transport
                    }

                    @Override
                    public Optional<byte[]> downloadLatest(InetAddress addr, int port, SftpCredentials c, String path) {
                        return Optional.empty();
                    }
                },
                false,
                host -> {
                    if ("public.contractor.test".equals(host)) {
                        return new InetAddress[] { InetAddress.ofLiteral("93.184.216.34") };
                    }
                    if ("rebind.internal.test".equals(host)) {
                        return new InetAddress[] { InetAddress.ofLiteral("169.254.169.254") };
                    }
                    return new InetAddress[] { InetAddress.ofLiteral("127.0.0.1") };
                });

        for (String blockedHost : List.of(
                "127.0.0.1", "localhost", "169.254.169.254", "10.0.0.5", "172.16.0.1",
                "192.168.1.10", "[::1]", "[fe80::1]", "[fc00::1]", "rebind.internal.test")) {
            SftpCredentials blockedCreds = new SftpCredentials(
                    blockedHost, 22, "u", "p", null, "/out", "/in", "SHA256:pinnedGoodKey1234567890");
            assertThat(prodClient.testConnection(blockedCreds).ok())
                    .as("SSRF guard must block %s", blockedHost).isFalse();
            assertThatThrownBy(() -> prodClient.uploadFile(blockedCreds, "/out/a.csv", new byte[] {1}))
                    .as("uploadFile must reject SSRF target %s", blockedHost)
                    .isInstanceOf(SecurityException.class);
        }

        // Mismatched host-key fingerprint fails closed with SecurityException!
        SftpCredentials wrongKeyCreds = new SftpCredentials(
                "public.contractor.test", 22, "u", "p", null, "/out", "/in", "SHA256:wrongKey9999999999");
        assertThat(prodClient.testConnection(wrongKeyCreds).ok()).isFalse();
        assertThatThrownBy(() -> prodClient.uploadFile(wrongKeyCreds, "/out/a.csv", new byte[] {1}))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("host key fingerprint");

        // Verified public IP + matching pinned SHA256 fingerprint succeeds!
        SftpCredentials goodCreds = new SftpCredentials(
                "public.contractor.test", 22, "u", "p", null, "/out", "/in", "SHA256:pinnedGoodKey1234567890");
        assertThat(prodClient.testConnection(goodCreds).ok()).isTrue();
        prodClient.uploadFile(goodCreds, "/out/a.csv", new byte[] {1, 2, 3});
    }

    @Test
    void webhookHmacVerificationIdempotentRfidScanIngestionAndLatestScansToday() throws Exception {
        TransportSftpSyncService sftpService = new TransportSftpSyncService(
                access, transport, sftpCipher, null, Clock.system(DETROIT), DETROIT);

        ContractorSftpConfigView zonarProfile = sftpService.listContractorProfiles(ds, coordinator).stream()
                .filter(p -> "zonar-tracker-v1".equals(p.profileKey()))
                .findFirst()
                .orElseThrow();

        String webhookSecret = "zpass_live_hmac_secret_2026";
        sftpService.saveContractorSftpConfig(
                ds, coordinator, zonarProfile.profileId(),
                new SaveContractorSftpRequest(
                        "durham", false, "0 30 2 * * *", false,
                        "", 22, "", "", "", "", "", "", webhookSecret));

        byte[] payload = "{\"studentLocalId\":\"C-2001\",\"eventType\":\"boarded\"}".getBytes(StandardCharsets.UTF_8);
        byte[] digest = hmacSha256(webhookSecret, payload);
        String hexSig = "sha256=" + HexFormat.of().formatHex(digest);
        String b64Sig = Base64.getEncoder().encodeToString(digest);

        assertThat(sftpService.verifyWebhookSignature(ds, "zonar-tracker-v1", payload, hexSig)).isTrue();
        assertThat(sftpService.verifyWebhookSignature(ds, "zonar-tracker-v1", payload, b64Sig)).isTrue();
        assertThat(sftpService.verifyWebhookSignature(ds, "zonar-tracker-v1", payload, "sha256=" + "0".repeat(64))).isFalse();
        assertThat(sftpService.verifyWebhookSignature(ds, "zonar-tracker-v1", "tampered".getBytes(StandardCharsets.UTF_8), hexSig)).isFalse();
        assertThat(sftpService.verifyWebhookSignature(ds, "unknown-profile", payload, hexSig)).isFalse();

        // P1-33: Timestamped HMAC-SHA256 verification (±300s replay window)!
        String freshTs = Long.toString(Instant.now().getEpochSecond());
        byte[] freshSignedInput = (freshTs + "." + new String(payload, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
        String freshTsSig = "sha256=" + HexFormat.of().formatHex(hmacSha256(webhookSecret, freshSignedInput));
        assertThat(sftpService.verifyWebhookSignature(ds, "zonar-tracker-v1", freshTs, payload, freshTsSig)).isTrue();

        String staleTs = Long.toString(Instant.now().minusSeconds(600).getEpochSecond());
        byte[] staleSignedInput = (staleTs + "." + new String(payload, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
        String staleTsSig = "sha256=" + HexFormat.of().formatHex(hmacSha256(webhookSecret, staleSignedInput));
        assertThat(sftpService.verifyWebhookSignature(ds, "zonar-tracker-v1", staleTs, payload, staleTsSig)).isFalse();

        // P1-33: Blank externalEventId is rejected and inactive students are not matched!
        assertThatThrownBy(() -> sftpService.ingestRidershipScan(ds, "zonar-tracker-v1",
                new IngestRidershipScanRequest("C-2001", null, "boarded", "am", "407", "DUR-07", "Stop", "zonar", "   ", Instant.now())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("externalEventId");

        long withdrawnStudent = insert(
                "INSERT INTO dbo.students (school_id, sis_id, uic, state_student_id, first_name, last_name, birth_date, grade_level, status) "
                        + "VALUES (" + schoolA + ", N'C-INACT', N'8850200099', N'8850200099', N'Inactive', N'Pupil', '2017-01-01', N'03', N'withdrawn')",
                "students");
        assertThat(withdrawnStudent).isPositive();
        assertThat(sftpService.ingestRidershipScan(ds, "zonar-tracker-v1",
                new IngestRidershipScanRequest("C-INACT", null, "boarded", "am", "407", "DUR-07", "Stop", "zonar", "zpass-evt-inact", Instant.now())))
                .isEmpty();

        // Ingest morning boarding scan + verify idempotent dedupe on (source_vendor, external_event_id).
        Instant now = Instant.now();
        Instant amScanTime = now.minusSeconds(300);
        Instant pmScanTime = now.minusSeconds(30);

        IngestRidershipScanRequest amReq = new IngestRidershipScanRequest(
                "C-2001", null, "boarded", "am", "407", "DUR-07", "Michigan & Telegraph",
                "zonar", "zpass-evt-001", amScanTime);
        Optional<RidershipScanRecord> first = sftpService.ingestRidershipScan(ds, "zonar-tracker-v1", amReq);
        Optional<RidershipScanRecord> duplicate = sftpService.ingestRidershipScan(ds, "zonar-tracker-v1", amReq);

        assertThat(first).isPresent();
        assertThat(duplicate).isPresent();
        assertThat(duplicate.get().id()).isEqualTo(first.get().id());
        assertThat(first.get().studentId()).isEqualTo(studentDaycare);
        assertThat(first.get().eventType()).isEqualTo("boarded");

        // Ingest later PM exit scan by stateStudentId (UIC).
        IngestRidershipScanRequest pmReq = new IngestRidershipScanRequest(
                null, "8850200001", "exited", "pm", "407", "DUR-07", "Sunshine Daycare",
                "zonar", "zpass-evt-002", pmScanTime);
        Optional<RidershipScanRecord> second = sftpService.ingestRidershipScan(ds, "zonar-tracker-v1", pmReq);
        assertThat(second).isPresent();
        assertThat(second.get().eventType()).isEqualTo("exited");
        assertThat(second.get().legType()).isEqualTo("pm");

        // Unknown student returns Optional.empty().
        assertThat(sftpService.ingestRidershipScan(ds, "zonar-tracker-v1",
                new IngestRidershipScanRequest("GHOST-999", null, "boarded", "am", "407", "DUR-07", "Stop", "zonar", "zpass-evt-ghost", now)))
                .isEmpty();

        // latestScansTodayByStudent returns the most recent scan today (PM exited).
        Map<Long, RidershipScanRecord> latest = sftpService.latestScansTodayByStudent(
                ds, List.of(studentDaycare, studentFormulaLocked));
        assertThat(latest).containsKey(studentDaycare).doesNotContainKey(studentFormulaLocked);
        assertThat(latest.get(studentDaycare).id()).isEqualTo(second.get().id());
        assertThat(latest.get(studentDaycare).eventType()).isEqualTo("exited");
        assertThat(latest.get(studentDaycare).externalEventId()).isEqualTo("zpass-evt-002");
    }

    private static void assertNoConfidentialLeak(String csv) {
        String lower = csv.toLowerCase(Locale.ROOT);
        assertThat(lower)
                .doesNotContain("mckinney")
                .doesNotContain("homeless")
                .doesNotContain("foster")
                .doesNotContain("harbor shelter")
                .doesNotContain("restricted@blocked.test");
    }

    private static byte[] hmacSha256(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(body);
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
