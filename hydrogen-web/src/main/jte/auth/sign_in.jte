@param org.hydrogen.web.security.SignInPage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="same-origin">
    <title>Sign in</title>
    <link rel="stylesheet" href="/css/b3c.css">
    !{String brandThemeHref = org.hydrogen.web.ui.shell.UiShellContext.brandThemeCssHref();}
    !{String districtLogoUrl = org.hydrogen.web.ui.shell.UiShellContext.districtLogoUrl();}
    !{var effectiveSignInDistrict = org.hydrogen.web.ui.shell.UiShellContext.resolveDistrictName(page.districtName());}
    !{boolean hasSignInDistrict = effectiveSignInDistrict != null && !effectiveSignInDistrict.isBlank();}
    @if(brandThemeHref != null)
        <link rel="stylesheet" href="${brandThemeHref}">
    @endif
    <link rel="stylesheet" href="/css/auth.css">
    <script src="/js/auth.js" defer nonce="${page.nonce()}"></script>
    @if(page.passkeysEnabled() && !page.codeStep())
        <script src="/js/passkeys.js" defer nonce="${page.nonce()}"></script>
    @endif
</head>
<body class="${org.hydrogen.web.ui.shell.UiShellContext.districtAccentBodyClass()} h-auth-page">
<a class="b3c-skip" href="#b3c-main">Skip to sign in</a>
<div class="h-auth-shell">
    <aside class="h-auth-hero" aria-label="Portal access">
        <svg class="h-auth-chevrons" viewBox="0 0 760 900" preserveAspectRatio="xMaxYMid slice" aria-hidden="true" focusable="false">
            <polygon class="h-auth-chevrons__band-primary" points="290,-40 480,-40 770,450 480,940 290,940 580,450"></polygon>
            <polygon class="h-auth-chevrons__band-secondary" points="110,-40 230,-40 520,450 230,940 110,940 400,450"></polygon>
            <polyline class="h-auth-chevrons__line-primary" points="420,-40 710,450 420,940"></polyline>
            <polyline class="h-auth-chevrons__line-secondary" points="250,-40 540,450 250,940"></polyline>
        </svg>
        @if(districtLogoUrl != null)
            <div class="h-auth-hero-brand h-auth-hero-brand--wide-only">
                <span class="h-auth-hero-brand__frame"><img class="h-auth-hero-brand__logo" src="${districtLogoUrl}" alt=""></span>
                @if(hasSignInDistrict)
                    <span class="h-auth-hero-brand__name">${effectiveSignInDistrict}</span>
                @endif
            </div>
        @endif
        <nav class="h-auth-rail" aria-label="Portal access options">
            <div class="h-auth-rail__item">
                @if(page.codeStep())
                    <a class="h-auth-rail__row" href="/sign-in#emailInput">
                        <span class="h-auth-rail__text">
                            <span class="h-auth-rail__title">Parent Portal</span>
                            <span class="h-auth-rail__sub">Email code access</span>
                        </span>
                        <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                    </a>
                @else
                    <a class="h-auth-rail__row" href="#emailInput" data-auth-parent-portal>
                        <span class="h-auth-rail__text">
                            <span class="h-auth-rail__title">Parent Portal</span>
                            <span class="h-auth-rail__sub">Email code access</span>
                        </span>
                        <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                    </a>
                @endif
            </div>
            <div class="h-auth-rail__item">
                <details class="h-auth-rail__details">
                    <summary class="h-auth-rail__row">
                        <span class="h-auth-rail__text">
                            <span class="h-auth-rail__title">First-time guardian access</span>
                            <span class="h-auth-rail__sub">Updating your email on file</span>
                        </span>
                        <span class="h-auth-arrow h-auth-arrow--disclosure" aria-hidden="true"></span>
                    </summary>
                    <p class="h-auth-rail__drawer">Contact your student's school front desk to add or update the guardian email address linked to Parent Portal.</p>
                </details>
            </div>
            <div class="h-auth-rail__item">
                <details class="h-auth-rail__details">
                    <summary class="h-auth-rail__row">
                        <span class="h-auth-rail__text">
                            <span class="h-auth-rail__title">Account help</span>
                            <span class="h-auth-rail__sub">SSO &amp; authenticator resets</span>
                        </span>
                        <span class="h-auth-arrow h-auth-arrow--disclosure" aria-hidden="true"></span>
                    </summary>
                    <p class="h-auth-rail__drawer">Reach your school front desk for guardian access, or your IT helpdesk for Microsoft, Google, or 2FA resets.</p>
                </details>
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
                @if(districtLogoUrl != null)
                    <div class="h-auth-brand-lockup">
                        <span class="h-auth-brand-lockup__frame"><img class="h-auth-brand-lockup__logo" src="${districtLogoUrl}" alt=""></span>
                        @if(hasSignInDistrict)
                            <span class="h-auth-brand-lockup__name">${effectiveSignInDistrict}</span>
                        @endif
                    </div>
                @elseif(hasSignInDistrict)
                    <p class="h-auth-field__label">${effectiveSignInDistrict}</p>
                @endif

                @if(page.codeStep())
                    <div class="h-auth-step-head">
                        <a class="h-auth-back" href="/sign-in" aria-label="Back to sign in">
                            <span class="h-auth-arrow h-auth-arrow--back" aria-hidden="true"></span>
                        </a>
                        <h1 class="h-auth-title">enter code</h1>
                    </div>
                    @if(page.error() != null)
                        <p class="h-auth-error" role="alert">
                            <span class="h-auth-error__icon" aria-hidden="true"></span>
                            <span>${page.error()}</span>
                        </p>
                    @endif
                    <p class="h-auth-notice">If <b>${page.email()}</b> matches an account on file, a six-digit code is on its way. It works once, for 10 minutes.</p>
                    <form class="h-auth-form" method="post" action="/sign-in/email/verify" data-auth-form>
                        @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                        <input type="hidden" name="email" value="${page.email()}">
                        <label class="h-auth-field" for="otpCodeInput">
                            <span class="h-auth-field__label">Six-digit code</span>
                            <input class="h-auth-input h-auth-input--code" id="otpCodeInput" name="code" inputmode="numeric" pattern="[0-9]{6}" maxlength="6" autocomplete="one-time-code" required autofocus data-auth-otp>
                        </label>
                        <button type="submit" class="h-auth-btn h-auth-btn--primary">
                            <span>Continue</span>
                            <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                        </button>
                    </form>
                    <p class="h-auth-secondary"><a class="h-auth-link" href="/sign-in">Use a different email</a></p>
                @else
                    <h1 class="h-auth-title">sign in</h1>
                    @if(page.error() != null)
                        <p class="h-auth-error" role="alert">
                            <span class="h-auth-error__icon" aria-hidden="true"></span>
                            <span>${page.error()}</span>
                        </p>
                    @endif
                    @if(!page.providers().isEmpty())
                        <ul class="h-auth-providers">
                            !{var providerIndex = 0;}
                            @for(var provider : page.providers())
                                !{var providerLower = provider.name() == null ? "" : provider.name().toLowerCase(java.util.Locale.ROOT);}
                                !{var ssoClass = providerIndex == 0 ? "h-auth-sso h-auth-sso--primary" : "h-auth-sso";}
                                <li>
                                    <a class="${ssoClass}" href="${provider.href()}">
                                        <span class="h-auth-sso__lead">
                                            @if(providerLower.contains("microsoft") || providerLower.contains("entra"))
                                                <svg class="h-auth-sso__brand" viewBox="0 0 16 16" aria-hidden="true" focusable="false">
                                                    <rect x="1" y="1" width="6.5" height="6.5" fill="currentColor"></rect>
                                                    <rect x="8.5" y="1" width="6.5" height="6.5" fill="currentColor"></rect>
                                                    <rect x="1" y="8.5" width="6.5" height="6.5" fill="currentColor"></rect>
                                                    <rect x="8.5" y="8.5" width="6.5" height="6.5" fill="currentColor"></rect>
                                                </svg>
                                            @elseif(providerLower.contains("google"))
                                                <svg class="h-auth-sso__brand" viewBox="0 0 16 16" aria-hidden="true" focusable="false">
                                                    <path fill="currentColor" d="M15.5 8.2c0-.6-.05-1.15-.15-1.7H8v3.1h4.2c-.2 1-.78 1.86-1.65 2.43v2.02h2.66c1.56-1.44 2.29-3.56 2.29-5.85zM8 15.8c2.16 0 3.97-.72 5.29-1.94l-2.66-2.02c-.72.48-1.64.77-2.63.77-2.03 0-3.75-1.37-4.36-3.21H.9v2.08A7.99 7.99 0 0 0 8 15.8zM3.64 9.4A4.78 4.78 0 0 1 3.39 8c0-.49.09-.96.25-1.4V4.52H.9A7.99 7.99 0 0 0 .02 8c0 1.29.31 2.51.88 3.48L3.64 9.4zM8 3.39c1.17 0 2.22.4 3.05 1.19l2.29-2.29C11.96 1.01 10.16.2 8 .2 4.86.2 2.14 2 .9 4.52l2.74 2.08C4.25 4.76 5.97 3.39 8 3.39z"></path>
                                                </svg>
                                            @endif
                                            <span>${provider.name()}</span>
                                        </span>
                                        <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                                    </a>
                                </li>
                                !{providerIndex++;}
                            @endfor
                        </ul>
                        <div class="h-auth-divider" role="separator"><span>Or email code</span></div>
                    @endif
                    <form class="h-auth-form" method="post" action="/sign-in/email" data-auth-form>
                        @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                        <label class="h-auth-field" for="emailInput">
                            <span class="h-auth-field__label">Email address</span>
                            <input class="h-auth-input" id="emailInput" type="email" name="email" autocomplete="${page.passkeysEnabled() ? "username webauthn" : "username"}" required>
                        </label>
                        <button type="submit" class="h-auth-btn h-auth-btn--primary">
                            <span>Email me a code</span>
                            <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                        </button>
                    </form>
                    @if(page.passkeysEnabled())
                        <div class="h-auth-passkey"
                             data-passkey-box
                             data-passkey-options-url="/sign-in/passkey/options"
                             data-passkey-verify-url="/sign-in/passkey/verify"
                             data-passkey-csrf-header="X-CSRF-TOKEN"
                             data-passkey-csrf-token="${page.csrf() != null ? page.csrf().token() : ""}"
                             hidden>
                            <div class="h-auth-divider" role="separator"><span>Or passkey</span></div>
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
                                    <span data-passkey-label>Sign in with a passkey</span>
                                </span>
                                <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                            </button>
                        </div>
                    @endif

                    <details class="h-auth-more">
                        <summary class="h-auth-more__summary">
                            <span class="h-auth-arrow h-auth-arrow--disclosure" aria-hidden="true"></span>
                            <span>Emergency administrator sign-in</span>
                        </summary>
                        <div class="h-auth-more__panel">
                            <form class="h-auth-form" method="post" action="/sign-in/break-glass" data-auth-form>
                                @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                                <label class="h-auth-field" for="breakGlassEmail">
                                    <span class="h-auth-field__label">Email address</span>
                                    <input class="h-auth-input" id="breakGlassEmail" type="email" name="email" autocomplete="username" required>
                                </label>
                                <label class="h-auth-field" for="breakGlassPassword">
                                    <span class="h-auth-field__label">Password</span>
                                    <input class="h-auth-input" id="breakGlassPassword" type="password" name="password" autocomplete="current-password" required>
                                </label>
                                <button type="submit" class="h-auth-btn h-auth-btn--charcoal">
                                    <span>Continue</span>
                                    <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                                </button>
                            </form>
                        </div>
                    </details>

                    @if(page.hasDevSignIn())
                        <section class="dev-sign-in" aria-label="Development sign-in">
                            <h2 class="dev-sign-in__heading">Development sign-in</h2>
                            <div class="dev-sign-in__roles">
                                @for(var option : page.devOptions())
                                    !{var roleLower = option.roleLabel() == null ? "" : option.roleLabel().toLowerCase(java.util.Locale.ROOT);}
                                    !{var roleAccent = roleLower.contains("admin") ? "dev-sign-in__role--admin"
                                            : roleLower.contains("registrar") ? "dev-sign-in__role--registrar"
                                            : roleLower.contains("clerk") ? "dev-sign-in__role--clerk"
                                            : roleLower.contains("teacher") ? "dev-sign-in__role--teacher"
                                            : roleLower.contains("counselor") ? "dev-sign-in__role--counselor"
                                            : (roleLower.contains("sped") || roleLower.contains("special") || roleLower.contains("case")) ? "dev-sign-in__role--sped"
                                            : "dev-sign-in__role--default";}
                                    <form method="post" action="${page.devSignInPath()}" data-auth-form>
                                        @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                                        <input type="hidden" name="email" value="${option.email()}">
                                        <button type="submit" class="dev-sign-in__role ${roleAccent}">
                                            <span class="dev-sign-in__meta">
                                                <span class="dev-sign-in__label">${option.roleLabel()}</span>
                                                <span class="dev-sign-in__who">${option.displayName()}</span>
                                            </span>
                                            <span class="h-auth-arrow h-auth-arrow--forward" aria-hidden="true"></span>
                                        </button>
                                    </form>
                                @endfor
                            </div>
                            <form method="post" action="${page.devSignInPath()}" class="dev-sign-in__email" data-auth-form>
                                @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                                <label class="h-auth-field" for="dev_sign_in_email">
                                    <span class="h-auth-field__label">Or sign in by email</span>
                                    <input class="h-auth-input" type="email" id="dev_sign_in_email" name="email" autocomplete="off" placeholder="staff@district.org" required>
                                </label>
                                <button type="submit" class="dev-sign-in__go">Go</button>
                            </form>
                        </section>
                    @endif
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
