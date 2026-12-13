plugins {
    antlr
}

val antlrVersion = "4.13.2"

dependencies {
    // Pure reporting boundary: no dependency on hydrogen-db (HikariCP, TenantPoolManager, mssql-jdbc)
    // or hydrogen-domain. Execution is injected strictly via ReportingQueryExecutor (backed by sis_query).
    api(project(":hydrogen-core"))

    antlr("org.antlr:antlr4:$antlrVersion")
    implementation("org.antlr:antlr4-runtime:$antlrVersion")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("tools.jackson.core:jackson-databind")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The antlr plugin puts the whole ANTLR tool on the api classpath. Only the runtime ships.
configurations.api {
    setExtendsFrom(extendsFrom.filter { it.name != "antlr" })
}

tasks.generateGrammarSource {
    val grammarPackage = "org.hydrogen.reporting.tsql.grammar"
    // The parser's tokenVocab is the lexer's .tokens file, which lands next to the generated lexer.
    val tokensDir = outputDirectory.resolve(grammarPackage.replace('.', '/'))
    arguments = arguments + listOf(
        "-visitor", "-no-listener", "-Werror", "-package", grammarPackage, "-lib", tokensDir.absolutePath,
    )
    doFirst { tokensDir.mkdirs() }
}

// The language-agnostic validator vectors live outside this module; TsqlValidatorVectorsTest runs them.
tasks.test {
    val vectors = rootProject.layout.projectDirectory.dir("conformance/vectors")
    inputs.dir(vectors).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("hydrogen.conformance.vectors.dir", vectors.asFile.absolutePath)
}
