@import org.hydrogen.web.portals.StudentPortalAccountPageModels.StudentPortalTabPage
@param StudentPortalTabPage page
@template.students.frame(
    frame = page.frame(),
    extraCss = "/css/students.css,/css/student_portal_onboarding.css",
    main = @`
        <div class="spo-page">
            @if (page.conflictReason() != null)
                <div class="spo-banner spo-banner--danger" role="alert">
                    <div class="spo-banner__body">
                        @template.layout.icon(name = "error")
                        <div>
                            <p class="spo-banner__title">Student portal request could not be completed</p>
                            <p class="spo-banner__text">${page.conflictReason()}</p>
                        </div>
                    </div>
                </div>
            @elseif (page.notice() != null)
                <div class="spo-banner spo-banner--ok" role="status">
                    <div class="spo-banner__body">
                        @template.layout.icon(name = "check_circle")
                        <div>
                            <p class="spo-banner__title">${page.notice()}</p>
                        </div>
                    </div>
                </div>
            @endif

            <div class="b3c-cols">
                <section class="b3c-box" aria-labelledby="spo-account-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="spo-account-title">@template.layout.icon(name = "login")Student portal access</h2>
                        <span class="${page.statusChipClass()}">@template.layout.icon(name = page.statusIcon())${page.statusLabel()}</span>
                    </div>

                    <dl class="spo-kv">
                        <dt>Linked login email</dt>
                        <dd>
                            @if (page.linkedEmail() != null && !page.linkedEmail().isBlank())
                                <span class="app-code" data-pii-blur>${page.linkedEmail()}</span>
                            @else
                                <span class="b3c-quiet">Not on file</span>
                            @endif
                        </dd>
                        <dt>Sign-in method</dt>
                        <dd>
                            <span class="b3c-chip b3c-chip--info">${page.authModeLabel()}</span>
                            <p class="spo-field-hint">${page.authModeHint()}</p>
                        </dd>
                        <dt>Account state</dt>
                        <dd>
                            @if (page.enabled())
                                Active@if (page.provisionedAtText() != null) · Enabled <span class="b3c-num">${page.provisionedAtText()}</span>@endif
                                @if (page.provisionedByName() != null) by ${page.provisionedByName()}@endif
                            @elseif (page.revoked())
                                Revoked@if (page.revokedAtText() != null) <span class="b3c-num">${page.revokedAtText()}</span>@endif
                                @if (page.revokedByName() != null) by ${page.revokedByName()}@endif
                            @else
                                Not yet enabled
                            @endif
                            @if (page.legacyCustomFieldOnly())
                                <p class="spo-field-hint">Linked through legacy custom field metadata. Re-enable below to record full provisioning metadata.</p>
                            @endif
                        </dd>
                        <dt>Last sign-in</dt>
                        <dd class="b3c-num">
                            @if (page.lastSignInText() != null)
                                ${page.lastSignInText()}
                            @else
                                <span class="b3c-quiet">Never signed in</span>
                            @endif
                        </dd>
                        <dt>Welcome email</dt>
                        <dd class="b3c-num">
                            @if (page.lastInviteSentText() != null)
                                Sent ${page.lastInviteSentText()}
                            @else
                                <span class="b3c-quiet">Not sent</span>
                            @endif
                        </dd>
                    </dl>

                    @if (!page.canManage())
                        <p class="b3c-note">You have read-only access to student portal status. Contact a registrar or building administrator to enable or revoke this account.</p>
                    @elseif (!page.studentActive())
                        <p class="b3c-note">Portal access can only be enabled for active student records.</p>
                    @elseif (!page.enabled())
                        <form method="post" action="/students/${page.frame().student().id()}/portal-access/enable" class="spo-form-grid">
                            @template.layout.csrf()
                            <input type="hidden" name="q" value="${page.frame().q()}">
                            <div class="app-field spo-form-grid__full">
                                <label class="app-field__label" for="spo-login-email">Student login email</label>
                                <input id="spo-login-email"
                                       name="email"
                                       type="email"
                                       class="app-field__input app-code${page.conflictReason() != null ? " app-field__input--error" : ""}"
                                       value="${page.suggestedOrSubmittedEmail()}"
                                       placeholder="student@students.district.org"
                                       required
                                       maxlength="320"
                                       autocomplete="off"
                                       data-pii-blur>
                                <p class="spo-field-hint">Must be unique across all student, guardian, and staff accounts.</p>
                            </div>
                            <div class="app-check spo-form-grid__full">
                                <input id="spo-send-welcome"
                                       class="app-check__input"
                                       type="checkbox"
                                       name="sendWelcomeEmail"
                                       value="true"
                                       checked="${page.smtpConfigured()}"
                                       disabled="${!page.smtpConfigured()}">
                                <label for="spo-send-welcome">Send welcome email with Student Portal sign-in instructions</label>
                                @if (!page.smtpConfigured())
                                    <p class="spo-field-hint">Email relay is not configured; the account will be enabled without sending an email.</p>
                                @endif
                            </div>
                            <div class="spo-form-actions">
                                <button type="submit" class="app-button app-button--main">
                                    @template.layout.icon(name = "person_add")${page.revoked() ? "Re-enable student portal" : "Enable student portal"}
                                </button>
                            </div>
                        </form>
                    @else
                        @if (page.smtpConfigured())
                            <div class="spo-action-strip">
                                <form method="post" action="/students/${page.frame().student().id()}/portal-access/resend-welcome" class="spo-inline-form">
                                    @template.layout.csrf()
                                    <input type="hidden" name="q" value="${page.frame().q()}">
                                    <button type="submit" class="app-button app-button--standard">
                                        @template.layout.icon(name = "mail")Resend welcome email
                                    </button>
                                </form>
                            </div>
                        @endif

                        <details class="b3c-details">
                            <summary>@template.layout.icon(name = "person_remove")Revoke student portal access</summary>
                            <div class="b3c-details__body">
                                <p class="spo-field-hint">Revoking disables this student portal account immediately, clears portal access links, and ends active browser sessions.</p>
                                <form method="post" action="/students/${page.frame().student().id()}/portal-access/revoke" class="spo-form-grid">
                                    @template.layout.csrf()
                                    <input type="hidden" name="q" value="${page.frame().q()}">
                                    <div class="spo-form-actions">
                                        <button type="submit" class="app-button app-button--danger">
                                            @template.layout.icon(name = "person_remove")Revoke portal access
                                        </button>
                                    </div>
                                </form>
                            </div>
                        </details>
                    @endif
                </section>

                <aside class="b3c-box" aria-labelledby="spo-guardrails-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="spo-guardrails-title">@template.layout.icon(name = "info")Sign-in &amp; privacy guardrails</h2>
                    </div>
                    <ul class="spo-guardrails">
                        <li>Student logins are strictly separate from staff and guardian accounts.</li>
                        <li>District OIDC single sign-on is honored automatically when the student email domain is managed by an enabled identity provider.</li>
                        <li>Every enable, email notice, and revocation is written to the immutable change audit trail.</li>
                        <li>Revoking ends active student portal sessions right away without affecting guardian portal access.</li>
                    </ul>
                    <div class="spo-action-strip">
                        <a class="app-button app-button--standard" href="/students/${page.frame().student().id()}/first-day-sheet/pdf">
                            @template.layout.icon(name = "description")Print First Day Sheet
                        </a>
                        @if (page.canOpenBulkConsole())
                            <a class="app-button app-button--standard" href="/portals/invitations/students">
                                @template.layout.icon(name = "group_add")Bulk student provisioning
                            </a>
                        @endif
                    </div>
                </aside>
            </div>
        </div>
    `
)
