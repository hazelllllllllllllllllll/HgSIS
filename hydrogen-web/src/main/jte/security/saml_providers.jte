@import java.util.List
@import org.hydrogen.domain.auth.saml.SamlIdpModels
@import org.hydrogen.domain.auth.saml.SamlIdpModels.SamlIdpView
@import org.hydrogen.web.security.saml.DistrictSamlController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param List<SamlIdpView> providers
@param String baseUrl
@param String notice = null
@param String errorMessage = null
@param SamlIdpView editProvider = null
!{boolean editing = editProvider != null;
  int providerCount = providers.size();
  long activeCount = providers.stream().filter(SamlIdpView::enabled).count();
  long hiddenCount = providerCount - activeCount;
  boolean showNotice = notice != null && !notice.isBlank();
  boolean showError = errorMessage != null && !errorMessage.isBlank();
  String vDisplayName = editing && editProvider.displayName() != null ? editProvider.displayName() : "";
  String vRegistrationSlug = editing && editProvider.registrationSlug() != null ? editProvider.registrationSlug() : "";
  String vIdpEntityId = editing && editProvider.idpEntityId() != null ? editProvider.idpEntityId() : "";
  String vIdpSsoUrl = editing && editProvider.idpSsoUrl() != null ? editProvider.idpSsoUrl() : "";
  String vIdpCertPem = editing && editProvider.idpX509CertPem() != null ? editProvider.idpX509CertPem() : "";
  String vNameIdFormat = editing && editProvider.nameIdFormat() != null ? editProvider.nameIdFormat() : SamlIdpModels.DEFAULT_NAME_ID_FORMAT;
  String vEmailAttr = editing && editProvider.emailAttributeName() != null ? editProvider.emailAttributeName() : SamlIdpModels.DEFAULT_EMAIL_ATTRIBUTE;
  String vSisIdAttr = editing && editProvider.sisIdAttributeName() != null ? editProvider.sisIdAttributeName() : "";
  String vAllowedEmailDomains = editing ? editProvider.allowedEmailDomainsCsv() : "";
  boolean vWantAssertionsSigned = !editing || editProvider.wantAssertionsSigned();
  boolean vRequireSignedResponses = !editing || editProvider.requireSignedResponses();
  boolean vAllowStudentPortalSso = !editing || editProvider.allowStudentPortalSso();
  boolean vEnabled = editing && editProvider.enabled();}
@template.layout.b3c_shell(
    pageTitle = "SAML 2.0 Identity Providers",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District",
    heading = "SAML 2.0 Identity Providers",
    extraCss = extraCss,
    stepper = @``,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/security/sso">@template.layout.icon(name = "login")OIDC &amp; Portal SSO</a>
        <a class="app-button app-button--standard" href="/district/security/passkeys">@template.layout.icon(name = "lock")District Passkeys</a>
    `,
    main = @`
    <div class="ds-stack sso-page">
        <span class="b3c-sr-only" role="status" aria-live="polite" data-sso-live></span>

        @if (showNotice)
            <div class="ds-banner ds-banner--ok" role="status">
                @template.layout.icon(name = "check")
                <span>${notice}</span>
            </div>
        @endif

        @if (showError)
            <div class="ds-banner ds-banner--error" role="alert">
                @template.layout.icon(name = "warning")
                <span>${errorMessage}</span>
            </div>
        @endif

        <dl class="b3c-figures sso-figures">
            <div>
                <dt>Configured SAML IdPs</dt>
                <dd class="b3c-num">${providerCount}</dd>
                <dd>${providerCount == 0 ? "Paste IdP metadata XML below to begin" : hiddenCount == 0 ? "All shown on the sign-in page" : hiddenCount + " disabled or in staging"}</dd>
            </div>
            <div class="${activeCount > 0 ? "sso-fig--ok" : providerCount > 0 ? "sso-fig--warn" : "sso-fig--idle"}">
                <dt>Active on Sign-In</dt>
                <dd class="b3c-num">${activeCount}</dd>
                <dd>${activeCount > 0 ? "Offered on the district sign-in page" : providerCount > 0 ? "Enable a provider when metadata exchange is complete" : "No SAML button on sign-in yet"}</dd>
            </div>
            <div class="sso-fig--ref">
                <dt>Service Provider Binding</dt>
                <dd>SAML 2.0 HTTP-POST ACS</dd>
                <dd>RSA-2048 signing keys sealed per district with AES-256-GCM</dd>
            </div>
            <div class="sso-fig--ref">
                <dt>Identity Matching</dt>
                <dd>NameID, Email &amp; SIS ID</dd>
                <dd>Matches linked NameID, verified email, or configured SIS ID attribute</dd>
            </div>
        </dl>

        <section class="b3c-box" aria-labelledby="saml-list-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="saml-list-title">Configured SAML 2.0 Identity Providers</h2>
                <span class="b3c-box__meta b3c-num">@if (providerCount == 0)None configured yet@else${activeCount} of ${providerCount} active on the district sign-in page@endif</span>
            </div>
            @if (providers.isEmpty())
                <div class="sso-empty">
                    @template.layout.icon(name = "verified_user")
                    <div>
                        <p class="sso-empty__title">No SAML 2.0 identity providers configured</p>
                        <p class="sso-empty__text">Import your identity provider's SAML 2.0 EntityDescriptor metadata XML below, or enter the IdP Entity ID, Single Sign-On URL, and signing certificate. Hydrogen generates an isolated RSA-2048 Service Provider certificate automatically.</p>
                    </div>
                </div>
            @else
                <ul class="sso-providers">
                    @for (var p : providers)
                        !{var metadataUrl = baseUrl + p.spMetadataPath();
                          var acsUrl = baseUrl + p.acsPath();
                          var beingEdited = editing && editProvider.id() == p.id();}
                        <li class="sso-provider${p.enabled() ? " is-active" : ""}${beingEdited ? " is-editing" : ""}">
                            <div class="sso-provider__head">
                                <div class="sso-provider__title">
                                    <h3 class="sso-provider__name">${p.displayName()}</h3>
                                    <div class="sso-provider__chips">
                                        <span class="b3c-chip b3c-chip--info">SAML 2.0 SP</span>
                                        <span class="b3c-chip">${p.registrationId()}</span>
                                        @if (p.enabled())
                                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                        @else
                                            <span class="b3c-chip">Disabled</span>
                                        @endif
                                        @if (p.wantAssertionsSigned())
                                            <span class="b3c-chip">@template.layout.icon(name = "lock")Signed assertions</span>
                                        @endif
                                        @if (p.requireSignedResponses())
                                            <span class="b3c-chip">@template.layout.icon(name = "verified_user")Signed responses</span>
                                        @endif
                                        @if (p.allowStudentPortalSso())
                                            <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "school")Students allowed</span>
                                        @else
                                            <span class="b3c-chip">Staff only</span>
                                        @endif
                                        @if (beingEdited)
                                            <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "edit")Editing below</span>
                                        @endif
                                    </div>
                                </div>
                                <span class="sso-provider__updated b3c-num">Updated ${DistrictSamlController.formatTimestamp(p.updatedAt())}</span>
                            </div>

                            <dl class="ds-facts">
                                <div>
                                    <dt>Registration Slug</dt>
                                    <dd class="ds-code">${p.registrationSlug()}</dd>
                                </div>
                                <div>
                                    <dt>IdP Entity ID</dt>
                                    <dd class="ds-code">${p.idpEntityId()}</dd>
                                </div>
                                <div>
                                    <dt>IdP Single Sign-On URL</dt>
                                    <dd class="ds-code">${p.idpSsoUrl()}</dd>
                                </div>
                                <div>
                                    <dt>SP Cert SHA-256</dt>
                                    <dd class="ds-code" title="${p.spKeyFingerprintSha256()}">${DistrictSamlController.shortFingerprint(p.spKeyFingerprintSha256())}</dd>
                                </div>
                                <div>
                                    <dt>Email Attribute</dt>
                                    <dd class="ds-code">${p.emailAttributeName() != null && !p.emailAttributeName().isBlank() ? p.emailAttributeName() : "Default / NameID"}</dd>
                                </div>
                                <div>
                                    <dt>SIS ID Attribute</dt>
                                    <dd class="ds-code">${p.sisIdAttributeName() != null && !p.sisIdAttributeName().isBlank() ? p.sisIdAttributeName() : "Not mapped"}</dd>
                                </div>
                                <div>
                                    <dt>Allowed Email Domains</dt>
                                    <dd>${p.allowedEmailDomains().isEmpty() ? "Any domain" : p.allowedEmailDomainsCsv()}</dd>
                                </div>
                                <div>
                                    <dt>NameID Format</dt>
                                    <dd class="ds-code">${p.nameIdFormat()}</dd>
                                </div>
                            </dl>

                            <div class="sso-urls">
                                <div class="sso-urls__title">Service Provider metadata &amp; endpoints for your identity provider</div>
                                <div class="sso-url" data-sso-url>
                                    <span class="sso-url__label">SP Metadata XML URL</span>
                                    <code class="sso-url__value">${metadataUrl}</code>
                                    <button type="button"
                                            class="app-button app-button--standard sso-copy"
                                            data-copy-text="${metadataUrl}"
                                            data-copy-name="SP Metadata XML URL"
                                            aria-label="Copy SP Metadata XML URL for ${p.displayName()}">@template.layout.icon(name = "content_copy")<span data-copy-label>Copy</span></button>
                                </div>
                                <div class="sso-url" data-sso-url>
                                    <span class="sso-url__label">SP Entity ID</span>
                                    <code class="sso-url__value">${p.spEntityId()}</code>
                                    <button type="button"
                                            class="app-button app-button--standard sso-copy"
                                            data-copy-text="${p.spEntityId()}"
                                            data-copy-name="SP Entity ID"
                                            aria-label="Copy SP Entity ID for ${p.displayName()}">@template.layout.icon(name = "content_copy")<span data-copy-label>Copy</span></button>
                                </div>
                                <div class="sso-url" data-sso-url>
                                    <span class="sso-url__label">ACS Callback URL (POST)</span>
                                    <code class="sso-url__value">${acsUrl}</code>
                                    <button type="button"
                                            class="app-button app-button--standard sso-copy"
                                            data-copy-text="${acsUrl}"
                                            data-copy-name="ACS Callback URL"
                                            aria-label="Copy ACS Callback URL for ${p.displayName()}">@template.layout.icon(name = "content_copy")<span data-copy-label>Copy</span></button>
                                </div>
                                <p class="sso-urls__hint">Provide the SP Metadata XML URL to your identity provider (or configure the SP Entity ID and HTTP-POST ACS URL manually). Enable the provider once trust is established.</p>
                            </div>

                            <div class="sso-provider__actions">
                                <a class="app-button app-button--standard" href="/district/security/saml?editId=${p.id()}#saml-provider-form">@template.layout.icon(name = "edit")Edit</a>
                                @if (p.enabled())
                                    <a class="app-button app-button--standard" href="${p.spMetadataPath()}" target="_blank" rel="noopener">@template.layout.icon(name = "description")View SP Metadata XML</a>
                                @endif
                                <form method="post"
                                      action="/district/security/saml/${p.id()}/rotate-cert"
                                      class="ds-inline-form"
                                      data-confirm-message="Rotate the Service Provider RSA-2048 signing certificate for ${p.displayName()}? You will need to refresh SP metadata in your identity provider.">
                                    @template.layout.csrf()
                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "sync")Rotate SP Certificate</button>
                                </form>
                                <form method="post" action="/district/security/saml/${p.id()}/toggle" class="ds-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="enabled" value="${p.enabled() ? "false" : "true"}">
                                    <button type="submit" class="app-button app-button--standard">${p.enabled() ? "Disable" : "Enable"}</button>
                                </form>
                            </div>
                        </li>
                    @endfor
                </ul>
            @endif
        </section>

        <section class="b3c-box sso-form-section" id="saml-provider-form" aria-labelledby="saml-form-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="saml-form-title">${editing ? "Edit " + vDisplayName : "Add SAML 2.0 Identity Provider"}</h2>
                <span class="b3c-box__meta">SP private keys are generated automatically and encrypted at rest</span>
            </div>
            <form method="post" action="/district/security/saml" class="ds-stack">
                @template.layout.csrf()
                @if (editing)
                    <input type="hidden" name="id" value="${editProvider.id()}">
                @endif

                <div class="b3c-banner b3c-banner--info ds-issues" role="status">
                    @template.layout.icon(name = "info")
                    <span class="ds-issues__body">Paste your identity provider's SAML 2.0 metadata XML to extract the Entity ID, SSO URL, and signing certificate automatically, or enter those fields manually below.</span>
                </div>

                <div class="ds-form-grid">
                    <div class="ds-field">
                        <label class="ds-field__label" for="saml-display-name">Display Name</label>
                        <input class="ds-input"
                               id="saml-display-name"
                               type="text"
                               name="displayName"
                               maxlength="100"
                               required
                               autocomplete="off"
                               value="${vDisplayName}"
                               placeholder="District SAML Single Sign-On"
                               aria-describedby="saml-display-name-hint">
                        <span class="ds-field__hint" id="saml-display-name-hint">Button label shown on the district sign-in page once enabled.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="saml-registration-slug">Registration Slug <span class="b3c-quiet">(optional)</span></label>
                        <input class="ds-input ds-code"
                               id="saml-registration-slug"
                               type="text"
                               name="registrationSlug"
                               maxlength="64"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vRegistrationSlug}"
                               placeholder="district-okta"
                               aria-describedby="saml-slug-hint">
                        <span class="ds-field__hint" id="saml-slug-hint">Lowercase letters, digits, hyphens, or underscores. Auto-generated from Display Name when blank.</span>
                    </div>

                    <div class="ds-field ds-form-grid--full">
                        <label class="ds-field__label" for="saml-idp-metadata-xml">Import IdP Metadata XML <span class="b3c-quiet">(optional)</span></label>
                        <textarea class="ds-input ds-code"
                                  id="saml-idp-metadata-xml"
                                  name="idpMetadataXml"
                                  rows="6"
                                  spellcheck="false"
                                  placeholder="<EntityDescriptor xmlns=&quot;urn:oasis:names:tc:SAML:2.0:metadata&quot; entityID=&quot;https://idp.example.edu/metadata&quot;>...</EntityDescriptor>"
                                  aria-describedby="saml-metadata-hint"></textarea>
                        <span class="ds-field__hint" id="saml-metadata-hint">Parsed with strict XXE protection. Explicitly entered fields below take precedence over imported metadata XML.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="saml-idp-entity-id">IdP Entity ID</label>
                        <input class="ds-input ds-code"
                               id="saml-idp-entity-id"
                               type="text"
                               name="idpEntityId"
                               maxlength="400"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vIdpEntityId}"
                               placeholder="https://idp.example.edu/saml2"
                               aria-describedby="saml-idp-entity-hint">
                        <span class="ds-field__hint" id="saml-idp-entity-hint">URI identifying the asserting party. Leave blank when importing IdP metadata XML.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="saml-idp-sso-url">IdP Single Sign-On URL</label>
                        <input class="ds-input ds-code"
                               id="saml-idp-sso-url"
                               type="url"
                               name="idpSsoUrl"
                               maxlength="500"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vIdpSsoUrl}"
                               placeholder="https://idp.example.edu/sso/saml"
                               aria-describedby="saml-idp-sso-hint">
                        <span class="ds-field__hint" id="saml-idp-sso-hint">HTTPS SingleSignOnService endpoint. Leave blank when importing IdP metadata XML.</span>
                    </div>

                    <div class="ds-field ds-form-grid--full">
                        <label class="ds-field__label" for="saml-idp-cert-pem">IdP X.509 Signing Certificate (PEM)</label>
                        <textarea class="ds-input ds-code"
                                  id="saml-idp-cert-pem"
                                  name="idpX509CertPem"
                                  rows="5"
                                  spellcheck="false"
                                  placeholder="-----BEGIN CERTIFICATE-----&#10;...&#10;-----END CERTIFICATE-----"
                                  aria-describedby="saml-idp-cert-hint">${vIdpCertPem}</textarea>
                        <span class="ds-field__hint" id="saml-idp-cert-hint">Public certificate used to verify XML signatures from your IdP. Leave blank when importing IdP metadata XML.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="saml-name-id-format">NameID Format</label>
                        <input class="ds-input ds-code"
                               id="saml-name-id-format"
                               type="text"
                               name="nameIdFormat"
                               maxlength="200"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vNameIdFormat}"
                               aria-describedby="saml-name-id-hint">
                        <span class="ds-field__hint" id="saml-name-id-hint">Default: urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="saml-email-attribute">Email Attribute Name</label>
                        <input class="ds-input ds-code"
                               id="saml-email-attribute"
                               type="text"
                               name="emailAttributeName"
                               maxlength="200"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vEmailAttr}"
                               placeholder="email"
                               aria-describedby="saml-email-attr-hint">
                        <span class="ds-field__hint" id="saml-email-attr-hint">Assertion attribute containing the user's verified email address.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="saml-sis-id-attribute">SIS ID Attribute Name <span class="b3c-quiet">(optional)</span></label>
                        <input class="ds-input ds-code"
                               id="saml-sis-id-attribute"
                               type="text"
                               name="sisIdAttributeName"
                               maxlength="200"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vSisIdAttr}"
                               placeholder="sis_id"
                               aria-describedby="saml-sis-id-hint">
                        <span class="ds-field__hint" id="saml-sis-id-hint">Optional fallback attribute matching students or staff by district SIS ID when email is absent.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="saml-allowed-domains">Allowed Email Domains <span class="b3c-quiet">(optional)</span></label>
                        <input class="ds-input"
                               id="saml-allowed-domains"
                               type="text"
                               name="allowedEmailDomains"
                               maxlength="1000"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vAllowedEmailDomains}"
                               placeholder="district.k12.mi.us, students.district.k12.mi.us"
                               aria-describedby="saml-domains-hint">
                        <span class="ds-field__hint" id="saml-domains-hint">Comma-separated list of permitted domains. Leave blank to accept any verified IdP domain.</span>
                    </div>
                </div>

                <div class="ds-check-group" role="group" aria-labelledby="saml-options-heading">
                    <div class="ds-check-group__title" id="saml-options-heading">Signature &amp; access policies</div>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="wantAssertionsSigned" value="true" checked="${vWantAssertionsSigned}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Require signed assertions</span>
                            <span class="ds-field__hint">Reject any SAML response whose assertion does not carry a verified IdP XML signature.</span>
                        </span>
                    </label>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="requireSignedResponses" value="true" checked="${vRequireSignedResponses}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Require signed responses</span>
                            <span class="ds-field__hint">Require an XML signature on the outer SAML Response element in addition to the assertion.</span>
                        </span>
                    </label>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="allowStudentPortalSso" value="true" checked="${vAllowStudentPortalSso}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Allow student portal sign-in</span>
                            <span class="ds-field__hint">Permit student-only portal accounts to authenticate through this SAML identity provider.</span>
                        </span>
                    </label>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="enabled" value="true" checked="${vEnabled}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Enable on district sign-in page</span>
                            <span class="ds-field__hint">Publishes SP metadata and displays this provider's button on the district sign-in screen.</span>
                        </span>
                    </label>
                </div>

                <div class="ds-actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")${editing ? "Save changes" : "Save SAML provider"}</button>
                    @if (editing)
                        <a class="app-button app-button--standard" href="/district/security/saml">Cancel edit</a>
                        <span class="ds-field__hint">Last updated: ${DistrictSamlController.formatTimestamp(editProvider.updatedAt())}</span>
                    @else
                        <span class="ds-field__hint">After saving, copy the SP Metadata XML URL above into your identity provider.</span>
                    @endif
                </div>
            </form>
        </section>

        <script src="/js/sso_providers.js" nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}" defer></script>
    </div>
    `
)
