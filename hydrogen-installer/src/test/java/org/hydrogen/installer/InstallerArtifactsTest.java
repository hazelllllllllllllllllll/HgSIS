package org.hydrogen.installer;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * The files the .msi is built from: the WiX source, the WinSW service descriptor, the jlink module list
 * and the configuration the installer drops on a fresh server.
 *
 * <p>The WiX compiler only runs on Windows, so this cannot prove the .msi builds. What it does prove is
 * that every file is well-formed XML, that the installer never takes a secret on the msiexec command line,
 * that operator configuration survives upgrades and is closed to ordinary users, and, by running the
 * current JDK's real {@code jlink}, that the module list produces a runtime that boots the real
 * {@code hydrogen-app.jar} into first-run setup with the shipped bootstrap configuration.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InstallerArtifactsTest {

    private static final String WIX = "http://wixtoolset.org/schemas/v4/wxs";
    private static final String WIX_UTIL = "http://wixtoolset.org/schemas/v4/wxs/util";

    /** Changing this orphans every installed copy: the new .msi would install beside it, not upgrade it. */
    private static final String UPGRADE_CODE = "6E1B7F0A-3C52-4C8D-9A47-2F5D0B8E61C3";

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

    private Document wxs;
    private Document winsw;

    /** Class-scoped, so the runtime is linked once and shared by the tests that use it. */
    @TempDir
    static Path runtimeParent;

    private static Path runtime;

    @BeforeAll
    void parse() throws Exception {
        wxs = parseXml(resource("wix/HydrogenSIS.wxs"));
        winsw = parseXml(resource("winsw/hydrogen-sis-service.xml"));
    }

    // ---------------------------------------------------------------- WiX: properties and upgrades

    @Test
    void theWixSourceIsWellFormedWixV4() {
        assertThat(wxs.getDocumentElement().getNamespaceURI()).isEqualTo(WIX);
        assertThat(wxs.getDocumentElement().getLocalName()).isEqualTo("Wix");
        assertThat(single(wxs, WIX, "Package").getAttribute("Name")).isEqualTo("Hydrogen SIS");
    }

    @Test
    void noMsiPropertyCanCarryASecret() {
        // Windows Installer writes every property to its log in plain text, so a password passed as
        // msiexec DB_PASSWORD=... would end up in %TEMP%\MSI*.log for anyone who reads it.
        Pattern secretish = Pattern.compile("(?i).*(PASSWORD|PASSWD|PWD|SECRET|KEY|TOKEN|CREDENTIAL).*");
        List<String> ids = new ArrayList<>();
        for (String tag : List.of("Property", "SetProperty")) {
            for (Element e : all(wxs, WIX, tag)) {
                ids.add(e.getAttribute("Id"));
            }
        }
        assertThat(ids).isNotEmpty().noneMatch(id -> secretish.matcher(id).matches());
        String text = resource("wix/HydrogenSIS.wxs").toUpperCase(Locale.ROOT);
        assertThat(text).doesNotContain("DB_PASSWORD").doesNotContain("[PASSWORD]");
    }

    @Test
    void rolesPortAndConfigFileAreTheOnlyPublicPropertiesAndAreSecure() {
        List<String> publicIds = new ArrayList<>();
        for (Element p : all(wxs, WIX, "Property")) {
            String id = p.getAttribute("Id");
            if (id.equals(id.toUpperCase(Locale.ROOT))
                    && !id.startsWith("SAVED_")
                    && !id.startsWith("EXISTING_")
                    && !id.startsWith("WIX")) {
                publicIds.add(id);
                assertThat(p.getAttribute("Secure")).as(id + " Secure").isEqualTo("yes");
            }
        }
        assertThat(publicIds).containsExactlyInAnyOrder("ROLES", "PORT", "CONFIG_FILE");
    }

    @Test
    void theUpgradeCodeIsStableAndAMajorUpgradeReplacesTheBinaries() {
        Element pkg = single(wxs, WIX, "Package");
        assertThat(pkg.getAttribute("UpgradeCode")).isEqualTo(UPGRADE_CODE);
        Element upgrade = single(wxs, WIX, "MajorUpgrade");
        assertThat(upgrade.getAttribute("DowngradeErrorMessage")).isNotBlank();
        // The product version comes from the Gradle build, never a hardcoded literal.
        assertThat(pkg.getAttribute("Version")).isEqualTo("$(var.ProductVersion)");
    }

    @Test
    void rolesAndPortAreRememberedForTheNextUpgrade() {
        // A major upgrade replaces the service descriptor, so values typed at first install must come back.
        for (String name : List.of("ROLES", "PORT")) {
            Element saved = byId(wxs, WIX, "Property", "SAVED_" + name);
            assertThat(children(saved, WIX, "RegistrySearch")).as("SAVED_" + name + " RegistrySearch").hasSize(1);
            assertThat(all(wxs, WIX, "RegistryValue"))
                    .anyMatch(r -> r.getAttribute("Value").equals("[" + name + "]"));
        }
    }

    // ---------------------------------------------------------------- WiX: ProgramData

    @Test
    void operatorConfigurationIsNeverOverwrittenOrRemoved() {
        Element configFile = fileNamed("application.yml");
        Element component = (Element) configFile.getParentNode();
        assertThat(component.getLocalName()).isEqualTo("Component");
        assertThat(component.getAttribute("Permanent")).isEqualTo("yes");
        assertThat(component.getAttribute("NeverOverwrite")).isEqualTo("yes");
        assertThat(component.getAttribute("Guid")).as("a stable GUID, so upgrades recognise it").matches("[0-9A-F-]{36}");
        assertThat(directoryOf(component)).isEqualTo("CONFIGDIR");
        // An operator-supplied CONFIG_FILE or an already-present application.yml wins over bootstrap.
        assertThat(component.getAttribute("Condition")).isEqualTo("NOT CONFIG_FILE AND NOT EXISTING_APP_YML");
    }

    @Test
    void theExampleConfigurationShipsBesideTheRealOne() {
        Element example = fileNamed("application.example.yml");
        assertThat(directoryOf((Element) example.getParentNode())).isEqualTo("CONFIGDIR");
    }

    @Test
    void anOperatorConfigFileIsCopiedOnlyWhenNoConfigExistsYet() {
        Element copy = single(wxs, WIX, "CopyFile");
        assertThat(copy.getAttribute("SourceProperty")).isEqualTo("CONFIG_FILE");
        assertThat(copy.getAttribute("DestinationDirectory")).isEqualTo("CONFIGDIR");
        assertThat(copy.getAttribute("DestinationName")).isEqualTo("application.yml");
        assertThat(copy.hasAttribute("SourceName")).as("blank SourceName makes CONFIG_FILE a full path").isFalse();
        Element component = (Element) copy.getParentNode();
        assertThat(component.getAttribute("Permanent")).isEqualTo("yes");
        assertThat(component.getAttribute("Condition")).isEqualTo("CONFIG_FILE AND NOT EXISTING_APP_YML");
        Element existingProp = byId(wxs, WIX, "Property", "EXISTING_APP_YML");
        assertThat(children(existingProp, WIX, "DirectorySearch")).hasSize(1);
    }

    @Test
    void everyProgramDataFolderIsCreatedAndKeptAcrossUpgrades() {
        for (String dir : List.of("DATADIR", "CONFIGDIR", "LOGSDIR", "PLUGINSDIR", "STORAGEDIR")) {
            Element component = createFolderComponent(dir);
            assertThat(component.getAttribute("Permanent")).as(dir + " Permanent").isEqualTo("yes");
            assertThat(component.getAttribute("Guid")).as(dir + " Guid").matches("[0-9A-F-]{36}");
        }
        assertThat(directoryName("PLUGINSDIR")).isEqualTo("plugins");
        assertThat(directoryName("CONFIGDIR")).isEqualTo("config");
        assertThat(directoryName("LOGSDIR")).isEqualTo("logs");
        assertThat(directoryName("STORAGEDIR")).isEqualTo("storage");
        assertThat(directoryName("DATADIR")).isEqualTo("HydrogenSIS");
        Element dataDir = byId(wxs, WIX, "Directory", "DATADIR");
        Element parent = (Element) dataDir.getParentNode();
        assertThat(parent.getLocalName()).isEqualTo("StandardDirectory");
        assertThat(parent.getAttribute("Id")).isEqualTo("CommonAppDataFolder");
    }

    @Test
    void programDataIsClosedToEveryoneButAdministratorsAndSystem() {
        // setup-token.txt and application.yml live here. ProgramData itself lets Users read, so adding
        // allow-entries is not enough: the folder's DACL must be replaced and protected from inheritance.
        for (String dir : List.of("DATADIR", "CONFIGDIR")) {
            Element createFolder = children(createFolderComponent(dir), WIX, "CreateFolder").get(0);
            List<Element> perms = children(createFolder, WIX, "PermissionEx");
            assertThat(perms).as(dir + " PermissionEx").hasSize(1);
            String sddl = perms.get(0).getAttribute("Sddl");
            assertThat(sddl).as(dir).startsWith("D:PAI");
            List<String> aces = aces(sddl);
            assertThat(aces).as(dir + " ACEs").containsExactlyInAnyOrder("A;OICI;FA;;;SY", "A;OICI;FA;;;BA");
        }
        // The util extension's PermissionEx only adds entries and would leave Users' inherited read in place.
        assertThat(all(wxs, WIX_UTIL, "PermissionEx")).isEmpty();
    }

    // ---------------------------------------------------------------- WiX: binaries and service

    @Test
    void theBinariesGoUnderProgramFiles() {
        Element installDir = byId(wxs, WIX, "Directory", "INSTALLFOLDER");
        assertThat(installDir.getAttribute("Name")).isEqualTo("HydrogenSIS");
        assertThat(((Element) installDir.getParentNode()).getAttribute("Id")).isEqualTo("ProgramFiles64Folder");
        assertThat(fileNamed("hydrogen-app.jar").getAttribute("Source")).isEqualTo("$(var.PayloadDir)\\app\\hydrogen-app.jar");
        assertThat(all(wxs, WIX, "ComponentGroupRef")).anyMatch(r -> r.getAttribute("Id").equals("RuntimeComponents"));
    }

    @Test
    void theIntegratedAuthDllIsBundled() {
        Element dll = byId(wxs, WIX, "File", "MssqlJdbcAuthDll");
        assertThat(dll.getAttribute("Source")).isEqualTo("$(var.PayloadDir)\\bin\\$(var.AuthDllName)");
        assertThat(directoryOf((Element) dll.getParentNode())).isEqualTo("BINDIR");
    }

    @Test
    void theServiceIsInstalledFromTheWinSwWrapperAndRestartsOnFailure() {
        Element exe = fileNamed("HydrogenSisService.exe");
        Element xml = fileNamed("HydrogenSisService.xml");
        // WinSW finds its descriptor by the exe's own base name.
        assertThat(xml.getAttribute("Source")).isEqualTo("$(var.ResourcesDir)\\winsw\\hydrogen-sis-service.xml");
        Element component = (Element) exe.getParentNode();
        Element service = children(component, WIX, "ServiceInstall").get(0);
        assertThat(service.getAttribute("Name")).isEqualTo("HydrogenSisService");
        assertThat(service.getAttribute("Start")).isEqualTo("auto");
        assertThat(service.getAttribute("Account")).isEqualTo("LocalSystem");
        Element recovery = children(service, WIX_UTIL, "ServiceConfig").get(0);
        assertThat(recovery.getAttribute("FirstFailureActionType")).isEqualTo("restart");
        assertThat(recovery.getAttribute("SecondFailureActionType")).isEqualTo("restart");
        Element control = children(component, WIX, "ServiceControl").get(0);
        assertThat(control.getAttribute("Name")).isEqualTo("HydrogenSisService");
        assertThat(control.getAttribute("Start")).isEqualTo("install");
        assertThat(control.getAttribute("Stop")).isEqualTo("both");
        assertThat(control.getAttribute("Remove")).isEqualTo("uninstall");
    }

    @Test
    void rolesAndPortAreWrittenIntoTheInstalledServiceDescriptor() {
        List<Element> edits = all(wxs, WIX_UTIL, "XmlFile");
        assertThat(edits).anySatisfy(e -> {
            assertThat(e.getAttribute("File")).isEqualTo("[#HydrogenSisServiceXml]");
            assertThat(e.getAttribute("ElementPath")).contains("HYDROGEN_ROLES");
            assertThat(e.getAttribute("Value")).isEqualTo("[ROLES]");
        });
        assertThat(edits).anySatisfy(e -> {
            assertThat(e.getAttribute("ElementPath")).contains("SERVER_PORT");
            assertThat(e.getAttribute("Value")).isEqualTo("[PORT]");
        });
    }

    // ---------------------------------------------------------------- WinSW

    @Test
    void theWinSwDescriptorRunsTheBundledRuntimeAgainstProgramDataConfig() {
        Element service = winsw.getDocumentElement();
        assertThat(service.getTagName()).isEqualTo("service");
        assertThat(text(service, "id")).isEqualTo("HydrogenSisService");
        assertThat(text(service, "executable")).isEqualTo("%BASE%\\runtime\\bin\\java.exe");
        String args = text(service, "arguments");
        assertThat(args)
                .contains("-jar \"%BASE%\\app\\hydrogen-app.jar\"")
                .contains("-Djava.library.path=\"%BASE%\\bin\"")
                // additional-location, not location, so the defaults inside the jar still load.
                .contains("--spring.config.additional-location=\"file:%ProgramData%\\HydrogenSIS\\config/\"")
                .doesNotContain("--spring.config.location=")
                // Windows command-line rules: a backslash right before a quote escapes the quote.
                .doesNotContain("\\\"");
        assertThat(text(service, "startmode")).isEqualTo("Automatic");
        assertThat(text(service, "logpath")).isEqualTo("%ProgramData%\\HydrogenSIS\\logs");
        Element log = children(service, null, "log").get(0);
        assertThat(log.getAttribute("mode")).isEqualTo("roll-by-size");
        List<String> envNames = children(service, null, "env").stream().map(e -> e.getAttribute("name")).toList();
        assertThat(envNames).contains("HYDROGEN_ROLES", "SERVER_PORT");
        assertThat(children(service, null, "onfailure")).isNotEmpty();
        // The descriptor is readable by every local user: no service account password, no secrets in env.
        assertThat(children(service, null, "serviceaccount")).isEmpty();
        assertThat(winsw.getElementsByTagName("password").getLength()).isZero();
        assertThat(envNames).noneMatch(n -> n.matches("(?i).*(PASSWORD|SECRET|KEY|TOKEN).*"));
    }

    // ---------------------------------------------------------------- configuration files

    @Test
    void theBootstrapConfigTurnsOnSetupAndNamesNoDatabase() {
        String bootstrap = resource("config/application.yml");
        assertThat(bootstrap).containsPattern("(?m)^hydrogen:\\s*$").containsPattern("(?m)^\\s+setup:\\s*$")
                .containsPattern("(?m)^\\s+enabled:\\s*true\\s*$");
        assertThat(bootstrap).doesNotContainPattern("(?m)^\\s+mode:").doesNotContainPattern("(?mi)^\\s*password:");
    }

    @Test
    void theExampleConfigKeepsSecretsOutOfTheFile() {
        String example = resource("config/application.example.yml");
        assertThat(example).contains("hydrogen:").contains("tenancy:").contains("mode:");
        // Every password line is an obvious placeholder, never something that looks like a real secret.
        for (String line : example.lines().toList()) {
            String trimmed = line.replaceFirst("^\\s*#\\s*", "").trim();
            if (trimmed.startsWith("password:")) {
                assertThat(trimmed).as(line).matches("password: CHANGE_ME\\b.*");
            }
        }
    }

    // ---------------------------------------------------------------- jlink

    @Test
    void theModuleListNamesOnlyModulesThisJdkHas() throws Exception {
        List<String> modules = modulesFor(WINDOWS);
        assertThat(modules).contains("java.base", "java.sql", "java.naming", "java.desktop", "jdk.unsupported",
                "java.security.jgss", "jdk.crypto.ec", "java.management");
        String listed = run(List.of(javaHome().resolve("bin").resolve(exe("java")).toString(), "--list-modules"));
        for (String module : modules) {
            assertThat(listed).as(module).containsPattern("(?m)^" + Pattern.quote(module) + "@");
        }
        assertThat(modulesFor(true)).contains("jdk.crypto.mscapi");
        assertThat(modulesFor(false)).doesNotContain("jdk.crypto.mscapi");
    }

    @Test
    void jlinkBuildsAStrippedRuntimeWithEveryListedModule() throws Exception {
        Path java = linkedRuntime().resolve("bin").resolve(exe("java"));
        String version = run(List.of(java.toString(), "-version"));
        assertThat(version).containsIgnoringCase("version");
        String listed = run(List.of(java.toString(), "--list-modules"));
        for (String module : modulesFor(WINDOWS)) {
            assertThat(listed).as(module).containsPattern("(?m)^" + Pattern.quote(module) + "@");
        }
        assertThat(listed).as("the runtime is curated, not the whole JDK").doesNotContain("jdk.compiler@")
                .doesNotContain("jdk.jshell@");
        assertThat(linkedRuntime().resolve("include")).doesNotExist();
    }

    @Test
    void theAppJarBootsIntoFirstRunSetupOnTheLinkedRuntime(@TempDir Path data) throws Exception {
        // What a fresh install does: the WinSW command line, the bootstrap application.yml in config\,
        // roles=all from the descriptor, and no database anywhere.
        Path appJar = Path.of(System.getProperty("hydrogen.app.jar", ""));
        assertThat(appJar).as("hydrogen.app.jar is set by the Gradle build").isRegularFile();
        Path config = Files.createDirectories(data.resolve("config"));
        Files.writeString(config.resolve("application.yml"), resource("config/application.yml"));
        Path token = data.resolve("setup-token.txt");
        int port = freePort();

        ProcessBuilder pb = new ProcessBuilder(
                linkedRuntime().resolve("bin").resolve(exe("java")).toString(),
                "-jar", appJar.toString(),
                // The same shape as the WinSW descriptor: file:<native path> ending in "/", which on Windows
                // is file:C:\...\config/.
                "--spring.config.additional-location=file:" + config + "/",
                "--hydrogen.setup.token-file=" + token)
                .redirectErrorStream(true)
                .redirectOutput(data.resolve("app.log").toFile());
        pb.environment().put("HYDROGEN_ROLES", "all");
        pb.environment().put("SERVER_PORT", Integer.toString(port));
        pb.environment().remove("HYDROGEN_TENANCY_MODE");
        Process app = pb.start();
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            HttpRequest setup = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/setup"))
                    .timeout(Duration.ofSeconds(5))
                    .build();
            int status = -1;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            while (System.nanoTime() < deadline && app.isAlive()) {
                try {
                    status = http.send(setup, HttpResponse.BodyHandlers.discarding()).statusCode();
                    break;
                } catch (IOException notYet) {
                    Thread.sleep(500);
                }
            }
            String log = Files.readString(data.resolve("app.log"));
            assertThat(app.isAlive()).as("hydrogen-app exited during startup:\n" + log).isTrue();
            assertThat(status).as("GET /setup\n" + log).isEqualTo(200);
            assertThat(token).as("the setup token was written").isRegularFile();
            HttpRequest other = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/students"))
                    .timeout(Duration.ofSeconds(5))
                    .build();
            assertThat(http.send(other, HttpResponse.BodyHandlers.discarding()).statusCode())
                    .as("no district exists yet").isEqualTo(404);
        } finally {
            app.destroy();
            if (!app.waitFor(30, TimeUnit.SECONDS)) {
                app.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private static synchronized Path linkedRuntime() throws Exception {
        if (runtime == null) {
            Path out = runtimeParent.resolve("runtime");
            List<String> cmd = new ArrayList<>(List.of(
                    javaHome().resolve("bin").resolve(exe("jlink")).toString(),
                    "--add-modules", String.join(",", modulesFor(WINDOWS)),
                    "--strip-debug", "--no-header-files", "--no-man-pages",
                    "--output", out.toString()));
            run(cmd);
            runtime = out;
        }
        return runtime;
    }

    /** jlink-modules.txt: one module per line, {@code #} comments, {@code windows:} for Windows-only modules. */
    static List<String> modulesFor(boolean windows) {
        List<String> modules = new ArrayList<>();
        for (String raw : resource("jlink-modules.txt").lines().toList()) {
            String line = raw.replaceFirst("#.*", "").trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("windows:")) {
                if (windows) {
                    modules.add(line.substring("windows:".length()).trim());
                }
            } else {
                modules.add(line);
            }
        }
        return modules;
    }

    private static Path javaHome() {
        return Path.of(System.getProperty("java.home"));
    }

    private static String exe(String name) {
        return WINDOWS ? name + ".exe" : name;
    }

    private static String run(List<String> command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(5, TimeUnit.MINUTES)).as(String.join(" ", command)).isTrue();
        assertThat(p.exitValue()).as(String.join(" ", command) + "\n" + out).isZero();
        return out;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static List<String> aces(String sddl) {
        List<String> aces = new ArrayList<>();
        var m = Pattern.compile("\\(([^)]*)\\)").matcher(sddl);
        while (m.find()) {
            aces.add(m.group(1));
        }
        return aces;
    }

    private Element fileNamed(String name) {
        return all(wxs, WIX, "File").stream()
                .filter(f -> name.equals(f.getAttribute("Name"))
                        || (!f.hasAttribute("Name") && f.getAttribute("Source").endsWith("\\" + name)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no File named " + name));
    }

    private Element createFolderComponent(String directory) {
        return all(wxs, WIX, "Component").stream()
                .filter(c -> !children(c, WIX, "CreateFolder").isEmpty())
                .filter(c -> directory.equals(directoryOf(c)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no CreateFolder component for " + directory));
    }

    private String directoryName(String id) {
        return byId(wxs, WIX, "Directory", id).getAttribute("Name");
    }

    /** The Directory a Component installs into: its Directory attribute, or the nearest enclosing one. */
    private static String directoryOf(Element component) {
        if (component.hasAttribute("Directory")) {
            return component.getAttribute("Directory");
        }
        for (Node n = component.getParentNode(); n instanceof Element e; n = n.getParentNode()) {
            if (e.hasAttribute("Directory")) {
                return e.getAttribute("Directory");
            }
            if (e.getLocalName().equals("Directory") || e.getLocalName().equals("DirectoryRef")) {
                return e.getAttribute("Id");
            }
        }
        return "";
    }

    private static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static String resource(String path) {
        try (InputStream in = InstallerArtifactsTest.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as("resource " + path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static List<Element> all(Document doc, String ns, String local) {
        NodeList nodes = doc.getElementsByTagNameNS(ns, local);
        List<Element> out = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            out.add((Element) nodes.item(i));
        }
        return out;
    }

    private static Element single(Document doc, String ns, String local) {
        List<Element> found = all(doc, ns, local);
        assertThat(found).as(local).hasSize(1);
        return found.get(0);
    }

    private static Element byId(Document doc, String ns, String local, String id) {
        return all(doc, ns, local).stream()
                .filter(e -> id.equals(e.getAttribute("Id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + local + " with Id " + id));
    }

    private static List<Element> children(Element parent, String ns, String local) {
        List<Element> out = new ArrayList<>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && local.equals(e.getLocalName() != null ? e.getLocalName() : e.getTagName())
                    && (ns == null ? e.getNamespaceURI() == null : ns.equals(e.getNamespaceURI()))) {
                out.add(e);
            }
        }
        return out;
    }

    private static String text(Element parent, String child) {
        List<Element> found = children(parent, null, child);
        assertThat(found).as(child).hasSize(1);
        return found.get(0).getTextContent().trim();
    }
}
