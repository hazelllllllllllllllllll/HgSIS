dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-db"))

    // Smart Home To-Dos: external rules come in through the SPI, the Count Day audit runs from the state pack,
    // and a rule's SQL passes the T-SQL allowlist validator before it runs as sis_query. None of these types
    // appear in this module's public signatures, so hydrogen-web needs no new dependency.
    implementation(project(":hydrogen-spi"))
    implementation(project(":hydrogen-state-mi"))
    implementation(project(":hydrogen-reporting"))
    implementation("org.antlr:antlr4-runtime:4.13.2")

    // The enrollment services read and write the JSON columns (state_fields_json) and the Edlink roster file.
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.springframework.boot:spring-boot-starter-jdbc-test")
    // The domain tests run against a real SQL Server 2022, as the hydrogen-db and hydrogen-web tests do.
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mssqlserver")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The language-agnostic golden vectors live outside this module; RolePermissionGoldenVectorTest reads them.
// Declared as an input so a change to a vector re-runs the test instead of reporting UP-TO-DATE.
tasks.test {
    val conformanceVectors = rootProject.layout.projectDirectory.dir("conformance/vectors")
    inputs.dir(conformanceVectors).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("hydrogen.conformance.vectors.dir", conformanceVectors.asFile.absolutePath)
}
