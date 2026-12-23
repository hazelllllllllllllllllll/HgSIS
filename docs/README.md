# Hydrogen Documentation Portal & Procurement Pack

`docs/index.html` is the single self-contained offline documentation portal for both **Hydrogen SIS** (through migrations **`V001`–`V095`**, Compliance Waves `V059`–`V073`, Unified Suite `V074`–`V079`, Roadmap Waves 1–7 `V080`–`V095`, the Split-Screen IEP/504 Writing Studio, Multi-AZ Cloud HA IaC, 6 Online DBA CLI commands, and the **Fable 5.2 (`l24-ui`)** workstation) and **Hydrogen LMS** (Standalone and Unified Suite).

Use the top-bar **`SIS Only` | `Unified` | `LMS Only`** switcher (or open `index.html?mode=sis`, `?mode=unified`, or `?mode=lms`) to focus the left navigation rail, sections, Quick Reference routes, and instant search on your deployment. The switcher persists in `localStorage`, composes with the role tabs and search filter, and automatically switches to `Unified` when following a deep-link `#anchor` belonging to another mode.

- For district RFP, accessibility, security, and student-privacy reviews, see the offline **[Procurement Readiness Pack](procurement/README.md)** ([VPAT 2.5](procurement/vpat-2.5-wcag-2.1-aa.md), [SOC 2 Type II Control Map](procurement/soc2-type2-control-map.md), and [NDPA / Michigan Student Privacy Appendix](procurement/ndpa-mi-student-privacy-appendix.md)).
- For a dedicated SIS staff walkthrough of plain-English bulk actions, smart groups, and printable slips, see [guides/student-action-center.md](guides/student-action-center.md).

It has no build step and loads zero assets from the network. Open `docs/index.html` directly over `file://`, or serve `docs/` from IIS or nginx.

| File / Directory | Purpose |
| --- | --- |
| [index.html](index.html) | Unified Hydrogen SIS (`V001`–`V095`, Waves 1–7, Multi-AZ Cloud HA IaC `deploy/cloud/`, 6 Online DBA CLI commands in `HydrogenCliRunner`, Procurement links) and Hydrogen LMS (Pilot Setup & `V017` Security Hardening, COC Stations, Mentor Command & Live Follow-Along, Student Today's Plan, Split-Pane Course Designer, Zero-JSON Visual Quiz Builder, Interactive Scene Studio, Michigan Compliance & Family Portal, and 12-action Student Action Center) documentation tagged with `data-product` and `data-persona`. |
| [procurement/README.md](procurement/README.md) | District RFP & security review bundle index covering [VPAT 2.5 (WCAG 2.1 AA + Section 508 + PDF/UA-1)](procurement/vpat-2.5-wcag-2.1-aa.md), [SOC 2 Type II Control Map](procurement/soc2-type2-control-map.md), and [NDPA v1/v2 & Michigan Student Privacy Appendix](procurement/ndpa-mi-student-privacy-appendix.md). |
| `docs.css` | Flat `l24-ui` design tokens matching `hydrogen-web`'s `css/ui/tokens.css`: local Selawik weights, light (`300`) titles, `tabular-nums`, square corners, zero gradients and zero drop shadows. |
| `fonts/` | Selawik `300`, `400` and `600` (`woff2`) plus `Selawik-LICENSE.txt` (SIL Open Font License 1.1). |
| `images/lms/` | 14 live `1440×960` Hydrogen LMS screenshots embedded in `index.html`. |
| `docs.js` | Plain script (no ES modules, works over `file://`): `SIS Only` / `Unified` / `LMS Only` switcher (`?mode=` + `localStorage` + deep-link auto-reveal), instant search (`/` or `Ctrl+K`), persona tabs, code copy buttons, screenshot placeholders and zoom lightbox, and active-section rail. |
| `screenshots/manifest.json` | 44 screenshot specs (desktop `1440x900` and mobile `390x844`) spanning all 9 core modules, Unified Suite, MiDataHub, K-12 SSO, LMS screens, `/setup`, and `/county`. |
| `screenshots/capture.mjs` | Playwright capture runner using the 1-click **Development sign-in** buttons on `/sign-in` under the `conformance` profile (with email/OTP fallback). |
| [verify-docs.mjs](verify-docs.mjs) | Zero-dependency Node.js verifier checking anchors, local links across `index.html`, `README.md`, and `procurement/*.md`, manifest/figure parity, required 9-module route coverage, offline rules, all 10 banned words across portal + procurement bundle, WCAG 2.1 AA contrast, and flat styling. |

## Verification

```sh
node docs/verify-docs.mjs
node --check docs/docs.js
node --check docs/screenshots/capture.mjs
node deploy/cloud/validate-iac.mjs
node docs/screenshots/capture.mjs --list
```

## Online DBA CLI Quick Reference (`HydrogenCliRunner`)

Six pre-boot SQL Server DBA operations run directly from `hydrogen-app.jar` (refusing raw password flags; requiring `--password-env <ENV_VAR>` and `encrypt=true`, emitting `--json` with zero student PII):

```sh
java -jar hydrogen-app.jar db-check --url "$HYDROGEN_SQL_URL" --user dba --password-env HYDROGEN_SQL_PASSWORD --json
java -jar hydrogen-app.jar db-migrate-status --url "$HYDROGEN_SQL_URL" --user dba --password-env HYDROGEN_SQL_PASSWORD --json
java -jar hydrogen-app.jar backup-verify --url "$HYDROGEN_SQL_URL" --user dba --password-env HYDROGEN_SQL_PASSWORD --rehearse --json
java -jar hydrogen-app.jar kek-rotate-plan --url "$HYDROGEN_SQL_URL" --user dba --password-env HYDROGEN_SQL_PASSWORD --json
java -jar hydrogen-app.jar tenant-health --mode multi --url "$HYDROGEN_CONTROL_URL" --user dba --password-env HYDROGEN_SQL_PASSWORD --json
java -jar hydrogen-app.jar index-fragmentation-report --url "$HYDROGEN_SQL_URL" --user dba --password-env HYDROGEN_SQL_PASSWORD --json
```

## Multi-Module Screenshot Capture

Until `screenshots/<id>.png` exists on disk, each `<figure class="doc-shot">` displays a compact blueprint placeholder card. Once captured, the PNG automatically replaces the placeholder and opens full size on click.

```sh
(cd conformance/playwright && npm ci && npx playwright install chromium)
java -jar hydrogen-app/build/libs/hydrogen-app-0.1.0-SNAPSHOT.jar \
    --spring.profiles.active=conformance --server.port=18080

node docs/screenshots/capture.mjs                 # all ready desktop (1440x900) & mobile (390x844) shots
node docs/screenshots/capture.mjs --list          # inspect manifest entries, viewports, personas & routes
node docs/screenshots/capture.mjs --module sped   # capture entries matching id, section or route substring
node docs/screenshots/capture.mjs sign-in home-desktop
```

The `conformance` profile requires SQL Server (`HYDROGEN_SQL_URL`, `HYDROGEN_SQL_USER`, `HYDROGEN_SQL_PASSWORD`), seeds `district-a.localtest.me` across `V001`–`V095`, and enables the conformance-only **Development sign-in** buttons (`POST /_conformance/dev-sign-in`). Entries marked `"ready": false` (`/setup` first-run wizard and `/county` separate `roles=hub` DMZ process) run outside the conformance server and can be captured separately.
