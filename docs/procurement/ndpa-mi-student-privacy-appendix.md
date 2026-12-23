# Hydrogen SIS — NDPA v1/v2 Exhibit E/G & Michigan Student Privacy Appendix

This privacy and data-flow appendix supports district adoption of the **Student Data Privacy Consortium (SDPC) National Data Privacy Agreement (NDPA v1 & v2, Exhibits B/E/G)** and compliance with the **Michigan Student Privacy Act (`MCL 380.1136`)**, **FERPA (`20 U.S.C. 1232g`; `34 CFR Part 99`)**, **PPRA (`20 U.S.C. 1232h`; `34 CFR Part 98`)**, **COPPA (`16 CFR Part 312`)**, **IDEA (`34 CFR Part 300`)**, **Michigan Address Confidentiality Program (`MCL 780.851`)**, **Michigan Juvenile Court Notices (`MCL 712A.28`)**, **USDA Child Nutrition Privacy (`7 CFR 245.6`)**, and **Michigan DTMB General Schedule GS02 (`MCL 399.811`)**.

---

## 1. Statutory & Pledge Alignment Matrix

| Legal / Policy Requirement | Hydrogen SIS Architectural Enforcement |
| --- | --- |
| **FERPA School Official Control (`34 CFR 99.31(a)(1)(i)(B)`)** | District retains 100% ownership and direct control of its isolated SQL Server database. Zero secondary commercial use, zero behavioral profiling, zero targeted advertising, and zero sale of student data. District tracks all third-party integrations in the `V072` Vendor DPA Registry (`dbo.vendor_data_agreements`). |
| **FERPA Legitimate Educational Interest (`34 CFR 99.31(a)(1)`)** | Enforced at both application and SQL view layers via `sis_internal.student_reached_by_enrollment` (`V060`)—staff reach only students inside their assigned school/roster scope. Every student record view is audited via `AccessLogRouteSweep` (`dbo.access_log_entries`). |
| **FERPA Directory Opt-Outs & Disclosures (`34 CFR 99.32`, `99.37`)** | `V061` records per-student directory opt-out flags, custody access restrictions, annual notices, and external disclosures. `V084` automatically records a FERPA disclosure entry on every PESC v1.6.0 / Parchment eTranscript export. |
| **FERPA Inspection, Amendment & Age-18 Rights (`34 CFR 99.5`, `99.10`, `99.20–99.22`)** | `V072` tracks 45-day inspection deadlines with active destruction holds (`destruction_hold_active = 1`), amendment hearings, and permanent Statements of Disagreement. Portals (`V009`) and Digital Forms (`V090`) automatically cut off guardian access on a student's 18th birthday unless the eligible adult student grants explicit revocable consent. |
| **Michigan Student Privacy (`MCL 380.1136`)** | Prohibits selling or unauthorized sharing of student education records; restricts Michigan CEPI XML export (`state_reporting.cepi_xml_export`, `V062`) to `district_admin`; excludes homeless status flags from plaintext `dbo.record_changes` logs (`V062`); enforces small-cell suppression (`n < 10`) on County Hub snapshots, scheduled emails, and OCR CRDC bundles (`V091`). |
| **PPRA Protected Surveys (`20 U.S.C. 1232h`; `34 CFR Part 98`)** | `V072` (`dbo.ppra_activities`, `dbo.student_ppra_consents`) tracks protected instructional/survey categories and affirmative parental opt-in/opt-out consents before participation. |
| **COPPA (`16 CFR Part 312`)** | School-directed educational deployment under district authorization; zero third-party ad networks, zero social tracking pixels, zero external fonts/CDNs, and zero open public student profiles. Public lottery lookup (`/lottery/status`, `V095`) uses opaque lookup codes with zero student PII. |
| **USDA Child Nutrition Confidentiality (`7 CFR 245.6(h)-(k)`)** | `V071` gates sharing of Free/Reduced meal eligibility status behind explicit guardian consent and records all disclosures in an append-only ledger (`dbo.cafeteria_disclosure_log`, `THROW 51033`). Family digests (`V089`) and Athletics eligibility sheets (`V092`) suppress stigma-bearing financial/meal indicators. |

---

## 2. Database-Per-District Isolation & Data Flow Topology

Hydrogen SIS rejects multi-tenant shared-schema row-level security (`sys.security_policies` is verified empty by `db-check`). Every district's student education records reside in a **dedicated SQL Server 2022+ database**:

```text
[District Browser / Portal / K-12 SSO]
        │  TLS 1.3 (Azure WAF_v2 / AWS ALB+WAF / IIS ARR)
        ▼
[hydrogen-app.jar]  (TenantContext ScopedValue bound per Host header)
        ├── Pooled transactional connections ──► District SQL DB (single district only)
        │     • ActorContextConnection sets sis_actor_user_id
        │     • Immutable audit triggers (dbo.record_changes, dbo.access_log_entries)
        │     • AES-256-GCM envelope v2 (hydrogen-dr) encrypts Tier 3A/3B BEFORE INSERT
        │
        └── Unpooled read-only analytics (/data, /reports, Ask AI)
              • EXECUTE AS USER = 'sis_query' WITH NO REVERT
              • DENY SELECT/INSERT/UPDATE/DELETE (229) on ALL dbo.* base tables
              • Ask AI forces SESSION_CONTEXT(N'sis_ai_mode') = 1 -> 0 rows on clinical/health/plans/counseling
```

- **Zero Cross-District Commingling:** In regional service agency (`multi`) mode, `hydrogen_control` stores only district routing metadata and `hydrogen_ops` stores transient sessions/job schedules—never student records.
- **Zero Background Telemetry:** Hydrogen SIS ships zero phone-home analytics, zero crash-reporting agents, and zero external browser CDN/font calls (verified on the docs portal by `docs/verify-docs.mjs` and on the app shell by `UiShellArchitectureTest`).

---

## 3. NDPA Exhibit B / E Data Classification & Compartment Matrix

| Data Tier | Covered Student Data Elements | Storage & Encryption Controls | Who Can Access |
| --- | --- | --- | --- |
| **Tier 1 · Operational & Life-Safety** | Name, grade, schedule, attendance marks, host-school classroom accommodations (`applies_to_host_schools = 1`), Tier 1 life-safety health alerts (`V017`), locker/parking assignments (`V087`), hall pass status (`V085`) | SQL Server TDE + TLS 1.3; `sis_query` DENY on base tables; scoped via `reporting.*` views | Active roster teachers, clerks, registrars, and building admins within assigned school reach |
| **Tier 2 · Education Records** | Transcripts (`V009`), GPA/MMC audits, assessments (`V058`), discipline (`V014`), full IEP/504 plans (`V012`), OLR packets (`V081`), standard cumulative documents (`V082`), digital forms & SHA-256 signatures (`V090`), PBIS/CICO (`V091`), athletics physical clearance dates (`V092`) | SQL Server TDE + TLS 1.3; append-only amendment/signature ledgers; `V082` document blobs encrypted with AES-256-GCM envelope v2 | Authorized registrars, counselors, case managers, and school/district admins with explicit role permissions |
| **Tier 3A · Clinical, Health & Confidential Docs** | Special Ed psychological/clinical notes (`dbo.plan_clinical_notes`), school nurse clinical notes (`dbo.health_clinical_notes`), confidential counseling notes (`V030`), confidential birth/custody/IEP documents (`V082`) | **Application-layer AES-256-GCM envelope v2** (`DistrictEnvelopeCipher`) with AAD bound to `district_slug\|entity_id\|student_id` encrypted in JVM memory before `INSERT`; triggers log SHA-256 of ciphertext only | Explicit per-student/per-plan clinical role or grant (`sped.restricted`, `students.documents_confidential`); **strictly blocked from Ask AI (`sis_ai_mode = 1`), host-campus staff, and Clinic E-Pass desk queues** |
| **Tier 3B · Sealed Legal & Safety Compartments (`V062`)** | Title IX grievance cases (`dbo.title_ix_cases` + `34 CFR 106.45` role-separation trigger `THROW 51031`), behavioral threat assessments (`dbo.threat_assessment_cases`), Michigan juvenile justice notices (`dbo.juvenile_justice_notices`, `MCL 712A.28`), Michigan ACP & shelter actual street addresses (`dbo.households.actual_address_ciphertext`, `MCL 780.851`) | **Application-layer AES-256-GCM envelope v2** (`hydrogen-dr`); isolated permissions (`tier3.title_ix_manage`, `tier3.threat_assessment_manage`, `tier3.juvenile_justice_manage`); `student_stability_liaison` restricted transport access; zero plaintext in backups or `dbo.record_changes` | Named sealed-compartment holders only; invisible to standard teachers, registrars, ungranted admins, and all AI/analytics queries |

---

## 4. Zero-PII & Fail-Closed AI Governance

Districts maintain complete sovereignty over whether any AI capability exists in their deployment:

1. **Physical Separability (`hydrogen-ai-bedrock.jar`):** Neither `hydrogen-web` nor `hydrogen-domain` imports any AI vendor SDK. Districts that prohibit AI omit `hydrogen-ai-bedrock.jar` from deployment: zero AI client classes exist on the JVM classpath, `/ai` renders unavailable, and AI endpoints fail closed with HTTP `503`.
2. **Database-Enforced Zero-Data-Retention (ZDR) Gate:** Even when `hydrogen-ai-bedrock.jar` is installed, SQL Server check constraint `ck_ai_district_settings_zdr_gate` prevents enabling AI unless AWS Bedrock model invocation logging has been actively probed as `mode = none` (`zdr_status = 'verified_none'`) within the past 25 hours in an approved US region (`us-east-1`, `us-east-2`, `us-west-2`). Any logging enablement or probe failure immediately halts AI execution.
3. **Zero Clinical/Health/SpEd Exposure (`sis_ai_mode = 1`):** `AiQueryRunner` runs every AI-assisted query under `ValidationPolicy.DEFAULT` (blocking `restricted.*`) and binds read-only `SESSION_CONTEXT(N'sis_ai_mode') = 1`, which forces `V060` views across `reporting_health.*`, `reporting_plans.*`, `reporting_counseling.*`, and `restricted.*` to return `0` rows—even when the invoking user personally holds clinical permissions.
4. **Deterministic Numeric Citation Verification (`NumericCitationVerifier`, `V093`):** Every numeric literal and percentage emitted in AI commentary is verified deterministically against exact `ReportingRows` cell values and `BigDecimal` aggregates; unverified figures fail closed (`BLOCKED` or redacted `FLAGGED`) and are recorded in `dbo.ai_numeric_verifications`.
5. **Local Deterministic Action Planners:** Both SIS Student Action Center (`V079`) and LMS Student Action Center parse plain-English instructions locally with deterministic rule engines—sending zero student PII to external AI endpoints. In Hydrogen LMS, all 4 AI toggles default to `OFF`.

---

## 5. Retention, Legal Holds & Exit Portability (NDPA Exhibit E)

### 5.1 Statutory Retention & Litigation Holds (`V072`, `V082`)
- **Default Retention Schedules (`dbo.data_retention_policies`):**
  - `ca60_cumulative_record`: **60 years** (Michigan DTMB General Schedule GS02, Item `2.1400A`, `MCL 399.811`).
  - `ai_messages` & `webhook_deliveries`: **90 days**.
  - `visitor_entries`: **365 days**.
- **Legal & Inspection Holds:** Any active `dbo.student_legal_holds` row or open FERPA inspection request (`dbo.ferpa_inspection_requests.destruction_hold_active = 1`) overrides retention disposal and blocks archival/deletion of cumulative records and `V082` imaged documents.

### 5.2 Complete District Exit Portability (Zero Lock-In)
Upon contract termination or district migration, the district receives 100% of its data without proprietary conversion fees:
1. **Full Native Database Export:** Standard AES-256 encrypted SQL Server `.bak` backup of the district's dedicated database (verified with `RESTORE VERIFYONLY ... WITH CHECKSUM` via `HydrogenCliRunner backup-verify`).
2. **Envelope Key Handover:** Transfer of the district's `hydrogen-dr` KEK / Shamir GF(256) split-custody escrow shares (`SplitCustodyEscrow`) so all Tier 3A/3B encrypted records and `V082` imaged documents remain fully readable under district custody.
3. **Open Standards Exports:** OneRoster 1.1/1.2 & Clever 5-file CSV/ZIP (`V080`), PESC High School Transcript XML v1.6.0 (`V084`), Michigan CEPI SY 2026-27 XML (`V083`), Ohio EMIS `.seq` flat files (`V095`), PDF/UA-1 student packets, and standard CSV exports.
4. **Verified Destruction:** In cloud-hosted deployments, dropping the dedicated district SQL database, destroying its per-district Key Vault/KMS KEK, and purging encrypted backups guarantees cryptographic erasure across all retained blocks.

---

## 6. Sub-Processor & Outbound Egress Inventory (NDPA Exhibit G)

Hydrogen SIS initiates **zero** outbound third-party connections by default. Every external integration below is explicitly opt-in, configured and owned by the district administrator, and disabled until credentials are supplied:

| Integration / Sub-Processor Category | Default State | Data Transmitted (Only When District-Enabled) | Safeguards & Controls |
| --- | --- | --- | --- |
| **SQL Server 2022+ / Cloud Host (Azure or AWS)** | District-selected | Full district database (dedicated DB per district) | Private VNet/VPC subnets, no public TCP 1433, TLS 1.3 + `ForceEncryption`, TDE + `hydrogen-dr` AES-256-GCM envelope v2 |
| **AWS Bedrock (`hydrogen-ai-bedrock.jar`)** | **Omitted / OFF** | Non-clinical aggregate/reporting query context only (`sis_ai_mode = 1`) | Separable JAR; US regions only; `ck_ai_district_settings_zdr_gate` requires ZDR `mode=none` verified <= 25h; zero model training |
| **Twilio SMS / Voice (`hydrogen-voice-twilio.jar`)** | **Omitted / OFF** | Guardian phone number + district broadcast/attendance callout text | Separable JAR; HMAC-SHA1 inbound verification; persistent TCPA `STOP` opt-out blocking; district quiet hours |
| **District SMTP Mail Relay** | **OFF** | Transactional OTP sign-in codes, count-only (`n < 10`) report digests, Friday family digests, conference reminders | STARTTLS / SMTPS required; zero student PII in scheduled report emails (`CountOnlyQueryVerifier`) |
| **Stripe Checkout (`V085` / Fees & Meals)** | **OFF** | Hosted checkout session amount, fee/meal reference ID (zero cardholder PAN stored in Hydrogen) | Hosted Stripe Checkout; signed webhook verification; idempotent ledger reconciliation |
| **K-12 Identity Providers (OIDC / SAML 2.0)** | **OFF** | AuthN assertions / `sisIdClaim` for RapidIdentity, ClassLink, Clever, Google Workspace, Entra ID, SAML 2.0 IdPs (`V077`, `V084`) | Tenant-pinned Issuer/District ID; AES-256-GCM sealed SAML SP RSA-2048 keys |
| **State Reporting & Ed-Fi (CEPI / MiDataHub / Ohio EMIS / MCIR)** | **OFF** | Statutory state collections & UIC/Snack-Pack lookups (`V053`, `V070`, `V076`, `V083`, `V095`) | `state_reporting.cepi_xml_export` admin-only RBAC; XXE-hardened parsers; Snack-Pack audited via `@AuditsStudentAccess` |
| **Outbound Rostering, Webhooks & SFTP Feeds** | **OFF** | Scoped OneRoster 1.1/1.2 (`V080`), Clever 5-file CSV, HMAC webhooks, local library/nutrition/bus SFTP feeds (`V071`) | OAuth2 PKCE `S256`; `WebhookUrlGuard` SSRF blocker + `PinnedHttpClient`; SHA-256 host-key pinned MINA SSHD SFTP; tracked in `V072` Vendor DPA Registry |
| **Third-Party Analytics / Ad Trackers / Public CDNs** | **Prohibited** | **None (0 bytes)** | Enforced by strict CSP, `UiShellArchitectureTest`, and `docs/verify-docs.mjs` |

---

## 7. Related Procurement Documents

- [README.md](README.md) — Procurement Readiness Pack index and offline verification commands
- [soc2-type2-control-map.md](soc2-type2-control-map.md) — SOC 2 Type II AICPA Trust Services Criteria control map
- [vpat-2.5-wcag-2.1-aa.md](vpat-2.5-wcag-2.1-aa.md) — VPAT 2.5 (WCAG 2.1 Level A & AA + Section 508 + PDF/UA-1) conformance report
- [../index.html](../index.html) — Offline Hydrogen Documentation Portal
