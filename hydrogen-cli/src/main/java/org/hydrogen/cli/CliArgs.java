package org.hydrogen.cli;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Minimal, dependency-free POSIX/GNU long-option parser supporting {@code --flag}, {@code --name value},
 * {@code --name=value}, and {@code -h}/{@code --help}.
 */
final class CliArgs {

    private static final Set<String> FORBIDDEN_SECRET_FLAGS = Set.of(
            "storepass", "password", "truststore-password", "keypass");

    private final boolean help;
    private final Set<String> flags;
    private final Map<String, List<String>> values;

    private CliArgs(boolean help, Set<String> flags, Map<String, List<String>> values) {
        this.help = help;
        this.flags = Set.copyOf(flags);
        this.values = Map.copyOf(values);
    }

    static CliArgs parse(
            String[] args,
            int startIndex,
            Set<String> knownFlags,
            Set<String> singleValueOptions,
            Set<String> repeatableOptions) {
        Set<String> seenFlags = new LinkedHashSet<>();
        Map<String, List<String>> seenValues = new LinkedHashMap<>();

        for (int i = startIndex; i < args.length; i++) {
            String token = args[i];
            if ("-h".equals(token) || "--help".equals(token)) {
                return new CliArgs(true, Set.of(), Map.of());
            }
            if (!token.startsWith("--") || token.length() <= 2) {
                throw new UsageException("Unexpected argument '" + token + "'.");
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

            if (FORBIDDEN_SECRET_FLAGS.contains(name)) {
                throw new UsageException(
                        "Direct password flag --" + name + " is forbidden; pass secrets via --storepass-env <ENV_VAR>.");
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
                List<String> bucket = seenValues.computeIfAbsent(name, k -> new ArrayList<>());
                if (singleValueOptions.contains(name) && !bucket.isEmpty()) {
                    throw new UsageException("Option --" + name + " may only be specified once.");
                }
                bucket.add(val);
            } else {
                throw new UsageException("Unknown option --" + name + ".");
            }
        }
        return new CliArgs(false, seenFlags, seenValues);
    }

    boolean help() {
        return help;
    }

    boolean hasFlag(String name) {
        return flags.contains(name);
    }

    String optional(String name) {
        List<String> list = values.get(name);
        return list == null || list.isEmpty() ? null : list.getFirst();
    }

    String require(String name) {
        String val = optional(name);
        if (val == null || val.isBlank()) {
            throw new UsageException("Missing required option --" + name + ".");
        }
        return val;
    }

    List<String> all(String name) {
        List<String> list = values.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    static final class UsageException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }
}
