@import java.util.List
@import org.hydrogen.domain.auth.K12SsoModels.ConnectionTestResult
@import org.hydrogen.domain.auth.K12SsoModels.ProviderAdminView
@import org.hydrogen.domain.auth.K12SsoModels.ProviderPreset
@import org.hydrogen.web.security.DistrictSsoController
@param String districtName
@param boolean privacyBlurred
@param String currentPath
@param String extraCss
@param List<ProviderAdminView> providers
@param List<ProviderPreset> presets
@param String baseUrl
@param ConnectionTestResult testResult = null
@param Long testProviderId = null
@param String notice = null
@param String errorMessage = null
@param ProviderAdminView editProvider = null
!{boolean editing = editProvider != null;
  int providerCount = providers.size();
  long activeCount = providers.stream().filter(ProviderAdminView::enabled).count();
  long hiddenCount = providerCount - activeCount;
  ProviderAdminView testedProvider = testProviderId == null ? null
          : providers.stream().filter(candidate -> candidate.id() == testProviderId.longValue()).findFirst().orElse(null);
  boolean showNotice = notice != null && !notice.isBlank() && (testResult == null || !notice.equals(testResult.summary()));
  boolean showError = errorMessage != null && !errorMessage.isBlank() && (testResult == null || !errorMessage.equals(testResult.summary()));
  String vProvider = editing && editProvider.provider() != null ? editProvider.provider() : "rapididentity";
  String vDisplayName = editing && editProvider.displayName() != null ? editProvider.displayName() : "";
  String vIssuerUri = editing && editProvider.issuerUri() != null ? editProvider.issuerUri() : "";
  String vClientId = editing && editProvider.clientId() != null ? editProvider.clientId() : "";
  String vExternalDistrictId = editing && editProvider.externalDistrictId() != null ? editProvider.externalDistrictId() : "";
  String vAllowedEmailDomains = editing && editProvider.allowedEmailDomains() != null ? editProvider.allowedEmailDomains() : "";
  String vSisIdClaim = editing && editProvider.sisIdClaim() != null ? editProvider.sisIdClaim() : "";
  String vAuthorizationUri = editing && editProvider.authorizationUri() != null ? editProvider.authorizationUri() : "";
  String vTokenUri = editing && editProvider.tokenUri() != null ? editProvider.tokenUri() : "";
  String vUserinfoUri = editing && editProvider.userinfoUri() != null ? editProvider.userinfoUri() : "";
  String vScopes = editing && editProvider.scopes() != null ? editProvider.scopes() : "";
  boolean vEnabled = !editing || editProvider.enabled();
  boolean vStudents = editing && editProvider.allowStudentPortalSso();
  boolean vMfa = editing && editProvider.requireMfaAmr();
  boolean hasStoredSecret = editing && editProvider.hasClientSecret();
  boolean advancedOpen = !vAuthorizationUri.isEmpty() || !vTokenUri.isEmpty() || !vUserinfoUri.isEmpty();
  ProviderPreset editPreset = !editing ? null
          : presets.stream().filter(candidate -> candidate.providerKey().equals(editProvider.provider())).findFirst().orElse(null);
  String defaultHint = editing
          ? "Update the fields below and save. Leave Client Secret blank to keep the stored secret."
          : "Pick a portal preset above to pre-fill this form, or choose a provider and enter the Client ID and Client Secret your identity team issued.";
  String formHint = editPreset != null ? editPreset.label() + ": " + editPreset.setupSummary() : defaultHint;}
@template.layout.b3c_shell(
    pageTitle = "Identity Providers (SSO)",
    districtName = districtName,
    schoolName = "District-wide",
    privacyBlurred = privacyBlurred,
    currentPath = currentPath,
    activeModule = "District",
    heading = "Identity Providers & K-12 SSO",
    extraCss = extraCss,
    stepper = @``,
    headerActions = @`
        <a class="app-button app-button--standard" href="/district/security/passkeys">@template.layout.icon(name = "lock")District Passkeys</a>
        <a class="app-button app-button--standard" href="/district/settings/lms-federation">@template.layout.icon(name = "sync_alt")LMS Federation</a>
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

        @if (testResult != null)
            <div class="b3c-banner ${testResult.ok() ? "b3c-banner--ok" : "b3c-banner--danger"} ds-issues sso-test" role="${testResult.ok() ? "status" : "alert"}">
                @template.layout.icon(name = testResult.ok() ? "check_circle" : "error_outline")
                <div class="ds-issues__body">
                    <strong class="sso-test__title">${testResult.ok() ? "Connection test passed" : "Connection test failed"}@if (testedProvider != null) · ${testedProvider.displayName()}@endif</strong>
                    @if (testResult.summary() != null && !testResult.summary().isBlank())
                        <p class="sso-test__summary">${testResult.summary()}</p>
                    @endif
                    @if ((testResult.resolvedAuthEndpoint() != null && !testResult.resolvedAuthEndpoint().isBlank()) || (testResult.resolvedTokenEndpoint() != null && !testResult.resolvedTokenEndpoint().isBlank()))
                        <dl class="sso-test__endpoints">
                            @if (testResult.resolvedAuthEndpoint() != null && !testResult.resolvedAuthEndpoint().isBlank())
                                <dt>Authorization endpoint</dt>
                                <dd>${testResult.resolvedAuthEndpoint()}</dd>
                            @endif
                            @if (testResult.resolvedTokenEndpoint() != null && !testResult.resolvedTokenEndpoint().isBlank())
                                <dt>Token endpoint</dt>
                                <dd>${testResult.resolvedTokenEndpoint()}</dd>
                            @endif
                        </dl>
                    @endif
                </div>
            </div>
        @endif

        <dl class="b3c-figures sso-figures">
            <div>
                <dt>Configured Providers</dt>
                <dd class="b3c-num">${providerCount}</dd>
                <dd>${providerCount == 0 ? "Start with a portal preset below" : hiddenCount == 0 ? "All shown on the sign-in page" : hiddenCount + " not shown on the sign-in page"}</dd>
            </div>
            <div class="${activeCount > 0 ? "sso-fig--ok" : providerCount > 0 ? "sso-fig--warn" : "sso-fig--idle"}">
                <dt>Active on Sign-In</dt>
                <dd class="b3c-num">${activeCount}</dd>
                <dd>${activeCount > 0 ? "Offered on the district sign-in page" : providerCount > 0 ? "Enable a provider to offer SSO" : "No SSO button on sign-in yet"}</dd>
            </div>
            <div class="sso-fig--ref">
                <dt>Supported K-12 Portals</dt>
                <dd>RapidIdentity · ClassLink · Clever</dd>
                <dd>Plus Google Workspace, Microsoft Entra ID and generic OIDC</dd>
            </div>
            <div class="sso-fig--ref">
                <dt>User Matching</dt>
                <dd>Email &amp; SIS ID</dd>
                <dd>Students without an email match by SIS ID claim</dd>
            </div>
        </dl>

        @if (!editing)
            <section class="b3c-box" aria-labelledby="sso-presets-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="sso-presets-title">Quick-Start Portal Presets</h2>
                    <span class="b3c-box__meta">Pick your district portal to pre-fill the provider form below</span>
                </div>
                <div class="ds-stack">
                    <div class="sso-presets">
                        @for (var preset : presets)
                            !{var featured = "rapididentity".equals(preset.providerKey()) || "classlink".equals(preset.providerKey()) || "clever".equals(preset.providerKey());}
                            @if (featured)
                                <button type="button"
                                        class="sso-preset sso-preset--${preset.providerKey()}"
                                        aria-pressed="false"
                                        data-sso-preset-provider="${preset.providerKey()}"
                                        data-sso-preset-label="${preset.label()}"
                                        data-sso-preset-display-name="${preset.defaultDisplayName()}"
                                        data-sso-preset-issuer="${preset.defaultIssuerTemplate()}"
                                        data-sso-preset-authorization-uri="${preset.defaultAuthUri()}"
                                        data-sso-preset-token-uri="${preset.defaultTokenUri()}"
                                        data-sso-preset-userinfo-uri="${preset.defaultUserinfoUri()}"
                                        data-sso-preset-scopes="${preset.defaultScopes()}"
                                        data-sso-preset-sis-id-claim="${preset.defaultSisIdClaim()}"
                                        data-sso-preset-summary="${preset.setupSummary()}">
                                    <span class="sso-preset__head">
                                        <span class="sso-preset__mark">@template.layout.icon(name = "rapididentity".equals(preset.providerKey()) ? "badge" : "classlink".equals(preset.providerKey()) ? "apps" : "bolt")</span>
                                        <span class="sso-preset__name">${preset.label()}</span>
                                    </span>
                                    <span class="b3c-chip">${preset.protocolLabel()}</span>
                                    <span class="sso-preset__summary">${preset.setupSummary()}</span>
                                    <span class="sso-preset__cta">@template.layout.icon(name = "arrow_downward")<span data-sso-preset-cta>Use this preset</span></span>
                                </button>
                            @endif
                        @endfor
                    </div>
                    <div class="sso-presets-more" role="group" aria-labelledby="sso-presets-more-label">
                        <span class="sso-presets-more__label" id="sso-presets-more-label">Other identity providers</span>
                        @for (var preset : presets)
                            !{var featured = "rapididentity".equals(preset.providerKey()) || "classlink".equals(preset.providerKey()) || "clever".equals(preset.providerKey());}
                            @if (!featured)
                                <button type="button"
                                        class="app-button app-button--standard sso-preset-compact"
                                        aria-pressed="false"
                                        title="${preset.setupSummary()}"
                                        data-sso-preset-provider="${preset.providerKey()}"
                                        data-sso-preset-label="${preset.label()}"
                                        data-sso-preset-display-name="${preset.defaultDisplayName()}"
                                        data-sso-preset-issuer="${preset.defaultIssuerTemplate()}"
                                        data-sso-preset-authorization-uri="${preset.defaultAuthUri()}"
                                        data-sso-preset-token-uri="${preset.defaultTokenUri()}"
                                        data-sso-preset-userinfo-uri="${preset.defaultUserinfoUri()}"
                                        data-sso-preset-scopes="${preset.defaultScopes()}"
                                        data-sso-preset-sis-id-claim="${preset.defaultSisIdClaim()}"
                                        data-sso-preset-summary="${preset.setupSummary()}">${preset.label()}</button>
                            @endif
                        @endfor
                    </div>
                </div>
            </section>
        @endif

        <section class="b3c-box" aria-labelledby="sso-list-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="sso-list-title">Configured Identity Providers</h2>
                <span class="b3c-box__meta b3c-num">@if (providerCount == 0)None configured yet@else${activeCount} of ${providerCount} shown on the district sign-in page@endif</span>
            </div>
            @if (providers.isEmpty())
                <div class="sso-empty">
                    @template.layout.icon(name = "login")
                    <div>
                        <p class="sso-empty__title">No identity providers yet</p>
                        <p class="sso-empty__text">Choose RapidIdentity, ClassLink or Clever above to pre-fill the form, then add the Client ID and Client Secret from your portal. Staff and students keep signing in with email codes and passkeys until a provider is active.</p>
                    </div>
                </div>
            @else
                <ul class="sso-providers">
                    @for (var p : providers)
                        !{var callbackUrl = baseUrl + p.callbackPath();
                          var launchUrl = baseUrl + p.tileLaunchPath();
                          var portalFlow = "classlink".equals(p.provider()) || "clever".equals(p.provider());
                          var beingEdited = editing && editProvider.id() == p.id();}
                        <li class="sso-provider${p.enabled() ? " is-active" : ""}${beingEdited ? " is-editing" : ""}">
                            <div class="sso-provider__head">
                                <div class="sso-provider__title">
                                    <h3 class="sso-provider__name">${p.displayName()}</h3>
                                    <div class="sso-provider__chips">
                                        <span class="b3c-chip b3c-chip--info">${p.providerLabel()}</span>
                                        <span class="b3c-chip">${p.protocolLabel()}</span>
                                        @if (p.enabled())
                                            <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                        @else
                                            <span class="b3c-chip">Disabled</span>
                                        @endif
                                        @if (p.hasClientSecret())
                                            <span class="b3c-chip">@template.layout.icon(name = "lock")Secret configured</span>
                                        @elseif (portalFlow)
                                            <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "warning")Secret missing</span>
                                        @else
                                            <span class="b3c-chip">Public PKCE</span>
                                        @endif
                                        @if (p.allowStudentPortalSso())
                                            <span class="b3c-chip b3c-chip--info">@template.layout.icon(name = "school")Students allowed</span>
                                        @else
                                            <span class="b3c-chip">Staff only</span>
                                        @endif
                                        @if (p.requireMfaAmr())
                                            <span class="b3c-chip">MFA required</span>
                                        @endif
                                        @if (beingEdited)
                                            <span class="b3c-chip b3c-chip--warn">@template.layout.icon(name = "edit")Editing below</span>
                                        @endif
                                    </div>
                                </div>
                                <span class="sso-provider__updated b3c-num">Updated ${DistrictSsoController.formatTimestamp(p.updatedAt())}</span>
                            </div>

                            <dl class="ds-facts">
                                <div>
                                    <dt>Issuer URL</dt>
                                    <dd class="ds-code">${p.issuerUri()}</dd>
                                </div>
                                <div>
                                    <dt>Client ID</dt>
                                    <dd class="ds-code">${p.clientId()}</dd>
                                </div>
                                <div>
                                    <dt>District / Tenant Pin</dt>
                                    <dd>${p.externalDistrictId() != null && !p.externalDistrictId().isBlank() ? p.externalDistrictId() : "Not pinned"}</dd>
                                </div>
                                <div>
                                    <dt>Email Domains</dt>
                                    <dd>${p.allowedEmailDomains() != null && !p.allowedEmailDomains().isBlank() ? p.allowedEmailDomains() : "Any domain"}</dd>
                                </div>
                                <div>
                                    <dt>SIS ID Claim</dt>
                                    <dd class="ds-code">${p.sisIdClaim() != null && !p.sisIdClaim().isBlank() ? p.sisIdClaim() : "Email only"}</dd>
                                </div>
                            </dl>

                            <div class="sso-urls">
                                <div class="sso-urls__title">IT setup URLs for your portal administrator</div>
                                <div class="sso-url" data-sso-url>
                                    <span class="sso-url__label">Callback / Redirect URI</span>
                                    <code class="sso-url__value">${callbackUrl}</code>
                                    <button type="button"
                                            class="app-button app-button--standard sso-copy"
                                            data-copy-text="${callbackUrl}"
                                            data-copy-name="Callback URI"
                                            aria-label="Copy callback URI for ${p.displayName()}">@template.layout.icon(name = "content_copy")<span data-copy-label>Copy</span></button>
                                </div>
                                <div class="sso-url" data-sso-url>
                                    <span class="sso-url__label">Portal Tile Launch URL</span>
                                    <code class="sso-url__value">${launchUrl}</code>
                                    <button type="button"
                                            class="app-button app-button--standard sso-copy"
                                            data-copy-text="${launchUrl}"
                                            data-copy-name="Portal tile launch URL"
                                            aria-label="Copy portal tile launch URL for ${p.displayName()}">@template.layout.icon(name = "content_copy")<span data-copy-label>Copy</span></button>
                                </div>
                                <p class="sso-urls__hint">Register the callback as the allowed redirect URI, then point the portal tile at the launch URL so one click signs people in.</p>
                            </div>

                            <div class="sso-provider__actions">
                                <a class="app-button app-button--standard" href="/district/security/sso?editId=${p.id()}#sso-provider-form">@template.layout.icon(name = "edit")Edit</a>
                                <form method="post" action="/district/security/sso/${p.id()}/test" class="ds-inline-form">
                                    @template.layout.csrf()
                                    <button type="submit" class="app-button app-button--standard">@template.layout.icon(name = "sync")Test Connection</button>
                                </form>
                                <form method="post" action="/district/security/sso/${p.id()}/toggle" class="ds-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="enabled" value="${p.enabled() ? "false" : "true"}">
                                    <button type="submit" class="app-button app-button--standard">${p.enabled() ? "Disable" : "Enable"}</button>
                                </form>
                                <form method="post"
                                      action="/district/security/sso/${p.id()}/delete"
                                      class="ds-inline-form sso-provider__danger"
                                      data-confirm-message="Delete ${p.displayName()}? People will no longer be able to sign in with this provider.">
                                    @template.layout.csrf()
                                    <button type="submit" class="app-button app-button--text app-button--danger">@template.layout.icon(name = "delete")Delete</button>
                                </form>
                            </div>
                        </li>
                    @endfor
                </ul>
            @endif
        </section>

        <section class="b3c-box sso-form-section" id="sso-provider-form" aria-labelledby="sso-form-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="sso-form-title">${editing ? "Edit " + vDisplayName : "Add Identity Provider"}</h2>
                <span class="b3c-box__meta">Client secrets are write-only and encrypted at rest</span>
            </div>
            <form method="post" action="/district/security/sso" class="ds-stack" data-sso-provider-form>
                @template.layout.csrf()
                @if (editing)
                    <input type="hidden" name="id" value="${editProvider.id()}">
                @endif

                <div class="b3c-banner b3c-banner--info ds-issues" role="status" aria-live="polite">
                    @template.layout.icon(name = "info")
                    <span class="ds-issues__body" data-sso-preset-hint data-sso-hint-default="${defaultHint}">${formHint}</span>
                </div>

                <div class="ds-form-grid">
                    <div class="ds-field">
                        <label class="ds-field__label" for="sso-provider">Provider</label>
                        <select class="ds-select" id="sso-provider" name="provider" aria-describedby="sso-provider-hint">
                            <option value="rapididentity" selected="${"rapididentity".equals(vProvider)}">RapidIdentity</option>
                            <option value="classlink" selected="${"classlink".equals(vProvider)}">ClassLink LaunchPad</option>
                            <option value="clever" selected="${"clever".equals(vProvider)}">Clever Instant Login</option>
                            <option value="google" selected="${"google".equals(vProvider)}">Google Workspace</option>
                            <option value="entra" selected="${"entra".equals(vProvider)}">Microsoft Entra ID</option>
                            <option value="workos" selected="${"workos".equals(vProvider)}">WorkOS</option>
                            <option value="generic" selected="${"generic".equals(vProvider)}">Generic OIDC</option>
                        </select>
                        <span class="ds-field__hint" id="sso-provider-hint">ClassLink and Clever use OAuth 2.0 portal sign-in. Every other provider uses OpenID Connect discovery.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="sso-display-name">Display Name</label>
                        <input class="ds-input"
                               id="sso-display-name"
                               type="text"
                               name="displayName"
                               maxlength="100"
                               autocomplete="off"
                               value="${vDisplayName}"
                               placeholder="Sign in with RapidIdentity"
                               aria-describedby="sso-display-name-hint">
                        <span class="ds-field__hint" id="sso-display-name-hint">The button label people see on the district sign-in page.</span>
                    </div>

                    <div class="ds-field ds-form-grid--full">
                        <label class="ds-field__label" for="sso-issuer">Issuer URL</label>
                        <input class="ds-input ds-code"
                               id="sso-issuer"
                               type="url"
                               name="issuerUri"
                               maxlength="400"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vIssuerUri}"
                               placeholder="https://district.rapididentity.com/idp/oidc"
                               aria-describedby="sso-issuer-hint">
                        <span class="ds-field__hint" id="sso-issuer-hint">Required for RapidIdentity, Microsoft Entra ID and generic OIDC. Leave blank for ClassLink, Clever or Google Workspace to use the standard address.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="sso-client-id">Client ID</label>
                        <input class="ds-input ds-code"
                               id="sso-client-id"
                               type="text"
                               name="clientId"
                               maxlength="255"
                               required
                               autocomplete="off"
                               spellcheck="false"
                               value="${vClientId}"
                               aria-describedby="sso-client-id-hint">
                        <span class="ds-field__hint" id="sso-client-id-hint">Issued when Hydrogen SIS is registered as an application in your identity provider.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="sso-client-secret">Client Secret (Write-Only)</label>
                        <input class="ds-input"
                               id="sso-client-secret"
                               type="password"
                               name="clientSecret"
                               value=""
                               maxlength="512"
                               autocomplete="new-password"
                               placeholder="${hasStoredSecret ? "Secret stored (leave blank to keep it)" : "Enter the client secret"}"
                               aria-describedby="sso-client-secret-hint">
                        <span class="ds-field__hint" id="sso-client-secret-hint">Encrypted with district AES-256-GCM envelope keys. Never shown again or written to audit logs. ClassLink and Clever require one.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="sso-external-district-id">External District / Tenant ID</label>
                        <input class="ds-input ds-code"
                               id="sso-external-district-id"
                               type="text"
                               name="externalDistrictId"
                               maxlength="120"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vExternalDistrictId}"
                               aria-describedby="sso-external-district-id-hint">
                        <span class="ds-field__hint" id="sso-external-district-id-hint">Clever district_id, ClassLink TenantId, or RapidIdentity tenant slug. Sign-ins from any other tenant are rejected.</span>
                    </div>

                    <div class="ds-field">
                        <label class="ds-field__label" for="sso-sis-id-claim">SIS ID Claim</label>
                        <input class="ds-input ds-code"
                               id="sso-sis-id-claim"
                               type="text"
                               name="sisIdClaim"
                               maxlength="100"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vSisIdClaim}"
                               placeholder="sis_id"
                               aria-describedby="sso-sis-id-claim-hint">
                        <span class="ds-field__hint" id="sso-sis-id-claim-hint">For example sis_id or SourcedId. Matches students who have no email address to their SIS record.</span>
                    </div>

                    <div class="ds-field ds-form-grid--full">
                        <label class="ds-field__label" for="sso-allowed-email-domains">Allowed Email Domains <span class="b3c-quiet">(optional)</span></label>
                        <input class="ds-input"
                               id="sso-allowed-email-domains"
                               type="text"
                               name="allowedEmailDomains"
                               maxlength="1000"
                               autocomplete="off"
                               spellcheck="false"
                               value="${vAllowedEmailDomains}"
                               placeholder="district.k12.mi.us, students.district.k12.mi.us"
                               aria-describedby="sso-allowed-email-domains-hint">
                        <span class="ds-field__hint" id="sso-allowed-email-domains-hint">Comma-separated. Leave blank to accept any address the provider verifies.</span>
                    </div>
                </div>

                <div class="ds-check-group" role="group" aria-labelledby="sso-options-heading">
                    <div class="ds-check-group__title" id="sso-options-heading">Sign-in options</div>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="enabled" value="true" checked="${vEnabled}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Show on sign-in page</span>
                            <span class="ds-field__hint">Adds this provider's button to the district sign-in page as soon as you save. Clear it to finish setup first.</span>
                        </span>
                    </label>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="allowStudentPortalSso" value="true" checked="${vStudents}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Allow student &amp; family portal sign-in</span>
                            <span class="ds-field__hint">Lets students and families with portal accounts use this provider. Leave clear to keep it to staff.</span>
                        </span>
                    </label>

                    <label class="ds-check">
                        <input type="checkbox" class="app-check__input" name="requireMfaAmr" value="true" checked="${vMfa}">
                        <span class="ds-check__text">
                            <span class="ds-field__label">Require IdP multi-factor (AMR) or Hydrogen 2FA</span>
                            <span class="ds-field__hint">When the provider does not report a multi-factor sign-in, Hydrogen asks for its own verification step.</span>
                        </span>
                    </label>

                    @if (hasStoredSecret)
                        <label class="ds-check">
                            <input type="checkbox" class="app-check__input" name="clearSecret" value="true">
                            <span class="ds-check__text">
                                <span class="ds-field__label">Clear stored client secret</span>
                                <span class="ds-field__hint">Removes the saved secret. ClassLink and Clever sign-ins stop working until a new one is entered.</span>
                            </span>
                        </label>
                    @endif
                </div>

                <details class="b3c-details sso-advanced" open="${advancedOpen}" data-sso-advanced>
                    <summary>Advanced OAuth2 Endpoints &amp; Scopes</summary>
                    <div class="b3c-details__body ds-stack">
                        <p class="ds-field__hint">Leave the endpoints blank for OpenID Connect providers, which publish them through discovery. ClassLink and Clever defaults are filled in for you.</p>
                        <div class="ds-form-grid">
                            <div class="ds-field ds-form-grid--full">
                                <label class="ds-field__label" for="sso-authorization-uri">Authorization URL</label>
                                <input class="ds-input ds-code"
                                       id="sso-authorization-uri"
                                       type="url"
                                       name="authorizationUri"
                                       maxlength="500"
                                       autocomplete="off"
                                       spellcheck="false"
                                       value="${vAuthorizationUri}">
                            </div>
                            <div class="ds-field">
                                <label class="ds-field__label" for="sso-token-uri">Token URL</label>
                                <input class="ds-input ds-code"
                                       id="sso-token-uri"
                                       type="url"
                                       name="tokenUri"
                                       maxlength="500"
                                       autocomplete="off"
                                       spellcheck="false"
                                       value="${vTokenUri}">
                            </div>
                            <div class="ds-field">
                                <label class="ds-field__label" for="sso-userinfo-uri">Userinfo URL</label>
                                <input class="ds-input ds-code"
                                       id="sso-userinfo-uri"
                                       type="url"
                                       name="userinfoUri"
                                       maxlength="500"
                                       autocomplete="off"
                                       spellcheck="false"
                                       value="${vUserinfoUri}">
                            </div>
                            <div class="ds-field ds-form-grid--full">
                                <label class="ds-field__label" for="sso-scopes">Scopes</label>
                                <input class="ds-input ds-code"
                                       id="sso-scopes"
                                       type="text"
                                       name="scopes"
                                       maxlength="400"
                                       autocomplete="off"
                                       spellcheck="false"
                                       value="${vScopes}"
                                       placeholder="openid profile email"
                                       aria-describedby="sso-scopes-hint">
                                <span class="ds-field__hint" id="sso-scopes-hint">Space-separated. Leave blank to use the standard scopes for the chosen provider.</span>
                            </div>
                        </div>
                    </div>
                </details>

                <div class="ds-actions">
                    <button type="submit" class="app-button app-button--main">@template.layout.icon(name = "save")${editing ? "Save changes" : "Add identity provider"}</button>
                    @if (editing)
                        <a class="app-button app-button--standard" href="/district/security/sso">Cancel edit</a>
                        <span class="ds-field__hint">Last updated: ${DistrictSsoController.formatTimestamp(editProvider.updatedAt())}</span>
                    @else
                        <span class="ds-field__hint">After saving, use Test Connection on the provider to verify discovery and endpoints.</span>
                    @endif
                </div>
            </form>
        </section>

        <script src="/js/sso_providers.js" nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}" defer></script>
    </div>
    `
)
