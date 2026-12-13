@param org.hydrogen.web.security.SignInPage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="same-origin">
    <title>Sign in · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <style nonce="${page.nonce()}">
        .h-auth { max-width: 380px; margin: 32px auto; padding: 0 12px; }
        .h-auth-card { background: var(--b3c-surface); border: 1px solid var(--b3c-line); }
        .h-auth-body { padding: 10px 12px 12px; }
        .h-auth-body p { margin: 0 0 8px; color: var(--b3c-ink-muted); }
        .h-auth-field { display: block; margin: 0 0 8px; }
        .h-auth-field span { display: block; margin-bottom: 2px; font-weight: 700; }
        .h-auth-field input { width: 100%; min-height: 28px; padding: 3px 6px; border: 1px solid var(--b3c-line); }
        .h-auth-providers { list-style: none; margin: 0 0 4px; padding: 0; }
        .h-auth-providers a, .h-auth button { display: block; width: 100%; }
        .h-auth-error { margin: 0 0 8px; padding: 5px 8px; color: var(--b3c-alert-ink); background: var(--b3c-alert-bg); border: 1px solid #fecaca; }
        .h-auth-more { margin-top: 8px; }
        .h-auth-more summary { cursor: pointer; color: var(--b3c-link); }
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
        <h1 class="b3c-sec-head">Sign in</h1>
        <div class="h-auth-body">
            @if(page.error() != null)
                <p class="h-auth-error" role="alert">${page.error()}</p>
            @endif
            @if(page.codeStep())
                <p>If <b>${page.email()}</b> belongs to someone in ${page.districtName()}, a six-digit code is on its way. It works once, for 10 minutes.</p>
                <form method="post" action="/sign-in/email/verify">
                    @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                    <input type="hidden" name="email" value="${page.email()}">
                    <label class="h-auth-field"><span>Code</span>
                        <input name="code" inputmode="numeric" pattern="[0-9]{6}" maxlength="6" autocomplete="one-time-code" required autofocus>
                    </label>
                    <button type="submit" class="b3c-primary">Sign in</button>
                </form>
                <p><a class="b3c-act-link" href="/sign-in">Use a different address</a></p>
            @else
                @if(!page.providers().isEmpty())
                    <ul class="h-auth-providers">
                        @for(var provider : page.providers())
                            <li><a class="b3c-primary" href="${provider.href()}">${provider.name()}</a></li>
                        @endfor
                    </ul>
                    <p>Or get a sign-in code by email.</p>
                @endif
                <form method="post" action="/sign-in/email">
                    @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                    <label class="h-auth-field"><span>Email address</span>
                        <input type="email" name="email" autocomplete="username" required>
                    </label>
                    <button type="submit" class="b3c-primary">Email me a code</button>
                </form>
                <details class="h-auth-more">
                    <summary>Emergency administrator sign-in</summary>
                    <form method="post" action="/sign-in/break-glass">
                        @if(page.csrf() != null)<input type="hidden" name="${page.csrf().parameterName()}" value="${page.csrf().token()}">@endif
                        <label class="h-auth-field"><span>Email address</span>
                            <input type="email" name="email" autocomplete="username" required>
                        </label>
                        <label class="h-auth-field"><span>Password</span>
                            <input type="password" name="password" autocomplete="current-password" required>
                        </label>
                        <button type="submit" class="b3c-primary">Continue</button>
                    </form>
                </details>
            @endif
        </div>
    </div>
</main>
</body>
</html>
