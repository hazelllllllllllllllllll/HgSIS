// hydrogen-webhooks: pure-JVM OAuth 2.0 Authorization Code + PKCE (S256) engine and SSRF-hardened,
// HMAC-SHA256-signed outbound webhook dispatcher. ZERO Spring, ZERO JDBC/JPA, ZERO Jackson, ZERO sibling
// host-module coupling: the host (hydrogen-domain / hydrogen-web / hydrogen-worker) owns persistence and
// scheduling and calls these pure engines. WebhooksBoundaryArchitectureTest enforces this.
// testFixtures holds the test-only loopback egress policy, so it never ships in the main jar.
plugins {
    `java-test-fixtures`
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add("-Xlint:all")
}

// DnsPinningTest counts JVM-level lookups through a test InetAddressResolverProvider. With caching off, as an
// attacker-friendly deployment might run, a second resolution by the HTTP client would show up as a second lookup.
tasks.test {
    systemProperty("sun.net.inetaddr.ttl", "0")
    systemProperty("sun.net.inetaddr.negative.ttl", "0")
}
