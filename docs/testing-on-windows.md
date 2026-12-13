# Running the tests on Windows against a local SQL Server

By default the database tests start a SQL Server 2022 container through Testcontainers. Windows Server hosts usually have no Docker, so the shared fixture (`hydrogen-db/src/testFixtures/java/org/hydrogen/db/test/SharedSqlServer.java`) can use an existing SQL Server instead.

## Switch

| Setting (environment variable, or the lower-case dotted system property) | Meaning |
|---|---|
| `HYDROGEN_TEST_SQLSERVER_URL` | A sysadmin JDBC URL with an explicit TCP port, e.g. `jdbc:sqlserver://localhost:1433;encrypt=true;trustServerCertificate=true;integratedSecurity=true`. Setting it means no container starts. |
| `HYDROGEN_TEST_SQLSERVER_USER` / `HYDROGEN_TEST_SQLSERVER_PASSWORD` | A sysadmin SQL login. Required unless the URL has `integratedSecurity=true`. |

With `integratedSecurity=true` and no user, the fixture connects as the Windows account running Gradle and creates a throwaway sysadmin SQL login, `hydrogen_test_admin_<8 hex>` with a random password. Tests get that login from `SharedSqlServer.username()` and `password()`, so they run unchanged, and the test JVM drops the login when it exits.

The server must allow **SQL Server and Windows Authentication mode** (mixed mode). Several tests create SQL logins and connect as them (the least-privilege runtime login, the migrator's login checks, and the setup page's username and password fields). `sa` can stay disabled.

The URL must name a port (`host:port`), not `host\INSTANCE`, because tests receive `host()` and `mappedPort()`. Give the instance a fixed TCP port.

On Windows the root build puts `mssql-jdbc_auth-<driver version>.x64.dll` on the test JVM's `java.library.path`. It is resolved from Maven Central at the driver version on each module's test classpath, the same DLL the installer ships.

## Cleanup on a long-lived server

Tests still create uniquely named databases and logins and drop them in `@AfterAll`. In external mode a JVM shutdown hook also drops every database and login whose name the fixture issued in that JVM, then the per-JVM admin login. A JVM that is killed never runs the hook; the run script drops such leftover `hydrogen_test_admin_*` logins before the next run. `scripts/windows/run-tests.ps1` snapshots `sys.databases` and the server logins before and after each run and prints anything left behind. `-CleanLeaks` drops only those new leftovers, never anything that existed before the run.

## Preparing a box

1. Install a JDK 25 (e.g. `winget install --id EclipseAdoptium.Temurin.25.JDK --scope machine`) and Git (`winget install --id Git.Git --scope machine`).
2. In SQL Server Configuration Manager, or the registry under `HKLM\SOFTWARE\Microsoft\Microsoft SQL Server\MSSQL<nn>.<INSTANCE>\MSSQLServer`:
   - set `SuperSocketNetLib\Tcp\Enabled` to `1`;
   - set `Tcp\IPAll\TcpPort` to a fixed port such as `1433` and clear `TcpDynamicPorts`;
   - set `LoginMode` to `2` (mixed);
   - restart the SQL Server service.
   SQL Browser is not needed. Tests connect over loopback, so on a shared box bind TCP to loopback only: set `Tcp\ListenOnAllIPs` to `0`, enable only the `IPn` keys for `127.0.0.1` and `::1` with the fixed port, and disable the rest. Mixed mode plus a LAN-reachable port is otherwise exposed.
3. The Windows account that runs the tests must be a sysadmin on the instance. Local Administrators usually are, through `BUILTIN\Administrators`.
4. Clone with `git -c core.autocrlf=false clone ...`, because Git for Windows defaults to converting line endings. Tests compare checked-in text files byte for byte.

## Running

```powershell
.\scripts\windows\run-tests.ps1                                 # gradlew test --continue
.\scripts\windows\run-tests.ps1 :hydrogen-db:test :hydrogen-web:test
.\scripts\windows\run-tests.ps1 :hydrogen-db:test --tests 'org.hydrogen.db.lock.*'
.\scripts\windows\run-tests.ps1 -Port 14333 cleanTest test       # rerun tests Gradle considers up to date
```

The script finds Temurin 25 when `JAVA_HOME` is unset, sets `HYDROGEN_TEST_SQLSERVER_URL` for integrated auth on `127.0.0.1`, drops per-JVM logins a killed run left behind, reports other names with the fixture's `_<8 hex>` suffix, runs `gradlew.bat --continue`, and writes the log to `..\logs\gradle-<timestamp>.log`.

## SQL Server Express

Express caps a database at 10 GB, the buffer pool at about 1.4 GB, and the engine at 4 cores. It has no SQL Agent, and backup encryption and some other features are missing. The suite's databases are small, so only tests that use a missing feature fail because of Express.
