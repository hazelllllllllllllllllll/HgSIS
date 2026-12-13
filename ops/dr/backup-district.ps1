<#
.SYNOPSIS
    Takes a COPY_ONLY, CHECKSUM full backup of ONE district database and writes a SHA-256 manifest.

.DESCRIPTION
    - COPY_ONLY: never resets the district's differential base or breaks its log-backup chain, so it is
      safe to run alongside the nightly production backup job.
    - CHECKSUM + RESTORE VERIFYONLY ... WITH CHECKSUM: the backup is verified before the script succeeds.
    - Writes <backup>.manifest.json with the file's SHA-256, msdb facts and key row counts, which
      restore-district-rehearsal.ps1 checks before restoring.
    - No secrets in the script. Default is Windows integrated authentication; for SQL authentication pass
      -Credential (Get-Credential), never a plaintext password parameter.

    Run it ON the SQL Server host (or point -BackupDirectory at a share the SQL Server service account can
    write and this session can read), because BACKUP writes where the SQL Server service runs.

.EXAMPLE
    .\backup-district.ps1 -ServerInstance 'localhost' -Database 'district_wayne_a' -BackupDirectory 'D:\Backups\dr'
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $ServerInstance,
    [Parameter(Mandatory)] [string] $Database,
    [Parameter(Mandatory)] [string] $BackupDirectory,
    [pscredential] $Credential,
    [switch] $TrustServerCertificate,
    [switch] $NoCompression,
    [int] $CommandTimeoutSeconds = 3600
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Same allowlist as the Java service. -cmatch: -match is case-insensitive and would let uppercase through.
if ($Database -cnotmatch '^[a-z0-9_]{1,64}$' -or $Database -in @('master', 'model', 'msdb', 'tempdb')) {
    throw "Database name must match ^[a-z0-9_]{1,64}`$ and not be a system database."
}
if ($BackupDirectory -notmatch '^[A-Za-z0-9_:\\/. -]{1,200}$' -or $BackupDirectory.Contains('..')) {
    throw 'BackupDirectory contains characters outside the allowlist (letters, digits, _ : \ / . - space).'
}

function New-SqlConnection([string] $InitialCatalog) {
    $b = New-Object System.Data.SqlClient.SqlConnectionStringBuilder
    $b['Data Source'] = $ServerInstance
    $b['Initial Catalog'] = $InitialCatalog
    $b['Encrypt'] = $true
    if ($TrustServerCertificate) { $b['TrustServerCertificate'] = $true }
    $b['Application Name'] = 'hydrogen-dr-backup'
    if ($Credential) {
        $b['User ID'] = $Credential.UserName
        $b['Password'] = $Credential.GetNetworkCredential().Password
    } else {
        $b['Integrated Security'] = $true
    }
    $conn = New-Object System.Data.SqlClient.SqlConnection($b.ConnectionString)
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

$conn = New-SqlConnection 'master'
try {
    $state = (Invoke-Sql $conn 'SELECT state_desc FROM sys.databases WHERE name = @n' @{ '@n' = $Database }).Rows
    if ($state.Count -ne 1 -or $state[0][0] -ne 'ONLINE') { throw "Database '$Database' does not exist or is not ONLINE." }

    New-Item -ItemType Directory -Force -Path $BackupDirectory | Out-Null
    $stamp = (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmss') + 'Z'
    $backupFile = Join-Path $BackupDirectory ("{0}_{1}.bak" -f $Database, $stamp)
    if (Test-Path -LiteralPath $backupFile) { throw "Refusing to overwrite existing $backupFile" }

    $compression = if ($NoCompression) { 'NO_COMPRESSION' } else { 'COMPRESSION' }
    # Database name is allowlisted above, so bracket-quoting is safe. The path is a bound parameter.
    Invoke-Sql $conn "BACKUP DATABASE [$Database] TO DISK = @path WITH COPY_ONLY, CHECKSUM, $compression, FORMAT, INIT, NAME = N'hydrogen-dr', STATS = 10" @{ '@path' = $backupFile } | Out-Null
    Invoke-Sql $conn 'RESTORE VERIFYONLY FROM DISK = @path WITH CHECKSUM' @{ '@path' = $backupFile } | Out-Null

    $set = (Invoke-Sql $conn @'
SELECT TOP (1) bs.backup_set_id, bs.is_copy_only, bs.has_backup_checksums, bs.backup_size, bs.compressed_backup_size,
       bs.first_lsn, bs.last_lsn, bs.database_backup_lsn
FROM msdb.dbo.backupset bs JOIN msdb.dbo.backupmediafamily mf ON mf.media_set_id = bs.media_set_id
WHERE bs.database_name = @n AND bs.type = 'D' AND mf.physical_device_name = @p
ORDER BY bs.backup_set_id DESC
'@ @{ '@n' = $Database; '@p' = $backupFile }).Rows
    if ($set.Count -ne 1) { throw 'msdb has no record of the backup just taken.' }
    if (-not $set[0]['is_copy_only'] -or -not $set[0]['has_backup_checksums']) { throw 'Backup is not COPY_ONLY with checksums; refusing to publish a manifest.' }

    # Row counts as the district looked right after the backup (a live district may have moved on; the restore
    # script treats a mismatch from a still-live source as a warning, not proof of damage).
    $counts = [ordered]@{}
    foreach ($t in 'students', 'record_changes', 'schools') {
        $counts[$t] = [int64](Invoke-Sql $conn "SELECT COUNT_BIG(*) FROM [$Database].dbo.[$t]").Rows[0][0]
    }

    $hash = (Get-FileHash -LiteralPath $backupFile -Algorithm SHA256).Hash.ToLowerInvariant()
    $manifest = [ordered]@{
        formatVersion       = 1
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
        rowCounts           = $counts
    }
    $manifestFile = "$backupFile.manifest.json"
    $manifest | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $manifestFile -Encoding UTF8

    Write-Host "Backup:   $backupFile"
    Write-Host "Manifest: $manifestFile"
    Write-Host "SHA-256:  $hash"
    exit 0
}
finally {
    $conn.Dispose()
}
