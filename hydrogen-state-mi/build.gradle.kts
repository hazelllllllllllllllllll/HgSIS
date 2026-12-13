// hydrogen-state-mi: Michigan state compliance packs (PAM §1-5 Count Day, GPA, 8-area MMC).
// Main code depends ONLY on hydrogen-spi, so it can ship as a signed drop-in plugin JAR.
dependencies {
    api(project(":hydrogen-spi"))

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("tools.jackson.core:jackson-databind")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The language-agnostic golden vectors live outside this module; the runners execute them.
tasks.test {
    val vectors = rootProject.layout.projectDirectory.dir("conformance/vectors")
    inputs.dir(vectors).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("hydrogen.vectors.dir", vectors.asFile.absolutePath)
}
