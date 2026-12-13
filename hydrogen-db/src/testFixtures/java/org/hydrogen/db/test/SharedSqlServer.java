package org.hydrogen.db.test;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mssqlserver.MSSQLServerContainer;

/**
 * Shared warm SQL Server 2022 Testcontainers fixture for all modules.
 *
 * <p>Starts at most one {@link MSSQLServerContainer} per JVM with {@code .withReuse(true)} so local runs
 * with {@code testcontainers.reuse.enable=true} reuse a warm container across builds while CI workers
 * still share a single container across every test class in the Gradle test worker JVM.
 *
 * <p>Tests isolate themselves by creating uniquely suffixed databases ({@link #createDatabase(String)})
 * and logins ({@link #uniqueIdentifier(String)}) and dropping them in {@code @AfterAll} via
 * {@link #dropDatabaseQuietly(String)} and {@link #dropLoginQuietly(String)}.
 */
public final class SharedSqlServer {

    private static final Logger log = LoggerFactory.getLogger(SharedSqlServer.class);

    public static final String IMAGE = "mcr.microsoft.com/mssql/server:2022-latest";
    private static final int SQL_SERVER_PORT = 1433;
    private static final int MAX_IDENTIFIER_LENGTH = 64;
    private static final int HEX_SUFFIX_LENGTH = 8;
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z0-9_]+");
    private static final SecureRandom RANDOM = new SecureRandom();

    private static MSSQLServerContainer instance;

    private SharedSqlServer() {}

    /** Returns the lazily started shared SQL Server 2022 container. */
    public static synchronized MSSQLServerContainer container() {
        if (instance == null) {
            MSSQLServerContainer container = new MSSQLServerContainer(IMAGE)
                    .acceptLicense()
                    .withReuse(true);
            container.start();
            instance = container;
        }
        return instance;
    }

    public static String host() {
        return container().getHost();
    }

    public static int mappedPort() {
        return container().getMappedPort(SQL_SERVER_PORT);
    }

    public static String username() {
        return container().getUsername();
    }

    public static String password() {
        return container().getPassword();
    }

    /** Server-level JDBC URL (default {@code master} database) with TLS certificate trust enabled for local containers. */
    public static String serverJdbcUrl() {
        return "jdbc:sqlserver://" + host() + ":" + mappedPort()
                + ";encrypt=true;trustServerCertificate=true";
    }

    /** Database-scoped JDBC URL on the shared SQL Server container. */
    public static String jdbcUrl(String dbName) {
        validateIdentifier(dbName, "dbName");
        return "jdbc:sqlserver://" + host() + ":" + mappedPort()
                + ";databaseName=" + dbName + ";encrypt=true;trustServerCertificate=true";
    }

    /** Unpooled {@link DataSource} pointing at {@code dbName} as the container's {@code sa} login. */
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
        return candidate;
    }

    /**
     * Creates a new uniquely named SQL Server database ({@code prefix + "_" + 8 hex chars}) on the shared
     * container and returns its name.
     */
    public static String createDatabase(String prefix) {
        validatePrefix(prefix);
        try (Connection connection = DriverManager.getConnection(serverJdbcUrl(), username(), password());
                Statement statement = connection.createStatement()) {
            for (int attempt = 0; attempt < 5; attempt++) {
                String dbName = uniqueIdentifier(prefix);
                try (ResultSet existing = statement.executeQuery("SELECT DB_ID(N'" + dbName + "')")) {
                    if (existing.next() && existing.getObject(1) != null) {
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
            try (Connection connection = DriverManager.getConnection(serverJdbcUrl(), username(), password());
                    Statement statement = connection.createStatement()) {
                try (ResultSet existing = statement.executeQuery("SELECT DB_ID(N'" + dbName + "')")) {
                    if (!existing.next() || existing.getObject(1) == null) {
                        return;
                    }
                }
                statement.execute("ALTER DATABASE [" + dbName + "] SET SINGLE_USER WITH ROLLBACK IMMEDIATE");
                statement.execute("DROP DATABASE IF EXISTS [" + dbName + "]");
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
            try (Connection connection = DriverManager.getConnection(serverJdbcUrl(), username(), password());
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
}
