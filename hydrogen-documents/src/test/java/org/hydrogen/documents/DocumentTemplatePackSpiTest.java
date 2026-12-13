package org.hydrogen.documents;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.ServiceLoader;
import java.util.stream.Collectors;
import org.hydrogen.spi.DocumentTemplatePack;
import org.hydrogen.spi.DocumentTemplatePack.DocumentKind;
import org.hydrogen.spi.DocumentTemplatePack.DocumentTemplate;
import org.hydrogen.spi.SpiVersion;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link ServiceLoader} discovery and resource integrity of {@link HydrogenDocumentTemplatePack}.
 */
class DocumentTemplatePackSpiTest {

    private static final List<String> BANNED_TRADEMARKS = List.of(
            "powerschool",
            "infinite campus",
            "skyward",
            "synergy",
            "edupoint",
            "calibri",
            "cambria",
            "segoe",
            "consolas",
            "times new roman",
            "arial",
            "tahoma",
            "verdana",
            "microsoft"
    );

    @Test
    void serviceLoaderDiscoversHydrogenDocumentTemplatePackWithAllFourDocumentKinds() {
        List<DocumentTemplatePack> packs = ServiceLoader.load(DocumentTemplatePack.class)
                .stream()
                .map(ServiceLoader.Provider::get)
                .toList();

        assertThat(packs)
                .extracting(DocumentTemplatePack::packId)
                .contains(HydrogenDocumentTemplatePack.PACK_ID);

        DocumentTemplatePack pack = packs.stream()
                .filter(p -> HydrogenDocumentTemplatePack.PACK_ID.equals(p.packId()))
                .findFirst()
                .orElseThrow();

        assertThat(pack).isInstanceOf(HydrogenDocumentTemplatePack.class);
        assertThat(pack.spiVersion()).isEqualTo(SpiVersion.CURRENT);
        assertThat(pack.templates()).hasSize(DocumentKind.values().length);

        var coveredKinds = pack.templates().stream()
                .map(DocumentTemplate::kind)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(DocumentKind.class)));
        assertThat(coveredKinds).containsExactlyInAnyOrder(DocumentKind.values());
    }

    @Test
    void everyDeclaredTemplateClassAndStylesheetResourceExistsAndContainsCleanTypography() throws Exception {
        HydrogenDocumentTemplatePack pack = new HydrogenDocumentTemplatePack();
        assertThat(pack.templates()).hasSize(4);

        for (DocumentTemplate template : pack.templates()) {
            Class<?> compiledTemplate = Class.forName(template.renderClass());
            assertThat(compiledTemplate.getPackageName()).startsWith("org.hydrogen.documents");

            assertThat(template.styleSheet()).startsWith("/org/hydrogen/documents/");
            String css = readClasspathResource(template.styleSheet());
            assertCleanPrintStylesheet(template.styleSheet(), css);
        }

        String tabularCss = readClasspathResource("/org/hydrogen/documents/css/tabular-report.css");
        assertCleanPrintStylesheet("/org/hydrogen/documents/css/tabular-report.css", tabularCss);
    }

    private static void assertCleanPrintStylesheet(String resourcePath, String css) {
        assertThat(css)
                .as("CSS (%s)", resourcePath)
                .isNotBlank()
                .contains("@page")
                .contains("Hydrogen Sans")
                .contains("Liberation Sans")
                .contains("tabular-nums");

        String lowerCss = css.toLowerCase();
        for (String banned : BANNED_TRADEMARKS) {
            assertThat(lowerCss)
                    .as("CSS %s must not contain banned trademark '%s'", resourcePath, banned)
                    .doesNotContain(banned);
        }
    }

    private static String readClasspathResource(String path) throws IOException {
        try (InputStream in = HydrogenDocumentTemplatePack.class.getResourceAsStream(path)) {
            assertThat(in).as("classpath resource %s must exist", path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
