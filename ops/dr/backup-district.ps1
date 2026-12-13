#Requires -Version 5.1
<#
.SYNOPSIS
    Takes a COPY_ONLY, CHECKSUM full backup of ONE district database into a new file and writes a SHA-256 manifest.

.DESCRIPTION
    - COPY_ONLY: never resets the district's differential base or breaks its log-backup chain, so it is
      safe to run alongside the nightly production backup job.
    - New file only: the name carries a random suffix, and the backup runs WITH NOFORMAT, NOINIT, NOSKIP,
      MEDIANAME = <per-run name>, so SQL Server itself refuses to write into any file that already exists
      (error 4037). msdb must then show the set at position 1.
    - CHECKSUM + RESTORE VERIFYONLY ... WITH CHECKSUM: the backup is verified before the script succeeds.
    - Row counts of key tables are taken before AND after the backup. If they did not change, the manifest
      marks them stable and restore-district-rehearsal.ps1 treats any mismatch as a FAIL.
    - Writes <backup>.manifest.json with the file's SHA-256, purpose, msdb facts and row counts. The manifest
      is not signed: keep it on trusted storage with the .bak (see ops/dr/README.md).
    - -Purpose Rehearsal: the file exists only to be rehearsed; restore-district-rehearsal.ps1 deletes it
      afterwards. -Purpose Exit: the district's portable exit backup; never deleted by these scripts, and
      intentionally NOT encrypted so any SQL Server can restore it. Either way the .bak is the district's
      data in plaintext: handle it as PII.
    - No secrets in the script. Default is Windows integrated authentication; for SQL authentication pass
      -Credential (Get-Credential). The password is handed to SqlClient as a read-only SecureString
      (SqlCredential), never put into a connection string.

    Run it ON the SQL Server host (or point -BackupDirectory at a share the SQL Server service account can
    write and this session can read), because BACKUP writes where the SQL Server service runs.

.EXAMPLE
    .\backup-district.ps1 -ServerInstance 'localhost' -Database 'district_wayne_a' -BackupDirectory 'D:\Backups\dr' -Purpose Rehearsal
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $ServerInstance,
    [Parameter(Mandatory)] [string] $Database,
    [Parameter(Mandatory)] [string] $BackupDirectory,
    [Parameter(Mandatory)] [ValidateSet('Rehearsal', 'Exit')] [string] $Purpose,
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
    if ($drive -and ($Path.Replace('/', '\').ToLowerInvariant() -cmatch '^[a-z]:\\+windows(\\.*)?\z')) {
        return 'nothing under the Windows directory'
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

$suffix = New-RandomHex 8
$stamp = (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmss') + 'Z'
# Plain string join, not Join-Path: Join-Path resolves PowerShell drives and fails for a drive letter or share
# that does not exist on the machine running the script.
$separator = if ($BackupDirectory.Contains('\') -or $BackupDirectory -cmatch '^[A-Za-z]:') { '\' } else { '/' }
$backupFile = $BackupDirectory.TrimEnd('\', '/') + $separator + ("{0}_{1}_{2}_{3}.bak" -f $Database, $Purpose.ToLowerInvariant(), $stamp, $suffix)
$pathProblem = Get-ServerPathProblem $backupFile $AllowUncPath.IsPresent
if ($pathProblem) { throw "Backup file path is not allowed: $pathProblem" }

if ($ValidateOnly) {
    Write-Host "Validation passed. Would write: $backupFile"
    exit 0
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
    $state = (Invoke-Sql $conn 'SELECT state_desc FROM sys.databases WHERE name = @n' @{ '@n' = $Database }).Rows
    if ($state.Count -ne 1 -or $state[0][0] -ne 'ONLINE') { throw "Database '$Database' does not exist or is not ONLINE." }

    New-Item -ItemType Directory -Force -Path $BackupDirectory | Out-Null
    if (Test-Path -LiteralPath $backupFile) { throw "Refusing to overwrite existing $backupFile" }

    $countsBefore = Get-RowCounts $conn
    $compression = if ($NoCompression) { 'NO_COMPRESSION' } else { 'COMPRESSION' }
    $backupStarted = $false
    $positionOk = $false
    $published = $false
    try {
        $backupStarted = $true
        # Database name is allowlisted above, so bracket-quoting is safe; the media name is hex. The path is a bound
        # parameter. NOINIT + NOSKIP + MEDIANAME: SQL Server refuses (error 4037) to append to any existing file.
        Invoke-Sql $conn ("BACKUP DATABASE [$Database] TO DISK = @path WITH COPY_ONLY, CHECKSUM, $compression, " +
            "NOFORMAT, NOINIT, NOSKIP, MEDIANAME = N'hydrogen-dr-$suffix', NAME = N'hydrogen-dr-$($Purpose.ToLowerInvariant())', STATS = 10") @{ '@path' = $backupFile } | Out-Null

        $set = (Invoke-Sql $conn @'
SELECT TOP (1) bs.backup_set_id, bs.is_copy_only, bs.has_backup_checksums, bs.backup_size, bs.compressed_backup_size,
       bs.first_lsn, bs.last_lsn, bs.database_backup_lsn, bs.position
FROM msdb.dbo.backupset bs JOIN msdb.dbo.backupmediafamily mf ON mf.media_set_id = bs.media_set_id
WHERE bs.database_name = @n AND bs.type = 'D' AND mf.physical_device_name = @p
ORDER BY bs.backup_set_id DESC
'@ @{ '@n' = $Database; '@p' = $backupFile }).Rows
        if ($set.Count -ne 1) { throw 'msdb has no record of the backup just taken.' }
        if ([int]$set[0]['position'] -ne 1) { throw "Backup set is at position $($set[0]['position']) in $backupFile; the file is not this run's alone." }
        $positionOk = $true
        $countsAfter = Get-RowCounts $conn
        Invoke-Sql $conn 'RESTORE VERIFYONLY FROM DISK = @path WITH CHECKSUM' @{ '@path' = $backupFile } | Out-Null
        if (-not $set[0]['is_copy_only'] -or -not $set[0]['has_backup_checksums']) { throw 'Backup is not COPY_ONLY with checksums; refusing to publish a manifest.' }

        $stable = $true
        foreach ($t in $countsBefore.Keys) { if ($countsBefore[$t] -ne $countsAfter[$t]) { $stable = $false } }

        $hash = (Get-FileHash -LiteralPath $backupFile -Algorithm SHA256).Hash.ToLowerInvariant()
        $manifest = [ordered]@{
            formatVersion       = 2
            purpose             = $Purpose
            database            = $Database
            serverInstance      = $ServerInstance
            createdUtc          = (Get-Date).ToUniversalTime().ToString('o')
            file                = (Split-Path -Leaf $backupFile)
            sizeBytes           = (Get-Item -LiteralPath $backupFile).Length
            sha256              = $hash
            copyOnly            = [bool]$set[0]['is_copy_only']
            hasBackupChecksums  = [bool]$set[0]['has_backup_checksums']
            backupSizeBytes     = [int64]$set[0]['backup_size']
            compressedSizeBytes = [int64]$set[0]['compressed_backup_size']
            firstLsn            = [string]$set[0]['first_lsn']
            lastLsn             = [string]$set[0]['last_lsn']
            rowCountsBefore     = $countsBefore
            rowCountsAfter      = $countsAfter
            rowCountsStable     = $stable
        }
        $manifestFile = "$backupFile.manifest.json"
        $manifest | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $manifestFile -Encoding UTF8
        $published = $true
    }
    catch {
        # Never leave an unmanifested .bak behind silently: the rehearsal script would refuse it and nothing would
        # ever delete it. A rehearsal file proven to be ours (position 1) is deleted; anything else is named.
        $problem = $_.Exception.Message
        if ($backupStarted -and -not $published -and (Test-Path -LiteralPath $backupFile)) {
            if ($Purpose -eq 'Rehearsal' -and $positionOk) {
                Remove-Item -LiteralPath $backupFile -Force -ErrorAction SilentlyContinue
                Remove-Item -LiteralPath "$backupFile.manifest.json" -Force -ErrorAction SilentlyContinue
            }
            if (Test-Path -LiteralPath $backupFile) {
                throw "$problem The backup file $backupFile was left WITHOUT a manifest. It holds the district's data (PII): inspect it and delete it by hand."
            }
            throw "$problem The unpublished rehearsal backup $backupFile was deleted."
        }
        throw
    }

    Write-Host "Backup:   $backupFile"
    Write-Host "Manifest: $manifestFile"
    Write-Host "SHA-256:  $hash"
    if (-not $stable) { Write-Host 'Row counts changed during the backup (live district); the rehearsal will WARN, not FAIL, on a count mismatch.' }
    Write-Host 'This .bak is the district''s data, unencrypted: handle it as PII.'
    exit 0
}
finally {
    $conn.Dispose()
}
