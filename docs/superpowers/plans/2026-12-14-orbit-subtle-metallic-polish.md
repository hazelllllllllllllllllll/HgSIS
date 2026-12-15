# Administrative Suite (`orbit`) Subtle Rounded & Metallic Polish Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Polish the Administrative Suite (`orbit`) UI skin with slightly rounded cards, popovers, KPIs, buttons, and inputs, subtle header/button gradients, and brushed metallic accents along the tops of tables and card headers while preserving the existing layout and Hydrogen Classic.

**Architecture:** All changes live in `/css/skins/orbit.css` (scoped under `:root:has(> body.skin--orbit)` and `body.skin--orbit`) and the `.ui-shell-card__preview--orbit` preview styles in `/css/skins/appearance.css`, plus static contract assertions in `UiShellArchitectureTest.java`. Metallic and gradient finishes are built strictly from `ui/tokens.css` variables and `color-mix()` with dedicated `.dark-mode` token tuning so every school accent and dark mode adapts automatically without touching templates, controllers, or module stylesheets.

**Tech Stack:** CSS Custom Properties, CSS `color-mix()`, Spring Boot / JUnit 5 (`UiShellArchitectureTest`, `B3cShellAndCopyHygieneTest`), Gradle (`gradlew.bat`).

**Spec:** `docs/superpowers/specs/2026-12-14-orbit-subtle-metallic-polish-design.md`

## Global Constraints

- Zero hardcoded `#hex` color literals in `/css/skins/*.css` (`HEX_COLOR` check in `UiShellArchitectureTest`).
- Zero teal tokens or strings (`--ui-teal`, `teal`, `007278`) in `/css/skins/*.css`.
- Zero inline `style=`, `on*=`, `<script>`, `<svg>`, external URLs (`http://`, `https://`, `url(//`), or `.style.` mutations.
- Zero banned words (`PowerSchool`, `MISTAR`, `Skyward`, `Infinite Campus`, `Synergy`, `Aeries`, `Metro`, `SharePoint`, `Office`, `Windows`) anywhere in stylesheets or comments.
- Preserve semantic full-color KPI tile and alert box backgrounds (commit `7143b09`).
- Preserve existing Deck 1 / Deck 2 layout, compact Deck 2 icon triggers, focus mode, responsive breakpoints, and Hydrogen Classic (`hydrogen.css`).

## Review Focus

1. **Sticky table header opacity:** `thead th` uses `position: sticky; top: 0;` — its metallic gradient must be 100% opaque (no `transparent` stops) in both light and dark modes so scrolling rows never bleed through behind column labels.
2. **Dropdown/popover clipping inside rounded cards:** Rounding `.b3c-box` and module cards must NOT blindly apply `overflow: hidden` to card containers that may hold popovers or horizontal scroll wrappers; round header top corners (`border-radius: calc(var(--orbit-radius-card) - 1px) calc(var(--orbit-radius-card) - 1px) 0 0`) cleanly instead.
3. **Full-color KPI tile preservation:** KPI tile sheen on `.b3c-figures > div` (and `.pe-kpi`, `.sb-kpi`) must layer via `background-image` (never `background:` shorthand) so semantic `background-color` fills from `b3c.css` and module stylesheets stay intact.
4. **Dark mode metallic balance:** Light-mode brushed silver uses bright `--ui-on-color` highlights that would glare in `.dark-mode`; `.dark-mode` must override the `--orbit-metal-*` tokens to low-glare dark brushed slate.
5. **High-contrast & print safety:** `@media print` must reset card shadows/gradients to crisp flat print output, and high-contrast reading mode (`body.a11y-contrast`) must not be overridden by metallic gradients.

---

### Task 1: Pin Orbit Polish & Safety Contracts in `UiShellArchitectureTest`

**Files:**
- Modify: `hydrogen-web/src/test/java/org/hydrogen/web/ui/shell/UiShellArchitectureTest.java:401-457`

**Interfaces:**
- Consumes: Existing `UiShellArchitectureTest` static-asset test helpers (`HEX_COLOR`, `assertNoTeal`, `assertNoExternalUrls`, `assertNoBannedWords`).
- Produces: Static stylesheet contract test `orbitPolishMaintainsMetallicHeadersRoundedSurfacesAndKpiPreservation()` verifying the CSS tokens, opaque metallic table headers, dark-mode metallic overrides, rounded cards/buttons, and `background-image`-only KPI sheen.

- [ ] **Step 1: Add failing static-contract test in `UiShellArchitectureTest.java`**

Add a unit test method `orbitPolishMaintainsMetallicHeadersRoundedSurfacesAndKpiPreservation()` right after `staticAssetsAndTemplatesObeyTokenTealLockCspAndCopyHygieneRules()` in `UiShellArchitectureTest.java`:

```java
    @Test
    void orbitPolishMaintainsMetallicHeadersRoundedSurfacesAndKpiPreservation() throws IOException {
        String orbitCss = Files.readString(Path.of("src/main/resources/static/css/skins/orbit.css"));
        String appearanceCss = Files.readString(Path.of("src/main/resources/static/css/skins/appearance.css"));

        // Radius & metallic surface tokens defined for light and dark modes
        assertThat(orbitCss)
                .contains("--orbit-radius-card:")
                .contains("--orbit-radius-control:")
                .contains("--orbit-metal-top:")
                .contains("--orbit-metal-mid:")
                .contains("--orbit-metal-bottom:")
                .contains("--orbit-metal-border:")
                .contains("body.skin--orbit.dark-mode");

        // Brushed metallic linear-gradient applied to table headers and card/toolbar headers
        assertThat(orbitCss)
                .contains("linear-gradient(180deg, var(--orbit-metal-top)")
                .contains("border-radius: var(--orbit-radius-card)")
                .contains("border-radius: var(--orbit-radius-control)");

        // Review Focus #3: KPI tile block uses background-image sheen, never background shorthand reset
        String kpiBlock = sliceBetween(orbitCss, "/* Preserve full-color semantic KPI tile fills", "body.skin--orbit #page-content .b3c-figures dd");
        assertThat(kpiBlock)
                .contains("border-radius: var(--orbit-radius-card)")
                .contains("background-image:")
                .doesNotContain("background:");

        // Review Focus #1: Sticky thead th uses opaque metallic tokens (no transparent stop in table header rule)
        String theadBlock = sliceBetween(orbitCss, "thead th {", "tbody tr {");
        assertThat(theadBlock)
                .contains("linear-gradient(180deg, var(--orbit-metal-top)")
                .doesNotContain("transparent");

        // Review Focus #5: Print mode resets box-shadow and high-contrast guard exists
        assertThat(orbitCss)
                .contains("body.skin--orbit.a11y-contrast")
                .contains("box-shadow: none");

        // Appearance preview card reflects orbit polish
        assertThat(appearanceCss)
                .contains(".ui-shell-card__preview--orbit");
    }
```

- [ ] **Step 2: Run the new test to verify it fails before CSS edits**

Run: `.\gradlew.bat :hydrogen-web:test --tests "org.hydrogen.web.ui.shell.UiShellArchitectureTest.orbitPolishMaintainsMetallicHeadersRoundedSurfacesAndKpiPreservation"`
Expected: FAIL (missing `--orbit-radius-card:` in `orbit.css`).

---

### Task 2: Implement Subtle Rounded & Metallic Polish in `orbit.css`

**Files:**
- Modify: `hydrogen-web/src/main/resources/static/css/skins/orbit.css`

**Interfaces:**
- Consumes: Design tokens in `hydrogen-web/src/main/resources/static/css/ui/tokens.css` (`--accent`, `--accent-dark`, `--accent-light`, `--accent-tint`, `--ui-box`, `--ui-page`, `--ui-page-alt`, `--ui-box-border`, `--ui-line`, `--ui-blue-grey`, `--ui-blue-grey-dark`, `--ui-green`, `--ui-green-dark`, `--ui-strong`, `--ui-on-color`, `--ui-control-border`, `--ui-control-face`, `--ui-callout-shadow`).
- Produces: Scoped Administrative Suite surface tokens (`--orbit-radius-card`, `--orbit-radius-control`, `--orbit-radius-pill`, `--orbit-metal-top`, `--orbit-metal-mid`, `--orbit-metal-bottom`, `--orbit-metal-border`, `--orbit-metal-sheen`, `--orbit-card-shadow`, `--orbit-canvas-bg`) and visual rules across chrome, popovers, cards, tables, KPIs, toolbars, buttons, inputs, chips, print, and high-contrast modes.

- [ ] **Step 1: Add scoped radius, canvas, and metallic surface tokens (+ `.dark-mode` overrides) at top of `orbit.css`**

In `:root:has(> body.skin--orbit)`:
- `--orbit-radius-card: 8px;`
- `--orbit-radius-control: 5px;`
- `--orbit-radius-pill: 999px;`
- `--orbit-canvas-bg: color-mix(in srgb, var(--ui-blue-grey) 7%, var(--ui-page-alt));`
- `--orbit-metal-top: color-mix(in srgb, var(--ui-box) 92%, var(--ui-blue-grey));`
- `--orbit-metal-mid: color-mix(in srgb, var(--ui-page-alt) 86%, var(--ui-blue-grey));`
- `--orbit-metal-bottom: color-mix(in srgb, var(--ui-page-alt) 74%, var(--ui-blue-grey));`
- `--orbit-metal-border: color-mix(in srgb, var(--ui-blue-grey) 32%, var(--ui-box-border));`
- `--orbit-metal-sheen: color-mix(in srgb, var(--ui-on-color) 82%, transparent);`
- `--orbit-card-border: color-mix(in srgb, var(--ui-blue-grey) 22%, var(--ui-box-border));`
- `--orbit-card-shadow: 0 1px 3px color-mix(in srgb, var(--ui-strong) 8%, transparent), 0 1px 1px color-mix(in srgb, var(--ui-strong) 4%, transparent);`

Add `body.skin--orbit.dark-mode` override block right beneath:
- `--orbit-canvas-bg: var(--ui-page);`
- `--orbit-metal-top: color-mix(in srgb, var(--ui-box) 82%, var(--ui-blue-grey));`
- `--orbit-metal-mid: color-mix(in srgb, var(--ui-box) 90%, var(--ui-blue-grey-dark));`
- `--orbit-metal-bottom: color-mix(in srgb, var(--ui-page) 68%, var(--ui-box));`
- `--orbit-metal-border: color-mix(in srgb, var(--ui-blue-grey) 38%, var(--ui-box-border));`
- `--orbit-metal-sheen: color-mix(in srgb, var(--ui-on-color) 14%, transparent);`
- `--orbit-card-border: color-mix(in srgb, var(--ui-blue-grey) 26%, var(--ui-box-border));`
- `--orbit-card-shadow: 0 2px 6px color-mix(in srgb, var(--ui-black) 35%, transparent);`

- [ ] **Step 2: Refine Deck 1, Deck 2, popovers, and mega-menu with subtle gradients, metallic hairlines, and slight rounding**

Update chrome selectors in `orbit.css`:
- `.orbit-header`: subtle bottom elevation shadow (`0 2px 6px color-mix(in srgb, var(--ui-strong) 14%, transparent)`).
- `.orbit-deck1`: restrained vertical anodized gradient (`linear-gradient(180deg, color-mix(in srgb, var(--accent-light) 22%, var(--accent)) 0%, var(--accent) 55%, color-mix(in srgb, var(--accent-dark) 40%, var(--accent)) 100%)`) + `box-shadow: inset 0 1px 0 color-mix(in srgb, var(--ui-on-color) 28%, transparent)`.
- `.orbit-emblem`: subtle metallic rim highlight (`box-shadow: inset 0 1px 1px color-mix(in srgb, var(--ui-on-color) 45%, transparent)`).
- `.b3c-quick-input`: `border-radius: var(--orbit-radius-control);` with subtle recessed shadow; `.b3c-kbd`: `border-radius: 3px;`.
- `.b3c-account__panel`: `border-radius: var(--orbit-radius-card); overflow: hidden; border-color: var(--orbit-card-border);`.
- `.orbit-deck2`: subtle depth gradient (`linear-gradient(180deg, var(--accent-dark) 0%, color-mix(in srgb, var(--accent-dark) 84%, var(--ui-strong)) 100%)`) + `box-shadow: inset 0 1px 0 color-mix(in srgb, var(--ui-on-color) 18%, transparent)`.
- `.orbit-sq` (compact 38px triggers preserved): subtle top-edge specular gradient (`background-image: linear-gradient(180deg, color-mix(in srgb, var(--ui-on-color) 16%, transparent) 0%, transparent 55%)`) + `box-shadow: inset 0 1px 0 color-mix(in srgb, var(--ui-on-color) 26%, transparent)`; tooltip `border-radius: 4px;`.
- `.orbit-home-link`, `.orbit-crumb-btn`, `.orbit-fav-star`, `.orbit-util-btn`: `border-radius: var(--orbit-radius-control);` on hover/focus states (keeping Deck 2 height compact).
- `.orbit-megamenu` & `.orbit-popover`: `border-radius: 0 0 var(--orbit-radius-card) var(--orbit-radius-card); overflow: hidden; border-color: var(--orbit-metal-border);` with metallic sheen on `.orbit-popover__head` (`linear-gradient(180deg, var(--orbit-metal-top) 0%, var(--orbit-metal-mid) 54%, var(--orbit-metal-bottom) 100%)`).

- [ ] **Step 3: Polish page header, canvas, cards, metallic table/card/toolbar headers, KPIs, buttons, inputs, and chips**

Update `#page-content` and framing selectors in `orbit.css`:
- `.b3c-main` & `#page-content`: use `background: var(--orbit-canvas-bg);` so crisp `--ui-box` cards stand out gently.
- `.b3c-main > .frame-page-header`: subtle vertical gradient (`linear-gradient(180deg, var(--ui-box) 0%, color-mix(in srgb, var(--ui-page-alt) 55%, var(--ui-box)) 100%)`) and `border-bottom-color: var(--orbit-metal-border)`.
- **Slightly rounded cards & containers** (without blind `overflow: hidden`):
  - `.b3c-box:not(.ai-unavailable)`, `.app-flat-box`, `.gb-box`, `.int-card`, `.hlth-card`, `.hlth-note-card`, `.sped-session-card`, `.cms-test-card`, `.fee-preview-card`, `.sbg-domain-card`, `.trn-driver-card`, `.trn-queue-card`, `.trn-note-card`, `.sub-note-card`, `.vis-alert-card`, `.pe-approve-panel`, `.sis-todo-panel`:
    `border: 1px solid var(--orbit-card-border); border-radius: var(--orbit-radius-card); background: var(--ui-box); box-shadow: var(--orbit-card-shadow);`
- **Metallic tops for card headers & toolbars:**
  - `.b3c-box:not(.ai-unavailable) > .b3c-box__head`, `.sis-todo-panel__head`, `.int-card__head`, `.hlth-card__head`, `.sped-session-card__head`, `.trn-driver-card__head`:
    `border-radius: calc(var(--orbit-radius-card) - 1px) calc(var(--orbit-radius-card) - 1px) 0 0; background: linear-gradient(180deg, var(--orbit-metal-top) 0%, var(--orbit-metal-mid) 54%, var(--orbit-metal-bottom) 100%); border-bottom: 1px solid var(--orbit-metal-border); box-shadow: inset 0 1px 0 var(--orbit-metal-sheen);`
  - `.b3c-toolbar`, `.sis-toolbar`, `.gb-toolbar`, `.rc-toolbar`, `.cns-print-toolbar`, `.sped-print-toolbar`, `.stf-print-toolbar`:
    `border-radius: var(--orbit-radius-control); border: 1px solid var(--orbit-metal-border); background: linear-gradient(180deg, var(--orbit-metal-top) 0%, var(--orbit-metal-mid) 54%, var(--orbit-metal-bottom) 100%); box-shadow: inset 0 1px 0 var(--orbit-metal-sheen);`
- **Metallic tops of tables (opaque sticky headers):**
  - Data tables (`.admin-list__table`, `.b3c-table-wide`, `.b3c-table`, `.gb-table`, `.pk-table`, `.rc-table`, `.pe-guardians-table`, `.vis-watchlist-table`):
    - `thead th`: opaque brushed metallic gradient `background: linear-gradient(180deg, var(--orbit-metal-top) 0%, var(--orbit-metal-mid) 52%, var(--orbit-metal-bottom) 100%); border-bottom: 1px solid var(--orbit-metal-border); box-shadow: inset 0 1px 0 var(--orbit-metal-sheen);` (zero `transparent` stops so sticky rows never bleed through).
    - Top corner rounding when a table is the first child inside a rounded box/scroll container (`:first-child` / `:last-child` `th`).
- **Slightly rounded KPI tiles (preserving full-color semantic fills):**
  - `.b3c-figures > div`, `.pe-kpi`, `.sb-kpi`:
    `border-radius: var(--orbit-radius-card); background-image: linear-gradient(180deg, color-mix(in srgb, var(--ui-on-color) 14%, transparent) 0%, transparent 52%, color-mix(in srgb, var(--ui-strong) 10%, transparent) 100%); box-shadow: inset 0 1px 0 color-mix(in srgb, var(--ui-on-color) 28%, transparent), var(--orbit-card-shadow);`
- **Slightly rounded buttons, inputs, selects, chips & notices:**
  - Standard/secondary buttons (`.app-button`, `.mdc-button`, `.sx-button`, `.sx-button-quiet`, `.sub-button`, `.b3c-tool`, `.app-icon-button`): `border-radius: var(--orbit-radius-control);` and standard outlined buttons (`.app-button--standard`, `.sx-button:not(.b3c-primary)`): subtle brushed gradient (`linear-gradient(180deg, var(--ui-box) 0%, var(--orbit-metal-mid) 100%)`), `border-color: var(--orbit-metal-border)`, `box-shadow: inset 0 1px 0 var(--orbit-metal-sheen)`.
  - Primary/main buttons (`.b3c-primary`, `.app-button--main`, `.sis-hero-btn--primary`, `.mdc-button--raised`, `.mdc-button--unelevated`): `border-radius: var(--orbit-radius-control); background-image: linear-gradient(180deg, color-mix(in srgb, var(--ui-on-color) 18%, transparent) 0%, transparent 55%, color-mix(in srgb, var(--ui-strong) 14%, transparent) 100%); box-shadow: inset 0 1px 0 color-mix(in srgb, var(--ui-on-color) 32%, transparent), 0 1px 2px color-mix(in srgb, var(--ui-strong) 16%, transparent);`.
  - Form controls (`.sx-form`, `.app-field` inputs/selects/textareas): `border-radius: var(--orbit-radius-control);`.
  - Chips/badges (`.b3c-chip`, `.app-chip`, `.gb-chip`, `.gb-grade-pill`, `.pe-badge`, `.sb-badge`, `.sub-chip`, `.sub-pill`) & notices (`.sx-notice`, `.app-notice`): subtle `border-radius: var(--orbit-radius-pill)` on chips/pills and `var(--orbit-radius-card)` on notice boxes.
- **High-contrast & print overrides:**
  - In `@media print`: `box-shadow: none; background-image: none;` on `#page-content .b3c-box` and `thead th`.
  - Add `body.skin--orbit.a11y-contrast` block clearing metallic gradients and shadows (`background-image: none; box-shadow: none;`) so high-contrast mode remains pure monochrome/yellow.

- [ ] **Step 4: Run `UiShellArchitectureTest` to verify `orbit.css` passes all rules**

Run: `.\gradlew.bat :hydrogen-web:test --tests org.hydrogen.web.ui.shell.UiShellArchitectureTest`
Expected: `orbitPolishMaintainsMetallicHeadersRoundedSurfacesAndKpiPreservation` still fails ONLY on the `appearance.css` assertion (all other tests in `UiShellArchitectureTest` PASS).

---

### Task 3: Sync Administrative Suite Preview Card in `appearance.css` & Run Full Verification

**Files:**
- Modify: `hydrogen-web/src/main/resources/static/css/skins/appearance.css`

**Interfaces:**
- Consumes: `.ui-shell-card__preview--orbit` rendered by `hydrogen-web/src/main/jte/ui/appearance.jte`.
- Produces: Scoped preview styling in `appearance.css` showing subtle header gradient, rounded mini-cards, and metallic mini-card header top strips on the Administrative Suite gallery card (leaving Hydrogen Classic's preview flat).

- [ ] **Step 1: Update `appearance.css` for `.ui-shell-card__preview--orbit`**

Add scoped rules in `appearance.css` (zero hex literals, zero teal, zero banned words):
- `.ui-shell-card__preview--orbit .ui-shell-preview__bar`: subtle vertical accent gradient.
- `.ui-shell-card__preview--orbit .ui-shell-preview__deck2`: subtle depth gradient with top specular hairline.
- `.ui-shell-card__preview--orbit .ui-shell-preview__canvas`: cool-tinted canvas (`color-mix(in srgb, var(--ui-blue-grey) 7%, var(--ui-page-alt))`).
- `.ui-shell-card__preview--orbit .ui-shell-preview__card`: `border-radius: 5px; background: linear-gradient(180deg, color-mix(in srgb, var(--ui-page-alt) 72%, var(--ui-blue-grey)) 0 28%, var(--ui-box) 28% 100%); border-color: color-mix(in srgb, var(--ui-blue-grey) 28%, var(--ui-box-border)); box-shadow: inset 0 1px 0 color-mix(in srgb, var(--ui-on-color) 70%, transparent);`.
- When `body.skin--orbit` is active, `.ui-shell-card` and `.ui-appearance__banner` also pick up `border-radius: var(--orbit-radius-card, 8px)` cleanly.

- [ ] **Step 2: Run full UI shell & hygiene test suites**

Run: `.\gradlew.bat :hydrogen-web:test --tests org.hydrogen.web.ui.shell.UiShellArchitectureTest --tests org.hydrogen.web.ui.B3cShellAndCopyHygieneTest`
Expected: ALL tests PASS (zero failures, zero skipped).

- [ ] **Step 3: Visually inspect the rendered result in both light and dark modes (via self-contained token-accurate preview) and commit**

Verify light + dark visual balance of metallic table headers, card headers, slightly rounded cards/buttons, and full-color KPI tiles, then commit:

```bash
git add docs/superpowers/specs/2026-12-14-orbit-subtle-metallic-polish-design.md docs/superpowers/plans/2026-12-14-orbit-subtle-metallic-polish.md hydrogen-web/src/main/resources/static/css/skins/orbit.css hydrogen-web/src/main/resources/static/css/skins/appearance.css hydrogen-web/src/test/java/org/hydrogen/web/ui/shell/UiShellArchitectureTest.java
git commit -m "style(ui): polish Administrative Suite (orbit) with subtle rounding and metallic table/card headers"
```
