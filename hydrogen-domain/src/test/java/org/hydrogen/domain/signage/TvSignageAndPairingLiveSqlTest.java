package org.hydrogen.domain.signage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.kiosk.KioskMode;
import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation;
import org.hydrogen.domain.kiosk.KioskStationService;
import org.hydrogen.domain.signage.TvSignageModels.ClaimedTvResult;
import org.hydrogen.domain.signage.TvSignageModels.EmergencyOverrideView;
import org.hydrogen.domain.signage.TvSignageModels.IssuedMdmToken;
import org.hydrogen.domain.signage.TvSignageModels.LiveHonorRollBlock;
import org.hydrogen.domain.signage.TvSignageModels.LiveHonorRollEntry;
import org.hydrogen.domain.signage.TvSignageModels.LiveSignageWidgetsData;
import org.hydrogen.domain.signage.TvSignageModels.MdmEnrollmentTokenView;
import org.hydrogen.domain.signage.TvSignageModels.ResolvedTvPlaybackPayload;
import org.hydrogen.domain.signage.TvSignageModels.SaveBrandingCommand;
import org.hydrogen.domain.signage.TvSignageModels.SaveSlideCommand;
import org.hydrogen.domain.signage.TvSignageModels.SchoolBrandingView;
import org.hydrogen.domain.signage.TvSignageModels.SignageDeckDetail;
import org.hydrogen.domain.signage.TvSignageModels.SignageSlideView;
import org.hydrogen.domain.signage.TvSignageModels.StartedTvPairing;
import org.hydrogen.domain.signage.TvSignageModels.TvPairingPollResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server integration tests for hallway TV signage and central multi-school pairing
 * (ops {@code V002} + district {@code V101}):
 * <ul>
 *   <li>central pairing: start, pending poll, admin claim, one-time handoff poll (URL + device token exactly once,
 *       then {@code expired}) with {@code ops.dbo.tv_pairing_sessions.handoff_device_token} wiped;</li>
 *   <li>zero-touch MDM enrollment token create, redeem and revoke;</li>
 *   <li>deck and slide CRUD, duplicate, reorder, school branding, and emergency override activate and clear;</li>
 *   <li>the FERPA honor roll filter: directory opt-outs and active stability cases never reach a TV.</li>
 * </ul>
 */
class TvSignageAndPairingLiveSqlTest {

    private static final String CODE_PATTERN =
            "[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{3}-[23456789ABCDEFGHJKMNPQRSTUVWXYZ]{3}";
    private static final String DISTRICT_SLUG = "tvsig";
    private static final String DISTRICT_NAME = "Signal Lake Schools";
    private static final String DISTRICT_BASE_URL = "https://tvsig.test";

    private static String dbName;
    private static String opsDbName;
    private static DriverManagerDataSource ds;
    private static DriverManagerDataSource opsDs;
    private static CentralTvPairingService pairing;
    private static TvSignageService signage;
    private static KioskStationService kiosks;

    private static long adminId;
    private static long liaisonId;
    private static long schoolId;
    private static long ferpaSchoolId;
    private static long schoolYearId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("tv_signage");
        opsDbName = SharedSqlServer.createDatabase("tv_signage_ops");
        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        opsDs = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(opsDbName), SharedSqlServer.username(), SharedSqlServer.password());

        TenantDescriptor tenant = new TenantDescriptor(
                DISTRICT_SLUG,
                DISTRICT_NAME,
                Set.of("tvsig.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        HydrogenMigrator migrator = new HydrogenMigrator();
        migrator.migrateOps(opsDs);
        migrator.migrateDistrict(tenant, ds);

        JdbcClient db = JdbcClient.create(ds);
        long districtId = insert(db, "INSERT INTO dbo.districts (slug, name) VALUES (N'tvsig', N'Signal Lake Schools')");
        schoolId = insert(db, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Signal Lake High')");
        ferpaSchoolId = insert(db, "INSERT INTO dbo.schools (district_id, name) VALUES (" + districtId + ", N'Harbor Point Middle')");
        adminId = insert(db, "INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'admin@tvsig.test', N'Dana Admin', N'active')");
        liaisonId = insert(db, "INSERT INTO dbo.users (email, display_name, status) "
                + "VALUES (N'liaison@tvsig.test', N'Lee Liaison', N'active')");
        schoolYearId = insert(db, "INSERT INTO dbo.school_years (name, starts_on, ends_on, is_current) "
                + "VALUES (N'2026-2027', '2026-08-01', '2027-06-30', 1)");

        Clock clock = Clock.systemUTC();
        pairing = new CentralTvPairingService(opsDs, clock);
        signage = new TvSignageService(clock);
        kiosks = new KioskStationService(clock);
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
        SharedSqlServer.dropDatabaseQuietly(opsDbName);
    }

    // ---- a) Central pairing ----------------------------------------------------------------------------

    @Test
    void centralPairingHandsTheDeviceTokenOverExactlyOnceAndWipesItFromOps() {
        assertThat(pairing.isAvailable()).isTrue();

        StartedTvPairing started = pairing.startPairing("Lobby TV", "tizen", "10.20.30.40");
        assertThat(started.formattedCode()).matches(CODE_PATTERN);
        assertThat(started.pollSecret()).hasSizeGreaterThanOrEqualTo(40);
        assertThat(started.expiresAt()).isAfter(java.time.Instant.now());

        // Neither the code nor the poll secret is stored in the clear.
        JdbcClient ops = JdbcClient.create(opsDs);
        String rawCode = CentralTvPairingService.normalizeCode(started.formattedCode());
        assertThat(ops.sql("SELECT COUNT(*) FROM dbo.tv_pairing_sessions WHERE pairing_code_hash = ?")
                .param(CentralTvPairingService.sha256Hex(rawCode)).query(Integer.class).single()).isEqualTo(1);
        assertThat(ops.sql("SELECT COUNT(*) FROM dbo.tv_pairing_sessions WHERE pairing_code_hash = ? OR poll_secret_hash = ?")
                .params(rawCode, started.pollSecret()).query(Integer.class).single()).isZero();

        TvPairingPollResult pending = pairing.pollPairing(started.pollSecret());
        assertThat(pending.status()).isEqualTo("pending");
        assertThat(pending.deviceToken()).isNull();
        assertThat(pending.districtBaseUrl()).isNull();

        // An admin types the code in lower case without the dash.
        ClaimedTvResult claimed = pairing.claimPairing(
                ds, DISTRICT_SLUG, DISTRICT_NAME, DISTRICT_BASE_URL, adminId, schoolId, null,
                rawCode.toLowerCase(java.util.Locale.ROOT), "Main Lobby TV", "101");
        assertThat(claimed.stationId()).isPositive();
        assertThat(claimed.schoolId()).isEqualTo(schoolId);
        assertThat(claimed.schoolName()).isEqualTo("Signal Lake High");
        assertThat(claimed.stationName()).isEqualTo("Main Lobby TV");

        assertThat(ops.sql("SELECT status FROM dbo.tv_pairing_sessions WHERE pairing_code_hash = ?")
                .param(CentralTvPairingService.sha256Hex(rawCode)).query(String.class).single()).isEqualTo("claimed");
        assertThat(ops.sql("SELECT handoff_device_token FROM dbo.tv_pairing_sessions WHERE pairing_code_hash = ?")
                .param(CentralTvPairingService.sha256Hex(rawCode)).query(String.class).single()).isNotBlank();

        // The same code cannot be claimed twice.
        assertThatThrownBy(() -> pairing.claimPairing(
                ds, DISTRICT_SLUG, DISTRICT_NAME, DISTRICT_BASE_URL, adminId, schoolId, null,
                started.formattedCode(), null, null))
                .isInstanceOf(IllegalArgumentException.class);

        TvPairingPollResult handoff = pairing.pollPairing(started.pollSecret());
        assertThat(handoff.status()).isEqualTo("claimed");
        assertThat(handoff.districtSlug()).isEqualTo(DISTRICT_SLUG);
        assertThat(handoff.districtName()).isEqualTo(DISTRICT_NAME);
        assertThat(handoff.districtBaseUrl()).isEqualTo(DISTRICT_BASE_URL);
        assertThat(handoff.schoolId()).isEqualTo(schoolId);
        assertThat(handoff.stationId()).isEqualTo(claimed.stationId());
        assertThat(handoff.deviceToken()).isNotBlank();

        // Ops forgot the token the moment it was delivered.
        assertThat(ops.sql("SELECT handoff_device_token FROM dbo.tv_pairing_sessions WHERE pairing_code_hash = ?")
                .param(CentralTvPairingService.sha256Hex(rawCode)).query(String.class).optional().orElse(null)).isNull();
        assertThat(ops.sql("SELECT status FROM dbo.tv_pairing_sessions WHERE pairing_code_hash = ?")
                .param(CentralTvPairingService.sha256Hex(rawCode)).query(String.class).single()).isEqualTo("delivered");

        TvPairingPollResult second = pairing.pollPairing(started.pollSecret());
        assertThat(second.status()).isEqualTo("expired");
        assertThat(second.deviceToken()).isNull();
        assertThat(pairing.pollPairing("not-a-real-poll-secret").status()).isEqualTo("expired");
        assertThat(pairing.pollPairing(null).status()).isEqualTo("expired");

        // The delivered token is a live district tv_signage station token (what the player controller checks).
        Optional<ResolvedStation> station = kiosks.resolveByDeviceToken(ds, handoff.deviceToken(), "10.20.30.40");
        assertThat(station).isPresent();
        assertThat(station.get().id()).isEqualTo(claimed.stationId());
        assertThat(station.get().mode()).isEqualTo(KioskMode.TV_SIGNAGE);
        assertThat(station.get().isLocked()).isFalse();
        assertThat(station.get().districtName()).isEqualTo(DISTRICT_NAME);
        // Only the SHA-256 hash of the device token is stored in the district.
        assertThat(JdbcClient.create(ds).sql("SELECT device_token_hash FROM dbo.kiosk_stations WHERE id = ?")
                .param(claimed.stationId()).query(String.class).single())
                .isEqualTo(CentralTvPairingService.sha256Hex(handoff.deviceToken()));

        assertThatThrownBy(() -> pairing.claimPairing(
                ds, DISTRICT_SLUG, DISTRICT_NAME, DISTRICT_BASE_URL, adminId, schoolId, null, "ABC", null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- b) Zero-touch MDM enrollment --------------------------------------------------------------------

    @Test
    void mdmEnrollmentTokenRedeemsAndRevokeBlocksFurtherEnrollment() {
        IssuedMdmToken issued = signage.createMdmToken(ds, adminId, schoolId, null, "Gym Hallway Fleet");
        assertThat(issued.rawEnrollmentToken()).startsWith("mdm_");
        assertThat(issued.view().active()).isTrue();
        assertThat(issued.view().schoolId()).isEqualTo(schoolId);
        assertThat(issued.view().lastUsedAt()).isNull();
        assertThat(JdbcClient.create(ds).sql("SELECT COUNT(*) FROM dbo.signage_mdm_tokens WHERE token_hash = ?")
                .param(issued.rawEnrollmentToken()).query(Integer.class).single()).isZero();

        Optional<TvPairingPollResult> enrolled = pairing.redeemMdmEnrollmentToken(
                ds, DISTRICT_SLUG, DISTRICT_NAME, DISTRICT_BASE_URL, issued.rawEnrollmentToken(), "Gym TV 1", "10.1.1.9");
        assertThat(enrolled).isPresent();
        assertThat(enrolled.get().status()).isEqualTo("claimed");
        assertThat(enrolled.get().schoolId()).isEqualTo(schoolId);
        assertThat(enrolled.get().districtBaseUrl()).isEqualTo(DISTRICT_BASE_URL);
        assertThat(enrolled.get().deviceToken()).isNotBlank();

        Optional<ResolvedStation> station = kiosks.resolveByDeviceToken(ds, enrolled.get().deviceToken(), null);
        assertThat(station).isPresent();
        assertThat(station.get().mode()).isEqualTo(KioskMode.TV_SIGNAGE);
        assertThat(station.get().stationName()).isEqualTo("Gym TV 1");

        MdmEnrollmentTokenView afterUse = signage.listMdmTokens(ds, schoolId).stream()
                .filter(t -> t.id() == issued.view().id()).findFirst().orElseThrow();
        assertThat(afterUse.lastUsedAt()).isNotNull();

        assertThat(pairing.redeemMdmEnrollmentToken(
                ds, DISTRICT_SLUG, DISTRICT_NAME, DISTRICT_BASE_URL, "mdm_wrong", "Gym TV 2", null)).isEmpty();
        assertThat(pairing.redeemMdmEnrollmentToken(
                ds, DISTRICT_SLUG, DISTRICT_NAME, DISTRICT_BASE_URL, " ", "Gym TV 2", null)).isEmpty();

        signage.revokeMdmToken(ds, adminId, issued.view().id());
        assertThat(pairing.redeemMdmEnrollmentToken(
                ds, DISTRICT_SLUG, DISTRICT_NAME, DISTRICT_BASE_URL, issued.rawEnrollmentToken(), "Gym TV 2", null))
                .isEmpty();
        assertThat(signage.listMdmTokens(ds, schoolId).stream()
                .filter(t -> t.id() == issued.view().id()).findFirst().orElseThrow().active()).isFalse();
        // The TV enrolled before the revoke keeps playing; revoking a token stops new enrollments only.
        assertThat(kiosks.resolveByDeviceToken(ds, enrolled.get().deviceToken(), null)).isPresent();
    }

    // ---- c) Decks, slides, branding, emergency override -------------------------------------------------

    @Test
    void deckAndSlideCrudBrandingAndEmergencyOverrideRoundTrip() {
        SignageDeckDetail deck = signage.createDeck(
                ds, adminId, schoolId, "Main Lobby Loop", "Front entrance TVs", "Main Lobby", 12, true);
        long deckId = deck.deck().id();
        assertThat(deck.deck().name()).isEqualTo("Main Lobby Loop");
        assertThat(deck.deck().defaultSlideSeconds()).isEqualTo(12);
        assertThat(deck.slides()).hasSize(2);
        assertThat(signage.listDecks(ds, schoolId)).extracting(d -> d.id()).contains(deckId);

        SignageSlideView created = signage.createSlide(ds, adminId, deckId, "Spirit Week", "hero_poster");
        assertThat(created.layoutTemplate()).isEqualTo("hero_poster");
        assertThat(created.elements()).isNotEmpty();

        String elementsJson = """
                [
                  {"id":"h1","kind":"heading","x":0,"y":0,"w":12,"h":2,"title":"Spirit Week!","body":"Wear blue on Friday",
                   "align":"center","accentColor":"#AA0000"},
                  {"id":"hr","kind":"widget_honor_roll","x":0,"y":2,"w":6,"h":6,"title":"Honor Roll","accentColor":"javascript:alert(1)"},
                  {"id":"bad","kind":"marquee","x":40,"y":-3,"w":99,"h":0,"body":"Clamped"}
                ]
                """;
        SignageSlideView saved = signage.saveSlide(ds, adminId, new SaveSlideCommand(
                created.id(), "Spirit Week!", "canvas", "#222222", "dark", 400, true,
                LocalDate.now().minusDays(1), LocalDate.now().plusDays(30), elementsJson));
        assertThat(saved.title()).isEqualTo("Spirit Week!");
        assertThat(saved.layoutTemplate()).isEqualTo("canvas");
        assertThat(saved.backgroundColor()).isEqualTo("#222222");
        assertThat(saved.textTheme()).isEqualTo("dark");
        assertThat(saved.durationSeconds()).isEqualTo(180);
        assertThat(saved.elements()).hasSize(3);
        assertThat(saved.elements().get(0).accentColor()).isEqualTo("#AA0000");
        assertThat(saved.elements().get(1).accentColor()).isNull();
        assertThat(saved.elements().get(2).kind()).isEqualTo("text");
        assertThat(saved.elements().get(2).x()).isEqualTo(11);
        assertThat(saved.elements().get(2).y()).isZero();

        SignageSlideView copy = signage.duplicateSlide(ds, adminId, saved.id());
        assertThat(copy.id()).isNotEqualTo(saved.id());
        assertThat(copy.title()).isEqualTo("Spirit Week! (Copy)");
        assertThat(copy.elementsJson()).isEqualTo(saved.elementsJson());
        assertThat(signage.listSlidesForDeck(ds, deckId)).hasSize(4);

        List<Long> reversed = new java.util.ArrayList<>(
                signage.listSlidesForDeck(ds, deckId).stream().map(SignageSlideView::id).toList());
        java.util.Collections.reverse(reversed);
        signage.reorderSlides(ds, adminId, deckId, reversed);
        assertThat(signage.listSlidesForDeck(ds, deckId)).extracting(SignageSlideView::id).containsExactlyElementsOf(reversed);

        signage.deleteSlide(ds, adminId, copy.id());
        assertThat(signage.listSlidesForDeck(ds, deckId)).hasSize(3).extracting(SignageSlideView::id).doesNotContain(copy.id());
        assertThat(signage.findSlide(ds, copy.id())).isEmpty();

        // Branding: valid values persist, unsafe colors fall back to the defaults.
        SchoolBrandingView branding = signage.saveSchoolBranding(ds, adminId, new SaveBrandingCommand(
                schoolId, "#112233", "red;background:url(x)", "light", "SLHS", null,
                true, "Go Lakers!", true, false, true));
        assertThat(branding.primaryColor()).isEqualTo("#112233");
        assertThat(branding.accentColor()).isEqualTo("#0072C6");
        assertThat(branding.bgTheme()).isEqualTo("light");
        assertThat(branding.logoText()).isEqualTo("SLHS");
        assertThat(branding.tickerText()).isEqualTo("Go Lakers!");
        assertThat(branding.showPeriodCorner()).isFalse();
        SchoolBrandingView updated = signage.saveSchoolBranding(ds, adminId, new SaveBrandingCommand(
                schoolId, "#445566", "#AA0000", "sparkles", "SLHS", null, false, null, true, true, true));
        assertThat(updated.primaryColor()).isEqualTo("#445566");
        assertThat(updated.accentColor()).isEqualTo("#AA0000");
        assertThat(updated.bgTheme()).isEqualTo("dark");
        assertThat(updated.tickerEnabled()).isFalse();
        assertThat(JdbcClient.create(ds).sql("SELECT COUNT(*) FROM dbo.signage_school_branding WHERE school_id = ?")
                .param(schoolId).query(Integer.class).single()).isEqualTo(1);

        // A TV paired to this deck plays it with the branding.
        StartedTvPairing started = pairing.startPairing(null, "browser", null);
        ClaimedTvResult claimed = pairing.claimPairing(ds, DISTRICT_SLUG, DISTRICT_NAME, DISTRICT_BASE_URL,
                adminId, schoolId, deckId, started.formattedCode(), "Cafeteria TV", null);
        String token = pairing.pollPairing(started.pollSecret()).deviceToken();
        ResolvedStation station = kiosks.resolveByDeviceToken(ds, token, null).orElseThrow();

        ResolvedTvPlaybackPayload calm = signage.resolvePlaybackPayload(ds, station, null);
        assertThat(calm.stationId()).isEqualTo(claimed.stationId());
        assertThat(calm.deck()).isNotNull();
        assertThat(calm.deck().id()).isEqualTo(deckId);
        assertThat(calm.activeSlides()).hasSize(3);
        assertThat(calm.branding().primaryColor()).isEqualTo("#445566");
        assertThat(calm.emergencyOverride()).isNull();
        assertThat(calm.liveData()).isNotNull();

        // Emergency takeover: activate, it reaches the payload, clear, it is gone.
        EmergencyOverrideView alert = signage.activateEmergency(
                ds, adminId, schoolId, "lockdown", "Lockdown in effect", "Stay in your room. Lock the door.");
        assertThat(alert.active()).isTrue();
        assertThat(alert.alertLevel()).isEqualTo("lockdown");
        assertThat(alert.activatedByName()).isNotBlank();
        assertThat(signage.getActiveEmergency(ds, schoolId)).map(EmergencyOverrideView::id).contains(alert.id());
        assertThat(signage.listActiveEmergencies(ds)).extracting(EmergencyOverrideView::id).contains(alert.id());

        ResolvedTvPlaybackPayload takeover = signage.resolvePlaybackPayload(ds, station, null);
        assertThat(takeover.emergencyOverride()).isNotNull();
        assertThat(takeover.emergencyOverride().active()).isTrue();
        assertThat(takeover.emergencyOverride().headline()).isEqualTo("Lockdown in effect");

        // Unknown alert levels are stored as plain info.
        EmergencyOverrideView districtWide = signage.activateEmergency(
                ds, adminId, null, "zombies", "Early release", "Buses leave at 1:00 PM.");
        assertThat(districtWide.alertLevel()).isEqualTo("info");
        assertThat(districtWide.schoolId()).isNull();
        // A school-specific alert outranks a district-wide one.
        assertThat(signage.getActiveEmergency(ds, schoolId)).map(EmergencyOverrideView::id).contains(alert.id());

        signage.clearEmergency(ds, adminId, alert.id());
        assertThat(signage.getActiveEmergency(ds, schoolId)).map(EmergencyOverrideView::id).contains(districtWide.id());
        signage.clearEmergency(ds, adminId, districtWide.id());
        assertThat(signage.getActiveEmergency(ds, schoolId)).isEmpty();
        assertThat(signage.resolvePlaybackPayload(ds, station, null).emergencyOverride()).isNull();

        // Reassigning the TV to no deck falls back to the school's active deck.
        signage.assignDeckToStation(ds, adminId, claimed.stationId(), null);
        assertThat(signage.resolvePlaybackPayload(ds, station, null).deck()).isNotNull();
    }

    // ---- d) FERPA honor roll filter -----------------------------------------------------------------------

    @Test
    void honorRollShowsFirstNameLastInitialAndNeverAnOptedOutOrStabilityCaseStudent() {
        JdbcClient db = JdbcClient.create(ds);
        long normal = insert(db, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'TV-3001', N'Jordan', N'Lakewood', N'07', N'active')
                """.formatted(ferpaSchoolId));
        long optedOut = insert(db, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'TV-3002', N'Priya', N'Quietbrook', N'07', N'active')
                """.formatted(ferpaSchoolId));
        long stability = insert(db, """
                INSERT INTO dbo.students (school_id, sis_id, first_name, last_name, grade_level, status)
                VALUES (%d, N'TV-3003', N'Marcus', N'Sheltonfield', N'08', N'active')
                """.formatted(ferpaSchoolId));

        // Give both protected students far more PBIS points, so only the filter can keep them off the list.
        db.sql("""
                INSERT INTO dbo.pbis_point_ledger (student_id, school_id, school_year_id, entry_type, points_delta, awarded_by_user_id)
                VALUES (?, ?, ?, N'earn', 500, ?), (?, ?, ?, N'earn', 400, ?), (?, ?, ?, N'earn', 5, ?)
                """)
                .params(optedOut, ferpaSchoolId, schoolYearId, adminId,
                        stability, ferpaSchoolId, schoolYearId, adminId,
                        normal, ferpaSchoolId, schoolYearId, adminId)
                .update();

        db.sql("""
                INSERT INTO dbo.student_directory_opt_outs (student_id, school_year_id, use_key, opted_out, recorded_by_user_id)
                VALUES (?, ?, N'all_directory', 1, ?)
                """)
                .params(optedOut, schoolYearId, adminId)
                .update();
        db.sql("""
                INSERT INTO dbo.student_stability_cases (
                    student_id, school_year_id, program_type, status, identified_on, school_of_origin_id, liaison_user_id)
                VALUES (?, ?, N'mckinney_vento', N'active', '2026-09-02', ?, ?)
                """)
                .params(stability, schoolYearId, ferpaSchoolId, liaisonId)
                .update();

        LiveSignageWidgetsData live = signage.loadLiveWidgets(
                ds, ferpaSchoolId, LocalDate.now(), LocalTime.NOON,
                SchoolBrandingView.defaultsFor(ferpaSchoolId, "Harbor Point Middle"));
        LiveHonorRollBlock honor = live.honorRoll();

        assertThat(honor.entries()).extracting(LiveHonorRollEntry::displayName).containsExactly("Jordan L.");
        assertThat(honor.entries()).extracting(LiveHonorRollEntry::gradeLevel).containsExactly("07");
        assertThat(honor.eligibleCount()).isEqualTo(1);
        assertThat(honor.suppressedOptOutCount()).isGreaterThanOrEqualTo(2);
        String everyName = honor.entries().stream().map(LiveHonorRollEntry::displayName).toList().toString();
        assertThat(everyName)
                .doesNotContain("Priya").doesNotContain("Quietbrook")
                .doesNotContain("Marcus").doesNotContain("Sheltonfield")
                .doesNotContain("Lakewood");

        // The same rule holds through the full TV payload of a station in that school.
        ResolvedStation station = new ResolvedStation(
                0L, ferpaSchoolId, "Harbor Point Middle", DISTRICT_NAME, "Preview", KioskMode.TV_SIGNAGE,
                null, "paired", false, adminId);
        ResolvedTvPlaybackPayload payload = signage.resolvePlaybackPayload(ds, station, null);
        assertThat(payload.liveData().honorRoll().entries())
                .extracting(LiveHonorRollEntry::displayName).containsExactly("Jordan L.");

        // Ending the stability case and withdrawing the opt-out brings both students back.
        db.sql("UPDATE dbo.student_stability_cases SET status = N'ended', exited_on = '2026-10-01' WHERE student_id = ?")
                .param(stability).update();
        db.sql("UPDATE dbo.student_directory_opt_outs SET opted_out = 0 WHERE student_id = ?")
                .param(optedOut).update();
        LiveHonorRollBlock reopened = signage.loadLiveWidgets(
                ds, ferpaSchoolId, LocalDate.now(), LocalTime.NOON,
                SchoolBrandingView.defaultsFor(ferpaSchoolId, "Harbor Point Middle")).honorRoll();
        assertThat(reopened.entries()).extracting(LiveHonorRollEntry::displayName)
                .containsExactly("Priya Q.", "Marcus S.", "Jordan L.");
        assertThat(reopened.suppressedOptOutCount()).isZero();
    }

    private static long insert(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT);").query(Long.class).single();
    }
}
