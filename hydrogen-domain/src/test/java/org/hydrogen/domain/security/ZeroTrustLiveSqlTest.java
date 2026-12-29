package org.hydrogen.domain.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.security.ZeroTrustModels.AnomalyScanResult;
import org.hydrogen.domain.security.ZeroTrustModels.FrozenAccountView;
import org.hydrogen.domain.security.ZeroTrustModels.KillSwitchResult;
import org.hydrogen.domain.security.ZeroTrustModels.SaveZeroTrustPolicyCommand;
import org.hydrogen.domain.security.ZeroTrustModels.SecurityAnomalyView;
import org.hydrogen.domain.security.ZeroTrustModels.SessionCheckResult;
import org.hydrogen.domain.security.ZeroTrustModels.UserSessionView;
import org.hydrogen.domain.security.ZeroTrustModels.ZeroTrustPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Live SQL Server end-to-end integration tests for Zero-Trust Security ({@code V105}):
 * <ul>
 *   <li>V105 migration singleton policy seed &amp; dual-seeded {@code security.zero_trust_*} permissions;</li>
 *   <li>{@link ZeroTrustPolicyService} policy updates, audit trail, egress hostname sanitization/rejection,
 *       and privacy-safe device label parsing;</li>
 *   <li>{@link ZeroTrustSessionService} session registration, simultaneous IP-prefix + User-Agent drift
 *       detection, step-up verification timestamps, self-service other-session revocation, and denied revoked
 *       session enforcement;</li>
 *   <li>1-Click Compromise Kill-Switch revoking both {@code dbo.user_session_registry} web sessions and
 *       {@code dbo.oauth_tokens} mobile tokens, freezing {@code dbo.user_account_freezes}, and restoring access
 *       on unfreeze;</li>
 *   <li>{@link ZeroTrustAnomalyService} detection of {@code rapid_student_sweep}, {@code off_hours_export},
 *       and {@code auth_probing}, scan deduplication, critical anomaly auto-freeze, and alert resolution.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ZeroTrustLiveSqlTest {

    private static final ZoneId DETROIT = ZoneId.of("America/Detroit");
    private static final String BANNED_OS_WORD = "Win" + "dows";

    private static String dbName;
    private static DataSource ds;
    private static JdbcClient db;

    private static ZeroTrustPolicyService policyService;
    private static ZeroTrustSessionService sessionService;
    private static ZeroTrustAnomalyService anomalyService;

    private static long districtId;
    private static long schoolId;
    private static long adminId;
    private static long schoolAdminId;
    private static long teacherId;
    private static long suspectId;
    private static long oauthClientId;

    @BeforeAll
    static void setup() {
        dbName = SharedSqlServer.createDatabase("zero_trust_live");
        TenantDescriptor tenant = new TenantDescriptor(
                "zero-trust-test",
                "Oak Ridge Public Schools",
                Set.of("zero-trust-test.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        new HydrogenMigrator().migrateAllDistricts(List.of(tenant), 1);

        ds = new DriverManagerDataSource(
                SharedSqlServer.jdbcUrl(dbName), SharedSqlServer.username(), SharedSqlServer.password());
        db = JdbcClient.create(ds);

        policyService = new ZeroTrustPolicyService();
        sessionService = new ZeroTrustSessionService(policyService);
        anomalyService = new ZeroTrustAnomalyService(policyService, sessionService);

        districtId = insert(
                "INSERT INTO dbo.districts (slug, name, state_district_code) "
                        + "VALUES (N'zero-trust-test', N'Oak Ridge Public Schools', N'82955')");
        schoolId = insert(
                "INSERT INTO dbo.schools (district_id, name, state_school_code) VALUES ("
                        + districtId + ", N'Oak Ridge High School', N'09155')");

        adminId = seedStaffUser("admin@zt.test", "Dana Security Admin", "district_admin", null);
        schoolAdminId = seedStaffUser("principal@zt.test", "Pat Principal", "school_admin", schoolId);
        teacherId = seedStaffUser("teacher@zt.test", "Jamie Teacher", "teacher", schoolId);
        suspectId = seedStaffUser("compromised@zt.test", "Casey Staff", "teacher", schoolId);

        oauthClientId = db.sql("""
                        INSERT INTO dbo.oauth_clients (
                            client_id, name, client_type, redirect_uris_json,
                            allowed_scopes_json, rate_limit_per_min, active, created_by_user_id
                        )
                        VALUES (
                            N'hydrogen-mobile-zt-test', N'Hydrogen Mobile Companion', N'public',
                            N'["hydrogen://callback"]', N'["profile"]', 60, 1, ?
                        );
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .param(adminId)
                .query(Long.class)
                .single();
    }

    @AfterAll
    static void cleanup() {
        SharedSqlServer.dropDatabaseQuietly(dbName);
    }

    @Test
    @Order(1)
    void v105MigrationAppliesCleanlySeedsSingletonPolicyAndDualSeedsPermissions() {
        Integer policyRowCount = db.sql("SELECT COUNT(*) FROM dbo.zero_trust_policies WHERE id = 1")
                .query(Integer.class)
                .single();
        assertThat(policyRowCount).isEqualTo(1);

        ZeroTrustPolicy defaults = policyService.loadPolicy(ds);
        assertThat(defaults.stepUpEnabled()).isTrue();
        assertThat(defaults.stepUpWindowMinutes()).isEqualTo(10);
        assertThat(defaults.requireStepUpExports()).isTrue();
        assertThat(defaults.requireStepUpRoles()).isTrue();
        assertThat(defaults.requireStepUpImpersonation()).isTrue();
        assertThat(defaults.requireStepUpSealed()).isTrue();
        assertThat(defaults.autoFreezeCriticalAnomaly()).isFalse();
        assertThat(defaults.studentSweepThreshold()).isEqualTo(50);
        assertThat(defaults.operatingStartHour()).isEqualTo(6);
        assertThat(defaults.operatingEndHour()).isEqualTo(20);
        assertThat(defaults.egressAllowlist())
                .containsExactly("api.twilio.com", "api.stripe.com", "api.midatahub.org");

        List<String> seededPerms = db.sql("""
                        SELECT permission_key
                        FROM dbo.permissions
                        WHERE permission_key IN (N'security.zero_trust_view', N'security.zero_trust_manage')
                        ORDER BY sort_order ASC
                        """)
                .query(String.class)
                .list();
        assertThat(seededPerms).containsExactly(
                ZeroTrustModels.PERM_ZERO_TRUST_VIEW,
                ZeroTrustModels.PERM_ZERO_TRUST_MANAGE);

        List<String> districtAdminPerms = db.sql("""
                        SELECT rp.permission_key
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = N'district_admin'
                          AND rp.permission_key IN (N'security.zero_trust_view', N'security.zero_trust_manage')
                        """)
                .query(String.class)
                .list();
        assertThat(districtAdminPerms).containsExactlyInAnyOrder(
                ZeroTrustModels.PERM_ZERO_TRUST_VIEW,
                ZeroTrustModels.PERM_ZERO_TRUST_MANAGE);

        List<String> schoolAdminPerms = db.sql("""
                        SELECT rp.permission_key
                        FROM dbo.role_permissions rp
                        JOIN dbo.roles r ON r.id = rp.role_id
                        WHERE r.role_key = N'school_admin'
                          AND rp.permission_key IN (N'security.zero_trust_view', N'security.zero_trust_manage')
                        """)
                .query(String.class)
                .list();
        assertThat(schoolAdminPerms)
                .containsExactly(ZeroTrustModels.PERM_ZERO_TRUST_VIEW)
                .doesNotContain(ZeroTrustModels.PERM_ZERO_TRUST_MANAGE);

        assertThat(policyService.canViewZeroTrust(ds, adminId)).isTrue();
        assertThat(policyService.canManageZeroTrust(ds, adminId)).isTrue();
        assertThat(policyService.canViewZeroTrust(ds, schoolAdminId)).isTrue();
        assertThat(policyService.canManageZeroTrust(ds, schoolAdminId)).isFalse();
        assertThat(policyService.canViewZeroTrust(ds, teacherId)).isFalse();
        assertThat(policyService.canManageZeroTrust(ds, teacherId)).isFalse();
    }

    @Test
    @Order(2)
    void policyServiceSavesPolicySanitizesEgressRejectsInvalidHostsAndDeviceLabelAvoidsBannedWords() {
        ZeroTrustPolicy updated = policyService.savePolicy(
                ds,
                adminId,
                new SaveZeroTrustPolicyCommand(
                        true,
                        15,
                        true,
                        true,
                        false,
                        true,
                        false,
                        25,
                        7,
                        19,
                        List.of(
                                "HTTPS://API.CLEVER.COM/v3/districts",
                                "http://api.stripe.com/v1",
                                "  api.classlink.com , api.clever.com ")));

        assertThat(updated.stepUpEnabled()).isTrue();
        assertThat(updated.stepUpWindowMinutes()).isEqualTo(15);
        assertThat(updated.requireStepUpImpersonation()).isFalse();
        assertThat(updated.studentSweepThreshold()).isEqualTo(25);
        assertThat(updated.operatingStartHour()).isEqualTo(7);
        assertThat(updated.operatingEndHour()).isEqualTo(19);
        assertThat(updated.egressAllowlist())
                .containsExactly("api.clever.com", "api.stripe.com", "api.classlink.com");

        Integer auditCount = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'zero_trust_policies'
                          AND record_id = 1
                          AND actor_user_id = ?
                        """)
                .param(adminId)
                .query(Integer.class)
                .single();
        assertThat(auditCount).isGreaterThan(0);

        // Unauthorized teacher cannot save policy
        assertThatThrownBy(() -> policyService.savePolicy(
                ds,
                teacherId,
                new SaveZeroTrustPolicyCommand(false, 10, false, false, false, false, false, 50, 6, 20, List.of())))
                .isInstanceOf(SecurityException.class);

        // Invalid egress entries fail closed
        for (String badHost : List.of("localhost", "not_a_domain", "https://evil..example.com", "javascript:alert(1)")) {
            assertThatThrownBy(() -> ZeroTrustPolicyService.sanitizeEgressAllowlist(List.of(badHost)))
                    .as("Reject invalid egress host: %s", badHost)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // parseDeviceLabel produces friendly labels and never emits banned OS strings
        String desktopEdgeUa = "Mozilla/5.0 (" + BANNED_OS_WORD
                + " NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36 Edg/128.0.0.0";
        String macChromeUa =
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36";
        String iphoneSafariUa =
                "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1";
        String linuxFirefoxUa =
                "Mozilla/5.0 (X11; Linux x86_64; rv:130.0) Gecko/20100101 Firefox/130.0";

        String edgeLabel = ZeroTrustPolicyService.parseDeviceLabel(desktopEdgeUa);
        assertThat(edgeLabel).isEqualTo("Edge on Desktop PC");
        assertThat(edgeLabel.toLowerCase(Locale.ROOT)).doesNotContain(BANNED_OS_WORD.toLowerCase(Locale.ROOT));
        assertThat(ZeroTrustPolicyService.parseDeviceLabel(macChromeUa)).isEqualTo("Chrome on Mac");
        assertThat(ZeroTrustPolicyService.parseDeviceLabel(iphoneSafariUa)).isEqualTo("Safari on iPhone");
        assertThat(ZeroTrustPolicyService.parseDeviceLabel(linuxFirefoxUa)).isEqualTo("Firefox on Linux");
        assertThat(ZeroTrustPolicyService.parseDeviceLabel(" ")).isEqualTo("Web browser");
    }

    @Test
    @Order(3)
    void sessionServiceRegistersDetectsDriftMarksStepUpRevokesOthersAndDeniesRevoked() {
        String primarySession = "zt-live-session-primary-001";
        String secondarySession = "zt-live-session-secondary-002";
        String uaMacChrome =
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5) AppleWebKit/537.36 Chrome/128.0.0.0 Safari/537.36";
        String uaLinuxFirefox =
                "Mozilla/5.0 (X11; Linux x86_64; rv:130.0) Gecko/20100101 Firefox/130.0";

        // 1. Register primary session
        SessionCheckResult initial = sessionService.registerOrCheckSession(
                ds, primarySession, teacherId, "192.168.10.42", uaMacChrome, "passkey");
        assertThat(initial.allowed()).isTrue();
        assertThat(initial.driftDetected()).isFalse();
        assertThat(initial.stepUpVerifiedAt()).isNull();

        // 2. IP-only change does not trigger simultaneous IP + UA drift
        SessionCheckResult ipOnly = sessionService.registerOrCheckSession(
                ds, primarySession, teacherId, "198.51.100.14", uaMacChrome, "passkey");
        assertThat(ipOnly.allowed()).isTrue();
        assertThat(ipOnly.driftDetected()).isFalse();

        // 3. Simultaneous IP-prefix + User-Agent change triggers drift detection
        SessionCheckResult drift = sessionService.registerOrCheckSession(
                ds, primarySession, teacherId, "203.0.113.88", uaLinuxFirefox, "passkey");
        assertThat(drift.allowed()).isTrue();
        assertThat(drift.driftDetected()).isTrue();

        // 4. Mark step-up verified and confirm timestamp persists on subsequent check
        Instant verifiedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        sessionService.markStepUpVerified(ds, primarySession, teacherId, verifiedAt);
        SessionCheckResult afterStepUp = sessionService.registerOrCheckSession(
                ds, primarySession, teacherId, "203.0.113.90", uaLinuxFirefox, "passkey");
        assertThat(afterStepUp.allowed()).isTrue();
        assertThat(afterStepUp.driftDetected()).isFalse();
        assertThat(afterStepUp.stepUpVerifiedAt()).isNotNull();

        // 5. Register a second session, then revoke all other own sessions
        SessionCheckResult secondReg = sessionService.registerOrCheckSession(
                ds, secondarySession, teacherId, "10.20.30.40", uaMacChrome, "email_otp");
        assertThat(secondReg.allowed()).isTrue();

        List<UserSessionView> beforeRevoke = sessionService.listMySessions(ds, teacherId, primarySession);
        assertThat(beforeRevoke).filteredOn(UserSessionView::isActive).hasSize(2);
        assertThat(beforeRevoke).filteredOn(UserSessionView::currentSession).hasSize(1);

        int revokedCount = sessionService.revokeAllOtherOwnSessions(ds, teacherId, primarySession);
        assertThat(revokedCount).isEqualTo(1);

        // Primary stays allowed; secondary is denied as session_revoked
        assertThat(sessionService.registerOrCheckSession(
                ds, primarySession, teacherId, "203.0.113.90", uaLinuxFirefox, "passkey").allowed()).isTrue();

        SessionCheckResult revokedCheck = sessionService.registerOrCheckSession(
                ds, secondarySession, teacherId, "10.20.30.40", uaMacChrome, "email_otp");
        assertThat(revokedCheck.allowed()).isFalse();
        assertThat(revokedCheck.denyReason()).isEqualTo("session_revoked");
    }

    @Test
    @Order(4)
    void killSwitchRevokesWebSessionsAndOauthTokensFreezesAccountAndUnfreezeRestoresAccess() {
        String webSession1 = "zt-killswitch-web-001";
        String webSession2 = "zt-killswitch-web-002";
        String ua = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5) Chrome/128.0.0.0 Safari/537.36";

        assertThat(sessionService.registerOrCheckSession(ds, webSession1, suspectId, "10.10.1.5", ua, "oidc").allowed())
                .isTrue();
        assertThat(sessionService.registerOrCheckSession(ds, webSession2, suspectId, "10.10.2.9", ua, "passkey").allowed())
                .isTrue();

        // Seed active mobile access + refresh tokens in dbo.oauth_tokens
        String familyId = "fam-zt-killswitch-001";
        db.sql("""
                        INSERT INTO dbo.oauth_tokens (
                            token_hash, token_type, family_id, oauth_client_id,
                            user_id, scopes_json, expires_at
                        )
                        VALUES
                            (?, N'access',  ?, ?, ?, N'["profile"]', DATEADD(HOUR, 1, SYSUTCDATETIME())),
                            (?, N'refresh', ?, ?, ?, N'["profile"]', DATEADD(DAY, 14, SYSUTCDATETIME()))
                        """)
                .params(
                        ZeroTrustPolicyService.sha256Hex("mobile-access-token-001"),
                        familyId, oauthClientId, suspectId,
                        ZeroTrustPolicyService.sha256Hex("mobile-refresh-token-001"),
                        familyId, oauthClientId, suspectId)
                .update();

        assertThat(sessionService.isAccountFrozen(ds, suspectId)).isFalse();

        // Trigger 1-Click Compromise Kill-Switch
        KillSwitchResult result = sessionService.executeKillSwitch(
                ds, adminId, suspectId, true, "Suspected credential phishing");
        assertThat(result.targetUserId()).isEqualTo(suspectId);
        assertThat(result.webSessionsRevoked()).isEqualTo(2);
        assertThat(result.oauthTokensRevoked()).isEqualTo(2);
        assertThat(result.accountFrozen()).isTrue();

        Integer activeWebRows = db.sql(
                        "SELECT COUNT(*) FROM dbo.user_session_registry WHERE user_id = ? AND revoked_at IS NULL")
                .param(suspectId)
                .query(Integer.class)
                .single();
        Integer activeOauthRows = db.sql(
                        "SELECT COUNT(*) FROM dbo.oauth_tokens WHERE user_id = ? AND revoked_at IS NULL")
                .param(suspectId)
                .query(Integer.class)
                .single();
        assertThat(activeWebRows).isZero();
        assertThat(activeOauthRows).isZero();

        assertThat(sessionService.isAccountFrozen(ds, suspectId)).isTrue();
        List<FrozenAccountView> frozenList = sessionService.listFrozenAccounts(ds, adminId);
        assertThat(frozenList)
                .extracting(FrozenAccountView::userId)
                .contains(suspectId);

        // Both existing and brand-new sessions are denied with "account_frozen"
        SessionCheckResult deniedFrozen = sessionService.registerOrCheckSession(
                ds, "zt-killswitch-fresh-attempt", suspectId, "10.10.3.12", ua, "email_otp");
        assertThat(deniedFrozen.allowed()).isFalse();
        assertThat(deniedFrozen.denyReason()).isEqualTo("account_frozen");

        // Unfreeze restores sign-in and session access
        sessionService.unfreezeAccount(ds, adminId, suspectId);
        assertThat(sessionService.isAccountFrozen(ds, suspectId)).isFalse();

        SessionCheckResult restored = sessionService.registerOrCheckSession(
                ds, "zt-killswitch-restored-session", suspectId, "10.10.3.12", ua, "passkey");
        assertThat(restored.allowed()).isTrue();

        Integer freezeAuditRows = db.sql("""
                        SELECT COUNT(*)
                        FROM dbo.record_changes
                        WHERE table_name = N'user_account_freezes'
                          AND record_id = ?
                          AND actor_user_id = ?
                        """)
                .params(suspectId, adminId)
                .query(Integer.class)
                .single();
        assertThat(freezeAuditRows).isGreaterThan(0);
    }

    @Test
    @Order(5)
    void anomalyServiceDetectsSweepOffHoursExportAndProbingDeduplicatesAutoFreezesAndResolves() {
        // Configure deterministic thresholds (auto-freeze OFF for first scan)
        policyService.savePolicy(
                ds,
                adminId,
                new SaveZeroTrustPolicyCommand(
                        true, 10, true, true, true, true, false, 15, 6, 20,
                        List.of("api.twilio.com", "api.stripe.com")));

        // 1. Rapid student record sweep: 15 distinct /students/{id} paths in last 5 minutes for teacherId
        for (int i = 1; i <= 15; i++) {
            db.sql("""
                            INSERT INTO dbo.access_log_entries (user_id, district_slug, action, path, http_status, created_at)
                            VALUES (?, N'zero-trust-test', N'GET', ?, 200, SYSUTCDATETIME())
                            """)
                    .params(teacherId, "/students/" + (1000 + i))
                    .update();
        }

        // 2. Off-hours bulk export for schoolAdminId at a guaranteed off-hours local hour within the last 24h
        Instant dbNow = db.sql("SELECT SYSUTCDATETIME()")
                .query((rs, n) -> rs.getTimestamp(1).toInstant())
                .single();
        int currentDetroitHour = ZonedDateTime.ofInstant(dbNow, DETROIT).getHour();
        int hoursBack = 0;
        while (true) {
            int candidateHour = Math.floorMod(currentDetroitHour - hoursBack, 24);
            if (candidateHour < 6 || candidateHour >= 20) {
                break;
            }
            hoursBack++;
        }
        db.sql("""
                        INSERT INTO dbo.access_log_entries (user_id, district_slug, action, path, http_status, created_at)
                        VALUES (?, N'zero-trust-test', N'csv_export', N'/students/export', 200,
                                DATEADD(HOUR, -?, SYSUTCDATETIME()))
                        """)
                .params(schoolAdminId, hoursBack)
                .update();

        // 3. Repeated 403/404 access probing burst: 15 denied hits in last 5 minutes for schoolAdminId
        for (int i = 1; i <= 15; i++) {
            int status = (i % 2 == 0) ? 403 : 404;
            db.sql("""
                            INSERT INTO dbo.access_log_entries (user_id, district_slug, action, path, http_status, created_at)
                            VALUES (?, N'zero-trust-test', N'GET', ?, ?, SYSUTCDATETIME())
                            """)
                    .params(schoolAdminId, "/district/restricted/" + i, status)
                    .update();
        }

        // First scan raises all 3 distinct anomaly alerts without auto-freezing
        AnomalyScanResult firstScan = anomalyService.runAnomalyScan(ds, adminId, DETROIT);
        assertThat(firstScan.newAlertsRaised()).isEqualTo(3);
        assertThat(firstScan.criticalAlertsRaised()).isEqualTo(1);
        assertThat(firstScan.accountsAutoFrozen()).isZero();
        assertThat(anomalyService.countOpenAlerts(ds)).isEqualTo(3);

        List<SecurityAnomalyView> openAlerts = anomalyService.listAlerts(ds, adminId, false);
        assertThat(openAlerts)
                .extracting(SecurityAnomalyView::alertType)
                .containsExactlyInAnyOrder("rapid_student_sweep", "off_hours_export", "auth_probing");

        // Repeat scan deduplicates within the 30-minute window
        AnomalyScanResult repeatScan = anomalyService.runAnomalyScan(ds, adminId, DETROIT);
        assertThat(repeatScan.newAlertsRaised()).isZero();
        assertThat(repeatScan.criticalAlertsRaised()).isZero();
        assertThat(repeatScan.accountsAutoFrozen()).isZero();

        // Enable auto_freeze_critical_anomaly = 1 and trigger a critical sweep on suspectId
        policyService.savePolicy(
                ds,
                adminId,
                new SaveZeroTrustPolicyCommand(
                        true, 10, true, true, true, true, true, 15, 6, 20,
                        List.of("api.twilio.com", "api.stripe.com")));

        assertThat(sessionService.isAccountFrozen(ds, suspectId)).isFalse();
        for (int i = 1; i <= 15; i++) {
            db.sql("""
                            INSERT INTO dbo.access_log_entries (user_id, district_slug, action, path, http_status, created_at)
                            VALUES (?, N'zero-trust-test', N'GET', ?, 200, SYSUTCDATETIME())
                            """)
                    .params(suspectId, "/students/" + (2000 + i))
                    .update();
        }

        AnomalyScanResult autoFreezeScan = anomalyService.runAnomalyScan(ds, adminId, DETROIT);
        assertThat(autoFreezeScan.newAlertsRaised()).isEqualTo(1);
        assertThat(autoFreezeScan.criticalAlertsRaised()).isEqualTo(1);
        assertThat(autoFreezeScan.accountsAutoFrozen()).isEqualTo(1);
        assertThat(sessionService.isAccountFrozen(ds, suspectId)).isTrue();

        List<SecurityAnomalyView> allAlerts = anomalyService.listAlerts(ds, adminId, true);
        assertThat(allAlerts)
                .filteredOn(a -> Long.valueOf(suspectId).equals(a.userId())
                        && "rapid_student_sweep".equals(a.alertType()))
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.severity()).isEqualTo("critical");
                    assertThat(a.status()).isEqualTo("auto_frozen");
                });

        // Resolve open alerts cleanly and reject invalid resolution statuses
        SecurityAnomalyView exportAlert = openAlerts.stream()
                .filter(a -> "off_hours_export".equals(a.alertType()))
                .findFirst()
                .orElseThrow();
        SecurityAnomalyView probingAlert = openAlerts.stream()
                .filter(a -> "auth_probing".equals(a.alertType()))
                .findFirst()
                .orElseThrow();

        assertThatThrownBy(() -> anomalyService.resolveAlert(ds, adminId, exportAlert.id(), "invalid_status", "nope"))
                .isInstanceOf(IllegalArgumentException.class);

        anomalyService.resolveAlert(ds, adminId, exportAlert.id(), "acknowledged", "Verified scheduled state export");
        anomalyService.resolveAlert(ds, adminId, probingAlert.id(), "dismissed", "Bookmarked legacy route");

        assertThat(anomalyService.listAlerts(ds, adminId, false))
                .extracting(SecurityAnomalyView::id)
                .doesNotContain(exportAlert.id(), probingAlert.id());

        List<SecurityAnomalyView> afterResolve = anomalyService.listAlerts(ds, adminId, true);
        assertThat(afterResolve)
                .filteredOn(a -> a.id() == exportAlert.id())
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.status()).isEqualTo("acknowledged");
                    assertThat(a.resolvedAt()).isNotNull();
                    assertThat(a.resolvedByName()).isEqualTo("Dana Security Admin");
                    assertThat(a.resolutionNote()).isEqualTo("Verified scheduled state export");
                });
        assertThat(afterResolve)
                .filteredOn(a -> a.id() == probingAlert.id())
                .singleElement()
                .satisfies(a -> {
                    assertThat(a.status()).isEqualTo("dismissed");
                    assertThat(a.resolvedAt()).isNotNull();
                    assertThat(a.resolutionNote()).isEqualTo("Bookmarked legacy route");
                });
    }

    // ---- Test Helpers ----------------------------------------------------------------------------------

    private static long seedStaffUser(String email, String displayName, String roleKey, Long scopedSchoolId) {
        long userId = db.sql(
                        "INSERT INTO dbo.users (email, display_name, status) VALUES (?, ?, N'active'); "
                                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .params(email, displayName)
                .query(Long.class)
                .single();
        if (scopedSchoolId == null) {
            db.sql("""
                            INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                            SELECT ?, r.id, NULL, 1 FROM dbo.roles r WHERE r.role_key = ?
                            """)
                    .params(userId, roleKey)
                    .update();
        } else {
            db.sql("""
                            INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                            SELECT ?, r.id, ?, 1 FROM dbo.roles r WHERE r.role_key = ?
                            """)
                    .params(userId, scopedSchoolId, roleKey)
                    .update();
            db.sql("INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (?, ?)")
                    .params(userId, scopedSchoolId)
                    .update();
        }
        return userId;
    }

    private static long insert(String sql) {
        return db.sql(sql + "; SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
    }
}
