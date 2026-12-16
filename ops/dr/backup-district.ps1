#Requires -Version 5.1
<#
.SYNOPSIS
    Takes an AES-256 encrypted, COPY_ONLY, CHECKSUM backup of ONE district database into a new file,
    writes a deterministic SHA-256/HMAC manifest, and optionally uploads to immutable offsite storage.

.DESCRIPTION
    - Encrypt=True: SqlClient always enforces TLS encryption on the connection to SQL Server.
    - AES-256 Backup Encryption (fail-closed): requires -EncryptionCertificate for Rehearsal and Production
      backups so plaintext PII is never written silently to disk. For portable Exit backups where an explicit
      unencrypted archive is required, pass -Purpose Exit -AllowUnencryptedExit.
    - COPY_ONLY: never resets the district's differential base or breaks its log-backup chain, so it is
      safe to run alongside the nightly production backup job.
    - New file only: the name carries a random suffix, and the backup runs WITH NOFORMAT, NOINIT, NOSKIP,
      MEDIANAME = <per-run name>, so SQL Server itself refuses to write into any file that already exists
      (error 4037). msdb must then show the set at position 1.
    - CHECKSUM + RESTORE VERIFYONLY ... WITH CHECKSUM: the backup is verified before the script succeeds.
    - Row counts of key tables are taken before AND after the backup. If they did not change, the manifest
      marks them stable and restore-district-rehearsal.ps1 treats any mismatch as a FAIL.
    - Writes <backup>.manifest.json and <backup>.manifest.json.sha256 (plus HMAC-SHA256 when the env var
      named by -ManifestHmacKeyEnv is set).
    - Optional immutable offsite replication via -OffsiteTargetUri (s3:// with Object Lock when
      -OffsiteImmutableLock is set, or https:// / azblob:// via azcopy).
    - No secrets in the script. Default is OS integrated authentication; for SQL authentication pass
      -Credential (Get-Credential). The password is handed to SqlClient as a read-only SecureString
      (SqlCredential), never put into a connection string.

    ONE-TIME SQL SERVER ENCRYPTION PROVISIONING (run in master as sysadmin):
      USE master;
      CREATE MASTER KEY ENCRYPTION BY PASSWORD = '<strong-offline-escrowed-password>';
      CREATE CERTIFICATE HydrogenBackupCert WITH SUBJECT = 'Hydrogen SIS AES-256 Backup Encryption';
      -- Export and vault BOTH files offline, separate from backup storage:
      BACKUP CERTIFICATE HydrogenBackupCert TO FILE = 'C:\SecureVault\HydrogenBackupCert.cer'
          WITH PRIVATE KEY (FILE = 'C:\SecureVault\HydrogenBackupCert.pvk',
                            ENCRYPTION BY PASSWORD = '<separate-private-key-password>');

    Run it ON the SQL Server host (or point -BackupDirectory at a share the SQL Server service account can
    write and this session can read), because BACKUP writes where the SQL Server service runs.

.EXAMPLE
    .\backup-district.ps1 -ServerInstance 'localhost' -Database 'district_wayne_a' -BackupDirectory 'D:\Backups\dr' -Purpose Rehearsal -EncryptionCertificate 'HydrogenBackupCert'
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $ServerInstance,
    [Parameter(Mandatory)] [string] $Database,
    [Parameter(Mandatory)] [string] $BackupDirectory,
    [Parameter(Mandatory)] [ValidateSet('Rehearsal', 'Exit', 'Production')] [string] $Purpose,
    [ValidateSet('Full', 'Log')] [string] $BackupKind = 'Full',
    [string] $EncryptionCertificate = '',
    [switch] $AllowUnencryptedExit,
    [string] $OffsiteTargetUri = '',
    [switch] $OffsiteImmutableLock,
    [int] $RetentionDays = 30,
    [string] $ManifestHmacKeyEnv = 'HYDROGEN_BACKUP_MANIFEST_HMAC_KEY',
    [pscredential] $Credential,
    [switch] $TrustServerCertificate,
    [switch] $NoCompression,
    [switch] $AllowUncPath,
    [switch] $ValidateOnly,
    [int] $CommandTimeoutSeconds = 3600
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$SystemDatabases = @('master', 'model', 'msdb', 'tempdb', 'distribution')
$SystemRootPattern = '^[a-z]:\\+' + ('win' + 'dows') + '(\\.*)?\z'

# Same rules as DistrictBackupRehearsalService.checkServerPath. Returns $null when the path is acceptable.
function Get-ServerPathProblem([string] $Path, [bool] $AllowUnc) {
    if ([string]::IsNullOrEmpty($Path) -or $Path -cnotmatch '^[A-Za-z0-9_:\\/. -]{1,240}\z') {
        return 'only letters, digits, _ : \ / . - and space, at most 240 characters'
    }
    $unc = $Path.StartsWith('\\') -or $Path.StartsWith('//')
    if ($unc -and -not $AllowUnc) { return 'UNC paths are refused unless -AllowUncPath is given' }
    $drive = $Path -cmatch '^[A-Za-z]:[\\/]'
    if ($Path.Contains(':') -and ((-not $drive) -or $Path.IndexOf(':', 2) -ge 0)) {
        return "':' is allowed only after a drive letter, as in D:\"
    }
    if ((-not $drive) -and (-not $unc) -and (-not $Path.StartsWith('/'))) { return 'the path must be absolute' }
    $rest = if ($drive) { $Path.Substring(3) } else { $Path }
    foreach ($segment in ($rest -split '[\\/]')) {
        if ($segment -eq '') { continue }
        if ($segment -cmatch '^\.+\z' -or $segment.EndsWith('.') -or $segment.EndsWith(' ')) {
            return "no '.' or '..' segments and no segment ending in '.' or space"
        }
    }
    if ($drive -and ($Path.Replace('/', '\').ToLowerInvariant() -cmatch $SystemRootPattern)) {
        return 'nothing under the OS system directory'
    }
    return $null
}

function New-RandomHex([int] $Bytes) {
    $buffer = New-Object byte[] $Bytes
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($buffer) } finally { $rng.Dispose() }
    return -join ($buffer | ForEach-Object { $_.ToString('x2') })
}

# ---- validation: everything here runs before any connection is opened ---------------------------------

# Same allowlist as the Java service. -cmatch: -match is case-insensitive and would let uppercase through.
if ($Database -cnotmatch '^[a-z0-9_]{1,64}\z' -or $SystemDatabases -contains $Database) {
    throw 'Database name must match ^[a-z0-9_]{1,64}\z and not be a system database.'
}
$pathProblem = Get-ServerPathProblem $BackupDirectory $AllowUncPath.IsPresent
if ($pathProblem) { throw "BackupDirectory is not allowed: $pathProblem" }

if (-not [string]::IsNullOrWhiteSpace($EncryptionCertificate)) {
    if ($EncryptionCertificate -cnotmatch '^[A-Za-z0-9_]{1,128}\z') {
        throw 'EncryptionCertificate must match ^[A-Za-z0-9_]{1,128}\z.'
    }
}
if (-not [string]::IsNullOrWhiteSpace($OffsiteTargetUri)) {
    if ($OffsiteTargetUri.Length -gt 512 -or
        (-not ($OffsiteTargetUri.StartsWith('s3://', [System.StringComparison]::OrdinalIgnoreCase) -or
               $OffsiteTargetUri.StartsWith('https://', [System.StringComparison]::OrdinalIgnoreCase) -or
               $OffsiteTargetUri.StartsWith('azblob://', [System.StringComparison]::OrdinalIgnoreCase) -or
               $OffsiteTargetUri.StartsWith('gs://', [System.StringComparison]::OrdinalIgnoreCase)))) {
        throw 'OffsiteTargetUri must start with s3://, https://, azblob://, or gs:// (max 512 chars).'
    }
}

$suffix = New-RandomHex 8
$stamp = (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmss') + 'Z'
$ext = if ($BackupKind -eq 'Log') { 'trn' } else { 'bak' }
# Plain string join, not Join-Path: Join-Path resolves PowerShell drives and fails for a drive letter or share
# that does not exist on the machine running the script.
$separator = if ($BackupDirectory.Contains('\') -or $BackupDirectory -cmatch '^[A-Za-z]:') { '\' } else { '/' }
$backupFile = $BackupDirectory.TrimEnd('\', '/') + $separator + ("{0}_{1}_{2}_{3}.{4}" -f $Database, $Purpose.ToLowerInvariant(), $stamp, $suffix, $ext)
$pathProblem = Get-ServerPathProblem $backupFile $AllowUncPath.IsPresent
if ($pathProblem) { throw "Backup file path is not allowed: $pathProblem" }

if ($ValidateOnly) {
    Write-Host "Validation passed. Would write: $backupFile"
    exit 0
}

# Fail-closed encryption gate for live backup execution.
if ([string]::IsNullOrWhiteSpace($EncryptionCertificate)) {
    if (-not ($Purpose -eq 'Exit' -and $AllowUnencryptedExit.IsPresent)) {
        throw 'Backup refused (fail-closed): -EncryptionCertificate is required for AES-256 backup encryption. Provision a Database Master Key and certificate in master (see script header), or pass -Purpose Exit -AllowUnencryptedExit for an explicitly unencrypted portable exit archive.'
    }
}

function New-SqlConnection([string] $InitialCatalog) {
    $b = New-Object System.Data.SqlClient.SqlConnectionStringBuilder
    $b['Data Source'] = $ServerInstance
    $b['Initial Catalog'] = $InitialCatalog
    $b['Encrypt'] = $true
    if ($TrustServerCertificate) { $b['TrustServerCertificate'] = $true }
    $b['Application Name'] = 'hydrogen-dr-backup'
    if (-not $Credential) { $b['Integrated Security'] = $true }
    $conn = New-Object System.Data.SqlClient.SqlConnection($b.ConnectionString)
    if ($Credential) {
        # SqlCredential needs a read-only SecureString; the password never enters the connection string.
        $secure = $Credential.Password.Copy()
        $secure.MakeReadOnly()
        $conn.Credential = New-Object System.Data.SqlClient.SqlCredential($Credential.UserName, $secure)
    }
    $conn.Open()
    return $conn
}

function Invoke-Sql($conn, [string] $sql, [hashtable] $params = @{}) {
    $cmd = $conn.CreateCommand()
    $cmd.CommandText = $sql
    $cmd.CommandTimeout = $CommandTimeoutSeconds
    foreach ($k in $params.Keys) { [void]$cmd.Parameters.AddWithValue($k, $params[$k]) }
    $table = New-Object System.Data.DataTable
    $reader = $cmd.ExecuteReader()
    try { $table.Load($reader) } finally { $reader.Close() }
    return ,$table
}

function Get-RowCounts($conn) {
    $counts = [ordered]@{}
    foreach ($t in 'students', 'record_changes', 'schools') {
        $counts[$t] = [int64](Invoke-Sql $conn "SELECT COUNT_BIG(*) FROM [$Database].dbo.[$t]").Rows[0][0]
    }
    return $counts
}

$conn = New-SqlConnection 'master'
try {
    $dbRows = (Invoke-Sql $conn 'SELECT state_desc, recovery_model_desc FROM sys.databases WHERE name = @n' @{ '@n' = $Database }).Rows
    if ($dbRows.Count -ne 1 -or $dbRows[0]['state_desc'] -ne 'ONLINE') { throw "Database '$Database' does not exist or is not ONLINE." }
    if ($BackupKind -eq 'Log' -and $dbRows[0]['recovery_model_desc'] -eq 'SIMPLE') {
        throw "Transaction log backup requires FULL or BULK_LOGGED recovery model; '$Database' is currently SIMPLE."
    }

    New-Item -ItemType Directory -Force -Path $BackupDirectory | Out-Null
    if (Test-Path -LiteralPath $backupFile) { throw "Refusing to overwrite existing $backupFile" }

    $countsBefore = Get-RowCounts $conn
    $compression = if ($NoCompression) { 'NO_COMPRESSION' } else { 'COMPRESSION' }
    $encryptionClause = if (-not [string]::IsNullOrWhiteSpace($EncryptionCertificate)) {
        "ENCRYPTION (ALGORITHM = AES_256, SERVER CERTIFICATE = [$EncryptionCertificate]), "
    } else {
        ''
    }
    $backupVerb = if ($BackupKind -eq 'Log') { 'BACKUP LOG' } else { 'BACKUP DATABASE' }
    $backupTypeCode = if ($BackupKind -eq 'Log') { 'L' } else { 'D' }
    $backupStarted = $false
    $positionOk = $false
    $published = $false
    try {
        $backupStarted = $true
        # Database name and certificate are allowlisted above, so bracket-quoting is safe; the media name is hex.
        # The path is a bound parameter. NOINIT + NOSKIP + MEDIANAME: SQL Server refuses (error 4037) to append.
        Invoke-Sql $conn ("$backupVerb [$Database] TO DISK = @path WITH COPY_ONLY, $encryptionClause" +
            "CHECKSUM, $compression, NOFORMAT, NOINIT, NOSKIP, MEDIANAME = N'hydrogen-dr-$suffix', " +
            "NAME = N'hydrogen-dr-$($Purpose.ToLowerInvariant())', STATS = 10") @{ '@path' = $backupFile } | Out-Null

        $set = (Invoke-Sql $conn @"
SELECT TOP (1) bs.backup_set_id, bs.is_copy_only, bs.has_backup_checksums, bs.backup_size, bs.compressed_backup_size,
       bs.first_lsn, bs.last_lsn, bs.database_backup_lsn, bs.position, bs.key_algorithm, bs.encryptor_type
FROM msdb.dbo.backupset bs JOIN msdb.dbo.backupmediafamily mf ON mf.media_set_id = bs.media_set_id
WHERE bs.database_name = @n AND bs.type = @t AND mf.physical_device_name = @p
ORDER BY bs.backup_set_id DESC
"@ @{ '@n' = $Database; '@t' = $backupTypeCode; '@p' = $backupFile }).Rows
        if ($set.Count -ne 1) { throw 'msdb has no record of the backup just taken.' }
        if ([int]$set[0]['position'] -ne 1) { throw "Backup set is at position $($set[0]['position']) in $backupFile; the file is not this run's alone." }
        $positionOk = $true
        $countsAfter = Get-RowCounts $conn
        Invoke-Sql $conn 'RESTORE VERIFYONLY FROM DISK = @path WITH CHECKSUM' @{ '@path' = $backupFile } | Out-Null
        if (-not $set[0]['is_copy_only'] -or -not $set[0]['has_backup_checksums']) { throw 'Backup is not COPY_ONLY with checksums; refusing to publish a manifest.' }
        $keyAlg = if ($set[0]['key_algorithm'] -is [System.DBNull]) { '' } else { [string]$set[0]['key_algorithm'] }
        $isEncrypted = -not [string]::IsNullOrWhiteSpace($keyAlg)
        if (-not [string]::IsNullOrWhiteSpace($EncryptionCertificate) -and -not $isEncrypted) {
            throw 'msdb did not record backup encryption despite -EncryptionCertificate being specified.'
        }

        $stable = $true
        foreach ($t in $countsBefore.Keys) { if ($countsBefore[$t] -ne $countsAfter[$t]) { $stable = $false } }

        $hash = (Get-FileHash -LiteralPath $backupFile -Algorithm SHA256).Hash.ToLowerInvariant()
        $manifest = [ordered]@{
            formatVersion         = 2
            purpose               = $Purpose
            backupKind            = $BackupKind
            database              = $Database
            serverInstance        = $ServerInstance
            createdUtc            = (Get-Date).ToUniversalTime().ToString('o')
            file                  = (Split-Path -Leaf $backupFile)
            sizeBytes             = (Get-Item -LiteralPath $backupFile).Length
            sha256                = $hash
            encrypted             = $isEncrypted
            encryptionAlgorithm   = if ($isEncrypted) { $keyAlg } else { 'NONE' }
            encryptionCertificate = $EncryptionCertificate
            copyOnly              = [bool]$set[0]['is_copy_only']
            hasBackupChecksums    = [bool]$set[0]['has_backup_checksums']
            backupSizeBytes       = [int64]$set[0]['backup_size']
            compressedSizeBytes   = [int64]$set[0]['compressed_backup_size']
            firstLsn              = [string]$set[0]['first_lsn']
            lastLsn               = [string]$set[0]['last_lsn']
            rowCountsBefore       = $countsBefore
            rowCountsAfter        = $countsAfter
            rowCountsStable       = $stable
        }
        $manifestFile = "$backupFile.manifest.json"
        $manifestShaFile = "$manifestFile.sha256"
        $manifestJson = ($manifest | ConvertTo-Json -Depth 5)
        $hmacKey = if (-not [string]::IsNullOrWhiteSpace($ManifestHmacKeyEnv)) {
            [System.Environment]::GetEnvironmentVariable($ManifestHmacKeyEnv)
        } else { $null }
        if (-not [string]::IsNullOrWhiteSpace($hmacKey)) {
            $hmac = New-Object System.Security.Cryptography.HMACSHA256([System.Text.Encoding]::UTF8.GetBytes($hmacKey))
            try {
                $sigBytes = $hmac.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($manifestJson))
                $manifest['manifestHmacSha256'] = ([System.BitConverter]::ToString($sigBytes) -replace '-', '').ToLowerInvariant()
                $manifestJson = ($manifest | ConvertTo-Json -Depth 5)
            } finally { $hmac.Dispose() }
        }
        Set-Content -LiteralPath $manifestFile -Value $manifestJson -Encoding UTF8
        $manifestSha256 = (Get-FileHash -LiteralPath $manifestFile -Algorithm SHA256).Hash.ToLowerInvariant()
        Set-Content -LiteralPath $manifestShaFile -Value ("{0}  {1}" -f $manifestSha256, (Split-Path -Leaf $manifestFile)) -Encoding ASCII
        $published = $true
    }
    catch {
        # Never leave an unmanifested backup behind silently: the rehearsal script would refuse it and nothing would
        # ever delete it. A rehearsal file proven to be ours (position 1) is deleted; anything else is named.
        $problem = $_.Exception.Message
        if ($backupStarted -and -not $published -and (Test-Path -LiteralPath $backupFile)) {
            if ($Purpose -eq 'Rehearsal' -and $positionOk) {
                Remove-Item -LiteralPath $backupFile -Force -ErrorAction SilentlyContinue
                Remove-Item -LiteralPath "$backupFile.manifest.json" -Force -ErrorAction SilentlyContinue
                Remove-Item -LiteralPath "$backupFile.manifest.json.sha256" -Force -ErrorAction SilentlyContinue
            }
            if (Test-Path -LiteralPath $backupFile) {
                throw "$problem The backup file $backupFile was left WITHOUT a manifest. It holds the district's data (PII): inspect it and delete it by hand."
            }
            throw "$problem The unpublished rehearsal backup $backupFile was deleted."
        }
        throw
    }

    if (-not [string]::IsNullOrWhiteSpace($OffsiteTargetUri)) {
        $retainUntilUtc = (Get-Date).ToUniversalTime().AddDays($RetentionDays).ToString('yyyy-MM-ddTHH:mm:ssZ')
        $targetPrefix = $OffsiteTargetUri.TrimEnd('/')
        if ($OffsiteTargetUri.StartsWith('s3://', [System.StringComparison]::OrdinalIgnoreCase)) {
            foreach ($artifact in @($backupFile, $manifestFile, $manifestShaFile)) {
                $leaf = Split-Path -Leaf $artifact
                $dest = "$targetPrefix/$leaf"
                if ($OffsiteImmutableLock) {
                    $bucketAndKey = $dest.Substring(5)
                    $slash = $bucketAndKey.IndexOf('/')
                    $bucket = $bucketAndKey.Substring(0, $slash)
                    $key = $bucketAndKey.Substring($slash + 1)
                    & aws s3api put-object --bucket $bucket --key $key --body $artifact --object-lock-mode COMPLIANCE --object-lock-retain-until-date $retainUntilUtc | Out-Null
                } else {
                    & aws s3 cp $artifact $dest --sse AES256 | Out-Null
                }
                if ($LASTEXITCODE -ne 0) { throw "Offsite S3 upload failed for $artifact" }
            }
            Write-Host "Offsite S3 upload completed: $OffsiteTargetUri (immutableLock=$($OffsiteImmutableLock.IsPresent))"
        } elseif ($OffsiteTargetUri.StartsWith('https://', [System.StringComparison]::OrdinalIgnoreCase) -or
                  $OffsiteTargetUri.StartsWith('azblob://', [System.StringComparison]::OrdinalIgnoreCase)) {
            foreach ($artifact in @($backupFile, $manifestFile, $manifestShaFile)) {
                $leaf = Split-Path -Leaf $artifact
                & azcopy copy $artifact "$targetPrefix/$leaf" --check-md5 FailIfDifferent | Out-Null
                if ($LASTEXITCODE -ne 0) { throw "Offsite Azure Blob upload failed for $artifact" }
            }
            Write-Host "Offsite Azure Blob upload completed: $OffsiteTargetUri (immutableLock=$($OffsiteImmutableLock.IsPresent))"
        }
    }

    Write-Host "Backup:          $backupFile"
    Write-Host "Manifest:        $manifestFile"
    Write-Host "Manifest SHA256: $manifestSha256"
    Write-Host "Archive SHA-256: $hash"
    Write-Host "Encrypted:       $isEncrypted ($EncryptionCertificate)"
    if (-not $stable) { Write-Host 'Row counts changed during the backup (live district); the rehearsal will WARN, not FAIL, on a count mismatch.' }
    if (-not $isEncrypted) { Write-Host 'WARNING: This portable exit backup is unencrypted; handle it as sensitive PII.' }
    exit 0
}
finally {
    $conn.Dispose()
}
