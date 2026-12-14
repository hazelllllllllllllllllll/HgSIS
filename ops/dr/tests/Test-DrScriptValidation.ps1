#Requires -Version 5.1
<#
.SYNOPSIS
    Exercises the validation paths of backup-district.ps1 and restore-district-rehearsal.ps1 without SQL Server.

.DESCRIPTION
    Runs each script in a child PowerShell with -ValidateOnly (or with input that must be refused before any
    connection is opened) and checks the exit code. Needs no database: every case either passes validation
    and exits 0 at -ValidateOnly, or is refused by a throw (exit 1). Exits 1 if any case is wrong.

.EXAMPLE
    pwsh -NoProfile -File ops/dr/tests/Test-DrScriptValidation.ps1
#>
[CmdletBinding()]
param()

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$backupScript = Join-Path (Split-Path -Parent $here) 'backup-district.ps1'
$restoreScript = Join-Path (Split-Path -Parent $here) 'restore-district-rehearsal.ps1'
$shell = (Get-Process -Id $PID).Path
$failures = 0
$ran = 0

function Format-WindowsArgument([string] $arg) {
    if ($arg.Length -gt 0 -and $arg -notmatch '[\s"]') {
        return $arg
    }
    # Windows CommandLineToArgvW rules: double backslashes immediately before an embedded quote or the
    # closing quote, and escape embedded double quotes. Windows PowerShell 5.1 fails to do this when
    # invoking native executables via `&`, mangling paths like `C:\Program Files\...\Backup\`.
    $escaped = [regex]::Replace($arg, '(\\*)"', '$1$1\"')
    $escaped = [regex]::Replace($escaped, '(\\+)\z', '$1$1')
    return '"' + $escaped + '"'
}

function Invoke-Case([string] $label, [string] $script, [object[]] $arguments, [int] $expectedExit) {
    $script:ran++
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $shell
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true

    $allArgs = New-Object System.Collections.Generic.List[string]
    $allArgs.Add('-NoProfile')
    $allArgs.Add('-NonInteractive')
    if ([System.Environment]::OSVersion.Platform -eq [System.PlatformID]::Win32NT) {
        $allArgs.Add('-ExecutionPolicy')
        $allArgs.Add('Bypass')
    }
    $allArgs.Add('-File')
    $allArgs.Add($script)
    foreach ($a in $arguments) {
        $allArgs.Add([string]$a)
    }

    if ($psi.PSObject.Properties.Name -contains 'ArgumentList') {
        foreach ($a in $allArgs) { [void]$psi.ArgumentList.Add($a) }
    } else {
        $psi.Arguments = ($allArgs | ForEach-Object { Format-WindowsArgument $_ }) -join ' '
    }

    # Run via Process directly instead of `& ... 2>&1`: under Windows PowerShell 5.1 with
    # $ErrorActionPreference = 'Stop', `2>&1` promotes native stderr into a terminating NativeCommandError.
    $proc = [System.Diagnostics.Process]::Start($psi)
    try {
        $stderrTask = $proc.StandardError.ReadToEndAsync()
        $stdout = $proc.StandardOutput.ReadToEnd()
        $stderr = $stderrTask.GetAwaiter().GetResult()
        $proc.WaitForExit()
        $code = $proc.ExitCode
        $output = ($stdout + "`n" + $stderr).Trim()
    } finally {
        $proc.Dispose()
    }

    if ($code -ne $expectedExit) {
        $script:failures++
        Write-Host ("FAIL  {0}: exit {1}, expected {2}`n{3}" -f $label, $code, $expectedExit, $output)
    } else {
        Write-Host ("ok    {0} (exit {1})" -f $label, $code)
    }
}

$common = @('-ServerInstance', 'localhost', '-ValidateOnly')

# ---- backup-district.ps1 ----------------------------------------------------------------------------

foreach ($dir in @('D:\Backups\dr', '/var/opt/mssql/backup', 'E:/sql/backups',
        'C:\Program Files\Microsoft SQL Server\MSSQL16.MSSQLSERVER\MSSQL\Backup\')) {
    Invoke-Case "backup accepts directory $dir" $backupScript ($common + @('-Database', 'district_a', '-BackupDirectory', $dir, '-Purpose', 'Rehearsal')) 0
}
Invoke-Case 'backup accepts Exit purpose' $backupScript ($common + @('-Database', 'district_a', '-BackupDirectory', 'D:\x', '-Purpose', 'Exit')) 0
Invoke-Case 'backup accepts UNC with -AllowUncPath' $backupScript ($common + @('-Database', 'district_a', '-BackupDirectory', '\\backup01\dr', '-Purpose', 'Exit', '-AllowUncPath')) 0

foreach ($db in @('District_A', 'master', 'msdb', 'tempdb', 'model', 'distribution', 'a;b', 'a]b', ('x' * 65), "db`n", 'dаta')) {
    Invoke-Case "backup refuses database '$($db -replace "`n", '\n')'" $backupScript ($common + @('-Database', $db, '-BackupDirectory', 'D:\x', '-Purpose', 'Rehearsal')) 1
}
foreach ($dir in @('\\evilhost\share', '//evilhost/share', 'C:\Windows\Temp', 'c:/windows', 'C:\WINDOWS', 'D:\a\..\b',
        'D:\a\.\b', 'D:\a\b.', 'relative\dir', 'D:x', '1:\x', 'D:\bak\x:stream', "D:\bak`n", "D:\x'; DROP DATABASE master; --",
        'D:\Program Files (x86)\x', ('D:\' + ('a' * 240)))) {
    Invoke-Case "backup refuses directory '$($dir -replace "`n", '\n')'" $backupScript ($common + @('-Database', 'district_a', '-BackupDirectory', $dir, '-Purpose', 'Rehearsal')) 1
}
Invoke-Case 'backup refuses an unknown purpose' $backupScript ($common + @('-Database', 'district_a', '-BackupDirectory', 'D:\x', '-Purpose', 'Whatever')) 1

# ---- restore-district-rehearsal.ps1 -----------------------------------------------------------------

$work = Join-Path ([System.IO.Path]::GetTempPath()) ('dr-validate-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $work | Out-Null
try {
    function New-Fixture([string] $name, [hashtable] $overrides) {
        $bak = Join-Path $work "$name.bak"
        Set-Content -LiteralPath $bak -Value 'not a real backup' -Encoding ASCII
        $manifest = [ordered]@{
            formatVersion = 2; purpose = 'Rehearsal'; database = 'district_a'
            sha256 = ('0' * 64); rowCountsStable = $true
            rowCountsAfter = [ordered]@{ students = 1; record_changes = 1; schools = 1 }
        }
        foreach ($k in $overrides.Keys) { $manifest[$k] = $overrides[$k] }
        $manifest | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath "$bak.manifest.json" -Encoding UTF8
        return $bak
    }

    $good = New-Fixture 'good' @{}
    Invoke-Case 'restore accepts a format-2 rehearsal manifest' $restoreScript ($common + @('-BackupFile', $good)) 0
    Invoke-Case 'restore accepts an explicit rh_ name' $restoreScript ($common + @('-BackupFile', $good, '-RehearsalDatabase', 'rh_0123abcd_x')) 0
    Invoke-Case 'restore accepts a 52-char tail' $restoreScript ($common + @('-BackupFile', $good, '-RehearsalDatabase', ('rh_0123abcd_' + ('x' * 52)))) 0
    foreach ($name in @('district_b', 'district_a', 'rh_district_b', 'rh_0123ABCD_x', 'rh_0123abc_x', 'rh_0123abcd_',
            ('rh_0123abcd_' + ('x' * 53)), "rh_0123abcd_x`n", 'xrh_0123abcd_x', 'master')) {
        Invoke-Case "restore refuses rehearsal name '$($name -replace "`n", '\n')'" $restoreScript ($common + @('-BackupFile', $good, '-RehearsalDatabase', $name)) 1
    }

    Invoke-Case 'restore refuses a format-1 manifest' $restoreScript ($common + @('-BackupFile', (New-Fixture 'v1' @{ formatVersion = 1 }))) 1
    Invoke-Case 'restore refuses a system database in the manifest' $restoreScript ($common + @('-BackupFile', (New-Fixture 'sys' @{ database = 'distribution' }))) 1
    Invoke-Case 'restore refuses a bad database name in the manifest' $restoreScript ($common + @('-BackupFile', (New-Fixture 'bad' @{ database = 'x]; DROP' }))) 1
    Invoke-Case 'restore refuses an unknown purpose' $restoreScript ($common + @('-BackupFile', (New-Fixture 'purpose' @{ purpose = 'rehearsal ' }))) 1
    Invoke-Case 'restore refuses a malformed sha256' $restoreScript ($common + @('-BackupFile', (New-Fixture 'sha' @{ sha256 = 'abc' }))) 1
    Invoke-Case 'restore accepts an Exit manifest' $restoreScript ($common + @('-BackupFile', (New-Fixture 'exit' @{ purpose = 'Exit' }))) 0

    $notBak = Join-Path $work 'thing.txt'
    Set-Content -LiteralPath $notBak -Value 'x'
    Invoke-Case 'restore refuses a file not ending in .bak' $restoreScript ($common + @('-BackupFile', $notBak)) 1
    Invoke-Case 'restore refuses a .. segment' $restoreScript ($common + @('-BackupFile', (Join-Path $work '../good.bak'))) 1
    Invoke-Case 'restore refuses a missing backup' $restoreScript ($common + @('-BackupFile', (Join-Path $work 'missing.bak'))) 1
    Invoke-Case 'restore refuses a UNC backup path' $restoreScript ($common + @('-BackupFile', '\\host\share\x.bak')) 1
}
finally {
    Remove-Item -LiteralPath $work -Recurse -Force
}

Write-Host ("{0} cases, {1} wrong" -f $ran, $failures)
if ($failures -gt 0) { exit 1 } else { exit 0 }
