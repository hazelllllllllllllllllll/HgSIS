// hydrogen-payments-stripe: separable PCI-free Stripe Checkout PaymentGatewayProvider SPI adapter.
// Depends strictly on hydrogen-spi and Jackson 3 (tools.jackson.*).
// Zero Stripe fat SDK, zero Spring, zero JDBC, zero JPA/Hibernate, zero Jackson 2,
// zero hydrogen-domain/hydrogen-db/hydrogen-core coupling.
dependencies {
    api(project(":hydrogen-spi"))
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
