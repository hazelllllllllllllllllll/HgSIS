@import java.util.List
@import org.hydrogen.web.ui.shell.UiShellContext.FlagSlot
@param org.hydrogen.web.security.StepUpAuthController.StepUpPage page
@template.layout.b3c_shell(
    pageTitle = "Confirm Your Identity",
    districtName = page.districtName(),
    schoolName = "Step-Up Verification",
    privacyBlurred = page.privacyBlurred(),
    currentPath = "/security/step-up",
    activeModule = "Account Security",
    heading = "Confirm Your Identity",
    focusMode = true,
    extraCss = "/css/zero_trust.css",
    stepper = @`<span class="b3c-list-meta">Protected action window: <b class="b3c-num">${page.stepUpWindowMinutes()} min</b></span>`,
    headerActions = @`
        <a class="app-button app-button--standard" href="/account/sessions">@template.layout.icon(name = "devices")Active Sessions</a>
        <a class="app-button app-button--standard" href="/home">@template.layout.icon(name = "arrow_back")Cancel</a>
    `,
    main = @`
        <div class="zt-page">
            <section class="b3c-box zt-hero" aria-labelledby="zt-stepup-heading">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="zt-stepup-heading">Re-authentication required</h2>
                    @template.layout.status_icon(
                        kind = page.stepUpFresh() ? "verified" : "warn",
                        label = page.stepUpFresh() ? "Recent verification active on this session" : "Fresh verification required before proceeding",
                        shortText = page.stepUpFresh() ? "Verified" : "Step-up required"
                    )
                </div>
                <p class="zt-lead">Your district's Zero-Trust security policy requires fresh identity confirmation before accessing sensitive exports, role changes, sealed student records, or security controls. Once confirmed, this session stays elevated for <b class="b3c-num">${page.stepUpWindowMinutes()}</b> minutes.</p>
                <div class="zt-hero__meta">
                    <span class="zt-pill">Destination: <span class="b3c-num">${page.nextPath()}</span></span>
                    @template.layout.flag_strip(slots = List.of(
                        FlagSlot.of("sec_certified", "Authenticator", page.hasTotp() ? "Authenticator app enrolled" : "Authenticator app not enrolled", page.hasTotp()),
                        FlagSlot.of("channel_email", "Email code", "One-time email verification code available", true),
                        FlagSlot.of("flag_current", "Active session", "Current browser session (" + page.deviceLabel() + ")", true)
                    ))
                </div>
            </section>

            @if (page.errorMessage() != null && !page.errorMessage().isBlank())
                <div class="zt-banner zt-banner--danger" role="alert">
                    @template.layout.icon(name = "error")
                    <span>${page.errorMessage()}</span>
                </div>
            @endif

            @if (page.noticeMessage() != null && !page.noticeMessage().isBlank())
                <div class="zt-banner zt-banner--ok" role="status">
                    @template.layout.icon(name = "check")
                    <span>${page.noticeMessage()}</span>
                </div>
            @endif

            <div class="b3c-forms zt-grid">
                @if (page.hasTotp())
                    <section class="b3c-box zt-card" aria-labelledby="zt-totp-title">
                        <div class="b3c-box__head">
                            <h2 class="b3c-box__title" id="zt-totp-title">Authenticator app code</h2>
                            @template.layout.status_icon(kind = "verified", label = "Recommended verification factor", shortText = "Recommended")
                        </div>
                        <p class="zt-copy">Enter the current six-digit code from your authenticator app to confirm your identity immediately.</p>
                        <form method="post" action="/security/step-up/totp" class="zt-form">
                            @template.layout.csrf()
                            <input type="hidden" name="next" value="${page.nextPath()}">
                            <div class="app-field">
                                <label class="app-field__label" for="zt-totp-code">Six-digit authenticator code</label>
                                <input class="app-field__input b3c-num" id="zt-totp-code" name="code" type="text"
                                       inputmode="numeric" pattern="[0-9]{6}" maxlength="6"
                                       autocomplete="one-time-code" placeholder="000000" required autofocus>
                                <span class="app-field__hint">Codes refresh every 30 seconds in your authenticator app.</span>
                            </div>
                            <div class="zt-actions">
                                <button type="submit" class="app-button app-button--main">
                                    @template.layout.icon(name = "verified")Verify &amp; Continue
                                </button>
                            </div>
                        </form>
                    </section>
                @endif

                <section class="b3c-box zt-card" aria-labelledby="zt-email-title">
                    <div class="b3c-box__head">
                        <h2 class="b3c-box__title" id="zt-email-title">Email verification code</h2>
                        @template.layout.status_icon(
                            kind = page.emailSent() ? "pending" : "neutral",
                            label = page.emailSent() ? "Code sent to your district email" : "Send a one-time six-digit email code",
                            shortText = page.emailSent() ? "Code sent" : "One-time code"
                        )
                    </div>
                    <p class="zt-copy">Send a six-digit verification code to <strong data-pii-blur>${page.userEmail()}</strong> and enter it below.</p>
                    <form method="post" action="/security/step-up/email-send" class="zt-form zt-form--inline-action">
                        @template.layout.csrf()
                        <input type="hidden" name="next" value="${page.nextPath()}">
                        <div class="zt-actions">
                            <button type="submit" class="app-button app-button--standard">
                                @template.layout.icon(name = "mail")${page.emailSent() ? "Resend verification code" : "Send verification code"}
                            </button>
                        </div>
                    </form>

                    <form method="post" action="/security/step-up/email-verify" class="zt-form">
                        @template.layout.csrf()
                        <input type="hidden" name="next" value="${page.nextPath()}">
                        <div class="app-field">
                            <label class="app-field__label" for="zt-email-code">Six-digit email code</label>
                            <input class="app-field__input b3c-num" id="zt-email-code" name="code" type="text"
                                   inputmode="numeric" pattern="[0-9]{6}" maxlength="6"
                                   autocomplete="one-time-code" placeholder="000000" required>
                            <span class="app-field__hint">One-time email codes expire after 10 minutes.</span>
                        </div>
                        <div class="zt-actions">
                            <button type="submit" class="app-button app-button--main">
                                @template.layout.icon(name = "check")Confirm Email Code
                            </button>
                        </div>
                    </form>
                </section>
            </div>

            <section class="b3c-box zt-card" aria-labelledby="zt-session-context-title">
                <div class="b3c-box__head">
                    <h2 class="b3c-box__title" id="zt-session-context-title">Current session details</h2>
                    <span class="b3c-box__meta">Audit-logged verification</span>
                </div>
                <dl class="b3c-figures">
                    <div>
                        <dt>Signed-in account</dt>
                        <dd data-pii-blur>${page.userDisplayName()}</dd>
                    </div>
                    <div>
                        <dt>Current device</dt>
                        <dd>${page.deviceLabel()}</dd>
                    </div>
                    <div>
                        <dt>Network prefix</dt>
                        <dd class="b3c-num" data-pii-blur>${page.ipPrefix()}</dd>
                    </div>
                    <div>
                        <dt>Sign-in method</dt>
                        <dd>${page.authMethodLabel()}</dd>
                    </div>
                    <div>
                        <dt>Last step-up check</dt>
                        <dd class="b3c-num">${page.lastStepUpDisplay()}</dd>
                    </div>
                </dl>
            </section>
        </div>
    `
)
