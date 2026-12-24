# Hydrogen MTSS Standalone Edition — Design Specification

**Date:** 2026-12-24  
**Scope:** `hydrogen-db` (`V097`), `hydrogen-domain`, `hydrogen-web`  
**Goal:** Ship a dedicated, cohesive **Hydrogen MTSS** standalone edition inside the existing Hydrogen SIS codebase so districts running a third-party host SIS and legacy assessment warehouse can adopt Hydrogen's MTSS, Early Warning System (EWS), IRIP / Read by Grade Three, Assessments, and PBIS/CICO workflows without feeling like they are using a stripped-down SIS — while preserving a zero-migration upgrade path to full Hydrogen SIS.

---

## 1. Product Architecture: Edition Mode (Single Codebase, Distinct Experience)

Rather than forking a third repository (which would triple maintenance across SSO, passkeys, RBAC, FERPA audit logging, SQL migrations, and Orbit chrome), Hydrogen MTSS ships as a first-class **`product_edition`** mode on the existing platform:

- **Schema (`V097__mtss_standalone_edition.sql`):**
  - Adds `product_edition NVARCHAR(32) NOT NULL DEFAULT N'full_sis'` (`full_sis` | `mtss_standalone`) and `host_sis_label NVARCHAR(80) NULL` to `dbo.district_settings`.
  - Adds `dbo.mtss_intervention_groups` and `dbo.mtss_group_members` for small-group Tier 2/3 intervention sessions.
  - Adds `dbo.mtss_sync_runs` and `dbo.mtss_sync_profiles` for inbound host-SIS and assessment-warehouse sync tracking and saved column mappings.
  - Seeds `mtss.sync_manage` permission for `district_admin` and `school_admin`.
- **Product Identity (`UiShellContext` & `UiShellRepository.DistrictBranding`):**
  - Carries `productEdition` (`full_sis` or `mtss_standalone`) and `hostSisLabel` into per-request `DistrictBranding`.
  - `UiShellContext.productName()` returns `"Hydrogen MTSS"` when in `mtss_standalone` mode and `"Hydrogen SIS"` in `full_sis` mode, driving `<title>`, sign-in chrome, error pages, and navigation.
  - Switchable by district admins in **District Settings → Profile + branding** (or forced via application config for MTSS-only hosted deployments).

---

## 2. Cohesive MTSS-First User Experience

To avoid ever feeling like "another SIS with half the screens turned off":

### 2.1 MTSS Command Home (`/home` when `mtss_standalone`)
Replaces the SIS daily-attendance Home screen with a dedicated MTSS workspace:
- **4 Full-Color Orbit Flat KPI Tiles:**
  1. **Active Tier 2 / 3 Plans** (count + breakdown of Tier 2 vs Tier 3 + IRIP count)
  2. **Early Warning Risk** (High Risk + Watch count with 1-click jump to `/counseling/ews`)
  3. **Due Probes & Reviews** (overdue progress-monitoring probes, fidelity gaps, upcoming IRIP reviews)
  4. **Open Support Referrals** (unassigned + in-review referrals ready for team triage)
- **Needs Attention Queue:** Live actionable list (overdue probes, low fidelity < 80%, unassigned referrals, RBG3/IRIP plans due for parent review).
- **My Intervention Groups Strip:** 1-click cards for the teacher/interventionist's small groups with a direct **Log Today's Session** button.
- **Host SIS Sync Pulse:** Quiet status strip showing last sync time, synced student count, and a direct link to Data Sync for admins.

### 2.2 Focused 5-Area Mega-Menu (`ShellNavigation`)
In `mtss_standalone` mode, the Orbit mega-menu switches to 5 clean, purpose-built areas (zero Attendance Taking, Gradebook, Master Schedule, Cafeteria POS, Fees, Payroll, or CEPI links):
1. **MTSS + Interventions:** MTSS Home, Tier 2/3 Plans, Intervention Groups, Early Warning (EWS), Support Referrals, EWS & Tier Rules.
2. **Assessments + IRIP:** Assessment Hub & Screeners, IRIP / RBG3 Plans, Import Screener CSV.
3. **Behavior + PBIS:** PBIS & Recognition, Check-In / Check-Out (CICO), Counseling Caseload, EDP Tracker.
4. **Students + Families:** Student Directory (MTSS View), Messages, Family Outreach, Family Portal Invitations.
5. **District + Sync:** Host SIS & Assessment Sync Hub, Profile + Branding, Staff Directory, Roles + Permissions, SSO + Passkeys, Integration Hub.

### 2.3 Read-Only Shadow SIS Student 360 (`student_pivots.jte`)
In `mtss_standalone` mode, opening any student displays an MTSS-focused tab strip:
- **MTSS Overview & SIS Snapshot** (read-only attendance rate, current term marks/failing courses, and behavior count with a calm `"Synced from your SIS · <timestamp>"` badge)
- **MTSS & IRIP Plans**
- **Early Warning (EWS)**
- **Assessments**
- **PBIS / Behavior**
- **Counseling & Referrals**
- **Documents & Referral Packets** (printable Child Find / IEP team evidence handoff PDF)
- **Family Portal**

Non-MTSS tabs (Enrollments edit, Schedule builder, Transcript posting, Cafeteria, Fees, Devices, Transportation) are hidden cleanly.

---

## 3. Small-Group Intervention & Bulk Probe Logger (`/counseling/mtss/groups`)

Addresses the #1 daily pain point for K-12 interventionists moving off legacy assessment warehouses:
- **Intervention Groups (`dbo.mtss_intervention_groups` + `dbo.mtss_group_members`):**
  - Name (e.g., `"Grade 3 Phonics — Room 108"`), Tier (`tier_2` / `tier_3`), Domain (`reading`, `math`, `behavior`, `attendance`, `sel`), Scheduled Days/Minutes, Lead Interventionist, and linked active student `mtss_intervention_plans`.
- **20-Second Group Session Logger:**
  - Select a group → check/uncheck student attendance (all checked by default) → enter session date, minutes delivered, strategy/notes, and optional per-student numeric progress probe score (`DECIMAL(9,2)`).
  - Submits atomically inside one audited transaction: writes one `dbo.mtss_fidelity_logs` row per attending student (and an `"absent"` fidelity entry if unchecked) plus `dbo.mtss_progress_probes` rows for any entered scores — immediately updating every student's SVG aimline chart and fidelity compliance percentage.

---

## 4. Universal Inbound Data Sync Hub (`/district/mtss-sync`)

Connects Hydrogen MTSS to any third-party host SIS and assessment system using three open, vendor-neutral channels that populate the existing shadow tables (`students`, `enrollments`, `daily_attendances`, `term_marks`, `discipline_incidents`, `assessment_scores`) and trigger `EwsCalculationService` recalculation:

1. **CSV / Scheduled SFTP Import with Reusable Mapping Presets:**
   - **Roster & Shadow SIS Presets:** OneRoster 1.1/1.2 CSV bundle + customizable CSV presets for nightly attendance summaries, current course grades, and discipline incident exports.
   - **Universal Screener & Assessment Presets:** Built-in column mappers for NWEA MAP, i-Ready, Acadience/DIBELS, FastBridge, state summative exports, and generic assessment-warehouse CSV exports.
   - Dry-run validation preview showing matched students, new/updated records, and row-level warnings before commit.
2. **Inbound Ed-Fi / MiDataHub Reader:**
   - Uses existing district Ed-Fi OAuth credentials to pull read-only student rosters, attendance summaries, grades, and discipline events into the shadow tables — ideal for Michigan districts already publishing to MiDataHub.
3. **OneRoster REST / Clever / ClassLink Roster & SSO:**
   - Reuses existing `RosteringAdminController` and OIDC/SAML SSO so teachers sign in with their district Google/Microsoft/Clever/ClassLink identity and immediately see their rostered students.

All sync runs are recorded in `dbo.mtss_sync_runs` (source kind, status, started/finished timestamps, records processed, errors, dry-run flag) and surfaced in the District Sync Hub and MTSS Home pulse bar.

---

## 5. Phased Rollout Plan

- **Phase 1 — MTSS Standalone Edition Foundation (`V097`):** Edition schema + District Settings toggle, `Hydrogen MTSS` branding, focused 5-area mega-menu, MTSS-only Student 360 pivots, and dedicated **MTSS Command Home** (`/home`).
- **Phase 2 — Small-Group Intervention & Bulk Probe Logger:** `dbo.mtss_intervention_groups` + `dbo.mtss_group_members`, group management UI, and the 20-second atomic Group Session + Probe Logger wired into existing `MtssInterventionService` fidelity & aimline calculations.
- **Phase 3 — Universal Inbound Data Sync Hub (`/district/mtss-sync`):** `dbo.mtss_sync_runs` & `dbo.mtss_sync_profiles`, dry-run + commit CSV importer for Shadow SIS data (rosters, attendance, grades, discipline) and Universal Screeners (NWEA, i-Ready, Acadience, generic warehouse CSV), automatic post-sync EWS recalculation, and inbound Ed-Fi / MiDataHub sync runner.

---

## 6. Security, Privacy & Upgrade Invariants
- Every route carries `@AuditsStudentAccess` (or `@NonStudentEndpoint`), `Cache-Control: private, no-store`, `Vary: Cookie`, CSRF protection, and strict school-scoped RBAC.
- Zero competitor or unrelated platform names in UI, code, templates, CSS, or docs.
- Orbit Flat UI strictly enforced (`0px` radius, zero shadows, zero gradients, zero teal outside Tier-3 confidential locks, zero inline `style=`/`on*=`/`<script>`).
- Flipping `product_edition` from `mtss_standalone` to `full_sis` preserves 100% of MTSS plans, IRIPs, probes, fidelity logs, assessments, and referrals in place with zero migration.
