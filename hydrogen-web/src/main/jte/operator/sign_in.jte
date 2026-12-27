@param String error = null
@param boolean devHintActive = false
@param String devDefaultKey = null
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <meta name="referrer" content="no-referrer">
    <title>Global Vendor Licensing Console — Sign in</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/operator.css">
</head>
<body class="op-body school-color--blue">
<a class="b3c-skip" href="#main-content">Skip to sign in</a>

<header class="op-bar">
    <div class="op-bar__brand">
        <span class="op-bar__title">Global Vendor Licensing Console</span>
        <span class="op-pill op-pill--bar">Platform Operator</span>
    </div>
</header>

<main class="op-auth-wrap" id="main-content">
    <section class="op-auth-card" aria-labelledby="op-signin-heading">
        <p class="op-eyebrow">Vendor Entitlement Control</p>
        <h1 class="op-auth-title" id="op-signin-heading">Operator sign in</h1>
        <p class="op-auth-sub">
            Enter your vendor operator access key to manage district starter packages,
            granular module licenses, and Crossover Mode rollouts.
        </p>

        @if (error != null && !error.isBlank())
            <div class="op-banner op-banner--error" role="alert">
                @template.layout.icon(name = "warning")
                <span>${error}</span>
            </div>
        @endif

        <form class="op-form" method="post" action="/operator/sign-in">
            @template.layout.csrf()
            <label class="op-field" for="operatorKeyInput">
                <span class="op-field__label">Vendor operator key</span>
                <input
                    class="op-input"
                    id="operatorKeyInput"
                    name="operatorKey"
                    type="password"
                    autocomplete="current-password"
                    required
                    autofocus>
            </label>
            <div class="op-form__actions">
                <button type="submit" class="op-btn op-btn--primary">
                    @template.layout.icon(name = "lock")
                    <span>Sign in to console</span>
                </button>
            </div>
        </form>

        @if (devHintActive && devDefaultKey != null && !devDefaultKey.isBlank())
            <div class="op-dev-hint" role="note">
                <strong>Local conformance profile active</strong>
                <p>No explicit operator key is configured in this dev environment. Use the local test key:</p>
                <p><code class="op-code">${devDefaultKey}</code></p>
            </div>
        @endif
    </section>
</main>
</body>
</html>
