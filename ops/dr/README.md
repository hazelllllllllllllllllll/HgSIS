# Disaster recovery: single-district `.bak`, rehearsal, and KEK rotation

Hydrogen's exit and recovery promise for one district: a plain SQL Server `.bak` the district can take with it,
restore on any SQL Server 2022, and a way to prove it works *before* it is needed. Everything here is
`hydrogen-dr` (Java, `org.hydrogen.dr`) plus two PowerShell scripts for Windows Server (PowerShell 5.1 or later,
`System.Data.SqlClient`).

| What | Where |
|---|---|
| COPY_ONLY + CHECKSUM backup + SHA-256 manifest | `ops/dr/backup-district.ps1` |
| Isolated restore rehearsal (verify, drop, delete the rehearsal `.bak`) | `ops/dr/restore-district-rehearsal.ps1` |
| Same rehearsal as a library (used by tests) | `DistrictBackupRehearsalService` |
| Envelope encryption, KEK rotation, k-of-n escrow | `org.hydrogen.dr.crypto` |
| Script validation checks (no SQL Server needed) | `ops/dr/tests/Test-DrScriptValidation.ps1` |

## 0. Read this first: a `.bak` is plaintext PII

- **The key escrow does NOT protect `.bak` contents.** Envelope encryption protects the columns Hydrogen encrypts.
  A `.bak` holds every table of the district database, and the escrow plays no part in reading it.
- **District "exit" backups are intentionally unencrypted**, so the district can restore them on any SQL Server
  without our certificates or keys. Treat every exit `.bak` as student PII: encrypted transport, an access-logged
  destination, and a named person at the district who receives it.
- **Rehearsal backups are deleted when the rehearsal ends**, pass or fail (see section 2). Where something cannot
  be deleted, the report FAILs and says where the file is (`backupFileLeftAt`).

### Backup directory ACL (required)

The backup directory is the most sensitive folder on the SQL Server host. Before first use:

```powershell
icacls 'D:\Backups\dr' /inheritance:r /grant:r `
  'NT SERVICE\MSSQLSERVER:(OI)(CI)M' `
  'BUILTIN\Administrators:(OI)(CI)F' `
  'CONTOSO\hydrogen-dr-operators:(OI)(CI)M'
```

- Inheritance is removed, and there are no `Users`, `Authenticated Users` or `Everyone` entries.
- The SQL Server service account (`NT SERVICE\MSSQLSERVER`, or the named instance's account) needs Modify, so it
  can write the backup and so `sys.xp_delete_files` can delete it.
- The operators group running the scripts needs Modify, to hash the file and delete rehearsal backups.
- Use a local NTFS directory. A UNC share sends the data across the network under the SQL Server service account,
  so the scripts and the service refuse UNC paths unless you opt in explicitly (`-AllowUncPath` /
  `RehearsalOptions.withAllowUncPaths(true)`).
- Nothing under `<drive>:\Windows` is accepted.

### The manifest is not signed

`<bak>.manifest.json` carries the `.bak`'s SHA-256, which catches corruption in transit. It does not stop someone
who can write to the backup directory from changing both the `.bak` and the manifest. **Keep both on trusted
storage**: the ACL above is that trust boundary. When you hand an exit backup to a district, send the SHA-256 by a
second channel, for example in the email that announces the transfer, so they can check it independently.

## 1. Back up one district

Run on the SQL Server host as an account with `BACKUP DATABASE` on the district database. Authentication:

- Integrated authentication is the default.
- For SQL authentication, use `-Credential (Get-Credential)`. The password reaches SqlClient as a read-only
  SecureString (`SqlCredential`), never as text in a connection string.
- Nothing is stored in the scripts.

Connections are encrypted. A default self-signed SQL Server certificate needs `-TrustServerCertificate`; installing
a real certificate is better.

```powershell
.\backup-district.ps1 -ServerInstance 'localhost' -Database 'district_wayne_a' -BackupDirectory 'D:\Backups\dr' -Purpose Rehearsal
.\backup-district.ps1 -ServerInstance 'localhost' -Database 'district_wayne_a' -BackupDirectory 'D:\Backups\dr' -Purpose Exit
```

The result is `district_wayne_a_<purpose>_<utc>_<random>.bak` plus `.bak.manifest.json` (format 2). The manifest
holds the purpose, SHA-256, msdb LSNs, and row counts from before and after the backup.

- **COPY_ONLY.** The backup never resets the differential base or breaks the nightly differential/log chain. The
  script checks that msdb recorded `is_copy_only` and `has_backup_checksums`, then runs `RESTORE VERIFYONLY ... WITH
  CHECKSUM`.
- **No orphaned file.** If anything fails after the BACKUP (verification, the msdb lookup, the hash), a
  `Rehearsal` file proven to be this run's is deleted. Any other file (an `Exit` backup, or one not provably this
  run's alone) is named in the error as left without a manifest.
- **Always a new file.** The name has a random suffix, and the backup runs `WITH NOFORMAT, NOINIT, NOSKIP, MEDIANAME
  = <per-run>`. SQL Server itself then refuses (error 4037) to write into any file that already exists, and msdb
  must show the set at position 1.
- **Stable row counts.** If the counts did not change during the backup, the manifest records `rowCountsStable:
  true`, and the rehearsal FAILs on any count mismatch. On a busy live district the counts can move, and a mismatch
  is then only a WARN.
- **Names.** The database name must match `^[a-z0-9_]{1,64}\z` and must not be a system database (`master`,
  `model`, `msdb`, `tempdb`, `distribution`).
- **Paths.** The backup directory must pass the path allow-list:
  - absolute, using only letters, digits, `_ : \ / . -` and space;
  - `:` only after a drive letter;
  - no `.` or `..` segments;
  - nothing under `\Windows`;
  - no UNC unless allowed explicitly.

`-ValidateOnly` checks every input without connecting, and prints the file name it would write.

## 2. Rehearse the restore (on a schedule, e.g. monthly, and after every migration release)

```powershell
.\restore-district-rehearsal.ps1 -ServerInstance 'localhost' -BackupFile 'D:\Backups\dr\district_wayne_a_rehearsal_20261213T120000Z_0123456789abcdef.bak'
```

What the script does:

1. **Checks the file against its manifest.** A format-1 manifest is refused; re-take the backup.
2. **Restores into a new rehearsal database.** The name matches `^rh_[0-9a-f]{8}_[a-z0-9_]{1,52}\z`: it is
   generated by default, and an explicit `-RehearsalDatabase` must have the same shape, so a tenant database such as
   `district_b` can never be the target. The restore never uses `REPLACE` and refuses a name that already exists.
3. **Verifies the restored database.**
   - RCSI is on, and `sys.security_policies` is empty.
   - `sis_query` is present, is denied on `dbo.students` with error 229, and can read `reporting.students_v`.
   - Row counts match the manifest.
4. **Drops the rehearsal database, but only when it is provably this run's.**
   - Every restored file is named with a per-run random nonce, and every file of the database must carry it.
   - The database must be RESTORING (a failed restore) or this run's restore must have completed.
   - After a completed restore, its `database_id` and `create_date` must still match the values recorded straight
     after the restore. This catches a database dropped and recreated under the same name.
   - The check, `SET SINGLE_USER` and `DROP` run in one batch. If the main session was killed meanwhile, cleanup
     reconnects first.
   - Otherwise the database is left in place and the report says why (`rehearsalDatabaseLeftInPlace`,
     `rehearsalDatabaseLeftInPlaceReason`).
5. **Deletes a `Rehearsal`-purpose `.bak` and its manifest**, pass or fail. `-KeepBackup` keeps them and gives a
   WARN. A delete that fails is a FAIL. An `Exit` backup is never deleted, and neither is a file whose SHA-256 does
   not match its manifest (FAIL: the manifest's purpose cannot be trusted for that file).
6. **Writes `<bak>.rehearsal-report.json`.** Exit code 0 means no FAIL; 1 means a FAIL.

To restore on a *different server*, copy the `.bak` and manifest there and run the script there.

`DistrictBackupRehearsalService` (Java) does the same against a live district in one call: back up, restore, verify,
drop, and delete its own `.bak` with `sys.xp_delete_files`.

- Verified on SQL Server 2022. Availability on earlier versions has not been verified.
- A non-sysadmin login is denied `EXECUTE` on `sys.xp_delete_files` by default (error 229, verified), so run the
  rehearsal as `sysadmin`, or accept that the report will FAIL with `backupFileLeftAt` set. Setting
`RehearsalOptions.withBackupEncryptionCertificate("cert")` makes it encrypt that rehearsal backup `WITH ENCRYPTION
(ALGORITHM = AES_256, SERVER CERTIFICATE = [cert])`. The certificate must be in `master`. **Back the certificate up**
(`BACKUP CERTIFICATE`), or an encrypted backup cannot be restored on another server.

**Differential-base check.** The rehearsal compares the source's `differential_base_lsn` before and after its
COPY_ONLY backup. A nightly *non*-COPY_ONLY full backup that lands mid-rehearsal moves that base legitimately. When
msdb shows such a backup, the check reports **"base moved by another backup"** as a WARN, not a FAIL. Schedule
rehearsals away from the nightly full backup to avoid the noise.

## 3. Actual recovery (district database lost or corrupted)

1. Take the application read-only, or stop it. Do not restore over the live database while it is still running.
2. Run step 2 against the newest good `.bak`. If it fails, stop and use the previous backup. (For a `Rehearsal`
   backup, use `-KeepBackup` here, because you need the file again in the next step.)
3. Restore under the real name from a SQL Server admin session (`RESTORE DATABASE [name] FROM DISK = ... WITH
   MOVE ..., RECOVERY`). Add `REPLACE` only here, deliberately, after the live database is confirmed lost.
4. Re-run `HydrogenMigrator` (it is idempotent) and confirm `sis_query` isolation as in step 2.
5. If the KEK vault is also lost, rebuild the KEK from the escrow (section 4) before starting the app.

**Escrow verification is a mandatory step of every rehearsal and recovery.** Before relying on a backup, have
`k` custodians confirm that `SplitCustodyEscrow.verify(shares, anchor)` is true against the **stored** anchor. A
backup whose keys cannot be rebuilt is not a backup.

## 4. Key custody and KEK rotation

Each district has per-purpose 256-bit DEKs, stored only wrapped (envelope format 2, AES-256-GCM) under a versioned
KEK (`kek-v1`, `kek-v2`, ...).

- The wrap is bound to `district:kek-version:purpose:dek-id`. Moving a wrapped DEK to another district, purpose,
  KEK version or DEK id fails authentication.
- Every encrypted value is bound to its row. `encrypt` and `decrypt` require a non-empty `context` such as
  `"students:42"` (table and primary key), so a ciphertext copied to another row does not decrypt.
- The envelope header carries the format byte and the DEK id, and both are authenticated.

**Escrow (k-of-n).** `SplitCustodyEscrow.issue(slug, custodians)` generates the district recovery key and splits it
with Shamir secret sharing over GF(256). The default threshold is 2 (`issue(slug, custodians, k)` for others, 2 ≤ k
≤ n ≤ 8). **Use 2-of-3**, for example Superintendent, ISD/RESA and board treasurer: one lost or unavailable
custodian does not lose the district's keys, and no single custodian can recover them alone.

- Hand each custodian only their `EscrowShare.encode()` line (`HYD-ESCROW-2:...`), in a sealed envelope or vault.
  It is secret.
- Issuance also returns an **`EscrowAnchor`** (`HYD-ANCHOR-2:<escrowId>:<commitment>`). It is not secret. **Store it
  in the application's configuration or database, and print it on every envelope.**
- `recover(shares, anchor)` and `verify(shares, anchor)` refuse any share set that is not from the anchored escrow.
  A freshly fabricated escrow for the same district is rejected. `EscrowShare.integrityHolds()` lets one custodian
  check their own copy alone.
- Rebuild a KEK with `SplitCustodyEscrow.deriveKek(recoveryKey, districtSlug, "kek-v1")`.
- Verify the escrow at least yearly and whenever a custodian changes.
- Old `HYD-ESCROW-1` (N-of-N XOR) shares are refused: re-issue.

**A compromised custodian means a new escrow, not a rotation.** If a share was exposed, or a custodian is no longer
trusted:

1. Issue a **new escrow** (new recovery key, new anchor).
2. Derive a new KEK version from the new recovery key.
3. Rotate every DEK onto it (steps 2–4 below).
4. Retire and destroy every KEK derived from the old escrow.
5. Destroy the old shares.

A KEK rotation under the old escrow does not help: the old shares still rebuild the old recovery key, and that key
derives every KEK version of the old escrow.

**Zero-downtime KEK rotation** (data is never re-encrypted):

1. Gather `k` shares and the **stored anchor**.
2. `recoveryKey = SplitCustodyEscrow.recover(shares, anchor)`.
3. `kek2 = SplitCustodyEscrow.deriveNextKek(recoveryKey, districtSlug, currentKek, "kek-v2")`.
   - `deriveNextKek` first proves the recovered key derives the KEK the district runs on today, and refuses
     otherwise, so a rotation cannot be driven from the wrong escrow.
   - A randomly generated v2 cannot be rebuilt from the escrow; if you use one, re-issue the escrow.
4. Wipe `recoveryKey`.
5. `keyRing.rotateTo(kek2)`, then `cipher.installKeyRing(newRing)`, on **every node**. New DEKs use v2, and
   v1-wrapped DEKs keep working.
6. For every stored `WrappedDek` where `cipher.needsRewrap(dek)`, run `cipher.rewrapDek(dek, "kek-v2")` and store the
   result. A rewrap to a KEK older than the current one is refused.
7. **Retirement with several app nodes**, in this order:
   1. Confirm **all nodes** run a ring whose current version is v2. Until then a lagging node can still write
      v1-wrapped DEKs.
   2. **Re-scan** the stored DEKs and rewrap any v1 stragglers.
   3. Only then `keyRing.retire("kek-v1")`, install it on every node, and `destroy()` the old KEK. A destroyed KEK
      refuses to be used.
8. Re-verify the escrow (`verify(shares, anchor)`) after every rotation.

### Limits

- **2^32 encryptions per DEK, at most.** Each encryption draws a random 96-bit GCM nonce, and NIST SP 800-38D caps
  one key at 2^32 such encryptions.
  - `DistrictEnvelopeCipher` counts encryptions per DEK, and refuses at 2^30 per process.
  - The counter is per process and resets on restart. It is a tripwire, **not** a global guarantee.
  - Roll a purpose's DEK (generate a new one, re-encrypt, keep the old id readable until the re-encryption is done)
    long before 2^32 encryptions across all nodes and restarts.
- Zeroizing key bytes is best effort on a JVM: the GC and JCE providers may hold copies.
- The escrow anchor and commitments detect wrong, tampered or fabricated shares. They do not authenticate the
  people holding them. Custodians still check the escrow id on their envelope against the stored anchor.

## 5. Checking the scripts

```powershell
pwsh -NoProfile -File ops/dr/tests/Test-DrScriptValidation.ps1
```

This runs both scripts' validation paths (names, paths, manifest checks, rehearsal-name rule) without a SQL Server.
So far it has run only under PowerShell 7.4 on Linux. Running it under Windows PowerShell 5.1 (`powershell.exe
-File ...`) has not been tried. Its child-process argument passing, especially for the path with a space and a
trailing backslash, may need adjusting there.
