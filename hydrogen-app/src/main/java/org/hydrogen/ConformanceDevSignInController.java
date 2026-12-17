package org.hydrogen;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.hydrogen.core.role.HydrogenRoleProperties;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.auth.AuthIdentityRepository;
import org.hydrogen.domain.auth.AuthMethod;
import org.hydrogen.domain.auth.AuthUser;
import org.hydrogen.domain.auth.DirectoryUser;
import org.hydrogen.domain.auth.EmailOtpService;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.hydrogen.web.dataworkspace.ConditionalOnDataWorkspaceRole;
import org.hydrogen.web.security.DevSignInOptionsProvider;
import org.hydrogen.web.security.SignInPage;
import org.hydrogen.web.security.SignInSessions;
import org.hydrogen.web.security.TrackSelectionController;
import org.hydrogen.web.ui.RootController;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Conformance- and development-only quick sign-in: one click per seeded role, plus an email box to jump into
 * any active user in the current district without running the email OTP loop.
 *
 * <p>Strictly gated to {@code @Profile("conformance")}. Absent from production builds and contexts.
 * Every sign-in POST remains CSRF-protected and scoped to the host-bound district.
 */
@Controller
@Profile("conformance")
@ConditionalOnDataWorkspaceRole
@NonStudentEndpoint("Conformance-only quick development sign-in")
class ConformanceDevSignInController implements DevSignInOptionsProvider {

    static final String POST_PATH = "/_conformance/dev-sign-in";

    private static final String LIST_OPTIONS_SQL = """
            WITH ranked AS (
                SELECT
                    u.id,
                    u.email,
                    u.display_name,
                    CASE
                        WHEN r.name IS NOT NULL THEN r.name COLLATE DATABASE_DEFAULT
                        WHEN EXISTS (SELECT 1 FROM dbo.guardians g WHERE g.user_id = u.id) THEN N'Parent Portal'
                        WHEN EXISTS (
                            SELECT 1 FROM dbo.students st
                            WHERE st.status = N'active'
                              AND TRY_CAST(JSON_VALUE(st.custom_fields_json, N'$.portalUserId') AS BIGINT) = u.id
                        ) THEN N'Student Portal'
                        ELSE N'Staff (no role)'
                    END AS role_label,
                    s.name AS school_name,
                    CASE
                        WHEN r.role_key = N'district_admin' THEN 1
                        WHEN r.role_key = N'school_admin' THEN 2
                        WHEN r.role_key = N'registrar' THEN 3
                        WHEN r.role_key = N'attendance_clerk' THEN 4
                        WHEN r.role_key = N'teacher' THEN 5
                        WHEN r.role_key = N'counselor' THEN 6
                        WHEN r.role_key = N'case_manager' THEN 7
                        WHEN r.role_key = N'sped_director' THEN 8
                        WHEN r.role_key = N'pupil_accountant' THEN 9
                        WHEN r.role_key IS NULL AND EXISTS (SELECT 1 FROM dbo.guardians g WHERE g.user_id = u.id) THEN 10
                        WHEN r.role_key IS NULL AND EXISTS (
                            SELECT 1 FROM dbo.students st
                            WHERE st.status = N'active'
                              AND TRY_CAST(JSON_VALUE(st.custom_fields_json, N'$.portalUserId') AS BIGINT) = u.id
                        ) THEN 11
                        WHEN r.role_key = N'special_programs_director' THEN 12
                        WHEN r.role_key = N'related_service_provider' THEN 13
                        WHEN r.role_key = N'student_stability_liaison' THEN 14
                        WHEN r.role_key IS NULL THEN 99
                        ELSE 50
                    END AS role_rank,
                    ROW_NUMBER() OVER (
                        PARTITION BY u.id
                        ORDER BY
                            CASE r.role_key
                                WHEN N'district_admin' THEN 1
                                WHEN N'school_admin' THEN 2
                                WHEN N'registrar' THEN 3
                                WHEN N'attendance_clerk' THEN 4
                                WHEN N'teacher' THEN 5
                                ELSE 50
                            END,
                            ura.id
                    ) AS rn
                FROM dbo.users u
                LEFT JOIN dbo.user_role_assignments ura
                       ON ura.user_id = u.id
                      AND ura.active = 1
                      AND ura.ended_at IS NULL
                LEFT JOIN dbo.roles r
                       ON r.id = ura.role_id
                LEFT JOIN dbo.schools s
                       ON s.id = ura.school_id
                WHERE u.status = N'active'
            )
            SELECT TOP 24
                role_label,
                display_name,
                school_name,
                email
            FROM ranked
            WHERE rn = 1
            ORDER BY role_rank, school_name, display_name, id
            """;

    private final TenantPoolManager pools;
    private final AuthIdentityRepository identities;
    private final SignInSessions sessions;
    private final LmsFederationService federationService;

    private final String landingPath;

    ConformanceDevSignInController(
            TenantPoolManager pools,
            AuthIdentityRepository identities,
            SignInSessions sessions,
            Environment environment) {
        this(pools, identities, sessions, environment, null);
    }

    @Autowired
    ConformanceDevSignInController(
            TenantPoolManager pools,
            AuthIdentityRepository identities,
            SignInSessions sessions,
            Environment environment,
            ObjectProvider<LmsFederationService> federationServiceProvider) {
        this.pools = Objects.requireNonNull(pools, "pools");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.federationService = federationServiceProvider == null ? null : federationServiceProvider.getIfAvailable();
        // Smart Home on a web node; the Data Workspace on a node that runs only the reporting role.
        this.landingPath = RootController.landingPathFor(HydrogenRoleProperties.from(environment));
    }

    @Override
    public String postPath() {
        return POST_PATH;
    }

    @Override
    public List<SignInPage.DevOption> optionsFor(TenantDescriptor tenant) {
        DataSource ds = pools.primaryFor(tenant);
        return JdbcClient.create(ds)
                .sql(LIST_OPTIONS_SQL)
                .query((rs, rowNum) -> {
                    String roleLabel = rs.getString("role_label");
                    String displayName = rs.getString("display_name");
                    String schoolName = rs.getString("school_name");
                    String email = rs.getString("email");
                    String who = (schoolName == null || schoolName.isBlank())
                            ? displayName
                            : displayName + " · " + schoolName;
                    return new SignInPage.DevOption(roleLabel, who, email);
                })
                .list();
    }

    @PostMapping(POST_PATH)
    String signIn(
            @RequestParam(name = "email", defaultValue = "") String email,
            @RequestParam(name = "stay", required = false) String stay,
            HttpServletRequest request,
            HttpServletResponse response) {
        String address = EmailOtpService.normalize(email);
        if (address.isEmpty()) {
            return "redirect:/sign-in?error=1";
        }
        TenantDescriptor tenant = TenantContext.requireCurrent();
        DataSource ds = pools.primaryFor(tenant);
        Optional<DirectoryUser> found = identities.findActiveUserByEmail(ds, address);
        if (found.isEmpty()) {
            return "redirect:/sign-in?error=1";
        }
        DirectoryUser user = found.get();
        identities.recordSignIn(ds, user.id(), AuthMethod.EMAIL_OTP, null, null, user.email());
        sessions.complete(
                request,
                response,
                new AuthUser(
                        user.id(),
                        tenant.slug(),
                        user.email(),
                        user.displayName(),
                        AuthMethod.EMAIL_OTP,
                        false,
                        sessions.clock().instant()));
        if ("/home".equals(landingPath)) {
            String unifiedLanding = TrackSelectionController.resolveUnifiedLanding(
                    request, ds, federationService, stay);
            if (unifiedLanding != null) {
                return "redirect:" + unifiedLanding;
            }
        }
        boolean hasStaffRole = JdbcClient.create(ds)
                .sql("SELECT COUNT(*) FROM dbo.user_role_assignments WHERE user_id = ? AND active = 1 AND ended_at IS NULL")
                .param(user.id())
                .query(Integer.class)
                .single() > 0;
        if (!hasStaffRole && "/home".equals(landingPath)) {
            boolean hasPortal = JdbcClient.create(ds)
                    .sql("""
                            SELECT CASE
                                WHEN EXISTS (SELECT 1 FROM dbo.guardians g WHERE g.user_id = ?)
                                  OR EXISTS (
                                      SELECT 1 FROM dbo.students s
                                      WHERE s.status = N'active'
                                        AND TRY_CAST(JSON_VALUE(s.custom_fields_json, N'$.portalUserId') AS BIGINT) = ?
                                  )
                                THEN 1 ELSE 0 END
                            """)
                    .params(user.id(), user.id())
                    .query(Integer.class)
                    .single() == 1;
            if (hasPortal) {
                return "redirect:/portal";
            }
        }
        return "redirect:" + landingPath;
    }
}
