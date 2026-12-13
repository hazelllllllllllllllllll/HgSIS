<#
.SYNOPSIS
    Restores a district .bak into an isolated, throwaway rehearsal database, verifies it, and drops it.

.DESCRIPTION
    Mirrors org.hydrogen.dr.sqlserver.DistrictBackupRehearsalService:
      1. SHA-256 of the .bak must match its manifest (from backup-district.ps1).
      2. RESTORE VERIFYONLY ... WITH CHECKSUM, RESTORE FILELISTONLY for the logical file names.
      3. RESTORE DATABASE [rehearsal] ... WITH MOVE ..., RECOVERY. Never WITH REPLACE; refuses a name that exists.
      4. Checks: READ_COMMITTED_SNAPSHOT on, zero sys.security_policies, sis_query present, sis_query denied
         on dbo.students (error 229) yet able to read reporting.students_v, row counts vs the manifest.
      5. Drops the rehearsal database in `finally`, only if THIS run created it.
    Writes a JSON report next to the .bak and exits 0 (all checks pass) or 1.

    No secrets in the script: integrated authentication by default, or -Credential.

.EXAMPLE
    .\restore-district-rehearsal.ps1 -ServerInstance 'localhost' -BackupFile 'D:\Backups\dr\district_wayne_a_20261213T120000Z.bak'
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $ServerInstance,
    [Parameter(Mandatory)] [string] $BackupFile,
    [string] $RehearsalDatabase,
    [pscredential] $Credential,
    [switch] $TrustServerCertificate,
    [int] $CommandTimeoutSeconds = 3600
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if ($BackupFile -notmatch '^[A-Za-z0-9_:\\/. -]{1,240}$' -or $BackupFile.Contains('..')) {
    throw 'BackupFile contains characters outside the allowlist (letters, digits, _ : \ / . - space).'
}
$manifestFile = "$BackupFile.manifest.json"
if (-not (Test-Path -LiteralPath $BackupFile)) { throw "Backup not found: $BackupFile" }
if (-not (Test-Path -LiteralPath $manifestFile)) { throw "Manifest not found: $manifestFile" }
$manifest = Get-Content -LiteralPath $manifestFile -Raw | ConvertFrom-Json
$sourceDb = [string]$manifest.database
if ($sourceDb -cnotmatch '^[a-z0-9_]{1,64}$') { throw 'Manifest database name fails the allowlist.' }

if (-not $RehearsalDatabase) {
    $suffix = -join ((1..8) | ForEach-Object { '{0:x}' -f (Get-Random -Maximum 16) })
    $RehearsalDatabase = ("rh_{0}_{1}" -f $suffix, $sourceDb)
    if ($RehearsalDatabase.Length -gt 64) { $RehearsalDatabase = $RehearsalDatabase.Substring(0, 64) }
}
if ($RehearsalDatabase -cnotmatch '^[a-z0-9_]{1,64}$' -or $RehearsalDatabase -in @('master', 'model', 'msdb', 'tempdb') -or $RehearsalDatabase -ceq $sourceDb) {
    throw 'RehearsalDatabase must match ^[a-z0-9_]{1,64}$, not be a system database, and differ from the district database.'
}

function New-SqlConnection([string] $InitialCatalog) {
    $b = New-Object System.Data.SqlClient.SqlConnectionStringBuilder
    $b['Data Source'] = $ServerInstance
    $b['Initial Catalog'] = $InitialCatalog
    $b['Encrypt'] = $true
    if ($TrustServerCertificate) { $b['TrustServerCertificate'] = $true }
    $b['Application Name'] = 'hydrogen-dr-restore-rehearsal'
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

$checks = New-Object System.Collections.Generic.List[object]
function Add-Check([string] $name, [string] $outcome, [string] $detail) {
    $checks.Add([ordered]@{ name = $name; outcome = $outcome; detail = $detail })
    Write-Host ("[{0}] {1}: {2}" -f $outcome, $name, $detail)
}

$conn = New-SqlConnection 'master'
$created = $false
$dropped = $false
try {
    try {
        $actual = (Get-FileHash -LiteralPath $BackupFile -Algorithm SHA256).Hash.ToLowerInvariant()
        Add-Check 'manifest-sha256' $(if ($actual -ceq ([string]$manifest.sha256).ToLowerInvariant()) { 'PASS' } else { 'FAIL' }) "file $actual manifest $($manifest.sha256)"
        if ($checks[0].outcome -eq 'FAIL') { throw 'Backup file does not match its manifest; refusing to restore.' }

        if ((Invoke-Sql $conn 'SELECT 1 FROM sys.databases WHERE name = @n' @{ '@n' = $RehearsalDatabase }).Rows.Count -ne 0) {
            throw "A database named $RehearsalDatabase already exists; refusing to overwrite it."
        }

        Invoke-Sql $conn 'RESTORE VERIFYONLY FROM DISK = @p WITH CHECKSUM' @{ '@p' = $BackupFile } | Out-Null
        Add-Check 'restore-verifyonly' 'PASS' 'RESTORE VERIFYONLY ... WITH CHECKSUM succeeded'

        $paths = (Invoke-Sql $conn "SELECT CAST(SERVERPROPERTY('InstanceDefaultDataPath') AS NVARCHAR(400)) d, CAST(SERVERPROPERTY('InstanceDefaultLogPath') AS NVARCHAR(400)) l").Rows[0]
        $fileList = (Invoke-Sql $conn 'RESTORE FILELISTONLY FROM DISK = @p' @{ '@p' = $BackupFile }).Rows

        $params = @{ '@p' = $BackupFile }
        $moves = @()
        $i = 0
        foreach ($f in $fileList) {
            if ($f['Type'] -notin @('D', 'L')) { throw "Backup has a file of type $($f['Type']); only data and log files are supported." }
            $ext = if ($f['Type'] -eq 'L') { '.ldf' } elseif ($i -eq 0) { '.mdf' } else { '.ndf' }
            $dir = if ($f['Type'] -eq 'L') { [string]$paths['l'] } else { [string]$paths['d'] }
            $params["@ln$i"] = [string]$f['LogicalName']
            $params["@pn$i"] = (Join-Path $dir ("{0}_{1}{2}" -f $RehearsalDatabase, $i, $ext))
            $moves += "MOVE @ln$i TO @pn$i"
            $i++
        }
        $created = $true   # from here the finally block owns the drop
        Invoke-Sql $conn ("RESTORE DATABASE [$RehearsalDatabase] FROM DISK = @p WITH " + ($moves -join ', ') + ', CHECKSUM, RECOVERY') $params | Out-Null
        Add-Check 'restore-isolated' 'PASS' "restored as $RehearsalDatabase (MOVE, RECOVERY, no REPLACE)"

        $rcsi = [bool](Invoke-Sql $conn 'SELECT is_read_committed_snapshot_on FROM sys.databases WHERE name = @n' @{ '@n' = $RehearsalDatabase }).Rows[0][0]
        Add-Check 'read-committed-snapshot-on' $(if ($rcsi) { 'PASS' } else { 'FAIL' }) "is_read_committed_snapshot_on=$([int]$rcsi)"

        $pol = [int](Invoke-Sql $conn "SELECT COUNT(*) FROM [$RehearsalDatabase].sys.security_policies").Rows[0][0]
        Add-Check 'no-security-policies' $(if ($pol -eq 0) { 'PASS' } else { 'FAIL' }) "sys.security_policies rows=$pol"

        $usr = [int](Invoke-Sql $conn "SELECT COUNT(*) FROM [$RehearsalDatabase].sys.database_principals WHERE name = N'sis_query'").Rows[0][0]
        Add-Check 'sis-query-user-present' $(if ($usr -eq 1) { 'PASS' } else { 'FAIL' }) "sis_query users=$usr"

        foreach ($t in 'students', 'record_changes', 'schools') {
            $got = [int64](Invoke-Sql $conn "SELECT COUNT_BIG(*) FROM [$RehearsalDatabase].dbo.[$t]").Rows[0][0]
            $want = [int64]$manifest.rowCounts.$t
            Add-Check "table-$t" $(if ($got -eq $want) { 'PASS' } else { 'WARN' }) "restored rows=$got manifest rows=$want (a live source may have moved on; WARN, not proof of damage)"
        }

        # sis_query: denied on the base table (229), allowed on the reporting view. Dedicated connection, closed after.
        $iso = New-SqlConnection $RehearsalDatabase
        try {
            Invoke-Sql $iso "EXEC sp_set_session_context N'sis_user_id', 0, @read_only = 1" | Out-Null
            Invoke-Sql $iso "EXECUTE AS USER = N'sis_query'" | Out-Null
            $denied = $false
            try { Invoke-Sql $iso 'SELECT TOP (1) id FROM dbo.students' | Out-Null }
            catch { $denied = ($_.Exception.InnerException -is [System.Data.SqlClient.SqlException]) -and ($_.Exception.InnerException.Number -eq 229) }
            $viewOk = $true
            try { Invoke-Sql $iso 'SELECT COUNT(*) FROM reporting.students_v' | Out-Null } catch { $viewOk = $false }
            Invoke-Sql $iso 'REVERT' | Out-Null
            Add-Check 'sis-query-isolation' $(if ($denied -and $viewOk) { 'PASS' } else { 'FAIL' }) "dbo.students denied(229)=$denied; reporting.students_v readable=$viewOk"
        } finally { $iso.Dispose() }
    }
    catch {
        Add-Check 'rehearsal-aborted' 'FAIL' $_.Exception.Message
    }
}
finally {
    if ($created) {
        try {
            try { Invoke-Sql $conn "ALTER DATABASE [$RehearsalDatabase] SET SINGLE_USER WITH ROLLBACK IMMEDIATE" | Out-Null } catch { }
            Invoke-Sql $conn "DROP DATABASE [$RehearsalDatabase]" | Out-Null
            $dropped = ((Invoke-Sql $conn 'SELECT 1 FROM sys.databases WHERE name = @n' @{ '@n' = $RehearsalDatabase }).Rows.Count -eq 0)
        } catch { $dropped = $false }
        Add-Check 'rehearsal-dropped' $(if ($dropped) { 'PASS' } else { 'FAIL' }) $(if ($dropped) { "$RehearsalDatabase dropped" } else { "$RehearsalDatabase could not be dropped; drop it manually" })
    }
    $conn.Dispose()
}

$failed = @($checks | Where-Object { $_.outcome -eq 'FAIL' }).Count
$warned = @($checks | Where-Object { $_.outcome -eq 'WARN' }).Count
$report = [ordered]@{
    districtDatabase = $sourceDb
    rehearsalDatabase = $RehearsalDatabase
    backupFile = (Split-Path -Leaf $BackupFile)
    status = if ($failed -gt 0) { 'FAILED' } elseif ($warned -gt 0) { 'PASSED_WITH_WARNINGS' } else { 'PASSED' }
    rehearsalDatabaseDropped = (-not $created) -or $dropped
    finishedUtc = (Get-Date).ToUniversalTime().ToString('o')
    checks = $checks
}
$reportFile = "$BackupFile.rehearsal-report.json"
$report | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $reportFile -Encoding UTF8
Write-Host "Report: $reportFile  Status: $($report.status)"
if ($failed -gt 0) { exit 1 } else { exit 0 }
