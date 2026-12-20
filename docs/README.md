# Hydrogen documentation portal

`docs/index.html` is the single self-contained offline documentation portal for both **Hydrogen SIS** (through milestone **M5c**, the **Fable 5.2 (`l24-ui`)** workstation redesign, and `V074`–`V079`) and **Hydrogen LMS** (Standalone and Unified Suite).

Use the top-bar **`SIS Only` | `Unified` | `LMS Only`** switcher (or open `index.html?mode=sis`, `?mode=unified`, or `?mode=lms`) to focus the left navigation rail, sections, Quick Reference routes, and instant search on your deployment. The switcher persists in `localStorage`, composes with the role tabs and search filter, and automatically switches to `Unified` when following a deep-link `#anchor` belonging to another mode.

For a dedicated SIS staff walkthrough of plain-English bulk actions, smart groups, and printable slips, see [guides/student-action-center.md](guides/student-action-center.md).

It has no build step and loads zero assets from the network. Open `docs/index.html` directly over `file://`, or serve `docs/` from IIS or nginx.

| File | Purpose |
|---|---|
| `index.html` | Unified Hydrogen SIS (M0a–M5c + `V074`–`V079`) and Hydrogen LMS (Pilot Setup & `V017` Security Hardening, COC Stations with 8-character room codes, Mentor Command & Live Follow-Along, Student Today's Plan, Split-Pane Course Designer, Zero-JSON Visual Quiz Builder, Interactive Scene Studio, Michigan Compliance & Family Portal, and 12-action Student Action Center) documentation tagged with `data-product` and `data-persona`. |
| `docs.css` | Flat `l24-ui` design tokens matching `hydrogen-web`'s `css/ui/tokens.css`: local Selawik weights, light (`300`) titles, `tabular-nums`, square corners, zero gradients and zero drop shadows. |
| `fonts/` | Selawik `300`, `400` and `600` (`woff2`) plus `Selawik-LICENSE.txt` (SIL Open Font License 1.1). |
| `images/lms/` | 14 live `1440×960` Hydrogen LMS screenshots embedded in `index.html` (Mentor Board & Automatic To Do, Classroom Walkaround Mode, Mentor Command `/students`, Student Today's Plan, Student Course Progress, Word-by-Word Blue/Yellow Read Aloud, Admin External Tools LTI 1.3, Authoring Studio Hub, Split-Pane Course Designer, Zero-JSON Visual Quiz Builder, and Interactive Scene Studio US Money, Coin Comparison, Pouring & Pack 6 Sight Words word boxes). |
| `docs.js` | Plain script (no ES modules, works over `file://`): `SIS Only` / `Unified` / `LMS Only` switcher (`?mode=` + `localStorage` + deep-link auto-reveal), instant search (`/` or `Ctrl+K`), persona tabs, code copy buttons, screenshot placeholders and zoom lightbox, and active-section rail. |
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
