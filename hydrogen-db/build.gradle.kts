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

// Testcontainers does not read the Docker CLI context. On a machine whose Docker is Colima and which
// has not set DOCKER_HOST, point the tests at Colima's socket; elsewhere (CI, Docker Desktop) this does nothing.
tasks.withType<Test>().configureEach {
    val colimaSocket = File(System.getProperty("user.home"), ".colima/default/docker.sock")
    if (System.getenv("DOCKER_HOST") == null && colimaSocket.exists()) {
        environment("DOCKER_HOST", "unix://${colimaSocket.absolutePath}")
        environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/var/run/docker.sock")
    }
}
