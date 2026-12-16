package org.hydrogen.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.migration.HydrogenMigrator;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.db.test.SharedSqlServer;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Unit and live-database tests for P2-13 ({@link SignInSessions} NIST SP 800-63B Rev 4 AAL3
 * 15-minute idle timeout for privileged/Tier-3 roles and {@link HydrogenSessionConfig.StaticFilesWithoutSessionFilter}
 * {@code /img/} exemption).
 */
class SignInSessionsTest {

    private static final int STANDARD_TIMEOUT_SECONDS = 1800;

    private static String dbName;
    private static TenantDescriptor tenant;
    private static TenantPoolManager pools;
    private static long privilegedAdminId;
    private static long schoolNurseId;
    private static long teacherId;

    @BeforeAll
    static void setUp() {
        dbName = SharedSqlServer.createDatabase("signin_sessions_p213");
        tenant = new TenantDescriptor(
                "sess-p213",
                "Session Timeout Test District",
                Set.of("sess-p213.test"),
                SharedSqlServer.jdbcUrl(dbName),
                null,
                SharedSqlServer.username(),
                SharedSqlServer.password(),
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        pools = new TenantPoolManager(4, 4);
        new HydrogenMigrator().migrateDistrict(tenant, pools.primaryFor(tenant));

        JdbcClient jdbc = JdbcClient.create(pools.primaryFor(tenant));
        long districtId = jdbc.sql(
                        "INSERT INTO dbo.districts (slug, name) VALUES (N'sess-p213', N'Session Timeout Test District'); "
                                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .query(Long.class)
                .single();
        long schoolId = jdbc.sql(
                        "INSERT INTO dbo.schools (district_id, name) VALUES (?, N'Pinecrest High'); "
                                + "SELECT CAST(SCOPE_IDENTITY() AS BIGINT)")
                .param(districtId)
                .query(Long.class)
                .single();

        privilegedAdminId = createUserWithRole(jdbc, "admin@p213.test", "Jordan Admin", "district_admin", null);
        schoolNurseId = createUserWithRole(jdbc, "nurse@p213.test", "Riley Nurse", "school_nurse", schoolId);
        teacherId = createUserWithRole(jdbc, "teacher@p213.test", "Casey Teacher", "teacher", schoolId);
    }

    @AfterAll
    static void tearDown() {
        if (pools != null) {
            pools.close();
        }
        if (dbName != null) {
            SharedSqlServer.dropDatabaseQuietly(dbName);
        }
    }

    @Test
    void privilegedAndTier3UsersReceive900SecondIdleTimeoutWhileStandardStaffKeepDefault() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-10-15T14:00:00Z"), ZoneOffset.UTC);
        AuthUserSecurityContextRepository repo = new AuthUserSecurityContextRepository();
        SignInSessions sessions = new SignInSessions(repo, clock, pools, new AuthIdentityRepository());

        TenantContext.runAs(tenant, () -> {
            // 1. district_admin -> 900s idle timeout
            MockHttpServletRequest adminReq = requestWithDefaultTimeout(STANDARD_TIMEOUT_SECONDS);
            MockHttpServletResponse adminRes = new MockHttpServletResponse();
            sessions.complete(adminReq, adminRes, new AuthUser(
                    privilegedAdminId, tenant.slug(), "admin@p213.test", "Jordan Admin",
                    AuthMethod.OIDC, true, clock.instant()));
            HttpSession adminSession = adminReq.getSession(false);
            assertThat(adminSession).isNotNull();
            assertThat(adminSession.getMaxInactiveInterval())
                    .isEqualTo(SignInSessions.PRIVILEGED_IDLE_TIMEOUT_SECONDS)
                    .isEqualTo(900);

            // 2. school_nurse (Tier-3 role) -> 900s idle timeout
            MockHttpServletRequest nurseReq = requestWithDefaultTimeout(STANDARD_TIMEOUT_SECONDS);
            MockHttpServletResponse nurseRes = new MockHttpServletResponse();
            sessions.complete(nurseReq, nurseRes, new AuthUser(
                    schoolNurseId, tenant.slug(), "nurse@p213.test", "Riley Nurse",
                    AuthMethod.OIDC, true, clock.instant()));
            HttpSession nurseSession = nurseReq.getSession(false);
            assertThat(nurseSession).isNotNull();
            assertThat(nurseSession.getMaxInactiveInterval()).isEqualTo(900);

            // 3. teacher (non-privileged role) -> standard timeout remains untouched
            MockHttpServletRequest teacherReq = requestWithDefaultTimeout(STANDARD_TIMEOUT_SECONDS);
            MockHttpServletResponse teacherRes = new MockHttpServletResponse();
            sessions.complete(teacherReq, teacherRes, new AuthUser(
                    teacherId, tenant.slug(), "teacher@p213.test", "Casey Teacher",
                    AuthMethod.OIDC, true, clock.instant()));
            HttpSession teacherSession = teacherReq.getSession(false);
            assertThat(teacherSession).isNotNull();
            assertThat(teacherSession.getMaxInactiveInterval()).isNotEqualTo(900);
            return null;
        });
    }

    @Test
    void staticFilesWithoutSessionFilterExemptsImgCssJsAndFaviconButPreservesAppRoutes() throws Exception {
        HydrogenSessionConfig.StaticFilesWithoutSessionFilter filter =
                new HydrogenSessionConfig.StaticFilesWithoutSessionFilter();

        for (String staticPath : new String[] {"/img/district-crest.svg", "/css/b3c.css", "/js/shell.js", "/favicon.ico"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", staticPath);
            req.setCookies(
                    new Cookie(HydrogenSessionConfig.COOKIE_NAME, "session-token-value"),
                    new Cookie("theme", "orbit"));
            MockHttpServletResponse res = new MockHttpServletResponse();
            AtomicReference<Cookie[]> seenCookies = new AtomicReference<>();
            FilterChain chain = (servletReq, servletRes) -> seenCookies.set(((HttpServletRequest) servletReq).getCookies());

            filter.doFilter(req, res, chain);
            assertThat(seenCookies.get())
                    .as("Session cookie must be hidden for %s", staticPath)
                    .extracting(Cookie::getName)
                    .containsExactly("theme");
        }

        MockHttpServletRequest appReq = new MockHttpServletRequest("GET", "/students/1");
        appReq.setCookies(new Cookie(HydrogenSessionConfig.COOKIE_NAME, "session-token-value"));
        MockHttpServletResponse appRes = new MockHttpServletResponse();
        AtomicReference<Cookie[]> appCookies = new AtomicReference<>();
        FilterChain appChain = (servletReq, servletRes) -> appCookies.set(((HttpServletRequest) servletReq).getCookies());

        filter.doFilter(appReq, appRes, appChain);
        assertThat(appCookies.get())
                .as("Session cookie must be preserved on /students/1")
                .extracting(Cookie::getName)
                .containsExactly(HydrogenSessionConfig.COOKIE_NAME);
    }

    private static MockHttpServletRequest requestWithDefaultTimeout(int defaultTimeoutSeconds) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        HttpSession pre = req.getSession(true);
        pre.setMaxInactiveInterval(defaultTimeoutSeconds);
        return req;
    }

    private static long createUserWithRole(
            JdbcClient jdbc, String email, String displayName, String roleKey, Long schoolId) {
        long userId = jdbc.sql("""
                        INSERT INTO dbo.users (email, display_name, status)
                        VALUES (?, ?, N'active');
                        SELECT CAST(SCOPE_IDENTITY() AS BIGINT)
                        """)
                .params(email, displayName)
                .query(Long.class)
                .single();
        if (schoolId == null) {
            jdbc.sql("""
                            INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                            SELECT ?, id, NULL, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                            """)
                    .params(userId, roleKey)
                    .update();
        } else {
            jdbc.sql("""
                            INSERT INTO dbo.user_role_assignments (user_id, role_id, school_id, active)
                            SELECT ?, id, ?, 1 FROM dbo.roles WHERE role_key COLLATE DATABASE_DEFAULT = ?
                            """)
                    .params(userId, schoolId, roleKey)
                    .update();
        }
        return userId;
    }
}
