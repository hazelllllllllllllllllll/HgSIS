@param org.hydrogen.web.security.SecondFactorPage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="same-origin">
    <title>Second step</title>
    !{var brandThemeHref = org.hydrogen.web.ui.shell.UiShellContext.brandThemeCssHref();}
    <link rel="stylesheet" href="/css/b3c.css">
    @if(brandThemeHref != null)
        <link rel="stylesheet" href="${brandThemeHref}">
    @endif
    <link rel="stylesheet" href="/css/auth.css">
    <script src="/js/auth.js" defer nonce="${page.nonce()}"></script>
    @if(page.hasPasskeySecondFactor() && !page.recoveryMode())
        <script src="/js/passkeys.js" defer nonce="${page.nonce()}"></script>
    @endif
</head>
<body class="${org.hydrogen.web.ui.shell.UiShellContext.districtAccentBodyClass()} h-auth-page">
<a class="b3c-skip" href="#b3c-main">Skip to second step</a>
<div class="h-auth-shell">
    <aside class="h-auth-hero" aria-label="Two-step verification help">
        <svg class="h-auth-chevrons" viewBox="0 0 760 900" preserveAspectRatio="xMaxYMid slice" aria-hidden="true" focusable="false">
            <polygon class="h-auth-chevrons__band-primary" points="290,-40 480,-40 770,450 480,940 290,940 580,450"></polygon>
            <polygon class="h-auth-chevrons__band-secondary" points="110,-40 230,-40 520,450 230,940 110,940 400,450"></polygon>
            <polyline class="h-auth-chevrons__line-primary" points="420,-40 710,450 420,940"></polyline>
            <polyline class="h-auth-chevrons__line-secondary" points="250,-40 540,450 250,940"></polyline>
        </svg>
        <nav class="h-auth-rail" aria-label="Two-step verification guidance">
            <div class="h-auth-rail__item">
                <details class="h-auth-rail__details">
                    <summary class="h-auth-rail__row">
                        <span class="h-auth-rail__text">
                            <span class="h-auth-rail__title">Authenticator apps</span>
                            <span class="h-auth-rail__sub">Six-digit verification codes</span>
                        </span>
                        <span class="h-auth-arrow h-auth-arrow--disclosure" aria-hidden="true"></span>
                    </summary>
                    <p class="h-auth-rail__drawer">Use any standard authenticator app on your phone or password manager to scan the QR code or enter the setup key.</p>
                </details>
            </div>
            <div class="h-auth-rail__item">
                <details class="h-auth-rail__details">
                    <summary class="h-auth-rail__row">
                        <span class="h-auth-rail__text">
                            <span class="h-auth-rail__title">Lost device or recovery codes</span>
                            <span class="h-auth-rail__sub">Signing in without your phone</span>
                        </span>
                        <span class="h-auth-arrow h-auth-arrow--disclosure" aria-hidden="true"></span>
                    </summary>
                    <p class="h-auth-rail__drawer">Enter one of your single-use recovery codes in the code field, or contact your district IT helpdesk to reset your second step.</p>
                </details>
            </div>
            <div class="h-auth-rail__item">
                <a class="h-auth-rail__row" href="/sign-in">
                    <span class="h-auth-rail__text">
                        <span class="h-auth-rail__title">Use a different account</span>
                        <span class="h-auth-rail__sub">Return to district sign-in</span>
                    </span>
                    <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                </a>
            </div>
        </nav>
    </aside>

    <main class="h-auth-panel" id="b3c-main">
        <div class="h-auth-panel__inner">
            <div class="h-auth-top">
                <span class="h-auth-arrow h-auth-arrow--motif" aria-hidden="true"></span>
            </div>

            <div class="h-auth-content">
                <div class="h-auth-loader" data-auth-loader aria-hidden="true">
                    <span></span><span></span><span></span><span></span><span></span>
                </div>
                @if(page.districtName() != null && !page.districtName().isBlank())
                    <p class="h-auth-field__label">${page.districtName()}</p>
                @endif

                @if(page.recoveryMode())
                    <div class="h-auth-step-head">
                        <a class="h-auth-back" href="/sign-in" aria-label="Start over">
                            <span class="h-auth-arrow h-auth-arrow--back" aria-hidden="true"></span>
                        </a>
                        <h1 class="h-auth-title">save recovery codes</h1>
                    </div>
                    <p class="h-auth-notice">Your authenticator is ready. If you ever lose your phone, each code below signs you in once. Save them somewhere safe — we won't show them again.</p>
                    <ol class="h-auth-codes">
                        @for(var code : page.recoveryCodes())
                            <li><code data-recovery-code>${code}</code></li>
                        @endfor
                    </ol>
                    <a class="h-auth-btn h-auth-btn--primary" href="/">
                        <span>Continue</span>
                        <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                    </a>
                @elseif(page.enrolMode())
                    <div class="h-auth-step-head">
                        <a class="h-auth-back" href="/sign-in" aria-label="Start over">
                            <span class="h-auth-arrow h-auth-arrow--back" aria-hidden="true"></span>
                        </a>
                        <h1 class="h-auth-title">set up second step</h1>
                    </div>
                    @if(page.error() != null)
                        <p class="h-auth-error" role="alert">
                            <span class="h-auth-error__icon" aria-hidden="true"></span>
                            <span>${page.error()}</span>
                        </p>
                    @endif
                    <p class="h-auth-notice">${page.displayName()}, your district asks for a second step. Scan this QR code or enter the setup key in an authenticator app, then enter the six-digit code it shows.</p>
                    !{var qrUri = page.qrCodeDataUri();}
                    @if(qrUri != null)
                        <p class="h-auth-enrol-link">
                            <img src="${qrUri}" width="180" height="180" alt="QR code to scan with your authenticator app">
                        </p>
                    @endif
                    <code class="h-auth-secret" data-totp-secret="${page.secret()}">${page.secret()}</code>
                    <p class="h-auth-enrol-link"><a class="h-auth-link" href="${page.otpauthUri()}">Open in an authenticator app on this device</a></p>
                    <form class="h-auth-form" method="post" action="/sign-in/verify-2fa/enrol" data-auth-form>
                        @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                        <label class="h-auth-field" for="enrolCodeInput">
                            <span class="h-auth-field__label">Code from the app</span>
                            <input class="h-auth-input h-auth-input--code" id="enrolCodeInput" name="code" inputmode="numeric" pattern="[0-9]{6}" maxlength="6" autocomplete="one-time-code" required autofocus data-auth-otp>
                        </label>
                        <button type="submit" class="h-auth-btn h-auth-btn--primary">
                            <span>Turn on and sign in</span>
                            <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                        </button>
                    </form>
                    @if(page.hasPasskeySecondFactor())
                        <div class="h-auth-passkey"
                             data-passkey-box
                             data-passkey-mode="step-up"
                             data-passkey-options-url="/sign-in/verify-2fa/passkey/options"
                             data-passkey-verify-url="/sign-in/verify-2fa/passkey/verify"
                             data-passkey-csrf-header="X-CSRF-TOKEN"
                             data-passkey-csrf-token="${page.csrf() != null ? page.csrf().token() : ""}"
                             hidden>
                            <div class="h-auth-divider" role="separator"><span>Or security key</span></div>
                            <p class="h-auth-error" data-passkey-error role="alert" hidden>
                                <span class="h-auth-error__icon" aria-hidden="true"></span>
                                <span data-passkey-error-text></span>
                            </p>
                            <button type="button" class="h-auth-sso h-auth-passkey__btn" data-passkey-signin>
                                <span class="h-auth-sso__lead">
                                    <svg class="h-auth-sso__brand" viewBox="0 0 16 16" aria-hidden="true" focusable="false">
                                        <circle cx="5.5" cy="7.5" r="3.5" fill="none" stroke="currentColor" stroke-width="1.6"></circle>
                                        <path d="M8.8 7.5H15v2.2h-1.8V8.8h-1.6v1.4h-1.6V8.8H8.8" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linejoin="miter"></path>
                                    </svg>
                                    <span data-passkey-label>Use a security key or passkey</span>
                                </span>
                                <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                            </button>
                        </div>
                    @endif
                    <p class="h-auth-secondary"><a class="h-auth-link" href="/sign-in">Start over</a></p>
                @else
                    <div class="h-auth-step-head">
                        <a class="h-auth-back" href="/sign-in" aria-label="Start over">
                            <span class="h-auth-arrow h-auth-arrow--back" aria-hidden="true"></span>
                        </a>
                        <h1 class="h-auth-title">second step</h1>
                    </div>
                    @if(page.error() != null)
                        <p class="h-auth-error" role="alert">
                            <span class="h-auth-error__icon" aria-hidden="true"></span>
                            <span>${page.error()}</span>
                        </p>
                    @endif
                    <p class="h-auth-notice">${page.displayName()}, enter the six-digit code from your authenticator app, or one of your recovery codes.</p>
                    <form class="h-auth-form" method="post" action="/sign-in/verify-2fa" data-auth-form>
                        @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                        <label class="h-auth-field" for="totpCodeInput">
                            <span class="h-auth-field__label">Code</span>
                            <input class="h-auth-input h-auth-input--totp" id="totpCodeInput" name="code" autocomplete="one-time-code" maxlength="16" required autofocus>
                        </label>
                        <button type="submit" class="h-auth-btn h-auth-btn--primary">
                            <span>Sign in</span>
                            <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                        </button>
                    </form>
                    @if(page.hasPasskeySecondFactor())
                        <div class="h-auth-passkey"
                             data-passkey-box
                             data-passkey-mode="step-up"
                             data-passkey-options-url="/sign-in/verify-2fa/passkey/options"
                             data-passkey-verify-url="/sign-in/verify-2fa/passkey/verify"
                             data-passkey-csrf-header="X-CSRF-TOKEN"
                             data-passkey-csrf-token="${page.csrf() != null ? page.csrf().token() : ""}"
                             hidden>
                            <div class="h-auth-divider" role="separator"><span>Or security key</span></div>
                            <p class="h-auth-error" data-passkey-error role="alert" hidden>
                                <span class="h-auth-error__icon" aria-hidden="true"></span>
                                <span data-passkey-error-text></span>
                            </p>
                            <button type="button" class="h-auth-sso h-auth-passkey__btn" data-passkey-signin>
                                <span class="h-auth-sso__lead">
                                    <svg class="h-auth-sso__brand" viewBox="0 0 16 16" aria-hidden="true" focusable="false">
                                        <circle cx="5.5" cy="7.5" r="3.5" fill="none" stroke="currentColor" stroke-width="1.6"></circle>
                                        <path d="M8.8 7.5H15v2.2h-1.8V8.8h-1.6v1.4h-1.6V8.8H8.8" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linejoin="miter"></path>
                                    </svg>
                                    <span data-passkey-label>Use a security key or passkey</span>
                                </span>
                                <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                            </button>
                        </div>
                    @endif
                    <p class="h-auth-secondary"><a class="h-auth-link" href="/sign-in">Start over</a></p>
                @endif
            </div>

            <footer class="h-auth-footer" data-auth-footer hidden>
                <button type="button" class="h-auth-util" data-auth-toggle="dark" aria-pressed="false">Dark mode</button>
                <button type="button" class="h-auth-util" data-auth-toggle="contrast" aria-pressed="false">High contrast</button>
            </footer>
        </div>
    </main>
</div>
</body>
</html>
