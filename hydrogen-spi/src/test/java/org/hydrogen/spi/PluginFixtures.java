package org.hydrogen.spi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * Builds REAL plugin JARs for the loader tests: the plugin class is compiled in-test into a temp directory
 * (so it is never on the test classpath), packaged with a {@code META-INF/services} entry, and signed with the
 * local JDK's own {@code keytool} + {@code jarsigner}.
 */
final class PluginFixtures {

    static final String PLUGIN_CLASS = "testplugin.TestPack";
    static final String LOADED_PROPERTY = "hydrogen.test.plugin.class-initialised";
    static final String STORE_PASSWORD = "changeit";

    private PluginFixtures() {}

    private static final String PLUGIN_SOURCE = """
            package testplugin;

            import org.hydrogen.spi.*;

            public final class TestPack implements StateCompliancePack {
                static { System.setProperty("%s", "true"); }
                public String stateCode() { return "ZZ"; }
                public int schoolYearStart() { return 2099; }
                public String stateStudentIdLabel() { return "ZZ-ID"; }
                public CountDayAuditor countDayAuditor() { return null; }
                public GraduationAuditor graduationAuditor() { return null; }
                public StudentFieldValidator studentFieldValidator() { return null; }
            }
            """.formatted(LOADED_PROPERTY);

    /** Compiles the plugin and packages an UNSIGNED jar with manifest metadata and a services file. */
    static Path buildUnsignedPluginJar(Path dir, String fileName) throws IOException, URISyntaxException {
        Path src = Files.createDirectories(dir.resolve("src-" + fileName).resolve("testplugin"));
        Path java = src.resolve("TestPack.java");
        Files.writeString(java, PLUGIN_SOURCE);
        Path classes = Files.createDirectories(dir.resolve("classes-" + fileName));

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        String spiLocation = Path.of(StateCompliancePack.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toString();
        int rc = compiler.run(null, null, null,
                "--release", "25", "-classpath", spiLocation, "-d", classes.toString(), java.toString());
        if (rc != 0) {
            throw new IllegalStateException("test plugin failed to compile");
        }

        Manifest manifest = new Manifest();
        Attributes main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.put(Attributes.Name.IMPLEMENTATION_TITLE, "hydrogen-state-zz");
        main.put(Attributes.Name.IMPLEMENTATION_VERSION, "2099.1.0");
        main.putValue("Git-Commit", "deadbeef1234");
        main.putValue("Build-Timestamp", "2026-12-13T00:00:00Z");

        Path jar = dir.resolve(fileName);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new JarEntry("testplugin/TestPack.class"));
            out.write(Files.readAllBytes(classes.resolve("testplugin/TestPack.class")));
            out.closeEntry();
            out.putNextEntry(new JarEntry("META-INF/services/org.hydrogen.spi.StateCompliancePack"));
            out.write((PLUGIN_CLASS + "\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    /** Creates a PKCS12 keystore with one self-signed signing key. {@code startDaysAgo}/{@code validityDays} bound its validity. */
    static Path generateKeystore(Path dir, String alias, String cn, int startDaysAgo, int validityDays)
            throws IOException, InterruptedException {
        Path ks = dir.resolve(alias + ".p12");
        List<String> cmd = new ArrayList<>(List.of(
                tool("keytool"), "-genkeypair", "-alias", alias, "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=" + cn.replace(",", "\\,") + ", O=Hydrogen Test", "-validity", Integer.toString(validityDays),
                "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASSWORD));
        if (startDaysAgo > 0) {
            cmd.add("-startdate");
            cmd.add(LocalDateTime.now().minusDays(startDaysAgo).format(DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss")));
        }
        run(cmd);
        return ks;
    }

    static X509Certificate certificate(Path keystore, String alias) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            store.load(in, STORE_PASSWORD.toCharArray());
        }
        return (X509Certificate) store.getCertificate(alias);
    }

    /** Signs {@code jar} with {@code jarsigner}, returning the signed copy. */
    static Path sign(Path jar, Path keystore, String alias, String signedName) throws IOException, InterruptedException {
        Path signed = jar.resolveSibling(signedName);
        run(List.of(tool("jarsigner"), "-keystore", keystore.toString(), "-storepass", STORE_PASSWORD,
                "-signedjar", signed.toString(), jar.toString(), alias));
        if (!Files.isRegularFile(signed)) {
            throw new IllegalStateException("jarsigner produced no output for " + alias);
        }
        return signed;
    }

    /** Rewrites a jar, replacing the bytes of one entry (keeps the signature files untouched = a tampered jar). */
    static Path rewriteWithModifiedEntry(Path jar, String entryName, String outName) throws IOException {
        Path out = jar.resolveSibling(outName);
        try (JarFile in = new JarFile(jar.toFile()); ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
            Enumeration<JarEntry> entries = in.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                byte[] data = in.getInputStream(e).readAllBytes();
                if (e.getName().equals(entryName)) {
                    data[data.length - 1] ^= 0x01; // flip ONE bit of ONE byte
                }
                zos.putNextEntry(new ZipEntry(e.getName()));
                zos.write(data);
                zos.closeEntry();
            }
        }
        return out;
    }

    /** Copies a jar and appends one extra unsigned entry after signing. */
    static Path rewriteWithExtraEntry(Path jar, String extraName, String outName) throws IOException {
        Path out = jar.resolveSibling(outName);
        try (JarFile in = new JarFile(jar.toFile()); ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
            Enumeration<JarEntry> entries = in.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                zos.putNextEntry(new ZipEntry(e.getName()));
                zos.write(in.getInputStream(e).readAllBytes());
                zos.closeEntry();
            }
            zos.putNextEntry(new ZipEntry(extraName));
            zos.write("injected".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out;
    }

    /** Flips one bit inside the stored bytes of the plugin class entry directly in the raw jar file. */
    static Path flipRawByte(Path jar, String entryName, String outName) throws IOException {
        byte[] raw = Files.readAllBytes(jar);
        byte[] needle = entryName.getBytes(StandardCharsets.UTF_8);
        int at = indexOf(raw, needle);
        if (at < 0) {
            throw new IllegalStateException("entry name not found in raw jar");
        }
        raw[at + needle.length + 8] ^= 0x01;
        Path out = jar.resolveSibling(outName);
        Files.write(out, raw);
        return out;
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static String tool(String name) {
        String exe = System.getProperty("os.name").toLowerCase().contains("win") ? name + ".exe" : name;
        return Path.of(System.getProperty("java.home"), "bin", exe).toString();
    }

    private static void run(List<String> command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        try (OutputStream ignored = log) {
            p.getInputStream().transferTo(log);
        }
        if (p.waitFor() != 0) {
            throw new IllegalStateException("command failed: " + command + "\n" + log.toString(StandardCharsets.UTF_8));
        }
    }
}
