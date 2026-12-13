package org.hydrogen.webhooks.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Finding 2: the loopback relaxation lives in testFixtures, so the main jar has no public way to turn it on, and even
 * when it is on it only ever admits plain {@code http} to a target whose every answer is loopback.
 */
class TestOnlyLoopbackPolicyTest {

    private static InetAddress ip(String literal) {
        return InetAddress.ofLiteral(literal);
    }

    private static final DnsResolver DNS = host -> switch (host) {
        case "hooks.example.com" -> new InetAddress[] {ip("93.184.216.34")};
        case "localhost.attacker.example" -> new InetAddress[] {ip("127.0.0.1"), ip("::1")};
        case "mixed-loopback.attacker.example" -> new InetAddress[] {ip("127.0.0.1"), ip("93.184.216.34")};
        case "public-then-loopback.attacker.example" -> new InetAddress[] {ip("93.184.216.34"), ip("127.0.0.1")};
        default -> throw new UnknownHostException(host);
    };

    @Test
    void mainJarExposesNoPublicLoopbackFactory() {
        Method[] loopbackMethods = Arrays.stream(WebhookEgressPolicy.class.getDeclaredMethods())
                .filter(m -> m.getName().toLowerCase().contains("loopback"))
                .toArray(Method[]::new);
        for (Method m : loopbackMethods) {
            assertThat(Modifier.isPublic(m.getModifiers()) || Modifier.isProtected(m.getModifiers()))
                    .as("WebhookEgressPolicy.%s must not be public or protected", m.getName())
                    .isFalse();
        }
    }

    @Test
    void theFixtureIsCompiledIntoTestFixturesNotMain() throws Exception {
        Path main = Path.of(WebhookEgressPolicy.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path fixture = Path.of(TestEgressPolicies.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertThat(fixture).isNotEqualTo(main);
        assertThat(fixture.getFileName().toString()).containsAnyOf("testFixtures", "test-fixtures");
        String entry = "org/hydrogen/webhooks/delivery/TestEgressPolicies.class";
        if (java.nio.file.Files.isDirectory(main)) {
            assertThat(main.resolve(entry)).doesNotExist();
        } else {
            try (java.util.jar.JarFile jar = new java.util.jar.JarFile(main.toFile())) {
                assertThat(jar.getEntry(entry)).as("main jar entry " + entry).isNull();
                assertThat(jar.getEntry("org/hydrogen/webhooks/delivery/WebhookEgressPolicy.class")).isNotNull();
            }
        }
    }

    @Test
    void httpsToLoopbackIsNeverAdmittedOnTheTestPortOrOnPort443() {
        for (int port : new int[] {18080, 443}) {
            WebhookUrlGuard guard = new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(port), DNS);
            String suffix = port == 443 ? "" : ":" + port;
            assertThat(guard.isAllowed("https://127.0.0.1" + suffix + "/")).as("port %d", port).isFalse();
            assertThat(guard.isAllowed("https://[::1]" + suffix + "/")).as("port %d", port).isFalse();
            assertThat(guard.isAllowed("https://localhost.attacker.example" + suffix + "/")).as("port %d", port).isFalse();
            assertThat(guard.isAllowed("https://mixed-loopback.attacker.example" + suffix + "/")).as("port %d", port)
                    .isFalse();
            assertThat(guard.isAllowed("https://public-then-loopback.attacker.example" + suffix + "/"))
                    .as("port %d", port).isFalse();
        }
    }

    @Test
    void plainHttpNeedsEveryAnswerToBeLoopback() throws WebhookUrlRejectedException {
        WebhookUrlGuard guard = new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(18080), DNS);
        assertThat(guard.validate("http://localhost.attacker.example:18080/").port()).isEqualTo(18080);
        assertThat(guard.isAllowed("http://mixed-loopback.attacker.example:18080/")).isFalse();
        assertThat(guard.isAllowed("http://public-then-loopback.attacker.example:18080/")).isFalse();
        assertThat(guard.isAllowed("http://hooks.example.com:18080/")).isFalse();
    }

    @Test
    void port443WithTheOptInStillBehavesExactlyLikeProduction() {
        WebhookUrlGuard guard = new WebhookUrlGuard(TestEgressPolicies.loopbackHttpForTests(443), DNS);
        assertThat(guard.isAllowed("https://hooks.example.com/")).isTrue();
        assertThat(guard.isAllowed("http://127.0.0.1:443/")).isTrue();
        assertThat(guard.isAllowed("http://hooks.example.com:443/")).isFalse();
    }

    @Test
    void rejectsOutOfRangePorts() {
        assertThatThrownBy(() -> TestEgressPolicies.loopbackHttpForTests(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TestEgressPolicies.loopbackHttpForTests(65536))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
