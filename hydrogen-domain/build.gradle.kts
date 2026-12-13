dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-db"))

    testImplementation("org.springframework.boot:spring-boot-starter-jdbc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
