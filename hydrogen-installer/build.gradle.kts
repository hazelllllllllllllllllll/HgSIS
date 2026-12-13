import java.net.URI
import java.security.MessageDigest

// Builds the Windows installer: a jlink runtime, the WinSW service wrapper, the mssql-jdbc_auth DLL and
// hydrogen-app.jar, staged under build/installer/payload and compiled into
// build/installer/HydrogenSIS-<version>-x64.msi by the WiX Toolset v4 CLI.
//
//   ./gradlew :hydrogen-installer:test                    checks every installer file (any OS)
//   ./gradlew :hydrogen-installer:stageInstallerPayload   stages the payload (any OS; the runtime matches the host)
//   gradlew.bat :hydrogen-installer:buildMsi              the .msi (Windows, JDK 25, `wix` on PATH)

val appJar = project(":hydrogen-app").tasks.named<Jar>("bootJar")

// The product version Windows Installer sees must be numeric (major.minor.build).
val msiVersion: String = project.version.toString().substringBefore('-')

// WinSW is pinned and checked, so a changed upstream binary fails the build instead of shipping.
val winswVersion = "2.12.0"
val winswAsset = "WinSW.NET461.exe" // .NET Framework 4.6.1+, present on every supported Windows Server
val winswSha256 = "b5066b7bbdfba1293e5d15cda3caaea88fbeab35bd5b38c41c913d492aadfc4f"

val buildJavaHome = File(System.getProperty("java.home"))
val hostIsWindows = System.getProperty("os.name").lowercase().startsWith("windows")
fun exe(name: String) = if (hostIsWindows) "$name.exe" else name

val installerDir = layout.buildDirectory.dir("installer")
val payloadDir = layout.buildDirectory.dir("installer/payload")
val runtimeDir = layout.buildDirectory.dir("installer/payload/runtime")
val modulesFile = layout.projectDirectory.file("src/main/resources/jlink-modules.txt")
val resourcesDir = layout.projectDirectory.dir("src/main/resources")

/** jlink-modules.txt: one module per line, '#' comments, 'windows:' for Windows-only modules. */
fun jlinkModules(windows: Boolean): List<String> =
    modulesFile.asFile.readLines()
        .map { it.substringBefore('#').trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { line ->
            when {
                line.startsWith("windows:") -> if (windows) line.removePrefix("windows:").trim() else null
                else -> line
            }
        }

// The Windows Integrated Auth DLL must be the build of the same mssql-jdbc version the app ships.
val authDll: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

// hydrogen-app's runtime classpath, read only to learn which mssql-jdbc version it ships.
val appRuntime: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
    }
}

fun mssqlJdbcVersion(): String {
    val driver = appRuntime.incoming.resolutionResult.allComponents
        .mapNotNull { it.moduleVersion }
        .firstOrNull { it.group == "com.microsoft.sqlserver" && it.name == "mssql-jdbc" }
        ?: throw GradleException("hydrogen-app does not ship com.microsoft.sqlserver:mssql-jdbc")
    // 13.2.1.jre11 -> 13.2.1; the DLL is published as mssql-jdbc_auth:13.2.1.x64@dll.
    return driver.version.substringBefore(".jre")
}

dependencies {
    appRuntime(project(":hydrogen-app"))
    // Resolved only when the payload is staged, from the driver version hydrogen-app really ships.
    addProvider(authDll.name, provider { "com.microsoft.sqlserver:mssql-jdbc_auth:${mssqlJdbcVersion()}.x64@dll" })

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    // The boot test runs the real jar on a jlinked runtime with the shipped bootstrap configuration.
    dependsOn(appJar)
    inputs.file(appJar.flatMap { it.archiveFile }).withPropertyName("appJar")
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dhydrogen.app.jar=${appJar.get().archiveFile.get().asFile.absolutePath}")
    })
}

val assembleJlinkRuntime by tasks.registering(Exec::class) {
    group = "installer"
    description = "Links the curated Java runtime from jlink-modules.txt with the build JDK's jlink."
    inputs.file(modulesFile)
    inputs.property("javaHome", buildJavaHome.absolutePath)
    outputs.dir(runtimeDir)
    doFirst {
        // jlink refuses to write into a folder that already exists.
        delete(runtimeDir)
    }
    executable = buildJavaHome.resolve("bin").resolve(exe("jlink")).absolutePath
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(
            "--add-modules", jlinkModules(hostIsWindows).joinToString(","),
            "--strip-debug", "--no-header-files", "--no-man-pages",
            "--output", runtimeDir.get().asFile.absolutePath,
        )
    })
}

val downloadWinsw by tasks.registering {
    group = "installer"
    description = "Downloads WinSW v$winswVersion and checks its SHA-256."
    val target = layout.buildDirectory.file("installer/downloads/$winswAsset")
    inputs.property("sha256", winswSha256)
    outputs.file(target)
    doLast {
        val file = target.get().asFile
        file.parentFile.mkdirs()
        val url = URI("https://github.com/winsw/winsw/releases/download/v$winswVersion/$winswAsset").toURL()
        url.openStream().use { input -> file.outputStream().use { input.copyTo(it) } }
        val actual = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        if (actual != winswSha256) {
            file.delete()
            throw GradleException("$winswAsset has SHA-256 $actual, expected $winswSha256")
        }
    }
}

val stageInstallerPayload by tasks.registering(Sync::class) {
    group = "installer"
    description = "Stages runtime\\, app\\hydrogen-app.jar, bin\\mssql-jdbc_auth DLL and the WinSW wrapper."
    dependsOn(assembleJlinkRuntime)
    into(payloadDir)
    preserve { include("runtime/**") }
    from(appJar) {
        into("app")
        rename { "hydrogen-app.jar" }
    }
    from(downloadWinsw) {
        rename { "HydrogenSisService.exe" }
    }
    from(authDll) {
        into("bin")
    }
}

/**
 * runtime\ holds a few hundred files, and WiX v4 has no wildcard harvesting, so this writes the fragment
 * listing them: one Component per file, under ComponentGroup RuntimeComponents.
 */
val generateRuntimeFragment by tasks.registering {
    group = "installer"
    description = "Writes build/installer/Runtime.wxs listing every file in the staged runtime."
    dependsOn(stageInstallerPayload)
    val out = layout.buildDirectory.file("installer/Runtime.wxs")
    inputs.dir(runtimeDir)
    outputs.file(out)
    doLast {
        val root = runtimeDir.get().asFile
        fun id(prefix: String, rel: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(rel.toByteArray())
            return prefix + digest.take(12).joinToString("") { "%02x".format(it) }
        }
        fun esc(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
        val components = StringBuilder()
        val dirs = StringBuilder()
        fun walk(dir: File, dirId: String, indent: String) {
            dir.listFiles()!!.sortedBy { it.name }.forEach { f ->
                val rel = f.relativeTo(root).invariantSeparatorsPath
                if (f.isDirectory) {
                    val childId = id("rd_", rel)
                    dirs.append("$indent<Directory Id=\"$childId\" Name=\"${esc(f.name)}\">\n")
                    walk(f, childId, "$indent  ")
                    dirs.append("$indent</Directory>\n")
                } else {
                    val source = "\$(var.PayloadDir)\\runtime\\" + rel.replace('/', '\\')
                    components.append("      <Component Id=\"${id("rc_", rel)}\" Directory=\"$dirId\" Bitness=\"always64\">\n")
                    components.append("        <File Id=\"${id("rf_", rel)}\" Source=\"${esc(source)}\" KeyPath=\"yes\" />\n")
                    components.append("      </Component>\n")
                }
            }
        }
        walk(root, "RUNTIMEDIR", "      ")
        out.get().asFile.writeText(
            """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<!-- Generated by :hydrogen-installer:generateRuntimeFragment. Do not edit. -->
            |<Wix xmlns="http://wixtoolset.org/schemas/v4/wxs">
            |  <Fragment>
            |    <DirectoryRef Id="RUNTIMEDIR">
            |$dirs    </DirectoryRef>
            |  </Fragment>
            |  <Fragment>
            |    <ComponentGroup Id="RuntimeComponents">
            |$components    </ComponentGroup>
            |  </Fragment>
            |</Wix>
            |""".trimMargin()
        )
    }
}

val buildMsi by tasks.registering(Exec::class) {
    group = "installer"
    description = "Builds build/installer/HydrogenSIS-<version>-x64.msi with WiX v4 (Windows only)."
    dependsOn(generateRuntimeFragment)
    val msi = installerDir.map { it.file("HydrogenSIS-$msiVersion-x64.msi") }
    inputs.property("msiVersion", msiVersion)
    inputs.dir(payloadDir)
    inputs.dir(resourcesDir)
    inputs.file(layout.buildDirectory.file("installer/Runtime.wxs"))
    outputs.file(msi)
    doFirst {
        if (!hostIsWindows) {
            throw GradleException("buildMsi needs Windows: the runtime it bundles is linked for the host OS, and " +
                "WiX runs only on Windows. Run it on a Windows build agent.")
        }
        val major = Runtime.version().feature()
        if (major != 25) {
            throw GradleException("buildMsi bundles the build JDK's own runtime, which must be Java 25 LTS; " +
                "this build runs on Java $major. Set JAVA_HOME to a JDK 25.")
        }
    }
    executable = "wix"
    argumentProviders.add(CommandLineArgumentProvider {
        val authDllName = "mssql-jdbc_auth-${mssqlJdbcVersion()}.x64.dll"
        listOf(
            "build",
            "-arch", "x64",
            "-ext", "WixToolset.Util.wixext",
            "-d", "ProductVersion=$msiVersion",
            "-d", "PayloadDir=${payloadDir.get().asFile.absolutePath}",
            "-d", "ResourcesDir=${resourcesDir.asFile.absolutePath}",
            "-d", "AuthDllName=$authDllName",
            "-o", msi.get().asFile.absolutePath,
            resourcesDir.file("wix/HydrogenSIS.wxs").asFile.absolutePath,
            layout.buildDirectory.file("installer/Runtime.wxs").get().asFile.absolutePath,
        )
    })
}
