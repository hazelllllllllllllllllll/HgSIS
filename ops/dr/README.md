# Disaster recovery: single-district `.bak`, rehearsal, and KEK rotation

Hydrogen's exit and recovery promise for one district: a plain SQL Server `.bak` the district can take with it,
restore on any SQL Server 2022, and a way to prove it works *before* it is needed. Everything here is
`hydrogen-dr` (Java, `org.hydrogen.dr`) plus two PowerShell scripts for Windows Server.

| What | Where |
|---|---|
| COPY_ONLY + CHECKSUM backup + SHA-256 manifest | `ops/dr/backup-district.ps1` |
| Isolated restore rehearsal (verify, then drop) | `ops/dr/restore-district-rehearsal.ps1` |
| Same rehearsal as a library (used by tests) | `DistrictBackupRehearsalService` |
| Envelope encryption, KEK rotation, escrow | `org.hydrogen.dr.crypto` |

## 1. Back up one district

Run on the SQL Server host as an account with `BACKUP DATABASE` on the district database (integrated auth by
default; `-Credential` for SQL auth; no password parameters, nothing stored in the scripts). Connections are
encrypted; a default self-signed SQL Server certificate needs `-TrustServerCertificate` (prefer installing a real
certificate).

```powershell
.\backup-district.ps1 -ServerInstance 'localhost' -Database 'district_wayne_a' -BackupDirectory 'D:\Backups\dr'
```

Result: `district_wayne_a_<utc>.bak` and `.bak.manifest.json` (SHA-256, msdb LSNs, row counts). The backup is
`COPY_ONLY`, so it never resets the differential base or breaks the nightly differential/log chain; the script
verifies msdb recorded `is_copy_only` and `has_backup_checksums` and runs `RESTORE VERIFYONLY ... WITH CHECKSUM`.
The database name must match `^[a-z0-9_]{1,64}$`; anything else is refused.

## 2. Rehearse the restore (do this on a schedule, e.g. monthly, and after every migration release)

```powershell
.\restore-district-rehearsal.ps1 -ServerInstance 'localhost' -BackupFile 'D:\Backups\dr\district_wayne_a_20261213T120000Z.bak'
```

It checks the file against its manifest, restores to a new `rh_<hex>_<db>` database (never `REPLACE`, refuses an
existing name), verifies it (RCSI on, zero `sys.security_policies`, `sis_query` present, denied on
`dbo.students` with error 229 but able to read `reporting.students_v`, row counts vs manifest), **drops the
rehearsal database in `finally`**, and writes `<bak>.rehearsal-report.json`. Exit code 0 = pass, 1 = fail. A WARN
on a row count means the live district moved on after the backup; investigate only if the difference is not
plausible. Restore to a *different server* by running the script there with the `.bak` and manifest copied over.

Retention: delete rehearsal `.bak` files per your retention policy; the scripts and service never delete them.

## 3. Actual recovery (district database lost or corrupted)

1. Take the application read-only / stop it. Do not restore over the live database while it is still running.
2. Run step 2 against the newest good `.bak`. If it fails, stop and use the previous backup.
3. Restore under the real name from a SQL Server admin session (`RESTORE DATABASE [name] FROM DISK = ... WITH
   MOVE ..., RECOVERY`; add `REPLACE` only here, deliberately, after the live database is confirmed lost).
4. Re-run `HydrogenMigrator` (it is idempotent) and confirm `sis_query` isolation as in step 2.
5. If the KEK vault is also lost, rebuild the KEK from the escrow (section 4) before starting the app.

**Escrow verification is a mandatory step of every rehearsal and recovery**: before relying on a backup, have both
custodians confirm `SplitCustodyEscrow.verify(shares)` is true for the current escrow id. A backup whose keys cannot
be rebuilt is not a backup.

## 4. Key custody and KEK rotation

Each district has per-purpose 256-bit DEKs, stored only wrapped (AES-256-GCM, AAD = `district:kek-version:purpose`)
under a versioned KEK (`kek-v1`, `kek-v2`, ...). Moving a wrapped DEK to another district, purpose or KEK version
fails authentication.

**Escrow.** The district recovery key is split N-of-N (normally 2-of-2: Superintendent + ISD/RESA) with
`SplitCustodyEscrow.issue`. Hand each custodian only their `EscrowShare.encode()` line, in a sealed envelope or
vault. Nothing plaintext is stored; `SplitCustodyEscrow.verify(shares)` checks that the shares still reconstruct
the committed key, and `EscrowShare.integrityHolds()` lets one custodian check their own copy alone. Rebuild a
KEK with `SplitCustodyEscrow.deriveKek(recoveryKey, districtSlug, "kek-v1")`. Verify the escrow at least yearly
and whenever a custodian changes.

**Zero-downtime KEK rotation** (data is never re-encrypted):

1. Create `kek-v2` by **deriving** it from the escrowed recovery key
   (`SplitCustodyEscrow.deriveKek(recoveryKey, districtSlug, "kek-v2")`) so the escrow still rebuilds every KEK.
   (A randomly generated v2 cannot be rebuilt from the escrow: re-issue the escrow if you use one.) Then
   `keyRing.rotateTo(kek2)` and `cipher.installKeyRing(newRing)`. New DEKs use v2; v1-wrapped DEKs keep working.
2. For every stored `WrappedDek` where `cipher.needsRewrap(dek)`: `cipher.rewrapDek(dek, "kek-v2")` and store it.
3. When no v1-wrapped DEK remains: `keyRing.retire("kek-v1")`, install it, and `destroy()` the old KEK (a destroyed
   KEK refuses to be used). Re-verify the escrow (`SplitCustodyEscrow.verify`) after every rotation.

**Limits.** Each DEK uses random 96-bit nonces: stay under 2^32 encryptions per DEK, then roll the DEK and
re-encrypt. Zeroizing is best effort on a JVM. Escrow commitments detect wrong or tampered shares but do not
authenticate who made them; compare the escrow id out of band.
