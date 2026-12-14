@import org.hydrogen.domain.substitute.SubstituteModels.PassPreview
@param String districtName
@param boolean expired = false
@param String error = null
@param String token = null
@param PassPreview preview = null
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>Substitute sign-in · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/substitute.css">
</head>
<body class="sub-body">
<main class="sub-sheet" id="main-content">
    <header class="sub-band sub-band--blue">
        <span class="sub-band__kind">SUBSTITUTE</span>
        <span class="sub-band__scope">${districtName}</span>
    </header>

    @if (expired)
        <div class="sub-banner sub-banner--orange" role="alert">
            <p class="sub-banner__title">Your Day Pass session ended.</p>
            <p>Enter your code again, or ask the Coverage Desk for a new pass.</p>
        </div>
    @endif
    @if (error != null && !error.isBlank())
        <div class="sub-banner sub-banner--red" role="alert">
            <p class="sub-banner__title">${error}</p>
        </div>
    @endif

    <section class="b3c-box" aria-labelledby="sub-signin-title">
        @if (preview != null)
            <div class="b3c-box__head">
                <h1 class="b3c-box__title" id="sub-signin-title">Start your substitute session</h1>
            </div>
            <div class="sub-box-body">
                <p>Substitute Day Pass for <strong>${preview.schoolName()}</strong></p>
                <p>Covering for ${preview.coveringFor()} · ${preview.dateLabel()}</p>
                <form method="post" action="/sub/redeem" class="sub-form">
                    @template.layout.csrf()
                    <input type="hidden" name="token" value="${token}">
                    <button type="submit" class="app-button app-button--main sub-button">Start Sub Session</button>
                </form>
            </div>
        @else
            <div class="b3c-box__head">
                <h1 class="b3c-box__title" id="sub-signin-title">Substitute sign-in</h1>
            </div>
            <div class="sub-box-body">
                <p>Enter the code from your Day Pass slip. The Coverage Desk or Front Desk can print one for you.</p>
                <form method="post" action="/sub/redeem" class="sub-form">
                    @template.layout.csrf()
                    <label for="sub-code">Day Pass code</label>
                    <input id="sub-code" name="code" type="text" class="sub-code-input" autocomplete="off"
                           autocapitalize="characters" spellcheck="false" maxlength="9" placeholder="XXXX-XXXX" required>
                    <button type="submit" class="app-button app-button--main sub-button">Sign in</button>
                </form>
                <p class="b3c-quiet">A Day Pass only opens the classes you are covering today.</p>
            </div>
        @endif
    </section>
</main>
</body>
</html>
