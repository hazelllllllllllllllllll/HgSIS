package org.hydrogen.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies {@link HydrogenCliRunner} dispatch for {@code generate-iis-config}, help output, and all
 * six online DBA &amp; operations subcommands prior to Spring/Tomcat boot.
 */
class HydrogenCliRunnerTest {

    @TempDir
    Path dir;

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    @Test
    void onlyTheExactCommandNameIsACliCommand() {
        assertThat(HydrogenCliRunner.isCliCommand(new String[] {"generate-iis-config"})).isTrue();
        assertThat(HydrogenCliRunner.isCliCommand(new String[] {"generate-iis-config", "--backend-port=8080"})).isTrue();
        for (String onlineCmd : List.of(
                "db-check",
                "db-migrate-status",
                "backup-verify",
                "kek-rotate-plan",
                "tenant-health",
                "index-fragmentation-report",
                "help",
                "--help",
                "-h")) {
            assertThat(HydrogenCliRunner.isCliCommand(new String[] {onlineCmd}))
                    .as("isCliCommand(" + onlineCmd + ")")
                    .isTrue();
        }
        assertThat(HydrogenCliRunner.isCliCommand(new String[] {})).isFalse();
        assertThat(HydrogenCliRunner.isCliCommand(new String[] {"--server.port=8080"})).isFalse();
        assertThat(HydrogenCliRunner.isCliCommand(new String[] {"--server.port=8080", "generate-iis-config"})).isFalse();
        assertThat(HydrogenCliRunner.isCliCommand(new String[] {"generate-iis-config-extra"})).isFalse();
        assertThat(HydrogenCliRunner.isCliCommand(new String[] {"db-check-extra"})).isFalse();
    }

    @Test
    void topLevelHelpListsOfflineAndAllSixOnlineDbaCommandsAndExitsZero() {
        int exit = run("--help");

        assertThat(exit).isZero();
        assertThat(errBytes.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(outBytes.toString(StandardCharsets.UTF_8))
                .contains("generate-iis-config")
                .contains("db-check")
                .contains("db-migrate-status")
                .contains("backup-verify")
                .contains("kek-rotate-plan")
                .contains("tenant-health")
                .contains("index-fragmentation-report")
                .contains("--password-env");
    }

    @Test
    void everyOnlineDbaSubcommandSupportsHelpAndExitsZero() {
        for (String cmd : List.of(
                "db-check",
                "db-migrate-status",
                "backup-verify",
                "kek-rotate-plan",
                "tenant-health",
                "index-fragmentation-report")) {
            outBytes.reset();
            errBytes.reset();
            int exit = run(cmd, "--help");
            assertThat(exit).as(cmd + " --help").isZero();
            assertThat(errBytes.toString(StandardCharsets.UTF_8)).isEmpty();
            assertThat(outBytes.toString(StandardCharsets.UTF_8)).contains(cmd);
        }
    }

    @Test
    void runnerDispatchesKekRotatePlanDryRunAndRejectsRawPasswordFlagsWithExitTwo() {
        int planExit = runWithEnv(Map.of(), "kek-rotate-plan", "--target-kek-version", "kek-v2", "--json");
        assertThat(planExit).isZero();
        assertThat(outBytes.toString(StandardCharsets.UTF_8)).contains("\"targetKekVersion\"").contains("kek-v2");

        outBytes.reset();
        errBytes.reset();
        int secretExit = runWithEnv(Map.of(), "db-check", "--password", "raw-secret");
        assertThat(secretExit).isEqualTo(2);
        assertThat(errBytes.toString(StandardCharsets.UTF_8))
                .contains("--password-env")
                .doesNotContain("raw-secret");
    }

    @Test
    void unknownCommandReturnsExitCodeTwo() {
        int exit = run("unknown-subcommand");

        assertThat(exit).isEqualTo(2);
        assertThat(errBytes.toString(StandardCharsets.UTF_8))
                .contains("Unknown command")
                .contains("db-check")
                .contains("index-fragmentation-report");
    }

    @Test
    void generateIisConfigWritesTheFileAndExitsZero() throws Exception {
        Path out = dir.resolve("web.config");

        int exit = run("generate-iis-config", "--backend-port=8080", "--out=" + out);

        assertThat(exit).isZero();
        assertThat(Files.readString(out, StandardCharsets.UTF_8)).isEqualTo(IisConfigGenerator.generateWebConfig(8080, null));
        assertThat(errBytes.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    void theBackendHostCanBeGiven() throws Exception {
        Path out = dir.resolve("web.config");

        assertThat(run("generate-iis-config", "--backend-port=9000", "--backend-host=app-01", "--out=" + out)).isZero();

        assertThat(Files.readString(out)).contains("http://app-01:9000/{R:1}");
    }

    @Test
    void theScriptIsWrittenWhenAskedFor() throws Exception {
        Path out = dir.resolve("web.config");
        Path script = dir.resolve("iis.ps1");

        int exit = run("generate-iis-config", "--backend-port=8080", "--out=" + out, "--script-out=" + script,
                "--app-pool=HydrogenSIS");

        assertThat(exit).isZero();
        assertThat(Files.readString(script)).contains("HydrogenSIS").contains("allowedServerVariables");
    }

    @Test
    void aMissingOrBadPortExitsNonZeroWithAMessageAndWritesNothing() {
        Path out = dir.resolve("web.config");

        assertThat(run("generate-iis-config", "--out=" + out)).isNotZero();
        assertThat(run("generate-iis-config", "--backend-port=abc", "--out=" + out)).isNotZero();
        assertThat(run("generate-iis-config", "--backend-port=70000", "--out=" + out)).isNotZero();

        assertThat(errBytes.toString(StandardCharsets.UTF_8)).contains("port");
        assertThat(out).doesNotExist();
    }

    @Test
    void anUnknownOptionIsRefused() {
        assertThat(run("generate-iis-config", "--backend-port=8080", "--bogus=1")).isNotZero();
        assertThat(errBytes.toString(StandardCharsets.UTF_8)).contains("--bogus");
    }

    @Test
    void theOutputDefaultsToWebConfigInTheCurrentDirectoryNotTheSourceTree() {
        assertThat(HydrogenCliRunner.DEFAULT_OUT).isEqualTo("web.config");
    }

    private int run(String... args) {
        return HydrogenCliRunner.run(args,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private int runWithEnv(Map<String, String> env, String... args) {
        Function<String, String> lookup = env::get;
        return HydrogenCliRunner.run(args,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8),
                lookup);
    }
}
