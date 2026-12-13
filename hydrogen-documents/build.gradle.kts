// hydrogen-documents: separable, pure-JVM OpenHTMLtoPDF document rendering engine and
// default DocumentTemplatePack SPI implementation. Zero Spring, zero JDBC, zero Jackson 2.
dependencies {
    api(project(":hydrogen-spi"))
    implementation("io.github.openhtmltopdf:openhtmltopdf-pdfbox:1.1.24")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.1")
    testImplementation("org.apache.pdfbox:pdfbox:3.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
