// hydrogen-spi: the tiny, ultra-stable public Service Provider Interface JAR.
// It has ZERO main dependencies by design (no Spring, no JDBC, no hydrogen-db); every built-in and
// external plugin JAR compiles strictly against it. SpiBoundaryArchitectureTest enforces this.
dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
