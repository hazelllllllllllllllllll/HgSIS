# Hydrogen SIS documentation portal

`docs/index.html` is the offline documentation for Hydrogen SIS: installation and deployment, security and tenancy, the registrar guide, plugins, the offline CLI, and troubleshooting. It has no build step and loads nothing from the network. Open it straight from disk (`file://`), or serve the `docs` folder from IIS or nginx.

| File | What it is |
|---|---|
| `index.html` | All content. Every section and topic carries `data-persona` for the persona filter. |
| `docs.css` | The product's design system (the Rails SIS's l24-ui look): Selawik, light titles, flat white boxes on a light gray page, tabular figures, square corners. Every colour is a token in `:root`, with the same values as `hydrogen-web`'s `css/ui/tokens.css`. |
| `fonts/` | Selawik 300, 400 and 600 and its licence (`Selawik-LICENSE.txt`, SIL Open Font License 1.1), loaded by `docs.css` from disk. |
| `docs.js` | Plain script, no modules: search (`/` or `Ctrl+K`), persona filter, copy buttons, the screenshot placeholders and lightbox, navigation. The page still reads fine without it. |
| `screenshots/manifest.json` | Every screenshot: id, route, district host, viewport, persona, cookies, and whether it can be captured yet (`ready`). |
| `screenshots/capture.mjs` | Captures the `ready` screenshots from a running conformance server with the Playwright package in `conformance/playwright`. |
| `verify-docs.mjs` | Checks the portal (below). No dependencies. |

## Checking it

```sh
node docs/verify-docs.mjs
node --check docs/docs.js && node --check docs/screenshots/capture.mjs
```

`verify-docs.mjs` exits 1 if any check fails. It checks that:

- every `href="#…"` and ARIA reference points to an id that exists, and ids are unique;
- `manifest.json` is valid and its ids match the `data-shot-id` figures in both directions;
- nothing is loaded over `http(s)`: scripts, stylesheets, images, `@import` and `url()`;
- none of the banned competitor names appears in `index.html`, `docs.css` or `docs.js`;
- every text/background token pair in its `PAIRS` list meets WCAG 2.1 AA (4.5:1), with no colour literals outside `:root`;
- the style is the design system's: Selawik loaded from `fonts/` (with its licence beside it), light titles, flat (no gradients, rounded corners or drop shadows), and the landmarks and skip link are present.

If you add a colour token that text is drawn on, add the pair to `PAIRS`.

## Screenshots

Until `screenshots/<id>.png` exists, each figure shows a placeholder card naming the file. Once the PNG is there, the screenshot replaces the card and opens full size on click. To capture them:

```sh
(cd conformance/playwright && npm ci && npx playwright install chromium)
java -jar hydrogen-app/build/libs/hydrogen-app-0.1.0-SNAPSHOT.jar --spring.profiles.active=conformance --server.port=18080
node docs/screenshots/capture.mjs          # every "ready": true entry
node docs/screenshots/capture.mjs --list   # show the manifest
```

The conformance profile needs SQL Server (`HYDROGEN_SQL_URL`, `HYDROGEN_SQL_USER`, `HYDROGEN_SQL_PASSWORD`, as in `.github/workflows/ci.yml`). It seeds `district-a.localtest.me` and serves the `/_conformance/otp` inbox that the script signs in through. Set `BASE_URL` to use another address.

The entries with `"ready": false` can't be served by the conformance build: `/setup` (only on a fresh server with setup enabled), the County Hub (not in `hydrogen-app` yet) and the M2 screens. Capture them by hand and save them under the same file names, or set `ready` to `true` once they exist.

## Keeping it accurate

Each fact on the page comes from the source tree: `application.yml`, the installer README and WiX/WinSW files, the controllers, the migrations and the CLI. When one of those changes, update the matching section. Status badges mean:

- **Shipped**: in the M1 build.
- **Library shipped**: the module and its tests exist, but no screen uses it yet.
- **In Progress (M2)**: being built now.
- **Planned (M3–M7)**: on the roadmap.
