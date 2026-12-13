dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-db"))

    // The enrollment services read and write the JSON columns (state_fields_json) and the Edlink roster file.
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.springframework.boot:spring-boot-starter-jdbc-test")
    // The enrollment tests run against a real SQL Server 2022, as the hydrogen-db and hydrogen-web tests do.
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mssqlserver")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
