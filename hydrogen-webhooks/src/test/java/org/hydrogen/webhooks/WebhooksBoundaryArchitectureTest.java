package org.hydrogen.webhooks;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import javax.net.ssl.SSLSocketFactory;
import org.hydrogen.webhooks.delivery.DnsResolver;
import org.hydrogen.webhooks.delivery.HttpWebhookDispatcher;
import org.hydrogen.webhooks.delivery.WebhookUrlGuard;
import org.hydrogen.webhooks.oauth.PkceVerifier;
import org.junit.jupiter.api.Test;

/**
 * Enforces the pure-JVM boundary of {@code hydrogen-webhooks}: zero Spring, zero JDBC/JPA, zero Jackson 2 and zero
 * coupling to any sibling host module, so a host (hydrogen-domain / -web / -worker) wires it in and never the reverse.
 */
class WebhooksBoundaryArchitectureTest {

    private static final int JAVA_25_CLASS_FILE_MAJOR = 69;

    private static final ArchRule NO_FORBIDDEN_DEPENDENCIES = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.springframework..",
                    "java.sql..",
                    "javax.sql..",
                    "java.net.http..",
                    "java.lang.reflect..",
                    "java.lang.invoke..",
                    "jakarta..",
                    "javax.persistence..",
                    "org.hibernate..",
                    "com.fasterxml.jackson..",
                    "javax.servlet..",
                    "org.hydrogen.core..",
                    "org.hydrogen.spi..",
                    "org.hydrogen.db..",
                    "org.hydrogen.domain..",
                    "org.hydrogen.web..",
                    "org.hydrogen.worker..",
                    "org.hydrogen.hub..",
                    "org.hydrogen.reporting..",
                    "org.hydrogen.documents..",
                    "org.hydrogen.app..");

    @Test
    void mainClassesAreJava25BytecodeWithZeroSpringJdbcJpaJackson2OrHostModuleDependencies()
            throws URISyntaxException, IOException {
        JavaClasses classes = importMain();

        // Sanity: the scanner really read this module's Java 25 class files, so "no violations" is not vacuous.
        assertThat(classes.contain(PkceVerifier.class)).isTrue();
        assertThat(classes.contain(HttpWebhookDispatcher.class)).isTrue();
        assertThat(classes.contain(WebhookUrlGuard.class)).isTrue();
        assertThat(classes.size()).as("imported main class count").isGreaterThanOrEqualTo(25);
        assertThat(classFileMajorVersion(PkceVerifier.class)).as("class file major version (Java 25)")
                .isEqualTo(JAVA_25_CLASS_FILE_MAJOR);

        NO_FORBIDDEN_DEPENDENCIES.check(classes);
    }

    /** Only the JDK (minus what NO_FORBIDDEN_DEPENDENCIES removes) and this module. */
    private static final ArchRule ONLY_JDK_AND_OWN_PACKAGES = noClasses()
            .should().dependOnClassesThat().resideOutsideOfPackages(
                    "org.hydrogen.webhooks..",
                    "java..",
                    "javax.crypto..",
                    "javax.net.ssl..")
            .allowEmptyShould(false);

    /**
     * Only DnsResolver may resolve names. Anything else that resolved a hostname (or built a socket address or TLS
     * socket from one) would re-open the DNS-rebinding window the pinned client closes.
     */
    private static final ArchRule NO_RESOLUTION_OUTSIDE_DNS_RESOLVER = noClasses()
            .that().doNotHaveFullyQualifiedName(DnsResolver.class.getName())
            .should().callMethod(InetAddress.class, "getAllByName", String.class)
            .orShould().callMethod(InetAddress.class, "getByName", String.class)
            .orShould().callConstructor(InetSocketAddress.class, String.class, int.class)
            .orShould().callConstructor(Socket.class, String.class, int.class)
            .orShould().callMethod(SSLSocketFactory.class, "createSocket", String.class, int.class)
            .orShould().callMethod(javax.net.SocketFactory.class, "createSocket", String.class, int.class)
            .allowEmptyShould(false);

    /**
     * Legacy URL/HttpURLConnection APIs perform their own unpinned DNS resolution and follow redirects unless
     * carefully disabled; all outbound HTTP in this module must go through the IP-pinned TLS socket client.
     */
    private static final ArchRule NO_LEGACY_URL_CLIENTS = noClasses()
            .should().dependOnClassesThat().haveFullyQualifiedName(java.net.URL.class.getName())
            .orShould().dependOnClassesThat().haveFullyQualifiedName(java.net.HttpURLConnection.class.getName())
            .orShould().dependOnClassesThat().haveFullyQualifiedName(javax.net.ssl.HttpsURLConnection.class.getName())
            .allowEmptyShould(false);

    @Test
    void negativeControlCatchesAJdbcDependency() {
        assertViolates(NO_FORBIDDEN_DEPENDENCIES, JdbcControlFixture.class);
    }

    @Test
    void negativeControlCatchesJavaNetHttpReflectionAndInvoke() {
        assertViolates(NO_FORBIDDEN_DEPENDENCIES, JavaNetHttpControlFixture.class);
        assertViolates(NO_FORBIDDEN_DEPENDENCIES, ReflectionControlFixture.class);
        assertViolates(NO_FORBIDDEN_DEPENDENCIES, MethodHandleControlFixture.class);
    }

    @Test
    void mainClassesDoNotUseLegacyUrlOrHttpUrlConnectionClients() throws URISyntaxException, IOException {
        NO_LEGACY_URL_CLIENTS.check(importMain());
    }

    @Test
    void negativeControlCatchesLegacyUrlAndHttpUrlConnection() {
        assertViolates(NO_LEGACY_URL_CLIENTS, LegacyUrlControlFixture.class);
        assertViolates(NO_LEGACY_URL_CLIENTS, HttpUrlConnectionControlFixture.class);
    }

    @Test
    void mainClassesDependOnlyOnTheJdkAndTheirOwnPackages() throws URISyntaxException, IOException {
        ONLY_JDK_AND_OWN_PACKAGES.check(importMain());
    }

    @Test
    void negativeControlCatchesANonJdkDependencyUnderTheAllowList() {
        assertViolates(ONLY_JDK_AND_OWN_PACKAGES, AllowListControlFixture.class);
    }

    @Test
    void onlyDnsResolverResolvesHostnames() throws URISyntaxException, IOException {
        NO_RESOLUTION_OUTSIDE_DNS_RESOLVER.check(importMain());
    }

    @Test
    void negativeControlCatchesAHostnameResolution() {
        assertViolates(NO_RESOLUTION_OUTSIDE_DNS_RESOLVER, ResolvingControlFixture.class);
    }

    /** The rule must fire on exactly this one fixture, imported on its own so the result cannot come from elsewhere. */
    private static void assertViolates(ArchRule rule, Class<?> fixture) {
        JavaClasses control = new ClassFileImporter().importClasses(fixture);
        assertThat(control.contain(fixture)).isTrue();
        EvaluationResult evaluation = rule.evaluate(control);
        assertThat(evaluation.hasViolation()).as("%s must violate: %s", fixture.getSimpleName(), rule.getDescription())
                .isTrue();
        assertThat(evaluation.getFailureReport().getDetails()).anyMatch(d -> d.contains(fixture.getSimpleName()));
    }

    @Test
    void oauthPackageDoesNotDependOnTheDeliveryPackage() throws URISyntaxException, IOException {
        JavaClasses classes = importMain();
        noClasses().that().resideInAPackage("org.hydrogen.webhooks.oauth..")
                .should().dependOnClassesThat().resideInAPackage("org.hydrogen.webhooks.delivery..")
                .allowEmptyShould(false)
                .check(classes);
    }

    @Test
    void buildFileDeclaresNoMainDependencies() throws IOException {
        Path buildFile = Path.of(System.getProperty("user.dir")).resolve("build.gradle.kts");
        assertThat(buildFile).exists();
        try (Stream<String> lines = Files.lines(buildFile)) {
            assertThat(lines.map(String::strip)
                    .filter(l -> l.startsWith("api(") || l.startsWith("implementation(") || l.startsWith("compileOnly(")
                            || l.startsWith("runtimeOnly(")))
                    .as("main/runtime dependency declarations in build.gradle.kts")
                    .isEmpty();
        }
    }

    /**
     * The main output only (never test or testFixtures classes). With {@code java-test-fixtures} applied, the test
     * classpath carries the main jar rather than the classes directory, so accept either.
     */
    static JavaClasses importMain() throws URISyntaxException, IOException {
        Path main = classesDir(PkceVerifier.class);
        if (Files.isDirectory(main)) {
            return new ClassFileImporter().importPath(main);
        }
        try (JarFile jar = new JarFile(main.toFile())) {
            return new ClassFileImporter().importJar(jar);
        }
    }

    private static int classFileMajorVersion(Class<?> type) throws IOException {
        String resource = type.getSimpleName() + ".class";
        try (InputStream in = type.getResourceAsStream(resource); DataInputStream data = new DataInputStream(in)) {
            assertThat(data.readInt()).as("class file magic").isEqualTo(0xCAFEBABE);
            data.readUnsignedShort(); // minor
            return data.readUnsignedShort();
        }
    }

    private static Path classesDir(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** Lives strictly in test sources as a negative control for ArchUnit rule non-vacuity. */
    static final class JdbcControlFixture {
        java.sql.Connection forbiddenJdbcConnection;
    }

    static final class JavaNetHttpControlFixture {
        java.net.http.HttpClient forbiddenHttpClient;
    }

    static final class ReflectionControlFixture {
        java.lang.reflect.Method forbiddenReflection;
    }

    static final class MethodHandleControlFixture {
        java.lang.invoke.MethodHandle forbiddenInvoke;
    }

    static final class LegacyUrlControlFixture {
        java.net.URL forbiddenUrl;
    }

    static final class HttpUrlConnectionControlFixture {
        java.net.HttpURLConnection forbiddenConn;
    }

    static final class AllowListControlFixture {
        org.assertj.core.api.Assertions outsideTheAllowList;
    }

    static final class ResolvingControlFixture {
        InetAddress resolves(String host) throws java.net.UnknownHostException {
            return InetAddress.getByName(host);
        }
    }
}
