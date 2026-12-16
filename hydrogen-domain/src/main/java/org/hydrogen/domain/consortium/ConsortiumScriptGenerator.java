package org.hydrogen.domain.consortium;

import java.util.List;
import java.util.Objects;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumSettingsView;
import org.hydrogen.domain.consortium.ConsortiumModels.ConsortiumValidationException;
import org.hydrogen.domain.consortium.ConsortiumModels.DistrictLifecycleStatus;
import org.hydrogen.domain.consortium.ConsortiumModels.HostedDistrictView;

/**
 * Pure-Java generator for self-hosted regional consortium deployment artifacts:
 * <ul>
 *   <li>Idempotent SQL Server T-SQL district database provisioning, RCSI configuration, least-privilege
 *       {@code sis_app} / {@code sis_query} setup, and Control DB routing registration;</li>
 *   <li>District PowerShell bundle for IIS / Server Host HTTPS binding, SQL Server connectivity checks,
 *       Hydrogen Flyway migrations, and {@code /actuator/health} verification;</li>
 *   <li>Fleet-wide rolling Flyway upgrade and health-check PowerShell script across active member districts.</li>
 * </ul>
 */
public final class ConsortiumScriptGenerator {

    private static final String DEFAULT_CONSORTIUM_NAME = "Regional Education Service Consortium";
    private static final String DEFAULT_SQL_SERVER_HOST = "127.0.0.1:1433";
    private static final String DEFAULT_CONTROL_DB = "hydrogen_control";
    private static final int MAX_SQL_IDENTIFIER_LENGTH = 128;

    private ConsortiumScriptGenerator() {}

    /**
     * Generates a ready-to-run, idempotent T-SQL provisioning script for a single hosted member district.
     */
    public static String generateDistrictProvisioningSql(
            ConsortiumSettingsView settings, HostedDistrictView district) {
        Objects.requireNonNull(district, "district must not be null");

        String consortiumName = sanitizeComment(
                settings != null && !isBlank(settings.consortiumName())
                        ? settings.consortiumName()
                        : DEFAULT_CONSORTIUM_NAME);
        String isdCode = sanitizeComment(
                settings != null && !isBlank(settings.isdCode()) ? settings.isdCode() : "N/A");
        String sqlHost = sanitizeComment(
                settings != null && !isBlank(settings.sqlServerHost())
                        ? settings.sqlServerHost()
                        : DEFAULT_SQL_SERVER_HOST);

        String dbName = requireNonBlank(district.databaseName(), "databaseName");
        String slug = requireNonBlank(district.slug(), "slug");
        String displayName = requireNonBlank(district.displayName(), "displayName");
        String hostname = requireNonBlank(district.hostname(), "hostname");
        String jdbcUrl = requireNonBlank(district.jdbcUrl(), "jdbcUrl");

        String quotedDbId = quoteSqlIdentifier(dbName);
        String quotedDbLit = quoteSqlUnicodeString(dbName);
        String quotedControlDbId = quoteSqlIdentifier(DEFAULT_CONTROL_DB);
        String controlStatus = district.status() == DistrictLifecycleStatus.SUSPENDED ? "suspended" : "active";

        StringBuilder sb = new StringBuilder(2048);
        sb.append("-- ============================================================================\n");
        sb.append("-- Hydrogen SIS — Self-Hosted District Provisioning Script (SQL Server 2022)\n");
        sb.append("-- Consortium : ").append(consortiumName).append(" (ISD: ").append(isdCode).append(")\n");
        sb.append("-- District   : ").append(sanitizeComment(displayName))
                .append(" [").append(sanitizeComment(slug)).append("]\n");
        sb.append("-- Hostname   : ").append(sanitizeComment(hostname)).append('\n');
        sb.append("-- SQL Host   : ").append(sqlHost).append('\n');
        sb.append("-- Database   : ").append(sanitizeComment(dbName)).append('\n');
        sb.append("-- ============================================================================\n\n");

        sb.append("SET XACT_ABORT ON;\n");
        sb.append("GO\n\n");

        sb.append("-- 1. Create the isolated district database if it does not already exist\n");
        sb.append("USE [master];\n");
        sb.append("GO\n\n");
        sb.append("IF DB_ID(").append(quotedDbLit).append(") IS NULL\n");
        sb.append("BEGIN\n");
        sb.append("    CREATE DATABASE ").append(quotedDbId).append(";\n");
        sb.append("END;\n");
        sb.append("GO\n\n");

        sb.append("-- 2. Enable Read Committed Snapshot Isolation (required by Hydrogen SIS)\n");
        sb.append("ALTER DATABASE ").append(quotedDbId)
                .append(" SET READ_COMMITTED_SNAPSHOT ON WITH ROLLBACK IMMEDIATE;\n");
        sb.append("ALTER DATABASE ").append(quotedDbId)
                .append(" SET ALLOW_SNAPSHOT_ISOLATION ON;\n");
        sb.append("GO\n\n");

        sb.append("-- 3. Configure least-privilege database principals (sis_app and sis_query)\n");
        sb.append("--    Ensure the server login [sis_app] exists on this SQL Server instance before running:\n");
        sb.append("--      CREATE LOGIN [sis_app] WITH PASSWORD = N'REPLACE_WITH_STRONG_PASSWORD', CHECK_POLICY = ON;\n");
        sb.append("USE ").append(quotedDbId).append(";\n");
        sb.append("GO\n\n");
        sb.append("IF DATABASE_PRINCIPAL_ID(N'sis_app') IS NULL\n");
        sb.append("BEGIN\n");
        sb.append("    IF SUSER_ID(N'sis_app') IS NOT NULL\n");
        sb.append("        CREATE USER [sis_app] FOR LOGIN [sis_app] WITH DEFAULT_SCHEMA = [dbo];\n");
        sb.append("    ELSE\n");
        sb.append("        RAISERROR(N'Server login [sis_app] not found; create it before granting district DB access.', 16, 1);\n");
        sb.append("END;\n");
        sb.append("GO\n\n");
        sb.append("IF IS_ROLEMEMBER(N'db_datareader', N'sis_app') = 0\n");
        sb.append("    ALTER ROLE [db_datareader] ADD MEMBER [sis_app];\n");
        sb.append("IF IS_ROLEMEMBER(N'db_datawriter', N'sis_app') = 0\n");
        sb.append("    ALTER ROLE [db_datawriter] ADD MEMBER [sis_app];\n");
        sb.append("GRANT EXECUTE ON SCHEMA::[dbo] TO [sis_app];\n");
        sb.append("--    Protect append-only audit tables from modification by the runtime login (re-run after Flyway if blank).\n");
        sb.append("IF OBJECT_ID(N'dbo.record_changes', N'U') IS NOT NULL\n");
        sb.append("    DENY UPDATE, DELETE ON dbo.record_changes TO sis_app;\n");
        sb.append("IF OBJECT_ID(N'dbo.access_log_entries', N'U') IS NOT NULL\n");
        sb.append("    DENY UPDATE, DELETE ON dbo.access_log_entries TO sis_app;\n");
        sb.append("IF OBJECT_ID(N'dbo.auth_events', N'U') IS NOT NULL\n");
        sb.append("    DENY UPDATE, DELETE ON dbo.auth_events TO sis_app;\n");
        sb.append("GO\n\n");

        sb.append("--    sis_query is login-less and invoked via EXECUTE AS USER = 'sis_query' WITH NO REVERT.\n");
        sb.append("--    Hydrogen Flyway migrations grant view-only SELECT on reporting schemas while denying dbo tables.\n");
        sb.append("IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NULL\n");
        sb.append("BEGIN\n");
        sb.append("    CREATE USER [sis_query] WITHOUT LOGIN;\n");
        sb.append("END;\n");
        sb.append("DENY SELECT, INSERT, UPDATE, DELETE ON SCHEMA::[dbo] TO [sis_query];\n");
        sb.append("GRANT IMPERSONATE ON USER::[sis_query] TO [sis_app];\n");
        sb.append("GO\n\n");

        sb.append("-- 4. Register district and hostname routing in the Hydrogen Control DB (multi-tenant mode)\n");
        sb.append("--    Adjust the Control DB name below if your deployment uses a custom control database.\n");
        sb.append("USE ").append(quotedControlDbId).append(";\n");
        sb.append("GO\n\n");
        sb.append("DECLARE @districtId BIGINT;\n\n");
        sb.append("SELECT @districtId = id\n");
        sb.append("FROM dbo.districts\n");
        sb.append("WHERE slug = ").append(quoteSqlUnicodeString(slug)).append(";\n\n");
        sb.append("IF @districtId IS NULL\n");
        sb.append("BEGIN\n");
        sb.append("    INSERT INTO dbo.districts (slug, display_name, jdbc_url, username, password, status)\n");
        sb.append("    VALUES (\n");
        sb.append("        ").append(quoteSqlUnicodeString(slug)).append(",\n");
        sb.append("        ").append(quoteSqlUnicodeString(displayName)).append(",\n");
        sb.append("        ").append(quoteSqlUnicodeString(jdbcUrl)).append(",\n");
        sb.append("        N'sis_app',\n");
        sb.append("        N'REPLACE_WITH_SIS_APP_PASSWORD',\n");
        sb.append("        ").append(quoteSqlUnicodeString(controlStatus)).append("\n");
        sb.append("    );\n");
        sb.append("    SET @districtId = SCOPE_IDENTITY();\n");
        sb.append("END\n");
        sb.append("ELSE\n");
        sb.append("BEGIN\n");
        sb.append("    UPDATE dbo.districts\n");
        sb.append("       SET display_name = ").append(quoteSqlUnicodeString(displayName)).append(",\n");
        sb.append("           jdbc_url     = ").append(quoteSqlUnicodeString(jdbcUrl)).append(",\n");
        sb.append("           status       = ").append(quoteSqlUnicodeString(controlStatus)).append(",\n");
        sb.append("           updated_at   = SYSUTCDATETIME()\n");
        sb.append("     WHERE id = @districtId;\n");
        sb.append("END;\n\n");
        sb.append("IF NOT EXISTS (\n");
        sb.append("    SELECT 1 FROM dbo.district_hostnames WHERE hostname = ")
                .append(quoteSqlUnicodeString(hostname)).append("\n");
        sb.append(")\n");
        sb.append("BEGIN\n");
        sb.append("    INSERT INTO dbo.district_hostnames (hostname, district_id)\n");
        sb.append("    VALUES (").append(quoteSqlUnicodeString(hostname)).append(", @districtId);\n");
        sb.append("END;\n");
        sb.append("GO\n");

        return sb.toString();
    }

    /**
     * Generates a ready-to-run PowerShell deployment bundle for a single hosted member district:
     * configures the IIS / Server Host HTTPS hostname binding, verifies SQL Server connectivity,
     * executes Hydrogen Flyway migrations, and probes {@code /actuator/health}.
     */
    public static String generateDistrictPowerShellBundle(
            ConsortiumSettingsView settings, HostedDistrictView district) {
        Objects.requireNonNull(district, "district must not be null");

        String consortiumName = sanitizeComment(
                settings != null && !isBlank(settings.consortiumName())
                        ? settings.consortiumName()
                        : DEFAULT_CONSORTIUM_NAME);
        String sqlServerHost = settings != null && !isBlank(settings.sqlServerHost())
                ? settings.sqlServerHost().trim()
                : DEFAULT_SQL_SERVER_HOST;

        String slug = requireNonBlank(district.slug(), "slug");
        String displayName = requireNonBlank(district.displayName(), "displayName");
        String hostname = requireNonBlank(district.hostname(), "hostname");
        String dbName = requireNonBlank(district.databaseName(), "databaseName");
        String jdbcUrl = requireNonBlank(district.jdbcUrl(), "jdbcUrl");

        String sqlHostOnly = parseSqlHost(sqlServerHost);
        int sqlPort = parseSqlPort(sqlServerHost);

        StringBuilder sb = new StringBuilder(3072);
        sb.append("#Requires -Version 5.1\n");
        sb.append("<#\n");
        sb.append(".SYNOPSIS\n");
        sb.append("    Self-hosted district onboarding & verification bundle for Hydrogen SIS.\n");
        sb.append(".DESCRIPTION\n");
        sb.append("    Consortium : ").append(consortiumName).append('\n');
        sb.append("    District   : ").append(sanitizeComment(displayName))
                .append(" (").append(sanitizeComment(slug)).append(")\n");
        sb.append("    Hostname   : ").append(sanitizeComment(hostname)).append('\n');
        sb.append("    Database   : ").append(sanitizeComment(dbName)).append('\n');
        sb.append("#>\n\n");
        sb.append("[CmdletBinding()]\n");
        sb.append("param(\n");
        sb.append("    [string]$IisSiteName        = 'HydrogenSIS',\n");
        sb.append("    [string]$TlsCertThumbprint  = '',\n");
        sb.append("    [string]$SqlServerHost      = ").append(quotePowerShellSingle(sqlHostOnly)).append(",\n");
        sb.append("    [int]$SqlServerPort         = ").append(sqlPort).append(",\n");
        sb.append("    [string]$DatabaseName       = ").append(quotePowerShellSingle(dbName)).append(",\n");
        sb.append("    [string]$DistrictSlug       = ").append(quotePowerShellSingle(slug)).append(",\n");
        sb.append("    [string]$Hostname           = ").append(quotePowerShellSingle(hostname)).append(",\n");
        sb.append("    [string]$JdbcUrl            = ").append(quotePowerShellSingle(jdbcUrl)).append(",\n");
        sb.append("    [string]$SqlUsername        = 'sis_app',\n");
        sb.append("    [string]$SqlPassword        = $env:HYDROGEN_DB_PASSWORD,\n");
        sb.append("    [string]$HydrogenAppJar     = 'C:\\hydrogen\\hydrogen-web.jar',\n");
        sb.append("    [int]$HealthTimeoutSeconds  = 30\n");
        sb.append(")\n\n");
        sb.append("Set-StrictMode -Version Latest\n");
        sb.append("$ErrorActionPreference = 'Stop'\n\n");

        sb.append("Write-Host \"=== Hydrogen SIS District Provisioning Bundle: $DistrictSlug ===\" -ForegroundColor Cyan\n\n");

        sb.append("# 1. Configure IIS / Server Host HTTPS hostname binding\n");
        sb.append("if (Get-Module -ListAvailable -Name WebAdministration) {\n");
        sb.append("    Import-Module WebAdministration\n");
        sb.append("    $existingBinding = Get-WebBinding -Name $IisSiteName -Protocol 'https' -HostHeader $Hostname -ErrorAction SilentlyContinue\n");
        sb.append("    if (-not $existingBinding) {\n");
        sb.append("        Write-Host \"Creating IIS HTTPS binding for $Hostname on site '$IisSiteName'...\"\n");
        sb.append("        New-WebBinding -Name $IisSiteName -Protocol 'https' -Port 443 -HostHeader $Hostname -SslFlags 1 | Out-Null\n");
        sb.append("    } else {\n");
        sb.append("        Write-Host \"IIS HTTPS binding already exists for $Hostname.\"\n");
        sb.append("    }\n");
        sb.append("    if (-not [string]::IsNullOrWhiteSpace($TlsCertThumbprint)) {\n");
        sb.append("        $binding = Get-WebBinding -Name $IisSiteName -Protocol 'https' -HostHeader $Hostname\n");
        sb.append("        $binding.AddSslCertificate($TlsCertThumbprint, 'My')\n");
        sb.append("        Write-Host \"Attached TLS certificate $TlsCertThumbprint to $Hostname.\"\n");
        sb.append("    }\n");
        sb.append("} else {\n");
        sb.append("    Write-Warning \"WebAdministration module not installed on this IIS / Server Host; skipping binding creation for $Hostname.\"\n");
        sb.append("}\n\n");

        sb.append("# 2. Verify SQL Server TCP and database connectivity\n");
        sb.append("Write-Host \"Checking SQL Server connectivity ($SqlServerHost`:$SqlServerPort / $DatabaseName)...\"\n");
        sb.append("$tcpCheck = Test-NetConnection -ComputerName $SqlServerHost -Port $SqlServerPort -WarningAction SilentlyContinue\n");
        sb.append("if (-not $tcpCheck.TcpTestSucceeded) {\n");
        sb.append("    throw \"Unable to reach SQL Server at $SqlServerHost`:$SqlServerPort.\"\n");
        sb.append("}\n");
        sb.append("if ([string]::IsNullOrWhiteSpace($SqlPassword)) {\n");
        sb.append("    throw \"Provide -SqlPassword or set `$env:HYDROGEN_DB_PASSWORD before running SQL checks and Flyway migrations.\"\n");
        sb.append("}\n");
        sb.append("$connBuilder = New-Object System.Data.SqlClient.SqlConnectionStringBuilder\n");
        sb.append("$connBuilder['Data Source'] = \"$SqlServerHost,$SqlServerPort\"\n");
        sb.append("$connBuilder['Initial Catalog'] = $DatabaseName\n");
        sb.append("$connBuilder['User ID'] = $SqlUsername\n");
        sb.append("$connBuilder['Password'] = $SqlPassword\n");
        sb.append("$connBuilder['Encrypt'] = $true\n");
        sb.append("$connBuilder['TrustServerCertificate'] = $true\n");
        sb.append("$connBuilder['Connect Timeout'] = 15\n");
        sb.append("$sqlConn = New-Object System.Data.SqlClient.SqlConnection($connBuilder.ConnectionString)\n");
        sb.append("try {\n");
        sb.append("    $sqlConn.Open()\n");
        sb.append("    $cmd = $sqlConn.CreateCommand()\n");
        sb.append("    $cmd.CommandText = 'SELECT DB_NAME(), is_read_committed_snapshot_on FROM sys.databases WHERE database_id = DB_ID()'\n");
        sb.append("    $reader = $cmd.ExecuteReader()\n");
        sb.append("    if ($reader.Read()) {\n");
        sb.append("        $rcsi = $reader.GetBoolean(1)\n");
        sb.append("        Write-Host (\"Connected to database '{0}' (RCSI={1}).\" -f $reader.GetString(0), $rcsi)\n");
        sb.append("        if (-not $rcsi) {\n");
        sb.append("            throw \"READ_COMMITTED_SNAPSHOT is OFF on $DatabaseName. Run the provisioning SQL script first.\"\n");
        sb.append("        }\n");
        sb.append("    }\n");
        sb.append("    $reader.Close()\n");
        sb.append("} finally {\n");
        sb.append("    if ($sqlConn.State -ne 'Closed') { $sqlConn.Close() }\n");
        sb.append("    $sqlConn.Dispose()\n");
        sb.append("}\n\n");

        sb.append("# 3. Run Hydrogen Flyway district migrations\n");
        sb.append("Write-Host \"Running Hydrogen Flyway migrations for $DistrictSlug...\"\n");
        sb.append("if (-not (Test-Path -LiteralPath $HydrogenAppJar)) {\n");
        sb.append("    throw \"Hydrogen application JAR not found at $HydrogenAppJar.\"\n");
        sb.append("}\n");
        sb.append("$migrateArgs = @(\n");
        sb.append("    '-jar', $HydrogenAppJar,\n");
        sb.append("    '--hydrogen.migrate-only=true',\n");
        sb.append("    \"--spring.datasource.url=$JdbcUrl\",\n");
        sb.append("    \"--spring.datasource.username=$SqlUsername\",\n");
        sb.append("    \"--spring.datasource.password=$SqlPassword\"\n");
        sb.append(")\n");
        sb.append("& java @migrateArgs\n");
        sb.append("if ($LASTEXITCODE -ne 0) {\n");
        sb.append("    throw \"Hydrogen Flyway migration failed for $DistrictSlug with exit code $LASTEXITCODE.\"\n");
        sb.append("}\n\n");

        sb.append("# 4. Verify live HTTP health via /actuator/health\n");
        sb.append("$healthUrl = \"https://$Hostname/actuator/health\"\n");
        sb.append("Write-Host \"Probing $healthUrl ...\"\n");
        sb.append("$health = Invoke-RestMethod -Uri $healthUrl -Method Get -TimeoutSec $HealthTimeoutSeconds\n");
        sb.append("if ($health.status -ne 'UP') {\n");
        sb.append("    throw \"Health check for $Hostname returned status '$($health.status)' instead of UP.\"\n");
        sb.append("}\n");
        sb.append("Write-Host \"District $DistrictSlug ($Hostname) is UP and verified.\" -ForegroundColor Green\n");

        return sb.toString();
    }

    /**
     * Generates a consortium-wide rolling Flyway upgrade and {@code /actuator/health} verification
     * PowerShell script covering all active member districts (excluding {@code PLANNED} and {@code SUSPENDED}).
     */
    public static String generateFleetUpgradePowerShell(
            ConsortiumSettingsView settings, List<HostedDistrictView> districts) {
        String consortiumName = sanitizeComment(
                settings != null && !isBlank(settings.consortiumName())
                        ? settings.consortiumName()
                        : DEFAULT_CONSORTIUM_NAME);
        String isdCode = sanitizeComment(
                settings != null && !isBlank(settings.isdCode()) ? settings.isdCode() : "N/A");

        List<HostedDistrictView> safeList = districts == null ? List.of() : districts;
        List<HostedDistrictView> activeDistricts = safeList.stream()
                .filter(Objects::nonNull)
                .filter(d -> d.status() != DistrictLifecycleStatus.SUSPENDED
                        && d.status() != DistrictLifecycleStatus.PLANNED)
                .toList();
        int skippedCount = (int) safeList.stream().filter(Objects::nonNull).count() - activeDistricts.size();

        StringBuilder sb = new StringBuilder(3072);
        sb.append("#Requires -Version 5.1\n");
        sb.append("<#\n");
        sb.append(".SYNOPSIS\n");
        sb.append("    Consortium-wide rolling Flyway schema upgrade and health verification script.\n");
        sb.append(".DESCRIPTION\n");
        sb.append("    Consortium      : ").append(consortiumName).append(" (ISD: ").append(isdCode).append(")\n");
        sb.append("    Active Targets  : ").append(activeDistricts.size()).append('\n');
        sb.append("    Skipped Targets : ").append(skippedCount).append(" (planned or suspended)\n");
        sb.append("#>\n\n");
        sb.append("[CmdletBinding()]\n");
        sb.append("param(\n");
        sb.append("    [string]$HydrogenAppJar        = 'C:\\hydrogen\\hydrogen-web.jar',\n");
        sb.append("    [string]$SqlUsername           = 'sis_app',\n");
        sb.append("    [string]$SqlPassword           = $env:HYDROGEN_DB_PASSWORD,\n");
        sb.append("    [int]$HealthTimeoutSeconds     = 30,\n");
        sb.append("    [bool]$StopOnFailure           = $true\n");
        sb.append(")\n\n");
        sb.append("Set-StrictMode -Version Latest\n");
        sb.append("$ErrorActionPreference = 'Stop'\n\n");

        sb.append("if ([string]::IsNullOrWhiteSpace($SqlPassword)) {\n");
        sb.append("    throw \"Provide -SqlPassword or set `$env:HYDROGEN_DB_PASSWORD before running the fleet upgrade.\"\n");
        sb.append("}\n");
        sb.append("if (-not (Test-Path -LiteralPath $HydrogenAppJar)) {\n");
        sb.append("    throw \"Hydrogen application JAR not found at $HydrogenAppJar.\"\n");
        sb.append("}\n\n");

        sb.append("$FleetDistricts = @(\n");
        for (int i = 0; i < activeDistricts.size(); i++) {
            HostedDistrictView d = activeDistricts.get(i);
            String slug = requireNonBlank(d.slug(), "slug");
            String displayName = requireNonBlank(d.displayName(), "displayName");
            String hostname = requireNonBlank(d.hostname(), "hostname");
            String dbName = requireNonBlank(d.databaseName(), "databaseName");
            String jdbcUrl = requireNonBlank(d.jdbcUrl(), "jdbcUrl");

            sb.append("    [pscustomobject]@{\n");
            sb.append("        Slug         = ").append(quotePowerShellSingle(slug)).append("\n");
            sb.append("        DisplayName  = ").append(quotePowerShellSingle(displayName)).append("\n");
            sb.append("        Hostname     = ").append(quotePowerShellSingle(hostname)).append("\n");
            sb.append("        DatabaseName = ").append(quotePowerShellSingle(dbName)).append("\n");
            sb.append("        JdbcUrl      = ").append(quotePowerShellSingle(jdbcUrl)).append("\n");
            sb.append("    }");
            if (i + 1 < activeDistricts.size()) {
                sb.append(',');
            }
            sb.append('\n');
        }
        sb.append(")\n\n");

        sb.append("if ($FleetDistricts.Count -eq 0) {\n");
        sb.append("    Write-Host 'No active districts scheduled for rolling upgrade.' -ForegroundColor Yellow\n");
        sb.append("    return\n");
        sb.append("}\n\n");

        sb.append("$Results = @()\n");
        sb.append("$FailureCount = 0\n\n");

        sb.append("foreach ($d in $FleetDistricts) {\n");
        sb.append("    Write-Host (\"`n---> Upgrading {0} ({1}) on DB {2}...\" -f $d.DisplayName, $d.Slug, $d.DatabaseName) -ForegroundColor Cyan\n");
        sb.append("    $status = 'SUCCEEDED'\n");
        sb.append("    $detail = 'Flyway migrated and /actuator/health returned UP'\n");
        sb.append("    try {\n");
        sb.append("        $migrateArgs = @(\n");
        sb.append("            '-jar', $HydrogenAppJar,\n");
        sb.append("            '--hydrogen.migrate-only=true',\n");
        sb.append("            \"--spring.datasource.url=$($d.JdbcUrl)\",\n");
        sb.append("            \"--spring.datasource.username=$SqlUsername\",\n");
        sb.append("            \"--spring.datasource.password=$SqlPassword\"\n");
        sb.append("        )\n");
        sb.append("        & java @migrateArgs\n");
        sb.append("        if ($LASTEXITCODE -ne 0) {\n");
        sb.append("            throw \"Flyway exit code $LASTEXITCODE\"\n");
        sb.append("        }\n\n");
        sb.append("        $healthUrl = \"https://$($d.Hostname)/actuator/health\"\n");
        sb.append("        $health = Invoke-RestMethod -Uri $healthUrl -Method Get -TimeoutSec $HealthTimeoutSeconds\n");
        sb.append("        if ($health.status -ne 'UP') {\n");
        sb.append("            throw \"/actuator/health status was '$($health.status)'\"\n");
        sb.append("        }\n");
        sb.append("        Write-Host (\"[OK] {0} ({1}) upgraded and verified UP.\" -f $d.Slug, $d.Hostname) -ForegroundColor Green\n");
        sb.append("    } catch {\n");
        sb.append("        $status = 'FAILED'\n");
        sb.append("        $detail = $_.Exception.Message\n");
        sb.append("        $FailureCount++\n");
        sb.append("        Write-Host (\"[FAIL] {0}: {1}\" -f $d.Slug, $detail) -ForegroundColor Red\n");
        sb.append("        $Results += [pscustomobject]@{ Slug = $d.Slug; Hostname = $d.Hostname; Status = $status; Detail = $detail }\n");
        sb.append("        if ($StopOnFailure) {\n");
        sb.append("            break\n");
        sb.append("        }\n");
        sb.append("        continue\n");
        sb.append("    }\n");
        sb.append("    $Results += [pscustomobject]@{ Slug = $d.Slug; Hostname = $d.Hostname; Status = $status; Detail = $detail }\n");
        sb.append("}\n\n");

        sb.append("Write-Host \"`n=== Rolling Upgrade Summary ===\" -ForegroundColor Cyan\n");
        sb.append("$Results | Format-Table -AutoSize\n");
        sb.append("if ($FailureCount -gt 0) {\n");
        sb.append("    throw \"Fleet rolling upgrade completed with $FailureCount failure(s).\"\n");
        sb.append("}\n");
        sb.append("Write-Host \"All $($Results.Count) active district(s) upgraded and verified healthy.\" -ForegroundColor Green\n");

        return sb.toString();
    }

    static String quoteSqlIdentifier(String raw) {
        String value = requireNonBlank(raw, "SQL identifier");
        if (value.length() > MAX_SQL_IDENTIFIER_LENGTH) {
            throw new ConsortiumValidationException(
                    "SQL identifier exceeds " + MAX_SQL_IDENTIFIER_LENGTH + " characters.");
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new ConsortiumValidationException("SQL identifier contains illegal control characters.");
            }
        }
        return "[" + value.replace("]", "]]") + "]";
    }

    static String quoteSqlUnicodeString(String raw) {
        if (raw == null) {
            return "NULL";
        }
        return "N'" + raw.replace("'", "''") + "'";
    }

    static String quotePowerShellSingle(String raw) {
        if (raw == null) {
            return "''";
        }
        String sanitized = stripControlCharacters(raw);
        return "'" + sanitized.replace("'", "''") + "'";
    }

    private static String sanitizeComment(String raw) {
        if (raw == null) {
            return "";
        }
        return stripControlCharacters(raw).trim();
    }

    private static String stripControlCharacters(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\t') {
                out.append(' ');
            } else if (ch >= 0x20 && ch != 0x7F) {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static String parseSqlHost(String hostAndPort) {
        String trimmed = hostAndPort.trim();
        int colonIdx = trimmed.lastIndexOf(':');
        if (colonIdx > 0) {
            return trimmed.substring(0, colonIdx).trim();
        }
        int commaIdx = trimmed.lastIndexOf(',');
        if (commaIdx > 0) {
            return trimmed.substring(0, commaIdx).trim();
        }
        return trimmed;
    }

    private static int parseSqlPort(String hostAndPort) {
        String trimmed = hostAndPort.trim();
        int sepIdx = Math.max(trimmed.lastIndexOf(':'), trimmed.lastIndexOf(','));
        if (sepIdx > 0 && sepIdx + 1 < trimmed.length()) {
            try {
                int parsed = Integer.parseInt(trimmed.substring(sepIdx + 1).trim());
                if (parsed >= 1 && parsed <= 65535) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // Fall back to default SQL Server port 1433.
            }
        }
        return 1433;
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (isBlank(value)) {
            throw new ConsortiumValidationException(fieldName + " must not be blank.");
        }
        return value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
