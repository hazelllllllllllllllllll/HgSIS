package org.hydrogen.spi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.Manifest;

/** Reads {@code META-INF/MANIFEST.MF}, the SHA-256 digest and the signer CN of component JARs. */
public final class ComponentManifestInspector {

    private ComponentManifestInspector() {}

    /** Inspects a JAR. A tampered or unsigned JAR is reported, not rejected. */
    public static ComponentManifest inspect(Path jar) throws IOException {
        return inspect(jar, jar.getFileName().toString());
    }

    static ComponentManifest inspect(Path jar, String displayName) throws IOException {
        String sha256 = sha256Hex(jar);
        Manifest manifest = null;
        ComponentManifest.SignatureStatus status;
        List<String> signers = new ArrayList<>();
        try {
            JarSignatures.Scan scan = JarSignatures.scan(jar);
            manifest = scan.manifest();
            if (scan.signedEntries().isEmpty()) {
                status = ComponentManifest.SignatureStatus.UNSIGNED;
            } else if (!scan.unsignedEntries().isEmpty()) {
                status = ComponentManifest.SignatureStatus.SIGNATURE_INVALID;
            } else {
                status = ComponentManifest.SignatureStatus.SIGNED_VALID;
                signers.addAll(signerCommonNames(scan));
            }
        } catch (SecurityException tampered) {
            status = ComponentManifest.SignatureStatus.SIGNATURE_INVALID;
            manifest = readManifestWithoutVerification(jar);
        }
        Attributes a = manifest == null ? new Attributes() : manifest.getMainAttributes();
        return new ComponentManifest(displayName, a.getValue("Implementation-Title"),
                a.getValue("Implementation-Version"), a.getValue("Git-Commit"), a.getValue("Build-Timestamp"),
                sha256, status, signers);
    }

    /** Inspects the JAR a class was loaded from; empty for classes from a directory or without a code source. */
    public static Optional<ComponentManifest> inspectCodeSourceOf(Class<?> type) {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            return Optional.empty();
        }
        try {
            Path path = Path.of(source.getLocation().toURI());
            if (!Files.isRegularFile(path) || !path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                return Optional.empty();
            }
            return Optional.of(inspect(path));
        } catch (URISyntaxException | IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** Lower-case hex SHA-256 of a file. */
    public static String sha256Hex(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) != -1) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is mandatory on every JVM", e);
        }
    }

    static List<String> signerCommonNames(JarSignatures.Scan scan) {
        Set<String> names = new LinkedHashSet<>();
        scan.signedEntries().values().forEach(signers -> {
            for (CodeSigner signer : signers) {
                List<? extends Certificate> chain = signer.getSignerCertPath().getCertificates();
                if (!chain.isEmpty() && chain.getFirst() instanceof X509Certificate leaf) {
                    names.add(commonName(leaf));
                }
            }
        });
        return List.copyOf(names);
    }

    private static Manifest readManifestWithoutVerification(Path jar) {
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar.toFile(), false)) {
            return jf.getManifest();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The CN of the certificate subject (RFC 2253 escapes decoded), or the whole subject if it has no CN. */
    static String commonName(X509Certificate certificate) {
        String rfc2253 = certificate.getSubjectX500Principal().getName(javax.security.auth.x500.X500Principal.RFC2253);
        for (String rdn : splitUnescaped(rfc2253)) {
            int eq = rdn.indexOf('=');
            if (eq > 0 && rdn.substring(0, eq).strip().equalsIgnoreCase("CN")) {
                return unescape(rdn.substring(eq + 1));
            }
        }
        return rfc2253;
    }

    /** Splits on commas and plus signs that are not backslash-escaped. */
    private static List<String> splitUnescaped(String value) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                current.append(c).append(value.charAt(++i));
            } else if (c == ',' || c == '+') {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    private static String unescape(String value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                char next = value.charAt(i + 1);
                if (i + 2 < value.length() && Character.digit(next, 16) >= 0
                        && Character.digit(value.charAt(i + 2), 16) >= 0) {
                    out.write(Integer.parseInt(value.substring(i + 1, i + 3), 16));
                    i += 2;
                } else {
                    out.writeBytes(String.valueOf(next).getBytes(StandardCharsets.UTF_8));
                    i++;
                }
            } else {
                out.writeBytes(String.valueOf(c).getBytes(StandardCharsets.UTF_8));
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
