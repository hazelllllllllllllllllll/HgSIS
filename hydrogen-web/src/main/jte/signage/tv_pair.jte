@param boolean freshStart = false
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex, nofollow">
    <meta name="referrer" content="no-referrer">
    <title>Pair this TV</title>
    <link rel="stylesheet" href="/css/ui/fonts.css">
    <link rel="stylesheet" href="/css/tv-signage-player.css">
    <script defer src="/js/tv-signage-player.js"></script>
</head>
<body class="tv-body tv-body--pair" data-tv-page="pair" data-tv-fresh="${freshStart ? "1" : "0"}">
<main class="tv-pair" id="tv-pair-main">
    <header class="tv-pair__head">
        <p class="tv-pair__eyebrow">Hallway TV setup</p>
        <h1 class="tv-pair__title">Pair this TV</h1>
    </header>

    <section class="tv-pair__code-panel" aria-labelledby="tv-pair-code-label">
        <p class="tv-pair__label" id="tv-pair-code-label">Your pairing code</p>
        <p class="tv-pair__code" data-tv-pair-code aria-live="polite">------</p>
        <p class="tv-pair__expires" data-tv-pair-expires>Getting a code&hellip;</p>
    </section>

    <ol class="tv-pair__steps">
        <li>On a computer, sign in to your school information system as a building or district administrator.</li>
        <li>Open <strong>Kiosks and TV Signage</strong>, then choose <strong>Pair a TV</strong>.</li>
        <li>Type the code above, pick the school and slide deck, and select <strong>Pair</strong>.</li>
    </ol>

    <p class="tv-pair__status" data-tv-pair-status role="status" aria-live="polite">Waiting for an administrator to enter this code.</p>

    <noscript>
        <p class="tv-pair__status tv-pair__status--error">This TV needs JavaScript turned on to pair.</p>
    </noscript>
</main>
</body>
</html>
