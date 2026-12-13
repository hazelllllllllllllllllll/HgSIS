plugins {
    application
}

application {
    mainClass.set("org.hydrogen.loadtest.LoadTestCli")
    applicationDefaultJvmArgs = listOf("-Djdk.httpclient.allowRestrictedHeaders=host")
}

// hydrogen-loadtest: pure-JVM virtual-thread HTTP load & latency benchmark harness
// (zero Spring, zero JPA/Hibernate, zero JDBC, Jackson 3 only).
dependencies {
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to "hydrogen-loadtest",
            "Implementation-Version" to project.version.toString(),
            "Main-Class" to "org.hydrogen.loadtest.LoadTestCli",
        )
    }
}

tasks.test {
    // Lets the JDK HTTP client send the Host header that routes each request to its district.
    systemProperty("jdk.httpclient.allowRestrictedHeaders", "host")
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "-Dhydrogen.loadtest.runtime.classpath=${configurations.runtimeClasspath.get().files.joinToString(File.pathSeparator) { it.absolutePath }}",
        )
    })
}
