# Modular Licensing, Zero-Leakage Crossover & Adaptive Home Design (Approach A)

**Date:** 2026-12-26  
**Status:** Draft — awaiting user approval  
**Selected Approach:** Approach A — Vendor-Controlled Entitlements (Control DB + District Mirror), Vendor Operator Licensing Console (`/operator/licenses`), Fail-Closed Zero-Leakage Enforcement, and Adaptive Modular Home Screen.

---

## 1. Intent & Why

Districts rarely switch their entire SIS on day one. They want to buy **1 or 2 high-value modules** first (for example, *MTSS + Behavior*, *Hall Pass + TV Signage*, or *Special Ed + Custom Forms*) while continuing to run Skyward/PowerSchool/MiStar as their host SIS — and then progressively unlock additional modules until full SIS cutover.

During that gradual crossover:
1. **Zero leakage:** Anything the district has not bought (or has turned off) must be **completely invisible** — hidden from navigation, docked rail, quick jump (`Ctrl+K`), District Settings sidebar, Student 360 tabs, Kiosk Hub, and Home — and direct URLs must fail closed with `404`.
2. **Vendor-controlled licensing:** District admins can pause/resume features they have paid for, but can **never see or self-enable unpaid modules**. Only the platform vendor (you) can grant/revoke licensed modules.
3. **Adaptive Home screen:** `/home` must never show irrelevant attendance/gradebook chrome when a district doesn't own Core SIS; instead it composes a focused, high-signal command home showing **only the KPIs, quick actions, and to-dos for the exact modules active in that district**.

---

## 2. Canonical Module Catalog (~18 Sellable Modules + Curated Starter Bundles)

Every district feature maps to one canonical module key in `dbo.district_modules` (expanded in `V103` with `licensed BIT NOT NULL DEFAULT (1)` so existing districts remain 100% intact):

| Module Key | Label | Category | Primary Routes / Surfaces |
|---|---|---|---|
| `core_sis` | Core SIS (Attendance, Gradebook, Scheduling, Enrollment, State) | Core SIS | `/attendance/**`, `/gradebook/**`, `/scheduling/**`, `/registrar/**`, `/report-cards/**`, `/transcripts/**`, `/academics/**`, `/cepi/**`, `/crdc/**`, `/assessments/**`, `/home/briefing` |
| `mtss` | MTSS, Early Warning & Roster Sync | Student Support | `/counseling/mtss/**`, `/counseling/ews/**`, `/mtss/sync/**` |
| `behavior` | Behavior Referrals & PBIS | Student Support | `/discipline/**`, `/pbis/**` |
| `hall_pass` | Digital Hall Pass & Encounter Guards | Campus Safety | `/hall-pass/**`, `/hallpass/**` |
| `tv_signage` | Hallway TV Signage & Slide Studio | Campus Media | `/signage/**` *(paired `/kiosk/signage` and `/tv/pair` respect `tv_signage`)* |
| `special_ed` | Special Programs (IEP, 504, EL & Stability) | Student Support | `/sped/**`, `/special-programs/**` |
| `health` | Health Clinic & MCIR Immunizations | Student Support | `/health/**` |
| `counseling` | Counseling Caseloads & 7–12 EDPs | Student Support | `/counseling` (caseloads/EDPs; MTSS/EWS routes live under `mtss`) |
| `forms` | Custom Forms, Open Enrollment & Lottery | Enrollment & Forms | `/forms/**`, `/register/**`, `/lottery/**` |
| `outreach` | Family Messaging, Broadcasts & Conferences | Communication | `/outreach/**`, `/comms/**`, `/conferences/**` |
| `visitors` | Visitor Check-In & Front Desk Kiosk | Campus Safety | `/visitors/**` |
| `transportation` | Transportation & Live Dismissal | Campus Operations | `/transportation/**`, `/dismissal/**` |
| `cafeteria` | Cafeteria POS & Child Nutrition | Finance & Nutrition | `/cafeteria/**`, `/kitchen/**` |
| `fees` | Fees, Fines & Athletics Clearance | Finance & Nutrition | `/fees/**`, `/athletics/**` |
| `assets` | 1:1 Devices & Chromebooks | Technology | `/assets/**` |
| `substitute` | Sub Coverage & Substitute Console | Daily Operations | `/substitutes/**`, `/sub/**` |
| `standards` | K–5 Standards Gradebook & Report Cards | Academics | `/standards/**` |
| `data_workspace` | Custom Reports & Queries | Data & Analytics | `/data-workspace/**`, `/reports/**` |
| `ai_assistant` | AI Reporting Assistant | Data & Analytics | `/ai/**` |
| `integrations` | Integration Hub, Rostering & Webhooks | Technology | `/integrations/**` |
| `county_hub` | ISD / County Aggregate Hub | Data & Analytics | `/consortium/**` |

*(Always-on platform foundation — never gated out: `/sign-in`, `/choose-track`, `/home`, `/students` basic roster/snapshot, `/staff`, `/district/settings`, `/branding/**`, `/account/**`, `/portal`, `/kiosk` base, `/operator/**`.)*

### Built-in 1-Click Starter Bundles (Vendor Operator Console)
- **MTSS Starter:** `mtss`, `integrations`, `outreach`
- **Behavior & Hall Pass:** `behavior`, `hall_pass`, `outreach`
- **Campus Safety & Signage:** `tv_signage`, `visitors`, `hall_pass`, `transportation`
- **Student Support Suite:** `mtss`, `special_ed`, `health`, `counseling`, `behavior`, `forms`, `outreach`, `integrations`
- **Operations & Finance Pack:** `cafeteria`, `fees`, `assets`, `substitute`, `visitors`, `transportation`, `tv_signage`
- **Full SIS Suite:** All modules licensed (`core_sis` + all add-ons)

---

## 3. Architecture & Data Model

### 3.1 Migrations
1. **Control DB (`control/V002__district_module_entitlements.sql`)**:
   - `dbo.district_module_entitlements (district_id BIGINT, module_key NVARCHAR(60), licensed BIT, bundle_key NVARCHAR(60), notes NVARCHAR(300), updated_by NVARCHAR(120), updated_at DATETIME2(3), PRIMARY KEY (district_id, module_key))` — authoritative multi-tenant license registry.
2. **District DB (`district/V103__modular_licensing_and_catalog.sql`)**:
   - Adds `licensed BIT NOT NULL CONSTRAINT df_district_modules_licensed DEFAULT (1)` and `bundle_key NVARCHAR(60) NULL` to `dbo.district_modules`.
   - Idempotently seeds the new module keys (`core_sis`, `mtss`, `behavior`, `hall_pass`, `tv_signage`, `forms`) with `licensed = 1, enabled = 1` for existing districts (preserving 100% backward compatibility and all existing tests!).
   - Updates `dbo.trg_district_modules_record_changes` to audit both `enabled` and `licensed`.

### 3.2 Entitlement Resolution & Zero-Leakage Engine
- **Effective module state:** `isActive(moduleKey) == licensed && enabled`.
- **Crossover Mode:** Automatically true whenever `!isActive("core_sis")` (unifying and generalizing the earlier `mtss_standalone` edition flag!). When in Crossover Mode, the Inbound Roster Sync Hub (`/mtss/sync` / Host SIS Sync) is automatically available even if `integrations` isn't separately bought, so any 1–2 module district can sync rosters from Skyward/PowerSchool/OneRoster/CSV.
- **Cached in `UiShellRepository` / `UiShellCache` (`DistrictBranding.activeModules: Set<String>` and `licensedModules: Set<String>`)**:
  - Exposed on `UiShellContext`: `isModuleActive(String key)`, `isModuleLicensed(String key)`, `isCoreSisActive()`, `isCrossoverMode()`, `activeModules()`.
  - Evicted immediately via `UiShellCache.evictDistrict(slug)` whenever either the Vendor Operator Console changes entitlements OR a District Admin toggles a licensed module.
- **Fail-Closed Route Guard (`ModuleEntitlementFilter`)**:
  - Runs right after `UiShellFilter` (+26) for every authenticated web request.
  - Maps route prefixes to their required module key (longest-prefix match, e.g., `/counseling/mtss` → `mtss`, `/counseling/ews` → `mtss`, `/counseling` → `counseling`).
  - If `!UiShellContext.isModuleActive(requiredModule)`, immediately responds with `404 Not Found` (so disabled/unlicensed routes don't even confirm existence).
- **Zero-Leakage Surfaces:**
  - `ShellNavigation`: filters every `NavModule`, sub-link, contextual report, kiosk link, `Ctrl+K` quick-jump item, and District Settings sidebar item by `activeModules`. Automatically drops any `NavArea` or `AdminNavGroup` that becomes empty!
  - **Student 360 (`students/frame.jte`)**: hides tabs whose module isn't active (e.g., no Attendance/Grades/Schedule/Transcripts tabs when `core_sis` is off; no SpEd/Health/Discipline/Fees/Devices tabs unless licensed & enabled).
  - **District Settings → Enabled Features (`settings_modules.jte`)**: filters the table strictly to `licensed == true` modules; hides `product_edition` toggle in favor of showing the district's active license bundle & licensed modules read-only (with toggle switches only for licensed modules).

### 3.3 Adaptive Modular Home Screen (`/home`)
- **`ModularHomeService` + `home/modular_home.jte`**:
  - When `core_sis` is **ON**: renders `home/index.jte` as before, with `HomeLiveTileService` and `TodoEngine` automatically omitting tiles/to-dos/CTAs for any inactive optional modules.
  - When `core_sis` is **OFF** (Crossover / Modular Mode): renders the new **Adaptive Modular Home** (`home/modular_home.jte`), dynamically composing ONLY the cards for active modules + user permissions:
    1. **Clean Command Bar**: Greeting, quick Student Search (if any student-facing module is active), and top 2–3 primary quick-action buttons from active modules (e.g., *Log Behavior Referral*, *Issue Hall Pass*, *Open TV Signage Studio*, *Log MTSS Group*, *New SpEd Referral*).
    2. **Live Module KPI Cards** (pure aggregate counts, FERPA-safe for classroom screens):
       - `mtss`: Active Tier 2/3 Plans, High-Risk EWS, Due Probes, Active Intervention Groups
       - `behavior`: Open Referrals, Resolved Today, PBIS Points Awarded
       - `hall_pass`: Active Hall Passes Now, Overdue Passes, Campus Freeze status
       - `tv_signage`: Paired TVs Online, Active Slide Decks, Active Emergency Takeovers
       - `special_ed`: Active IEPs & 504s, Upcoming Deadlines (30d), Unsigned SpEd Forms
       - `health`: Clinic Visits Today, Scheduled Medications Due
       - `forms`: Active Custom Forms, Pending Submissions / Open Enrollment Apps
       - `visitors` / `transportation`: Signed-In Visitors Now, Active Dismissal Routes
       - `cafeteria` / `fees` / `assets` / `substitute` / `outreach`: concise live operational count cards for whichever modules are active!
    3. **Focused Action Queue** (only actionable items from active modules) + **Host SIS Sync Pulse Bar** (showing last roster sync freshness and Host SIS label).

### 3.4 Vendor Operator Licensing Console (`/operator/licenses`)
- **Security (`OperatorSecurityConfig`, `@Order(2)`):**
  - Completely separate from district admin roles — requires a configured vendor secret (`hydrogen.operator.api-key`, auto-generated/configured in `conformance` profile with clear dev banner, fail-closed `404` when unset in production!) presented via operator sign-in session (`POST /operator/sign-in` with constant-time `MessageDigest.isEqual` check) + CSRF on all mutations.
  - Never linked from any district navigation menu!
- **Capabilities:**
  - Lists all districts from the Control DB (or current single-tenant DB), showing active bundle, licensed module count, and crossover vs. Full SIS status.
  - **1-click Starter Bundle buttons** + **granular module checkboxes** + optional notes.
  - Saves atomically to `control.dbo.district_module_entitlements` (when multi-tenant) AND mirrors to the target district's `dbo.district_modules` (`licensed` + enables newly licensed modules / disables newly unlicensed modules) + immediately evicts `UiShellCache` for that district!
  - In `conformance` profile only, includes a small dev-only **"Preview as bundle"** quick-access link from `/operator/licenses` for live sales demos.

---

## 4. Verification Plan
- **Unit & Live SQL tests:** `ModuleEntitlementServiceTest` (V103 migration, bundle application, vendor license grant/revoke, district admin blocked from self-enabling unlicensed modules, audit trigger check).
- **Web security & zero-leakage tests:** `ModularLicensingWebTest` verifying:
  - Unlicensed routes return `404` via `ModuleEntitlementFilter`.
  - `ShellNavigation` hides unlicensed modules & collapses empty areas.
  - `GET /district/settings/modules` never renders unlicensed modules and `POST /toggle` rejects unlicensed keys with `403`.
  - `GET /home` switches seamlessly to Adaptive Modular Home when `core_sis` is unlicensed (rendering only the active module cards) and back to Full SIS Home when `core_sis` is granted.
  - `/operator/licenses` fails closed without the vendor operator key and applies bundles cleanly with it.
- **Hygiene & Regression:** `B3cShellAndCopyHygieneTest` + full targeted domain/web suites.
