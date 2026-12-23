plugins {
    id("org.springframework.boot")
    id("gg.jte.gradle") version "3.2.5"
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    enabled = true
    mainClass.set("org.hydrogen.hub.CountyHubApplication")
}

tasks.named<Jar>("jar") {
    enabled = true
    archiveClassifier.set("plain")
}

dependencies {
    api(project(":hydrogen-core"))
    api("org.springframework.boot:spring-boot-starter-webmvc")
    api("org.springframework.boot:spring-boot-starter-jdbc")
    api("org.springframework.boot:spring-boot-starter-flyway")
    api("gg.jte:jte:3.2.5")
    api("gg.jte:jte-spring-boot-starter-4:3.2.5")

    implementation("tools.jackson.core:jackson-databind")
    implementation("org.flywaydb:flyway-sqlserver")
    runtimeOnly("com.microsoft.sqlserver:mssql-jdbc")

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

// Expose the resolved runtimeClasspath and compiled bytecode directories to HubPiiFirewallTest so
// the PII firewall can assert both compile-time bytecode and packaging-time classpath boundaries.
tasks.test {
    val runtimeClasspathFiles = configurations.runtimeClasspath
    val mainClassesDir = sourceSets.main.get().output.classesDirs
    doFirst {
        systemProperty(
            "hydrogen.hub.runtimeClasspath",
            runtimeClasspathFiles.get().files.joinToString(File.pathSeparator) { it.absolutePath },
        )
        systemProperty(
            "hydrogen.hub.mainClassesDirs",
            mainClassesDir.files.joinToString(File.pathSeparator) { it.absolutePath },
        )
    }
}
