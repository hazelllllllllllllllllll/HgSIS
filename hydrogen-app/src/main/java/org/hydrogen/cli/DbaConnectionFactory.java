package org.hydrogen.cli;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * Secure JDBC configuration validator and connection factory for online DBA CLI commands.
 *
 * <p>Enforces:
 * <ul>
 *   <li>TLS encryption ({@code encrypt=true}, {@code encrypt=strict}, or {@code encrypt=mandatory}) on
 *       every SQL Server JDBC URL; rejects {@code encrypt=false} or missing {@code encrypt} with exit
 *       code {@code 2}.</li>
 *   <li>Environment-sourced credentials ({@code --password-env <ENV_VAR>} or {@code HYDROGEN_SQL_PASSWORD})
 *       or integrated authentication ({@code integratedSecurity=true}).</li>
 *   <li>Injectable {@link ConnectionSupplier} and {@link TargetConnectionOpener} seams so unit tests
 *       exercise exit codes {@code 0}, {@code 1}, and {@code 2} deterministically without a live server.</li>
 * </ul>
 */
public final class DbaConnectionFactory {

    public static final String ENV_SQL_URL = "HYDROGEN_SQL_URL";
    public static final String ENV_SQL_USER = "HYDROGEN_SQL_USER";
    public static final String ENV_SQL_PASSWORD = "HYDROGEN_SQL_PASSWORD";

    public static final String ENV_CONTROL_SQL_URL = "HYDROGEN_CONTROL_SQL_URL";
    public static final String ENV_CONTROL_SQL_USER = "HYDROGEN_CONTROL_SQL_USER";
    public static final String ENV_CONTROL_SQL_PASSWORD = "HYDROGEN_CONTROL_SQL_PASSWORD";

    private static final Pattern SAFE_DB_NAME = Pattern.compile("^[A-Za-z0-9_]{1,128}$");
    private static final Pattern DB_PROP_PATTERN =
            Pattern.compile("(?i);\\s*(?:databaseName|database)\\s*=[^;]*");

    private DbaConnectionFactory() {}

    /** Zero-arg JDBC connection supplier seam for deterministic testing and command execution. */
    @FunctionalInterface
    public interface ConnectionSupplier {
        Connection open() throws SQLException;
    }

    /** Target-aware connection opener seam supporting multi-database commands and rehearsals. */
    @FunctionalInterface
    public interface TargetConnectionOpener {
        /**
         * Opens an unpooled JDBC connection for {@code config}.
         *
         * @param config validated connection settings
         * @param overrideDatabase optional database name override ({@code null} keeps URL's database,
         *        empty string {@code ""} strips {@code databaseName} to connect to default {@code master})
         */
        Connection open(ConnectionConfig config, String overrideDatabase) throws SQLException;
    }

    /** Validated JDBC connection specification. {@link #toString()} always redacts secrets. */
    public record ConnectionConfig(
            String jdbcUrl,
            String username,
            String password,
            boolean integratedSecurity) {

        public ConnectionConfig {
            validateJdbcUrl(jdbcUrl);
            if (!integratedSecurity && (username == null || username.isBlank())) {
                throw new DbaCliArgs.UsageException(
                        "Database username is required unless integratedSecurity=true is set on the JDBC URL.");
            }
            if (!integratedSecurity && (password == null || password.isEmpty())) {
                throw new DbaCliArgs.UsageException(
                        "Database password is required via --password-env <ENV_VAR> or " + ENV_SQL_PASSWORD
                                + " unless integratedSecurity=true is set on the JDBC URL.");
            }
        }

        @Override
        public String toString() {
            return "ConnectionConfig[jdbcUrl=" + DbaCliArgs.redactJdbcUrl(jdbcUrl)
                    + ", username=" + username
                    + ", password=****, integratedSecurity=" + integratedSecurity + "]";
        }
    }

    /** Default opener backed by {@link DriverManager#getConnection}. */
    public static TargetConnectionOpener defaultOpener() {
        return DbaConnectionFactory::openConnection;
    }

    /** Wraps a single {@link ConnectionSupplier} as a {@link TargetConnectionOpener}. */
    public static TargetConnectionOpener fromSupplier(ConnectionSupplier supplier) {
        Objects.requireNonNull(supplier, "supplier");
        return (config, overrideDatabase) -> supplier.open();
    }

    /** Wraps a {@link DataSource} as a {@link TargetConnectionOpener}. */
    public static TargetConnectionOpener fromDataSource(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        return (config, overrideDatabase) -> dataSource.getConnection();
    }

    /**
     * Resolves primary district SQL Server connection settings from CLI options with environment fallbacks
     * ({@code HYDROGEN_SQL_URL}, {@code HYDROGEN_SQL_USER}, {@code HYDROGEN_SQL_PASSWORD}).
     */
    public static ConnectionConfig resolvePrimary(DbaCliArgs args, Function<String, String> env) {
        return resolve(
                args,
                env,
                "url",
                ENV_SQL_URL,
                "user",
                ENV_SQL_USER,
                "password-env",
                ENV_SQL_PASSWORD);
    }

    /**
     * Resolves optional primary connection settings, returning {@code null} when neither {@code --url}
     * nor {@code HYDROGEN_SQL_URL} is supplied.
     */
    public static ConnectionConfig resolveOptionalPrimary(DbaCliArgs args, Function<String, String> env) {
        String rawUrl = firstNonBlank(args.optional("url"), env.apply(ENV_SQL_URL));
        if (rawUrl == null) {
            return null;
        }
        return resolvePrimary(args, env);
    }

    /**
     * Resolves multi-tenant control database connection settings from {@code --control-url} /
     * {@code --control-user} / {@code --control-password-env} with fallbacks to control and primary env vars.
     */
    public static ConnectionConfig resolveControl(DbaCliArgs args, Function<String, String> env) {
        String url = firstNonBlank(args.optional("control-url"), env.apply(ENV_CONTROL_SQL_URL));
        if (url == null) {
            throw new DbaCliArgs.UsageException(
                    "Missing control database JDBC URL: pass --control-url <jdbc-url> or set "
                            + ENV_CONTROL_SQL_URL + ".");
        }
        validateJdbcUrl(url);
        boolean integrated = isIntegratedSecurity(url);
        String user = firstNonBlank(
                args.optional("control-user"),
                args.optional("user"),
                env.apply(ENV_CONTROL_SQL_USER),
                env.apply(ENV_SQL_USER));

        String passwordEnvName = firstNonBlank(args.optional("control-password-env"), args.optional("password-env"));
        String password;
        if (passwordEnvName != null) {
            password = env.apply(passwordEnvName);
            if (password == null || password.isEmpty()) {
                throw new DbaCliArgs.UsageException(
                        "Password environment variable '" + passwordEnvName + "' is not set or empty.");
            }
        } else {
            password = firstNonEmpty(env.apply(ENV_CONTROL_SQL_PASSWORD), env.apply(ENV_SQL_PASSWORD));
        }

        if (!integrated && (user == null || password == null)) {
            throw new DbaCliArgs.UsageException(
                    "Control database credentials required: pass --control-user and --control-password-env <ENV_VAR> "
                            + "(or set " + ENV_CONTROL_SQL_USER + "/" + ENV_CONTROL_SQL_PASSWORD
                            + "), or enable integratedSecurity=true.");
        }
        return new ConnectionConfig(url, user, password, integrated);
    }

    public static ConnectionConfig resolve(
            DbaCliArgs args,
            Function<String, String> env,
            String urlOption,
            String defaultUrlEnv,
            String userOption,
            String defaultUserEnv,
            String passwordEnvOption,
            String defaultPasswordEnv) {
        Objects.requireNonNull(args, "args");
        Objects.requireNonNull(env, "env");

        String url = firstNonBlank(args.optional(urlOption), env.apply(defaultUrlEnv));
        if (url == null) {
            throw new DbaCliArgs.UsageException(
                    "Missing JDBC URL: pass --" + urlOption + " <jdbc-url> or set " + defaultUrlEnv + ".");
        }
        validateJdbcUrl(url);
        boolean integrated = isIntegratedSecurity(url);

        String user = firstNonBlank(args.optional(userOption), env.apply(defaultUserEnv));
        String passwordEnvName = args.optional(passwordEnvOption);
        String password;
        if (passwordEnvName != null) {
            if (passwordEnvName.isBlank()) {
                throw new DbaCliArgs.UsageException("Option --" + passwordEnvOption + " must name an environment variable.");
            }
            password = env.apply(passwordEnvName.strip());
            if (password == null || password.isEmpty()) {
                throw new DbaCliArgs.UsageException(
                        "Password environment variable '" + passwordEnvName.strip() + "' is not set or empty.");
            }
        } else {
            password = env.apply(defaultPasswordEnv);
        }

        if (!integrated && (user == null || password == null || password.isEmpty())) {
            throw new DbaCliArgs.UsageException(
                    "Database credentials required: pass --" + userOption + " and --" + passwordEnvOption
                            + " <ENV_VAR> (or set " + defaultUserEnv + " and " + defaultPasswordEnv
                            + "), or use integrated authentication (integratedSecurity=true).");
        }
        return new ConnectionConfig(url, user, password, integrated);
    }

    /**
     * Validates a SQL Server JDBC URL. Refuses blank URLs, non-JDBC URLs, {@code encrypt=false},
     * {@code encrypt=optional}, or SQL Server URLs that omit {@code encrypt=true}.
     */
    public static void validateJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new DbaCliArgs.UsageException("JDBC URL must not be blank.");
        }
        String trimmed = jdbcUrl.strip();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("jdbc:")) {
            throw new DbaCliArgs.UsageException("Invalid JDBC URL (must start with 'jdbc:'): " + DbaCliArgs.redactJdbcUrl(trimmed));
        }
        if (lower.startsWith("jdbc:sqlserver:")) {
            Map<String, String> props = parseSqlServerProperties(trimmed);
            String encrypt = props.get("encrypt");
            if (encrypt == null) {
                throw new DbaCliArgs.UsageException(
                        "SQL Server JDBC URL must enforce TLS encryption with encrypt=true (or encrypt=strict).");
            }
            String normEncrypt = encrypt.strip().toLowerCase(Locale.ROOT);
            if ("false".equals(normEncrypt) || "no".equals(normEncrypt) || "0".equals(normEncrypt)
                    || "optional".equals(normEncrypt)) {
                throw new DbaCliArgs.UsageException(
                        "Refusing insecure SQL Server JDBC URL with encrypt=" + encrypt
                                + "; encrypt=true (or encrypt=strict) is mandatory.");
            }
            if (!"true".equals(normEncrypt) && !"strict".equals(normEncrypt) && !"mandatory".equals(normEncrypt)) {
                throw new DbaCliArgs.UsageException(
                        "Unsupported SQL Server encrypt value '" + encrypt + "'; use encrypt=true or encrypt=strict.");
            }
        }
    }

    /** Returns {@code true} when {@code integratedSecurity=true} is set on the JDBC URL. */
    public static boolean isIntegratedSecurity(String jdbcUrl) {
        if (jdbcUrl == null) {
            return false;
        }
        Map<String, String> props = parseSqlServerProperties(jdbcUrl);
        String val = props.get("integratedsecurity");
        return val != null && "true".equalsIgnoreCase(val.strip());
    }

    /** Extracts the {@code databaseName} (or {@code database}) property from a SQL Server JDBC URL, if present. */
    public static String extractDatabaseName(String jdbcUrl) {
        if (jdbcUrl == null) {
            return null;
        }
        Map<String, String> props = parseSqlServerProperties(jdbcUrl);
        String name = props.get("databasename");
        if (name == null || name.isBlank()) {
            name = props.get("database");
        }
        return name == null || name.isBlank() ? null : name.strip();
    }

    /**
     * Rewrites the {@code databaseName} property of a SQL Server JDBC URL.
     *
     * <ul>
     *   <li>{@code overrideDatabase == null}: returns {@code jdbcUrl} unchanged.</li>
     *   <li>{@code overrideDatabase.isEmpty()}: removes any {@code databaseName}/{@code database} property
     *       so SQL Server connects to the login's default database ({@code master}).</li>
     *   <li>non-empty: validates {@code [A-Za-z0-9_]{1,128}} and replaces or appends {@code databaseName=...}.</li>
     * </ul>
     */
    public static String withDatabase(String jdbcUrl, String overrideDatabase) {
        validateJdbcUrl(jdbcUrl);
        if (overrideDatabase == null) {
            return jdbcUrl;
        }
        String stripped = DB_PROP_PATTERN.matcher(jdbcUrl).replaceAll("");
        if (overrideDatabase.isEmpty()) {
            return stripped;
        }
        if (!SAFE_DB_NAME.matcher(overrideDatabase).matches()) {
            throw new DbaCliArgs.UsageException("Invalid SQL Server database name: '" + overrideDatabase + "'.");
        }
        if (stripped.endsWith(";")) {
            return stripped + "databaseName=" + overrideDatabase;
        }
        return stripped + ";databaseName=" + overrideDatabase;
    }

    /** Opens an unpooled JDBC connection using {@link DriverManager}. */
    public static Connection openConnection(ConnectionConfig config, String overrideDatabase) throws SQLException {
        Objects.requireNonNull(config, "config");
        String targetUrl = withDatabase(config.jdbcUrl(), overrideDatabase);
        if (config.integratedSecurity() && (config.username() == null || config.username().isBlank())) {
            return DriverManager.getConnection(targetUrl);
        }
        return DriverManager.getConnection(targetUrl, config.username(), config.password());
    }

    /** Creates a minimal unpooled {@link DataSource} backed by a {@link ConnectionSupplier}. */
    public static DataSource toDataSource(ConnectionSupplier supplier) {
        Objects.requireNonNull(supplier, "supplier");
        return new DataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                return supplier.open();
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return supplier.open();
            }

            @Override
            public PrintWriter getLogWriter() {
                return null;
            }

            @Override
            public void setLogWriter(PrintWriter out) {}

            @Override
            public void setLoginTimeout(int seconds) {}

            @Override
            public int getLoginTimeout() {
                return 0;
            }

            @Override
            public Logger getParentLogger() throws SQLFeatureNotSupportedException {
                throw new SQLFeatureNotSupportedException("Parent logger not supported");
            }

            @Override
            public <T> T unwrap(Class<T> iface) throws SQLException {
                if (iface.isInstance(this)) {
                    return iface.cast(this);
                }
                throw new SQLException("Not a wrapper for " + iface.getName());
            }

            @Override
            public boolean isWrapperFor(Class<?> iface) {
                return iface.isInstance(this);
            }
        };
    }

    static Map<String, String> parseSqlServerProperties(String jdbcUrl) {
        Map<String, String> props = new LinkedHashMap<>();
        int semi = jdbcUrl.indexOf(';');
        if (semi < 0) {
            return props;
        }
        String[] parts = jdbcUrl.substring(semi + 1).split(";");
        for (String part : parts) {
            if (part.isBlank()) {
                continue;
            }
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).strip().toLowerCase(Locale.ROOT);
            String val = part.substring(eq + 1).strip();
            props.put(key, val);
        }
        return props;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.strip();
            }
        }
        return null;
    }

    private static String firstNonEmpty(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isEmpty()) {
                return c;
            }
        }
        return null;
    }
}
