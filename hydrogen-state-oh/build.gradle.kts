// hydrogen-state-oh: Ohio state compliance packs (EMIS ADM/FTE & HB 410 attendance, ORC 3313.603 graduation, SSID/IRN validation).
// Main code depends ONLY on hydrogen-spi, so it can ship as a signed drop-in plugin JAR.
dependencies {
    implementation(project(":hydrogen-spi"))

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("tools.jackson.core:jackson-databind")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Identity of the drop-in plugin JAR (read by ComponentManifestInspector); no Class-Path, which the loader forbids.
tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to "hydrogen-state-oh",
            "Implementation-Version" to project.version.toString(),
        )
    }
}

// The language-agnostic golden vectors live outside this module; the runners execute them.
// Also build the real module JAR so OhioSwappabilityTest can sign and load it via SignedPluginLoader.
tasks.test {
    dependsOn(tasks.jar)
    val vectors = rootProject.layout.projectDirectory.dir("conformance/vectors")
    inputs.dir(vectors).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("hydrogen.vectors.dir", vectors.asFile.absolutePath)
    systemProperty("hydrogen.ohio.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
}
