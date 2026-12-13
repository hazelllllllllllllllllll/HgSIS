package org.hydrogen.spi;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Reads EVERY entry of a JAR through {@code JarFile(file, verify=true)} so the JDK checks each digest, then reports
 * which entries are covered by a signature. Nothing here loads a class from the JAR.
 */
final class JarSignatures {

    /**
     * @param manifest        the JAR manifest, or {@code null} if absent
     * @param signedEntries   entry name to its code signers, for every signed non-exempt entry
     * @param unsignedEntries names of non-exempt entries with no valid signer
     */
    record Scan(Manifest manifest, Map<String, List<CodeSigner>> signedEntries, List<String> unsignedEntries) {}

    private JarSignatures() {}

    /**
     * @throws SecurityException if the signature does not match the content or the archive is corrupt
     * @throws IOException       if the file cannot be opened at all
     */
    static Scan scan(Path jar) throws IOException {
        try (JarFile jf = new JarFile(jar.toFile(), true)) {
            Manifest manifest = jf.getManifest();
            List<JarEntry> entries = new ArrayList<>(Collections.list(jf.entries()));
            Set<String> seenNames = new HashSet<>();
            for (JarEntry entry : entries) {
                String name = entry.getName();
                String key = name.toUpperCase(Locale.ROOT).startsWith("META-INF/")
                        ? name.toUpperCase(Locale.ROOT)
                        : name;
                if (!seenNames.add(key)) {
                    throw new SecurityException("duplicate JAR entry: " + name);
                }
            }
            byte[] buffer = new byte[16 * 1024];
            for (JarEntry entry : entries) {
                if (entry.isDirectory()) {
                    continue;
                }
                try (InputStream in = jf.getInputStream(entry)) {
                    while (in.read(buffer) != -1) {
                        // Reading to EOF is what forces the manifest digest check for this entry.
                    }
                }
            }
            Map<String, List<CodeSigner>> signed = new LinkedHashMap<>();
            List<String> unsigned = new ArrayList<>();
            for (JarEntry entry : entries) {
                if (entry.isDirectory() || isSignatureInfrastructure(entry.getName())) {
                    continue;
                }
                CodeSigner[] signers = entry.getCodeSigners();
                if (signers == null || signers.length == 0) {
                    unsigned.add(entry.getName());
                } else {
                    signed.put(entry.getName(), List.of(signers));
                }
            }
            return new Scan(manifest, signed, unsigned);
        } catch (java.util.zip.ZipException | java.io.EOFException corrupt) {
            throw new SecurityException("corrupt archive: " + corrupt.getMessage(), corrupt);
        }
    }

    /** The manifest and the signature files themselves cannot be covered by a signature. */
    static boolean isSignatureInfrastructure(String name) {
        String n = name.toUpperCase(Locale.ROOT);
        if (n.equals("META-INF/MANIFEST.MF")) {
            return true;
        }
        if (!n.startsWith("META-INF/") || n.indexOf('/', "META-INF/".length()) >= 0) {
            return false;
        }
        return n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC")
                || n.startsWith("META-INF/SIG-");
    }
}
