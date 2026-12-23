package org.hydrogen.domain.auth.saml;

import java.io.StringReader;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.hydrogen.domain.auth.saml.SamlIdpModels.ParsedIdpMetadata;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpRuntimeConfig;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpView;
import org.hydrogen.domain.auth.saml.SamlIdpModels.SaveSamlIdpRequest;
import org.hydrogen.domain.auth.saml.SamlIdpRepository.SamlIdpWrite;
import org.hydrogen.domain.auth.saml.SamlIdpRepository.StoredSamlIdpRow;
import org.hydrogen.domain.auth.saml.SamlSpKeystoreService.GeneratedSpKeypair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * District administration and runtime loader service for multi-tenant SAML 2.0 Service Provider
 * identity provider configurations ({@code dbo.saml_identity_providers}, {@code V084}).
 *
 * <p>Handles RBAC checks ({@code security.saml_manage} / {@code security.sso_providers_manage}),
 * XXE-hardened SAML 2.0 IdP metadata XML parsing, automatic RSA-2048 SP keypair generation and rotation
 * sealed via {@link SamlSpKeystoreService}, and tenant-isolated runtime resolution.
 */
@Service
public class SamlIdpConfigService {

    private static final Logger log = LoggerFactory.getLogger(SamlIdpConfigService.class);

    private static final String SAML_MD_NS = "urn:oasis:names:tc:SAML:2.0:metadata";
    private static final String XML_DSIG_NS = "http://www.w3.org/2000/09/xmldsig#";
    private static final String BINDING_HTTP_REDIRECT = "urn:oasis:names:tc:SAML:2.0:bindings:HTTP-Redirect";
    private static final String BINDING_HTTP_POST = "urn:oasis:names:tc:SAML:2.0:bindings:HTTP-POST";
    private static final String REGISTRATION_ID_PREFIX = "saml-";
    private static final String FALLBACK_HOST_SUFFIX = ".hydrogen.local";
    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final int MAX_METADATA_XML_CHARS = 512 * 1024;

    private final SamlIdpRepository repository;
    private final SamlSpKeystoreService keystore;

    @Autowired
    public SamlIdpConfigService(SamlIdpRepository repository, SamlSpKeystoreService keystore) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.keystore = Objects.requireNonNull(keystore, "keystore");
    }

    /**
     * Returns {@code true} when {@code actorUserId} is an active user holding an active, non-ended role with
     * {@code security.saml_manage}, {@code security.sso_providers_manage}, {@code district.settings}, or
     * {@code roles.edit}.
     */
    public boolean canManageSaml(DataSource ds, long actorUserId) {
        Objects.requireNonNull(ds, "ds");
        if (actorUserId <= 0) {
            return false;
        }
        try {
            Long count = JdbcClient.create(ds).sql("""
                            SELECT COUNT(*)
                            FROM dbo.user_role_assignments AS ura
                            JOIN dbo.role_permissions AS rp ON rp.role_id = ura.role_id
                            JOIN dbo.users AS u ON u.id = ura.user_id
                            WHERE ura.user_id = ?
                              AND ura.active = 1
                              AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                              AND u.status = N'active'
                              AND rp.permission_key COLLATE DATABASE_DEFAULT IN (
                                  N'security.saml_manage',
                                  N'security.sso_providers_manage',
                                  N'district.settings',
                                  N'roles.edit'
                              )
                            """)
                    .param(actorUserId)
                    .query(Long.class)
                    .single();
            return count != null && count > 0;
        } catch (DataAccessException ex) {
            log.debug("SAML permission lookup failed for user {}: {}", actorUserId, ex.getMessage());
            return false;
        }
    }

    /** Returns all SAML 2.0 identity providers configured in the district (enabled and disabled). */
    public List<SamlIdpView> listProviders(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return repository.listAll(ds).stream()
                .map(SamlIdpConfigService::toView)
                .toList();
    }

    /** Returns only enabled SAML 2.0 identity providers for the district sign-in page. */
    public List<SamlIdpView> listEnabledProviders(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        return repository.listEnabled(ds).stream()
                .map(SamlIdpConfigService::toView)
                .toList();
    }

    /** Looks up a single SAML 2.0 provider by numeric row id (enabled or disabled) for admin editing. */
    public Optional<SamlIdpView> findProvider(DataSource ds, long providerId) {
        Objects.requireNonNull(ds, "ds");
        return repository.findById(ds, providerId).map(SamlIdpConfigService::toView);
    }

    /**
     * Loads an enabled SAML 2.0 provider and unseals its SP private key in memory for Spring Security's
     * {@code RelyingPartyRegistrationRepository}. Accepts either {@code saml-{id}} or {@code registrationSlug}.
     */
    public Optional<SamlIdpRuntimeConfig> loadRuntimeByRegistrationId(
            DataSource ds,
            String districtSlug,
            String registrationId,
            String publicBaseUrl) {
        Objects.requireNonNull(ds, "ds");
        if (isBlank(districtSlug) || isBlank(registrationId)) {
            return Optional.empty();
        }
        String trimmedReg = registrationId.trim();
        Optional<StoredSamlIdpRow> found = Optional.empty();

        Long parsedId = parseRegistrationId(trimmedReg);
        if (parsedId != null) {
            found = repository.findEnabledById(ds, parsedId);
        }
        if (found.isEmpty()) {
            found = repository.findEnabledBySlug(ds, trimmedReg.toLowerCase(Locale.ROOT));
        }
        if (found.isEmpty()) {
            return Optional.empty();
        }

        StoredSamlIdpRow row = found.get();
        String privateKeyPem = keystore.unsealPrivateKey(
                districtSlug.trim(), row.registrationSlug(), row.spPrivateKeyCiphertext());
        SamlIdpView view = toRuntimeView(row, districtSlug.trim(), publicBaseUrl);
        return Optional.of(new SamlIdpRuntimeConfig(view, privateKeyPem));
    }

    /**
     * Creates or updates a district SAML 2.0 identity provider.
     *
     * <p>When {@code req.idpMetadataXml()} is provided, it is parsed with an XXE-hardened DOM parser to extract
     * {@code idpEntityId}, {@code idpSsoUrl}, {@code idpX509CertPem}, and optional {@code nameIdFormat} (any
     * explicitly supplied request fields override the XML values). On insert, generates a fresh RSA-2048
     * self-signed SP certificate and seals the private key via {@link SamlSpKeystoreService}.
     */
    public SamlIdpView saveProvider(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            SaveSamlIdpRequest req,
            String publicBaseUrl) {
        Objects.requireNonNull(ds, "ds");
        Objects.requireNonNull(req, "req");
        if (isBlank(districtSlug)) {
            throw new IllegalArgumentException("District slug is required.");
        }
        String cleanDistrictSlug = districtSlug.trim();
        requireManageSaml(ds, actorUserId);

        StoredSamlIdpRow existing = null;
        if (req.id() != null && req.id() > 0) {
            existing = repository.findById(ds, req.id())
                    .orElseThrow(() -> new IllegalArgumentException("SAML identity provider not found."));
        }

        String metadataXml = trimToNull(req.idpMetadataXml());
        ParsedIdpMetadata parsed = null;
        if (metadataXml != null) {
            parsed = parseIdpMetadataXml(metadataXml);
        }

        String displayName = trimToNull(req.displayName());
        if (displayName == null) {
            throw new IllegalArgumentException("Display name is required.");
        }
        if (displayName.length() > 100) {
            throw new IllegalArgumentException("Display name must be 100 characters or fewer.");
        }

        String registrationSlug = resolveRegistrationSlug(req.registrationSlug(), displayName, existing);

        String idpEntityId = firstNonBlank(
                trimToNull(req.idpEntityId()),
                parsed != null ? parsed.idpEntityId() : null,
                existing != null ? existing.idpEntityId() : null);
        if (idpEntityId == null) {
            throw new IllegalArgumentException("IdP Entity ID is required (enter it or upload IdP metadata XML).");
        }
        idpEntityId = validateEntityId(idpEntityId, "IdP Entity ID", 400);

        String idpSsoUrl = firstNonBlank(
                trimToNull(req.idpSsoUrl()),
                parsed != null ? parsed.idpSsoUrl() : null,
                existing != null ? existing.idpSsoUrl() : null);
        idpSsoUrl = validateSsoUrl(idpSsoUrl, "IdP SSO URL", 500);

        String rawCert = firstNonBlank(
                trimToNull(req.idpX509CertPem()),
                parsed != null ? parsed.idpX509CertPem() : null,
                existing != null ? existing.idpX509CertPem() : null);
        String idpX509CertPem = keystore.normalizeAndValidateX509CertPem(rawCert);

        String effectiveMetadataXml = metadataXml != null
                ? metadataXml
                : (existing != null ? existing.idpMetadataXml() : null);

        String nameIdFormat = firstNonBlank(
                trimToNull(req.nameIdFormat()),
                parsed != null ? parsed.nameIdFormat() : null,
                existing != null ? existing.nameIdFormat() : null,
                SamlIdpModels.DEFAULT_NAME_ID_FORMAT);
        if (nameIdFormat.length() > 200) {
            throw new IllegalArgumentException("NameID format must be 200 characters or fewer.");
        }

        String emailAttr = trimToNull(req.emailAttributeName());
        if (emailAttr != null && emailAttr.length() > 200) {
            throw new IllegalArgumentException("Email attribute name must be 200 characters or fewer.");
        }

        String sisIdAttr = trimToNull(req.sisIdAttributeName());
        if (sisIdAttr != null && sisIdAttr.length() > 200) {
            throw new IllegalArgumentException("SIS ID attribute name must be 200 characters or fewer.");
        }

        String normalizedDomains = normalizeDomainList(req.allowedEmailDomainsCsv());
        if (normalizedDomains != null && normalizedDomains.length() > 1000) {
            throw new IllegalArgumentException("Allowed email domains must be 1000 characters or fewer.");
        }

        String spEntityId = buildSpEntityId(cleanDistrictSlug, registrationSlug, publicBaseUrl);
        String spX509CertPem;
        byte[] spPrivateKeyCiphertext;
        String spKeyFingerprintSha256;

        if (existing == null) {
            GeneratedSpKeypair generated = keystore.generateSpKeypair(cleanDistrictSlug, registrationSlug, spEntityId);
            spX509CertPem = generated.spX509CertPem();
            spPrivateKeyCiphertext = generated.spPrivateKeyCiphertext();
            spKeyFingerprintSha256 = generated.spKeyFingerprintSha256();
        } else {
            spX509CertPem = existing.spX509CertPem();
            spKeyFingerprintSha256 = existing.spKeyFingerprintSha256();
            if (existing.registrationSlug().equals(registrationSlug)) {
                spPrivateKeyCiphertext = existing.spPrivateKeyCiphertext();
            } else {
                // Re-seal existing private key under the new registrationSlug AAD context.
                String unsealed = keystore.unsealPrivateKey(
                        cleanDistrictSlug, existing.registrationSlug(), existing.spPrivateKeyCiphertext());
                spPrivateKeyCiphertext = keystore.sealPrivateKey(cleanDistrictSlug, registrationSlug, unsealed);
            }
            if (isBlank(publicBaseUrl) && !isBlank(existing.spEntityId())) {
                spEntityId = existing.spEntityId();
            }
        }

        SamlIdpWrite write = new SamlIdpWrite(
                registrationSlug,
                displayName,
                idpEntityId,
                idpSsoUrl,
                effectiveMetadataXml,
                idpX509CertPem,
                spEntityId,
                spX509CertPem,
                spPrivateKeyCiphertext,
                spKeyFingerprintSha256,
                nameIdFormat,
                emailAttr,
                sisIdAttr,
                req.wantAssertionsSigned(),
                req.requireSignedResponses(),
                req.allowStudentPortalSso(),
                normalizedDomains,
                req.enabled());

        long savedId;
        try {
            if (existing == null) {
                savedId = repository.insert(ds, actorUserId, write);
            } else {
                repository.update(ds, actorUserId, existing.id(), write);
                savedId = existing.id();
            }
        } catch (DuplicateKeyException dup) {
            throw new IllegalArgumentException(
                    "A SAML identity provider with registration slug '" + registrationSlug + "' already exists.", dup);
        }

        return repository.findById(ds, savedId)
                .map(SamlIdpConfigService::toView)
                .orElseThrow(() -> new IllegalStateException("Saved SAML identity provider could not be reloaded."));
    }

    /** Generates and persists a fresh RSA-2048 SP certificate and sealed private key for an existing provider. */
    public SamlIdpView rotateSpKeypair(
            DataSource ds,
            String districtSlug,
            long actorUserId,
            long providerId,
            String publicBaseUrl) {
        Objects.requireNonNull(ds, "ds");
        if (isBlank(districtSlug)) {
            throw new IllegalArgumentException("District slug is required.");
        }
        String cleanDistrictSlug = districtSlug.trim();
        requireManageSaml(ds, actorUserId);

        StoredSamlIdpRow existing = repository.findById(ds, providerId)
                .orElseThrow(() -> new IllegalArgumentException("SAML identity provider not found."));

        String spEntityId = !isBlank(existing.spEntityId())
                ? existing.spEntityId()
                : buildSpEntityId(cleanDistrictSlug, existing.registrationSlug(), publicBaseUrl);

        GeneratedSpKeypair rotated = keystore.generateSpKeypair(
                cleanDistrictSlug, existing.registrationSlug(), spEntityId);

        if (!repository.updateSpKeypair(
                ds,
                actorUserId,
                providerId,
                spEntityId,
                rotated.spX509CertPem(),
                rotated.spPrivateKeyCiphertext(),
                rotated.spKeyFingerprintSha256())) {
            throw new IllegalArgumentException("SAML identity provider not found.");
        }

        return repository.findById(ds, providerId)
                .map(SamlIdpConfigService::toView)
                .orElseThrow(() -> new IllegalStateException("Rotated SAML identity provider could not be reloaded."));
    }

    /** Enables or disables a configured SAML 2.0 identity provider. */
    public void setEnabled(DataSource ds, long actorUserId, long providerId, boolean enabled) {
        Objects.requireNonNull(ds, "ds");
        requireManageSaml(ds, actorUserId);
        if (!repository.setEnabled(ds, actorUserId, providerId, enabled)) {
            throw new IllegalArgumentException("SAML identity provider not found.");
        }
    }

    /**
     * Parses a SAML 2.0 IdP metadata XML document using an XXE-hardened DOM parser ({@code disallow-doctype-decl}
     * enabled, external DTDs and entities disabled).
     */
    public ParsedIdpMetadata parseIdpMetadataXml(String xml) {
        if (xml == null || xml.isBlank()) {
            throw new IllegalArgumentException("IdP metadata XML is empty.");
        }
        if (xml.length() > MAX_METADATA_XML_CHARS) {
            throw new IllegalArgumentException("IdP metadata XML exceeds maximum allowed size (512 KiB).");
        }
        Document doc;
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

            DocumentBuilder builder = dbf.newDocumentBuilder();
            doc = builder.parse(new InputSource(new StringReader(xml)));
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid or unsafe SAML IdP metadata XML: " + ex.getMessage(), ex);
        }

        Element entityDescriptor = findEntityDescriptor(doc);
        if (entityDescriptor == null) {
            throw new IllegalArgumentException("SAML IdP metadata XML is missing an EntityDescriptor element.");
        }
        String entityId = trimToNull(entityDescriptor.getAttribute("entityID"));
        if (entityId == null) {
            throw new IllegalArgumentException("SAML IdP metadata EntityDescriptor is missing the entityID attribute.");
        }

        Element idpDescriptor = firstElementByNsOrLocal(entityDescriptor, SAML_MD_NS, "IDPSSODescriptor");
        if (idpDescriptor == null) {
            throw new IllegalArgumentException("SAML IdP metadata XML is missing an IDPSSODescriptor element.");
        }

        String ssoUrl = extractSingleSignOnUrl(idpDescriptor);
        if (ssoUrl == null) {
            throw new IllegalArgumentException(
                    "SAML IdP metadata IDPSSODescriptor is missing a SingleSignOnService Location.");
        }

        String rawCert = extractSigningCertificate(idpDescriptor);
        if (rawCert == null) {
            throw new IllegalArgumentException(
                    "SAML IdP metadata IDPSSODescriptor is missing a signing X509Certificate.");
        }
        String certPem = keystore.normalizeAndValidateX509CertPem(rawCert);

        String nameIdFormat = null;
        Element nameIdEl = firstElementByNsOrLocal(idpDescriptor, SAML_MD_NS, "NameIDFormat");
        if (nameIdEl != null) {
            nameIdFormat = trimToNull(nameIdEl.getTextContent());
        }

        return new ParsedIdpMetadata(entityId, ssoUrl, certPem, nameIdFormat);
    }

    // ---- Private Helpers -------------------------------------------------------------------------------

    private void requireManageSaml(DataSource ds, long actorUserId) {
        if (actorUserId <= 0 || !canManageSaml(ds, actorUserId)) {
            throw new SecurityException("Missing required permission: " + SamlIdpModels.PERM_SAML_MANAGE);
        }
    }

    private static Element findEntityDescriptor(Document doc) {
        Element root = doc.getDocumentElement();
        if (root != null && "EntityDescriptor".equals(root.getLocalName())) {
            return root;
        }
        NodeList list = doc.getElementsByTagNameNS(SAML_MD_NS, "EntityDescriptor");
        if (list.getLength() > 0 && list.item(0) instanceof Element el) {
            return el;
        }
        NodeList any = doc.getElementsByTagNameNS("*", "EntityDescriptor");
        if (any.getLength() > 0 && any.item(0) instanceof Element el) {
            return el;
        }
        return null;
    }

    private static Element firstElementByNsOrLocal(Element parent, String ns, String localName) {
        NodeList nsNodes = parent.getElementsByTagNameNS(ns, localName);
        if (nsNodes.getLength() > 0 && nsNodes.item(0) instanceof Element el) {
            return el;
        }
        NodeList anyNodes = parent.getElementsByTagNameNS("*", localName);
        if (anyNodes.getLength() > 0 && anyNodes.item(0) instanceof Element el) {
            return el;
        }
        return null;
    }

    private static String extractSingleSignOnUrl(Element idpDescriptor) {
        NodeList services = idpDescriptor.getElementsByTagNameNS(SAML_MD_NS, "SingleSignOnService");
        if (services.getLength() == 0) {
            services = idpDescriptor.getElementsByTagNameNS("*", "SingleSignOnService");
        }
        String redirectUrl = null;
        String postUrl = null;
        String fallbackUrl = null;
        for (int i = 0; i < services.getLength(); i++) {
            if (!(services.item(i) instanceof Element el)) {
                continue;
            }
            String location = trimToNull(el.getAttribute("Location"));
            if (location == null) {
                continue;
            }
            String binding = trimToNull(el.getAttribute("Binding"));
            if (BINDING_HTTP_REDIRECT.equals(binding) && redirectUrl == null) {
                redirectUrl = location;
            } else if (BINDING_HTTP_POST.equals(binding) && postUrl == null) {
                postUrl = location;
            } else if (fallbackUrl == null) {
                fallbackUrl = location;
            }
        }
        return firstNonBlank(redirectUrl, postUrl, fallbackUrl);
    }

    private static String extractSigningCertificate(Element idpDescriptor) {
        NodeList descriptors = idpDescriptor.getElementsByTagNameNS(SAML_MD_NS, "KeyDescriptor");
        if (descriptors.getLength() == 0) {
            descriptors = idpDescriptor.getElementsByTagNameNS("*", "KeyDescriptor");
        }
        String explicitSigning = null;
        String unspecifiedUse = null;
        for (int i = 0; i < descriptors.getLength(); i++) {
            if (!(descriptors.item(i) instanceof Element kd)) {
                continue;
            }
            String use = trimToNull(kd.getAttribute("use"));
            if ("encryption".equalsIgnoreCase(use)) {
                continue;
            }
            Element certEl = firstElementByNsOrLocal(kd, XML_DSIG_NS, "X509Certificate");
            if (certEl == null) {
                continue;
            }
            String text = trimToNull(certEl.getTextContent());
            if (text == null) {
                continue;
            }
            if ("signing".equalsIgnoreCase(use) && explicitSigning == null) {
                explicitSigning = text;
            } else if (use == null && unspecifiedUse == null) {
                unspecifiedUse = text;
            }
        }
        return firstNonBlank(explicitSigning, unspecifiedUse);
    }

    private static String resolveRegistrationSlug(
            String requestedSlug, String displayName, StoredSamlIdpRow existing) {
        String candidate = trimToNull(requestedSlug);
        if (candidate == null && existing != null) {
            candidate = existing.registrationSlug();
        }
        if (candidate == null) {
            candidate = slugify(displayName);
        }
        String normalized = candidate.toLowerCase(Locale.ROOT);
        if (!SLUG_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                    "Registration slug must be 1-64 lowercase letters, digits, hyphens, or underscores, starting with a letter or digit.");
        }
        return normalized;
    }

    private static String slugify(String text) {
        String lower = text.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (lower.isEmpty()) {
            return "idp";
        }
        return lower.length() > 64 ? lower.substring(0, 64) : lower;
    }

    private static String buildSpEntityId(String districtSlug, String registrationSlug, String publicBaseUrl) {
        String base = normalizePublicBaseUrl(publicBaseUrl, districtSlug);
        String entityId = base + "/saml2/service-provider-metadata/" + registrationSlug;
        if (entityId.length() > 400) {
            throw new IllegalArgumentException("Computed SP Entity ID exceeds 400 characters.");
        }
        return entityId;
    }

    private static String normalizePublicBaseUrl(String publicBaseUrl, String districtSlug) {
        String trimmed = trimToNull(publicBaseUrl);
        if (trimmed == null) {
            return "https://" + districtSlug + FALLBACK_HOST_SUFFIX;
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return validateSsoUrl(trimmed, "Public base URL", 300);
    }

    private static String validateEntityId(String raw, String fieldName, int maxLength) {
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(fieldName + " must be " + maxLength + " characters or fewer.");
        }
        try {
            URI uri = URI.create(trimmed);
            if (uri.getScheme() == null || uri.getScheme().isBlank()) {
                throw new IllegalArgumentException(fieldName + " must be a valid URI (for example https://... or urn:...).");
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(fieldName + " must be a valid URI.", ex);
        }
        return trimmed;
    }

    private static String validateSsoUrl(String raw, String fieldName, int maxLength) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(fieldName + " is required.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(fieldName + " must be " + maxLength + " characters or fewer.");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(fieldName + " is not a valid URL.", ex);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isBlank() || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(fieldName + " must include a valid host with no embedded credentials.");
        }
        boolean isLoopback = "127.0.0.1".equals(host) || "localhost".equals(host);
        if (!"https".equals(scheme) && !("http".equals(scheme) && isLoopback)) {
            throw new IllegalArgumentException(fieldName + " must use https://.");
        }
        return trimmed;
    }

    private static String normalizeDomainList(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        List<String> domains = new ArrayList<>();
        for (String token : raw.split("[,\\s]+")) {
            String cleaned = token.trim().toLowerCase(Locale.ROOT);
            if (cleaned.startsWith("@")) {
                cleaned = cleaned.substring(1);
            }
            if (!cleaned.isEmpty() && !domains.contains(cleaned)) {
                domains.add(cleaned);
            }
        }
        return domains.isEmpty() ? null : String.join(",", domains);
    }

    private static Long parseRegistrationId(String registrationId) {
        String lower = registrationId.toLowerCase(Locale.ROOT);
        if (!lower.startsWith(REGISTRATION_ID_PREFIX)
                || registrationId.length() > REGISTRATION_ID_PREFIX.length() + 18) {
            return null;
        }
        try {
            long id = Long.parseLong(registrationId.substring(REGISTRATION_ID_PREFIX.length()));
            return id > 0 ? id : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static SamlIdpView toView(StoredSamlIdpRow row) {
        return new SamlIdpView(
                row.id(),
                row.registrationSlug(),
                row.displayName(),
                row.idpEntityId(),
                row.idpSsoUrl(),
                row.idpX509CertPem(),
                row.spEntityId(),
                row.spX509CertPem(),
                row.spKeyFingerprintSha256(),
                row.nameIdFormat(),
                row.emailAttributeName(),
                row.sisIdAttributeName(),
                row.wantAssertionsSigned(),
                row.requireSignedResponses(),
                row.allowStudentPortalSso(),
                row.allowedEmailDomains(),
                row.enabled(),
                row.updatedAt());
    }

    private static SamlIdpView toRuntimeView(StoredSamlIdpRow row, String districtSlug, String publicBaseUrl) {
        String spEntityId = row.spEntityId();
        if (!isBlank(publicBaseUrl)
                && spEntityId != null
                && spEntityId.startsWith("https://" + districtSlug + FALLBACK_HOST_SUFFIX + "/")) {
            spEntityId = buildSpEntityId(districtSlug, row.registrationSlug(), publicBaseUrl);
        }
        return new SamlIdpView(
                row.id(),
                row.registrationSlug(),
                row.displayName(),
                row.idpEntityId(),
                row.idpSsoUrl(),
                row.idpX509CertPem(),
                spEntityId,
                row.spX509CertPem(),
                row.spKeyFingerprintSha256(),
                row.nameIdFormat(),
                row.emailAttributeName(),
                row.sisIdAttributeName(),
                row.wantAssertionsSigned(),
                row.requireSignedResponses(),
                row.allowStudentPortalSso(),
                row.allowedEmailDomains(),
                row.enabled(),
                row.updatedAt());
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
