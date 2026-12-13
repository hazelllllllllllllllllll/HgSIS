package org.hydrogen.spi;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.stream.Stream;
import org.hydrogen.spi.PluginSecurityException.Reason;

/**
 * Loads external plugin JARs with {@link URLClassLoader} + {@link java.util.ServiceLoader}, verifying each JAR
 * <b>fail-closed before any of its classes is loaded</b>:
 *
 * <ol>
 *   <li>the JAR is copied to a private directory and everything below is done to that copy, so replacing the file in
 *       {@code plugins/} afterwards cannot swap in different bytes (and the original is never locked);</li>
 *   <li>every entry is read through {@code JarFile(file, verify=true)}, forcing the JDK to check each digest;</li>
 *   <li>every non-signature entry must be covered by a signature (an entry appended after signing is refused);</li>
 *   <li>every signer certificate must be currently valid (injectable {@link java.time.Clock});</li>
 *   <li>a signer must be trusted by {@link PluginTrust} (pinned certificate / trust store), or the exact JAR
 *       digest must be on the SHA-256 allowlist.</li>
 * </ol>
 *
 * With several JARs the load is all-or-nothing: if any JAR is refused, none is loaded.
 */
public final class SignedPluginLoader {

    private static final System.Logger AUDIT = System.getLogger("org.hydrogen.spi.plugins");

    private final PluginTrust trust;
    private final ClassLoader parent;

    /** Plugins see the SPI through this loader's own class loader. */
    public SignedPluginLoader(PluginTrust trust) {
        this(trust, SignedPluginLoader.class.getClassLoader());
    }

    public SignedPluginLoader(PluginTrust trust, ClassLoader parent) {
        this.trust = Objects.requireNonNull(trust, "trust");
        this.parent = parent;
    }

    /** Loads every {@code *.jar} directly inside {@code directory}; a missing directory yields no plugins. */
    public LoadedPlugins loadAll(Path directory) {
        if (!Files.isDirectory(directory)) {
            return new LoadedPlugins(List.of());
        }
        List<Path> jars;
        try (Stream<Path> files = Files.list(directory)) {
            jars = files.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .toList();
        } catch (IOException e) {
            throw new PluginSecurityException(directory, Reason.UNREADABLE, "cannot list plugin directory", e);
        }
        return load(jars.toArray(Path[]::new));
    }

    /** Verifies and loads the given JARs (all or none). */
    public LoadedPlugins load(Path... jars) {
        List<LoadedPlugins.Loaded> loaded = new ArrayList<>();
        try {
            for (Path jar : jars) {
                loaded.add(verifyAndOpen(jar));
            }
        } catch (RuntimeException | Error refused) {
            loaded.forEach(l -> {
                closeQuietly(l.loader());
                LoadedPlugins.deleteCopy(l.privateCopy());
            });
            throw refused;
        }
        return new LoadedPlugins(loaded);
    }

    private LoadedPlugins.Loaded verifyAndOpen(Path original) {
        Path copy = null;
        try {
            copy = privateCopy(original);
            PluginDescriptor descriptor = verify(original, copy);
            URLClassLoader loader = new URLClassLoader(
                    "hydrogen-plugin-" + descriptor.fileName(), new URL[] {copy.toUri().toURL()}, parent);
            AUDIT.log(System.Logger.Level.INFO, "Loaded plugin {0} sha256={1} signer={2} trust={3}",
                    descriptor.fileName(), descriptor.sha256(), descriptor.signerCommonNames(), descriptor.trustedBy());
            return new LoadedPlugins.Loaded(descriptor, loader, copy);
        } catch (PluginSecurityException refused) {
            AUDIT.log(System.Logger.Level.WARNING, refused.getMessage());
            if (copy != null) {
                LoadedPlugins.deleteCopy(copy);
            }
            throw refused;
        } catch (MalformedURLException | RuntimeException e) {
            if (copy != null) {
                LoadedPlugins.deleteCopy(copy);
            }
            throw new PluginSecurityException(original, Reason.UNREADABLE, String.valueOf(e.getMessage()), e);
        }
    }

    private static Path privateCopy(Path original) {
        if (!Files.isReadable(original) || !Files.isRegularFile(original)) {
            throw new PluginSecurityException(original, Reason.UNREADABLE, "not a readable file");
        }
        try {
            Path dir = Files.createTempDirectory("hydrogen-plugin-");
            Path copy = dir.resolve(original.getFileName().toString());
            Files.copy(original, copy);
            return copy;
        } catch (IOException e) {
            throw new PluginSecurityException(original, Reason.UNREADABLE, "cannot copy for verification", e);
        }
    }

    private PluginDescriptor verify(Path original, Path copy) {
        String fileName = original.getFileName().toString();
        String sha256;
        JarSignatures.Scan scan;
        try {
            sha256 = ComponentManifestInspector.sha256Hex(copy);
            scan = JarSignatures.scan(copy);
        } catch (SecurityException tampered) {
            throw new PluginSecurityException(original, Reason.TAMPERED,
                    "signature or content check failed (" + tampered.getMessage() + ")", tampered);
        } catch (IOException unreadable) {
            throw new PluginSecurityException(original, Reason.TAMPERED,
                    "archive is corrupt (" + unreadable.getMessage() + ")", unreadable);
        }

        if (scan.manifest() != null) {
            String classPath = scan.manifest().getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
            if (classPath != null && !classPath.isBlank()) {
                throw new PluginSecurityException(original, Reason.TAMPERED,
                        "manifest Class-Path attribute is forbidden in plugin JARs (would load unverified JARs)");
            }
        }
        if (!scan.unsignedEntries().isEmpty()) {
            throw new PluginSecurityException(original, Reason.UNSIGNED,
                    "entry not covered by a signature: " + scan.unsignedEntries().getFirst());
        }
        if (scan.signedEntries().isEmpty()) {
            throw new PluginSecurityException(original, Reason.UNSIGNED, "jar contains no signed entries");
        }

        checkValidity(original, scan);

        // When both trusted certificates and a SHA-256 allowlist are configured, require BOTH (AND),
        // never silent OR. Also require at least one single trusted signer to cover EVERY entry so
        // entries from two different trusted signers cannot be spliced into a Franken-JAR.
        boolean requireSigner = trust.hasAnchors() || !trust.hasSha256Allowlist();
        boolean requireAllowlist = trust.hasSha256Allowlist();

        if (requireAllowlist && !trust.allowlists(sha256)) {
            throw new PluginSecurityException(original, Reason.UNTRUSTED_SIGNER,
                    "jar digest is not on the SHA-256 allowlist; sha256=" + sha256);
        }
        if (requireSigner) {
            Set<CodeSigner> commonTrustedSigners = null;
            for (var entry : scan.signedEntries().entrySet()) {
                Set<CodeSigner> entryTrusted = new LinkedHashSet<>();
                for (CodeSigner signer : entry.getValue()) {
                    if (trust.trusts(signer.getSignerCertPath().getCertificates())) {
                        entryTrusted.add(signer);
                    }
                }
                if (entryTrusted.isEmpty()) {
                    throw new PluginSecurityException(original, Reason.UNTRUSTED_SIGNER,
                            "entry " + entry.getKey() + " is not signed by a trusted certificate (signer: "
                                    + describeSigners(entry.getValue()) + "); sha256=" + sha256);
                }
                if (commonTrustedSigners == null) {
                    commonTrustedSigners = entryTrusted;
                } else {
                    commonTrustedSigners.retainAll(entryTrusted);
                    if (commonTrustedSigners.isEmpty()) {
                        throw new PluginSecurityException(original, Reason.UNTRUSTED_SIGNER,
                                "no single trusted signer covers every entry (mixed signers at " + entry.getKey()
                                        + "); sha256=" + sha256);
                    }
                }
            }
        }

        PluginDescriptor.TrustBasis trustBasis =
                requireSigner ? PluginDescriptor.TrustBasis.TRUSTED_SIGNER : PluginDescriptor.TrustBasis.SHA256_ALLOWLIST;

        ComponentManifest manifest;
        try {
            manifest = ComponentManifestInspector.inspect(copy, fileName);
        } catch (IOException e) {
            throw new PluginSecurityException(original, Reason.UNREADABLE, "cannot read manifest", e);
        }
        return new PluginDescriptor(original, fileName, sha256, ComponentManifestInspector.signerCommonNames(scan),
                trustBasis, manifest);
    }

    private void checkValidity(Path original, JarSignatures.Scan scan) {
        Date now = Date.from(trust.clock().instant());
        for (List<CodeSigner> signers : scan.signedEntries().values()) {
            for (CodeSigner signer : signers) {
                for (var cert : signer.getSignerCertPath().getCertificates()) {
                    if (cert instanceof X509Certificate x509) {
                        try {
                            x509.checkValidity(now);
                        } catch (CertificateExpiredException e) {
                            throw new PluginSecurityException(original, Reason.EXPIRED_CERTIFICATE,
                                    "certificate '" + x509.getSubjectX500Principal().getName() + "' expired "
                                            + x509.getNotAfter().toInstant(), e);
                        } catch (CertificateNotYetValidException e) {
                            throw new PluginSecurityException(original, Reason.EXPIRED_CERTIFICATE,
                                    "certificate '" + x509.getSubjectX500Principal().getName() + "' is not valid before "
                                            + x509.getNotBefore().toInstant(), e);
                        }
                    }
                }
            }
        }
    }

    private static String describeSigners(List<CodeSigner> signers) {
        return signers.stream()
                .map(s -> s.getSignerCertPath().getCertificates().getFirst() instanceof X509Certificate x
                        ? ComponentManifestInspector.commonName(x) : "?")
                .toList().toString();
    }

    private static void closeQuietly(URLClassLoader loader) {
        try {
            loader.close();
        } catch (IOException ignored) {
            // nothing else to do
        }
    }
}
