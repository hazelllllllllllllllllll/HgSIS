package org.hydrogen.web.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.hydrogen.db.tenancy.TenantPoolManager;
import org.hydrogen.domain.api.OAuthPkceService;
import org.hydrogen.domain.api.OAuthPkceService.VerifiedAccessToken;
import org.hydrogen.domain.federation.LmsFederationModels.SsoLaunchRedirect;
import org.hydrogen.domain.federation.LmsFederationService;
import org.hydrogen.web.audit.NonStudentEndpoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Standalone MockMvc contract tests for {@link MobileSsoHandoffController}. */
class MobileSsoHandoffControllerTest {

    private static final String CSP_HEADER = "Content-Security-Policy";
    private static final String JSON_CSP = "default-src 'none'; frame-ancestors 'none'";

    private TenantDescriptor tenant;
    private DataSource dataSource;
    private TenantPoolManager pools;
    private LmsFederationService federationService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        tenant = new TenantDescriptor(
                "oakridge",
                "Oakridge Public Schools",
                Set.of("oakridge.hydrogen.school"),
                "jdbc:sqlserver://localhost:1433;databaseName=hydrogen_oakridge",
                null,
                "sa",
                "unused",
                null,
                null,
                TenantDescriptor.STATUS_ACTIVE);
        dataSource = mock(DataSource.class);
        pools = mock(TenantPoolManager.class);
        federationService = mock(LmsFederationService.class);
        when(pools.primaryFor(tenant)).thenReturn(dataSource);
        mockMvc = MockMvcBuilders.standaloneSetup(new MobileSsoHandoffController(pools, federationService)).build();
    }

    @Test
    void mintsSignedLmsHandoffTokenAndAppliesAllFerpaSecurityHeaders() throws Exception {
        String signedToken = "eyJ2IjoxLCJqdGkiOiJqdGktMTIzIiwiZW1haWwiOiJtYXlhQG9ha3JpZGdlLnRlc3QifQ."
                + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String redirectUrl = "https://lms.oakridge.test/lms/sso/callback?token="
                + URLEncoder.encode(signedToken, StandardCharsets.UTF_8);
        SsoLaunchRedirect launch = new SsoLaunchRedirect(
                redirectUrl,
                "jti-123",
                Instant.parse("2026-10-15T14:01:00Z"),
                "student",
                "/lms/");

        when(federationService.mintSsoLaunchRedirect(dataSource, "oakridge", 42L, "/lms/"))
                .thenReturn(Optional.of(launch));

        VerifiedAccessToken token = new VerifiedAccessToken(
                10L,
                "oakridge",
                5L,
                "hydrogen-mobile-student",
                42L,
                Set.of(OAuthPkceService.SCOPE_ME_READ, OAuthPkceService.SCOPE_GRADES_READ),
                "fam-1",
                Instant.parse("2026-10-15T15:00:00Z"));

        TenantContext.runAs(tenant, () -> {
            ResultActions result = mockMvc.perform(post("/api/v1/mobile/lms-handoff")
                            .requestAttr(ApiSecurityConfig.VERIFIED_TOKEN_ATTRIBUTE, token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.lmsBaseUrl").value("https://lms.oakridge.test"))
                    .andExpect(jsonPath("$.data.handoffToken").value(signedToken))
                    .andExpect(jsonPath("$.data.expiresInSeconds").value(60));
            assertAllFiveSecurityHeaders(result);
            return null;
        });

        verify(federationService).mintSsoLaunchRedirect(dataSource, "oakridge", 42L, "/lms/");
    }

    @Test
    void returns404NotFoundWhenLmsFederationIsDisabledOrUnconfigured() throws Exception {
        when(federationService.mintSsoLaunchRedirect(dataSource, "oakridge", 42L, "/lms/"))
                .thenReturn(Optional.empty());

        VerifiedAccessToken token = new VerifiedAccessToken(
                10L,
                "oakridge",
                5L,
                "hydrogen-mobile-student",
                42L,
                Set.of(OAuthPkceService.SCOPE_ME_READ),
                "fam-1",
                Instant.parse("2026-10-15T15:00:00Z"));

        TenantContext.runAs(tenant, () -> {
            ResultActions result = mockMvc.perform(post("/api/v1/mobile/lms-handoff")
                            .requestAttr(ApiSecurityConfig.VERIFIED_TOKEN_ATTRIBUTE, token))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("not_found"));
            assertAllFiveSecurityHeaders(result);
            return null;
        });
    }

    @Test
    void rejectsMissingOrCrossTenantBearerTokenWith401Unauthorized() throws Exception {
        TenantContext.runAs(tenant, () -> {
            ResultActions missing = mockMvc.perform(post("/api/v1/mobile/lms-handoff"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
                            "Bearer realm=\"hydrogen-api\", error=\"invalid_token\""))
                    .andExpect(jsonPath("$.error.code").value("unauthorized"));
            assertAllFiveSecurityHeaders(missing);

            VerifiedAccessToken wrongTenantToken = new VerifiedAccessToken(
                    11L,
                    "other-district",
                    5L,
                    "hydrogen-mobile-student",
                    42L,
                    Set.of(OAuthPkceService.SCOPE_ME_READ),
                    "fam-2",
                    Instant.parse("2026-10-15T15:00:00Z"));

            ResultActions crossTenant = mockMvc.perform(post("/api/v1/mobile/lms-handoff")
                            .requestAttr(ApiSecurityConfig.VERIFIED_TOKEN_ATTRIBUTE, wrongTenantToken))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("unauthorized"));
            assertAllFiveSecurityHeaders(crossTenant);
            return null;
        });

        verifyNoInteractions(federationService);
    }

    @Test
    void rejectsBearerTokenMissingMeReadScopeWith403InsufficientScope() throws Exception {
        VerifiedAccessToken token = new VerifiedAccessToken(
                12L,
                "oakridge",
                5L,
                "hydrogen-mobile-student",
                42L,
                Set.of(OAuthPkceService.SCOPE_GRADES_READ),
                "fam-3",
                Instant.parse("2026-10-15T15:00:00Z"));

        TenantContext.runAs(tenant, () -> {
            ResultActions result = mockMvc.perform(post("/api/v1/mobile/lms-handoff")
                            .requestAttr(ApiSecurityConfig.VERIFIED_TOKEN_ATTRIBUTE, token))
                    .andExpect(status().isForbidden())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
                            "Bearer realm=\"hydrogen-api\", error=\"insufficient_scope\", scope=\"me:read\""))
                    .andExpect(jsonPath("$.error.code").value("insufficient_scope"));
            assertAllFiveSecurityHeaders(result);
            return null;
        });

        verifyNoInteractions(federationService);
    }

    @Test
    void controllerDeclaresNonStudentEndpointAnnotationWithReason() {
        NonStudentEndpoint annotation = MobileSsoHandoffController.class.getAnnotation(NonStudentEndpoint.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.reason()).isNotBlank();
    }

    private static void assertAllFiveSecurityHeaders(ResultActions result) throws Exception {
        result.andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-FERPA-Redisclosure-Prohibited", "true"))
                .andExpect(header().string(CSP_HEADER, JSON_CSP));
    }
}
