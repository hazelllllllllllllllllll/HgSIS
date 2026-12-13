dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-domain"))
    api("org.springframework.boot:spring-boot-starter-webmvc")
    implementation(project(":hydrogen-db"))
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-mssqlserver")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
