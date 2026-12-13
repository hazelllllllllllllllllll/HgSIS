dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-db"))
    api(project(":hydrogen-domain"))
    implementation(project(":hydrogen-spi"))
    implementation(project(":hydrogen-webhooks"))

    // Persistent job scheduler. Task data is stored as UTF-8 JSON through a Jackson 3 serializer, never
    // as Java-serialized bytes.
    api("com.github.kagkarlsson:db-scheduler:17.3.0")
    implementation("tools.jackson.core:jackson-databind")

    testImplementation(testFixtures(project(":hydrogen-db")))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
