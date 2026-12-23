plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation(project(":hydrogen-core"))
    implementation(project(":hydrogen-db"))
    implementation(project(":hydrogen-domain"))
    implementation(project(":hydrogen-worker"))
    implementation(project(":hydrogen-web"))
    implementation(project(":hydrogen-voice-twilio"))
    implementation(project(":hydrogen-payments-stripe"))

    testImplementation(testFixtures(project(":hydrogen-db")))
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
