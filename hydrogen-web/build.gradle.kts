plugins {
    id("gg.jte.gradle") version "3.2.5"
}

dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-domain"))
    api("org.springframework.boot:spring-boot-starter-webmvc")
    api("gg.jte:jte:3.2.5")
    api("gg.jte:jte-spring-boot-starter-4:3.2.5")
    implementation(project(":hydrogen-db"))
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mssqlserver")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Templates are compiled to Java at build time, so a template error fails the build and the
// result runs on the module's own javac settings (release 25).
jte {
    generate()
    sourceDirectory.set(file("src/main/jte").toPath())
    contentType.set(gg.jte.ContentType.Html)
}
