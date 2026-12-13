package org.hydrogen.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.hydrogen.spi.ComponentManifestInspector;
import org.hydrogen.spi.StateCompliancePack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * End-to-end behavioral suite for {@link HydrogenOfflineCli} across all four offline subcommands,
 * POSIX exit codes ({@code 0} = ok, {@code 1} = validation/audit failure, {@code 2} = usage/input error),
 * real golden vectors from {@code conformance/vectors/}, real signed/unsigned/tampered plugin JARs,
 * and subprocess execution of the standalone offline JAR.
 */
class HydrogenOfflineCliTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String PLUGIN_MARKER_PROP = "hydrogen.cli.test.plugin.loaded";
    private static final String STORE_PASS = "cli-trust-secret-2026";

    @TempDir
    static Path sharedPluginFixtures;

    private static Path unsignedPluginJar;
    private static Path trustedSignedPluginJar;
    private static Path tamperedPluginJar;
    private static Path rogueSignedPluginJar;
    private static Path jksTruststore;

    @BeforeAll
    static void buildPluginFixtures() throws Exception {
        unsignedPluginJar = buildUnsignedPluginJar(sharedPluginFixtures, "state-zz-unsigned.jar");

        Path trustedSignerKs = generateSigningKeystore(
                sharedPluginFixtures, "release-signer", "Hydrogen CLI Release Signer");
        Path rogueSignerKs = generateSigningKeystore(
                sharedPluginFixtures, "rogue-signer", "Untrusted Rogue Signer");

        trustedSignedPluginJar = signJar(
                unsignedPluginJar, trustedSignerKs, "release-signer", "state-zz-trusted.jar");
        rogueSignedPluginJar = signJar(
                unsignedPluginJar, rogueSignerKs, "rogue-signer", "state-zz-rogue.jar");
        tamperedPluginJar = tamperSignedJar(
                trustedSignedPluginJar, "cliplugin/ZzPack.class", "state-zz-tampered.jar");

        // Export the release signer public cert and import it as a trustedCertEntry in a JKS truststore.
        Path certPem = sharedPluginFixtures.resolve("release-signer.cer");
        runJdkTool(List.of(
                jdkTool("keytool"), "-exportcert", "-alias", "release-signer",
                "-keystore", trustedSignerKs.toString(), "-storepass", STORE_PASS,
                "-file", certPem.toString(), "-rfc"));

        jksTruststore = sharedPluginFixtures.resolve("plugin-trust.jks");
        runJdkTool(List.of(
                jdkTool("keytool"), "-importcert", "-noprompt", "-alias", "hydrogen-release",
                "-file", certPem.toString(),
                "-keystore", jksTruststore.toString(), "-storetype", "JKS", "-storepass", STORE_PASS));
    }

    @BeforeEach
    @AfterEach
    void clearPluginMarker() {
        System.clearProperty(PLUGIN_MARKER_PROP);
    }

    // ---------------------------------------------------------------- Help & CLI Usage (Exit 0 / 2)

    @Test
    void helpFlagsPrintConciseUsageAndExitZero() {
        CliRun longHelp = invoke("--help");
        assertThat(longHelp.exitCode()).isZero();
        assertThat(longHelp.err()).isEmpty();
        assertThat(longHelp.out())
                .contains("lint-sql")
                .contains("audit-count-day")
                .contains("simulate-gpa-mmc")
                .contains("verify-plugins");

        CliRun shortHelp = invoke("-h");
        assertThat(shortHelp.exitCode()).isZero();
        assertThat(shortHelp.out()).contains("lint-sql").contains("verify-plugins");

        for (String sub : List.of("lint-sql", "audit-count-day", "simulate-gpa-mmc", "verify-plugins")) {
            CliRun subHelp = invoke(sub, "--help");
            assertThat(subHelp.exitCode()).as(sub + " --help").isZero();
            assertThat(subHelp.out()).contains(sub);
        }
    }

    @Test
    void missingOrUnknownSubcommandExitsTwoWithUsageError() {
        CliRun empty = invoke();
        assertThat(empty.exitCode()).isEqualTo(2);
        assertThat(empty.err()).isNotBlank().contains("lint-sql");

        CliRun unknown = invoke("unknown-subcommand");
        assertThat(unknown.exitCode()).isEqualTo(2);
        assertThat(unknown.err()).contains("unknown-subcommand");
    }

    // ---------------------------------------------------------------- 1. lint-sql

    @Test
    void lintSqlAcceptsValidReportingQueryInHumanReadableAndJsonModes(@TempDir Path tempDir) throws Exception {
        CliRun human = invoke(
                "lint-sql",
                "--sql",
                "SELECT s.student_id, a.accommodation FROM reporting.students s "
                        + "JOIN reporting_plans.accommodations a ON a.student_id = s.student_id;");
        assertThat(human.exitCode()).isZero();
        assertThat(human.err()).isEmpty();
        assertThat(human.out())
                .contains("SELECT s.student_id, a.accommodation FROM reporting.students s "
                        + "JOIN reporting_plans.accommodations a ON a.student_id = s.student_id")
                .contains("reporting.students")
                .contains("reporting_plans.accommodations");

        Path sqlFile = tempDir.resolve("query.sql");
        Files.writeString(sqlFile, "SELECT COUNT(*) AS total FROM REPORTING.SCHOOLS;\n", StandardCharsets.UTF_8);

        CliRun json = invoke("lint-sql", "--file", sqlFile.toString(), "--json");
        assertThat(json.exitCode()).isZero();
        assertThat(json.err()).isEmpty();
        JsonNode root = MAPPER.readTree(json.out());
        assertThat(root.get("valid").asBoolean()).isTrue();
        assertThat(root.get("normalizedSql").asString()).isEqualTo("SELECT COUNT(*) AS total FROM REPORTING.SCHOOLS");
        assertThat(toStringList(root.get("referencedViews"))).containsExactly("reporting.schools");

        // Stdin (--file=-) and inline = option syntax
        CliRun fromStdin = invokeWithInput(
                "SELECT school_id FROM reporting.schools;",
                "lint-sql", "--file=-", "--json");
        assertThat(fromStdin.exitCode()).isZero();
        assertThat(MAPPER.readTree(fromStdin.out()).get("valid").asBoolean()).isTrue();
    }

    @Test
    void lintSqlRejectsDisallowedQueriesWithDeterministicErrorCodeAndExitOne() throws Exception {
        CliRun dboHuman = invoke("lint-sql", "--sql", "SELECT * FROM dbo.students");
        assertThat(dboHuman.exitCode()).isEqualTo(1);
        assertThat(dboHuman.out())
                .contains("SCHEMA_NOT_ALLOWED")
                .contains("dbo");

        CliRun stackedJson = invoke("lint-sql", "--json", "--sql", "SELECT 1; DROP TABLE dbo.students");
        assertThat(stackedJson.exitCode()).isEqualTo(1);
        JsonNode root = MAPPER.readTree(stackedJson.out());
        assertThat(root.get("valid").asBoolean()).isFalse();
        assertThat(root.get("errorCode").asString()).isEqualTo("MULTIPLE_STATEMENTS");
        assertThat(root.get("reason").asString()).isNotBlank();
    }

    @Test
    void lintSqlEnforcesRestrictedSchemaUnlessAllowRestrictedFlagIsSet() throws Exception {
        String restrictedSql = "SELECT student_id FROM restricted.special_ed_plans WHERE plan_type = N'IEP';";

        CliRun denied = invoke("lint-sql", "--json", "--sql", restrictedSql);
        assertThat(denied.exitCode()).isEqualTo(1);
        JsonNode deniedJson = MAPPER.readTree(denied.out());
        assertThat(deniedJson.get("valid").asBoolean()).isFalse();
        assertThat(deniedJson.get("errorCode").asString()).isEqualTo("RESTRICTED_SCHEMA_DENIED");

        CliRun allowed = invoke("lint-sql", "--allow-restricted", "--json", "--sql", restrictedSql);
        assertThat(allowed.exitCode()).isZero();
        JsonNode allowedJson = MAPPER.readTree(allowed.out());
        assertThat(allowedJson.get("valid").asBoolean()).isTrue();
        assertThat(toStringList(allowedJson.get("referencedViews"))).containsExactly("restricted.special_ed_plans");
    }

    @Test
    void lintSqlRejectsInvalidCliFlagCombinationsWithExitTwo(@TempDir Path tempDir) throws Exception {
        CliRun neither = invoke("lint-sql");
        assertThat(neither.exitCode()).isEqualTo(2);
        assertThat(neither.err()).isNotBlank();

        Path sqlFile = Files.writeString(tempDir.resolve("q.sql"), "SELECT 1");
        CliRun both = invoke("lint-sql", "--sql", "SELECT 1", "--file", sqlFile.toString());
        assertThat(both.exitCode()).isEqualTo(2);
        assertThat(both.err()).isNotBlank();

        CliRun missingFile = invoke("lint-sql", "--file", tempDir.resolve("missing.sql").toString());
        assertThat(missingFile.exitCode()).isEqualTo(2);
        assertThat(missingFile.err()).isNotBlank();
    }

    // ---------------------------------------------------------------- 2. audit-count-day

    @Test
    void auditCountDayExitsZeroWhenAllStudentsAreCountedFullUsingRealPamVector(@TempDir Path tempDir) throws Exception {
        JsonNode pamVectors = loadVectors("pam-count-day.json");
        JsonNode cd02c = findVectorCase(pamVectors, "CD-02c");
        Path inputFile = tempDir.resolve("cd-02c.json");
        Files.writeString(inputFile, MAPPER.writeValueAsString(resolveVectorInput(pamVectors, cd02c)));

        CliRun jsonRun = invoke(
                "audit-count-day", "--state", "MI", "--year", "2026", "--input", inputFile.toString(), "--json");
        assertThat(jsonRun.exitCode()).isZero();
        assertThat(jsonRun.err()).isEmpty();

        JsonNode actual = MAPPER.readTree(jsonRun.out());
        assertThat(actual.get("countDay").asString()).isEqualTo("2026-10-07");
        assertThat(actual.get("summary").get("totalStudents").asInt()).isEqualTo(1);
        assertThat(actual.get("summary").get("countedFull").asInt()).isEqualTo(1);
        assertDecimalEquals(actual.get("summary").get("enrolledFte"), "0.50");
        assertDecimalEquals(actual.get("summary").get("countableFte"), "0.50");

        CliRun textRun = invoke(
                "audit-count-day", "--state", "MI", "--year", "2026", "--input", inputFile.toString());
        assertThat(textRun.exitCode()).isZero();
        assertThat(textRun.out()).contains("2026-10-07").contains("0.50");
    }

    @Test
    void auditCountDayOutputsFullReportAndExitsOneWhenIneligibleOrPartialFteRowsExistUsingRealPamVector(
            @TempDir Path tempDir) throws Exception {
        JsonNode pamVectors = loadVectors("pam-count-day.json");
        JsonNode cd01 = findVectorCase(pamVectors, "CD-01");
        Path inputFile = tempDir.resolve("cd-01.json");
        Files.writeString(inputFile, MAPPER.writeValueAsString(resolveVectorInput(pamVectors, cd01)));

        CliRun jsonRun = invoke(
                "audit-count-day", "--state", "MI", "--year", "2026", "--input", inputFile.toString(), "--json");
        assertThat(jsonRun.exitCode()).isEqualTo(1);
        assertThat(jsonRun.err()).isEmpty();

        JsonNode actual = MAPPER.readTree(jsonRun.out());
        JsonNode summary = actual.get("summary");
        assertThat(summary.get("totalStudents").asInt()).isEqualTo(5);
        assertThat(summary.get("countedFull").asInt()).isEqualTo(2);
        assertThat(summary.get("needsPriorAttendance").asInt()).isEqualTo(1);
        assertThat(summary.get("unmarked").asInt()).isEqualTo(1);
        assertThat(summary.get("partialFte").asInt()).isEqualTo(1);
        assertDecimalEquals(summary.get("enrolledFte"), "5.00");
        assertDecimalEquals(summary.get("countableFte"), "3.60");
        assertThat(actual.get("rows")).hasSize(5);

        CliRun textRun = invoke(
                "audit-count-day", "--state", "MI", "--year", "2026", "--input", inputFile.toString());
        assertThat(textRun.exitCode()).isEqualTo(1);
        assertThat(textRun.out())
                .contains("5.00")
                .contains("3.60")
                .contains("partial_fte")
                .contains("needs_prior_attendance")
                .contains("unmarked");
    }

    @Test
    void auditCountDayHandlesUnknownStatePackAndMalformedInputProperly(@TempDir Path tempDir) throws Exception {
        JsonNode pamVectors = loadVectors("pam-count-day.json");
        Path validInput = Files.writeString(
                tempDir.resolve("cd.json"),
                MAPPER.writeValueAsString(resolveVectorInput(pamVectors, findVectorCase(pamVectors, "CD-02c"))));

        CliRun unknownPack = invoke(
                "audit-count-day", "--state", "OH", "--year", "2026", "--input", validInput.toString());
        assertThat(unknownPack.exitCode()).isEqualTo(1);
        assertThat(unknownPack.err()).contains("OH-2026");

        Path malformed = Files.writeString(tempDir.resolve("bad.json"), "{not-json");
        CliRun badJson = invoke(
                "audit-count-day", "--state", "MI", "--year", "2026", "--input", malformed.toString());
        assertThat(badJson.exitCode()).isEqualTo(2);
        assertThat(badJson.err()).isNotBlank();
    }

    // ---------------------------------------------------------------- 3. simulate-gpa-mmc

    @Test
    void simulateGpaMmcComputesExactGpaCreditsAndAreaDeficitsFromRealGpaMmcVectors(@TempDir Path tempDir)
            throws Exception {
        JsonNode gpaVectors = loadVectors("gpa-mmc.json");

        // 1. MM-01: 9th grade MMC audit vector (core-to-elective spillover, unmapped elective, non-HS ignored)
        JsonNode mm01 = findVectorCase(gpaVectors, "MM-01");
        Path mm01File = Files.writeString(
                tempDir.resolve("mm-01.json"),
                MAPPER.writeValueAsString(resolveVectorInput(gpaVectors, mm01)));

        CliRun mm01JsonRun = invoke(
                "simulate-gpa-mmc", "--state", "MI", "--year", "2026", "--input", mm01File.toString(), "--json");
        assertThat(mm01JsonRun.exitCode()).isZero();
        assertThat(mm01JsonRun.err()).isEmpty();
        JsonNode mm01Out = MAPPER.readTree(mm01JsonRun.out());
        assertDecimalEquals(mm01Out.get("gpa").get("unweightedGpa"), "4.000");
        assertDecimalEquals(mm01Out.get("gpa").get("creditsEarned"), "6.00");
        JsonNode mm01Audit = mm01Out.get("graduationAudit");
        assertThat(mm01Audit.get("status").asString()).isEqualTo("on_track");
        assertDecimalEquals(mm01Audit.get("totalEarned"), "6.00");
        assertDecimalEquals(mm01Audit.get("totalRequired"), "22.00");
        assertThat(mm01Audit.get("areas")).hasSize(8);
        // Math is met (5.00 / 4.00), other 7 areas still have deficits
        assertThat(mm01Out.get("areaDeficits")).hasSize(7);

        // 2. PL-01: multi-tier Honors/AP/Dual/Pass/Withdraw/non-HS GPA vector + 8-area MMC deficits
        JsonNode pl01 = findVectorCase(gpaVectors, "PL-01");
        Path pl01File = Files.writeString(
                tempDir.resolve("pl-01.json"),
                MAPPER.writeValueAsString(resolveVectorInput(gpaVectors, pl01)));

        CliRun pl01JsonRun = invoke(
                "simulate-gpa-mmc", "--state", "MI", "--year", "2026", "--input", pl01File.toString(), "--json");
        assertThat(pl01JsonRun.exitCode()).isZero();
        JsonNode pl01Out = MAPPER.readTree(pl01JsonRun.out());
        assertDecimalEquals(pl01Out.get("gpa").get("unweightedGpa"), "2.800");
        assertDecimalEquals(pl01Out.get("gpa").get("weightedGpa"), "3.300");
        assertDecimalEquals(pl01Out.get("gpa").get("creditsAttempted"), "3.50");
        assertDecimalEquals(pl01Out.get("gpa").get("creditsEarned"), "2.50");
        assertThat(pl01Out.get("gpa").get("entryCount").asInt()).isEqualTo(7);

        CliRun pl01TextRun = invoke(
                "simulate-gpa-mmc", "--state", "MI", "--year", "2026", "--input", pl01File.toString());
        assertThat(pl01TextRun.exitCode()).isZero();
        assertThat(pl01TextRun.out())
                .contains("2.800")
                .contains("3.300")
                .contains("2.50")
                .contains("English Language Arts");

        // 3. PL-08: replace_grade retake policy vector
        JsonNode pl08 = findVectorCase(gpaVectors, "PL-08");
        Path pl08File = Files.writeString(
                tempDir.resolve("pl-08.json"),
                MAPPER.writeValueAsString(resolveVectorInput(gpaVectors, pl08)));
        CliRun pl08Run = invoke(
                "simulate-gpa-mmc", "--state", "MI", "--year", "2026", "--input", pl08File.toString(), "--json");
        assertThat(pl08Run.exitCode()).isZero();
        JsonNode pl08Out = MAPPER.readTree(pl08Run.out());
        assertDecimalEquals(pl08Out.get("gpa").get("unweightedGpa"), "3.500");
        assertDecimalEquals(pl08Out.get("gpa").get("creditsEarned"), "1.00");

        // 4. MM-02 via stdin (--input -): Personal Curriculum math override, all 8 areas met (0 deficits)
        JsonNode mm02 = findVectorCase(gpaVectors, "MM-02");
        CliRun mm02Run = invokeWithInput(
                MAPPER.writeValueAsString(resolveVectorInput(gpaVectors, mm02)),
                "simulate-gpa-mmc", "--state=MI", "--year=2026", "--input", "-");
        assertThat(mm02Run.exitCode()).isZero();
        assertThat(mm02Run.out())
                .contains("MMC Status: met")
                .contains("MMC Area Deficits: none");
    }

    // ---------------------------------------------------------------- 4. verify-plugins

    @Test
    void verifyPluginsRejectsUnsignedTamperedAndUntrustedJarsFailClosedWithExactSecurityReason(@TempDir Path pluginsDir)
            throws Exception {
        // 1. Unsigned temp JAR -> exit 1 with UNSIGNED reason, zero plugin static init
        Path targetUnsigned = Files.copy(unsignedPluginJar, pluginsDir.resolve("unsigned.jar"));
        String unsignedSha = ComponentManifestInspector.sha256Hex(targetUnsigned);

        CliRun unsignedRun = invoke("verify-plugins", "--dir", pluginsDir.toString(), "--sha256", unsignedSha);
        assertThat(unsignedRun.exitCode()).isEqualTo(1);
        assertThat(unsignedRun.err())
                .contains("UNSIGNED")
                .contains("unsigned.jar");
        assertThat(System.getProperty(PLUGIN_MARKER_PROP)).isNull();

        CliRun unsignedJsonRun = invoke(
                "verify-plugins", "--dir", pluginsDir.toString(), "--sha256", unsignedSha, "--json");
        assertThat(unsignedJsonRun.exitCode()).isEqualTo(1);
        JsonNode refusedJson = MAPPER.readTree(unsignedJsonRun.out());
        assertThat(refusedJson.get("valid").asBoolean()).isFalse();
        assertThat(refusedJson.get("errorReason").asString()).isEqualTo("UNSIGNED");
        Files.delete(targetUnsigned);

        // 2. Tampered signed JAR -> exit 1 with TAMPERED reason
        Path targetTampered = Files.copy(tamperedPluginJar, pluginsDir.resolve("tampered.jar"));
        String tamperedSha = ComponentManifestInspector.sha256Hex(targetTampered);
        CliRun tamperedRun = invoke("verify-plugins", "--dir", pluginsDir.toString(), "--sha256", tamperedSha);
        assertThat(tamperedRun.exitCode()).isEqualTo(1);
        assertThat(tamperedRun.err())
                .contains("TAMPERED")
                .contains("tampered.jar");
        assertThat(System.getProperty(PLUGIN_MARKER_PROP)).isNull();
        Files.delete(targetTampered);

        // 3. Rogue-signed JAR against release truststore -> exit 1 with UNTRUSTED_SIGNER reason
        Files.copy(rogueSignedPluginJar, pluginsDir.resolve("rogue.jar"));
        CliRun rogueRun = invokeWithEnv(
                Map.of("HYDROGEN_TRUSTSTORE_PASS", STORE_PASS),
                "verify-plugins",
                "--dir", pluginsDir.toString(),
                "--truststore", jksTruststore.toString(),
                "--storepass-env", "HYDROGEN_TRUSTSTORE_PASS");
        assertThat(rogueRun.exitCode()).isEqualTo(1);
        assertThat(rogueRun.err())
                .contains("UNTRUSTED_SIGNER")
                .contains("rogue.jar");
        assertThat(System.getProperty(PLUGIN_MARKER_PROP)).isNull();
    }

    @Test
    void verifyPluginsPrintsManifestsForTrustedSignedJarsViaSha256OrEnvTruststore(@TempDir Path pluginsDir)
            throws Exception {
        Path installed = Files.copy(trustedSignedPluginJar, pluginsDir.resolve("hydrogen-state-zz.jar"));
        String expectedSha = ComponentManifestInspector.sha256Hex(installed);

        // Via --sha256 allowlist
        CliRun bySha = invoke("verify-plugins", "--dir", pluginsDir.toString(), "--sha256", expectedSha);
        assertThat(bySha.exitCode()).isZero();
        assertThat(bySha.err()).isEmpty();
        assertThat(bySha.out())
                .contains("hydrogen-state-zz")
                .contains("2099.1.0")
                .contains("Hydrogen CLI Release Signer")
                .contains(expectedSha);

        // Via --truststore + --storepass-env (+ --json)
        CliRun byTruststore = invokeWithEnv(
                Map.of("HYDROGEN_TRUSTSTORE_PASS", STORE_PASS),
                "verify-plugins",
                "--dir", pluginsDir.toString(),
                "--truststore", jksTruststore.toString(),
                "--storepass-env", "HYDROGEN_TRUSTSTORE_PASS",
                "--json");
        assertThat(byTruststore.exitCode()).isZero();
        assertThat(byTruststore.err()).isEmpty();
        JsonNode json = MAPPER.readTree(byTruststore.out());
        assertThat(json.get("valid").asBoolean()).isTrue();
        assertThat(json.get("plugins")).hasSize(1);
        JsonNode plugin = json.get("plugins").get(0);
        assertThat(plugin.get("title").asString()).isEqualTo("hydrogen-state-zz");
        assertThat(plugin.get("version").asString()).isEqualTo("2099.1.0");
        assertThat(toStringList(plugin.get("signerCommonNames"))).containsExactly("Hydrogen CLI Release Signer");
        assertThat(plugin.get("sha256").asString()).isEqualTo(expectedSha);
    }

    @Test
    void verifyPluginsRefusesDirectPasswordFlagsAndMissingPasswordEnvVar(@TempDir Path pluginsDir) {
        // Direct password flag must NEVER be accepted on the CLI
        CliRun directPass = invoke(
                "verify-plugins",
                "--dir", pluginsDir.toString(),
                "--truststore", jksTruststore.toString(),
                "--storepass", STORE_PASS);
        assertThat(directPass.exitCode()).isEqualTo(2);
        assertThat(directPass.err()).contains("--storepass-env");

        // Unset environment variable -> exit 2
        CliRun unsetEnv = invokeWithEnv(
                Map.of(),
                "verify-plugins",
                "--dir", pluginsDir.toString(),
                "--truststore", jksTruststore.toString(),
                "--storepass-env", "UNSET_TRUSTSTORE_PASS");
        assertThat(unsetEnv.exitCode()).isEqualTo(2);
        assertThat(unsetEnv.err()).contains("UNSET_TRUSTSTORE_PASS");
    }

    // ---------------------------------------------------------------- Standalone JAR Subprocess Execution

    @Test
    void standaloneOfflineJarExecutesInSeparateJvmProcess(@TempDir Path pluginsDir) throws Exception {
        Path standaloneJar = Path.of(System.getProperty("hydrogen.cli.standalone.jar"));
        assertThat(standaloneJar).isRegularFile();
        Path javaBin = Path.of(
                System.getProperty("java.home"),
                "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");

        Files.copy(trustedSignedPluginJar, pluginsDir.resolve("hydrogen-state-zz.jar"));
        ProcessBuilder pb = new ProcessBuilder(
                javaBin.toString(),
                "-jar", standaloneJar.toString(),
                "verify-plugins",
                "--dir", pluginsDir.toString(),
                "--truststore", jksTruststore.toString(),
                "--storepass-env", "HYDROGEN_SUBPROC_PASS");
        pb.environment().put("HYDROGEN_SUBPROC_PASS", STORE_PASS);

        Process proc = pb.start();
        String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(proc.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(proc.exitValue()).as("stderr: " + stderr).isZero();
        assertThat(stdout)
                .contains("hydrogen-state-zz")
                .contains("2099.1.0")
                .contains("Hydrogen CLI Release Signer");

        // Also prove ServiceLoader compliance-pack discovery works from the standalone JAR via stdin.
        ProcessBuilder simPb = new ProcessBuilder(
                javaBin.toString(),
                "-jar", standaloneJar.toString(),
                "simulate-gpa-mmc",
                "--state", "MI",
                "--year", "2026",
                "--input", "-",
                "--json");
        Process simProc = simPb.start();
        String simPayload = """
                {"gradeLevel":"11","entries":[{"id":1,"courseCode":"MATH201","courseTitle":"Honors Geometry","mark":"B+","gpaWeightTier":"honors","mmcRequirementArea":"math","creditsAttempted":"1.00"}]}
                """;
        try (OutputStream stdin = simProc.getOutputStream()) {
            stdin.write(simPayload.getBytes(StandardCharsets.UTF_8));
        }
        String simStdout = new String(simProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String simStderr = new String(simProc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(simProc.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(simProc.exitValue()).as("sim stderr: " + simStderr).isZero();
        JsonNode simJson = MAPPER.readTree(simStdout);
        assertThat(simJson.get("state").asString()).isEqualTo("MI");
        assertThat(simJson.get("year").asInt()).isEqualTo(2026);
        assertDecimalEquals(simJson.get("gpa").get("weightedGpa"), "3.800");
    }

    @Test
    void rejectsNullJsonElementsUnknownRetakePolicyAndUnboundedCreditsCleanly() {
        CliRun nullCountDay = invokeWithInput(
                "null", "audit-count-day", "--state", "MI", "--year", "2026", "--input", "-");
        assertThat(nullCountDay.exitCode()).isEqualTo(2);

        CliRun nullEntry = invokeWithInput(
                "{\"entries\":[null]}", "simulate-gpa-mmc", "--state", "MI", "--year", "2026", "--input", "-");
        assertThat(nullEntry.exitCode()).isEqualTo(2);

        CliRun nullScale = invokeWithInput(
                "{\"scale\":[null],\"entries\":[]}", "simulate-gpa-mmc", "--state", "MI", "--year", "2026", "--input", "-");
        assertThat(nullScale.exitCode()).isEqualTo(2);

        CliRun bogusPolicy = invokeWithInput(
                "{\"policy\":\"replace_grad\",\"entries\":[]}",
                "simulate-gpa-mmc", "--state", "MI", "--year", "2026", "--input", "-");
        assertThat(bogusPolicy.exitCode()).isEqualTo(2);
        assertThat(bogusPolicy.err()).contains("replace_grad");

        CliRun negativeCredits = invokeWithInput(
                "{\"entries\":[{\"id\":1,\"mark\":\"A\",\"creditsAttempted\":-1}]}",
                "simulate-gpa-mmc", "--state", "MI", "--year", "2026", "--input", "-");
        assertThat(negativeCredits.exitCode()).isEqualTo(2);

        CliRun hugeExponent = invokeWithInput(
                "{\"entries\":[{\"id\":1,\"mark\":\"A\",\"creditsAttempted\":1e999999}]}",
                "simulate-gpa-mmc", "--state", "MI", "--year", "2026", "--input", "-");
        assertThat(hugeExponent.exitCode()).isEqualTo(2);
    }

    // ---------------------------------------------------------------- Invocation & Fixture Helpers

    private record CliRun(int exitCode, String out, String err) {}

    private static CliRun invoke(String... args) {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int code = HydrogenOfflineCli.run(
                args,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        return new CliRun(
                code,
                outBytes.toString(StandardCharsets.UTF_8),
                errBytes.toString(StandardCharsets.UTF_8));
    }

    private static CliRun invokeWithEnv(Map<String, String> env, String... args) {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        InputStream emptyIn = new ByteArrayInputStream(new byte[0]);
        int code = HydrogenOfflineCli.run(
                args,
                emptyIn,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8),
                env::get);
        return new CliRun(
                code,
                outBytes.toString(StandardCharsets.UTF_8),
                errBytes.toString(StandardCharsets.UTF_8));
    }

    private static CliRun invokeWithInput(String stdinText, String... args) {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        InputStream stdin = new ByteArrayInputStream(stdinText.getBytes(StandardCharsets.UTF_8));
        int code = HydrogenOfflineCli.run(
                args,
                stdin,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8),
                System::getenv);
        return new CliRun(
                code,
                outBytes.toString(StandardCharsets.UTF_8),
                errBytes.toString(StandardCharsets.UTF_8));
    }

    private static void assertDecimalEquals(JsonNode node, String expected) {
        assertThat(node).isNotNull();
        BigDecimal actual = node.isNumber() ? node.decimalValue() : new BigDecimal(node.asString());
        assertThat(actual).isEqualByComparingTo(new BigDecimal(expected));
    }

    private static List<String> toStringList(JsonNode array) {
        List<String> list = new ArrayList<>();
        array.forEach(item -> list.add(item.asString()));
        return list;
    }

    private static JsonNode loadVectors(String fileName) throws IOException {
        String dir = System.getProperty("hydrogen.vectors.dir");
        assertThat(dir).as("hydrogen.vectors.dir system property").isNotBlank();
        return MAPPER.readTree(Files.readString(Path.of(dir, fileName), StandardCharsets.UTF_8));
    }

    private static JsonNode findVectorCase(JsonNode root, String id) {
        for (JsonNode c : root.get("cases")) {
            if (id.equals(c.get("id").asString())) {
                return c;
            }
        }
        throw new AssertionError("Vector case not found: " + id);
    }

    private static ObjectNode resolveVectorInput(JsonNode root, JsonNode testCase) {
        ObjectNode input = (ObjectNode) testCase.get("input").deepCopy();
        JsonNode fixtures = root.get("fixtures");
        List<String> keys = new ArrayList<>();
        input.properties().forEach(e -> keys.add(e.getKey()));
        for (String key : keys) {
            JsonNode val = input.get(key);
            if (val.isString() && val.asString().startsWith("$fixture:")) {
                String fixtureName = val.asString().substring("$fixture:".length());
                input.set(key, fixtures.get(fixtureName).deepCopy());
            }
        }
        return input;
    }

    private static Path buildUnsignedPluginJar(Path dir, String fileName) throws IOException, URISyntaxException {
        String source = """
                package cliplugin;

                import org.hydrogen.spi.*;

                public final class ZzPack implements StateCompliancePack {
                    static { System.setProperty("%s", "true"); }
                    public String stateCode() { return "ZZ"; }
                    public int schoolYearStart() { return 2099; }
                    public String stateStudentIdLabel() { return "ZZ-ID"; }
                    public CountDayAuditor countDayAuditor() { return null; }
                    public GraduationAuditor graduationAuditor() { return null; }
                    public StudentFieldValidator studentFieldValidator() { return null; }
                }
                """.formatted(PLUGIN_MARKER_PROP);

        Path srcDir = Files.createDirectories(dir.resolve("src-" + fileName).resolve("cliplugin"));
        Path javaFile = Files.writeString(srcDir.resolve("ZzPack.java"), source, StandardCharsets.UTF_8);
        Path classesDir = Files.createDirectories(dir.resolve("classes-" + fileName));

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        String spiClasspath = Path.of(
                StateCompliancePack.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        int rc = compiler.run(
                null, null, null,
                "--release", "25", "-classpath", spiClasspath, "-d", classesDir.toString(), javaFile.toString());
        assertThat(rc).as("compile test plugin").isZero();

        Manifest manifest = new Manifest();
        Attributes attrs = manifest.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.put(Attributes.Name.IMPLEMENTATION_TITLE, "hydrogen-state-zz");
        attrs.put(Attributes.Name.IMPLEMENTATION_VERSION, "2099.1.0");
        attrs.putValue("Git-Commit", "cafebabe2026");

        Path jar = dir.resolve(fileName);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new JarEntry("cliplugin/ZzPack.class"));
            out.write(Files.readAllBytes(classesDir.resolve("cliplugin/ZzPack.class")));
            out.closeEntry();
            out.putNextEntry(new JarEntry("META-INF/services/org.hydrogen.spi.StateCompliancePack"));
            out.write("cliplugin.ZzPack\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    private static Path generateSigningKeystore(Path dir, String alias, String cn)
            throws IOException, InterruptedException {
        Path ks = dir.resolve(alias + ".p12");
        runJdkTool(List.of(
                jdkTool("keytool"), "-genkeypair", "-alias", alias, "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=" + cn + ", O=Hydrogen Test", "-validity", "365",
                "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASS));
        return ks;
    }

    private static Path signJar(Path unsignedJar, Path keystore, String alias, String signedName)
            throws IOException, InterruptedException {
        Path signed = unsignedJar.resolveSibling(signedName);
        runJdkTool(List.of(
                jdkTool("jarsigner"), "-keystore", keystore.toString(), "-storepass", STORE_PASS,
                "-signedjar", signed.toString(), unsignedJar.toString(), alias));
        return signed;
    }

    private static Path tamperSignedJar(Path signedJar, String entryToCorrupt, String outName) throws IOException {
        Path tampered = signedJar.resolveSibling(outName);
        try (JarFile in = new JarFile(signedJar.toFile());
                ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(tampered))) {
            Enumeration<JarEntry> entries = in.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                byte[] bytes = in.getInputStream(entry).readAllBytes();
                if (entry.getName().equals(entryToCorrupt)) {
                    bytes[bytes.length - 1] ^= 0x01;
                }
                zos.putNextEntry(new ZipEntry(entry.getName()));
                zos.write(bytes);
                zos.closeEntry();
            }
        }
        return tampered;
    }

    private static String jdkTool(String name) {
        String exe = System.getProperty("os.name", "").toLowerCase().contains("win") ? name + ".exe" : name;
        return Path.of(System.getProperty("java.home"), "bin", exe).toString();
    }

    private static void runJdkTool(List<String> command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        try (OutputStream ignored = log) {
            p.getInputStream().transferTo(log);
        }
        assertThat(p.waitFor()).as("JDK tool failed: " + command + "\n" + log).isZero();
    }
}
