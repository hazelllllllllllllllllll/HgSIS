plugins {
    java
    id("org.springframework.boot") version "4.0.10" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
}

allprojects {
    group = "org.hydrogen"
    // -PhydrogenVersion=0.1.1 builds a bumped version (the .msi upgrade smoke test needs one); a plain
    // -Pversion would be overwritten by this assignment.
    version = providers.gradleProperty("hydrogenVersion").getOrElse("0.1.0-SNAPSHOT")

    repositories {
        mavenCentral()
        maven {
            url = uri("https://build.shibboleth.net/maven/releases/")
        }
    }
}

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "io.spring.dependency-management")

    // Spring Boot 4 BOM for every module; the boot plugin itself is applied only to hydrogen-app.
    the<io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension>().apply {
        imports {
            mavenBom(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES)
        }
    }

    // Java 25 LTS bytecode, even when the build JDK is newer.
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(25)
        options.encoding = "UTF-8"
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        val colimaSocket = File(System.getProperty("user.home"), ".colima/default/docker.sock")
        if (System.getenv("DOCKER_HOST") == null && colimaSocket.exists()) {
            environment("DOCKER_HOST", "unix://${colimaSocket.absolutePath}")
            environment("TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE", "/var/run/docker.sock")
        }
        // A different external test server (docs/testing-on-windows.md) means different results.
        inputs.property("hydrogenTestSqlServerUrl", providers.environmentVariable("HYDROGEN_TEST_SQLSERVER_URL").orElse(""))
    }

    // Windows integrated auth (integratedSecurity=true) needs mssql-jdbc_auth-<ver>.x64.dll on
    // java.library.path, at the same version as the driver on the test classpath, as the installer ships it.
    if (System.getProperty("os.name").startsWith("Windows")) {
        val driverVersion = provider {
            configurations.findByName("testRuntimeClasspath")?.incoming?.resolutionResult?.allComponents
                ?.mapNotNull { it.moduleVersion }
                ?.firstOrNull { it.group == "com.microsoft.sqlserver" && it.name == "mssql-jdbc" }
                ?.version?.substringBefore(".jre")
        }
        val mssqlJdbcAuthDll = configurations.create("mssqlJdbcAuthDll") {
            isCanBeConsumed = false
            isTransitive = false
            withDependencies {
                driverVersion.orNull?.let { add(project.dependencies.create("com.microsoft.sqlserver:mssql-jdbc_auth:$it.x64@dll")) }
            }
        }
        val authDllDir = layout.buildDirectory.dir("mssql-jdbc-auth")
        val stageAuthDll = tasks.register<Sync>("stageMssqlJdbcAuthDll") {
            from(mssqlJdbcAuthDll)
            into(authDllDir)
        }
        tasks.withType<Test>().configureEach {
            if (driverVersion.isPresent) {
                dependsOn(stageAuthDll)
                jvmArgumentProviders.add(CommandLineArgumentProvider {
                    listOf("-Djava.library.path=${authDllDir.get().asFile.absolutePath}", "--enable-native-access=ALL-UNNAMED")
                })
            }
        }
    }
}
