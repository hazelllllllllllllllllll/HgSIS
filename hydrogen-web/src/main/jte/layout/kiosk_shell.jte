@import gg.jte.Content
@import org.hydrogen.domain.kiosk.KioskStationModels.ResolvedStation
@param String pageTitle
@param String districtName
@param ResolvedStation station = null
@param boolean autoRefresh = false
@param Content main
!{
    String accentClass = station != null
            ? org.hydrogen.web.ui.shell.UiShellContext.schoolAccentBodyClass(station.schoolId())
            : org.hydrogen.web.ui.shell.UiShellContext.districtAccentBodyClass();
    String brandThemeHref = org.hydrogen.web.ui.shell.UiShellContext.brandThemeCssHref();
    String stationLogoUrl = station != null
            ? org.hydrogen.web.ui.shell.UiShellContext.schoolLogoUrl(station.schoolId())
            : null;
    String brandLogoUrl = stationLogoUrl != null
            ? stationLogoUrl
            : org.hydrogen.web.ui.shell.UiShellContext.districtLogoUrl();
    String cspNonce = org.hydrogen.web.security.TemplateSecurity.cspNonce();
    String resolvedDistrict = org.hydrogen.web.ui.shell.UiShellContext.resolveDistrictName(districtName);
}
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>${pageTitle} · Kiosk</title>
    <link rel="preload" href="${org.hydrogen.web.ui.AssetManifest.url("/css/fonts/l24-icons.woff2")}" as="font" type="font/woff2" crossorigin>
    <link rel="preload" href="${org.hydrogen.web.ui.AssetManifest.url("/css/fonts/segoe-ui-symbol-icons.woff2")}" as="font" type="font/woff2" crossorigin>
    <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url("/css/b3c.css")}">
    @if (brandThemeHref != null)
        <link rel="stylesheet" href="${brandThemeHref}">
    @endif
    <link rel="stylesheet" href="${org.hydrogen.web.ui.AssetManifest.url("/css/kiosk.css")}">
</head>
<body class="ksk-body ${accentClass}" data-kiosk-autorefresh="${autoRefresh ? "20" : "0"}">
<a class="skip-link b3c-skip" href="#kiosk-main">Skip to main content</a>

<header class="ksk-bar">
    <div class="ksk-bar__brand">
        @if (brandLogoUrl != null)
            <img class="ksk-bar__logo" src="${brandLogoUrl}" alt="" height="36">
        @else
            <span class="ksk-emblem" aria-hidden="true"></span>
        @endif
        <div class="ksk-bar__titles">
            <span class="ksk-bar__school">${station != null ? station.schoolName() : resolvedDistrict}</span>
            <span class="ksk-bar__sub">
                @if (station != null)
                    ${station.stationName()}@if (station.roomLabel() != null && !station.roomLabel().isBlank()) · Room ${station.roomLabel()}@endif
                @else
                    Kiosk Station
                @endif
            </span>
        </div>
        @if (station != null)
            <span class="ksk-mode-badge">
                @template.layout.icon(name = station.mode().icon())
                <span>${station.mode().label()}</span>
            </span>
        @endif
    </div>

    <div class="ksk-bar__tools">
        <span class="ksk-clock" data-kiosk-clock aria-live="off"></span>
        @if (station != null)
            <details class="ksk-unpair">
                <summary class="ksk-bar-btn" title="Unpair this kiosk device">
                    @template.layout.icon(name = "lock")
                    <span>Station</span>
                </summary>
                <div class="ksk-unpair__panel">
                    <p class="ksk-unpair__title">${station.stationName()}</p>
                    <p class="ksk-unpair__meta">Dedicated kiosk mode · Not signed in as a staff user.</p>
                    <form method="post" action="/kiosk/unpair" class="ksk-unpair__form">
                        @template.layout.csrf()
                        @if (station.hasExitPin())
                            <label class="ksk-field">
                                <span class="ksk-field__label">Admin exit PIN</span>
                                <input class="ksk-input" type="password" name="exitPin" inputmode="numeric"
                                       autocomplete="off" required maxlength="8" placeholder="4–8 digits">
                            </label>
                        @endif
                        <button type="submit" class="app-button app-button--standard ksk-btn-full">
                            @template.layout.icon(name = "link_off")
                            <span>Unpair this device</span>
                        </button>
                    </form>
                </div>
            </details>
        @endif
    </div>
</header>

<main id="kiosk-main" class="ksk-main" tabindex="-1">
    ${main}
</main>

<script src="${org.hydrogen.web.ui.AssetManifest.url("/js/kiosk.js")}" defer nonce="${cspNonce}"></script>
</body>
</html>
