package org.hydrogen.reporting.verify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.reporting.engine.ReportingRows;
import org.hydrogen.reporting.tsql.TsqlAllowlistValidator;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.hydrogen.reporting.verify.NumericCitationVerifier.Policy;
import org.hydrogen.reporting.verify.NumericCitationVerifier.Status;
import org.hydrogen.reporting.verify.NumericCitationVerifier.VerificationResult;
import org.hydrogen.reporting.verify.VisualQueryCompiler.CompiledVisualQuery;
import org.hydrogen.reporting.verify.VisualQueryCompiler.VisualQueryCompilationException;
import org.hydrogen.reporting.verify.VisualQuerySpec.AggregateFn;
import org.hydrogen.reporting.verify.VisualQuerySpec.AggregateSpec;
import org.hydrogen.reporting.verify.VisualQuerySpec.AllowedColumn;
import org.hydrogen.reporting.verify.VisualQuerySpec.AllowedView;
import org.hydrogen.reporting.verify.VisualQuerySpec.ColumnKind;
import org.hydrogen.reporting.verify.VisualQuerySpec.FilterOp;
import org.hydrogen.reporting.verify.VisualQuerySpec.FilterSpec;
import org.hydrogen.reporting.verify.VisualQuerySpec.SortDirection;
import org.hydrogen.reporting.verify.VisualQuerySpec.SortSpec;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class NumericCitationVerifierAndCompilerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final List<AllowedView> CATALOG = List.of(
            new AllowedView(
                    "reporting.students_v",
                    List.of(
                            new AllowedColumn("id", ColumnKind.NUMBER),
                            new AllowedColumn("sis_id", ColumnKind.TEXT),
                            new AllowedColumn("first_name", ColumnKind.TEXT),
                            new AllowedColumn("school_name", ColumnKind.TEXT),
                            new AllowedColumn("grade_level", ColumnKind.TEXT),
                            new AllowedColumn("status", ColumnKind.TEXT))),
            new AllowedView(
                    "reporting.daily_attendances_v",
                    List.of(
                            new AllowedColumn("school_name", ColumnKind.TEXT),
                            new AllowedColumn("attendance_date", ColumnKind.DATE),
                            new AllowedColumn("present_count", ColumnKind.NUMBER),
                            new AllowedColumn("total_enrolled", ColumnKind.NUMBER),
                            new AllowedColumn("override_flag", ColumnKind.BOOLEAN))));

    // ---- NumericCitationVerifier ------------------------------------------------------------------------

    @Test
    void verifiesExactCellsAggregatesAndPercentagesWithinTolerance() throws Exception {
        ReportingRows rows = new ReportingRows(
                List.of("school_name", "present_count", "total_enrolled", "attendance_ratio"),
                List.of(
                        row("school_name", "North High", "present_count", 190, "total_enrolled", 200, "attendance_ratio", new BigDecimal("0.9500")),
                        row("school_name", "South High", "present_count", 98, "total_enrolled", 100, "attendance_ratio", new BigDecimal("0.9800")),
                        row("school_name", "West Middle", "present_count", 2, "total_enrolled", 3, "attendance_ratio", new BigDecimal("0.6667"))));

        String commentary =
                "Across 3 schools, total present count is 290 out of 303 enrolled (95.71%), "
                        + "with a minimum of 2, maximum of 190, and average of 96.67 present per school. "
                        + "North High achieved 95.00% and West Middle recorded 66.67% on 2026-09-15 (code RW-101).";

        NumericCitationVerifier verifier = new NumericCitationVerifier();
        VerificationResult result = verifier.verify(commentary, rows);

        assertThat(result.status()).isEqualTo(Status.VERIFIED);
        assertThat(result.isVerified()).isTrue();
        assertThat(result.unverifiedClaims()).isZero();
        assertThat(result.verifiedClaims()).isEqualTo(result.totalClaims());
        assertThat(result.totalClaims()).isGreaterThanOrEqualTo(9);
        assertThat(result.safeText()).isEqualTo(commentary);

        JsonNode report = JSON.readTree(result.reportJson());
        assertThat(report.get("status").asString()).isEqualTo("verified");
        assertThat(report.get("unverifiedClaims").asInt()).isZero();
        assertThat(report.get("claims").size()).isEqualTo(result.totalClaims());
    }

    @Test
    void blocksFabricatedNumbersFailClosedAndRedactsInFlagMode() throws Exception {
        ReportingRows rows = new ReportingRows(
                List.of("active_students", "chronic_absent"),
                List.of(row("active_students", 3042, "chronic_absent", 152)));

        String hallucinated =
                "There are 3,042 active students and 499 chronically absent (16.40% overall).";

        NumericCitationVerifier verifier = new NumericCitationVerifier();

        VerificationResult blocked = verifier.verify(hallucinated, rows, Policy.BLOCK_ON_UNVERIFIED);
        assertThat(blocked.status()).isEqualTo(Status.BLOCKED);
        assertThat(blocked.isBlocked()).isTrue();
        assertThat(blocked.totalClaims()).isEqualTo(3);
        assertThat(blocked.verifiedClaims()).isEqualTo(1);
        assertThat(blocked.unverifiedClaims()).isEqualTo(2);
        assertThat(blocked.safeText())
                .doesNotContain("499")
                .doesNotContain("16.40%")
                .contains("blocked by deterministic numeric verification");

        JsonNode report = JSON.readTree(blocked.reportJson());
        assertThat(report.get("status").asString()).isEqualTo("blocked");
        assertThat(report.get("unverifiedClaims").asInt()).isEqualTo(2);

        VerificationResult flagged = verifier.verify(hallucinated, rows, Policy.FLAG_AND_REDACT);
        assertThat(flagged.status()).isEqualTo(Status.FLAGGED);
        assertThat(flagged.safeText())
                .contains("3,042")
                .doesNotContain("499")
                .doesNotContain("16.40%")
                .contains(NumericCitationVerifier.REDACTED_PLACEHOLDER);
    }

    @Test
    void handlesEmptyResultSetZeroCitationAndRejectsOffByMoreThanTolerance() {
        ReportingRows empty = new ReportingRows(List.of("student_count"), List.of());
        NumericCitationVerifier verifier = new NumericCitationVerifier();

        assertThat(verifier.verify("The query returned 0 rows.", empty).status()).isEqualTo(Status.VERIFIED);
        assertThat(verifier.verify("The query returned 12 students.", empty).status()).isEqualTo(Status.BLOCKED);

        ReportingRows exact = new ReportingRows(List.of("rate"), List.of(row("rate", new BigDecimal("95.00"))));
        assertThat(verifier.verify("Attendance rate is 95.01%.", exact).status()).isEqualTo(Status.VERIFIED);
        assertThat(verifier.verify("Attendance rate is 95.02%.", exact).status()).isEqualTo(Status.BLOCKED);
    }

    // ---- VisualQueryCompiler ----------------------------------------------------------------------------

    @Test
    void compilesTypedFiltersGroupByAggregatesAndPassesTsqlAllowlistValidator() throws Exception {
        VisualQuerySpec spec = new VisualQuerySpec(
                "reporting.daily_attendances_v",
                List.of("school_name"),
                List.of(
                        new FilterSpec("school_name", FilterOp.CONTAINS, "North_100%[a]"),
                        new FilterSpec("attendance_date", FilterOp.GTE, "2026-09-01"),
                        new FilterSpec("present_count", FilterOp.GT, "10"),
                        new FilterSpec("override_flag", FilterOp.EQ, "false"),
                        new FilterSpec("school_name", FilterOp.IN, "", List.of("North High", "O'Brien Middle"))),
                List.of("school_name"),
                List.of(
                        new AggregateSpec(AggregateFn.COUNT, "*", "day_count"),
                        new AggregateSpec(AggregateFn.SUM, "present_count", "total_present"),
                        new AggregateSpec(AggregateFn.AVG, "present_count", "avg_present"),
                        new AggregateSpec(AggregateFn.MIN, "present_count", "min_present"),
                        new AggregateSpec(AggregateFn.MAX, "total_enrolled", "max_enrolled")),
                List.of(new SortSpec("total_present", SortDirection.DESC)),
                50);

        VisualQueryCompiler compiler = new VisualQueryCompiler();
        CompiledVisualQuery compiled = compiler.compile(spec, CATALOG);

        assertThat(compiled.view()).isEqualTo("reporting.daily_attendances_v");
        assertThat(compiled.referencedViews()).containsExactly("reporting.daily_attendances_v");
        assertThat(compiled.projectedColumns())
                .containsExactly("school_name", "day_count", "total_present", "avg_present", "min_present", "max_enrolled");
        assertThat(compiled.sql())
                .contains("SELECT TOP 50 [school_name], COUNT(*) AS [day_count], SUM([present_count]) AS [total_present]")
                .contains("FROM reporting.daily_attendances_v")
                .contains("LIKE N'%North\\_100\\%\\[a]%' ESCAPE N'\\'")
                .contains("[attendance_date] >= '2026-09-01'")
                .contains("[present_count] > 10")
                .contains("[override_flag] = 0")
                .contains("[school_name] IN (N'North High', N'O''Brien Middle')")
                .contains("GROUP BY [school_name]")
                .contains("ORDER BY [total_present] DESC");

        // Double-check directly against TsqlAllowlistValidator.
        assertThat(new TsqlAllowlistValidator().validate(compiled.sql(), ValidationPolicy.DEFAULT).valid()).isTrue();

        // Spec JSON round-trips cleanly through Jackson 3.
        JsonNode specJson = JSON.readTree(spec.toJson());
        assertThat(specJson.get("view").asString()).isEqualTo("reporting.daily_attendances_v");
        assertThat(specJson.get("limit").asInt()).isEqualTo(50);
        assertThat(specJson.get("filters").size()).isEqualTo(5);
    }

    @Test
    void neutralizesTextSqlInjectionAndRejectsUnsafeViewsColumnsAndTypedLiterals() {
        VisualQueryCompiler compiler = new VisualQueryCompiler();

        // Text SQL injection payload is strictly string-escaped and still passes TsqlAllowlistValidator.
        VisualQuerySpec injectionSpec = new VisualQuerySpec(
                "reporting.students_v",
                List.of("sis_id", "first_name"),
                List.of(new FilterSpec("first_name", FilterOp.EQ, "' OR 1=1; DROP TABLE dbo.students --")),
                List.of(),
                List.of(),
                List.of(new SortSpec("sis_id", SortDirection.ASC)),
                25);
        CompiledVisualQuery safe = compiler.compile(injectionSpec, CATALOG);
        assertThat(safe.sql()).contains("N''' OR 1=1; DROP TABLE dbo.students --'");
        assertThat(new TsqlAllowlistValidator().validate(safe.sql(), ValidationPolicy.DEFAULT).valid()).isTrue();

        // Non-reporting view rejected.
        assertThatThrownBy(() -> compiler.compile(
                new VisualQuerySpec("dbo.students", List.of("id"), List.of(), List.of(), List.of(), List.of(), 10),
                CATALOG))
                .isInstanceOf(VisualQueryCompilationException.class)
                .hasMessageContaining("not permitted");

        // Restricted view rejected even if injected into catalog.
        List<AllowedView> poisonedCatalog = List.of(
                new AllowedView("restricted.iep_notes_v", List.of(new AllowedColumn("id", ColumnKind.NUMBER))));
        assertThatThrownBy(() -> compiler.compile(
                new VisualQuerySpec("restricted.iep_notes_v", List.of("id"), List.of(), List.of(), List.of(), List.of(), 10),
                poisonedCatalog))
                .isInstanceOf(VisualQueryCompilationException.class);

        // Numeric filter rejects SQL injection text.
        assertThatThrownBy(() -> compiler.compile(
                new VisualQuerySpec(
                        "reporting.students_v",
                        List.of("sis_id"),
                        List.of(new FilterSpec("id", FilterOp.EQ, "1 OR 1=1")),
                        List.of(),
                        List.of(),
                        List.of(),
                        10),
                CATALOG))
                .isInstanceOf(VisualQueryCompilationException.class)
                .hasMessageContaining("decimal number");

        // Date filter rejects invalid date literal.
        assertThatThrownBy(() -> compiler.compile(
                new VisualQuerySpec(
                        "reporting.daily_attendances_v",
                        List.of("school_name"),
                        List.of(new FilterSpec("attendance_date", FilterOp.EQ, "2026-09-01' OR '1'='1")),
                        List.of(),
                        List.of(),
                        List.of(),
                        10),
                CATALOG))
                .isInstanceOf(VisualQueryCompilationException.class)
                .hasMessageContaining("ISO format");

        // Unknown column rejected.
        assertThatThrownBy(() -> compiler.compile(
                new VisualQuerySpec(
                        "reporting.students_v",
                        List.of("ssn"),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        10),
                CATALOG))
                .isInstanceOf(VisualQueryCompilationException.class)
                .hasMessageContaining("does not exist");

        // SUM on text column rejected.
        assertThatThrownBy(() -> compiler.compile(
                new VisualQuerySpec(
                        "reporting.students_v",
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(new AggregateSpec(AggregateFn.SUM, "first_name", "bad_sum")),
                        List.of(),
                        10),
                CATALOG))
                .isInstanceOf(VisualQueryCompilationException.class)
                .hasMessageContaining("numeric column");
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }
}
