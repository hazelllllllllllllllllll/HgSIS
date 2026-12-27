# Unified Communications Hub Design — ParentSquare Replacement & June 2027 MiStar Crossover Bridge

**Date:** 2026-12-27  
**Repository:** `hydrogen-sis` (`hydrogen-db`, `hydrogen-domain`, `hydrogen-web`, `hydrogen-app`)  
**Target Migration:** `V104__communications_hub_posts_groups_and_digests.sql`  
**Module Gate:** `outreach` (independently licensable in Crossover Mode via `V103` Modular Licensing)  
**Status:** Draft for user approval  

---

## 1. Goals & Why This Beats ParentSquare

Districts migrating off **MiStar** (target expiration **June 2027**) often face staggered contract renewals where **ParentSquare** expires either before or after MiStar. Today, our SIS already has strong compliance and delivery primitives (`OutreachBroadcastService`, `FamilyMessagingService`, `TwilioWebhookController`, `V042` delivery monitoring, `V080` rostering exports, `V090` digital forms, and `V101` hallway TV emergency takeover), but they are split into four separate silos (`/outreach`, `/messages`, `/conferences`, `/forms`).

This design builds a cohesive **Communications Hub (`/comms`)** directly on top of those proven engines so it is strictly better than ParentSquare for families, teachers, and principals — and smoothly handles **both** sides of the June 2027 MiStar cutover:

1. **Calm "Action Needed" vs. "News Feed" separation (no noisy social-media clutter):**
   - Families see a pinned **Action Needed** strip at the top (unsigned permission slips, open RSVPs, pending conference booking, unread teacher DMs) separated from the chronological **School & Class Feed**.
2. **Zero-account-wall participation:**
   - **Magic-link responder (`/comms/respond/{token}`):** Parents tap a link in SMS or email to RSVP, sign up to bring classroom supplies/chaperone, vote in a poll, or acknowledge a notice — zero app install or password wall.
   - **Two-way Reply-by-SMS:** Parents reply directly to a district text; our existing HMAC-verified `/webhooks/twilio/sms-inbound` routes non-keyword replies straight into the teacher's `dbo.family_message_threads` inbox (auto-translated back to English), while keeping `STOP`/`START`/`HELP` CTIA rules untouched.
3. **One Post Composer replacing ParentSquare + SignUpGenius + Remind:**
   - A single post can target the district, a school, a grade, a class section, or a **Custom Group** (sports, band, bus route, PTO, staff-only) and attach an **RSVP**, **Volunteer / Item Sign-Up** (slots + quantities), **Poll**, or **Visual Form Designer permission slip** (`dbo.digital_form_templates`).
   - Built-in live engagement bar: *"84% read · 19/24 RSVPed · 5 non-responders"* with **1-click Nudge Non-Responders**.
4. **Smart 6:00 PM Daily Digest + Instant Urgent Override (+ Hallway TV Takeover):**
   - Routine posts bundle into one clean **6:00 PM Daily Smart Digest** per family by default (ending alert fatigue), with a 1-click family preference to switch to Instant.
   - **Urgent / Emergency Alerts** bypass digest and quiet hours across SMS + Voice + Email and offer an optional **1-click Hallway TV Signage Emergency Takeover** (`TvSignageService.triggerEmergencyAlert`).
5. **Contact Hygiene & Reachability Radar (`/comms/reachability`):**
   - Principal dashboard showing exact building reachability (% reachable by SMS, Email, Portal), flagging students with zero reachable guardians, bounced destinations from `dbo.comms_delivery_events`, and SMS opt-outs from `dbo.sms_opt_outs`.
6. **June 2027 MiStar + ParentSquare Crossover Bridge:**
   - **Pre-June-2027 (Crossover Mode alongside MiStar):** MiStar CSV contact/roster import profile inside the existing Host SIS Sync Hub (`/district/mtss-sync`) maps MiStar student, guardian, custody/`no_contact`, language, and class roster columns so schools can run our Communications Hub before MiStar expires.
   - **June 2027 Overlap Year (if ParentSquare outlives MiStar):** New **ParentSquare CSV Export Bundle** inside `V080` Rostering (`/integrations/rostering`) exports ParentSquare-compatible `schools.csv`, `staff.csv`, `students.csv`, `guardians.csv`, `sections.csv`, and `enrollments.csv` (strictly filtering custody/`no_contact` guardians) so a district can turn off MiStar on schedule without breaking an active ParentSquare contract.

---

## 2. Architecture & Database Schema (`V104`)

All new tables strictly obey SQL Server & project invariants: `BIGINT IDENTITY(1,1)` PKs, `NVARCHAR`, `DATETIME2(3)` UTC timestamps (`SYSUTCDATETIME()`), `ON DELETE NO ACTION` on every FK, `ISJSON(...) = 1` on JSON columns, `COLLATE DATABASE_DEFAULT` on cross-table string predicates, set-based `dbo.record_changes` audit triggers (storing metadata/digests only, zero plaintext message PII), and `DENY SELECT, INSERT, UPDATE, DELETE` to `sis_query`.

### 2.1 Permissions (Dual-Seeded into `dbo.permissions` & `dbo.role_permissions`)
| Permission Key | Area | Default Roles | Purpose |
|---|---|---|---|
| `comms.post` | `outreach` | `teacher,counselor,case_manager,registrar,attendance_clerk,athletic_director,school_admin,district_admin` | Compose and publish class/group posts, RSVPs, volunteer sign-ups, polls, and view engagement/nudges within reach |
| `comms.manage` | `outreach` | `school_admin,district_admin` | Publish school/district-wide posts, pin/archive posts, view Contact Hygiene Radar |
| `comms.groups_manage` | `outreach` | `school_admin,district_admin,athletic_director,counselor` | Create and manage custom groups (sports, clubs, buses, PTO, staff) and assign moderators |
| `comms.urgent_override` | `outreach` | `school_admin,district_admin` | Send Urgent/Emergency alerts bypassing Smart Digest & quiet hours, and trigger Hallway TV Takeover |

### 2.2 New Tables in `V104__communications_hub_posts_groups_and_digests.sql`

1. **`dbo.comms_groups`** — Custom communication groups (clubs, athletics, bus routes, PTO, staff teams):
   - `id`, `school_id NULL` (NULL = district-wide), `name NVARCHAR(120)`, `slug NVARCHAR(80)`, `group_type NVARCHAR(24)` (`club`, `athletics`, `bus`, `pto`, `staff`, `custom`), `description NVARCHAR(500) NULL`, `allow_family_replies BIT DEFAULT 0`, `active BIT DEFAULT 1`, `created_by_user_id`, `created_at`, `updated_at`.
   - Unique index on `(COALESCE(school_id, 0), slug)`.

2. **`dbo.comms_group_members`** — Explicit group membership (coaches/moderators, staff, students whose reachable guardians inherit access, or direct guardians):
   - `id`, `group_id` FK `dbo.comms_groups`, `member_kind NVARCHAR(16)` (`staff`, `student`, `guardian`), `user_id NULL` FK `dbo.users`, `student_id NULL` FK `dbo.students`, `guardian_id NULL` FK `dbo.guardians`, `role NVARCHAR(16)` (`moderator`, `member`), `added_by_user_id`, `created_at`.
   - CHECK constraint enforcing exactly one of `user_id`, `student_id`, `guardian_id` matches `member_kind`.
   - Filtered unique indexes preventing duplicate memberships per group.

3. **`dbo.comms_posts`** — Unified School/Class/Group Feed Posts:
   - `id`, `school_id NULL` FK `dbo.schools`, `author_user_id` FK `dbo.users`, `post_kind NVARCHAR(24)` (`announcement`, `urgent`, `rsvp`, `signup`, `poll`, `form_notice`), `title NVARCHAR(200)`, `body_text NVARCHAR(MAX)`, `audience_kind NVARCHAR(20)` (`district`, `school`, `grade`, `section`, `group`), `audience_grade NVARCHAR(16) NULL`, `section_id NULL` FK `dbo.sections`, `group_id NULL` FK `dbo.comms_groups`, `delivery_mode NVARCHAR(20)` (`smart_digest`, `instant`, `urgent_override`), `channels_json NVARCHAR(200)` (`["email","sms","portal"]`), `pinned BIT DEFAULT 0`, `trigger_tv_takeover BIT DEFAULT 0`, `tv_alert_id BIGINT NULL`, `form_template_id BIGINT NULL` FK `dbo.digital_form_templates`, `event_starts_at DATETIME2(3) NULL`, `event_location NVARCHAR(200) NULL`, `response_due_at DATETIME2(3) NULL`, `broadcast_id BIGINT NULL` FK `dbo.outreach_broadcasts`, `status NVARCHAR(20)` (`draft`, `scheduled`, `published`, `archived`), `scheduled_for DATETIME2(3) NULL`, `published_at DATETIME2(3) NULL`, `created_at`, `updated_at`.

4. **`dbo.comms_post_items`** — Structured interactive slots attached to a post (Volunteer shifts, Item/Supply sign-ups, or Poll choices):
   - `id`, `post_id` FK `dbo.comms_posts`, `item_kind NVARCHAR(16)` (`volunteer_slot`, `supply_item`, `poll_option`), `label NVARCHAR(160)`, `detail_text NVARCHAR(300) NULL`, `quantity_needed INT NOT NULL DEFAULT 1` (CHECK `>= 1`), `sort_order INT NOT NULL DEFAULT 0`.

5. **`dbo.comms_post_recipients`** — Per-guardian post audience ledger, read receipts, Smart Digest queue, and zero-login magic-link tokens:
   - `id`, `post_id` FK `dbo.comms_posts`, `student_id NULL` FK `dbo.students`, `guardian_id` FK `dbo.guardians`, `delivery_mode_effective NVARCHAR(20)` (`digest_queued`, `digest_sent`, `instant_sent`, `urgent_sent`, `portal_only`), `magic_token_hash NVARCHAR(64) NOT NULL` (SHA-256 hex of opaque 32-byte URL-safe token; raw token is never persisted), `magic_token_expires_at DATETIME2(3) NOT NULL`, `read_at DATETIME2(3) NULL`, `nudged_at DATETIME2(3) NULL`, `digest_run_id BIGINT NULL`, `created_at`.
   - Unique index `ux_comms_post_recipients_pair (post_id, guardian_id, student_id)` and `ux_comms_post_recipients_token (magic_token_hash)`.

6. **`dbo.comms_post_responses`** — Interactive family responses (RSVP, Volunteer/Supply slot claim, Poll vote, Acknowledgment):
   - `id`, `post_id` FK `dbo.comms_posts`, `recipient_id` FK `dbo.comms_post_recipients`, `guardian_id` FK `dbo.guardians`, `student_id NULL` FK `dbo.students`, `item_id NULL` FK `dbo.comms_post_items`, `response_kind NVARCHAR(16)` (`rsvp`, `signup_claim`, `poll_vote`, `ack`), `rsvp_status NVARCHAR(16) NULL` (`attending`, `not_attending`, `maybe`), `quantity_claimed INT NOT NULL DEFAULT 1` (CHECK `>= 1`), `note NVARCHAR(400) NULL`, `responded_via NVARCHAR(16)` (`portal`, `magic_link`, `sms`), `created_at`, `updated_at`.

7. **`dbo.comms_guardian_prefs`** — Per-guardian Smart Digest vs. Instant channel preferences:
   - `guardian_id BIGINT PRIMARY KEY` FK `dbo.guardians`, `post_delivery_mode NVARCHAR(20) NOT NULL DEFAULT N'smart_digest'` (`smart_digest`, `instant`), `digest_hour_local TINYINT NOT NULL DEFAULT 18` (CHECK `BETWEEN 6 AND 21`), `prefer_email BIT NOT NULL DEFAULT 1`, `prefer_sms BIT NOT NULL DEFAULT 1`, `updated_at`.

8. **`dbo.comms_daily_digest_runs`** — Append-only idempotent daily 6:00 PM Smart Digest audit ledger (protected by immutability trigger `THROW 52104`):
   - `id`, `digest_date DATE NOT NULL`, `guardian_id` FK `dbo.guardians`, `post_count INT NOT NULL`, `channels_used NVARCHAR(64)`, `status NVARCHAR(20)` (`sent`, `skipped_empty`, `failed`), `created_at`.
   - Unique index `(digest_date, guardian_id)`.

---

## 3. Domain Services & Engine Integrations

1. **`CommsPostService` (`org.hydrogen.domain.comms`)**
   - Composes, previews, publishes, pins, archives, and nudges posts.
   - **Fail-closed audience resolution:** Reuses `OutreachAccessService`, `StudentScopeService`, `FerpaComplianceService`, and `ContactOptOutService` so custody/`no_contact` guardians, malformed `flags_json`, FERPA Age-18 locked students, and TCPA SMS opt-outs are strictly respected on every post and nudge.
   - **Instant & Urgent Dispatch:** When `delivery_mode` is `instant` or `urgent_override`, dispatches via `OutreachBroadcastService` (including `magic_link` URL `/comms/respond/{rawToken}` in email/SMS) and, when `trigger_tv_takeover = true` (requiring `comms.urgent_override`), calls `TvSignageService.triggerEmergencyAlert(...)` atomically so hallway TVs display the emergency banner simultaneously.
   - **Smart Digest Queueing:** Routine posts default to `digest_queued` for guardians on `smart_digest` and `instant_sent` for guardians who opted into `instant`.
   - **1-Click Nudge Non-Responders:** Finds recipients where `read_at IS NULL` or no `dbo.comms_post_responses` row exists (for `rsvp`/`signup`/`poll`/`form_notice`), enforces a 12-hour per-recipient nudge cooldown, and queues a single targeted reminder.

2. **`CommsGroupService` (`org.hydrogen.domain.comms`)**
   - Manages custom groups (`club`, `athletics`, `bus`, `pto`, `staff`, `custom`), membership add/remove (by individual, grade level, or bus route), and coach/advisor moderator permissions so non-admin staff can post ONLY to their assigned groups without seeing wider student records.

3. **`CommsResponseService` (`org.hydrogen.domain.comms`)**
   - Handles both authenticated Portal responses and unauthenticated `/comms/respond/{token}` magic-link responses.
   - **Atomic slot capacity enforcement:** Uses a transactional `UPDLOCK, HOLDLOCK` capacity check on `dbo.comms_post_items` so two parents clicking the last chaperone slot simultaneously can never overbook a volunteer or supply item.
   - Marks `read_at = SYSUTCDATETIME()` on first open.

4. **`CommsSmartDigestService` (`org.hydrogen.domain.comms`)**
   - Runs at the district/guardian's configured digest hour (default 6:00 PM local) or on-demand preview/run by admins.
   - Bundles all `digest_queued` posts for a guardian across all of their children's schools, classes, and groups into **one clean digest** (grouped by Action Needed vs. School & Class News, with direct magic-links), records an idempotent `dbo.comms_daily_digest_runs` row, and marks included `comms_post_recipients` as `digest_sent`.

5. **Two-Way Reply-by-SMS in `CommsWebhookService`**
   - Extends existing HMAC-SHA1-verified `handleInboundSms(...)` (`/webhooks/twilio/sms-inbound`):
     - `STOP`/`START`/`HELP` CTIA keywords run first and remain 100% unchanged.
     - For any other non-empty text, normalizes `From` to E.164, looks up matching guardian(s) in `dbo.guardians` (confirming no `no_contact`/custody block and not SMS opted out), locates the guardian's most recent open `dbo.family_message_threads` (within 30 days), and appends the reply via `FamilyMessagingService` (auto-translated via `FamilyMessageTranslator` while preserving verbatim `original_body`).
     - If no open thread exists or the phone number is ambiguous/unrecognized, responds safely with a neutral TwiML helper directing them to their school front desk — zero PII leaked.

6. **`CommsReachabilityService` (`org.hydrogen.domain.comms`)**
   - Queries active students + `dbo.student_guardians` + `dbo.guardians` + `dbo.sms_opt_outs` + recent failed/bounced `dbo.comms_delivery_events` (last 30 days) within the caller's `SchoolScope` to produce:
     - School/district reachability KPIs (`totalStudents`, `reachablePct`, `smsReachablePct`, `emailReachablePct`, `unreachableStudentsCount`, `bouncedContactsCount`, `smsOptOutCount`).
     - Actionable problem queue (students with zero reachable guardians or bounced primary email/SMS) with 1-click links to Student Guardians or Portal Invitations.

7. **June 2027 MiStar & ParentSquare Crossover Bridge**
   - **ParentSquare Outbound CSV Export (`ParentSquareExportService` in `org.hydrogen.domain.rostering`):**
     - Generates a ZIP archive containing ParentSquare's standard 6 CSV files (`schools.csv`, `staff.csv`, `students.csv`, `guardians.csv`, `sections.csv`, `enrollments.csv`) with UTF-8 headers, CSV-injection neutralization, active-only filtering, and strict custody/`no_contact` guardian exclusion.
     - Accessible from `/integrations/rostering` alongside OneRoster & Clever exports, logging each export to `dbo.rostering_export_runs`.
   - **MiStar Inbound Contact/Roster Preset:** Adds a one-click `"MiStar Student & Guardian Contacts"` source preset to `/district/mtss-sync` (already allowed in Crossover Mode!) so schools running MiStar before June 2027 can upload/sync MiStar's student, guardian, phone, email, language, and `no_contact` flags straight into the Communications Hub.

---

## 4. Web Routes, Security & Orbit Flat UI

### 4.1 Staff Routes (`/comms/**`, gated by `outreach` module)
- `GET /comms` — **Communications Hub Feed:** School/group filter bar, Pinned Urgent Alerts, chronological post cards with live read/response progress bars, quick links to **Direct Inbox (`/messages`)**, **Conferences (`/conferences`)**, **Forms (`/forms`)**, and **Attendance Callouts (`/outreach`)**.
- `GET /comms/new` & `POST /comms` — **Unified Post Composer:** Single-page Orbit Flat composer supporting post type (`Announcement`, `Urgent Alert`, `RSVP Event`, `Volunteer / Supply Sign-Up`, `Poll`, `Form Notice`), audience selector (District, School, Grade, Class Section, Custom Group), Smart Digest vs. Instant vs. Urgent Override, dynamic slot/choice builder (via external `/js/comms-hub.js`, zero inline scripts), optional Form Designer link, optional **Trigger Hallway TV Emergency Takeover** checkbox, and live recipient/suppression preview.
- `GET /comms/{postId}` — **Post Detail & Engagement Tracker:** Full post preview, live read/RSVP/slot/poll breakdown table, **1-Click Nudge Non-Responders** form, and Pin/Archive controls.
- `GET /comms/groups`, `POST /comms/groups`, `GET /comms/groups/{groupId}`, `POST /comms/groups/{groupId}/members` — **Custom Groups & Clubs Manager**.
- `GET /comms/reachability` — **Contact Hygiene & Reachability Radar** (KPI strip + filterable issue table).
- `POST /comms/digest/run-now` — Admin trigger to preview/dispatch today's 6:00 PM Smart Digest batch.

### 4.2 Family Portal Feed (`/portal/comms`)
- Top pinned **Action Needed** section (unsigned forms, pending RSVPs, open volunteer slots, unread teacher DMs) with direct 1-click actions.
- Clean chronological **School & Class Feed** below, filtered by child when a guardian has multiple students.
- Inline **Notification Preference Bar** (`Daily Smart Digest at 6:00 PM` vs. `Instant Alerts`, plus Email/SMS toggles backed by `dbo.comms_guardian_prefs`).

### 4.3 Zero-Login Magic-Link Responder (`/comms/respond/{token}`)
- Isolated **`@Order(10)` `CommsPublicSecurityConfig`**: `NullSecurityContextRepository`, `NullRequestCache`, `SessionCsrfTokenRepository`, `CspNonceFilter`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, per-IP rate limiting (60 req / 5 min), and `Cache-Control: private, no-store`.
- Displays the district/school branded post (loading `/branding/theme.css` + school/district logo!) with **zero student PII beyond the post title/first name** and lets the guardian submit RSVP, claim a volunteer/supply slot, vote in a poll, or open the linked form with one click.

### 4.4 Orbit Flat & CSP Hygiene Guarantees
- Zero inline `style=`, zero `on*=` attributes, zero inline `<script>`, zero `<svg>` (use `icons.css` glyphs), zero raw `#hex` in stylesheets, zero teal, `0px` corners, zero shadows/gradients, full dark-mode + `.a11y-contrast` + mobile responsiveness, and zero user-visible `"Hydrogen"` branding.

---

## 5. Parallel Implementation Plan (3 Waves)

- **Wave 1 (Foundation — Sequential):** `V104__communications_hub_posts_groups_and_digests.sql`, domain models (`CommsModels`), `CommsGroupService`, `CommsPostService`, `CommsResponseService`, `CommsSmartDigestService`, `CommsReachabilityService`, `ParentSquareExportService`, two-way SMS reply hook in `CommsWebhookService`, and `CommsDomainConfig`.
- **Wave 2 (3 Parallel Antigravity Tracks):**
  - **Track A:** Staff Communications Hub (`CommsHubController`, `comms/index.jte`, `comms/compose.jte`, `comms/detail.jte`, `comms/groups.jte`, `comms/group_detail.jte`, `comms/reachability.jte`, `comms-hub.js`, `comms-hub.css`).
  - **Track B:** Family Portal Feed (`/portal/comms`), Zero-Login Magic-Link Responder (`CommsPublicSecurityConfig` `@Order(10)`, `CommsPublicRespondController`, `comms/public_respond.jte`, `portals/comms.jte`), and `RosteringAdminController` ParentSquare CSV Export button + MiStar contact sync preset.
  - **Track C:** Navigation (`ShellNavigation`, `UiShellContext`, `ModuleCatalog` + `ModuleEntitlementFilter` `/comms/respond/**` exemption, `ModularHomeService` Outreach card updates), Showcase Seeder (rich sample posts, RSVP event, volunteer sign-up, poll, custom groups like Varsity Soccer / Band / Bus #14), and Live SQL Server end-to-end tests (`CommsHubLiveSqlTest`).
- **Wave 3 (Cross-Model Reviews & Live Verification):** Parallel read-only security/FERPA/hygiene reviews, fix pass, unified Gradle suite + `:hydrogen-app:bootJar`, deploy to `:8091`, and live smoke test over the tunnel.
