dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-db"))
    api(project(":hydrogen-domain"))

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
