# Administrative Suite (`orbit`) — Subtle Rounded & Metallic Polish

**Date:** 2026-12-14  
**Scope:** Small change — CSS polish pass in `orbit.css` (and matching skin preview card in `appearance.css`)

## Intent & Why

The Administrative Suite (`orbit`) shell currently reads as slightly disconnected: Deck 1, Deck 2, the page header, cards, tables, and buttons all use flat solid fills and hard `0px` corners, while many module controls fall back to Hydrogen Classic's flat rules. The goal is a light, cohesive polish pass on top of the existing layout — keeping its structure and density intact while tying everything together with slight rounding, restrained gradients, and metallic accents along table and card headers.

## Goals, Non-Goals & Anti-Goals

- **Goals:**
  - Introduce a restrained radius scale (`6px`–`8px` for cards/panels/popovers/KPIs, `5px`–`6px` for buttons/inputs/selects, `4px` for Deck 2 compact controls, pill/soft rounding for chips and badges) scoped strictly to `body.skin--orbit`.
  - Add a cohesive **brushed metallic header treatment** to the tops of tables (`thead th` across `.admin-list__table`, `.b3c-table-wide`, `.b3c-table`, `.gb-table`, `.pk-table`, `.rc-table`, `.pe-guardians-table`, `.vis-watchlist-table`) and card/toolbar headers (`.b3c-box__head`, `.b3c-toolbar`, `.sis-toolbar`, `.gb-toolbar`, `.rc-toolbar`) using subtle multi-stop `color-mix()` silver-slate gradients, a crisp `1px` top specular highlight, and a refined metallic bottom divider.
  - Add subtle directional gradients and top-edge specular sheen to the existing Deck 1 / Deck 2 chrome, primary and standard buttons, and full-color KPI tiles so the chrome and content read as one family.
  - Give `#page-content` a lightly grounded canvas behind subtly elevated cards so cards separate cleanly without heavy shadows.
  - Keep the Administrative Suite preview card in `/ui/appearance` (`appearance.css`) consistent with the updated look.
- **Non-Goals:**
  - Redesigning Deck 1/Deck 2 layout, changing Deck 2 square icon triggers into text pills, or altering `orbit_chrome.jte` / `orbit.js` / backend controllers.
  - Modifying Hydrogen Classic (`hydrogen.css`), `b3c.css`, `tokens.css`, or individual module stylesheets.
- **Anti-Goals:**
  - Heavy glossy/aero chrome that bloats dense SIS tables or reduces scanability.
  - Overriding semantic full-color KPI tile or alert box backgrounds (must preserve commit `7143b09`).
  - Breaking dark mode, any of the 12 school color accents, focus visibility, high-contrast mode, or reduced-motion rules.

## Constraints

Enforced by `UiShellArchitectureTest`:
- **Zero hardcoded `#hex` color literals** in `/css/skins/*.css` — 100% `tokens.css` variables + `color-mix()` gradients and shadows.
- **Zero teal tokens or strings** (`--ui-teal`, `teal`, `007278`).
- **Zero inline styles, inline scripts, `<svg>`, or external URLs**, and zero `.style.` mutations in JS.
- Existing `UiShellArchitectureTest` DOM and contract assertions remain untouched and passing.

## Approaches Considered

1. **Anodized Precision (full shell restyle):** Floating page-header card, pill utility buttons, and re-styled Deck 2 triggers. Trade-off: larger visual departure than needed.
2. **Satin Liquid Chrome:** Generous 14px rounding, brushed-silver Deck 2 strip, glossy dual-stop sheen everywhere. Trade-off: too visually heavy for dense data screens.
3. **Forged Slate & Chrome:** Dark gunmetal Deck 2 and dark card headers. Trade-off: heavy chrome weight on multi-card pages.
4. **Incremental Polish on Existing `orbit` (picked):** Keep the exact existing Administrative Suite layout and Deck 2 controls, and apply restrained rounding (`5px`–`8px`), subtle anodized/metallic header & button gradients, and brushed metallic table/card headers across `orbit.css` (plus preview card sync in `appearance.css`). Best fit because it directly solves the "disconnected" feel without changing layout ergonomics or risking regressions.

## Design Details

- **Surface & Radius Tokens (scoped to `:root:has(> body.skin--orbit)`):**
  - `--orbit-radius-card: 8px` (cards, boxes, popovers, mega-menu, KPI tiles, disclosure panels)
  - `--orbit-radius-control: 5px` (buttons, inputs, selects, textareas, Deck 2 triggers/utils, search input)
  - `--orbit-radius-pill: 999px` (chips/status badges where appropriate, or `5px` for compact badges)
  - Brushed metallic gradient helpers derived from `--ui-box`, `--ui-page-alt`, `--ui-blue-grey`, and `--ui-on-color` via `color-mix()` so light mode produces cool brushed silver and `.dark-mode` automatically shifts to dark brushed slate/titanium.
- **Header Chrome (Deck 1 & Deck 2):**
  - Subtle vertical gradient on Deck 1 (`--accent-light` mixed into `--accent` down to `--accent-dark` edge) and Deck 2 (`--accent-dark` with subtle depth gradient + hairline top specular highlight).
  - Deck 2 square icon triggers stay compact square buttons (`38px` width) with a subtle sheen gradient and crisp bevel, plus slightly rounded focus/hover feel; search input and utility buttons get subtle `5px` rounding and bevel.
- **Metallic Tops of Tables & Card Headers:**
  - Data table headers (`thead th`) get a brushed metallic linear gradient (`--ui-box` -> `--ui-page-alt` -> cool `--ui-blue-grey` tint), `inset 0 1px 0` top sheen, and crisp bottom hairline.
  - Card headers (`.b3c-box__head`, `.gb-box__title`, `.int-card__head`, `.hlth-card__head`, etc.) and toolbars (`.b3c-toolbar`, `.sis-toolbar`, `.gb-toolbar`, `.rc-toolbar`) share the same brushed metallic family so cards and tables visually lock together.
- **Slightly Rounded Cards, KPI Tiles & Buttons:**
  - `.b3c-box` and module card classes get `8px` radius, `overflow: hidden` only where safe (or matching top-corner radius on headers so sticky/dropdowns aren't clipped!), subtle metallic border tint (`color-mix(in srgb, var(--ui-blue-grey) 24%, var(--ui-box-border))`), and gentle card elevation shadow.
  - `.b3c-figures > div` and module KPI tiles get `8px` radius + subtle top specular highlight + translucent sheen gradient (`background-image` layered over their existing semantic `background-color` so full-color fills stay 100% intact!).
  - Buttons (`.app-button`, `.b3c-primary`, `.sx-button`, `.sis-hero-btn--primary`, `.sub-button`, etc.) get `5px` radius, subtle vertical gradient, and crisp top bevel highlight; inputs/selects/textareas get matching `5px` radius and clean focus rings.
- **Left to Builder:**
  - Exact `color-mix()` stop percentages tuned for WCAG contrast in both light and dark modes (ensuring sticky `thead th` stays opaque when scrolling rows underneath, and dropdowns/popovers inside cards are never clipped by `overflow: hidden`).
  - Matching preview polish on the `orbit` card in `appearance.css`.
  - Verification via `UiShellArchitectureTest` and visual inspection in light + dark modes.
