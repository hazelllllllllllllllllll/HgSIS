package org.hydrogen.spi;

import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXCertPathValidatorResult;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Date;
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
 *       a JAR is accepted when its signer's leaf certificate equals a trusted certificate or chains to one through a
 *       cryptographically validated PKIX path (see {@code trusts}).</li>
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

    boolean hasAnchors() {
        return !anchors.isEmpty();
    }

    boolean hasSha256Allowlist() {
        return !allowedSha256.isEmpty();
    }

    /**
     * True when the signer's LEAF certificate is trusted. The chain inside a JAR signature block is attacker-supplied
     * and the JDK links it by issuer/subject name only, so a chain member that equals a trusted certificate proves
     * nothing. The leaf is trusted only if it IS a trusted certificate, or if a PKIX path validated from the leaf
     * (signatures, validity at this trust's clock, basic constraints; revocation is not checked) ends at a trusted
     * certificate used as the trust anchor.
     */
    boolean trusts(List<? extends Certificate> chain) {
        if (chain.isEmpty() || anchors.isEmpty() || !(chain.getFirst() instanceof X509Certificate leaf)) {
            return false;
        }
        if (anchors.contains(leaf)) {
            try {
                leaf.checkValidity(Date.from(clock.instant()));
                return true;
            } catch (GeneralSecurityException expiredOrNotYetValid) {
                return false;
            }
        }
        // The path handed to PKIX runs from the leaf up to, but excluding, the first certificate that is itself an anchor.
        List<X509Certificate> path = new ArrayList<>();
        for (Certificate c : chain) {
            if (!(c instanceof X509Certificate x509)) {
                return false;
            }
            if (anchors.contains(x509)) {
                break;
            }
            path.add(x509);
        }
        try {
            Set<TrustAnchor> trustAnchors = new HashSet<>();
            anchors.forEach(a -> trustAnchors.add(new TrustAnchor(a, null)));
            PKIXParameters parameters = new PKIXParameters(trustAnchors);
            parameters.setRevocationEnabled(false);
            parameters.setDate(Date.from(clock.instant()));
            CertPath certPath = CertificateFactory.getInstance("X.509").generateCertPath(path);
            PKIXCertPathValidatorResult result =
                    (PKIXCertPathValidatorResult) CertPathValidator.getInstance("PKIX").validate(certPath, parameters);
            // PKIX does not check the validity period of the trust anchor itself.
            result.getTrustAnchor().getTrustedCert().checkValidity(parameters.getDate());
            return true;
        } catch (GeneralSecurityException | RuntimeException notTrusted) {
            return false;
        }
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
