@import org.hydrogen.domain.substitute.SubstituteModels.IssuedPass
@param String districtName
@param IssuedPass pass
@param String code
@param String signInUrl
@param String qrSvg
@param String expiresLabel
@param String printedAt
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>Substitute Day Pass · Hydrogen SIS</title>
    <link rel="stylesheet" href="/css/b3c.css">
    <link rel="stylesheet" href="/css/substitute.css">
</head>
<body class="sub-body">
<main class="sub-sheet">
    <div class="sub-actions">
        <a class="app-button app-button--standard" href="/substitutes">Back to Coverage Desk</a>
        <span class="b3c-quiet">Print this page with your browser's print command (Ctrl+P). This slip is shown only once: to print another, re-issue the pass.</span>
    </div>
    <article class="sub-slip" aria-label="Substitute Day Pass">
        <header class="sub-band sub-band--blue">
            <span class="sub-band__kind">SUB DAY PASS</span>
            <span class="sub-band__scope">${pass.schoolName()}</span>
        </header>
        <div class="sub-slip__body">
            <h1 class="sub-slip__name" data-pii-blur="true">${pass.substituteName()}</h1>
            <p class="sub-slip__line">
                <span class="sub-slip__label">Covering</span>
                <span data-pii-blur="true">${pass.coveringFor()}</span>
            </p>
            <p class="sub-slip__line">
                <span class="sub-slip__label">Date</span>
                <span class="b3c-num">${pass.coverageDate()}</span>
            </p>
            <p class="sub-slip__line">
                <span class="sub-slip__label">Valid until</span>
                <span class="b3c-num">${expiresLabel}</span>
            </p>
        </div>
        <div class="sub-slip__code-row">
            <div class="sub-slip__code-block">
                <span class="sub-slip__label">Sign-in code</span>
                <strong class="sub-slip__code">${code}</strong>
                <span class="sub-slip__url">${signInUrl}</span>
            </div>
            <div class="sub-slip__qr">$unsafe{qrSvg}</div>
        </div>
        <p class="sub-slip__foot">${districtName} · Printed ${printedAt} · Scan the code or go to the address above and enter your sign-in code. Return this slip to the Front Desk when you leave.</p>
    </article>
</main>
</body>
</html>
