// hydrogen-state-oh: Ohio state compliance packs (ORC 3313.603 graduation credit audit, HB 410 hour thresholds,
// SSID/IRN validation; the EMIS ADM/FTE audit is not implemented and fails closed).
// Main code depends ONLY on hydrogen-spi, so it can ship as a signed drop-in plugin JAR.
dependencies {
    api(project(":hydrogen-spi"))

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

// ---- Coexistence with Michigan ---------------------------------------------------------------------------------
// A separate suite, so the main `test` suite keeps proving Ohio works with :hydrogen-state-mi ABSENT, while this one
// puts both packs on one classpath (and loads both as signed plugin JARs) and proves all four keys resolve.
val coexistence: SourceSet = sourceSets.create("coexistenceTest") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations[coexistence.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[coexistence.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())

// Just the Michigan module JAR (no transitive SPI), for signing and loading through SignedPluginLoader.
val michiganPluginJar: Configuration = configurations.create("michiganPluginJar") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    coexistence.implementationConfigurationName(project(":hydrogen-state-mi"))
    michiganPluginJar(project(":hydrogen-state-mi"))
}

val coexistenceTest = tasks.register<Test>("coexistenceTest") {
    description = "Runs the Michigan + Ohio coexistence tests."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = coexistence.output.classesDirs
    classpath = coexistence.runtimeClasspath
    dependsOn(tasks.jar)
    val miJar = michiganPluginJar
    val ohJar = tasks.jar.flatMap { it.archiveFile }
    inputs.files(miJar)
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "-Dhydrogen.michigan.jar=${miJar.singleFile.absolutePath}",
            "-Dhydrogen.ohio.jar=${ohJar.get().asFile.absolutePath}",
        )
    })
    shouldRunAfter(tasks.test)
}

tasks.check {
    dependsOn(coexistenceTest)
}
