# Hydrogen SIS — Orbit Chromatic Design System & UI Consistency Specification

**Date:** 2026-12-15  
**Status:** Approved for Implementation  
**Supersedes:** `docs/superpowers/specs/2026-12-14-orbit-subtle-metallic-polish-design.md`  
**Scope:** System-wide UI consistency, Orbit shell refinement, component unification, Student Record frame unification, Portal/Auth boundary fixes, and copy hygiene across `hydrogen-web` (215 JTE templates, 44 CSS stylesheets, shell JS, and UI architecture tests).

---

## 1. Executive Summary & Why

Hydrogen SIS's default **Administrative Suite (`orbit`)** shell and its bold, full-color KPI/action tiles are well-liked in field testing for their high scanability and unmistakable K-12 operations presence. However, incremental styling passes left the frontend caught in a **four-era collision**:

1. **Material clash:** Bold, flat `0px` color tiles (`#0072C6`, `#217346`, `#C43E1C`, `#E51400`) and flat colored Deck 2 squares sit alongside 3-stop glossy brushed-silver gradients on Deck 1/2, card headers, and table headers.
2. **Card & table header breakage:** Non-flush `.b3c-box` cards render a detached bordered metallic bar *inset* inside `14px 18px 16px` white padding, while `.b3c-box--flush` cards directly underneath render full-bleed headers welded directly to an identical metallic `thead th` ("double metallic sandwich").
3. **Module override drift & broken CSS math:** 23 of 25 module CSS files append **5,595 lines** of legacy `body.skin--orbit` overrides loaded inside `<body>` (163 templates inject `<link>` after `orbit.css`), re-introducing glossy gradients, drop shadows, and **33 invalid `calc(var(--orbit-radius-card, 8px) - 1px)` rules** (silently dropped because `--orbit-radius-card` is unitless `0`).
4. **Control & form inconsistency:** Inputs (`28px`) sit next to buttons (`30px`), native `<select>` borders render darker than `<input>` borders without a custom chevron, primary submit buttons (`Record check-in`, `Save mark`) use washed-out `.sx-button-quiet`, checkboxes dangle beneath labels in vertical `.sx-field` stacks, and **17 separate module banner families** plus dual `sx-*`/`app-*` systems coexist.
5. **Cross-screen ergonomic gaps:** Only 4 of 15 student tabs use `students/frame.jte` (breaking Prev/Next working lists, jumping header height, and wrapping 15 pivots onto two rows); `/account/security` ejects family portal users into admin Orbit chrome; raw database/engineering jargon (`Special factors JSON`, `syncs V022`, `record_changes`, `No provider JAR`, `Monthly budget (cents)`, snake_case enums) leaks into UI copy.

**Solution — Orbit Chromatic:** Embrace the bold flat color tiles and Orbit's beloved 2-deck shell as **one unified architectural color-block design system**. Drop all 3-stop glossy/metallic gradients so the flat Deck 1/2 bars, Deck 2 color squares, big semantic KPI tiles, Home Today/To-Do tiles, matte color-keyed edge-to-edge card headers, flat column headers, and crisp `32px` square controls speak a single, unmistakable visual language.

---

## 2. Design Direction & Principles

- **Product:** A K-12 Student Information System built for 8-hour daily shifts by registrars, attendance clerks, teachers, counselors, nurses, administrators, and families.
- **Character:** `bold, architectural, exacting` — zero generic SaaS softness, zero decorative fluff, zero glossy 2000s chrome.
- **Material & Geometry:** Strictly flat, **0px square corners** everywhere (`0px` explicit length unit — never unitless `0` in `calc()`), zero multi-stop sheen gradients, zero decorative card drop shadows (`box-shadow` reserved strictly for floating callouts/popovers and crisp inner selection bars).
- **Grid:** Strict **4px / 8px architectural grid** (`4, 8, 12, 16, 20, 24, 32px`). Equal sibling cards share equal heights and aligned bottom action bars.
- **Color Hierarchy:**
  - **Loud only where signal belongs:** Top 2-deck brand bar, Deck 2 color squares, big semantic KPI tiles, Home Today/To-Do blocks, primary Cobalt CTAs, and solid Tier-3 confidential headers.
  - **Quiet everywhere data lives:** Matte cool-slate canvas, pure white (or `#22252A` dark) operational cards, edge-to-edge matte-slate card headers with a crisp **4px left color key**, lighter flat `thead th` column strips, subtle zebra rows, and tabular numerals.

---

## 3. Non-Negotiable Architectural & Compliance Invariants

Every track and subagent MUST preserve all of the following security, accessibility, and hygiene gates:

1. **Strict CSP (`CspNonceFilter`):**
   - Zero inline `style="..."` attributes in JTE templates.
   - Zero inline `on*=` event handlers.
   - Zero inline `<script>` tags without `src` (externalize `fees/desk.jte:328-371` during Track 5).
   - Zero `.style.` property mutations in `/js/skins/*.js`.
2. **Zero Inline `<svg>` in Shell & Layout Templates:**
   - All `layout/**/*.jte` and `ui/appearance.jte` MUST contain zero `<svg>` tags; continue using self-hosted `L24 Icons` / `Segoe UI Symbol L24` font glyphs.
3. **100% Same-Origin Assets:**
   - Zero `http://`, `https://`, `url(//`, or `url("//` in any stylesheet, script, or template.
   - Every `@import` and `url(...)` must resolve to an existing file under `static/`. Self-hosted **Selawik** (`300, 350, 400, 600, 700` + `Selawik-LICENSE.txt`) remains the primary typeface.
4. **Zero Hardcoded Hex Colors in Skin CSS:**
   - `/css/skins/orbit.css`, `/css/skins/hydrogen.css`, and `/css/skins/appearance.css` MUST contain **zero `#hex` color literals** — derive every Orbit Chromatic surface strictly from `ui/tokens.css` variables and `color-mix(in srgb, ...)`.
5. **Strict Tier-3 Confidentiality Color Lock:**
   - `/css/skins/*.css`, `layout/**/*.jte`, and `ui/appearance.jte` MUST contain **zero** occurrences of the reserved confidential token (`--ui-` + reserved hue name), `#007278`, or its hue name (even in comments!).
   - That reserved confidential hue (`#077568` via `var(--ui-teal)` in domain modules) is locked **exclusively** to Tier-3 protected compartments (Special Education clinical/IEP notes, Health/Clinic records, Counseling notes, USDA Meal Eligibility, Fee Waivers, McKinney-Vento/Foster). It MUST be removed from routine KPI tiles (`cafeteria.css`, `fees.css`, `transportation.css`) and standardized to `var(--ui-teal)` (never hardcoded `#007278`).
6. **WCAG 2.1 AA Contrast & Exact Base Token Contract:**
   - Preserve all 25 automated WCAG AA foreground/background contrast pairs (≥ 4.5:1 text, ≥ 3.0:1 control borders) and base hex values asserted in `B3cShellAndCopyHygieneTest` (`ui/tokens.css`).
   - Full parity across **Light Mode**, **Desktop Dark Mode (`.dark-mode`)**, **Phone OLED Dark Mode (`@media (max-width: 599px) .dark-mode`)**, **High-Contrast Reading Theme (`body.a11y-contrast`)**, **`@media (forced-colors: active)`**, **Reduced Motion (`prefers-reduced-motion` + `body.a11y-reduced-motion`)**, and **Print (`@media print`)**.
7. **FERPA Privacy Blur:**
   - Server-rendered `.is-privacy-blurred` class before `<script>`, `.is-privacy-blurred [data-pii-blur] { filter: blur(6px); user-select: none; }`, cleared cleanly in `@media print` for authorized print sheets.
8. **Banned Product Copy Hygiene:**
   - Never include any competitor or third-party OS/suite names banned by `B3cShellAndCopyHygieneTest` and `UiShellArchitectureTest` in any template, stylesheet, JS file, or comment.

---

## 4. Token & Visual System Specification

### 4.1 Spacing & Sizing Scale (`css/ui/tokens.css`)
Add missing 4px-grid steps so ad-hoc `14px 18px 16px` padding and `calc(3 * var(--space-1))` hacks disappear:

| Token | Value | Usage |
|---|---|---|
| `--space-1` | `0.25rem` (`4px`) | Inline label/icon gaps, chip padding |
| `--space-2` | `0.5rem` (`8px`) | Tile grid gutters, form action gaps, compact padding |
| `--space-2-5` | `0.75rem` (`12px`) | Standard card body padding, page canvas gutter, form grid gap |
| `--space-3` | `1rem` (`16px`) | Spacious card body padding, section vertical separation |
| `--space-3-5` | `1.25rem` (`20px`) | Wide section breaks |
| `--space-4` | `1.5rem` (`24px`) | Major layout gaps |
| `--control-height` | `2rem` (`32px`) | Unified desktop height for inputs, selects, and buttons (`1.75rem` / `28px` in `.orbit-compressed`; `2.75rem` / `44px` on `<= 599px` touch) |

### 4.2 Orbit Chromatic Surface Tokens (`css/skins/orbit.css` — 100% Token/color-mix Derived)

| Token | Light Mode Formula | Dark Mode Formula | Role |
|---|---|---|---|
| `--orbit-radius-card` | `0px` | `0px` | Explicit unitful zero (safe in `calc()`) |
| `--orbit-radius-control` | `0px` | `0px` | Explicit unitful zero |
| `--orbit-radius-pill` | `0px` | `0px` | Explicit unitful zero |
| `--orbit-canvas-bg` | `color-mix(in srgb, var(--ui-blue-grey) 10%, var(--ui-page-alt))` | `color-mix(in srgb, var(--ui-page) 92%, var(--ui-black))` | Matte cool-slate workspace background |
| `--orbit-card-border` | `color-mix(in srgb, var(--ui-blue-grey) 28%, var(--ui-box-border))` | `color-mix(in srgb, var(--ui-blue-grey) 32%, var(--ui-box-border))` | Crisp architectural 1px card border |
| `--orbit-card-head-bg` | `color-mix(in srgb, var(--ui-blue-grey) 13%, var(--ui-box))` | `color-mix(in srgb, var(--ui-blue-grey) 18%, var(--ui-box))` | Flat matte-slate edge-to-edge card header |
| `--orbit-thead-bg` | `color-mix(in srgb, var(--ui-blue-grey) 6%, var(--ui-box))` | `color-mix(in srgb, var(--ui-blue-grey) 9%, var(--ui-box))` | Lighter flat column header strip under card header |
| `--orbit-zebra-bg` | `color-mix(in srgb, var(--ui-page-alt) 65%, var(--ui-box))` | `color-mix(in srgb, var(--ui-page) 55%, var(--ui-box))` | Subtle alternating table row tint |
| `--orbit-card-shadow` | `none` | `none` | Strictly flat cards |

### 4.3 Semantic Color Grammar (Every Color Has ONE Job)

| Semantic Role | Token | Permitted Surfaces |
|---|---|---|
| **Operations / Primary** | `--accent` (`--ui-blue`) | Deck 1/2 bar, primary CTAs, active nav/pivots, standard card 4px left key, enrollment/ops KPI tiles |
| **Positive / On-Track** | `--ui-green` | Deck 2 Menu square, Present/Submitted/Approved KPI tiles, success banners/chips, completed card 4px left key |
| **Action Queue / To-Do** | `--ui-deep-orange` | Home To-Do solid header & count squares, overdue-action card 4px left key |
| **Pending / Attention** | `--ui-orange` | Pending Excuses / Tardy KPI tiles, warning banners/chips, pending-review card 4px left key |
| **Alert / Blocker** | `--ui-red` | Unexcused / Overdue Compliance KPI tiles, error banners/chips, destructive actions |
| **Academic / Neutral Total** | `--ui-indigo` / `--ui-blue-grey` | GPA/Credit KPI tiles, Workspaces square, filter toolbars, neutral counts |
| **AI Assistant Attribution** | `--ui-deep-purple` | AI speaker label & Ask AI card 4px left key only (no glowing prism shadows) |
| **Tier-3 Confidential (LOCKED)** | `--ui-teal` (domain CSS only) | **Exclusively** SPED, Health, Counseling, USDA Eligibility, Fee Waivers, McKinney-Vento/Foster solid headers, badges, and protected-record tiles |

---

## 5. Component-by-Component Specification

### 5.1 Orbit 2-Deck Header & Navigation Chrome (`orbit_chrome.jte`, `orbit.css`, `orbit.js`, `ShellNavigation.java`)
- **Flat Deck 1 (`40px`, `36px` compressed) & Flat Deck 2 (`34px`, `30px` compressed):**
  - Remove 3-stop `linear-gradient()` glossy shines and `box-shadow` drop shadows from `.orbit-deck1`, `.orbit-deck2`, and `.orbit-sq`.
  - Deck 1 uses solid `var(--accent)`; Deck 2 uses solid `var(--accent-dark)` separated by a crisp `1px` translucent hairline (`color-mix(in srgb, var(--ui-on-color) 18%, transparent)`).
  - Deck 2 trigger squares remain crisp flat solid blocks (`--ui-green` Menu, `color-mix(in srgb, var(--accent) 82%, var(--ui-on-color))` Favorites, `--ui-blue-grey` Workspaces) with subtle hover state.
- **Navigation Hygiene:**
  - Make active left-rail module items in `layout/module_item.jte` clickable `<a>` links (preserving `aria-current="page"`) so users deep in a module can return to module root in one click.
  - Deduplicate `ShellNavigation.java`: remove duplicate `/home` entry in Workspaces and reduce `Appearance & Skins` from 4 locations to Account Menu + District Settings.
  - Remove redundant `open_in_new` popout `<a>` clones inside the Mega-Menu (cuts keyboard tab stops in half while preserving standard Ctrl/Cmd-click).
  - Omit dead empty `<aside class="b3c-tree">` and `<aside class="b3c-actions">` elements when `tree == null` / `rail == null`.
  - Replace retro `outline: 1px dotted` focus states in Mega-Menu (`orbit.css:605,723`) with crisp `outline: 2px solid var(--accent); outline-offset: -2px;`.
  - Fix `orbit.js` table row click handler to make clicked rows focusable (`tabindex="0"`) and move focus so `↑ / ↓` keyboard row navigation works immediately after clicking a row.
- **Head-Loaded Module Stylesheets (`b3c_shell.jte`):**
  - Add optional `@param String extraCss = null` (or comma/list support for templates loading two files like `students.css` + `gradebook.css`) rendered inside `<head>` *before* `${shell.stylesheetPath()}` so `orbit.css` always wins cascade ties and FOUC disappears across all 163 templates.

### 5.2 Architectural Signal KPI Tiles (`.b3c-figures > div`, `.pe-kpi`, `.sb-kpi`, `.outreach-kpis`, `.sis-today-stats`)
- Keep proud, full-color flat semantic fills (`--accent`, `--ui-green`, `--ui-orange`, `--ui-deep-orange`, `--ui-red`, `--ui-indigo`, `--ui-blue-grey`).
- **Standardized Tile Anatomy:**
  - `min-height: 88px` (`74px` compressed), `padding: 12px 14px 10px`, `gap: 4px`, `border-radius: 0px`, `box-shadow: none`, `background-image: none`.
  - **Kicker / Label (`dt`):** `11px`, `font-weight: 600`, uppercase, `letter-spacing: 0.04em`, `color: color-mix(in srgb, var(--ui-on-color) 88%, transparent)`, positioned cleanly above the figure (`display: flex; flex-direction: column;`).
  - **Primary Figure (`dd`):** `28px` (`24px` compressed), **`font-weight: 600`** (upgrading from fragile `300 Light`), `line-height: 1.1`, `font-variant-numeric: tabular-nums`, `color: var(--ui-on-color)`.
  - **Optional Footer Meta / Comparison Line:** `padding-top: 6px; margin-top: auto; border-top: 1px solid color-mix(in srgb, var(--ui-on-color) 22%, transparent); font-size: 11.5px;`.
- Interactive/linked KPI tiles get a crisp `filter: brightness(1.06)` hover and `outline: 2px solid var(--focus); outline-offset: 2px;` keyboard focus ring.
- **Zero accidental confidential-hue KPIs:** Replace `*-fig--teal` in `cafeteria.css`, `fees.css`, and `transportation.css` with semantic Cobalt/Green/Slate/Amber classes.

### 5.3 Cards (`.b3c-box` & Module Card Containers)
- **Universal Edge-to-Edge Card Headers (Fixes the Floating Inset Box Bug):**
  - Standardize `.b3c-box` padding onto the 4px scale (`padding: var(--space-3)` = `16px`, or `12px` in Orbit).
  - In `orbit.css`, **every** `.b3c-box > .b3c-box__head` (whether `.b3c-box--flush` OR padded `.b3c-box`) stretches edge-to-edge across the card top:
    - Padded `.b3c-box > .b3c-box__head`: negative margin matching `.b3c-box` padding (`margin: -12px -12px 12px;`), `border: 0; border-bottom: 1px solid var(--orbit-card-border);`.
    - Flush `.b3c-box--flush > .b3c-box__head`: `margin: 0; border: 0; border-bottom: 1px solid var(--orbit-card-border);`.
  - **Visual Treatment:** Matte flat `background: var(--orbit-card-head-bg)` (no 3-stop gradient), **`border-inline-start: 4px solid var(--accent)`** color key, `min-height: 34px`, `padding: 6px 12px`, `12px` `700` uppercase tracked title in `var(--ui-strong)`, right-aligned quiet meta/action link in sentence case.
  - **Color-Key Modifiers:** Support semantic card header modifiers (`.b3c-box__head--ok`, `--warn`, `--action`, `--neutral`, plus solid `--solid-action` for Home To-Do and solid Tier-3 confidential headers in protected clinical modules).
- **Equal-Height Form Cards:** Multi-column `.b3c-grid` / `.att-desk-grid` containers stretch sibling `.b3c-box` cards (`display: flex; flex-direction: column;`), pushing `.sx-actions` / `.app-form__actions` to the bottom (`margin-top: auto;`) so submit buttons align horizontally across sibling cards.

### 5.4 Data Tables (`.b3c-table-wide`, `.admin-list__table`, `.b3c-table`, `.gb-table`, `.pk-table`, etc.)
- **No Double Header Stack:** `thead th` uses flat `background-color: var(--orbit-thead-bg)` with `border-bottom: 1px solid var(--orbit-card-border)`, `height: 30px`, `padding: 5px 12px`, `font-size: 11.5px`, `font-weight: 600`, `color: var(--ui-quiet)` (sentence case, no heavy silver gradient competing with `.b3c-box__head`).
- **Sticky Header Fix:** Inside bounded scroll wrappers (`.b3c-box__scroll`, `.admin-list__scroll`), `thead th` sticks at `top: 0`; for full-page non-scrolled tables, offset by `top: var(--frame-bar-height)` so column headers never vanish behind Orbit's sticky header.
- **Row Selection & Zebra Consistency:** Apply subtle zebra (`--orbit-zebra-bg`) across *all* standard data tables. Apply row-selection left accent bar **only** to `tbody tr.is-row-selected > :first-child` (`box-shadow: inset 3px 0 0 0 var(--accent);`), never to every cell in the row. Swap link colors to `--ui-strong` + underline on hover/selection so contrast stays ≥ 4.5:1 in both Light and Dark modes.
- **Responsive Stacking & Tabular Figures:** All numeric/date/ID columns use `font-variant-numeric: tabular-nums; white-space: nowrap;`. Consolidate the 17 copy-pasted mobile stack-table CSS blocks into one shared `.b3c-table--stack` utility in `b3c.css` supporting `data-label`. Standardize `<caption>` and `scope="col"` across all tables.

### 5.5 Unified Form Controls, Checkboxes, Toolbars, Banners & Disclosures
- **One Control Height & Border System:**
  - Lock ALL text/date/time/number/search inputs, `<select>` elements, inline table inputs, and buttons across `.app-field`, `.sx-field`, `.b3c-toolbar`, and `.gb-bar` to `height: var(--orbit-ctrl-h)` (`32px` default, `28px` compact, `44px` phone), `border: 1px solid var(--ui-control-border)`, `border-radius: 0px`, `font-size: 12.5px`.
  - Apply the unified custom CSS chevron arrow and `appearance: none` to `.sx-field select`, `.b3c-inline-select`, `.gb-bar select`, and `.app-field__select` alike (eliminates raw dark native `<select>` borders).
  - Unify focus ring: `outline: 2px solid var(--field-focus); outline-offset: -1px; border-color: var(--field-focus);`.
  - Fix dark-mode error text contrast: replace `color: var(--ui-red-dark)` on `.app-field__error, .sx-error` with `color: var(--ui-red-text)` (≥ 4.5:1 in both light and dark modes).
- **Inline Checkboxes:** Replace vertical checkbox `.sx-field` blocks (e.g., `attendance/clerk_desk.jte:226-231`) with horizontal `.app-check` alignment (`input` + `label` inline).
- **Consistent Button Hierarchy:**
  - **Primary action (`.app-button--main` / `.b3c-primary`):** Solid `var(--accent)` fill, `var(--ui-on-color)` text, `border: 1px solid var(--accent-dark)` — used for main form submits (`Record check-in`, `Record check-out`, `Save mark`, `Apply`, `Save`).
  - **Secondary action (`.app-button` / `.app-button--standard`):** `var(--ui-box)` fill, `1px solid var(--ui-control-border)`, `var(--ui-strong)` text (`600` semibold).
  - **Quiet / Ghost action (`.app-button--quiet`):** Transparent border/background, `var(--accent-text)` text — reserved for secondary actions like `Clear`, `Reset`, `Cancel`, never primary form submission.
- **Unified Toolbars, Banners & Disclosures:**
  - Filter toolbars (`.b3c-toolbar`, `.sis-toolbar`, `.b3c-filter`, `.gb-bar`) use flat `var(--ui-box)` surface, `1px solid var(--orbit-card-border)`, `border-inline-start: 4px solid var(--ui-blue-grey)`, `padding: 8px 12px`, and aligned `32px` controls with `Apply` + `Reset`.
  - Introduce one shared `.b3c-banner` primitive in `b3c.css` (`--info`, `--ok`, `--warn`, `--danger`, plus domain `--confidential`) replacing **17 copy-pasted module `*-banner` implementations**.
  - Introduce one shared `.b3c-details` disclosure style in `b3c.css` replacing 9 disparate `<details>` widgets (`Query syntax`, `New assignment`, collapsed SPED/Cafeteria forms).
- **AI Drawer Alignment (`ai.css`):** Remove the stray purple box-shadow glow (`ai.css:488`) and `2px` chat-bubble tail radii (`ai.css:440,455`) in Orbit so Ask AI sits crisply inside the flat `0px` architectural system while keeping `--ui-deep-purple-text` for AI attribution.

---

## 6. Cross-Cutting Screen, UX & Copy Improvements

### 6.1 Smart Home (`home/index.jte`, `ui/sis.css`)
- Keep the signature **Cobalt Today hero tile** and **Burnt-Orange To-Do panel** — they now lock natively into Orbit Chromatic's color-block architecture!
- Upgrade `.sis-today-stat` sub-tiles inside the hero and `.sis-todo-marker` count squares onto the exact `4px/8px` grid with `600` semibold tabular numerals.
- Deduplicate teacher schedules on Home: keep the focused `Happening now` hero + the full `My classes today` table, and make `.sis-day-strip` compact/optional instead of repeating the full schedule a third time.

### 6.2 Unified Student Record Frame (`students/frame.jte`, `layout/student_pivots.jte`)
- Route all 15 student tab templates (`attendance`, `scheduling`, `transcripts`, `discipline`, `health`, `sped`, `transportation`, `counseling`, `cafeteria`, `fees`, `assets`, plus `students/*`) through `students/frame.jte` so:
  - Working-list `‹ Prev` / `Next ›` stepper and `qSuffix` persist seamlessly across every tab.
  - Compact student header (`56×64` portrait/monogram frame, consistent actions, `"Students"` `activeModule`, single `<h1>`) never jumps or drops buttons when switching tabs.
- **Single-Row Student Pivots + `More` Overflow:** Display the 6 highest-frequency tabs (`Summary`, `Attendance`, `Schedule`, `Family`, `Plans`, `Transcript`) inline on a single `34px` row, and group the remaining 9 tabs (`Enrollment`, `Discipline`, `Health`, `Counseling`, `Transportation`, `Cafeteria`, `Fees`, `Assets`, `History`) inside a keyboard-accessible `<details>` `More ▾` dropdown (automatically surfacing the currently active secondary tab if open). Standardize all pivot labels across the entire app to **Sentence case** (removing conflicting `text-transform: lowercase` rules in `controls.css:1113` and `b3c.css`).
- Fix `sped/index.jte:43-52` to pass `canViewEl`, `canViewPrograms`, and `canViewStability` into `@template.sped.pivots`.

### 6.3 Monolithic Forms & Heavy Controls
- `sped/student_sped.jte` (913 lines): Fold the 16-field PLAAFP edit form and the 5+ always-expanded "Add …" forms behind clean `.b3c-details` disclosure bars; fix the hardcoded `workspace.goals().getFirst().id()` bug at line 491 by adding an explicit Goal `<select>`.
- `cafeteria/accounts.jte:186-219`: Replace the O(N) per-student deposit form loop with a single shared deposit panel (or on-demand row action).
- `attendance/clerk_desk.jte:207`: Replace the full-school `<select>` of every student with a fast `Student ID` / datalist search input matching the Check-In/Check-Out cards.

### 6.4 Discoverable Appearance Controls (`ui/appearance.jte`)
- Add **Color Theme** (`Light`, `Dark`, `High Contrast`) and **Interface Density** (`Standard`, `Compact`) controls directly on `/ui/appearance` alongside the shell switcher (`Administrative Suite` vs `Hydrogen Classic`) so staff can discover and persist preferences in one place. Update `.ui-shell-card__preview--orbit` in `appearance.css` to reflect Orbit Chromatic's flat architectural color-block aesthetic.

### 6.5 Family Portal & Auth Continuity
- **Fix Portal Escape Trap:** Detect portal-only users in `account/security.jte` and render inside `layout/portal_shell.jte` instead of `b3c_shell.jte`.
- **Portal Fees Consistency (`fees/portal_fees.jte`):** Keep `@template.portals.nav` active, hide internal accounting codes (`Fund 11`, `Fund 29`) from parents, consolidate receipts into one table, and add an empty-state message.
- **Auth Polish (`auth/sign_in.jte`, `auth/verify_2fa.jte`, `portals/activate.jte`):**
  - Display `${page.districtName()}` cleanly on `sign_in.jte` and `verify_2fa.jte` so families/staff immediately verify they are on their district's portal.
  - Change all-lowercase headings (`sign in`, `enter code`, `second step`, `activate portal`) to sentence case (`Sign in`, `Enter code`, `Verify identity`, `Activate portal`).
  - Remove misleading Parent Portal links from the staff `verify_2fa.jte` left rail, add a same-origin QR code rendering for TOTP enrollment, and add `.h-auth-footer` dark/high-contrast toggles to `portals/activate.jte`.
  - Replace hardcoded hexes in `auth.css` (56 literals) with `tokens.css` variables.

### 6.6 Plain-English Copy & Formatting Scrub
| Area / Template | Current UI Copy | Target Consistent Copy |
|---|---|---|
| `sped/student_sped.jte:406,419` | `Special factors JSON` / `(syncs V022)` | `Special factors` / `Specialized transportation required` |
| `ai/settings.jte:42,51,67` & `ai/drawer.jte` | `No provider JAR`, `ZDR verified`, `Monthly budget (cents)` | `AI provider not installed`, `Zero-data-retention verified`, `Monthly budget ($)` (convert dollars ↔ cents in controller/form) |
| `integrations/service.jte:300,584` & `hub.jte` | `Audited in record_changes`, `AAD binding`, `SPI module` | `All changes logged`, `Encrypted per district`, `Integration connector` |
| `fees/`, `cafeteria/`, `integrations/` | `Append-only financial history / meal ledger` | `Financial history` / `Meal account history` |
| Raw enums (`students`, `attendance`, `fees`, `counseling`, `cafeteria`, `portals`) | `active`, `absent_unexcused`, `grantLevel`, `txnType`, `statusCode` | Formatted display labels (`Active`, `Unexcused absence`, etc.) |
| Student identifier across 5 modules | `Student no.`, `Student number`, `SIS ID`, `ID` | **`Student ID`** everywhere |
| Awkward `(s)` pluralization | `section(s)`, `student(s)`, `check(s)` | Proper singular/plural counts |
| Empty cells in tables (`students/index.jte`) | Dark `Not on file` | Muted `.b3c-quiet` `Not on file` |

---

## 7. Parallel Subagent Execution Plan (Zero-Overlap File Ownership)

Implementation is split into **6 decoupled tracks** so subagents can run in parallel without merge conflicts, followed by a final verification gate:

| Track | Scope & Primary Deliverables | Owned Files (Exclusive) |
|---|---|---|
| **Track 1 — Core Tokens & Orbit Chromatic CSS** | Add 4px spacing tokens (`12px`/`20px`), `32px` control height, shared `.b3c-banner` / `.b3c-details` / `.b3c-table--stack` in `b3c.css`; rewrite `orbit.css` to **Orbit Chromatic** (flat Deck 1/2, edge-to-edge color-keyed matte card headers, flat `thead th` + sticky offset, structured Signal KPI tiles, unified `32px` controls + custom `<select>` chevron, `:first-child` row selection bar, dark-mode `--ui-red-text` fix, explicit `0px` radii); sync `appearance.css`. | `css/ui/tokens.css`, `css/b3c.css`, `css/skins/orbit.css`, `css/skins/appearance.css`, `css/ui/controls.css`, `css/ui/sis.css` (Home hero/todo alignment) |
| **Track 2 — Purge Module CSS Drift & Dead Overrides** | Strip 5,595 lines of stale glossy/shadow/rounded `body.skin--orbit` overrides across all 23 module CSS files; fix all 33 `calc(0 - 1px)` rules; remove accidental `#007278` teal from non-Tier-3 KPI tiles (`cafeteria.css`, `fees.css`, `transportation.css`) and standardize Tier-3 modules to `var(--ui-teal)`; align `ai.css` (remove purple glow & 2px tails); replace hardcoded hexes in `integrations.css` / `auth.css` / print rules with tokens. | `css/ai.css`, `css/assets.css`, `css/auth.css`, `css/cafeteria.css`, `css/calendar_admin.css`, `css/comms_admin.css`, `css/counseling.css`, `css/discipline.css`, `css/fees.css`, `css/gradebook.css`, `css/health.css`, `css/integrations.css`, `css/outreach.css`, `css/passkeys.css`, `css/portals.css`, `css/preenrollment.css`, `css/schedulebuilder.css`, `css/sped.css`, `css/staff_admin.css`, `css/standards.css`, `css/students.css`, `css/substitute.css`, `css/transcripts.css`, `css/transportation.css`, `css/visitors.css` |
| **Track 3 — Shell Chrome, Head CSS Slot & JS Polish** | Add `extraCss` head slot to `b3c_shell.jte` (and migrate body `<link>` tags in layout/core templates); make active `module_item.jte` clickable; remove empty `tree`/`rail` `<aside>` elements; clean duplicate Workspaces/Appearance entries in `ShellNavigation.java`; fix click-to-focus keyboard nav in `orbit.js`; add Theme + Density toggles to `ui/appearance.jte` & controller. | `jte/layout/**`, `jte/ui/appearance.jte`, `js/skins/orbit.js`, `js/hydrogen_shell.js`, `org/hydrogen/web/ui/shell/**` |
| **Track 4 — Unified Student Record Frame & Pivots** | Route all 15 student tab templates through `students/frame.jte` (preserving `qSuffix`, Prev/Next stepper, consistent compact header/actions, `"Students"` `activeModule`); implement 6 primary + `More ▾` overflow in `layout/student_pivots.jte`; pass missing permission flags to `sped/pivots.jte`; migrate student templates' body `<link>` to `extraCss`. | `jte/students/**`, `jte/attendance/student_tab.jte`, `jte/scheduling/student_schedule.jte`, `jte/transcripts/student_tab.jte`, `jte/discipline/student_tab.jte`, `jte/health/student_tab.jte`, `jte/sped/student_sped.jte`, `jte/sped/index.jte`, `jte/transportation/student_tab.jte`, `jte/counseling/student_*.jte`, `jte/cafeteria/student.jte`, `jte/fees/student_tab.jte`, `jte/assets/student.jte` |
| **Track 5 — Operational Desks, Portal Boundary & Auth** | Upgrade `attendance/clerk_desk.jte` (primary submit buttons, inline checkbox, search input replacing full-school `<select>`), `gradebook/section.jte` (unified controls/toolbar), `home/index.jte` (deduplicated teacher schedule), `cafeteria/accounts.jte` (remove O(N) deposit forms), `fees/desk.jte` (externalize inline `<script>`); fix `/account/security` portal shell boundary + `fees/portal_fees.jte` nav/fund codes; polish `auth/sign_in.jte`, `auth/verify_2fa.jte` (district branding, sentence case, TOTP QR), `portals/activate.jte`; migrate remaining body `<link>` tags to `extraCss`. | `jte/home/**`, `jte/attendance/clerk_desk.jte`, `jte/gradebook/**`, `jte/cafeteria/accounts.jte`, `jte/fees/desk.jte`, `jte/fees/portal_fees.jte`, `jte/account/**`, `jte/portals/**`, `jte/auth/**`, `js/fees_desk.js` (new) |
| **Track 6 — Copy Scrub, Test Alignment & Final Gate** | Scrub remaining jargon & raw enum displays (`ai/`, `integrations/`, `sped/`, `students/`, `attendance/`, `fees/`, `cafeteria/`); standardize `Student ID` and Sentence-case pivots; update `UiShellArchitectureTest` & `B3cShellAndCopyHygieneTest` assertions for Orbit Chromatic (flat matte headers, structured Signal KPI tiles, `0px` explicit radii) while keeping every CSP, WCAG AA, zero-SVG, zero-hex-skin, banned-word, and Tier-3 confidentiality assertion strictly green; run full `./gradlew :hydrogen-web:test`. | `jte/ai/**`, `jte/integrations/**`, `src/test/java/org/hydrogen/web/ui/**` + full verification pass |

---

## 8. Acceptance Criteria (Definition of Done)

- [ ] Every `.b3c-box` across all 35 modules renders an identical full-bleed edge-to-edge matte-slate header with a crisp `4px` semantic left color key (zero floating inset header bars).
- [ ] Zero double-stacked heavy gradients between card headers and `thead th`; sticky table headers never clip beneath Orbit's top bar.
- [ ] All KPI tiles render as structured **Orbit Chromatic** flat color blocks (`11px` uppercase kicker, `28px` `600` `tabular-nums`, translucent footer rule) with zero accidental Tier-3 confidential color leakage.
- [ ] Inputs, selects, and buttons share one exact height (`32px` / `28px` compact / `44px` touch), matching borders, custom select chevrons, and crisp primary Cobalt submit buttons.
- [ ] Zero `<link rel="stylesheet">` tags inside `<body>` across all `b3c_shell` templates; zero invalid `calc(0 - 1px)` CSS rules; zero stale glossy `body.skin--orbit` module overrides.
- [ ] All 15 student tabs preserve `‹ Prev` / `Next ›` working-list pagination, consistent header/actions, and single-row `6 + More ▾` pivots.
- [ ] Family/student `/account/security` stays inside `portal_shell`; `auth/sign_in.jte` shows district identity; `auth/verify_2fa.jte` renders a same-origin TOTP QR code.
- [ ] Zero engineering jargon (`JSON`, `V022`, `record_changes`, `provider JAR`, `AAD`, `cents` budget) or unformatted snake_case enums visible in UI copy.
- [ ] `./gradlew :hydrogen-web:test` passes 100% — including `UiShellArchitectureTest`, `B3cShellAndCopyHygieneTest`, and all module controller tests.
