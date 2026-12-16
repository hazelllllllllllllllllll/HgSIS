@import org.hydrogen.web.error.HydrogenErrorController.ErrorPage
@param ErrorPage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="same-origin">
    <title>${page.statusCode()} ${page.title()} · Hydrogen SIS</title>
    <link rel="preload" href="/css/fonts/l24-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="/css/fonts/segoe-ui-symbol-icons.woff2" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/skins/orbit.css">
    <link rel="stylesheet" href="/css/error_page.css">
</head>
<body class="${page.schoolColorClass()} skin--orbit err-page">
<a class="skip-link b3c-skip" href="#main-content">Skip to main content</a>
<header class="err-bar">
    <a class="err-bar__brand" href="${page.signedIn() ? "/home" : "/sign-in"}">
        <span class="orbit-emblem" aria-hidden="true"></span>
        <span class="err-bar__product">Hydrogen SIS</span>
        @if (page.distinctDistrict())
            <span class="err-bar__sep" aria-hidden="true">·</span>
            <span class="err-bar__district">${page.districtName()}</span>
        @endif
    </a>
</header>
<main id="main-content" class="err-main" tabindex="-1">
    <section class="err-card err-card--${page.tone()}" aria-labelledby="err-heading">
        <div class="err-card__head">
            <div class="err-tile err-tile--${page.tone()}" aria-hidden="true">
                <span class="icon err-tile__icon" data-icon="${page.icon()}"></span>
                <span class="err-tile__code">${page.statusCode()}</span>
            </div>
            <div class="err-card__titles">
                <p class="err-card__eyebrow">${page.title()}</p>
                <h1 id="err-heading" class="err-card__heading">${page.headline()}</h1>
            </div>
        </div>
        <div class="err-card__body">
            <p class="err-card__detail">${page.detail()}</p>
            @if (page.requestedPath() != null)
                <div class="err-path">
                    <span class="err-path__label">Requested address</span>
                    <code class="err-path__value">${page.requestedPath()}</code>
                </div>
            @endif
            <div class="err-actions">
                @for (var action : page.actions())
                    <a class="app-button ${action.primary() ? "app-button--main" : "app-button--standard"}" href="${action.href()}">
                        <span class="icon" data-icon="${action.icon()}" aria-hidden="true"></span>
                        <span>${action.label()}</span>
                    </a>
                @endfor
            </div>
        </div>
        <footer class="err-card__footer">
            <span class="err-meta__ref">Reference: <code class="err-ref-code">${page.referenceId()}</code></span>
            <span class="err-meta__time">UTC <time datetime="${page.timestampUtc()}">${page.timestampUtc()}</time></span>
        </footer>
    </section>
</main>
</body>
</html>
