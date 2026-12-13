dependencies {
    api(project(":hydrogen-core"))
    api("org.springframework.boot:spring-boot-starter-jdbc")
    api("org.springframework.boot:spring-boot-starter-flyway")

    implementation("com.github.ben-manes.caffeine:caffeine")
    implementation("org.flywaydb:flyway-sqlserver")
    runtimeOnly("com.microsoft.sqlserver:mssql-jdbc")

    testImplementation("org.springframework.boot:spring-boot-starter-jdbc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mssqlserver")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The language-agnostic SQL conformance scripts live outside this module; SisQueryIsolationTest runs them.
tasks.test {
    val conformanceSql = rootProject.layout.projectDirectory.dir("conformance/sql")
    inputs.dir(conformanceSql).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("hydrogen.conformance.sql.dir", conformanceSql.asFile.absolutePath)
}
