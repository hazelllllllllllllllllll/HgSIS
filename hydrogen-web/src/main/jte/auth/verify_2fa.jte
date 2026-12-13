@param org.hydrogen.web.security.SecondFactorPage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="same-origin">
    <title>Second step · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <style nonce="${page.nonce()}">
        /* The sign-in card on the design system (tokens in /css/ui/tokens.css): a flat white box on the light gray page. */
        .h-auth-page { background: var(--ui-page-alt); }
        .h-auth { max-width: 26rem; margin: var(--space-5) auto; padding: 0 var(--space-3); }
        .h-auth-card { padding: 14px 18px 16px; background: var(--ui-box); border: 1px solid var(--ui-box-border); }
        .h-auth-card > h1.b3c-sec-head { display: block; margin: 0 0 var(--space-3); font-size: var(--type-title); line-height: 2.25rem; }
        .h-auth-body p { margin: 0 0 var(--space-3); color: var(--ui-quiet); }
        .h-auth-body p b { color: var(--ui-strong); }
        .h-auth-field { display: flex; flex-direction: column; gap: var(--space-1); margin: 0 0 var(--space-3); }
        .h-auth-field span { color: var(--ui-text); }
        .h-auth-field input { width: 100%; height: var(--control-height); padding: 0 var(--space-2); border: 1px solid var(--ui-control-border);
            border-radius: 0; background: var(--ui-box); color: var(--ui-strong); font: inherit; }
        .h-auth-field input:focus { border-color: var(--field-focus); outline: 1px solid var(--field-focus); outline-offset: -2px; }
        .h-auth-error { margin: 0 0 var(--space-3); padding: var(--space-2) var(--space-3); color: var(--app-notice-error-text); background: var(--app-notice-error-surface); }
        @media (max-width: 599px) { .h-auth-field input, .h-auth .b3c-primary { min-height: 44px; font-size: var(--type-subheading); } }
        .h-auth button, .h-auth .b3c-primary { display: flex; width: 100%; }
        .h-auth-secret { display: block; margin: 0 0 var(--space-3); padding: var(--space-2); font-family: "Roboto Mono", ui-monospace, monospace;
            letter-spacing: 0.08em; word-break: break-all; color: var(--ui-strong); background: var(--ui-page-alt); border: 1px solid var(--ui-box-border); }
        .h-auth-codes { columns: 2; margin: 0 0 var(--space-3); padding-left: var(--space-4); font-family: "Roboto Mono", ui-monospace, monospace;
            font-variant-numeric: tabular-nums; color: var(--ui-strong); }
    </style>
</head>
<body class="frame frame--side school-color--blue b3c-page h-auth-page">
<header class="frame-bar b3c-header">
    <span class="frame-bar__name b3c-brand">Hydrogen SIS · ${page.districtName()}</span>
</header>
<main class="h-auth" id="b3c-main">
    <div class="h-auth-card">
        @if(page.recoveryMode())
            <h1 class="b3c-sec-head">Save your recovery codes</h1>
            <div class="h-auth-body">
                <p>Your authenticator is set up. If you lose it, each of these codes signs you in once. Keep them somewhere safe; they are not shown again.</p>
                <ol class="h-auth-codes">
                    @for(var code : page.recoveryCodes())
                        <li><code data-recovery-code>${code}</code></li>
                    @endfor
                </ol>
                <a class="b3c-primary" href="/">Continue</a>
            </div>
        @else
            <h1 class="b3c-sec-head">Second step</h1>
            <div class="h-auth-body">
                @if(page.error() != null)
                    <p class="h-auth-error" role="alert">${page.error()}</p>
                @endif
                @if(page.enrolMode())
                    <p>${page.displayName()}, your district asks for a second step. Add this key to an authenticator app, then enter the six-digit code it shows.</p>
                    <code class="h-auth-secret" data-totp-secret="${page.secret()}">${page.secret()}</code>
                    <p><a class="b3c-act-link" href="${page.otpauthUri()}">Open in an authenticator app on this device</a></p>
                    <form method="post" action="/sign-in/verify-2fa/enrol">
                        @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                        <label class="h-auth-field"><span>Code from the app</span>
                            <input name="code" inputmode="numeric" pattern="[0-9]{6}" maxlength="6" autocomplete="one-time-code" required autofocus>
                        </label>
                        <button type="submit" class="b3c-primary">Turn on and sign in</button>
                    </form>
                @else
                    <p>${page.displayName()}, enter the six-digit code from your authenticator app, or one of your recovery codes.</p>
                    <form method="post" action="/sign-in/verify-2fa">
                        @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                        <label class="h-auth-field"><span>Code</span>
                            <input name="code" autocomplete="one-time-code" maxlength="16" required autofocus>
                        </label>
                        <button type="submit" class="b3c-primary">Sign in</button>
                    </form>
                @endif
                <p><a class="b3c-act-link" href="/sign-in">Start over</a></p>
            </div>
        @endif
    </div>
</main>
</body>
</html>
