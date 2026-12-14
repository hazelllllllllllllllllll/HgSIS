# Hydrogen SIS documentation portal

`docs/index.html` is the self-contained offline documentation portal for Hydrogen SIS through milestone **M5c** and the **Fable 5.2 (`l24-ui`)** workstation redesign: architecture and server roles, `.msi` / WinSW / IIS ARR / container operations, local Quick Dev Sign-In and `run-tests.ps1`, FERPA/IDEA SQL Server isolation (`sis_query`, `sis_ai_mode=1`, `hydrogen-dr` AES-256-GCM clinical notes), all 9 live modules (`Home`, `Students`, `Attendance`, `Gradebook`, `Scheduling`, `Special Ed`, `Outreach`, `Data`, `Roles`), portals, OAuth2 PKCE `/api/v1`, SSRF-safe HMAC webhooks, County Hub, `hydrogen-spi` plugins, and `hydrogen-cli`.

It has no build step and loads zero assets from the network. Open `docs/index.html` directly over `file://`, or serve `docs/` from IIS or nginx.

| File | Purpose |
|---|---|
| `index.html` | Full M0a–M5c documentation. Every section and topic carries `data-persona` for role filtering. |
| `docs.css` | Flat `l24-ui` design tokens matching `hydrogen-web`'s `css/ui/tokens.css`: local Selawik weights, light (`300`) titles, `tabular-nums`, square corners, zero gradients and zero drop shadows. |
| `fonts/` | Selawik `300`, `400` and `600` (`woff2`) plus `Selawik-LICENSE.txt` (SIL Open Font License 1.1). |
| `docs.js` | Plain script (no ES modules, works over `file://`): instant search (`/` or `Ctrl+K`), persona tabs, code copy buttons, screenshot placeholders and zoom lightbox, and active-section rail. |
| `screenshots/manifest.json` | 34 screenshot specs (desktop `1440x900` and mobile `390x844`) spanning all 9 live modules plus `/setup` and `/county`. |
| `screenshots/capture.mjs` | Playwright capture runner using the 1-click **Development sign-in** buttons on `/sign-in` under the `conformance` profile (with email/OTP fallback). |
| `verify-docs.mjs` | Zero-dependency Node.js verifier checking anchors, manifest/figure parity, required 9-module route coverage, offline rules, all 10 banned words, WCAG 2.1 AA contrast, and flat styling. |

## Verification

```sh
node docs/verify-docs.mjs
node --check docs/docs.js && node --check docs/screenshots/capture.mjs
node docs/screenshots/capture.mjs --list
```

## Multi-module screenshot capture

Until `screenshots/<id>.png` exists on disk, each `<figure class="doc-shot">` displays a compact blueprint placeholder card. Once captured, the PNG automatically replaces the placeholder and opens full size on click.

```sh
(cd conformance/playwright && npm ci && npx playwright install chromium)
java -jar hydrogen-app/build/libs/hydrogen-app-0.1.0-SNAPSHOT.jar \
    --spring.profiles.active=conformance --server.port=18080

node docs/screenshots/capture.mjs                 # all 32 ready desktop (1440x900) & mobile (390x844) shots
node docs/screenshots/capture.mjs --list          # inspect manifest entries, viewports, personas & routes
node docs/screenshots/capture.mjs --module sped   # capture entries matching id, section or route substring
node docs/screenshots/capture.mjs sign-in home-desktop
```

The `conformance` profile requires SQL Server (`HYDROGEN_SQL_URL`, `HYDROGEN_SQL_USER`, `HYDROGEN_SQL_PASSWORD`), seeds `district-a.localtest.me` across `V001`–`V013`, and enables the conformance-only **Development sign-in** buttons (`POST /_conformance/dev-sign-in`). Entries marked `"ready": false` (`/setup` first-run wizard and `/county` separate `roles=hub` DMZ process) run outside the conformance server and can be captured separately.
