package org.hydrogen.web.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Set;
import org.hydrogen.core.tenant.TenantContext;
import org.hydrogen.core.tenant.TenantDescriptor;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Standalone contract tests for {@link MobileDiscoveryController}. */
class MobileDiscoveryControllerTest {

    @Test
    void discoveryAdvertisesSisOAuthEndpointsPerAppVariant() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new MobileDiscoveryController(null, null)).build();
        TenantDescriptor tenant = new TenantDescriptor(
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

        TenantContext.runAs(tenant, () -> {
            mockMvc.perform(get("/api/v1/mobile/discovery").param("app", "family"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                    .andExpect(header().string("X-FERPA-Redisclosure-Prohibited", "true"))
                    .andExpect(jsonPath("$.data.serverKind").value("sis"))
                    .andExpect(jsonPath("$.data.districtSlug").value("oakridge"))
                    .andExpect(jsonPath("$.data.schoolName").value("Oakridge Public Schools"))
                    .andExpect(jsonPath("$.data.oauth.clientId").value("hydrogen-mobile-family"))
                    .andExpect(jsonPath("$.data.oauth.redirectUri").value("familyaccess://signed-in"))
                    .andExpect(jsonPath("$.data.oauth.authorizeUrl").value(org.hamcrest.Matchers.endsWith("/oauth/authorize")))
                    .andExpect(jsonPath("$.data.oauth.tokenUrl").value(org.hamcrest.Matchers.endsWith("/oauth/token")))
                    .andExpect(jsonPath("$.data.oauth.revokeUrl").value(org.hamcrest.Matchers.endsWith("/oauth/revoke")))
                    .andExpect(jsonPath("$.data.providers[0].id").value("school"))
                    .andExpect(jsonPath("$.data.providers[0].url").value(org.hamcrest.Matchers.startsWith("/oauth/authorize?")));
            return null;
        });
    }
}
