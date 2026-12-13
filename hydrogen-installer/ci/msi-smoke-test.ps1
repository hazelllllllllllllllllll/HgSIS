<#
  Installs a Hydrogen SIS .msi on this Windows machine, checks the result, major-upgrades it with a second
  .msi, checks that nothing the operator owns was lost, then uninstalls. Run by .github/workflows/msi-ci.yml;
  also runnable by hand from an elevated PowerShell on a disposable Windows machine:

    .\msi-smoke-test.ps1 -InstallMsi C:\m\HydrogenSIS-0.1.0-x64.msi -UpgradeMsi C:\m\HydrogenSIS-0.1.1-x64.msi -LogDir C:\m\logs

  It throws on the first failed check. Do not run it on a server that matters: it installs, upgrades and
  removes the real HydrogenSisService and appends to the real C:\ProgramData\HydrogenSIS\config\application.yml.
#>
param(
    [Parameter(Mandatory)] [string] $InstallMsi,
    [Parameter(Mandatory)] [string] $UpgradeMsi,
    [Parameter(Mandatory)] [string] $LogDir,
    [string] $ExpectedUpgradeVersion = '0.1.1',
    # Not the default 8080 on purpose: if the upgrade fell back to the default instead of the remembered
    # value, a test on 8080 could not tell.
    [string] $Roles = 'web',
    [string] $Port = '9090'
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$Service    = 'HydrogenSisService'
$InstallDir = Join-Path $env:ProgramFiles 'HydrogenSIS'
$DataDir    = Join-Path $env:ProgramData 'HydrogenSIS'
$ConfigFile = Join-Path $DataDir 'config\application.yml'
$Descriptor = Join-Path $InstallDir 'HydrogenSisService.xml'
$Sentinel   = '# operator-edit-survived'
$Allowed    = @('NT AUTHORITY\SYSTEM', 'BUILTIN\Administrators')

New-Item -ItemType Directory -Force -Path $LogDir | Out-Null

function Step([string] $text) { Write-Host "`n=== $text" }

function Invoke-Msiexec([string] $argumentLine, [string] $what) {
    Write-Host "msiexec $argumentLine"
    $p = Start-Process -FilePath msiexec.exe -ArgumentList $argumentLine -Wait -PassThru
    if ($p.ExitCode -ne 0) { throw "msiexec ($what) exited with $($p.ExitCode); see the log in $LogDir" }
}

function Wait-Healthy([string] $port) {
    for ($i = 0; $i -lt 120; $i++) {
        try {
            $r = Invoke-WebRequest -Uri "http://127.0.0.1:$port/healthz" -UseBasicParsing -TimeoutSec 3
            if ($r.StatusCode -eq 200) { Write-Host "healthz 200 on port $port after ${i}s"; return }
        } catch { }
        Start-Sleep -Seconds 1
    }
    throw "http://127.0.0.1:$port/healthz did not answer 200 within 120s"
}

# Nobody but SYSTEM and Administrators may appear in the folder's ACL, and both must.
function Assert-LockedDown([string] $path, [bool] $requireProtected) {
    $acl = Get-Acl -LiteralPath $path
    if ($requireProtected -and -not $acl.AreAccessRulesProtected) {
        throw "$path still inherits permissions from its parent"
    }
    $ids = @($acl.Access | ForEach-Object { $_.IdentityReference.Value } | Sort-Object -Unique)
    foreach ($id in $ids) {
        if ($Allowed -notcontains $id) { throw "$path grants access to $id (allowed: $($Allowed -join ', '))" }
    }
    foreach ($id in $Allowed) {
        if ($ids -notcontains $id) { throw "$path does not grant $id" }
    }
    Write-Host "ACL ok: $path -> $($ids -join ', ')"
}

function Assert-Installed([string] $expectRoles, [string] $expectPort) {
    $svc = Get-Service -Name $Service -ErrorAction Stop
    if ($svc.Status -ne 'Running') { throw "$Service is $($svc.Status), expected Running" }

    [xml] $xml = Get-Content -LiteralPath $Descriptor -Raw
    $roles = $xml.SelectSingleNode("/service/env[@name='HYDROGEN_ROLES']").GetAttribute('value')
    $port  = $xml.SelectSingleNode("/service/env[@name='SERVER_PORT']").GetAttribute('value')
    if ($roles -ne $expectRoles) { throw "HydrogenSisService.xml has HYDROGEN_ROLES=$roles, expected $expectRoles" }
    if ($port  -ne $expectPort)  { throw "HydrogenSisService.xml has SERVER_PORT=$port, expected $expectPort" }

    $reg = Get-ItemProperty -Path 'HKLM:\SOFTWARE\HydrogenSIS'
    if ($reg.Roles -ne $expectRoles -or $reg.Port -ne $expectPort) {
        throw "HKLM\Software\HydrogenSIS holds Roles=$($reg.Roles) Port=$($reg.Port), expected $expectRoles / $expectPort"
    }

    if (-not (Test-Path -LiteralPath $ConfigFile)) { throw "$ConfigFile is missing" }
    Assert-LockedDown $DataDir $true
    foreach ($sub in @('config', 'logs', 'plugins', 'storage')) {
        Assert-LockedDown (Join-Path $DataDir $sub) $true
    }
    Assert-LockedDown $ConfigFile $false

    Wait-Healthy $expectPort
}

Step "1. Silent install: ROLES=$Roles PORT=$Port"
Invoke-Msiexec "/i `"$InstallMsi`" /qn ROLES=$Roles PORT=$Port /l*v `"$(Join-Path $LogDir 'install1.log')`"" 'install'
Assert-Installed $Roles $Port

Step '2. Operator edit to application.yml'
Add-Content -LiteralPath $ConfigFile -Value "`n$Sentinel"
if (-not (Select-String -LiteralPath $ConfigFile -SimpleMatch -Quiet $Sentinel)) { throw 'the sentinel was not written' }

Step '3. Major upgrade without ROLES or PORT'
Invoke-Msiexec "/i `"$UpgradeMsi`" /qn /l*v `"$(Join-Path $LogDir 'upgrade.log')`"" 'upgrade'
Assert-Installed $Roles $Port
if (-not (Select-String -LiteralPath $ConfigFile -SimpleMatch -Quiet $Sentinel)) {
    throw "the upgrade overwrote ${ConfigFile}: '$Sentinel' is gone"
}
$entries = @(Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\*' |
    Where-Object { $_.PSObject.Properties['DisplayName'] -and $_.DisplayName -eq 'Hydrogen SIS' })
if ($entries.Count -ne 1) {
    throw "expected exactly 1 Hydrogen SIS uninstall entry after major upgrade, found $($entries.Count)"
}
$productVersion = $entries[0].DisplayVersion
Write-Host "Installed Hydrogen SIS version after upgrade: $productVersion"
$escapedExpected = [regex]::Escape($ExpectedUpgradeVersion)
if ($productVersion -notmatch "^$escapedExpected(\.|$)") {
    throw "expected version $ExpectedUpgradeVersion after the upgrade, found '$productVersion'"
}

Step '4. Uninstall keeps operator data'
Invoke-Msiexec "/x `"$UpgradeMsi`" /qn /l*v `"$(Join-Path $LogDir 'uninstall.log')`"" 'uninstall'
if (Get-Service -Name $Service -ErrorAction SilentlyContinue) { throw "$Service still exists after uninstall" }
if (Test-Path -LiteralPath $InstallDir) { throw "$InstallDir still exists after uninstall" }
if (-not (Select-String -LiteralPath $ConfigFile -SimpleMatch -Quiet $Sentinel)) {
    throw "uninstall removed or changed $ConfigFile"
}

Write-Host "`nMSI install, upgrade and uninstall checks passed."
