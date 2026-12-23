# Special Programs UI/UX & Split-Screen IEP Writing Studio Design

**Date:** 2026-12-23  
**Repository:** `hydrogen-sis` (`hydrogen-web`, `hydrogen-domain`, `hydrogen-documents`)  
**Status:** Ready for approval

---

## 1. Intent & Why

Case managers write and revise IEPs (and Section 504 plans) live during multi-person team meetings — with parents/guardians, general education teachers, related service providers, administrators, and sometimes the student — while sharing their screen on a smart board or Zoom call.

Today, the Special Programs UI works against that meeting workflow in two ways:

1. **IEP authoring is bolted onto a long read-only audit sheet:** On `/students/{id}/sped` ([student_sped.jte](../../hydrogen-web/src/main/jte/sped/student_sped.jte), 1,018 lines), the top of the page shows a 3-tier read-only summary while all actual writing (PLAAFP, LRE/ESY/transition, accommodations, annual goals, short-term benchmarks, related services, 7-element PWNs, meetings, safeguards, consent, FBA/BIP) is buried inside collapsed `<details>` accordions stacked down the page. Every save triggers a full page reload that collapses forms back shut, existing goals/benchmarks/accommodations/services are add-only (cannot be edited or removed on screen), there is no live view of the IEP document taking shape, and Tier 3 clinical notes / internal access controls sit on the same page being screen-shared.
2. **Rough edges across Special Programs:** Up to 13 top-level pivots in [pivots.jte](../../hydrogen-web/src/main/jte/sped/pivots.jte) overflow horizontally and clip off-screen on desktop (and some views like `el_index.jte` omit pivot flags); raw `snake_case` internal codes (`on_track`, `idea_initial`, `reed_in_progress`, `small_group`, `student_absent`) leak into tables and badges; `SpedController` loads state `disabilityCategories` and `lreSettings` that `student_sped.jte` ignores in favor of raw text inputs; `specialFactorsJson` is rendered as a literal `{}` text box; Meetings/Safeguards/Consents only render three counts instead of the actual records; `referrals.jte` asks for a raw numeric Student ID instead of a searchable student picker; and the 3-tier columns stretch unevenly with mixed form styles.

This design introduces a dedicated **Split-Screen IEP / 504 Writing Studio** tailored to live shared-screen meetings — showing editable sections alongside the live formatted IEP document and relevant student evidence — and cleans up the Special Programs desk and student overview in the same pass.

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals
- **Dedicated Split-Screen IEP / 504 Writing Studio** (`/students/{studentId}/sped/plans/{planId}/write`) with editable section controls on the left/center and a live formatted IEP/504 document mirroring `SupportPlanPdfService` (`IepPlanDocument`) on the right.
- **PDF Packet Parity (`hydrogen-documents`):** Expand `IepPlanDocument`, `IepPlanTemplate`, and `SupportPlanPdfService` so every section shown in the Live IEP Document (Special Factors, State Assessment Pathway, Supplementary Aids, Short-Term Benchmarks, Secondary Transition, Section 504 Major Life Activities, and full human-readable disability/LRE labels) also renders in the downloaded IEP/504 PDF packet — nothing shown on the smart board disappears when printed.
- **Relevant Student Context "Right Then and There":** A one-click right-pane view (or toggle beside the Live IEP Document) showing the live student data relevant to whichever section the team is discussing (evaluations, statutory deadlines, prior goal progress, delivered vs. prescribed service minutes, FBA/BIP, EL/WIDA status, accommodation read receipts, and current grades/attendance summary) without leaving the editor.
- **Meeting / Screen-Share Mode (`?mode=meeting`):** A one-click server-rendered mode that maximizes legibility for smart boards and Zoom screen shares, collapses peripheral chrome, guarantees zero Tier 3 / access-grant items appear, and omits internal staff-compliance cards (Teacher Read Receipts, Service Shortfall / Makeup Minutes Owed, Overdue Statutory Clocks) from the DOM while keeping parent-safe context one click away.
- **Real In-Meeting Editing:** Full add, edit, and remove/deactivate support for annual goals, short-term benchmarks, accommodations, related services, FBA/BIP behavior plans, and team members; real dropdowns for state disability and LRE codes; structured checkboxes for IDEA Special Factors; and in-place section saving that never collapses forms or loses scroll position.
- **Special Programs Desk & Overview Polish:** Non-clipping grouped navigation in `pivots.jte`, centralized human-readable label formatting (`SpedLabels`) across all Special Programs templates, searchable student picker in `referrals.jte`, balanced 3-tier overview cards with full Meetings/Safeguards/Consents lists on `student_sped.jte`, and unified `.app-field` form styling.

### Non-Goals
- **Simultaneous multi-user collaborative editing** (CRDTs, WebSockets, presence cursors). The case manager is the single driver typing during the meeting.
- **AI-assisted IEP narrative generation** (Bedrock drafting).
- **Redesigning Family/Student Portal** (`portals/special_programs.jte`) or altering Medicaid / Stability Liaison domain workflows (beyond shared pivot navigation and clean labels).
- **Schema rewrites** of existing Special Programs tables where existing columns already model the data.

### Anti-Goals (Failure Conditions)
- **Any weakening of the 3-tier FERPA/IDEA boundary:** Tier 1 (`ACCOMMODATIONS_ONLY`) teachers must NEVER access the IEP Studio (`403`) or see any Tier 2/3 DOM. Tier 3 clinical notes and sealed psychological reports must NEVER be queried, decrypted, or rendered on the Studio route or in standard PDFs.
- **CSP, style, or copy-hygiene regressions:** Zero inline `style=""` attributes, zero inline `on*=""` handlers, zero inline `<script>` blocks, zero banned competitor/brand terms, and strict adherence to the **Teal Lock** (`--ui-teal` / `--sped-tier3-teal` reserved exclusively for Tier 3 clinical notes, sealed psych assessments, and sealed liaison compartments).
- **Breaking progressive enhancement or existing routes/tests:** All existing POST endpoints and integration tests (`SpedControllerTest`, `SpecialProgramsPhase1WebTest`, `Phase2`, `Phase3`) must remain passing, and Studio forms must work cleanly without JavaScript via server-rendered section navigation and POST redirects.
- **Cramped viewport on smart boards:** Losing excessive vertical height to duplicate headers/pivots so the split screen feels squeezed on 1280×720–1920×1080 displays.

---

## 3. Constraints

- **Visual System:** Flat `l24-ui` design grammar on `--ui-page-alt` canvas, crisp white `.b3c-box` panels, `0px` corners, flat solid surfaces, zero drop shadows, zero decorative side strips.
- **Security & Compliance:** Every SpEd web route must carry `@AuditsStudentAccess`, return `Cache-Control: private, no-store`, `Vary: Cookie`, and `X-Content-Type-Options: nosniff`, enforce Spring Security CSRF on every POST, wrap PII with `data-pii-blur`, and keep student names out of `<title>`.
- **Audit Trail:** All new domain write methods in `SupportPlanService` must run inside `ActorContextConnection` and enforce `SpedAccessService` checks so `dbo.record_changes` records every edit and deactivation.
- **CSP:** All interactive Studio behavior lives in an external `/js/sped_iep_studio.js` loaded with `defer nonce="${cspNonce}"`.
- **Responsive Support:** Side-by-side split screen at `>= 1024px`; clean top view-switcher (`Edit` / `Live IEP Doc` / `Student Context`) on tablets and narrower screens (`< 1024px`).

---

## 4. Approaches Considered

| Approach | Summary | Trade-offs |
|---|---|---|
| **1. Dedicated Split-Screen IEP Writing Studio + Desk Polish *(Selected)*** | Keep `/students/{id}/sped` as a clean 3-tier Plan Overview and add `/students/{id}/sped/plans/{planId}/write` as a full-height split-screen authoring studio (`focusMode = true`), plus Special Programs desk/label/nav fixes. | Adds a dedicated route, JS studio controller, and CRUD endpoints — medium-sized build, **but** gives smart boards/Zoom full viewport height, isolates Tier 3 / admin items cleanly from parent meetings, and keeps everyday plan lookup fast. |
| **2. In-Place Split Screen on `/students/{id}/sped`** | Replace the current `/students/{id}/sped` page directly with the split-screen editor for Tier 2/3 plan managers. | Single URL, **but** standard student record header + student pivots consume ~200px vertically before the split screen starts, and it mixes quick lookups / Tier 3 clinical access with live parent-meeting authoring. |
| **3. Document-First Inline Editing + Slide-Over Drawer** | Render the formatted IEP document full-width; clicking any section flips it inline into inputs, with a context drawer on the side. | Wide document canvas, **but** removes the side-by-side split screen (editable controls beside the uninterrupted formatted document) the user explicitly wants. |

**Why Approach 1 was picked:** It directly matches the live smart-board / Zoom meeting workflow with a true side-by-side split screen, maximizes readable screen real estate, enforces a clean boundary between everyday Tier 3 clinical work and parent-facing meetings, and addresses all Special Programs UI inconsistencies in one cohesive pass.

---

## 5. Detailed Design

### 5.1 Split-Screen IEP / 504 Writing Studio

**Route:** `GET /students/{studentId}/sped/plans/{planId}/write` (optional query params: `section`, `mode=meeting`)  
**Authorization:** Enforces `SpedAccessTier.FULL_PLAN` **and** `access.canManagePlanType(plan.planType())`. Tier 1 teachers, read-only viewers, and out-of-scope users receive `403`. Tier 3 clinical notes and sealed evaluation reports are NEVER loaded on this route.

**Shell & Top Studio Bar:**
- Uses `b3c_shell` with `focusMode = true` so the split-screen workspace fills the viewport cleanly.
- Compact top bar (`sped-studio-bar`) displays:
  - Back link (`‹ Plan Overview` → `/students/{studentId}/sped?planId={planId}`)
  - Student summary (`data-pii-blur` name, grade, SIS ID, school) + Plan badge (`IEP` or `Section 504`) + inline Plan Status control (`Draft`, `Active`, `Exited`)
  - Live Save indicator (`All changes saved` / `Unsaved changes` / `Saving…` / inline error banner)
  - **Meeting Mode** toggle button (persisted in URL/session state for the screen-share session)
  - **Download PDF Packet** link (`/students/{studentId}/sped/plans/{planId}/pdf`)

**Three-Zone Desktop Layout (`>= 1024px`):**

```text
+-----------------------------------------------------------------------------------+
| < Overview | Maya Hernandez · Gr 11 · IEP [Draft v]  [Saved] [Meeting Mode] [PDF] |
+---------------------+-------------------------------+-----------------------------+
| Section Agenda      | Active Section Editor         | [Live IEP Doc] [Context (3)]|
| (210px, collapsible)| (Left/Center ~46%)            | (Right ~54%, sticky scroll) |
|                     |                               |                             |
| [v] 1. Eligibility  | Clean .app-field form for the | Crisp flat document sheet   |
| [>] 2. PLAAFP       | active section only.          | mirroring IepPlanDocument.  |
| [ ] 3. LRE/Factors  |                               |                             |
| [ ] 4. Goals (2)    | Inline edit/remove cards for  | Updates live as you type;   |
| [ ] 5. Accomm (4)   | goals, benchmarks, accomm,    | active section highlighted  |
| [ ] 6. Services (1) | services, and team members.   | & scrolled into view.       |
| [ ] 7. Transition   |                               |                             |
| [ ] 8. PWN & Sign   | [Save section]  [Next ->]     | Flip to Context tab for     |
|                     |                               | evals, progress, minutes.   |
+---------------------+-------------------------------+-----------------------------+
```

**Plan-Type-Aware Sections (Agenda):**
- **IEP (`plan_type = "iep"`):**
  1. `eligibility` — **Profile, Dates & Eligibility:** Effective date, annual review due, 3-year re-eval due, meeting held date, initial IEP date, case manager, MARSE Primary Disability dropdown (populated from `disabilityCategories` with code + full label), Secondary Disabilities multi-select/checkboxes, LRE setting dropdown (`lreSettings`), General Education %, Primary Program/Service Code.
  2. `plaafp` — **Present Levels (PLAAFP):** Academic PLAAFP, Functional PLAAFP, Student Strengths, Parent/Guardian Input (generous multiline textareas legible on shared screens).
  3. `factors` — **Special Factors, Behavior & Assessment:** Structured IDEA Special Factors checkboxes with optional brief rationale per factor (Behavior impedes learning, Limited English Proficiency, Blind/Visual Impairment, Communication Needs, Deaf/Hard of Hearing, Assistive Technology) serialized cleanly to/from `special_factors_json`; State Assessment Pathway dropdown; Supplementary Aids & Services structured list/notes; and inline **FBA / BIP Behavior Plan** authoring (add/update non-MDR behavior plans directly inside the meeting when Behavior is checked or an FBA/BIP exists — *designer call: preserves non-MDR FBA/BIP authoring inside the Studio*).
  4. `goals` — **Annual Goals & Benchmarks:** Editable list of existing annual goals (domain, goal statement, baseline, target criteria, evaluation method, progress reporting schedule, target date, progress status — with clean labels) with inline **Edit** and **Remove** actions; nested short-term benchmarks under each goal with inline **Edit** and **Remove** + per-goal **+ Add Benchmark** (fixing the current bug where benchmarks always posted to `goals.getFirst().id()`); **+ Add Annual Goal** form.
  5. `accommodations` — **Accommodations & Testing:** Categorized list (`Instructional`, `Testing`, `Behavioral`, `Assistive Tech`, `Environmental`) with inline **Edit**, **Remove**, **Share with Host Schools** toggle, and scope (`Classroom`, `District Assessment`, `State Assessment`, `All`). Includes one-click quick-pick common accommodation presets to speed up live meeting entry.
  6. `services` — **Related Services:** Editable list of prescribed services (service type, provider role, minutes per period, frequency unit, setting) with inline **Edit** and **Remove**, plus a live **Total Prescribed Minutes** summary bar.
  7. `transition` — **Transition & ESY:** ESY required toggle + rationale, Specialized Transportation toggle. Secondary Transition block (auto-highlighted when student age `>= districtSettings.transitionMinAge()`, e.g., 16, or manually enabled): Postsecondary Education, Employment, and Independent Living goals, Course of Study summary, Agency Linkages & Consent, and Age 17/18 Transfer of Rights notification & date tracking.
  8. `wrapup` — **Meeting, PWN & Consent:**
     - **Compliance Readiness Checklist (Advisory-Only):** Real-time summary of missing/incomplete recommended items (e.g., primary disability, LRE %, PLAAFP academic, annual review date, goals, parent consent, PWN) with direct jump links to each section. **Advisory only:** displays clear warnings before finalizing, while `SupportPlanService.updatePlanStatus` keeps only its existing statutory hard gates (no duplicate active plan of same type, annual/triennial date bounds, and Initial IEP parental consent) so case managers are never blocked mid-meeting on edge cases.
     - **IEP Team Attendance:** Manage `plan_team_members` (add/edit/remove member name, role, attendance date).
     - **7-Element Prior Written Notice (PWN):** Clean list of existing PWNs (Finalize, PDF/Print) + guided 7-element PWN draft form (with a one-click helper to pre-populate Element 1 from current plan summary if desired).
     - **Meetings, Procedural Safeguards & Consent:** Scannable lists of scheduled meetings, delivered safeguards, and recorded signatures (portal e-sign + wet-ink), plus compact forms to schedule a meeting, log safeguards, or record wet-ink consent.
- **Section 504 (`plan_type = "plan_504"`):**
  - Automatically adapts the agenda to 4 focused sections:
    1. `eligibility` — **Plan Dates & Major Life Activities** (dates, status, case manager, structured Major Life Activities checklist backed by `SupportPlanService.updateMajorLifeActivities`).
    2. `plaafp` — **Present Levels & Parent Input** (Academic/Functional impact, Student Strengths, Parent Input).
    3. `accommodations` — **Accommodations & Testing** (full CRUD + host-school sharing + quick-pick presets).
    4. `wrapup` — **Meeting, Notice & Consent** (504 readiness checklist, team members, 504 PWN, meetings, safeguards, consent).

**Right Pane — Live IEP Document + Student Context Toggle:**
- Two crisp tabs at the top of the right pane:
  1. **`Live IEP Document` (Default):**
     - Server-rendered formatted document matching `IepPlanDocument` sections (District/School header, Student demographic grid, Dates & Status, Eligibility/LRE or 504 Major Life Activities, Present Levels, Special Factors & Assessment, Annual Goals & Benchmarks, Accommodations by category, Related Services, Transition & ESY, Team Attendance & Signatures).
     - Progressive enhancement via `sped_iep_studio.js`: editing any field in the left pane updates the bound region (`data-iep-bind="..."`) in the Live Document immediately on `input`/`change`, highlights the matching document section (`data-doc-section="..."`), and scrolls it smoothly into view when switching sections.
     - Clicking a section header inside the Live Document jumps the left editor directly to that section.
  2. **`Student Context` ("Relevant Right Now"):**
     - Shows live, non-Tier-3 student context organized with the current section's relevant cards surfaced at the top, partitioned cleanly into **Parent-Safe Context** (always available, including in Meeting Mode) and **Staff-Only Compliance Context** (omitted from the server-rendered DOM in Meeting Mode):
       - **Parent-Safe Context:**
         - **Evaluations:** Active/recent REED & MET evaluations (educational summary + eligibility outcome only; zero sealed psych content).
         - **Academic & Attendance Snapshot:** Current schedule/courses and attendance summary (when available within actor scope; gracefully omitted if not applicable).
         - **Prior Goal Progress:** Most recent periodic goal progress ratings, probe scores, and family narratives (`SpedGoalProgressService`).
         - **Behavior & Language Context:** Active FBA/BIP behavior plans (`SpedBehaviorMdrService`) and a minimal read-only **English Learner / WIDA Summary** (EL status, home language, latest composite WIDA proficiency level — *designer call: exposed via a new read-only `FULL_PLAN`-authorized contract so `case_manager` and `sped_director` can evaluate IDEA Special Factor #2 without requiring `special_programs.el_manage` write permissions*).
       - **Staff-Only Compliance Context (Normal Studio mode only; omitted from DOM when `?mode=meeting`):**
         - **Statutory Clocks & Overdue Alerts:** Active/overdue annual, triennial, evaluation, or MDR deadlines.
         - **Service Delivery Compliance:** Prescribed vs. delivered minutes, fulfillment %, and makeup minutes owed (`SpedServiceDeliveryService`).
         - **Teacher Read Receipts:** Accommodation acknowledgment status (`SpedAccommodationReceiptService`) + live preview of Tier 1 teacher/host visibility.

**Meeting / Screen-Share Mode (`?mode=meeting`):**
- Toggled from the top studio bar via a server-rendered mode switch (`?mode=meeting` vs. normal mode) so sensitive staff-compliance markup is never even shipped in the DOM while screen-sharing.
- Collapses the left agenda rail into a compact `Prev / Section Picker / Next` step control in the top bar so the Editor and Live IEP Document get maximum horizontal width.
- Steps up typography scale on the Live IEP Document and active editor inputs for smart-board and Zoom legibility.
- **Omits from the rendered DOM:** Tier 3 clinical notes & access grants (already excluded from the Studio in all modes) **plus** internal staff-compliance cards (`Teacher Read Receipts`, `Service Delivery Shortfall / Makeup Minutes Owed`, `Overdue Statutory Clocks`) while keeping parent-safe `Student Context` (Grades/Attendance, Evaluation summaries, Prior Goal Progress, FBA/BIP, EL/WIDA summary) one click away.

**Saving & Progressive Enhancement:**
- Every form submits to standard Spring MVC POST endpoints with CSRF tokens.
- When `sped_iep_studio.js` is active, section saves and inline item CRUD use `fetch()` with CSRF + `Accept: application/json` (or partial fragment refresh) so the case manager stays in place with instant `Saved` feedback, zero scroll jump, and unsaved-change warnings before switching sections.
- When JS is disabled, the exact same forms perform standard `303 See Other` redirects back to `/students/{studentId}/sped/plans/{planId}/write?section={section}` with a flash status notice.

---

### 5.2 Backend Domain & Controller Additions

**Domain (`SupportPlanService` & `SpecialProgramsMultiService` — all audited via `ActorContextConnection` & `SpedAccessService`):**
- `updatePlanMetadata(ds, actor, studentId, planId, UpdatePlanMetadataCommand)` — updates `effective_on`, `annual_review_due_on`, `reeval_due_on`, `case_manager_user_id`.
- `updateGoal(ds, actor, studentId, planId, goalId, UpdatePlanGoalCommand)` & `deactivateGoal(ds, actor, studentId, planId, goalId)` (`active = 0`).
- `updateGoalBenchmark(ds, actor, studentId, planId, goalId, benchmarkId, UpdatePlanGoalBenchmarkCommand)` & `deleteGoalBenchmark(ds, actor, studentId, planId, goalId, benchmarkId)` (or soft-deactivate per table schema).
- `updateAccommodation(ds, actor, studentId, planId, accommodationId, UpdatePlanAccommodationCommand)` & `deactivateAccommodation(ds, actor, studentId, planId, accommodationId)` (`active = 0`).
- `updateServiceLog(ds, actor, studentId, planId, serviceLogId, UpdatePlanServiceLogCommand)` & `deactivateServiceLog(ds, actor, studentId, planId, serviceLogId)` (`active = 0`).
- `addTeamMember(...)`, `updateTeamMember(...)`, `removeTeamMember(...)` on `dbo.plan_team_members`.
- Read-only `getReadOnlyElSummaryForSped(ds, actor, studentId)` authorized by `SpedAccessTier.FULL_PLAN` (returns EL status, home language, and latest composite WIDA score only — zero edit rights, zero Title III management) so `case_manager` and `sped_director` see IDEA Special Factor #2 context in the Studio without needing `special_programs.el_manage`.

**Documents (`hydrogen-documents` & `SupportPlanPdfService` — PDF Parity):**
- Expand `IepPlanDocument`, `IepPlanTemplate`, and `SupportPlanPdfService.buildDocument(...)` so downloaded IEP/504 PDF packets include:
  - Human-readable Primary/Secondary Disability names and LRE setting labels (alongside codes where helpful) rather than raw codes alone.
  - Structured **IDEA Special Factors**, **State Assessment Pathway**, and **Supplementary Aids & Services**.
  - **Short-Term Benchmarks / Objectives** nested beneath their parent Annual Goals.
  - **Secondary Transition Plan** (postsecondary education/employment/independent living goals, course of study, agency linkages, Transfer of Rights dates) when enabled.
  - **Section 504 Major Life Activities** for `plan_504` documents.
- Preserve the strict Tier 3 PDF boundary: standard PDF packets (`includeClinicalNotes = false`) NEVER query, decrypt, or embed Tier 3 clinical notes or sealed psych reports.

**Web (`SpedController` & `SpedStudioController` or unified under `org.hydrogen.web.sped`):**
- `GET /students/{studentId}/sped/plans/{planId}/write` — renders `sped/iep_studio.jte` (loads plan workspace, structured sections, benchmarks, transition, compliance items, team members, state compliance pack lists, and non-Tier-3 `StudentSpedContext`).
- New audited POST endpoints for plan metadata update, goal update/remove, benchmark update/remove, accommodation update/remove, service update/remove, 504 major life activities update, and team member add/update/remove — plus optional `returnTo=studio&section=...` support on existing POST endpoints (`sections`, `goals`, `benchmarks`, `accommodations`, `service-logs`, `pwn`, `meetings`, `safeguards`, `consents/wet-ink`, `behavior-plans`, `status`).

---

### 5.3 Plan Overview Page Cleanup (`/students/{studentId}/sped`)

- **Tier 1 Teachers:** Completely unchanged — still renders ONLY the Tier 1 Accommodations card with zero Tier 2/3 DOM elements.
- **Tier 2 / Tier 3 Staff:**
  - Add a prominent primary button in the record header / plan bar: **"Open IEP Writer"** (or **"Open 504 Writer"**) linking to `/students/{studentId}/sped/plans/{planId}/write`, alongside **Download PDF Packet**.
  - **Fix unbalanced 3-tier layout:** Rebalance the top summary grid so Accommodations, Plan Snapshot, and (for Tier 3) Sealed Clinical Notes stay visually compact and evenly proportioned rather than stretching one short column next to a tall wall of goals and services. Move the full detailed Goals, Benchmarks, Services, and PLAAFP summaries cleanly into full-width structured panels underneath so nothing creates huge empty voids.
  - **Replace 3-count ledger with actual records:** In the Meetings, Safeguards & Consent Signatures section, render actual scannable rows (date/time, formatted meeting type, location; safeguard trigger, delivery method, language; consent purpose, decision, signer name, date) instead of only printing three numbers.
  - **De-clutter `<details>` form stack while preserving role-specific workflows (*designer call*):** Because full IEP/504 authoring moves into the Split-Screen Studio for plan managers (`canManagePlanType`), remove the redundant inline plan-editing `<details>` stack (sections, goals, benchmarks, accommodations, services) from `student_sped.jte`. However, **retain** compact `.app-field` drawers on `student_sped.jte` for:
    - **Explicit plan access grants** and **Start a new support plan** (and Tier 3 Clinical Notes link).
    - **Compliance Notices (PWN, Meetings, Safeguards, Wet-Ink Consent) and FBA/BIP Behavior Plans** whenever the viewer holds `canManageNotices` or `canManageMdr` **without** full `canManagePlanType` Studio access (preserving existing `school_admin` and `counselor` workflows on IEPs, while plan managers can also edit FBA/BIP and compliance notices directly inside the Studio).
    - Keep all existing POST endpoints active for direct submissions and existing integration tests.
  - Unify any remaining `.sx-form-block` forms onto `.app-field` controls.

---

### 5.4 Special Programs Desk & Suite-Wide Polish

1. **Non-Clipping Special Programs Navigation (`pivots.jte`):**
   - Replace the single 13-item overflowing horizontal bar with **primary top-level pivots** (`Caseload & Plans`, `Compliance & Clocks`, `Referrals & Evaluations`, `Service Logs`, `Progress Reports`, `MDR & Behavior`) plus a clean, accessible **`More Programs`** disclosure menu (`English Learners`, `Gifted & Title I`, `Stability Liaison`, `Medicaid / SBS`, `My Accommodations`, `Read Receipts`, `Settings`), strictly permission-gated as before.
   - When the user is viewing a page inside `More Programs`, show that active program clearly in the bar (or highlight `More Programs: English Learners`) so orientation is never lost.
   - Fix all Special Programs templates (including `el_index.jte`, `programs_index.jte`, `stability_index.jte`, etc.) to pass the complete set of `SpedWeb.PivotFlags` consistently so tabs never disappear when switching pages.
2. **Centralized Human-Readable Labels (`SpedLabels`):**
   - Create a single web-layer label utility (`org.hydrogen.web.sped.SpedLabels`) mapping every enum/code to clean English display labels (goal progress statuses like `on_track` → `On track`, deadline types like `annual_review` → `Annual IEP / 504 review`, referral tracks/sources/statuses, evaluation types/statuses/outcomes, service delivery modes/statuses/frequencies, PWN categories, meeting types, consent purposes/decisions, EL statuses, and disability/LRE code + name lookup).
   - Apply `SpedLabels` across `student_sped.jte`, `iep_studio.jte`, `deadlines.jte`, `referrals.jte`, `evaluation.jte`, `services.jte`, `progress.jte`, `mdr_index.jte`, `mdr_detail.jte`, `el_index.jte`, `programs_index.jte`, and `stability_index.jte`.
3. **Searchable Student Picker in Referrals (`referrals.jte`):**
   - Replace the raw `<input type="number" name="studentId">` with a server-rendered `<select name="studentId">` populated with actor-scoped students (`SpedWeb.StudentOption`) wrapped in `[data-student-picker]` and progressively enhanced by the existing `/js/student_picker.js` (same pattern used in `el_index.jte` and `assessments/index.jte`).
4. **Caseload Desk Action Polish (`index.jte`):**
   - Ensure no orphan/unused row checkboxes render without bulk actions.
   - Add a direct **`Write IEP`** / **`Write 504`** quick action link on each plan row (for users with manage permission on that plan) alongside the student overview link so case managers can jump straight into a meeting from the caseload desk.

---

## 6. What's Left to the Builder

- Exact CSS class structure and layout rules in `sped.css` (and optional `sped_studio.css`), adhering strictly to `l24-ui` tokens, `0px` radius, zero inline styles, and the Tier 3 Teal Lock.
- Exact JSON key convention for structured IDEA Special Factors serialized into `special_factors_json` (must gracefully parse both existing legacy JSON/text values and the new structured flags without data loss).
- Soft-deactivate vs. delete details per child table (`plan_goals`, `plan_goal_benchmarks`, `plan_accommodations`, `plan_service_minutes`, `plan_team_members`) based on each table's existing columns (`active` flag vs. hard delete) and foreign-key references (e.g., existing `service_delivery_sessions` or `goal_progress_entries` referencing a service or goal must preserve referential integrity via soft-deactivation).
- Exact quick-pick accommodation preset catalog (concise, standard K-12 instructional/testing/behavioral/AT/environmental options).
- Exact JSON response payload format for progressive AJAX saves in `sped_iep_studio.js` and fallback redirect handling.
- Whether `StudentSpedContext` pulls grades/attendance via an existing domain service or a lightweight read-only JDBC query, with graceful fallback if a student has no current grades/attendance rows.
- Full test coverage: unit tests for `SpedLabels`, expanded `IepPlanDocument` / `IepPlanTemplate` (`PdfDocumentRendererTest`, `SupportPlanPdfServiceTest`), and new `SupportPlanService` CRUD + read-only EL summary methods, plus end-to-end integration tests verifying Studio rendering, `?mode=meeting` server-side omission of staff-compliance cards, Tier 1 `403`, Tier 3 zero-leakage, `school_admin`/`counselor` notice continuity on `student_sped.jte`, CSRF, `no-store` headers, `@AuditsStudentAccess` sweep, CSP zero-inline check, copy hygiene, and `referrals.jte` student picker.
