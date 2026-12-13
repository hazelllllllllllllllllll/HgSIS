package org.hydrogen.reporting.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hydrogen.reporting.engine.FakeReportingQueryExecutor.column;
import static org.hydrogen.reporting.engine.FakeReportingQueryExecutor.describeResult;
import static org.hydrogen.reporting.engine.FakeReportingQueryExecutor.describeRow;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hydrogen.reporting.tsql.ErrorCode;
import org.hydrogen.reporting.tsql.ValidationPolicy;
import org.junit.jupiter.api.Test;

class ValidatedReportingRunnerTest {

    private static Map<String, Object> dataRow(Object id) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("student_id", id);
        return row;
    }

    /** Answers the describe call with {@code shape} and any other SQL with one data row. */
    private static FakeReportingQueryExecutor engine(List<Map<String, Object>> shape) {
        return new FakeReportingQueryExecutor((sql, params) -> sql.equals(SqlEngineShapeVerifier.DESCRIBE_FIRST_RESULT_SET)
                ? describeResult(shape)
                : new ReportingRows(List.of("student_id"), List.of(dataRow(42L))));
    }

    @Test
    void validatesVerifiesThenExecutesTheNormalizedSql() {
        FakeReportingQueryExecutor executor = engine(List.of(column("student_id", "bigint")));

        ReportingOutcome outcome = ValidatedReportingRunner.over(executor)
                .run("SELECT student_id FROM reporting.students;", ValidationPolicy.DEFAULT);

        assertThat(outcome).isInstanceOf(ReportingOutcome.Executed.class);
        ReportingOutcome.Executed executed = (ReportingOutcome.Executed) outcome;
        assertThat(executed.referencedViews()).containsExactly("reporting.students");
        assertThat(executed.columns()).containsExactly(new ResultColumn("student_id", "bigint"));
        assertThat(executed.rows().rows()).containsExactly(dataRow(42L));

        assertThat(executor.calls).hasSize(2);
        assertThat(executor.calls.get(0).sql()).isEqualTo(SqlEngineShapeVerifier.DESCRIBE_FIRST_RESULT_SET);
        assertThat(executor.calls.get(1).sql()).isEqualTo("SELECT student_id FROM reporting.students");
        assertThat(executor.calls.get(1).parameters()).isEmpty();
    }

    @Test
    void aValidatorRejectionNeverReachesTheEngine() {
        FakeReportingQueryExecutor executor = engine(List.of(column("a", "int")));

        ReportingOutcome outcome = ValidatedReportingRunner.over(executor)
                .run("SELECT * FROM otherdb.reporting.students", ValidationPolicy.DEFAULT);

        ReportingOutcome.Rejected rejected = (ReportingOutcome.Rejected) outcome;
        assertThat(rejected.layer()).isEqualTo(ReportingOutcome.Layer.ALLOWLIST_VALIDATOR);
        assertThat(rejected.code()).isEqualTo(ErrorCode.CROSS_DATABASE_REFERENCE.name());
        assertThat(rejected.reason()).isNotBlank();
        assertThat(executor.calls).isEmpty();
    }

    @Test
    void thePolicyReachesTheValidator() {
        FakeReportingQueryExecutor executor = engine(List.of(column("student_id", "bigint")));
        ValidatedReportingRunner runner = ValidatedReportingRunner.over(executor);
        String sql = "SELECT student_id FROM restricted.special_ed_plans";

        assertThat(runner.run(sql, ValidationPolicy.DEFAULT)).isInstanceOf(ReportingOutcome.Rejected.class);
        assertThat(runner.run(sql, ValidationPolicy.allowingRestricted()))
                .isInstanceOf(ReportingOutcome.Executed.class);
    }

    @Test
    void anEngineShapeRejectionStopsBeforeExecution() {
        FakeReportingQueryExecutor executor =
                engine(List.of(describeRow(null, null, false, 229, "The SELECT permission was denied")));

        ReportingOutcome outcome = ValidatedReportingRunner.over(executor)
                .run("SELECT student_id FROM reporting.students", ValidationPolicy.DEFAULT);

        ReportingOutcome.Rejected rejected = (ReportingOutcome.Rejected) outcome;
        assertThat(rejected.layer()).isEqualTo(ReportingOutcome.Layer.ENGINE_SHAPE_VERIFIER);
        assertThat(rejected.code()).isEqualTo(ShapeFailure.ENGINE_ERROR.name());
        assertThat(rejected.reason()).contains("229");
        assertThat(executor.calls).hasSize(1);
    }

    @Test
    void aParserDifferentialStopsBeforeExecution() {
        FakeReportingQueryExecutor executor = engine(List.of(column("a", "int"), column("b", "int")));

        ReportingOutcome outcome = ValidatedReportingRunner.over(executor)
                .run("SELECT a FROM reporting.x", ValidationPolicy.DEFAULT);

        assertThat(((ReportingOutcome.Rejected) outcome).code()).isEqualTo(ShapeFailure.PARSER_DIFFERENTIAL.name());
        assertThat(executor.calls).hasSize(1);
    }

    @Test
    void anExecutionFailureAfterVerificationPropagates() {
        FakeReportingQueryExecutor executor = new FakeReportingQueryExecutor((sql, params) -> {
            if (sql.equals(SqlEngineShapeVerifier.DESCRIBE_FIRST_RESULT_SET)) {
                return describeResult(List.of(column("a", "int")));
            }
            throw new IllegalStateException("query timed out");
        });

        ValidatedReportingRunner runner = ValidatedReportingRunner.over(executor);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> runner.run("SELECT a FROM reporting.x", ValidationPolicy.DEFAULT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("query timed out");
    }
}
