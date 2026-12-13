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
        .h-auth-providers { list-style: none; margin: 0 0 var(--space-1); padding: 0; }
        .h-auth-providers a, .h-auth button { display: flex; width: 100%; }
        .h-auth-more { margin-top: var(--space-3); }
        .h-auth-more summary { cursor: pointer; color: var(--accent-link); }
    </style>
</head>
<body class="frame frame--side school-color--blue b3c-page h-auth-page">
<header class="frame-bar b3c-header">
    <span class="frame-bar__name b3c-brand">Hydrogen SIS · ${page.districtName()}</span>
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
