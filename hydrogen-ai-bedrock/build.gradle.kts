// hydrogen-ai-bedrock: separable AWS Bedrock AI provider JAR.
// Depends strictly on hydrogen-spi, hydrogen-reporting (T-SQL allowlist validator), and Jackson 3.
// Zero AWS SDK fat jars, zero JDBC, zero JPA, zero hydrogen-domain/hydrogen-db coupling.
dependencies {
    api(project(":hydrogen-spi"))
    api(project(":hydrogen-reporting"))
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
