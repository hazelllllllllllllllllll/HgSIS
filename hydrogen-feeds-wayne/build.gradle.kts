// hydrogen-feeds-wayne: separable K-12 vendor feed export connectors (cafeteria/nutrition, library, visitor
// management) registered as FeedExportProvider SPI plugins. Depends strictly on hydrogen-spi and Jackson 3.
// Zero Spring, zero JDBC, zero JPA, zero Jackson 2, zero hydrogen-domain/hydrogen-db/hydrogen-core coupling.
dependencies {
    api(project(":hydrogen-spi"))
    implementation("tools.jackson.core:jackson-databind")
    implementation("org.apache.sshd:sshd-sftp:2.14.0")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
