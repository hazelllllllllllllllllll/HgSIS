# Hydrogen SIS — Feature Catalog

Complete catalog of features currently built and verified in Hydrogen SIS through migration **V095** (**150 shipped features** across **11 functional areas** — **19 / 19 roadmap tracks 100% complete**).

- **Baseline (`V001`–`V079`):** 101 features
- **Roadmap Waves 1–7 + IEP Studio (`V080`–`V095`):** 49 shipped features (Tier 1 100% + Tier 2 100% + Tier 3 100% complete)

---

## Core + Security

| Feature Name | Description |
| --- | --- |
| Multi-District Topology + Campuses | Model districts, campuses, schools, shared program links, and active feature modules. |
| Role-Based Access Control | Manage granular permissions, custom district roles, and per-school staff access scopes. |
| Immutable Change + Access Audit | Record every data edit and sensitive record view in tamper-resistant audit logs. |
| OIDC SSO + MFA Login | Authenticate staff with OIDC providers, TOTP authenticators, OTP codes, and recovery keys. |
| Passkeys + WebAuthn Sign-In | Support passwordless FIDO2 security keys and passkeys with hardware-only admin policies. |
| Privileged MFA Enforcement | Require hardware-bound MFA for district administrators and privileged compliance staff roles. |
| K-12 Identity Provider SSO | Connect RapidIdentity, ClassLink, Clever, Google Workspace, and Entra ID portals. |
| Admin Impersonation Sessions | Let authorized administrators inspect screens as another user with complete audit trails. |
| Privacy Firewall + Egress Guard | Enforce enrollment-based student reach, zero-row AI blocks, and append-only audit triggers. |
| FERPA Disclosures + Directory Opt-Outs | Track disclosure logs, directory opt-outs, custody flags, and annual privacy notices. |
| FERPA Rights, PPRA + Legal Holds | Manage record inspections, amendments, PPRA consents, retention schedules, legal holds, and DPAs. |
| Safe Addresses + Sealed Compartments | Protect ACP safe addresses and isolate Title IX, threat, and juvenile records. |
| Privacy Blur Mode | Mask student names and sensitive details on screen during shoulder-surfing desk work. |
| SAML 2.0 Service Provider (SSO) | Authenticate staff and students via multi-tenant SAML 2.0 IdPs with sealed RSA-2048 SP keystores and metadata XML. |

## Students + Enrollment

| Feature Name | Description |
| --- | --- |
| Student + Guardian Directory | Manage student demographics, households, guardians, custody relationships, and emergency contacts. |
| Unified Search + Quick Jump | Search students, staff, and pages instantly with keyboard-driven quick-jump navigation. |
| Student Action Center + Groups | Run bulk staff workflows across saved static and dynamic student groups. |
| Pre-Enrollment + Online Registration | Collect new-student registration packets, guardian records, and enrollment document checklists. |
| Identity Verification + Missing Child Flags | Verify student birth identity documents and alert staff on missing-child record requests. |
| Year-End Rollover + Records Transfer | Promote students via feeder rules and track incoming and outgoing CA-60 transfers. |
| Duplicate Student Merge | Merge duplicate student records safely with full relational history and audit logs. |
| Student Photos + PSPA Batch Import | Store student portraits and import yearbook photo batches in standard PSPA format. |
| Staff Directory + REP Credentials | Track staff profiles, educator certificates, endorsements, and state REP teaching assignments. |
| District Onboarding + Legacy Imports | Guide new district setup with mapping profiles, staged CSV imports, and error queues. |

## Scheduling + Attendance

| Feature Name | Description |
| --- | --- |
| School Calendar + Bell Schedules | Configure school years, terms, instructional days, rotation cycles, and bell periods. |
| Course Catalog + Section Rostering | Build courses, sections, co-teachers, campus travel buffers, and student schedules. |
| Master Schedule Scenario Builder | Plan multi-scenario master schedules from student course requests and section placements. |
| Course Request Collection | Open grade-level course request periods and review student elective selections. |
| Teacher + Clerk Attendance | Track period and daily attendance with clerk locks, excuses, and daily rollups. |
| Bulk Attendance Entry | Apply attendance codes in bulk for field trips, assemblies, and multi-day absences. |
| Truancy Policies + Escalation Notices | Monitor absence thresholds automatically and generate tiered guardian truancy notifications. |
| Interactive Seating Charts | Arrange drag-and-drop classroom seating maps linked directly to teacher roll call. |
| Section 21f Virtual Courses | Manage virtual course requests and log required weekly two-way teacher interactions. |
| Substitute Console + Coverage Desk | Issue temporary substitute day passes, digital lesson binders, and period coverage notes. |

## Gradebook + Academics

| Feature Name | Description |
| --- | --- |
| Traditional Gradebook + Term Marks | Score weighted assignments, store comment banks, and post finalized grading-period marks. |
| Gradebook Power Tools + Late Policies | Automate late deductions, curve scores, batch-fill columns, and attach assignment files. |
| Standards-Based Gradebook | Align K-5 standards frameworks, score evidence rubrics, and roll up domain proficiency. |
| Report Cards + Honor Roll | Generate customizable report card runs, honor roll lists, print packets, and view receipts. |
| Official Transcripts + Amendments | Calculate weighted GPAs, apply retake policies, track audited edits, and render PDFs. |
| Graduation Audit + MMC Tracking | Audit student credits against state graduation and personal finance curriculum rules. |
| CTE Segments + Dual Enrollment | Track 12-segment CTE completers, dual-enrollment credit designations, and tuition caps. |
| Longitudinal Assessments + Dyslexia Screening | Import state and local test history and flag dyslexia screeners with subskill scores. |
| Per-School LMS Tracks | Enable or customize LMS workspaces and display track labels per school building. |

## Family + Student Portals

| Feature Name | Description |
| --- | --- |
| Family Portal + Guardian Invitations | Let parents view grades, attendance, schedules, report cards, and submit residency updates. |
| Student Portal + Account Onboarding | Provision student accounts for viewing schedules, assignments, transcripts, and FERPA waivers. |
| Special Education Parent Portal | Share IEP documents, goal progress reports, and collect electronic parental consent signatures. |
| Multi-Channel Outreach + Broadcasts | Send SMS, voice, and email broadcasts with attendance callouts and quiet-hours guards. |
| Twilio Voice Relay + SMS Opt-Outs | Deliver automated voice calls, enforce STOP/HELP opt-outs, and monitor provider health. |
| TCPA Inbound Review Queue | Quarantine ambiguous inbound text replies for staff review before resuming messaging. |
| Mobile App REST API | Serve secure mobile API endpoints for family and student schedules, grades, and attendance. |

## Special Education + Counseling

| Feature Name | Description |
| --- | --- |
| IEP + 504 Support Plans | Author IEPs and 504 plans with goals, benchmarks, accommodations, and team rosters. |
| SPED Referrals, Evaluations + PWN | Track referral timelines, multidisciplinary evaluations, prior written notices, and procedural safeguards. |
| Service Delivery + Goal Progress | Log related-service minutes, quarterly goal progress reports, and teacher accommodation receipts. |
| Behavior Plans, MDR + Seclusion/Restraint | Document BIPs, manifestation reviews, emergency plans, and statutory seclusion/restraint reports. |
| School-Based Medicaid Claiming | Collect Medicaid billing consents and generate auditable service claim batches for reimbursement. |
| English Learner + WIDA Tracking | Record EL profiles, WIDA proficiency history, and four-year former-EL monitoring reviews. |
| McKinney-Vento + Stability Disputes | Manage homeless and foster intake referrals, best-interest determinations, and dispute notices. |
| Title I, At-Risk + Special Programs | Track student participation across Title I, Section 31a At-Risk, gifted, and categorical programs. |
| Counseling Caseloads + EDP Planning | Assign counselor caseloads, Educational Development Plans, personal curriculum overrides, and milestones. |
| Early Warning + MTSS Interventions | Flag at-risk students via attendance/grade rules and track MTSS plans with RBG3 IRIP sign-offs. |
| Confidential Clinical Notes Compartments | Restrict counseling and clinical notes behind explicit per-student staff access grants. |

## Health + Safety

| Feature Name | Description |
| --- | --- |
| School Health Clinic + Visits | Log nurse clinic visits, treatments, health alerts, and vision, hearing, and dental screenings. |
| Medication Orders + MAR Tracking | Manage medication orders, controlled inventory counts, and daily administration records. |
| Immunizations + MCIR Registry Sync | Track vaccine doses, compliance waivers, and batch Michigan immunization registry exchanges. |
| Emergency Stock Epinephrine + Responders | Monitor stock auto-injector inventory, emergency administrations, and certified school responders. |
| Discipline Incidents + Behavior Actions | Record conduct incidents, student participants, restorative or disciplinary actions, and notices. |
| Visitor Sign-In + Watchlist Screening | Check in building visitors against local watchlists and print temporary visitor badges. |
| Front-Desk Student Sign-In/Out | Log late arrivals and early guardian student pickups with verified release records. |

## Operations + Finance

| Feature Name | Description |
| --- | --- |
| Cafeteria POS + Meal Accounts | Run lunchroom point-of-sale shifts, menu cycles, dietary alerts, and student meal balances. |
| Free/Reduced Eligibility + USDA Claims | Process meal applications, direct certification batches, verification cases, and monthly claims. |
| USDA Nutrition Privacy Consents | Gate free/reduced meal status sharing behind signed guardian disclosure consents and logs. |
| Student Fees + Online Payments | Manage fee catalogs, student obligations, cash drawers, payment gateways, receipts, and GL exports. |
| Athletic Fees + Waiver Management | Track athletic seasons, pay-to-participate rosters, fee waiver entitlements, and approval requests. |
| Transportation Routes + Bus Assignments | Maintain bus routes, stops, driver rosters, transport profiles, and confidential arrangements. |
| Daily Dismissal + Ridership Scans | Handle daily pickup exceptions, SFTP contractor syncs, and live bus ridership webhooks. |
| 1:1 Chromebooks + Asset Tracking | Assign student devices, record custody events, run collection sessions, and assess damage. |
| Device Repair Tickets + Inventory Sync | Manage Chromebook repair queues, family agreements, and automated external asset sync batches. |

## Michigan + Multi-State Reporting

| Feature Name | Description |
| --- | --- |
| CEPI State Reporting Workbench | Build, validate, and export Michigan MSDS, TSDL, REP, and CTEIS XML collections. |
| EEM Entity + UIC Resolution | Sync Educational Entity Master codes and resolve student Unique Identification Code conflicts. |
| Section 25e Pupil Transfer Claims | File mid-year Section 25e FTE transfer claims with 30-day submission validation. |
| Count Day Audit + Teacher Attestations | Run Fall/Spring count-day FTE audits with teacher attestations and printable audit binders. |
| 45-Day Proration + Calendar Floors | Calculate section-level 45-day FTE proration and verify statutory instructional hour minimums. |
| Ohio EMIS Compliance Pack | Validate Ohio student fields, attendance thresholds, EMIS ADM counts, and graduation audits. |
| Consortium + ISD Provisioning Console | Manage multi-district ISD blueprints, shared program links, and automated district provisioning. |
| County Analytics Hub + Small-Cell Suppression | Publish signed district metrics to a county hub with automatic small-cell privacy suppression. |
| SY 2026-27 Full CEPI XSD Suite | XXE-hardened SY 2026-27 XSD validation across all 7 CEPI XML families and consolidated MSDS writers. |
| CEPI Early Roster + GAD Cohorts | Generate Early Roster XML and manage verified 4-, 5-, and 6-year Graduation and Dropout cohorts. |
| Request-for-UIC XML Batch Engine | Export CEPI Request-for-UIC XML batches and import XXE-locked responses with duplicate conflict tracking. |
| Form DS-4061 + Worksheets A & B | Compute 4-decimal Gen-Ed and SpEd Count Day FTE worksheets with certification and printable PDF/CSV packets. |

## Integrations + Rostering

| Feature Name | Description |
| --- | --- |
| Integration Hub + Health Monitor | Configure external connectors, school scopes, honest sync status logs, and attention queues. |
| OneRoster 1.1/1.2 Outbound API | Expose OAuth2 OneRoster REST endpoints and writable gradebook line-item syncing. |
| Clever 5-File + OneRoster CSV Export | Generate audited Clever 5-file and OneRoster 1.1/1.2 ZIP rostering bundles. |
| Scheduled Integration Sync Worker | Execute recurring background rostering exports and external connector sync jobs automatically. |
| MiDataHub + Ed-Fi ODS Publishing | Publish district data to Michigan MiDataHub Ed-Fi ODS and import snackpack data. |
| LMS Federation + Canvas Grade Passback | Launch federated Canvas and LMS courses via SSO and sync assignment grades automatically. |
| District OAuth2 + Public REST API | Issue PKCE OAuth2 tokens for scoped third-party integrations against the v1 REST API. |
| Signed Outbound Webhooks | Deliver HMAC-signed real-time event webhooks with SSRF egress checks and retry backoff. |
| Local Feeds + SFTP Host Pinning | Export library, nutrition, and visitor CSV feeds with pinned SFTP host-key verification. |
| Bootable County Hub + Pinned SFTP | Run the standalone county analytics hub container and transfer district feeds over SHA-256 pinned MINA SSHD SFTP. |

## Data, AI + Platform

| Feature Name | Description |
| --- | --- |
| Read-Only SQL Data Workspace | Run allowlisted read-only T-SQL queries over reporting views with saved query libraries. |
| Custom Reports + Scheduled Emails | Build reusable district reports and deliver scheduled CSV or PDF emails automatically. |
| District Custom Fields | Define typed custom fields on student and school records without database schema changes. |
| AI Assistant + Bedrock ZDR Guard | Answer staff questions via AWS Bedrock with zero-data-retention gates, budgets, and SQL provenance. |
| Print Studio + PDF Document Packs | Design mail-merge templates and render transcripts, CA-60 packets, badges, labels, and IEPs. |
| Encrypted Backups + DR Rehearsals | Schedule AES-256 backups, offsite immutable syncs, RPO/RTO checks, and Shamir key escrow. |
| District Settings + Branding | Configure district identity, logos, colors, entity codes, and per-school active status. |
| District Terminology Overrides | Customize local K-12 labels for buildings, terms, IDs, and homerooms without code changes. |
| Personalized Shell + Live Home Tiles | Pin favorite screens and arrange live KPI metric tiles on staff home dashboards. |
| Real-Time SSE Event Stream | Push live UI updates for attendance, dismissal, and job progress over server-sent events. |
| First-Run Setup + Cutover CLI | Initialize fresh servers via setup wizard, plan legacy cutovers, and simulate transcripts offline. |
| Async Rollover + Live SMTP + ZDR Probe | Execute background year-end rollover jobs, live SMTP report deliveries, and AWS SigV4 Bedrock ZDR health probes. |
| PESC eTranscript XML + Parchment | Generate PESC High School Transcript XML v1.6.0 and Parchment ZIP bundles with automatic FERPA disclosure logging. |
| Digital Hall Pass + Occupancy Caps | Issue timed hall passes with transactional room occupancy limits, silent encounter guards, and instant campus freeze. |
| Clinic E-Pass Handoff Queue | Send students to the health room with live expected-arrivals queues while strictly isolating Tier-3 clinical notes. |
| Student Portal Self-Service Hall Pass | Let students request allowed self-service passes with live timers while enforcing campus freeze and silent guard rules. |
| Stripe Checkout Gateway (Fees + Meals) | Accept hosted Stripe Checkout fee and cafeteria payments with signed webhooks and idempotent ledger reconciliation. |
| DB SMS Opt-Out + Twilio Relay | Enforce persistent TCPA SMS opt-outs across nodes and stream multilingual Twilio ConversationRelay voice bridges. |
| Parent-Teacher Conference Scheduler | Book sibling conflict-free conferences with teacher slot builders, EL interpreter queues, reminders, and .ics export. |
| School Lockers + Mass Assignment | Assign building lockers by grade or homeroom, rotate combinations with history, and surface combos in portals. |
| Student Parking Permits + Lot Caps | Enforce lot capacities, search plates, assess optional parking fees, and display permits on student profiles. |
| Principal Morning Briefing | Review 8:30 AM unsubmitted roll-calls with 1-click nudges, sub gaps, chronic movers, and clinic/behavior spikes. |
| Elementary AM/PM Roll-Call + Lunch | Capture K-5 AM/PM homeroom attendance beside 1-click Hot, Cold, Sack, Milk, and Home lunch counts. |
| Kitchen Lunch Count Rollup | Aggregate live classroom meal counts, room submission timestamps, and absent exclusions synced to Cafeteria. |
| Split-Screen IEP / 504 Writing Studio | Write IEPs and 504 plans live beside a synced document preview, student context, and Meeting Mode screen-share. |
| Expanded IEP/504 PDF + SpEd Desk Polish | Mirror all Studio sections in downloaded PDFs with grouped Special Programs nav, human labels, and student pickers. |
| Two-Way Teacher-Family Messaging | Run threaded teacher-guardian conversations with own-class reach, custody/Age-18 guards, quiet hours, and ZDR translation. |
| Automated Weekly Family Digests | Deliver Friday multilingual digests of grades, missing work, attendance, and stigma-free balances via background worker. |
| Digital Forms + Field-Trip Slips | Author multilingual handbook, AUP, and field-trip forms with completion trackers, V028 fee links, and 1-click reminders. |
| Portal E-Signatures + Signed PDFs | Capture immutable SHA-256 portal signatures with Age-18 gating and zero-egress individual and batch PDF archives. |
| PBIS 1-Tap Points + School Store | Award positive behavior points in 1 tap on an append-only ledger with atomic school store reward redemptions. |
| CICO Tracker + PBIS Equity Ratios | Score daily Check-In/Check-Out point sheets linked to MTSS plans and monitor subgroup PBIS vs. discipline ratios. |
| Biennial Federal CRDC Report Pack | Cross-tabulate 5 OCR CRDC modules with primary and secondary small-cell suppression and deterministic SHA-256 CSV ZIPs. |
| Athletics + MHSAA Eligibility | Manage teams, April-15 physical clearances, weekly automated 66% credit/GPA audits, and stigma-free coach eligibility sheets. |
| Bulk Fee + Lunch Balance Rollover | Dry-run and atomically roll forward isolated Fund 11/29 fees and Fund 25 cafeteria balances with graduating closeout queues. |
| Master Schedule Grid + Auto-Solver | Edit Teacher/Room x Period schedule boards with lock pins, live collision badges, and algorithmic seat-load smoothing. |
| Flex / WIN Intervention Blocks | Create rotating Flex/WIN enrichment and intervention offerings with counselor mandates and fast 1-tap attendance. |
| Non-SQL Visual Report Builder | Build scoped reports over allowlisted reporting views with deterministic fail-closed AI numeric citation verification. |
| Transfer IEP Intake Draft Parser | Extract incoming PDF IEP records into staged drafts with a mandatory human-attested review gate into IEP Studio. |
| Arabic/Bengali PDF Shaping + PDF/UA | Render OpenType RTL Arabic and Bengali PDFs using bundled OFL Noto fonts and ISO 14289-1 PDF/UA-1 accessibility tags. |
| Historical SIS Migration ETLs | Stage, dry-run validate, commit, and deterministically roll back 10 historical attendance, transcript, discipline, health, assessment, and SPED domains. |
| Offline Cutover Preflight CLI | Validate legacy SIS CSV exports offline with SHA-256 digests, PII-free findings, and automated CI exit codes. |
| Charter + Choice Lottery Engine | Run commit-reveal SHA-256 lotteries with immutable hash-chained audit logs, priority tiers, automated waitlist expiry, and Pre-Enrollment handoff. |
| Public Anonymized Waitlist Lookup | Let families check lottery offer status and waitlist position via opaque lookup codes with zero PII exposure and IP rate limiting. |
| Ohio EMIS ADM/FTE + 7 Flat Files | Calculate Ohio EMIS ADM/FTE with split-enrollment caps and export all 7 ODEW fixed-width flat-file collections alongside a multi-state SPI harness. |
| Multi-AZ Cloud HA IaC Blueprints | Deploy role-split Hydrogen SIS on Azure Bicep, Azure Terraform, and AWS Terraform with private SQL, WAF, TLS 1.3, and HSM/KMS KEKs. |
| Online DBA CLI + Procurement Pack | Run 6 pre-boot DBA health, migration, backup, KEK, tenant, and index CLI checks alongside VPAT 2.5, SOC 2 Type II, and NDPA privacy packs. |
