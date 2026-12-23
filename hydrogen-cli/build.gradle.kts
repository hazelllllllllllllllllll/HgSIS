import java.util.jar.JarFile

plugins {
    application
}

application {
    mainClass.set("org.hydrogen.cli.HydrogenOfflineCli")
}

// hydrogen-cli: lightweight standalone offline utility JAR (zero Spring, zero JDBC, zero database).
dependencies {
    implementation(project(":hydrogen-spi"))
    implementation(project(":hydrogen-state-mi"))
    implementation(project(":hydrogen-migrate"))
    implementation(project(":hydrogen-reporting")) {
        // hydrogen-reporting uses zero classes from hydrogen-core; excluding it keeps
        // org.springframework.* completely off hydrogen-cli's compile & runtime classpaths.
        exclude(group = "org.hydrogen", module = "hydrogen-core")
    }
    implementation("tools.jackson.core:jackson-databind")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to "hydrogen-cli",
            "Implementation-Version" to project.version.toString(),
            "Main-Class" to "org.hydrogen.cli.HydrogenOfflineCli",
        )
    }
}

val standaloneJar = tasks.register<Jar>("standaloneJar") {
    group = "build"
    description = "Assembles a self-contained offline executable JAR for hydrogen-cli."
    archiveClassifier.set("standalone")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE

    manifest {
        attributes(
            "Implementation-Title" to "hydrogen-cli",
            "Implementation-Version" to project.version.toString(),
            "Main-Class" to "org.hydrogen.cli.HydrogenOfflineCli",
        )
    }

    from(sourceSets.main.map { it.output })
    dependsOn(configurations.runtimeClasspath)

    // Merge META-INF/services/* across module JARs so ServiceLoader finds every StateCompliancePack.
    val mergedServicesDir = layout.buildDirectory.dir("tmp/standaloneJar/services")
    doFirst {
        val outRoot = mergedServicesDir.get().asFile
        delete(outRoot)
        val servicesByName = linkedMapOf<String, MutableSet<String>>()
        configurations.runtimeClasspath.get().files.filter { it.name.endsWith(".jar") }.forEach { jarFile ->
            JarFile(jarFile).use { jf ->
                val entries = jf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.startsWith("META-INF/services/")) {
                        val lines = jf.getInputStream(entry).bufferedReader(Charsets.UTF_8).readLines()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() && !it.startsWith("#") }
                        servicesByName.getOrPut(entry.name) { linkedSetOf() }.addAll(lines)
                    }
                }
            }
        }
        servicesByName.forEach { (entryName, providers) ->
            val target = outRoot.resolve(entryName)
            target.parentFile.mkdirs()
            target.writeText(providers.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        }
    }

    from(mergedServicesDir)
    from({
        configurations.runtimeClasspath.get().files
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    }) {
        exclude(
            "META-INF/MANIFEST.MF",
            "META-INF/*.SF",
            "META-INF/*.DSA",
            "META-INF/*.RSA",
            "META-INF/services/**",
            "module-info.class",
            "META-INF/versions/*/module-info.class",
        )
    }
}

tasks.assemble {
    dependsOn(standaloneJar)
}

tasks.test {
    val vectors = rootProject.layout.projectDirectory.dir("conformance/vectors")
    inputs.dir(vectors).withPathSensitivity(PathSensitivity.RELATIVE)
    dependsOn(standaloneJar)
    inputs.file(standaloneJar.flatMap { it.archiveFile }).withPropertyName("standaloneJar")
    systemProperty("hydrogen.vectors.dir", vectors.asFile.absolutePath)
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "-Dhydrogen.cli.standalone.jar=${standaloneJar.get().archiveFile.get().asFile.absolutePath}",
            "-Dhydrogen.cli.runtime.classpath=${configurations.runtimeClasspath.get().files.joinToString(File.pathSeparator) { it.absolutePath }}",
        )
    })
}
