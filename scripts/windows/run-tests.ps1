<#
.SYNOPSIS
  Runs Hydrogen Gradle tasks on Windows against a local SQL Server, with no Docker.

.DESCRIPTION
  Sets HYDROGEN_TEST_SQLSERVER_URL to an integrated-auth URL for the local server, so the shared
  SQL Server test fixture uses that server instead of starting a container (see
  docs/testing-on-windows.md). Snapshots the server's databases and logins before and after the
  run and prints anything the run left behind. -CleanLeaks drops only those leftovers.

.EXAMPLE
  .\scripts\windows\run-tests.ps1
  .\scripts\windows\run-tests.ps1 :hydrogen-db:test :hydrogen-web:test
  .\scripts\windows\run-tests.ps1 :hydrogen-db:test --tests 'org.hydrogen.db.lock.*'
  .\scripts\windows\run-tests.ps1 -CleanLeaks cleanTest test

  Everything that is not one of this script's own parameters goes to Gradle. Quote Gradle
  options that start with a single dash, e.g. '-Pfoo=bar', so PowerShell passes them on.
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    [int]$Port = 1433,
    [string]$SqlHost = '127.0.0.1',
    [switch]$CleanLeaks,
    [string]$LogDir,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
if (-not $GradleArgs -or $GradleArgs.Count -eq 0) { $GradleArgs = @('test') }
if (-not $LogDir) { $LogDir = Join-Path (Split-Path $repo -Parent) 'logs' }
New-Item -ItemType Directory -Force -Path $LogDir | Out-Null

# A JDK 25 from JAVA_HOME, or the newest Temurin 25 under Program Files.
if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $jdk = Get-ChildItem 'C:\Program Files\Eclipse Adoptium' -Directory -Filter 'jdk-25*' -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $jdk) { throw 'No JDK 25 found: install Temurin 25 or set JAVA_HOME' }
    $env:JAVA_HOME = $jdk.FullName
}
$env:PATH = (Join-Path $env:JAVA_HOME 'bin') + ';' + $env:PATH

$env:HYDROGEN_TEST_SQLSERVER_URL = "jdbc:sqlserver://${SqlHost}:${Port};encrypt=true;trustServerCertificate=true;integratedSecurity=true"
Remove-Item Env:HYDROGEN_TEST_SQLSERVER_USER, Env:HYDROGEN_TEST_SQLSERVER_PASSWORD -ErrorAction SilentlyContinue

$sqlcmd = (Get-Command sqlcmd.exe -ErrorAction SilentlyContinue).Source
if (-not $sqlcmd) {
    $sqlcmd = Get-ChildItem 'C:\Program Files\Microsoft SQL Server\Client SDK\ODBC' -Recurse -Filter SQLCMD.EXE -ErrorAction SilentlyContinue |
        Select-Object -First 1 -ExpandProperty FullName
}
if (-not $sqlcmd) { throw 'sqlcmd.exe not found' }

function Invoke-Sql([string]$query) {
    $out = & $sqlcmd -S "tcp:$SqlHost,$Port" -E -C -b -h -1 -W -Q "SET NOCOUNT ON; $query"
    if ($LASTEXITCODE -ne 0) { throw "sqlcmd failed: $out" }
    @($out | Where-Object { $_ -and $_.Trim() })
}

function Get-Snapshot {
    @(Invoke-Sql "SELECT 'db:' + name FROM sys.databases; SELECT 'login:' + name FROM sys.server_principals WHERE type IN ('S','U','G')")
}

$before = Get-Snapshot

# A killed test JVM (dropped SSH session, timeout) never runs the fixture's shutdown hook, so its
# per-JVM sysadmin login survives. Drop those first; run one suite at a time on a server.
function Drop-TestLoginSafe([string] $LoginName) {
    if ($LoginName -ieq 'sa' -or $LoginName -notmatch '^[A-Za-z0-9_]+$') {
        Write-Warning "Refusing to drop protected or malformed login $LoginName"
        return $false
    }
    $sql = @"
DECLARE @spid INT;
DECLARE c CURSOR LOCAL FAST_FORWARD FOR
    SELECT session_id FROM sys.dm_exec_sessions
    WHERE session_id <> @@SPID AND (login_name = N'$LoginName' OR original_login_name = N'$LoginName');
OPEN c;
FETCH NEXT FROM c INTO @spid;
WHILE @@FETCH_STATUS = 0
BEGIN
    DECLARE @k NVARCHAR(32) = N'KILL ' + CAST(@spid AS NVARCHAR(10));
    BEGIN TRY EXEC sp_executesql @k; END TRY BEGIN CATCH END CATCH;
    FETCH NEXT FROM c INTO @spid;
END;
CLOSE c;
DEALLOCATE c;
IF EXISTS (SELECT 1 FROM sys.server_principals WHERE name = N'$LoginName' AND type = 'S')
    DROP LOGIN [$LoginName];
"@
    try {
        Invoke-Sql $sql | Out-Null
        return $true
    } catch {
        Write-Warning "Could not drop login ${LoginName}: $($_.Exception.Message)"
        return $false
    }
}

foreach ($item in @($before | Where-Object { $_ -match '^login:hydrogen_test_admin_[0-9a-f]{8}$' })) {
    $name = $item.Substring(6)
    if (Drop-TestLoginSafe $name) {
        Write-Output "Dropped stale per-JVM test login $name"
    }
}
# Other leftovers from a killed run carry the fixture's _<8 hex> suffix; report them, never drop them.
$suspects = @($before | Where-Object { $_ -match '^(db|login):[A-Za-z0-9_]+_[0-9a-f]{8}$' -and $_ -notmatch '^login:hydrogen_test_admin_' })
if ($suspects.Count -gt 0) {
    Write-Output ("Possible leftovers from an earlier run (not dropped): " + ($suspects -join ', '))
}
$before = Get-Snapshot
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$log = Join-Path $LogDir "gradle-$stamp.log"
Write-Host "JAVA_HOME=$env:JAVA_HOME"
Write-Host "HYDROGEN_TEST_SQLSERVER_URL=$env:HYDROGEN_TEST_SQLSERVER_URL"
Write-Host "gradlew.bat $($GradleArgs -join ' ') --continue  (log: $log)"

Push-Location $repo
try {
    & cmd.exe /c ".\gradlew.bat --no-daemon --console=plain --continue $($GradleArgs -join ' ') 2>&1" | Tee-Object -FilePath $log
    $gradleExit = $LASTEXITCODE
} finally {
    Pop-Location
}

$after = Get-Snapshot
$leaked = @($after | Where-Object { $before -notcontains $_ })
if ($leaked.Count -eq 0) {
    Write-Output 'Cleanup check: no databases or logins left behind.'
} else {
    Write-Output ("Cleanup check: left behind on the server: " + ($leaked -join ', '))
    if ($CleanLeaks) {
        $systemDbs = @('master', 'tempdb', 'model', 'msdb', 'distribution')
        foreach ($item in $leaked) {
            $name = $item.Substring($item.IndexOf(':') + 1)
            if ($name -notmatch '^[A-Za-z0-9_]+$') { Write-Warning "Skipping $name"; continue }
            if ($item.StartsWith('db:')) {
                if ($systemDbs -contains $name.ToLowerInvariant()) { Write-Warning "Refusing to drop system database $name"; continue }
                try {
                    Invoke-Sql "ALTER DATABASE [$name] SET SINGLE_USER WITH ROLLBACK IMMEDIATE; DROP DATABASE [$name]" | Out-Null
                    Write-Output "Dropped $item"
                } catch {
                    Write-Warning "Could not drop database ${name}: $($_.Exception.Message)"
                }
            } else {
                if (Drop-TestLoginSafe $name) {
                    Write-Output "Dropped $item"
                }
            }
        }
    }
}
Write-Output "Gradle exit code: $gradleExit"
exit $gradleExit
