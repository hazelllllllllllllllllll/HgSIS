package org.hydrogen.db.test;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Shared SQL Server fixture for all modules.
 *
 * <p>By default it starts at most one SQL Server 2022 {@link MSSQLServerContainer} per JVM with
 * {@code .withReuse(true)} so local runs with {@code testcontainers.reuse.enable=true} reuse a warm container
 * across builds while CI workers still share a single container across every test class in the Gradle test
 * worker JVM.
 *
 * <p><b>External server mode.</b> When the environment variable {@code HYDROGEN_TEST_SQLSERVER_URL} (or the
 * system property {@code hydrogen.test.sqlserver.url}) is set, no container is started. The value is a
 * sysadmin JDBC URL such as {@code jdbc:sqlserver://localhost:14333;encrypt=true;trustServerCertificate=true}
 * and must name a TCP port, because tests receive {@link #host()} and {@link #mappedPort()}. Two ways to
 * authenticate:
 * <ul>
 *   <li>SQL auth: {@code HYDROGEN_TEST_SQLSERVER_USER} and {@code HYDROGEN_TEST_SQLSERVER_PASSWORD} name a
 *       sysadmin login, which every test then uses.</li>
 *   <li>Windows integrated auth: add {@code integratedSecurity=true} to the URL and leave the user unset. The
 *       fixture connects as the Windows account running the tests and creates a throwaway sysadmin SQL login
 *       ({@code hydrogen_test_admin_} plus 8 hex chars, random password) that {@link #username()} and
 *       {@link #password()} hand out, so every test works unchanged. The JVM drops it at exit. The server must
 *       allow SQL logins (mixed mode), because several tests create SQL logins and connect as them.</li>
 * </ul>
 *
 * <p>Tests isolate themselves by creating uniquely suffixed databases ({@link #createDatabase(String)})
 * and logins ({@link #uniqueIdentifier(String)}) and dropping them in {@code @AfterAll} via
 * {@link #dropDatabaseQuietly(String)} and {@link #dropLoginQuietly(String)}. Because an external server is
 * long-lived, in that mode a JVM shutdown hook also drops every database and login named by this fixture in
 * this JVM that is still present, so a test that skips its cleanup leaks nothing.
 */
public final class SharedSqlServer {

    private static final Logger log = LoggerFactory.getLogger(SharedSqlServer.class);

    public static final String IMAGE = "mcr.microsoft.com/mssql/server:2022-latest";
    /** Environment variable (or lower-case dotted system property) that switches to an external server. */
    public static final String EXTERNAL_URL_ENV = "HYDROGEN_TEST_SQLSERVER_URL";
    public static final String EXTERNAL_USER_ENV = "HYDROGEN_TEST_SQLSERVER_USER";
    public static final String EXTERNAL_PASSWORD_ENV = "HYDROGEN_TEST_SQLSERVER_PASSWORD";
    /** Prefix of the per-JVM sysadmin login created in integrated-auth mode. */
    public static final String BOOTSTRAP_LOGIN_PREFIX = "hydrogen_test_admin";

    private static final int SQL_SERVER_PORT = 1433;
    private static final int MAX_IDENTIFIER_LENGTH = 64;
    private static final int HEX_SUFFIX_LENGTH = 8;
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z0-9_]+");
    private static final Pattern EXTERNAL_URL =
            Pattern.compile("(?i)jdbc:sqlserver://([^:;\\\\/]+)(?:\\\\[^:;]*)?:(\\d+)(;.*)?");
    private static final Pattern INTEGRATED =
            Pattern.compile("(?i)(?:^|;)\\s*integratedSecurity\\s*=\\s*true\\s*(?:;|$)");
    private static final SecureRandom RANDOM = new SecureRandom();

    private static MSSQLServerContainer instance;
    private static External external;
    private static boolean externalResolved;
    /** Every database or login name this fixture handed out in this JVM (external mode sweeps them at exit). */
    private static final Set<String> issuedNames = ConcurrentHashMap.newKeySet();

    private SharedSqlServer() {}

    /**
     * Returns the lazily started shared SQL Server 2022 container.
     *
     * @throws IllegalStateException in external server mode, where no container exists
     */
    public static synchronized MSSQLServerContainer container() {
        if (external() != null) {
            throw new IllegalStateException(EXTERNAL_URL_ENV + " is set, so no SQL Server container is started");
        }
        if (instance == null) {
            MSSQLServerContainer container = new MSSQLServerContainer(IMAGE)
                    .acceptLicense()
                    .withReuse(true);
            container.start();
            instance = container;
        }
        return instance;
    }

    /** True when tests run against {@code HYDROGEN_TEST_SQLSERVER_URL} instead of a container. */
    public static boolean isExternal() {
        return external() != null;
    }

    public static String host() {
        External ext = external();
        return ext != null ? ext.host : container().getHost();
    }

    public static int mappedPort() {
        External ext = external();
        return ext != null ? ext.port : container().getMappedPort(SQL_SERVER_PORT);
    }

    public static String username() {
        External ext = external();
        return ext != null ? ext.username : container().getUsername();
    }

    public static String password() {
        External ext = external();
        return ext != null ? ext.password : container().getPassword();
    }

    /** Server-level JDBC URL (default {@code master} database) with TLS certificate trust enabled for local containers. */
    public static String serverJdbcUrl() {
        return "jdbc:sqlserver://" + host() + ":" + mappedPort()
                + ";encrypt=true;trustServerCertificate=true";
    }

    /** Database-scoped JDBC URL on the shared SQL Server. */
    public static String jdbcUrl(String dbName) {
        validateIdentifier(dbName, "dbName");
        return "jdbc:sqlserver://" + host() + ":" + mappedPort()
                + ";databaseName=" + dbName + ";encrypt=true;trustServerCertificate=true";
    }

    /** Unpooled {@link DataSource} pointing at {@code dbName} as the shared sysadmin login. */
    public static DataSource dataSource(String dbName) {
        return new DriverManagerDataSource(jdbcUrl(dbName), username(), password());
    }

    /**
     * Generates a validated unique SQL Server identifier ({@code prefix + "_" + 8 hex chars}, max 64 chars)
     * without creating any database object. Useful for per-run SQL logins or uncreated database probes.
     */
    public static String uniqueIdentifier(String prefix) {
        validatePrefix(prefix);
        String suffix = String.format("%08x", RANDOM.nextInt());
        String candidate = prefix + "_" + suffix;
        validateIdentifier(candidate, "identifier");
        issuedNames.add(candidate);
        return candidate;
    }

    /**
     * Creates a new uniquely named SQL Server database ({@code prefix + "_" + 8 hex chars}) on the shared
     * container and returns its name.
     */
    public static String createDatabase(String prefix) {
        validatePrefix(prefix);
        try (Connection connection = adminConnection();
                Statement statement = connection.createStatement()) {
            for (int attempt = 0; attempt < 5; attempt++) {
                String dbName = uniqueIdentifier(prefix);
                try (ResultSet existing = statement.executeQuery("SELECT DB_ID(N'" + dbName + "')")) {
                    if (existing.next() && existing.getObject(1) != null) {
                        issuedNames.remove(dbName);
                        continue;
                    }
                }
                statement.execute("CREATE DATABASE [" + dbName + "]");
                return dbName;
            }
            throw new IllegalStateException("Could not allocate a unique database name for prefix " + prefix);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create test database for prefix " + prefix, e);
        }
    }

    /**
     * Forcibly disconnects sessions and drops {@code dbName} if it exists. Logs and swallows cleanup errors
     * so {@code @AfterAll} never masks an underlying test failure.
     */
    public static void dropDatabaseQuietly(String dbName) {
        if (dbName == null || dbName.isBlank()) {
            return;
        }
        try {
            validateIdentifier(dbName, "dbName");
            if ("master".equalsIgnoreCase(dbName)
                    || "tempdb".equalsIgnoreCase(dbName)
                    || "model".equalsIgnoreCase(dbName)
                    || "msdb".equalsIgnoreCase(dbName)) {
                throw new IllegalArgumentException("Refusing to drop system database: " + dbName);
            }
            try (Connection connection = adminConnection();
                    Statement statement = connection.createStatement()) {
                try (ResultSet existing = statement.executeQuery("SELECT DB_ID(N'" + dbName + "')")) {
                    if (!existing.next() || existing.getObject(1) == null) {
                        return;
                    }
                }
                statement.execute("ALTER DATABASE [" + dbName + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE");
                statement.execute("DROP DATABASE IF EXISTS [" + dbName + "]");
                issuedNames.remove(dbName);
            }
        } catch (Exception e) {
            log.warn("Failed to drop test database {}: {}", dbName, e.getMessage());
        }
    }

    /**
     * Terminates any sessions authenticated as {@code loginName} and drops the server login if present.
     * Logs and swallows cleanup errors so {@code @AfterAll} never masks an underlying test failure.
     */
    public static void dropLoginQuietly(String loginName) {
        if (loginName == null || loginName.isBlank()) {
            return;
        }
        try {
            validateIdentifier(loginName, "loginName");
            if ("sa".equalsIgnoreCase(loginName)) {
                throw new IllegalArgumentException("Refusing to drop sa login");
            }
            External ext = external();
            if (ext != null && loginName.equalsIgnoreCase(ext.username)) {
                throw new IllegalArgumentException("Refusing to drop the shared test login " + loginName);
            }
            try (Connection connection = adminConnection();
                    Statement statement = connection.createStatement()) {
                List<Integer> spids = new ArrayList<>();
                try (ResultSet rs = statement.executeQuery(
                        "SELECT session_id FROM sys.dm_exec_sessions "
                                + "WHERE session_id <> @@SPID "
                                + "AND (login_name = N'" + loginName + "' OR original_login_name = N'" + loginName + "')")) {
                    while (rs.next()) {
                        spids.add(rs.getInt(1));
                    }
                }
                for (int spid : spids) {
                    try {
                        statement.execute("KILL " + spid);
                    } catch (SQLException ignored) {
                        // Session closed between query and KILL.
                    }
                }
                statement.execute("IF SUSER_ID(N'" + loginName + "') IS NOT NULL DROP LOGIN [" + loginName + "]");
            }
        } catch (Exception e) {
            log.warn("Failed to drop test login {}: {}", loginName, e.getMessage());
        }
    }

    private static void validatePrefix(String prefix) {
        validateIdentifier(prefix, "prefix");
        int maxPrefix = MAX_IDENTIFIER_LENGTH - 1 - HEX_SUFFIX_LENGTH;
        if (prefix.length() > maxPrefix) {
            throw new IllegalArgumentException(
                    "Database/login prefix must be at most " + maxPrefix + " characters, was " + prefix.length() + ": " + prefix);
        }
    }

    private static void validateIdentifier(String value, String label) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(label + " must not be null or empty");
        }
        if (value.length() > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException(
                    label + " must be at most " + MAX_IDENTIFIER_LENGTH + " characters, was " + value.length() + ": " + value);
        }
        if (!IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    label + " must match [a-zA-Z0-9_]+, was: " + value);
        }
    }

    /** A sysadmin connection to {@code master}: the external admin URL, or the container's {@code sa}. */
    private static Connection adminConnection() throws SQLException {
        External ext = external();
        if (ext == null) {
            return DriverManager.getConnection(serverJdbcUrl(), username(), password());
        }
        return ext.adminConnection();
    }

    private static synchronized External external() {
        if (!externalResolved) {
            String url = setting(EXTERNAL_URL_ENV);
            if (url != null) {
                External ext = new External(url, setting(EXTERNAL_USER_ENV), setting(EXTERNAL_PASSWORD_ENV));
                external = ext;
                Runtime.getRuntime().addShutdownHook(new Thread(ext::sweep, "shared-sql-server-sweep"));
            }
            externalResolved = true;
        }
        return external;
    }

    private static String setting(String envName) {
        String property = System.getProperty(envName.toLowerCase(Locale.ROOT).replace('_', '.'));
        String value = property != null ? property : System.getenv(envName);
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** An external, long-lived SQL Server named by {@code HYDROGEN_TEST_SQLSERVER_URL}. */
    private static final class External {
        private final String adminUrl;
        private final boolean integrated;
        private final String adminUser;
        private final String adminPassword;
        private final String host;
        private final int port;
        private final String username;
        private final String password;
        private final boolean bootstrapped;

        External(String url, String user, String pass) {
            Matcher m = EXTERNAL_URL.matcher(url);
            if (!m.matches()) {
                throw new IllegalStateException(EXTERNAL_URL_ENV
                        + " must look like jdbc:sqlserver://host:port;... with an explicit TCP port");
            }
            this.adminUrl = url;
            this.host = m.group(1);
            this.port = Integer.parseInt(m.group(2));
            this.integrated = m.group(3) != null && INTEGRATED.matcher(m.group(3)).find();
            if (!integrated && (user == null || pass == null)) {
                throw new IllegalStateException(EXTERNAL_USER_ENV + " and " + EXTERNAL_PASSWORD_ENV
                        + " are required unless " + EXTERNAL_URL_ENV + " has integratedSecurity=true");
            }
            this.adminUser = integrated ? null : user;
            this.adminPassword = integrated ? null : pass;
            if (user != null && pass != null) {
                this.username = user;
                this.password = pass;
                this.bootstrapped = false;
            } else {
                this.username = BOOTSTRAP_LOGIN_PREFIX + "_" + String.format("%08x", RANDOM.nextInt());
                this.password = randomPassword();
                this.bootstrapped = true;
                createBootstrapLogin();
            }
            log.info("Using external SQL Server {}:{} ({} auth{})", host, port, integrated ? "integrated" : "SQL",
                    bootstrapped ? ", per-JVM login " + username : "");
        }

        Connection adminConnection() throws SQLException {
            return integrated ? DriverManager.getConnection(adminUrl) : DriverManager.getConnection(adminUrl, adminUser, adminPassword);
        }

        private void createBootstrapLogin() {
            boolean created = false;
            try (Connection connection = adminConnection(); Statement statement = connection.createStatement()) {
                statement.execute("CREATE LOGIN [" + username + "] WITH PASSWORD = N'" + password
                        + "', CHECK_POLICY = OFF, CHECK_EXPIRATION = OFF");
                created = true;
                statement.execute("ALTER SERVER ROLE [sysadmin] ADD MEMBER [" + username + "]");
            } catch (SQLException e) {
                if (created) {
                    dropBootstrapLogin();
                }
                throw new IllegalStateException("Could not create the per-JVM test login over integrated auth at "
                        + host + ":" + port + " (is the Windows account running the tests a sysadmin?)", e);
            }
            String sqlAuthUrl = "jdbc:sqlserver://" + host + ":" + port + ";encrypt=true;trustServerCertificate=true";
            try (Connection probe = DriverManager.getConnection(sqlAuthUrl, username, password)) {
                probe.isValid(5);
            } catch (SQLException e) {
                dropBootstrapLogin();
                throw new IllegalStateException("SQL Server at " + host + ":" + port + " refused the SQL login "
                        + username + "; the test suite needs SQL Server and Windows Authentication mode (mixed mode)",
                        e);
            }
        }

        /** Shutdown hook: drop whatever this JVM named and left behind, then the per-JVM login. */
        void sweep() {
            for (String name : issuedNames) {
                dropDatabaseQuietly(name);
                dropLoginQuietly(name);
            }
            if (bootstrapped) {
                dropBootstrapLogin();
            }
        }

        private void dropBootstrapLogin() {
            try (Connection connection = adminConnection(); Statement statement = connection.createStatement()) {
                List<Integer> spids = new ArrayList<>();
                try (ResultSet rs = statement.executeQuery("SELECT session_id FROM sys.dm_exec_sessions "
                        + "WHERE session_id <> @@SPID AND (login_name = N'" + username + "' OR original_login_name = N'"
                        + username + "')")) {
                    while (rs.next()) {
                        spids.add(rs.getInt(1));
                    }
                }
                for (int spid : spids) {
                    try {
                        statement.execute("KILL " + spid);
                    } catch (SQLException ignored) {
                        // Session closed between query and KILL.
                    }
                }
                statement.execute("IF SUSER_ID(N'" + username + "') IS NOT NULL DROP LOGIN [" + username + "]");
            } catch (Exception e) {
                log.warn("Failed to drop per-JVM test login {}: {}", username, e.getMessage());
            }
        }

        private static String randomPassword() {
            String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
            StringBuilder sb = new StringBuilder("Hy9!");
            for (int i = 0; i < 28; i++) {
                sb.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
            }
            return sb.toString();
        }
    }
}
