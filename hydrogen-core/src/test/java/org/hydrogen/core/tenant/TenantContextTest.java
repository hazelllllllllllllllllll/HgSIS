package org.hydrogen.core.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import org.junit.jupiter.api.Test;

class TenantContextTest {

    private static TenantDescriptor district(String slug) {
        return new TenantDescriptor(
                slug,
                "District " + slug,
                Set.of(slug + ".test"),
                "jdbc:sqlserver://localhost;databaseName=" + slug,
                null,
                "app_user",
                "app-secret",
                "sis_query",
                "query-secret",
                TenantDescriptor.STATUS_ACTIVE);
    }

    private final TenantDescriptor districtA = district("district-a");
    private final TenantDescriptor districtB = district("district-b");

    @Test
    void bindsTheTenantForTheDurationOfTheAction() throws Exception {
        assertThat(TenantContext.current()).isEmpty();

        String slug = TenantContext.runAs(districtA, () -> TenantContext.requireCurrent().slug());

        assertThat(slug).isEqualTo("district-a");
        assertThat(TenantContext.current()).isEmpty();
    }

    @Test
    void prohibitsNestedSwitchToDifferentDistrict() throws Exception {
        assertThatThrownBy(() -> TenantContext.runAs(
                        districtA, () -> TenantContext.runAs(districtB, () -> "reached district-b")))
                .isInstanceOf(TenantSwitchProhibitedException.class)
                .hasMessageContaining("district-a")
                .hasMessageContaining("district-b");
        assertThat(TenantContext.current()).isEmpty();

        // Re-entering the same district is allowed, and the outer binding survives the inner exit.
        String seen = TenantContext.runAs(districtA, () -> {
            String inner = TenantContext.runAs(district("district-a"), () -> TenantContext.requireCurrent().slug());
            return inner + "/" + TenantContext.requireCurrent().slug();
        });
        assertThat(seen).isEqualTo("district-a/district-a");

        assertThat(TenantContext.current()).isEmpty();
    }

    @Test
    void clearsTheBindingWhenTheActionThrows() {
        assertThatThrownBy(() -> TenantContext.runAs(districtA, () -> {
                    throw new IllegalStateException("boom");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");

        assertThat(TenantContext.current()).isEmpty();
    }

    @Test
    void requireCurrentFailsWhenNoTenantIsBound() {
        assertThatThrownBy(TenantContext::requireCurrent)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No tenant");
    }

    @Test
    void bindingIsNotVisibleToOtherThreads() throws Exception {
        Boolean boundElsewhere = TenantContext.runAs(districtA, () -> {
            boolean[] bound = new boolean[1];
            Thread other = Thread.ofVirtual().start(() -> bound[0] = TenantContext.current().isPresent());
            other.join();
            return bound[0];
        });

        assertThat(boundElsewhere).isFalse();
    }

    @Test
    void descriptorCopiesHostnamesAndKeepsPasswordsOutOfToString() {
        java.util.HashSet<String> hosts = new java.util.HashSet<>(Set.of("district-a.test"));
        TenantDescriptor tenant = new TenantDescriptor(
                "district-a", "District A", hosts, "jdbc:sqlserver://x", null,
                "app_user", "app-secret", "sis_query", "query-secret", TenantDescriptor.STATUS_ACTIVE);
        hosts.add("evil.example.com");

        assertThat(tenant.hostnames()).containsExactly("district-a.test");
        assertThat(tenant.isActive()).isTrue();
        assertThat(tenant.toString()).contains("district-a").doesNotContain("app-secret").doesNotContain("query-secret");
    }

    @Test
    void descriptorRejectsSlugsOutsideDnsLabelCharset() {
        for (String bad : new String[] {
                "", " ", "district_a", "district:a", "district%a", "District-A", "-leading", "trailing-", "a".repeat(64)
        }) {
            assertThatThrownBy(() -> district(bad))
                    .as("slug '%s'", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(district("a").slug()).isEqualTo("a");
        assertThat(district("a".repeat(63)).slug()).hasSize(63);
    }
}
