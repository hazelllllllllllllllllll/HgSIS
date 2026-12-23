# Multi-State Compliance Pack Playbook

This playbook is the turnkey engineering reference for adding new state compliance packs—such as **Illinois (`IL`, ISBE)**, **Indiana (`IN`, IDOE)**, **Texas (`TX`, TEA PEIMS)**, and **California (`CA`, CDE CALPADS)**—to Hydrogen SIS using the pure-JVM `hydrogen-spi` plugin boundary.

---

## 1. Architecture & Isolation Invariants

Every state compliance pack is a standalone Gradle module (`hydrogen-state-<xx>`) that compiles **strictly against `:hydrogen-spi`** and the standard JDK.

- **Pure computation only:** State packs receive immutable SPI DTOs and return immutable SPI DTOs. They never hold a `DataSource`, Spring bean, HTTP client, filesystem handle, or process launcher. This guarantees a drop-in state plugin can never bypass `StudentScope`, `sis_query`, or `@AuditsStudentAccess`.
- **Year-versioned `PackKey`:** Each school year has its own `StateCompliancePack` subclass keyed by `PackKey(stateCode, schoolYearStart)` (for example, `PackKey("IL", 2026)` for SY 2026–27). Earlier years stay loaded side-by-side so historical audits and amended state submissions execute under the exact statutory rules in force for that year.
- **Exact decimal arithmetic:** All credit, FTE, ADM/ADA, and hour calculations MUST use `java.math.BigDecimal` with explicit `RoundingMode` (typically `HALF_UP` at statutory scale). Primitive `float` and `double` fields, parameters, return types, constants, arrays, and opcodes are strictly forbidden and enforced by bytecode scanning.
- **Zero-PII diagnostics:** Validation messages and exception messages may reference record IDs, field names, and stable error codes, but MUST NEVER echo student names, dates of birth, state student IDs, or raw user-entered text.

---

## 2. Step-by-Step Module Scaffolding

### 2.1 Register the Gradle module

Add the new module to `settings.gradle.kts`:

```kotlin
include("hydrogen-state-il")
```

### 2.2 Author `hydrogen-state-<xx>/build.gradle.kts`

Keep `dependencies` strictly limited to `api(project(":hydrogen-spi"))` in main sources. Configure `tasks.jar` with manifest metadata consumed by `ComponentManifestInspector` and **never** emit a `Class-Path` manifest attribute (which `SignedPluginLoader` rejects fail-closed).

```kotlin
dependencies {
    api(project(":hydrogen-spi"))

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("tools.jackson.core:jackson-databind")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to "hydrogen-state-il",
            "Implementation-Version" to project.version.toString(),
            "Git-Commit" to (System.getenv("GIT_COMMIT") ?: "dev"),
            "Build-Timestamp" to (System.getenv("BUILD_TIMESTAMP") ?: "1970-01-01T00:00:00Z"),
        )
    }
}

tasks.test {
    dependsOn(tasks.jar)
    val vectors = rootProject.layout.projectDirectory.dir("conformance/vectors")
    inputs.dir(vectors).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("hydrogen.vectors.dir", vectors.asFile.absolutePath)
    systemProperty("hydrogen.il.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
}
```

### 2.3 Register `META-INF/services/org.hydrogen.spi.StateCompliancePack`

Place one fully qualified class name per school-year pack in:

```text
hydrogen-state-<xx>/src/main/resources/META-INF/services/org.hydrogen.spi.StateCompliancePack
```

Example for Illinois (`IL`):

```text
org.hydrogen.state.il.Illinois2025StateCompliancePack
org.hydrogen.state.il.Illinois2026StateCompliancePack
```

### 2.4 Implement the Base Pack and Year Subclasses

Create an abstract state base class implementing `org.hydrogen.spi.StateCompliancePack`:

```java
package org.hydrogen.state.il;

import java.util.Optional;
import org.hydrogen.spi.CountDayAuditor;
import org.hydrogen.spi.GraduationAuditor;
import org.hydrogen.spi.StateCompliancePack;
import org.hydrogen.spi.StudentFieldValidator;
import org.hydrogen.spi.reporting.StateReportingPack;

public abstract class IllinoisStateCompliancePack implements StateCompliancePack {

    private final int schoolYearStart;
    private final CountDayAuditor countDayAuditor;
    private final GraduationAuditor graduationAuditor;
    private final StudentFieldValidator studentFieldValidator;
    private final StateReportingPack reportingPack;

    protected IllinoisStateCompliancePack(int schoolYearStart) {
        this.schoolYearStart = schoolYearStart;
        this.countDayAuditor = new IllinoisEbfMembershipAuditor();
        this.graduationAuditor = new IllinoisGraduationAuditor(schoolYearStart);
        this.studentFieldValidator = new IllinoisStudentFieldValidator();
        this.reportingPack = new IllinoisIsbeReportingPack();
    }

    @Override public final String stateCode() { return "IL"; }
    @Override public final int schoolYearStart() { return schoolYearStart; }
    @Override public final String stateStudentIdLabel() { return "SID"; }
    @Override public final CountDayAuditor countDayAuditor() { return countDayAuditor; }
    @Override public final GraduationAuditor graduationAuditor() { return graduationAuditor; }
    @Override public final StudentFieldValidator studentFieldValidator() { return studentFieldValidator; }
    @Override public final Optional<StateReportingPack> reportingPack() { return Optional.of(reportingPack); }
}
```

Each concrete year subclass has a public no-arg constructor required by `ServiceLoader`:

```java
package org.hydrogen.state.il;

public final class Illinois2026StateCompliancePack extends IllinoisStateCompliancePack {
    public Illinois2026StateCompliancePack() {
        super(2026);
    }
}
```

Optional domain SPI hooks on `StateCompliancePack` (`immunizationPack()`, `standardsPack()`, `transportationPack()`, `childNutritionPack()`, `counselingPack()`, `specialProgramsPack()`) default to `Optional.empty()` and can be added incrementally as state statutory packs mature.

---

## 3. `SignedPluginLoader` Signing & Manifest Rules

Production deployments load external state packs through `org.hydrogen.spi.SignedPluginLoader`, which verifies every JAR **fail-closed before any class is loaded**:

1. **Private copy (anti-TOCTOU):** The loader copies the JAR to a private temp directory and verifies/opens that copy so replacing the file on disk after verification cannot inject tampered bytes.
2. **Manifest rules:**
   - Include `Manifest-Version: 1.0`, `Implementation-Title`, `Implementation-Version`, `Git-Commit`, and `Build-Timestamp` so `ComponentManifestInspector` can record provenance.
   - **NEVER** include a `Class-Path` manifest header; `SignedPluginLoader` refuses any JAR declaring `Class-Path` with `PluginSecurityException.Reason.TAMPERED`.
3. **Complete JAR signing (Ed25519 / RSA X.509 via `jarsigner`):**
   - Every non-signature entry in the JAR (`.class` files, `META-INF/services/*`, resources) must be covered by a valid signature. Appending an unsigned entry after signing triggers `Reason.UNSIGNED`.
   - At least one single trusted signer must cover **every** entry in the JAR (preventing spliced multi-signer archives).
   - Signing certificates may use Ed25519 (`-keyalg Ed25519`) or RSA-2048/4096 (`-keyalg RSA -keysize 2048`) X.509 certificates stored in a PKCS#12 keystore and applied with `jarsigner`.
   - Signer certificates must be currently valid against `PluginTrust.clock()` (`Reason.EXPIRED_CERTIFICATE` otherwise).
4. **Trust anchors (`PluginTrust`):**
   - Pin either the release leaf certificate or a trusted issuing CA certificate (`trustCertificate` / `trustStore` with full PKIX path validation) and/or a 64-hex-char whole-JAR SHA-256 allowlist (`allowSha256`).
   - When both trusted certificates and a SHA-256 allowlist are configured, `SignedPluginLoader` enforces **AND** (both must pass).
   - A SHA-256 allowlist never rescues an unsigned, tampered, or expired JAR.

Example release signing commands (Ed25519):

```bash
keytool -genkeypair -alias hydrogen-release -keyalg Ed25519 \
  -dname "CN=Hydrogen Release Signing, O=Hydrogen SIS" \
  -validity 365 -keystore release.p12 -storetype PKCS12

jarsigner -keystore release.p12 \
  -signedjar hydrogen-state-il-signed.jar \
  hydrogen-state-il.jar hydrogen-release
```

---

## 4. Pure-JDK & Zero-Floating-Point Bytecode Rules

Every state compliance pack must pass `StatePackBytecodeGuard` (implemented with the standard JDK `java.lang.classfile` API):

1. **Zero `float` / `double` bytecode:**
   - No `float` or `double` fields (`F` / `D` descriptors).
   - No method parameter or return types containing primitive `float` or `double`.
   - No floating-point opcodes (`FADD`, `DADD`, `FMUL`, `DMUL`, `F2I`, `I2D`, `DCONST_*`, `FLOAD`, `DSTORE`, etc.), float/double constant loads (`BigDecimal.valueOf(0.5)` is forbidden—use `new BigDecimal("0.5")`), or `new float[]` / `new double[]`.
2. **Zero forbidden package or class references:**
   - Forbidden infrastructure/I/O packages: `org.springframework..`, `java.sql..`, `javax.sql..`, `java.net..`, `java.nio.file..`, `java.lang.reflect..`, `jakarta.servlet..`, `javax.servlet..`, `jakarta.persistence..`, `javax.persistence..`, `org.hibernate..`, `com.fasterxml..`, `tools.jackson..`.
   - Forbidden process/runtime escapes: `java.lang.ProcessBuilder`, `java.lang.Runtime`.
   - Forbidden host/peer modules: `org.hydrogen.db..`, `org.hydrogen.domain..`, `org.hydrogen.web..`, `org.hydrogen.app..`, and other state pack packages (`org.hydrogen.state.<other>..`).
3. **Hostile-input `BigDecimal` guards:**
   - Always bound `unscaledValue().bitLength()` (e.g., `<= 67`), `precision()` (`<= 20`), and decimal exponent `((long) precision() - scale() - 1L)` before arithmetic so crafted inputs like `1E+50000000` or `10E+2147483647` fail closed immediately without allocating unbounded memory.

---

## 5. `StateReportingPack` Contract

When implementing `org.hydrogen.spi.reporting.StateReportingPack`:

- **`supportedCollections()`:** Return an immutable, deterministically ordered list of `CollectionSpec(collectionCode, label, mediaType, fileExtension)`. Prefix every collection code with the lowercase state postal code (for example, `mi_msds_*`, `oh_emis_*`, `il_isbe_*`, `in_idoe_*`, `tx_peims_*`, `ca_calpads_*`) so collections from multiple states never collide.
- **`evaluateCountDay(header, students)`:** Return one `CountDayEligibilityResult` per input record using `BigDecimal` with statutory scale and `RoundingMode.HALF_UP`. Enforce date-range validity, active overlap on the funding date, percent-of-time bounds (`0.00 < FTE <= 1.00`), and per-student split-enrollment FTE cap (`<= 1.0000`).
- **`generateCollection(collectionCode, header, students, courseLinks, spedDetailsByStudentId)`:**
  - Throw `IllegalArgumentException` on null or unsupported `collectionCode` (fail-closed).
  - Run full structural, format, and cross-record referential-integrity validation before formatting output.
  - When any `ERROR` diagnostic is present, return `content = new byte[0]` and `recordCount = 0` alongside the zero-PII diagnostics list.
  - Strip CR, LF, NUL, and ISO control characters from every field before serializing fixed-width, CSV, XML, or JSON outputs so user text can never inject record delimiters.
  - Sort output records deterministically (for example, by state student ID, building code, entry date, SIS ID, student ID) so shuffled input lists always emit byte-for-byte identical output.

---

## 6. Golden Vector Suite (`conformance/vectors/`)

Every state pack must ship a language-agnostic golden vector JSON file under `conformance/vectors/<state>-<domain>.json` (following `ohio-graduation.json`, `ohio-emis.json`, and `pam-count-day.json`):

- **`schema` & `oracle`:** Name the versioned vector schema and cite the exact state statute, manual section, or handbook revision from which each expected value was hand-derived.
- **`conventions`:** Document exact decimal string matching (both value and scale), date format (`YYYY-MM-DD`), error assertions, and provenance tags (`derived`, `adversarial`).
- **Required vector categories:**
  1. **Funding / Membership (ADM / ADA / Count Day):** Active-date boundary inclusion/exclusion, calendar proration rounding edge cases (`1/3`, `2/3`, half-up tiebreaks), split-enrollment cap (`<= 1.0000`), and out-of-range / hostile `BigDecimal` rejection.
  2. **Field Validation:** Valid and invalid state student IDs, district/school codes, residency/relationship codes, whitespace-padding bypass attempts, and zero-PII message assertions.
  3. **Graduation / Attendance Thresholds:** Core credit areas, waivers/overrides, spillover, pace thresholds, and truancy/chronic-absence boundary comparisons.
  4. **Statutory Reporting Exports:** Exact column offsets or XML/JSON schema assertions for every supported collection type, control-character sanitization, deterministic ordering, and cross-record referential integrity failures.

---

## 7. State Onboarding Blueprints (`IL`, `IN`, `TX`, `CA`)

| State | Module | Agency / System | State Student ID (`stateStudentIdLabel`) | Funding / Count Engine (`CountDayAuditor`) | Statutory Reporting (`StateReportingPack`) | Key Collection Codes |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Illinois (`IL`)** | `hydrogen-state-il` | ISBE (Illinois State Board of Education — SIS / I-Star / EBF) | `SID` (9-digit numeric ISBE Student Identifier; RCDTS 15-char district/school code) | Evidence-Based Funding (EBF) Average Student Enrollment (ASE) — Oct 1 & Mar 1 snapshots, FTE cap `<= 1.0000`, `BigDecimal` scale 4 | Fixed-width / CSV ISBE SIS batch templates (Demographics, Enrollment, Attendance, Course Assignment, EL, IEP/I-Star) | `il_isbe_demo`, `il_isbe_enroll`, `il_isbe_attend`, `il_isbe_course`, `il_isbe_exit`, `il_isbe_bundle` |
| **Indiana (`IN`)** | `hydrogen-state-in` | IDOE (Indiana Department of Education — Data Exchange / Ed-Fi) | `STN` (9-digit numeric Student Test Number; 4-digit Corp ID + 4-digit School ID) | Fall (Oct 1) & Spring (Feb 1) ADM Count Day membership, virtual vs in-person funding tiers, split-enrollment cap `<= 1.0000` | IDOE Data Exchange JSON / Ed-Fi payload bundles (Student, School Association, Attendance, Course Transcript, Special Ed, Graduation Pathways) | `in_idoe_adm`, `in_idoe_demo`, `in_idoe_attend`, `in_idoe_course`, `in_idoe_sped`, `in_idoe_bundle` |
| **Texas (`TX`)** | `hydrogen-state-tx` | TEA (Texas Education Agency — TSDS PEIMS) | `TX-Unique-ID` (10-digit numeric TSDS Unique ID; 6-digit CDN + 9-digit Campus ID) | Foundation School Program (FSP) six-week Average Daily Attendance (ADA), 2-hour/4-hour half-day/full-day eligibility codes, `BigDecimal` proration | TSDS PEIMS XML / Ed-Fi Interchange bundles (Fall, Midyear, Summer, Extended Year: Student, Enrollment, Attendance, Course Completion, SpEd, Discipline) | `tx_peims_fall`, `tx_peims_midyear`, `tx_peims_summer`, `tx_peims_ey`, `tx_peims_bundle` |
| **California (`CA`)** | `hydrogen-state-ca` | CDE (California Department of Education — CALPADS) | `SSID` (10-digit numeric Statewide Student Identifier; 14-digit CDS County-District-School code) | LCFF Census Day (first Wednesday in October) enrollment & Unduplicated Pupil Percentage (UPP), plus P-1 / P-2 / Annual ADA apportionment | CALPADS caret-delimited (`^`) batch files (`SENR`, `SINF`, `SPRG`, `SELA`, `SPED`, `STAS`, `CRSE`, `SCSE`) | `ca_calpads_senr`, `ca_calpads_sinf`, `ca_calpads_sprg`, `ca_calpads_stas`, `ca_calpads_crse`, `ca_calpads_scse`, `ca_calpads_bundle` |

### State-Specific Implementation Notes

- **Illinois (`IL` — ISBE):** Validate 15-character RCDTS codes (`RRCCCDDDTTSSSS`) and 9-digit SIDs in `IllinoisStudentFieldValidator`. Model ISBE high school graduation requirements (105 ILCS 5/27-22: 4 ELA, 3 Math incl. Algebra I + Geometry content, 2 Science, 2 Social Studies incl. US History & Civics, 1 Art/Music/Foreign Language/CTE, Consumer Education, PE/Health, plus FAFSA completion indicator).
- **Indiana (`IN` — IDOE):** Validate 9-digit STNs and 4-digit Corporation/School numbers in `IndianaStudentFieldValidator`. Separate `Indiana2025StateCompliancePack` (Core 40) from `Indiana2026StateCompliancePack` (updated Indiana Diploma + Readiness Seals) via year-versioned `PackKey` so historical Core 40 audits remain untouched.
- **Texas (`TX` — TEA PEIMS):** Validate 10-digit TX Unique IDs and 9-digit Campus IDs in `TexasStudentFieldValidator`. Model the Foundation High School Program (22 credits base / 26 credits with Endorsement under 19 TAC Chapter 74) and six-week ADA attendance accounting rules using `BigDecimal` scale 4.
- **California (`CA` — CALPADS):** Validate 10-digit numeric SSIDs and 14-digit CDS codes in `CaliforniaStudentFieldValidator`. Strip caret (`^`) and control characters in CALPADS batch writers so field values cannot shift delimited columns. Model California statutory minimum graduation requirements (EC 51225.3) alongside optional UC/CSU A–G readiness flags.

---

## 8. Conformance & Coexistence Verification Checklist

Before merging any new state compliance pack, verify every item below:

- [ ] **SPI Boundary & Bytecode Guard:** `StatePackBytecodeGuard.assertDirectoryCompliant(...)` and `assertJarCompliant(...)` report **zero** `float`/`double` uses and **zero** forbidden package references.
- [ ] **Reusable Conformance Contract:** `StatePackConformanceContract.verifyPack(pack)` passes for every school-year subclass, including deterministic `countDayAuditor()`, `graduationAuditor()`, `studentFieldValidator()`, and `reportingPack()`.
- [ ] **Signed Plugin JAR Load:** `StatePackConformanceContract.verifySignedPluginJar(signedJar, trust, expectedKeys, hidingParent)` succeeds from an isolated `URLClassLoader`, and an unsigned copy of the same JAR is rejected with `PluginSecurityException.Reason.UNSIGNED`.
- [ ] **Golden Vector Suite:** `conformance/vectors/<state>-*.json` exercises normal, boundary, rounding, split-enrollment, referential-integrity, and adversarial hostile-input cases with exact `BigDecimal` scale checks.
- [ ] **Multi-State Coexistence Test (`coexistenceTest` source set):**
  - Resolves all packs through `org.hydrogen.spi.StateCompliancePackRegistry` (never a state-specific registry) on both a shared classpath (`fromServiceLoader()`) and signed plugin JARs (`SignedPluginLoader`).
  - Confirms zero `PackKey` collisions across all loaded states and school years.
  - Proves each state executes its own graduation rules, funding/ADM auditor, and statutory reporting collections side-by-side without cross-contamination, and rejects another state's collection codes fail-closed.
- [ ] **Zero-PII Diagnostics:** Canary student names, birth dates, and state student IDs never appear in any validation diagnostic or exception message.
