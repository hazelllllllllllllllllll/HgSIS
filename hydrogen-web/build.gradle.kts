dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-domain"))
    api("org.springframework.boot:spring-boot-starter-webmvc")

    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
