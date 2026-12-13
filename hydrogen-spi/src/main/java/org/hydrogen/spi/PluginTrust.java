package org.hydrogen.spi;

import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * What this installation trusts when a plugin JAR is loaded.
 *
 * <ul>
 *   <li><b>Trusted certificates</b> (pinned certificates or a {@link KeyStore} of trusted-certificate entries):
 *       a JAR is accepted when a signer certificate equals a trusted certificate or was issued by one.</li>
 *   <li><b>SHA-256 allowlist</b> of whole-JAR digests: an alternative to signer trust for one exact build. It never
 *       rescues an unsigned, tampered or expired JAR; the JAR must still carry a valid, current signature.</li>
 * </ul>
 */
public final class PluginTrust {

    private final List<X509Certificate> anchors;
    private final Set<String> allowedSha256;
    private final Clock clock;

    private PluginTrust(Builder b) {
        this.anchors = List.copyOf(b.anchors);
        this.allowedSha256 = Set.copyOf(b.allowedSha256);
        this.clock = b.clock;
    }

    public static Builder builder() {
        return new Builder();
    }

    Clock clock() {
        return clock;
    }

    boolean allowlists(String sha256Hex) {
        return allowedSha256.contains(sha256Hex.toLowerCase(Locale.ROOT));
    }

    /** True when the certificate chain contains a trusted certificate or a certificate issued by one. */
    boolean trusts(List<? extends Certificate> chain) {
        for (Certificate c : chain) {
            if (!(c instanceof X509Certificate cert)) {
                continue;
            }
            for (X509Certificate anchor : anchors) {
                if (cert.equals(anchor)) {
                    return true;
                }
                if (cert.getIssuerX500Principal().equals(anchor.getSubjectX500Principal())) {
                    try {
                        cert.verify(anchor.getPublicKey());
                        return true;
                    } catch (Exception notIssuedByThisAnchor) {
                        // keep looking
                    }
                }
            }
        }
        return false;
    }

    /** Builder; with nothing configured, no JAR is trusted. */
    public static final class Builder {
        private final List<X509Certificate> anchors = new ArrayList<>();
        private final Set<String> allowedSha256 = new HashSet<>();
        private Clock clock = Clock.systemUTC();

        public Builder trustCertificate(X509Certificate certificate) {
            anchors.add(Objects.requireNonNull(certificate, "certificate"));
            return this;
        }

        /** Trusts every trusted-certificate entry of {@code store} (key entries are NOT trusted). */
        public Builder trustStore(KeyStore store) {
            try {
                for (String alias : java.util.Collections.list(store.aliases())) {
                    if (store.isCertificateEntry(alias) && store.getCertificate(alias) instanceof X509Certificate x509) {
                        anchors.add(x509);
                    }
                }
            } catch (KeyStoreException e) {
                throw new IllegalArgumentException("trust store is not initialised", e);
            }
            return this;
        }

        /** Allows one exact JAR build by the SHA-256 of the JAR file (hex; case, spaces and colons ignored). */
        public Builder allowSha256(String hex) {
            String normalised = Objects.requireNonNull(hex, "hex").replaceAll("[\\s:]", "").toLowerCase(Locale.ROOT);
            if (!normalised.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("not a SHA-256 hex digest: " + hex);
            }
            allowedSha256.add(normalised);
            return this;
        }

        /** Clock used for certificate validity; injectable for tests. */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public PluginTrust build() {
            return new PluginTrust(this);
        }
    }
}
