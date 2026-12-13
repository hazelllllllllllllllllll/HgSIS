// Disaster recovery: key-escrow envelope encryption, zero-downtime KEK rotation, and the automated
// single-district SQL Server .bak backup + isolated restore rehearsal.
//
// Deliberately tiny and standalone: JDK crypto + plain JDBC + Jackson 3 for the report. No JPA/Hibernate,
// no Jackson 2, no dependency on any other Hydrogen module from main code (hydrogen-db is test-only,
// to migrate a real district database for the live rehearsal test).
dependencies {
    implementation("tools.jackson.core:jackson-databind") // internal to DrRehearsalReport.toJson(); not in the public API
    runtimeOnly("com.microsoft.sqlserver:mssql-jdbc")

    testImplementation(project(":hydrogen-db"))
    testImplementation(project(":hydrogen-core"))
    testImplementation(testFixtures(project(":hydrogen-db")))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    testRuntimeOnly("com.microsoft.sqlserver:mssql-jdbc")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// DrBoundaryArchitectureTest scans the compiled main classes and main's resolved runtime classpath.
tasks.test {
    val runtimeClasspathFiles = configurations.runtimeClasspath
    val mainClassesDir = sourceSets.main.get().output.classesDirs
    doFirst {
        systemProperty(
            "hydrogen.dr.runtimeClasspath",
            runtimeClasspathFiles.get().files.joinToString(File.pathSeparator) { it.absolutePath },
        )
        systemProperty(
            "hydrogen.dr.mainClassesDirs",
            mainClassesDir.files.joinToString(File.pathSeparator) { it.absolutePath },
        )
    }
}
