// hydrogen-lms-canvas: separable Canvas LMS LmsGradePassbackProvider SPI module.
// Pure-JVM, Java 25: depends strictly on hydrogen-spi, JDK java.net.http.HttpClient, and Jackson 3.
// Zero Spring, zero JDBC, zero JPA/Hibernate, zero Jackson 2, zero hydrogen-domain/db/core coupling.
dependencies {
    api(project(":hydrogen-spi"))
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
