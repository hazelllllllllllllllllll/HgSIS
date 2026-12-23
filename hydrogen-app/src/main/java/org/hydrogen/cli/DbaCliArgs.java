package org.hydrogen.cli;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared POSIX/GNU option parser, exit-code contract, and Jackson 3 JSON serializer for all six online
 * DBA &amp; operations commands invoked via {@code java -jar hydrogen-app.jar <command>}.
 *
 * <p>Security invariants enforced before any database connection is opened:
 * <ul>
 *   <li>Raw credential flags ({@code --password}, {@code --pass}, {@code --secret}, {@code --pwd},
 *       {@code -p}, and variants) are strictly refused with exit code {@code 2} so secrets never appear
 *       in shell history or process argument tables.</li>
 *   <li>JSON serialization uses Jackson 3 ({@code tools.jackson.*}) exclusively.</li>
 *   <li>POSIX exit codes: {@code 0} healthy/clean, {@code 1} finding/drift/unhealthy, {@code 2}
 *       usage/configuration/connection error.</li>
 * </ul>
 */
public final class DbaCliArgs {

    public static final int EXIT_OK = 0;
    public static final int EXIT_FINDING = 1;
    public static final int EXIT_USAGE_OR_CONNECTION = 2;

    static final JsonMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();

    private static final Set<String> FORBIDDEN_CREDENTIAL_FLAGS = Set.of(
            "password",
            "pass",
            "secret",
            "pwd",
            "sql-password",
            "db-password",
            "control-password",
            "storepass",
            "keypass",
            "truststore-password");

    private static final Pattern JDBC_SECRET_PARAM = Pattern.compile("(?i)(password|pwd)\\s*=\\s*[^;]*");

    private final boolean help;
    private final Set<String> flags;
    private final Map<String, List<String>> values;

    private DbaCliArgs(boolean help, Set<String> flags, Map<String, List<String>> values) {
        this.help = help;
        this.flags = Set.copyOf(flags);
        this.values = Map.copyOf(values);
    }

    /**
     * Parses CLI arguments starting at {@code startIndex}, enforcing forbidden credential flag checks
     * and supporting {@code --flag}, {@code --name value}, {@code --name=value}, and {@code -h}/{@code --help}.
     */
    public static DbaCliArgs parse(
            String[] args,
            int startIndex,
            Set<String> knownFlags,
            Set<String> singleValueOptions,
            Set<String> repeatableOptions) {
        Set<String> seenFlags = new LinkedHashSet<>();
        Map<String, List<String>> seenValues = new LinkedHashMap<>();

        for (int i = startIndex; i < args.length; i++) {
            String token = args[i];
            if (token == null || token.isEmpty()) {
                throw new UsageException("Unexpected empty argument.");
            }
            if ("-h".equals(token) || "--help".equals(token)) {
                return new DbaCliArgs(true, Set.of(), Map.of());
            }
            if (isForbiddenShortPasswordFlag(token)) {
                throw forbiddenCredentialException("-p");
            }
            if (!token.startsWith("--") || token.length() <= 2) {
                throw new UsageException("Unexpected argument '" + token + "'. Use --option value or --option=value.");
            }

            String name;
            String inlineValue;
            int eq = token.indexOf('=');
            if (eq >= 0) {
                name = token.substring(2, eq);
                inlineValue = token.substring(eq + 1);
            } else {
                name = token.substring(2);
                inlineValue = null;
            }

            String normalizedName = name.toLowerCase(Locale.ROOT);
            if (FORBIDDEN_CREDENTIAL_FLAGS.contains(normalizedName)) {
                throw forbiddenCredentialException("--" + name);
            }

            if (knownFlags.contains(name)) {
                if (inlineValue != null) {
                    throw new UsageException("Flag --" + name + " does not accept a value.");
                }
                seenFlags.add(name);
            } else if (singleValueOptions.contains(name) || repeatableOptions.contains(name)) {
                String val;
                if (inlineValue != null) {
                    val = inlineValue;
                } else {
                    if (i + 1 >= args.length) {
                        throw new UsageException("Missing value for --" + name + ".");
                    }
                    val = args[++i];
                }
                List<String> bucket = seenValues.computeIfAbsent(name, ignored -> new ArrayList<>());
                if (singleValueOptions.contains(name) && !bucket.isEmpty()) {
                    throw new UsageException("Option --" + name + " may only be specified once.");
                }
                bucket.add(val);
            } else {
                throw new UsageException("Unknown option --" + name + ".");
            }
        }
        return new DbaCliArgs(false, seenFlags, seenValues);
    }

    private static boolean isForbiddenShortPasswordFlag(String token) {
        return "-p".equals(token) || token.startsWith("-p=");
    }

    private static UsageException forbiddenCredentialException(String flagName) {
        return new UsageException(
                "Direct credential flag '" + flagName + "' is forbidden. "
                        + "Supply secrets via --password-env <ENV_VAR>, environment variable HYDROGEN_SQL_PASSWORD, "
                        + "or integrated authentication (integratedSecurity=true).");
    }

    public boolean help() {
        return help;
    }

    public boolean hasFlag(String name) {
        return flags.contains(name);
    }

    public String optional(String name) {
        List<String> list = values.get(name);
        return list == null || list.isEmpty() ? null : list.getFirst();
    }

    public String optionalOrDefault(String name, String defaultValue) {
        String val = optional(name);
        return val == null || val.isBlank() ? defaultValue : val.strip();
    }

    public String require(String name) {
        String val = optional(name);
        if (val == null || val.isBlank()) {
            throw new UsageException("Missing required option --" + name + ".");
        }
        return val.strip();
    }

    public List<String> all(String name) {
        List<String> list = values.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public int optionalInt(String name, int defaultValue, int min, int max) {
        String raw = optional(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.strip());
            if (parsed < min || parsed > max) {
                throw new UsageException(
                        "Option --" + name + " must be between " + min + " and " + max + ", got " + parsed + ".");
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new UsageException("Option --" + name + " must be an integer, got '" + raw + "'.");
        }
    }

    public long optionalLong(String name, long defaultValue, long min, long max) {
        String raw = optional(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(raw.strip());
            if (parsed < min || parsed > max) {
                throw new UsageException(
                        "Option --" + name + " must be between " + min + " and " + max + ", got " + parsed + ".");
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new UsageException("Option --" + name + " must be an integer, got '" + raw + "'.");
        }
    }

    /** Writes {@code payload} as formatted JSON using Jackson 3. */
    public static void writeJson(PrintStream out, Object payload) {
        out.println(JSON.writeValueAsString(payload));
    }

    /** Masks any embedded password properties inside a JDBC URL before diagnostics or logs. */
    public static String redactJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null) {
            return null;
        }
        return JDBC_SECRET_PARAM.matcher(jdbcUrl).replaceAll("$1=****");
    }

    /** Produces a single-line error description with any JDBC credential substrings stripped. */
    public static String safeErrorMessage(Throwable error) {
        if (error == null) {
            return "unknown error";
        }
        String raw = error.getMessage();
        if (raw == null || raw.isBlank()) {
            return error.getClass().getSimpleName();
        }
        String firstLine = raw.lines().findFirst().orElse(raw).strip();
        return redactJdbcUrl(firstLine);
    }

    /** Thrown for CLI usage, validation, or security policy violations (maps to POSIX exit code 2). */
    public static final class UsageException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public UsageException(String message) {
            super(message);
        }
    }
}
