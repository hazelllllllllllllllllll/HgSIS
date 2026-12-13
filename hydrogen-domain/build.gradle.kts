dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-db"))

    // The enrollment services read and write the JSON columns (state_fields_json) and the Edlink roster file.
    implementation("tools.jackson.core:jackson-databind")

    testImplementation(testFixtures(project(":hydrogen-db")))
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The language-agnostic golden vectors live outside this module; RolePermissionGoldenVectorTest reads them.
// Declared as an input so a change to a vector re-runs the test instead of reporting UP-TO-DATE.
tasks.test {
    val conformanceVectors = rootProject.layout.projectDirectory.dir("conformance/vectors")
    inputs.dir(conformanceVectors).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("hydrogen.conformance.vectors.dir", conformanceVectors.asFile.absolutePath)
}
