# hydrogen-installer

Builds `HydrogenSIS-<version>-x64.msi`, the Windows Server installer for Hydrogen SIS. It holds a jlink Java runtime, `hydrogen-app.jar`, the SQL Server Integrated Auth DLL and the WinSW service wrapper. This page covers building the `.msi`, installing it by hand or silently, upgrading, and putting IIS in front.

> **Status:** the `.msi` has not yet been built or installed on a real Windows machine. `./gradlew :hydrogen-installer:test` checks every source file on any OS (see [What the tests prove](#what-the-tests-prove)), but only a Windows build of `buildMsi` proves that WiX accepts `HydrogenSIS.wxs`.

## What gets installed where

| Path | What | On upgrade | On uninstall |
|---|---|---|---|
| `C:\Program Files\HydrogenSIS\runtime\` | Java 25 runtime linked from `src/main/resources/jlink-modules.txt` | replaced | removed |
| `C:\Program Files\HydrogenSIS\app\hydrogen-app.jar` | the application | replaced | removed |
| `C:\Program Files\HydrogenSIS\bin\mssql-jdbc_auth-<ver>.x64.dll` | Windows Integrated Auth / gMSA for SQL Server, the same version as the driver in the jar | replaced | removed |
| `C:\Program Files\HydrogenSIS\HydrogenSisService.exe` + `.xml` | WinSW v2.12.0 and its descriptor (`src/main/resources/winsw/hydrogen-sis-service.xml`) | replaced, then `ROLES`/`PORT` written back in | removed |
| `C:\ProgramData\HydrogenSIS\config\application.yml` | **your** configuration | **never touched** | **kept** |
| `C:\ProgramData\HydrogenSIS\config\application.example.yml` | every setting, documented | replaced | removed |
| `C:\ProgramData\HydrogenSIS\logs\`, `plugins\`, `storage\` | service logs (rolled at 10 MB, 8 kept), drop-in plugin JARs, local file storage | kept | kept |
| `C:\ProgramData\HydrogenSIS\setup-token.txt` | first-run setup token, deleted when setup finishes | kept | kept |

Only **Administrators** and **SYSTEM** can open `C:\ProgramData\HydrogenSIS` and its four folders. The installer replaces their permissions on every install and upgrade rather than adding to them, because `C:\ProgramData` lets ordinary users read by default. So if you grant anyone else access by hand, grant it again after each upgrade.

The service is **HydrogenSisService** ("Hydrogen SIS"). It starts automatically, runs as LocalSystem, and is restarted 30 seconds after a crash.

`plugins\` is created now, but nothing is loaded from it yet. Loading plugin JARs waits for fail-closed signature checking.

## Building the .msi

On a Windows build agent with JDK 25 (the runtime bundled into the `.msi` is linked from the JDK running the build, and the build refuses any other version):

```powershell
dotnet tool install --global wix --version 4.0.6
wix extension add --global WixToolset.Util.wixext/4.0.6
gradlew.bat :hydrogen-installer:buildMsi
# -> hydrogen-installer\build\installer\HydrogenSIS-0.1.0-x64.msi
```

The tasks, in order:

| Task | Does | Runs on |
|---|---|---|
| `assembleJlinkRuntime` | `jlink` with the modules in `jlink-modules.txt`, plus the `windows:` ones on Windows, into `build/installer/payload/runtime` | any OS (the runtime matches the host) |
| `stageInstallerPayload` | adds `app\hydrogen-app.jar`, `bin\mssql-jdbc_auth-<ver>.x64.dll` (from Maven Central, at the driver version `hydrogen-app` resolves) and `HydrogenSisService.exe` (WinSW v2.12.0 `WinSW.NET461.exe`, SHA-256 checked) | any OS |
| `generateRuntimeFragment` | writes `build/installer/Runtime.wxs`, one component per runtime file, because WiX v4 has no wildcard harvesting | any OS |
| `buildMsi` | `wix build` with `HydrogenSIS.wxs` + `Runtime.wxs` | Windows only |

The `.msi` is unsigned. Sign it with the district's or vendor's code-signing certificate (`signtool sign /fd SHA256 ...`) before distributing it.

## Installing by hand

1. Run `HydrogenSIS-<version>-x64.msi` as an administrator. It installs and starts `HydrogenSisService` with roles `all` on port 8080.
2. On a fresh server the service starts in **first-run setup**: there is no database yet, so every page except `/setup` answers 404. Open `http://localhost:8080/setup`.
3. Paste the token from `C:\ProgramData\HydrogenSIS\setup-token.txt` (only an administrator can open it).
4. Enter the SQL Server details, test the connection, and initialize. Setup migrates the database and prints `hydrogen.tenancy.*` lines in `name=value` form.
5. Those lines are properties syntax, not YAML, so don't paste them into `application.yml`. Paste them into a new file in the same folder, `C:\ProgramData\HydrogenSIS\config\application.properties` (Hydrogen reads both files). Add `hydrogen.tenancy.single.hostnames`, `.username` and `.password` for the service's own limited login, or use `integratedSecurity=true` and no password. Then run `Restart-Service HydrogenSisService`. `application.example.yml` shows the same settings written as YAML, if you would rather keep everything in one file.

Setup then closes for good. `application.example.yml` in the same folder documents everything else: TLS, trusted proxies and pool sizes.

There is no installer dialog for choosing roles, the port or a configuration file yet. Pass them as properties (below), even when installing interactively.

## Silent install (GPO, SCCM, Intune)

The installer has three public properties, all optional:

| Property | Meaning | Default |
|---|---|---|
| `ROLES` | `all`, or a comma-separated subset of `web,worker,voice,reporting,hub` | `all`, or the value the last install used |
| `PORT` | port Hydrogen listens on | `8080`, or the value the last install used |
| `CONFIG_FILE` | full path (UNC is fine) of an `application.yml` to copy into `config\` | none: the first-run setup file is installed instead |

```powershell
# An all-in-one server that goes straight to first-run setup
msiexec /i HydrogenSIS-0.1.0-x64.msi /qn /l*v install.log

# A web node with prepared configuration from a deployment share
msiexec /i HydrogenSIS-0.1.0-x64.msi /qn ROLES=web PORT=8080 CONFIG_FILE=\\fileserver\deploy\web-node.yml /l*v install.log

# A worker node
msiexec /i HydrogenSIS-0.1.0-x64.msi /qn ROLES=worker CONFIG_FILE=\\fileserver\deploy\worker-node.yml
```

**Never put a password, key or token on the msiexec command line.** Windows Installer writes every property into its log (`/l*v`, and `%TEMP%\MSI*.LOG` when logging policy is on) in plain text. That is why the installer has no password property. Put credentials in the `CONFIG_FILE` you prepare and ensure the UNC share grants read access to the installing server's computer account (`DOMAIN\HOST$`, because Windows Installer copies files as `LocalSystem`). Note: `HydrogenSisService` installs as `LocalSystem` by default; using SQL Server Windows Integrated Auth via a domain gMSA currently requires configuring the service logon account and granting that gMSA read/write access to `C:\ProgramData\HydrogenSIS` after install (and after upgrades until a service-account property is added).

`CONFIG_FILE` is copied into `config\application.yml` **only when `config\application.yml` does not already exist**, so GPO/SCCM/Intune rollouts that repeat the same `msiexec` command on upgrade never overwrite an existing operator configuration. Double-check that the `CONFIG_FILE` path is reachable before deploying: Windows Installer skips missing `CopyFile` sources silently.

`ROLES` and `PORT` are written into `HydrogenSisService.xml` as the `HYDROGEN_ROLES` and `SERVER_PORT` environment variables. These beat `hydrogen.roles` and `server.port` in `application.yml`. The installer remembers both values in `HKLM\Software\HydrogenSIS`, so later upgrades keep them without being told again. Any hand-edits to JVM flags or environment variables in `HydrogenSisService.xml` are overwritten on upgrade.

To change `ROLES` or `PORT` on an installed server, either:

- update the `Roles` / `Port` values under `HKLM\Software\HydrogenSIS`, update `C:\Program Files\HydrogenSIS\HydrogenSisService.xml`, and run `Restart-Service HydrogenSisService` (updating the registry ensures the next upgrade preserves your change); or
- pass the new `ROLES=` / `PORT=` on the next major upgrade (or test `msiexec /i HydrogenSIS-0.1.0-x64.msi /qn REINSTALL=ALL REINSTALLMODE=amus PORT=9090` on Windows).

## Upgrading

Run the new `.msi`, by hand or with the same silent command. It is a major upgrade with a fixed `UpgradeCode`, so Windows Installer:

1. stops and removes `HydrogenSisService` and the old `C:\Program Files\HydrogenSIS`,
2. leaves `C:\ProgramData\HydrogenSIS` alone (its components are permanent),
3. installs the new binaries, writes the remembered `ROLES` and `PORT` into the new service descriptor, and starts the service.

`config\application.yml` is never overwritten — even when `CONFIG_FILE` is repeated on upgrade — and the new `.msi` never replaces it with the bootstrap file. Database migrations are not run by the installer. Run them with the migration credential as part of the release, before or after the upgrade as that release's notes say.

Installing an older version over a newer one is refused. A rebuilt `.msi` with the *same* version is not an upgrade either: every `-SNAPSHOT` build is MSI version `0.1.0`, so on a test server, uninstall before installing a newer snapshot.

Uninstalling removes `C:\Program Files\HydrogenSIS` and the service, and keeps everything in `C:\ProgramData\HydrogenSIS`. Delete that folder by hand if the server is being retired.

## IIS in front (optional)

Hydrogen serves HTTPS itself (see the TLS section of `application.example.yml`), so IIS is optional. Use it when the district already terminates TLS in IIS or wants Windows-managed certificates there.

1. Install the IIS **URL Rewrite** and **Application Request Routing** modules, and the **WebSocket Protocol** role feature.
2. Generate the site configuration from the installed jar:

   ```powershell
   & "C:\Program Files\HydrogenSIS\runtime\bin\java.exe" -jar "C:\Program Files\HydrogenSIS\app\hydrogen-app.jar" `
       generate-iis-config --backend-port=8080 --out=C:\inetpub\hydrogen\web.config --script-out=C:\inetpub\hydrogen\iis-setup.ps1
   ```

   This exits without starting the server and needs no database.
3. Run `iis-setup.ps1` as an administrator. It enables the ARR proxy, allows the forwarded-host server variable, and sets the app pool to never idle out or recycle on a timer (live updates and voice use long-lived connections).
4. Point an IIS site with the district's certificate at `C:\inetpub\hydrogen`.
5. In `application.yml`, set `server.address: 127.0.0.1` so nobody can reach Hydrogen around IIS. Leave `hydrogen.proxy.trusted-cidrs` at loopback if IIS is on the same server; list IIS's address if it is not.

The generated `web.config` keeps the original `Host` header (multi-district routing depends on it), turns off ARR response buffering for `/events` and `/ai` (server-sent events), and allows WebSockets. It has not yet been loaded by a real IIS either.

## Windows CI

`.github/workflows/msi-ci.yml` runs on `windows-latest` for every pull request, every push to `main` and on demand. It builds the `.msi`, then `ci/msi-smoke-test.ps1` installs it silently (`ROLES=web PORT=9090`), checks the service, `/healthz`, the remembered settings and the locked-down ACLs on `C:\ProgramData\HydrogenSIS`, appends a sentinel line to `config\application.yml`, major-upgrades to a second build (`-PhydrogenVersion=0.1.1`) without repeating `ROLES` or `PORT`, checks that the settings, the sentinel and the ACLs survived, and finally uninstalls and checks that the data folder stays. A passing run is the only proof that WiX accepts `HydrogenSIS.wxs`; the install logs are uploaded when it fails.

## What the tests prove

`./gradlew :hydrogen-installer:test` (`InstallerArtifactsTest`) runs on any OS and checks the following:

- `HydrogenSIS.wxs` and the WinSW descriptor are well-formed XML.
- No MSI property name looks like a password, secret, key or token. `ROLES`, `PORT` and `CONFIG_FILE` are the only public properties, and all three are `Secure`.
- The `UpgradeCode` is the fixed value and `MajorUpgrade` is present.
- `application.yml` is `Permanent` and `NeverOverwrite`. Every ProgramData folder is `Permanent` with a fixed GUID, `plugins\` among them.
- Each ProgramData folder's DACL is protected and holds exactly SYSTEM and Administrators.
- The service is installed from the WinSW exe with restart-on-failure, and its descriptor runs the bundled `java.exe` with `--spring.config.additional-location` pointing at `config\`.
- The build JDK's real `jlink` links `jlink-modules.txt` into a stripped runtime, and that runtime runs `java -version` and lists every module.
- The real `hydrogen-app.jar`, booted on that runtime with the shipped first-run `application.yml` and no database, answers `GET /setup` with 200, writes the token, and answers other paths with 404. A missing module, such as `java.desktop`, fails here.

The tests do not cover the following:

- whether WiX compiles the source;
- whether the `windows:` modules (`jdk.crypto.mscapi`) link, unless the tests run on Windows;
- whether the permissions, the service and the upgrade behave as described on a real Windows Server.

The Windows CI workflow in `.github/workflows/msi-ci.yml` exercises `buildMsi`, silent install, upgrade, ACL checks, and uninstall on `windows-latest`.
