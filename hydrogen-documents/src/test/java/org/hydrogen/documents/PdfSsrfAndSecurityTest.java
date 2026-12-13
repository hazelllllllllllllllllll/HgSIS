package org.hydrogen.documents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.hydrogen.spi.DocumentTemplatePack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Security test suite proving fail-closed SSRF, XXE, and local-file-read defense in {@link PdfDocumentRenderer}.
 */
class PdfSsrfAndSecurityTest {

    private static final String HONEYPOT_SECRET = "HONEYPOT_NETWORK_SECRET_99182";
    private static final String LOCAL_FILE_SECRET = "LOCAL_FILESYSTEM_SECRET_77412";

    private HttpServer honeypot;
    private final AtomicInteger honeypotHits = new AtomicInteger();
    private int honeypotPort;

    @TempDir
    Path tempDir;

    private Path secretFile;

    @BeforeEach
    void startHoneypotAndWriteSecretFile() throws IOException {
        honeypotHits.set(0);
        honeypot = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        honeypot.createContext("/", exchange -> {
            honeypotHits.incrementAndGet();
            byte[] body = ("body::before { content: '" + HONEYPOT_SECRET + "'; } " + HONEYPOT_SECRET)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        honeypot.start();
        honeypotPort = honeypot.getAddress().getPort();

        secretFile = tempDir.resolve("secret-token.txt");
        Files.writeString(secretFile, LOCAL_FILE_SECRET, StandardCharsets.UTF_8);
    }

    @AfterEach
    void stopHoneypot() {
        if (honeypot != null) {
            honeypot.stop(0);
        }
    }

    @Test
    void rawXhtmlWithAwsImdsLocalhostAndFileUrisMakesZeroNetworkHitsAndLeaksZeroFileContents() throws IOException {
        String localUrl = "http://127.0.0.1:" + honeypotPort + "/secret";
        String fileUri = secretFile.toUri().toString();

        String maliciousXhtml = """
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head>
                  <title>Security Probe</title>
                  <link rel="stylesheet" type="text/css" href="http://169.254.169.254/latest/meta-data/" />
                  <link rel="stylesheet" type="text/css" href="%s" />
                  <link rel="stylesheet" type="text/css" href="file:///etc/passwd" />
                  <link rel="stylesheet" type="text/css" href="%s" />
                  <style type="text/css">
                    @import url("%s/imported.css");
                    @import url("file:///etc/hosts");
                    body {
                      background-image: url("%s/bg.png");
                    }
                  </style>
                </head>
                <body>
                  <p>Safe visible paragraph</p>
                  <img src="%s/pixel.png" alt="" />
                  <img src="https://127.0.0.1:%d/https-probe.png" alt="" />
                  <img src="ftp://127.0.0.1:%d/ftp-probe.png" alt="" />
                  <img src="jar:%s!/secret.txt" alt="" />
                  <img src="data:image/svg+xml;utf8,&lt;svg xmlns='http://www.w3.org/2000/svg'&gt;&lt;image href='%s/svg-data'/&gt;&lt;/svg&gt;" alt="" />
                  <img src="http://169.254.169.254/latest/meta-data/iam/security-credentials/" alt="" />
                  <img src="file:///etc/passwd" alt="" />
                  <object data="%s" type="text/plain"></object>
                  <object data="file:///etc/hosts" type="text/plain"></object>
                </body>
                </html>
                """.formatted(localUrl, fileUri, localUrl, localUrl, localUrl, honeypotPort, honeypotPort, fileUri, localUrl, fileUri);

        PdfDocumentRenderer renderer = new PdfDocumentRenderer();
        byte[] pdfBytes = renderer.renderRawXhtmlForTesting(maliciousXhtml, "Security Probe");

        assertThat(honeypotHits.get())
                .as("local HTTP honeypot must receive ZERO requests")
                .isZero();

        String text = extractText(pdfBytes);
        String rawAscii = new String(pdfBytes, StandardCharsets.ISO_8859_1);

        assertThat(text).contains("Safe visible paragraph");
        assertThat(text)
                .doesNotContain(HONEYPOT_SECRET)
                .doesNotContain(LOCAL_FILE_SECRET)
                .doesNotContain("root:");
        assertThat(rawAscii)
                .doesNotContain(HONEYPOT_SECRET)
                .doesNotContain(LOCAL_FILE_SECRET);
    }

    @Test
    void xxeExternalEntityPayloadsMakeZeroNetworkHitsAndNeverReadLocalFiles() throws IOException {
        String localUrl = "http://127.0.0.1:" + honeypotPort + "/xxe";
        String fileUri = secretFile.toUri().toString();

        String xxePayload = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE html [
                  <!ENTITY localSecret SYSTEM "%s">
                  <!ENTITY passwdFile SYSTEM "file:///etc/passwd">
                  <!ENTITY ssrfCall SYSTEM "%s">
                ]>
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head><title>XXE Probe</title></head>
                <body><p>Probe: &localSecret; &passwdFile; &ssrfCall;</p></body>
                </html>
                """.formatted(fileUri, localUrl);

        PdfDocumentRenderer renderer = new PdfDocumentRenderer();
        try {
            byte[] pdfBytes = renderer.renderRawXhtmlForTesting(xxePayload, "XXE Probe");
            String text = extractText(pdfBytes);
            String rawAscii = new String(pdfBytes, StandardCharsets.ISO_8859_1);
            assertThat(text)
                    .doesNotContain(LOCAL_FILE_SECRET)
                    .doesNotContain(HONEYPOT_SECRET)
                    .doesNotContain("root:");
            assertThat(rawAscii)
                    .doesNotContain(LOCAL_FILE_SECRET)
                    .doesNotContain(HONEYPOT_SECRET);
        } catch (DocumentRenderException expectedRefusal) {
            // Refusing DOCTYPE / undeclared entities fail-closed is equally valid provided 0 network hits occurred.
            assertThat(expectedRefusal.getMessage()).isNotBlank();
        }

        assertThat(honeypotHits.get())
                .as("XXE payload must trigger ZERO HTTP requests")
                .isZero();
    }

    @Test
    void customTemplatePackCssContainingExternalImportsAndUrlsMakesZeroNetworkRequests() throws Exception {
        // 1. Static classpath CSS referencing AWS IMDS 169.254.169.254, file:///etc/passwd, and file:///etc/hosts
        DocumentTemplatePack maliciousCssPack = new DocumentTemplatePack() {
            @Override
            public String packId() {
                return "malicious-css-test-pack";
            }

            @Override
            public List<DocumentTemplate> templates() {
                return List.of(new DocumentTemplate(
                        DocumentKind.OFFICIAL_TRANSCRIPT,
                        "org.hydrogen.documents.template.OfficialTranscriptTemplate",
                        "/test-packs/malicious-ssrf.css"
                ));
            }
        };

        PdfDocumentRenderer renderer = new PdfDocumentRenderer(maliciousCssPack);
        byte[] pdfBytes = renderer.renderPdf(minimalTranscript());

        assertThat(honeypotHits.get()).isZero();
        String text = extractText(pdfBytes);
        assertThat(text)
                .contains("Ada Lovelace")
                .doesNotContain("root:")
                .doesNotContain(HONEYPOT_SECRET)
                .doesNotContain(LOCAL_FILE_SECRET);

        // 2. Dynamic pack CSS pointing directly at live localhost honeypot port and temp secret file
        String liveLocalImport = "http://127.0.0.1:" + honeypotPort + "/dynamic-pack-import.css";
        String liveLocalBg = "http://127.0.0.1:" + honeypotPort + "/dynamic-pack-bg.png";
        String dynamicCss = """
                @import url("%s");
                @import url("%s");
                @page { size: letter portrait; margin: 0.5in; }
                body {
                    font-family: Tahoma, Geneva, Verdana, "Liberation Sans", sans-serif;
                    background-image: url("%s");
                }
                """.formatted(liveLocalImport, secretFile.toUri(), liveLocalBg);

        // Feed dynamic CSS inside <style> block to exercise CSS parser @import and url() against live honeypot
        String xhtmlWithDynamicCss = """
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head><style type="text/css">%s</style></head>
                <body><p>Dynamic CSS Probe Content</p></body>
                </html>
                """.formatted(dynamicCss);

        byte[] dynamicPdf = renderer.renderRawXhtmlForTesting(xhtmlWithDynamicCss, "Dynamic CSS Probe");
        assertThat(honeypotHits.get()).as("live localhost honeypot must receive 0 hits from CSS @import / url()").isZero();
        assertThat(extractText(dynamicPdf))
                .contains("Dynamic CSS Probe Content")
                .doesNotContain(HONEYPOT_SECRET)
                .doesNotContain(LOCAL_FILE_SECRET);
    }

    @Test
    void customTemplatePackWithNonClasspathOrTraversalStylesheetUriIsRejectedFailClosed() {
        String localUrl = "http://127.0.0.1:" + honeypotPort + "/remote.css";

        DocumentTemplatePack httpStylesheetPack = singleOfficialTemplatePack(localUrl);
        DocumentTemplatePack fileStylesheetPack = singleOfficialTemplatePack("file:///etc/passwd");
        DocumentTemplatePack traversalPack = singleOfficialTemplatePack("/org/hydrogen/documents/../../../etc/passwd");

        assertThatThrownBy(() -> new PdfDocumentRenderer(httpStylesheetPack).renderPdf(minimalTranscript()))
                .isInstanceOf(DocumentRenderException.class);
        assertThatThrownBy(() -> new PdfDocumentRenderer(fileStylesheetPack).renderPdf(minimalTranscript()))
                .isInstanceOf(DocumentRenderException.class);
        assertThatThrownBy(() -> new PdfDocumentRenderer(traversalPack).renderPdf(minimalTranscript()))
                .isInstanceOf(DocumentRenderException.class);

        assertThat(honeypotHits.get()).isZero();
    }

    @Test
    void adversarialStudentDataFieldsWithUrlsAndHtmlTagsMakeZeroNetworkHits() throws IOException {
        String localUrl = "http://127.0.0.1:" + honeypotPort + "/student-ssrf";
        TranscriptDocument adversarial = new TranscriptDocument(
                new DistrictHeader(
                        "District <link rel=\"stylesheet\" href=\"" + localUrl + "\"/>",
                        "81010",
                        "High School <img src=\"http://169.254.169.254/latest/meta-data/\"/>",
                        "01234"
                ),
                new StudentHeader(
                        "O'Brien <img src=\"" + localUrl + "\"/>",
                        "file:///etc/passwd & " + secretFile.toUri(),
                        LocalDate.of(2009, 4, 12),
                        "SIS-100",
                        "9876543210",
                        "11",
                        2027,
                        LocalDate.of(2023, 9, 1)
                ),
                true,
                LocalDate.of(2026, 12, 13),
                List.of(),
                new TranscriptDocument.GpaSummary(
                        new BigDecimal("4.000"),
                        new BigDecimal("4.000"),
                        new BigDecimal("0.00"),
                        new BigDecimal("0.00"),
                        0
                ),
                null,
                List.of(),
                null
        );

        PdfDocumentRenderer renderer = new PdfDocumentRenderer();
        byte[] pdfBytes = renderer.renderPdf(adversarial);

        assertThat(honeypotHits.get()).isZero();
        String text = extractText(pdfBytes);
        assertThat(text)
                .doesNotContain(HONEYPOT_SECRET)
                .doesNotContain(LOCAL_FILE_SECRET)
                .doesNotContain("root:");
    }

    private static DocumentTemplatePack singleOfficialTemplatePack(String styleSheet) {
        return new DocumentTemplatePack() {
            @Override
            public String packId() {
                return "bad-pack";
            }

            @Override
            public List<DocumentTemplate> templates() {
                return List.of(new DocumentTemplate(
                        DocumentKind.OFFICIAL_TRANSCRIPT,
                        "org.hydrogen.documents.template.OfficialTranscriptTemplate",
                        styleSheet
                ));
            }
        };
    }

    private static TranscriptDocument minimalTranscript() {
        return new TranscriptDocument(
                new DistrictHeader("Huron Valley Schools", "63220", "Lakeland High School", "02104"),
                new StudentHeader("Ada", "Lovelace", LocalDate.of(2009, 12, 10), "S-1001", "1234567890", "12", 2027, LocalDate.of(2023, 8, 28)),
                true,
                LocalDate.of(2026, 12, 13),
                List.of(),
                new TranscriptDocument.GpaSummary(
                        new BigDecimal("3.950"),
                        new BigDecimal("4.100"),
                        new BigDecimal("6.00"),
                        new BigDecimal("6.00"),
                        12
                ),
                null,
                List.of(),
                null
        );
    }

    private static String extractText(byte[] pdfBytes) throws IOException {
        assertThat(new String(pdfBytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        try (PDDocument doc = Loader.loadPDF(pdfBytes)) {
            return new PDFTextStripper().getText(doc).replaceAll("\\s+", " ").strip();
        }
    }
}
