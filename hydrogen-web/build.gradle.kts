plugins {
    id("gg.jte.gradle") version "3.2.5"
}

repositories {
    mavenCentral()
    // OpenSAML 5 transitive artifacts for spring-security-saml2-service-provider are published by Shibboleth.
    maven {
        url = uri("https://build.shibboleth.net/maven/releases/")
    }
}

dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-domain"))
    api("org.springframework.boot:spring-boot-starter-webmvc")
    api("gg.jte:jte:3.2.5")
    api("gg.jte:jte-spring-boot-starter-4:3.2.5")
    implementation(project(":hydrogen-db"))
    implementation(project(":hydrogen-spi"))
    implementation(project(":hydrogen-documents"))
    implementation("tools.jackson.core:jackson-databind")
    // Sign-in: Spring Security (form posts, CSRF, headers), per-district OIDC & SAML 2.0 SP login, and HTTP
    // sessions in SQL Server through Spring Session JDBC. Boot's own security and session auto-configuration is
    // replaced by HydrogenSecurityConfig and HydrogenSessionConfig, which tests import explicitly.
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-client")
    implementation("org.springframework.security:spring-security-saml2-service-provider")
    implementation("org.springframework.boot:spring-boot-starter-session-jdbc")
    // Argon2id password hashing for break-glass accounts (Spring Security's Argon2PasswordEncoder).
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")

    testImplementation(testFixtures(project(":hydrogen-db")))
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Templates are compiled to Java at build time, so a template error fails the build and the
// result runs on the module's own javac settings (release 25).
jte {
    generate()
    sourceDirectory.set(file("src/main/jte").toPath())
    contentType.set(gg.jte.ContentType.Html)
}
