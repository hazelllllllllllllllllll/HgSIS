package org.hydrogen.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.hydrogen.migrate.historical.HistoricalDomain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure-JVM tests for {@link CutoverPreflightCommand} and the {@code preflight-historical} subcommand
 * in {@link HydrogenOfflineCli} covering exit codes {@code 0} / {@code 1} / {@code 2}, JSON &amp; text
 * reconciliation output, SHA-256 digests, PII-free findings, Tier-3 clinical-note refusals, and the
 * online DBA help footer.
 */
class CutoverPreflightCommandTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void defaultValidatorRegistersAllTenHistoricalDomains() {
        assertThat(CutoverPreflightCommand.buildDefaultValidator().registeredDomains())
                .containsExactlyInAnyOrder(HistoricalDomain.values());
    }

    @Test
    void validSpedPlanCsvExitsZeroInTextAndJsonModesWithSha256Digests(@TempDir Path tempDir) throws Exception {
        Path csvFile = tempDir.resolve("sped_plans.csv");
        Files.writeString(csvFile, """
                student_sis_id,plan_type,status,effective_on,annual_review_due_on,primary_disability_code,lre_code,fape_notice_due_on
                S-4401,iep,active,2025-09-10,2026-09-09,SLD,LRE-80,2025-09-19
                S-4402,504,active,2025-09-12,2026-09-11,OHI,,
                """, StandardCharsets.UTF_8);

        CliResult text = invoke("preflight-historical", "--domain", "sped_plan", "--input", csvFile.toString());
        assertThat(text.exitCode()).isZero();
        assertThat(text.err()).isEmpty();
        assertThat(text.out())
                .contains("Status: READY (0 errors, 0 warnings)")
                .contains("Rows: total=2 valid=2 warning=0 error=0")
                .contains("Source SHA-256:")
                .contains("Canonical digest SHA-256:")
                .doesNotContain("S-4401")
                .doesNotContain("S-4402");

        CliResult json = invoke("preflight-historical", "--domain", "sped_plan", "--input", csvFile.toString(), "--json");
        assertThat(json.exitCode()).isZero();
        assertThat(json.err()).isEmpty();
        JsonNode root = MAPPER.readTree(json.out());
        assertThat(root.path("domain").asString()).isEqualTo("sped_plan");
        assertThat(root.path("ready").asBoolean()).isTrue();
        assertThat(root.path("totalRows").asInt()).isEqualTo(2);
        assertThat(root.path("validRows").asInt()).isEqualTo(2);
        assertThat(root.path("errorRows").asInt()).isZero();
        assertThat(root.path("sourceSha256").asString()).hasSize(64);
        assertThat(root.path("canonicalDigestSha256").asString()).hasSize(64);
        assertThat(json.out()).doesNotContain("S-4401").doesNotContain("S-4402");
    }

    @Test
    void bannedClinicalNoteColumnAndInvalidServiceMinutesExitOne(@TempDir Path tempDir) throws Exception {
        Path clinicalCsv = tempDir.resolve("bad_clinical.csv");
        Files.writeString(clinicalCsv, """
                student_sis_id,plan_type,effective_on,clinical_notes
                S-9999,iep,2025-09-10,Private psychological evaluation text
                """, StandardCharsets.UTF_8);

        CliResult blocked = invoke("preflight-historical", "--domain", "sped_plan", "--input", clinicalCsv.toString(), "--json");
        assertThat(blocked.exitCode()).isEqualTo(1);
        JsonNode root = MAPPER.readTree(blocked.out());
        assertThat(root.path("ready").asBoolean()).isFalse();
        assertThat(root.path("errorCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(blocked.out())
                .contains("BANNED_CLINICAL_COLUMN")
                .doesNotContain("S-9999")
                .doesNotContain("Private psychological evaluation");

        String stdinBadSvc = """
                student_sis_id,plan_type,plan_effective_on,service_type,minutes_per_period,frequency_unit
                S-8888,iep,2025-09-10,Speech Therapy,-15.00,daily
                """;
        CliResult svcBlocked = invokeWithStdin(
                stdinBadSvc,
                "preflight-historical", "--domain", "sped_service_minutes", "--input", "-");
        assertThat(svcBlocked.exitCode()).isEqualTo(1);
        assertThat(svcBlocked.out())
                .contains("Status: BLOCKED")
                .contains("OUT_OF_RANGE")
                .contains("INVALID_FREQUENCY_UNIT")
                .doesNotContain("S-8888");
    }

    @Test
    void missingFlagsUnknownDomainAndMissingFileExitTwo() {
        assertThat(invoke("preflight-historical").exitCode()).isEqualTo(2);
        assertThat(invoke("preflight-historical", "--domain", "not_a_domain", "--input", "x.csv").exitCode()).isEqualTo(2);
        assertThat(invoke("preflight-historical", "--domain", "sped_plan", "--input", "does-not-exist-98765.csv").exitCode())
                .isEqualTo(2);
    }

    @Test
    void helpOutputIncludesPreflightHistoricalAndOnlineDbaFooter() {
        CliResult help = invoke("--help");
        assertThat(help.exitCode()).isZero();
        assertThat(help.out())
                .contains("preflight-historical")
                .contains("Online DBA commands")
                .contains("hydrogen-app.jar")
                .contains("db-check")
                .contains("db-migrate-status")
                .contains("backup-verify")
                .contains("kek-rotate-plan")
                .contains("tenant-health")
                .contains("index-fragmentation-report");

        CliResult subHelp = invoke("preflight-historical", "--help");
        assertThat(subHelp.exitCode()).isZero();
        assertThat(subHelp.out()).contains("sped_plan").contains("sped_service_minutes");
    }

    private static CliResult invoke(String... args) {
        return invokeWithStdin("", args);
    }

    private static CliResult invokeWithStdin(String stdinText, String... args) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int code = HydrogenOfflineCli.run(
                args,
                new ByteArrayInputStream(stdinText.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                Map.<String, String>of()::get);
        return new CliResult(
                code,
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    private record CliResult(int exitCode, String out, String err) {}
}
