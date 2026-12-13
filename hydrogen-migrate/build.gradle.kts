// hydrogen-migrate: disposable cutover ETL. Reads OneRoster CSV directories and legacy-SIS CSV exports,
// runs fail-closed preflight checks and produces a deterministic reconciliation report.
// Pure JVM: depends only on hydrogen-spi (zero Spring, JDBC, JPA or Jackson). MigrateBoundaryArchitectureTest
// enforces this.
dependencies {
    api(project(":hydrogen-spi"))

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// A fixed test heap, so the memory-bound tests (findings caps, size caps) model a 1 GB service heap on every
// machine instead of Gradle's 512 MB default.
tasks.test {
    maxHeapSize = "1g"
}
