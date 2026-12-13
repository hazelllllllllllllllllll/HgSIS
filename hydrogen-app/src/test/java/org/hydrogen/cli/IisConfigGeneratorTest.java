package org.hydrogen.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

/**
 * The IIS reverse-proxy {@code web.config} is the only thing between the internet and the district
 * routing filter, which trusts {@code X-Forwarded-Host} from a loopback peer. Every IIS request reaches
 * Hydrogen from loopback, so the generated rule must overwrite that header, never pass a client's through.
 */
class IisConfigGeneratorTest {

    private final XPath xpath = XPathFactory.newInstance().newXPath();

    // ---- the document ---------------------------------------------------------------------------

    @Test
    void theWebConfigIsWellFormedXmlWithTheIisSections() throws Exception {
        Document doc = parse(IisConfigGenerator.generateWebConfig(8080, null));

        assertThat(doc.getDocumentElement().getTagName()).isEqualTo("configuration");
        assertThat(count(doc, "/configuration/system.webServer/rewrite/rules/rule")).isGreaterThanOrEqualTo(1);
        assertThat(count(doc, "/configuration/system.webServer/webSocket[@enabled='true']")).isEqualTo(1);
    }

    @Test
    void theBackendIsTheGivenHostAndPortAndDefaultsToLoopback() throws Exception {
        assertThat(rewriteTargets(parse(IisConfigGenerator.generateWebConfig(8080, null))))
                .containsExactly("http://127.0.0.1:8080/{R:1}");
        assertThat(rewriteTargets(parse(IisConfigGenerator.generateWebConfig(9443, "  "))))
                .containsExactly("http://127.0.0.1:9443/{R:1}");
        assertThat(rewriteTargets(parse(IisConfigGenerator.generateWebConfig(8081, "app-01.internal"))))
                .containsExactly("http://app-01.internal:8081/{R:1}");
    }

    // ---- Review Focus #3: a client cannot choose its district ----------------------------------

    @Test
    void anInboundXForwardedHostIsOverwrittenWithTheRealHostHeader() throws Exception {
        Document doc = parse(IisConfigGenerator.generateWebConfig(8080, null));

        // URL Rewrite sets the request header HTTP_X_FORWARDED_HOST; replace="true" overwrites a client's.
        assertThat(count(doc, "//serverVariables/set[@name='HTTP_X_FORWARDED_HOST'"
                + " and @value='{HTTP_HOST}' and @replace='true']")).isEqualTo(1);
    }

    @Test
    void everyRuleThatProxiesOverwritesTheHeaderBeforeItProxies() throws Exception {
        Document doc = parse(IisConfigGenerator.generateWebConfig(8080, null));

        NodeList proxyingRules = nodes(doc, "//rule[action[@type='Rewrite']]");
        assertThat(proxyingRules.getLength()).isGreaterThanOrEqualTo(1);
        for (int i = 0; i < proxyingRules.getLength(); i++) {
            assertThat(xpath.evaluate("count(serverVariables/set[@name='HTTP_X_FORWARDED_HOST'])", proxyingRules.item(i)))
                    .as("rule %d sets the forwarded host", i)
                    .isEqualTo("1");
        }
    }

    @Test
    void theRealHostHeaderIsPreservedToTheBackend() throws Exception {
        Document doc = parse(IisConfigGenerator.generateWebConfig(8080, null));

        assertThat(count(doc, "/configuration/system.webServer/proxy[@preserveHostHeader='true' and @timeout='00:10:00']")).isEqualTo(1);
        assertThat(IisConfigGenerator.generateServerSettingsScript()).contains("-Name 'timeout' -Value '00:10:00'");
    }

    @Test
    void punycodeHostnameWithDoubleHyphenProducesWellFormedXml() throws Exception {
        Document doc = parse(IisConfigGenerator.generateWebConfig(8080, "xn--bcher-kva.example"));

        assertThat(xpath.evaluate("//rule/action/@url", doc)).isEqualTo("http://xn--bcher-kva.example:8080/{R:1}");
    }

    // ---- SSE and AI streams ---------------------------------------------------------------------

    @Test
    void responseBufferingIsOffForTheEventAndAiStreams() throws Exception {
        Document doc = parse(IisConfigGenerator.generateWebConfig(8080, null));

        for (String path : new String[] {"events", "ai"}) {
            assertThat(count(doc, "/configuration/location[@path='" + path + "']"
                    + "/system.webServer/proxy[@responseBufferLimit='0']"))
                    .as("response buffering off under /%s", path)
                    .isEqualTo(1);
        }
    }

    @Test
    void theCatchAllRuleIsTheOnlyProxyRuleAndItStopsProcessing() throws Exception {
        Document doc = parse(IisConfigGenerator.generateWebConfig(8080, null));

        assertThat(count(doc, "//rule[@stopProcessing='true']/match[@url='(.*)']")).isEqualTo(1);
    }

    // ---- input is validated, so nothing needs escaping ------------------------------------------

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 65536, 100000})
    void aPortOutsideOneToSixtyFiveThousandIsRejected(int port) {
        assertThatThrownBy(() -> IisConfigGenerator.generateWebConfig(port, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("port");
    }

    @Test
    void theEdgesOfThePortRangeAreAccepted() {
        assertThat(IisConfigGenerator.generateWebConfig(1, null)).contains(":1/");
        assertThat(IisConfigGenerator.generateWebConfig(65535, null)).contains(":65535/");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\"b", "x/y", "evil.example/\"><x", "host name", "a&b", "a<b", "host:80", "a;b", "-bad", "a'b"})
    void aHostThatCouldBreakTheXmlOrTheUrlIsRejected(String host) {
        assertThatThrownBy(() -> IisConfigGenerator.generateWebConfig(8080, host))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("host");
    }

    @Test
    void anIpv6LoopbackIsWrittenInBrackets() throws Exception {
        assertThat(rewriteTargets(parse(IisConfigGenerator.generateWebConfig(8080, "::1"))))
                .containsExactly("http://[::1]:8080/{R:1}");
    }

    // ---- the App Pool script --------------------------------------------------------------------

    @Test
    void theAppPoolScriptTurnsOffIdleTimeoutAndPeriodicRecycle() {
        String script = IisConfigGenerator.generateAppPoolScript("HydrogenSIS");

        assertThat(script).contains("'HydrogenSIS'");
        assertThat(script).contains("processModel.idleTimeout").contains("[TimeSpan]::Zero");
        assertThat(script).contains("recycling.periodicRestart.time");
    }

    @Test
    void theAppPoolScriptRejectsANameThatCouldEscapeItsQuotes() {
        assertThatThrownBy(() -> IisConfigGenerator.generateAppPoolScript("x'; Remove-Item C:\\ -Recurse; '"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IisConfigGenerator.generateAppPoolScript(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IisConfigGenerator.generateAppPoolScript(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theServerLevelScriptAllowsTheForwardedHostVariableAndTurnsPreserveHostOn() {
        String script = IisConfigGenerator.generateServerSettingsScript();

        // A site-level web.config may only set this variable once the server administrator allows it.
        assertThat(script).contains("allowedServerVariables").contains("HTTP_X_FORWARDED_HOST");
        assertThat(script).contains("preserveHostHeader").contains("responseBufferLimit");
    }

    // ---- helpers --------------------------------------------------------------------------------

    private Document parse(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private int count(Document doc, String expression) throws Exception {
        return nodes(doc, expression).getLength();
    }

    private NodeList nodes(Document doc, String expression) throws Exception {
        return (NodeList) xpath.evaluate(expression, doc, XPathConstants.NODESET);
    }

    private java.util.List<String> rewriteTargets(Document doc) throws Exception {
        NodeList actions = nodes(doc, "//rule/action[@type='Rewrite']");
        java.util.List<String> urls = new java.util.ArrayList<>();
        for (int i = 0; i < actions.getLength(); i++) {
            urls.add(((org.w3c.dom.Element) actions.item(i)).getAttribute("url"));
        }
        return urls;
    }
}
