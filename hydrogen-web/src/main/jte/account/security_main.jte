@param org.hydrogen.web.account.AccountSecurityPage page
<div class="pk-page">
    @if (page.notice() != null && !page.notice().isBlank())
        <div class="pk-banner pk-banner--${page.noticeTone()}" role="status">
            @template.layout.icon(name = "ok".equals(page.noticeTone()) ? "check" : "danger".equals(page.noticeTone()) ? "error" : "info")
            <span>${page.notice()}</span>
        </div>
    @endif

    <dl class="b3c-figures">
        <div class="${(page.phishingResistant() || page.activePasskeyCount() > 0 || page.secondFactorActive()) ? "pk-fig--ok" : "pk-fig--warn"}">
            <dt>Sign-in protection</dt>
            <dd>${page.protectionHeadline()}</dd>
        </div>
        <div>
            <dt>Active passkeys</dt>
            <dd class="b3c-num">${page.activePasskeyCount()} of ${page.maxPasskeysPerUser()}</dd>
        </div>
        <div class="${page.totpConfirmed() ? "pk-fig--ok" : ""}">
            <dt>Authenticator app</dt>
            <dd>${page.totpConfirmed() ? "Enrolled" : "Not set up"}</dd>
        </div>
    </dl>

    <div class="b3c-forms">
        <section class="b3c-box" aria-labelledby="pk-add-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pk-add-title">Add a passkey</h2>
                <span class="b3c-box__meta">Face ID, Touch ID, or security key</span>
            </div>
            <p class="pk-copy">Use a platform passkey on this device or a hardware security key to sign in without waiting for an email code or typing a six-digit code.</p>
            @if (page.hardwareKeyRequiredForUser())
                <p class="pk-policy-note">
                    @template.layout.icon(name = "policy")
                    <span>District policy requires a non-synced hardware security key with PIN or biometric verification for your role.</span>
                </p>
            @endif
            @if (!page.passkeysAllowedForUser())
                <p class="pk-copy">Passkey enrollment is currently turned off by your district administrator.</p>
            @elseif (!page.canRegisterMore())
                <p class="pk-copy">You have reached the district limit of <span class="b3c-num">${page.maxPasskeysPerUser()}</span> active passkeys. Revoke an unused key before adding another.</p>
            @else
                <noscript>
                    <p class="pk-copy">JavaScript is required to register a passkey or security key in your browser.</p>
                </noscript>
                <p class="pk-copy" data-pk-unsupported hidden>This browser does not support passkeys or security keys. Try a current browser on your laptop, tablet, or phone.</p>
                <div class="pk-register"
                     data-pk-register-box
                     data-pk-options-url="/account/security/passkeys/options"
                     data-pk-register-url="/account/security/passkeys/register"
                     data-pk-csrf-header="X-CSRF-TOKEN"
                     data-pk-csrf-token="${page.csrf() != null ? page.csrf().token() : ""}"
                     hidden>
                    <div class="pk-banner pk-banner--danger" data-pk-register-error role="alert" hidden>
                        @template.layout.icon(name = "error")
                        <span data-pk-register-error-text></span>
                    </div>
                    <div class="app-field">
                        <label class="app-field__label" for="pkLabelInput">Key label</label>
                        <input class="app-field__input" id="pkLabelInput" type="text" maxlength="100"
                               placeholder="Work laptop, iPhone, or YubiKey 5C"
                               data-pk-label-input>
                        <span class="app-field__hint">Shown in your security list so you can identify and revoke a lost device.</span>
                    </div>
                    <div class="pk-actions">
                        <button type="button" class="app-button app-button--main" data-pk-register-btn>
                            @template.layout.icon(name = "add")
                            <span data-pk-register-btn-text>Add a passkey</span>
                        </button>
                    </div>
                </div>
            @endif
        </section>

        <section class="b3c-box" aria-labelledby="pk-status-title">
            <div class="b3c-box__head">
                <h2 class="b3c-box__title" id="pk-status-title">Current session &amp; 2FA status</h2>
            </div>
            <dl class="pk-facts">
                <div><dt>Account</dt><dd data-pii-blur>${page.userEmail()}</dd></div>
                <div><dt>Signed in with</dt><dd>${page.currentAuthMethodLabel()}</dd></div>
                <div><dt>Second factor</dt><dd>${page.secondFactorActive() ? "Verified on this session" : "Not verified on this session"}</dd></div>
                <div><dt>Authenticator app (TOTP)</dt><dd>${page.totpConfirmed() ? "Confirmed" : "Not enrolled"}</dd></div>
                <div><dt>Unused recovery codes</dt><dd class="b3c-num">${page.unusedRecoveryCodes()}</dd></div>
                <div><dt>Relying party host</dt><dd class="b3c-num">${page.rpId()}</dd></div>
            </dl>
        </section>
    </div>

    <section class="b3c-box b3c-box--flush" aria-labelledby="pk-list-title">
        <div class="b3c-box__head">
            <h2 class="b3c-box__title" id="pk-list-title">Enrolled passkeys &amp; security keys</h2>
            <span class="b3c-box__meta">Bound to ${page.rpId()}</span>
        </div>
        @if (page.passkeys().isEmpty())
            <p class="b3c-box__empty">You haven't added a passkey or security key yet. Add one above for faster, phishing-resistant sign-in.</p>
        @else
            <div class="b3c-box__scroll">
                <table class="b3c-table-wide pk-table">
                    <caption class="b3c-sr-only">Passkeys and security keys registered to your account</caption>
                    <thead>
                        <tr>
                            <th scope="col">Label</th>
                            <th scope="col">Type</th>
                            <th scope="col">Verification</th>
                            <th scope="col">Added</th>
                            <th scope="col">Last used</th>
                            <th scope="col">Status</th>
                            <th scope="col"><span class="b3c-sr-only">Action</span></th>
                        </tr>
                    </thead>
                    <tbody>
                        @for (var key : page.passkeys())
                            !{String rowKey = "pk-" + key.id();
                              String formId = "pk-rename-form-" + key.id();}
                            <tr class="${!key.revoked() ? "b3c-inline-row" : ""}" data-inline-row="${!key.revoked() ? rowKey : null}">
                                <td class="admin-list__name" data-label="Label">
                                    <span data-inline-view>${key.label()}</span>
                                    @if (!key.revoked())
                                        <label class="b3c-sr-only" for="pk-label-${key.id()}">Passkey label</label>
                                        <input id="pk-label-${key.id()}" class="b3c-inline-input b3c-inline-input--wide" name="label" type="text" maxlength="100" value="${key.label()}" form="${formId}" data-inline-field required>
                                    @endif
                                </td>
                                <td data-label="Type">${key.typeSummary()}</td>
                                <td data-label="Verification">${key.uvCapable() ? "Biometric or PIN (UV)" : "Presence only (UP)"}</td>
                                <td class="b3c-num" data-label="Added">${key.createdAtDisplay()}</td>
                                <td class="b3c-num" data-label="Last used">${key.lastUsedAtDisplay()}</td>
                                <td data-label="Status">
                                    @if (key.cloneSuspected())
                                        <span class="b3c-chip b3c-chip--alert">@template.layout.icon(name = "warning")Clone alert · Revoked</span>
                                    @elseif (key.revoked())
                                        <span class="b3c-chip">@template.layout.icon(name = "block")Revoked</span>
                                    @else
                                        <span class="b3c-chip b3c-chip--ok">@template.layout.icon(name = "check")Active</span>
                                    @endif
                                </td>
                                <td class="b3c-table-wide__actions" data-label="Action">
                                    @if (!key.revoked())
                                        <form id="${formId}" method="post" action="/account/security/passkeys/rename" class="b3c-inline-form-anchor" data-inline-form="${rowKey}">
                                            @template.layout.csrf()
                                            <input type="hidden" name="passkeyId" value="${key.id()}">
                                        </form>
                                        <span class="b3c-inline-actions" data-inline-view>
                                            <button type="button" class="app-button app-button--text" data-inline-edit-toggle="${rowKey}" aria-expanded="false">@template.layout.icon(name = "edit")Rename</button>
                                            <form method="post" action="/account/security/passkeys/${key.id()}/revoke" class="pk-inline-form">
                                                @template.layout.csrf()
                                                <input type="hidden" name="rowVersion" value="${key.rowVersionBase64()}">
                                                <button type="submit" class="app-button app-button--text app-button--danger">Revoke</button>
                                            </form>
                                        </span>
                                        <span class="b3c-inline-actions" data-inline-field>
                                            <button type="submit" form="${formId}" class="app-button app-button--main b3c-inline-btn">@template.layout.icon(name = "save")Save</button>
                                            <button type="button" class="app-button app-button--standard b3c-inline-btn" data-inline-edit-cancel="${rowKey}">Cancel</button>
                                        </span>
                                    @else
                                        <span class="b3c-quiet" data-pii-blur>${key.revokedByLabel()}</span>
                                    @endif
                                </td>
                            </tr>
                        @endfor
                    </tbody>
                </table>
            </div>
        @endif
    </section>

    <section class="b3c-box b3c-box--flush" aria-labelledby="pk-events-title">
        <div class="b3c-box__head">
            <h2 class="b3c-box__title" id="pk-events-title">Recent sign-in security activity</h2>
            <span class="b3c-box__meta">Last 10 events</span>
        </div>
        @if (page.recentEvents().isEmpty())
            <p class="b3c-box__empty">No passkey activity recorded yet.</p>
        @else
            <div class="b3c-box__scroll">
                <table class="b3c-table-wide pk-table">
                    <caption class="b3c-sr-only">Recent security events for your account</caption>
                    <thead>
                        <tr>
                            <th scope="col">When</th>
                            <th scope="col">Event</th>
                            <th scope="col">Outcome</th>
                            <th scope="col">Details</th>
                        </tr>
                    </thead>
                    <tbody>
                        @for (var ev : page.recentEvents())
                            <tr>
                                <td class="b3c-num" data-label="When">${ev.createdAtDisplay()}</td>
                                <td data-label="Event">${ev.eventLabel()}</td>
                                <td data-label="Outcome">
                                    <span class="b3c-chip ${ev.chipClass()}">${ev.outcomeLabel()}</span>
                                </td>
                                <td data-label="Details">${ev.detailSummary()}</td>
                            </tr>
                        @endfor
                    </tbody>
                </table>
            </div>
        @endif
    </section>
</div>
<script src="/js/passkeys.js" defer nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}"></script>
