package org.hydrogen.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The command-line side of {@code hydrogen-app.jar}: commands that do a job and exit instead of starting the server.
 *
 * <p>{@code HydrogenApplication.main} asks {@link #isCliCommand} first and, for a command, never starts Spring
 * or Tomcat, so a command needs no database and no configuration. This is a plain class, not a bean.
 *
 * <pre>
 * java -jar hydrogen-app.jar generate-iis-config --backend-port=8080 [--backend-host=127.0.0.1]
 *         [--out=web.config] [--script-out=iis-setup.ps1 [--app-pool=HydrogenSIS]]
 * </pre>
 */
public final class HydrogenCliRunner {

    static final String GENERATE_IIS_CONFIG = "generate-iis-config";
    static final String DEFAULT_OUT = "web.config";
    static final String DEFAULT_APP_POOL = "HydrogenSIS";

    private static final int USAGE_ERROR = 2;
    private static final int IO_ERROR = 1;
    private static final Set<String> IIS_OPTIONS = Set.of("backend-port", "backend-host", "out", "script-out", "app-pool");

    private HydrogenCliRunner() {}

    /** True only when the first argument is exactly a command name; Spring's own {@code --options} never are. */
    public static boolean isCliCommand(String[] args) {
        return args != null && args.length > 0 && GENERATE_IIS_CONFIG.equals(args[0]);
    }

    /** Runs the command in {@code args[0]} and returns the process exit code: 0 done, 1 file error, 2 bad usage. */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (!isCliCommand(args)) {
            err.println("Unknown command. Available: " + GENERATE_IIS_CONFIG);
            return USAGE_ERROR;
        }
        return generateIisConfig(args, out, err);
    }

    private static int generateIisConfig(String[] args, PrintStream out, PrintStream err) {
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            int equals = arg.indexOf('=');
            if (!arg.startsWith("--") || equals < 3) {
                err.println("Unexpected argument '" + arg + "'. Write options as --name=value.");
                return USAGE_ERROR;
            }
            String name = arg.substring(2, equals);
            if (!IIS_OPTIONS.contains(name)) {
                err.println("Unknown option --" + name + ". Known: --backend-port, --backend-host, --out, --script-out, --app-pool.");
                return USAGE_ERROR;
            }
            options.put(name, arg.substring(equals + 1));
        }
        if (options.containsKey("app-pool") && !options.containsKey("script-out")) {
            err.println("--app-pool only applies together with --script-out.");
            return USAGE_ERROR;
        }

        String portText = options.get("backend-port");
        if (portText == null) {
            err.println("--backend-port is required: the port Hydrogen listens on, for example --backend-port=8080.");
            return USAGE_ERROR;
        }
        String webConfig;
        String script = null;
        try {
            int port = Integer.parseInt(portText.strip());
            webConfig = IisConfigGenerator.generateWebConfig(port, options.get("backend-host"));
            if (options.containsKey("script-out")) {
                script = IisConfigGenerator.generateServerSettingsScript() + System.lineSeparator()
                        + IisConfigGenerator.generateAppPoolScript(options.getOrDefault("app-pool", DEFAULT_APP_POOL));
            }
        } catch (NumberFormatException e) {
            err.println("The backend port must be a number from 1 to 65535, but was '" + portText + "'.");
            return USAGE_ERROR;
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return USAGE_ERROR;
        }

        try {
            Path webConfigPath = write(options.getOrDefault("out", DEFAULT_OUT), webConfig);
            out.println("Wrote " + webConfigPath);
            if (script != null) {
                out.println("Wrote " + write(options.get("script-out"), script));
                out.println("Run that script once in an elevated PowerShell before starting the site.");
            }
            return 0;
        } catch (IOException e) {
            err.println("Could not write the file: " + e.getMessage());
            return IO_ERROR;
        }
    }

    private static Path write(String file, String content) throws IOException {
        Path path = Path.of(file).toAbsolutePath();
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
        return path;
    }
}
