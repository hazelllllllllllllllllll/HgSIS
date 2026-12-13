// hydrogen-cepi-mi: pure-JVM Michigan CEPI XML Pack (MSDS, TSDL, REP, EEM),
// structural/business-rule validator, and FeedExportProvider SPI ("mi-cepi-xml").
// Zero Spring, zero JDBC, zero JPA/Hibernate, zero Jackson 2.
dependencies {
    api(project(":hydrogen-spi"))
    api(project(":hydrogen-state-mi"))
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
