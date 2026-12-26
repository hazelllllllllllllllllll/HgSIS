# District & School Branding System Design (Option B)

**Date:** 2026-12-26  
**Status:** Draft — awaiting user approval  
**Selected Approach:** Option B — Unified District + School Brand Kit with uploaded logos, 11 contrast-safe presets, and optional custom `#RRGGBB` hex colors (teal-locked + WCAG AA auto-clamped).

---

## 1. Intent & Why

Districts and individual schools want the SIS to feel like *their* district and *their* school from the first screen:
- **Unauthenticated & District-wide surfaces** (`/sign-in`, "All Schools" scope, district admin views) display the **District logo** and **District brand color**.
- **School-scoped surfaces** — including individual school cards on **Select a Track** (`/choose-track`), the **App Shell top bar and accent palette** once a school is active, **Student & Family Portals**, **Kiosks**, **TV Signage** defaults, and **printed headers** — display the **active school's logo and color**, cleanly cascading back to the District logo/color whenever a school hasn't customized one.

## 2. Goals, Non-Goals & Anti-Goals

### Goals
1. **Real image logo uploads** (PNG, JPEG, WebP; max 512 KB; server-side magic-byte validation) for both the District and each School, stored in the district SQL Server database so logos survive restarts and work across multi-node deployments with zero external object-store dependency.
2. **School + District Color System (Presets + Custom Hex):**
   - Preserve the 11 contrast-verified non-teal Orbit presets (`blue`, `indigo`, `green`, `purple`, `deep_purple`, `pink`, `red`, `deep_orange`, `orange`, `blue_grey`, `brown`).
   - Add an optional custom `#RRGGBB` primary hex override on both `dbo.districts` and `dbo.schools` (with `NULL` on a school meaning *"Inherit district color"*).
   - Serve custom hex palettes via a single tenant-scoped, cache-busted CSS endpoint (`/branding/theme.css?v=<etag>`) that sets the exact 4 `tokens.css` variables (`--accent`, `--accent-dark`, `--accent-light`, `--accent-tint`) on `.school-color--custom-district` and `.school-color--school-<id>`.
3. **Branding Cascade Everywhere:**
   - **Login (`/sign-in`)**: District logo in the hero + form header, District color on hero & buttons.
   - **Select a Track (`/choose-track`)**: District logo on the signed-in left panel; every school track card displays that **school's own logo** (or clean monogram fallback) and that **school's own color** (accent bar, icon tile, subtle card hover/border).
   - **Main App Shell (`b3c_shell` — Orbit & Classic chrome)**: Whenever an active school scope is selected (via `/choose-track`, the top-bar School Scope switcher, or single-school users), `<body>` switches to that school's color class and the top-left header emblem displays that school's logo (with automatic District fallback). Switching back to *All schools* restores District logo & color.
   - **Student & Family Portal, Kiosks & TV Signage**: Automatically inherit the school's logo and color (TV Signage continues to allow explicit per-TV overrides on `dbo.signage_school_branding`, defaulting to `dbo.schools` branding when unset).
4. **Admin UI:**
   - **District Settings → Profile + branding (`/district/settings/profile`)**: District logo uploader (live preview, upload, remove) + 11 preset swatches + optional Custom Hex input with live contrast/teal validation.
   - **District Settings → Buildings + tracks (`/district/settings/schools`)**: Per-school branding editor inside each school's Edit drawer (school logo upload/remove, "Inherit district" vs 11 presets vs Custom Hex, optional short name / mascot label) plus a color dot + miniature logo thumbnail in the schools table.

### Non-Goals
- Arbitrary SVG uploads (rejected to eliminate inline-script XSS vectors).
- Full custom CSS injection or custom font uploads.
- Multi-theme marketing page builders.

### Anti-Goals (Failure Conditions)
- **Never allow teal** as a district or school color (hue `155°–195°` with saturation `>= 20%` is strictly rejected server-side so Tier-3 confidential compartments keep their exclusive hue lock).
- **Never break WCAG 2.1 AA contrast** in light mode, dark mode, or high-contrast mode (custom hexes are automatically darkened for white-text `>= 4.5:1` contrast, and dark-mode `--accent-light` is lightened to `>= 4.5:1` on `#2B2B2B`).
- **Never introduce inline `style=` attributes, `<style>` tags, or session-cookie races** on `/sign-in` (every branding endpoint under `/branding/**` must bypass session writes via `StaticFilesWithoutSessionFilter` and skip `UiShellFilter`).

---

## 3. Approaches Considered

| Approach | Summary | Tradeoff | Decision |
|---|---|---|---|
| **A. Preset-only Brand Kit** | Uploaded PNG/JPEG/WebP logos on `dbo.districts` + `dbo.schools`, school `accent_color` restricted to the 11 `tokens.css` presets. | Simplest CSS (zero dynamic stylesheet), but schools cannot match exact athletic/brand-guide hex colors. | Not selected |
| **B. Unified Brand Kit + Custom Hex** | Everything in A, plus optional `#RRGGBB` hex on district and schools served via `/branding/theme.css?v=...` with server-side teal guard and WCAG AA shade derivation. | Adds one small cache-busted CSS route and color-math helper, in exchange for exact school/district brand colors everywhere with full CSP + WCAG compliance. | **Selected by user** |

---

## 4. Technical Architecture

### 4.1 Database Migration (`V102__district_and_school_branding.sql`)
Expand-only migration on the district DB (no `ON DELETE CASCADE`, no RLS, set-based `dbo.record_changes` audit triggers updated to track metadata columns without logging raw binary blobs):

- **`dbo.districts`** (add nullable columns):
  - `custom_accent_hex NVARCHAR(7) NULL` (`CHECK` valid `#RRGGBB`)
  - `logo_bytes VARBINARY(MAX) NULL`
  - `logo_content_type NVARCHAR(40) NULL` (`CHECK` in `'image/png'`, `'image/jpeg'`, `'image/webp'`)
  - `logo_etag NVARCHAR(32) NULL` (short SHA-256 prefix for immutable cache-busting `?v=...`)
  - `logo_updated_at DATETIME2(3) NULL`
- **`dbo.schools`** (add nullable columns):
  - `accent_color NVARCHAR(30) NULL` (`CHECK` in the 11 non-teal presets or `NULL` = inherit district)
  - `custom_accent_hex NVARCHAR(7) NULL` (`CHECK` valid `#RRGGBB`)
  - `short_name NVARCHAR(40) NULL`
  - `mascot_name NVARCHAR(80) NULL`
  - `logo_bytes VARBINARY(MAX) NULL`
  - `logo_content_type NVARCHAR(40) NULL` (`CHECK` in `'image/png'`, `'image/jpeg'`, `'image/webp'`)
  - `logo_etag NVARCHAR(32) NULL`
  - `logo_updated_at DATETIME2(3) NULL`

### 4.2 Color Math & Logo Security (`BrandingColorMath` + `BrandingAssetValidator` in `hydrogen-domain`)
- **`BrandingColorMath`**:
  - Validates `#RRGGBB` format.
  - Converts RGB → HSL; rejects teal (`hue ∈ [155, 195]` and `saturation >= 0.20`) with a clear user-facing error explaining the Tier-3 confidential color lock.
  - Derives 4 WCAG-verified hex tokens (`accent`, `accentDark`, `accentLight`, `accentTint`):
    - `accent`: if contrast vs `#FFFFFF` < 4.5, steps HSL lightness down until `>= 4.5:1`.
    - `accentDark`: blends 22% toward `#000000` (hover & chevron band).
    - `accentLight`: steps HSL lightness up until contrast vs `#2B2B2B` is `>= 4.5:1` (dark-mode links & focus).
    - `accentTint`: blends 88% toward `#FFFFFF` (pale light-mode surface).
- **`BrandingAssetValidator`**:
  - Enforces max size `512 KB` (`524_288` bytes).
  - Verifies actual file magic bytes (`89 50 4E 47 0D 0A 1A 0A` for PNG, `FF D8 FF` for JPEG, `RIFF....WEBP` for WebP) — never trusts `Content-Type` header or filename extension. Rejects SVG, HTML, GIF, ICO, or oversized files.
  - Computes 16-char hex `logo_etag` from SHA-256 of bytes.

### 4.3 Public Read-Only Branding Endpoints (`BrandingAssetController` in `hydrogen-web`)
All routes are `GET`-only, `@NonStudentEndpoint`, tenant-scoped via `TenantContext`, permitted without sign-in in `HydrogenSecurityConfig`, excluded from `StaticFilesWithoutSessionFilter` (never touches `HYDROGEN_SESSION`), and skipped by `UiShellFilter`:
- `GET /branding/district/logo` → streams `dbo.districts.logo_bytes` with `Content-Type`, `X-Content-Type-Options: nosniff`, `Content-Disposition: inline`, `ETag`, `Cache-Control: public, max-age=31536000, immutable` (when `?v=` matches `etag`), or `404` if none.
- `GET /branding/schools/{schoolId}/logo` → streams `dbo.schools.logo_bytes` (with same headers), or `404` if none.
- `GET /branding/theme.css` → serves `text/css; charset=utf-8` containing only the derived CSS custom property blocks for `.school-color--custom-district` (when set) and `.school-color--school-<id>` (for each active school with a custom hex), plus `Cache-Control` and `ETag` keyed to the combined branding version hash. Emits an empty comment if no custom hexes are configured.

### 4.4 Cascading Shell & Surface Integration
1. **`UiShellRepository` + `UiShellContext` + `UiShellCache`**:
   - Extend `DistrictBranding` with `customAccentHex`, `logoEtag`, `themeVersion`, and cached per-school `SchoolBranding` map (`schoolId → {name, shortName, mascotName, accentColor, customAccentHex, logoEtag}`).
   - Invalidate `UiShellCache` on district profile, district logo, or school branding updates.
   - `UiShellContext.effectiveAccentBodyClass()` resolves:
     - Active school has `customAccentHex` → `"school-color--school-" + schoolId`
     - Else active school has `accentColor` → `"school-color--" + accentColor`
     - Else district has `customAccentHex` → `"school-color--custom-district"`
     - Else `"school-color--" + district.accentColor`
   - `UiShellContext.effectiveLogoUrl()` resolves active school's `/branding/schools/{id}/logo?v=<etag>`, falling back to district's `/branding/district/logo?v=<etag>` (or `null` for monogram fallback).
   - `UiShellContext.brandThemeCssHref()` returns `/branding/theme.css?v=<themeVersion>` when any custom hex is configured, loaded as a `<link rel="stylesheet">` right after `b3c.css` on `b3c_shell.jte`, `sign_in.jte`, `choose_track.jte`, and kiosk/portal layouts.
2. **Login (`/sign-in` — `sign_in.jte` + `auth.css`)**:
   - Always uses **District** accent class and **District** logo (never a school's) — displayed cleanly in the left hero branding mark and above the sign-in heading on mobile/narrow screens.
3. **Select a Track (`/choose-track` — `choose_track.jte` + `TrackSelectionController` + `auth.css`)**:
   - Left signed-in panel shows the **District** logo + District color.
   - "All Schools (District-wide)" card shows the **District** logo (or globe icon) + District color.
   - Each school card carries that school's own `.school-color--<preset|school-id>` class so its left accent bar, icon/logo tile, mode badge, and hover state all light up in that **school's color**, displaying the **school's logo** (`<img>`) or a crisp monogram badge when no logo is uploaded yet!
4. **App Shell (`b3c_shell.jte`, `orbit_chrome.jte`, `hydrogen_chrome.jte`)**:
   - Uses `UiShellContext.effectiveAccentBodyClass()` on `<body>` and renders the active school's logo (or district logo fallback) inside `.orbit-emblem` / Classic brand mark, plus small color dots beside each school in the School Scope switcher!
5. **TV Signage & Kiosks & Showcase Seed**:
   - `TvSignageService.getSchoolBranding(...)` falls back to the school's `dbo.schools` logo URL (`/branding/schools/{id}/logo?v=...`) and brand color when `dbo.signage_school_branding` has no custom row yet.
   - `KioskStationController` / kiosk layout loads the paired station's school logo & color.
   - `ShowcaseCampusAcademicsAdminSeeder` seeds distinct school colors + generated crisp PNG emblem logos for the demo District and demo Schools (Alder Ridge High School, Cedar Creek Elementary, etc.) so everything looks alive immediately on preview!

---

## 5. Verification Plan
- **Unit tests:** `BrandingColorMathTest` (teal hue rejection, WCAG AA luminance clamping, dark-mode lightness derivation) and `BrandingAssetValidatorTest` (PNG/JPEG/WebP magic-byte acceptance, SVG/HTML/oversized rejection).
- **Live SQL tests:** `DistrictAndSchoolBrandingLiveSqlTest` covering `V102` schema/triggers, district & school logo upload/delete, custom hex persistence, cascade resolution, and `UiShellRepository` loading.
- **Web security & hygiene tests:** `B3cShellAndCopyHygieneTest` + web integration test verifying `/branding/district/logo`, `/branding/schools/{id}/logo`, and `/branding/theme.css` work unauthenticated without creating a session, return `nosniff`, and render on `/sign-in`, `/choose-track`, and `/home`.
