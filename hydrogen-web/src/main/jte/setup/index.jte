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
           the shared stylesheet. Same locked typeface and blue as the rest of the product. */
        :root {
            --brand-top: #2b72d1;
            --brand-bottom: #1a54a6;
            --brand-ink: #15458a;
            --ink: #111827;
            --ink-muted: #4b5563;
            --surface: #ffffff;
            --surface-cool: #f5f6f8;
            --line: #d1d6de;
            --ok-ink: #14532d;
            --ok-bg: #f0fdf4;
            --alert-ink: #991b1b;
            --alert-bg: #fdf4f4;
        }
        *, *::before, *::after { box-sizing: border-box; }
        html, body {
            margin: 0;
            font-family: Tahoma, Geneva, Verdana, sans-serif;
            font-size: 12px;
            line-height: 1.3;
            color: var(--ink);
            background: var(--surface-cool);
        }
        :focus-visible { outline: 2px solid var(--surface); box-shadow: 0 0 0 4px var(--ink); }
        header {
            padding: 8px 14px;
            color: #ffffff;
            background: linear-gradient(180deg, var(--brand-top) 0%, var(--brand-bottom) 100%);
        }
        header strong { font-size: 14px; }
        main { max-width: 640px; margin: 14px auto; padding: 0 14px; }
        h1 { margin: 0 0 6px; font-size: 16px; }
        p { margin: 0 0 8px; color: var(--ink-muted); }
        form { padding: 10px 12px; background: var(--surface); border: 1px solid var(--line); }
        fieldset { margin: 0 0 10px; padding: 8px 10px; border: 1px solid var(--line); min-width: 0; }
        legend { padding: 0 4px; font-weight: 600; }
        .field { display: grid; grid-template-columns: minmax(0, 150px) minmax(0, 1fr); gap: 6px; align-items: center; margin: 4px 0; }
        label { font-weight: 600; }
        input[type="text"], input[type="password"], input[type="number"], select {
            width: 100%;
            min-height: 28px;
            padding: 3px 6px;
            font: inherit;
            color: var(--ink);
            background: var(--surface);
            border: 1px solid var(--line);
            border-radius: 3px;
        }
        .hint { margin: 2px 0 0; font-size: 11px; color: var(--ink-muted); }
        .actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 10px; }
        button {
            min-height: 28px;
            padding: 5px 12px;
            font: inherit;
            font-weight: 600;
            color: var(--brand-ink);
            background: var(--surface);
            border: 1px solid var(--brand-ink);
            border-radius: 3px;
            cursor: pointer;
        }
        button.primary {
            color: #ffffff;
            background: linear-gradient(180deg, var(--brand-top) 0%, var(--brand-bottom) 100%);
        }
        .result { margin: 0 0 10px; padding: 8px 10px; border: 1px solid var(--line); }
        .result.ok { color: var(--ok-ink); background: var(--ok-bg); }
        .result.error { color: var(--alert-ink); background: var(--alert-bg); }
        .result h2 { margin: 0 0 4px; font-size: 13px; }
        .result ul { margin: 0; padding-left: 16px; }
        .result li { overflow-wrap: anywhere; }
        @media (max-width: 767px) { .field { grid-template-columns: minmax(0, 1fr); } }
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
                <input id="port" name="port" type="number" min="1" max="65535" value="${page.form().port()}" required>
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
                <label for="username">SQL Server login</label>
                <input id="username" name="username" type="text" value="${page.form().username()}" required spellcheck="false">
            </div>
            <div class="field">
                <label for="password">Password</label>
                <input id="password" name="password" type="password" required autocomplete="off">
            </div>
            <p class="hint">Use a login that may create tables and change database settings. It is used once, here, and is not stored.</p>
            <div class="field">
                <label for="trustServerCertificate">Server certificate</label>
                <span><input id="trustServerCertificate" name="trustServerCertificate" type="checkbox" value="true" checked="${page.form().trustServerCertificate()}"> Trust it even if it is self-issued</span>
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
