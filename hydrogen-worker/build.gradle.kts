dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-db"))
    api(project(":hydrogen-domain"))

    // Persistent job scheduler. Task data is stored as UTF-8 JSON through a Jackson 3 serializer, never
    // as Java-serialized bytes.
    api("com.github.kagkarlsson:db-scheduler:17.3.0")
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mssqlserver")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
