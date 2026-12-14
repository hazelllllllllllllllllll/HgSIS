@import org.hydrogen.web.setup.SetupPage
@param SetupPage page
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="robots" content="noindex">
    <title>First-run setup · Hydrogen SIS</title>
    <style nonce="${org.hydrogen.web.security.TemplateSecurity.cspNonce()}">
        /* Self-contained on purpose: this page is served before any district exists, so it cannot rely on
           the shared stylesheet. The same design as the rest of the product: the values are the light tokens in
           css/ui/tokens.css, and the type is Selawik when /css/fonts answers, else Segoe UI or the system sans. */
        @font-face { font-family: "Selawik"; font-weight: 300; font-display: swap; src: url("/css/fonts/selawik-300.woff2") format("woff2"); }
        @font-face { font-family: "Selawik"; font-weight: 400; font-display: swap; src: url("/css/fonts/selawik-400.woff2") format("woff2"); }
        @font-face { font-family: "Selawik"; font-weight: 600; font-display: swap; src: url("/css/fonts/selawik-600.woff2") format("woff2"); }
        :root {
            --ui-blue: #0072C6;
            --ui-blue-dark: #005B9E;
            --ui-blue-light: #4C9CD7;
            --ui-blue-tint: #E0EEF8;
            --ui-text: #444444;
            --ui-strong: #262626;
            --ui-quiet: #666666;
            --ui-box: #FFFFFF;
            --ui-box-border: #DADADA;
            --ui-page-alt: #F4F4F4;
            --ui-line: #E1E1E1;
            --ui-control-border: #8D8D8D;
            --ui-control-face: #FDFDFD;
            --ui-on-color: #FFFFFF;
            --ui-green: #217346;
            --ui-red: #E51400;
        }
        *, *::before, *::after { box-sizing: border-box; }
        html, body {
            margin: 0;
            font-family: "Selawik", "Segoe UI", sans-serif;
            font-size: 0.8125rem;
            line-height: 1.4;
            color: var(--ui-text);
            background: var(--ui-page-alt);
        }
        a:focus-visible, button:focus-visible, input:focus-visible, select:focus-visible { outline: 2px solid var(--ui-strong); outline-offset: 2px; }
        header {
            min-height: 30px;
            padding: 0 12px;
            line-height: 30px;
            color: var(--ui-on-color);
            background: var(--ui-blue);
        }
        header strong { font-size: 0.9375rem; font-weight: 400; }
        main { max-width: 640px; margin: 24px auto; padding: 0 16px; }
        h1 { margin: 0 0 16px; color: var(--ui-strong); font-size: 1.9375rem; font-weight: 300; line-height: 2.25rem; }
        p { margin: 0 0 12px; color: var(--ui-quiet); }
        form { padding: 14px 18px 16px; background: var(--ui-box); border: 1px solid var(--ui-box-border); }
        fieldset { margin: 0 0 16px; padding: 8px 12px 12px; border: 1px solid var(--ui-line); min-width: 0; }
        legend { padding: 0 4px; color: var(--ui-strong); font-size: 1.1875rem; font-weight: 300; }
        .field { display: grid; grid-template-columns: minmax(0, 150px) minmax(0, 1fr); gap: 8px; align-items: center; margin: 8px 0; }
        label { color: var(--ui-text); }
        input[type="text"], input[type="password"], input[type="number"], select {
            width: 100%;
            height: 1.875rem;
            padding: 0 8px;
            font: inherit;
            color: var(--ui-strong);
            background: var(--ui-box);
            border: 1px solid var(--ui-control-border);
            border-radius: 0;
        }
        input[type="text"]:focus, input[type="password"]:focus, input[type="number"]:focus, select:focus {
            border-color: var(--ui-blue);
            outline: 1px solid var(--ui-blue);
            outline-offset: -2px;
        }
        .num { font-variant-numeric: tabular-nums; }
        .check-row { display: inline-flex; align-items: center; gap: 8px; color: var(--ui-strong); }
        .check-row input[type="checkbox"] { width: 16px; height: 16px; margin: 0; accent-color: var(--ui-blue); flex: none; }
        .hint { margin: 4px 0 0; font-size: 0.75rem; color: var(--ui-quiet); }
        .actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; }
        button {
            height: 1.875rem;
            min-width: 5rem;
            padding: 0 12px;
            font: inherit;
            color: var(--ui-text);
            background: var(--ui-control-face);
            border: 1px solid var(--ui-control-border);
            border-radius: 0;
            cursor: pointer;
        }
        button:hover { border-color: var(--ui-blue-light); background: var(--ui-blue-tint); }
        button.primary {
            color: var(--ui-on-color);
            background: var(--ui-blue);
            border-color: var(--ui-blue);
        }
        button.primary:hover { background: var(--ui-blue-dark); border-color: var(--ui-blue-dark); }
        /* Notice strips: solid, with white words, and the heading says what happened. */
        .result { margin: 0 0 12px; padding: 12px 16px; color: var(--ui-on-color); }
        .result.ok { background: var(--ui-green); }
        .result.error { background: var(--ui-red); }
        .result h2 { margin: 0 0 4px; font-size: 0.9375rem; font-weight: 600; }
        .result ul { margin: 0; padding-left: 16px; }
        .result li { overflow-wrap: anywhere; }
        @media (max-width: 599px) {
            .field { grid-template-columns: minmax(0, 1fr); }
            input[type="text"], input[type="password"], input[type="number"], select, button { min-height: 44px; }
            .check-row { min-height: 44px; }
            .check-row input[type="checkbox"] { width: 20px; height: 20px; }
            .actions button { flex: 1 1 auto; }
        }
    </style>
</head>
<body>
<header><strong>Hydrogen SIS</strong></header>
<main>
    <h1>First-run setup</h1>
    <p>Connect Hydrogen to its SQL Server database and prepare it. You need the setup token that was written to a file on this server when it started. This page closes for good when setup finishes.</p>

    @if (page.hasResult())
        <section class="result ${page.isOk() ? "ok" : "error"}" role="${page.isOk() ? "status" : "alert"}">
            <h2>${page.title()}</h2>
            <ul>
                @for (String line : page.lines())
                    <li>${line}</li>
                @endfor
            </ul>
        </section>
    @endif

    <form method="post" action="/setup/test-db" autocomplete="off">
        <fieldset>
            <legend>Setup token</legend>
            <div class="field">
                <label for="token">Token</label>
                <input id="token" name="token" type="password" required autocomplete="off" spellcheck="false">
            </div>
            <p class="hint">64 characters, from the setup-token file on this server. It is never shown again on this page.</p>
        </fieldset>

        <fieldset>
            <legend>Districts</legend>
            <div class="field">
                <label for="mode">Mode</label>
                <select id="mode" name="mode">
                    <option value="single" selected="${!page.form().isMulti()}">One district on this server</option>
                    <option value="multi" selected="${page.form().isMulti()}">Many districts</option>
                </select>
            </div>
            <div class="field">
                <label for="slug">District short name</label>
                <input id="slug" name="slug" type="text" value="${page.form().slug()}" maxlength="63" spellcheck="false">
            </div>
            <p class="hint">One district only. Lowercase letters, digits and hyphens, for example lincoln-public.</p>
        </fieldset>

        <fieldset>
            <legend>SQL Server</legend>
            <div class="field">
                <label for="host">Database Host</label>
                <input id="host" name="host" type="text" value="${page.form().host()}" required spellcheck="false">
            </div>
            <div class="field">
                <label for="port">Port</label>
                <input id="port" class="num" name="port" type="number" min="1" max="65535" value="${page.form().port()}" required>
            </div>
            <div class="field">
                <label for="database">Database</label>
                <input id="database" name="database" type="text" value="${page.form().database()}" required spellcheck="false">
            </div>
            <p class="hint">With many districts, this is the control database that lists them.</p>
            <div class="field">
                <label for="opsDatabase">Ops database</label>
                <input id="opsDatabase" name="opsDatabase" type="text" value="${page.form().opsDatabase()}" spellcheck="false">
            </div>
            <p class="hint">Many districts only: the database for jobs, sessions and live events.</p>
            <div class="field">
                <label for="integratedSecurity">Authentication</label>
                <span class="check-row"><input id="integratedSecurity" name="integratedSecurity" type="checkbox" value="true" checked="${page.form().integratedSecurity()}"> Use integrated security (service account / gMSA)</span>
            </div>
            <div class="field">
                <label for="username">SQL Server login</label>
                <input id="username" name="username" type="text" value="${page.form().username()}" spellcheck="false">
            </div>
            <div class="field">
                <label for="password">Password</label>
                <input id="password" name="password" type="password" autocomplete="off">
            </div>
            <p class="hint">Leave login and password blank when using integrated security. Otherwise use a login that may create tables and change database settings; it is used once, here, and is not stored.</p>
            <div class="field">
                <label for="trustServerCertificate">Server certificate</label>
                <span class="check-row"><input id="trustServerCertificate" name="trustServerCertificate" type="checkbox" value="true" checked="${page.form().trustServerCertificate()}"> Trust it even if it is self-issued</span>
            </div>
        </fieldset>

        <p class="hint">Test checks that the database answers and whether row versioning (RCSI) is already on. Initialize creates the tables and turns row versioning on, which briefly disconnects anyone else using that database.</p>
        <div class="actions">
            <button type="submit">Test connection</button>
            <button type="submit" class="primary" formaction="/setup/initialize">Initialize</button>
        </div>
    </form>
</main>
</body>
</html>
