# Hydrogen SIS — District Procurement, Security & Privacy Readiness Pack

This directory contains the offline, RFP-ready compliance and assurance documentation bundle for **Hydrogen SIS** (`V001`–`V095`) and **Hydrogen LMS** (Unified Suite & Standalone). Every claim maps directly to verifiable source modules, SQL Server migrations, automated test suites, and local verification scripts in this repository.

## Bundle Contents

| Document | Audience | Standards & Frameworks Covered |
| --- | --- | --- |
| [vpat-2.5-wcag-2.1-aa.md](vpat-2.5-wcag-2.1-aa.md) | Accessibility Reviewers, Special Ed Directors, District Procurement | VPAT 2.5 (WCAG 2.1 Level A & AA, Revised Section 508 Chapters 3/5/6, PDF/UA-1 ISO 14289-1) |
| [soc2-type2-control-map.md](soc2-type2-control-map.md) | District IT Directors, CISOs, External Auditors, Cyber Insurers | AICPA Trust Services Criteria (`CC6`–`CC8`, `A1`, `C1`, `PI1`, `P1`–`P8`) |
| [ndpa-mi-student-privacy-appendix.md](ndpa-mi-student-privacy-appendix.md) | Legal Counsel, Privacy Leads, Regional Service Agencies (ISDs/ESAs) | NDPA v1/v2 Exhibit E & G, Michigan Student Privacy Pledge (`MCL 380.1136`), FERPA (`34 CFR Part 99`), PPRA (`34 CFR Part 98`), COPPA (`16 CFR Part 312`) |

For full operator, registrar, teacher, and DBA documentation, open the offline documentation portal at [../index.html](../index.html) or see [../README.md](../README.md).

## Offline Verification Commands

District IT teams and third-party auditors can verify documentation integrity, accessibility contrast, infrastructure security posture, database isolation, and backup/DR readiness directly from a cloned release package with zero cloud credentials required for offline checks:

```sh
# 1. Docs portal offline integrity, anchors, WCAG 2.1 AA contrast, local links & copy hygiene
node docs/verify-docs.mjs
node --check docs/docs.js

# 2. Multi-AZ Cloud HA IaC security posture (Azure Bicep, Azure Terraform, AWS Terraform)
#    Verifies TLS 1.3 minimum policies, WAF enabled, private DB subnets, role-split envs, zero hardcoded secrets
node deploy/cloud/validate-iac.mjs

# 3. Live SQL Server isolation proof (verifies SQL errors 229, 916, 15664, 15517, 15196 on sis_query)
sqlcmd -S <sql-host> -d <district-db> -U <db-owner> -b -i conformance/sql/sis_query_isolation_checks.sql

# 4. Online DBA & Operations CLI (runs prior to Spring/Tomcat boot; refuses raw password flags)
java -jar hydrogen-app.jar db-check --url "<jdbc-url>" --user <user> --password-env HYDROGEN_DB_PASS --json
java -jar hydrogen-app.jar db-migrate-status --url "<jdbc-url>" --user <user> --password-env HYDROGEN_DB_PASS --json
java -jar hydrogen-app.jar backup-verify --url "<jdbc-url>" --user <user> --password-env HYDROGEN_DB_PASS --json
java -jar hydrogen-app.jar kek-rotate-plan --url "<jdbc-url>" --user <user> --password-env HYDROGEN_DB_PASS --json
java -jar hydrogen-app.jar tenant-health --mode multi --url "<control-url>" --user <user> --password-env HYDROGEN_DB_PASS --json
java -jar hydrogen-app.jar index-fragmentation-report --url "<jdbc-url>" --user <user> --password-env HYDROGEN_DB_PASS --json

# 5. Offline zero-database CLI (SQL allowlist lint, plugin signatures, historical cutover preflight)
hydrogen-cli lint-sql --file query.sql --json
hydrogen-cli verify-plugins --dir ./plugins --sha256 <expected-hex> --json
hydrogen-cli preflight-historical --domain TRANSCRIPT_HISTORY --file transcripts.csv --json
```

## Release Baseline Covered

- **Schema Baseline:** District migrations `V001` through `V095` (SQL Server 2022+, RCSI + snapshot isolation enforced).
- **Security & Compliance Waves:** `V059`–`V073` (FERPA/PPRA/retention/DPA registry, Tier 3B sealed compartments, AAL3 hardware MFA, encrypted DR, Michigan CEPI & statutory protections), `V074`–`V079` (Unified Suite, MiDataHub Ed-Fi v7.x, K-12 SSO, Student Action Center), and `V080`–`V095` (OneRoster/Clever outbound rostering, public OLR, AES-256-GCM document imaging, CEPI SY 2026-27 XSDs/UIC/GAD/Form DS-4061, multi-tenant SAML 2.0 SP & PESC eTranscripts, Digital Hall Pass & Clinic E-Pass, Conferences, Lockers/Parking, Morning Briefing & AM/PM Lunch, Two-Way Family Messaging & Friday Digests, Digital Forms & SHA-256 E-Signatures, PBIS/CICO & Biennial OCR CRDC, Athletics/MHSAA & Financial Rollover, Master Schedule Grid/Flex-WIN/Visual Report Builder/`NumericCitationVerifier`/Split-Screen IEP Studio/Arabic & Bengali PDF/UA-1, Historical SIS Migration ETLs, Ohio EMIS Completion & Cryptographic Charter Lottery).
- **Cloud HA Infrastructure Templates:** Multi-AZ Azure Bicep, Azure Terraform, and AWS Terraform modules in `deploy/cloud/`.
