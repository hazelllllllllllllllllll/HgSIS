import com.github.gradle.node.npm.task.NpmTask
import java.security.MessageDigest

plugins {
    id("gg.jte.gradle") version "3.2.5"
    id("com.github.node-gradle.node") version "7.1.0"
}

node {
    download.set(true)
    version.set("22.14.0")
    nodeProjectDir.set(file("frontend"))
}

repositories {
    mavenCentral()
    // OpenSAML 5 transitive artifacts for spring-security-saml2-service-provider are published by Shibboleth.
    maven {
        url = uri("https://build.shibboleth.net/maven/releases/")
    }
}

dependencies {
    api(project(":hydrogen-core"))
    api(project(":hydrogen-domain"))
    api("org.springframework.boot:spring-boot-starter-webmvc")
    api("gg.jte:jte:3.2.5")
    api("gg.jte:jte-spring-boot-starter-4:3.2.5")
    implementation(project(":hydrogen-db"))
    implementation(project(":hydrogen-spi"))
    implementation(project(":hydrogen-documents"))
    implementation("tools.jackson.core:jackson-databind")
    // Sign-in: Spring Security (form posts, CSRF, headers), per-district OIDC & SAML 2.0 SP login, and HTTP
    // sessions in SQL Server through Spring Session JDBC. Boot's own security and session auto-configuration is
    // replaced by HydrogenSecurityConfig and HydrogenSessionConfig, which tests import explicitly.
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-client")
    implementation("org.springframework.security:spring-security-saml2-service-provider")
    implementation("org.springframework.boot:spring-boot-starter-session-jdbc")
    // Argon2id password hashing for break-glass accounts (Spring Security's Argon2PasswordEncoder).
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")

    testImplementation(testFixtures(project(":hydrogen-db")))
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Build-time TypeScript + Preact Islands build (zero global Node install; zero Node at runtime).
val generatedIslandsDir = layout.buildDirectory.dir("generated-islands")

val npmBuildIslands = tasks.register<NpmTask>("npmBuildIslands") {
    dependsOn("npmInstall")
    npmCommand.set(listOf("run", "build"))
    inputs.files(
        file("frontend/package.json"),
        file("frontend/tsconfig.json"),
        file("frontend/scripts/build-islands.mjs"),
    )
    inputs.dir(file("frontend/src"))
    outputs.dir(generatedIslandsDir)
}

val npmTypecheckFrontend = tasks.register<NpmTask>("npmTypecheckFrontend") {
    dependsOn("npmInstall")
    npmCommand.set(listOf("run", "typecheck"))
    inputs.files(file("frontend/package.json"), file("frontend/tsconfig.json"))
    inputs.dir(file("frontend/src"))
}

val npmTestFrontend = tasks.register<NpmTask>("npmTestFrontend") {
    dependsOn("npmInstall", npmTypecheckFrontend)
    npmCommand.set(listOf("test"))
    inputs.files(
        file("frontend/package.json"),
        file("frontend/tsconfig.json"),
        file("frontend/vitest.config.ts"),
    )
    inputs.dir(file("frontend/src"))
}

// Build-time CSS bundler + SHA-256 content-hash asset manifest (zero Node at runtime).
// Flattens the 15-file @import chain in static/css/b3c.css into static/bundles/css/b3c.css with
// fingerprinted font URLs and safe lossless CSS compression, copies compiled Preact islands into
// static/js/islands/, and writes static/asset-manifest.properties so /assets/<hash>/... URLs are
// served with Cache-Control: public, max-age=31536000, immutable.
val generatedStaticDir = layout.buildDirectory.dir("generated-static")

val bundleFrontendAssets = tasks.register("bundleFrontendAssets") {
    dependsOn(npmBuildIslands)
    val staticSourceDir = layout.projectDirectory.dir("src/main/resources/static")
    inputs.dir(staticSourceDir)
    inputs.dir(generatedIslandsDir)
    outputs.dir(generatedStaticDir)

    doLast {
        val srcRoot = staticSourceDir.asFile
        val islandsStaticRoot = generatedIslandsDir.get().asFile.resolve("static")
        val outStaticRoot = generatedStaticDir.get().asFile.resolve("static")
        if (outStaticRoot.exists()) {
            outStaticRoot.deleteRecursively()
        }
        outStaticRoot.mkdirs()

        fun sha256Short(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.take(6).joinToString("") { "%02x".format(it) }
        }

        // Lossless CSS compressor: strips /* ... */ comments outside quoted strings, trims line edges,
        // collapses redundant horizontal spaces outside strings, and drops blank lines.
        // Preserves all descendant combinators, calc() operators, color-mix(), and quoted content strings.
        fun compressCss(css: String): String {
            val noComments = StringBuilder(css.length)
            var i = 0
            var quote = '\u0000'
            while (i < css.length) {
                val c = css[i]
                if (quote != '\u0000') {
                    noComments.append(c)
                    if (c == '\\' && i + 1 < css.length) {
                        noComments.append(css[i + 1])
                        i += 2
                        continue
                    }
                    if (c == quote) {
                        quote = '\u0000'
                    }
                    i++
                } else {
                    if (c == '"' || c == '\'') {
                        quote = c
                        noComments.append(c)
                        i++
                    } else if (c == '/' && i + 1 < css.length && css[i + 1] == '*') {
                        i += 2
                        while (i + 1 < css.length && !(css[i] == '*' && css[i + 1] == '/')) {
                            i++
                        }
                        i = (i + 2).coerceAtMost(css.length)
                        noComments.append(' ')
                    } else {
                        noComments.append(c)
                        i++
                    }
                }
            }
            val out = StringBuilder(noComments.length)
            for (rawLine in noComments.toString().lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) continue
                var q = '\u0000'
                var prevSpace = false
                var j = 0
                while (j < trimmed.length) {
                    val ch = trimmed[j]
                    if (q != '\u0000') {
                        out.append(ch)
                        if (ch == '\\' && j + 1 < trimmed.length) {
                            out.append(trimmed[j + 1])
                            j += 2
                            continue
                        }
                        if (ch == q) q = '\u0000'
                        prevSpace = false
                        j++
                    } else if (ch == '"' || ch == '\'') {
                        q = ch
                        out.append(ch)
                        prevSpace = false
                        j++
                    } else if (ch == ' ' || ch == '\t') {
                        if (!prevSpace) {
                            out.append(' ')
                            prevSpace = true
                        }
                        j++
                    } else {
                        out.append(ch)
                        prevSpace = false
                        j++
                    }
                }
                out.append('\n')
            }
            return out.toString()
        }

        val manifest = sortedMapOf<String, String>()

        // 1. Fingerprint all static assets first (fonts, images, js, and non-b3c css).
        val allStaticFiles = srcRoot.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.relativeTo(srcRoot).invariantSeparatorsPath }
            .toList()

        for (file in allStaticFiles) {
            val relPath = file.relativeTo(srcRoot).invariantSeparatorsPath
            val logicalPath = "/$relPath"
            if (logicalPath == "/css/b3c.css") {
                continue
            }
            if (relPath.startsWith("css/") && relPath.endsWith(".css")) {
                val compressed = compressCss(file.readText(Charsets.UTF_8))
                val bundleFile = outStaticRoot.resolve("bundles/$relPath")
                bundleFile.parentFile.mkdirs()
                val bytes = compressed.toByteArray(Charsets.UTF_8)
                bundleFile.writeBytes(bytes)
                manifest[logicalPath] = sha256Short(bytes)
            } else {
                manifest[logicalPath] = sha256Short(file.readBytes())
            }
        }

        // 1b. Copy and fingerprint compiled Preact island bundles into static/js/islands/**.
        if (islandsStaticRoot.isDirectory) {
            islandsStaticRoot.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.relativeTo(islandsStaticRoot).invariantSeparatorsPath }
                .forEach { file ->
                    val relPath = file.relativeTo(islandsStaticRoot).invariantSeparatorsPath
                    val target = outStaticRoot.resolve(relPath)
                    target.parentFile.mkdirs()
                    val bytes = file.readBytes()
                    target.writeBytes(bytes)
                    manifest["/$relPath"] = sha256Short(bytes)
                }
        }

        // 2. Flatten b3c.css @import url("ui/...") waterfall into bundles/css/b3c.css with fingerprinted font URLs.
        val b3cFile = srcRoot.resolve("css/b3c.css")
        val importPattern = Regex("""^\s*@import\s+url\("([^"]+)"\);\s*$""")
        val fontUrlPattern = Regex("""url\("\.\./fonts/([^"]+)"\)""")
        val flattened = StringBuilder()

        for (line in b3cFile.readLines(Charsets.UTF_8)) {
            val match = importPattern.matchEntire(line)
            if (match != null) {
                val importRel = match.groupValues[1]
                val importedFile = b3cFile.parentFile.resolve(importRel)
                require(importedFile.isFile) { "Missing CSS @import target: $importRel" }
                var importedCss = importedFile.readText(Charsets.UTF_8)
                importedCss = fontUrlPattern.replace(importedCss) { m ->
                    val fontFileName = m.groupValues[1]
                    val fontLogicalPath = "/css/fonts/$fontFileName"
                    val fontHash = manifest[fontLogicalPath]
                        ?: error("Missing font asset in manifest: $fontLogicalPath")
                    "url(\"/assets/$fontHash$fontLogicalPath\")"
                }
                flattened.append(importedCss).append('\n')
            } else {
                flattened.append(line).append('\n')
            }
        }

        val bundledB3cBytes = compressCss(flattened.toString()).toByteArray(Charsets.UTF_8)
        val b3cBundleFile = outStaticRoot.resolve("bundles/css/b3c.css")
        b3cBundleFile.parentFile.mkdirs()
        b3cBundleFile.writeBytes(bundledB3cBytes)
        manifest["/css/b3c.css"] = sha256Short(bundledB3cBytes)

        // 3. Emit deterministic asset-manifest.properties.
        val manifestFile = outStaticRoot.resolve("asset-manifest.properties")
        val manifestContent = buildString {
            append("# Generated by :hydrogen-web:bundleFrontendAssets\n")
            for ((path, hash) in manifest) {
                append(path).append('=').append(hash).append('\n')
            }
        }
        manifestFile.writeText(manifestContent, Charsets.UTF_8)
    }
}

sourceSets.named("main") {
    resources.srcDir(generatedStaticDir)
}

tasks.named("processResources") {
    dependsOn(bundleFrontendAssets)
}

tasks.named("check") {
    dependsOn(npmTestFrontend)
}

// Templates are compiled to Java at build time, so a template error fails the build and the
// result runs on the module's own javac settings (release 25).
jte {
    generate()
    sourceDirectory.set(file("src/main/jte").toPath())
    contentType.set(gg.jte.ContentType.Html)
}
