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
        .h-auth { max-width: 380px; margin: 32px auto; padding: 0 12px; }
        .h-auth-card { background: var(--b3c-surface); border: 1px solid var(--b3c-line); }
        .h-auth-body { padding: 10px 12px 12px; }
        .h-auth-body p { margin: 0 0 8px; color: var(--b3c-ink-muted); }
        .h-auth-field { display: block; margin: 0 0 8px; }
        .h-auth-field span { display: block; margin-bottom: 2px; font-weight: 700; }
        .h-auth-field input { width: 100%; min-height: 28px; padding: 3px 6px; border: 1px solid var(--b3c-line); }
        .h-auth button, .h-auth .b3c-primary { display: block; width: 100%; }
        .h-auth-error { margin: 0 0 8px; padding: 5px 8px; color: var(--b3c-alert-ink); background: var(--b3c-alert-bg); border: 1px solid #fecaca; }
        .h-auth-secret { display: block; margin: 0 0 8px; padding: 6px 8px; font-family: monospace; font-size: 13px; letter-spacing: 1px;
            word-break: break-all; background: var(--b3c-surface-cool); border: 1px solid var(--b3c-line); }
        .h-auth-codes { columns: 2; margin: 0 0 8px; padding-left: 20px; font-family: monospace; font-size: 13px; }
    </style>
</head>
<body class="b3c-page">
<header class="b3c-header">
    <div class="b3c-brand">
        <strong class="b3c-brand-name">Hydrogen SIS</strong>
        <span class="b3c-brand-scope">${page.districtName()}</span>
    </div>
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
