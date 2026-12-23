# Hydrogen SIS & Unified Suite — Accessibility Conformance Report (VPAT 2.5)

**VPAT Version:** 2.5 (WCAG 2.1 Level A & AA + Revised Section 508)
**Product Name:** Hydrogen SIS (`V001`–`V095`) & Hydrogen LMS (Unified Suite and Standalone)
**Product Architecture:** Server-rendered HTML/JTE (`layout/b3c_shell.jte`, `b3c.css`, `l24-ui` design tokens, Orbit & Classic skins), offline PDF/UA-1 document engine (`hydrogen-documents`), and offline HTML documentation portal (`docs/index.html`)
**Report Scope:** Staff Workstation, Parent & Student Portals, Public OLR & Anonymized Lottery Lookup, Split-Screen IEP/504 Writing Studio, Classroom Kiosk Stations, Generated PDF Documents, and Offline Documentation Portal

---

## 1. Conformance Level Definitions

| Term | Definition |
| --- | --- |
| **Supports** | The functionality of the product has at least one method that meets the criterion without known defects or meets with equivalent facilitation. |
| **Partially Supports** | Some functionality of the product does not meet the criterion. |
| **Does Not Support** | The majority of product functionality does not meet the criterion. |
| **Not Applicable** | The criterion is not relevant to the product. |

## 2. Evaluation Methods & Automated Proof Gates

Accessibility compliance in Hydrogen is continuously enforced in automated builds rather than treated as a one-time audit:

1. **Automated Architecture & Template Verification (`UiShellArchitectureTest`):**
   - Verifies WCAG 2.1 AA text contrast (`1.4.3`) and non-text control border contrast (`1.4.11`) directly in `tokens.css` (`--orbit-pivot-off: #595959`, `--orbit-control-border: #6E6E6E`) and `orbit.css` (`color: var(--ui-on-color)` on branded bars, dark/high-contrast overrides).
   - Verifies WCAG `2.1.4` (character key shortcuts): confirms `hydrogen_shell.js` never hijacks bare `/` and uses modifier-chord `Ctrl+K` / `Cmd+K` only.
   - Verifies WCAG `4.1.3` (status messages): confirms `hydrogen_nav.js` maintains `#hn-route-announcer` (`aria-live`, `aria-atomic`) and moves focus to `main#main-content` with `preventScroll: true` on route transitions.
   - Verifies WCAG `2.1.2` / `2.4.3` (no keyboard trap & focus order): confirms modal drawers (such as `data-gb-new-drawer` in `gradebook/section.jte` and `gradebook_grid.js`) declare `role="dialog"`, `aria-modal="true"`, `aria-labelledby`, trap `Tab`/`Shift+Tab`, set background `.inert = true`, and restore focus to `drawerPreviouslyFocused` on close.
   - Verifies WCAG `1.3.1` (info and relationships): scans every `.jte` template in `hydrogen-web/src/main/jte/` and fails the build if any data `<table>` (excluding `role="presentation"`) lacks a `<caption>` or if any `<th>` lacks an explicit `scope=` attribute.
   - Verifies single `<header>` and single `<h1>` landmark discipline per rendered shell page, strict same-origin assets, zero inline `style=` / `on*=` handlers, and strict CSP compliance.
2. **Offline Docs Portal Verifier (`docs/verify-docs.mjs`):**
   - Computes exact WCAG 2.1 relative luminance contrast ratios across all 36 foreground/background CSS token pairs (lowest verified ratio `4.52:1`, strictly `>= 4.5:1`), confirms `:focus-visible` focus rings, confirms skip-to-content link (`class="skip-link" href="#main"`), and confirms `<header>`, `<nav>`, `<main>`, `<aside>`, and `<article>` landmarks.
3. **PDF/UA-1 (ISO 14289-1) Structural Verification (`PdfUaTagger.inspect()`):**
   - Verifies `/StructTreeRoot`, `/MarkInfo /Marked true`, BCP-47 `/Lang` (`en-US`, `es`, `ar`, `bn`), `/ViewerPreferences /DisplayDocTitle true`, `L2R`/`R2L` reading direction, XMP `pdfuaid:part=1` declaration, and sanitized `Creator`/`Producer` metadata on generated transcripts, report cards, IEP/504 packets, forms, and digests.
4. **Responsive Viewport & Keyboard Conformance (`conformance/playwright/`):**
   - Exercises desktop (`1440x900`) and mobile (`390x844`) layouts, keyboard navigation, and 44px minimum touch target ergonomics across all core workstation modules.

---

## 3. WCAG 2.1 Level A Conformance Table

| Criterion | Conformance Level | Evidence & Implementation Remarks |
| --- | --- | --- |
| **1.1.1 Non-text Content** | Supports | Informative images carry descriptive `alt` text (enforced on portal figures by `docs/verify-docs.mjs`). Decorative glyphs from bundled `l24-icons.woff2` / `segoe-ui-symbol-icons.woff2` render via `layout/icon.jte` with `aria-hidden="true"` and `speak: never` so screen readers announce only semantic text labels. |
| **1.2.1–1.2.3 Audio-only / Video / Captions** | Supports | Hydrogen SIS has no mandatory prerecorded media. In Hydrogen LMS Video Studio, instructors upload WebVTT (`.vtt`) closed-caption tracks that simultaneously render captions and a searchable synchronized text transcript. |
| **1.3.1 Info and Relationships** | Supports | `UiShellArchitectureTest` statically enforces `<caption>` on every data `<table>` and explicit `scope="col"`/`scope="row"` on every `<th>` across all JTE templates. Semantic landmarks (`<header>`, `<nav>`, `<main>`, `<aside>`, `<article>`), single `<h1>` per page, and explicit `<label for="...">` form bindings are used throughout. |
| **1.3.2 Meaningful Sequence** | Supports | Server-rendered HTML DOM order matches visual reading order across desktop multi-column frames, Split-Screen IEP/504 Studio, and `390px` stacked mobile layouts. RTL Arabic documents and UI fragments apply semantic `dir="rtl"` ordering. |
| **1.3.3 Sensory Characteristics** | Supports | Status tiles, attendance marks, and error callouts always pair color with explicit text labels (e.g., `Healthy`, `Attention`, `Urgent`, `Locked`, `Approved`) and status icons—never relying on color or position alone. |
| **1.4.1 Use of Color** | Supports | Active pivots use underline indicators + font-weight change; validation errors use explicit text messages and `aria-describedby` associations; gradebook/attendance cells display explicit status codes (`P`, `A`, `T`, `E`, `EX`, `MI`, `INC`, `L`). |
| **1.4.2 Audio Control** | Supports | No audio auto-plays in Hydrogen SIS. In Hydrogen LMS, on-device Read Aloud starts on explicit user action (or locked IEP/504 Auto-Read accommodation) with persistent inline pause/stop and `0.75x`–`1.5x` speed controls. |
| **2.1.1 Keyboard** | Supports | All workstation routes, attendance stamping grids, gradebook entry/fill-down/undo, Student Action Center, Split-Screen IEP/504 Studio, and portals operate cleanly via keyboard and standard HTML form submission even with JavaScript disabled. |
| **2.1.2 No Keyboard Trap** | Supports | Modal drawers (`gradebook_grid.js` `[data-gb-new-drawer]`, mega-menu popovers, and `docs.js` lightbox) implement bounded `Tab`/`Shift+Tab` focus cycling, close reliably on `Escape`, clear `.inert` on background content, and restore focus to the triggering element. |
| **2.1.4 Character Key Shortcuts** | Supports | Verified by `UiShellArchitectureTest`: `hydrogen_shell.js` never binds single printable characters such as bare `/` at the shell level; global Quick Jump uses `Ctrl+K` / `Cmd+K` and menu uses `Alt+M`. Context-specific attendance stamping keys (`P`/`A`/`T`/`E`) operate only while focused inside the roster grid and ignore text input controls. |
| **2.2.1 Timing Adjustable** | Supports | Idle session timeouts follow district security policy with clear re-authentication redirects and zero silent data loss on standard form workflows. LMS IEP/504 accommodations support `1.25x`–`3x` extended quiz timing and pause/resume support. |
| **2.2.2 Pause, Stop, Hide** | Supports | No auto-scrolling carousels, blinking banners, or pulsing decorative animations exist in the flat `l24-ui` design system. Live SSE status updates write calmly to discrete status regions without seizing focus. |
| **2.3.1 Three Flashes or Below Threshold** | Supports | Zero flashing or strobing animations anywhere in the interface or generated documents. |
| **2.4.1 Bypass Blocks** | Supports | Every shell template and the offline docs portal provide a keyboard-focusable Skip-to-Content link targeting `#main-content` / `#main`, alongside ARIA landmarks. |
| **2.4.2 Page Titled** | Supports | Every page emits a descriptive `<title>` identifying the module and district/view while obeying the FERPA privacy invariant (zero student PII in browser `<title>` elements). |
| **2.4.3 Focus Order** | Supports | Logical tab order matches visual hierarchy; route transitions in `hydrogen_nav.js` move focus deterministically to `main#main-content`, and modal drawers return focus to `drawerPreviouslyFocused`. |
| **2.4.4 Link Purpose (In Context)** | Supports | Links and action buttons use explicit verbs and entity labels (`Open Student Record`, `Preview Action Plan`, `Download Official PDF`). |
| **2.5.1–2.5.4 Input Modalities** | Supports | All actions operate with single-pointer click/tap (no multipoint gestures or path-based drags required). Seating charts and schedule boards provide keyboard/form equivalents alongside pointer actions. |
| **3.1.1 Language of Page** | Supports | Root `<html lang="...">` declares the active BCP-47 language tag; generated PDFs stamp catalog `/Lang` (`en-US`, `es`, `ar`, `bn`) via `PdfUaTagger`. |
| **3.2.1 On Focus / 3.2.2 On Input** | Supports | Focusing controls never initiates navigation or submits forms. Filter changes, Privacy Blur toggles, and skin switches require explicit activation or CSRF-protected submission. |
| **3.3.1 Error Identification & 3.3.2 Labels or Instructions** | Supports | Form inputs include explicit `<label>` elements, format hints, and inline validation alerts identifying the field and corrective action without exposing stack traces. |
| **4.1.1 Parsing & 4.1.2 Name, Role, Value** | Supports | Valid HTML5 emitted from compiled JTE templates; native `<button>`, `<a>`, `<input>`, `<select>`, and `<table>` elements are preferred over custom ARIA widgets, with `aria-expanded`, `aria-pressed`, `aria-controls`, and `aria-current` synchronized on interactive controls. |

---

## 4. WCAG 2.1 Level AA Conformance Table

| Criterion | Conformance Level | Evidence & Implementation Remarks |
| --- | --- | --- |
| **1.2.4 Captions (Live)** | Not Applicable | Hydrogen does not stream live broadcast video. |
| **1.2.5 Audio Description (Prerecorded)** | Partially Supports | Dependent on district-authored instructional videos uploaded to LMS Video Studio; authors can attach WebVTT transcripts and descriptive lesson text alongside every video. |
| **1.3.4 Orientation** | Supports | Responsive CSS layouts adapt to portrait and landscape orientations on tablets, phones, and Chromebooks without locking orientation. |
| **1.3.5 Identify Input Purpose** | Supports | Standard authentication, contact, and registration forms apply semantic `type` (`email`, `tel`, `date`, `search`) and `autocomplete` attributes where appropriate while honoring security controls on OTP/PIN fields. |
| **1.4.3 Contrast (Minimum — 4.5:1 / 3:1)** | Supports | Enforced automatically across `b3c.css`/`tokens.css`/`orbit.css` via `UiShellArchitectureTest` (e.g., `--orbit-pivot-off: #595959`, solid `--ui-on-color` on brand bars) and across all 36 `docs.css` token pairs via `docs/verify-docs.mjs` (lowest ratio `4.52:1`). High-Contrast mode (`.a11y-contrast`) raises contrast to `>= 7:1` (AAA). |
| **1.4.4 Resize Text (200%)** | Supports | Fluid `rem`/`em` typography using locally hosted Selawik (`300`/`350`/`400`/`600`/`700`) and tabular numerals (`tabular-nums`) scales to 200% zoom without text clipping or overlap. |
| **1.4.5 Images of Text** | Supports | Real CSS-styled web fonts and SVG diagrams are used everywhere; no rasterized images of text are used for UI controls or navigation. |
| **1.4.10 Reflow (320 CSS px / 390px Mobile)** | Supports | Verified across mobile (`390x844`) viewports with `#frame-phone-menu` drawer, single-column stacked cards, `44px` minimum tap targets, and contained `.b3c-box__scroll` regions for dense wide tables (gradebook, master schedule grid). |
| **1.4.11 Non-text Contrast (3:1)** | Supports | Flat square `l24-ui` design uses crisp `1px` borders (`--orbit-control-border: #6E6E6E`, verified by `UiShellArchitectureTest`), solid semantic fill tokens, and high-visibility `:focus-visible` outlines. |
| **1.4.12 Text Spacing** | Supports | Containers avoid fixed pixel heights on prose blocks so user stylesheet overrides for line height, letter spacing, word spacing, and paragraph spacing do not clip content. |
| **1.4.13 Content on Hover or Focus** | Supports | Tooltips and popovers (`#orbit-megamenu`, `#orbit-favorites-popover`) are dismissible via `Escape`, hoverable, and remain visible until dismissed or blurred. |
| **2.4.5 Multiple Ways** | Supports | Users navigate via top-bar Mega-Menu (`Alt+M`), Quick Launch rail, universal Quick Jump (`Ctrl+K`), Favorites bar, breadcrumbs, and structured directory search. |
| **2.4.6 Headings and Labels** | Supports | Hierarchical headings (`h1` -> `h2` -> `h3`) and concise domain-specific labels (customizable via `V047` District Terminology) clarify every panel and form section. |
| **2.4.7 Focus Visible** | Supports | Explicit `:focus-visible` high-contrast spread focus rings are defined in `b3c.css` and `docs.css` (asserted by `docs/verify-docs.mjs`) and never suppressed with `outline: none` without replacement. |
| **3.1.2 Language of Parts** | Supports | Multilingual notices, digital forms (`V090`), Friday family digests (`V089`), and Arabic/Bengali/Spanish PDFs (`V093`) apply explicit language tags and directional markup (`dir="rtl"` for Arabic). |
| **3.2.3 Consistent Navigation & 3.2.4 Consistent Identification** | Supports | Unified Orbit shell (`V037`, `V074`, `V078`) renders identical header landmarks, menu order, icons, and labels across all SIS and federated LMS modules. |
| **3.3.3 Error Suggestion & 3.3.4 Error Prevention** | Supports | High-impact workflows—Student Action Center (`V079`), Fee/Lunch Rollover (`V092`), Historical Migration ETLs (`V094`), Charter Lottery Draw (`V095`), and Transcript Amendments—enforce mandatory read-only **Dry-Run / Preview -> Explicit Confirm** gates and reversible/append-only audit histories. |
| **4.1.3 Status Messages** | Supports | `hydrogen_nav.js` registers `#hn-route-announcer` (`aria-live`, `aria-atomic`) to announce route changes and status feedback; search bars and toast banners use `role="status"` / `aria-live="polite"`. |

---

## 5. Built-In Accessibility & Classroom Accommodation Modes

| Capability | Scope | Technical Enforcement |
| --- | --- | --- |
| **Dark Mode (`dark-mode`)** | SIS + LMS + Track Picker | Token-swapped dark palette preserving `>= 4.5:1` contrast; `UiShellArchitectureTest` prohibits light-only `--accent-tint` leaks in dark menus. |
| **High-Contrast Mode (`.a11y-contrast`)** | SIS + LMS + Track Picker | Raises text and border contrast to `>= 7:1` with explicit border frames on every interactive surface. |
| **Reduced Motion (`prefers-reduced-motion`)** | SIS + LMS | Disables transitions and tile press motion automatically when OS or user preference requests reduced motion. |
| **Dyslexia & Low-Vision Reading Suite** | Hydrogen LMS | Self-hosted **Atkinson Hyperlegible** and **OpenDyslexic** fonts, synchronized blue-sentence + yellow-word on-device Read Aloud (`0.75x`–`1.5x`), `64px+` touch quiz buttons, and IEP/504 locked accommodations. |
| **Zero-Password COC Kiosk Sign-In** | Hydrogen LMS | Touch-only USB-C/NFC FIDO2 security keys and large-keypad 4–6 digit Quick-PINs for learners with motor, cognitive, or literacy barriers. |
| **Privacy Blur Mode** | Hydrogen SIS | Server-rendered masking of student names and identifiers (`PrivacyBlurFilter`, cookie-backed) for front-desk and counter shoulder-surfing protection without breaking keyboard/screen-reader workflows. |

---

## 6. Document Accessibility — PDF/UA-1 (ISO 14289-1) & Multilingual Shaping

Every official PDF generated by `hydrogen-documents` (transcripts, report cards, IEP/504 packets from the Split-Screen Writing Studio, signed digital forms `V090`, Form DS-4061 audit binders `V083`, and Friday digests `V089`) passes through `PdfUaTagger` (`V093`):

- **Tagged Logical Structure:** OpenHTMLtoPDF `usePdfUaAccessbility(true)` populates `/StructTreeRoot`, and `PdfUaTagger.applyPdfUaMetadata()` enforces `/MarkInfo /Marked true` and XMP `pdfuaid:part=1`.
- **Language & Reading Direction:** Stamps BCP-47 `/Lang` (`en-US`, `es`, `ar`, `bn`), `/ViewerPreferences /DisplayDocTitle true`, and `R2L` reading direction for RTL Arabic documents.
- **Bundled OFL Multilingual Fonts & Shaping:** Ships locally embedded SIL Open Font License fonts (`Noto Sans Arabic`, `Noto Sans Bengali`, `Liberation Sans`) with OpenType RTL Arabic and Bengali conjunct shaping—zero network font fetches and strict glyph verification (refusing missing-glyph `#` substitution on legal records).
- **Zero-Egress Hygiene:** Disables XXE, blocks `http`/`https`/`file`/`jar`/`data` protocols during rendering, and scrubs host/OS metadata (`Creator` and `Producer` set strictly to `"Hydrogen SIS"`, blank `Author`).

---

## 7. Revised Section 508 Summary

| Section 508 Chapter | Conformance | Remarks |
| --- | --- | --- |
| **Chapter 3: Functional Performance Criteria (302.1–302.9)** | Supports | Full support for Without Vision (screen readers + semantic tables + PDF/UA-1), Limited Vision (200% zoom, High Contrast, Atkinson Hyperlegible, Read Aloud), Without Perception of Color, Without Hearing (visual UI + WebVTT captions), Limited Manipulation (full keyboard + `44px`/`64px` targets + touch-only FIDO2 keys), and Limited Language/Cognitive Abilities (plain-language UI, Calm Mode, Interactive Scene Studio). |
| **Chapter 5: Software (501–503)** | Supports | Web-based application honoring browser/OS accessibility preferences (`prefers-reduced-motion`, zoom, screen-reader APIs via standard HTML5/ARIA) with documented keyboard shortcuts. |
| **Chapter 6: Support Documentation & Services (602–603)** | Supports | Offline documentation portal (`docs/index.html`) is verified by `node docs/verify-docs.mjs` for semantic landmarks, skip link, keyboard search (`Ctrl+K`), accessible lightbox focus trap, print stylesheet, and `>= 4.5:1` WCAG 2.1 AA contrast. |

---

## 8. Verifiable Evidence References

- Automated shell & WCAG gate: `hydrogen-web/src/test/java/org/hydrogen/web/ui/shell/UiShellArchitectureTest.java`
- Design tokens & skins: `hydrogen-web/src/main/resources/static/css/b3c.css`, `css/ui/tokens.css`, `css/skins/orbit.css`
- Keyboard, focus trap & live announcer: `hydrogen-web/src/main/resources/static/js/hydrogen_shell.js`, `hydrogen_nav.js`, `gradebook_grid.js`
- PDF/UA-1 tagger & multilingual fonts: `hydrogen-documents/src/main/java/org/hydrogen/documents/PdfUaTagger.java`, `MultilingualFontRegistry.java`
- Offline documentation verifier: [../verify-docs.mjs](../verify-docs.mjs) (`node docs/verify-docs.mjs`)
- Bundle index: [README.md](README.md)
