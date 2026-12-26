@param String payloadJson = ""
@param String schoolName = ""
@param String stationName = ""
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <meta name="referrer" content="no-referrer">
    <title>${schoolName}</title>
    <link rel="stylesheet" href="/css/ui/fonts.css">
    <link rel="stylesheet" href="/css/tv-signage-player.css">
    <script defer src="/js/tv-signage-player.js"></script>
</head>
<body class="tv-body tv-body--player tv-theme--dark" data-tv-page="player">
<div class="tv-stage" id="tv-stage" data-initial-payload="${payloadJson}" data-deck-url="/kiosk/signage/deck">
    <header class="tv-topbar">
        <div class="tv-brand">
            <span class="tv-brand__mark" aria-hidden="true" data-tv-brand-mark></span>
            <div class="tv-brand__titles">
                <h1 class="tv-brand__school" data-tv-school>${schoolName}</h1>
                <p class="tv-brand__station" data-tv-station>${stationName}</p>
            </div>
        </div>
        <div class="tv-corner">
            <div class="tv-period" data-tv-period hidden>
                <span class="tv-period__name" data-tv-period-name></span>
                <span class="tv-period__left" data-tv-period-left></span>
            </div>
            <div class="tv-clock" data-tv-clock-wrap>
                <span class="tv-clock__time" data-tv-clock>--:--</span>
                <span class="tv-clock__date" data-tv-date></span>
            </div>
        </div>
    </header>

    <main class="tv-slides" data-tv-slides aria-live="off">
        <section class="tv-slide tv-slide--empty is-active">
            <p class="tv-empty">Loading today&rsquo;s slides&hellip;</p>
        </section>
    </main>

    <progress class="tv-progress" data-tv-progress max="1000" value="0" aria-label="Time until the next slide"></progress>

    <footer class="tv-ticker" data-tv-ticker hidden>
        <span class="tv-ticker__label">News</span>
        <div class="tv-ticker__viewport">
            <span class="tv-ticker__track" data-tv-ticker-track></span>
        </div>
    </footer>

    <p class="tv-offline" data-tv-offline role="status" hidden>Offline &middot; showing saved slides</p>

    <section class="tv-emergency" data-tv-emergency role="alert" aria-live="assertive" hidden>
        <p class="tv-emergency__level" data-tv-emergency-level>Alert</p>
        <h2 class="tv-emergency__headline" data-tv-emergency-headline></h2>
        <p class="tv-emergency__instructions" data-tv-emergency-instructions></p>
        <p class="tv-emergency__meta" data-tv-emergency-meta></p>
    </section>

    <section class="tv-paused" data-tv-paused role="status" hidden>
        <h2 class="tv-paused__title">This display is paused</h2>
        <p class="tv-paused__body">A school administrator paused this TV. It will resume automatically.</p>
    </section>
</div>
</body>
</html>
